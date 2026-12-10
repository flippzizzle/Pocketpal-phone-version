package com.example.data.memory

import com.example.data.db.MemoryCategory
import com.example.data.db.MemoryDao
import com.example.data.db.MemoryEntry
import com.example.data.db.MemorySourceType
import com.example.data.db.VerificationStatus
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray
import org.json.JSONObject

data class ConflictCandidate(
    val existing: MemoryEntry,
    val similarityScore: Float,
    val reason: String
)

data class MemorySaveResult(
    val savedId: Long,
    val supersededId: Long? = null,
    val potentialConflicts: List<ConflictCandidate> = emptyList()
)

class MemoryRepository(private val memoryDao: MemoryDao) {

    val allMemories: Flow<List<MemoryEntry>> = memoryDao.observeAllMemories()
    val activeMemoryCount: Flow<Int> = memoryDao.observeActiveCount()
    val correctionCount: Flow<Int> = memoryDao.observeCorrectionCount()

    suspend fun getActiveMemories(): List<MemoryEntry> = memoryDao.getActiveMemories()

    suspend fun getById(id: Long): MemoryEntry? = memoryDao.getById(id)

    suspend fun getByIds(ids: List<Long>): List<MemoryEntry> =
        if (ids.isEmpty()) emptyList() else memoryDao.getByIds(ids)

    suspend fun findPotentialConflicts(title: String, content: String, excludeId: Long? = null): List<ConflictCandidate> {
        val active = memoryDao.getActiveMemories().filter { it.id != excludeId }
        val newTokens = tokenizeForComparison("$title $content")
        if (newTokens.isEmpty()) return emptyList()

        return active.mapNotNull { existing ->
            val oldTokens = tokenizeForComparison("${existing.title} ${existing.content}")
            if (oldTokens.isEmpty()) return@mapNotNull null
            val intersection = newTokens.intersect(oldTokens)
            val union = newTokens.union(oldTokens)
            val jaccard = intersection.size.toFloat() / union.size.toFloat()
            val titleMatch = existing.title.equals(title.trim(), ignoreCase = true)
            val subjectOverlap = intersection.any { it.length >= 4 }

            when {
                titleMatch -> ConflictCandidate(existing, 1.0f, "Same title '${existing.title}'")
                jaccard >= 0.42f && subjectOverlap -> ConflictCandidate(existing, jaccard, "High topic overlap (${(jaccard * 100).toInt()}%)")
                else -> null
            }
        }.sortedByDescending { it.similarityScore }.take(3)
    }

    suspend fun saveMemory(
        title: String,
        content: String,
        category: MemoryCategory = MemoryCategory.TAUGHT_FACT,
        tags: String = "",
        sourceType: MemorySourceType = MemorySourceType.USER_SUPPLIED,
        verificationStatus: VerificationStatus = VerificationStatus.USER_CONFIRMED,
        citationUrl: String = "",
        importance: Int = 3,
        isPinned: Boolean = false,
        supersedeExistingId: Long? = null
    ): MemorySaveResult {
        val now = System.currentTimeMillis()
        val cleanTitle = title.trim().ifEmpty { content.trim().take(48) }
        val cleanContent = content.trim()

        if (supersedeExistingId != null) {
            val old = memoryDao.getById(supersedeExistingId)
            val updatedHistory = appendRevision(
                old?.revisionHistoryJson ?: "[]",
                oldContent = old?.content ?: "",
                newContent = cleanContent,
                timestamp = now,
                reason = "Superseded with updated information"
            )
            val newEntry = MemoryEntry(
                title = cleanTitle,
                content = cleanContent,
                category = category.name,
                tags = tags.trim(),
                sourceType = sourceType.name,
                verificationStatus = verificationStatus.name,
                citationUrl = citationUrl.trim(),
                importance = importance.coerceIn(1, 5),
                createdAt = now,
                updatedAt = now,
                revisionHistoryJson = updatedHistory,
                isPinned = isPinned || (old?.isPinned == true)
            )
            val newId = memoryDao.supersedeMemory(supersedeExistingId, newEntry)
            return MemorySaveResult(savedId = newId, supersededId = supersedeExistingId)
        }

        val entry = MemoryEntry(
            title = cleanTitle,
            content = cleanContent,
            category = category.name,
            tags = tags.trim(),
            sourceType = sourceType.name,
            verificationStatus = verificationStatus.name,
            citationUrl = citationUrl.trim(),
            importance = importance.coerceIn(1, 5),
            createdAt = now,
            updatedAt = now,
            revisionHistoryJson = appendRevision("[]", "", cleanContent, now, "Created"),
            isPinned = isPinned
        )
        val id = memoryDao.insert(entry)
        return MemorySaveResult(savedId = id)
    }

