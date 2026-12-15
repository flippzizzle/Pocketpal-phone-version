package com.example.studio

import com.example.ai.TokenBudget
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
 * Includes full file manifest + complete source files when they fit within the model token budget,
 * and falls back cleanly to exact-numbered focused error windows for very large single files so
 * LiteRT-LM's 4096-token limit is never exceeded.
 */
object StudioContextBuilder {

    private fun ValidationIssue.isTailTruncationError(): Boolean =
        code == "UNCLOSED_SCRIPT_TAG" ||
            code == "UNCLOSED_STYLE_TAG" ||
            code == "INCOMPLETE_HTML_EOF" ||
            message.contains("EOF", ignoreCase = true)

    fun buildPromptContext(
        projectName: String,
        activeFileName: String,
        allFiles: Map<String, String>,
        deduplicatedErrors: List<DeduplicatedLogEntry>,
        validationReport: ValidationReport,
        history: PersistentDebugHistory?,
        maxBudgetChars: Int,
        maxTokenBudget: Int = TokenBudget.STUDIO_CONTEXT_TOKEN_BUDGET
    ): String {
        val totalChars = allFiles.values.sumOf { it.length }
        val errorFiles = deduplicatedErrors.mapNotNull { it.mappedFile.takeIf { f -> f.isNotBlank() } }.toSet() +
            validationReport.errors.map { it.fileName }.toSet()
        val tailTruncatedFiles = validationReport.errors
            .filter { it.isTailTruncationError() }
            .map { it.fileName }
            .toSet()

        val activeErrMsgs = (validationReport.errors.map { it.message } +
            deduplicatedErrors.map { it.message }).toSet()

        val headerSection = buildString {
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

            // Compact persistent debug context (capped so repeated failed runs never bloat tokens)
            val unresolvedHistory = history?.errorHistory
                ?.filter { !it.resolved && it.message !in activeErrMsgs }
                .orEmpty()
                .takeLast(3)
            val recentAttempts = history?.repairAttempts
                ?.takeLast(2)
                .orEmpty()
            if (unresolvedHistory.isNotEmpty() || recentAttempts.isNotEmpty()) {
                appendLine()
                appendLine("=== PERSISTENT DEBUG CONTEXT ===")
                if (unresolvedHistory.isNotEmpty()) {
                    appendLine("Prior unresolved errors:")
                    unresolvedHistory.forEach { rec ->
                        val loc = if (rec.mappedLine != null) "${rec.mappedFile}:${rec.mappedLine}" else rec.mappedFile
                        appendLine("  * ($loc, ${rec.totalOccurrences}x) ${rec.message.take(100)}")
                    }
                }
                if (recentAttempts.isNotEmpty()) {
                    appendLine("Recent repair attempts (avoid repeating failing edits):")
                    recentAttempts.forEach { att ->
                        val tools = att.toolsExecuted.take(4).joinToString(",")
                        appendLine("  * [${att.status.label}] $tools -> ${att.summary.take(110)}")
                    }
                }
            }

            if (deduplicatedErrors.isNotEmpty() || !validationReport.isValid) {
                appendLine()
                appendLine("=== CURRENT ERRORS & DIAGNOSTICS ===")
                validationReport.errors.take(8).forEach { err ->
                    val loc = if (err.line != null) "${err.fileName}:${err.line}" else err.fileName
                    appendLine("- [STATIC] $loc (${err.code}): ${err.message}")
                }
                deduplicatedErrors.filter { it.severity != ConsoleSeverity.LOG }.takeLast(8).forEach { log ->
                    val countNote = if (log.occurrenceCount > 1) " [repeated x${log.occurrenceCount}]" else ""
                    val loc = log.displayLocation.ifBlank { "runtime" }
                    appendLine("- [RUNTIME ${log.severity.name}] $loc$countNote: ${log.message}")
                }

                // Provide exact unnumbered lines around top error spots (including referenced opening/declaration lines or file tail on EOF truncation)
                val openedLineRegex = Regex("""(?:opened|declared)\s+(?:on|at)\s+line\s+(\d+)""", RegexOption.IGNORE_CASE)
                val errorTargets = buildList {
                    validationReport.errors.forEach { err ->
                        if (err.fileName in allFiles) {
                            val fileLines = allFiles[err.fileName].orEmpty().lines().size.coerceAtLeast(1)
                            val targetLine = if (err.isTailTruncationError()) fileLines else err.line
                            add(err.fileName to targetLine)
                            val openedLine = openedLineRegex.find(err.message)?.groupValues?.get(1)?.toIntOrNull()
                            if (openedLine != null && openedLine in 1..fileLines) {
                                add(err.fileName to openedLine)
                            }
                        }
                    }
                    deduplicatedErrors.filter { it.severity == ConsoleSeverity.ERROR }.forEach { log ->
                        if (log.mappedFile in allFiles) add(log.mappedFile to log.mappedLine)
                    }
                }.distinct().take(3)
                if (errorTargets.isNotEmpty()) {
                    appendLine()
                    appendLine("EXACT LINES NEAR ERROR (copy verbatim into SEARCH without line numbers):")
                    errorTargets.forEach { (fName, errLine) ->
                        val lines = allFiles[fName].orEmpty().lines()
                        if (lines.isNotEmpty()) {
                            val isTailTarget = fName in tailTruncatedFiles && errLine == lines.size
                            val center = (errLine ?: lines.size).coerceIn(1, lines.size)
                            val from = if (isTailTarget) (lines.size - 5).coerceAtLeast(1) else (center - 3).coerceAtLeast(1)
                            val to = if (isTailTarget) lines.size else (center + 3).coerceAtMost(lines.size)
                            appendLine("FILE: $fName")
                            for (ln in from..to) {
                                appendLine(lines[ln - 1])
                            }
                            if (isTailTarget) {
                                appendLine("NOTE: '$fName' is truncated at EOF (line ${lines.size}). Copy the last 2 lines above into SEARCH and append the missing closing code + </script></body></html> in REPLACE.")
                            }
                        }
                    }
                }
            }
        }.trim()

        val effectiveTokenBudget = if (maxBudgetChars >= 10_000) {
            maxOf(maxTokenBudget, (maxBudgetChars / 4).coerceAtMost(2_900))
        } else {
            maxTokenBudget
        }
        val headerTokens = TokenBudget.estimateTokens(headerSection)
        var remainingTokens = (effectiveTokenBudget - headerTokens).coerceAtLeast(520)
        var remainingChars = (maxBudgetChars - headerSection.length).coerceAtLeast(1800)

        val priorityOrder = allFiles.keys.sortedWith(
            compareByDescending<String> { it in errorFiles }
                .thenByDescending { it == activeFileName }
                .thenByDescending { it == "index.html" }
                .thenByDescending { it == "game.js" || it == "main.py" }
                .thenBy { it }
        )

        val fileSections = mutableListOf<String>()
        val omittedFiles = mutableListOf<String>()
        val openedLineRegex = Regex("""(?:opened|declared)\s+(?:on|at)\s+line\s+(\d+)""", RegexOption.IGNORE_CASE)

        for (name in priorityOrder) {
            val content = allFiles[name].orEmpty()
            val formattedFull = formatNumberedFile(name, content)
            val fullTokens = TokenBudget.estimateTokens(formattedFull)

            if (formattedFull.length <= remainingChars && fullTokens <= remainingTokens) {
                fileSections.add(formattedFull)
                remainingChars -= formattedFull.length
                remainingTokens -= fullTokens
            } else {
                // Gather exact error lines (plus referenced opening brace lines & bottom tail for EOF files)
                // so oversized files stay focused on actionable lines within the 4096-token KV budget.
                val fileLineCount = content.lines().size.coerceAtLeast(1)
                val errLines = buildSet {
                    validationReport.errors.filter { it.fileName == name }.forEach { err ->
                        if (err.isTailTruncationError()) {
                            add(fileLineCount)
                        } else {
                            err.line?.let(::add)
                            openedLineRegex.find(err.message)?.groupValues?.get(1)?.toIntOrNull()
                                ?.takeIf { it in 1..fileLineCount }
                                ?.let(::add)
                        }
                    }
                    deduplicatedErrors.filter { it.mappedFile == name }.mapNotNull { it.mappedLine }.forEach(::add)
                }
                if (remainingTokens >= 240 && (errLines.isNotEmpty() || fileSections.isEmpty())) {
                    val focused = formatFocusedWindows(
                        name = name,
                        content = content,
                        focusLines = errLines,
                        maxTokens = remainingTokens.coerceAtLeast(360)
                    )
                    val focusedTok = TokenBudget.estimateTokens(focused)
                    if (focusedTok <= remainingTokens || fileSections.isEmpty()) {
                        fileSections.add(focused)
                        remainingChars = (remainingChars - focused.length).coerceAtLeast(0)
                        remainingTokens = (remainingTokens - focusedTok).coerceAtLeast(0)
                        continue
                    }
                }
                omittedFiles.add("$name (${content.count { it == '\n' } + 1} lines, ${content.length} chars)")
            }
        }

        return buildString {
            appendLine(headerSection)
            appendLine()
            appendLine("=== PROJECT SOURCE CODE ===")
            fileSections.forEach { appendLine(it) }
            if (omittedFiles.isNotEmpty()) {
                appendLine("NOTE: Additional files not inlined above; inspect anytime with `read_file` or `search_files`:")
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

    fun formatFocusedWindows(
        name: String,
        content: String,
        focusLines: Set<Int>,
        maxTokens: Int
    ): String {
        val allLines = content.lines()
        if (allLines.isEmpty()) return formatNumberedFile(name, content)

        val radii = if (focusLines.isEmpty()) {
            listOf(18 to 14, 10 to 10)
        } else {
            listOf(18 to 14, 12 to 9, 7 to 5, 3 to 3)
        }

        var lastRendered = ""
        for ((beforePad, afterPad) in radii) {
            val headEnd = minOf(if (beforePad >= 12) 12 else 6, allLines.size)
            val rawRanges = mutableListOf(1..headEnd)
            if (focusLines.isEmpty()) {
                val tailStart = (allLines.size - (beforePad + afterPad)).coerceAtLeast(1)
                rawRanges.add(tailStart..allLines.size)
            } else {
                focusLines.sorted().forEach { ln ->
                    val start = (ln - beforePad).coerceAtLeast(1)
                    val end = (ln + afterPad).coerceAtMost(allLines.size)
                    rawRanges.add(start..end)
                }
            }

            val sorted = rawRanges.sortedBy { it.first }
            val merged = mutableListOf<IntRange>()
            for (r in sorted) {
                if (merged.isEmpty() || r.first > merged.last().last + 3) {
                    merged.add(r)
                } else {
                    val prev = merged.removeAt(merged.lastIndex)
                    merged.add(prev.first..maxOf(prev.last, r.last))
                }
            }

            lastRendered = buildString {
                appendLine("--- FILE: $name (FOCUSED WINDOWS of ${allLines.size} lines; call read_file for other lines) ---")
                for (range in merged) {
                    appendLine("[lines ${range.first}..${range.last}]")
                    for (ln in range) {
                        appendLine("$ln: ${allLines[ln - 1]}")
                    }
                }
                appendLine("--- END FOCUSED FILE: $name ---")
            }
            if (TokenBudget.estimateTokens(lastRendered) <= maxTokens) {
                return lastRendered
            }
        }

        return TokenBudget.compactTextToTokenLimit(lastRendered, maxTokens)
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
        val normSearch = stripCopiedLineNumbersIfNeeded(normOriginal, search.replace("\r\n", "\n"))
        val normReplace = stripCopiedLineNumbersIfNeeded(normOriginal, replace.replace("\r\n", "\n"))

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
        val trimmedMatches = findLineWindowMatches(origLines, trimmedSearch) { origLine, targetLine ->
            origLine.trim() == targetLine
        }
        if (trimmedMatches.size == 1) {
            return applyMatchedLineWindow(origLines, trimmedMatches.first(), trimmedSearch.size, normReplace, "line-matched")
        }
        if (trimmedMatches.size > 1) {
            return PatchResult.Failure("Line-matched search block was ambiguous (${trimmedMatches.size} matches). Include more context.")
        }

        // 3. Collapsed internal whitespace match fallback (tolerates single vs double spaces)
        val collapsedSearch = trimmedSearch.map { collapseHorizontalWs(it) }
        val collapsedMatches = findLineWindowMatches(origLines, collapsedSearch) { origLine, targetLine ->
            collapseHorizontalWs(origLine) == targetLine
        }
        if (collapsedMatches.size == 1) {
            return applyMatchedLineWindow(origLines, collapsedMatches.first(), collapsedSearch.size, normReplace, "whitespace-normalized")
        }

        return PatchResult.Failure("Search block not found in target file. Use read_file or search_files to inspect exact lines first.")
    }

    private fun stripCopiedLineNumbersIfNeeded(original: String, block: String): String {
        val numberedLineRegex = Regex("""^\s*\d+:\s?""")
        val origHasNumbers = original.lines().count { numberedLineRegex.containsMatchIn(it) } >= 2
        if (origHasNumbers) return block

        val lines = block.lines()
        val nonBlank = lines.filter { it.isNotBlank() }
        if (nonBlank.isEmpty()) return block
        val numberedCount = nonBlank.count { numberedLineRegex.containsMatchIn(it) }
        val shouldStrip = (numberedCount == nonBlank.size) || (nonBlank.size >= 2 && numberedCount >= 2)
        if (!shouldStrip) return block

        return lines.joinToString("\n") { line ->
            if (line.isBlank()) line else line.replaceFirst(numberedLineRegex, "")
        }
    }

    private fun collapseHorizontalWs(s: String): String = s.trim().replace(Regex("""[ \t]+"""), " ")

    private fun findLineWindowMatches(
        origLines: List<String>,
        targetLines: List<String>,
        matcher: (String, String) -> Boolean
    ): List<Int> {
        if (targetLines.isEmpty() || targetLines.size > origLines.size) return emptyList()
        val hits = mutableListOf<Int>()
        for (i in 0..(origLines.size - targetLines.size)) {
            var allMatch = true
            for (j in targetLines.indices) {
                if (!matcher(origLines[i + j], targetLines[j])) {
                    allMatch = false
                    break
                }
            }
            if (allMatch) hits.add(i)
        }
        return hits
    }

    private fun applyMatchedLineWindow(
        origLines: List<String>,
        startIdx: Int,
        matchedCount: Int,
        normReplace: String,
        label: String
    ): PatchResult.Success {
        val indent = origLines[startIdx].takeWhile { it == ' ' || it == '\t' }
        val replacementLines = normReplace.lines().mapIndexed { idx, line ->
            if (idx == 0 && line.isNotBlank() && !line.startsWith(indent) && !normReplace.startsWith(" ") && !normReplace.startsWith("\t")) {
                indent + line
            } else {
                line
            }
        }
        val resultLines = origLines.take(startIdx) + replacementLines + origLines.drop(startIdx + matchedCount)
        return PatchResult.Success(resultLines.joinToString("\n"), "Applied $label search/replace patch at line ${startIdx + 1}.")
    }

    fun applyReplaceLines(original: String, startLine: Int, endLine: Int, newContent: String): PatchResult {
        val lines = original.replace("\r\n", "\n").lines()
        if (startLine < 1 || endLine < startLine || startLine > lines.size + 1) {
            return PatchResult.Failure("Invalid line range $startLine..$endLine for file with ${lines.size} lines.")
        }
        val clampedEnd = endLine.coerceAtMost(lines.size)
        val prefix = lines.take(startLine - 1)
        val suffix = lines.drop(clampedEnd)
        val inserted = stripCopiedLineNumbersIfNeeded(original, newContent.replace("\r\n", "\n")).lines()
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

    private val fencedJsonRegex = Regex("```(?:tool_call|tool|json)\\s*\\r?\\n([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
    private val searchReplaceBodyRegex = Regex(
        """[ \t]*<{4,8}\s*SEARCH[^\n]*\r?\n([\s\S]*?)\r?\n[ \t]*={4,8}[^\n]*\r?\n([\s\S]*?)\r?\n[ \t]*>{4,8}\s*REPLACE""",
        RegexOption.IGNORE_CASE
    )
    private val safeFileNamePattern = Regex(
        """([a-zA-Z0-9_-]+\.(?:html|htm|css|js|py|sh|c|h|cpp|lua|json|svg|txt|md))""",
        RegexOption.IGNORE_CASE
    )
    private val xmlPatchRegex = Regex(
        """<patch\s+(?:file|name)=["']([^"']+)["']\s*>\s*<search>([\s\S]*?)</search>\s*<replace>([\s\S]*?)</replace>\s*</patch>""",
        RegexOption.IGNORE_CASE
    )
    private val xmlFileWriteRegex = Regex(
        """<file\s+(?:file|name)=["']([^"']+)["']\s*>([\s\S]*?)</file>""",
        RegexOption.IGNORE_CASE
    )
    private val diffFenceRegex = Regex("```diff\\s*\\r?\\n([\\s\\S]*?)```", RegexOption.IGNORE_CASE)

    fun parseToolCalls(modelOutput: String): List<ToolCallRequest> {
        val cleanedOutput = com.example.ai.RepetitionGuard.stripThinkingTags(modelOutput)
        val calls = mutableListOf<ToolCallRequest>()

        // 1. Flexible JSON-free SEARCH/REPLACE blocks (handles blank lines, fences, **FILE: x**, or omitted filename)
        searchReplaceBodyRegex.findAll(cleanedOutput).forEach { m ->
            val fileName = findPrecedingFileName(cleanedOutput, m.range.first)
            val search = m.groupValues[1]
            val replace = m.groupValues[2]
            if (search.isNotEmpty()) {
                calls.add(
                    ToolCallRequest(
                        tool = "patch_file",
                        args = JSONObject().apply {
                            put("name", fileName)
                            put("search", search)
                            put("replace", replace)
                        }
                    )
                )
            }
        }

        // 2. XML <patch> and <file> blocks
        xmlPatchRegex.findAll(cleanedOutput).forEach { m ->
            val fileName = m.groupValues[1].trim()
            val search = m.groupValues[2].trim('\n', '\r')
            val replace = m.groupValues[3].trim('\n', '\r')
            if (fileName.isNotEmpty() && search.isNotEmpty()) {
                calls.add(
                    ToolCallRequest(
                        tool = "patch_file",
                        args = JSONObject().apply {
                            put("name", fileName)
                            put("search", search)
                            put("replace", replace)
                        }
                    )
                )
            }
        }
        xmlFileWriteRegex.findAll(cleanedOutput).forEach { m ->
            val fileName = m.groupValues[1].trim()
            val content = m.groupValues[2].trim('\n', '\r')
            if (fileName.isNotEmpty() && content.isNotBlank()) {
                calls.add(
                    ToolCallRequest(
                        tool = "write_file",
                        args = JSONObject().apply {
                            put("name", fileName)
                            put("content", content)
                        }
                    )
                )
            }
        }

        // 3. Standard unified ```diff hunks when no SEARCH/REPLACE block matched inside them
        if (calls.none { it.tool == "patch_file" }) {
            diffFenceRegex.findAll(cleanedOutput).forEach { dm ->
                parseUnifiedDiffBlock(cleanedOutput, dm.range.first, dm.groupValues[1], calls)
            }
        }

        // 4. Parse any fenced json / tool_call blocks (with tolerant sanitization for unescaped newlines/trailing commas)
        fencedJsonRegex.findAll(cleanedOutput).forEach { match ->
            parseJsonPayload(match.groupValues[1].trim(), calls)
        }
        if (calls.isNotEmpty()) return calls

        // 5. Fallback: scan top-level JSON objects containing "tool"
        var idx = 0
        while (idx < cleanedOutput.length) {
            val braceStart = cleanedOutput.indexOf('{', startIndex = idx)
            if (braceStart < 0) break
            val braceEnd = findMatchingBrace(cleanedOutput, braceStart)
            if (braceEnd > braceStart) {
                val candidate = cleanedOutput.substring(braceStart, braceEnd + 1)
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

    private fun findPrecedingFileName(fullText: String, searchMarkerStart: Int): String {
        val windowStart = (searchMarkerStart - 360).coerceAtLeast(0)
        val prefix = fullText.substring(windowStart, searchMarkerStart)
        val lines = prefix.lines()
        var inspectedNonFence = 0
        for (idx in lines.lastIndex downTo 0) {
            val raw = lines[idx].trim()
            if (raw.isEmpty()) continue
            if (raw.startsWith("```")) {
                safeFileNamePattern.find(raw.removePrefix("```"))?.let { return it.groupValues[1] }
                continue
            }
            if (raw.contains("<<<<<<<") || raw.contains(">>>>>>>")) break
            inspectedNonFence++
            safeFileNamePattern.findAll(raw).lastOrNull()?.let { return it.groupValues[1] }
            if (inspectedNonFence >= 5) break
        }
        return ""
    }

    private fun parseUnifiedDiffBlock(
        fullText: String,
        fenceStart: Int,
        diffBody: String,
        out: MutableList<ToolCallRequest>
    ) {
        var currentFile = findPrecedingFileName(fullText, fenceStart)
        val searchLines = mutableListOf<String>()
        val replaceLines = mutableListOf<String>()
        var inHunk = false

        fun flushHunk() {
            if (inHunk && searchLines.isNotEmpty()) {
                val searchText = searchLines.joinToString("\n")
                val replaceText = replaceLines.joinToString("\n")
                if (searchText != replaceText && searchText.isNotBlank()) {
                    out.add(
                        ToolCallRequest(
                            tool = "patch_file",
                            args = JSONObject().apply {
                                put("name", currentFile)
                                put("search", searchText)
                                put("replace", replaceText)
                            }
                        )
                    )
                }
            }
            searchLines.clear()
            replaceLines.clear()
        }

        diffBody.lines().forEach { line ->
            when {
                line.startsWith("--- ") || line.startsWith("+++ ") -> {
                    flushHunk()
                    inHunk = false
                    safeFileNamePattern.find(line)?.let { currentFile = it.groupValues[1] }
                }
                line.startsWith("@@") -> {
                    flushHunk()
                    inHunk = true
                }
                inHunk && line.startsWith("-") -> {
                    searchLines.add(line.drop(1))
                }
                inHunk && line.startsWith("+") -> {
                    replaceLines.add(line.drop(1))
                }
                inHunk && (line.startsWith(" ") || line.isEmpty()) -> {
                    val clean = if (line.startsWith(" ")) line.drop(1) else ""
                    searchLines.add(clean)
                    replaceLines.add(clean)
                }
            }
        }
        flushHunk()
    }

    private fun parseJsonPayload(raw: String, out: MutableList<ToolCallRequest>) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return
        val attempts = listOf(trimmed, sanitizeTolerantJson(trimmed))
        for (candidate in attempts) {
            val ok = runCatching {
                if (candidate.startsWith("[")) {
                    val arr = JSONArray(candidate)
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { obj -> extractToolObj(obj)?.let(out::add) }
                    }
                } else if (candidate.startsWith("{")) {
                    val obj = JSONObject(candidate)
                    if (obj.has("tool_calls")) {
                        val arr = obj.optJSONArray("tool_calls") ?: JSONArray()
                        for (i in 0 until arr.length()) {
                            arr.optJSONObject(i)?.let { item -> extractToolObj(item)?.let(out::add) }
                        }
                    } else {
                        extractToolObj(obj)?.let(out::add)
                    }
                }
                true
            }.getOrDefault(false)
            if (ok && out.isNotEmpty()) return
        }
    }

    /**
     * Repairs common JSON formatting slips from quantized 4B models:
     * literal newlines/tabs inside JSON string values and trailing commas before } or ].
     */
    private fun sanitizeTolerantJson(raw: String): String {
        val sb = StringBuilder(raw.length + 32)
        var inString = false
        var escaped = false
        for (i in raw.indices) {
            val c = raw[i]
            if (escaped) {
                sb.append(c)
                escaped = false
                continue
            }
            if (inString) {
                when (c) {
                    '\\' -> {
                        sb.append(c)
                        escaped = true
                    }
                    '"' -> {
                        sb.append(c)
                        inString = false
                    }
                    '\n' -> sb.append("\\n")
                    '\r' -> Unit
                    '\t' -> sb.append("\\t")
                    else -> sb.append(c)
                }
            } else {
                if (c == '"') inString = true
                sb.append(c)
            }
        }
        return sb.toString().replace(Regex(",\\s*([}\\]])"), "$1")
    }

    private fun extractToolObj(obj: JSONObject): ToolCallRequest? {
        val rawName = obj.optString("tool", "").trim().lowercase()
        if (rawName.isEmpty()) return null
        val name = when (rawName) {
            "edit_file", "apply_patch", "patch" -> "patch_file"
            "update_file", "create_file", "save_file" -> "write_file"
            "read", "open_file" -> "read_file"
            else -> rawName
        }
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
    initialFiles: Map<String, String>,
    private val defaultTargetFile: String? = null
) {
    private val workingFiles = initialFiles.toMutableMap()
    val modifiedFiles = linkedSetOf<String>()

    fun snapshotWorkingFiles(): Map<String, String> = workingFiles.toMap()

    private fun extractFileNameArg(args: JSONObject): String = listOf("name", "file", "filename", "file_path", "path")
        .firstNotNullOfOrNull { key -> args.optString(key, "").trim().takeIf { it.isNotEmpty() } }
        .orEmpty()

    private fun resolveTargetFileForSearch(explicitName: String, search: String): String {
        if (explicitName.isNotEmpty()) return explicitName
        val matchingFiles = workingFiles.entries.filter { (_, content) ->
            TargetedPatcher.applySearchReplace(content, search, search) is TargetedPatcher.PatchResult.Success
        }.map { it.key }
        if (matchingFiles.size == 1) return matchingFiles.single()
        if (defaultTargetFile != null && defaultTargetFile in matchingFiles) return defaultTargetFile
        return defaultTargetFile?.takeIf { it in workingFiles } ?: ""
    }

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
                val name = extractFileNameArg(args)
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
                val targetFile = extractFileNameArg(args)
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
                val explicitName = extractFileNameArg(args)
                val search = args.optString("search", args.optString("old", args.optString("old_text", "")))
                val replace = args.optString("replace", args.optString("new", args.optString("new_text", args.optString("replacement", ""))))
                val name = resolveTargetFileForSearch(explicitName, search)
                if (!WebCodeValidator.isValidSafeFileName(name)) {
                    return ToolExecutionOutcome(call.tool, false, output = "Could not determine target filename for patch (specified: '$explicitName'; available: ${workingFiles.keys.joinToString(", ")}).")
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
                val explicitName = extractFileNameArg(args)
                val name = explicitName.ifEmpty { defaultTargetFile.orEmpty() }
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
                val name = extractFileNameArg(args)
                val content = args.optString("content", "")
                if (!WebCodeValidator.isValidSafeFileName(name)) {
                    return ToolExecutionOutcome(call.tool, false, output = "Rejected unsafe or invalid filename '$name'.")
                }
                val completenessIssues = WebCodeValidator.validateCompleteness(mapOf(name to content))
                if (completenessIssues.isNotEmpty()) {
                    return ToolExecutionOutcome(
                        tool = call.tool,
                        success = false,
                        output = "Rejected incomplete/stub content for '$name': ${completenessIssues.joinToString("; ") { it.message }}"
                    )
                }
                validateAndStage(call.tool, name, content, "Staged full content for $name.", isFullWrite = true)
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

    private fun validateAndStage(
        tool: String,
        fileName: String,
        candidateContent: String,
        successMsg: String,
        isFullWrite: Boolean = false
    ): ToolExecutionOutcome {
        val typeIssue = WebCodeValidator.validateContentMatchesFilename(fileName, candidateContent)
        if (typeIssue != null) {
            return ToolExecutionOutcome(
                tool = tool,
                success = false,
                output = "Rejected edit to '$fileName' (${typeIssue.code}): ${typeIssue.message}"
            )
        }

        // Reject newly introduced truncation/stub placeholders even inside targeted patches
        val preStubs = workingFiles[fileName]?.let { WebCodeValidator.validateCompleteness(mapOf(fileName to it)) }.orEmpty()
        val postStubs = WebCodeValidator.validateCompleteness(mapOf(fileName to candidateContent))
        if (postStubs.size > preStubs.size || (isFullWrite && postStubs.isNotEmpty())) {
            return ToolExecutionOutcome(
                tool = tool,
                success = false,
                output = "Rejected incomplete/stub code in '$fileName': ${postStubs.joinToString("; ") { it.message }}"
            )
        }

        val preReport = WebCodeValidator.validateProjectFiles(workingFiles)
        val preFileErrors = preReport.errors.filter { it.fileName == fileName }

        val candidateMap = workingFiles.toMutableMap().apply { put(fileName, candidateContent) }
        val postReport = WebCodeValidator.validateProjectFiles(candidateMap)
        val postFileErrors = postReport.errors.filter { it.fileName == fileName }

        fun normalizedErrKey(err: ValidationIssue): String =
            "${err.code}|${err.message.replace(Regex("\\d+"), "#")}"

        if (postFileErrors.isNotEmpty()) {
            val preKeys = preFileErrors.map(::normalizedErrKey).toSet()
            val introducedNewKind = postFileErrors.any { normalizedErrKey(it) !in preKeys }
            val incrementalReduced = !isFullWrite &&
                preFileErrors.isNotEmpty() &&
                postFileErrors.size < preFileErrors.size &&
                !introducedNewKind

            if (!incrementalReduced) {
                val detail = postFileErrors.joinToString("\n") { err ->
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
            val remainingSummary = postFileErrors.take(4).joinToString("; ") { err ->
                "${err.fileName}:${err.line ?: "?"} ${err.code}"
            }
            return ToolExecutionOutcome(
                tool = tool,
                success = true,
                modifiedFiles = setOf(fileName),
                output = "$successMsg Incremental progress on '$fileName': static errors ${preFileErrors.size} -> ${postFileErrors.size} (remaining: $remainingSummary)."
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
