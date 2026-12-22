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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Single-mic dual-output recorder with decoupled capture & encode threads:
 * - Reader thread pulls 16 kHz 16-bit mono PCM via AudioRecord without ever blocking on MediaCodec
 * - Encoder thread encodes AAC-LC into local `.m4a` with pause-frozen timeline continuity
 * - Emits 100 ms PCM chunks to the offline ASR engine
 */
class AacPcmRecorder(
    private val outputFile: File,
    private val onPcmChunk: (ByteArray, Long) -> Unit
) {
    private class PcmPacket(val bytes: ByteArray, val ptsUs: Long, val isEos: Boolean = false)

    private val isRunning = AtomicBoolean(false)
    private val isPaused = AtomicBoolean(false)
    private val totalSamples = AtomicLong(0L)
    private val encodeQueue = LinkedBlockingQueue<PcmPacket>(120) // ~12 s headroom

    private var readerThread: Thread? = null
    private var encoderThread: Thread? = null

    val recordedDurationMs: Long
        get() = (totalSamples.get() * 1000L) / SAMPLE_RATE

    @SuppressLint("MissingPermission")
    fun start() {
        if (isRunning.getAndSet(true)) return
        isPaused.set(false)
        totalSamples.set(0L)
        encodeQueue.clear()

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
            minBuf * 4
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

        encoderThread = Thread({
            var trackIndex = -1
            var muxerStarted = false
            val bufferInfo = MediaCodec.BufferInfo()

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
                while (true) {
                    val packet = encodeQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    if (packet.isEos) {
                        val eosIndex = codec.dequeueInputBuffer(20_000L)
                        if (eosIndex >= 0) {
                            codec.queueInputBuffer(eosIndex, 0, 0, packet.ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        }
                        drainEncoder(endOfStream = true)
                        break
                    }

                    var offset = 0
                    val data = packet.bytes
                    while (offset < data.size) {
                        val inIndex = codec.dequeueInputBuffer(10_000L)
                        if (inIndex >= 0) {
                            val inBuf = codec.getInputBuffer(inIndex) ?: break
                            inBuf.clear()
                            val toCopy = (data.size - offset).coerceAtMost(inBuf.remaining())
                            inBuf.put(data, offset, toCopy)
                            val chunkPtsUs = packet.ptsUs + ((offset / 2L) * 1_000_000L) / SAMPLE_RATE
                            codec.queueInputBuffer(inIndex, 0, toCopy, chunkPtsUs, 0)
                            offset += toCopy
                        }
                        drainEncoder(endOfStream = false)
                    }
                }
            } finally {
                runCatching { codec.stop() }
                runCatching { codec.release() }
                if (muxerStarted) {
                    runCatching { muxer.stop() }
                }
                runCatching { muxer.release() }
            }
        }, "LectureNote-Encoder").apply { start() }

        readerThread = Thread({
            val pcmBuffer = ByteArray(CHUNK_BYTES)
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

                    // Never block AudioRecord reader on encoder pressure
                    if (!encodeQueue.offer(PcmPacket(chunkCopy, ptsUs))) {
                        encodeQueue.poll()
                        encodeQueue.offer(PcmPacket(chunkCopy, ptsUs))
                    }

                    onPcmChunk(chunkCopy, chunkEndMs)
                }
            } finally {
                runCatching { audioRecord.stop() }
                runCatching { audioRecord.release() }
                val eosPtsUs = (totalSamples.get() * 1_000_000L) / SAMPLE_RATE
                encodeQueue.offer(PcmPacket(ByteArray(0), eosPtsUs, isEos = true))
            }
        }, "LectureNote-Recorder").apply {
            priority = Thread.MAX_PRIORITY - 1
            start()
        }
    }

    fun setPaused(paused: Boolean) {
        isPaused.set(paused)
    }

    fun stop(): Long {
        if (!isRunning.getAndSet(false)) return recordedDurationMs
        runCatching { readerThread?.join(2_000L) }
        runCatching { encoderThread?.join(3_000L) }
        readerThread = null
        encoderThread = null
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
