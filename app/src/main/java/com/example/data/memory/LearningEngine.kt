package com.example.data.memory

import com.example.data.db.MemoryCategory
import com.example.data.db.MemoryEntry
import com.example.data.db.MemorySourceType
import com.example.data.db.VerificationStatus

data class ProposedLearning(
    val title: String,
    val content: String,
    val category: MemoryCategory,
    val sourceType: MemorySourceType,
    val tags: String,
    val importance: Int,
    val isCorrection: Boolean,
    val conflictingMemory: MemoryEntry? = null
)

sealed class LearningActionResult {
    data object None : LearningActionResult()
    data class BlockedSensitive(val reason: String) : LearningActionResult()
    data class ForgetMatch(val matchingMemories: List<MemoryEntry>) : LearningActionResult()
    data class Candidate(val proposal: ProposedLearning) : LearningActionResult()
}

/**
 * Analyzes user messages for durable preferences, explicit remember/forget commands,
 * fictional world facts, and corrections while blocking sensitive secrets/credentials.
 */
class LearningEngine(private val repository: MemoryRepository) {

    private val sensitivePatterns = listOf(
        Regex("""\b(password|passcode|pin\s+code|secret\s+key|api\s*key|token|credit\s*card|ssn|social\s+security)\b""", RegexOption.IGNORE_CASE),
        Regex("""sk-[A-Za-z0-9]{16,}"""),
        Regex("""AIza[0-9A-Za-z\-_]{20,}""")
    )

    private val rememberPrefixRegex = Regex(
        """^(?:please\s+)?(?:remember(?:\s+that)?|teach\s*(?:you)?\s*:?|save\s+(?:this|that)\s*:?|learn(?:\s+that)?\s*:?)\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )

    private val forgetPrefixRegex = Regex(
        """^(?:please\s+)?forget(?:\s+about|\s+that)?\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )

    private val correctionPrefixRegex = Regex(
        """^(?:actually[,\s]+|correction[:\s]+|no[,\s]+|update[:\s]+|wait[,\s]+)(.+)$""",
        RegexOption.IGNORE_CASE
    )

    private val insteadOfRegex = Regex(
        """(.+?)\s+instead\s+of\s+(.+)""",
        RegexOption.IGNORE_CASE
    )

    private val preferenceRegex = Regex(
        """^my\s+(favorite|favourite|preferred|best)\s+([a-z0-9\s]{2,25})\s+(?:is|are)\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )

    suspend fun analyzeUserMessage(message: String): LearningActionResult {
        val trimmed = message.trim()
        if (trimmed.length < 8) return LearningActionResult.None

        // Never auto-save passwords, credentials, or API keys
        if (sensitivePatterns.any { it.containsMatchIn(trimmed) }) {
            return LearningActionResult.BlockedSensitive(
                "Skipped learning because the message appears to contain credentials or sensitive secrets."
            )
        }

        // Explicit forget command
        forgetPrefixRegex.matchEntire(trimmed)?.let { match ->
            val target = match.groupValues[1].trim()
            val conflicts = repository.findPotentialConflicts(target, target)
            if (conflicts.isNotEmpty()) {
                return LearningActionResult.ForgetMatch(conflicts.map { it.existing })
            }
            return LearningActionResult.None
        }

        // Ignore pure questions unless prefixed with explicit remember/teach
        val isQuestion = trimmed.endsWith("?") && !rememberPrefixRegex.matches(trimmed)
        if (isQuestion) return LearningActionResult.None

        // 1. Explicit "Remember that..." or "Teach: ..."
        rememberPrefixRegex.matchEntire(trimmed)?.let { match ->
            val body = match.groupValues[1].trim()
            return buildCandidate(body, isExplicitCorrection = false, explicitHighImportance = true)
        }

        // 2. Corrections ("Actually, Moonhaven is the old capital..." or "... eight legs instead of six")
        val correctionMatch = correctionPrefixRegex.matchEntire(trimmed)
        val insteadMatch = insteadOfRegex.find(trimmed)
        if (correctionMatch != null || insteadMatch != null || trimmed.contains("new capital", ignoreCase = true)) {
            val body = correctionMatch?.groupValues?.get(1)?.trim() ?: trimmed
            return buildCandidate(body, isExplicitCorrection = true, explicitHighImportance = true)
        }

        // 3. Personal preferences ("My favorite dinosaur is a Spinosaurus")
        preferenceRegex.matchEntire(trimmed)?.let { match ->
            val topic = match.groupValues[2].trim()
            val value = match.groupValues[3].trim().trimEnd('.')
            val title = "Favorite $topic"
            val content = "User's favorite $topic is $value."
            val conflicts = repository.findPotentialConflicts(title, content)
            return LearningActionResult.Candidate(
                ProposedLearning(
                    title = title,
                    content = content,
                    category = MemoryCategory.PERSONAL_PREFERENCE,
                    sourceType = MemorySourceType.USER_SUPPLIED,
                    tags = topic.lowercase(),
                    importance = 4,
                    isCorrection = false,
                    conflictingMemory = conflicts.firstOrNull()?.existing
                )
            )
        }

        return LearningActionResult.None
    }

    private suspend fun buildCandidate(
        body: String,
        isExplicitCorrection: Boolean,
        explicitHighImportance: Boolean
    ): LearningActionResult {
        val isFictional = body.contains("fictional", ignoreCase = true) ||
            body.contains("kingdom", ignoreCase = true) ||
            body.contains("zibble", ignoreCase = true) ||
            body.contains("dragon", ignoreCase = true)

        val category = when {
            isExplicitCorrection -> MemoryCategory.CORRECTION
            else -> MemoryCategory.TAUGHT_FACT
        }
        val sourceType = if (isFictional) MemorySourceType.FICTIONAL else MemorySourceType.USER_SUPPLIED
        val title = deriveTitle(body)
        val tags = deriveTags(body)
        val conflicts = repository.findPotentialConflicts(title, body)

        return LearningActionResult.Candidate(
            ProposedLearning(
                title = title,
                content = body,
                category = category,
                sourceType = sourceType,
                tags = tags,
                importance = if (explicitHighImportance) 4 else 3,
                isCorrection = isExplicitCorrection,
                conflictingMemory = conflicts.firstOrNull()?.existing
            )
        )
    }

    suspend fun commitProposal(proposal: ProposedLearning, supersedeConflict: Boolean): MemorySaveResult {
        val supersedeId = if (supersedeConflict) proposal.conflictingMemory?.id else null
        return repository.saveMemory(
            title = proposal.title,
            content = proposal.content,
            category = proposal.category,
            tags = proposal.tags,
            sourceType = proposal.sourceType,
            verificationStatus = VerificationStatus.USER_CONFIRMED,
            importance = proposal.importance,
            supersedeExistingId = supersedeId
        )
    }

    private fun deriveTitle(body: String): String {
        val words = body.split(Regex("\\s+")).take(6).joinToString(" ")
        return words.trimEnd('.', ',', ':', ';').take(44)
    }

    private fun deriveTags(body: String): String {
        val stop = setOf("that", "this", "with", "from", "they", "have", "instead", "actually", "when", "their", "them")
        return body.lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 4 && it !in stop }
            .distinct()
            .take(5)
            .joinToString(", ")
    }
}
