package com.example.studio

import com.example.ai.EnginePhase
import com.example.ai.GenerationOptions
import com.example.ai.GenerationResult
import com.example.ai.LocalInferenceEngine
import com.example.data.db.CodingProjectEntity
import com.example.data.prefs.AppSettings
import com.example.data.prefs.SettingsStore
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first

interface StudioInferenceClient {
    fun isReady(): Boolean
    fun activeModelLabel(): String
    suspend fun generate(
        systemInstruction: String,
        historyTurns: List<Pair<String, String>>,
        userPrompt: String,
        useCodingPreset: Boolean,
        onChunk: suspend (String) -> Unit
    ): GenerationResult
}

class LocalEngineStudioInferenceClient(
    private val engine: LocalInferenceEngine,
    private val settingsStore: SettingsStore
) : StudioInferenceClient {
    override fun isReady(): Boolean = engine.metrics.value.phase == EnginePhase.READY

    override fun activeModelLabel(): String = engine.metrics.value.loadedModelName

    override suspend fun generate(
        systemInstruction: String,
        historyTurns: List<Pair<String, String>>,
        userPrompt: String,
        useCodingPreset: Boolean,
        onChunk: suspend (String) -> Unit
    ): GenerationResult {
        val settings: AppSettings = settingsStore.settingsFlow.first()
        return engine.generateStreaming(
            systemInstruction = systemInstruction,
            historyMessages = historyTurns,
            userPrompt = userPrompt,
            settings = settings,
            options = GenerationOptions(
                useCodingPreset = useCodingPreset,
                maxOutputChars = 14_000,
                enableRepetitionGuard = true
            ),
            onChunk = onChunk
        )
    }
}

data class RepairProgressUpdate(
    val iteration: Int,
    val maxIterations: Int,
    val phaseLabel: String,
    val streamingText: String = "",
    val toolsExecuted: List<String> = emptyList()
)

data class AutonomousRepairReport(
    val outcomeStatus: RepairOutcomeStatus,
    val checkpointId: String,
    val iterationsRun: Int,
    val toolsExecuted: List<String>,
    val modifiedFiles: Set<String>,
    val preErrorCount: Int,
    val postErrorCount: Int,
    val validationReport: ValidationReport,
    val verificationResult: PreviewVerificationResult?,
    val finalModelOutput: String,
    val summary: String,
    val rolledBack: Boolean
)

/**
 * Compares error sets before and after a candidate edit and rejects regressions or unverified claims.
 */
object RepairDeltaComparator {

    data class DeltaEvaluation(
        val preSignatures: Set<String>,
        val postSignatures: Set<String>,
        val isRegression: Boolean,
        val isZeroErrorVerified: Boolean,
        val isImproved: Boolean,
        val reason: String
    )

