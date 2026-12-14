package com.example.ai

/**
 * Guards streaming LLM generation against runaway repetition loops and unbounded output length,
 * and redacts sensitive secrets from exported diagnostic/error logs.
 */
class RepetitionGuard(
    private val maxOutputChars: Int = 24_000,
    private val maxRepeatedConsecutiveLines: Int = 8,
    private val ngramLength: Int = 64,
    private val maxContiguousTailRepeats: Int = 5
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

        // 1. Consecutive identical non-trivial lines check (ignores short brackets & common 1-word closers)
        val lines = accumulatedText.lines()
        if (lines.size >= maxRepeatedConsecutiveLines) {
            var streak = 1
            var prev = ""
            for (raw in lines.takeLast(32)) {
                val trimmed = raw.trim()
                if (trimmed.length < 14 || trimmed == "</div>" || trimmed == "</li>" || trimmed == "</button>") {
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

        // 2. Contiguous back-to-back tail loop check across periods 32..160 chars (catches genuine
        //    LLM stuck token cycles without false-positiving on tilemaps, RTS units, or canvas loops)
        if (accumulatedText.length >= 32 * maxContiguousTailRepeats) {
            val tailWindow = accumulatedText.takeLast(160 * maxContiguousTailRepeats)
            for (period in 32..160) {
                if (tailWindow.length < period * maxContiguousTailRepeats) break
                val unitStart = tailWindow.length - period
                val nonWs = (unitStart until tailWindow.length).count { !tailWindow[it].isWhitespace() }
                if (nonWs < period / 3) continue
                var matchesAll = true
                for (rep in 1 until maxContiguousTailRepeats) {
                    val cmpStart = tailWindow.length - period * (rep + 1)
                    if (!tailWindow.regionMatches(cmpStart, tailWindow, unitStart, period)) {
                        matchesAll = false
                        break
                    }
                }
                if (matchesAll) {
                    return GuardVerdict(
                        shouldAbort = true,
                        reason = "Repetition loop detected in generated stream."
                    )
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
        private val closedThinkingRegex = Regex("""<(?:thought|\|thought\|)>[\s\S]*?</(?:thought|\|thought\|)>""", RegexOption.IGNORE_CASE)
        private val pipeThoughtRegex = Regex("""<\|thought\|>[\s\S]*?<\|end_of_thought\|>""", RegexOption.IGNORE_CASE)

        fun stripThinkingTags(text: String): String {
            if (!text.contains("thought>", ignoreCase = true)) return text
            return closedThinkingRegex.replace(pipeThoughtRegex.replace(text, ""), "").trimStart()
        }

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

/**
 * Conservative, code-aware token estimator and input-window fitter to prevent
 * LiteRT-LM `Input token ids are too long (>= 4096)` failures on Gemma 4 E4B
 * while maximizing available output tokens so full HTML5 code never truncates prematurely.
 */
object TokenBudget {
    const val DEFAULT_WINDOW_TOKENS = 4_096
    const val DEFAULT_RESERVED_OUTPUT_TOKENS = 1_280
    const val CODING_GENERATION_OUTPUT_TOKENS = 2_560
    const val CODING_REPAIR_OUTPUT_TOKENS = 1_536
    const val DEFAULT_SAFETY_MARGIN_TOKENS = 192
    const val SAFE_MAX_INPUT_TOKENS = 2_300
    const val STUDIO_CONTEXT_TOKEN_BUDGET = 1_600

    fun computeEffectiveInputLimit(
        contextWindowTokens: Int = DEFAULT_WINDOW_TOKENS,
        reservedOutputTokens: Int = DEFAULT_RESERVED_OUTPUT_TOKENS,
        safetyMarginTokens: Int = DEFAULT_SAFETY_MARGIN_TOKENS
    ): Int {
        val window = contextWindowTokens.coerceAtLeast(1024)
        val outputReserve = reservedOutputTokens.coerceIn(256, (window * 5) / 8)
        return (window - outputReserve - safetyMarginTokens).coerceAtLeast(512)
    }

    fun computeDynamicOutputBudget(
        contextWindowTokens: Int,
        estimatedUsedInputTokens: Int,
        requestedOutputTokens: Int,
        useCodingHeadroom: Boolean,
        safetyMarginTokens: Int = 96
    ): Int {
        val window = contextWindowTokens.coerceAtLeast(1024)
        val remaining = (window - estimatedUsedInputTokens - safetyMarginTokens).coerceAtLeast(384)
        val desiredFloor = if (useCodingHeadroom) {
            maxOf(requestedOutputTokens, 2_048)
        } else {
            requestedOutputTokens
        }
        return desiredFloor.coerceAtMost(minOf(remaining, (window * 3) / 4))
    }

    fun isContextOverflowError(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        val lower = message.lowercase()
        return (lower.contains("token") && (lower.contains("too long") || lower.contains("exceed") || lower.contains("maximum") || lower.contains("limit"))) ||
            lower.contains("kv cache") ||
            lower.contains("context length") ||
            lower.contains("status code: 3")
    }

    fun estimateTokens(text: String): Int {
        if (text.isEmpty()) return 0
        var tokens = 0f
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c.isDigit() -> {
                    val start = i
                    while (i < text.length && text[i].isDigit()) i++
                    val len = i - start
                    tokens += ((len + 1) / 2).coerceAtLeast(1)
                }
                c.isLetter() || c == '_' -> {
                    val start = i
                    var humps = 0
                    i++
                    while (i < text.length && (text[i].isLetterOrDigit() || text[i] == '_')) {
                        if ((text[i].isUpperCase() && text[i - 1].isLowerCase()) || text[i] == '_') {
                            humps++
                        }
                        i++
                    }
                    val len = i - start
                    tokens += (((len + 1) / 2.6f) + humps * 0.45f).coerceAtLeast(1f)
                }
                c == '\n' -> {
                    tokens += 0.85f
                    i++
                }
                c.isWhitespace() -> {
                    val start = i
                    while (i < text.length && text[i].isWhitespace() && text[i] != '\n') i++
                    val spaces = i - start
                    tokens += ((spaces + 1) / 2f).coerceAtLeast(0.55f)
                }
                else -> {
                    tokens += if (c.code > 127) 1.5f else 1.0f
                    i++
                }
            }
        }
        // Account for Gemma BPE fragmentation on syntax without inflating per-line measurements
        return (tokens * 1.18f).toInt().coerceAtLeast(1)
    }

    fun compactTextToTokenLimit(text: String, maxTokens: Int): String {
        if (maxTokens <= 32) return text.take(96)
        if (estimateTokens(text) <= maxTokens) return text
        val lines = text.lines()
        if (lines.size <= 4) {
            // Character-proportion trim for single massive lines
            val est = estimateTokens(text).coerceAtLeast(1)
            val targetChars = ((text.length.toLong() * maxTokens * 80L) / (est * 100L)).toInt().coerceAtLeast(96)
            val head = targetChars / 2
            val tail = targetChars - head
            return text.take(head) + "\n...[trimmed to fit token window]...\n" + text.takeLast(tail)
        }

        // Preserve top 55% of allowed tokens and bottom 40% (so Task + Prompt tail stay intact)
        val topBudget = (maxTokens * 55) / 100
        val bottomBudget = (maxTokens * 38) / 100

        val headLines = mutableListOf<String>()
        var headTok = 0
        for (line in lines) {
            val lt = estimateTokens(line) + 1
            if (headTok + lt > topBudget && headLines.isNotEmpty()) break
            headLines.add(line)
            headTok += lt
        }

        val tailLines = mutableListOf<String>()
        var tailTok = 0
        for (idx in lines.lastIndex downTo headLines.size) {
            val line = lines[idx]
            val lt = estimateTokens(line) + 1
            if (tailTok + lt > bottomBudget && tailLines.isNotEmpty()) break
            tailLines.add(0, line)
            tailTok += lt
        }

        val skippedCount = (lines.size - headLines.size - tailLines.size).coerceAtLeast(0)
        return if (skippedCount > 0) {
            (headLines + listOf("...[$skippedCount lines omitted to stay within model context window]...") + tailLines).joinToString("\n")
        } else {
            lines.joinToString("\n")
        }
    }

    data class FittedConversation(
        val systemInstruction: String,
        val historyMessages: List<Pair<String, String>>,
        val userPrompt: String,
        val estimatedInputTokens: Int,
        val wasTrimmed: Boolean
    )

    fun fitToWindow(
        systemInstruction: String,
        historyMessages: List<Pair<String, String>>,
        userPrompt: String,
        maxTotalInputTokens: Int = SAFE_MAX_INPUT_TOKENS,
        systemCapTokens: Int = (maxTotalInputTokens / 4).coerceIn(220, 720)
    ): FittedConversation {
        var trimmed = false
        val safeSystem = if (estimateTokens(systemInstruction) > systemCapTokens) {
            trimmed = true
            compactTextToTokenLimit(systemInstruction, systemCapTokens)
        } else {
            systemInstruction
        }
        val sysTokens = estimateTokens(safeSystem) + 32

        val promptCap = (maxTotalInputTokens - sysTokens).coerceAtLeast(320)
        val safeUserPrompt = if (estimateTokens(userPrompt) > promptCap) {
            trimmed = true
            compactTextToTokenLimit(userPrompt, promptCap)
        } else {
            userPrompt
        }
        val userTokens = estimateTokens(safeUserPrompt) + 24

        var remaining = (maxTotalInputTokens - sysTokens - userTokens).coerceAtLeast(0)
        val keptHistory = mutableListOf<Pair<String, String>>()
        for (turn in historyMessages.asReversed()) {
            val clean = turn.second.trim()
            if (clean.isEmpty()) continue
            val tTokens = estimateTokens(clean) + 12
            if (tTokens <= remaining) {
                keptHistory.add(0, turn.first to clean)
                remaining -= tTokens
            } else if (remaining >= 180 && keptHistory.isEmpty()) {
                val compacted = compactTextToTokenLimit(clean, remaining - 12)
                keptHistory.add(0, turn.first to compacted)
                remaining = 0
                trimmed = true
                break
            } else {
                trimmed = true
                break
            }
        }

        val totalEst = sysTokens + userTokens + keptHistory.sumOf { estimateTokens(it.second) + 12 }
        return FittedConversation(
            systemInstruction = safeSystem,
            historyMessages = keptHistory,
            userPrompt = safeUserPrompt,
            estimatedInputTokens = totalEst,
            wasTrimmed = trimmed
        )
    }
}

