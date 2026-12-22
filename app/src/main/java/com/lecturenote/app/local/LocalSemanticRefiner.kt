package com.lecturenote.app.local

import dev.ffmpegkit.llama.Llama
import dev.ffmpegkit.llama.LlamaConfig
import dev.ffmpegkit.llama.LlamaModel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * Optional 100% on-device semantic ASR refiner powered by `Qwen2.5-1.5B-Instruct-Q4_K_M.gguf`
 * via prebuilt llama.cpp (`dev.ffmpegkit-maintained:llama-android:0.1.1`).
 *
 * Corrects context-dependent homophone/near-sound ASR mistakes, removes stutters, and keeps
 * clean Traditional Chinese (Taiwan) while preserving English technical terms verbatim.
 * Guard-railed strictly so a small LLM can never hallucinate, translate, or delete content.
 */
class LocalSemanticRefiner(
    private val modelFile: File
) {
    private val mutex = Mutex()
    @Volatile private var loadedModel: LlamaModel? = null

    private val metaPrefixRegex = Regex("""^(修正後|修改後|校對後|輸出|結果|以下|原文)[：:\s]*""")

    suspend fun ensureLoaded(): Result<Unit> = mutex.withLock {
        if (loadedModel != null) return@withLock Result.success(Unit)
        if (!modelFile.exists()) return@withLock Result.failure(IllegalStateException("尚未下載語意修正模型"))
        runCatching {
            loadedModel = Llama.loadModel(modelFile.absolutePath, buildConfig())
        }
    }

    suspend fun refineSentence(
        targetText: String,
        previousContext: List<String>
    ): Result<String> = mutex.withLock {
        val cleaned = AsrTextSanitizer.sanitize(targetText)
        if (cleaned.length < 4) return@withLock Result.success(cleaned)

        val model = loadedModel ?: run {
            if (!modelFile.exists()) return@withLock Result.failure(IllegalStateException("尚未下載語意修正模型"))
            runCatching { Llama.loadModel(modelFile.absolutePath, buildConfig()) }
                .getOrElse { return@withLock Result.failure(it) }
                .also { loadedModel = it }
        }

        val systemPrompt = buildString {
            append("你是台灣繁體中文與英文夾雜演講的語音辨識校對員。")
            append("請只修正「待校對句」中明顯的同音錯字、近音誤聽、口吃重複與標點錯誤。")
            append("必須嚴格遵守：")
            append("1. 保留原意與語序，不要改寫、擴寫或摘要。")
            append("2. 保留原本的英文單字與阿拉伯數字，不要翻譯英文。")
            append("3. 若沒有明顯錯誤，請原封不動輸出。")
            append("4. 只輸出校對後的單一句子，禁止輸出任何解釋、引號或前綴。")
        }

        val userPrompt = buildString {
            if (previousContext.isNotEmpty()) {
                append("前文參考（勿輸出）：\n")
                previousContext.takeLast(2).forEach { ctx ->
                    append("- ").append(ctx).append('\n')
                }
                append('\n')
            }
            append("待校對句：\n")
            append(cleaned)
        }

        runCatching {
            val result = Llama.complete(
                model = model,
                prompt = userPrompt,
                systemPrompt = systemPrompt,
                maxTokens = 160
            )
            validateRefinement(original = cleaned, rawCandidate = result.text)
        }
    }

    private fun validateRefinement(original: String, rawCandidate: String): String {
        val firstLine = rawCandidate
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?: return original

        var candidate = metaPrefixRegex.replace(firstLine, "")
            .removePrefix("「").removeSuffix("」")
            .removePrefix("\"").removeSuffix("\"")
            .trim()

        if (candidate.isEmpty()) return original
        if (AsrTextSanitizer.isLoopingOrCorrupted(candidate)) return original

        candidate = ChineseConverter.toTraditionalTw(AsrTextSanitizer.sanitize(candidate))
        if (candidate.isEmpty()) return original

        // Guardrail: reject wild length expansions/truncations
        val ratio = candidate.length.toFloat() / original.length.toFloat().coerceAtLeast(1f)
        if (ratio < 0.55f || ratio > 1.45f) return original

        // Guardrail: don't allow LLM to silently translate an English sentence into Chinese
        val origLatin = original.count { it in 'a'..'z' || it in 'A'..'Z' }
        val candLatin = candidate.count { it in 'a'..'z' || it in 'A'..'Z' }
        if (origLatin >= 10 && candLatin < origLatin * 0.4f) return original

        // Guardrail: reject if LLM switched a Chinese sentence into pure English
        val origCjk = original.count { it in '\u4E00'..'\u9FFF' }
        val candCjk = candidate.count { it in '\u4E00'..'\u9FFF' }
        if (origCjk >= 4 && candCjk < origCjk * 0.4f) return original

        return candidate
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
        threads = 2,
        gpuLayers = 0,
        temperature = 0.1f,
        topP = 0.8f,
        topK = 20,
        seed = 42
    )
}
