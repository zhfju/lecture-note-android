package com.lecturenote.app.local

import dev.ffmpegkit.llama.Llama
import dev.ffmpegkit.llama.LlamaConfig
import dev.ffmpegkit.llama.LlamaModel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * 100% on-device Traditional Chinese translator powered by Tencent `Hy-MT3-1.8B-Q4_K_M.gguf`
 * via prebuilt llama.cpp (`dev.ffmpegkit-maintained:llama-android:0.1.1`, NEON arm64-v8a).
 *
 * Key quality fixes:
 * - Pure Chinese sentences (or Chinese with a single short loanword/acronym like "app", "MT")
 *   bypass the 1.8B LLM completely and convert cleanly via OpenCC4J (0ms, zero paraphrasing,
 *   zero stutter/repetition artifacts like "我想想想看").
 * - Bilingual/foreign sentences use Tencent's official Traditional Chinese instruction template
 *   with sanitized output and OpenCC post-normalization.
 * - Uses 3 CPU threads so ASR and UI stay responsive on tablet hardware.
 */
class LocalHyMtTranslator(
    private val modelFile: File
) {
    private val mutex = Mutex()
    @Volatile private var loadedModel: LlamaModel? = null

    suspend fun ensureLoaded(): Result<Unit> = mutex.withLock {
        if (loadedModel != null) return@withLock Result.success(Unit)
        if (!modelFile.exists()) return@withLock Result.failure(IllegalStateException("尚未下載翻譯模型"))
        runCatching {
            loadedModel = Llama.loadModel(modelFile.absolutePath, buildConfig())
        }
    }

    suspend fun translateToTraditionalChinese(text: String): Result<String> {
        val cleanedInput = AsrTextSanitizer.sanitize(text)
        if (cleanedInput.isEmpty()) return Result.success("")

        // Fast path: pure Chinese text doesn't need a 1.8B MT LLM (prevents paraphrasing/loops)
        if (!AsrTextSanitizer.needsTranslation(cleanedInput)) {
            return Result.success(ChineseConverter.toTraditionalTw(cleanedInput))
        }

        return mutex.withLock {
            val model = loadedModel ?: run {
                if (!modelFile.exists()) return@withLock Result.failure(IllegalStateException("尚未下載翻譯模型"))
                runCatching { Llama.loadModel(modelFile.absolutePath, buildConfig()) }
                    .getOrElse { return@withLock Result.failure(it) }
                    .also { loadedModel = it }
            }

            // Official Hy-MT instruction template using Traditional Chinese
            val prompt = buildString {
                append("將以下文本翻譯為繁體中文，注意只需要輸出翻譯後的結果，不要額外解釋：\n\n")
                append(cleanedInput)
            }

            runCatching {
                val result = Llama.complete(
                    model = model,
                    prompt = prompt,
                    systemPrompt = "",
                    maxTokens = 256
                )
                val rawOut = result.text
                    .trim()
                    .removePrefix("「").removeSuffix("」")
                    .removePrefix("\"").removeSuffix("\"")
                    .trim()
                val sanitized = AsrTextSanitizer.sanitize(rawOut)
                if (sanitized.isEmpty()) {
                    ChineseConverter.toTraditionalTw(cleanedInput)
                } else {
                    ChineseConverter.toTraditionalTw(sanitized)
                }
            }
        }
    }

    suspend fun releaseAsync() = mutex.withLock {
        val current = loadedModel ?: return@withLock
        loadedModel = null
        runCatching { Llama.releaseModel(current) }
    }

    fun release() {
        val current = loadedModel ?: return
        loadedModel = null
        runCatching { Llama.releaseModel(current) }
    }

    private fun buildConfig(): LlamaConfig = LlamaConfig(
        contextSize = 1024,
        threads = 3,
        gpuLayers = 0,
        temperature = 0.25f,
        topP = 0.6f,
        topK = 20,
        seed = 42
    )
}
