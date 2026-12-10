package com.example.studio

data class ExtractedCodeBundle(
    val files: Map<String, String>,
    val isWebProject: Boolean,
    val isNativeAnbernicProject: Boolean = false,
    val rejectedBlocks: List<String> = emptyList()
)

/**
 * Extracts single or multi-file code blocks (HTML/CSS/JS as well as Python/Shell/C/Lua for Anbernic RG35XXSP)
 * from AI markdown responses, enforcing filename validity and language-to-filename type matching.
 */
object CodeBundleExtractor {

    private val blockRegex = Regex("```([a-zA-Z0-9_.-]*)\\s*\\n([\\s\\S]*?)```")

    fun extract(markdown: String): ExtractedCodeBundle? {
        val matches = blockRegex.findAll(markdown).toList()
        if (matches.isEmpty()) return null

        val files = linkedMapOf<String, String>()
        val rejected = mutableListOf<String>()
        var lastEnd = 0

        for (match in matches) {
            val lang = match.groupValues[1].trim().lowercase()
            if (lang == "tool_call" || lang == "tool" || lang == "json") {
                // Skip structured tool call blocks unless explicitly tagged as a .json filename
                val before = markdown.substring(lastEnd, match.range.first).takeLast(120).lowercase()
                if (lang != "json" || !before.contains(".json")) {
                    lastEnd = match.range.last + 1
                    continue
                }
            }

            val code = match.groupValues[2].trim()
            if (code.length < 15) {
                lastEnd = match.range.last + 1
                continue
            }

            val contextBefore = markdown.substring(lastEnd, match.range.first).takeLast(220).lowercase()
            var targetName = inferFileName(lang, contextBefore, code, files)

            // Validate filename safety & content-type match; auto-correct if contextBefore named the wrong file
            val mismatch = WebCodeValidator.validateContentMatchesFilename(targetName, code)
            if (mismatch != null) {
                val byContent = inferFileNameFromContentOnly(lang, code)
                if (byContent != null && WebCodeValidator.validateContentMatchesFilename(byContent, code) == null) {
                    targetName = byContent
                } else {
                    rejected.add("Skipped '$targetName': ${mismatch.message}")
                    lastEnd = match.range.last + 1
                    continue
                }
            }

            if (!WebCodeValidator.isValidSafeFileName(targetName)) {
                rejected.add("Skipped invalid filename '$targetName'")
                lastEnd = match.range.last + 1
                continue
            }

            val existing = files[targetName]
            if (existing == null || code.length > existing.length) {
                files[targetName] = code
            }
            lastEnd = match.range.last + 1
        }

        if (files.isEmpty()) return null
        val isWeb = files.keys.any {
            it.endsWith(".html", ignoreCase = true) ||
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
            rejectedBlocks = rejected
        )
    }

    private fun inferFileName(
        lang: String,
        contextBefore: String,
        code: String,
        alreadyFound: Map<String, String>
    ): String {
        val explicitNameMatch = Regex(
            """([a-zA-Z0-9_-]+\.(?:html|htm|css|js|py|sh|c|h|cpp|lua|json|txt|md))"""
        ).findAll(contextBefore).lastOrNull()
        if (explicitNameMatch != null) {
            return explicitNameMatch.groupValues[1]
        }

        return inferFileNameFromContentOnly(lang, code)
            ?: if ("index.html" !in alreadyFound) "index.html" else "module_${alreadyFound.size + 1}.txt"
    }

    private fun inferFileNameFromContentOnly(lang: String, code: String): String? {
        return when {
            lang in setOf("html", "htm") || code.contains("<!DOCTYPE", ignoreCase = true) || code.contains("<html", ignoreCase = true) -> "index.html"
            lang == "css" -> "style.css"
            lang in setOf("js", "javascript") -> "game.js"
            lang in setOf("sh", "bash", "shell") || code.startsWith("#!/bin/sh") || code.startsWith("#!/bin/bash") -> "launch.sh"
            lang in setOf("py", "python", "python3") || code.contains("import pygame") || code.contains("def main(") -> "main.py"
            lang in setOf("c", "cpp", "c++") -> if (lang == "c") "main.c" else "main.cpp"
            lang == "lua" -> "main.lua"
            code.contains("requestAnimationFrame") || code.contains("document.getElementById") || code.contains("addEventListener") -> "game.js"
            code.contains("{") && code.contains("}") && !code.contains("function ") && !code.contains("const ") && !code.contains("let ") -> "style.css"
            else -> null
        }
    }
}
