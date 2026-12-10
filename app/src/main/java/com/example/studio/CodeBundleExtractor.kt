package com.example.studio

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

    fun extract(markdown: String): ExtractedCodeBundle? {
        val rawMatches = blockRegex.findAll(markdown).map { match ->
            Triple(match.range, match.groupValues[1].trim(), match.groupValues[2].trim())
        }.toMutableList()

        // Recover an unclosed trailing code fence ONLY as a candidate flagged with recoveredFromUnclosedFence = true
        val lastMatchEnd = rawMatches.lastOrNull()?.first?.last?.plus(1) ?: 0
        val tail = markdown.substring(lastMatchEnd)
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

        if (rawMatches.isEmpty()) return null

        val files = linkedMapOf<String, String>()
        val rejected = mutableListOf<String>()
        var lastEnd = 0

        for ((range, fenceInfo, code) in rawMatches) {
            val langToken = fenceInfo.substringBefore(':').substringBefore(' ').trim().lowercase()
            val headerAfterFence = fenceInfo.drop(langToken.length).trim(':', ' ', '\t')

            val contextBefore = markdown.substring(lastEnd, range.first).takeLast(220)
            if (langToken == "tool_call" || langToken == "tool" || langToken == "patch") {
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

            var targetName = inferFileName(langToken, headerAfterFence, contextBefore, code, files)

            // Validate filename safety & content-type match; auto-correct if contextBefore named the wrong file
            val mismatch = WebCodeValidator.validateContentMatchesFilename(targetName, code)
            if (mismatch != null) {
                val byContent = inferFileNameFromContentOnly(langToken, code, files)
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

            val existing = files[targetName]
            if (existing == null || code.length > existing.length) {
                files[targetName] = code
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

    private fun hasAdjacentFileRef(contextBefore: String, fenceHint: String, code: String, ext: String): Boolean {
        if (fenceHint.lowercase().endsWith(ext)) return true
        val tailLines = contextBefore.lines().map { it.trim() }.filter { it.isNotEmpty() }.takeLast(2)
        if (tailLines.any { it.lowercase().contains(ext) }) return true
        val firstCodeLine = code.lineSequence().firstOrNull().orEmpty().lowercase()
        return firstCodeLine.contains(ext)
    }

    private fun inferFileName(
        lang: String,
        fenceHint: String,
        contextBefore: String,
        code: String,
        alreadyFound: Map<String, String>
    ): String {
        // 1. Filename embedded directly in fence header (e.g. ```js game.js or ```javascript:levels.js)
        fileNamePattern.find(fenceHint)?.let { return it.groupValues[1] }

        // 2. First line comment inside the code block (e.g. // levels.js or <!-- index.html -->)
        val firstLine = code.lineSequence().firstOrNull()?.trim().orEmpty()
        if (firstLine.startsWith("//") || firstLine.startsWith("/*") || firstLine.startsWith("<!--") || firstLine.startsWith("#")) {
            fileNamePattern.find(firstLine)?.let { return it.groupValues[1] }
        }

        // 3. Only inspect the last 2 non-empty lines directly preceding the code block
        val immediateContext = contextBefore.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .takeLast(2)
            .joinToString("\n")
        val explicitNameMatch = fileNamePattern.findAll(immediateContext).lastOrNull()
        if (explicitNameMatch != null) {
            return explicitNameMatch.groupValues[1]
        }

        return inferFileNameFromContentOnly(lang, code, alreadyFound)
            ?: if ("index.html" !in alreadyFound) "index.html" else "module_${alreadyFound.size + 1}.txt"
    }

    private fun inferFileNameFromContentOnly(
        lang: String,
        code: String,
        alreadyFound: Map<String, String> = emptyMap()
    ): String? {
        val lower = code.lowercase()
        val hasCanvasOrGameHints = lower.contains("requestanimationframe") ||
            lower.contains("getcontext('2d')") ||
            lower.contains("getcontext(\"2d\")")
        val defaultJsName = when {
            "game.js" !in alreadyFound && hasCanvasOrGameHints -> "game.js"
            "app.js" !in alreadyFound && !hasCanvasOrGameHints -> "app.js"
            "game.js" !in alreadyFound -> "game.js"
            else -> "module_${alreadyFound.size + 1}.js"
        }
        return when {
            lang in setOf("html", "htm") || lower.contains("<!doctype") || lower.contains("<html") -> "index.html"
            lang == "css" -> "style.css"
            lang == "svg" -> if ("icon.svg" !in alreadyFound) "icon.svg" else "graphic_${alreadyFound.size + 1}.svg"
            lang in setOf("js", "javascript") -> defaultJsName
            lang in setOf("sh", "bash", "shell") || code.startsWith("#!/bin/sh") || code.startsWith("#!/bin/bash") -> "launch.sh"
            lang in setOf("py", "python", "python3") || code.contains("import pygame") || code.contains("def main(") -> "main.py"
            lang in setOf("c", "cpp", "c++") -> if (lang == "c") "main.c" else "main.cpp"
            lang == "lua" -> "main.lua"
            lower.contains("requestanimationframe") || lower.contains("document.getelementbyid") || lower.contains("addeventlistener") || lower.contains("queryselector") -> defaultJsName
            code.contains("{") && code.contains("}") && !code.contains("function ") && !code.contains("const ") && !code.contains("let ") && !code.contains("=>") -> "style.css"
            else -> null
        }
    }
}
