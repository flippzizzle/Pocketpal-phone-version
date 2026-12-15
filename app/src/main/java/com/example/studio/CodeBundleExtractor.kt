package com.example.studio

import com.example.ai.RepetitionGuard

data class ExtractedCodeBundle(
    val files: Map<String, String>,
    val isWebProject: Boolean,
    val isNativeAnbernicProject: Boolean = false,
    val rejectedBlocks: List<String> = emptyList(),
    val recoveredFromUnclosedFence: Boolean = false
)

/**
 * Extracts single or multi-file code blocks (HTML/CSS/JS as well as Python/Shell/C/Lua for Anbernic RG35XXSP)
 * from AI markdown responses, enforcing filename validity and language-to-filename type matching.
 */
object CodeBundleExtractor {

    private val blockRegex = Regex("```([^\\n`]*)\\n([\\s\\S]*?)```")
    private val fileNamePattern = Regex(
        """([a-zA-Z0-9_-]+\.(?:html|htm|css|js|py|sh|c|h|cpp|lua|json|svg|txt|md))""",
        RegexOption.IGNORE_CASE
    )
    private val beforeExampleHintRegex = Regex(
        """(?i)\b(before|broken|buggy|current(?:\s+buggy)?|original|problematic|failing|old\s+code|error\s+in)\b"""
    )

