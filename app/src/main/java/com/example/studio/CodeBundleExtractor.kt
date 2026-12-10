package com.example.studio

data class ExtractedCodeBundle(
    val files: Map<String, String>,
    val isWebProject: Boolean,
    val isNativeAnbernicProject: Boolean = false
)

/**
 * Extracts single or multi-file code blocks (HTML/CSS/JS as well as Python/Shell/C/Lua for Anbernic RG35XXSP)
 * from AI markdown responses.
 */
object CodeBundleExtractor {

    private val blockRegex = Regex("```([a-zA-Z0-9_.-]*)\\s*\\n([\\s\\S]*?)```")

    fun extract(markdown: String): ExtractedCodeBundle? {
        val matches = blockRegex.findAll(markdown).toList()
        if (matches.isEmpty()) return null

        val files = linkedMapOf<String, String>()
        var lastEnd = 0

        for (match in matches) {
            val lang = match.groupValues[1].trim().lowercase()
            val code = match.groupValues[2].trim()
            if (code.length < 15) {
                lastEnd = match.range.last + 1
                continue
            }

            val contextBefore = markdown.substring(lastEnd, match.range.first).takeLast(200).lowercase()
            val targetName = inferFileName(lang, contextBefore, code, files)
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
            isNativeAnbernicProject = isNativeAnbernic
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
            "index.html" !in alreadyFound -> "index.html"
            else -> "module_${alreadyFound.size + 1}.txt"
        }
    }
}
