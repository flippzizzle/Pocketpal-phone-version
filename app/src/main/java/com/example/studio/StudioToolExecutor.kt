package com.example.studio

import org.json.JSONArray
import org.json.JSONObject

data class ToolCallRequest(
    val tool: String,
    val args: JSONObject
)

data class ToolExecutionOutcome(
    val tool: String,
    val success: Boolean,
    val modifiedFiles: Set<String> = emptySet(),
    val shouldRunPreview: Boolean = false,
    val shouldFinish: Boolean = false,
    val finishSummary: String = "",
    val claimedFixed: Boolean = false,
    val output: String
)

/**
 * Intelligent context budgeting (replaces arbitrary 2,200-char / 4-file truncation).
 * Includes full file manifest + complete source files within budget, and directs the AI to use
 * `read_file` / `search_files` tools for any additional files.
 */
object StudioContextBuilder {

    fun buildPromptContext(
        projectName: String,
        activeFileName: String,
        allFiles: Map<String, String>,
        deduplicatedErrors: List<DeduplicatedLogEntry>,
        validationReport: ValidationReport,
        history: PersistentDebugHistory?,
        maxBudgetChars: Int
    ): String {
        val totalChars = allFiles.values.sumOf { it.length }
        val errorFiles = deduplicatedErrors.mapNotNull { it.mappedFile.takeIf { f -> f.isNotBlank() } }.toSet() +
            validationReport.errors.map { it.fileName }.toSet()

        return buildString {
            appendLine("=== PROJECT MANIFEST ($projectName | ${allFiles.size} files | $totalChars total chars) ===")
            allFiles.entries.forEach { (name, text) ->
                val lineCount = text.count { it == '\n' } + 1
                val tag = buildList {
                    if (name == activeFileName) add("ACTIVE")
                    if (name in errorFiles) add("HAS_ERRORS")
                }.joinToString(",")
                val suffix = if (tag.isNotEmpty()) " [$tag]" else ""
                appendLine("- $name: $lineCount lines, ${text.length} chars$suffix")
            }

            val unresolvedHistory = history?.errorHistory?.filter { !it.resolved }.orEmpty()
            val recentAttempts = history?.repairAttempts?.takeLast(3).orEmpty()
            if (unresolvedHistory.isNotEmpty() || recentAttempts.isNotEmpty()) {
                appendLine()
                appendLine("=== PERSISTENT DEBUG CONTEXT ===")
                if (unresolvedHistory.isNotEmpty()) {
                    appendLine("Previously recorded unresolved errors:")
                    unresolvedHistory.takeLast(6).forEach { rec ->
                        val loc = if (rec.mappedLine != null) "${rec.mappedFile}:${rec.mappedLine}" else rec.mappedFile
                        appendLine("  * ($loc, seen ${rec.totalOccurrences}x) ${rec.message}")
                    }
                }
                if (recentAttempts.isNotEmpty()) {
                    appendLine("Recent repair attempts (avoid repeating failed edits):")
                    recentAttempts.forEach { att ->
                        appendLine("  * [${att.status.label}] Tools=${att.toolsExecuted.joinToString(",")} -> ${att.summary}")
                    }
                }
            }

            if (deduplicatedErrors.isNotEmpty() || !validationReport.isValid) {
                appendLine()
                appendLine("=== CURRENT ERRORS & DIAGNOSTICS ===")
                validationReport.errors.take(10).forEach { err ->
                    val loc = if (err.line != null) "${err.fileName}:${err.line}" else err.fileName
                    appendLine("- [STATIC] $loc (${err.code}): ${err.message}")
                }
                deduplicatedErrors.filter { it.severity != ConsoleSeverity.LOG }.takeLast(12).forEach { log ->
                    val countNote = if (log.occurrenceCount > 1) " [repeated x${log.occurrenceCount}]" else ""
                    val loc = log.displayLocation.ifBlank { "runtime" }
                    appendLine("- [RUNTIME ${log.severity.name}] $loc$countNote: ${log.message}")
                }
            }

            appendLine()
            appendLine("=== COMPLETE PROJECT FILES (BUDGET: $maxBudgetChars CHARS) ===")
            // Priority order: files with errors -> active file -> index.html -> game.js -> style.css -> rest
            val priorityOrder = allFiles.keys.sortedWith(
                compareByDescending<String> { it in errorFiles }
                    .thenByDescending { it == activeFileName }
                    .thenByDescending { it == "index.html" }
                    .thenByDescending { it == "game.js" || it == "main.py" }
                    .thenBy { it }
            )

            var usedChars = 0
            val omittedFiles = mutableListOf<String>()
            for (name in priorityOrder) {
                val content = allFiles[name].orEmpty()
                val formatted = formatNumberedFile(name, content)
                // Always include complete files rather than silently truncating mid-file!
                if (usedChars == 0 || usedChars + formatted.length <= maxBudgetChars) {
                    appendLine(formatted)
                    usedChars += formatted.length
                } else {
                    omittedFiles.add("$name (${content.count { it == '\n' } + 1} lines, ${content.length} chars)")
                }
            }

            if (omittedFiles.isNotEmpty()) {
                appendLine("NOTE: To preserve exact syntax, these files were NOT truncated and can be inspected via tool calls `read_file` or `search_files`:")
                omittedFiles.forEach { appendLine("  - $it") }
            }
        }.trim()
    }

