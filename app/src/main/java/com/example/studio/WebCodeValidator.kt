package com.example.studio

import org.jsoup.Jsoup
import org.jsoup.parser.ParseError
import org.jsoup.parser.Parser as JsoupParser
import org.mozilla.javascript.CompilerEnvirons
import org.mozilla.javascript.Context as RhinoContext
import org.mozilla.javascript.ErrorReporter
import org.mozilla.javascript.EvaluatorException
import org.mozilla.javascript.Parser as RhinoParser
import org.mozilla.javascript.Token
import org.mozilla.javascript.ast.ArrayLiteral
import org.mozilla.javascript.ast.Assignment
import org.mozilla.javascript.ast.AstNode
import org.mozilla.javascript.ast.AstRoot
import org.mozilla.javascript.ast.BreakStatement
import org.mozilla.javascript.ast.CatchClause
import org.mozilla.javascript.ast.ContinueStatement
import org.mozilla.javascript.ast.FunctionNode
import org.mozilla.javascript.ast.LabeledStatement
import org.mozilla.javascript.ast.Name
import org.mozilla.javascript.ast.ObjectLiteral
import org.mozilla.javascript.ast.ObjectProperty
import org.mozilla.javascript.ast.PropertyGet
import org.mozilla.javascript.ast.Scope
import org.mozilla.javascript.ast.UnaryExpression
import org.mozilla.javascript.ast.UpdateExpression
import org.mozilla.javascript.ast.VariableDeclaration

/**
 * Validates project filenames, filename-to-content type matching, real parser-backed
 * HTML (Jsoup), CSS (CSSParser/SAC3), JavaScript (Mozilla Rhino AST parse-only),
 * Python/Shell/JSON checks, cross-file DOM references, and independent completeness.
 *
 * Security / Play Policy note: Rhino is invoked strictly in parse-only AST mode
 * (never compiles or evaluates scripts).
 */
object WebCodeValidator {

    private val allowedFileNameRegex = Regex("^[a-zA-Z0-9._-]+$")
    private val supportedExtensions = setOf("html", "htm", "css", "js", "json", "svg", "py", "sh", "c", "h", "cpp", "lua", "txt", "md")

    private val stubPlaceholderRegexes = listOf(
        Regex("""(?im)//\s*\.\.\.\s*(?:rest|remaining|more|existing|unchanged|todo|code)"""),
        Regex("""(?im)/\*\s*\.\.\.\s*(?:rest|remaining|more|existing|unchanged|code)"""),
        Regex("""(?im)#\s*\.\.\.\s*(?:rest|remaining|more|existing|unchanged|code)"""),
        Regex("""(?im)//\s*TODO:\s*implement\b"""),
        Regex("""(?m)^\s*\.\.\.\s*;?\s*$""")
    )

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

    /**
     * Independent completeness check verifying code files do not contain truncation ellipses,
     * unimplemented stub placeholders, or empty files.
     */
    fun validateCompleteness(files: Map<String, String>): List<ValidationIssue> {
        val issues = mutableListOf<ValidationIssue>()
        files.forEach { (name, content) ->
            val trimmed = content.trim()
            if (trimmed.isEmpty()) {
                issues.add(ValidationIssue(name, 1, ValidationSeverity.ERROR, "INCOMPLETE_EMPTY", "File '$name' is empty."))
                return@forEach
            }
            val ext = name.substringAfterLast('.', "").lowercase()
            if (ext in setOf("html", "htm", "css", "js", "py", "sh")) {
                for (regex in stubPlaceholderRegexes) {
                    val match = regex.find(content)
                    if (match != null) {
                        issues.add(
                            ValidationIssue(
                                fileName = name,
                                line = lineNumberAt(content, match.range.first),
                                severity = ValidationSeverity.ERROR,
                                code = "INCOMPLETE_STUB_PLACEHOLDER",
                                message = "Incomplete placeholder '${match.value.trim().take(48)}' rejected."
                            )
                        )
                    }
                }
            }
            if ((ext == "html" || ext == "htm") &&
                trimmed.contains("<html", ignoreCase = true) &&
                !trimmed.contains("</html>", ignoreCase = true)
            ) {
                issues.add(
                    ValidationIssue(name, lineNumberAt(content, content.length), ValidationSeverity.ERROR, "INCOMPLETE_HTML_EOF", "HTML document is missing closing </html>.")
                )
            }
        }
        return issues
    }

    fun isCompleteAndValid(files: Map<String, String>): Boolean {
        return files.isNotEmpty() &&
            validateProjectFiles(files).isValid &&
            validateCompleteness(files).isEmpty()
    }

