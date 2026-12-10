package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.ai.GenerationResult
import com.example.ai.LocalInferenceEngine
import com.example.ai.RepetitionGuard
import com.example.data.db.PocketPalDatabase
import com.example.data.prefs.SettingsStore
import com.example.studio.CodeBundleExtractor
import com.example.studio.ConsoleErrorDeduplicator
import com.example.studio.ConsoleSeverity
import com.example.studio.ErrorLogFormatter
import com.example.studio.GemmaRepairSelfTestRunner
import com.example.studio.LocalEngineStudioInferenceClient
import com.example.studio.PreviewVerificationResult
import com.example.studio.ProjectWorkspaceManager
import com.example.studio.RepairOutcomeStatus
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
}