    fun extract(
        markdown: String,
        preferredExistingFiles: Map<String, String> = emptyMap()
    ): ExtractedCodeBundle? {
        val cleanedMarkdown = RepetitionGuard.stripThinkingTags(markdown)
        val rawMatches = blockRegex.findAll(cleanedMarkdown).map { match ->
            Triple(match.range, match.groupValues[1].trim(), match.groupValues[2].trim())
        }.toMutableList()

        // Recover an unclosed trailing code fence ONLY as a candidate flagged with recoveredFromUnclosedFence = true
        val lastMatchEnd = rawMatches.lastOrNull()?.first?.last?.plus(1) ?: 0
        val tail = cleanedMarkdown.substring(lastMatchEnd)
        val openFenceInTail = Regex("```([^\\n`]*)\\n([\\s\\S]{40,})$").find(tail)
        var usedUnclosedFence = false
        if (openFenceInTail != null) {
            val absStart = lastMatchEnd + openFenceInTail.range.first
            val absEnd = lastMatchEnd + openFenceInTail.range.last
            rawMatches.add(
                Triple(
                    absStart..absEnd,
                    openFenceInTail.groupValues[1].trim(),
                    openFenceInTail.groupValues[2].trim()
                )
            )
            usedUnclosedFence = true
        }

        // Recover unfenced raw HTML documents (<!DOCTYPE html>... or <html...>) when Gemma omits ``` fences
        if (rawMatches.isEmpty()) {
            val unfencedStart = Regex("(?i)(?:<!DOCTYPE\\s+html\\b|<html\\b)").find(cleanedMarkdown)
            if (unfencedStart != null) {
                val htmlTail = cleanedMarkdown.substring(unfencedStart.range.first)
                val htmlEnd = Regex("(?i)</html>").find(htmlTail)
                if (htmlEnd != null) {
                    val endOffset = unfencedStart.range.first + htmlEnd.range.last + 1
                    val candidate = cleanedMarkdown.substring(unfencedStart.range.first, endOffset).trim()
                    if (candidate.length >= 40) {
                        rawMatches.add(Triple(unfencedStart.range.first until endOffset, "html index.html", candidate))
                    }
                } else {
                    val candidate = htmlTail.trim()
                    if (candidate.length >= 80) {
                        val endOffset = cleanedMarkdown.length
                        rawMatches.add(Triple(unfencedStart.range.first until endOffset, "html index.html", candidate))
                        usedUnclosedFence = true
                    }
                }
            }
        }

        if (rawMatches.isEmpty()) return null

        val files = linkedMapOf<String, String>()
        val previousMarkedBeforeOrInvalid = mutableMapOf<String, Boolean>()
        val rejected = mutableListOf<String>()
        var lastEnd = 0

        for ((range, fenceInfo, code) in rawMatches) {
            val langToken = fenceInfo.substringBefore(':').substringBefore(' ').trim().lowercase()
            val headerAfterFence = fenceInfo.drop(langToken.length).trim(':', ' ', '\t')

            val contextBefore = cleanedMarkdown.substring(lastEnd, range.first).takeLast(360)
            if (langToken == "tool_call" || langToken == "tool" || langToken == "patch" || langToken == "diff") {
                lastEnd = range.last + 1
                continue
            }
            if (code.contains("<<<<<<< SEARCH") || code.contains(">>>>>>> REPLACE")) {
                lastEnd = range.last + 1
                continue
            }
            if (langToken == "json" && !hasAdjacentFileRef(contextBefore, headerAfterFence, code, ".json")) {
                lastEnd = range.last + 1
                continue
            }

            if (code.length < 15) {
                lastEnd = range.last + 1
                continue
            }

            var targetName = inferFileName(
                lang = langToken,
                fenceHint = headerAfterFence,
                contextBefore = contextBefore,
                code = code,
                alreadyFound = files,
                preferredExistingFiles = preferredExistingFiles
            )

            // Validate filename safety & content-type match; auto-correct if contextBefore named the wrong file
            val mismatch = WebCodeValidator.validateContentMatchesFilename(targetName, code)
            if (mismatch != null) {
                val byContent = inferFileNameFromContentOnly(langToken, code, files, preferredExistingFiles)
                if (byContent != null && WebCodeValidator.validateContentMatchesFilename(byContent, code) == null) {
                    targetName = byContent
                } else {
                    rejected.add("Skipped '$targetName': ${mismatch.message}")
                    lastEnd = range.last + 1
                    continue
                }
            }

            if (!WebCodeValidator.isValidSafeFileName(targetName)) {
                rejected.add("Skipped invalid filename '$targetName'")
                lastEnd = range.last + 1
                continue
            }

            val recentHeadingLines = contextBefore.lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .takeLast(3)
                .joinToString(" ")
            val isBeforeExample = beforeExampleHintRegex.containsMatchIn(recentHeadingLines) &&
                !recentHeadingLines.contains("fixed", ignoreCase = true) &&
                !recentHeadingLines.contains("after", ignoreCase = true) &&
                !recentHeadingLines.contains("updated", ignoreCase = true)

            val candidateHasSyntaxErrors = WebCodeValidator.validateProjectFiles(mapOf(targetName to code))
                .errors
                .any { it.fileName == targetName && it.code != "MISSING_DOM_ID" && it.code != "MISSING_CSS_REF" && it.code != "MISSING_JS_REF" }

            val existing = files[targetName]
            if (existing == null) {
                files[targetName] = code
                previousMarkedBeforeOrInvalid[targetName] = isBeforeExample || candidateHasSyntaxErrors
            } else if (!isBeforeExample) {
                val prevWasBad = previousMarkedBeforeOrInvalid[targetName] == true
                val reasonableSizeForUpdate = code.length >= existing.length ||
                    (!candidateHasSyntaxErrors && code.length >= (existing.length * 45) / 100) ||
                    prevWasBad
                if (reasonableSizeForUpdate) {
                    files[targetName] = code
                    previousMarkedBeforeOrInvalid[targetName] = candidateHasSyntaxErrors
                }
            }
            lastEnd = range.last + 1
        }

        if (files.isEmpty()) return null
        val isWeb = files.keys.any {
            it.endsWith(".html", ignoreCase = true) ||
                it.endsWith(".htm", ignoreCase = true) ||
                it.endsWith(".css", ignoreCase = true) ||
                it.endsWith(".js", ignoreCase = true)
        }
        val isNativeAnbernic = !isWeb && files.keys.any {
            it.endsWith(".sh", ignoreCase = true) ||
                it.endsWith(".py", ignoreCase = true) ||
                it.endsWith(".c", ignoreCase = true) ||
                it.endsWith(".cpp", ignoreCase = true) ||
                it.endsWith(".lua", ignoreCase = true)
        }
        return ExtractedCodeBundle(
            files = files,
            isWebProject = isWeb,
            isNativeAnbernicProject = isNativeAnbernic,
            rejectedBlocks = rejected,
            recoveredFromUnclosedFence = usedUnclosedFence
        )
    }

