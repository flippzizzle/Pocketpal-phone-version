package com.example.studio

import com.example.ai.EnginePhase
import com.example.ai.GenerationOptions
import com.example.ai.GenerationResult
import com.example.ai.LocalInferenceEngine
import com.example.data.db.CodingProjectEntity
import com.example.data.prefs.AppSettings
import com.example.data.prefs.SettingsStore
import java.security.MessageDigest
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

    suspend fun generateWithBudget(
        systemInstruction: String,
        historyTurns: List<Pair<String, String>>,
        userPrompt: String,
        useCodingPreset: Boolean,
        reservedOutputTokens: Int,
        maxOutputChars: Int,
        onChunk: suspend (String) -> Unit
    ): GenerationResult = generate(systemInstruction, historyTurns, userPrompt, useCodingPreset, onChunk)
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
    ): GenerationResult = generateWithBudget(
        systemInstruction = systemInstruction,
        historyTurns = historyTurns,
        userPrompt = userPrompt,
        useCodingPreset = useCodingPreset,
        reservedOutputTokens = com.example.ai.TokenBudget.CODING_REPAIR_OUTPUT_TOKENS,
        maxOutputChars = 20_000,
        onChunk = onChunk
    )

    override suspend fun generateWithBudget(
        systemInstruction: String,
        historyTurns: List<Pair<String, String>>,
        userPrompt: String,
        useCodingPreset: Boolean,
        reservedOutputTokens: Int,
        maxOutputChars: Int,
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
                maxOutputChars = maxOutputChars,
                reservedOutputTokens = reservedOutputTokens,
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
        val preStaticSigs = preValidation.errors
            .map { "STATIC|${it.fileName}:${it.line ?: -1}|${it.code}|${it.message}" }
            .toSet()
        val preRuntimeSigs = preRuntimeErrors
            .filter { it.severity == ConsoleSeverity.ERROR }
            .map { it.signature }
            .toSet()
        val postStaticSigs = postValidation.errors
            .map { "STATIC|${it.fileName}:${it.line ?: -1}|${it.code}|${it.message}" }
            .toSet()
        val postRuntimeSigs = postVerification?.runtimeErrors
            ?.filter { it.severity == ConsoleSeverity.ERROR }
            ?.map { it.signature }
            ?.toSet()
            .orEmpty()

        val preSigs = preStaticSigs + preRuntimeSigs
        val postSigs = postStaticSigs + postRuntimeSigs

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

        // 2. If web project & preview verification ran, check sealed bridge, functional checks, & error delta
        if (isWebProject && postVerification != null) {
            if (!postVerification.bridgeTokenValid) {
                return DeltaEvaluation(
                    preSignatures = preSigs,
                    postSignatures = postSigs,
                    isRegression = true,
                    isZeroErrorVerified = false,
                    isImproved = false,
                    reason = "Regression: preview verification bridge token invalid or mismatched."
                )
            }
            fun normalizedRuntimeKey(log: DeduplicatedLogEntry): String =
                "${log.mappedFile}|${log.message.replace(Regex("\\d+"), "#").trim().lowercase()}"

            val preNormKeys = preRuntimeErrors
                .filter { it.severity == ConsoleSeverity.ERROR }
                .map(::normalizedRuntimeKey)
                .toSet()
            val newlyIntroducedRuntime = postVerification.runtimeErrors
                .filter { it.severity == ConsoleSeverity.ERROR && normalizedRuntimeKey(it) !in preNormKeys }
                .map { it.signature }
            if (newlyIntroducedRuntime.isNotEmpty()) {
                return DeltaEvaluation(
                    preSignatures = preSigs,
                    postSignatures = postSigs,
                    isRegression = true,
                    isZeroErrorVerified = false,
                    isImproved = false,
                    reason = "Regression: introduced new runtime error (${newlyIntroducedRuntime.first()})."
                )
            }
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
            val canvasBlank = postVerification.canvasCount > 0 && !postVerification.canvasPainted
            val immediateGameOver = postVerification.instantGameOver
            val zeroErrors = postSigs.isEmpty() && postVerification.passed && !canvasBlank && !immediateGameOver
            val improved = (postSigs.size < preSigs.size && !canvasBlank && !immediateGameOver) || (preSigs.isEmpty() && zeroErrors)
            val reason = when {
                zeroErrors -> "Verified fixed: 0 static errors, 0 runtime errors, DOM & canvas functional checks passed."
                immediateGameOver -> "Game triggered 'Game Over' immediately on load before player input; wait on Title state until first tap/key and fix collision bounds."
                canvasBlank && postSigs.isEmpty() -> "Canvas element did not draw any visible pixels (blank canvas)."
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
        workspace.recoverProjectIfInterrupted(project)
        val initialFiles = workspace.readAllProjectFiles(project)
        val isWebProject = "index.html" in initialFiles
        val preValidation = WebCodeValidator.validateProjectFiles(initialFiles, targetPlatformLabel)
        val history = workspace.loadDebugHistory(project)
        val checkpoint = workspace.createCheckpoint(project, "Pre-repair: ${task.take(48)}")

        val preSigs = preValidation.errors.map { "STATIC|${it.fileName}:${it.line ?: -1}|${it.code}" } +
            baselineRuntimeErrors.filter { it.severity == ConsoleSeverity.ERROR }.map { it.signature }
        val preErrorCount = preSigs.size

        val taskId = "task_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
        val maxReadIterations = 6
        var taskState = PersistentRepairTaskState(
            taskId = taskId,
            taskPrompt = task,
            phase = RepairPipelinePhase.INSPECT,
            readIterationsUsed = 0,
            maxReadIterations = maxReadIterations,
            repairAttemptsUsed = 0,
            maxRepairAttempts = maxIterations,
            checkpointId = checkpoint.id,
            targetErrorSignatures = preSigs
        )
        suspend fun saveState(phase: RepairPipelinePhase, resolved: List<String> = taskState.resolvedSignatures, hashes: List<String> = taskState.attemptedPatchHashes) {
            taskState = taskState.copy(
                phase = phase,
                resolvedSignatures = resolved,
                attemptedPatchHashes = hashes,
                updatedAt = System.currentTimeMillis()
            )
            workspace.saveRepairTaskState(project, taskState)
        }
        saveState(RepairPipelinePhase.INSPECT)

        val systemPrompt = buildToolSystemPrompt(targetPlatformLabel, extraMemoryBlock)
        var executor = StudioToolExecutor(initialFiles, defaultTargetFile = activeFileName)
        val allToolsExecuted = mutableListOf<String>()
        val failedPatchHashes = linkedSetOf<String>()
        var lastModelOutput = ""
        var lastRoundFeedback = ""
        var lastVerification: PreviewVerificationResult? = null
        var bestFiles = initialFiles
        var bestValidation = preValidation
        var bestRuntimeErrors = baselineRuntimeErrors
        var bestDelta: RepairDeltaComparator.DeltaEvaluation? = null
        var repairAttemptsUsed = 0
        var readIterationsUsed = 0
        val maxTotalSteps = maxIterations + maxReadIterations

        try {
            var totalSteps = 0
            while (repairAttemptsUsed < maxIterations && totalSteps < maxTotalSteps) {
                currentCoroutineContext().ensureActive()
                totalSteps++

                saveState(RepairPipelinePhase.PLAN)
                val currentFiles = executor.snapshotWorkingFiles()
                val currentValidation = WebCodeValidator.validateProjectFiles(currentFiles, targetPlatformLabel)
                val currentRuntimeErrors = lastVerification?.runtimeErrors ?: baselineRuntimeErrors
                val attemptDisplayIdx = (repairAttemptsUsed + 1).coerceAtMost(maxIterations)

                val stepPrompt = if (totalSteps == 1) {
                    buildInitialUserPrompt(
                        projectName = project.name,
                        activeFileName = activeFileName,
                        task = task,
                        allFiles = currentFiles,
                        deduplicatedErrors = currentRuntimeErrors,
                        validationReport = currentValidation,
                        history = history,
                        maxBudgetChars = maxContextChars
                    )
                } else {
                    buildIterationPrompt(
                        projectName = project.name,
                        activeFileName = activeFileName,
                        task = task,
                        iteration = attemptDisplayIdx,
                        previousFeedback = lastRoundFeedback,
                        allFiles = currentFiles,
                        deduplicatedErrors = currentRuntimeErrors,
                        validationReport = currentValidation,
                        maxBudgetChars = maxContextChars
                    )
                }

                onProgress(
                    RepairProgressUpdate(
                        iteration = attemptDisplayIdx,
                        maxIterations = maxIterations,
                        phaseLabel = "Diagnosing & generating targeted patch ($attemptDisplayIdx/$maxIterations)...",
                        toolsExecuted = allToolsExecuted.toList()
                    )
                )

                // Always keep historyTurns empty so each self-contained iteration fits safely under the context cap
                val genResult = inferenceClient.generate(
                    systemInstruction = systemPrompt,
                    historyTurns = emptyList(),
                    userPrompt = stepPrompt,
                    useCodingPreset = useCodingPreset,
                    onChunk = { partial ->
                        onProgress(
                            RepairProgressUpdate(
                                iteration = attemptDisplayIdx,
                                maxIterations = maxIterations,
                                phaseLabel = "Streaming AI response ($attemptDisplayIdx/$maxIterations)...",
                                streamingText = partial,
                                toolsExecuted = allToolsExecuted.toList()
                            )
                        )
                    }
                )

                if (genResult.cancelled) {
                    saveState(RepairPipelinePhase.RECOVER)
                    workspace.rollbackToCheckpoint(project, checkpoint.id)
                    throw CancellationException("Cancelled by user")
                }
                if (genResult.error != null && genResult.text.isBlank()) {
                    saveState(RepairPipelinePhase.FAILED)
                    workspace.rollbackToCheckpoint(project, checkpoint.id)
                    return finalizeReport(
                        project = project,
                        prompt = task,
                        checkpoint = checkpoint,
                        status = RepairOutcomeStatus.BLOCKED_OR_FAILED,
                        iterationsRun = repairAttemptsUsed.coerceAtLeast(1),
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
                val attemptHashesThisRound = mutableListOf<String>()
                var requestedFinish = false
                var editAppliedThisRound = false
                var mutatingOrFinishSeen = false

                saveState(RepairPipelinePhase.PATCH)
                if (parsedCalls.isNotEmpty()) {
                    for (call in parsedCalls.take(6)) {
                        currentCoroutineContext().ensureActive()
                        val isMutating = call.tool in setOf("patch_file", "replace_lines", "write_file", "create_file")
                        if (isMutating || call.tool == "finish") {
                            mutatingOrFinishSeen = true
                        }
                        if (isMutating) {
                            val patchHash = hashToolCall(call)
                            if (patchHash in failedPatchHashes) {
                                allToolsExecuted.add("${call.tool}(dup_skipped)")
                                roundFeedback.appendLine("DUPLICATE SKIPPED: Identical patch for '${call.args.optString("name", call.args.optString("file", ""))}' already failed previously. Try a different fix.")
                                continue
                            }
                            attemptHashesThisRound.add(patchHash)
                        }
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
                    mutatingOrFinishSeen = true
                    val bundle = CodeBundleExtractor.extract(lastModelOutput, preferredExistingFiles = currentFiles)
                    val bundleCompleteAndValid = bundle != null &&
                        bundle.files.isNotEmpty() &&
                        !bundle.recoveredFromUnclosedFence &&
                        WebCodeValidator.isCompleteAndValid(bundle.files)
                    val abortedReject = genResult.abortedReason != null && !bundleCompleteAndValid
                    val truncatedReject = bundle != null && bundle.recoveredFromUnclosedFence && !WebCodeValidator.isCompleteAndValid(bundle.files)

                    if (abortedReject || truncatedReject) {
                        allToolsExecuted.add("reject_incomplete_output")
                        roundFeedback.appendLine("REJECTED INCOMPLETE/ABORTED OUTPUT: Model stream was truncated/aborted and did not pass independent completeness validation.")
                    } else if (bundle != null && bundle.files.isNotEmpty()) {
                        for ((fName, fContent) in bundle.files) {
                            val existingOriginal = currentFiles[fName]
                            val existingIsTailTruncated = existingOriginal != null &&
                                currentValidation.errors.any {
                                    it.fileName == fName && (
                                        it.code == "UNCLOSED_SCRIPT_TAG" ||
                                            it.code == "UNCLOSED_STYLE_TAG" ||
                                            it.code == "INCOMPLETE_HTML_EOF" ||
                                            it.message.contains("EOF", ignoreCase = true)
                                        )
                                }
                            val looksLikeClosingTail = existingIsTailTruncated &&
                                fContent.length < existingOriginal.length &&
                                !fContent.contains("<html", ignoreCase = true) &&
                                !fContent.contains("<!DOCTYPE", ignoreCase = true) &&
                                (fContent.contains("</script>", ignoreCase = true) ||
                                    fContent.contains("</html>", ignoreCase = true) ||
                                    fContent.trimEnd().endsWith("}"))
                            val candidateContent = if (looksLikeClosingTail) {
                                CodeBundleExtractor.stitchContinuation(existingOriginal, fContent)
                            } else {
                                fContent
                            }
                            val looksLikeShortPartialOverwritingLargeFile = !looksLikeClosingTail &&
                                existingOriginal != null &&
                                existingOriginal.length > 350 &&
                                fContent.length < (existingOriginal.length * 40) / 100 &&
                                (fName.endsWith(".html", ignoreCase = true) && !fContent.contains("<html", ignoreCase = true))
                            if (looksLikeShortPartialOverwritingLargeFile) {
                                allToolsExecuted.add("skip_partial($fName)")
                                roundFeedback.appendLine("SKIPPED PARTIAL SNIPPET for '$fName': use FILE: $fName + <<<<<<< SEARCH / ======= / >>>>>>> REPLACE instead of partial fenced snippet.")
                                continue
                            }
                            val synthCall = ToolCallRequest(
                                tool = "write_file",
                                args = org.json.JSONObject().apply {
                                    put("name", fName)
                                    put("content", candidateContent)
                                }
                            )
                            val pHash = hashToolCall(synthCall)
                            if (pHash in failedPatchHashes) {
                                allToolsExecuted.add("fallback_write($fName:dup_skipped)")
                                roundFeedback.appendLine("DUPLICATE SKIPPED: Same content for '$fName' already failed.")
                                continue
                            }
                            attemptHashesThisRound.add(pHash)
                            val stageOutcome = executor.execute(synthCall)
                            allToolsExecuted.add("fallback_write($fName:${if (stageOutcome.success) "ok" else "err"})")
                            roundFeedback.appendLine("[EXTRACT $fName] -> ${stageOutcome.output}")
                            if (stageOutcome.success) editAppliedThisRound = true
                        }
                    } else {
                        allToolsExecuted.add("no_tool_parsed")
                        roundFeedback.appendLine("No valid patch or code block parsed from reply. Emit FILE: <filename> followed by <<<<<<< SEARCH / ======= / >>>>>>> REPLACE.")
                    }
                }

                // Separate pure read-only tool turns from actual repair attempts (bounded by maxReadIterations)
                val isPureReadTurn = parsedCalls.isNotEmpty() &&
                    !mutatingOrFinishSeen &&
                    !editAppliedThisRound &&
                    !requestedFinish &&
                    readIterationsUsed < maxReadIterations

                if (isPureReadTurn) {
                    readIterationsUsed++
                    taskState = taskState.copy(readIterationsUsed = readIterationsUsed)
                    saveState(RepairPipelinePhase.INSPECT)
                    lastRoundFeedback = roundFeedback.toString().trim().take(1_800)
                    continue
                }

                repairAttemptsUsed++
                taskState = taskState.copy(repairAttemptsUsed = repairAttemptsUsed)

                // If model output was aborted without an independently validated patch, reject this round cleanly
                if (genResult.abortedReason != null && parsedCalls.none { it.tool in setOf("patch_file", "replace_lines") && !editAppliedThisRound }) {
                    val candidateCheck = executor.snapshotWorkingFiles()
                    if (editAppliedThisRound && !WebCodeValidator.isCompleteAndValid(candidateCheck)) {
                        executor = StudioToolExecutor(bestFiles, defaultTargetFile = activeFileName)
                        editAppliedThisRound = false
                        failedPatchHashes.addAll(attemptHashesThisRound)
                        saveState(RepairPipelinePhase.RETRY, hashes = failedPatchHashes.toList())
                        roundFeedback.appendLine("REJECTED ABORTED OUTPUT: Stream hit '${genResult.abortedReason}' and candidate files failed completeness check.")
                    }
                }

                saveState(RepairPipelinePhase.VALIDATE)
                val candidateFiles = executor.snapshotWorkingFiles()
                val postValidation = WebCodeValidator.validateProjectFiles(candidateFiles, targetPlatformLabel)
                val completenessOk = WebCodeValidator.validateCompleteness(candidateFiles).isEmpty()

                if (editAppliedThisRound && postValidation.isValid && completenessOk) {
                    saveState(RepairPipelinePhase.EXECUTE)
                    onProgress(
                        RepairProgressUpdate(
                            iteration = repairAttemptsUsed,
                            maxIterations = maxIterations,
                            phaseLabel = "Applying patch & running live Preview smoke tests...",
                            streamingText = lastModelOutput,
                            toolsExecuted = allToolsExecuted.toList()
                        )
                    )
                    workspace.writeMultipleFiles(project, candidateFiles)
                    saveState(RepairPipelinePhase.TEST)
                    val verification = if (isWebProject) {
                        val previewBundle = workspace.buildPreviewHtmlWithSourceMap(project, injectDebugBridge = true)
                        previewVerifier(project, previewBundle)
                    } else null

                    saveState(RepairPipelinePhase.COMPARE)
                    lastVerification = verification
                    val delta = RepairDeltaComparator.evaluate(
                        preValidation = bestValidation,
                        preRuntimeErrors = bestRuntimeErrors,
                        postValidation = postValidation,
                        postVerification = verification,
                        isWebProject = isWebProject
                    )

                    if (delta.isRegression) {
                        saveState(RepairPipelinePhase.RECOVER)
                        failedPatchHashes.addAll(attemptHashesThisRound)
                        workspace.rollbackToCheckpoint(project, checkpoint.id)
                        workspace.writeMultipleFiles(project, bestFiles)
                        executor = StudioToolExecutor(bestFiles, defaultTargetFile = activeFileName)
                        allToolsExecuted.add("rollback_regression")
                        saveState(RepairPipelinePhase.RETRY, hashes = failedPatchHashes.toList())
                        roundFeedback.appendLine("REGRESSION REJECTED & ROLLED BACK: ${delta.reason}")
                        verification?.runtimeErrors?.take(5)?.forEach { err ->
                            roundFeedback.appendLine("  - (${err.displayLocation}): ${err.message}")
                        }
                    } else {
                        bestFiles = candidateFiles
                        bestValidation = postValidation
                        bestRuntimeErrors = verification?.runtimeErrors?.filter { it.severity == ConsoleSeverity.ERROR } ?: emptyList()
                        bestDelta = delta

                        val resolvedNow = (preSigs - delta.postSignatures).toList()
                        if (!isWebProject) {
                            saveState(RepairPipelinePhase.COMPLETED, resolved = resolvedNow)
                            return finalizeReport(
                                project = project,
                                prompt = task,
                                checkpoint = checkpoint,
                                status = RepairOutcomeStatus.APPLIED_UNVERIFIED,
                                iterationsRun = repairAttemptsUsed,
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
                            saveState(RepairPipelinePhase.COMPLETED, resolved = resolvedNow)
                            return finalizeReport(
                                project = project,
                                prompt = task,
                                checkpoint = checkpoint,
                                status = RepairOutcomeStatus.VERIFIED_FIXED,
                                iterationsRun = repairAttemptsUsed,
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

                        saveState(RepairPipelinePhase.RETRY, resolved = resolvedNow)
                        roundFeedback.appendLine("Preview Verification Result: ${delta.reason}")
                        verification?.runtimeErrors?.take(6)?.forEach { err ->
                            roundFeedback.appendLine("  - Remaining error (${err.displayLocation}): ${err.message}")
                        }
                    }
                } else if (editAppliedThisRound && !postValidation.isValid && completenessOk &&
                    !bestValidation.isValid && postValidation.errors.size < bestValidation.errors.size
                ) {
                    // Incremental progress: file still has remaining errors, but count strictly dropped without new error kinds!
                    fun errKey(err: ValidationIssue) = "${err.code}|${err.message.replace(Regex("\\d+"), "#")}"
                    val bestKeys = bestValidation.errors.map(::errKey).toSet()
                    val introducedNewStatic = postValidation.errors.any { errKey(it) !in bestKeys }
                    if (!introducedNewStatic) {
                        workspace.writeMultipleFiles(project, candidateFiles)
                        bestFiles = candidateFiles
                        val prevCount = bestValidation.errors.size
                        bestValidation = postValidation
                        bestDelta = RepairDeltaComparator.DeltaEvaluation(
                            preSignatures = preSigs.toSet(),
                            postSignatures = postValidation.errors.map { "STATIC|${it.fileName}:${it.line ?: -1}|${it.code}|${it.message}" }.toSet(),
                            isRegression = false,
                            isZeroErrorVerified = false,
                            isImproved = true,
                            reason = "Incremental static fix: errors reduced from $prevCount to ${postValidation.errors.size}."
                        )
                        allToolsExecuted.add("incremental_static_saved($prevCount->${postValidation.errors.size})")
                        saveState(RepairPipelinePhase.RETRY)
                        roundFeedback.appendLine("Incremental patch saved: static errors reduced from $prevCount to ${postValidation.errors.size}. Fix the remaining errors next.")
                    } else {
                        failedPatchHashes.addAll(attemptHashesThisRound)
                        workspace.writeMultipleFiles(project, bestFiles)
                        executor = StudioToolExecutor(bestFiles, defaultTargetFile = activeFileName)
                        saveState(RepairPipelinePhase.RETRY, hashes = failedPatchHashes.toList())
                        roundFeedback.appendLine("Static validation blocked apply (introduced new error):\n${postValidation.summaryText()}")
                    }
                } else if (!postValidation.isValid || !completenessOk) {
                    failedPatchHashes.addAll(attemptHashesThisRound)
                    workspace.writeMultipleFiles(project, bestFiles)
                    executor = StudioToolExecutor(bestFiles, defaultTargetFile = activeFileName)
                    saveState(RepairPipelinePhase.RETRY, hashes = failedPatchHashes.toList())
                    val reasonText = if (!completenessOk) {
                        WebCodeValidator.validateCompleteness(candidateFiles).joinToString("\n") { "- ${it.fileName}:${it.line ?: 1}: ${it.message}" }
                    } else {
                        postValidation.summaryText()
                    }
                    roundFeedback.appendLine("Static validation/completeness blocked apply:\n$reasonText")
                } else if (requestedFinish) {
                    // Model claimed finished without making any edits — run verification to check truth!
                    if (isWebProject && bestValidation.isValid && bestRuntimeErrors.none { it.severity == ConsoleSeverity.ERROR }) {
                        val previewBundle = workspace.buildPreviewHtmlWithSourceMap(project, injectDebugBridge = true)
                        val v = previewVerifier(project, previewBundle)
                        lastVerification = v
                        if (v.passed && v.bridgeTokenValid && v.runtimeErrors.none { it.severity == ConsoleSeverity.ERROR }) {
                            saveState(RepairPipelinePhase.COMPLETED, resolved = preSigs)
                            return finalizeReport(
                                project = project,
                                prompt = task,
                                checkpoint = checkpoint,
                                status = RepairOutcomeStatus.VERIFIED_FIXED,
                                iterationsRun = repairAttemptsUsed,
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

                lastRoundFeedback = buildString {
                    appendLine(roundFeedback.toString().trim().take(1_600))
                    if (genResult.abortedReason != null) {
                        appendLine("NOTE: Previous stream hit guard (${genResult.abortedReason}). Keep patch concise using SEARCH/REPLACE or `patch_file`.")
                    }
                }.trim()
            }

            // Bounded retries exhausted -> determine honest final status
            val finalFiles = workspace.readAllProjectFiles(project)
            val finalValidation = WebCodeValidator.validateProjectFiles(finalFiles, targetPlatformLabel)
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

            saveState(
                if (finalStatus == RepairOutcomeStatus.IMPROVED_PARTIAL) RepairPipelinePhase.COMPLETED else RepairPipelinePhase.FAILED
            )

            val diagReason = lastRoundFeedback
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .take(2)
                .joinToString(" | ")
                .take(180)
            val diagSuffix = if (diagReason.isNotBlank()) " Last reason: $diagReason" else ""
            val summary = when (finalStatus) {
                RepairOutcomeStatus.IMPROVED_PARTIAL ->
                    "Partially improved after $repairAttemptsUsed attempt(s): ${finalDelta?.reason}"
                RepairOutcomeStatus.ROLLED_BACK_REGRESSION ->
                    "Rolled back to checkpoint ${checkpoint.id}: all attempted patches caused regressions or failed checks.$diagSuffix"
                RepairOutcomeStatus.ROLLED_BACK_VALIDATION ->
                    "Rolled back to checkpoint ${checkpoint.id}: validation errors remained unresolved.$diagSuffix"
                else ->
                    "Unable to verify a fix within $repairAttemptsUsed attempt(s); checkpoint ${checkpoint.id} preserved. Before: $preErrorCount error(s).$diagSuffix"
            }

            return finalizeReport(
                project = project,
                prompt = task,
                checkpoint = checkpoint,
                status = finalStatus,
                iterationsRun = repairAttemptsUsed,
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

    private fun hashToolCall(call: ToolCallRequest): String {
        val raw = "${call.tool}|${call.args}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(16)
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
        appendLine("OUTPUT FORMAT — respond directly with ONE or more exact SEARCH/REPLACE blocks (copy lines WITHOUT line-number prefixes):")
        appendLine("FILE: <exact filename>")
        appendLine("<<<<<<< SEARCH")
        appendLine("exact existing line(s) from the file")
        appendLine("=======")
        appendLine("fixed replacement line(s)")
        appendLine(">>>>>>> REPLACE")
        appendLine()
        appendLine("Alternatively, for small files or JSON callers, you may emit ```tool_call``` JSON (`patch_file`, `replace_lines`, `write_file`, `read_file`, `search_files`) or a complete labeled markdown code block.")
        appendLine("RULES:")
        appendLine("- Copy SEARCH lines verbatim WITHOUT `12: ` line-number prefixes (use the EXACT LINES NEAR ERROR snippet when shown).")
        appendLine("- Fix only the buggy code cleanly; verify every brace, paren, quote, CSS rule, and DOM element ID matches `index.html`.")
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
        return "TASK: $task\n\n$context\n\nInspect the lines and errors above, then emit a targeted FILE: + <<<<<<< SEARCH / ======= / >>>>>>> REPLACE patch (or ```tool_call``` JSON) to fix cleanly."
    }

    private fun buildIterationPrompt(
        projectName: String,
        activeFileName: String,
        task: String,
        iteration: Int,
        previousFeedback: String,
        allFiles: Map<String, String>,
        deduplicatedErrors: List<DeduplicatedLogEntry>,
        validationReport: ValidationReport,
        maxBudgetChars: Int
    ): String {
        val context = StudioContextBuilder.buildPromptContext(
            projectName = projectName,
            activeFileName = activeFileName,
            allFiles = allFiles,
            deduplicatedErrors = deduplicatedErrors,
            validationReport = validationReport,
            history = null,
            maxBudgetChars = maxBudgetChars,
            maxTokenBudget = 1_250
        )
        return buildString {
            appendLine("TASK (Retry $iteration): $task")
            if (previousFeedback.isNotBlank()) {
                appendLine()
                appendLine("=== FEEDBACK FROM PREVIOUS ATTEMPT ===")
                appendLine(previousFeedback)
            }
            appendLine()
            appendLine(context)
            appendLine()
            appendLine("Emit a targeted FILE: + <<<<<<< SEARCH / ======= / >>>>>>> REPLACE patch (or ```tool_call``` JSON) to resolve any remaining errors.")
        }.trim()
    }

    /**
     * Generates a complete, high-craft HTML5 web page/app, playable HTML5 game, or Anbernic RG35XXSP
     * application in cleanly separated files, replaces starter files atomically, validates static syntax,
     * and auto-repairs any runtime or rendering issues via live Preview verification.
     */
    suspend fun runCreateAndVerifyGame(
        project: CodingProjectEntity,
        gameIdeaPrompt: String,
        targetPlatformLabel: String,
        extraMemoryBlock: String,
        maxContextChars: Int,
        useCodingPreset: Boolean,
        previewVerifier: suspend (CodingProjectEntity, PreviewBundleResult) -> PreviewVerificationResult,
        onProgress: (RepairProgressUpdate) -> Unit
    ): AutonomousRepairReport {
        val isNativeAnbernic = targetPlatformLabel.contains("Native", ignoreCase = true)
        val isRg35xxspHtml = !isNativeAnbernic && targetPlatformLabel.contains("RG35XXSP", ignoreCase = true)
        val isWebPage = !isNativeAnbernic && !isRg35xxspHtml && (
            targetPlatformLabel.contains("Web Page", ignoreCase = true) ||
                targetPlatformLabel.contains("Web App", ignoreCase = true)
            )

        val systemPrompt = buildString {
            when {
                isNativeAnbernic -> {
                    appendLine("You are PocketPal Senior Anbernic RG35XXSP Linux/Pygame Developer.")
                    appendLine("Target Hardware: Anbernic RG35XXSP (Allwinner H700 ARM64, 1GB RAM, 640x480 4:3 IPS, D-Pad + ABXY + L/R + Start/Select, muOS/Knulli/Stock OS).")
                    appendLine("Deliver a COMPLETE, standalone native app using two cleanly fenced files (`launch.sh` and `main.py`):")
                    appendLine("- `launch.sh` (```sh): `#!/bin/sh` Unix LF script changing into app dir, launching `python3 main.py`, and writing errors to `log.txt`.")
                    appendLine("- `main.py` (```python): Complete Pygame 640x480 app with procedural graphics/fonts (zero external images/audio files), 60fps clock, `pygame.joystick` D-pad/ABXY + keyboard bindings, clear title/active/reset states, and Start+Select or Escape clean exit.")
                }
                isRg35xxspHtml -> {
                    appendLine("You are PocketPal Senior Anbernic RG35XXSP HTML5 Developer.")
                    appendLine("Target: Self-contained 640x480 (4:3) procedural HTML5 game/app running 100% offline with zero external URLs or images.")
                    appendLine("Output 3 complete files labeled clearly before their code fences: `index.html`, `style.css`, and `game.js`.")
                    appendLine("- `index.html`: links `style.css`, renders crisp `<canvas id=\"game\" width=\"640\" height=\"480\">` + compact HUD + clickable on-screen D-pad/ABXY controls (`data-key=\"ArrowUp|ArrowDown|ArrowLeft|ArrowRight|KeyZ|KeyX|KeyA|KeyS|Enter|Shift\"`), and loads `<script src=\"game.js\"></script>` at bottom of `<body>`.")
                    appendLine("- `style.css`: clean dark handheld bezel, `image-rendering: pixelated`, `aspect-ratio: 4/3`, responsive viewport fit, `touch-action: none`.")
                    appendLine("- `game.js`: complete gameplay with delta-time `dt` (`Math.min(0.05, ...)`), procedural pixel-art sprites/tiles, WebAudio synthesized SFX, `ArrowKeys` + `Z/X/A/S` + `Enter/Shift` + `navigator.getGamepads()` polling + touch buttons, title/play/game-over states, and instant restart.")
                }
                isWebPage -> {
                    appendLine("You are PocketPal Senior Frontend Web Engineer running locally on Android.")
                    appendLine("Target: Responsive, polished, self-contained HTML5 + CSS3 + Vanilla JS Web Page or App working 100% offline (ZERO external URLs, Google Fonts, CDNs, or remote images).")
                    appendLine("Output 3 cleanly separated files labeled before their fenced code blocks: `index.html`, `style.css`, and `app.js`.")
                    appendLine("- `index.html`: semantic HTML5 (`<header>`, `<main>`, `<section>`, `<button>`), proper `<meta name=\"viewport\">`, links `style.css`, crisp inline `<svg>` visuals/icons where helpful, and `<script src=\"app.js\"></script>` before `</body>`.")
                    appendLine("- `style.css`: cohesive modern design system with `:root` CSS variables, CSS Grid/Flexbox responsive layout (works cleanly on portrait phone & wide tablet), accessible >=44px tap targets, smooth transitions, clear visual hierarchy.")
                    appendLine("- `app.js`: clean event-driven Vanilla JS with null-checked DOM selectors matching `index.html`, rich interactive functionality (no `// TODO` stubs or placeholder alert buttons), and `localStorage` persistence where appropriate.")
                }
                else -> {
                    appendLine("You are PocketPal Senior HTML5 Canvas Game Engineer running locally on Android.")
                    appendLine("Target: Self-contained, genuinely fun, playable mobile+desktop HTML5 game running 100% offline (ZERO external URLs, CDNs, or external images/audio).")
                    appendLine("Output 3 cleanly separated files labeled before their fenced code blocks: `index.html`, `style.css`, and `game.js`.")
                    appendLine("- `index.html`: `<meta name=\"viewport\" content=\"width=device-width,initial-scale=1.0,maximum-scale=1.0,user-scalable=no\">`, links `style.css`, `<canvas id=\"game\">`, crisp HUD overlay (`#score`, `#status`), accessible Start/Restart button, and `<script src=\"game.js\"></script>`.")
                    appendLine("- `style.css`: full-viewport responsive layout (`margin:0; overflow:hidden; touch-action:none`), non-zero styled `#game` canvas, modern HUD badges & touch controls.")
                    appendLine("- `game.js`: ALWAYS draw game entities and collisions on `<canvas id=\"game\">` with Canvas 2D (`ctx`), NEVER fragile CSS `div` positions. Use clamped delta-time `requestAnimationFrame` (`dt = Math.min(0.05, ...)`), `TITLE` (waiting for first tap/key) -> `PLAYING` -> `GAME_OVER` state machine (never instant Game Over on load!), WebAudio SFX, BOTH touch/pointer (`pointerdown` on canvas/screen + on-screen buttons) AND keyboard controls, and `let` (never `const`) for any reassigned variables.")
                }
            }
            appendLine("CRITICAL QUALITY RULES: Complete every function (no `// TODO`, `...`, or ellipsis truncation), balance every brace/paren/quote, double-check variable names, never reassign `const`, and NEVER mix HTML, CSS, and JS in the wrong file.")
            appendLine("COMPACTNESS FOR COMPLEX APPS: Keep code clean, concise, and modular (~120-240 lines per file, data-driven arrays/loops instead of verbose boilerplate) so the full project finishes cleanly without cutoffs.")
            if (extraMemoryBlock.isNotBlank()) {
                appendLine()
                appendLine(extraMemoryBlock.take(500))
            }
        }

        val kindLabel = when {
            isNativeAnbernic -> "native RG35XXSP app"
            isWebPage -> "responsive HTML web page / app"
            else -> "playable HTML5 game"
        }
        val initialGenPrompt = "Build this complete $kindLabel now: $gameIdeaPrompt\n" +
            "Label each file header (`index.html:`, `style.css:`, `${if (isWebPage) "app.js" else if (isNativeAnbernic) "main.py" else "game.js"}:`) directly above its fenced code block. Verify all DOM IDs, brackets, parentheses, and quotes match."

        workspace.recoverProjectIfInterrupted(project)
        workspace.saveRepairTaskState(
            project,
            PersistentRepairTaskState(
                taskId = "build_${System.currentTimeMillis()}",
                taskPrompt = gameIdeaPrompt,
                phase = RepairPipelinePhase.PLAN
            )
        )

        var rawText = ""
        val generatedFiles = linkedMapOf<String, String>()

        for (genAttempt in 1..2) {
            val promptForAttempt = if (genAttempt == 1) {
                initialGenPrompt
            } else {
                "$initialGenPrompt\n\nIMPORTANT: Your previous reply was incomplete or had no valid code blocks. Emit ONLY the complete fenced files now (each labeled with its filename right above ```, no ellipses or stubs)."
            }
            onProgress(
                RepairProgressUpdate(
                    iteration = 1,
                    maxIterations = 3,
                    phaseLabel = if (genAttempt == 1) "Generating $kindLabel with Coding Preset..." else "Retrying complete code bundle extraction..."
                )
            )

            val genResult = inferenceClient.generateWithBudget(
                systemInstruction = systemPrompt,
                historyTurns = emptyList(),
                userPrompt = promptForAttempt,
                useCodingPreset = useCodingPreset,
                reservedOutputTokens = com.example.ai.TokenBudget.CODING_GENERATION_OUTPUT_TOKENS,
                maxOutputChars = 24_000,
                onChunk = { partial ->
                    onProgress(
                        RepairProgressUpdate(
                            iteration = 1,
                            maxIterations = 3,
                            phaseLabel = "Writing project files...",
                            streamingText = partial
                        )
                    )
                }
            )

            if (genResult.cancelled) {
                throw CancellationException("Cancelled by user")
            }
            if (genResult.error != null && genResult.text.isBlank()) {
                val emptyVal = ValidationReport(emptyList())
                workspace.saveRepairTaskState(
                    project,
                    PersistentRepairTaskState(
                        taskId = "build_${System.currentTimeMillis()}",
                        taskPrompt = gameIdeaPrompt,
                        phase = RepairPipelinePhase.FAILED
                    )
                )
                return AutonomousRepairReport(
                    outcomeStatus = RepairOutcomeStatus.BLOCKED_OR_FAILED,
                    checkpointId = "",
                    iterationsRun = 1,
                    toolsExecuted = listOf("generate(err)"),
                    modifiedFiles = emptySet(),
                    preErrorCount = 0,
                    postErrorCount = 0,
                    validationReport = emptyVal,
                    verificationResult = null,
                    finalModelOutput = genResult.error,
                    summary = "Generation failed: ${genResult.error}",
                    rolledBack = false
                )
            }

            rawText = genResult.text

            fun extractCandidateFiles(markdown: String): Pair<Map<String, String>, Boolean> {
                val map = linkedMapOf<String, String>()
                var recoveredUnclosed = false
                val parsedTools = StudioToolParser.parseToolCalls(markdown)
                if (parsedTools.isNotEmpty()) {
                    parsedTools.forEach { call ->
                        if (call.tool == "write_file" || call.tool == "create_file") {
                            val fName = call.args.optString("name", call.args.optString("file", "")).trim()
                            val content = call.args.optString("content", "")
                            if (WebCodeValidator.isValidSafeFileName(fName) && content.isNotBlank() &&
                                WebCodeValidator.validateContentMatchesFilename(fName, content) == null
                            ) {
                                map[fName] = content
                            }
                        }
                    }
                }
                if (map.isEmpty()) {
                    val extracted = CodeBundleExtractor.extract(markdown)
                    if (extracted != null) {
                        recoveredUnclosed = extracted.recoveredFromUnclosedFence
                        extracted.files.forEach { (k, v) ->
                            if (WebCodeValidator.isValidSafeFileName(k) &&
                                WebCodeValidator.validateContentMatchesFilename(k, v) == null
                            ) {
                                map[k] = v
                            }
                        }
                    }
                }
                return map to recoveredUnclosed
            }

            generatedFiles.clear()
            var (extractedMap, unclosedRecoveryUsed) = extractCandidateFiles(rawText)
            generatedFiles.putAll(extractedMap)

            // Seamless auto-continuation when complex multi-file or long single-file apps hit output token limit
            var continuationRound = 0
            while (continuationRound < 2 &&
                genResult.abortedReason == null &&
                CodeBundleExtractor.needsContinuation(rawText)
            ) {
                continuationRound++
                val tailAnchor = CodeBundleExtractor.tailAnchorForContinuation(rawText, maxLines = 30)
                val valErrs = if (generatedFiles.isNotEmpty()) {
                    WebCodeValidator.validateProjectFiles(generatedFiles).errors
                } else emptyList()
                val missingRefs = valErrs
                    .filter { it.code == "MISSING_JS_REF" || it.code == "MISSING_CSS_REF" }
                    .map { it.message }
                val contPrompt = buildString {
                    appendLine("Goal: $kindLabel — ${gameIdeaPrompt.take(200)}")
                    if (missingRefs.isNotEmpty()) {
                        appendLine("Missing linked file(s) still needed: ${missingRefs.joinToString("; ")}")
                    }
                    appendLine("Your previous output was cut off before finishing. Continue EXACTLY from where it ended (do NOT repeat earlier lines or files; emit ONLY the remaining code and closing tags/fences):")
                    appendLine(tailAnchor)
                }
                onProgress(
                    RepairProgressUpdate(
                        iteration = 1,
                        maxIterations = 3,
                        phaseLabel = "Continuing & completing code ($continuationRound/2)...",
                        streamingText = rawText
                    )
                )
                val baseBeforeCont = rawText
                val contResult = inferenceClient.generateWithBudget(
                    systemInstruction = "Continue the unfinished code output seamlessly from where it stopped. Output ONLY the remaining code, missing files, and closing tags/fences with zero ellipses or stubs.",
                    historyTurns = emptyList(),
                    userPrompt = contPrompt,
                    useCodingPreset = useCodingPreset,
                    reservedOutputTokens = com.example.ai.TokenBudget.CODING_GENERATION_OUTPUT_TOKENS,
                    maxOutputChars = 24_000,
                    onChunk = { partial ->
                        onProgress(
                            RepairProgressUpdate(
                                iteration = 1,
                                maxIterations = 3,
                                phaseLabel = "Completing remaining code ($continuationRound/2)...",
                                streamingText = CodeBundleExtractor.stitchContinuation(baseBeforeCont, partial)
                            )
                        )
                    }
                )
                if (contResult.cancelled) {
                    throw CancellationException("Cancelled by user")
                }
                if (contResult.error != null || contResult.text.isBlank()) {
                    break
                }
                rawText = CodeBundleExtractor.stitchContinuation(baseBeforeCont, contResult.text)
                val (stitchedMap, stitchedUnclosed) = extractCandidateFiles(rawText)
                generatedFiles.clear()
                generatedFiles.putAll(stitchedMap)
                unclosedRecoveryUsed = stitchedUnclosed
                if (generatedFiles.isNotEmpty() && WebCodeValidator.isCompleteAndValid(generatedFiles) && !unclosedRecoveryUsed) {
                    break
                }
            }

            val completenessErrors = if (generatedFiles.isNotEmpty()) {
                WebCodeValidator.validateCompleteness(generatedFiles)
            } else emptyList()
            val blockedBecauseIncomplete = (genResult.abortedReason != null || unclosedRecoveryUsed) &&
                !WebCodeValidator.isCompleteAndValid(generatedFiles)
            if (generatedFiles.isNotEmpty() && completenessErrors.isEmpty() && !blockedBecauseIncomplete) {
                break
            } else {
                generatedFiles.clear()
            }
        }

        if (generatedFiles.isEmpty()) {
            val emptyVal = ValidationReport(emptyList())
            workspace.saveRepairTaskState(
                project,
                PersistentRepairTaskState(
                    taskId = "build_${System.currentTimeMillis()}",
                    taskPrompt = gameIdeaPrompt,
                    phase = RepairPipelinePhase.FAILED
                )
            )
            return AutonomousRepairReport(
                outcomeStatus = RepairOutcomeStatus.BLOCKED_OR_FAILED,
                checkpointId = "",
                iterationsRun = 1,
                toolsExecuted = listOf("extract(none_or_incomplete)"),
                modifiedFiles = emptySet(),
                preErrorCount = 0,
                postErrorCount = 0,
                validationReport = emptyVal,
                verificationResult = null,
                finalModelOutput = rawText,
                summary = "AI response was incomplete or lacked valid project files after retry. Try a clearer prompt.",
                rolledBack = false
            )
        }

        // Ensure index.html exists cleanly for web builds: promote a custom HTML file (e.g. bounce_ball.html) or generate wrapper
        val finalFiles = generatedFiles.toMutableMap()
        if (!isNativeAnbernic && "index.html" !in finalFiles) {
            CodeBundleExtractor.promotePrimaryHtmlToIndex(
                files = finalFiles,
                projectTitle = project.name,
                isWebPage = isWebPage
            )
        }

        // Replace starter template files cleanly so orphaned starter files never linger on disk
        val cp = workspace.createCheckpoint(project, "Before AI Build")
        workspace.replaceAllProjectFiles(project, finalFiles)

        val allAfterWrite = workspace.readAllProjectFiles(project)
        val staticReport = WebCodeValidator.validateProjectFiles(allAfterWrite, targetPlatformLabel)

        if (isNativeAnbernic) {
            return AutonomousRepairReport(
                outcomeStatus = if (staticReport.isValid) RepairOutcomeStatus.APPLIED_UNVERIFIED else RepairOutcomeStatus.BLOCKED_OR_FAILED,
                checkpointId = cp.id,
                iterationsRun = 1,
                toolsExecuted = listOf("create_native_app"),
                modifiedFiles = finalFiles.keys,
                preErrorCount = staticReport.errors.size,
                postErrorCount = staticReport.errors.size,
                validationReport = staticReport,
                verificationResult = null,
                finalModelOutput = rawText,
                summary = if (staticReport.isValid) "Built native RG35XXSP bundle (${finalFiles.keys.joinToString(", ")})." else staticReport.summaryText(),
                rolledBack = false
            )
        }

        var runtimeVerify: PreviewVerificationResult? = null
        if (staticReport.isValid) {
            onProgress(RepairProgressUpdate(1, 3, "Running live Preview smoke test...", streamingText = rawText))
            val bundle = workspace.buildPreviewHtmlWithSourceMap(project, injectDebugBridge = true)
            runtimeVerify = previewVerifier(project, bundle)
            val canvasOk = runtimeVerify.canvasCount == 0 || runtimeVerify.canvasPainted
            if (runtimeVerify.passed && runtimeVerify.bridgeTokenValid && canvasOk &&
                !runtimeVerify.instantGameOver &&
                runtimeVerify.runtimeErrors.none { it.severity == ConsoleSeverity.ERROR }
            ) {
                workspace.saveRepairTaskState(
                    project,
                    PersistentRepairTaskState(
                        taskId = "build_${System.currentTimeMillis()}",
                        taskPrompt = gameIdeaPrompt,
                        phase = RepairPipelinePhase.COMPLETED,
                        checkpointId = cp.id
                    )
                )
                return AutonomousRepairReport(
                    outcomeStatus = RepairOutcomeStatus.VERIFIED_FIXED,
                    checkpointId = cp.id,
                    iterationsRun = 1,
                    toolsExecuted = listOf("create_project", "preview_smoke_test(ok)"),
                    modifiedFiles = finalFiles.keys,
                    preErrorCount = 0,
                    postErrorCount = 0,
                    validationReport = staticReport,
                    verificationResult = runtimeVerify,
                    finalModelOutput = rawText,
                    summary = "Built & verified ${if (isWebPage) "web app" else "HTML5 game"} (${finalFiles.keys.joinToString(", ")}) with 0 errors!",
                    rolledBack = false
                )
            }
        }

        // Static, playability, or runtime errors detected on newly generated project -> auto-repair cleanly!
        val baselineErrs = runtimeVerify?.runtimeErrors.orEmpty()
        val entryScript = listOf("app.js", "game.js").firstOrNull { it in allAfterWrite } ?: "index.html"
        val repairTaskDesc = if (runtimeVerify?.instantGameOver == true) {
            "Fix instant Game Over on load (wait on a Title/Ready screen until first tap/key and fix physics/bounds) plus any remaining errors so the game is playable."
        } else {
            "Fix all syntax, playability/touch-control, DOM, or rendering errors in this newly generated project so it runs cleanly in Preview."
        }
        return runAutonomousTask(
            project = project,
            task = repairTaskDesc,
            activeFileName = entryScript,
            targetPlatformLabel = targetPlatformLabel,
            extraMemoryBlock = "",
            baselineRuntimeErrors = baselineErrs,
            maxContextChars = maxContextChars,
            useCodingPreset = true,
            maxIterations = 4,
            previewVerifier = previewVerifier,
            onProgress = onProgress
        )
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

        data class SelfTestScenario(
            val title: String,
            val taskPrompt: String,
            val activeFileName: String,
            val files: Map<String, String>
        )

        val scenarios = listOf(
            SelfTestScenario(
                title = "Bug 1: JS Syntax Error (Missing Brace)",
                taskPrompt = "Fix the JavaScript syntax error in game.js so the canvas loop renders cleanly.",
                activeFileName = "game.js",
                files = mapOf(
                    "index.html" to "<!DOCTYPE html><html><head><title>SelfTest 1</title><link rel=\"stylesheet\" href=\"style.css\"></head><body><canvas id=\"game\"></canvas><script src=\"game.js\"></script></body></html>",
                    "style.css" to "body { margin: 0; background: #0f172a; } canvas { width: 100vw; height: 100vh; display: block; }",
                    "game.js" to "const canvas = document.getElementById('game');\nconst ctx = canvas.getContext('2d');\ncanvas.width = 320; canvas.height = 240;\nfunction draw() {\n  ctx.fillStyle = '#38bdf8';\n  ctx.fillRect(20, 20, 40, 40);\n  requestAnimationFrame(draw);\n// Deliberate syntax bug: missing closing brace for draw()\ndraw();"
                )
            ),
            SelfTestScenario(
                title = "Bug 2: DOM ID Mismatch (Runtime Null Error)",
                taskPrompt = "Fix the runtime TypeError caused by mismatched canvas ID between index.html and game.js.",
                activeFileName = "game.js",
                files = mapOf(
                    "index.html" to "<!DOCTYPE html><html><head><title>SelfTest 2</title><link rel=\"stylesheet\" href=\"style.css\"></head><body><canvas id=\"playfield\"></canvas><script src=\"game.js\"></script></body></html>",
                    "style.css" to "body { margin: 0; background: #111827; } canvas { width: 100vw; height: 100vh; display: block; }",
                    "game.js" to "const c = document.getElementById('wrongCanvasId');\nconst ctx = c.getContext('2d');\nc.width = 320; c.height = 240;\nctx.fillStyle = '#34d399';\nctx.fillRect(10, 10, 50, 50);"
                )
            ),
            SelfTestScenario(
                title = "Bug 3: CSS Unclosed Brace & Collapsed Canvas",
                taskPrompt = "Fix the CSS syntax error in style.css and ensure #game canvas has non-zero dimensions.",
                activeFileName = "style.css",
                files = mapOf(
                    "index.html" to "<!DOCTYPE html><html><head><title>SelfTest 3</title><link rel=\"stylesheet\" href=\"style.css\"></head><body><canvas id=\"game\" width=\"300\" height=\"200\"></canvas><script src=\"game.js\"></script></body></html>",
                    "style.css" to "body { margin: 0; background: #090d1a;\n#game { display: block; width: 0px; height: 0px; }",
                    "game.js" to "const g = document.getElementById('game');\nconst ctx = g.getContext('2d');\nctx.fillStyle = '#fbbf24';\nctx.fillRect(20, 20, 60, 60);"
                )
            )
        )

        for (scenario in scenarios) {
            onScenarioProgress("Running ${scenario.title} using ${inferenceClient.activeModelLabel()}...")
            val tempProject = workspace.createProjectFromFiles(
                name = "SelfTest_${System.currentTimeMillis()}",
                description = scenario.title,
                templateType = "SELF_TEST",
                files = scenario.files
            )
            try {
                val report = orchestrator.runAutonomousTask(
                    project = tempProject,
                    task = scenario.taskPrompt,
                    activeFileName = scenario.activeFileName,
                    targetPlatformLabel = "HTML5 Canvas Self-Test",
                    extraMemoryBlock = "",
                    baselineRuntimeErrors = emptyList(),
                    maxContextChars = 6000,
                    useCodingPreset = useCodingPreset,
                    maxIterations = 3,
                    previewVerifier = previewVerifier,
                    onProgress = { upd -> onScenarioProgress("${scenario.title}: ${upd.phaseLabel}") }
                )
                results.add(
                    SelfTestScenarioResult(
                        name = scenario.title,
                        description = scenario.taskPrompt,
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
