package com.lecturenote.app.local

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

enum class LocalModelId(
    val displayName: String,
    val subtitle: String,
    val approxSizeBytes: Long
) {
    QWEN3_ASR(
        displayName = "Qwen3-ASR-0.6B",
        subtitle = "中英夾雜即時辨識（含 Silero VAD）",
        approxSizeBytes = 879_346_277L // ~838 MB archive + ~0.6 MB VAD
    ),
    HY_MT3(
        displayName = "Hy-MT3-1.8B",
        subtitle = "離線繁體中文同步翻譯（Q4_K_M）",
        approxSizeBytes = 1_350_000_000L // ~1.35 GB GGUF
    )
}

sealed interface ModelStatus {
    data object NotDownloaded : ModelStatus
    data class Downloading(
        val downloadedBytes: Long,
        val totalBytes: Long,
        val extracting: Boolean = false
    ) : ModelStatus {
        val progress: Float
            get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
    }
    data object Ready : ModelStatus
    data class Error(val message: String) : ModelStatus
}

/**
 * Manages resumable HTTPS downloads, safe `.tar.bz2` extraction, verification,
 * and deletion of on-device models inside app-private storage (`filesDir/models`).
 */
class ModelManager(context: Context) {

    private val modelsRoot = File(context.filesDir, "models").apply { mkdirs() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val downloadClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val jobs = mutableMapOf<LocalModelId, Job>()

    val sileroVadFile = File(modelsRoot, "silero_vad.onnx")
    val qwenDir = File(modelsRoot, QWEN_DIR_NAME)
    val hyMtFile = File(modelsRoot, HY_MT3_FILENAME)

    private val _statuses = MutableStateFlow(computeInitialStatuses())
    val statuses: StateFlow<Map<LocalModelId, ModelStatus>> = _statuses.asStateFlow()

    fun isAsrReady(): Boolean {
        return sileroVadFile.exists() && sileroVadFile.length() > 100_000L &&
            File(qwenDir, "conv_frontend.onnx").exists() &&
            File(qwenDir, "encoder.int8.onnx").exists() &&
            File(qwenDir, "decoder.int8.onnx").exists() &&
            File(qwenDir, "tokenizer").isDirectory
    }

    fun isTranslatorReady(): Boolean {
        return hyMtFile.exists() && hyMtFile.length() > 500_000_000L
    }

    fun refreshStatuses() {
        _statuses.update { current ->
            current.toMutableMap().apply {
                if (jobs[LocalModelId.QWEN3_ASR]?.isActive != true) {
                    this[LocalModelId.QWEN3_ASR] = if (isAsrReady()) ModelStatus.Ready else ModelStatus.NotDownloaded
                }
                if (jobs[LocalModelId.HY_MT3]?.isActive != true) {
                    this[LocalModelId.HY_MT3] = if (isTranslatorReady()) ModelStatus.Ready else ModelStatus.NotDownloaded
                }
            }
        }
    }

    fun startDownload(id: LocalModelId) {
        if (jobs[id]?.isActive == true) return
        val job = scope.launch {
            try {
                when (id) {
                    LocalModelId.QWEN3_ASR -> downloadQwenAndVad()
                    LocalModelId.HY_MT3 -> downloadHyMt()
                }
                setStatus(id, ModelStatus.Ready)
            } catch (_: CancellationException) {
                setStatus(id, if (isModelReady(id)) ModelStatus.Ready else ModelStatus.NotDownloaded)
            } catch (t: Throwable) {
                val msg = t.message?.take(60) ?: "下載失敗"
                setStatus(id, ModelStatus.Error(msg))
            } finally {
                jobs.remove(id)
            }
        }
        jobs[id] = job
    }

    fun cancelDownload(id: LocalModelId) {
        jobs.remove(id)?.cancel()
    }

    fun deleteModel(id: LocalModelId) {
        cancelDownload(id)
        scope.launch {
            when (id) {
                LocalModelId.QWEN3_ASR -> {
                    qwenDir.deleteRecursively()
                    File(modelsRoot, "$QWEN_ARCHIVE_NAME.part").delete()
                    File(modelsRoot, QWEN_ARCHIVE_NAME).delete()
                    sileroVadFile.delete()
                    File(modelsRoot, "silero_vad.onnx.part").delete()
                }
                LocalModelId.HY_MT3 -> {
                    hyMtFile.delete()
                    File(modelsRoot, "$HY_MT3_FILENAME.part").delete()
                }
            }
            refreshStatuses()
        }
    }

    private fun isModelReady(id: LocalModelId): Boolean = when (id) {
        LocalModelId.QWEN3_ASR -> isAsrReady()
        LocalModelId.HY_MT3 -> isTranslatorReady()
    }

    private fun setStatus(id: LocalModelId, status: ModelStatus) {
        _statuses.update { it + (id to status) }
    }

    private suspend fun downloadQwenAndVad() = withContext(Dispatchers.IO) {
        // 1. Download Silero VAD (~629 KB)
        if (!sileroVadFile.exists() || sileroVadFile.length() < 100_000L) {
            downloadResumable(
                url = SILERO_VAD_URL,
                target = sileroVadFile,
                onProgress = { got, total ->
                    setStatus(LocalModelId.QWEN3_ASR, ModelStatus.Downloading(got, total.coerceAtLeast(LocalModelId.QWEN3_ASR.approxSizeBytes)))
                }
            )
        }

        // 2. Download Qwen3-ASR-0.6B-int8 .tar.bz2 (~838 MB)
        val archiveFile = File(modelsRoot, QWEN_ARCHIVE_NAME)
        if (!isAsrReady()) {
            downloadResumable(
                url = QWEN_ARCHIVE_URL,
                target = archiveFile,
                onProgress = { got, total ->
                    setStatus(
                        LocalModelId.QWEN3_ASR,
                        ModelStatus.Downloading(got, if (total > 0L) total else LocalModelId.QWEN3_ASR.approxSizeBytes)
                    )
                }
            )

            // 3. Extract safely with Zip-Slip protection
            setStatus(LocalModelId.QWEN3_ASR, ModelStatus.Downloading(1L, 1L, extracting = true))
            val stagingDir = File(modelsRoot, "${QWEN_DIR_NAME}_tmp").apply {
                deleteRecursively()
                mkdirs()
            }
            try {
                extractTarBz2(archiveFile, stagingDir)
                val nested = File(stagingDir, QWEN_DIR_NAME)
                val sourceDir = if (nested.isDirectory) nested else stagingDir
                qwenDir.deleteRecursively()
                if (sourceDir === nested) {
                    check(nested.renameTo(qwenDir)) { "無法搬移模型目錄" }
                    stagingDir.deleteRecursively()
                } else {
                    check(stagingDir.renameTo(qwenDir)) { "無法搬移模型目錄" }
                }
            } finally {
                stagingDir.deleteRecursively()
                archiveFile.delete()
            }

            check(isAsrReady()) { "模型檔案不完整" }
        }
    }

    private suspend fun downloadHyMt() = withContext(Dispatchers.IO) {
        if (!isTranslatorReady()) {
            downloadResumable(
                url = HY_MT3_URL,
                target = hyMtFile,
                onProgress = { got, total ->
                    setStatus(
                        LocalModelId.HY_MT3,
                        ModelStatus.Downloading(got, if (total > 0L) total else LocalModelId.HY_MT3.approxSizeBytes)
                    )
                }
            )
            check(isTranslatorReady()) { "翻譯模型檔案不完整" }
        }
    }

    private fun downloadResumable(
        url: String,
        target: File,
        onProgress: (Long, Long) -> Unit
    ) {
        target.parentFile?.mkdirs()
        val partFile = File(target.parentFile, "${target.name}.part")
        var existingBytes = if (partFile.exists()) partFile.length() else 0L

        val reqBuilder = Request.Builder().url(url)
        if (existingBytes > 0L) {
            reqBuilder.header("Range", "bytes=$existingBytes-")
        }

        downloadClient.newCall(reqBuilder.build()).execute().use { response ->
            if (response.code == 416) {
                // Already fully downloaded
                if (partFile.exists()) {
                    target.delete()
                    check(partFile.renameTo(target)) { "檔案重新命名失敗" }
                }
                return
            }

            if (!response.isSuccessful) {
                error("下載失敗 (HTTP ${response.code})")
            }

            val isResume = response.code == 206 && existingBytes > 0L
            if (!isResume) {
                existingBytes = 0L
                partFile.delete()
            }

            val body = response.body ?: error("伺服器無回應內容")
            val contentLen = body.contentLength()
            val totalBytes = if (contentLen > 0L) existingBytes + contentLen else -1L

            var downloaded = existingBytes
            var lastEmitMs = 0L
            val buf = ByteArray(64 * 1024)

            RandomAccessFile(partFile, "rw").use { raf ->
                if (isResume) raf.seek(existingBytes) else raf.setLength(0L)
                body.byteStream().use { input ->
                    while (true) {
                        val read = input.read(buf)
                        if (read == -1) break
                        raf.write(buf, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= 150L) {
                            lastEmitMs = now
                            onProgress(downloaded, totalBytes)
                        }
                    }
                }
            }

            onProgress(downloaded, if (totalBytes > 0L) totalBytes else downloaded)
            target.delete()
            check(partFile.renameTo(target)) { "檔案重新命名失敗" }
        }
    }

    private fun extractTarBz2(archive: File, destDir: File) {
        val destCanonical = destDir.canonicalFile
        FileInputStream(archive).use { fis ->
            BufferedInputStream(fis, 64 * 1024).use { bis ->
                BZip2CompressorInputStream(bis, true).use { bzi ->
                    TarArchiveInputStream(bzi).use { tis ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val entry = tis.nextEntry ?: break
                            val outFile = File(destDir, entry.name).canonicalFile
                            require(outFile.path.startsWith(destCanonical.path + File.separator) || outFile == destCanonical) {
                                "不安全的壓縮檔路徑"
                            }
                            if (entry.isDirectory) {
                                outFile.mkdirs()
                            } else {
                                outFile.parentFile?.mkdirs()
                                FileOutputStream(outFile).use { fos ->
                                    while (true) {
                                        val count = tis.read(buffer)
                                        if (count == -1) break
                                        fos.write(buffer, 0, count)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun computeInitialStatuses(): Map<LocalModelId, ModelStatus> = mapOf(
        LocalModelId.QWEN3_ASR to if (isAsrReady()) ModelStatus.Ready else ModelStatus.NotDownloaded,
        LocalModelId.HY_MT3 to if (isTranslatorReady()) ModelStatus.Ready else ModelStatus.NotDownloaded
    )

    companion object {
        const val QWEN_DIR_NAME = "sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25"
        const val QWEN_ARCHIVE_NAME = "$QWEN_DIR_NAME.tar.bz2"
        const val HY_MT3_FILENAME = "Hy-MT3-1.8B-Q4_K_M.gguf"

        const val SILERO_VAD_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx"
        const val QWEN_ARCHIVE_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/$QWEN_ARCHIVE_NAME"
        const val HY_MT3_URL =
            "https://huggingface.co/tencent/Hy-MT3-1.8B-GGUF/resolve/main/$HY_MT3_FILENAME"
    }
}
