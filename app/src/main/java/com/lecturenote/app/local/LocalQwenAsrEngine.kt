package com.lecturenote.app.local

import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineQwen3AsrModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 100% on-device speech recognition engine running `Qwen3-ASR-0.6B-int8` + `Silero VAD`
 * via sherpa-onnx (CPU, 4 threads tuned for flagship tablets like Galaxy Tab S11).
 *
 * Emits:
 * - `onInterim(text)`: rolling live transcript preview for the left drawer while speaker talks
 * - `onFinal(text, startMs, endMs)`: finalized punctuated sentence with sample-accurate timestamps
 */
class LocalQwenAsrEngine(
    private val modelDir: File,
    private val sileroVadFile: File,
    private val onReadyChanged: (Boolean, String?) -> Unit,
    private val onInterim: (String) -> Unit,
    private val onFinal: (String, Long, Long) -> Unit
) {
    private val running = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private val audioQueue = LinkedBlockingQueue<FloatArray>(400) // ~40 s buffer safety
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "LectureNote-QwenASR").apply { priority = Thread.NORM_PRIORITY }
    }

    @Volatile private var vad: Vad? = null
    @Volatile private var recognizer: OfflineRecognizer? = null

    fun start() {
        if (running.getAndSet(true)) return
        paused.set(false)
        audioQueue.clear()

        executor.execute {
            onReadyChanged(false, "載入語音模型中")
            try {
                val vadConfig = VadModelConfig(
                    sileroVadModelConfig = SileroVadModelConfig(
                        model = sileroVadFile.absolutePath,
                        threshold = 0.45f,
                        minSilenceDuration = 0.55f,
                        minSpeechDuration = 0.25f,
                        windowSize = VAD_WINDOW_SIZE,
                        maxSpeechDuration = 12.0f
                    ),
                    sampleRate = SAMPLE_RATE,
                    numThreads = 1,
                    provider = "cpu"
                )
                val asrConfig = OfflineRecognizerConfig(
                    modelConfig = OfflineModelConfig(
                        qwen3Asr = OfflineQwen3AsrModelConfig(
                            convFrontend = File(modelDir, "conv_frontend.onnx").absolutePath,
                            encoder = File(modelDir, "encoder.int8.onnx").absolutePath,
                            decoder = File(modelDir, "decoder.int8.onnx").absolutePath,
                            tokenizer = File(modelDir, "tokenizer").absolutePath,
                            maxTotalLen = 512,
                            maxNewTokens = 160
                        ),
                        tokens = "",
                        numThreads = 4,
                        provider = "cpu"
                    )
                )

                val createdVad = Vad(config = vadConfig)
                val createdRec = OfflineRecognizer(config = asrConfig)
                vad = createdVad
                recognizer = createdRec
                onReadyChanged(true, null)

                processLoop(createdVad, createdRec)
            } catch (t: Throwable) {
                onReadyChanged(false, t.message?.take(40) ?: "語音模型載入失敗")
            } finally {
                runCatching { vad?.release() }
                runCatching { recognizer?.release() }
                vad = null
                recognizer = null
            }
        }
    }

    fun feedPcm16kMono(pcmBytes: ByteArray) {
        if (!running.get() || paused.get()) return
        val floatCount = pcmBytes.size / 2
        if (floatCount <= 0) return
        val floats = FloatArray(floatCount)
        var i = 0
        var b = 0
        while (i < floatCount) {
            val lo = pcmBytes[b].toInt() and 0xFF
            val hi = pcmBytes[b + 1].toInt()
            val sample = (hi shl 8) or lo
            floats[i] = sample.toShort() / 32768.0f
            i++
            b += 2
        }
        // Drop oldest only if severely backed up so recording never blocks
        if (!audioQueue.offer(floats)) {
            audioQueue.poll()
            audioQueue.offer(floats)
        }
    }

    fun setPaused(isPaused: Boolean) {
        paused.set(isPaused)
        if (isPaused) {
            // Queue a sentinel empty array to flush any pending utterance immediately
            audioQueue.offer(FLUSH_SENTINEL)
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        audioQueue.offer(FLUSH_SENTINEL)
        executor.shutdown()
    }

    private fun processLoop(vad: Vad, rec: OfflineRecognizer) {
        val windowBuf = FloatArray(VAD_WINDOW_SIZE)
        var windowFilled = 0

        // Active speech buffer for periodic live interim preview in the left drawer
        var activeSpeech = FloatArray(SAMPLE_RATE * 14)
        var activeSpeechLen = 0
        var speechActive = false
        var lastInterimMs = 0L
        var totalSamplesProcessed = 0L

        fun drainCompletedSegments() {
            while (!vad.empty()) {
                val seg = vad.front()
                vad.pop()
                if (seg.samples.size >= SAMPLE_RATE / 4) {
                    val startMs = (seg.start * 1000L) / SAMPLE_RATE
                    val endMs = ((seg.start + seg.samples.size) * 1000L) / SAMPLE_RATE
                    val text = decodeSamples(rec, seg.samples)
                    if (text.isNotBlank()) {
                        onFinal(text, startMs.coerceAtLeast(0L), endMs.coerceAtLeast(startMs + 300L))
                    } else {
                        onInterim("")
                    }
                }
                activeSpeechLen = 0
                speechActive = false
            }
        }

        while (running.get() || audioQueue.isNotEmpty()) {
            val chunk = audioQueue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
            if (chunk === FLUSH_SENTINEL) {
                if (windowFilled > 0) {
                    for (j in windowFilled until VAD_WINDOW_SIZE) windowBuf[j] = 0f
                    vad.acceptWaveform(windowBuf)
                    windowFilled = 0
                }
                vad.flush()
                drainCompletedSegments()
                activeSpeechLen = 0
                speechActive = false
                onInterim("")
                continue
            }

            var offset = 0
            while (offset < chunk.size) {
                val toCopy = (VAD_WINDOW_SIZE - windowFilled).coerceAtMost(chunk.size - offset)
                System.arraycopy(chunk, offset, windowBuf, windowFilled, toCopy)
                windowFilled += toCopy
                offset += toCopy

                if (windowFilled == VAD_WINDOW_SIZE) {
                    vad.acceptWaveform(windowBuf)
                    windowFilled = 0
                    totalSamplesProcessed += VAD_WINDOW_SIZE

                    if (vad.isSpeechDetected()) {
                        if (!speechActive) {
                            speechActive = true
                            activeSpeechLen = 0
                            lastInterimMs = System.currentTimeMillis()
                        }
                        if (activeSpeechLen + VAD_WINDOW_SIZE <= activeSpeech.size) {
                            System.arraycopy(windowBuf, 0, activeSpeech, activeSpeechLen, VAD_WINDOW_SIZE)
                            activeSpeechLen += VAD_WINDOW_SIZE
                        }

                        // Speculative interim preview every ~1.3s when queue isn't backed up
                        val now = System.currentTimeMillis()
                        if (activeSpeechLen >= SAMPLE_RATE &&
                            now - lastInterimMs >= INTERIM_INTERVAL_MS &&
                            audioQueue.size < 8
                        ) {
                            lastInterimMs = now
                            val slice = activeSpeech.copyOf(activeSpeechLen)
                            val preview = decodeSamples(rec, slice)
                            if (preview.isNotBlank()) {
                                onInterim(preview)
                            }
                        }
                    }

                    drainCompletedSegments()
                }
            }
        }

        vad.flush()
        drainCompletedSegments()
    }

    private fun decodeSamples(rec: OfflineRecognizer, samples: FloatArray): String {
        val stream = rec.createStream()
        return try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            rec.decode(stream)
            rec.getResult(stream).text.trim()
        } catch (_: Throwable) {
            ""
        } finally {
            stream.release()
        }
    }

    companion object {
        private const val SAMPLE_RATE = 16_000
        private const val VAD_WINDOW_SIZE = 512
        private const val INTERIM_INTERVAL_MS = 1_300L
        private val FLUSH_SENTINEL = FloatArray(0)
    }
}
