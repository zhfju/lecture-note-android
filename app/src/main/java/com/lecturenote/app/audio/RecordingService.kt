package com.lecturenote.app.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.lecturenote.app.LectureNoteApp
import com.lecturenote.app.MainActivity
import com.lecturenote.app.R
import com.lecturenote.app.data.RecordingEntity
import com.lecturenote.app.data.SegmentEntity
import com.lecturenote.app.export.ExportFormatter
import com.lecturenote.app.local.AsrTextSanitizer
import com.lecturenote.app.local.ChineseConverter
import com.lecturenote.app.local.LocalHyMtTranslator
import com.lecturenote.app.local.LocalQwenAsrEngine
import com.lecturenote.app.local.LocalSemanticRefiner
import com.lecturenote.app.local.MergeAction
import com.lecturenote.app.local.TranscriptMerger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * 100% offline microphone ForegroundService:
 * - Captures 16 kHz PCM once via decoupled AudioRecord -> AAC `.m4a` + Qwen3-ASR-0.6B-int8
 * - Sanitizes hallucinations & converts Simplified -> Traditional Chinese (Taiwan) immediately
 * - Merges/consolidates fragments & false-start restarts in real time (`TranscriptMerger`)
 * - Optionally refines homophone/context errors in the background (`Qwen2.5-1.5B-Instruct`)
 * - Lazily loads `Hy-MT3-1.8B` ONLY when right translation drawer opens AND sentence contains foreign text
 * - Guarantees final spoken segment is flushed & committed before stopping
 */
class RecordingService : Service() {

