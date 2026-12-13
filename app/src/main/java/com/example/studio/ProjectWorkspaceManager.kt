package com.example.studio

import android.content.Context
import com.example.data.db.CodingProjectEntity
import com.example.data.db.ProjectDao
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

enum class ProjectTemplate(val label: String, val description: String) {
    WEB_APP("Interactive Web Page / App", "Responsive modern HTML5 + CSS Grid/Flexbox + vanilla JS web app or utility (mobile & desktop friendly)."),
    RG35XXSP_PROCEDURAL_HTML("RG35XXSP Procedural Dungeon (HTML5)", "Self-contained 640x480 procedural HTML5 dungeon with canvas pixel sprites, WebAudio SFX & D-pad/ABXY controls."),
    RG35XXSP_NATIVE_PYGAME("RG35XXSP Native App (launch.sh + Pygame)", "Standalone native Linux app bundle (launch.sh + main.py) for muOS, Knulli, and Stock Anbernic OS."),
    SIDE_SCROLLER("Side-Scroller Runner", "Mobile touch side-scroller with scrolling world, platforms, coins, obstacles, and jump/move controls."),
    ARCADE("Star Runner (HTML5 Arcade)", "Touch/swipe space dodger with score, particles, and 60fps Canvas loop."),
    PLATFORMER("Hop Bot (Platformer)", "Side-view jump game with gravity, platforms, coins, and touch controls."),
    PUZZLE("Neon Grid (4x4 Puzzle)", "Interactive sliding/matching logic puzzle with move counter."),
    BLANK("Blank HTML5 Canvas", "Minimal HTML + CSS + JS starter ready for custom experiments.")
}

data class ProjectFileItem(
    val name: String,
    val absolutePath: String,
    val sizeBytes: Long
)

