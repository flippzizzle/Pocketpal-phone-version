package com.example.studio

data class ExtractedCodeBundle(
    val files: Map<String, String>,
    val isWebProject: Boolean
)

/**
 * Extracts single or multi-file HTML/CSS/JS code blocks from AI markdown responses.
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

            val contextBefore = markdown.substring(lastEnd, match.range.first).takeLast(180).lowercase()
            val targetName = inferFileName(lang, contextBefore, code, files)
            // Keep first or longest block if duplicate name appears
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
        return ExtractedCodeBundle(files = files, isWebProject = isWeb)
    }

    private fun inferFileName(
        lang: String,
        contextBefore: String,
        code: String,
        alreadyFound: Map<String, String>
    ): String {
        // Explicit filename in preceding heading/line
        val explicitNameMatch = Regex("""([a-zA-Z0-9_-]+\.(?:html|css|js))""").findAll(contextBefore).lastOrNull()
        if (explicitNameMatch != null) {
            return explicitNameMatch.groupValues[1]
        }

        return when {
            lang in setOf("html", "htm") || code.contains("<!DOCTYPE", ignoreCase = true) || code.contains("<html", ignoreCase = true) -> "index.html"
            lang == "css" -> "style.css"
            lang in setOf("js", "javascript") -> "game.js"
            code.contains("requestAnimationFrame") || code.contains("document.getElementById") || code.contains("addEventListener") -> "game.js"
            code.contains("{") && code.contains("}") && !code.contains("function ") && !code.contains("const ") && !code.contains("let ") -> "style.css"
            "index.html" !in alreadyFound -> "index.html"
            else -> "script_${alreadyFound.size + 1}.js"
        }
    }
}