    /**
     * Returns true when a generated coding response was cut off mid-file (unclosed code fence,
     * unclosed `<script>`/`<style>`/`</html>`, unclosed JS bracket at EOF, or missing linked asset).
     */
    fun needsContinuation(
        markdown: String,
        preferredExistingFiles: Map<String, String> = emptyMap()
    ): Boolean {
        val bundle = extract(markdown, preferredExistingFiles) ?: return false
        if (bundle.recoveredFromUnclosedFence) return true
        val completeness = WebCodeValidator.validateCompleteness(bundle.files)
        if (completeness.any { it.code == "INCOMPLETE_HTML_EOF" }) return true
        val report = WebCodeValidator.validateProjectFiles(bundle.files)
        return report.errors.any { err ->
            err.code == "UNCLOSED_SCRIPT_TAG" ||
                err.code == "UNCLOSED_STYLE_TAG" ||
                err.code == "JS_UNCLOSED_BRACKET" ||
                err.code == "MISSING_JS_REF" ||
                err.code == "MISSING_CSS_REF" ||
                err.message.contains("EOF", ignoreCase = true)
        }
    }

    /**
     * Compact tail excerpt used to anchor a seamless continuation generation inside small KV windows.
     */
    fun tailAnchorForContinuation(text: String, maxLines: Int = 32, maxChars: Int = 1_500): String {
        val cleaned = RepetitionGuard.stripThinkingTags(text).trimEnd()
        val lines = cleaned.lines().takeLast(maxLines)
        val joined = lines.joinToString("\n")
        return if (joined.length > maxChars) joined.takeLast(maxChars) else joined
    }

    /**
     * Stitches a continuation chunk onto a truncated markdown/code response:
     * strips <thought> blocks, drops redundant opening ``` fences when the base already has an open fence,
     * removes overlapping repeated anchor lines, and closes dangling trailing code fences when HTML ends.
     */
    fun stitchContinuation(original: String, continuation: String): String {
        val baseRaw = RepetitionGuard.stripThinkingTags(original).trimEnd('\r', '\n')
        var cont = RepetitionGuard.stripThinkingTags(continuation)
            .replace("\r\n", "\n")
            .trimStart('\r', '\n')
        if (cont.isBlank()) return baseRaw

        // Count opening/closing ``` fence lines in base to know whether we are currently inside an open fence
        val baseLines = baseRaw.lines()
        val fenceCount = baseLines.count { it.trimStart().startsWith("```") }
        val baseHasOpenFence = (fenceCount % 2) == 1

        if (baseHasOpenFence) {
            // Drop accidental duplicate opening fence emitted at the start of continuation
            val firstLine = cont.lineSequence().firstOrNull()?.trimStart().orEmpty()
            if (firstLine.startsWith("```") && firstLine.length <= 32) {
                cont = cont.substringAfter('\n', missingDelimiterValue = "")
            }
        }
        if (cont.isBlank()) return baseRaw

        // Trim overlapping lines if the model repeated 1..6 trailing anchor lines
        val contLines = cont.lines()
        val nonEmptyBaseTail = baseLines.filter { it.isNotBlank() }
        var overlapCount = 0
        val maxCheck = minOf(6, baseLines.size, contLines.size)
        for (k in maxCheck downTo 1) {
            val baseSlice = baseLines.takeLast(k).map { it.trim() }
            val contSlice = contLines.take(k).map { it.trim() }
            if (baseSlice.any { it.isNotEmpty() } && baseSlice == contSlice) {
                overlapCount = k
                break
            }
        }
        if (overlapCount == 0 && nonEmptyBaseTail.isNotEmpty()) {
            // Also check single last non-blank line repeated as line 0 of continuation
            val firstNonEmptyContIdx = contLines.indexOfFirst { it.isNotBlank() }
            if (firstNonEmptyContIdx in 0..2 &&
                contLines[firstNonEmptyContIdx].trim() == nonEmptyBaseTail.last().trim() &&
                contLines[firstNonEmptyContIdx].trim().length >= 6
            ) {
                overlapCount = firstNonEmptyContIdx + 1
            }
        }

        val remainingCont = if (overlapCount > 0) {
            contLines.drop(overlapCount).joinToString("\n")
        } else {
            cont
        }
        if (remainingCont.isBlank()) return baseRaw

        val stitched = if (overlapCount > 0 || original.endsWith("\n")) {
            "$baseRaw\n$remainingCont"
        } else {
            val lastChar = baseRaw.lastOrNull()
            val firstChar = remainingCont.firstOrNull()
            val needsNewline = lastChar != null && !lastChar.isWhitespace() &&
                (lastChar in setOf(';', '}', '>') ||
                    remainingCont.startsWith("</") ||
                    remainingCont.startsWith("<script") ||
                    remainingCont.startsWith("</script") ||
                    remainingCont.startsWith("</body") ||
                    remainingCont.startsWith("</html") ||
                    remainingCont.startsWith("```") ||
                    (firstChar != null && firstChar == '<'))
            if (needsNewline) "$baseRaw\n$remainingCont" else "$baseRaw$remainingCont"
        }

        val finalFenceCount = stitched.lines().count { it.trimStart().startsWith("```") }
        return if ((finalFenceCount % 2) == 1 && stitched.contains("</html>", ignoreCase = true)) {
            "$stitched\n```"
        } else {
            stitched
        }
    }

