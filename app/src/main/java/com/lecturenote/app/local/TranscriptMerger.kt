package com.lecturenote.app.local

import com.lecturenote.app.data.SegmentEntity

sealed interface MergeAction {
    data object Append : MergeAction
    data object IgnoreDuplicate : MergeAction
    data class ReplaceAndAbsorb(
        val keptSegment: SegmentEntity,
        val absorbedIds: List<Long>,
        val mergedText: String,
        val mergedEndMs: Long
    ) : MergeAction
}

/**
 * Deterministic, zero-latency sentence merger & false-start consolidator.
 *
 * Handles two common live-speech patterns produced by VAD chunking:
 * 1. Restart / self-correction consolidation:
 *    e.g. "這個。" + "是我星座。" + "這個是我今天新做的一個app。"
 *         -> single sentence "這個是我今天新做的一個app。"
 * 2. Incomplete clause continuation:
 *    e.g. "然後右手邊那邊是一個。" + "中文的翻譯。"
 *         -> single sentence "然後右手邊那邊是一個中文的翻譯。"
 *
 * Also deduplicates short immediate echoes.
 */
object TranscriptMerger {

    private const val MAX_MERGE_GAP_MS = 2_800L
    private const val MAX_RESTART_WINDOW_MS = 9_500L
    private const val MAX_MERGED_LENGTH = 140

    private val PUNCT_STRIP_REGEX = Regex("""[\s，,。\.！!？?；;：:、"'「」『』()（）\[\]【】—\-…]+""")

    private val DANGLING_ZH_ENDINGS = listOf(
        "是一個", "是一个", "這個是", "这个是", "那個是", "那个是",
        "一個", "一个", "這個", "这个", "那個", "那个", "這種", "这种", "那種", "那种",
        "因為", "因为", "所以", "但是", "不過", "不过", "然後", "然后", "就是",
        "關於", "关于", "對於", "对于", "如果", "雖然", "虽然", "以及", "或者",
        "而且", "並且", "并且", "像是", "例如", "比如", "叫做", "變成", "变成",
        "的", "地", "得", "把", "被", "將", "将", "向", "從", "从", "在", "跟", "和", "與", "与"
    )

    private val DANGLING_EN_ENDINGS = setOf(
        "a", "an", "the", "to", "of", "in", "on", "at", "for", "with", "from",
        "and", "or", "but", "is", "are", "was", "were", "be", "that", "which",
        "this", "these", "those", "it's", "we're", "i'm", "let's", "into", "about"
    )

    fun decide(
        recentSegments: List<SegmentEntity>,
        newText: String,
        newStartMs: Long,
        newEndMs: Long
    ): MergeAction {
        val cleaned = newText.trim()
        if (cleaned.isEmpty() || recentSegments.isEmpty()) return MergeAction.Append

        val prev = recentSegments.last()
        val gapFromPrev = newStartMs - prev.endMs
        val normNew = normalizeForMatch(cleaned)
        val normPrev = normalizeForMatch(prev.text)

        if (normNew.isEmpty()) return MergeAction.Append

        // 1. Exact short duplicate echo within a short window
        if (normNew == normPrev && gapFromPrev in -500L..2_500L) {
            return MergeAction.IgnoreDuplicate
        }

        // 2. False-start / restart consolidation across up to 2 recent short fragments
        // Example: ["這個。", "是我星座。"] + "這個是我今天新做的一個app。"
        val restartAction = tryConsolidateRestart(recentSegments, cleaned, normNew, newStartMs, newEndMs)
        if (restartAction != null) return restartAction

        // 3. Incomplete dangling clause continuation with the immediately preceding segment
        if (gapFromPrev in -500L..MAX_MERGE_GAP_MS &&
            prev.text.length + cleaned.length <= MAX_MERGED_LENGTH &&
            looksIncomplete(prev.text)
        ) {
            val joined = joinClauses(prev.text, cleaned)
            return MergeAction.ReplaceAndAbsorb(
                keptSegment = prev,
                absorbedIds = emptyList(),
                mergedText = joined,
                mergedEndMs = newEndMs.coerceAtLeast(prev.endMs)
            )
        }

        return MergeAction.Append
    }

