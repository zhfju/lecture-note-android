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
 * Lazily loads the model into RAM the first time the user opens the right translation drawer,
 * and follows Tencent's official Hy-MT3 prompt template (no default system prompt).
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
            val config = LlamaConfig(
                contextSize = 1024,
                threads = 4,
                gpuLayers = 0,
                temperature = 0.2f,
                topP = 0.6f,
                topK = 20,
                seed = 42
            )
            loadedModel = Llama.loadModel(modelFile.absolutePath, config)
        }
    }

    suspend fun translateToTraditionalChinese(text: String): Result<String> = mutex.withLock {
        val cleanedInput = text.trim()
        if (cleanedInput.isEmpty()) return@withLock Result.success("")
        val model = loadedModel ?: run {
            if (!modelFile.exists()) return@withLock Result.failure(IllegalStateException("尚未下載翻譯模型"))
            val config = LlamaConfig(
                contextSize = 1024,
                threads = 4,
                gpuLayers = 0,
                temperature = 0.2f,
                topP = 0.6f,
                topK = 20,
                seed = 42
            )
            runCatching { Llama.loadModel(modelFile.absolutePath, config) }
                .getOrElse { return@withLock Result.failure(it) }
                .also { loadedModel = it }
        }

        // Official Hy-MT3 instruction format (no default system prompt; full language name)
        val prompt = buildString {
            append("Translate the following text into Traditional Chinese. ")
            append("Note that you should only output the translated result without any additional explanation:\n\n")
            append(cleanedInput)
        }

        runCatching {
            val result = Llama.complete(
                model = model,
                prompt = prompt,
                systemPrompt = "",
                maxTokens = 256
            )
            result.text
                .trim()
                .removePrefix("「").removeSuffix("」")
                .trim()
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
}
