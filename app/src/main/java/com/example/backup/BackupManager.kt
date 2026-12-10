package com.example.backup

import android.content.Context
import android.net.Uri
import com.example.data.db.ChatDao
import com.example.data.db.LessonEntity
import com.example.data.db.MemoryEntry
import com.example.data.db.TrainingDao
import com.example.data.memory.MemoryRepository
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class BackupImportSummary(
    val importedMemories: Int,
    val importedLessons: Int,
    val checksumVerified: Boolean
)

class BackupManager(
    private val context: Context,
    private val memoryRepository: MemoryRepository,
    private val chatDao: ChatDao,
    private val trainingDao: TrainingDao
) {
    suspend fun exportFullBackupJson(): String = withContext(Dispatchers.IO) {
        val memories = memoryRepository.getAllMemoriesOnce()
        val lessons = trainingDao.getLessonsOnce()

        val memArray = JSONArray()
        for (m in memories) {
            memArray.put(
                JSONObject().apply {
                    put("title", m.title)
                    put("content", m.content)
                    put("category", m.category)
                    put("tags", m.tags)
                    put("sourceType", m.sourceType)
                    put("verificationStatus", m.verificationStatus)
                    put("citationUrl", m.citationUrl)
                    put("importance", m.importance)
                    put("isPinned", m.isPinned)
                    put("createdAt", m.createdAt)
                    put("updatedAt", m.updatedAt)
                    put("revisionHistoryJson", m.revisionHistoryJson)
                }
            )
        }

        val lessonArray = JSONArray()
        for (l in lessons) {
            lessonArray.put(
                JSONObject().apply {
                    put("title", l.title)
                    put("subject", l.subject)
                    put("information", l.information)
                    put("examples", l.examples)
                    put("relatedConcepts", l.relatedConcepts)
                    put("question", l.question)
                    put("expectedAnswer", l.expectedAnswer)
                    put("createdAt", l.createdAt)
                }
            )
        }

        val payload = JSONObject().apply {
            put("app", "PocketPal")
            put("schemaVersion", 1)
            put("exportedAt", System.currentTimeMillis())
            put("memories", memArray)
            put("lessons", lessonArray)
        }
        val payloadStr = payload.toString()
        val checksum = sha256(payloadStr)

        JSONObject().apply {
            put("checksumSha256", checksum)
            put("payload", payload)
        }.toString(2)
    }

    suspend fun exportMemoriesMarkdown(): String = withContext(Dispatchers.IO) {
        val memories = memoryRepository.getAllMemoriesOnce()
        buildString {
            appendLine("# PocketPal Permanent Memory Export")
            appendLine("Total entries: ${memories.size}")
            appendLine()
            for (m in memories) {
                val status = if (m.supersededById != null) "SUPERSEDED" else "ACTIVE"
                appendLine("## ${m.title} [$status]")
                appendLine("- Category: ${m.category} | Source: ${m.sourceType} | Importance: ${m.importance}/5")
                if (m.tags.isNotBlank()) appendLine("- Tags: ${m.tags}")
                if (m.citationUrl.isNotBlank()) appendLine("- Citation: ${m.citationUrl}")
                appendLine()
                appendLine(m.content)
                appendLine()
            }
        }
    }

    suspend fun writeToUri(uri: Uri, content: String): Result<Unit> = writeBytesToUri(uri, content.toByteArray(Charsets.UTF_8))

    suspend fun writeBytesToUri(uri: Uri, bytes: ByteArray): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(bytes)
                out.flush()
            } ?: error("Unable to open output stream for selected file.")
            Unit
        }
    }

    suspend fun importBackupFromUri(
        uri: Uri,
        restoreMemories: Boolean = true,
        restoreLessons: Boolean = true
    ): Result<BackupImportSummary> = withContext(Dispatchers.IO) {
        runCatching {
            val raw = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                ?: error("Unable to read backup file.")
            importBackupFromJsonString(raw, restoreMemories, restoreLessons)
        }
    }

    suspend fun importBackupFromJsonString(
        rawJson: String,
        restoreMemories: Boolean = true,
        restoreLessons: Boolean = true
    ): BackupImportSummary {
        val root = JSONObject(rawJson)
        val expectedChecksum = root.optString("checksumSha256", "")
        val payload = root.optJSONObject("payload") ?: root
        val checksumVerified = expectedChecksum.isNotEmpty() && sha256(payload.toString()) == expectedChecksum

        var importedMemories = 0
        if (restoreMemories) {
            val arr = payload.optJSONArray("memories") ?: JSONArray()
            val list = mutableListOf<MemoryEntry>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    MemoryEntry(
                        title = o.optString("title"),
                        content = o.optString("content"),
                        category = o.optString("category", "TAUGHT_FACT"),
                        tags = o.optString("tags", ""),
                        sourceType = o.optString("sourceType", "USER_SUPPLIED"),
                        verificationStatus = o.optString("verificationStatus", "USER_CONFIRMED"),
                        citationUrl = o.optString("citationUrl", ""),
                        importance = o.optInt("importance", 3).coerceIn(1, 5),
                        isPinned = o.optBoolean("isPinned", false),
                        createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                        updatedAt = o.optLong("updatedAt", System.currentTimeMillis()),
                        revisionHistoryJson = o.optString("revisionHistoryJson", "[]")
                    )
                )
            }
            importedMemories = memoryRepository.importMemoriesIfNotDuplicate(list)
        }

        var importedLessons = 0
        if (restoreLessons) {
            val arr = payload.optJSONArray("lessons") ?: JSONArray()
            val existingTitles = trainingDao.getLessonsOnce().map { it.title.lowercase() }.toSet()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val title = o.optString("title")
                if (title.isNotBlank() && title.lowercase() !in existingTitles) {
                    trainingDao.insertLesson(
                        LessonEntity(
                            title = title,
                            subject = o.optString("subject", "General"),
                            information = o.optString("information"),
                            examples = o.optString("examples", ""),
                            relatedConcepts = o.optString("relatedConcepts", ""),
                            question = o.optString("question", ""),
                            expectedAnswer = o.optString("expectedAnswer", ""),
                            createdAt = o.optLong("createdAt", System.currentTimeMillis())
                        )
                    )
                    importedLessons++
                }
            }
        }

        return BackupImportSummary(importedMemories, importedLessons, checksumVerified)
    }

    private fun sha256(text: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