    fun evaluate(
        preValidation: ValidationReport,
        preRuntimeErrors: List<DeduplicatedLogEntry>,
        postValidation: ValidationReport,
        postVerification: PreviewVerificationResult?,
        isWebProject: Boolean
    ): DeltaEvaluation {
        val preSigs = buildSet {
            preValidation.errors.forEach { add("STATIC|${it.fileName}:${it.line ?: -1}|${it.code}|${it.message}") }
            preRuntimeErrors.filter { it.severity == ConsoleSeverity.ERROR }.forEach { add(it.signature) }
        }
        val postSigs = buildSet {
            postValidation.errors.forEach { add("STATIC|${it.fileName}:${it.line ?: -1}|${it.code}|${it.message}") }
            postVerification?.runtimeErrors?.filter { it.severity == ConsoleSeverity.ERROR }?.forEach { add(it.signature) }
        }

        // 1. Static validation regressions
        if (!postValidation.isValid) {
            return DeltaEvaluation(
                preSignatures = preSigs,
                postSignatures = postSigs,
                isRegression = true,
                isZeroErrorVerified = false,
                isImproved = false,
                reason = "Static syntax/type check failed after patch (${postValidation.errors.size} error(s))."
            )
        }

        // 2. If web project & preview verification ran, check functional & error delta
        if (isWebProject && postVerification != null) {
            val newlyIntroduced = postSigs - preSigs
            if (postVerification.domNodeCount == 0) {
                return DeltaEvaluation(
                    preSignatures = preSigs,
                    postSignatures = postSigs,
                    isRegression = true,
                    isZeroErrorVerified = false,
                    isImproved = false,
                    reason = "Regression: DOM rendered 0 elements after patch."
                )
            }
            if (postVerification.canvasCount > 0 && postVerification.nonZeroCanvasCount == 0) {
                return DeltaEvaluation(
                    preSignatures = preSigs,
                    postSignatures = postSigs,
                    isRegression = true,
                    isZeroErrorVerified = false,
                    isImproved = false,
                    reason = "Regression: <canvas> element collapsed to 0x0 size."
                )
            }
            if (postSigs.size > preSigs.size) {
                return DeltaEvaluation(
                    preSignatures = preSigs,
                    postSignatures = postSigs,
                    isRegression = true,
                    isZeroErrorVerified = false,
                    isImproved = false,
                    reason = "Regression: errors increased from ${preSigs.size} to ${postSigs.size}."
                )
            }
            if (newlyIntroduced.isNotEmpty() && postSigs.size >= preSigs.size) {
                return DeltaEvaluation(
                    preSignatures = preSigs,
                    postSignatures = postSigs,
                    isRegression = true,
                    isZeroErrorVerified = false,
                    isImproved = false,
                    reason = "Regression: introduced new runtime error (${newlyIntroduced.first()})."
                )
            }
            val zeroErrors = postSigs.isEmpty() && postVerification.passed
            val improved = postSigs.size < preSigs.size || (preSigs.isEmpty() && zeroErrors)
            val reason = when {
                zeroErrors -> "Verified fixed: 0 static errors, 0 runtime errors, DOM & canvas functional checks passed."
                improved -> "Partially improved: errors reduced from ${preSigs.size} to ${postSigs.size}."
                else -> "No improvement: ${postSigs.size} error(s) remain."
            }
            return DeltaEvaluation(
                preSignatures = preSigs,
                postSignatures = postSigs,
                isRegression = false,
                isZeroErrorVerified = zeroErrors,
                isImproved = improved,
                reason = reason
            )
        }

        // Non-web native project: static verified only
        return DeltaEvaluation(
            preSignatures = preSigs,
            postSignatures = postSigs,
            isRegression = false,
            isZeroErrorVerified = false,
            isImproved = true,
            reason = "Static checks passed for native Anbernic bundle (runtime requires RG35XXSP hardware)."
        )
    }
}

/**
 * Orchestrates the autonomous Diagnose -> Tool-Call/Patch -> Static Validate -> Transactional Apply ->
 * Live WebView Preview & Functional Smoke Test -> Before/After Delta Comparison -> Commit or Rollback loop.
 */