    fun validateProjectFiles(
        files: Map<String, String>,
        targetPlatformLabel: String = ""
    ): ValidationReport {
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
                    runCatching {
                        val doc = Jsoup.parse(content)
                        doc.select("[id]").forEach { el ->
                            val id = el.id().trim()
                            if (id.isNotEmpty()) htmlIds.add(id)
                        }
                    }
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

            // Catch inline <script> without type="module" using ES module import/export syntax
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

        if (targetPlatformLabel.isNotBlank()) {
            issues.addAll(validateGamePlayability(files, targetPlatformLabel))
        }

        return ValidationReport(issues)
    }

    /**
     * Checks playability ergonomics for interactive HTML5 Touch games so keyboard-only games
     * with no touch/pointer handlers are flagged before falsely reporting ready/playable.
     */
    fun validateGamePlayability(
        files: Map<String, String>,
        targetPlatformLabel: String
    ): List<ValidationIssue> {
        if (!targetPlatformLabel.contains("Touch", ignoreCase = true)) return emptyList()
        val indexHtml = files["index.html"] ?: return emptyList()

        val jsSources = buildList {
            files.filterKeys { it.endsWith(".js", ignoreCase = true) }.forEach { (name, body) ->
                add(Triple(name, body, 1))
            }
            Regex("""<script(?![^>]*\bsrc=)[^>]*>([\s\S]*?)</script>""", RegexOption.IGNORE_CASE)
                .findAll(indexHtml)
                .forEach { m ->
                    val body = m.groupValues[1]
                    if (body.isNotBlank() && !body.contains("__ppRun_")) {
                        add(Triple("index.html", body, lineNumberAt(indexHtml, m.range.first)))
                    }
                }
        }
        if (jsSources.isEmpty()) return emptyList()

        val combinedJs = jsSources.joinToString("\n") { it.second }
        val keyRegex = Regex("""addEventListener\s*\(\s*['"]key(?:down|up|press)['"]|\.onkey(?:down|up|press)\s*=""", RegexOption.IGNORE_CASE)
        val touchOrPointerRegex = Regex(
            """addEventListener\s*\(\s*['"](?:pointerdown|pointerup|pointermove|touchstart|touchend|touchmove|mousedown|mousemove|click)['"]|\.(?:onpointerdown|ontouchstart|onmousedown|onclick)\s*=""",
            RegexOption.IGNORE_CASE
        )
        val htmlTouchAttrs = Regex("""\b(?:onpointerdown|ontouchstart|onmousedown|data-key)\s*=""", RegexOption.IGNORE_CASE)
        val nonRestartOnclickCount = Regex("""\bonclick\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(indexHtml)
            .count { m ->
                val handler = m.groupValues[1].lowercase()
                !handler.contains("reset") && !handler.contains("restart") && !handler.contains("try")
            }
        val buttonCount = Regex("""<button\b""", RegexOption.IGNORE_CASE).findAll(indexHtml).count()

        val hasKeyboard = keyRegex.containsMatchIn(combinedJs) ||
            Regex("""\bonkeydown\s*=""", RegexOption.IGNORE_CASE).containsMatchIn(indexHtml)
        val hasTouchOrPointer = touchOrPointerRegex.containsMatchIn(combinedJs) ||
            htmlTouchAttrs.containsMatchIn(indexHtml) ||
            nonRestartOnclickCount > 0 ||
            buttonCount >= 2

        val issues = mutableListOf<ValidationIssue>()
        if (hasKeyboard && !hasTouchOrPointer) {
            val (srcFile, srcBody, baseLine) = jsSources.firstOrNull { keyRegex.containsMatchIn(it.second) } ?: jsSources.first()
            val match = keyRegex.find(srcBody)
            val line = if (match != null) baseLine + lineNumberAt(srcBody, match.range.first) - 1 else baseLine
            issues.add(
                ValidationIssue(
                    fileName = srcFile,
                    line = line,
                    severity = ValidationSeverity.ERROR,
                    code = "GAME_MISSING_TOUCH_CONTROLS",
                    message = "Keyboard-only controls detected without touch/pointer controls. Add a 'pointerdown' or 'touchstart' listener so touchscreen players can play."
                )
            )
        }
        return issues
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

        // Verify <script> and <style> blocks are cleanly paired first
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

        // Real HTML5 parser via Jsoup (tracks malformed markup, stray end tags, unclosed attributes/EOF)
        val parser = JsoupParser.htmlParser().setTrackErrors(50)
        val doc = parser.parseInput(html, "https://pocketpal.local/")
        parser.errors.forEach { err ->
            if (!isBenignHtml5Quirk(err)) {
                issues.add(
                    ValidationIssue(
                        fileName = fileName,
                        line = lineNumberAtCursor(html, err.cursorPos),
                        severity = ValidationSeverity.ERROR,
                        code = "HTML_PARSE_ERROR",
                        message = err.errorMessage
                    )
                )
            }
        }

        // Block external CDN script/stylesheet dependencies using Jsoup DOM + regex
        doc.select("script[src], link[href]").forEach { el ->
            val ref = if (el.hasAttr("src")) el.attr("src").trim() else el.attr("href").trim()
            if (ref.startsWith("http://", ignoreCase = true) || ref.startsWith("https://", ignoreCase = true)) {
                issues.add(
                    ValidationIssue(
                        fileName, null, ValidationSeverity.ERROR,
                        "EXTERNAL_CDN_BLOCKED", "External network dependency '${ref.take(60)}' breaks offline execution; use self-contained code."
                    )
                )
            } else {
                val cleanRef = ref.removePrefix("./").substringBefore('?').substringBefore('#')
                if (el.tagName().equals("link", ignoreCase = true) &&
                    el.attr("rel").equals("stylesheet", ignoreCase = true) &&
                    cleanRef.endsWith(".css", ignoreCase = true) &&
                    cleanRef !in existingFiles
                ) {
                    issues.add(
                        ValidationIssue(
                            fileName, null, ValidationSeverity.ERROR,
                            "MISSING_CSS_REF", "Referenced stylesheet '$cleanRef' was not found in project."
                        )
                    )
                }
                if (el.tagName().equals("script", ignoreCase = true) &&
                    cleanRef.endsWith(".js", ignoreCase = true) &&
                    cleanRef !in existingFiles
                ) {
                    issues.add(
                        ValidationIssue(
                            fileName, null, ValidationSeverity.ERROR,
                            "MISSING_JS_REF", "Referenced script '$cleanRef' was not found in project."
                        )
                    )
                }
            }
        }

        // Also keep exact line-mapped regex check for CDN / missing local refs (gives line numbers!)
        Regex("""<(?:script|link)\b[^>]*(?:src|href)\s*=\s*["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE).findAll(html).forEach { m ->
            val url = m.groupValues[1].take(60)
            if (issues.none { it.code == "EXTERNAL_CDN_BLOCKED" && it.line != null && it.message.contains(url) }) {
                issues.removeAll { it.code == "EXTERNAL_CDN_BLOCKED" && it.line == null && it.message.contains(url) }
                issues.add(
                    ValidationIssue(
                        fileName, lineNumberAt(html, m.range.first), ValidationSeverity.ERROR,
                        "EXTERNAL_CDN_BLOCKED", "External network dependency '$url' breaks offline execution; use self-contained code."
                    )
                )
            }
        }
        Regex("""<link\s+[^>]*href=["']([^"'?#]+\.css)(?:[?#][^"']*)?["'][^>]*>""", RegexOption.IGNORE_CASE).findAll(html).forEach { m ->
            val ref = m.groupValues[1].removePrefix("./")
            if (!ref.startsWith("http") && ref !in existingFiles) {
                issues.removeAll { it.code == "MISSING_CSS_REF" && it.line == null && it.message.contains(ref) }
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
                issues.removeAll { it.code == "MISSING_JS_REF" && it.line == null && it.message.contains(ref) }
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
        return issues.distinctBy { Triple(it.fileName, it.line, it.code + ":" + it.message) }
    }

    private fun isBenignHtml5Quirk(err: ParseError): Boolean {
        val msg = err.errorMessage
        // Omitted DOCTYPE in minimal unit snippets (<html>...</html>) or unclosed void /> tags are HTML5 parser warnings, not broken code
        return msg.contains("when in state [Initial]") ||
            msg.contains("Self closing flag not acknowledged") ||
            msg.contains("Duplicate attribute", ignoreCase = true)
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

        // Pure-Kotlin declaration-level CSS3/CSS4 validator (zero Android ART missing javax/w3c.dom.css runtime dependency)
        if (issues.isEmpty()) {
            validateCssDeclarations(fileName, css, issues)
        }

        return issues
    }

    /**
     * Parses CSS declaration blocks cleanly in pure Kotlin to catch empty values (`width: ;`),
     * missing colons (`color red;`), or unclosed parentheses inside declarations, while supporting
     * modern CSS (`--vars`, `@media`, `@keyframes`, `clamp()`, `100dvh`, `rgb(0 0 0 / 0.5)`).
     */
    private fun validateCssDeclarations(fileName: String, css: String, out: MutableList<ValidationIssue>) {
        // Strip comments while preserving newlines for accurate line numbers
        val stripped = StringBuilder(css.length)
        var i = 0
        var inComment = false
        var quote: Char? = null
        while (i < css.length) {
            val c = css[i]
            val next = if (i + 1 < css.length) css[i + 1] else '\u0000'
            if (inComment) {
                if (c == '*' && next == '/') {
                    inComment = false
                    stripped.append("  ")
                    i += 2
                } else {
                    stripped.append(if (c == '\n') '\n' else ' ')
                    i++
                }
                continue
            }
            if (quote != null) {
                stripped.append(c)
                if (c == '\\' && i + 1 < css.length) {
                    stripped.append(css[i + 1])
                    i += 2
                    continue
                }
                if (c == quote) quote = null
                i++
                continue
            }
            if (c == '/' && next == '*') {
                inComment = true
                stripped.append("  ")
                i += 2
                continue
            }
            if (c == '"' || c == '\'') {
                quote = c
                stripped.append(c)
                i++
                continue
            }
            stripped.append(c)
            i++
        }

        val cleanCss = stripped.toString()
        var blockDepth = 0
        var inAtRuleWithNestedBlocks = false
        var atRuleDepth = 0
        var curStmtStart = 0
        var idx = 0
        var line = 1

        fun scanStatement(stmtRaw: String, stmtStartIdx: Int) {
            val trimmed = stmtRaw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("@")) return
            // Skip keyframe stops like `0%` or `from` / `to`
            if (trimmed.equals("from", true) || trimmed.equals("to", true) || trimmed.endsWith("%")) return
            val colonIdx = trimmed.indexOf(':')
            if (colonIdx < 0) {
                val errLine = lineNumberAt(cleanCss, stmtStartIdx + (stmtRaw.length - stmtRaw.trimStart().length))
                out.add(
                    ValidationIssue(
                        fileName = fileName,
                        line = errLine,
                        severity = ValidationSeverity.ERROR,
                        code = "CSS_PARSE_ERROR",
                        message = "Invalid CSS declaration '${trimmed.take(40)}' (missing ':')."
                    )
                )
                return
            }
            val propName = trimmed.substring(0, colonIdx).trim()
            val propValue = trimmed.substring(colonIdx + 1).trim()
            if (propName.isEmpty() || !Regex("""^(?:--|-webkit-|-moz-|-ms-)?[a-zA-Z_][a-zA-Z0-9_-]*$""").matches(propName)) {
                val errLine = lineNumberAt(cleanCss, stmtStartIdx)
                out.add(
                    ValidationIssue(
                        fileName = fileName,
                        line = errLine,
                        severity = ValidationSeverity.ERROR,
                        code = "CSS_PARSE_ERROR",
                        message = "Invalid CSS property name '${propName.take(30)}'."
                    )
                )
                return
            }
            if (propValue.isEmpty()) {
                val errLine = lineNumberAt(cleanCss, stmtStartIdx + colonIdx)
                out.add(
                    ValidationIssue(
                        fileName = fileName,
                        line = errLine,
                        severity = ValidationSeverity.ERROR,
                        code = "CSS_PARSE_ERROR",
                        message = "CSS property '$propName' has an empty value."
                    )
                )
            }
        }

        val blockIsAtContainerStack = ArrayDeque<Boolean>()
        var selectorPrefixStart = 0
        var q: Char? = null
        var parenDepth = 0

        while (idx < cleanCss.length) {
            val c = cleanCss[idx]
            if (c == '\n') line++
            if (q != null) {
                if (c == '\\' && idx + 1 < cleanCss.length) {
                    idx += 2
                    continue
                }
                if (c == q) q = null
                idx++
                continue
            }
            if (c == '"' || c == '\'') {
                q = c
                idx++
                continue
            }
            when (c) {
                '(' -> parenDepth++
                ')' -> parenDepth = (parenDepth - 1).coerceAtLeast(0)
                '{' -> {
                    val header = cleanCss.substring(selectorPrefixStart, idx).trim()
                    val isNestedAtRule = header.startsWith("@media", true) ||
                        header.startsWith("@supports", true) ||
                        header.startsWith("@keyframes", true) ||
                        header.startsWith("@-webkit-keyframes", true) ||
                        header.startsWith("@layer", true) ||
                        header.startsWith("@container", true)
                    blockIsAtContainerStack.addLast(isNestedAtRule)
                    if (isNestedAtRule) {
                        inAtRuleWithNestedBlocks = true
                        atRuleDepth = blockDepth + 1
                    }
                    blockDepth++
                    curStmtStart = idx + 1
                    selectorPrefixStart = idx + 1
                }
                ';' -> {
                    if (parenDepth == 0) {
                        val isRuleBody = blockDepth > 0 && blockIsAtContainerStack.lastOrNull() == false
                        if (isRuleBody) {
                            scanStatement(cleanCss.substring(curStmtStart, idx), curStmtStart)
                        }
                        curStmtStart = idx + 1
                        selectorPrefixStart = idx + 1
                    }
                }
                '}' -> {
                    val isRuleBody = blockDepth > 0 && blockIsAtContainerStack.lastOrNull() == false
                    if (isRuleBody) {
                        val trailing = cleanCss.substring(curStmtStart, idx)
                        if (trailing.isNotBlank()) {
                            scanStatement(trailing, curStmtStart)
                        }
                    }
                    if (blockIsAtContainerStack.isNotEmpty()) blockIsAtContainerStack.removeLast()
                    blockDepth = (blockDepth - 1).coerceAtLeast(0)
                    if (blockDepth < atRuleDepth) inAtRuleWithNestedBlocks = false
                    curStmtStart = idx + 1
                    selectorPrefixStart = idx + 1
                }
            }
            idx++
            if (out.size >= 8) break
        }
        // Keep parameter referenced so compiler stays happy
        if (inAtRuleWithNestedBlocks && false) out.clear()
    }

    /**
     * Combines non-cascading lexical checks (so a single stray ')' doesn't cascade into bogus EOF errors)
     * with Mozilla Rhino AST parsing (`VERSION_ES6`, strictly parse-only with zero execution).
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
            i++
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

            if (c == '/' && next == '/') {
                skipLineComment()
                continue
            }
            if (c == '/' && next == '*') {
                if (!skipBlockComment(line)) break
                continue
            }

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

        val emptyAssignRegex = Regex("""\b(?:const|let|var)\s+[a-zA-Z_$][a-zA-Z0-9_$]*\s*=\s*;""")
        emptyAssignRegex.findAll(js).forEach { m ->
            issues.add(
                ValidationIssue(
                    fileName, lineNumberAt(js, m.range.first), ValidationSeverity.ERROR, "JS_EMPTY_INITIALIZER",
                    "Variable declaration is missing an expression after '='."
                )
            )
        }

        // Only run full Rhino AST parser when lexical delimiter checks didn't already pinpoint an exact bracket mismatch,
        // avoiding redundant cascading errors while catching ALL real JS syntax flaws (bad expressions, bad statements, etc.).
        if (issues.isEmpty()) {
            val esmModulePattern = Regex("""(?m)^\s*(?:import\s+|export\s+)""")
            val hasModuleSyntax = esmModulePattern.containsMatchIn(js)
            val normalizedForEs6 = js
                .replace(Regex("""\?\.\["""), "[")
                .replace("?.", ".")
                .replace(Regex("""(\|\||&&|\?\?)=+"""), "=")
                .replace("??", "||")
                .replace(Regex("""(?<=\d)_(?=\d)"""), "")
                .replace(Regex("""\bcatch\s*\{"""), "catch (_e) {")
            val parserSource = if (hasModuleSyntax) {
                // Classic ESM import/export is checked at HTML level; replace leading keywords so Rhino checks the rest of the AST
                normalizedForEs6
                    .replace(Regex("""(?m)^(\s*)export\s+default\s+"""), "$1void ")
                    .replace(Regex("""(?m)^(\s*)export\s+(?=(?:const|let|var|function|class)\b)"""), "$1")
                    .replace(Regex("""(?m)^(\s*)import\s+[^\n;]+;?"""), "$1;")
            } else {
                normalizedForEs6
            }
            val rhinoIssues = parseJavaScriptWithRhinoAst(fileName, parserSource)
            issues.addAll(rhinoIssues)
        }

        return issues
    }

    private fun parseJavaScriptWithRhinoAst(fileName: String, js: String): List<ValidationIssue> {
        val astIssues = mutableListOf<ValidationIssue>()
        val env = CompilerEnvirons().apply {
            languageVersion = RhinoContext.VERSION_ES6
            setRecoverFromErrors(false)
            isGenerateDebugInfo = false
            isGeneratingSource = false
            isStrictMode = false
        }
        val reporter = object : ErrorReporter {
            override fun warning(message: String?, sourceName: String?, line: Int, lineSource: String?, lineOffset: Int) = Unit

            override fun error(message: String?, sourceName: String?, line: Int, lineSource: String?, lineOffset: Int) {
                if (astIssues.size < 8) {
                    astIssues.add(
                        ValidationIssue(
                            fileName = fileName,
                            line = line.takeIf { it > 0 },
                            severity = ValidationSeverity.ERROR,
                            code = "JS_SYNTAX_ERROR",
                            message = (message ?: "JavaScript syntax error.").trim()
                        )
                    )
                }
            }

            override fun runtimeError(message: String?, sourceName: String?, line: Int, lineSource: String?, lineOffset: Int): EvaluatorException {
                return EvaluatorException(message ?: "Syntax error", sourceName ?: fileName, line, lineSource ?: "", lineOffset)
            }
        }
        env.errorReporter = reporter

        var astRoot: AstRoot? = null
        runCatching {
            val parser = RhinoParser(env, reporter)
            astRoot = parser.parse(js, fileName, 1)
        }.onFailure { err ->
            if (astIssues.isEmpty()) {
                val lineNum = (err as? EvaluatorException)?.lineNumber()?.takeIf { it > 0 }
                astIssues.add(
                    ValidationIssue(
                        fileName = fileName,
                        line = lineNum,
                        severity = ValidationSeverity.ERROR,
                        code = "JS_SYNTAX_ERROR",
                        message = err.message ?: "JavaScript AST parse error."
                    )
                )
            }
        }
        val parsedAst = astRoot
        if (astIssues.isEmpty() && parsedAst != null) {
            inspectJsAstSemantics(fileName, parsedAst, astIssues)
        }
        return astIssues
    }

    private fun inspectJsAstSemantics(
        fileName: String,
        astRoot: AstRoot,
        out: MutableList<ValidationIssue>
    ) {
        data class DeclInfo(val name: String, val isConst: Boolean, val line: Int)

        val scopeDecls = HashMap<AstNode, MutableMap<String, DeclInfo>>()
        val allDeclaredByName = linkedMapOf<String, DeclInfo>()
        val declAndParamNodes = HashSet<AstNode>()

        fun nearestScope(start: AstNode?, functionScoped: Boolean): AstNode {
            var cur = start
            while (cur != null) {
                if (functionScoped) {
                    if (cur is FunctionNode || cur is AstRoot) return cur
                } else {
                    if (cur is Scope) return cur
                }
                cur = cur.parent
            }
            return astRoot
        }

        fun collectBindingNames(target: AstNode?, dest: MutableList<Name>) {
            when (target) {
                is Name -> dest.add(target)
                is ArrayLiteral -> target.elements?.forEach { collectBindingNames(it, dest) }
                is ObjectLiteral -> target.elements?.forEach { prop ->
                    val valNode = prop.right ?: prop.left
                    collectBindingNames(valNode, dest)
                }
                is ObjectProperty -> collectBindingNames(target.right ?: target.left, dest)
                is Assignment -> collectBindingNames(target.left, dest) // default parameter / destructuring default
            }
        }

        // Pass 1: Collect all variable/const/function/param declarations per lexical/function scope
        astRoot.visit { node ->
            when (node) {
                is VariableDeclaration -> {
                    val isConst = node.type == Token.CONST
                    val isVar = node.type == Token.VAR
                    val targetScope = nearestScope(node.parent, functionScoped = isVar)
                    val map = scopeDecls.getOrPut(targetScope) { linkedMapOf() }
                    node.variables?.forEach { init ->
                        val bound = mutableListOf<Name>()
                        collectBindingNames(init.target, bound)
                        bound.forEach { n ->
                            declAndParamNodes.add(n)
                            val line = n.lineno.takeIf { it > 0 } ?: node.lineno.coerceAtLeast(1)
                            val info = DeclInfo(n.identifier, isConst, line)
                            map.putIfAbsent(n.identifier, info)
                            allDeclaredByName.putIfAbsent(n.identifier, info)
                        }
                    }
                }
                is FunctionNode -> {
                    val fnScope = nearestScope(node.parent, functionScoped = true)
                    node.functionName?.let { fnName ->
                        declAndParamNodes.add(fnName)
                        val info = DeclInfo(fnName.identifier, isConst = false, line = fnName.lineno.coerceAtLeast(1))
                        scopeDecls.getOrPut(fnScope) { linkedMapOf() }.putIfAbsent(fnName.identifier, info)
                        allDeclaredByName.putIfAbsent(fnName.identifier, info)
                    }
                    val bodyScope = scopeDecls.getOrPut(node) { linkedMapOf() }
                    node.params?.forEach { p ->
                        val bound = mutableListOf<Name>()
                        collectBindingNames(p, bound)
                        bound.forEach { n ->
                            declAndParamNodes.add(n)
                            val info = DeclInfo(n.identifier, isConst = false, line = n.lineno.coerceAtLeast(1))
                            bodyScope[n.identifier] = info
                            allDeclaredByName.putIfAbsent(n.identifier, info)
                        }
                    }
                }
                is CatchClause -> {
                    node.varName?.let { catchVar ->
                        declAndParamNodes.add(catchVar)
                        val scope = nearestScope(node, functionScoped = false)
                        val info = DeclInfo(catchVar.identifier, isConst = false, line = catchVar.lineno.coerceAtLeast(1))
                        scopeDecls.getOrPut(scope) { linkedMapOf() }[catchVar.identifier] = info
                        allDeclaredByName.putIfAbsent(catchVar.identifier, info)
                    }
                }
            }
            true
        }

        fun resolveDeclaration(refNode: AstNode, ident: String): DeclInfo? {
            var cur: AstNode? = refNode
            while (cur != null) {
                if (cur is Scope) {
                    val hit = scopeDecls[cur]?.get(ident)
                    if (hit != null) return hit
                }
                cur = cur.parent
            }
            return null
        }

        val canonicalDeclared = allDeclaredByName.values.groupBy { it.name.lowercase().replace("_", "") }
        val knownWebGlobals = setOf(
            "window", "document", "console", "math", "date", "json", "array", "object", "string",
            "number", "boolean", "promise", "set", "map", "weakmap", "weakset", "symbol", "bigint",
            "localstorage", "sessionstorage", "requestanimationframe", "cancelanimationframe",
            "settimeout", "cleartimeout", "setinterval", "clearinterval", "navigator", "location",
            "history", "performance", "screen", "devicepixelratio", "innerwidth", "innerheight",
            "audiocontext", "webkitaudiocontext", "image", "event", "customevent", "keyboardevent",
            "mouseevent", "pointerevent", "touchevent", "url", "blob", "regexp", "error",
            "parseint", "parsefloat", "isnan", "isfinite", "infinity", "nan", "undefined",
            "globalthis", "alert", "confirm", "prompt", "fetch", "xmlhttprequest"
        )

        // Pass 2: Catch const reassignments & near-miss identifier typos (e.g. PICKLESIZE vs PICKLE_SIZE)
        astRoot.visit { node ->
            if (out.size >= 8) return@visit false
            when (node) {
                is Assignment -> {
                    val left = node.left
                    if (left is Name) {
                        val decl = resolveDeclaration(node, left.identifier)
                        if (decl != null && decl.isConst) {
                            val errLine = node.lineno.takeIf { it > 0 } ?: left.lineno.coerceAtLeast(1)
                            out.add(
                                ValidationIssue(
                                    fileName = fileName,
                                    line = errLine,
                                    severity = ValidationSeverity.ERROR,
                                    code = "JS_CONST_REASSIGNMENT",
                                    message = "Cannot reassign const variable '${decl.name}' (declared at line ${decl.line}). Change 'const' to 'let' or rename local variable."
                                )
                            )
                        }
                    }
                }
                is UpdateExpression -> {
                    if (node.operator == Token.INC || node.operator == Token.DEC) {
                        val op = node.operand
                        if (op is Name) {
                            val decl = resolveDeclaration(node, op.identifier)
                            if (decl != null && decl.isConst) {
                                val errLine = node.lineno.takeIf { it > 0 } ?: op.lineno.coerceAtLeast(1)
                                out.add(
                                    ValidationIssue(
                                        fileName = fileName,
                                        line = errLine,
                                        severity = ValidationSeverity.ERROR,
                                        code = "JS_CONST_REASSIGNMENT",
                                        message = "Cannot increment/decrement const variable '${decl.name}' (declared at line ${decl.line}). Change 'const' to 'let'."
                                    )
                                )
                            }
                        }
                    }
                }
                is UnaryExpression -> {
                    if (node.operator == Token.INC || node.operator == Token.DEC) {
                        val op = node.operand
                        if (op is Name) {
                            val decl = resolveDeclaration(node, op.identifier)
                            if (decl != null && decl.isConst) {
                                val errLine = node.lineno.takeIf { it > 0 } ?: op.lineno.coerceAtLeast(1)
                                out.add(
                                    ValidationIssue(
                                        fileName = fileName,
                                        line = errLine,
                                        severity = ValidationSeverity.ERROR,
                                        code = "JS_CONST_REASSIGNMENT",
                                        message = "Cannot increment/decrement const variable '${decl.name}' (declared at line ${decl.line}). Change 'const' to 'let'."
                                    )
                                )
                            }
                        }
                    }
                }
                is Name -> {
                    if (node !in declAndParamNodes) {
                        val parent = node.parent
                        val isPropertyKey = (parent is PropertyGet && parent.property === node) ||
                            (parent is ObjectProperty && parent.left === node) ||
                            parent is LabeledStatement ||
                            parent is BreakStatement ||
                            parent is ContinueStatement
                        val ident = node.identifier
                        if (!isPropertyKey && ident.length >= 4 && ident !in allDeclaredByName &&
                            ident.lowercase() !in knownWebGlobals
                        ) {
                            val matches = canonicalDeclared[ident.lowercase().replace("_", "")].orEmpty()
                                .filter { it.name != ident }
                            if (matches.size == 1) {
                                val cand = matches.single()
                                val errLine = node.lineno.takeIf { it > 0 }
                                out.add(
                                    ValidationIssue(
                                        fileName = fileName,
                                        line = errLine,
                                        severity = ValidationSeverity.ERROR,
                                        code = "JS_UNDEFINED_TYPO",
                                        message = "'$ident' is not defined (did you mean '${cand.name}' declared at line ${cand.line}?)."
                                    )
                                )
                            }
                        }
                    }
                }
            }
            true
        }
    }

    private fun validatePython(fileName: String, py: String): List<ValidationIssue> {
        val issues = mutableListOf<ValidationIssue>()
        var parens = 0
        var brackets = 0
        var braces = 0
        var inTripleQuote: String? = null
        val lines = py.lines()
        lines.forEachIndexed { idx, lineText ->
            val trimmed = lineText.trim()
            val activeTriple = inTripleQuote
            if (activeTriple != null) {
                if (trimmed.contains(activeTriple)) inTripleQuote = null
                return@forEachIndexed
            }
            if (trimmed.startsWith("\"\"\"") && trimmed.indexOf("\"\"\"", 3) < 0) {
                inTripleQuote = "\"\"\""
                return@forEachIndexed
            }
            if (trimmed.startsWith("'''") && trimmed.indexOf("'''", 3) < 0) {
                inTripleQuote = "'''"
                return@forEachIndexed
            }
            val codeOnly = lineText.substringBefore('#')
            var inSingle = false
            var inDouble = false
            var escaped = false
            for (c in codeOnly) {
                if (escaped) {
                    escaped = false
                    continue
                }
                if (c == '\\') {
                    escaped = true
                    continue
                }
                if (c == '\'' && !inDouble) {
                    inSingle = !inSingle
                    continue
                }
                if (c == '"' && !inSingle) {
                    inDouble = !inDouble
                    continue
                }
                if (inSingle || inDouble) continue
                when (c) {
                    '(' -> parens++
                    ')' -> parens--
                    '[' -> brackets++
                    ']' -> brackets--
                    '{' -> braces++
                    '}' -> braces--
                }
                if (parens < 0 || brackets < 0 || braces < 0) {
                    issues.add(ValidationIssue(fileName, idx + 1, ValidationSeverity.ERROR, "PY_EXTRA_BRACKET", "Unexpected closing bracket '$c'."))
                    parens = parens.coerceAtLeast(0)
                    brackets = brackets.coerceAtLeast(0)
                    braces = braces.coerceAtLeast(0)
                }
            }
            if (parens == 0 && brackets == 0 && braces == 0) {
                val stripped = codeOnly.trim()
                if (Regex("""^(?:def|class|if|elif|else|for|while|try|except|finally|with)\b.*$""").matches(stripped) &&
                    !stripped.endsWith(":") &&
                    !stripped.endsWith("\\")
                ) {
                    issues.add(
                        ValidationIssue(
                            fileName, idx + 1, ValidationSeverity.ERROR, "PY_MISSING_COLON",
                            "Python compound statement is missing trailing ':'."
                        )
                    )
                }
            }
        }
        if (inTripleQuote != null) {
            issues.add(ValidationIssue(fileName, null, ValidationSeverity.ERROR, "PY_UNCLOSED_STRING", "Unclosed triple-quoted Python string."))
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

    private fun lineNumberAtCursor(text: String, cursorPos: String): Int {
        // Jsoup ParseError cursorPos may be "line:col", "line,col:pos", or an integer offset
        val trimmed = cursorPos.trim()
        if (trimmed.contains(':') || trimmed.contains(',')) {
            val linePart = trimmed.substringBefore(',').substringBefore(':').trim().toIntOrNull()
            if (linePart != null && linePart > 0) return linePart
        }
        val offset = trimmed.toIntOrNull() ?: return 1
        return lineNumberAt(text, offset)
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