class ProjectWorkspaceManager(
    private val context: Context,
    private val projectDao: ProjectDao
) {
    companion object {
        private const val DEBUG_HISTORY_FILE = ".pocketpal_debug_history.json"
        private const val CHECKPOINTS_DIR = ".pocketpal_checkpoints"
        private const val TX_JOURNAL_FILE = ".pocketpal_tx_journal.json"
        private const val TX_STAGE_DIR = ".pocketpal_tx_stage"
        private const val MAX_CHECKPOINTS_PER_PROJECT = 15
    }

    val projectsRoot: File = File(context.filesDir, "projects").apply { mkdirs() }

    val projectsFlow: Flow<List<CodingProjectEntity>> = projectDao.observeProjects()

    suspend fun ensureStarterProjectIfEmpty() = withContext(Dispatchers.IO) {
        recoverInterruptedTransactions()
        if (projectDao.getProjectsOnce().isEmpty()) {
            createProject(
                name = "Star Runner",
                description = "Playable HTML5 Canvas arcade game — edit code, preview live, and debug!",
                template = ProjectTemplate.ARCADE
            )
        }
    }

    suspend fun recoverInterruptedTransactions(): Int = withContext(Dispatchers.IO) {
        var recoveredCount = 0
        projectsRoot.listFiles { f -> f.isDirectory }?.forEach { dir ->
            if (recoverDirIfInterrupted(dir)) recoveredCount++
        }
        recoveredCount
    }

    fun hasInterruptedTransaction(project: CodingProjectEntity): Boolean {
        val dir = File(projectsRoot, project.rootDirName)
        val journal = File(dir, TX_JOURNAL_FILE)
        if (!journal.exists()) return false
        return runCatching {
            val state = JSONObject(journal.readText()).optString("state", "")
            state == "PREPARING" || state == "STAGED" || state == "COMMITTING"
        }.getOrDefault(false)
    }

    suspend fun recoverProjectIfInterrupted(project: CodingProjectEntity): Boolean = withContext(Dispatchers.IO) {
        recoverDirIfInterrupted(File(projectsRoot, project.rootDirName))
    }

    private fun recoverDirIfInterrupted(projectDir: File): Boolean {
        val journalFile = File(projectDir, TX_JOURNAL_FILE)
        if (!journalFile.exists()) return false
        val root = runCatching { JSONObject(journalFile.readText()) }.getOrNull() ?: run {
            journalFile.delete()
            return false
        }
        val state = root.optString("state", "")
        val txId = root.optString("txId", "")
        if (state != "PREPARING" && state != "STAGED" && state != "COMMITTING") {
            if (txId.isNotBlank()) File(projectDir, "$TX_STAGE_DIR/$txId").deleteRecursively()
            journalFile.delete()
            return false
        }

        val originalFiles = jsonArrayToList(root.optJSONArray("originalFiles")).toSet()
        val backupDir = File(projectDir, "$TX_STAGE_DIR/$txId/backup")

        // Delete any visible files not present before the interrupted transaction
        projectDir.listFiles()?.forEach { f ->
            if (f.isFile && !f.name.startsWith(".") && f.name !in originalFiles) {
                f.delete()
            }
        }
        // Restore every original file from staged backup if available
        if (backupDir.exists()) {
            backupDir.listFiles()?.forEach { bf ->
                if (bf.isFile && WebCodeValidator.isValidSafeFileName(bf.name)) {
                    writeAtomicText(File(projectDir, bf.name), bf.readText(Charsets.UTF_8))
                }
            }
        }
        if (txId.isNotBlank()) {
            File(projectDir, "$TX_STAGE_DIR/$txId").deleteRecursively()
        }
        journalFile.delete()
        return true
    }

    suspend fun createProject(
        name: String,
        description: String,
        template: ProjectTemplate
    ): CodingProjectEntity = withContext(Dispatchers.IO) {
        createProjectFromFiles(
            name = name,
            description = description.ifBlank { template.description },
            templateType = template.name,
            files = templateFiles(name.trim().ifEmpty { "Untitled Game" }, template)
        )
    }

    suspend fun createProjectFromFiles(
        name: String,
        description: String,
        templateType: String = "CUSTOM_AI",
        files: Map<String, String>
    ): CodingProjectEntity = withContext(Dispatchers.IO) {
        val cleanName = name.trim().ifEmpty { "AI Game" }
        val slug = cleanName.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "project" }
        val dirName = "${slug}_${System.currentTimeMillis()}"
        val dir = File(projectsRoot, dirName).apply { mkdirs() }

        val normalizedFiles = files.toMutableMap()
        val hasWebFiles = normalizedFiles.keys.any {
            it.endsWith(".html", ignoreCase = true) ||
                it.endsWith(".css", ignoreCase = true) ||
                it.endsWith(".js", ignoreCase = true)
        }
        val isNativeAnbernic = !hasWebFiles && normalizedFiles.keys.any {
            it.endsWith(".sh", ignoreCase = true) ||
                it.endsWith(".py", ignoreCase = true) ||
                it.endsWith(".c", ignoreCase = true) ||
                it.endsWith(".cpp", ignoreCase = true) ||
                it.endsWith(".lua", ignoreCase = true)
        }

        if (!isNativeAnbernic && "index.html" !in normalizedFiles) {
            val existingHtmlKey = normalizedFiles.keys.firstOrNull {
                it.endsWith(".html", ignoreCase = true) || it.endsWith(".htm", ignoreCase = true)
            }
            val hasCssOrJs = normalizedFiles.keys.any {
                it.endsWith(".css", ignoreCase = true) || it.endsWith(".js", ignoreCase = true)
            }
            if (existingHtmlKey != null && !hasCssOrJs) {
                val htmlBody = normalizedFiles.remove(existingHtmlKey).orEmpty()
                normalizedFiles["index.html"] = htmlBody
            } else {
                val hasCss = "style.css" in normalizedFiles
                val hasJs = "game.js" in normalizedFiles
                normalizedFiles["index.html"] = buildString {
                    appendLine("<!DOCTYPE html>")
                    appendLine("<html lang=\"en\"><head><meta charset=\"UTF-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1.0,maximum-scale=1.0,user-scalable=no\"><title>$cleanName</title>")
                    if (hasCss) appendLine("<link rel=\"stylesheet\" href=\"style.css\">")
                    appendLine("</head><body><canvas id=\"game\"></canvas>")
                    if (hasJs) appendLine("<script src=\"game.js\"></script>")
                    appendLine("</body></html>")
                }
            }
        }

        for ((fileName, content) in normalizedFiles) {
            val safeName = fileName.trim().substringAfterLast('/').ifEmpty { "file.txt" }
            if (!WebCodeValidator.isValidSafeFileName(safeName)) continue
            val normalizedText = if (safeName.endsWith(".sh") || safeName.endsWith(".py")) {
                content.replace("\r\n", "\n")
            } else {
                content
            }
            writeAtomicText(File(dir, safeName), normalizedText)
        }

        val entryFile = when {
            "index.html" in normalizedFiles -> "index.html"
            "launch.sh" in normalizedFiles -> "launch.sh"
            "main.py" in normalizedFiles -> "main.py"
            else -> normalizedFiles.keys.firstOrNull() ?: "index.html"
        }

        val now = System.currentTimeMillis()
        val entity = CodingProjectEntity(
            name = cleanName,
            description = description.ifBlank { "Created in PocketPal Studio" },
            templateType = if (isNativeAnbernic && templateType == "CUSTOM_AI") "RG35XXSP_NATIVE_AI" else templateType,
            rootDirName = dirName,
            entryFile = entryFile,
            createdAt = now,
            updatedAt = now
        )
        val id = projectDao.insert(entity)
        entity.copy(id = id)
    }

    /**
     * Crash-safe and cancellation-safe transactional multi-file commit with a persistent recovery journal.
     */
    private suspend fun executeWithTransaction(
        project: CodingProjectEntity,
        filesToWrite: Map<String, String>,
        deleteUnlisted: Boolean,
        beforeWriteHook: (suspend () -> Unit)? = null
    ) = withContext(Dispatchers.IO) {
        val projectDir = File(projectsRoot, project.rootDirName).apply { mkdirs() }
        recoverDirIfInterrupted(projectDir)

        val txId = "tx_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
        val stageRoot = File(projectDir, "$TX_STAGE_DIR/$txId")
        val backupDir = File(stageRoot, "backup").apply { mkdirs() }
        val journalFile = File(projectDir, TX_JOURNAL_FILE)

        val originalFiles = projectDir.listFiles()
            ?.filter { it.isFile && !it.name.startsWith(".") }
            ?.map { it.name }
            .orEmpty()

        try {
            // 1. Snapshot all original visible files into backup directory
            originalFiles.forEach { origName ->
                val src = File(projectDir, origName)
                if (src.exists()) {
                    writeAtomicText(File(backupDir, origName), src.readText(Charsets.UTF_8))
                }
            }

            fun writeJournal(state: String) {
                val j = JSONObject().apply {
                    put("txId", txId)
                    put("state", state)
                    put("deleteUnlisted", deleteUnlisted)
                    put("originalFiles", JSONArray(originalFiles))
                    put("targetFiles", JSONArray(filesToWrite.keys.toList()))
                    put("createdAt", System.currentTimeMillis())
                }
                writeAtomicText(journalFile, j.toString())
            }

            // 2. Persist STAGED -> COMMITTING journal transitions
            writeJournal("STAGED")
            writeJournal("COMMITTING")

            if (deleteUnlisted) {
                projectDir.listFiles()?.forEach { f ->
                    if (f.isFile && !f.name.startsWith(".") && f.name !in filesToWrite.keys) {
                        f.delete()
                    }
                }
            }

            for ((fileName, content) in filesToWrite) {
                val file = safeResolve(project, fileName) ?: continue
                file.parentFile?.mkdirs()
                val normalizedText = if (fileName.endsWith(".sh") || fileName.endsWith(".py")) {
                    content.replace("\r\n", "\n")
                } else {
                    content
                }
                writeAtomicText(file, normalizedText)
                beforeWriteHook?.invoke()
            }

            projectDao.update(project.copy(updatedAt = System.currentTimeMillis()))

            // 3. Clean commit cleanup
            stageRoot.deleteRecursively()
            journalFile.delete()
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                recoverDirIfInterrupted(projectDir)
            }
            throw t
        }
    }

    suspend fun writeMultipleFiles(
        project: CodingProjectEntity,
        files: Map<String, String>,
        perFileTestHook: (suspend () -> Unit)? = null
    ) = executeWithTransaction(
        project = project,
        filesToWrite = files,
        deleteUnlisted = false,
        beforeWriteHook = perFileTestHook
    )

    suspend fun writeMultipleFiles(project: CodingProjectEntity, files: Map<String, String>) =
        writeMultipleFiles(project, files, perFileTestHook = null)

    /**
     * Replaces all visible project files cleanly (removing leftover starter files that are not part
     * of the newly generated project bundle while keeping checkpoints & debug history intact).
     */
    suspend fun replaceAllProjectFiles(project: CodingProjectEntity, files: Map<String, String>) =
        executeWithTransaction(
            project = project,
            filesToWrite = files,
            deleteUnlisted = true
        )

    /**
     * Validates candidate files, creates a complete project checkpoint first,
     * and commits the file updates atomically with persistent journal recovery.
     */
    suspend fun applyTransactionalChanges(
        project: CodingProjectEntity,
        updatedFiles: Map<String, String>,
        checkpointReason: String
    ): Result<ProjectCheckpoint> = withContext(Dispatchers.IO) {
        recoverDirIfInterrupted(File(projectsRoot, project.rootDirName))
        val currentMap = readAllProjectFiles(project).toMutableMap()
        updatedFiles.forEach { (name, content) ->
            if (!WebCodeValidator.isValidSafeFileName(name)) {
                return@withContext Result.failure(IllegalArgumentException("Invalid or unsafe filename '$name'."))
            }
            WebCodeValidator.validateContentMatchesFilename(name, content)?.let { issue ->
                return@withContext Result.failure(IllegalArgumentException("${issue.fileName}: ${issue.message}"))
            }
            currentMap[name] = content
        }
        val report = WebCodeValidator.validateProjectFiles(currentMap)
        if (!report.isValid) {
            return@withContext Result.failure(IllegalStateException(report.summaryText()))
        }

        val checkpoint = createCheckpoint(project, checkpointReason)
        writeMultipleFiles(project, updatedFiles)
        Result.success(checkpoint)
    }

    suspend fun createCheckpoint(project: CodingProjectEntity, reason: String): ProjectCheckpoint = withContext(Dispatchers.IO) {
        recoverDirIfInterrupted(File(projectsRoot, project.rootDirName))
        val currentFiles = readAllProjectFiles(project)
        val cpId = "cp_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
        val now = System.currentTimeMillis()
        val cpDir = File(File(projectsRoot, project.rootDirName), "$CHECKPOINTS_DIR/$cpId").apply { mkdirs() }

        val meta = JSONObject().apply {
            put("id", cpId)
            put("createdAt", now)
            put("reason", reason)
            val filesObj = JSONObject()
            currentFiles.forEach { (name, text) -> filesObj.put(name, text) }
            put("files", filesObj)
        }
        writeAtomicText(File(cpDir, "snapshot.json"), meta.toString())
        pruneOldCheckpoints(project)

        ProjectCheckpoint(
            id = cpId,
            createdAt = now,
            reason = reason,
            fileCount = currentFiles.size,
            files = currentFiles
        )
    }

    suspend fun listCheckpoints(project: CodingProjectEntity): List<ProjectCheckpoint> = withContext(Dispatchers.IO) {
        val root = File(File(projectsRoot, project.rootDirName), CHECKPOINTS_DIR)
        if (!root.exists()) return@withContext emptyList()
        root.listFiles { f -> f.isDirectory }
            ?.mapNotNull { dir ->
                val snap = File(dir, "snapshot.json")
                if (!snap.exists()) null else runCatching {
                    val obj = JSONObject(snap.readText())
                    val filesObj = obj.optJSONObject("files") ?: JSONObject()
                    val map = linkedMapOf<String, String>()
                    filesObj.keys().forEach { k -> map[k] = filesObj.getString(k) }
                    ProjectCheckpoint(
                        id = obj.getString("id"),
                        createdAt = obj.getLong("createdAt"),
                        reason = obj.optString("reason", "Checkpoint"),
                        fileCount = map.size,
                        files = map
                    )
                }.getOrNull()
            }
            ?.sortedByDescending { it.createdAt }
            ?: emptyList()
    }

    suspend fun rollbackToCheckpoint(project: CodingProjectEntity, checkpointId: String): Boolean = withContext(NonCancellable + Dispatchers.IO) {
        val projectDir = File(projectsRoot, project.rootDirName)
        if (!projectDir.exists()) return@withContext false
        recoverDirIfInterrupted(projectDir)
        val cp = listCheckpoints(project).firstOrNull { it.id == checkpointId } ?: return@withContext false
        executeWithTransaction(
            project = project,
            filesToWrite = cp.files,
            deleteUnlisted = true
        )
        true
    }

    suspend fun saveRepairTaskState(project: CodingProjectEntity, state: PersistentRepairTaskState) = withContext(NonCancellable + Dispatchers.IO) {
        val json = JSONObject().apply {
            put("taskId", state.taskId)
            put("taskPrompt", state.taskPrompt)
            put("phase", state.phase.name)
            put("readIterationsUsed", state.readIterationsUsed)
            put("maxReadIterations", state.maxReadIterations)
            put("repairAttemptsUsed", state.repairAttemptsUsed)
            put("maxRepairAttempts", state.maxRepairAttempts)
            put("checkpointId", state.checkpointId)
            put("targetErrorSignatures", JSONArray(state.targetErrorSignatures))
            put("resolvedSignatures", JSONArray(state.resolvedSignatures))
            put("attemptedPatchHashes", JSONArray(state.attemptedPatchHashes))
            put("updatedAt", state.updatedAt)
        }.toString()
        projectDao.updateRepairTaskState(project.id, json, System.currentTimeMillis())
    }

    suspend fun loadRepairTaskState(project: CodingProjectEntity): PersistentRepairTaskState? = withContext(Dispatchers.IO) {
        val raw = projectDao.getById(project.id)?.repairTaskStateJson ?: project.repairTaskStateJson
        if (raw.isBlank()) return@withContext null
        runCatching {
            val obj = JSONObject(raw)
            PersistentRepairTaskState(
                taskId = obj.optString("taskId", ""),
                taskPrompt = obj.optString("taskPrompt", ""),
                phase = runCatching { RepairPipelinePhase.valueOf(obj.optString("phase")) }.getOrDefault(RepairPipelinePhase.INSPECT),
                readIterationsUsed = obj.optInt("readIterationsUsed", 0),
                maxReadIterations = obj.optInt("maxReadIterations", 6),
                repairAttemptsUsed = obj.optInt("repairAttemptsUsed", 0),
                maxRepairAttempts = obj.optInt("maxRepairAttempts", 4),
                checkpointId = obj.optString("checkpointId", ""),
                targetErrorSignatures = jsonArrayToList(obj.optJSONArray("targetErrorSignatures")),
                resolvedSignatures = jsonArrayToList(obj.optJSONArray("resolvedSignatures")),
                attemptedPatchHashes = jsonArrayToList(obj.optJSONArray("attemptedPatchHashes")),
                updatedAt = obj.optLong("updatedAt", 0L)
            )
        }.getOrNull()
    }

    private fun pruneOldCheckpoints(project: CodingProjectEntity) {
        val root = File(File(projectsRoot, project.rootDirName), CHECKPOINTS_DIR)
        val dirs = root.listFiles { f -> f.isDirectory }?.sortedByDescending { it.lastModified() } ?: return
        if (dirs.size > MAX_CHECKPOINTS_PER_PROJECT) {
            dirs.drop(MAX_CHECKPOINTS_PER_PROJECT).forEach { it.deleteRecursively() }
        }
    }

    suspend fun loadDebugHistory(project: CodingProjectEntity): PersistentDebugHistory = withContext(Dispatchers.IO) {
        val histFile = File(File(projectsRoot, project.rootDirName), DEBUG_HISTORY_FILE)
        if (!histFile.exists()) return@withContext PersistentDebugHistory(projectId = project.id)
        runCatching {
            val root = JSONObject(histFile.readText())
            val errArr = root.optJSONArray("errorHistory") ?: JSONArray()
            val errors = buildList {
                for (i in 0 until errArr.length()) {
                    val o = errArr.getJSONObject(i)
                    add(
                        PersistentErrorRecord(
                            signature = o.getString("signature"),
                            mappedFile = o.optString("mappedFile", ""),
                            mappedLine = if (o.has("mappedLine") && !o.isNull("mappedLine")) o.getInt("mappedLine") else null,
                            message = o.getString("message"),
                            firstSeenAt = o.getLong("firstSeenAt"),
                            lastSeenAt = o.getLong("lastSeenAt"),
                            totalOccurrences = o.optInt("totalOccurrences", 1),
                            resolved = o.optBoolean("resolved", false)
                        )
                    )
                }
            }
            val attArr = root.optJSONArray("repairAttempts") ?: JSONArray()
            val attempts = buildList {
                for (i in 0 until attArr.length()) {
                    val o = attArr.getJSONObject(i)
                    val tools = jsonArrayToList(o.optJSONArray("toolsExecuted"))
                    val pre = jsonArrayToList(o.optJSONArray("preErrorSignatures"))
                    val post = jsonArrayToList(o.optJSONArray("postErrorSignatures"))
                    val status = runCatching { RepairOutcomeStatus.valueOf(o.getString("status")) }
                        .getOrDefault(RepairOutcomeStatus.BLOCKED_OR_FAILED)
                    add(
                        RepairAttemptRecord(
                            id = o.getString("id"),
                            timestamp = o.getLong("timestamp"),
                            prompt = o.optString("prompt", ""),
                            iterationCount = o.optInt("iterationCount", 1),
                            toolsExecuted = tools,
                            preErrorSignatures = pre,
                            postErrorSignatures = post,
                            status = status,
                            checkpointId = o.optString("checkpointId", ""),
                            summary = o.optString("summary", "")
                        )
                    )
                }
            }
            PersistentDebugHistory(projectId = project.id, errorHistory = errors, repairAttempts = attempts)
        }.getOrDefault(PersistentDebugHistory(projectId = project.id))
    }

    suspend fun saveDebugHistory(project: CodingProjectEntity, history: PersistentDebugHistory) = withContext(Dispatchers.IO) {
        val histFile = File(File(projectsRoot, project.rootDirName), DEBUG_HISTORY_FILE)
        val json = JSONObject().apply {
            put("projectId", project.id)
            put("errorHistory", JSONArray().apply {
                history.errorHistory.takeLast(80).forEach { e ->
                    put(JSONObject().apply {
                        put("signature", e.signature)
                        put("mappedFile", e.mappedFile)
                        put("mappedLine", e.mappedLine)
                        put("message", e.message)
                        put("firstSeenAt", e.firstSeenAt)
                        put("lastSeenAt", e.lastSeenAt)
                        put("totalOccurrences", e.totalOccurrences)
                        put("resolved", e.resolved)
                    })
                }
            })
            put("repairAttempts", JSONArray().apply {
                history.repairAttempts.takeLast(40).forEach { a ->
                    put(JSONObject().apply {
                        put("id", a.id)
                        put("timestamp", a.timestamp)
                        put("prompt", a.prompt)
                        put("iterationCount", a.iterationCount)
                        put("toolsExecuted", JSONArray(a.toolsExecuted))
                        put("preErrorSignatures", JSONArray(a.preErrorSignatures))
                        put("postErrorSignatures", JSONArray(a.postErrorSignatures))
                        put("status", a.status.name)
                        put("checkpointId", a.checkpointId)
                        put("summary", a.summary)
                    })
                }
            })
        }
        writeAtomicText(histFile, json.toString(2))
    }

    suspend fun recordRepairAttempt(
        project: CodingProjectEntity,
        attempt: RepairAttemptRecord,
        observedErrors: List<DeduplicatedLogEntry>
    ): PersistentDebugHistory = withContext(Dispatchers.IO) {
        val current = loadDebugHistory(project)
        val bySig = current.errorHistory.associateBy { it.signature }.toMutableMap()
        val now = System.currentTimeMillis()
        val activeAfterSigs = attempt.postErrorSignatures.toSet()

        // Mark previously active errors as resolved if fixed
        if (attempt.status == RepairOutcomeStatus.VERIFIED_FIXED) {
            bySig.keys.toList().forEach { sig ->
                bySig[sig]?.let { rec -> bySig[sig] = rec.copy(resolved = true) }
            }
        } else {
            bySig.keys.toList().forEach { sig ->
                if (sig !in activeAfterSigs && attempt.preErrorSignatures.contains(sig)) {
                    bySig[sig]?.let { rec -> bySig[sig] = rec.copy(resolved = true) }
                }
            }
        }

        observedErrors.filter { it.severity == ConsoleSeverity.ERROR }.forEach { log ->
            val prev = bySig[log.signature]
            bySig[log.signature] = if (prev != null) {
                prev.copy(
                    lastSeenAt = now,
                    totalOccurrences = prev.totalOccurrences + log.occurrenceCount,
                    resolved = log.signature !in activeAfterSigs && attempt.status == RepairOutcomeStatus.VERIFIED_FIXED
                )
            } else {
                PersistentErrorRecord(
                    signature = log.signature,
                    mappedFile = log.mappedFile,
                    mappedLine = log.mappedLine,
                    message = log.message,
                    firstSeenAt = now,
                    lastSeenAt = now,
                    totalOccurrences = log.occurrenceCount,
                    resolved = attempt.status == RepairOutcomeStatus.VERIFIED_FIXED
                )
            }
        }

        val updated = current.copy(
            errorHistory = bySig.values.sortedBy { it.firstSeenAt }.takeLast(80),
            repairAttempts = (current.repairAttempts + attempt).takeLast(40)
        )
        saveDebugHistory(project, updated)
        updated
    }

    suspend fun exportProjectZipBytes(project: CodingProjectEntity): ByteArray =
        exportProjectZipBytes(project, liveLogs = emptyList(), lastVerification = null, includeSensitiveLogs = false)

    suspend fun exportProjectZipBytes(
        project: CodingProjectEntity,
        liveLogs: List<DeduplicatedLogEntry>,
        lastVerification: PreviewVerificationResult? = null,
        includeSensitiveLogs: Boolean = false
    ): ByteArray = withContext(Dispatchers.IO) {
        val slug = project.name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "pocketpal_app" }
        val files = listProjectFiles(project)
        val allFileContents = readAllProjectFiles(project)
        val validationReport = WebCodeValidator.validateProjectFiles(allFileContents)
        val history = loadDebugHistory(project)
        val errorLogText = ErrorLogFormatter.buildErrorLogText(
            projectName = project.name,
            targetPlatformLabel = project.templateType,
            logs = liveLogs,
            validationReport = validationReport,
            lastVerification = lastVerification,
            history = history,
            includeSensitiveLogs = includeSensitiveLogs
        )
        val histFile = File(File(projectsRoot, project.rootDirName), DEBUG_HISTORY_FILE)

        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            for (item in files) {
                val entry = ZipEntry("$slug/${item.name}")
                zip.putNextEntry(entry)
                val rawText = File(item.absolutePath).readText()
                val outText = if (item.name.endsWith(".sh") || item.name.endsWith(".py")) {
                    rawText.replace("\r\n", "\n")
                } else {
                    rawText
                }
                zip.write(outText.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }

            // Include downloadable Studio error log & repair history inside logs/
            zip.putNextEntry(ZipEntry("$slug/logs/error_log.txt"))
            zip.write(errorLogText.toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("$slug/logs/repair_history.json"))
            val histBytes = if (histFile.exists()) histFile.readBytes() else "{\"repairAttempts\":[],\"errorHistory\":[]}".toByteArray(Charsets.UTF_8)
            zip.write(histBytes)
            zip.closeEntry()
        }
        baos.toByteArray()
    }

    suspend fun deleteProject(project: CodingProjectEntity) = withContext(Dispatchers.IO) {
        File(projectsRoot, project.rootDirName).deleteRecursively()
        projectDao.deleteById(project.id)
    }

    suspend fun listProjectFiles(project: CodingProjectEntity): List<ProjectFileItem> = withContext(Dispatchers.IO) {
        val dir = File(projectsRoot, project.rootDirName)
        if (!dir.exists()) return@withContext emptyList()
        recoverDirIfInterrupted(dir)
        dir.listFiles()?.filter { it.isFile && !it.name.startsWith(".") }?.sortedWith(
            compareBy<File> { it.name != "index.html" }.thenBy { it.name }
        )?.map {
            ProjectFileItem(it.name, it.absolutePath, it.length())
        } ?: emptyList()
    }

    suspend fun readAllProjectFiles(project: CodingProjectEntity): Map<String, String> = withContext(Dispatchers.IO) {
        val items = listProjectFiles(project)
        val result = linkedMapOf<String, String>()
        items.forEach { item ->
            result[item.name] = File(item.absolutePath).readText()
        }
        result
    }

    suspend fun readFile(project: CodingProjectEntity, fileName: String): String = withContext(Dispatchers.IO) {
        val dir = File(projectsRoot, project.rootDirName)
        if (dir.exists()) recoverDirIfInterrupted(dir)
        val file = safeResolve(project, fileName) ?: return@withContext ""
        if (file.exists()) file.readText() else ""
    }

    suspend fun writeFile(project: CodingProjectEntity, fileName: String, content: String): Boolean = withContext(Dispatchers.IO) {
        val file = safeResolve(project, fileName) ?: return@withContext false
        file.parentFile?.mkdirs()
        writeAtomicText(file, content)
        projectDao.update(project.copy(updatedAt = System.currentTimeMillis()))
        true
    }

    suspend fun deleteFile(project: CodingProjectEntity, fileName: String): Boolean = withContext(Dispatchers.IO) {
        if (fileName == "index.html") return@withContext false
        val file = safeResolve(project, fileName) ?: return@withContext false
        val ok = file.delete()
        if (ok) projectDao.update(project.copy(updatedAt = System.currentTimeMillis()))
        ok
    }

    suspend fun buildPreviewHtml(project: CodingProjectEntity, injectDebugBridge: Boolean = true): String =
        buildPreviewHtmlWithSourceMap(project, injectDebugBridge).html

    /**
     * Produces a self-contained HTML document combining index.html + inline local CSS/JS,
     * suppresses favicon 404 noise, injects a non-intrusive debug + smoke-test bridge, and
     * records exact 1-based bundled line offsets for accurate error source mapping.
     */
    suspend fun buildPreviewHtmlWithSourceMap(
        project: CodingProjectEntity,
        injectDebugBridge: Boolean = true,
        verificationToken: String = if (injectDebugBridge) UUID.randomUUID().toString().replace("-", "") else ""
    ): PreviewBundleResult = withContext(Dispatchers.IO) {
        val dir = File(projectsRoot, project.rootDirName)
        recoverDirIfInterrupted(dir)
        val indexFile = File(dir, "index.html")
        if (!indexFile.exists()) {
            val inspectorHtml = buildNativeInspectorHtml(project, dir)
            return@withContext PreviewBundleResult(inspectorHtml, emptyList(), verificationToken)
        }

        val rawHtml = indexFile.readText()
        val mappings = mutableListOf<SourceLineMapping>()
        val combined = StringBuilder()

        fun currentLine(): Int = combined.count { it == '\n' } + 1

        var workingHtml = rawHtml
        if (!workingHtml.contains("rel=\"icon\"", ignoreCase = true) &&
            !workingHtml.contains("rel='icon'", ignoreCase = true)
        ) {
            val faviconLink = "<link rel=\"icon\" href=\"data:,\">"
            workingHtml = if (workingHtml.contains("<head>", ignoreCase = true)) {
                workingHtml.replaceFirst(Regex("<head>", RegexOption.IGNORE_CASE), "<head>$faviconLink")
            } else {
                "$faviconLink$workingHtml"
            }
        }

        if (injectDebugBridge) {
            val bridgeToken = verificationToken.ifBlank { UUID.randomUUID().toString().replace("-", "") }
            val bridgeScript = """
                <script>
                (function(TOKEN) {
                    var ppErrors = [];
                    var ppRafCount = 0;
                    var ppStartedAt = Date.now();
                    var ppReportSent = false;

                    function notify(level, msg, lineNo) {
                        var text = String(msg || '');
                        if (text.toLowerCase().indexOf('favicon.ico') !== -1) return;
                        if (level === 'ERROR') {
                            ppErrors.push({ message: text, line: lineNo || null });
                        }
                        if (window.PocketPalDebug && window.PocketPalDebug.postLog) {
                            window.PocketPalDebug.postLog(level, text, lineNo ? ('line ' + lineNo) : 'runtime');
                        }
                    }

                    function isAllowedOfflineUrl(url) {
                        var s = String(url || '').trim();
                        if (!s || s.indexOf('data:') === 0 || s.indexOf('blob:') === 0) return true;
                        if (s.indexOf('https://pocketpal.local/') === 0) return true;
                        if (s.indexOf('http://') === 0 || s.indexOf('https://') === 0 || s.indexOf('ws://') === 0 || s.indexOf('wss://') === 0 || s.indexOf('//') === 0) {
                            return false;
                        }
                        return true;
                    }

                    // Strict offline preview isolation against external network calls
                    if (typeof window.fetch === 'function') {
                        var origFetch = window.fetch;
                        window.fetch = function(input, init) {
                            var url = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
                            if (!isAllowedOfflineUrl(url)) {
                                notify('ERROR', 'Blocked external fetch in offline sandbox: ' + url, null);
                                return Promise.reject(new Error('Offline sandbox blocked external network request'));
                            }
                            return origFetch.apply(this, arguments);
                        };
                    }
                    if (typeof window.XMLHttpRequest === 'function') {
                        var origXhrOpen = XMLHttpRequest.prototype.open;
                        XMLHttpRequest.prototype.open = function(method, url) {
                            if (!isAllowedOfflineUrl(url)) {
                                notify('ERROR', 'Blocked external XHR in offline sandbox: ' + url, null);
                                throw new Error('Offline sandbox blocked external network request');
                            }
                            return origXhrOpen.apply(this, arguments);
                        };
                    }
                    if (typeof window.WebSocket === 'function') {
                        var OrigWS = window.WebSocket;
                        window.WebSocket = function(url) {
                            if (!isAllowedOfflineUrl(url)) {
                                notify('ERROR', 'Blocked external WebSocket in offline sandbox: ' + url, null);
                                throw new Error('Offline sandbox blocked WebSocket');
                            }
                            return new OrigWS(url);
                        };
                    }
                    if (typeof window.EventSource === 'function') {
                        window.EventSource = function(url) {
                            notify('ERROR', 'Blocked EventSource in offline sandbox: ' + url, null);
                            throw new Error('Offline sandbox blocked EventSource');
                        };
                    }
                    if (navigator && typeof navigator.sendBeacon === 'function') {
                        navigator.sendBeacon = function(url) {
                            if (!isAllowedOfflineUrl(url)) {
                                notify('ERROR', 'Blocked sendBeacon in offline sandbox: ' + url, null);
                                return false;
                            }
                            return false;
                        };
                    }

                    window.addEventListener('error', function(e) {
                        notify('ERROR', (e.message || 'Script error') + ' (line ' + (e.lineno || '?') + ')', e.lineno || null);
                    });
                    window.addEventListener('unhandledrejection', function(e) {
                        var reason = e.reason && e.reason.message ? e.reason.message : e.reason;
                        notify('ERROR', 'Unhandled Promise: ' + reason, null);
                    });
                    var origWarn = console.warn;
                    console.warn = function() {
                        notify('WARN', Array.prototype.slice.call(arguments).join(' '), null);
                        origWarn.apply(console, arguments);
                    };
                    var origError = console.error;
                    console.error = function() {
                        notify('ERROR', Array.prototype.slice.call(arguments).join(' '), null);
                        origError.apply(console, arguments);
                    };

                    if (typeof requestAnimationFrame === 'function') {
                        var countRaf = function() {
                            ppRafCount++;
                            if (ppRafCount < 240) requestAnimationFrame(countRaf);
                        };
                        requestAnimationFrame(countRaf);
                    }

                    function inspectCanvases() {
                        var canvases = Array.prototype.slice.call(document.querySelectorAll('canvas'));
                        var nonZero = 0;
                        var ctxOk = true;
                        var painted = canvases.length === 0;
                        var pixelHash = 2166136261;
                        for (var i = 0; i < canvases.length; i++) {
                            var c = canvases[i];
                            var cw = c.width || c.clientWidth || 0;
                            var ch = c.height || c.clientHeight || 0;
                            if (cw > 0 && ch > 0) nonZero++;
                            try {
                                var g2d = c.getContext('2d');
                                if (g2d) {
                                    var sw = Math.min(cw, 240), sh = Math.min(ch, 240);
                                    if (sw > 0 && sh > 0) {
                                        var d = g2d.getImageData(0, 0, sw, sh).data;
                                        var nonEmpty = false;
                                        var firstR = d[0], firstG = d[1], firstB = d[2], firstA = d[3];
                                        for (var p = 0; p < d.length; p += 16) {
                                            pixelHash = ((pixelHash ^ d[p] ^ (d[p + 1] << 8) ^ (d[p + 2] << 16)) * 16777619) >>> 0;
                                            if (d[p + 3] > 0) nonEmpty = true;
                                            if (d[p] !== firstR || d[p + 1] !== firstG || d[p + 2] !== firstB || d[p + 3] !== firstA) {
                                                painted = true;
                                            }
                                        }
                                        if (nonEmpty && (firstR !== 0 || firstG !== 0 || firstB !== 0)) painted = true;
                                    }
                                } else if (c.getContext('webgl') || c.getContext('webgl2')) {
                                    painted = true;
                                } else {
                                    ctxOk = false;
                                }
                            } catch (err) {
                                ctxOk = false;
                            }
                        }
                        return {
                            canvasCount: canvases.length,
                            nonZeroCanvasCount: nonZero,
                            context2dOk: ctxOk,
                            canvasPainted: painted,
                            pixelHash: pixelHash,
                            canvases: canvases
                        };
                    }

                    function domSnapshotSignature() {
                        var body = document.body;
                        if (!body) return '0|';
                        var text = (body.innerText || '').trim().slice(0, 300);
                        var count = body.querySelectorAll('*').length;
                        return count + '|' + text;
                    }

                    function exerciseControls() {
                        var controlsTested = 0;
                        var interactions = 0;
                        var btns = Array.prototype.slice.call(document.querySelectorAll('button, [data-key], [role="button"], input[type="button"], input[type="submit"]'));
                        for (var i = 0; i < Math.min(btns.length, 4); i++) {
                            var b = btns[i];
                            if (b.hidden || b.disabled) continue;
                            try {
                                b.dispatchEvent(new Event('pointerdown', { bubbles: true, cancelable: true }));
                                b.dispatchEvent(new Event('pointerup', { bubbles: true, cancelable: true }));
                                if (typeof b.click === 'function') b.click();
                                controlsTested++;
                                interactions += 2;
                            } catch (_) {}
                        }
                        var textInputs = Array.prototype.slice.call(document.querySelectorAll('input[type="text"], input:not([type]), textarea'));
                        for (var j = 0; j < Math.min(textInputs.length, 2); j++) {
                            var inp = textInputs[j];
                            try {
                                inp.value = 'PocketPalTest';
                                inp.dispatchEvent(new Event('input', { bubbles: true }));
                                inp.dispatchEvent(new Event('change', { bubbles: true }));
                                controlsTested++;
                                interactions++;
                            } catch (_) {}
                        }
                        var canvases = Array.prototype.slice.call(document.querySelectorAll('canvas'));
                        for (var k = 0; k < Math.min(canvases.length, 2); k++) {
                            var cv = canvases[k];
                            var r = cv.getBoundingClientRect ? cv.getBoundingClientRect() : { left: 0, top: 0, width: 160, height: 120 };
                            var cx = (r.left || 0) + Math.max(10, (r.width || 160) * 0.5);
                            var cy = (r.top || 0) + Math.max(10, (r.height || 120) * 0.5);
                            try {
                                cv.dispatchEvent(new MouseEvent('pointerdown', { clientX: cx, clientY: cy, bubbles: true }));
                                cv.dispatchEvent(new MouseEvent('pointermove', { clientX: cx + 28, clientY: cy, bubbles: true }));
                                cv.dispatchEvent(new MouseEvent('pointerup', { clientX: cx + 28, clientY: cy, bubbles: true }));
                                controlsTested++;
                                interactions += 3;
                            } catch (_) {}
                        }
                        var keySeq = ['ArrowRight', 'ArrowDown', 'Space', 'KeyZ', 'Enter'];
                        for (var m = 0; m < keySeq.length; m++) {
                            try {
                                window.dispatchEvent(new KeyboardEvent('keydown', { key: keySeq[m], code: keySeq[m], bubbles: true }));
                                interactions++;
                            } catch (_) {}
                        }
                        setTimeout(function() {
                            for (var m2 = 0; m2 < keySeq.length; m2++) {
                                try {
                                    window.dispatchEvent(new KeyboardEvent('keyup', { key: keySeq[m2], code: keySeq[m2], bubbles: true }));
                                } catch (_) {}
                            }
                        }, 80);
                        return { controlsTested: controlsTested, interactions: interactions };
                    }

                    function buildAndDispatchReport(beforeSnap, stats) {
                        if (ppReportSent) return null;
                        ppReportSent = true;
                        var afterCanvas = inspectCanvases();
                        var afterDom = domSnapshotSignature();
                        var bodyLen = document.body ? document.body.querySelectorAll('*').length : 0;
                        var textLen = document.body && document.body.innerText ? document.body.innerText.trim().length : 0;
                        var payload = JSON.stringify({
                            token: TOKEN,
                            readyState: document.readyState,
                            domNodeCount: bodyLen + (textLen > 0 ? 1 : 0),
                            canvasCount: afterCanvas.canvasCount,
                            nonZeroCanvasCount: afterCanvas.nonZeroCanvasCount,
                            context2dOk: afterCanvas.context2dOk,
                            canvasPainted: afterCanvas.canvasPainted,
                            frameTickOk: ppRafCount >= 2 || afterCanvas.canvasCount === 0,
                            rafFrameCount: ppRafCount,
                            interactionCount: stats.interactions,
                            controlsTestedCount: stats.controlsTested,
                            canvasPixelDelta: afterCanvas.canvasCount > 0 && (afterCanvas.pixelHash !== beforeSnap.pixelHash),
                            domStateDelta: afterDom !== beforeSnap.domSig,
                            durationMs: Date.now() - ppStartedAt,
                            errorCount: ppErrors.length,
                            errors: ppErrors.slice(0, 12)
                        });
                        if (window.PocketPalDebug && window.PocketPalDebug.reportVerification) {
                            window.PocketPalDebug.reportVerification(TOKEN, payload);
                        }
                        return payload;
                    }

                    function runExtendedVerification() {
                        var beforeCanvas = inspectCanvases();
                        var beforeSnap = {
                            pixelHash: beforeCanvas.pixelHash,
                            domSig: domSnapshotSignature()
                        };
                        var stats = exerciseControls();
                        setTimeout(function() {
                            buildAndDispatchReport(beforeSnap, stats);
                        }, 320);
                    }

                    // Sealed non-writable verification entry point (prevents app code overrides/spoofing)
                    Object.defineProperty(window, '__ppRun_' + TOKEN, {
                        value: Object.freeze({ run: runExtendedVerification }),
                        writable: false,
                        configurable: false,
                        enumerable: false
                    });
                })('$bridgeToken');
                </script>
            """.trimIndent()
            workingHtml = if (workingHtml.contains("<head>", ignoreCase = true)) {
                workingHtml.replaceFirst(Regex("<head>", RegexOption.IGNORE_CASE), "<head><!--POCKETPAL_BRIDGE_START-->\n$bridgeScript\n<!--POCKETPAL_BRIDGE_END-->")
            } else {
                "<!--POCKETPAL_BRIDGE_START-->\n$bridgeScript\n<!--POCKETPAL_BRIDGE_END-->\n$workingHtml"
            }
        }

        // Tokenize and substitute <link href="*.css"> and <script src="*.js"> while recording exact line ranges
        val assetRegex = Regex(
            """(<link\s+[^>]*href=["']([^"'?#]+\.css)(?:[?#][^"']*)?["'][^>]*>)|(<script\s+[^>]*src=["']([^"'?#]+\.js)(?:[?#][^"']*)?["'][^>]*>\s*</script>)|(<!--POCKETPAL_BRIDGE_START-->[\s\S]*?<!--POCKETPAL_BRIDGE_END-->)""",
            RegexOption.IGNORE_CASE
        )

        var cursor = 0
        var htmlOrigLine = 1

        fun appendHtmlChunk(chunk: String) {
            if (chunk.isEmpty()) return
            val startBundled = currentLine()
            val lineSpan = chunk.count { it == '\n' }
            combined.append(chunk)
            mappings.add(
                SourceLineMapping(
                    fileName = "index.html",
                    bundledStartLine = startBundled,
                    bundledEndLine = startBundled + lineSpan,
                    originalStartLine = htmlOrigLine,
                    isInternalBridge = false
                )
            )
            htmlOrigLine += lineSpan
        }

        for (match in assetRegex.findAll(workingHtml)) {
            val prefix = workingHtml.substring(cursor, match.range.first)
            appendHtmlChunk(prefix)

            val cssRef = match.groupValues[2]
            val jsRef = match.groupValues[4]
            val bridgeBlock = match.groupValues[5]

            when {
                bridgeBlock.isNotEmpty() -> {
                    val bStart = currentLine()
                    combined.append(bridgeBlock)
                    val bEnd = currentLine()
                    mappings.add(
                        SourceLineMapping(
                            fileName = "debug_bridge",
                            bundledStartLine = bStart,
                            bundledEndLine = bEnd,
                            isInternalBridge = true
                        )
                    )
                }
                cssRef.isNotEmpty() -> {
                    val cssFile = safeResolve(project, cssRef)
                    if (cssFile != null && cssFile.exists()) {
                        val cssText = cssFile.readText()
                        combined.append("<style>\n")
                        val cStart = currentLine()
                        combined.append(cssText)
                        val cEnd = currentLine()
                        combined.append("\n</style>")
                        mappings.add(
                            SourceLineMapping(
                                fileName = cssFile.name,
                                bundledStartLine = cStart,
                                bundledEndLine = cEnd,
                                originalStartLine = 1
                            )
                        )
                        htmlOrigLine += match.value.count { it == '\n' }
                    } else {
                        appendHtmlChunk(match.value)
                    }
                }
                jsRef.isNotEmpty() -> {
                    val jsFile = safeResolve(project, jsRef)
                    if (jsFile != null && jsFile.exists()) {
                        val jsText = jsFile.readText().replace("</script>", "<\\/script>", ignoreCase = true)
                        combined.append("<script>\n")
                        val jStart = currentLine()
                        combined.append(jsText)
                        val jEnd = currentLine()
                        combined.append("\n</script>")
                        mappings.add(
                            SourceLineMapping(
                                fileName = jsFile.name,
                                bundledStartLine = jStart,
                                bundledEndLine = jEnd,
                                originalStartLine = 1
                            )
                        )
                        htmlOrigLine += match.value.count { it == '\n' }
                    } else {
                        appendHtmlChunk(match.value)
                    }
                }
            }
            cursor = match.range.last + 1
        }
        appendHtmlChunk(workingHtml.substring(cursor))

        PreviewBundleResult(
            html = combined.toString(),
            lineMappings = mappings,
            verificationToken = verificationToken
        )
    }

    private fun writeAtomicText(target: File, text: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, ".${target.name}.tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(text, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun jsonArrayToList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) add(arr.optString(i))
        }
    }

    private fun buildNativeInspectorHtml(project: CodingProjectEntity, dir: File): String {
        val files = dir.listFiles()?.filter { it.isFile && !it.name.startsWith(".") }?.sortedBy { it.name }.orEmpty()
        val hasLaunchSh = files.any { it.name == "launch.sh" }
        val launchText = files.firstOrNull { it.name == "launch.sh" }?.readText().orEmpty()
        val mainText = files.firstOrNull { it.name.endsWith(".py") || it.name.endsWith(".c") || it.name.endsWith(".lua") }?.readText().orEmpty()
        val has640x480 = mainText.contains("640") && mainText.contains("480")
        val hasJoystick = mainText.contains("joystick", ignoreCase = true) || mainText.contains("SDL", ignoreCase = true)
        val hasShebang = launchText.startsWith("#!/bin/")
        val escapedName = project.name.replace("<", "&lt;")
        val fileRows = files.joinToString("") { f ->
            "<li><code>${f.name}</code> (${f.length()} bytes)</li>"
        }
        return """
            <!DOCTYPE html>
            <html><head><meta charset="UTF-8"><link rel="icon" href="data:,"><meta name="viewport" content="width=device-width,initial-scale=1.0">
            <style>
              body { margin: 0; padding: 16px; background: #0f172a; color: #e2e8f0; font-family: system-ui, sans-serif; }
              .card { background: #1e293b; border: 1px solid #334155; border-radius: 12px; padding: 14px; margin-bottom: 12px; }
              h2 { margin: 0 0 6px; color: #5eead4; font-size: 18px; }
              .ok { color: #4ade80; font-weight: 600; }
              .warn { color: #fbbf24; font-weight: 600; }
              code { background: #0b1120; padding: 2px 6px; border-radius: 4px; color: #93c5fd; }
            </style></head>
            <body>
              <div class="card">
                <h2>Anbernic RG35XXSP Native App: $escapedName</h2>
                <p>This is a standalone Linux/ARM64 app bundle (not a browser webpage). Tap the ZIP export button in the toolbar to save a ready-to-deploy bundle for muOS, Knulli, or Anbernic Stock OS.</p>
              </div>
              <div class="card">
                <strong>Preflight Checks</strong>
                <ul>
                  <li class="${if (hasLaunchSh && hasShebang) "ok" else "warn"}">${if (hasLaunchSh && hasShebang) "PASS" else "CHECK"}: launch.sh entrypoint &amp; POSIX shebang</li>
                  <li class="${if (has640x480) "ok" else "warn"}">${if (has640x480) "PASS" else "INFO"}: 640x480 (4:3) RG35XXSP display configuration</li>
                  <li class="${if (hasJoystick) "ok" else "warn"}">${if (hasJoystick) "PASS" else "INFO"}: Joystick / SDL GameController / D-Pad handling</li>
                </ul>
              </div>
              <div class="card">
                <strong>Bundle Files (${files.size})</strong>
                <ul>$fileRows</ul>
              </div>
            </body></html>
        """.trimIndent()
    }

    private fun safeResolve(project: CodingProjectEntity, relativeName: String): File? {
        val clean = relativeName.trim().removePrefix("./")
        if (clean.isEmpty() || clean.contains("..") || clean.startsWith("/") || clean.contains("\\") || clean.startsWith(".")) return null
        val root = File(projectsRoot, project.rootDirName).canonicalFile
        val target = File(root, clean).canonicalFile
        return if (target.path.startsWith(root.path + File.separator)) target else null
    }

    private fun templateFiles(title: String, template: ProjectTemplate): Map<String, String> = when (template) {
        ProjectTemplate.WEB_APP -> mapOf(
            "index.html" to """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                  <meta charset="UTF-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
                  <title>$title</title>
                  <link rel="stylesheet" href="style.css" />
                </head>
                <body>
                  <main class="shell">
                    <header class="hero">
                      <span class="badge">OFFLINE WEB STUDIO</span>
                      <h1>$title</h1>
                      <p class="subtitle">Responsive interactive web app running 100% offline.</p>
                    </header>
                    <section class="card">
                      <label for="taskInput">Quick Note or Item</label>
                      <div class="input-row">
                        <input id="taskInput" type="text" placeholder="Type something to add..." />
                        <button id="addBtn" type="button">Add</button>
                      </div>
                      <ul id="itemList" class="list"></ul>
                    </section>
                  </main>
                  <script src="app.js"></script>
                </body>
                </html>
            """.trimIndent(),
            "style.css" to """
                :root { --bg: #0b1120; --card: #111827; --border: #1e293b; --accent: #38bdf8; --text: #f8fafc; --muted: #94a3b8; }
                * { box-sizing: border-box; margin: 0; padding: 0; }
                body { background: radial-gradient(circle at top, #172554, var(--bg) 55%); color: var(--text); font-family: system-ui, sans-serif; min-height: 100vh; padding: 20px; }
                .shell { max-width: 680px; margin: 0 auto; display: flex; flex-direction: column; gap: 16px; }
                .hero { padding: 20px; background: rgba(17,24,39,0.85); border: 1px solid var(--border); border-radius: 16px; }
                .badge { display: inline-block; font-size: 11px; font-weight: 700; letter-spacing: 0.08em; color: var(--accent); background: rgba(56,189,248,0.14); padding: 4px 10px; border-radius: 999px; margin-bottom: 8px; }
                .subtitle { color: var(--muted); margin-top: 6px; font-size: 14px; }
                .card { background: var(--card); border: 1px solid var(--border); border-radius: 16px; padding: 18px; display: flex; flex-direction: column; gap: 12px; }
                .input-row { display: flex; gap: 8px; }
                input { flex: 1; background: #0f172a; border: 1px solid var(--border); color: var(--text); border-radius: 10px; padding: 10px 12px; font-size: 15px; }
                button { background: var(--accent); color: #082f49; border: none; border-radius: 10px; padding: 10px 16px; font-weight: 700; cursor: pointer; }
                .list { list-style: none; display: flex; flex-direction: column; gap: 8px; }
                .list li { display: flex; justify-content: space-between; align-items: center; background: #0f172a; padding: 10px 12px; border-radius: 10px; border: 1px solid var(--border); }
            """.trimIndent(),
            "app.js" to """
                const input = document.getElementById('taskInput');
                const addBtn = document.getElementById('addBtn');
                const list = document.getElementById('itemList');
                const items = ['Tap Preview to interact', 'Edit HTML, CSS & JS in Studio'];

                function render() {
                  list.innerHTML = '';
                  items.forEach((txt, i) => {
                    const li = document.createElement('li');
                    const span = document.createElement('span');
                    span.textContent = txt;
                    const del = document.createElement('button');
                    del.type = 'button';
                    del.textContent = 'Remove';
                    del.onclick = () => { items.splice(i, 1); render(); };
                    li.appendChild(span);
                    li.appendChild(del);
                    list.appendChild(li);
                  });
                }

                addBtn.addEventListener('click', () => {
                  const val = input.value.trim();
                  if (!val) return;
                  items.unshift(val);
                  input.value = '';
                  render();
                });
                console.log('$title web app ready');
                render();
            """.trimIndent()
        )
        ProjectTemplate.RG35XXSP_PROCEDURAL_HTML -> AnbernicTemplates.proceduralHtmlDungeon(title)
        ProjectTemplate.RG35XXSP_NATIVE_PYGAME -> AnbernicTemplates.nativePygameApp(title)
        ProjectTemplate.SIDE_SCROLLER -> mapOf(
            "index.html" to """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                  <meta charset="UTF-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
                  <title>$title</title>
                  <link rel="stylesheet" href="style.css" />
                </head>
                <body>
                  <div id="hud">
                    <span id="score">Score: 0</span>
                    <span id="coins">Coins: 0</span>
                  </div>
                  <canvas id="game"></canvas>
                  <div id="controls">
                    <div id="joy"><div id="knob"></div></div>
                    <button id="jumpBtn">JUMP</button>
                  </div>
                  <button id="restartBtn" hidden>Play Again</button>
                  <script src="game.js"></script>
                </body>
                </html>
            """.trimIndent(),
            "style.css" to """
                * { box-sizing: border-box; margin: 0; padding: 0; user-select: none; -webkit-user-select: none; }
                body {
                  background: #0b1220;
                  color: #f8fafc;
                  font-family: system-ui, sans-serif;
                  height: 100vh;
                  display: flex;
                  flex-direction: column;
                  overflow: hidden;
                  touch-action: none;
                }
                #hud {
                  display: flex;
                  justify-content: space-between;
                  padding: 10px 16px;
                  background: #111827;
                  border-bottom: 1px solid #1e293b;
                  font-weight: 700;
                }
                #game { flex: 1; width: 100%; display: block; touch-action: none; }
                #controls {
                  height: 128px;
                  background: #0f172a;
                  border-top: 1px solid #1e293b;
                  display: flex;
                  align-items: center;
                  justify-content: space-between;
                  padding: 12px 24px;
                }
                #joy {
                  width: 96px;
                  height: 96px;
                  border-radius: 50%;
                  background: rgba(56, 189, 248, 0.16);
                  border: 2px solid #38bdf8;
                  position: relative;
                  touch-action: none;
                }
                #knob {
                  width: 40px;
                  height: 40px;
                  border-radius: 50%;
                  background: #38bdf8;
                  position: absolute;
                  left: 50%;
                  top: 50%;
                  transform: translate(-50%, -50%);
                }
                #jumpBtn {
                  padding: 20px 34px;
                  border: none;
                  border-radius: 16px;
                  background: #34d399;
                  color: #022c22;
                  font-size: 18px;
                  font-weight: 800;
                  touch-action: none;
                }
                #restartBtn {
                  position: fixed;
                  left: 50%;
                  top: 46%;
                  transform: translate(-50%, -50%);
                  padding: 14px 28px;
                  border: none;
                  border-radius: 14px;
                  background: #38bdf8;
                  color: #042f48;
                  font-size: 17px;
                  font-weight: 800;
                }
            """.trimIndent(),
            "game.js" to """
                const canvas = document.getElementById('game');
                const ctx = canvas.getContext('2d');
                const scoreEl = document.getElementById('score');
                const coinsEl = document.getElementById('coins');
                const joy = document.getElementById('joy');
                const knob = document.getElementById('knob');
                const jumpBtn = document.getElementById('jumpBtn');
                const restartBtn = document.getElementById('restartBtn');

                let w = 0, h = 0;
                function fit() { w = canvas.width = canvas.clientWidth; h = canvas.height = canvas.clientHeight; }
                window.addEventListener('resize', fit);
                fit();

                let moveX = 0, cameraX = 0, score = 0, coinsCount = 0, alive = true;
                const player = { x: 100, y: 100, w: 30, h: 42, vx: 0, vy: 0, grounded: false };
                let platforms = [], coins = [], spikes = [];

                function seedWorld() {
                  cameraX = 0; score = 0; coinsCount = 0; alive = true;
                  player.x = 100; player.y = 60; player.vx = 0; player.vy = 0;
                  platforms = []; coins = []; spikes = [];
                  for (let i = 0; i < 40; i++) {
                    const px = 220 + i * 210 + Math.random() * 40;
                    const py = h - 90 - (i % 3) * 58;
                    platforms.push({ x: px, y: py, w: 110, h: 14 });
                    coins.push({ x: px + 55, y: py - 24, r: 9, taken: false });
                    if (i > 0 && i % 2 === 0) spikes.push({ x: px + 145, w: 22, h: 24 });
                  }
                  restartBtn.hidden = true;
                }

                function doJump() {
                  if (alive && player.grounded) { player.vy = -12.5; player.grounded = false; }
                }

                function updateJoy(clientX) {
                  const rect = joy.getBoundingClientRect();
                  const maxR = rect.width / 2;
                  let dx = clientX - (rect.left + maxR);
                  if (dx > maxR) dx = maxR;
                  if (dx < -maxR) dx = -maxR;
                  knob.style.left = (maxR + dx) + 'px';
                  moveX = dx / maxR;
                }

                joy.addEventListener('pointerdown', (e) => { joy.setPointerCapture(e.pointerId); updateJoy(e.clientX); });
                joy.addEventListener('pointermove', (e) => { if (e.buttons > 0) updateJoy(e.clientX); });
                joy.addEventListener('pointerup', () => { moveX = 0; knob.style.left = '50%'; });
                joy.addEventListener('pointercancel', () => { moveX = 0; knob.style.left = '50%'; });
                jumpBtn.addEventListener('pointerdown', (e) => { e.preventDefault(); doJump(); });
                restartBtn.addEventListener('click', seedWorld);

                window.addEventListener('keydown', (e) => {
                  if (e.key === 'ArrowRight' || e.key === 'd') moveX = 1;
                  if (e.key === 'ArrowLeft' || e.key === 'a') moveX = -1;
                  if (e.key === 'ArrowUp' || e.key === 'w' || e.key === ' ') doJump();
                });
                window.addEventListener('keyup', (e) => {
                  if (['ArrowRight','d','ArrowLeft','a'].includes(e.key)) moveX = 0;
                });

                function loop() {
                  const groundY = h - 38;
                  if (alive) {
                    player.vx = moveX * 5.2;
                    player.x = Math.max(20, player.x + player.vx);
                    player.vy += 0.58;
                    const prevBottom = player.y + player.h;
                    player.y += player.vy;
                    player.grounded = false;

                    if (player.y + player.h >= groundY) {
                      player.y = groundY - player.h;
                      player.vy = 0;
                      player.grounded = true;
                    }
                    for (const p of platforms) {
                      if (player.x + player.w > p.x && player.x < p.x + p.w &&
                          prevBottom <= p.y + 6 && player.y + player.h >= p.y && player.vy >= 0) {
                        player.y = p.y - player.h;
                        player.vy = 0;
                        player.grounded = true;
                      }
                    }
                    cameraX = Math.max(0, player.x - w * 0.3);
                    score = Math.max(score, Math.floor(player.x / 10));

                    for (const c of coins) {
                      if (!c.taken && Math.hypot(player.x + player.w / 2 - c.x, player.y + player.h / 2 - c.y) < c.r + 18) {
                        c.taken = true;
                        coinsCount++;
                      }
                    }
                    for (const s of spikes) {
                      if (player.x + player.w - 4 > s.x && player.x + 4 < s.x + s.w &&
                          player.y + player.h > groundY - s.h + 4) {
                        alive = false;
                        restartBtn.hidden = false;
                        console.log('Hit obstacle at distance', score);
                      }
                    }
                    scoreEl.textContent = 'Score: ' + score;
                    coinsEl.textContent = 'Coins: ' + coinsCount;
                  }

                  // Sky & parallax hills
                  const grad = ctx.createLinearGradient(0, 0, 0, h);
                  grad.addColorStop(0, '#0f172a');
                  grad.addColorStop(1, '#1e3a8a');
                  ctx.fillStyle = grad;
                  ctx.fillRect(0, 0, w, h);

                  ctx.fillStyle = '#1e293b';
                  for (let i = -1; i < 6; i++) {
                    const hx = ((i * 220) - (cameraX * 0.3) % 220);
                    ctx.beginPath();
                    ctx.arc(hx + 110, groundY, 130, Math.PI, 0);
                    ctx.fill();
                  }

                  // Ground
                  ctx.fillStyle = '#059669';
                  ctx.fillRect(0, groundY, w, 6);
                  ctx.fillStyle = '#064e3b';
                  ctx.fillRect(0, groundY + 6, w, h - groundY);

                  ctx.save();
                  ctx.translate(-cameraX, 0);
                  ctx.fillStyle = '#38bdf8';
                  for (const p of platforms) ctx.fillRect(p.x, p.y, p.w, p.h);

                  ctx.fillStyle = '#fbbf24';
                  for (const c of coins) {
                    if (!c.taken) { ctx.beginPath(); ctx.arc(c.x, c.y, c.r, 0, Math.PI * 2); ctx.fill(); }
                  }

                  ctx.fillStyle = '#fb7185';
                  for (const s of spikes) {
                    ctx.beginPath();
                    ctx.moveTo(s.x, groundY);
                    ctx.lineTo(s.x + s.w / 2, groundY - s.h);
                    ctx.lineTo(s.x + s.w, groundY);
                    ctx.closePath();
                    ctx.fill();
                  }

                  // Player
                  ctx.fillStyle = alive ? '#34d399' : '#fb7185';
                  ctx.fillRect(player.x, player.y, player.w, player.h);
                  ctx.fillStyle = '#0f172a';
                  ctx.fillRect(player.x + 18, player.y + 8, 6, 6);
                  ctx.restore();

                  if (!alive) {
                    ctx.fillStyle = '#f8fafc';
                    ctx.font = 'bold 26px system-ui';
                    ctx.textAlign = 'center';
                    ctx.fillText('Game Over!', w / 2, h * 0.36);
                  }
                  requestAnimationFrame(loop);
                }
                seedWorld();
                console.log('Side-Scroller Runner ready');
                loop();
            """.trimIndent()
        )
        ProjectTemplate.ARCADE -> mapOf(
            "index.html" to """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                  <meta charset="UTF-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
                  <title>$title</title>
                  <link rel="stylesheet" href="style.css" />
                </head>
                <body>
                  <div id="hud">
                    <span id="score">Score: 0</span>
                    <span id="best">Best: 0</span>
                  </div>
                  <canvas id="game"></canvas>
                  <button id="restartBtn" hidden>Play Again</button>
                  <script src="game.js"></script>
                </body>
                </html>
            """.trimIndent(),
            "style.css" to """
                * { box-sizing: border-box; margin: 0; padding: 0; user-select: none; }
                body {
                  background: #090d1a;
                  color: #e2e8f0;
                  font-family: system-ui, sans-serif;
                  overflow: hidden;
                  touch-action: none;
                  display: flex;
                  flex-direction: column;
                  height: 100vh;
                }
                #hud {
                  display: flex;
                  justify-content: space-between;
                  padding: 12px 18px;
                  font-weight: 700;
                  font-size: 16px;
                  background: rgba(15, 23, 42, 0.85);
                  border-bottom: 1px solid #1e293b;
                }
                #game { flex: 1; width: 100%; display: block; }
                #restartBtn {
                  position: fixed;
                  left: 50%;
                  top: 56%;
                  transform: translate(-50%, -50%);
                  padding: 14px 28px;
                  border: none;
                  border-radius: 14px;
                  background: #38bdf8;
                  color: #042f48;
                  font-size: 17px;
                  font-weight: 800;
                }
            """.trimIndent(),
            "game.js" to """
                const canvas = document.getElementById('game');
                const ctx = canvas.getContext('2d');
                const scoreEl = document.getElementById('score');
                const bestEl = document.getElementById('best');
                const restartBtn = document.getElementById('restartBtn');

                let w = 0, h = 0;
                function resize() {
                  w = canvas.width = canvas.clientWidth;
                  h = canvas.height = canvas.clientHeight;
                }
                window.addEventListener('resize', resize);
                resize();

                let player = { x: w / 2, y: h * 0.8, r: 16 };
                let meteors = [];
                let stars = Array.from({ length: 40 }, () => ({
                  x: Math.random() * w, y: Math.random() * h, s: 1 + Math.random() * 2
                }));
                let score = 0, best = 0, alive = true, spawnTimer = 0;

                function resetGame() {
                  player.x = w / 2;
                  player.y = h * 0.8;
                  meteors = [];
                  score = 0;
                  alive = true;
                  restartBtn.hidden = true;
                  console.log('Game started');
                }

                canvas.addEventListener('pointermove', (e) => {
                  const rect = canvas.getBoundingClientRect();
                  player.x = Math.max(player.r, Math.min(w - player.r, e.clientX - rect.left));
                });
                canvas.addEventListener('pointerdown', (e) => {
                  const rect = canvas.getBoundingClientRect();
                  player.x = Math.max(player.r, Math.min(w - player.r, e.clientX - rect.left));
                });
                restartBtn.addEventListener('click', resetGame);

                function loop() {
                  ctx.fillStyle = '#090d1a';
                  ctx.fillRect(0, 0, w, h);

                  ctx.fillStyle = '#475569';
                  for (const st of stars) {
                    st.y += st.s;
                    if (st.y > h) { st.y = 0; st.x = Math.random() * w; }
                    ctx.fillRect(st.x, st.y, st.s, st.s);
                  }

                  if (alive) {
                    score += 1;
                    if (score > best) best = score;
                    scoreEl.textContent = 'Score: ' + score;
                    bestEl.textContent = 'Best: ' + best;

                    spawnTimer++;
                    if (spawnTimer > 22) {
                      spawnTimer = 0;
                      meteors.push({
                        x: Math.random() * (w - 30) + 15,
                        y: -20,
                        r: 12 + Math.random() * 14,
                        vy: 3.2 + Math.min(5, score / 450)
                      });
                    }

                    for (let i = meteors.length - 1; i >= 0; i--) {
                      const m = meteors[i];
                      m.y += m.vy;
                      ctx.beginPath();
                      ctx.arc(m.x, m.y, m.r, 0, Math.PI * 2);
                      ctx.fillStyle = '#fb7185';
                      ctx.fill();

                      const dx = m.x - player.x, dy = m.y - player.y;
                      if (Math.hypot(dx, dy) < m.r + player.r - 2) {
                        alive = false;
                        restartBtn.hidden = false;
                        console.log('Crash at score', score);
                      }
                      if (m.y > h + 40) meteors.splice(i, 1);
                    }
                  }

                  ctx.beginPath();
                  ctx.arc(player.x, player.y, player.r, 0, Math.PI * 2);
                  ctx.fillStyle = alive ? '#38bdf8' : '#fbbf24';
                  ctx.fill();

                  if (!alive) {
                    ctx.fillStyle = '#f8fafc';
                    ctx.font = 'bold 26px system-ui';
                    ctx.textAlign = 'center';
                    ctx.fillText('Game Over!', w / 2, h * 0.44);
                  }
                  requestAnimationFrame(loop);
                }
                console.log('Star Runner initialized');
                loop();
            """.trimIndent()
        )
        ProjectTemplate.PLATFORMER -> mapOf(
            "index.html" to """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                  <meta charset="UTF-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
                  <title>$title</title>
                  <link rel="stylesheet" href="style.css" />
                </head>
                <body>
                  <canvas id="c"></canvas>
                  <div id="controls">
                    <button id="leftBtn">◀</button>
                    <button id="jumpBtn">JUMP</button>
                    <button id="rightBtn">▶</button>
                  </div>
                  <script src="game.js"></script>
                </body>
                </html>
            """.trimIndent(),
            "style.css" to """
                * { margin: 0; padding: 0; box-sizing: border-box; user-select: none; }
                body { background: #0f172a; display: flex; flex-direction: column; height: 100vh; overflow: hidden; }
                #c { flex: 1; width: 100%; display: block; }
                #controls { display: flex; gap: 12px; padding: 12px; background: #1e293b; }
                button { flex: 1; padding: 16px; border: none; border-radius: 12px; background: #38bdf8; color: #042f48; font-weight: 800; font-size: 16px; }
            """.trimIndent(),
            "game.js" to """
                const c = document.getElementById('c');
                const ctx = c.getContext('2d');
                function fit() { c.width = c.clientWidth; c.height = c.clientHeight; }
                window.addEventListener('resize', fit); fit();
                const keys = { left: false, right: false };
                const bot = { x: 60, y: 120, vx: 0, vy: 0, size: 28, grounded: false };
                function bind(id, prop) {
                  const el = document.getElementById(id);
                  el.addEventListener('pointerdown', () => keys[prop] = true);
                  el.addEventListener('pointerup', () => keys[prop] = false);
                  el.addEventListener('pointerleave', () => keys[prop] = false);
                }
                bind('leftBtn', 'left'); bind('rightBtn', 'right');
                document.getElementById('jumpBtn').addEventListener('pointerdown', () => {
                  if (bot.grounded) { bot.vy = -12; bot.grounded = false; }
                });
                function tick() {
                  const floorY = c.height - 40;
                  bot.vx = (keys.right ? 4.5 : 0) - (keys.left ? 4.5 : 0);
                  bot.vy += 0.6;
                  bot.x = Math.max(0, Math.min(c.width - bot.size, bot.x + bot.vx));
                  bot.y += bot.vy;
                  if (bot.y + bot.size >= floorY) { bot.y = floorY - bot.size; bot.vy = 0; bot.grounded = true; }
                  ctx.fillStyle = '#0f172a'; ctx.fillRect(0, 0, c.width, c.height);
                  ctx.fillStyle = '#334155'; ctx.fillRect(0, floorY, c.width, 40);
                  ctx.fillStyle = '#34d399'; ctx.fillRect(bot.x, bot.y, bot.size, bot.size);
                  requestAnimationFrame(tick);
                }
                console.log('Hop Bot ready');
                tick();
            """.trimIndent()
        )
        ProjectTemplate.PUZZLE -> mapOf(
            "index.html" to """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                  <meta charset="UTF-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
                  <title>$title</title>
                  <link rel="stylesheet" href="style.css" />
                </head>
                <body>
                  <h2>$title</h2>
                  <p id="moves">Moves: 0</p>
                  <div id="grid"></div>
                  <script src="game.js"></script>
                </body>
                </html>
            """.trimIndent(),
            "style.css" to """
                body { background: #0a0f1c; color: #f1f5f9; font-family: system-ui, sans-serif; display: flex; flex-direction: column; align-items: center; justify-content: center; height: 100vh; gap: 12px; }
                #grid { display: grid; grid-template-columns: repeat(4, 68px); gap: 8px; }
                .tile { height: 68px; border-radius: 12px; border: none; font-size: 20px; font-weight: 800; background: #1e293b; color: #38bdf8; }
                .tile.on { background: #34d399; color: #022c22; }
            """.trimIndent(),
            "game.js" to """
                const grid = document.getElementById('grid');
                const movesEl = document.getElementById('moves');
                let state = Array.from({ length: 16 }, () => Math.random() > 0.5);
                let moves = 0;
                function toggle(idx) {
                  const r = Math.floor(idx / 4), c = idx % 4;
                  [[r,c],[r-1,c],[r+1,c],[r,c-1],[r,c+1]].forEach(([rr,cc]) => {
                    if (rr >= 0 && rr < 4 && cc >= 0 && cc < 4) state[rr*4+cc] = !state[rr*4+cc];
                  });
                  moves++;
                  movesEl.textContent = 'Moves: ' + moves;
                  render();
                }
                function render() {
                  grid.innerHTML = '';
                  state.forEach((on, i) => {
                    const b = document.createElement('button');
                    b.className = 'tile' + (on ? ' on' : '');
                    b.textContent = on ? '★' : '·';
                    b.onclick = () => toggle(i);
                    grid.appendChild(b);
                  });
                }
                console.log('Lights Puzzle ready');
                render();
            """.trimIndent()
        )
        ProjectTemplate.BLANK -> mapOf(
            "index.html" to """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                  <meta charset="UTF-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
                  <title>$title</title>
                  <link rel="stylesheet" href="style.css" />
                </head>
                <body>
                  <canvas id="canvas"></canvas>
                  <script src="game.js"></script>
                </body>
                </html>
            """.trimIndent(),
            "style.css" to "body { margin: 0; background: #0f172a; } canvas { display: block; width: 100vw; height: 100vh; }",
            "game.js" to "const c = document.getElementById('canvas'); const ctx = c.getContext('2d'); console.log('Blank canvas ready');"
        )
    }
}