    /**
     * Ensures web projects always have `index.html` by promoting any primary `.html`/`.htm` file
     * (e.g. `bounce_ball.html`) cleanly even when companion `.css`/`.js` files exist, or generating
     * an `index.html` wrapper only if no HTML file is present at all.
     */
    fun promotePrimaryHtmlToIndex(
        files: MutableMap<String, String>,
        projectTitle: String,
        isWebPage: Boolean = false
    ) {
        if ("index.html" in files) return
        val existingHtmlKey = files.keys.firstOrNull {
            it.endsWith(".html", ignoreCase = true) || it.endsWith(".htm", ignoreCase = true)
        }
        if (existingHtmlKey != null) {
            var htmlBody = files.remove(existingHtmlKey).orEmpty()
            val cssFiles = files.keys.filter { it.endsWith(".css", ignoreCase = true) }
            val jsFiles = files.keys.filter { it.endsWith(".js", ignoreCase = true) }

            cssFiles.forEach { cssName ->
                if (!htmlBody.contains(cssName, ignoreCase = true) && htmlBody.contains("</head>", ignoreCase = true)) {
                    htmlBody = htmlBody.replaceFirst(
                        Regex("</head>", RegexOption.IGNORE_CASE),
                        "<link rel=\"stylesheet\" href=\"$cssName\">\n</head>"
                    )
                }
            }
            jsFiles.forEach { jsName ->
                if (!htmlBody.contains(jsName, ignoreCase = true) && htmlBody.contains("</body>", ignoreCase = true)) {
                    htmlBody = htmlBody.replaceFirst(
                        Regex("</body>", RegexOption.IGNORE_CASE),
                        "<script src=\"$jsName\"></script>\n</body>"
                    )
                }
            }
            files["index.html"] = htmlBody
        } else {
            val scriptName = listOf("app.js", "game.js").firstOrNull { it in files }
                ?: files.keys.firstOrNull { it.endsWith(".js", ignoreCase = true) }
            val hasCss = "style.css" in files
            val cssName = if (hasCss) "style.css" else files.keys.firstOrNull { it.endsWith(".css", ignoreCase = true) }
            files["index.html"] = buildString {
                appendLine("<!DOCTYPE html>")
                appendLine("<html lang=\"en\"><head><meta charset=\"UTF-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1.0,maximum-scale=1.0,user-scalable=no\"><title>$projectTitle</title>")
                if (cssName != null) appendLine("<link rel=\"stylesheet\" href=\"$cssName\">")
                appendLine("</head><body>")
                if (isWebPage) {
                    appendLine("<main id=\"app\"></main>")
                } else {
                    appendLine("<canvas id=\"game\"></canvas>")
                }
                if (scriptName != null) appendLine("<script src=\"$scriptName\"></script>")
                appendLine("</body></html>")
            }
        }
    }

    private fun hasAdjacentFileRef(contextBefore: String, fenceHint: String, code: String, ext: String): Boolean {
        if (fenceHint.lowercase().endsWith(ext)) return true
        val tailLines = contextBefore.lines().map { it.trim() }.filter { it.isNotEmpty() }.takeLast(4)
        if (tailLines.any { it.lowercase().contains(ext) }) return true
        val firstCodeLine = code.lineSequence().firstOrNull().orEmpty().lowercase()
        return firstCodeLine.contains(ext)
    }