    private fun tryConsolidateRestart(
        recentSegments: List<SegmentEntity>,
        newText: String,
        normNew: String,
        newStartMs: Long,
        newEndMs: Long
    ): MergeAction.ReplaceAndAbsorb? {
        if (normNew.length < 6) return null

        val candidates = recentSegments.takeLast(3)
        // Find the earliest short fragment within the restart window that clearly restarted into `newText`
        var earliestAnchorIdx = -1
        for (i in candidates.indices) {
            val seg = candidates[i]
            val spanMs = newEndMs - seg.startMs
            if (spanMs > MAX_RESTART_WINDOW_MS) continue
            val normSeg = normalizeForMatch(seg.text)
            if (normSeg.length !in 2..12) continue
            if (normNew.length < normSeg.length + 3) continue

            // Strong restart signal: new sentence literally begins with the fragment's prefix
            // (e.g. "這個。" -> "這個是我今天新做的一個app。")
            val prefixMatchLen = minOf(normSeg.length, 4)
            val startsSame = normNew.startsWith(normSeg.substring(0, prefixMatchLen))
            if (startsSame) {
                earliestAnchorIdx = i
                break
            }
        }

        if (earliestAnchorIdx < 0) return null

        // Validate that every intervening segment between anchor and newText is also a short
        // fragment (so we never swallow an unrelated long finalized sentence).
        val toAbsorb = candidates.subList(earliestAnchorIdx, candidates.size)
        for (seg in toAbsorb) {
            val normSeg = normalizeForMatch(seg.text)
            if (normSeg.length > 12) return null
            val gap = newStartMs - seg.endMs
            if (gap > MAX_RESTART_WINDOW_MS) return null
            // Intermediate fragments should either match a prefix/opening bigram in newText or be tiny (<= 5 chars)
            if (seg !== toAbsorb.first() && normSeg.length > 5 && !sharesOpeningBigram(normSeg, normNew)) {
                return null
            }
        }

        val kept = toAbsorb.first()
        val absorbedIds = toAbsorb.drop(1).map { it.id }
        return MergeAction.ReplaceAndAbsorb(
            keptSegment = kept,
            absorbedIds = absorbedIds,
            mergedText = newText,
            mergedEndMs = newEndMs.coerceAtLeast(kept.endMs)
        )
    }

    private fun sharesOpeningBigram(fragment: String, target: String): Boolean {
        if (fragment.length < 2) return false
        val searchArea = target.take((target.length * 0.75).toInt().coerceAtLeast(6))
        val head = fragment.take(2)
        if (searchArea.contains(head)) return true
        // Also check any 2-char slice inside fragment's first 4 chars
        val maxStart = (fragment.length - 2).coerceAtMost(2)
        for (idx in 1..maxStart) {
            if (searchArea.contains(fragment.substring(idx, idx + 2))) return true
        }
        return false
    }

    private fun looksIncomplete(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false

        // Unclosed punctuation at end
        val lastChar = trimmed.last()
        if (lastChar == '，' || lastChar == ',' || lastChar == '、' || lastChar == '：' || lastChar == ':') {
            return true
        }

        // Only inspect trailing connector when sentence is fairly short (<= 20 chars)
        val withoutEndPunct = trimmed.trimEnd('。', '.', '，', ',', '、', '…', ' ')
        if (withoutEndPunct.length > 20) return false

        for (ending in DANGLING_ZH_ENDINGS) {
            if (withoutEndPunct.endsWith(ending)) return true
        }

        val lastWord = withoutEndPunct.substringAfterLast(' ').lowercase()
        if (lastWord.isNotEmpty() && lastWord in DANGLING_EN_ENDINGS) return true

        // No sentence-final punctuation at all on a short chunk
        if (lastChar !in charArrayOf('。', '！', '？', '.', '!', '?', '…') && withoutEndPunct.length <= 16) {
            return true
        }

        return false
    }

    private fun joinClauses(prev: String, next: String): String {
        val left = prev.trim().trimEnd('。', '.', ' ')
        val right = next.trim()
        if (left.isEmpty()) return right
        if (right.isEmpty()) return prev.trim()

        val lastLeft = left.last()
        val firstRight = right.first()
        val needsSpace = lastLeft.isLetterOrDigit() && lastLeft.code < 128 &&
            firstRight.isLetterOrDigit() && firstRight.code < 128
        return if (needsSpace) "$left $right" else "$left$right"
    }

    private fun normalizeForMatch(text: String): String {
        return PUNCT_STRIP_REGEX.replace(text, "").lowercase()
    }
}
