package com.lecturenote.app.gemini

import android.util.Base64
import com.lecturenote.app.data.AppPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

enum class LiveConnectionState {
    IDLE,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    NO_KEY,
    OFFLINE,
    ERROR
}

/**
 * Streams 16 kHz, 16-bit mono PCM audio over WebSocket to Gemini Live Transcribe 1
 * (`gemini-transcribe-live-1`), supporting automatic ZH/EN code-switching,
 * goAway/sessionResumption reconnects across multi-hour lectures, and backoff retries.
 */
class GeminiLiveTranscriber(
    private val httpClient: OkHttpClient,
    private val scope: CoroutineScope,
    private val onInterim: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onErrorMessage: (String?) -> Unit
) {
    private val _state = MutableStateFlow(LiveConnectionState.IDLE)
    val state: StateFlow<LiveConnectionState> = _state.asStateFlow()

    @Volatile private var apiKey: String = ""
    @Volatile private var active: Boolean = false
    @Volatile private var networkAvailable: Boolean = true
    @Volatile private var socket: WebSocket? = null
    @Volatile private var setupComplete = AtomicBoolean(false)
    @Volatile private var resumptionHandle: String? = null
    @Volatile private var backoffAttempt: Int = 0
    @Volatile private var isPaused: Boolean = false

    private var reconnectJob: Job? = null

    fun start(apiKey: String) {
        this.apiKey = apiKey.trim()
        this.active = true
        this.isPaused = false
        this.resumptionHandle = null
        this.backoffAttempt = 0
        if (this.apiKey.isEmpty()) {
            _state.value = LiveConnectionState.NO_KEY
            onErrorMessage("未設定 API Key")
            return
        }
        onErrorMessage(null)
        connect(useResumeHandle = false)
    }

    fun updateApiKey(newKey: String) {
        val trimmed = newKey.trim()
        if (trimmed == apiKey) return
        apiKey = trimmed
        if (active && apiKey.isNotEmpty() && (_state.value == LiveConnectionState.NO_KEY || _state.value == LiveConnectionState.ERROR)) {
            onErrorMessage(null)
            backoffAttempt = 0
            connect(useResumeHandle = false)
        }
    }

    fun setPaused(paused: Boolean) {
        if (isPaused == paused) return
        isPaused = paused
        if (paused && setupComplete.get()) {
            // Flush current utterance cleanly when user hits pause
            sendAudioStreamEnd()
        }
    }

    fun onNetworkChanged(available: Boolean) {
        networkAvailable = available
        if (!active) return
        if (!available) {
            _state.value = LiveConnectionState.OFFLINE
            reconnectJob?.cancel()
            closeSocketQuietly()
        } else if (apiKey.isNotEmpty() && socket == null) {
            backoffAttempt = 0
            onErrorMessage(null)
            connect(useResumeHandle = !resumptionHandle.isNullOrBlank())
        }
    }

    fun sendPcmChunk(pcm16kMonoBytes: ByteArray) {
        if (!active || isPaused || !setupComplete.get()) return
        val ws = socket ?: return
        val encoded = Base64.encodeToString(pcm16kMonoBytes, Base64.NO_WRAP)
        val payload = JSONObject().apply {
            put("realtimeInput", JSONObject().apply {
                put("audio", JSONObject().apply {
                    put("mimeType", "audio/pcm;rate=16000")
                    put("data", encoded)
                })
            })
        }
        ws.send(payload.toString())
    }

    fun sendAudioStreamEnd() {
        val ws = socket ?: return
        if (!setupComplete.get()) return
        val payload = JSONObject().apply {
            put("realtimeInput", JSONObject().apply {
                put("audioStreamEnd", true)
            })
        }
        ws.send(payload.toString())
    }

    fun stop() {
        active = false
        reconnectJob?.cancel()
        reconnectJob = null
        sendAudioStreamEnd()
        closeSocketQuietly()
        setupComplete.set(false)
        resumptionHandle = null
        _state.value = LiveConnectionState.IDLE
    }

    private fun closeSocketQuietly() {
        val old = socket
        socket = null
        setupComplete.set(false)
        try {
            old?.close(1000, "closed")
        } catch (_: Throwable) {
            old?.cancel()
        }
    }

    private fun connect(useResumeHandle: Boolean) {
        if (!active) return
        if (apiKey.isEmpty()) {
            _state.value = LiveConnectionState.NO_KEY
            return
        }
        if (!networkAvailable) {
            _state.value = LiveConnectionState.OFFLINE
            return
        }

        reconnectJob?.cancel()
        closeSocketQuietly()
        _state.value = if (backoffAttempt == 0 && !useResumeHandle) {
            LiveConnectionState.CONNECTING
        } else {
            LiveConnectionState.RECONNECTING
        }

        val url = "wss://generativelanguage.googleapis.com/ws/" +
            "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent" +
            "?key=$apiKey"
        val request = Request.Builder().url(url).build()

        val ws = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!active || webSocket !== socket) return
                sendSetup(webSocket, useResumeHandle)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!active || webSocket !== socket) return
                handleServerMessage(text)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== socket) return
                socket = null
                setupComplete.set(false)
                if (!active) return
                if (code == 1008 || code == 1007) {
                    _state.value = LiveConnectionState.ERROR
                    onErrorMessage(reason.ifBlank { "連線被拒 ($code)" })
                } else {
                    scheduleReconnect(useResume = !resumptionHandle.isNullOrBlank())
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== socket) return
                socket = null
                setupComplete.set(false)
                if (!active) return
                val httpCode = response?.code
                if (httpCode == 401 || httpCode == 403) {
                    _state.value = LiveConnectionState.ERROR
                    onErrorMessage("API Key 無效 ($httpCode)")
                    return
                }
                scheduleReconnect(useResume = !resumptionHandle.isNullOrBlank())
            }
        })
        socket = ws
    }

    private fun sendSetup(webSocket: WebSocket, useResumeHandle: Boolean) {
        val handle = if (useResumeHandle) resumptionHandle else null
        val setup = JSONObject().apply {
            put("model", AppPreferences.LIVE_ASR_MODEL)
            put("generationConfig", JSONObject().apply {
                put("responseModalities", JSONArray().put("TEXT"))
            })
            // Empty object enables automatic multilingual detection & code-switching (ZH/EN)
            put("inputAudioTranscription", JSONObject())
            put("sessionResumption", JSONObject().apply {
                if (!handle.isNullOrBlank()) {
                    put("handle", handle)
                }
            })
        }
        webSocket.send(JSONObject().put("setup", setup).toString())
    }

    private fun handleServerMessage(raw: String) {
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return

        if (json.has("setupComplete")) {
            setupComplete.set(true)
            backoffAttempt = 0
            _state.value = LiveConnectionState.CONNECTED
            onErrorMessage(null)
        }

        json.optJSONObject("sessionResumptionUpdate")?.let { update ->
            val resumable = update.optBoolean("resumable", false)
            val newHandle = update.optString("newHandle", "")
            if (resumable && newHandle.isNotBlank()) {
                resumptionHandle = newHandle
            }
        }

        json.optJSONObject("serverContent")?.let { content ->
            content.optJSONObject("interimInputTranscription")
                ?.optString("text", "")
                ?.let { interim ->
                    if (interim.isNotBlank()) {
                        onInterim(interim)
                    }
                }

            content.optJSONObject("inputTranscription")
                ?.optString("text", "")
                ?.let { finalized ->
                    if (finalized.isNotBlank()) {
                        onFinal(finalized.trim())
                    }
                }
        }

        if (json.has("goAway")) {
            // Proactively reconnect before the 10-minute session limit expires
            val canResume = !resumptionHandle.isNullOrBlank()
            scope.launch {
                backoffAttempt = 0
                connect(useResumeHandle = canResume)
            }
        }
    }

    private fun scheduleReconnect(useResume: Boolean) {
        if (!active) return
        if (!networkAvailable) {
            _state.value = LiveConnectionState.OFFLINE
            return
        }
        _state.value = LiveConnectionState.RECONNECTING
        val delayMs = (1000L shl backoffAttempt.coerceAtMost(4)).coerceAtMost(15_000L)
        backoffAttempt = (backoffAttempt + 1).coerceAtMost(5)
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(delayMs)
            if (active && networkAvailable) {
                connect(useResumeHandle = useResume)
            }
        }
    }
}