    private fun inferFileName(
        lang: String,
        fenceHint: String,
        contextBefore: String,
        code: String,
        alreadyFound: Map<String, String>,
        preferredExistingFiles: Map<String, String>
    ): String {
        // 1. Filename embedded directly in fence header (e.g. ```js game.js or ```javascript:levels.js)
        fileNamePattern.find(fenceHint)?.let { return it.groupValues[1] }

        // 2. First line comment inside the code block (e.g. // levels.js or <!-- index.html -->)
        val firstLine = code.lineSequence().firstOrNull()?.trim().orEmpty()
        if (firstLine.startsWith("//") || firstLine.startsWith("/*") || firstLine.startsWith("<!--") || firstLine.startsWith("#")) {
            fileNamePattern.find(firstLine)?.let { return it.groupValues[1] }
        }

        // 3. Inspect up to 6 non-empty lines directly preceding the code block
        val immediateContext = contextBefore.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .takeLast(6)
            .joinToString("\n")
        val explicitNameMatch = fileNamePattern.findAll(immediateContext).lastOrNull()
        if (explicitNameMatch != null) {
            return explicitNameMatch.groupValues[1]
        }

        return inferFileNameFromContentOnly(lang, code, alreadyFound, preferredExistingFiles)
            ?: if ("index.html" !in alreadyFound) "index.html" else "module_${alreadyFound.size + 1}.txt"
    }

    private fun inferFileNameFromContentOnly(
        lang: String,
        code: String,
        alreadyFound: Map<String, String> = emptyMap(),
        preferredExistingFiles: Map<String, String> = emptyMap()
    ): String? {
        val lower = code.lowercase()
        val hasCanvasOrGameHints = lower.contains("requestanimationframe") ||
            lower.contains("getcontext('2d')") ||
            lower.contains("getcontext(\"2d\")") ||
            lower.contains("fillrect(") ||
            lower.contains("canvas")

        val existingJsFiles = preferredExistingFiles.keys.filter { it.endsWith(".js", ignoreCase = true) }
        val existingCssFiles = preferredExistingFiles.keys.filter { it.endsWith(".css", ignoreCase = true) }
        val existingHtmlFiles = preferredExistingFiles.keys.filter {
            it.endsWith(".html", ignoreCase = true) || it.endsWith(".htm", ignoreCase = true)
        }

        val defaultJsName = when {
            existingJsFiles.size == 1 -> existingJsFiles.first()
            "game.js" in existingJsFiles && hasCanvasOrGameHints -> "game.js"
            "app.js" in existingJsFiles && !hasCanvasOrGameHints -> "app.js"
            "game.js" !in alreadyFound && hasCanvasOrGameHints -> "game.js"
            "app.js" !in alreadyFound && !hasCanvasOrGameHints -> "app.js"
            "game.js" !in alreadyFound -> "game.js"
            else -> "module_${alreadyFound.size + 1}.js"
        }
        val defaultCssName = existingCssFiles.firstOrNull() ?: "style.css"
        val defaultHtmlName = if ("index.html" in existingHtmlFiles || existingHtmlFiles.isEmpty()) {
            "index.html"
        } else {
            existingHtmlFiles.first()
        }

        return when {
            lang in setOf("html", "htm") || lower.contains("<!doctype") || lower.contains("<html") -> defaultHtmlName
            lang == "css" -> defaultCssName
            lang == "svg" -> if ("icon.svg" !in alreadyFound) "icon.svg" else "graphic_${alreadyFound.size + 1}.svg"
            lang in setOf("js", "javascript") -> defaultJsName
            lang in setOf("sh", "bash", "shell") || code.startsWith("#!/bin/sh") || code.startsWith("#!/bin/bash") -> "launch.sh"
            lang in setOf("py", "python", "python3") || code.contains("import pygame") || code.contains("def main(") -> "main.py"
            lang in setOf("c", "cpp", "c++") -> if (lang == "c") "main.c" else "main.cpp"
            lang == "lua" -> "main.lua"
            lower.contains("requestanimationframe") || lower.contains("document.getelementbyid") || lower.contains("addeventlistener") || lower.contains("queryselector") -> defaultJsName
            code.contains("{") && code.contains("}") && !code.contains("function ") && !code.contains("const ") && !code.contains("let ") && !code.contains("=>") -> defaultCssName
            else -> null
        }
    }
}
