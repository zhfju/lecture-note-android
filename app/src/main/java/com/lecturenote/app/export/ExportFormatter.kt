package com.lecturenote.app.export

import android.content.Context
import android.net.Uri
import com.lecturenote.app.data.SegmentEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

enum class ExportKind(val extension: String, val mimeType: String) {
    AUDIO("m4a", "audio/mp4"),
    TRANSCRIPT_SRT("srt", "application/x-subrip"),
    TRANSLATION_MD("md", "text/markdown")
}

object ExportFormatter {

    fun safeBaseName(title: String): String {
        val cleaned = title
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim()
            .trim('.')
        return cleaned.ifEmpty { "recording" }
    }

    fun formatDuration(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600
        val minutes = (totalSec % 3600) / 60
        val seconds = totalSec % 60
        return if (hours > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    fun formatSrtTimestamp(ms: Long): String {
        val clamped = ms.coerceAtLeast(0L)
        val hours = clamped / 3_600_000L
        val minutes = (clamped % 3_600_000L) / 60_000L
        val seconds = (clamped % 60_000L) / 1_000L
        val millis = clamped % 1_000L
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", hours, minutes, seconds, millis)
    }

    fun buildSrt(segments: List<SegmentEntity>): String {
        val nonEmpty = segments.filter { it.text.isNotBlank() }
        if (nonEmpty.isEmpty()) return ""
        return buildString {
            nonEmpty.forEachIndexed { idx, seg ->
                val start = seg.startMs.coerceAtLeast(0L)
                val end = seg.endMs.coerceAtLeast(start + 500L)
                append(idx + 1)
                append('\n')
                append(formatSrtTimestamp(start))
                append(" --> ")
                append(formatSrtTimestamp(end))
                append('\n')
                append(seg.text.trim())
                append("\n\n")
            }
        }
    }

    /**
     * Pure Traditional Chinese translation Markdown (separated cleanly from the .srt transcript).
     */
    fun buildTranslationMarkdown(title: String, segments: List<SegmentEntity>): String {
        val translated = segments.mapNotNull { it.translation?.trim()?.takeIf(String::isNotEmpty) }
        return buildString {
            append("# ")
            append(title.trim().ifEmpty { "翻譯稿" })
            append("\n\n")
            translated.forEach { line ->
                append(line)
                append("\n\n")
            }
        }
    }

    suspend fun writeAudioToUri(context: Context, audioPath: String, targetUri: Uri): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val src = File(audioPath)
                require(src.exists()) { "找不到錄音檔" }
                val out = context.contentResolver.openOutputStream(targetUri)
                    ?: error("無法寫入目標檔案")
                out.use { output ->
                    src.inputStream().use { input ->
                        input.copyTo(output)
                    }
                }
                Unit
            }
        }

    suspend fun writeTextToUri(context: Context, text: String, targetUri: Uri): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val out = context.contentResolver.openOutputStream(targetUri)
                    ?: error("無法寫入目標檔案")
                out.use { output ->
                    output.write(text.toByteArray(Charsets.UTF_8))
                    output.flush()
                }
            }
        }
}
