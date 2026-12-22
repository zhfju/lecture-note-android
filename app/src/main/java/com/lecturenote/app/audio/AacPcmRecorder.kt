package com.lecturenote.app.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Single-mic dual-output recorder:
 * - Captures 16 kHz, 16-bit mono PCM once via AudioRecord (avoids tablet mic contention)
 * - Encodes AAC-LC directly into a local `.m4a` file (pause-aware timestamp continuity)
 * - Emits 100 ms PCM chunks to Gemini Live Transcribe WebSocket
 */
class AacPcmRecorder(
    private val outputFile: File,
    private val onPcmChunk: (ByteArray, Long) -> Unit
) {
    private val isRunning = AtomicBoolean(false)
    private val isPaused = AtomicBoolean(false)
    private val totalSamples = AtomicLong(0L)

    private var workerThread: Thread? = null

    val recordedDurationMs: Long
        get() = (totalSamples.get() * 1000L) / SAMPLE_RATE

    @SuppressLint("MissingPermission")
    fun start() {
        if (isRunning.getAndSet(true)) return
        isPaused.set(false)
        totalSamples.set(0L)

        outputFile.parentFile?.mkdirs()
        if (outputFile.exists()) outputFile.delete()

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CHUNK_BYTES * 2)

        val audioRecord = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )

        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            SAMPLE_RATE,
            CHANNEL_COUNT
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK_BYTES * 2)
        }

        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()

        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        workerThread = Thread({
            var trackIndex = -1
            var muxerStarted = false
            val bufferInfo = MediaCodec.BufferInfo()
            val pcmBuffer = ByteArray(CHUNK_BYTES)

            fun drainEncoder(endOfStream: Boolean) {
                while (true) {
                    val outIndex = codec.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000L else 0L)
                    when {
                        outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) break
                        }
                        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                trackIndex = muxer.addTrack(codec.outputFormat)
                                muxer.start()
                                muxerStarted = true
                            }
                        }
                        outIndex >= 0 -> {
                            val outBuf = codec.getOutputBuffer(outIndex)
                            if (outBuf != null && bufferInfo.size > 0 && muxerStarted) {
                                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                    outBuf.position(bufferInfo.offset)
                                    outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                    muxer.writeSampleData(trackIndex, outBuf, bufferInfo)
                                }
                            }
                            codec.releaseOutputBuffer(outIndex, false)
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                break
                            }
                        }
                    }
                }
            }

            try {
                audioRecord.startRecording()
                while (isRunning.get()) {
                    val read = audioRecord.read(pcmBuffer, 0, pcmBuffer.size)
                    if (read <= 0) continue
                    if (isPaused.get()) {
                        // Discard mic audio while paused so timestamps stay exact
                        continue
                    }

                    val chunkCopy = pcmBuffer.copyOf(read)
                    val ptsUs = (totalSamples.get() * 1_000_000L) / SAMPLE_RATE
                    val samples = read / 2
                    totalSamples.addAndGet(samples.toLong())
                    val chunkEndMs = recordedDurationMs

                    // Feed AAC encoder
                    var offset = 0
                    while (offset < read && isRunning.get()) {
                        val inIndex = codec.dequeueInputBuffer(10_000L)
                        if (inIndex >= 0) {
                            val inBuf = codec.getInputBuffer(inIndex) ?: break
                            inBuf.clear()
                            val toCopy = (read - offset).coerceAtMost(inBuf.remaining())
                            inBuf.put(chunkCopy, offset, toCopy)
                            val chunkPtsUs = ptsUs + ((offset / 2L) * 1_000_000L) / SAMPLE_RATE
                            codec.queueInputBuffer(inIndex, 0, toCopy, chunkPtsUs, 0)
                            offset += toCopy
                        }
                        drainEncoder(endOfStream = false)
                    }

                    // Stream PCM chunk to Gemini Live ASR
                    onPcmChunk(chunkCopy, chunkEndMs)
                }

                // Signal EOS to MediaCodec cleanly
                val eosIndex = codec.dequeueInputBuffer(10_000L)
                if (eosIndex >= 0) {
                    val eosPtsUs = (totalSamples.get() * 1_000_000L) / SAMPLE_RATE
                    codec.queueInputBuffer(eosIndex, 0, 0, eosPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                }
                drainEncoder(endOfStream = true)
            } finally {
                runCatching { audioRecord.stop() }
                runCatching { audioRecord.release() }
                runCatching { codec.stop() }
                runCatching { codec.release() }
                if (muxerStarted) {
                    runCatching { muxer.stop() }
                }
                runCatching { muxer.release() }
            }
        }, "LectureNote-Recorder").apply { start() }
    }

    fun setPaused(paused: Boolean) {
        isPaused.set(paused)
    }

    fun stop(): Long {
        if (!isRunning.getAndSet(false)) return recordedDurationMs
        runCatching { workerThread?.join(3_000L) }
        workerThread = null
        return recordedDurationMs
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val CHANNEL_COUNT = 1
        private const val BIT_RATE = 64_000
        // 100 ms of 16 kHz, 16-bit mono PCM = 1600 samples * 2 bytes = 3200 bytes
        const val CHUNK_BYTES = 3_200
    }
}