    fun formatNumberedFile(name: String, content: String, startLine: Int = 1, endLine: Int? = null): String {
        val allLines = content.lines()
        val from = startLine.coerceIn(1, (allLines.size).coerceAtLeast(1))
        val to = (endLine ?: allLines.size).coerceIn(from, (allLines.size).coerceAtLeast(from))
        return buildString {
            appendLine("--- FILE: $name (lines $from..$to of ${allLines.size}) ---")
            for (lineNum in from..to) {
                val lineText = allLines.getOrNull(lineNum - 1) ?: ""
                appendLine("$lineNum: $lineText")
            }
            appendLine("--- END FILE: $name ---")
        }
    }
}

/**
 * Applies targeted patches without regenerating entire files unnecessarily.
 */
object TargetedPatcher {

    sealed class PatchResult {
        data class Success(val updatedContent: String, val matchDescription: String) : PatchResult()
        data class Failure(val reason: String) : PatchResult()
    }

    fun applySearchReplace(original: String, search: String, replace: String): PatchResult {
        if (search.isEmpty()) {
            return PatchResult.Failure("`search` block cannot be empty for patch_file.")
        }
        val normOriginal = original.replace("\r\n", "\n")
        val normSearch = search.replace("\r\n", "\n")
        val normReplace = replace.replace("\r\n", "\n")

        // 1. Exact match check
        val exactIndices = findAllOccurrences(normOriginal, normSearch)
        if (exactIndices.size == 1) {
            val idx = exactIndices.first()
            val updated = normOriginal.substring(0, idx) + normReplace + normOriginal.substring(idx + normSearch.length)
            return PatchResult.Success(updated, "Applied exact search/replace patch.")
        }
        if (exactIndices.size > 1) {
            return PatchResult.Failure("Ambiguous search block matched ${exactIndices.size} locations. Include more surrounding lines.")
        }

        // 2. Whitespace-trimmed line match fallback
        val origLines = normOriginal.lines()
        val searchLines = normSearch.lines().dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }
        if (searchLines.isEmpty()) {
            return PatchResult.Failure("Search block had no non-blank lines.")
        }
        val trimmedSearch = searchLines.map { it.trim() }
        val matchingStarts = mutableListOf<Int>()
        for (i in 0..(origLines.size - trimmedSearch.size)) {
            var allMatch = true
            for (j in trimmedSearch.indices) {
                if (origLines[i + j].trim() != trimmedSearch[j]) {
                    allMatch = false
                    break
                }
            }
            if (allMatch) matchingStarts.add(i)
        }
        if (matchingStarts.size == 1) {
            val startIdx = matchingStarts.first()
            val indent = origLines[startIdx].takeWhile { it == ' ' || it == '\t' }
            val replacementLines = normReplace.lines().mapIndexed { idx, line ->
                if (idx == 0 && line.isNotBlank() && !line.startsWith(indent) && !normReplace.startsWith(" ") && !normReplace.startsWith("\t")) {
                    indent + line
                } else {
                    line
                }
            }
            val resultLines = origLines.take(startIdx) + replacementLines + origLines.drop(startIdx + trimmedSearch.size)
            return PatchResult.Success(resultLines.joinToString("\n"), "Applied line-matched search/replace patch at line ${startIdx + 1}.")
        }
        if (matchingStarts.size > 1) {
            return PatchResult.Failure("Line-matched search block was ambiguous (${matchingStarts.size} matches). Include more context.")
        }

