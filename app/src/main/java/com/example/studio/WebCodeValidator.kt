package com.example.studio

/**
 * Validates project filenames, filename-to-content type matching, HTML/CSS/JS syntax,
 * and cross-file references before accepting AI-generated or patched code.
 */
object WebCodeValidator {

    private val allowedFileNameRegex = Regex("^[a-zA-Z0-9._-]+$")
    private val supportedExtensions = setOf("html", "htm", "css", "js", "json", "svg", "py", "sh", "c", "h", "cpp", "lua", "txt", "md")

    fun isValidSafeFileName(fileName: String): Boolean {
        val clean = fileName.trim()
        if (clean.isEmpty() || clean.length > 96) return false
        if (clean.contains("..") || clean.contains("/") || clean.contains("\\") || clean.startsWith(".")) return false
        if (!allowedFileNameRegex.matches(clean)) return false
        val ext = clean.substringAfterLast('.', "").lowercase()
        return ext in supportedExtensions
    }

    /**
     * Checks that code about to be written to [fileName] genuinely matches the file's language/type,
     * preventing e.g. JS being saved into index.html or HTML being saved into game.js.
     */
    fun validateContentMatchesFilename(fileName: String, content: String): ValidationIssue? {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) {
            return ValidationIssue(fileName, 1, ValidationSeverity.ERROR, "EMPTY_CONTENT", "File content cannot be empty.")
        }
        val ext = fileName.substringAfterLast('.', "").lowercase()
        val hasHtmlDoc = trimmed.contains("<!DOCTYPE", ignoreCase = true) ||
            trimmed.contains("<html", ignoreCase = true) ||
            (trimmed.contains("<body", ignoreCase = true) && trimmed.contains("</body>", ignoreCase = true))
        val looksLikePureJs = (trimmed.contains("requestAnimationFrame(") ||
            trimmed.contains("document.getElementById(") ||
            trimmed.contains("function ") ||
            trimmed.contains("addEventListener(")) &&
            !trimmed.contains("<html", ignoreCase = true) &&
            !trimmed.contains("<body", ignoreCase = true) &&
            !trimmed.contains("<canvas", ignoreCase = true) &&
            !trimmed.contains("<div", ignoreCase = true) &&
            !trimmed.contains("<main", ignoreCase = true) &&
            !trimmed.contains("<section", ignoreCase = true) &&
            !trimmed.contains("<header", ignoreCase = true) &&
            !trimmed.contains("<svg", ignoreCase = true)
        val looksLikePureCss = Regex("""(?m)^\s*[#.*a-zA-Z0-9_-][^{}\n]{0,60}\s*\{[^}]*:[^}]*\}""").containsMatchIn(trimmed) &&
            !trimmed.contains("<html", ignoreCase = true) &&
            !trimmed.contains("function ") &&
            !trimmed.contains("const ") &&
            !trimmed.contains("let ") &&
            !trimmed.contains("var ") &&
            !trimmed.contains("=>") &&
            !trimmed.contains("class ") &&
            !trimmed.contains("document.") &&
            !Regex("""\b[a-zA-Z_$][a-zA-Z0-9_$]*\s*=\s*\{""").containsMatchIn(trimmed)

