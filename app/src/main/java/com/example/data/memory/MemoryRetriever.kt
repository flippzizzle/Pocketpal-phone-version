package com.example.data.memory

import com.example.data.db.MemoryCategory
import com.example.data.db.MemoryEntry
import com.example.data.db.MemorySourceType
import kotlin.math.ln

data class ScoredMemory(
    val entry: MemoryEntry,
    val score: Double,
    val matchedTerms: List<String>
)

data class RetrievedContext(
    val selectedMemories: List<ScoredMemory>,
    val formattedBlock: String,
    val totalActiveMemories: Int
)

/**
 * Genuine keyword + entity + importance + recency + pin RAG retriever.
 * Never dumps the entire memory database into a prompt; respects strict character budgets.
 */
class MemoryRetriever(private val repository: MemoryRepository) {

    private val stopWords = setOf(
        "a", "an", "the", "is", "are", "was", "were", "am", "be", "been", "being",
        "what", "which", "who", "whom", "where", "when", "why", "how",
        "do", "does", "did", "can", "could", "should", "would", "will",
        "i", "you", "he", "she", "it", "we", "they", "me", "him", "her", "us", "them",
        "my", "your", "our", "their", "this", "that", "these", "those",
        "in", "on", "at", "to", "for", "of", "with", "from", "by", "about", "as",
        "and", "or", "but", "if", "so", "than", "then", "also", "just", "very",
        "mean", "tell", "say", "know", "found", "have", "has", "had", "many", "much"
    )

    suspend fun retrieveForQuery(
        query: String,
        maxResults: Int = 6,
        maxCharsBudget: Int = 2200,
        recordAccess: Boolean = true
    ): RetrievedContext {
        val activeMemories = repository.getActiveMemories()
        if (activeMemories.isEmpty()) {
            return RetrievedContext(emptyList(), "", 0)
        }

        val queryTerms = extractQueryTerms(query)
        val now = System.currentTimeMillis()

        val scored = activeMemories.mapNotNull { entry ->
            val titleTokens = tokenize(entry.title)
            val tagTokens = tokenize(entry.tags)
            val contentTokens = tokenize(entry.content)
            val allEntryTokens = titleTokens + tagTokens + contentTokens

            val matched = mutableListOf<String>()
            var relevance = 0.0

            for (term in queryTerms) {
                val normTerm = MemoryRepository.normalizeToken(term)
                val inTitle = titleTokens.any { it == term || it == normTerm }
                val inTags = tagTokens.any { it == term || it == normTerm }
                val inContent = contentTokens.any { it == term || it == normTerm } ||
                    entry.content.contains(term, ignoreCase = true)

                if (inTitle) {
                    relevance += 4.5
                    matched.add(term)
                } else if (inTags) {
                    relevance += 3.5
                    matched.add(term)
                } else if (inContent) {
                    relevance += 2.2
                    matched.add(term)
                }
            }

            // Include pinned instructions/behavioral preferences even with moderate/low keyword overlap
            val isCoreDirective = entry.isPinned && (
                entry.category == MemoryCategory.INSTRUCTION.name ||
                    entry.category == MemoryCategory.BEHAVIORAL_PREFERENCE.name
                )

            if (relevance <= 0.0 && !isCoreDirective) {
                return@mapNotNull null
            }

            // Boost corrections so updated facts win cleanly over stale guesses
            if (entry.category == MemoryCategory.CORRECTION.name && relevance > 0.0) {
                relevance += 2.0
            }

            // Importance & pin & recency weighting
            val importanceBoost = entry.importance * 0.45
            val pinBoost = if (entry.isPinned) 1.5 else 0.0
            val ageHours = ((now - entry.updatedAt).coerceAtLeast(0L)) / (1000.0 * 60.0 * 60.0)
            val recencyBoost = 1.2 / (1.0 + ln(1.0 + ageHours / 24.0))
            val freqBoost = ln(1.0 + entry.retrievalCount) * 0.25

            val totalScore = relevance + importanceBoost + pinBoost + recencyBoost + freqBoost
            ScoredMemory(entry, totalScore, matched.distinct())
        }
            .sortedByDescending { it.score }
            .take(maxResults)

        if (scored.isEmpty()) {
            return RetrievedContext(emptyList(), "", activeMemories.size)
        }

        // Assemble budgeted memory block
        val selected = mutableListOf<ScoredMemory>()
        val sb = StringBuilder()
        sb.appendLine("[PERMANENT MEMORY CONTEXT — Verified Local Records]")
        for (item in scored) {
            val sourceTag = runCatching { MemorySourceType.valueOf(item.entry.sourceType).label }
                .getOrDefault(item.entry.sourceType)
            val line = "- [${item.entry.category} | $sourceTag] ${item.entry.title}: ${item.entry.content}\n"
            if (sb.length + line.length > maxCharsBudget && selected.isNotEmpty()) {
                break
            }
            sb.append(line)
            selected.add(item)
        }
        sb.appendLine("[END MEMORY CONTEXT]")

        if (recordAccess && selected.isNotEmpty()) {
            repository.recordRetrieval(selected.map { it.entry.id })
        }

        return RetrievedContext(
            selectedMemories = selected,
            formattedBlock = sb.toString().trim(),
            totalActiveMemories = activeMemories.size
        )
    }

    private fun extractQueryTerms(query: String): List<String> {
        return query.lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 2 && it !in stopWords }
            .distinct()
    }

    private fun tokenize(text: String): List<String> {
        return text.lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 2 }
            .map { MemoryRepository.normalizeToken(it) }
    }
}
