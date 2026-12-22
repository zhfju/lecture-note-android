package com.lecturenote.app.local

/**
 * General-purpose post-processing guard for on-device ASR outputs:
 * 1. Truncates spelled-letter hallucination storms (e.g. "H. O. M. E. M. E. N. T. ...").
 * 2. Truncates / collapses consecutive n-gram and character repetition loops.
 * 3. Strips pure-noise / punctuation-only artifacts.
 * 4. Classifies whether a sentence genuinely needs LLM translation vs direct OpenCC conversion.
 */
object AsrTextSanitizer {

    // 6+ consecutive single ASCII letters separated by "." and/or whitespace
    // e.g. "H. O. M. E. M. E. N. T." or "A B C D E F G"
    private val SPELLED_STORM_REGEX = Regex("""(?<![A-Za-z])(?:[A-Za-z]\.?\s+){5,}[A-Za-z]\.?(?![A-Za-z])""")

    // Single ASCII letter dotted chain without spaces, e.g. "O.F.T.H.E.S.T.A.T."
    private val DOTTED_STORM_REGEX = Regex("""(?<![A-Za-z])(?:[A-Za-z]\.){6,}""")

    // Consecutive identical character/CJK runs of 4+ identical chars (excluding ellipsis / dashes)
    private val CHAR_LOOP_REGEX = Regex("""([^\s.。…\-_—=])\1{3,}""")

    // Short foreign scripts that definitely warrant MT translation
    private val OTHER_FOREIGN_SCRIPT_REGEX = Regex("""[\u3040-\u30FF\uAC00-\uD7AF\u0400-\u04FF\u0600-\u06FF\u0E00-\u0E7F]""")

    private val LATIN_WORD_REGEX = Regex("""[A-Za-z]{2,}""")
    private val CJK_CHAR_REGEX = Regex("""[\u4E00-\u9FFF]""")
    private val MEANINGFUL_CHAR_REGEX = Regex("""[\p{L}\p{N}]""")
    private val REDUPLICABLE_CHARS = setOf('哈', '呵', '嗯', '想', '看', '說', '说', '試', '试', '聽', '听', '謝', '谢', '好', '對', '对')

    fun sanitize(raw: String): String {
        var text = raw
            .replace('\u00A0', ' ')
            .replace(Regex("""[ \t]+"""), " ")
            .trim()
        if (text.isEmpty()) return ""

        // 1. Cut spelled-letter hallucination storms while preserving valid text before them
        text = truncateAtFirstMatch(text, SPELLED_STORM_REGEX)
        text = truncateAtFirstMatch(text, DOTTED_STORM_REGEX)

        // 2. Collapse / truncate consecutive token n-gram repetition loops
        text = collapseRepeatedWordNgrams(text)

        // 3. Collapse repeated CJK / Latin multi-char phrase loops (e.g. "謝謝謝謝謝謝", "的吧的吧的吧的吧")
        text = collapseRepeatedSubstrings(text)
        text = CHAR_LOOP_REGEX.replace(text) { m ->
            val ch = m.groupValues[1]
            // Preserve natural Chinese reduplication (e.g. "想想", "看看", "試試", "謝謝") while cutting loops
            if (ch.length == 1 && ch[0] in REDUPLICABLE_CHARS) ch + ch else ch
        }

        // 4. Clean dangling punctuation left behind after truncation
        text = text
            .replace(Regex("""\s+([,，.。!！?？;；:：、])"""), "$1")
            .replace(Regex("""[ \t]+"""), " ")
            .trim()

        // Strip trailing orphaned hyphen / comma / dot pairs from cut loops
        text = text.trimEnd(',', '，', ';', '；', '、', '-', '—', ' ')

        if (!MEANINGFUL_CHAR_REGEX.containsMatchIn(text)) {
            return ""
        }
        return text
    }