    private data class RefineRequest(
        val recordingId: String,
        val segmentId: Long,
        val segmentIndex: Int,
        val originalText: String,
        val previousContext: List<String>
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val segmentMutex = Mutex()

    private lateinit var app: LectureNoteApp
    private var recorder: AacPcmRecorder? = null
    private var asrEngine: LocalQwenAsrEngine? = null
    private var translator: LocalHyMtTranslator? = null
    private var refiner: LocalSemanticRefiner? = null

    private var timerJob: Job? = null
    private var translationWorkerJob: Job? = null
    private var refinerWorkerJob: Job? = null
    private var translationChannel = Channel<SegmentEntity>(Channel.UNLIMITED)
    private var refinerChannel = Channel<RefineRequest>(Channel.UNLIMITED)

    @Volatile private var activeRecordingId: String? = null
    private val segmentIndexCounter = AtomicInteger(0)

    @Volatile private var translationEnabled: Boolean = false
    @Volatile private var translateFromIndex: Int = Int.MAX_VALUE

    @Volatile private var asrHint: String? = null
    @Volatile private var translatorHint: String? = null
    @Volatile private var refinerHint: String? = null

    override fun onCreate() {
        super.onCreate()
        app = application as LectureNoteApp
        translator = LocalHyMtTranslator(app.modelManager.hyMtFile)
        refiner = LocalSemanticRefiner(app.modelManager.refinerFile)
        ensureNotificationChannel()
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

    private fun publishHint() {
        val merged = asrHint ?: translatorHint ?: refinerHint
        RecordingSessionHub.update { it.copy(statusHint = merged) }
    }

    private fun pulseRevised(segmentId: Long) {
        RecordingSessionHub.update { it.copy(recentlyRevisedIds = it.recentlyRevisedIds + segmentId) }
        serviceScope.launch {
            delay(2_200L)
            RecordingSessionHub.update { it.copy(recentlyRevisedIds = it.recentlyRevisedIds - segmentId) }
        }
    }

    private fun startNewRecording() {
        if (activeRecordingId != null) return

        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val defaultTitle = SimpleDateFormat("MM/dd HH:mm", Locale.getDefault()).format(Date(now))
        val dir = File(filesDir, "recordings/$id").apply { mkdirs() }
        val audioFile = File(dir, "audio.m4a")

        activeRecordingId = id
        segmentIndexCounter.set(0)
        translationEnabled = false
        translateFromIndex = Int.MAX_VALUE
        asrHint = if (app.modelManager.isAsrReady()) "載入語音模型中" else "未下載語音模型"
        translatorHint = null
        refinerHint = null

        if (translator == null) {
            translator = LocalHyMtTranslator(app.modelManager.hyMtFile)
        }
        if (refiner == null) {
            refiner = LocalSemanticRefiner(app.modelManager.refinerFile)
        }

        RecordingSessionHub.update {
            RecordingUiSnapshot(
                recordingId = id,
                isRecording = true,
                isPaused = false,
                elapsedMs = 0L,
                interimText = "",
                translationEnabled = false,
                statusHint = asrHint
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

        if (app.modelManager.isAsrReady()) {
            val engine = LocalQwenAsrEngine(
                modelDir = app.modelManager.qwenDir,
                sileroVadFile = app.modelManager.sileroVadFile,
                onReadyChanged = { _, hint ->
                    asrHint = hint
                    publishHint()
                },
                onInterim = { preview ->
                    RecordingSessionHub.update { it.copy(interimText = preview) }
                },
                onFinal = { text, startMs, endMs ->
                    // Capture `id` so even a tail utterance flushed during stop is saved!
                    handleFinalizedSentence(id, text, startMs, endMs)
                }
            )
            asrEngine = engine
            engine.start()
        }

        val pcmRecorder = AacPcmRecorder(
            outputFile = audioFile,
            onPcmChunk = { chunk, _ ->
                asrEngine?.feedPcm16kMono(chunk)
            }
        )
        recorder = pcmRecorder
        pcmRecorder.start()

        startTranslationWorker()
        startRefinerWorker()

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

    private fun startTranslationWorker() {
        translationWorkerJob?.cancel()
        translationChannel = Channel(Channel.UNLIMITED)
        translationWorkerJob = serviceScope.launch {
            for (seg in translationChannel) {
                if (!translationEnabled) continue
                val localTrans = translator ?: continue

                // Pure Chinese sentences convert instantly via OpenCC without touching the LLM
                val needsLlm = AsrTextSanitizer.needsTranslation(seg.text)
                if (needsLlm && !app.modelManager.isTranslatorReady()) continue

                val res = localTrans.translateToTraditionalChinese(seg.text)
                val translated = res.getOrNull()?.trim()
                if (!translated.isNullOrEmpty() && translationEnabled) {
                    // Confirm segment wasn't superseded/modified while translating
                    val latest = app.database.lectureDao().getSegmentById(seg.id)
                    if (latest != null && latest.text == seg.text) {
                        app.database.lectureDao().updateSegmentTranslation(seg.id, translated)
                    }
                } else if (res.isFailure) {
                    translatorHint = res.exceptionOrNull()?.message?.take(36) ?: "翻譯失敗"
                    publishHint()
                }
            }
        }
    }

    private fun startRefinerWorker() {
        refinerWorkerJob?.cancel()
        refinerChannel = Channel(Channel.UNLIMITED)
        refinerWorkerJob = serviceScope.launch {
            if (!app.modelManager.isRefinerReady()) return@launch
            for (req in refinerChannel) {
                if (activeRecordingId != req.recordingId) continue
                val localRefiner = refiner ?: continue
                val latestBefore = app.database.lectureDao().getSegmentById(req.segmentId) ?: continue
                if (latestBefore.text != req.originalText) continue

                refinerHint = null
                val res = localRefiner.refineSentence(req.originalText, req.previousContext)
                if (res.isFailure) {
                    refinerHint = res.exceptionOrNull()?.message?.take(36) ?: "語意修正失敗"
                    publishHint()
                    continue
                }

                val refined = res.getOrNull()?.trim().orEmpty()
                if (refined.isEmpty() || refined == req.originalText) continue

                var updatedSeg: SegmentEntity? = null
                segmentMutex.withLock {
                    val latestAfter = app.database.lectureDao().getSegmentById(req.segmentId)
                    if (latestAfter != null && latestAfter.text == req.originalText) {
                        app.database.lectureDao().updateSegmentText(req.segmentId, refined)
                        updatedSeg = latestAfter.copy(text = refined)
                    }
                }
                updatedSeg?.let { updated ->
                    pulseRevised(updated.id)
                    if (translationEnabled && updated.segmentIndex >= translateFromIndex) {
                        translationChannel.trySend(updated)
                    }
                }
            }
        }
    }

    private fun setPaused(paused: Boolean) {
        if (activeRecordingId == null) return
        recorder?.setPaused(paused)
        asrEngine?.setPaused(paused)
        RecordingSessionHub.update { it.copy(isPaused = paused) }
        updateNotification(recorder?.recordedDurationMs ?: 0L, paused)
    }

    private fun applyTranslationState(enabled: Boolean) {
        if (translationEnabled == enabled) return
        translationEnabled = enabled
        if (enabled) {
            // Translate strictly from the current new sentence onward (no historical backfill)
            translateFromIndex = segmentIndexCounter.get()
            if (!app.modelManager.isTranslatorReady()) {
                translatorHint = "未下載翻譯模型"
                RecordingSessionHub.update { it.copy(translationEnabled = true, statusHint = asrHint ?: translatorHint) }
                return
            }
            translatorHint = "載入翻譯模型中"
            RecordingSessionHub.update { it.copy(translationEnabled = true, statusHint = asrHint ?: translatorHint) }
            serviceScope.launch {
                val loadResult = translator?.ensureLoaded()
                translatorHint = if (loadResult?.isSuccess == true) {
                    null
                } else {
                    loadResult?.exceptionOrNull()?.message?.take(36) ?: "翻譯模型載入失敗"
                }
                publishHint()
            }
        } else {
            translateFromIndex = Int.MAX_VALUE
            while (translationChannel.tryReceive().isSuccess) {
                // discard stale queued sentences immediately when right drawer closes
            }
            translatorHint = null
            RecordingSessionHub.update { it.copy(translationEnabled = false, statusHint = asrHint ?: refinerHint) }
        }
    }

    private fun handleFinalizedSentence(recordingId: String, rawText: String, startMs: Long, endMs: Long) {
        val sanitized = AsrTextSanitizer.sanitize(rawText)
        if (sanitized.isBlank()) {
            RecordingSessionHub.update { it.copy(interimText = "") }
            return
        }
        val tradText = ChineseConverter.toTraditionalTw(sanitized)
        RecordingSessionHub.update { it.copy(interimText = "") }

        serviceScope.launch {
            var targetForTranslation: SegmentEntity? = null
            var targetForRefiner: RefineRequest? = null

            segmentMutex.withLock {
                val dao = app.database.lectureDao()
                val recent = dao.getRecentSegmentsDesc(recordingId, 3).reversed()
                when (val decision = TranscriptMerger.decide(recent, tradText, startMs, endMs)) {
                    is MergeAction.IgnoreDuplicate -> {
                        // Drop duplicate echo cleanly
                    }
                    is MergeAction.ReplaceAndAbsorb -> {
                        if (decision.absorbedIds.isNotEmpty()) {
                            dao.deleteSegmentsByIds(decision.absorbedIds)
                        }
                        dao.updateSegmentMerged(
                            id = decision.keptSegment.id,
                            text = decision.mergedText,
                            endMs = decision.mergedEndMs
                        )
                        pulseRevised(decision.keptSegment.id)

                        val mergedEntity = decision.keptSegment.copy(
                            text = decision.mergedText,
                            endMs = decision.mergedEndMs,
                            translation = null
                        )
                        if (translationEnabled) {
                            targetForTranslation = mergedEntity
                        }
                        if (app.modelManager.isRefinerReady()) {
                            val contextBefore = recent
                                .filter { it.id != decision.keptSegment.id && it.id !in decision.absorbedIds }
                                .map { it.text }
                            targetForRefiner = RefineRequest(
                                recordingId = recordingId,
                                segmentId = mergedEntity.id,
                                segmentIndex = mergedEntity.segmentIndex,
                                originalText = mergedEntity.text,
                                previousContext = contextBefore
                            )
                        }
                    }
                    is MergeAction.Append -> {
                        val idx = segmentIndexCounter.getAndIncrement()
                        val entity = SegmentEntity(
                            recordingId = recordingId,
                            segmentIndex = idx,
                            startMs = startMs,
                            endMs = endMs,
                            text = tradText,
                            translation = null
                        )
                        val rowId = dao.insertSegment(entity)
                        val persisted = entity.copy(id = rowId)
                        if (translationEnabled && idx >= translateFromIndex) {
                            targetForTranslation = persisted
                        }
                        if (app.modelManager.isRefinerReady()) {
                            targetForRefiner = RefineRequest(
                                recordingId = recordingId,
                                segmentId = rowId,
                                segmentIndex = idx,
                                originalText = tradText,
                                previousContext = recent.map { it.text }
                            )
                        }
                    }
                }
            }

            targetForTranslation?.let { translationChannel.trySend(it) }
            targetForRefiner?.let { refinerChannel.trySend(it) }
        }
    }

    private fun stopActiveRecording() {
        val recordingId = activeRecordingId ?: run {
            stopSelf()
            return
        }
        timerJob?.cancel()

        val finalDurationMs = recorder?.stop() ?: 0L
        recorder = null

        val oldAsr = asrEngine
        asrEngine = null

        translationEnabled = false
        translationChannel.close()
        refinerChannel.close()
        val oldTransJob = translationWorkerJob
        val oldRefinerJob = refinerWorkerJob
        translationWorkerJob = null
        refinerWorkerJob = null
        val localTranslator = translator
        val localRefiner = refiner
        translator = null
        refiner = null

        RecordingSessionHub.reset()
        stopForeground(STOP_FOREGROUND_REMOVE)

        serviceScope.launch {
            // Flush final spoken utterance BEFORE clearing activeRecordingId and stopping service!
            oldAsr?.stopAndAwaitFlush(timeoutMs = 3_500L)
            // Wait briefly for any queued tail insert/merge to commit under segmentMutex
            segmentMutex.withLock {
                // barrier ensuring all in-flight handleFinalizedSentence DB writes finished
            }
            activeRecordingId = null

            oldTransJob?.cancel()
            oldTransJob?.join()
            oldRefinerJob?.cancel()
            oldRefinerJob?.join()
            localTranslator?.releaseAsync()
            localRefiner?.releaseAsync()
            app.database.lectureDao().updateDuration(recordingId, finalDurationMs)
            stopSelf()
        }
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
        timerJob?.cancel()
        translationChannel.close()
        refinerChannel.close()
        translationWorkerJob?.cancel()
        refinerWorkerJob?.cancel()
        asrEngine?.stop()
        recorder?.stop()
        translator?.release()
        refiner?.release()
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