        return PatchResult.Failure("Search block not found in target file. Use read_file or search_files to inspect exact lines first.")
    }

    fun applyReplaceLines(original: String, startLine: Int, endLine: Int, newContent: String): PatchResult {
        val lines = original.replace("\r\n", "\n").lines()
        if (startLine < 1 || endLine < startLine || startLine > lines.size + 1) {
            return PatchResult.Failure("Invalid line range $startLine..$endLine for file with ${lines.size} lines.")
        }
        val clampedEnd = endLine.coerceAtMost(lines.size)
        val prefix = lines.take(startLine - 1)
        val suffix = lines.drop(clampedEnd)
        val inserted = newContent.replace("\r\n", "\n").lines()
        val combined = prefix + inserted + suffix
        return PatchResult.Success(combined.joinToString("\n"), "Replaced lines $startLine..$clampedEnd.")
    }

    private fun findAllOccurrences(text: String, needle: String): List<Int> {
        val indices = mutableListOf<Int>()
        var from = 0
        while (true) {
            val idx = text.indexOf(needle, startIndex = from)
            if (idx < 0) break
            indices.add(idx)
            from = idx + needle.length
        }
        return indices
    }
}

object StudioToolParser {

    private val fencedJsonRegex = Regex("```(?:tool_call|tool|json)?\\s*\\n([\\s\\S]*?)```", RegexOption.IGNORE_CASE)

    fun parseToolCalls(modelOutput: String): List<ToolCallRequest> {
        val calls = mutableListOf<ToolCallRequest>()

        // 1. Parse any fenced json / tool_call blocks
        fencedJsonRegex.findAll(modelOutput).forEach { match ->
            parseJsonPayload(match.groupValues[1].trim(), calls)
        }
        if (calls.isNotEmpty()) return calls

        // 2. Fallback: scan top-level JSON objects containing "tool"
        var idx = 0
        while (idx < modelOutput.length) {
            val braceStart = modelOutput.indexOf('{', startIndex = idx)
            if (braceStart < 0) break
            val braceEnd = findMatchingBrace(modelOutput, braceStart)
            if (braceEnd > braceStart) {
                val candidate = modelOutput.substring(braceStart, braceEnd + 1)
                if (candidate.contains("\"tool\"")) {
                    parseJsonPayload(candidate, calls)
                }
                idx = braceEnd + 1
            } else {
                break
            }
        }
        return calls
    }

    private fun parseJsonPayload(raw: String, out: MutableList<ToolCallRequest>) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return
        runCatching {
            if (trimmed.startsWith("[")) {
                val arr = JSONArray(trimmed)
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { obj -> extractToolObj(obj)?.let(out::add) }
                }
            } else if (trimmed.startsWith("{")) {
                val obj = JSONObject(trimmed)
                if (obj.has("tool_calls")) {
                    val arr = obj.optJSONArray("tool_calls") ?: JSONArray()
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { item -> extractToolObj(item)?.let(out::add) }
                    }
                } else {
                    extractToolObj(obj)?.let(out::add)
                }
            }
        }
    }

    private fun extractToolObj(obj: JSONObject): ToolCallRequest? {
        val name = obj.optString("tool", "").trim().lowercase()
        if (name.isEmpty()) return null
        val args = obj.optJSONObject("args") ?: obj.optJSONObject("arguments") ?: obj
        return ToolCallRequest(tool = name, args = args)
    }

    private fun findMatchingBrace(text: String, openIndex: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in openIndex until text.length) {
            val c = text[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (inString) {
                if (c == '\\') escaped = true
                else if (c == '"') inString = false
                continue
            }
            if (c == '"') inString = true
            else if (c == '{') depth++
            else if (c == '}') {
                depth--
                if (depth == 0) return i
            }
        }
        return -1
    }
}