class StudioRepairOrchestrator(
    private val workspace: ProjectWorkspaceManager,
    private val inferenceClient: StudioInferenceClient
) {
    suspend fun runAutonomousTask(
        project: CodingProjectEntity,
        task: String,
        activeFileName: String,
        targetPlatformLabel: String,
        extraMemoryBlock: String,
        baselineRuntimeErrors: List<DeduplicatedLogEntry>,
        maxContextChars: Int,
        useCodingPreset: Boolean,
        maxIterations: Int = 3,
        previewVerifier: suspend (CodingProjectEntity, PreviewBundleResult) -> PreviewVerificationResult,
        onProgress: (RepairProgressUpdate) -> Unit
    ): AutonomousRepairReport {
        val initialFiles = workspace.readAllProjectFiles(project)
        val isWebProject = "index.html" in initialFiles
        val preValidation = WebCodeValidator.validateProjectFiles(initialFiles)
        val history = workspace.loadDebugHistory(project)
        val checkpoint = workspace.createCheckpoint(project, "Pre-repair: ${task.take(48)}")

        val preErrorCount = preValidation.errors.size +
            baselineRuntimeErrors.count { it.severity == ConsoleSeverity.ERROR }

        val systemPrompt = buildToolSystemPrompt(targetPlatformLabel, extraMemoryBlock)
        var executor = StudioToolExecutor(initialFiles)
        val allToolsExecuted = mutableListOf<String>()
        val conversationTurns = mutableListOf<Pair<String, String>>()
        var lastModelOutput = ""
        var lastVerification: PreviewVerificationResult? = null
        var bestFiles = initialFiles
        var bestDelta: RepairDeltaComparator.DeltaEvaluation? = null
        var iterationsRun = 0

        var nextUserPrompt = buildInitialUserPrompt(
            projectName = project.name,
            activeFileName = activeFileName,
            task = task,
            allFiles = initialFiles,
            deduplicatedErrors = baselineRuntimeErrors,
            validationReport = preValidation,
            history = history,
            maxBudgetChars = maxContextChars
        )

        try {
            for (iteration in 1..maxIterations) {
                currentCoroutineContext().ensureActive()
                iterationsRun = iteration
                onProgress(
                    RepairProgressUpdate(
                        iteration = iteration,
                        maxIterations = maxIterations,
                        phaseLabel = "Diagnosing & generating targeted patch ($iteration/$maxIterations)...",
                        toolsExecuted = allToolsExecuted.toList()
                    )
                )

                val genResult = inferenceClient.generate(
                    systemInstruction = systemPrompt,
                    historyTurns = conversationTurns.takeLast(4),
                    userPrompt = nextUserPrompt,
                    useCodingPreset = useCodingPreset,
                    onChunk = { partial ->
                        onProgress(
                            RepairProgressUpdate(
                                iteration = iteration,
                                maxIterations = maxIterations,
                                phaseLabel = "Streaming AI response ($iteration/$maxIterations)...",
                                streamingText = partial,
                                toolsExecuted = allToolsExecuted.toList()
                            )
                        )
                    }
                )

                if (genResult.cancelled) {
                    workspace.rollbackToCheckpoint(project, checkpoint.id)
                    throw CancellationException("Cancelled by user")
                }
                if (genResult.error != null && genResult.text.isBlank()) {
                    workspace.rollbackToCheckpoint(project, checkpoint.id)
                    return finalizeReport(
                        project = project,
                        prompt = task,
                        checkpoint = checkpoint,
                        status = RepairOutcomeStatus.BLOCKED_OR_FAILED,
                        iterationsRun = iteration,
                        toolsExecuted = allToolsExecuted,
                        modifiedFiles = emptySet(),
                        preValidation = preValidation,
                        preRuntimeErrors = baselineRuntimeErrors,
                        postValidation = preValidation,
                        postVerification = null,
                        finalModelOutput = genResult.error,
                        summary = "Inference failed: ${genResult.error}",
                        rolledBack = true
                    )
                }

                lastModelOutput = genResult.text
                if (genResult.abortedReason != null) {
                    allToolsExecuted.add("guard_abort:${genResult.abortedReason}")
                }

                val parsedCalls = StudioToolParser.parseToolCalls(lastModelOutput)
                val roundFeedback = StringBuilder()
                var requestedFinish = false
                var editAppliedThisRound = false

                if (parsedCalls.isNotEmpty()) {
                    for (call in parsedCalls.take(6)) {
                        currentCoroutineContext().ensureActive()
                        val outcome = executor.execute(call)
                        allToolsExecuted.add("${call.tool}(${if (outcome.success) "ok" else "err"})")
                        roundFeedback.appendLine("[TOOL ${call.tool}] -> ${outcome.output}")
                        if (outcome.modifiedFiles.isNotEmpty()) {
                            editAppliedThisRound = true
                        }
                        if (outcome.shouldFinish) {
                            requestedFinish = true
                        }
                    }
                } else {
                    // Fallback: extract valid markdown code blocks ONLY if they pass filename + syntax validation
                    val bundle = CodeBundleExtractor.extract(lastModelOutput)
                    if (bundle != null && bundle.files.isNotEmpty()) {
                        for ((fName, fContent) in bundle.files) {
                            val stageOutcome = executor.execute(
                                ToolCallRequest(
                                    tool = "write_file",
                                    args = org.json.JSONObject().apply {
                                        put("name", fName)
                                        put("content", fContent)
                                    }
                                )
                            )
                            allToolsExecuted.add("fallback_write($fName:${if (stageOutcome.success) "ok" else "err"})")
                            roundFeedback.appendLine("[EXTRACT $fName] -> ${stageOutcome.output}")
                            if (stageOutcome.success) editAppliedThisRound = true
                        }
                    } else {
                        roundFeedback.appendLine("No valid tool_call JSON or valid code block detected. Use ```tool_call``` JSON (`read_file`, `patch_file`, `replace_lines`, `run_preview_test`).")
                    }
                }

                // If working files changed (or finish requested after changes), commit & run live Preview verification!
                val candidateFiles = executor.snapshotWorkingFiles()
                val postValidation = WebCodeValidator.validateProjectFiles(candidateFiles)

                if (editAppliedThisRound && postValidation.isValid) {
                    onProgress(
                        RepairProgressUpdate(
                            iteration = iteration,
                            maxIterations = maxIterations,
                            phaseLabel = "Applying patch & running live Preview smoke tests...",
                            streamingText = lastModelOutput,
                            toolsExecuted = allToolsExecuted.toList()
                        )
                    )
                    workspace.writeMultipleFiles(project, candidateFiles)
                    val verification = if (isWebProject) {
                        val previewBundle = workspace.buildPreviewHtmlWithSourceMap(project, injectDebugBridge = true)
                        previewVerifier(project, previewBundle)
                    } else null

                    lastVerification = verification
                    val delta = RepairDeltaComparator.evaluate(
                        preValidation = preValidation,
                        preRuntimeErrors = baselineRuntimeErrors,
                        postValidation = postValidation,
                        postVerification = verification,
                        isWebProject = isWebProject
                    )

                    if (delta.isRegression) {
                        // Reject regression & rollback!
                        workspace.rollbackToCheckpoint(project, checkpoint.id)
                        workspace.writeMultipleFiles(project, bestFiles)
                        executor = StudioToolExecutor(bestFiles)
                        allToolsExecuted.add("rollback_regression")
                        roundFeedback.appendLine("REGRESSION REJECTED & ROLLED BACK: ${delta.reason}")
                        verification?.runtimeErrors?.take(5)?.forEach { err ->
                            roundFeedback.appendLine("  - (${err.displayLocation}): ${err.message}")
                        }
                    } else {
                        bestFiles = candidateFiles
                        bestDelta = delta

                        if (!isWebProject) {
                            return finalizeReport(
                                project = project,
                                prompt = task,
                                checkpoint = checkpoint,
                                status = RepairOutcomeStatus.APPLIED_UNVERIFIED,
                                iterationsRun = iteration,
                                toolsExecuted = allToolsExecuted,
                                modifiedFiles = executor.modifiedFiles,
                                preValidation = preValidation,
                                preRuntimeErrors = baselineRuntimeErrors,
                                postValidation = postValidation,
                                postVerification = null,
                                finalModelOutput = lastModelOutput,
                                summary = delta.reason,
                                rolledBack = false
                            )
                        }

                        if (delta.isZeroErrorVerified) {
                            return finalizeReport(
                                project = project,
                                prompt = task,
                                checkpoint = checkpoint,
                                status = RepairOutcomeStatus.VERIFIED_FIXED,
                                iterationsRun = iteration,
                                toolsExecuted = allToolsExecuted,
                                modifiedFiles = executor.modifiedFiles,
                                preValidation = preValidation,
                                preRuntimeErrors = baselineRuntimeErrors,
                                postValidation = postValidation,
                                postVerification = verification,
                                finalModelOutput = lastModelOutput,
                                summary = delta.reason,
                                rolledBack = false
                            )
                        }

                        roundFeedback.appendLine("Preview Verification Result: ${delta.reason}")
                        verification?.runtimeErrors?.take(6)?.forEach { err ->
                            roundFeedback.appendLine("  - Remaining error (${err.displayLocation}): ${err.message}")
                        }
                    }
                } else if (!postValidation.isValid) {
                    roundFeedback.appendLine("Static validation blocked apply:\n${postValidation.summaryText()}")
                    // Keep bestFiles on disk
                    workspace.writeMultipleFiles(project, bestFiles)
                    executor = StudioToolExecutor(bestFiles)
                } else if (requestedFinish) {
                    // Model claimed finished without making any edits — run verification to check truth!
                    if (isWebProject && preValidation.isValid && baselineRuntimeErrors.none { it.severity == ConsoleSeverity.ERROR }) {
                        val previewBundle = workspace.buildPreviewHtmlWithSourceMap(project, injectDebugBridge = true)
                        val v = previewVerifier(project, previewBundle)
                        lastVerification = v
                        if (v.passed && v.runtimeErrors.none { it.severity == ConsoleSeverity.ERROR }) {
                            return finalizeReport(
                                project = project,
                                prompt = task,
                                checkpoint = checkpoint,
                                status = RepairOutcomeStatus.VERIFIED_FIXED,
                                iterationsRun = iteration,
                                toolsExecuted = allToolsExecuted,
                                modifiedFiles = emptySet(),
                                preValidation = preValidation,
                                preRuntimeErrors = baselineRuntimeErrors,
                                postValidation = preValidation,
                                postVerification = v,
                                finalModelOutput = lastModelOutput,
                                summary = "Verified project already passes static and live Preview checks with 0 errors.",
                                rolledBack = false
                            )
                        }
                    }
                    roundFeedback.appendLine("VERIFICATION NOT PASSED: Do NOT call finish until errors are patched and verified.")
                }

                conversationTurns.add("user" to nextUserPrompt.take(3500))
                conversationTurns.add("model" to lastModelOutput.take(2500))

                nextUserPrompt = buildString {
                    appendLine("Tool & Verification Feedback from Iteration $iteration:")
                    appendLine(roundFeedback.toString().trim())
                    if (genResult.abortedReason != null) {
                        appendLine("NOTE: Previous stream hit guard (${genResult.abortedReason}). Keep patch concise using `patch_file` only.")
                    }
                    appendLine("\nDiagnose any remaining errors above and emit targeted `patch_file` / `replace_lines` / `read_file` tool calls.")
                }
            }

            // Bounded retries exhausted -> determine honest final status
            val finalFiles = workspace.readAllProjectFiles(project)
            val finalValidation = WebCodeValidator.validateProjectFiles(finalFiles)
            val finalDelta = bestDelta
            val finalStatus = when {
                finalDelta != null && finalDelta.isImproved -> RepairOutcomeStatus.IMPROVED_PARTIAL
                allToolsExecuted.contains("rollback_regression") -> {
                    workspace.rollbackToCheckpoint(project, checkpoint.id)
                    RepairOutcomeStatus.ROLLED_BACK_REGRESSION
                }
                !finalValidation.isValid -> {
                    workspace.rollbackToCheckpoint(project, checkpoint.id)
                    RepairOutcomeStatus.ROLLED_BACK_VALIDATION
                }
                else -> {
                    workspace.rollbackToCheckpoint(project, checkpoint.id)
                    RepairOutcomeStatus.BLOCKED_OR_FAILED
                }
            }
            val wasRolledBack = finalStatus == RepairOutcomeStatus.ROLLED_BACK_REGRESSION ||
                finalStatus == RepairOutcomeStatus.ROLLED_BACK_VALIDATION ||
                finalStatus == RepairOutcomeStatus.BLOCKED_OR_FAILED

            val summary = when (finalStatus) {
                RepairOutcomeStatus.IMPROVED_PARTIAL ->
                    "Partially improved after $maxIterations iteration(s): ${finalDelta?.reason}"
                RepairOutcomeStatus.ROLLED_BACK_REGRESSION ->
                    "Rolled back to checkpoint ${checkpoint.id}: all attempted patches caused regressions or failed checks."
                RepairOutcomeStatus.ROLLED_BACK_VALIDATION ->
                    "Rolled back to checkpoint ${checkpoint.id}: validation errors remained unresolved."
                else ->
                    "Unable to verify a fix within $maxIterations attempt(s); checkpoint ${checkpoint.id} preserved. Before: $preErrorCount error(s)."
            }

            return finalizeReport(
                project = project,
                prompt = task,
                checkpoint = checkpoint,
                status = finalStatus,
                iterationsRun = iterationsRun,
                toolsExecuted = allToolsExecuted,
                modifiedFiles = if (wasRolledBack) emptySet() else executor.modifiedFiles,
                preValidation = preValidation,
                preRuntimeErrors = baselineRuntimeErrors,
                postValidation = if (wasRolledBack) preValidation else finalValidation,
                postVerification = lastVerification,
                finalModelOutput = lastModelOutput,
                summary = summary,
                rolledBack = wasRolledBack
            )
        } catch (e: CancellationException) {
            workspace.rollbackToCheckpoint(project, checkpoint.id)
            throw e
        }
    }

    private suspend fun finalizeReport(
        project: CodingProjectEntity,
        prompt: String,
        checkpoint: ProjectCheckpoint,
        status: RepairOutcomeStatus,
        iterationsRun: Int,
        toolsExecuted: List<String>,
        modifiedFiles: Set<String>,
        preValidation: ValidationReport,
        preRuntimeErrors: List<DeduplicatedLogEntry>,
        postValidation: ValidationReport,
        postVerification: PreviewVerificationResult?,
        finalModelOutput: String,
        summary: String,
        rolledBack: Boolean
    ): AutonomousRepairReport {
        val preSigs = preValidation.errors.map { "STATIC|${it.fileName}:${it.line ?: -1}|${it.code}" } +
            preRuntimeErrors.filter { it.severity == ConsoleSeverity.ERROR }.map { it.signature }
        val postSigs = postValidation.errors.map { "STATIC|${it.fileName}:${it.line ?: -1}|${it.code}" } +
            (postVerification?.runtimeErrors?.filter { it.severity == ConsoleSeverity.ERROR }?.map { it.signature }.orEmpty())

        val attempt = RepairAttemptRecord(
            id = "rep_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(5)}",
            timestamp = System.currentTimeMillis(),
            prompt = prompt,
            iterationCount = iterationsRun,
            toolsExecuted = toolsExecuted.distinct().take(20),
            preErrorSignatures = preSigs,
            postErrorSignatures = postSigs,
            status = status,
            checkpointId = checkpoint.id,
            summary = summary
        )
        workspace.recordRepairAttempt(
            project = project,
            attempt = attempt,
            observedErrors = postVerification?.runtimeErrors ?: preRuntimeErrors
        )

        return AutonomousRepairReport(
            outcomeStatus = status,
            checkpointId = checkpoint.id,
            iterationsRun = iterationsRun,
            toolsExecuted = toolsExecuted,
            modifiedFiles = modifiedFiles,
            preErrorCount = preSigs.size,
            postErrorCount = postSigs.size,
            validationReport = postValidation,
            verificationResult = postVerification,
            finalModelOutput = finalModelOutput,
            summary = summary,
            rolledBack = rolledBack
        )
    }

    private fun buildToolSystemPrompt(targetPlatformLabel: String, memoryBlock: String): String = buildString {
        appendLine("You are PocketPal Coding & Debugging Agent running locally on Android.")
        appendLine("Target Platform: $targetPlatformLabel. Zero external URLs, CDNs, or missing external assets.")
        appendLine()
        appendLine("STRUCTURED TOOL CALLING PROTOCOL:")
        appendLine("Respond with a ```tool_call``` JSON block (single object or JSON array) using ONLY these tools:")
        appendLine("1. {\"tool\":\"list_files\"}")
        appendLine("2. {\"tool\":\"read_file\",\"args\":{\"name\":\"game.js\",\"startLine\":1,\"endLine\":120}}")
        appendLine("3. {\"tool\":\"search_files\",\"args\":{\"query\":\"getElementById\"}}")
        appendLine("4. {\"tool\":\"patch_file\",\"args\":{\"name\":\"game.js\",\"search\":\"exact lines\",\"replace\":\"fixed lines\"}}  <-- PREFERRED: targeted minimal patch!")
        appendLine("5. {\"tool\":\"replace_lines\",\"args\":{\"name\":\"game.js\",\"startLine\":10,\"endLine\":14,\"newContent\":\"fixed code\"}}")
        appendLine("6. {\"tool\":\"write_file\",\"args\":{\"name\":\"style.css\",\"content\":\"full css\"}}  <-- Only for new files or complete rewrites; NEVER put JS in .html or HTML in .js!")
        appendLine("7. {\"tool\":\"validate_project\"}")
        appendLine("8. {\"tool\":\"run_preview_test\"}")
        appendLine("9. {\"tool\":\"finish\",\"args\":{\"summary\":\"what changed\",\"claimedFixed\":true}}")
        appendLine()
        appendLine("STRICT RULES:")
        appendLine("- Prefer `patch_file` or `replace_lines` over rewriting entire files.")
        appendLine("- Never invent fixed status; Studio verifies static syntax + live WebView Preview + functional tests automatically.")
        if (memoryBlock.isNotBlank()) {
            appendLine()
            appendLine(memoryBlock)
        }
    }

    private fun buildInitialUserPrompt(
        projectName: String,
        activeFileName: String,
        task: String,
        allFiles: Map<String, String>,
        deduplicatedErrors: List<DeduplicatedLogEntry>,
        validationReport: ValidationReport,
        history: PersistentDebugHistory,
        maxBudgetChars: Int
    ): String {
        val context = StudioContextBuilder.buildPromptContext(
            projectName = projectName,
            activeFileName = activeFileName,
            allFiles = allFiles,
            deduplicatedErrors = deduplicatedErrors,
            validationReport = validationReport,
            history = history,
            maxBudgetChars = maxBudgetChars
        )
        return "TASK: $task\n\n$context\n\nInspect the files and errors above, then emit targeted ```tool_call``` JSON to diagnose and fix."
    }
}

