package com.lecturenote.app.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.lecturenote.app.LectureNoteApp
import com.lecturenote.app.MainActivity
import com.lecturenote.app.R
import com.lecturenote.app.data.RecordingEntity
import com.lecturenote.app.data.SegmentEntity
import com.lecturenote.app.export.ExportFormatter
import com.lecturenote.app.gemini.GeminiLiveTranscriber
import com.lecturenote.app.gemini.GeminiTextProcessor
import com.lecturenote.app.gemini.SegmentRefInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground microphone service keeping `.m4a` recording and Gemini streaming alive
 * with screen off or app in background.
 */
class RecordingService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var app: LectureNoteApp
    private lateinit var transcriber: GeminiLiveTranscriber
    private lateinit var textProcessor: GeminiTextProcessor
    private lateinit var connectivityManager: ConnectivityManager

    private var recorder: AacPcmRecorder? = null
    private var timerJob: Job? = null
    private var connCollectorJob: Job? = null
    private var apiKeyJob: Job? = null

    private var activeRecordingId: String? = null
    private val segmentIndexCounter = AtomicInteger(0)

    // Utterance start timestamp tracking (in recording-audio timeline ms)
    @Volatile private var currentUtteranceStartMs: Long = 0L
    @Volatile private var utteranceOpen: Boolean = false

    // Strict "no backfill" threshold: only segments with index >= translateFromIndex get translated
    @Volatile private var translationEnabled: Boolean = false
    @Volatile private var translateFromIndex: Int = Int.MAX_VALUE

    // Rolling queue of recent finalized segments (last 3) for context refinement
    private val recentSegments = ArrayDeque<Pair<SegmentEntity, Boolean>>()
    private val refineLock = Any()
    private var refineJob: Job? = null

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            transcriber.onNetworkChanged(true)
        }

        override fun onLost(network: Network) {
            transcriber.onNetworkChanged(isOnline())
        }
    }

    override fun onCreate() {
        super.onCreate()
        app = application as LectureNoteApp
        textProcessor = GeminiTextProcessor(app.httpClient)
        connectivityManager = getSystemService(ConnectivityManager::class.java)
        ensureNotificationChannel()

        transcriber = GeminiLiveTranscriber(
            httpClient = app.httpClient,
            scope = serviceScope,
            onInterim = { interim ->
                val currentMs = recorder?.recordedDurationMs ?: 0L
                if (!utteranceOpen) {
                    utteranceOpen = true
                    currentUtteranceStartMs = (currentMs - 400L).coerceAtLeast(0L)
                }
                RecordingSessionHub.update { it.copy(interimText = interim) }
            },
            onFinal = { finalized ->
                handleFinalizedSentence(finalized)
            },
            onErrorMessage = { msg ->
                RecordingSessionHub.update { it.copy(statusHint = msg) }
            }
        )

        connectivityManager.registerDefaultNetworkCallback(networkCallback)

        connCollectorJob = serviceScope.launch {
            transcriber.state.collectLatest { st ->
                RecordingSessionHub.update { it.copy(connectionState = st) }
            }
        }

        apiKeyJob = serviceScope.launch {
            app.preferences.apiKey.collectLatest { key ->
                transcriber.updateApiKey(key)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startNewRecording()
            ACTION_PAUSE -> setPaused(true)
            ACTION_RESUME -> setPaused(false)
            ACTION_STOP -> stopActiveRecording()
            ACTION_SET_TRANSLATION -> {
                val enabled = intent.getBooleanExtra(EXTRA_TRANSLATION_ENABLED, false)
                applyTranslationState(enabled)
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startNewRecording() {
        if (activeRecordingId != null) return

        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val defaultTitle = SimpleDateFormat("MM/dd HH:mm", Locale.getDefault()).format(Date(now))
        val dir = File(filesDir, "recordings/$id").apply { mkdirs() }
        val audioFile = File(dir, "audio.m4a")

        activeRecordingId = id
        segmentIndexCounter.set(0)
        currentUtteranceStartMs = 0L
        utteranceOpen = false
        translationEnabled = false
        translateFromIndex = Int.MAX_VALUE
        synchronized(refineLock) { recentSegments.clear() }

        RecordingSessionHub.update {
            RecordingUiSnapshot(
                recordingId = id,
                isRecording = true,
                isPaused = false,
                elapsedMs = 0L,
                interimText = "",
                translationEnabled = false,
                connectionState = transcriber.state.value
            )
        }

        val notification = buildNotification(elapsedMs = 0L, isPaused = false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, notification)
        }

        serviceScope.launch {
            app.database.lectureDao().upsertRecording(
                RecordingEntity(
                    id = id,
                    title = defaultTitle,
                    createdAt = now,
                    durationMs = 0L,
                    audioPath = audioFile.absolutePath
                )
            )
        }

        val pcmRecorder = AacPcmRecorder(
            outputFile = audioFile,
            onPcmChunk = { chunk, _ ->
                transcriber.sendPcmChunk(chunk)
            }
        )
        recorder = pcmRecorder
        pcmRecorder.start()

        transcriber.onNetworkChanged(isOnline())
        transcriber.start(app.preferences.apiKey.value)

        timerJob?.cancel()
        timerJob = serviceScope.launch {
            var lastNotifSec = -1L
            while (isActive && activeRecordingId == id) {
                val ms = recorder?.recordedDurationMs ?: 0L
                val paused = RecordingSessionHub.state.value.isPaused
                RecordingSessionHub.update { it.copy(elapsedMs = ms) }
                val sec = ms / 1000L
                if (sec != lastNotifSec) {
                    lastNotifSec = sec
                    updateNotification(ms, paused)
                    if (sec > 0 && sec % 10L == 0L) {
                        app.database.lectureDao().updateDuration(id, ms)
                    }
                }
                delay(250L)
            }
        }
    }

    private fun setPaused(paused: Boolean) {
        if (activeRecordingId == null) return
        recorder?.setPaused(paused)
        transcriber.setPaused(paused)
        RecordingSessionHub.update { it.copy(isPaused = paused) }
        updateNotification(recorder?.recordedDurationMs ?: 0L, paused)
    }

    private fun applyTranslationState(enabled: Boolean) {
        if (translationEnabled == enabled) return
        translationEnabled = enabled
        if (enabled) {
            // Only translate sentences finalized from this moment onward (no historical backfill)
            translateFromIndex = segmentIndexCounter.get()
        } else {
            translateFromIndex = Int.MAX_VALUE
            refineJob?.cancel()
        }
        RecordingSessionHub.update { it.copy(translationEnabled = enabled) }
    }

    private fun handleFinalizedSentence(text: String) {
        val recordingId = activeRecordingId ?: return
        val endMs = (recorder?.recordedDurationMs ?: 0L).coerceAtLeast(100L)
        val startMs = if (utteranceOpen) {
            currentUtteranceStartMs.coerceIn(0L, (endMs - 300L).coerceAtLeast(0L))
        } else {
            (endMs - 2_000L).coerceAtLeast(0L)
        }
        utteranceOpen = false
        currentUtteranceStartMs = endMs

        val idx = segmentIndexCounter.getAndIncrement()
        val shouldTranslate = translationEnabled && idx >= translateFromIndex

        RecordingSessionHub.update { it.copy(interimText = "") }

        serviceScope.launch {
            val entity = SegmentEntity(
                recordingId = recordingId,
                segmentIndex = idx,
                startMs = startMs,
                endMs = endMs,
                text = text,
                translation = null
            )
            val rowId = app.database.lectureDao().insertSegment(entity)
            val saved = entity.copy(id = rowId)

            val window: List<Pair<SegmentEntity, Boolean>>
            synchronized(refineLock) {
                recentSegments.addLast(saved to shouldTranslate)
                while (recentSegments.size > 3) {
                    recentSegments.removeFirst()
                }
                window = recentSegments.toList()
            }

            triggerRefinement(window)
        }
    }

    private fun triggerRefinement(window: List<Pair<SegmentEntity, Boolean>>) {
        val apiKey = app.preferences.apiKey.value
        if (apiKey.isBlank() || !isOnline()) return

        refineJob?.cancel()
        refineJob = serviceScope.launch {
            val model = app.preferences.textModel.value
            val currentTranslateEnabled = translationEnabled
            val currentFromIndex = translateFromIndex

            val inputs = window.map { (seg, markedForTranslate) ->
                val wantsTrans = currentTranslateEnabled && markedForTranslate && seg.segmentIndex >= currentFromIndex
                SegmentRefInput(
                    id = seg.id,
                    text = seg.text,
                    shouldTranslate = wantsTrans
                )
            }

            val result = textProcessor.refineAndTranslate(apiKey, model, inputs)
            val outputs = result.getOrNull() ?: return@launch
            val dao = app.database.lectureDao()
            val revisedIds = mutableSetOf<Long>()

            val originalById = window.associate { it.first.id to it.first }
            for (out in outputs) {
                val orig = originalById[out.id] ?: continue
                val textChanged = out.refinedText.isNotBlank() && out.refinedText != orig.text
                val trans = out.translationZhTw?.takeIf { it.isNotBlank() }
                    ?.takeIf { translationEnabled && orig.segmentIndex >= translateFromIndex }

                if (textChanged && trans != null) {
                    dao.updateSegmentBoth(orig.id, out.refinedText, trans)
                    revisedIds.add(orig.id)
                    updateCachedSegment(orig.id, out.refinedText)
                } else if (textChanged) {
                    dao.updateSegmentText(orig.id, out.refinedText)
                    revisedIds.add(orig.id)
                    updateCachedSegment(orig.id, out.refinedText)
                } else if (trans != null) {
                    dao.updateSegmentTranslation(orig.id, trans)
                }
            }

            if (revisedIds.isNotEmpty()) {
                RecordingSessionHub.update { it.copy(recentlyRevisedIds = revisedIds) }
                delay(1200L)
                RecordingSessionHub.update { state ->
                    state.copy(recentlyRevisedIds = state.recentlyRevisedIds - revisedIds)
                }
            }
        }
    }

    private fun updateCachedSegment(id: Long, newText: String) {
        synchronized(refineLock) {
            val updated = recentSegments.map { (seg, flag) ->
                if (seg.id == id) seg.copy(text = newText) to flag else seg to flag
            }
            recentSegments.clear()
            recentSegments.addAll(updated)
        }
    }

    private fun stopActiveRecording() {
        val recordingId = activeRecordingId ?: run {
            stopSelf()
            return
        }
        activeRecordingId = null
        timerJob?.cancel()
        refineJob?.cancel()

        transcriber.stop()
        val finalDurationMs = recorder?.stop() ?: 0L
        recorder = null

        serviceScope.launch {
            app.database.lectureDao().updateDuration(recordingId, finalDurationMs)
        }

        RecordingSessionHub.reset()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun isOnline(): Boolean {
        val net = connectivityManager.activeNetwork ?: return false
        val caps = connectivityManager.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun ensureNotificationChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
        }
        mgr.createNotificationChannel(channel)
    }

    private fun updateNotification(elapsedMs: Long, isPaused: Boolean) {
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.notify(NOTIF_ID, buildNotification(elapsedMs, isPaused))
    }

    private fun buildNotification(elapsedMs: Long, isPaused: Boolean): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val toggleIntent = Intent(this, RecordingService::class.java).apply {
            action = if (isPaused) ACTION_RESUME else ACTION_PAUSE
        }
        val togglePending = PendingIntent.getService(
            this,
            1,
            toggleIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, RecordingService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            2,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(ExportFormatter.formatDuration(elapsedMs))
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(contentPending)
            .addAction(
                0,
                getString(if (isPaused) R.string.notif_action_resume else R.string.notif_action_pause),
                togglePending
            )
            .addAction(0, getString(R.string.notif_action_stop), stopPending)
            .build()
    }

    override fun onDestroy() {
        runCatching { connectivityManager.unregisterNetworkCallback(networkCallback) }
        connCollectorJob?.cancel()
        apiKeyJob?.cancel()
        timerJob?.cancel()
        refineJob?.cancel()
        transcriber.stop()
        recorder?.stop()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "lecture_note_recording"
        private const val NOTIF_ID = 1001

        const val ACTION_START = "com.lecturenote.app.action.START"
        const val ACTION_PAUSE = "com.lecturenote.app.action.PAUSE"
        const val ACTION_RESUME = "com.lecturenote.app.action.RESUME"
        const val ACTION_STOP = "com.lecturenote.app.action.STOP"
        const val ACTION_SET_TRANSLATION = "com.lecturenote.app.action.SET_TRANSLATION"
        const val EXTRA_TRANSLATION_ENABLED = "translation_enabled"

        fun startRecording(context: Context) {
            val intent = Intent(context, RecordingService::class.java).apply { action = ACTION_START }
            context.startForegroundService(intent)
        }

        fun pause(context: Context) {
            val intent = Intent(context, RecordingService::class.java).apply { action = ACTION_PAUSE }
            context.startService(intent)
        }

        fun resume(context: Context) {
            val intent = Intent(context, RecordingService::class.java).apply { action = ACTION_RESUME }
            context.startService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, RecordingService::class.java).apply { action = ACTION_STOP }
            context.startService(intent)
        }

        fun setTranslationEnabled(context: Context, enabled: Boolean) {
            val intent = Intent(context, RecordingService::class.java).apply {
                action = ACTION_SET_TRANSLATION
                putExtra(EXTRA_TRANSLATION_ENABLED, enabled)
            }
            context.startService(intent)
        }
    }
}