        return when (ext) {
            "html", "htm" -> {
                if (looksLikePureJs && !trimmed.contains("<script", ignoreCase = true)) {
                    ValidationIssue(
                        fileName, 1, ValidationSeverity.ERROR, "TYPE_MISMATCH_JS_IN_HTML",
                        "Content looks like raw JavaScript without HTML wrapper; belongs in a .js file."
                    )
                } else if (looksLikePureCss && !trimmed.contains("<style", ignoreCase = true) && !trimmed.contains("<")) {
                    ValidationIssue(
                        fileName, 1, ValidationSeverity.ERROR, "TYPE_MISMATCH_CSS_IN_HTML",
                        "Content looks like raw CSS without HTML wrapper; belongs in style.css."
                    )
                } else null
            }
            "css" -> {
                if (hasHtmlDoc || trimmed.contains("<script", ignoreCase = true) || trimmed.contains("<div", ignoreCase = true)) {
                    ValidationIssue(
                        fileName, 1, ValidationSeverity.ERROR, "TYPE_MISMATCH_HTML_IN_CSS",
                        "HTML markup cannot be written into CSS file '$fileName'."
                    )
                } else if (trimmed.contains("document.getElementById") || trimmed.contains("requestAnimationFrame") ||
                    Regex("""\b(?:const|let|var|function)\s+[a-zA-Z_$]""").containsMatchIn(trimmed)
                ) {
                    ValidationIssue(
                        fileName, 1, ValidationSeverity.ERROR, "TYPE_MISMATCH_JS_IN_CSS",
                        "JavaScript code cannot be written into CSS file '$fileName'."
                    )
                } else null
            }
            "js" -> {
                if (hasHtmlDoc || Regex("""^\s*<(?:!DOCTYPE|html|head|body|div|style|script|main|section)\b""", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)) {
                    ValidationIssue(
                        fileName, 1, ValidationSeverity.ERROR, "TYPE_MISMATCH_HTML_IN_JS",
                        "HTML document/markup cannot be written into JavaScript file '$fileName'."
                    )
                } else if (looksLikePureCss) {
                    ValidationIssue(
                        fileName, 1, ValidationSeverity.ERROR, "TYPE_MISMATCH_CSS_IN_JS",
                        "Content looks like CSS stylesheet rules; belongs in style.css, not '$fileName'."
                    )
                } else null
            }
            "sh" -> {
                if (hasHtmlDoc || trimmed.contains("document.getElementById")) {
                    ValidationIssue(fileName, 1, ValidationSeverity.ERROR, "TYPE_MISMATCH_IN_SH", "Content does not look like a shell script.")
                } else null
            }
            "py" -> {
                if (hasHtmlDoc || trimmed.contains("document.getElementById")) {
                    ValidationIssue(fileName, 1, ValidationSeverity.ERROR, "TYPE_MISMATCH_IN_PY", "Content does not look like Python code.")
                } else null
            }
            else -> null
        }
    }

    fun validateProjectFiles(files: Map<String, String>): ValidationReport {
        val issues = mutableListOf<ValidationIssue>()
        val htmlIds = mutableSetOf<String>()

        files.forEach { (name, content) ->
            if (!isValidSafeFileName(name)) {
                issues.add(ValidationIssue(name, null, ValidationSeverity.ERROR, "INVALID_FILENAME", "Unsafe or unsupported filename '$name'."))
                return@forEach
            }
            validateContentMatchesFilename(name, content)?.let { issues.add(it) }

            when (name.substringAfterLast('.', "").lowercase()) {
                "html", "htm" -> {
                    issues.addAll(validateHtml(name, content, files.keys))
                    Regex("""\bid\s*=\s*["']([^"']+)["']""").findAll(content).forEach {
                        htmlIds.add(it.groupValues[1])
                    }
                }
                "css" -> issues.addAll(validateCss(name, content))
                "js" -> issues.addAll(validateJavaScript(name, content))
                "py" -> issues.addAll(validatePython(name, content))
                "sh" -> issues.addAll(validateShell(name, content))
                "json" -> issues.addAll(validateJson(name, content))
            }
        }

        // Cross-file DOM id + script linkage checks when index.html is present
        val indexHtml = files["index.html"]
        if (indexHtml != null) {
            val allJsSources = buildList {
                files.filterKeys { it.endsWith(".js", ignoreCase = true) }.forEach { (jsName, jsContent) ->
                    add(Triple(jsName, jsContent, 1))
                }
                val inlineScriptRegex = Regex("""<script(?![^>]*\bsrc=)[^>]*>([\s\S]*?)</script>""", RegexOption.IGNORE_CASE)
                inlineScriptRegex.findAll(indexHtml).forEach { m ->
                    add(Triple("index.html", m.groupValues[1], lineNumberAt(indexHtml, m.range.first)))
                }
            }

            if (htmlIds.isNotEmpty() || indexHtml.contains("<body", ignoreCase = true)) {
                val getIdRegex = Regex("""document\.getElementById\(\s*["']([^"']+)["']\s*\)""")
                allJsSources.forEach { (srcFile, jsContent, baseLine) ->
                    getIdRegex.findAll(jsContent).forEach { match ->
                        val targetId = match.groupValues[1]
                        if (targetId !in htmlIds &&
                            !indexHtml.contains("id=\"$targetId\"") &&
                            !indexHtml.contains("id='$targetId'")
                        ) {
                            val createdInJs = jsContent.contains(".id = '$targetId'") ||
                                jsContent.contains(".id = \"$targetId\"") ||
                                jsContent.contains("id=\"$targetId\"") ||
                                jsContent.contains("id='$targetId'") ||
                                jsContent.contains("setAttribute('id', '$targetId'") ||
                                jsContent.contains("setAttribute(\"id\", \"$targetId\"")
                            if (!createdInJs) {
                                val line = baseLine + lineNumberAt(jsContent, match.range.first) - 1
                                issues.add(
                                    ValidationIssue(
                                        fileName = srcFile,
                                        line = line,
                                        severity = ValidationSeverity.ERROR,
                                        code = "MISSING_DOM_ID",
                                        message = "getElementById('$targetId') references an id that does not exist in index.html."
                                    )
                                )
                            }
                        }
                    }
                }
            }

            // Warn if a JS file exists in project (e.g. game.js / app.js) but index.html never loads it
            val esmRegex = Regex("""(?m)^\s*(?:import\s+.+\s+from\s+["']|export\s+(?:default|function|const|let|class)\b)""")
            files.keys.filter { it.endsWith(".js", ignoreCase = true) }.forEach { jsFile ->
                val scriptSrcRegex = Regex("""<script\b[^>]*\bsrc\s*=\s*["'][^"']*${Regex.escape(jsFile)}(?:[?#][^"']*)?["']""", RegexOption.IGNORE_CASE)
                val isReferenced = scriptSrcRegex.containsMatchIn(indexHtml)
                val isImportedByOtherJs = files.entries.any { (other, text) ->
                    other.endsWith(".js", ignoreCase = true) && other != jsFile && text.contains(jsFile)
                }
                if (!isReferenced && !isImportedByOtherJs) {
                    issues.add(
                        ValidationIssue(
                            fileName = "index.html",
                            line = null,
                            severity = ValidationSeverity.WARNING,
                            code = "UNLINKED_JS_FILE",
                            message = "Project contains '$jsFile', but index.html does not include <script src=\"$jsFile\"></script>."
                        )
                    )
                } else if (isReferenced) {
                    // Classic <script src="file.js"> without type="module" fails on ESM import/export
                    val loadedAsModule = Regex("""<script[^>]*type\s*=\s*["']module["'][^>]*src\s*=\s*["'][^"']*${Regex.escape(jsFile)}""", RegexOption.IGNORE_CASE)
                        .containsMatchIn(indexHtml) ||
                        Regex("""<script[^>]*src\s*=\s*["'][^"']*${Regex.escape(jsFile)}[^"']*["'][^>]*type\s*=\s*["']module["']""", RegexOption.IGNORE_CASE)
                            .containsMatchIn(indexHtml)
                    if (!loadedAsModule) {
                        val jsContent = files[jsFile].orEmpty()
                        val esmMatch = esmRegex.find(jsContent)
                        if (esmMatch != null) {
                            issues.add(
                                ValidationIssue(
                                    fileName = jsFile,
                                    line = lineNumberAt(jsContent, esmMatch.range.first),
                                    severity = ValidationSeverity.ERROR,
                                    code = "CLASSIC_SCRIPT_ESM_SYNTAX",
                                    message = "Classic <script src=\"$jsFile\"> cannot use ES module `import`/`export` syntax without `type=\"module\"`."
                                )
                            )
                        }
                    }
                }
            }

            // Also catch inline <script> without type="module" using ES module import/export syntax
            Regex("""<script(?![^>]*\bsrc=)(?![^>]*type\s*=\s*["']module["'])[^>]*>([\s\S]*?)</script>""", RegexOption.IGNORE_CASE)
                .findAll(indexHtml)
                .forEach { m ->
                    val body = m.groupValues[1]
                    val esmMatch = esmRegex.find(body)
                    if (esmMatch != null) {
                        val errLine = lineNumberAt(indexHtml, m.range.first) + lineNumberAt(body, esmMatch.range.first) - 1
                        issues.add(
                            ValidationIssue(
                                fileName = "index.html",
                                line = errLine,
                                severity = ValidationSeverity.ERROR,
                                code = "CLASSIC_SCRIPT_ESM_SYNTAX",
                                message = "Inline <script> cannot use ES module `import`/`export` syntax without `type=\"module\"`."
                            )
                        )
                    }
                }
        }

        return ValidationReport(issues)
    }

    fun validateHtml(fileName: String, html: String, existingFiles: Set<String>): List<ValidationIssue> {
        val issues = mutableListOf<ValidationIssue>()
        if (!html.contains("<html", ignoreCase = true) &&
            !html.contains("<body", ignoreCase = true) &&
            !html.contains("<canvas", ignoreCase = true) &&
            !html.contains("<main", ignoreCase = true) &&
            !html.contains("<svg", ignoreCase = true)
        ) {
            issues.add(ValidationIssue(fileName, 1, ValidationSeverity.WARNING, "HTML_MINIMAL", "HTML lacks <html>/<body>/<canvas>/<main> tags."))
        }

        // Verify <script> and <style> blocks are cleanly paired
        val scriptOpens = Regex("<script\\b[^>]*>", RegexOption.IGNORE_CASE).findAll(html).count()
        val scriptCloses = Regex("</script>", RegexOption.IGNORE_CASE).findAll(html).count()
        if (scriptOpens != scriptCloses) {
            issues.add(ValidationIssue(fileName, null, ValidationSeverity.ERROR, "UNCLOSED_SCRIPT_TAG", "Mismatched <script> ($scriptOpens) and </script> ($scriptCloses) tags."))
        }

        val styleOpens = Regex("<style\\b[^>]*>", RegexOption.IGNORE_CASE).findAll(html).count()
        val styleCloses = Regex("</style>", RegexOption.IGNORE_CASE).findAll(html).count()
        if (styleOpens != styleCloses) {
            issues.add(ValidationIssue(fileName, null, ValidationSeverity.ERROR, "UNCLOSED_STYLE_TAG", "Mismatched <style> ($styleOpens) and </style> ($styleCloses) tags."))
        }

        // Check mandatory container tags balance (canvas / button)
        listOf("canvas", "button").forEach { tag ->
            val opens = Regex("<$tag\\b[^>]*>", RegexOption.IGNORE_CASE).findAll(html).count()
            val closes = Regex("</$tag>", RegexOption.IGNORE_CASE).findAll(html).count()
            if (opens != closes) {
                issues.add(ValidationIssue(fileName, null, ValidationSeverity.ERROR, "UNCLOSED_${tag.uppercase()}_TAG", "Mismatched <$tag> ($opens) and </$tag> ($closes) tags."))
            }
        }

        // Block external CDN script/stylesheet dependencies (apps must run offline on device & Anbernic)
        Regex("""<(?:script|link)\b[^>]*(?:src|href)\s*=\s*["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE).findAll(html).forEach { m ->
            issues.add(
                ValidationIssue(
                    fileName, lineNumberAt(html, m.range.first), ValidationSeverity.ERROR,
                    "EXTERNAL_CDN_BLOCKED", "External network dependency '${m.groupValues[1].take(60)}' breaks offline execution; use self-contained code."
                )
            )
        }

        // Validate referenced local assets exist
        Regex("""<link\s+[^>]*href=["']([^"'?#]+\.css)(?:[?#][^"']*)?["'][^>]*>""", RegexOption.IGNORE_CASE).findAll(html).forEach { m ->
            val ref = m.groupValues[1].removePrefix("./")
            if (!ref.startsWith("http") && ref !in existingFiles) {
                issues.add(
                    ValidationIssue(
                        fileName, lineNumberAt(html, m.range.first), ValidationSeverity.ERROR,
                        "MISSING_CSS_REF", "Referenced stylesheet '$ref' was not found in project."
                    )
                )
            }
        }
        Regex("""<script\s+[^>]*src=["']([^"'?#]+\.js)(?:[?#][^"']*)?["'][^>]*>""", RegexOption.IGNORE_CASE).findAll(html).forEach { m ->
            val ref = m.groupValues[1].removePrefix("./")
            if (!ref.startsWith("http") && ref !in existingFiles) {
                issues.add(
                    ValidationIssue(
                        fileName, lineNumberAt(html, m.range.first), ValidationSeverity.ERROR,
                        "MISSING_JS_REF", "Referenced script '$ref' was not found in project."
                    )
                )
            }
        }

        // Validate inline <style> and <script> blocks
        val inlineStyleRegex = Regex("""<style[^>]*>([\s\S]*?)</style>""", RegexOption.IGNORE_CASE)
        inlineStyleRegex.findAll(html).forEach { m ->
            val cssBody = m.groupValues[1]
            if (cssBody.isNotBlank()) {
                val baseLine = lineNumberAt(html, m.range.first)
                validateCss(fileName, cssBody).forEach { cssIssue ->
                    issues.add(cssIssue.copy(line = cssIssue.line?.let { baseLine + it - 1 } ?: baseLine))
                }
            }
        }

        val inlineScriptRegex = Regex("""<script(?![^>]*\bsrc=)[^>]*>([\s\S]*?)</script>""", RegexOption.IGNORE_CASE)
        inlineScriptRegex.findAll(html).forEach { m ->
            val jsBody = m.groupValues[1]
            if (jsBody.isNotBlank()) {
                val baseLine = lineNumberAt(html, m.range.first)
                validateJavaScript(fileName, jsBody).forEach { jsIssue ->
                    issues.add(jsIssue.copy(line = jsIssue.line?.let { baseLine + it - 1 } ?: baseLine))
                }
            }
        }
        return issues
    }

    fun validateCss(fileName: String, css: String): List<ValidationIssue> {
        val issues = mutableListOf<ValidationIssue>()
        var depth = 0
        var line = 1
        var i = 0
        var inComment = false
        var commentStartLine = 1
        var quote: Char? = null
        var quoteStartLine = 1

        while (i < css.length) {
            val c = css[i]
            val next = if (i + 1 < css.length) css[i + 1] else '\u0000'
            if (c == '\n') line++

            if (inComment) {
                if (c == '*' && next == '/') {
                    inComment = false
                    i += 2
                    continue
                }
                i++
                continue
            }

            if (quote != null) {
                if (c == '\\') {
                    i += 2
                    continue
                }
                if (c == quote) quote = null
                i++
                continue
            }

            if (c == '/' && next == '*') {
                inComment = true
                commentStartLine = line
                i += 2
                continue
            }
            if (c == '"' || c == '\'') {
                quote = c
                quoteStartLine = line
                i++
                continue
            }
            if (c == '{') depth++
            if (c == '}') {
                depth--
                if (depth < 0) {
                    issues.add(ValidationIssue(fileName, line, ValidationSeverity.ERROR, "CSS_EXTRA_BRACE", "Unexpected closing '}' in CSS."))
                    depth = 0
                }
            }
            i++
        }

        if (inComment) {
            issues.add(ValidationIssue(fileName, commentStartLine, ValidationSeverity.ERROR, "CSS_UNCLOSED_COMMENT", "Unclosed /* comment in CSS."))
        }
        if (quote != null) {
            issues.add(ValidationIssue(fileName, quoteStartLine, ValidationSeverity.ERROR, "CSS_UNCLOSED_STRING", "Unclosed CSS string literal."))
        }
        if (depth != 0) {
            issues.add(ValidationIssue(fileName, line, ValidationSeverity.ERROR, "CSS_UNCLOSED_BRACE", "Missing $depth closing '}' in CSS."))
        }
        return issues
    }

    /**
     * Lexical syntax checker for JavaScript covering comments, quotes, template literals (${...}),
     * regex literals, balanced delimiters, and common malformed statements.
     */
    fun validateJavaScript(fileName: String, js: String): List<ValidationIssue> {
        val issues = mutableListOf<ValidationIssue>()
        data class Frame(val ch: Char, val line: Int, val isTemplateExpr: Boolean = false)

        val stack = ArrayDeque<Frame>()
        var line = 1
        var i = 0
        var prevNonSpace: Char? = null
        var prevIdent = ""

        fun skipLineComment() {
            while (i < js.length && js[i] != '\n') i++
        }

        fun skipBlockComment(startLine: Int): Boolean {
            i += 2
            while (i < js.length) {
                if (js[i] == '\n') line++
                if (js[i] == '*' && i + 1 < js.length && js[i + 1] == '/') {
                    i += 2
                    return true
                }
                i++
            }
            issues.add(ValidationIssue(fileName, startLine, ValidationSeverity.ERROR, "JS_UNCLOSED_COMMENT", "Unclosed /* comment."))
            return false
        }

        fun scanQuotedString(q: Char, startLine: Int): Boolean {
            i++
            while (i < js.length) {
                val c = js[i]
                if (c == '\\') {
                    i += 2
                    continue
                }
                if (c == '\n') {
                    issues.add(ValidationIssue(fileName, startLine, ValidationSeverity.ERROR, "JS_UNTERMINATED_STRING", "Unterminated string literal."))
                    line++
                    i++
                    return false
                }
                if (c == q) {
                    i++
                    return true
                }
                i++
            }
            issues.add(ValidationIssue(fileName, startLine, ValidationSeverity.ERROR, "JS_UNTERMINATED_STRING", "Unterminated string literal at end of file."))
            return false
        }

        fun canStartRegex(): Boolean {
            val kwCanPrecedeRegex = prevIdent in setOf("return", "throw", "case", "else", "in", "of", "typeof", "void", "delete", "await", "yield")
            if (kwCanPrecedeRegex) return true
            val prevChar = prevNonSpace ?: return true
            return prevChar in charArrayOf('(', '[', '{', ',', ';', ':', '=', '!', '&', '|', '?', '+', '-', '*', '%', '<', '>', '^', '~', '\n')
        }

        fun scanRegex(startLine: Int): Boolean {
            i++ // skip opening /
            var inCharClass = false
            while (i < js.length) {
                val c = js[i]
                if (c == '\\') {
                    i += 2
                    continue
                }
                if (c == '\n') {
                    issues.add(ValidationIssue(fileName, startLine, ValidationSeverity.ERROR, "JS_UNTERMINATED_REGEX", "Unterminated regular expression literal."))
                    line++
                    i++
                    return false
                }
                if (c == '[') inCharClass = true
                else if (c == ']') inCharClass = false
                else if (c == '/' && !inCharClass) {
                    i++
                    while (i < js.length && js[i].isLetter()) i++
                    return true
                }
                i++
            }
            issues.add(ValidationIssue(fileName, startLine, ValidationSeverity.ERROR, "JS_UNTERMINATED_REGEX", "Unterminated regular expression literal."))
            return false
        }

        var inTemplateText = false
        var templateStartLine = 1

        while (i < js.length) {
            val c = js[i]
            val next = if (i + 1 < js.length) js[i + 1] else '\u0000'

            if (inTemplateText) {
                if (c == '\n') line++
                if (c == '\\') {
                    i += 2
                    continue
                }
                if (c == '`') {
                    inTemplateText = false
                    prevNonSpace = '`'
                    prevIdent = ""
                    i++
                    continue
                }
                if (c == '$' && next == '{') {
                    stack.addLast(Frame('{', line, isTemplateExpr = true))
                    inTemplateText = false
                    prevNonSpace = '{'
                    prevIdent = ""
                    i += 2
                    continue
                }
                i++
                continue
            }

            if (c == '\n') {
                line++
                i++
                continue
            }
            if (c.isWhitespace()) {
                i++
                continue
            }

            // Comments
            if (c == '/' && next == '/') {
                skipLineComment()
                continue
            }
            if (c == '/' && next == '*') {
                if (!skipBlockComment(line)) break
                continue
            }

            // Strings / Template / Regex
            if (c == '\'' || c == '"') {
                scanQuotedString(c, line)
                prevNonSpace = c
                prevIdent = ""
                continue
            }
            if (c == '`') {
                inTemplateText = true
                templateStartLine = line
                i++
                continue
            }
            if (c == '/' && canStartRegex()) {
                scanRegex(line)
                prevNonSpace = '/'
                prevIdent = ""
                continue
            }

            // Brackets
            when (c) {
                '(', '[', '{' -> {
                    stack.addLast(Frame(c, line))
                    prevNonSpace = c
                    prevIdent = ""
                    i++
                }
                ')', ']', '}' -> {
                    val expected = when (c) {
                        ')' -> '('
                        ']' -> '['
                        else -> '{'
                    }
                    if (stack.isEmpty()) {
                        issues.add(ValidationIssue(fileName, line, ValidationSeverity.ERROR, "JS_UNEXPECTED_CLOSE", "Unexpected closing '$c' in JavaScript."))
                    } else if (stack.last().ch == expected) {
                        val top = stack.removeLast()
                        if (c == '}' && top.isTemplateExpr) {
                            inTemplateText = true
                        }
                    } else {
                        // Look at most 2 frames down in case an inner delimiter was left unclosed;
                        // otherwise treat this as a stray unexpected closer so it doesn't corrupt the brace stack!
                        val matchIdx = stack.indexOfLast { it.ch == expected }
                        if (matchIdx >= 0 && (stack.size - 1 - matchIdx) <= 2) {
                            while (stack.size - 1 > matchIdx) {
                                val unclosed = stack.removeLast()
                                issues.add(
                                    ValidationIssue(
                                        fileName, unclosed.line, ValidationSeverity.ERROR, "JS_UNCLOSED_BRACKET",
                                        "Unclosed '${unclosed.ch}' opened at line ${unclosed.line} before '$c' on line $line."
                                    )
                                )
                            }
                            val matched = stack.removeLast()
                            if (c == '}' && matched.isTemplateExpr) {
                                inTemplateText = true
                            }
                        } else {
                            val top = stack.last()
                            issues.add(
                                ValidationIssue(
                                    fileName, line, ValidationSeverity.ERROR, "JS_MISMATCHED_BRACKET",
                                    "Unexpected '$c' inside '${top.ch}' opened on line ${top.line}."
                                )
                            )
                        }
                    }
                    prevNonSpace = c
                    prevIdent = ""
                    i++
                }
                else -> {
                    if (c.isLetterOrDigit() || c == '_' || c == '$') {
                        val start = i
                        while (i < js.length && (js[i].isLetterOrDigit() || js[i] == '_' || js[i] == '$')) i++
                        prevIdent = js.substring(start, i)
                        prevNonSpace = prevIdent.last()
                    } else {
                        prevIdent = ""
                        prevNonSpace = c
                        i++
                    }
                }
            }
        }

        if (inTemplateText) {
            issues.add(ValidationIssue(fileName, templateStartLine, ValidationSeverity.ERROR, "JS_UNTERMINATED_TEMPLATE", "Unterminated template literal (`)."))
        }
        while (stack.isNotEmpty()) {
            val unclosed = stack.removeLast()
            issues.add(
                ValidationIssue(
                    fileName, unclosed.line, ValidationSeverity.ERROR, "JS_UNCLOSED_BRACKET",
                    "Unclosed '${unclosed.ch}' opened at line ${unclosed.line}."
                )
            )
        }

        // Common syntax checks
        val emptyAssignRegex = Regex("""\b(?:const|let|var)\s+[a-zA-Z_$][a-zA-Z0-9_$]*\s*=\s*;""")
        emptyAssignRegex.findAll(js).forEach { m ->
            issues.add(
                ValidationIssue(
                    fileName, lineNumberAt(js, m.range.first), ValidationSeverity.ERROR, "JS_EMPTY_INITIALIZER",
                    "Variable declaration is missing an expression after '='."
                )
            )
        }

        return issues
    }

    private fun validatePython(fileName: String, py: String): List<ValidationIssue> {
        val issues = mutableListOf<ValidationIssue>()
        var parens = 0
        var brackets = 0
        var braces = 0
        py.forEachIndexed { idx, c ->
            when (c) {
                '(' -> parens++
                ')' -> parens--
                '[' -> brackets++
                ']' -> brackets--
                '{' -> braces++
                '}' -> braces--
            }
            if (parens < 0 || brackets < 0 || braces < 0) {
                issues.add(ValidationIssue(fileName, lineNumberAt(py, idx), ValidationSeverity.ERROR, "PY_EXTRA_BRACKET", "Unexpected closing bracket '$c'."))
                parens = parens.coerceAtLeast(0)
                brackets = brackets.coerceAtLeast(0)
                braces = braces.coerceAtLeast(0)
            }
        }
        if (parens != 0 || brackets != 0 || braces != 0) {
            issues.add(ValidationIssue(fileName, null, ValidationSeverity.ERROR, "PY_UNCLOSED_BRACKET", "Unbalanced brackets/parens in Python script."))
        }
        return issues
    }

    private fun validateShell(fileName: String, sh: String): List<ValidationIssue> {
        val issues = mutableListOf<ValidationIssue>()
        if (!sh.trimStart().startsWith("#!/")) {
            issues.add(ValidationIssue(fileName, 1, ValidationSeverity.WARNING, "SH_MISSING_SHEBANG", "Shell script should start with #!/bin/sh."))
        }
        return issues
    }

    private fun validateJson(fileName: String, json: String): List<ValidationIssue> {
        return runCatching {
            val trimmed = json.trim()
            if (trimmed.startsWith("[")) org.json.JSONArray(trimmed) else org.json.JSONObject(trimmed)
            emptyList<ValidationIssue>()
        }.getOrElse { err ->
            listOf(ValidationIssue(fileName, null, ValidationSeverity.ERROR, "INVALID_JSON", err.message ?: "Invalid JSON syntax."))
        }
    }

    private fun lineNumberAt(text: String, offset: Int): Int {
        var line = 1
        val end = offset.coerceIn(0, text.length)
        for (idx in 0 until end) {
            if (text[idx] == '\n') line++
        }
        return line
    }
}
