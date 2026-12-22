package com.lecturenote.app.gemini

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

data class SegmentRefInput(
    val id: Long,
    val text: String,
    val shouldTranslate: Boolean
)

data class SegmentRefOutput(
    val id: Long,
    val refinedText: String,
    val translationZhTw: String?
)

/**
 * Refines the latest finalized sentence plus up to 2 preceding sentences (proper nouns, typos,
 * ZH/EN casing, punctuation), and produces Traditional Chinese translations ONLY for IDs where
 * translation is enabled (right drawer fully open).
 */
class GeminiTextProcessor(
    private val httpClient: OkHttpClient
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun refineAndTranslate(
        apiKey: String,
        model: String,
        items: List<SegmentRefInput>
    ): Result<List<SegmentRefOutput>> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank() || items.isEmpty()) {
            return@withContext Result.success(emptyList())
        }

        runCatching {
            val translateIds = items.filter { it.shouldTranslate }.map { it.id }.toSet()
            val inputArray = JSONArray().apply {
                items.forEach { item ->
                    put(JSONObject().apply {
                        put("id", item.id)
                        put("text", item.text)
                        put("translate", item.shouldTranslate)
                    })
                }
            }

            val systemPrompt = buildString {
                appendLine("你是即時演講逐字稿校對與翻譯助手。")
                appendLine("輸入是一個 JSON 陣列，包含最近 1 到 3 句中、英或中英夾雜的語音辨識結果（依時間順序）。")
                appendLine("任務：")
                appendLine("1. 校對每一句的 text：根據上下文修正明顯同音錯字、專有名詞、英文大小寫與標點符號。嚴禁刪減原意、改寫風格或摘要。")
                appendLine("2. 對於 translate 為 true 的句子，提供自然準確的繁體中文（台灣用語）翻譯放在 translation 欄位；若原句已是自然繁體中文，translation 保留乾淨校對後的繁體中文。對於 translate 為 false 的句子，translation 必須回傳空字串 \"\"。")
                appendLine("3. 只輸出合法 JSON 物件：{\"items\":[{\"id\":數字,\"text\":\"...\",\"translation\":\"...\"}]}")
            }

            val bodyJson = JSONObject().apply {
                put("systemInstruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
                })
                put("contents", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().put("text", inputArray.toString())))
                }))
                put("generationConfig", JSONObject().apply {
                    put("temperature", 0.1)
                    put("responseMimeType", "application/json")
                })
            }

            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
            val request = Request.Builder()
                .url(url)
                .header("x-goog-api-key", apiKey.trim())
                .post(bodyJson.toString().toRequestBody(jsonMediaType))
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    error("HTTP ${response.code}")
                }
                val respBody = response.body?.string().orEmpty()
                val root = JSONObject(respBody)
                val rawText = root
                    .optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                    ?.optJSONObject(0)
                    ?.optString("text", "")
                    .orEmpty()

                if (rawText.isBlank()) return@runCatching emptyList()

                val parsed = JSONObject(rawText)
                val outArray = parsed.optJSONArray("items") ?: return@runCatching emptyList()
                buildList {
                    for (i in 0 until outArray.length()) {
                        val obj = outArray.optJSONObject(i) ?: continue
                        val id = obj.optLong("id", -1L)
                        if (id < 0L) continue
                        val refined = obj.optString("text", "").trim()
                        val rawTrans = obj.optString("translation", "").trim()
                        val trans = if (id in translateIds && rawTrans.isNotEmpty()) rawTrans else null
                        if (refined.isNotEmpty() || trans != null) {
                            add(SegmentRefOutput(id, refined, trans))
                        }
                    }
                }
            }
        }
    }
}
