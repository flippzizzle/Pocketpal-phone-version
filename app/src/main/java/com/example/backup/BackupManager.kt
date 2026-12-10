package com.example.backup

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.example.data.db.ChatDao
import com.example.data.db.ChatMessageEntity
import com.example.data.db.CodingProjectEntity
import com.example.data.db.ConversationEntity
import com.example.data.db.LessonEntity
import com.example.data.db.MemoryEntry
import com.example.data.db.PocketPalDatabase
import com.example.data.db.ProjectDao
import com.example.data.db.QuizAttemptEntity
import com.example.data.db.TrainingDao
import com.example.data.memory.MemoryRepository
import com.example.data.prefs.SettingsStore
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class BackupImportSummary(
    val importedMemories: Int,
    val importedLessons: Int,
    val importedConversations: Int = 0,
    val importedMessages: Int = 0,
    val importedQuizAttempts: Int = 0,
    val importedProjects: Int = 0,
    val restoredSettings: Boolean = false,
    val checksumVerified: Boolean = true
)

class BackupIntegrityException(message: String) : SecurityException(message)

class BackupManager(
    private val context: Context,
    private val memoryRepository: MemoryRepository,
    private val chatDao: ChatDao,
    private val trainingDao: TrainingDao,
    private val database: PocketPalDatabase? = null,
    private val projectDao: ProjectDao? = null,
    private val settingsStore: SettingsStore? = null,
    private val projectsRootDir: File = File(context.filesDir, "studio_projects")
) {
    suspend fun exportFullBackupJson(): String = withContext(Dispatchers.IO) {
        val memories = memoryRepository.getAllMemoriesOnce()
        val lessons = trainingDao.getLessonsOnce()
        val quizAttempts = trainingDao.getAllQuizAttemptsOnce()
        val conversations = chatDao.getAllConversationsOnce()
        val messages = chatDao.getAllMessagesOnce()
        val projects = projectDao?.getProjectsOnce().orEmpty()
        val settings = settingsStore?.settingsFlow?.first()

        val memArray = JSONArray()
        for (m in memories) {
            memArray.put(
                JSONObject().apply {
                    put("originalId", m.id)
                    put("title", m.title)
                    put("content", m.content)
                    put("category", m.category)
                    put("tags", m.tags)
                    put("sourceType", m.sourceType)
                    put("verificationStatus", m.verificationStatus)
                    put("citationUrl", m.citationUrl)
                    put("importance", m.importance)
                    put("retrievalCount", m.retrievalCount)
                    put("lastAccessedAt", m.lastAccessedAt)
                    put("supersededById", m.supersededById ?: JSONObject.NULL)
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
                    put("originalId", l.id)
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

        val quizArray = JSONArray()
        for (q in quizAttempts) {
            quizArray.put(
                JSONObject().apply {
                    put("lessonId", q.lessonId ?: JSONObject.NULL)
                    put("question", q.question)
                    put("expectedAnswer", q.expectedAnswer)
                    put("modelAnswer", q.modelAnswer)
                    put("passedObjective", q.passedObjective)
                    put("evaluationNotes", q.evaluationNotes)
                    put("timestamp", q.timestamp)
                }
            )
        }

        val convArray = JSONArray()
        for (c in conversations) {
            convArray.put(
                JSONObject().apply {
                    put("originalId", c.id)
                    put("title", c.title)
                    put("summary", c.summary)
                    put("modelId", c.modelId)
                    put("isPinned", c.isPinned)
                    put("createdAt", c.createdAt)
                    put("updatedAt", c.updatedAt)
                }
            )
        }

        val msgArray = JSONArray()
        for (msg in messages) {
            msgArray.put(
                JSONObject().apply {
                    put("conversationId", msg.conversationId)
                    put("role", msg.role)
                    put("content", msg.content)
                    put("timestamp", msg.timestamp)
                    put("usedMemoryIdsJson", msg.usedMemoryIdsJson)
                    put("citationsJson", msg.citationsJson)
                    put("inferenceMode", msg.inferenceMode)
                    put("ttftMs", msg.ttftMs)
                    put("tokensPerSec", msg.tokensPerSec.toDouble())
                    put("errorMessage", msg.errorMessage ?: JSONObject.NULL)
                }
            )
        }

        val projectArray = JSONArray()
        for (p in projects) {
            val filesObj = JSONObject()
            val dir = File(projectsRootDir, p.rootDirName)
            if (dir.exists() && dir.isDirectory) {
                dir.listFiles()?.filter {
                    it.isFile && !it.name.startsWith(".pocketpal_") && !it.name.endsWith(".tmp")
                }?.sortedBy { it.name }?.forEach { file ->
                    filesObj.put(file.name, runCatching { file.readText(Charsets.UTF_8) }.getOrDefault(""))
                }
            }
            projectArray.put(
                JSONObject().apply {
                    put("name", p.name)
                    put("description", p.description)
                    put("templateType", p.templateType)
                    put("rootDirName", p.rootDirName)
                    put("entryFile", p.entryFile)
                    put("repairTaskStateJson", p.repairTaskStateJson)
                    put("createdAt", p.createdAt)
                    put("updatedAt", p.updatedAt)
                    put("files", filesObj)
                }
            )
        }

        val payload = JSONObject().apply {
            put("app", "PocketPal")
            put("schemaVersion", 2)
            put("exportedAt", System.currentTimeMillis())
            put("memories", memArray)
            put("lessons", lessonArray)
            put("quizAttempts", quizArray)
            put("conversations", convArray)
            put("chatMessages", msgArray)
            put("codingProjects", projectArray)
            if (settings != null) {
                put(
                    "settings",
                    JSONObject().apply {
                        put("companionName", settings.companionName)
                        put("personality", settings.personality.name)
                        put("backendPref", settings.backendPref.name)
                        put("temperature", settings.temperature.toDouble())
                        put("topK", settings.topK)
                        put("topP", settings.topP.toDouble())
                        put("maxContextChars", settings.maxContextChars)
                        put("learningMode", settings.learningMode.name)
                        put("safeSearchEnabled", settings.safeSearchEnabled)
                        put("themeMode", settings.themeMode.name)
                        put("includeSensitiveLogs", settings.includeSensitiveLogs)
                        put("codingPresetEnabled", settings.codingPresetEnabled)
                        put("codingTemperature", settings.codingTemperature.toDouble())
                        put("codingTopK", settings.codingTopK)
                        put("codingTopP", settings.codingTopP.toDouble())
                    }
                )
            }
        }

        val checksum = sha256(canonicalJsonString(payload))

        JSONObject().apply {
            put("checksumAlgorithm", "SHA-256-CANONICAL")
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
        restoreLessons: Boolean = true,
        restoreChats: Boolean = true,
        restoreProjects: Boolean = true,
        restoreSettings: Boolean = true
    ): Result<BackupImportSummary> = withContext(Dispatchers.IO) {
        runCatching {
            val raw = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                ?: error("Unable to read backup file.")
            importBackupFromJsonString(
                rawJson = raw,
                restoreMemories = restoreMemories,
                restoreLessons = restoreLessons,
                restoreChats = restoreChats,
                restoreProjects = restoreProjects,
                restoreSettings = restoreSettings
            )
        }
    }

    suspend fun importBackupFromJsonString(
        rawJson: String,
        restoreMemories: Boolean = true,
        restoreLessons: Boolean = true,
        restoreChats: Boolean = true,
        restoreProjects: Boolean = true,
        restoreSettings: Boolean = true
    ): BackupImportSummary = withContext(Dispatchers.IO) {
        // 1. Parse and verify SHA-256 BEFORE modifying ANY database rows, preferences, or files
        val root = runCatching { JSONObject(rawJson) }.getOrElse {
            throw BackupIntegrityException("Backup JSON is malformed: ${it.message}")
        }
        val expectedChecksum = root.optString("checksumSha256", "").trim().lowercase()
        val payload = root.optJSONObject("payload")
            ?: throw BackupIntegrityException("Backup missing required payload block; no data was modified.")

        if (expectedChecksum.length != 64 || expectedChecksum.any { it !in '0'..'9' && it !in 'a'..'f' }) {
            throw BackupIntegrityException("Backup checksum missing or malformed; restore aborted before modifying any data.")
        }

        val algo = root.optString("checksumAlgorithm", "")
        val schemaVersion = payload.optInt("schemaVersion", 1)
        val canonicalHash = sha256(canonicalJsonString(payload))
        val legacyHash = sha256(payload.toString())
        val checksumVerified = if (algo == "SHA-256-CANONICAL" || schemaVersion >= 2) {
            canonicalHash == expectedChecksum
        } else {
            canonicalHash == expectedChecksum || legacyHash == expectedChecksum
        }
        if (!checksumVerified) {
            throw BackupIntegrityException("Backup SHA-256 checksum mismatch; restore rejected before modifying any data.")
        }

        // 2. Parse everything cleanly in memory before starting database transaction
        val parsedMemories = if (restoreMemories) parseMemories(payload.optJSONArray("memories")) else emptyList()
        val parsedLessons = if (restoreLessons) parseLessons(payload.optJSONArray("lessons")) else emptyList()
        val parsedQuizzes = if (restoreLessons) parseQuizAttempts(payload.optJSONArray("quizAttempts")) else emptyList()
        val parsedConvs = if (restoreChats) parseConversations(payload.optJSONArray("conversations")) else emptyList()
        val parsedMsgs = if (restoreChats) parseChatMessages(payload.optJSONArray("chatMessages")) else emptyList()
        val parsedProjects = if (restoreProjects) parseProjects(payload.optJSONArray("codingProjects")) else emptyList()

        // 3. Perform DB mutations inside an atomic Room transaction when database is available
        var importedMemories = 0
        var importedLessons = 0
        var importedQuizAttempts = 0
        var importedConversations = 0
        var importedMessages = 0
        var importedProjects = 0
        val projectsToWriteFiles = mutableListOf<Pair<File, Map<String, String>>>()

        val performDbRestore: suspend () -> Unit = {
            if (restoreMemories && parsedMemories.isNotEmpty()) {
                importedMemories = memoryRepository.importMemoriesIfNotDuplicate(parsedMemories.map { it.entry })
            }

            val lessonIdMap = mutableMapOf<Long, Long>()
            if (restoreLessons && parsedLessons.isNotEmpty()) {
                val existingTitles = trainingDao.getLessonsOnce().associateBy { it.title.lowercase() }
                for (item in parsedLessons) {
                    val existing = existingTitles[item.entity.title.lowercase()]
                    if (existing != null) {
                        if (item.originalId > 0) lessonIdMap[item.originalId] = existing.id
                    } else if (item.entity.title.isNotBlank()) {
                        val newId = trainingDao.insertLesson(item.entity.copy(id = 0))
                        if (item.originalId > 0) lessonIdMap[item.originalId] = newId
                        importedLessons++
                    }
                }
            }

            if (restoreLessons && parsedQuizzes.isNotEmpty()) {
                val existingQuizSigs = trainingDao.getAllQuizAttemptsOnce()
                    .map { "${it.timestamp}|${it.question.lowercase()}" }
                    .toSet()
                for (q in parsedQuizzes) {
                    val sig = "${q.timestamp}|${q.question.lowercase()}"
                    if (sig !in existingQuizSigs) {
                        val remappedLessonId = q.lessonId?.let { lessonIdMap[it] ?: it }
                        trainingDao.insertQuizAttempt(q.copy(id = 0, lessonId = remappedLessonId))
                        importedQuizAttempts++
                    }
                }
            }

            if (restoreChats && parsedConvs.isNotEmpty()) {
                val existingConvs = chatDao.getAllConversationsOnce()
                val existingConvSigs = existingConvs.associateBy { "${it.createdAt}|${it.title.lowercase()}" }
                val convIdMap = mutableMapOf<Long, Long>()

                for (c in parsedConvs) {
                    val sig = "${c.entity.createdAt}|${c.entity.title.lowercase()}"
                    val existing = existingConvSigs[sig]
                    if (existing != null) {
                        if (c.originalId > 0) convIdMap[c.originalId] = existing.id
                    } else {
                        val newConvId = chatDao.insertConversation(c.entity.copy(id = 0))
                        if (c.originalId > 0) convIdMap[c.originalId] = newConvId
                        importedConversations++
                    }
                }

                val existingMsgSigs = chatDao.getAllMessagesOnce()
                    .map { "${it.conversationId}|${it.timestamp}|${it.role}|${it.content.hashCode()}" }
                    .toSet()

                for (m in parsedMsgs) {
                    val targetConvId = convIdMap[m.conversationId] ?: continue
                    val sig = "$targetConvId|${m.timestamp}|${m.role}|${m.content.hashCode()}"
                    if (sig !in existingMsgSigs) {
                        chatDao.insertMessage(m.copy(id = 0, conversationId = targetConvId))
                        importedMessages++
                    }
                }
            }

            if (restoreProjects && projectDao != null && parsedProjects.isNotEmpty()) {
                val existingProjects = projectDao.getProjectsOnce()
                val existingRoots = existingProjects.map { it.rootDirName }.toSet()
                val existingNames = existingProjects.map { it.name.lowercase() }.toSet()
                for (p in parsedProjects) {
                    if (p.entity.rootDirName !in existingRoots && p.entity.name.lowercase() !in existingNames) {
                        val safeDirName = sanitizeDirName(p.entity.rootDirName)
                        val targetDir = File(projectsRootDir, safeDirName)
                        projectDao.insert(p.entity.copy(id = 0, rootDirName = safeDirName))
                        projectsToWriteFiles.add(targetDir to p.files)
                        importedProjects++
                    }
                }
            }
        }

        if (database != null) {
            database.withTransaction {
                performDbRestore()
            }
        } else {
            performDbRestore()
        }

        // 4. Restore project workspace files transactionally after DB commit
        for ((dir, files) in projectsToWriteFiles) {
            writeProjectFilesSafely(dir, files)
        }

        // 5. Restore portable companion settings if present
        var restoredSettings = false
        val settingsObj = payload.optJSONObject("settings")
        if (restoreSettings && settingsStore != null && settingsObj != null) {
            settingsStore.restorePortableSettings(
                companionName = settingsObj.optString("companionName", "").ifBlank { null },
                personalityName = settingsObj.optString("personality", "").ifBlank { null },
                backendName = settingsObj.optString("backendPref", "").ifBlank { null },
                temperature = if (settingsObj.has("temperature")) settingsObj.optDouble("temperature").toFloat() else null,
                topK = if (settingsObj.has("topK")) settingsObj.optInt("topK") else null,
                topP = if (settingsObj.has("topP")) settingsObj.optDouble("topP").toFloat() else null,
                maxContextChars = if (settingsObj.has("maxContextChars")) settingsObj.optInt("maxContextChars") else null,
                learningModeName = settingsObj.optString("learningMode", "").ifBlank { null },
                safeSearchEnabled = if (settingsObj.has("safeSearchEnabled")) settingsObj.optBoolean("safeSearchEnabled") else null,
                themeModeName = settingsObj.optString("themeMode", "").ifBlank { null },
                includeSensitiveLogs = if (settingsObj.has("includeSensitiveLogs")) settingsObj.optBoolean("includeSensitiveLogs") else null,
                codingPresetEnabled = if (settingsObj.has("codingPresetEnabled")) settingsObj.optBoolean("codingPresetEnabled") else null,
                codingTemperature = if (settingsObj.has("codingTemperature")) settingsObj.optDouble("codingTemperature").toFloat() else null,
                codingTopK = if (settingsObj.has("codingTopK")) settingsObj.optInt("codingTopK") else null,
                codingTopP = if (settingsObj.has("codingTopP")) settingsObj.optDouble("codingTopP").toFloat() else null
            )
            restoredSettings = true
        }

        BackupImportSummary(
            importedMemories = importedMemories,
            importedLessons = importedLessons,
            importedConversations = importedConversations,
            importedMessages = importedMessages,
            importedQuizAttempts = importedQuizAttempts,
            importedProjects = importedProjects,
            restoredSettings = restoredSettings,
            checksumVerified = true
        )
    }

    private data class ParsedMemory(val originalId: Long, val entry: MemoryEntry)
    private data class ParsedLesson(val originalId: Long, val entity: LessonEntity)
    private data class ParsedConv(val originalId: Long, val entity: ConversationEntity)
    private data class ParsedProject(val entity: CodingProjectEntity, val files: Map<String, String>)

    private fun parseMemories(arr: JSONArray?): List<ParsedMemory> {
        if (arr == null) return emptyList()
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            ParsedMemory(
                originalId = o.optLong("originalId", 0L),
                entry = MemoryEntry(
                    title = o.optString("title"),
                    content = o.optString("content"),
                    category = o.optString("category", "TAUGHT_FACT"),
                    tags = o.optString("tags", ""),
                    sourceType = o.optString("sourceType", "USER_SUPPLIED"),
                    verificationStatus = o.optString("verificationStatus", "USER_CONFIRMED"),
                    citationUrl = o.optString("citationUrl", ""),
                    importance = o.optInt("importance", 3).coerceIn(1, 5),
                    retrievalCount = o.optInt("retrievalCount", 0).coerceAtLeast(0),
                    lastAccessedAt = o.optLong("lastAccessedAt", 0L),
                    isPinned = o.optBoolean("isPinned", false),
                    createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                    updatedAt = o.optLong("updatedAt", System.currentTimeMillis()),
                    revisionHistoryJson = o.optString("revisionHistoryJson", "[]")
                )
            )
        }
    }

    private fun parseLessons(arr: JSONArray?): List<ParsedLesson> {
        if (arr == null) return emptyList()
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            ParsedLesson(
                originalId = o.optLong("originalId", 0L),
                entity = LessonEntity(
                    title = o.optString("title"),
                    subject = o.optString("subject", "General"),
                    information = o.optString("information"),
                    examples = o.optString("examples", ""),
                    relatedConcepts = o.optString("relatedConcepts", ""),
                    question = o.optString("question", ""),
                    expectedAnswer = o.optString("expectedAnswer", ""),
                    createdAt = o.optLong("createdAt", System.currentTimeMillis())
                )
            )
        }
    }

    private fun parseQuizAttempts(arr: JSONArray?): List<QuizAttemptEntity> {
        if (arr == null) return emptyList()
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            QuizAttemptEntity(
                lessonId = if (o.isNull("lessonId")) null else o.optLong("lessonId"),
                question = o.optString("question"),
                expectedAnswer = o.optString("expectedAnswer"),
                modelAnswer = o.optString("modelAnswer"),
                passedObjective = o.optBoolean("passedObjective", false),
                evaluationNotes = o.optString("evaluationNotes", ""),
                timestamp = o.optLong("timestamp", System.currentTimeMillis())
            )
        }
    }

    private fun parseConversations(arr: JSONArray?): List<ParsedConv> {
        if (arr == null) return emptyList()
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            ParsedConv(
                originalId = o.optLong("originalId", 0L),
                entity = ConversationEntity(
                    title = o.optString("title", "Restored Conversation"),
                    summary = o.optString("summary", ""),
                    modelId = o.optString("modelId", ""),
                    isPinned = o.optBoolean("isPinned", false),
                    createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                    updatedAt = o.optLong("updatedAt", System.currentTimeMillis())
                )
            )
        }
    }

    private fun parseChatMessages(arr: JSONArray?): List<ChatMessageEntity> {
        if (arr == null) return emptyList()
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            ChatMessageEntity(
                conversationId = o.optLong("conversationId", 0L),
                role = o.optString("role", "user"),
                content = o.optString("content"),
                timestamp = o.optLong("timestamp", System.currentTimeMillis()),
                usedMemoryIdsJson = o.optString("usedMemoryIdsJson", "[]"),
                citationsJson = o.optString("citationsJson", "[]"),
                inferenceMode = o.optString("inferenceMode", "LOCAL_ONLY"),
                ttftMs = o.optLong("ttftMs", 0L),
                tokensPerSec = o.optDouble("tokensPerSec", 0.0).toFloat(),
                errorMessage = if (o.isNull("errorMessage")) null else o.optString("errorMessage")
            )
        }
    }

    private fun parseProjects(arr: JSONArray?): List<ParsedProject> {
        if (arr == null) return emptyList()
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            val filesObj = o.optJSONObject("files")
            val filesMap = linkedMapOf<String, String>()
            if (filesObj != null) {
                val keys = filesObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next().substringAfterLast('/').substringAfterLast('\\').trim()
                    if (key.isNotEmpty() && !key.contains("..")) {
                        filesMap[key] = filesObj.optString(key, "")
                    }
                }
            }
            ParsedProject(
                entity = CodingProjectEntity(
                    name = o.optString("name", "Restored Project"),
                    description = o.optString("description", ""),
                    templateType = o.optString("templateType", "BLANK"),
                    rootDirName = o.optString("rootDirName", "restored_${System.currentTimeMillis()}"),
                    entryFile = o.optString("entryFile", "index.html"),
                    repairTaskStateJson = o.optString("repairTaskStateJson", ""),
                    createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                    updatedAt = o.optLong("updatedAt", System.currentTimeMillis())
                ),
                files = filesMap
            )
        }
    }

    private fun writeProjectFilesSafely(targetDir: File, files: Map<String, String>) {
        if (files.isEmpty()) return
        targetDir.mkdirs()
        for ((name, content) in files) {
            val cleanName = name.substringAfterLast('/').substringAfterLast('\\')
            if (cleanName.isBlank() || cleanName.contains("..")) continue
            val tmp = File(targetDir, ".$cleanName.restore.tmp")
            val dest = File(targetDir, cleanName)
            tmp.writeText(content, Charsets.UTF_8)
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
        }
    }

    private fun sanitizeDirName(raw: String): String {
        val cleaned = raw.replace(Regex("[^a-zA-Z0-9._-]"), "_").trim('.')
        return cleaned.ifBlank { "proj_${System.currentTimeMillis()}" }
    }

    private fun canonicalJsonString(value: Any?): String {
        return when (value) {
            null, JSONObject.NULL -> "null"
            is JSONObject -> {
                val keys = mutableListOf<String>()
                val it = value.keys()
                while (it.hasNext()) keys.add(it.next())
                keys.sort()
                keys.joinToString(prefix = "{", postfix = "}", separator = ",") { k ->
                    "${JSONObject.quote(k)}:${canonicalJsonString(value.opt(k))}"
                }
            }
            is JSONArray -> {
                (0 until value.length()).joinToString(prefix = "[", postfix = "]", separator = ",") { idx ->
                    canonicalJsonString(value.opt(idx))
                }
            }
            is String -> JSONObject.quote(value)
            is Number, is Boolean -> value.toString()
            else -> JSONObject.quote(value.toString())
        }
    }

    private fun sha256(text: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
