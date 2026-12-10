package com.example.ai

/**
 * Guards streaming LLM generation against runaway repetition loops and unbounded output length,
 * and redacts sensitive secrets from exported diagnostic/error logs.
 */
class RepetitionGuard(
    private val maxOutputChars: Int = 14_000,
    private val maxRepeatedConsecutiveLines: Int = 4,
    private val ngramLength: Int = 48,
    private val maxNgramOccurrences: Int = 3
) {
    data class GuardVerdict(
        val shouldAbort: Boolean,
        val reason: String? = null
    )

    fun check(accumulatedText: String): GuardVerdict {
        if (accumulatedText.length >= maxOutputChars) {
            return GuardVerdict(
                shouldAbort = true,
                reason = "Generation limit reached ($maxOutputChars chars)."
            )
        }

        // 1. Consecutive identical non-empty lines check
        val lines = accumulatedText.lines()
        if (lines.size >= maxRepeatedConsecutiveLines) {
            var streak = 1
            var prev = ""
            for (raw in lines.takeLast(32)) {
                val trimmed = raw.trim()
                if (trimmed.length < 8) {
                    streak = 0
                    prev = ""
                    continue
                }
                if (trimmed == prev) {
                    streak++
                    if (streak >= maxRepeatedConsecutiveLines) {
                        return GuardVerdict(
                            shouldAbort = true,
                            reason = "Repetition loop detected (repeated line \"$trimmed\")."
                        )
                    }
                } else {
                    streak = 1
                    prev = trimmed
                }
            }
        }

        // 2. Rolling tail n-gram repetition check (catches intra-line token loops)
        if (accumulatedText.length >= ngramLength * maxNgramOccurrences) {
            val tail = accumulatedText.takeLast(ngramLength)
            if (tail.any { !it.isWhitespace() } && tail.trim().length >= ngramLength / 2) {
                val searchWindow = accumulatedText.takeLast(minOf(accumulatedText.length, 2400))
                var count = 0
                var idx = 0
                while (true) {
                    val found = searchWindow.indexOf(tail, startIndex = idx)
                    if (found < 0) break
                    count++
                    if (count >= maxNgramOccurrences) {
                        return GuardVerdict(
                            shouldAbort = true,
                            reason = "Repetition loop detected in generated stream."
                        )
                    }
                    idx = found + ngramLength
                }
            }
        }

        return GuardVerdict(shouldAbort = false)
    }

    companion object {
        private val secretRegexes = listOf(
            Regex("""sk-[A-Za-z0-9\-_]{16,}"""),
            Regex("""AIza[0-9A-Za-z\-_]{20,}"""),
            Regex("""(?i)(bearer\s+)[A-Za-z0-9\-_.=]{16,}"""),
            Regex("""(?i)(password|passcode|api[_-]?key|secret[_-]?key)\s*[:=]\s*["']?[^\s"']{4,}["']?""")
        )

        fun redactSecrets(text: String): String {
            var clean = text
            for (regex in secretRegexes) {
                clean = regex.replace(clean) { mr ->
                    if (mr.groupValues.size > 1 && mr.groupValues[1].isNotEmpty()) {
                        "${mr.groupValues[1]}[REDACTED]"
                    } else {
                        "[REDACTED]"
                    }
                }
            }
            return clean
        }
    }
}