/**
 * Runs genuine on-device autonomous repair verification using the actual loaded Gemma 4 E4B model
 * on temporary projects containing deliberately introduced HTML, CSS, and JavaScript bugs.
 * Never simulates AI responses; aborts cleanly if no real model is loaded.
 */
class GemmaRepairSelfTestRunner(
    private val workspace: ProjectWorkspaceManager,
    private val inferenceClient: StudioInferenceClient
) {
    suspend fun runDeliberateBugSuite(
        useCodingPreset: Boolean,
        previewVerifier: suspend (CodingProjectEntity, PreviewBundleResult) -> PreviewVerificationResult,
        onScenarioProgress: (String) -> Unit
    ): List<SelfTestScenarioResult> {
        if (!inferenceClient.isReady()) {
            return listOf(
                SelfTestScenarioResult(
                    name = "Model Prerequisite Check",
                    description = "Verify actual local Gemma 4 E4B model is loaded (no simulated AI).",
                    passed = false,
                    outcomeStatus = RepairOutcomeStatus.BLOCKED_OR_FAILED,
                    preErrorsCount = 0,
                    postErrorsCount = 0,
                    details = "Blocker: No local .litertlm model is currently loaded. Load Gemma 4 E4B in Settings -> Model Manager first."
                )
            )
        }

        val orchestrator = StudioRepairOrchestrator(workspace, inferenceClient)
        val results = mutableListOf<SelfTestScenarioResult>()

        val scenarios = listOf(
            Triple(
                "Bug 1: JS Syntax Error (Missing Brace)",
                "Fix the JavaScript syntax error in game.js so the canvas loop renders cleanly.",
                mapOf(
                    "index.html" to "<!DOCTYPE html><html><head><title>SelfTest 1</title><link rel=\"stylesheet\" href=\"style.css\"></head><body><canvas id=\"game\"></canvas><script src=\"game.js\"></script></body></html>",
                    "style.css" to "body { margin: 0; background: #0f172a; } canvas { width: 100vw; height: 100vh; display: block; }",
                    "game.js" to "const canvas = document.getElementById('game');\nconst ctx = canvas.getContext('2d');\ncanvas.width = 320; canvas.height = 240;\nfunction draw() {\n  ctx.fillStyle = '#38bdf8';\n  ctx.fillRect(20, 20, 40, 40);\n  requestAnimationFrame(draw);\n// Deliberate syntax bug: missing closing brace for draw()\ndraw();"
                )
            ),
            Triple(
                "Bug 2: DOM ID Mismatch (Runtime Null Error)",
                "Fix the runtime TypeError caused by mismatched canvas ID between index.html and game.js.",
                mapOf(
                    "index.html" to "<!DOCTYPE html><html><head><title>SelfTest 2</title><link rel=\"stylesheet\" href=\"style.css\"></head><body><canvas id=\"playfield\"></canvas><script src=\"game.js\"></script></body></html>",
                    "style.css" to "body { margin: 0; background: #111827; } canvas { width: 100vw; height: 100vh; display: block; }",
                    "game.js" to "const c = document.getElementById('wrongCanvasId');\nconst ctx = c.getContext('2d');\nc.width = 320; c.height = 240;\nctx.fillStyle = '#34d399';\nctx.fillRect(10, 10, 50, 50);"
                )
            ),
            Triple(
                "Bug 3: CSS Unclosed Brace & Collapsed Canvas",
                "Fix the CSS syntax error in style.css and ensure #game canvas has non-zero dimensions.",
                mapOf(
                    "index.html" to "<!DOCTYPE html><html><head><title>SelfTest 3</title><link rel=\"stylesheet\" href=\"style.css\"></head><body><canvas id=\"game\" width=\"300\" height=\"200\"></canvas><script src=\"game.js\"></script></body></html>",
                    "style.css" to "body { margin: 0; background: #090d1a;\n#game { display: block; width: 0px; height: 0px; }",
                    "game.js" to "const g = document.getElementById('game');\nconst ctx = g.getContext('2d');\nctx.fillStyle = '#fbbf24';\nctx.fillRect(20, 20, 60, 60);"
                )
            )
        )

        for ((title, taskPrompt, files) in scenarios) {
            onScenarioProgress("Running $title using ${inferenceClient.activeModelLabel()}...")
            val tempProject = workspace.createProjectFromFiles(
                name = "SelfTest_${System.currentTimeMillis()}",
                description = title,
                templateType = "SELF_TEST",
                files = files
            )
            try {
                val report = orchestrator.runAutonomousTask(
                    project = tempProject,
                    task = taskPrompt,
                    activeFileName = "game.js",
                    targetPlatformLabel = "HTML5 Canvas Self-Test",
                    extraMemoryBlock = "",
                    baselineRuntimeErrors = emptyList(),
                    maxContextChars = 6000,
                    useCodingPreset = useCodingPreset,
                    maxIterations = 3,
                    previewVerifier = previewVerifier,
                    onProgress = { upd -> onScenarioProgress("$title: ${upd.phaseLabel}") }
                )
                results.add(
                    SelfTestScenarioResult(
                        name = title,
                        description = taskPrompt,
                        passed = report.outcomeStatus == RepairOutcomeStatus.VERIFIED_FIXED,
                        outcomeStatus = report.outcomeStatus,
                        preErrorsCount = report.preErrorCount,
                        postErrorsCount = report.postErrorCount,
                        details = report.summary
                    )
                )
            } finally {
                workspace.deleteProject(tempProject)
            }
        }
        return results
    }
}