    /**
     * Returns true if text contains genuine non-Chinese foreign language content that
     * warrants running the 1.8B Hy-MT3 translation model. Pure Chinese sentences (or Chinese
     * with a single short tech term like "app", "API", "MT") return false so they can be
     * converted cleanly via OpenCC with zero latency and zero paraphrasing distortion.
     */
    fun needsTranslation(text: String): Boolean {
        if (text.isBlank()) return false
        if (OTHER_FOREIGN_SCRIPT_REGEX.containsMatchIn(text)) return true

        val latinWords = LATIN_WORD_REGEX.findAll(text).map { it.value }.toList()
        if (latinWords.isEmpty()) return false

        val cjkCount = CJK_CHAR_REGEX.findAll(text).count()
        // Pure or mostly non-CJK utterance -> definitely translate
        if (cjkCount == 0) return true

        // Multiple English words mixed in -> likely an English clause worth translating
        if (latinWords.size >= 2) return true

        // Single Latin word mixed into a Chinese sentence:
        // keep short acronyms/everyday loanwords (e.g. "app", "MT", "API", "CPU", "VAD", "OK") as-is;
        // translate longer standalone English words (e.g. "panel", "latency", "framework").
        val single = latinWords.first()
        val isAllCapsAcronym = single.length <= 5 && single.all { it.isUpperCase() }
        if (isAllCapsAcronym) return false

        return single.length >= 4
    }

    /**
     * Detects whether a candidate refinement introduced hallucinated looping or degenerated badly.
     */
    fun isLoopingOrCorrupted(raw: String): Boolean {
        if (SPELLED_STORM_REGEX.containsMatchIn(raw)) return true
        if (DOTTED_STORM_REGEX.containsMatchIn(raw)) return true
        if (sanitize(raw).length < raw.trim().length * 0.6) return true
        return false
    }

    private fun truncateAtFirstMatch(input: String, regex: Regex): String {
        val match = regex.find(input) ?: return input
        return input.substring(0, match.range.first).trim()
    }

    private fun collapseRepeatedWordNgrams(input: String): String {
        val tokens = input.split(" ").filter { it.isNotEmpty() }
        if (tokens.size < 4) return input

        // Check n-gram sizes 1..8 for 3+ consecutive repeats (or 4+ for 1-token repeats)
        for (n in 1..8) {
            if (tokens.size < n * 3) continue
            var i = 0
            while (i + n * 3 <= tokens.size) {
                val threshold = if (n == 1) 4 else 3
                var repeats = 1
                while (i + (repeats + 1) * n <= tokens.size) {
                    var matches = true
                    for (k in 0 until n) {
                        if (!tokens[i + k].equals(tokens[i + repeats * n + k], ignoreCase = true)) {
                            matches = false
                            break
                        }
                    }
                    if (!matches) break
                    repeats++
                }
                if (repeats >= threshold) {
                    // Truncate the runaway loop tail cleanly (keep one copy for clarity)
                    return tokens.subList(0, i + n).joinToString(" ")
                }
                i++
            }
        }
        return input
    }

    private fun collapseRepeatedSubstrings(input: String): String {
        if (input.length < 8) return input
        var text = input
        // Look for any 2..14 char substring repeated 3+ times back-to-back
        for (len in 2..14) {
            if (text.length < len * 3) continue
            var i = 0
            while (i + len * 3 <= text.length) {
                val pattern = text.substring(i, i + len)
                if (pattern.isBlank() || pattern.all { !it.isLetterOrDigit() }) {
                    i++
                    continue
                }
                var count = 1
                while (i + (count + 1) * len <= text.length &&
                    text.substring(i + count * len, i + (count + 1) * len) == pattern
                ) {
                    count++
                }
                if (count >= 3) {
                    // Keep just one instance and drop the runaway repeat loop
                    text = text.substring(0, i + len) + text.substring(i + count * len)
                    continue
                }
                i++
            }
        }
        return text
    }
}