    suspend fun updateMemory(existing: MemoryEntry, newTitle: String, newContent: String, newCategory: String, newTags: String, newImportance: Int, newPinned: Boolean) {
        val now = System.currentTimeMillis()
        val history = if (existing.content != newContent.trim()) {
            appendRevision(existing.revisionHistoryJson, existing.content, newContent.trim(), now, "Manual edit")
        } else {
            existing.revisionHistoryJson
        }
        memoryDao.update(
            existing.copy(
                title = newTitle.trim(),
                content = newContent.trim(),
                category = newCategory,
                tags = newTags.trim(),
                importance = newImportance.coerceIn(1, 5),
                isPinned = newPinned,
                updatedAt = now,
                revisionHistoryJson = history
            )
        )
    }

    suspend fun togglePin(entry: MemoryEntry) {
        memoryDao.update(entry.copy(isPinned = !entry.isPinned, updatedAt = System.currentTimeMillis()))
    }

    suspend fun deleteMemory(id: Long) {
        memoryDao.deleteById(id)
    }

    suspend fun mergeMemories(primary: MemoryEntry, secondary: MemoryEntry) {
        val now = System.currentTimeMillis()
        val mergedContent = buildString {
            append(primary.content.trim())
            if (!primary.content.contains(secondary.content.trim(), ignoreCase = true)) {
                append("\n• ")
                append(secondary.content.trim())
            }
        }
        val mergedTags = (primary.tags.split(",") + secondary.tags.split(","))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(", ")

        val history = appendRevision(
            primary.revisionHistoryJson,
            primary.content,
            mergedContent,
            now,
            "Merged with memory #${secondary.id} (${secondary.title})"
        )
        memoryDao.update(
            primary.copy(
                content = mergedContent,
                tags = mergedTags,
                importance = maxOf(primary.importance, secondary.importance),
                isPinned = primary.isPinned || secondary.isPinned,
                updatedAt = now,
                revisionHistoryJson = history
            )
        )
        memoryDao.update(
            secondary.copy(
                supersededById = primary.id,
                verificationStatus = VerificationStatus.SUPERSEDED.name,
                updatedAt = now
            )
        )
    }

    suspend fun recordRetrieval(ids: List<Long>) {
        if (ids.isNotEmpty()) {
            memoryDao.recordAccess(ids, System.currentTimeMillis())
        }
    }

    suspend fun getAllMemoriesOnce(): List<MemoryEntry> = memoryDao.getAllMemoriesOnce()

    suspend fun importMemoriesIfNotDuplicate(entries: List<MemoryEntry>): Int {
        val existing = memoryDao.getAllMemoriesOnce()
        val existingSignatures = existing.map {
            "${it.title.lowercase().trim()}|${it.content.lowercase().trim()}"
        }.toSet()
        var imported = 0
        for (entry in entries) {
            val sig = "${entry.title.lowercase().trim()}|${entry.content.lowercase().trim()}"
            if (sig !in existingSignatures) {
                memoryDao.insert(entry.copy(id = 0))
                imported++
            }
        }
        return imported
    }

    private fun appendRevision(
        currentJson: String,
        oldContent: String,
        newContent: String,
        timestamp: Long,
        reason: String
    ): String {
        val array = runCatching { JSONArray(currentJson) }.getOrElse { JSONArray() }
        val obj = JSONObject().apply {
            put("timestamp", timestamp)
            put("reason", reason)
            put("previous", oldContent)
            put("updated", newContent)
        }
        array.put(obj)
        return array.toString()
    }

    private fun tokenizeForComparison(text: String): Set<String> {
        val stopWords = setOf(
            "the", "a", "an", "is", "are", "was", "were", "be", "to", "of", "and",
            "in", "that", "it", "for", "on", "with", "as", "at", "by", "this", "my", "they"
        )
        return text.lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 2 && it !in stopWords }
            .map { normalizeToken(it) }
            .toSet()
    }

    companion object {
        fun normalizeToken(token: String): String {
            return when {
                token.endsWith("ies") && token.length > 4 -> token.dropLast(3) + "y"
                token.endsWith("s") && token.length > 3 && !token.endsWith("ss") -> token.dropLast(1)
                else -> token
            }
        }
    }
}