/**
 * Executes structured Studio tools strictly against a transactional in-memory working copy of the
 * project files, validating filenames, content types, and syntax before accepting any edit.
 */
class StudioToolExecutor(
    initialFiles: Map<String, String>
) {
    private val workingFiles = initialFiles.toMutableMap()
    val modifiedFiles = linkedSetOf<String>()

    fun snapshotWorkingFiles(): Map<String, String> = workingFiles.toMap()

    fun execute(call: ToolCallRequest): ToolExecutionOutcome {
        val args = call.args
        return when (call.tool) {
            "list_files" -> {
                val summary = workingFiles.entries.joinToString("\n") { (name, content) ->
                    val lines = content.count { it == '\n' } + 1
                    "- $name ($lines lines, ${content.length} chars)"
                }
                ToolExecutionOutcome(call.tool, true, output = "Files (${workingFiles.size}):\n$summary")
            }

            "read_file" -> {
                val name = args.optString("name", args.optString("file", "")).trim()
                val content = workingFiles[name]
                    ?: return ToolExecutionOutcome(call.tool, false, output = "File '$name' not found. Available: ${workingFiles.keys.joinToString(", ")}")
                val startLine = args.optInt("startLine", 1)
                val endLine = if (args.has("endLine")) args.optInt("endLine") else null
                ToolExecutionOutcome(
                    tool = call.tool,
                    success = true,
                    output = StudioContextBuilder.formatNumberedFile(name, content, startLine, endLine)
                )
            }

            "search_files" -> {
                val query = args.optString("query", "").trim()
                if (query.isEmpty()) {
                    return ToolExecutionOutcome(call.tool, false, output = "search_files requires a non-empty 'query'.")
                }
                val targetFile = args.optString("name", "").trim()
                val filesToSearch = if (targetFile.isNotEmpty()) {
                    workingFiles.filterKeys { it == targetFile }
                } else {
                    workingFiles
                }
                val hits = mutableListOf<String>()
                filesToSearch.forEach { (name, text) ->
                    text.lines().forEachIndexed { idx, line ->
                        if (line.contains(query, ignoreCase = true)) {
                            hits.add("$name:${idx + 1}: ${line.trim().take(160)}")
                        }
                    }
                }
                val resultText = if (hits.isEmpty()) {
                    "No matches found for '$query'."
                } else {
                    "Matches (${hits.size}):\n" + hits.take(30).joinToString("\n")
                }
                ToolExecutionOutcome(call.tool, true, output = resultText)
            }

            "patch_file" -> {
                val name = args.optString("name", args.optString("file", "")).trim()
                val search = args.optString("search", "")
                val replace = args.optString("replace", "")
                if (!WebCodeValidator.isValidSafeFileName(name)) {
                    return ToolExecutionOutcome(call.tool, false, output = "Rejected invalid filename '$name'.")
                }
                val current = workingFiles[name]
                    ?: return ToolExecutionOutcome(call.tool, false, output = "Cannot patch missing file '$name'.")
                when (val patched = TargetedPatcher.applySearchReplace(current, search, replace)) {
                    is TargetedPatcher.PatchResult.Failure ->
                        ToolExecutionOutcome(call.tool, false, output = "Patch rejected on '$name': ${patched.reason}")
                    is TargetedPatcher.PatchResult.Success ->
                        validateAndStage(call.tool, name, patched.updatedContent, patched.matchDescription)
                }
            }

            "replace_lines" -> {
                val name = args.optString("name", args.optString("file", "")).trim()
                val startLine = args.optInt("startLine", -1)
                val endLine = args.optInt("endLine", -1)
                val newContent = args.optString("newContent", args.optString("replace", ""))
                if (!WebCodeValidator.isValidSafeFileName(name)) {
                    return ToolExecutionOutcome(call.tool, false, output = "Rejected invalid filename '$name'.")
                }
                val current = workingFiles[name]
                    ?: return ToolExecutionOutcome(call.tool, false, output = "Cannot patch missing file '$name'.")
                when (val patched = TargetedPatcher.applyReplaceLines(current, startLine, endLine, newContent)) {
                    is TargetedPatcher.PatchResult.Failure ->
                        ToolExecutionOutcome(call.tool, false, output = "replace_lines rejected on '$name': ${patched.reason}")
                    is TargetedPatcher.PatchResult.Success ->
                        validateAndStage(call.tool, name, patched.updatedContent, patched.matchDescription)
                }
            }

            "write_file", "create_file" -> {
                val name = args.optString("name", args.optString("file", "")).trim()
                val content = args.optString("content", "")
                if (!WebCodeValidator.isValidSafeFileName(name)) {
                    return ToolExecutionOutcome(call.tool, false, output = "Rejected unsafe or invalid filename '$name'.")
                }
                validateAndStage(call.tool, name, content, "Staged full content for $name.")
            }

            "validate_project" -> {
                val report = WebCodeValidator.validateProjectFiles(workingFiles)
                ToolExecutionOutcome(call.tool, report.isValid, output = report.summaryText())
            }

            "run_preview_test" -> {
                val report = WebCodeValidator.validateProjectFiles(workingFiles)
                if (!report.isValid) {
                    ToolExecutionOutcome(
                        tool = call.tool,
                        success = false,
                        output = "Cannot run preview while static errors exist:\n${report.summaryText()}"
                    )
                } else {
                    ToolExecutionOutcome(
                        tool = call.tool,
                        success = true,
                        shouldRunPreview = true,
                        output = "Static validation passed; triggering live Preview & functional tests."
                    )
                }
            }

            "finish" -> {
                val summary = args.optString("summary", "Completed edits.")
                val claimed = args.optBoolean("claimedFixed", false)
                ToolExecutionOutcome(
                    tool = call.tool,
                    success = true,
                    shouldFinish = true,
                    finishSummary = summary,
                    claimedFixed = claimed,
                    output = "Model requested finish: $summary"
                )
            }

            else -> ToolExecutionOutcome(call.tool, false, output = "Unknown tool '${call.tool}'.")
        }
    }

    private fun validateAndStage(tool: String, fileName: String, candidateContent: String, successMsg: String): ToolExecutionOutcome {
        val typeIssue = WebCodeValidator.validateContentMatchesFilename(fileName, candidateContent)
        if (typeIssue != null) {
            return ToolExecutionOutcome(
                tool = tool,
                success = false,
                output = "Rejected edit to '$fileName' (${typeIssue.code}): ${typeIssue.message}"
            )
        }

        val candidateMap = workingFiles.toMutableMap().apply { put(fileName, candidateContent) }
        val report = WebCodeValidator.validateProjectFiles(candidateMap)
        val fileErrors = report.errors.filter { it.fileName == fileName }
        if (fileErrors.isNotEmpty()) {
            val detail = fileErrors.joinToString("\n") { err ->
                val loc = if (err.line != null) "$fileName:${err.line}" else fileName
                "- $loc (${err.code}): ${err.message}"
            }
            return ToolExecutionOutcome(
                tool = tool,
                success = false,
                output = "Syntax/validation error in '$fileName' — edit NOT staged:\n$detail"
            )
        }

        workingFiles[fileName] = candidateContent
        modifiedFiles.add(fileName)
        return ToolExecutionOutcome(
            tool = tool,
            success = true,
            modifiedFiles = setOf(fileName),
            output = "$successMsg Static check OK for '$fileName'."
        )
    }
}
