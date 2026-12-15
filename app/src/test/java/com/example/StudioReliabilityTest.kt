package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.ai.GenerationResult
import com.example.ai.LocalInferenceEngine
import com.example.ai.RepetitionGuard
import com.example.ai.TokenBudget
import com.example.data.db.PocketPalDatabase
import com.example.data.prefs.SettingsStore
import com.example.studio.CodeBundleExtractor
import com.example.studio.ConsoleErrorDeduplicator
import com.example.studio.ConsoleSeverity
import com.example.studio.DeduplicatedLogEntry
import com.example.studio.ErrorLogFormatter
import com.example.studio.GemmaRepairSelfTestRunner
import com.example.studio.LocalEngineStudioInferenceClient
import com.example.studio.PreviewVerificationResult
import com.example.studio.ProjectWorkspaceManager
import com.example.studio.RepairDeltaComparator
import com.example.studio.RepairOutcomeStatus
import com.example.studio.RepairPipelinePhase
import com.example.studio.SourceMapper
import com.example.studio.StudioContextBuilder
import com.example.studio.StudioInferenceClient
import com.example.studio.StudioRepairOrchestrator
import com.example.studio.StudioToolExecutor
import com.example.studio.StudioToolParser
import com.example.studio.TargetedPatcher
import com.example.studio.WebCodeValidator
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StudioReliabilityTest {

    private lateinit var context: Context
    private lateinit var db: PocketPalDatabase
    private lateinit var workspace: ProjectWorkspaceManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, PocketPalDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        workspace = ProjectWorkspaceManager(context, db.projectDao())
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `context builder eliminates 2200 char and 4 file truncation`() {
        val longJs = (1..120).joinToString("\n") { "const line$it = 'value_${it}_' + 'x'.repeat(25);" }
        assertTrue(longJs.length > 4500)

        val files = linkedMapOf(
            "index.html" to "<!DOCTYPE html><html><body><canvas id='g'></canvas><script src='game.js'></script></body></html>",
            "style.css" to "body { margin: 0; background: #000; }",
            "game.js" to longJs,
            "levels.js" to "const LEVELS = [1, 2, 3];",
            "sprites.js" to "const SPRITES = { hero: [1, 0, 1] };",
            "audio.js" to "function beep() { return 440; }"
        )

        val prompt = StudioContextBuilder.buildPromptContext(
            projectName = "Large Game",
            activeFileName = "game.js",
            allFiles = files,
            deduplicatedErrors = emptyList(),
            validationReport = WebCodeValidator.validateProjectFiles(files),
            history = null,
            maxBudgetChars = 12_000
        )

        // All 6 files listed in manifest and full 120-line game.js included without 2200-char slicing
        assertTrue(prompt.contains("audio.js"))
        assertTrue(prompt.contains("sprites.js"))
        assertTrue(prompt.contains("120: const line120"))
    }

    @Test
    fun `web code validator catches html css js syntax errors and rejects wrong file content`() {
        // Filename vs content mismatches
        val jsInHtml = WebCodeValidator.validateContentMatchesFilename(
            "index.html",
            "const c = document.getElementById('g'); function loop() { requestAnimationFrame(loop); }"
        )
        assertNotNull(jsInHtml)
        assertEquals("TYPE_MISMATCH_JS_IN_HTML", jsInHtml!!.code)

        val htmlInJs = WebCodeValidator.validateContentMatchesFilename(
            "game.js",
            "<!DOCTYPE html><html><body><canvas id='g'></canvas></body></html>"
        )
        assertNotNull(htmlInJs)
        assertEquals("TYPE_MISMATCH_HTML_IN_JS", htmlInJs!!.code)

        val jsInCss = WebCodeValidator.validateContentMatchesFilename(
            "style.css",
            "const speed = 5; function move() { return speed; }"
        )
        assertNotNull(jsInCss)

        // Broken JS + CSS + DOM ID mismatch + valid JS with template & regex literals
        val brokenFiles = mapOf(
            "index.html" to "<!DOCTYPE html><html><body><canvas id='playfield'></canvas><script src='game.js'></script></body></html>",
            "style.css" to "body { background: #000;\n#playfield { width: 100vw; }",
            "game.js" to "const c = document.getElementById('missingId');\nfunction draw() {\n  const s = `hi \${1 + 2}`;\n  const re = /[^a-z]+/gi;\n  if (true) {\n    console.log(s, re);\n"
        )
        val report = WebCodeValidator.validateProjectFiles(brokenFiles)
        assertFalse(report.isValid)
        assertTrue(report.errors.any { it.fileName == "style.css" && it.code == "CSS_UNCLOSED_BRACE" })
        assertTrue(report.errors.any { it.fileName == "game.js" && it.code == "JS_UNCLOSED_BRACKET" })
        assertTrue(report.errors.any { it.fileName == "game.js" && it.code == "MISSING_DOM_ID" })

        // Valid JS with regex and template literals passes cleanly
        val validFiles = mapOf(
            "index.html" to "<!DOCTYPE html><html><body><canvas id='playfield'></canvas></body></html>",
            "style.css" to "body { background: #000; }",
            "game.js" to "const c = document.getElementById('playfield');\nconst re = /a\\/b/i;\nconst msg = `Score: \${10 + 5}`;\n"
        )
        val cleanReport = WebCodeValidator.validateProjectFiles(validFiles)
        assertTrue("Expected valid project, got: ${cleanReport.summaryText()}", cleanReport.isValid)
    }

    @Test
    fun `bundle extractor never overwrites html with js or unsafe paths`() {
        val deceptiveAiOutput = """
            Here is `index.html`:
            ```javascript
            const c = document.getElementById('game');
            function tick() { requestAnimationFrame(tick); }
            ```
            And `../evil.js`:
            ```javascript
            console.log('traversal');
            ```
        """.trimIndent()
        val bundle = CodeBundleExtractor.extract(deceptiveAiOutput)
        assertNotNull(bundle)
        // Auto-reassigned raw JS block away from index.html to game.js and dropped traversal
        assertFalse("index.html" in bundle!!.files)
        assertFalse("../evil.js" in bundle.files)
        assertTrue("game.js" in bundle.files)
    }

    @Test
    fun `structured tool parser and targeted patcher apply minimal edits safely`() {
        val initial = mapOf(
            "index.html" to "<!DOCTYPE html><html><body><canvas id='game'></canvas><script src='game.js'></script></body></html>",
            "game.js" to "const c = document.getElementById('wrong');\nconst ctx = c.getContext('2d');\nctx.fillRect(0, 0, 10, 10);"
        )
        val executor = StudioToolExecutor(initial)

        val modelResponse = """
            ```tool_call
            [
              {"tool": "search_files", "args": {"query": "getElementById"}},
              {"tool": "patch_file", "args": {"name": "game.js", "search": "document.getElementById('wrong')", "replace": "document.getElementById('game')"}},
              {"tool": "validate_project"}
            ]
            ```
        """.trimIndent()

        val calls = StudioToolParser.parseToolCalls(modelResponse)
        assertEquals(3, calls.size)

        val searchOut = executor.execute(calls[0])
        assertTrue(searchOut.success)
        assertTrue(searchOut.output.contains("game.js:1:"))

        val patchOut = executor.execute(calls[1])
        assertTrue(patchOut.success)
        assertTrue(executor.snapshotWorkingFiles()["game.js"]!!.contains("getElementById('game')"))

        val valOut = executor.execute(calls[2])
        assertTrue(valOut.success)

        // Direct unit check on line-range patcher
        val linePatch = TargetedPatcher.applyReplaceLines("a\nb\nc", 2, 2, "B_FIXED")
        assertTrue(linePatch is TargetedPatcher.PatchResult.Success)
        assertEquals("a\nB_FIXED\nc", (linePatch as TargetedPatcher.PatchResult.Success).updatedContent)
    }

    @Test
    fun `source mapper maps bundled preview lines to game js and suppresses favicon and duplicates`() = runTest {
        val proj = workspace.createProjectFromFiles(
            name = "SourceMap Game",
            description = "Test line map",
            files = mapOf(
                "index.html" to "<!DOCTYPE html>\n<html>\n<head>\n<link rel=\"stylesheet\" href=\"style.css\">\n</head>\n<body>\n<canvas id=\"game\"></canvas>\n<script src=\"game.js\"></script>\n</body>\n</html>",
                "style.css" to "body {\n  margin: 0;\n}",
                "game.js" to "const a = 1;\nconst b = 2;\nthrow new Error('Boom');"
            )
        )

        val bundle = workspace.buildPreviewHtmlWithSourceMap(proj, injectDebugBridge = true)
        assertTrue(bundle.html.contains("rel=\"icon\" href=\"data:,\""))

        // Find exact bundled line where `throw new Error('Boom');` landed
        val bundledLines = bundle.html.lines()
        val bundledErrLine = bundledLines.indexOfFirst { it.contains("throw new Error('Boom')") } + 1
        assertTrue(bundledErrLine > 10)

        val deduplicator = ConsoleErrorDeduplicator()
        // Favicon errors must be silently suppressed
        deduplicator.record(ConsoleSeverity.ERROR, "Failed to load resource: 404", "https://pocketpal.local/favicon.ico", bundle.lineMappings)
        assertEquals(0, deduplicator.snapshot().size)

        // Repeated frame-loop error at bundled line maps to game.js:3 and merges cleanly
        deduplicator.record(ConsoleSeverity.ERROR, "Uncaught Error: Boom (line $bundledErrLine)", "line $bundledErrLine", bundle.lineMappings, bundledErrLine)
        deduplicator.record(ConsoleSeverity.ERROR, "Uncaught Error: Boom (line $bundledErrLine)", "line $bundledErrLine", bundle.lineMappings, bundledErrLine)

        val logs = deduplicator.snapshot()
        assertEquals(1, logs.size)
        assertEquals("game.js", logs.first().mappedFile)
        assertEquals(3, logs.first().mappedLine)
        assertEquals(2, logs.first().occurrenceCount)
        assertEquals("game.js:3", logs.first().displayLocation)

        workspace.deleteProject(proj)
    }

    @Test
    fun `checkpoints and rollback restore files atomically`() = runTest {
        val proj = workspace.createProjectFromFiles(
            name = "Checkpoint Game",
            description = "Test rollback",
            files = mapOf(
                "index.html" to "<!DOCTYPE html><html><body><canvas id='game'></canvas><script src='game.js'></script></body></html>",
                "game.js" to "const state = 'ORIGINAL';"
            )
        )
        val cp = workspace.createCheckpoint(proj, "Initial baseline")
        workspace.writeMultipleFiles(
            proj,
            mapOf("game.js" to "const state = 'BROKEN';", "extra.js" to "console.log('extra');")
        )
        assertEquals("const state = 'BROKEN';", workspace.readFile(proj, "game.js"))
        assertTrue(workspace.listProjectFiles(proj).any { it.name == "extra.js" })

        val rolledBack = workspace.rollbackToCheckpoint(proj, cp.id)
        assertTrue(rolledBack)
        assertEquals("const state = 'ORIGINAL';", workspace.readFile(proj, "game.js"))
        assertFalse(workspace.listProjectFiles(proj).any { it.name == "extra.js" })

        workspace.deleteProject(proj)
    }

    @Test
    fun `autonomous repair loop verifies deliberate bug fix and rejects regressions`() = runTest {
        // 1. Deliberate bug: wrong element ID -> orchestrator rejects premature finish claim, then patches & verifies!
        val buggyProj = workspace.createProjectFromFiles(
            name = "Buggy Runner",
            description = "Deliberate ID mismatch",
            files = mapOf(
                "index.html" to "<!DOCTYPE html><html><head><title>R</title></head><body><canvas id='game'></canvas><script src='game.js'></script></body></html>",
                "game.js" to "const c = document.getElementById('wrongId');\nconst ctx = c.getContext('2d');\nctx.fillRect(0,0,10,10);"
            )
        )

        var step = 0
        val scriptedFixClient = object : StudioInferenceClient {
            override fun isReady() = true
            override fun activeModelLabel() = "Scripted-Loop-Verifier"
            override suspend fun generate(
                systemInstruction: String,
                historyTurns: List<Pair<String, String>>,
                userPrompt: String,
                useCodingPreset: Boolean,
                onChunk: suspend (String) -> Unit
            ): GenerationResult {
                step++
                val text = if (step == 1) {
                    // Attempt 1: premature false claim of fixed without patching — must be rejected!
                    """```tool_call
                    {"tool":"finish","args":{"summary":"All fixed!","claimedFixed":true}}
                    ```""".trimIndent()
                } else {
                    // Attempt 2: targeted patch fixing the DOM ID
                    """```tool_call
                    {"tool":"patch_file","args":{"name":"game.js","search":"getElementById('wrongId')","replace":"getElementById('game')"}}
                    ```""".trimIndent()
                }
                return GenerationResult(text = text, ttftMs = 10L, tokensPerSec = 50f)
            }
        }

        val orchestrator = StudioRepairOrchestrator(workspace, scriptedFixClient)
        val report = orchestrator.runAutonomousTask(
            project = buggyProj,
            task = "Fix canvas ID error",
            activeFileName = "game.js",
            targetPlatformLabel = "HTML5",
            extraMemoryBlock = "",
            baselineRuntimeErrors = emptyList(),
            maxContextChars = 6000,
            useCodingPreset = true,
            maxIterations = 3,
            previewVerifier = { p, _ ->
                val js = workspace.readFile(p, "game.js")
                if (js.contains("getElementById('game')")) {
                    PreviewVerificationResult(readyState = "complete", domNodeCount = 2, canvasCount = 1, nonZeroCanvasCount = 1, frameTickOk = true, passed = true)
                } else {
                    PreviewVerificationResult(readyState = "complete", domNodeCount = 2, passed = false)
                }
            },
            onProgress = {}
        )

        assertEquals(RepairOutcomeStatus.VERIFIED_FIXED, report.outcomeStatus)
        assertEquals(2, report.iterationsRun)
        assertFalse(report.rolledBack)
        assertTrue(workspace.readFile(buggyProj, "game.js").contains("getElementById('game')"))

        // Persistent history saved on disk
        val history = workspace.loadDebugHistory(buggyProj)
        assertEquals(1, history.repairAttempts.size)
        assertEquals(RepairOutcomeStatus.VERIFIED_FIXED, history.repairAttempts.first().status)

        // 2. Regression rejection & rollback test: patch breaks canvas dimensions at runtime
        val regClient = object : StudioInferenceClient {
            override fun isReady() = true
            override fun activeModelLabel() = "Regression-Test"
            override suspend fun generate(
                systemInstruction: String,
                historyTurns: List<Pair<String, String>>,
                userPrompt: String,
                useCodingPreset: Boolean,
                onChunk: suspend (String) -> Unit
            ): GenerationResult = GenerationResult(
                text = """```tool_call
                {"tool":"patch_file","args":{"name":"game.js","search":"ctx.fillRect(0,0,10,10);","replace":"ctx.fillRect(0,0,0,0);"}}
                ```""".trimIndent(),
                ttftMs = 5L,
                tokensPerSec = 40f
            )
        }
        val regReport = StudioRepairOrchestrator(workspace, regClient).runAutonomousTask(
            project = buggyProj,
            task = "Break rendering",
            activeFileName = "game.js",
            targetPlatformLabel = "HTML5",
            extraMemoryBlock = "",
            baselineRuntimeErrors = emptyList(),
            maxContextChars = 6000,
            useCodingPreset = true,
            maxIterations = 2,
            previewVerifier = { _, _ ->
                // Simulated regression: canvas collapsed to 0x0!
                PreviewVerificationResult(readyState = "complete", domNodeCount = 2, canvasCount = 1, nonZeroCanvasCount = 0, passed = false)
            },
            onProgress = {}
        )
        assertEquals(RepairOutcomeStatus.ROLLED_BACK_REGRESSION, regReport.outcomeStatus)
        assertTrue(regReport.rolledBack)
        // Original working code restored!
        assertTrue(workspace.readFile(buggyProj, "game.js").contains("ctx.fillRect(0,0,10,10);"))

        workspace.deleteProject(buggyProj)
    }

    @Test
    fun `repetition guard detects loops and redacts secrets in exported error log and zip`() = runTest {
        val guard = RepetitionGuard(maxOutputChars = 5000, maxRepeatedConsecutiveLines = 4)
        val loopy = List(4) { "const repeatedLine = 42;" }.joinToString("\n")
        val verdict = guard.check(loopy)
        assertTrue(verdict.shouldAbort)

        val proj = workspace.createProjectFromFiles(
            name = "ZipLog Game",
            description = "Log export test",
            files = mapOf(
                "index.html" to "<!DOCTYPE html><html><body><canvas id='game'></canvas><script src='game.js'></script></body></html>",
                "game.js" to "const x = 1;"
            )
        )
        val dedup = ConsoleErrorDeduplicator()
        val logs = dedup.record(
            ConsoleSeverity.ERROR,
            "TypeError near sk-secretkey1234567890abcdef",
            "game.js",
            emptyList(),
            explicitLine = 1
        )
        val formattedLog = ErrorLogFormatter.buildErrorLogText(
            projectName = proj.name,
            targetPlatformLabel = "HTML5",
            logs = logs,
            validationReport = WebCodeValidator.validateProjectFiles(workspace.readAllProjectFiles(proj)),
            lastVerification = null,
            history = workspace.loadDebugHistory(proj),
            includeSensitiveLogs = false
        )
        assertFalse(formattedLog.contains("sk-secretkey1234567890abcdef"))
        assertTrue(formattedLog.contains("[REDACTED]"))

        val zipBytes = workspace.exportProjectZipBytes(proj, liveLogs = logs, lastVerification = null, includeSensitiveLogs = false)
        val entries = mutableMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                entries[e.name] = zis.readBytes().toString(Charsets.UTF_8)
                e = zis.nextEntry
            }
        }
        assertTrue(entries.keys.any { it.endsWith("/logs/error_log.txt") })
        assertTrue(entries.keys.any { it.endsWith("/logs/repair_history.json") })
        assertTrue(entries.keys.any { it.endsWith("/game.js") })

        workspace.deleteProject(proj)
    }

    @Test
    fun `coding preset persists in settings store and gemma self test reports honest blocker when model absent`() = runTest {
        val store = SettingsStore(context)
        store.updateCodingPreset(enabled = true, temperature = 0.12f, topK = 16, topP = 0.80f)
        val s = store.settingsFlow.first()
        assertTrue(s.codingPresetEnabled)
        assertEquals(0.12f, s.codingTemperature, 0.001f)
        assertEquals(16, s.codingTopK)

        // Check genuine Gemma 4 E4B runner: never fakes results if no model file exists on container
        val engine = LocalInferenceEngine(context)
        val modelEnvPath = System.getenv("POCKETPAL_MODEL_PATH")
        val client = LocalEngineStudioInferenceClient(engine, store)
        val runner = GemmaRepairSelfTestRunner(workspace, client)

        if (!modelEnvPath.isNullOrBlank() && File(modelEnvPath).exists()) {
            val loaded = engine.loadModel(modelEnvPath, "Gemma 4 E4B", s.backendPref)
            assertTrue(loaded.isSuccess)
            val realResults = runner.runDeliberateBugSuite(
                useCodingPreset = true,
                previewVerifier = { proj, _ ->
                    val all = workspace.readAllProjectFiles(proj)
                    val v = WebCodeValidator.validateProjectFiles(all)
                    PreviewVerificationResult(readyState = "complete", domNodeCount = 2, canvasCount = 1, nonZeroCanvasCount = 1, passed = v.isValid)
                },
                onScenarioProgress = {}
            )
            assertEquals(3, realResults.size)
        } else {
            val blocker = runner.runDeliberateBugSuite(
                useCodingPreset = true,
                previewVerifier = { _, _ -> PreviewVerificationResult(passed = false) },
                onScenarioProgress = {}
            )
            assertEquals(1, blocker.size)
            assertFalse(blocker.first().passed)
            assertTrue(blocker.first().details.contains("No local .litertlm model", ignoreCase = true))
        }
    }

    @Test
    fun `large single file html game stays under 4096 token window with focused error lines and non cascading js errors`() {
        // Reproduce Fruit Path Explorer scenario: ~300 line single-file index.html with ONE stray ')' at line 126
        val sb = StringBuilder()
        sb.appendLine("<!DOCTYPE html><html><head><title>Fruit Path Explorer</title></head><body><canvas id='game'></canvas><script>")
        sb.appendLine("function runGame() {")
        for (i in 3..125) {
            sb.appendLine("  const step_$i = $i * 2; // grid setup line $i")
        }
        sb.appendLine("  const x = Math.max(0, 10)); // deliberate extra ')' at line 126")
        for (i in 127..285) {
            sb.appendLine("  if (step_10 > 0) { const y_$i = $i; }")
        }
        sb.appendLine("}")
        sb.appendLine("runGame();")
        sb.appendLine("</script></body></html>")
        val bigHtml = sb.toString()

        val files = mapOf("index.html" to bigHtml)
        val validation = WebCodeValidator.validateProjectFiles(files)
        assertFalse(validation.isValid)
        // Must NOT cascade into fake errors at end of file; pinpoints line 126 cleanly!
        assertEquals(1, validation.errors.size)
        assertEquals(126, validation.errors.first().line)

        // Build prompt context + fitToWindow with heavy prior history -> must fit strictly under 2650 tokens!
        val bigHistory = com.example.studio.PersistentDebugHistory(
            projectId = 1L,
            repairAttempts = (1..7).map { idx ->
                com.example.studio.RepairAttemptRecord(
                    id = "r$idx",
                    timestamp = 1000L + idx,
                    prompt = "Fix errors",
                    iterationCount = 1,
                    toolsExecuted = listOf("patch_file"),
                    preErrorSignatures = List(5) { "STATIC|index.html:126|JS_MISMATCHED_BRACKET" },
                    postErrorSignatures = List(5) { "STATIC|index.html:126|JS_MISMATCHED_BRACKET" },
                    status = RepairOutcomeStatus.BLOCKED_OR_FAILED,
                    checkpointId = "cp$idx",
                    summary = "Old long summary ".repeat(12)
                )
            }
        )

        val contextPrompt = StudioContextBuilder.buildPromptContext(
            projectName = "Fruit Path Explorer",
            activeFileName = "index.html",
            allFiles = files,
            deduplicatedErrors = emptyList(),
            validationReport = validation,
            history = bigHistory,
            maxBudgetChars = 6000
        )
        assertTrue("Expected focused window around line 126", contextPrompt.contains("126:"))

        val fitted = com.example.ai.TokenBudget.fitToWindow(
            systemInstruction = "System coding instructions",
            historyMessages = emptyList(),
            userPrompt = contextPrompt
        )
        assertTrue(
            "Estimated input tokens (${fitted.estimatedInputTokens}) must stay strictly below 4096 model limit",
            fitted.estimatedInputTokens <= com.example.ai.TokenBudget.SAFE_MAX_INPUT_TOKENS
        )
    }

    @Test
    fun `create and verify html5 game auto repairs generated syntax mistake before finishing`() = runTest {
        val proj = workspace.createProject(
            name = "Fruit Path Test",
            description = "Build test",
            template = com.example.studio.ProjectTemplate.BLANK
        )

        var callCount = 0
        val client = object : StudioInferenceClient {
            override fun isReady() = true
            override fun activeModelLabel() = "Game-Builder-Verifier"
            override suspend fun generate(
                systemInstruction: String,
                historyTurns: List<Pair<String, String>>,
                userPrompt: String,
                useCodingPreset: Boolean,
                onChunk: suspend (String) -> Unit
            ): GenerationResult {
                callCount++
                assertTrue("Coding preset must be enabled for HTML5 game building", useCodingPreset)
                val out = if (callCount == 1) {
                    // Initial generation produces 3 files, with one accidental extra ')' in game.js!
                    """
                    index.html:
                    ```html
                    <!DOCTYPE html><html><head><title>Fruit Path</title><link rel="stylesheet" href="style.css"></head><body><canvas id="game"></canvas><script src="game.js"></script></body></html>
                    ```
                    style.css:
                    ```css
                    body { margin: 0; background: #111; } #game { width: 100vw; height: 100vh; display: block; }
                    ```
                    game.js:
                    ```javascript
                    const c = document.getElementById('game');
                    const ctx = c.getContext('2d');
                    function draw() {
                      ctx.fillRect(0, 0, Math.max(10, 20)));
                    }
                    draw();
                    ```
                    """.trimIndent()
                } else {
                    // Auto-repair pass fixes the extra ')' via targeted patch_file
                    """```tool_call
                    {"tool":"patch_file","args":{"name":"game.js","search":"ctx.fillRect(0, 0, Math.max(10, 20)));","replace":"ctx.fillRect(0, 0, Math.max(10, 20));"}}
                    ```""".trimIndent()
                }
                return GenerationResult(text = out, ttftMs = 8L, tokensPerSec = 45f)
            }
        }

        val orchestrator = StudioRepairOrchestrator(workspace, client)
        val report = orchestrator.runCreateAndVerifyGame(
            project = proj,
            gameIdeaPrompt = "Build Fruit Path Explorer",
            targetPlatformLabel = "HTML5 Procedural + Touch",
            extraMemoryBlock = "",
            maxContextChars = 6000,
            useCodingPreset = true,
            previewVerifier = { p, _ ->
                val js = workspace.readFile(p, "game.js")
                val v = WebCodeValidator.validateProjectFiles(workspace.readAllProjectFiles(p))
                PreviewVerificationResult(
                    readyState = "complete",
                    domNodeCount = 3,
                    canvasCount = 1,
                    nonZeroCanvasCount = 1,
                    frameTickOk = true,
                    passed = v.isValid && !js.contains("20)))")
                )
            },
            onProgress = {}
        )

        assertEquals(RepairOutcomeStatus.VERIFIED_FIXED, report.outcomeStatus)
        assertTrue(report.validationReport.isValid)
        assertTrue(workspace.readFile(proj, "game.js").contains("Math.max(10, 20));"))
        workspace.deleteProject(proj)
    }

    @Test
    fun `search replace blocks and malformed multiline json tool calls parse and patch accurately`() {
        val modelOut = """
            FILE: app.js
            <<<<<<< SEARCH
            const title = 'Broken';
            =======
            const title = 'Fixed App';
            >>>>>>> REPLACE

            ```tool_call
            {"tool": "edit_file", "args": {"file": "index.html", "old": "<h1 id=\"t\">Old
Line</h1>", "new": "<h1 id=\"t\">New</h1>",}}
            ```
        """.trimIndent()

        val calls = StudioToolParser.parseToolCalls(modelOut)
        assertEquals(2, calls.size)
        assertEquals("patch_file", calls[0].tool)
        assertEquals("patch_file", calls[1].tool)

        val exec = StudioToolExecutor(
            mapOf(
                "index.html" to "<!DOCTYPE html><html><body><h1 id=\"t\">Old\nLine</h1><script src=\"app.js\"></script></body></html>",
                "app.js" to "const title = 'Broken';\ndocument.getElementById('t').textContent = title;"
            )
        )
        assertTrue(exec.execute(calls[0]).success)
        assertTrue(exec.execute(calls[1]).success)
        val updated = exec.snapshotWorkingFiles()
        assertTrue(updated["app.js"]!!.contains("Fixed App"))
        assertTrue(updated["index.html"]!!.contains("<h1 id=\"t\">New</h1>"))
    }

    @Test
    fun `extractor handles unclosed trailing fence, arrow functions vs css, and web validator enforces offline and link rules`() {
        val streamedCutoff = """
            Build `app.js` for the dashboard:
            ```javascript
            const renderCard = (title) => ({ title, ok: true });
            const el = document.getElementById('card');
            if (el) { el.textContent = renderCard('Ready').title; }
        """.trimIndent()

        val bundle = CodeBundleExtractor.extract(streamedCutoff)
        assertNotNull(bundle)
        assertTrue("app.js" in bundle!!.files)

        // WebCodeValidator catches unlinked JS, inline <script> bad ID, classic ESM syntax, and external CDN URLs
        val badWeb = mapOf(
            "index.html" to """
                <!DOCTYPE html>
                <html>
                <head><script src="https://cdn.example.com/lib.js"></script></head>
                <body>
                  <div id="ok"></div>
                  <script>
                    import { x } from './extra.js';
                    document.getElementById('ghost').textContent = x;
                  </script>
                </body>
                </html>
            """.trimIndent(),
            "extra.js" to "export const x = 42;"
        )
        val report = WebCodeValidator.validateProjectFiles(badWeb)
        assertFalse(report.isValid)
        assertTrue(report.errors.any { it.code == "EXTERNAL_CDN_BLOCKED" })
        assertTrue(report.issues.any { it.code == "UNLINKED_JS_FILE" })
        assertTrue(report.errors.any { it.code == "MISSING_DOM_ID" })
        assertTrue(report.errors.any { it.code == "CLASSIC_SCRIPT_ESM_SYNTAX" })
    }

    @Test
    fun `web app builder cleans leftover starter files, retries empty extract, and rejects blank canvas`() = runTest {
        val webProj = workspace.createProject(
            name = "Starter Polluted",
            description = "Blank starter",
            template = com.example.studio.ProjectTemplate.BLANK
        )
        assertTrue(workspace.listProjectFiles(webProj).any { it.name == "game.js" })

        var calls = 0
        val webClient = object : StudioInferenceClient {
            override fun isReady() = true
            override fun activeModelLabel() = "WebApp-Builder"
            override suspend fun generate(
                systemInstruction: String,
                historyTurns: List<Pair<String, String>>,
                userPrompt: String,
                useCodingPreset: Boolean,
                onChunk: suspend (String) -> Unit
            ): GenerationResult {
                calls++
                val text = if (calls == 1) {
                    "Sure, let me generate that for you!" // empty first reply -> must trigger retry
                } else {
                    """
                    index.html:
                    ```html
                    <!DOCTYPE html><html><head><title>Tracker</title><link rel="stylesheet" href="style.css"></head><body><main id="app"><h1 id="heading">Hi</h1></main><script src="app.js"></script></body></html>
                    ```
                    style.css:
                    ```css
                    :root { --bg: #0f172a; } body { margin: 0; background: var(--bg); color: #fff; }
                    ```
                    app.js:
                    ```javascript
                    const app = document.getElementById('app');
                    const h = document.getElementById('heading');
                    if (app && h) { h.textContent = 'Tracker Ready'; }
                    ```
                    """.trimIndent()
                }
                return GenerationResult(text = text, ttftMs = 5L, tokensPerSec = 60f)
            }
        }

        val webReport = StudioRepairOrchestrator(workspace, webClient).runCreateAndVerifyGame(
            project = webProj,
            gameIdeaPrompt = "Create a habit tracker webpage",
            targetPlatformLabel = "Web Page / App (HTML5+CSS+JS)",
            extraMemoryBlock = "",
            maxContextChars = 6000,
            useCodingPreset = true,
            previewVerifier = { _, _ ->
                PreviewVerificationResult(readyState = "complete", domNodeCount = 4, canvasCount = 0, canvasPainted = true, passed = true)
            },
            onProgress = {}
        )
        assertEquals(RepairOutcomeStatus.VERIFIED_FIXED, webReport.outcomeStatus)
        assertEquals(2, calls)
        val diskFiles = workspace.listProjectFiles(webProj).map { it.name }
        assertTrue("app.js" in diskFiles)
        assertFalse("Leftover game.js from BLANK template must be removed", "game.js" in diskFiles)
        workspace.deleteProject(webProj)

        // Blank canvas rejection check: canvasCount=1 with canvasPainted=false must NOT pass VERIFIED_FIXED
        val canvasProj = workspace.createProject(
            name = "Blank Canvas Check",
            description = "Canvas check",
            template = com.example.studio.ProjectTemplate.BLANK
        )
        val blankClient = object : StudioInferenceClient {
            override fun isReady() = true
            override fun activeModelLabel() = "BlankCanvas"
            override suspend fun generate(
                systemInstruction: String,
                historyTurns: List<Pair<String, String>>,
                userPrompt: String,
                useCodingPreset: Boolean,
                onChunk: suspend (String) -> Unit
            ): GenerationResult = GenerationResult(
                text = """```tool_call
                {"tool":"patch_file","args":{"name":"game.js","search":"ctx.fillRect(0,0,0,0)","replace":"ctx.fillRect(0,0,0,0)"}}
                ```""".trimIndent(),
                ttftMs = 4L,
                tokensPerSec = 50f
            )
        }
        val eval = com.example.studio.RepairDeltaComparator.evaluate(
            preValidation = com.example.studio.ValidationReport(emptyList()),
            preRuntimeErrors = emptyList(),
            postValidation = com.example.studio.ValidationReport(emptyList()),
            postVerification = PreviewVerificationResult(
                readyState = "complete",
                domNodeCount = 2,
                canvasCount = 1,
                nonZeroCanvasCount = 1,
                canvasPainted = false,
                passed = false
            ),
            isWebProject = true
        )
        assertFalse(eval.isZeroErrorVerified)
        assertTrue(eval.reason.contains("blank", ignoreCase = true))
        workspace.deleteProject(canvasProj)
        assertNotNull(blankClient.activeModelLabel())
    }

    @Test
    fun `real parsers catch invalid js statements css parse errors malformed html and stub placeholders`() {
        // 1. Rhino parse-only AST catches balanced-brace JS statement syntax error
        val badJsStmt = mapOf(
            "index.html" to "<!DOCTYPE html><html><body><canvas id='game'></canvas><script src='game.js'></script></body></html>",
            "game.js" to "const x = 1 2;\nfunction ok() { return x; }"
        )
        val jsAstReport = WebCodeValidator.validateProjectFiles(badJsStmt)
        assertFalse(jsAstReport.isValid)
        assertTrue(jsAstReport.errors.any { it.fileName == "game.js" && it.code == "JS_SYNTAX_ERROR" })

        // 2. Pure-Kotlin CSS validator catches broken CSS declarations while accepting :root/var()
        val badCss = mapOf(
            "index.html" to "<!DOCTYPE html><html><head><link rel='stylesheet' href='style.css'></head><body><div id='a'></div></body></html>",
            "style.css" to ":root { --bg: #111; } body { width: ; }"
        )
        val cssReport = WebCodeValidator.validateProjectFiles(badCss)
        assertFalse(cssReport.isValid)
        assertTrue(cssReport.errors.any { it.fileName == "style.css" && it.code == "CSS_PARSE_ERROR" })

        // 3. Jsoup HTML parser catches unclosed structural elements
        val badHtml = mapOf(
            "index.html" to "<!DOCTYPE html><html><body><div><span>unclosed</div></body></html>"
        )
        val htmlReport = WebCodeValidator.validateProjectFiles(badHtml)
        assertFalse(htmlReport.isValid)
        assertTrue(htmlReport.errors.any { it.fileName == "index.html" && it.code.startsWith("HTML_") })

        // 4. Independent completeness rejects stub placeholders even if syntax compiles
        val stubFiles = mapOf(
            "index.html" to "<!DOCTYPE html><html><body><canvas id='game'></canvas><script src='game.js'></script></body></html>",
            "game.js" to "const c = document.getElementById('game');\n// ... rest of implementation"
        )
        val completenessIssues = WebCodeValidator.validateCompleteness(stubFiles)
        assertTrue(completenessIssues.any { it.code == "INCOMPLETE_STUB_PLACEHOLDER" })
    }

    @Test
    fun `incremental repair fixes two errors across separate attempts without blocking partial progress`() = runTest {
        val proj = workspace.createProjectFromFiles(
            name = "Multi Error Incremental",
            description = "Two errors fixed incrementally",
            files = mapOf(
                "index.html" to "<!DOCTYPE html><html><body><canvas id='game'></canvas><script src='game.js'></script></body></html>",
                "game.js" to "const c = document.getElementById('wrongCanvas');\nconst speed = ;\nconst ctx = c.getContext('2d');\nctx.fillRect(0, 0, speed, 10);"
            )
        )

        var step = 0
        val incrementalClient = object : StudioInferenceClient {
            override fun isReady() = true
            override fun activeModelLabel() = "Incremental-Fixer"
            override suspend fun generate(
                systemInstruction: String,
                historyTurns: List<Pair<String, String>>,
                userPrompt: String,
                useCodingPreset: Boolean,
                onChunk: suspend (String) -> Unit
            ): GenerationResult {
                step++
                val text = if (step == 1) {
                    // Attempt 1 fixes ONLY error 1 (2 -> 1 errors); file is not yet error-free!
                    """```tool_call
                    {"tool":"patch_file","args":{"name":"game.js","search":"getElementById('wrongCanvas')","replace":"getElementById('game')"}}
                    ```""".trimIndent()
                } else {
                    // Attempt 2 fixes remaining error 2 (1 -> 0 errors)
                    """```tool_call
                    {"tool":"patch_file","args":{"name":"game.js","search":"const speed = ;","replace":"const speed = 12;"}}
                    ```""".trimIndent()
                }
                return GenerationResult(text = text, ttftMs = 6L, tokensPerSec = 50f)
            }
        }

        val report = StudioRepairOrchestrator(workspace, incrementalClient).runAutonomousTask(
            project = proj,
            task = "Fix both errors incrementally",
            activeFileName = "game.js",
            targetPlatformLabel = "HTML5",
            extraMemoryBlock = "",
            baselineRuntimeErrors = emptyList(),
            maxContextChars = 6000,
            useCodingPreset = true,
            maxIterations = 3,
            previewVerifier = { p, _ ->
                val js = workspace.readFile(p, "game.js")
                val ok = js.contains("getElementById('game')") && js.contains("const speed = 12;")
                PreviewVerificationResult(
                    readyState = "complete",
                    domNodeCount = 2,
                    canvasCount = 1,
                    nonZeroCanvasCount = 1,
                    canvasPainted = ok,
                    frameTickOk = ok,
                    bridgeTokenValid = true,
                    passed = ok
                )
            },
            onProgress = {}
        )

        assertEquals(RepairOutcomeStatus.VERIFIED_FIXED, report.outcomeStatus)
        assertEquals(2, report.iterationsRun)
        val savedJs = workspace.readFile(proj, "game.js")
        assertTrue(savedJs.contains("getElementById('game')"))
        assertTrue(savedJs.contains("const speed = 12;"))
        val savedState = workspace.loadRepairTaskState(proj)
        assertNotNull(savedState)
        assertEquals(RepairPipelinePhase.COMPLETED, savedState!!.phase)
        assertEquals(2, savedState.repairAttemptsUsed)
        workspace.deleteProject(proj)
    }

    @Test
    fun `read only tool turns are separated from repair attempt budget and incomplete outputs are rejected`() = runTest {
        val proj = workspace.createProjectFromFiles(
            name = "Read Separation Game",
            description = "Test read budget vs repair budget",
            files = mapOf(
                "index.html" to "<!DOCTYPE html><html><body><canvas id='game'></canvas><script src='game.js'></script></body></html>",
                "game.js" to "const c = document.getElementById('badId');\nconst ctx = c.getContext('2d');\nctx.fillRect(0, 0, 10, 10);"
            )
        )

        var step = 0
        val client = object : StudioInferenceClient {
            override fun isReady() = true
            override fun activeModelLabel() = "Reader-Then-Fixer"
            override suspend fun generate(
                systemInstruction: String,
                historyTurns: List<Pair<String, String>>,
                userPrompt: String,
                useCodingPreset: Boolean,
                onChunk: suspend (String) -> Unit
            ): GenerationResult {
                step++
                return when (step) {
                    1 -> GenerationResult(
                        text = """```tool_call
                        {"tool":"list_files"}
                        ```""".trimIndent(),
                        ttftMs = 4L,
                        tokensPerSec = 50f
                    )
                    2 -> GenerationResult(
                        text = """```tool_call
                        {"tool":"read_file","args":{"name":"game.js"}}
                        ```""".trimIndent(),
                        ttftMs = 4L,
                        tokensPerSec = 50f
                    )
                    else -> GenerationResult(
                        text = """```tool_call
                        {"tool":"patch_file","args":{"name":"game.js","search":"getElementById('badId')","replace":"getElementById('game')"}}
                        ```""".trimIndent(),
                        ttftMs = 4L,
                        tokensPerSec = 50f
                    )
                }
            }
        }

        // maxIterations = 1 allows ONLY 1 repair attempt, yet 2 prior read turns must still succeed!
        val report = StudioRepairOrchestrator(workspace, client).runAutonomousTask(
            project = proj,
            task = "Inspect then fix ID",
            activeFileName = "game.js",
            targetPlatformLabel = "HTML5",
            extraMemoryBlock = "",
            baselineRuntimeErrors = emptyList(),
            maxContextChars = 6000,
            useCodingPreset = true,
            maxIterations = 1,
            previewVerifier = { p, _ ->
                val ok = workspace.readFile(p, "game.js").contains("getElementById('game')")
                PreviewVerificationResult(readyState = "complete", domNodeCount = 2, canvasCount = 1, nonZeroCanvasCount = 1, frameTickOk = ok, bridgeTokenValid = true, passed = ok)
            },
            onProgress = {}
        )

        assertEquals(RepairOutcomeStatus.VERIFIED_FIXED, report.outcomeStatus)
        val taskState = workspace.loadRepairTaskState(proj)!!
        assertEquals(2, taskState.readIterationsUsed)
        assertEquals(1, taskState.repairAttemptsUsed)

        // Aborted incomplete unclosed generation must be rejected and project left intact
        val abortedProj = workspace.createProjectFromFiles(
            name = "Aborted Output Guard",
            description = "Reject aborted incomplete fence",
            files = mapOf(
                "index.html" to "<!DOCTYPE html><html><body><canvas id='game'></canvas><script src='game.js'></script></body></html>",
                "game.js" to "const original = true;"
            )
        )
        val abortedClient = object : StudioInferenceClient {
            override fun isReady() = true
            override fun activeModelLabel() = "Aborted-Model"
            override suspend fun generate(
                systemInstruction: String,
                historyTurns: List<Pair<String, String>>,
                userPrompt: String,
                useCodingPreset: Boolean,
                onChunk: suspend (String) -> Unit
            ): GenerationResult = GenerationResult(
                text = "```javascript\nfunction partial( { // ... rest of code",
                ttftMs = 5L,
                tokensPerSec = 20f,
                abortedReason = "Generation limit reached"
            )
        }
        val abortedReport = StudioRepairOrchestrator(workspace, abortedClient).runAutonomousTask(
            project = abortedProj,
            task = "Break with aborted output",
            activeFileName = "game.js",
            targetPlatformLabel = "HTML5",
            extraMemoryBlock = "",
            baselineRuntimeErrors = emptyList(),
            maxContextChars = 6000,
            useCodingPreset = true,
            maxIterations = 1,
            previewVerifier = { _, _ -> PreviewVerificationResult(passed = true) },
            onProgress = {}
        )
        assertEquals(RepairOutcomeStatus.BLOCKED_OR_FAILED, abortedReport.outcomeStatus)
        assertEquals("const original = true;", workspace.readFile(abortedProj, "game.js"))

        workspace.deleteProject(proj)
        workspace.deleteProject(abortedProj)
    }

    @Test
    fun `delta comparator rejects any newly introduced runtime error and invalid bridge token`() {
        val preRuntime = listOf(
            DeduplicatedLogEntry(1L, "RUNTIME|game.js:10|ReferenceError: oldA", ConsoleSeverity.ERROR, "ReferenceError: oldA", "game.js", 10, "game.js:10", 1, "00:00:01", "00:00:01"),
            DeduplicatedLogEntry(2L, "RUNTIME|game.js:20|ReferenceError: oldB", ConsoleSeverity.ERROR, "ReferenceError: oldB", "game.js", 20, "game.js:20", 1, "00:00:01", "00:00:01")
        )
        val postNewRuntime = listOf(
            DeduplicatedLogEntry(3L, "RUNTIME|game.js:15|TypeError: brandNewCrash", ConsoleSeverity.ERROR, "TypeError: brandNewCrash", "game.js", 15, "game.js:15", 1, "00:00:02", "00:00:02")
        )

        // Total runtime errors dropped from 2 -> 1, yet post introduces a brand new runtime signature -> MUST REJECT as regression!
        val regEval = RepairDeltaComparator.evaluate(
            preValidation = com.example.studio.ValidationReport(emptyList()),
            preRuntimeErrors = preRuntime,
            postValidation = com.example.studio.ValidationReport(emptyList()),
            postVerification = PreviewVerificationResult(
                readyState = "complete",
                domNodeCount = 3,
                canvasCount = 1,
                nonZeroCanvasCount = 1,
                bridgeTokenValid = true,
                runtimeErrors = postNewRuntime,
                passed = false
            ),
            isWebProject = true
        )
        assertTrue(regEval.isRegression)
        assertTrue(regEval.reason.contains("new runtime error", ignoreCase = true))

        // Invalid sealed bridge token -> MUST REJECT as regression
        val tokenEval = RepairDeltaComparator.evaluate(
            preValidation = com.example.studio.ValidationReport(emptyList()),
            preRuntimeErrors = emptyList(),
            postValidation = com.example.studio.ValidationReport(emptyList()),
            postVerification = PreviewVerificationResult(
                readyState = "complete",
                domNodeCount = 3,
                canvasCount = 1,
                nonZeroCanvasCount = 1,
                bridgeTokenValid = false,
                passed = true
            ),
            isWebProject = true
        )
        assertTrue(tokenEval.isRegression)
        assertTrue(tokenEval.reason.contains("token", ignoreCase = true))
    }

    @Test
    fun `crash safe transaction journal rolls back multi file writes on exception and cancellation and seals preview token`() = runTest {
        val proj = workspace.createProjectFromFiles(
            name = "Tx Crash Recovery",
            description = "Crash-safe multi-file tx",
            files = mapOf(
                "index.html" to "<!DOCTYPE html><html><body><canvas id='game'></canvas><script src='game.js'></script></body></html>",
                "game.js" to "const txState = 'CLEAN_V1';"
            )
        )

        // Simulate mid-transaction crash after writing the first file
        var crashThrown = false
        try {
            workspace.writeMultipleFiles(
                proj,
                mapOf("game.js" to "const txState = 'DIRTY_PARTIAL';", "orphan.js" to "console.log('leftover');")
            ) {
                throw RuntimeException("Simulated mid-write crash")
            }
        } catch (_: RuntimeException) {
            crashThrown = true
        }
        assertTrue(crashThrown)
        assertFalse(workspace.hasInterruptedTransaction(proj))
        assertEquals("const txState = 'CLEAN_V1';", workspace.readFile(proj, "game.js"))
        assertFalse(workspace.listProjectFiles(proj).any { it.name == "orphan.js" })

        // Simulate coroutine cancellation mid-transaction -> NonCancellable rollback still restores V1
        var cancelledThrown = false
        try {
            workspace.writeMultipleFiles(
                proj,
                mapOf("game.js" to "const txState = 'CANCELLED_PARTIAL';", "orphan2.js" to "console.log('c');")
            ) {
                throw CancellationException("Simulated user cancel mid-write")
            }
        } catch (_: CancellationException) {
            cancelledThrown = true
        }
        assertTrue(cancelledThrown)
        assertEquals("const txState = 'CLEAN_V1';", workspace.readFile(proj, "game.js"))
        assertFalse(workspace.listProjectFiles(proj).any { it.name == "orphan2.js" })

        // Verify sealed preview verification bundle embeds unique __ppRun_ + TOKEN entrypoint
        val bundle = workspace.buildPreviewHtmlWithSourceMap(proj, injectDebugBridge = true)
        assertTrue(bundle.verificationToken.length >= 16)
        assertTrue(bundle.html.contains("'__ppRun_' + TOKEN"))
        assertTrue(bundle.html.contains("('${bundle.verificationToken}')"))
        assertTrue(bundle.html.contains("reportVerification"))

        workspace.deleteProject(proj)
    }

    @Test
    fun `token budget overflow retry compacts prompt and drops history cleanly`() = runTest {
        val bigHistory = (1..8).map { i ->
            (if (i % 2 == 0) "assistant" else "user") to "Historical message $i ".repeat(20)
        }
        val bigPrompt = (1..200).joinToString("\n") { "const item_$it = 'payload_data_$it';" }

        var observedAttempts = 0
        var secondAttemptHistoryEmpty = false
        var secondAttemptSmallerTokens = false
        var firstAttemptTokens = 0

        val res = LocalInferenceEngine.runAttemptLoopWithOverflowRetry(
            windowTokens = TokenBudget.DEFAULT_WINDOW_TOKENS,
            reservedOutputTokens = TokenBudget.DEFAULT_RESERVED_OUTPUT_TOKENS,
            systemInstruction = "System instructions",
            historyMessages = bigHistory,
            userPrompt = bigPrompt,
            maxOverflowRetries = 2
        ) { attemptIndex, fitted, _ ->
            observedAttempts++
            if (attemptIndex == 0) {
                firstAttemptTokens = fitted.estimatedInputTokens
                GenerationResult(
                    text = "",
                    ttftMs = 0L,
                    tokensPerSec = 0f,
                    error = "Inference failed: Status Code: 3. Message: Input token ids are too long. Exceeding the maximum number of tokens allowed: 4591 >= 4096"
                )
            } else {
                secondAttemptHistoryEmpty = fitted.historyMessages.isEmpty()
                secondAttemptSmallerTokens = fitted.estimatedInputTokens < firstAttemptTokens
                GenerationResult(text = "Recovered cleanly!", ttftMs = 12L, tokensPerSec = 42f)
            }
        }

        assertEquals(2, observedAttempts)
        assertTrue(secondAttemptHistoryEmpty)
        assertTrue(secondAttemptSmallerTokens)
        assertEquals("Recovered cleanly!", res.text)
        assertEquals(1, res.overflowRetriesUsed)
        assertEquals(null, res.error)
    }

    @Test
    fun `dynamic output token headroom exceeds 768 and modern css js validate cleanly without false positives`() {
        // 1. Dynamic output headroom scales up to available window instead of truncating at 768
        val genInputCap = TokenBudget.computeEffectiveInputLimit(
            contextWindowTokens = 4_096,
            reservedOutputTokens = TokenBudget.CODING_GENERATION_OUTPUT_TOKENS
        )
        assertTrue("Expected safe input cap >= 1200, was $genInputCap", genInputCap >= 1_200)
        val outputBudget = TokenBudget.computeDynamicOutputBudget(
            contextWindowTokens = 4_096,
            estimatedUsedInputTokens = 650,
            requestedOutputTokens = TokenBudget.CODING_GENERATION_OUTPUT_TOKENS,
            useCodingHeadroom = true
        )
        assertTrue("Expected dynamic output headroom >= 2048 tokens, was $outputBudget", outputBudget >= 2_048)

        // 2. Modern CSS (100dvh, clamp, CSS vars, rgba slash, aspect-ratio) & modern JS (numeric separators, empty catch, ??=) pass cleanly
        val modernFiles = mapOf(
            "index.html" to "<!DOCTYPE html><html><head><link rel=\"stylesheet\" href=\"style.css\"></head><body><canvas id=\"game\"></canvas><script src=\"game.js\"></script></body></html>",
            "style.css" to """
                :root { --accent: #38bdf8; }
                body { margin: 0; min-height: 100dvh; font-size: clamp(14px, 2vw, 20px); background: rgb(15 23 42 / 0.95); }
                #game { width: 100%; aspect-ratio: 4 / 3; touch-action: none; }
            """.trimIndent(),
            "game.js" to """
                const c = document.getElementById('game');
                const maxScore = 1_000_000;
                let state = null;
                state ??= { score: 0 };
                try {
                  const ctx = c?.getContext('2d');
                  if (ctx) { ctx.fillRect(0, 0, Math.min(20, maxScore), 20); }
                } catch {
                  console.log('fallback');
                }
            """.trimIndent()
        )
        val report = WebCodeValidator.validateProjectFiles(modernFiles)
        assertTrue("Modern CSS/JS should validate cleanly, got: ${report.summaryText()}", report.isValid)
    }

    @Test
    fun `flexible patch parser strips copied line numbers handles fences and resolves omitted filenames`() {
        val initialFiles = mapOf(
            "index.html" to "<!DOCTYPE html><html><head><link rel='stylesheet' href='style.css'></head><body><canvas id='game'></canvas><script src='game.js'></script></body></html>",
            "style.css" to "body { margin: 0;\n#game { width: 0px; height: 0px; }",
            "game.js" to "const c = document.getElementById('wrong');\nfunction draw() {\n  const ctx = c.getContext('2d');\n  ctx.fillRect(10, 10, 40, 40);\n// missing brace\ndraw();"
        )

        // Gemma outputs: thinking tags + bold FILE header + blank line + ```diff fence + copied `N: ` line numbers + omitted filename SEARCH/REPLACE
        val gemmaOutput = """
            <|thought|>Let me fix both files carefully.<|/thought|>
            **FILE: `style.css`**

            ```diff
            <<<<<<< SEARCH
            1: body { margin: 0;
            2: #game { width: 0px; height: 0px; }
            =======
            1: body { margin: 0; }
            2: #game { width: 300px; height: 200px; }
            >>>>>>> REPLACE
            ```

            ```diff
            <<<<<<< SEARCH
            1: const c = document.getElementById('wrong');
            =======
            1: const c = document.getElementById('game');
            >>>>>>> REPLACE
            ```

            FILE: game.js
            ```patch
            <<<<<<< SEARCH
            5: // missing brace
            6: draw();
            =======
            }
            draw();
            >>>>>>> REPLACE
            ```
        """.trimIndent()

        val calls = StudioToolParser.parseToolCalls(gemmaOutput)
        assertEquals(3, calls.size)

        val exec = StudioToolExecutor(initialFiles, defaultTargetFile = "game.js")
        calls.forEach { call ->
            val out = exec.execute(call)
            assertTrue("Expected patch call to succeed, got: ${out.output}", out.success)
        }
        val finalValidation = WebCodeValidator.validateProjectFiles(exec.snapshotWorkingFiles())
        assertTrue("All files should be valid after patches, got: ${finalValidation.summaryText()}", finalValidation.isValid)
    }

    @Test
    fun `extractor prefers fixed shorter code over longer buggy block promotes bounce ball html and passes 3-of-3 self test`() = runTest {
        // 1. Before (buggy, longer due to comment) vs After (fixed, shorter) + existing game.js hint + ignores diff fence
        val buggyVsFixedReply = """
            Here is the current buggy code:
            ```javascript
            const c = document.getElementById('game');
            function draw() {
              const ctx = c.getContext('2d');
              ctx.fillRect(10, 10, 40, 40);
            // Deliberate very long comment explaining why the closing brace is missing right here
            draw();
            ```

            Here is the fixed code for the script:
            ```javascript
            const c = document.getElementById('game');
            function draw() {
              const ctx = c.getContext('2d');
              ctx.fillRect(10, 10, 40, 40);
            }
            draw();
            ```
        """.trimIndent()

        val extracted = CodeBundleExtractor.extract(
            buggyVsFixedReply,
            preferredExistingFiles = mapOf("index.html" to "<html></html>", "game.js" to "const x = 1;")
        )
        assertNotNull(extracted)
        assertTrue("game.js" in extracted!!.files)
        assertFalse("Should NOT create app.js when game.js exists", "app.js" in extracted.files)
        assertTrue("Fixed code with closing brace must replace longer buggy block", WebCodeValidator.validateProjectFiles(extracted.files).isValid)

        // 2. Single custom HTML file like bounce_ball.html is promoted to index.html rather than orphaned
        val promotedProj = workspace.createProjectFromFiles(
            name = "Bounce Ball",
            description = "Single file game",
            files = mapOf("bounce_ball.html" to "<!DOCTYPE html><html><body><canvas id='game' width='320' height='240'></canvas></body></html>")
        )
        val diskNames = workspace.listProjectFiles(promotedProj).map { it.name }
        assertTrue("index.html" in diskNames)
        assertFalse("bounce_ball.html" in diskNames)
        workspace.deleteProject(promotedProj)

        // 3. Full 3-of-3 GemmaRepairSelfTestRunner pass with realistic Gemma formatting
        val realisticGemmaClient = object : StudioInferenceClient {
            override fun isReady() = true
            override fun activeModelLabel() = "Gemma-4-E4B-Realistic"
            override suspend fun generate(
                systemInstruction: String,
                historyTurns: List<Pair<String, String>>,
                userPrompt: String,
                useCodingPreset: Boolean,
                onChunk: suspend (String) -> Unit
            ): GenerationResult {
                val reply = when {
                    userPrompt.contains("Bug 1") || userPrompt.contains("Deliberate syntax bug") -> """
                        FILE: `game.js`
                        ```diff
                        <<<<<<< SEARCH
                        7:   requestAnimationFrame(draw);
                        8: // Deliberate syntax bug: missing closing brace for draw()
                        9: draw();
                        =======
                          requestAnimationFrame(draw);
                        }
                        draw();
                        >>>>>>> REPLACE
                        ```
                    """.trimIndent()
                    userPrompt.contains("wrongCanvasId") -> """
                        <<<<<<< SEARCH
                        const c = document.getElementById('wrongCanvasId');
                        =======
                        const c = document.getElementById('playfield');
                        >>>>>>> REPLACE
                    """.trimIndent()
                    else -> """
                        ```css
                        body { margin: 0; background: #090d1a; }
                        #game { display: block; width: 300px; height: 200px; }
                        ```
                    """.trimIndent()
                }
                return GenerationResult(text = reply, ttftMs = 9L, tokensPerSec = 55f)
            }
        }

        val selfTestResults = GemmaRepairSelfTestRunner(workspace, realisticGemmaClient).runDeliberateBugSuite(
            useCodingPreset = true,
            previewVerifier = { proj, _ ->
                val files = workspace.readAllProjectFiles(proj)
                val v = WebCodeValidator.validateProjectFiles(files)
                val css = files["style.css"].orEmpty()
                val nonZeroCanvas = !css.contains("width: 0px") && !css.contains("height: 0px")
                PreviewVerificationResult(
                    readyState = "complete",
                    domNodeCount = 3,
                    canvasCount = 1,
                    nonZeroCanvasCount = if (nonZeroCanvas) 1 else 0,
                    canvasPainted = v.isValid && nonZeroCanvas,
                    bridgeTokenValid = true,
                    passed = v.isValid && nonZeroCanvas
                )
            },
            onScenarioProgress = {}
        )
        assertEquals(3, selfTestResults.size)
        selfTestResults.forEach { res ->
            assertTrue("Expected scenario '${res.name}' to pass, got: ${res.details}", res.passed)
        }
    }

    @Test
    fun `pure kotlin css validator and repetition guard handle complex games without false failures`() {
        // 1. Modern CSS rules & animations validate cleanly without DOM/SAC desktop dependencies
        val goodCss = """
            :root { --bg: #0f172a; --accent: #38bdf8; }
            @keyframes pulse { 0% { opacity: 0.4; } 100% { opacity: 1; } }
            @media (max-width: 640px) {
                #hud { display: grid; gap: clamp(4px, 1.5vw, 12px); color: rgb(255 255 255 / 0.9); }
            }
            /* valid comment with colons:ignored */
            body { margin: 0; min-height: 100dvh; background: var(--bg); }
        """.trimIndent()
        val okReport = WebCodeValidator.validateProjectFiles(
            mapOf(
                "index.html" to "<!DOCTYPE html><html><head><link rel='stylesheet' href='style.css'></head><body><div id='hud'></div></body></html>",
                "style.css" to goodCss
            )
        )
        assertTrue("Expected valid modern CSS to pass, got: ${okReport.summaryText()}", okReport.isValid)

        // Broken CSS declarations (missing colon, unclosed comment, empty value) are caught
        val missingColonReport = WebCodeValidator.validateProjectFiles(
            mapOf(
                "index.html" to "<!DOCTYPE html><html><head><link rel='stylesheet' href='style.css'></head><body></body></html>",
                "style.css" to "body { color red; background: #000; }"
            )
        )
        assertFalse(missingColonReport.isValid)
        assertTrue(missingColonReport.errors.any { it.code == "CSS_PARSE_ERROR" })

        val unclosedCommentReport = WebCodeValidator.validateProjectFiles(
            mapOf(
                "index.html" to "<!DOCTYPE html><html><head><link rel='stylesheet' href='style.css'></head><body></body></html>",
                "style.css" to "/* unclosed comment\nbody { margin: 0; }"
            )
        )
        assertFalse(unclosedCommentReport.isValid)

        // 2. RepetitionGuard permits repetitive tilemap / drawRect / RTS entity code while still aborting stuck loops
        val complexValidGame = buildString {
            appendLine("```js")
            appendLine("const MAP = [")
            repeat(12) { row ->
                appendLine("  [1,0,0,1,0,2,0,1,1,0,0,1], // row $row")
            }
            appendLine("];")
            appendLine("function drawUnits(ctx, units) {")
            repeat(10) { i ->
                appendLine("  ctx.fillStyle = '#38bdf8'; ctx.fillRect(${i * 12}, 20, 8, 8);")
            }
            appendLine("  ctx.fillStyle = '#facc15'; ctx.fillRect(0, 0, 12, 12);")
            appendLine("  ctx.fillStyle = '#facc15'; ctx.fillRect(14, 0, 12, 12);")
            appendLine("  ctx.fillStyle = '#facc15'; ctx.fillRect(28, 0, 12, 12);")
            appendLine("  ctx.fillStyle = '#facc15'; ctx.fillRect(42, 0, 12, 12);")
            appendLine("}")
            appendLine("```")
        }
        val validGuard = com.example.ai.RepetitionGuard()
        val validVerdict = validGuard.check(complexValidGame)
        assertFalse(
            "Valid tilemap / canvas drawing code must not false-abort (${validVerdict.reason})",
            validVerdict.shouldAbort
        )

        val stuckGuard = com.example.ai.RepetitionGuard()
        val stuckUnit = "const stuckTokenSequenceRepeatingForeverOnLine = true;\n"
        val stuckVerdict = stuckGuard.check(stuckUnit.repeat(6))
        assertTrue("Stuck contiguous repeat must abort cleanly", stuckVerdict.shouldAbort)
        assertNotNull(stuckVerdict.reason)
    }

    @Test
    fun `eof tail context stitching auto continuation and html promotion handle complex cutoffs`() = runTest {
        // 1. Companion HTML + CSS promotes custom bounce_ball.html -> index.html without leaving duplicate HTML
        val promotedWithCss = workspace.createProjectFromFiles(
            name = "Bounce Ball CSS",
            description = "Custom HTML + CSS",
            files = mapOf(
                "bounce_ball.html" to "<!DOCTYPE html><html><head><title>Bounce</title></head><body><canvas id='game' width='320' height='240'></canvas></body></html>",
                "style.css" to "body { margin: 0; } #game { display: block; }"
            )
        )
        val promotedFiles = workspace.listProjectFiles(promotedWithCss).map { it.name }
        assertTrue("index.html" in promotedFiles)
        assertFalse("bounce_ball.html" in promotedFiles)
        assertTrue("style.css" in promotedFiles)
        assertTrue(workspace.readFile(promotedWithCss, "index.html").contains("href=\"style.css\""))
        workspace.deleteProject(promotedWithCss)

        // 2. StudioContextBuilder exposes EOF tail lines when Jsoup reports line=1 on unclosed <script>
        val longBrokenLines = buildList {
            add("<!DOCTYPE html><html><body><canvas id='game' width='320' height='240'></canvas><script>")
            for (i in 1..140) {
                add("const step$i = $i * 2;")
            }
            add("function tick() {")
            add("  ctx.fillRect(10, 10, 20, 20);")
            // Missing closing }, </script>, </body></html>
        }.joinToString("\n")
        val brokenMap = mapOf("index.html" to longBrokenLines)
        val brokenReport = WebCodeValidator.validateProjectFiles(brokenMap)
        val promptCtx = com.example.studio.StudioContextBuilder.buildPromptContext(
            projectName = "Truncated RTS",
            activeFileName = "index.html",
            allFiles = brokenMap,
            deduplicatedErrors = emptyList(),
            validationReport = brokenReport,
            history = null,
            maxBudgetChars = 4200,
            maxTokenBudget = 900
        )
        assertTrue("Context must show bottom tail lines on EOF truncation", promptCtx.contains("ctx.fillRect(10, 10, 20, 20);"))
        assertTrue("Context must show EOF truncation guidance note", promptCtx.contains("truncated at EOF", ignoreCase = true))

        // 3. runCreateAndVerifyGame stitches a 2-turn truncated complex Mini-RTS seamlessly into VERIFIED_FIXED
        val rtsProject = workspace.createProject(
            name = "Mini RTS",
            description = "Complex RTS",
            template = com.example.studio.ProjectTemplate.BLANK
        )
        var genTurn = 0
        val stitchingClient = object : StudioInferenceClient {
            override fun isReady() = true
            override fun activeModelLabel() = "MultiTurn-RTS"
            override suspend fun generate(
                systemInstruction: String,
                historyTurns: List<Pair<String, String>>,
                userPrompt: String,
                useCodingPreset: Boolean,
                onChunk: suspend (String) -> Unit
            ): GenerationResult {
                genTurn++
                val text = if (genTurn == 1) {
                    // Turn 1 cuts off mid-script with unclosed fence & missing closing tags
                    """
                    index.html:
                    ```html
                    <!DOCTYPE html><html><head><title>Mini RTS</title></head><body><canvas id="game" width="400" height="300"></canvas><script>
                    const canvas = document.getElementById('game');
                    const ctx = canvas.getContext('2d');
                    const units = [{ x: 40, y: 40 }, { x: 80, y: 90 }];
                    function render() {
                      ctx.fillStyle = '#0f172a';
                    """.trimIndent()
                } else {
                    // Turn 2 continues (with an accidental repeated line + duplicate opening fence!) and finishes cleanly
                    """
                    ```html
                      ctx.fillStyle = '#0f172a';
                      ctx.fillRect(0, 0, canvas.width, canvas.height);
                      ctx.fillStyle = '#38bdf8';
                      units.forEach(u => ctx.fillRect(u.x, u.y, 12, 12));
                    }
                    render();
                    </script></body></html>
                    ```
                    """.trimIndent()
                }
                return GenerationResult(text = text, ttftMs = 8L, tokensPerSec = 50f)
            }
        }
        val rtsReport = StudioRepairOrchestrator(workspace, stitchingClient).runCreateAndVerifyGame(
            project = rtsProject,
            gameIdeaPrompt = "Build a mini RTS with selectable units on Canvas",
            targetPlatformLabel = "HTML5 Game",
            extraMemoryBlock = "",
            maxContextChars = 8000,
            useCodingPreset = true,
            previewVerifier = { p, _ ->
                val html = workspace.readFile(p, "index.html")
                val ok = html.contains("units.forEach") && html.contains("</script></body></html>")
                PreviewVerificationResult(
                    readyState = "complete",
                    domNodeCount = 3,
                    canvasCount = 1,
                    nonZeroCanvasCount = 1,
                    canvasPainted = ok,
                    bridgeTokenValid = true,
                    passed = ok
                )
            },
            onProgress = {}
        )
        assertEquals(RepairOutcomeStatus.VERIFIED_FIXED, rtsReport.outcomeStatus)
        assertEquals(2, genTurn)
        val savedRtsHtml = workspace.readFile(rtsProject, "index.html")
        assertTrue(savedRtsHtml.contains("const units ="))
        assertTrue(savedRtsHtml.contains("render();"))
        workspace.deleteProject(rtsProject)

        // 4. runAutonomousTask completes a truncated bounce_ball.html EOF file via tail SEARCH/REPLACE
        val eofProject = workspace.createProjectFromFiles(
            name = "Truncated Bounce",
            description = "EOF repair",
            files = mapOf(
                "index.html" to """
                    <!DOCTYPE html><html><body><canvas id="game" width="320" height="240"></canvas><script>
                    const canvas = document.getElementById('game');
                    const ctx = canvas.getContext('2d');
                    function draw() {
                      ctx.fillStyle = '#22c55e';
                      ctx.fillRect(20, 20, 30, 30);
                """.trimIndent()
            )
        )
        val eofFixClient = object : StudioInferenceClient {
            override fun isReady() = true
            override fun activeModelLabel() = "EOF-Patcher"
            override suspend fun generate(
                systemInstruction: String,
                historyTurns: List<Pair<String, String>>,
                userPrompt: String,
                useCodingPreset: Boolean,
                onChunk: suspend (String) -> Unit
            ): GenerationResult {
                assertTrue(userPrompt.contains("ctx.fillRect(20, 20, 30, 30);"))
                return GenerationResult(
                    text = """
                    FILE: index.html
                    <<<<<<< SEARCH
                      ctx.fillStyle = '#22c55e';
                      ctx.fillRect(20, 20, 30, 30);
                    =======
                      ctx.fillStyle = '#22c55e';
                      ctx.fillRect(20, 20, 30, 30);
                    }
                    draw();
                    </script></body></html>
                    >>>>>>> REPLACE
                    """.trimIndent(),
                    ttftMs = 6L,
                    tokensPerSec = 50f
                )
            }
        }
        val eofReport = StudioRepairOrchestrator(workspace, eofFixClient).runAutonomousTask(
            project = eofProject,
            task = "Complete and fix truncated HTML",
            activeFileName = "index.html",
            targetPlatformLabel = "HTML5",
            extraMemoryBlock = "",
            baselineRuntimeErrors = emptyList(),
            maxContextChars = 6000,
            useCodingPreset = true,
            maxIterations = 2,
            previewVerifier = { p, _ ->
                val ok = workspace.readFile(p, "index.html").contains("draw();")
                PreviewVerificationResult(
                    readyState = "complete",
                    domNodeCount = 2,
                    canvasCount = 1,
                    nonZeroCanvasCount = 1,
                    canvasPainted = ok,
                    bridgeTokenValid = true,
                    passed = ok
                )
            },
            onProgress = {}
        )
        assertEquals(RepairOutcomeStatus.VERIFIED_FIXED, eofReport.outcomeStatus)
        workspace.deleteProject(eofProject)
    }

    @Test
    fun `html parse error line mapping, unfenced html extraction, and opening brace focus work accurately`() = runTest {
        // 1. Jsoup HTML_PARSE_ERROR reports the real line number on multiline HTML (not line 1)
        val brokenHtml = """
            <!DOCTYPE html>
            <html>
            <head><title>Line Test</title></head>
            <body>
              <main>
                <p>Hello</p>
              </div>
            </body>
            </html>
        """.trimIndent()
        val htmlReport = WebCodeValidator.validateProjectFiles(mapOf("index.html" to brokenHtml))
        val parseErr = htmlReport.errors.firstOrNull { it.code == "HTML_PARSE_ERROR" }
        assertNotNull("Expected HTML_PARSE_ERROR on stray </div>", parseErr)
        assertEquals(7, parseErr!!.line)

        // 2. CodeBundleExtractor recovers unfenced HTML (both complete and truncated EOF)
        val unfencedComplete = "Sure, here is your self-contained web app:\n\n<!DOCTYPE html><html><head><title>Self</title></head><body><canvas id='game' width='320' height='240'></canvas><script>console.log('ok');</script></body></html>"
        val extractedUnfenced = CodeBundleExtractor.extract(unfencedComplete)
        assertNotNull(extractedUnfenced)
        assertTrue(extractedUnfenced!!.isWebProject)
        assertFalse(extractedUnfenced.recoveredFromUnclosedFence)
        assertTrue("index.html" in extractedUnfenced.files)

        val unfencedTruncated = "<!DOCTYPE html><html><head><title>Cut</title></head><body><canvas id='game' width='320' height='240'></canvas><script>\nfunction loop() { ctx.fillRect(0, 0, 10, 10);"
        val extractedCut = CodeBundleExtractor.extract(unfencedTruncated)
        assertNotNull(extractedCut)
        assertTrue(extractedCut!!.recoveredFromUnclosedFence)
        assertTrue(CodeBundleExtractor.needsContinuation(unfencedTruncated))

        // 3. StudioContextBuilder exposes BOTH the opening brace line and mismatched closing line even on large files
        val jsLines = mutableListOf("<!DOCTYPE html><html><body><canvas id='game' width='320' height='240'></canvas><script>")
        for (i in 1..14) jsLines.add("const c$i = $i;")
        jsLines.add("function initGame() {") // line 16
        for (i in 17..95) jsLines.add("  const row$i = $i;")
        jsLines.add("  resetGame());") // unexpected ')' on line 96 inside '{' opened on line 16!
        jsLines.add("}")
        for (i in 98..150) jsLines.add("const tail$i = $i;")
        jsLines.add("</script></body></html>")
        val jsBrokenMap = mapOf("index.html" to jsLines.joinToString("\n"))
        val jsReport = WebCodeValidator.validateProjectFiles(jsBrokenMap)
        assertFalse(jsReport.isValid)
        val ctx = com.example.studio.StudioContextBuilder.buildPromptContext(
            projectName = "lets make a self-contained",
            activeFileName = "index.html",
            allFiles = jsBrokenMap,
            deduplicatedErrors = emptyList(),
            validationReport = jsReport,
            history = null,
            maxBudgetChars = 4200,
            maxTokenBudget = 900
        )
        assertTrue("Context must focus opening brace line 16", ctx.contains("function initGame() {"))
        assertTrue("Context must focus mismatched line 96", ctx.contains("resetGame());"))
    }

    @Test
    fun `ast semantic checks catch const reassignment and typos while playability and line-shift guards prevent loops`() {
        // 1. Reassigning or incrementing a const is caught statically with its declaration line;
        //    shadowing const locally or mutating an object property passes cleanly.
        val constBugLines = buildList {
            add("<!DOCTYPE html><html><body><canvas id='game'></canvas><script>") // 1
            add("const pickleEl = document.getElementById('game');") // 2
            add("const PICKLE_SIZE = 50;") // 3
            add("const state = { y: 100 };") // 4
            for (i in 5..85) add("const pad$i = $i;")
            add("function init() {") // 86
            add("  pickleEl = document.createElement('div');") // 87 -> illegal reassignment of const line 2
            add("  PICKLE_SIZE++;") // 88 -> illegal increment of const line 3
            add("  state.y += 5;") // 89 -> valid property mutation
            add("  const pad10 = 99;") // 90 -> valid local shadowed const
            add("}")
            add("</script></body></html>")
        }.joinToString("\n")
        val constReport = WebCodeValidator.validateProjectFiles(mapOf("index.html" to constBugLines))
        assertFalse(constReport.isValid)
        val constErrs = constReport.errors.filter { it.code == "JS_CONST_REASSIGNMENT" }
        assertEquals(2, constErrs.size)
        assertTrue(constErrs.any { it.line == 87 && it.message.contains("line 2") })
        assertTrue(constErrs.any { it.line == 88 && it.message.contains("line 3") })

        // ContextBuilder must focus BOTH the declaration line (2) and the bug line (87)
        val focusCtx = StudioContextBuilder.buildPromptContext(
            projectName = "Const Test",
            activeFileName = "index.html",
            allFiles = mapOf("index.html" to constBugLines),
            deduplicatedErrors = emptyList(),
            validationReport = constReport,
            history = null,
            maxBudgetChars = 4200,
            maxTokenBudget = 900
        )
        assertTrue("Context must include const declaration line 2", focusCtx.contains("2: const pickleEl"))
        assertTrue("Context must include reassignment line 87", focusCtx.contains("87:   pickleEl ="))

        // 2. Near-miss undefined typo detection (PICKLESIZE vs PICKLE_SIZE) + keyboard-only touch check
        val pickleLikeHtml = """
            <!DOCTYPE html><html><body><div id="game-over"><button onclick="resetGame()">Try Again</button></div><script>
            const PICKLE_SIZE = 50;
            function resetGame() {}
            function check(py, height) {
              return py + PICKLESIZE > 600 - height;
            }
            document.addEventListener('keydown', (e) => { if (e.code === 'Space') resetGame(); });
            const safeObj = { PICKLESIZE: 10 };
            console.log(safeObj.PICKLESIZE, Math.max(1, 2));
            </script></body></html>
        """.trimIndent()
        val typoReport = WebCodeValidator.validateProjectFiles(
            files = mapOf("index.html" to pickleLikeHtml),
            targetPlatformLabel = "HTML5 Procedural + Touch"
        )
        assertFalse(typoReport.isValid)
        val typoErr = typoReport.errors.firstOrNull { it.code == "JS_UNDEFINED_TYPO" }
        assertNotNull("Expected JS_UNDEFINED_TYPO for PICKLESIZE", typoErr)
        assertEquals(5, typoErr!!.line)
        assertTrue(typoErr.message.contains("PICKLE_SIZE"))
        assertTrue(
            "Expected keyboard-only touch error for HTML5 Procedural + Touch",
            typoReport.errors.any { it.code == "GAME_MISSING_TOUCH_CONTROLS" }
        )

        // With pointerdown added and typo fixed, HTML5 Procedural + Touch validates cleanly
        val fixedTouchHtml = pickleLikeHtml
            .replace("PICKLESIZE >", "PICKLE_SIZE >")
            .replace(
                "document.addEventListener('keydown'",
                "document.addEventListener('pointerdown', () => resetGame());\ndocument.addEventListener('keydown'"
            )
        val touchClean = WebCodeValidator.validateProjectFiles(
            files = mapOf("index.html" to fixedTouchHtml),
            targetPlatformLabel = "HTML5 Procedural + Touch"
        )
        assertTrue("Expected fixed touch game to pass, got: ${touchClean.summaryText()}", touchClean.isValid)

        // 3. Shifted runtime line numbers must NOT cause false-positive regression rollback
        val preConstErr = listOf(
            DeduplicatedLogEntry(1L, "RUNTIME|index.html:296|Uncaught TypeError: Assignment to constant variable.", ConsoleSeverity.ERROR, "Uncaught TypeError: Assignment to constant variable.", "index.html", 296, "index.html:296", 1, "00:00:01", "00:00:01")
        )
        val shiftedConstErr = listOf(
            DeduplicatedLogEntry(2L, "RUNTIME|index.html:295|Uncaught TypeError: Assignment to constant variable.", ConsoleSeverity.ERROR, "Uncaught TypeError: Assignment to constant variable.", "index.html", 295, "index.html:295", 1, "00:00:02", "00:00:02")
        )
        val shiftedEval = RepairDeltaComparator.evaluate(
            preValidation = com.example.studio.ValidationReport(emptyList()),
            preRuntimeErrors = preConstErr,
            postValidation = com.example.studio.ValidationReport(emptyList()),
            postVerification = PreviewVerificationResult(
                readyState = "complete",
                domNodeCount = 8,
                canvasCount = 1,
                nonZeroCanvasCount = 1,
                canvasPainted = true,
                bridgeTokenValid = true,
                runtimeErrors = shiftedConstErr,
                passed = false
            ),
            isWebProject = true
        )
        assertFalse("Same error shifted from line 296 to 295 must NOT trigger rollback_regression", shiftedEval.isRegression)

        // 4. Instant Game Over on load is rejected from VERIFIED_FIXED even with 0 console errors
        val instantDeathEval = RepairDeltaComparator.evaluate(
            preValidation = com.example.studio.ValidationReport(emptyList()),
            preRuntimeErrors = emptyList(),
            postValidation = com.example.studio.ValidationReport(emptyList()),
            postVerification = PreviewVerificationResult(
                readyState = "complete",
                domNodeCount = 8,
                canvasCount = 1,
                nonZeroCanvasCount = 1,
                canvasPainted = true,
                instantGameOver = true,
                bridgeTokenValid = true,
                passed = true
            ),
            isWebProject = true
        )
        assertFalse(instantDeathEval.isZeroErrorVerified)
        assertTrue(instantDeathEval.reason.contains("Game Over", ignoreCase = true))
    }
}
