package com.example.ui.studio

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.PocketPalApplication
import com.example.ai.EnginePhase
import com.example.ai.TokenBudget
import com.example.data.db.CodingProjectEntity
import com.example.data.prefs.AppSettings
import com.example.studio.AutonomousRepairReport
import com.example.studio.CodeBundleExtractor
import com.example.studio.ConsoleErrorDeduplicator
import com.example.studio.ConsoleSeverity
import com.example.studio.DeduplicatedLogEntry
import com.example.studio.ErrorLogFormatter
import com.example.studio.ExtractedCodeBundle
import com.example.studio.GemmaRepairSelfTestRunner
import com.example.studio.LocalEngineStudioInferenceClient
import com.example.studio.PersistentDebugHistory
import com.example.studio.PreviewBundleResult
import com.example.studio.PreviewVerificationResult
import com.example.studio.ProjectCheckpoint
import com.example.studio.ProjectFileItem
import com.example.studio.ProjectTemplate
import com.example.studio.RepairOutcomeStatus
import com.example.studio.RepairProgressUpdate
import com.example.studio.SelfTestScenarioResult
import com.example.studio.SourceLineMapping
import com.example.studio.StudioContextBuilder
import com.example.studio.StudioRepairOrchestrator
import com.example.studio.ValidationReport
import com.example.studio.WebCodeValidator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

enum class StudioPane { CODE, PREVIEW, AI_DEBUG }

enum class StudioTargetPlatform(val label: String) {
    WEB_PAGE("Web Page / App (HTML5+CSS+JS)"),
    HTML5_TOUCH("HTML5 Procedural + Touch"),
    RG35XXSP_HTML5("RG35XXSP HTML5 (640x480)"),
    RG35XXSP_NATIVE("RG35XXSP Native (launch.sh)")
}

data class StudioUiState(
    val selectedProject: CodingProjectEntity? = null,
    val files: List<ProjectFileItem> = emptyList(),
    val allProjectFiles: Map<String, String> = emptyMap(),
    val activeFileName: String = "index.html",
    val editorText: String = "",
    val previousEditorText: String? = null,
    val hasUnsavedChanges: Boolean = false,
    val editorTargetLine: Int? = null,
    val editorJumpNonce: Int = 0,
    val previewHtml: String = "",
    val previewLineMappings: List<SourceLineMapping> = emptyList(),
    val previewVerificationToken: String = "",
    val previewNonce: Int = 0,
    val activePane: StudioPane = StudioPane.CODE,
    val targetPlatform: StudioTargetPlatform = StudioTargetPlatform.HTML5_TOUCH,
    val rg35xxspPadEnabled: Boolean = false,
    val debugLogs: List<DeduplicatedLogEntry> = emptyList(),
    val severityFilter: ConsoleSeverity? = null,
    val validationReport: ValidationReport? = null,
    val lastVerification: PreviewVerificationResult? = null,
    val checkpoints: List<ProjectCheckpoint> = emptyList(),
    val debugHistory: PersistentDebugHistory? = null,
    val codingPresetEnabled: Boolean = true,
    val codingTemperature: Float = 0.15f,
    val aiPrompt: String = "",
    val aiReply: String = "",
    val aiExtractedCode: String? = null,
    val aiExtractedBundle: ExtractedCodeBundle? = null,
    val isAiGenerating: Boolean = false,
    val repairProgress: RepairProgressUpdate? = null,
    val lastRepairReport: AutonomousRepairReport? = null,
    val isRunningSelfTest: Boolean = false,
    val selfTestStatus: String = "",
    val selfTestResults: List<SelfTestScenarioResult> = emptyList(),
    val statusMessage: String? = null
)

class StudioViewModel(private val app: PocketPalApplication) : ViewModel() {

    private val workspace = app.projectWorkspaceManager
    private val settingsFlow = app.settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())

    val projects: StateFlow<List<CodingProjectEntity>> = workspace.projectsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val engineMetrics = app.inferenceEngine.metrics

    private val _uiState = MutableStateFlow(StudioUiState())
    val uiState: StateFlow<StudioUiState> = _uiState.asStateFlow()

    private val consoleDeduplicator = ConsoleErrorDeduplicator()
    private var openProjectJob: Job? = null
    private var activeRepairJob: Job? = null
    private var activeSelfTestJob: Job? = null

    @Volatile
    private var pendingVerificationDeferred: CompletableDeferred<PreviewVerificationResult>? = null

    @Volatile
    private var pendingVerificationNonce: Int = -1

    @Volatile
    private var pendingVerificationToken: String = ""

    init {
        viewModelScope.launch {
            settingsFlow.collect { s ->
                _uiState.update {
                    it.copy(
                        codingPresetEnabled = s.codingPresetEnabled,
                        codingTemperature = s.codingTemperature
                    )
                }
            }
        }
        viewModelScope.launch {
            workspace.ensureStarterProjectIfEmpty()
            projects.collect { list ->
                if (openProjectJob?.isActive == true || activeRepairJob?.isActive == true) {
                    return@collect
                }
                val current = _uiState.value.selectedProject
                if (current == null && list.isNotEmpty()) {
                    openProjectInternal(list.first())
                } else if (current != null) {
                    val refreshed = list.firstOrNull { it.id == current.id }
                    if (refreshed == null) {
                        list.firstOrNull()?.let { openProjectInternal(it) } ?: _uiState.update {
                            it.copy(selectedProject = null, files = emptyList(), editorText = "")
                        }
                    }
                }
            }
        }
    }

    fun openProject(project: CodingProjectEntity) {
        openProjectJob?.cancel()
        openProjectJob = viewModelScope.launch {
            openProjectInternal(project)
        }
    }

    private suspend fun openProjectInternal(project: CodingProjectEntity) {
        consoleDeduplicator.clear()
        val files = workspace.listProjectFiles(project)
        val allContents = workspace.readAllProjectFiles(project)
        val inferredPlatform = inferTargetPlatform(project, files, allContents)
        val validation = WebCodeValidator.validateProjectFiles(allContents, inferredPlatform.label)
        val checkpoints = workspace.listCheckpoints(project)
        val history = workspace.loadDebugHistory(project)

        val targetFile = files.firstOrNull { it.name == "main.py" }?.name
            ?: files.firstOrNull { it.name == "app.js" }?.name
            ?: files.firstOrNull { it.name == "game.js" }?.name
            ?: files.firstOrNull()?.name
            ?: "index.html"
        val text = allContents[targetFile] ?: workspace.readFile(project, targetFile)
        val bundle = workspace.buildPreviewHtmlWithSourceMap(project)

        _uiState.update {
            it.copy(
                selectedProject = project,
                files = files,
                allProjectFiles = allContents,
                activeFileName = targetFile,
                editorText = text,
                previousEditorText = null,
                hasUnsavedChanges = false,
                previewHtml = bundle.html,
                previewLineMappings = bundle.lineMappings,
                previewVerificationToken = bundle.verificationToken,
                previewNonce = it.previewNonce + 1,
                targetPlatform = inferredPlatform,
                rg35xxspPadEnabled = inferredPlatform == StudioTargetPlatform.RG35XXSP_HTML5 && !text.contains("data-key="),
                debugLogs = emptyList(),
                validationReport = validation,
                lastVerification = null,
                checkpoints = checkpoints,
                debugHistory = history,
                lastRepairReport = null
            )
        }
    }

    private fun inferTargetPlatform(
        project: CodingProjectEntity,
        files: List<ProjectFileItem>,
        allContents: Map<String, String> = emptyMap()
    ): StudioTargetPlatform {
        val hasWeb = files.any { it.name == "index.html" }
        val hasNative = files.any { it.name == "launch.sh" || it.name.endsWith(".py") || it.name.endsWith(".c") }
        val indexText = allContents["index.html"].orEmpty()
        val looksLikeWebApp = project.templateType == ProjectTemplate.WEB_APP.name ||
            (files.any { it.name == "app.js" } && !indexText.contains("<canvas", ignoreCase = true))
        return when {
            !hasWeb && (hasNative || project.templateType.contains("NATIVE")) -> StudioTargetPlatform.RG35XXSP_NATIVE
            project.templateType.contains("RG35XXSP") -> StudioTargetPlatform.RG35XXSP_HTML5
            looksLikeWebApp -> StudioTargetPlatform.WEB_PAGE
            else -> StudioTargetPlatform.HTML5_TOUCH
        }
    }

    fun setTargetPlatform(platform: StudioTargetPlatform) {
        val currentFiles = _uiState.value.allProjectFiles
        val updatedValidation = if (currentFiles.isNotEmpty()) {
            WebCodeValidator.validateProjectFiles(currentFiles, platform.label)
        } else {
            _uiState.value.validationReport
        }
        _uiState.update { it.copy(targetPlatform = platform, validationReport = updatedValidation) }
    }

    fun toggleRg35xxspPad() {
        _uiState.update { it.copy(rg35xxspPadEnabled = !it.rg35xxspPadEnabled) }
    }

    fun toggleCodingPreset() {
        viewModelScope.launch {
            val s = settingsFlow.value
            app.settingsStore.updateCodingPreset(
                enabled = !s.codingPresetEnabled,
                temperature = s.codingTemperature,
                topK = s.codingTopK,
                topP = s.codingTopP
            )
        }
    }

    fun selectFile(fileName: String) {
        jumpToFileAndLine(fileName, line = null)
    }

    fun jumpToFileAndLine(fileName: String, line: Int?) {
        val project = _uiState.value.selectedProject ?: return
        viewModelScope.launch {
            if (_uiState.value.hasUnsavedChanges && _uiState.value.activeFileName != fileName) {
                workspace.writeFile(project, _uiState.value.activeFileName, _uiState.value.editorText)
            }
            val text = if (_uiState.value.activeFileName == fileName && _uiState.value.hasUnsavedChanges) {
                _uiState.value.editorText
            } else {
                workspace.readFile(project, fileName)
            }
            val files = workspace.listProjectFiles(project)
            val allContents = workspace.readAllProjectFiles(project)
            val validation = WebCodeValidator.validateProjectFiles(allContents)
            _uiState.update {
                it.copy(
                    files = files,
                    allProjectFiles = allContents,
                    activeFileName = fileName,
                    editorText = text,
                    hasUnsavedChanges = it.activeFileName == fileName && it.hasUnsavedChanges,
                    editorTargetLine = line,
                    editorJumpNonce = if (line != null) it.editorJumpNonce + 1 else it.editorJumpNonce,
                    activePane = StudioPane.CODE,
                    validationReport = validation
                )
            }
        }
    }

    fun onEditorTextChanged(newText: String) {
        _uiState.update { it.copy(editorText = newText, hasUnsavedChanges = true) }
    }

    fun saveCurrentFileAndRefreshPreview(switchToPreview: Boolean = false) {
        val project = _uiState.value.selectedProject ?: return
        val fileName = _uiState.value.activeFileName
        val text = _uiState.value.editorText
        viewModelScope.launch {
            workspace.writeFile(project, fileName, text)
            val files = workspace.listProjectFiles(project)
            val allContents = workspace.readAllProjectFiles(project)
            val validation = WebCodeValidator.validateProjectFiles(allContents, _uiState.value.targetPlatform.label)
            if (switchToPreview) {
                consoleDeduplicator.clear()
            }
            val bundle = workspace.buildPreviewHtmlWithSourceMap(project)
            _uiState.update {
                it.copy(
                    files = files,
                    allProjectFiles = allContents,
                    hasUnsavedChanges = false,
                    previewHtml = bundle.html,
                    previewLineMappings = bundle.lineMappings,
                    previewVerificationToken = bundle.verificationToken,
                    previewNonce = it.previewNonce + 1,
                    debugLogs = if (switchToPreview) emptyList() else it.debugLogs,
                    validationReport = validation,
                    activePane = if (switchToPreview) StudioPane.PREVIEW else it.activePane,
                    statusMessage = if (validation.isValid) {
                        "Saved $fileName (Static validation OK)"
                    } else {
                        "Saved $fileName — ${validation.errors.size} static syntax warning/error(s)"
                    }
                )
            }
        }
    }

    fun createProject(name: String, description: String, template: ProjectTemplate) {
        openProjectJob?.cancel()
        openProjectJob = viewModelScope.launch {
            val created = workspace.createProject(name, description, template)
            openProjectInternal(created)
            _uiState.update { it.copy(statusMessage = "Created project '${created.name}'") }
        }
    }

    fun deleteCurrentProject() {
        val current = _uiState.value.selectedProject ?: return
        viewModelScope.launch {
            workspace.deleteProject(current)
            _uiState.update { it.copy(selectedProject = null, statusMessage = "Deleted '${current.name}'") }
        }
    }

    fun createNewFile(fileName: String) {
        val project = _uiState.value.selectedProject ?: return
        val clean = fileName.trim()
        if (!WebCodeValidator.isValidSafeFileName(clean)) {
            _uiState.update { it.copy(statusMessage = "Invalid filename '$clean'. Use safe letters/numbers and valid extension (.html, .css, .js, .py, .sh).") }
            return
        }
        viewModelScope.launch {
            val starter = when {
                clean.endsWith(".js") -> "// $clean\nconsole.log('$clean loaded');\n"
                clean.endsWith(".css") -> "/* $clean */\n"
                clean.endsWith(".html") -> "<!DOCTYPE html>\n<html><body></body></html>\n"
                else -> ""
            }
            workspace.writeFile(project, clean, starter)
            val files = workspace.listProjectFiles(project)
            _uiState.update {
                it.copy(
                    files = files,
                    activeFileName = clean,
                    editorText = starter,
                    hasUnsavedChanges = false
                )
            }
        }
    }

    fun deleteFile(fileName: String) {
        val project = _uiState.value.selectedProject ?: return
        if (fileName == "index.html") {
            _uiState.update { it.copy(statusMessage = "index.html is the project entry file and cannot be deleted.") }
            return
        }
        viewModelScope.launch {
            workspace.deleteFile(project, fileName)
            val files = workspace.listProjectFiles(project)
            val fallback = files.firstOrNull()?.name ?: "index.html"
            val text = workspace.readFile(project, fallback)
            _uiState.update {
                it.copy(files = files, activeFileName = fallback, editorText = text, hasUnsavedChanges = false)
            }
        }
    }

    fun setActivePane(pane: StudioPane) {
        if (pane == StudioPane.PREVIEW && _uiState.value.hasUnsavedChanges) {
            saveCurrentFileAndRefreshPreview(switchToPreview = true)
        } else {
            _uiState.update { it.copy(activePane = pane) }
        }
    }

    fun reloadPreview() {
        saveCurrentFileAndRefreshPreview(switchToPreview = true)
    }

    fun appendDebugLog(severity: ConsoleSeverity, message: String, source: String = "", explicitLine: Int? = null) {
        val mappings = _uiState.value.previewLineMappings
        val updated = consoleDeduplicator.record(severity, message, source, mappings, explicitLine)
        _uiState.update { it.copy(debugLogs = updated) }
    }

    fun clearDebugLogs() {
        consoleDeduplicator.clear()
        _uiState.update { it.copy(debugLogs = emptyList()) }
    }

    fun setSeverityFilter(filter: ConsoleSeverity?) {
        _uiState.update { it.copy(severityFilter = filter) }
    }

    fun updateAiPrompt(prompt: String) {
        _uiState.update { it.copy(aiPrompt = prompt) }
    }

    /**
     * Called by LivePreviewPane after WebView executes sealed `window.__ppRun_<TOKEN>.run()` verification
     * and posts via `PocketPalDebug.reportVerification(token, json)`.
     */
    fun onPreviewSmokeTestCompleted(nonce: Int, reportedToken: String?, rawJson: String?) {
        val expectedToken = if (nonce == pendingVerificationNonce) {
            pendingVerificationToken
        } else {
            _uiState.value.previewVerificationToken
        }
        val parsed = parseSmokeJson(rawJson, expectedToken, reportedToken)
        val isNative = _uiState.value.targetPlatform == StudioTargetPlatform.RG35XXSP_NATIVE
        val isGameTarget = _uiState.value.targetPlatform == StudioTargetPlatform.HTML5_TOUCH ||
            _uiState.value.targetPlatform == StudioTargetPlatform.RG35XXSP_HTML5
        val currentErrors = consoleDeduplicator.snapshot().filter { it.severity == ConsoleSeverity.ERROR }

        val notes = mutableListOf<String>()
        if (!parsed.bridgeTokenValid) notes.add("Verification bridge token invalid or mismatched")
        if (parsed.readyState != "complete") notes.add("DOM readyState=${parsed.readyState}")
        if (parsed.domNodeCount == 0) notes.add("DOM appears empty (0 elements)")
        if (parsed.canvasCount > 0 && parsed.nonZeroCanvasCount == 0) notes.add("Canvas size is 0x0")
        if (!parsed.context2dOk) notes.add("Canvas context unavailable")
        if (parsed.canvasCount > 0 && !parsed.canvasPainted) notes.add("Canvas did not draw any visible pixels")
        if (isGameTarget && parsed.instantGameOver) notes.add("Game triggered 'Game Over' immediately on load before player input")
        if (currentErrors.isNotEmpty()) notes.add("${currentErrors.size} runtime console error(s) captured")
        if (notes.isEmpty()) {
            notes.add(
                "DOM (${parsed.domNodeCount} nodes), canvas (${parsed.nonZeroCanvasCount}/${parsed.canvasCount}), " +
                    "RAF=${parsed.rafFrameCount}, controls=${parsed.controlsTestedCount}"
            )
        }

        val passed = if (isNative) {
            currentErrors.isEmpty() && parsed.domNodeCount > 0
        } else {
            parsed.bridgeTokenValid &&
                parsed.domNodeCount > 0 &&
                (parsed.canvasCount == 0 || (parsed.nonZeroCanvasCount > 0 && parsed.canvasPainted)) &&
                parsed.context2dOk &&
                !(isGameTarget && parsed.instantGameOver) &&
                currentErrors.isEmpty()
        }

        val result = parsed.copy(
            runtimeErrors = currentErrors,
            functionalCheckNotes = notes,
            passed = passed
        )
        _uiState.update { it.copy(lastVerification = result) }

        if (nonce == pendingVerificationNonce) {
            pendingVerificationDeferred?.complete(result)
            pendingVerificationDeferred = null
        }
    }

    private suspend fun runWebViewVerificationForBundle(
        project: CodingProjectEntity,
        bundle: PreviewBundleResult
    ): PreviewVerificationResult {
        consoleDeduplicator.clear()
        val deferred = CompletableDeferred<PreviewVerificationResult>()
        val nextNonce = _uiState.value.previewNonce + 1
        pendingVerificationNonce = nextNonce
        pendingVerificationToken = bundle.verificationToken
        pendingVerificationDeferred = deferred

        _uiState.update {
            it.copy(
                previewHtml = bundle.html,
                previewLineMappings = bundle.lineMappings,
                previewVerificationToken = bundle.verificationToken,
                previewNonce = nextNonce,
                debugLogs = emptyList()
            )
        }

        val outcome = withTimeoutOrNull(4500L) {
            deferred.await()
        }
        if (outcome != null) return outcome

        // Timeout fallback using whatever console errors were already caught
        pendingVerificationDeferred = null
        val caughtErrors = consoleDeduplicator.snapshot().filter { it.severity == ConsoleSeverity.ERROR }
        return PreviewVerificationResult(
            readyState = "timeout",
            domNodeCount = 0,
            bridgeTokenValid = false,
            runtimeErrors = caughtErrors,
            functionalCheckNotes = listOf("Preview verification timed out after 4.5s."),
            passed = false
        )
    }

    fun receiveExternalCodeSnippet(code: String) {
        val clean = code.trim()
        val targetFile = when {
            clean.contains("<!DOCTYPE", ignoreCase = true) || clean.contains("<html", ignoreCase = true) -> "index.html"
            clean.contains("{") && !clean.contains("function") && clean.contains(":") &&
                !clean.contains("const ") && !clean.contains("=>") && !clean.contains("class ") -> "style.css"
            else -> _uiState.value.activeFileName
        }
        val project = _uiState.value.selectedProject ?: return
        viewModelScope.launch {
            val mismatch = WebCodeValidator.validateContentMatchesFilename(targetFile, clean)
            if (mismatch != null) {
                _uiState.update {
                    it.copy(statusMessage = "Blocked mismatched snippet for $targetFile: ${mismatch.message}")
                }
                return@launch
            }
            val existing = workspace.readFile(project, targetFile)
            _uiState.update {
                it.copy(
                    activeFileName = targetFile,
                    previousEditorText = existing,
                    editorText = clean,
                    hasUnsavedChanges = true,
                    activePane = StudioPane.CODE,
                    statusMessage = "Loaded snippet into $targetFile (save & press Preview to run)"
                )
            }
        }
    }

    fun createAndRunProjectFromBundle(name: String, bundle: ExtractedCodeBundle) {
        openProjectJob?.cancel()
        activeRepairJob?.cancel()
        openProjectJob = viewModelScope.launch {
            if (bundle.isWebProject || bundle.isNativeAnbernicProject) {
                val created = workspace.createProjectFromFiles(
                    name = name,
                    description = if (bundle.isNativeAnbernicProject) {
                        "Standalone Anbernic RG35XXSP app from PocketPal AI"
                    } else {
                        "Built from PocketPal AI response"
                    },
                    files = bundle.files
                )
                val allContents = workspace.readAllProjectFiles(created)
                val validation = WebCodeValidator.validateProjectFiles(allContents)
                val completeness = WebCodeValidator.validateCompleteness(allContents)
                val needsAutoRepair = bundle.isWebProject && (
                    !validation.isValid || completeness.isNotEmpty() || bundle.recoveredFromUnclosedFence
                    )
                openProjectInternal(created)
                if (needsAutoRepair) {
                    _uiState.update {
                        it.copy(
                            activePane = StudioPane.AI_DEBUG,
                            validationReport = validation,
                            statusMessage = "Detected ${validation.errors.size + completeness.size} error(s) in imported code — running AI repair automatically..."
                        )
                    }
                    openProjectJob = null
                    runAutonomousAiFix(
                        customTask = "Complete and fix all syntax, truncation, or missing closing tag errors in this project so it runs cleanly in Preview.",
                        targetProject = created
                    )
                } else {
                    _uiState.update {
                        it.copy(
                            activePane = StudioPane.PREVIEW,
                            validationReport = validation,
                            statusMessage = "Created '${created.name}' (${allContents.keys.joinToString(", ")})!"
                        )
                    }
                }
            } else {
                val firstCode = bundle.files.values.firstOrNull() ?: return@launch
                receiveExternalCodeSnippet(firstCode)
            }
        }
    }

    /**
     * Autonomous Diagnose -> Structured Tool Call / Patch -> Validate -> Live Preview Verification ->
     * Delta Compare -> Commit or Rollback repair workflow using local Gemma 4 E4B.
     */
    fun runAutonomousAiFix(customTask: String? = null, targetProject: CodingProjectEntity? = null) {
        val project = targetProject ?: _uiState.value.selectedProject ?: return
        val task = (customTask ?: _uiState.value.aiPrompt).trim()
        if (task.isEmpty() || _uiState.value.isAiGenerating) return

        if (targetProject == null) {
            openProjectJob?.cancel()
        }
        activeRepairJob?.cancel()
        activeRepairJob = viewModelScope.launch {
            if (_uiState.value.selectedProject?.id != project.id) {
                openProjectInternal(project)
            } else if (_uiState.value.hasUnsavedChanges) {
                workspace.writeFile(project, _uiState.value.activeFileName, _uiState.value.editorText)
            }

            if (!ensureLocalModelReady()) return@launch

            val settings = app.settingsStore.settingsFlow.first()
            val retrieved = app.memoryRetriever.retrieveForQuery(
                query = "coding html game ${project.name} $task",
                maxResults = 4,
                maxCharsBudget = 1000
            )
            val preFiles = workspace.readAllProjectFiles(project)
            val preValidation = WebCodeValidator.validateProjectFiles(preFiles, _uiState.value.targetPlatform.label)
            var baselineErrors = consoleDeduplicator.snapshot().filter { it.severity != ConsoleSeverity.LOG }
            if ("index.html" in preFiles &&
                preValidation.isValid &&
                baselineErrors.none { it.severity == ConsoleSeverity.ERROR } &&
                _uiState.value.lastVerification == null
            ) {
                val baselineBundle = workspace.buildPreviewHtmlWithSourceMap(project, injectDebugBridge = true)
                val baselineVerify = runWebViewVerificationForBundle(project, baselineBundle)
                _uiState.update { it.copy(lastVerification = baselineVerify) }
                baselineErrors = consoleDeduplicator.snapshot().filter { it.severity != ConsoleSeverity.LOG }
            }

            _uiState.update {
                it.copy(
                    isAiGenerating = true,
                    validationReport = preValidation,
                    aiReply = "",
                    aiExtractedCode = null,
                    aiExtractedBundle = null,
                    lastRepairReport = null,
                    repairProgress = RepairProgressUpdate(1, 5, "Creating project checkpoint & diagnosing..."),
                    activePane = StudioPane.AI_DEBUG
                )
            }

            try {
                val orchestrator = StudioRepairOrchestrator(
                    workspace = workspace,
                    inferenceClient = LocalEngineStudioInferenceClient(app.inferenceEngine, app.settingsStore)
                )
                val report = orchestrator.runAutonomousTask(
                    project = project,
                    task = task,
                    activeFileName = _uiState.value.activeFileName,
                    targetPlatformLabel = _uiState.value.targetPlatform.label,
                    extraMemoryBlock = retrieved.formattedBlock,
                    baselineRuntimeErrors = baselineErrors,
                    maxContextChars = settings.maxContextChars,
                    useCodingPreset = settings.codingPresetEnabled,
                    maxIterations = 5,
                    previewVerifier = { proj, previewBundle ->
                        runWebViewVerificationForBundle(proj, previewBundle)
                    },
                    onProgress = { progress ->
                        _uiState.update {
                            it.copy(
                                repairProgress = progress,
                                aiReply = progress.streamingText.ifBlank { it.aiReply }
                            )
                        }
                    }
                )

                val files = workspace.listProjectFiles(project)
                val allContents = workspace.readAllProjectFiles(project)
                val activeName = _uiState.value.activeFileName.takeIf { f -> files.any { it.name == f } }
                    ?: files.firstOrNull()?.name ?: "index.html"
                val editorContent = allContents[activeName] ?: workspace.readFile(project, activeName)
                val checkpoints = workspace.listCheckpoints(project)
                val history = workspace.loadDebugHistory(project)
                val bundle = workspace.buildPreviewHtmlWithSourceMap(project)

                _uiState.update {
                    it.copy(
                        isAiGenerating = false,
                        files = files,
                        allProjectFiles = allContents,
                        activeFileName = activeName,
                        editorText = editorContent,
                        hasUnsavedChanges = false,
                        previewHtml = bundle.html,
                        previewLineMappings = bundle.lineMappings,
                        previewVerificationToken = bundle.verificationToken,
                        previewNonce = it.previewNonce + 1,
                        validationReport = report.validationReport,
                        lastVerification = report.verificationResult ?: it.lastVerification,
                        checkpoints = checkpoints,
                        debugHistory = history,
                        repairProgress = null,
                        lastRepairReport = report,
                        aiReply = report.finalModelOutput.ifBlank { report.summary },
                        statusMessage = "${report.outcomeStatus.label}: ${report.summary}"
                    )
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                val files = workspace.listProjectFiles(project)
                val editorContent = workspace.readFile(project, _uiState.value.activeFileName)
                _uiState.update {
                    it.copy(
                        isAiGenerating = false,
                        repairProgress = null,
                        files = files,
                        editorText = editorContent,
                        hasUnsavedChanges = false,
                        statusMessage = "AI repair cancelled; project checkpoint restored cleanly."
                    )
                }
            }
        }
    }

    /**
     * Generates a brand-new verified HTML5 / Anbernic game project from a natural-language idea,
     * validates syntax, runs Preview smoke tests, and auto-repairs any glitches cleanly.
     */
    fun runBuildNewGameWithAi(projectName: String, gameIdea: String, targetPlatform: StudioTargetPlatform? = null) {
        val idea = gameIdea.trim()
        if (idea.isEmpty() || _uiState.value.isAiGenerating) return
        val chosenPlatform = targetPlatform ?: _uiState.value.targetPlatform
        val cleanName = projectName.trim().ifEmpty {
            idea.split(Regex("\\s+")).take(3).joinToString(" ").replace(Regex("[^a-zA-Z0-9 _-]"), "").trim().ifEmpty { "AI Game" }
        }

        openProjectJob?.cancel()
        activeRepairJob?.cancel()
        activeRepairJob = viewModelScope.launch {
            if (!ensureLocalModelReady()) return@launch

            val starterProject = workspace.createProject(
                name = cleanName,
                description = idea.take(120),
                template = when (chosenPlatform) {
                    StudioTargetPlatform.WEB_PAGE -> ProjectTemplate.WEB_APP
                    StudioTargetPlatform.RG35XXSP_NATIVE -> ProjectTemplate.RG35XXSP_NATIVE_PYGAME
                    StudioTargetPlatform.RG35XXSP_HTML5 -> ProjectTemplate.RG35XXSP_PROCEDURAL_HTML
                    StudioTargetPlatform.HTML5_TOUCH -> ProjectTemplate.BLANK
                }
            )
            openProjectInternal(starterProject)

            val settings = app.settingsStore.settingsFlow.first()
            val retrieved = app.memoryRetriever.retrieveForQuery(
                query = "html5 coding app game $idea",
                maxResults = 3,
                maxCharsBudget = 600
            )

            _uiState.update {
                it.copy(
                    isAiGenerating = true,
                    targetPlatform = chosenPlatform,
                    aiReply = "",
                    aiExtractedCode = null,
                    aiExtractedBundle = null,
                    lastRepairReport = null,
                    repairProgress = RepairProgressUpdate(1, 3, "Building & verifying '$cleanName'..."),
                    activePane = StudioPane.AI_DEBUG
                )
            }

            try {
                val orchestrator = StudioRepairOrchestrator(
                    workspace = workspace,
                    inferenceClient = LocalEngineStudioInferenceClient(app.inferenceEngine, app.settingsStore)
                )
                val report = orchestrator.runCreateAndVerifyGame(
                    project = starterProject,
                    gameIdeaPrompt = idea,
                    targetPlatformLabel = chosenPlatform.label,
                    extraMemoryBlock = retrieved.formattedBlock,
                    maxContextChars = settings.maxContextChars,
                    useCodingPreset = settings.codingPresetEnabled,
                    previewVerifier = { proj, previewBundle ->
                        runWebViewVerificationForBundle(proj, previewBundle)
                    },
                    onProgress = { progress ->
                        _uiState.update {
                            it.copy(
                                repairProgress = progress,
                                aiReply = progress.streamingText.ifBlank { it.aiReply }
                            )
                        }
                    }
                )

                val files = workspace.listProjectFiles(starterProject)
                val allContents = workspace.readAllProjectFiles(starterProject)
                val activeName = files.firstOrNull { it.name == "app.js" }?.name
                    ?: files.firstOrNull { it.name == "game.js" }?.name
                    ?: files.firstOrNull { it.name == "main.py" }?.name
                    ?: files.firstOrNull()?.name ?: "index.html"
                val editorContent = allContents[activeName] ?: workspace.readFile(starterProject, activeName)
                val checkpoints = workspace.listCheckpoints(starterProject)
                val history = workspace.loadDebugHistory(starterProject)
                val bundle = workspace.buildPreviewHtmlWithSourceMap(starterProject)

                _uiState.update {
                    it.copy(
                        isAiGenerating = false,
                        files = files,
                        allProjectFiles = allContents,
                        activeFileName = activeName,
                        editorText = editorContent,
                        hasUnsavedChanges = false,
                        previewHtml = bundle.html,
                        previewLineMappings = bundle.lineMappings,
                        previewVerificationToken = bundle.verificationToken,
                        previewNonce = it.previewNonce + 1,
                        validationReport = report.validationReport,
                        lastVerification = report.verificationResult ?: it.lastVerification,
                        checkpoints = checkpoints,
                        debugHistory = history,
                        repairProgress = null,
                        lastRepairReport = report,
                        aiReply = report.finalModelOutput.ifBlank { report.summary },
                        activePane = if (report.outcomeStatus == RepairOutcomeStatus.VERIFIED_FIXED) StudioPane.PREVIEW else StudioPane.AI_DEBUG,
                        statusMessage = "${report.outcomeStatus.label}: ${report.summary}"
                    )
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                _uiState.update {
                    it.copy(
                        isAiGenerating = false,
                        repairProgress = null,
                        statusMessage = "AI build cancelled."
                    )
                }
            }
        }
    }

    /**
     * Standard conversational coding/explain query (untruncated context, optional extracted code apply
     * guarded by filename/syntax validation and checkpointing).
     */
    fun askAiCodingAssistant(customTask: String? = null) {
        val project = _uiState.value.selectedProject ?: return
        val task = (customTask ?: _uiState.value.aiPrompt).trim()
        if (task.isEmpty() || _uiState.value.isAiGenerating) return

        // Route bug-fix requests through full autonomous repair & verify loop;
        // route new page/app/game creation requests through the dedicated verified Studio builder!
        val lower = task.lowercase()
        if (lower.contains("fix") || lower.contains("bug") || lower.contains("error") || lower.contains("repair")) {
            runAutonomousAiFix(task)
            return
        }
        val hasCreateVerb = lower.contains("create ") || lower.contains("build ") || lower.contains("make ") ||
            lower.contains("generate ") || lower.contains("write ") || lower.contains("code ") ||
            lower.contains("design ") || lower.contains("implement ") ||
            lower.contains("new game") || lower.contains("new app") || lower.contains("new page")
        val hasTargetNoun = lower.contains("game") || lower.contains("html") || lower.contains("webpage") ||
            lower.contains("web page") || lower.contains("website") || lower.contains("web app") ||
            lower.contains("dashboard") || lower.contains("calculator") || lower.contains("app") ||
            lower.contains("arcade") || lower.contains("rpg") || lower.contains("puzzle") ||
            lower.contains("canvas") || lower.contains("animation") || lower.contains("simulation") ||
            lower.contains("self-contained") || lower.contains("site") || lower.contains("page") ||
            lower.contains("shooter") || lower.contains("platformer") || lower.contains("dungeon") ||
            lower.contains("roguelike") || lower.contains("tetris") || lower.contains("snake") ||
            lower.contains("pong") || lower.contains("breakout") || lower.contains("maze") ||
            lower.contains("tracker") || lower.contains("timer") || lower.contains("sim") ||
            lower.contains("utility") || lower.contains("program") || lower.contains("interactive")
        if (hasCreateVerb && hasTargetNoun) {
            val inferredCreatePlatform = when {
                lower.contains("anbernic") || lower.contains("rg35xxsp") -> {
                    if (lower.contains("native") || lower.contains("pygame") || lower.contains("launch.sh")) {
                        StudioTargetPlatform.RG35XXSP_NATIVE
                    } else {
                        StudioTargetPlatform.RG35XXSP_HTML5
                    }
                }
                (lower.contains("webpage") || lower.contains("web page") || lower.contains("website") ||
                    lower.contains("dashboard") || lower.contains("calculator")) && !lower.contains("game") -> {
                    StudioTargetPlatform.WEB_PAGE
                }
                else -> _uiState.value.targetPlatform
            }
            runBuildNewGameWithAi(projectName = "", gameIdea = task, targetPlatform = inferredCreatePlatform)
            return
        }

        viewModelScope.launch {
            if (_uiState.value.hasUnsavedChanges) {
                workspace.writeFile(project, _uiState.value.activeFileName, _uiState.value.editorText)
            }
            if (!ensureLocalModelReady()) return@launch

            val settings = app.settingsStore.settingsFlow.first()
            val allFiles = workspace.readAllProjectFiles(project)
            val validation = WebCodeValidator.validateProjectFiles(allFiles)
            val history = workspace.loadDebugHistory(project)
            val retrieved = app.memoryRetriever.retrieveForQuery(
                query = "coding html game ${project.name} $task",
                maxResults = 4,
                maxCharsBudget = 1000
            )

            val targetPlatform = _uiState.value.targetPlatform
            val systemPrompt = buildString {
                appendLine("You are PocketPal Coding & Web Studio Assistant running locally on Android.")
                appendLine("NEVER rely on external URLs, CDNs, or external image files.")
                when (targetPlatform) {
                    StudioTargetPlatform.WEB_PAGE ->
                        appendLine("Target: Responsive HTML5 + CSS Grid/Flexbox + Vanilla JS web page/app (`index.html`, `style.css`, `app.js`). Use semantic HTML, `:root` CSS variables, inline `<svg>` if needed, and null-safe DOM selectors.")
                    StudioTargetPlatform.HTML5_TOUCH ->
                        appendLine("Target: Self-contained HTML5 Canvas game. ALWAYS render with `<canvas id=\"game\">` + Canvas 2D (not DOM `div` positions), start in a waiting/Title state (never instant Game Over), wire `pointerdown`/touch + keyboard, use `touch-action: none`, delta-time `requestAnimationFrame`, and `let` for mutable state.")
                    StudioTargetPlatform.RG35XXSP_HTML5 ->
                        appendLine("Target: Anbernic RG35XXSP 640x480 (4:3) HTML5 game with Arrow keys, KeyZ/KeyX/KeyA/KeyS, Enter/Shift, gamepad API & touch buttons.")
                    StudioTargetPlatform.RG35XXSP_NATIVE ->
                        appendLine("Target: Standalone Native Anbernic RG35XXSP Linux app (`launch.sh` + `main.py` Pygame 640x480 + `pygame.joystick`).")
                }
                appendLine("Label every file clearly before its ``` code block (index.html, style.css, app.js/game.js or launch.sh, main.py), or use FILE: + SEARCH/REPLACE blocks for small edits.")
                if (retrieved.formattedBlock.isNotBlank()) {
                    appendLine()
                    appendLine(retrieved.formattedBlock)
                }
            }

            val fullContext = StudioContextBuilder.buildPromptContext(
                projectName = project.name,
                activeFileName = _uiState.value.activeFileName,
                allFiles = allFiles,
                deduplicatedErrors = consoleDeduplicator.snapshot(),
                validationReport = validation,
                history = history,
                maxBudgetChars = settings.maxContextChars,
                maxTokenBudget = TokenBudget.STUDIO_CONTEXT_TOKEN_BUDGET
            )
            val fullPrompt = "Project: ${project.name} | Active file: ${_uiState.value.activeFileName}\nTask: $task\n\n$fullContext"

            _uiState.update {
                it.copy(
                    isAiGenerating = true,
                    aiReply = "",
                    aiExtractedCode = null,
                    aiExtractedBundle = null,
                    activePane = StudioPane.AI_DEBUG
                )
            }

            val client = LocalEngineStudioInferenceClient(app.inferenceEngine, app.settingsStore)
            val result = client.generate(
                systemInstruction = systemPrompt,
                historyTurns = emptyList(),
                userPrompt = fullPrompt,
                useCodingPreset = settings.codingPresetEnabled,
                onChunk = { partial -> _uiState.update { it.copy(aiReply = partial) } }
            )

            val finalText = result.text.ifBlank { result.error ?: "(Stopped)" }
            val rawBundle = CodeBundleExtractor.extract(finalText)
            val incompleteOrAborted = (result.abortedReason != null || rawBundle?.recoveredFromUnclosedFence == true) &&
                (rawBundle == null || !WebCodeValidator.isCompleteAndValid(rawBundle.files))
            val bundle = if (incompleteOrAborted) null else rawBundle
            val singleCode = bundle?.files?.get(_uiState.value.activeFileName)
                ?: bundle?.files?.values?.firstOrNull()

            _uiState.update {
                it.copy(
                    isAiGenerating = false,
                    aiReply = finalText,
                    aiExtractedCode = singleCode,
                    aiExtractedBundle = bundle,
                    statusMessage = if (incompleteOrAborted) {
                        "Model output was truncated/aborted and rejected by completeness checks; try again with a more focused prompt."
                    } else {
                        it.statusMessage
                    }
                )
            }
        }
    }

    fun applyAiExtractedCode() {
        val project = _uiState.value.selectedProject ?: return
        val bundle = _uiState.value.aiExtractedBundle
        val candidateFiles: Map<String, String> = if (bundle != null && bundle.files.isNotEmpty()) {
            bundle.files
        } else {
            val single = _uiState.value.aiExtractedCode ?: return
            mapOf(_uiState.value.activeFileName to single)
        }

        val completenessIssues = WebCodeValidator.validateCompleteness(candidateFiles)
        if ((bundle?.recoveredFromUnclosedFence == true && !WebCodeValidator.isCompleteAndValid(candidateFiles)) ||
            completenessIssues.isNotEmpty()
        ) {
            _uiState.update {
                it.copy(
                    statusMessage = "Rejected incomplete AI code: ${completenessIssues.firstOrNull()?.message ?: "unclosed/truncated output"}"
                )
            }
            return
        }

        viewModelScope.launch {
            val backupText = _uiState.value.editorText
            val txResult = workspace.applyTransactionalChanges(
                project = project,
                updatedFiles = candidateFiles,
                checkpointReason = "Manual AI Apply (${candidateFiles.keys.joinToString(",")})"
            )

            txResult.onFailure { err ->
                _uiState.update {
                    it.copy(statusMessage = "Rejected AI code (checkpoint unchanged): ${err.message}")
                }
            }.onSuccess { checkpoint ->
                val files = workspace.listProjectFiles(project)
                val activeName = if (_uiState.value.activeFileName in candidateFiles) {
                    _uiState.value.activeFileName
                } else {
                    candidateFiles.keys.first()
                }
                val newText = workspace.readFile(project, activeName)
                val allContents = workspace.readAllProjectFiles(project)
                val validation = WebCodeValidator.validateProjectFiles(allContents)
                val previewBundle = workspace.buildPreviewHtmlWithSourceMap(project)
                val checkpoints = workspace.listCheckpoints(project)

                val verification = if (_uiState.value.targetPlatform != StudioTargetPlatform.RG35XXSP_NATIVE) {
                    runWebViewVerificationForBundle(project, previewBundle)
                } else null

                val statusMsg = when {
                    verification != null && verification.passed ->
                        "Applied ${candidateFiles.keys.joinToString(", ")} & verified in Preview (0 errors)!"
                    verification != null ->
                        "Applied code (checkpoint ${checkpoint.id}), but Preview reported ${verification.runtimeErrors.size} error(s)."
                    else ->
                        "Applied ${candidateFiles.keys.joinToString(", ")} (Static OK; native runtime untested on Android)."
                }

                _uiState.update {
                    it.copy(
                        files = files,
                        allProjectFiles = allContents,
                        activeFileName = activeName,
                        previousEditorText = backupText,
                        editorText = newText,
                        hasUnsavedChanges = false,
                        previewHtml = previewBundle.html,
                        previewLineMappings = previewBundle.lineMappings,
                        previewVerificationToken = previewBundle.verificationToken,
                        validationReport = validation,
                        lastVerification = verification,
                        checkpoints = checkpoints,
                        activePane = StudioPane.PREVIEW,
                        statusMessage = statusMsg
                    )
                }
            }
        }
    }

    fun rollbackToCheckpoint(checkpointId: String) {
        val project = _uiState.value.selectedProject ?: return
        viewModelScope.launch {
            val ok = workspace.rollbackToCheckpoint(project, checkpointId)
            if (ok) {
                val files = workspace.listProjectFiles(project)
                val activeName = _uiState.value.activeFileName.takeIf { f -> files.any { it.name == f } }
                    ?: files.firstOrNull()?.name ?: "index.html"
                val editorContent = workspace.readFile(project, activeName)
                val allContents = workspace.readAllProjectFiles(project)
                val validation = WebCodeValidator.validateProjectFiles(allContents)
                val bundle = workspace.buildPreviewHtmlWithSourceMap(project)
                consoleDeduplicator.clear()
                _uiState.update {
                    it.copy(
                        files = files,
                        allProjectFiles = allContents,
                        activeFileName = activeName,
                        editorText = editorContent,
                        previousEditorText = null,
                        hasUnsavedChanges = false,
                        previewHtml = bundle.html,
                        previewLineMappings = bundle.lineMappings,
                        previewVerificationToken = bundle.verificationToken,
                        previewNonce = it.previewNonce + 1,
                        debugLogs = emptyList(),
                        validationReport = validation,
                        statusMessage = "Rolled back project to checkpoint $checkpointId."
                    )
                }
            }
        }
    }

    fun undoLastAiApply() {
        val latestCheckpoint = _uiState.value.checkpoints.firstOrNull()
        if (latestCheckpoint != null) {
            rollbackToCheckpoint(latestCheckpoint.id)
            return
        }
        val prev = _uiState.value.previousEditorText ?: return
        _uiState.update {
            it.copy(
                editorText = prev,
                previousEditorText = null,
                hasUnsavedChanges = true,
                statusMessage = "Reverted last code replacement."
            )
        }
    }

    fun stopAiCodingAssistant() {
        activeRepairJob?.cancel()
        app.inferenceEngine.cancelActiveGeneration()
    }

    /**
     * Executes genuine local Gemma 4 E4B deliberate-bug repair scenarios using real WebView verification.
     */
    fun runGemmaSelfTestSuite() {
        if (_uiState.value.isRunningSelfTest || _uiState.value.isAiGenerating) return
        activeSelfTestJob?.cancel()
        activeSelfTestJob = viewModelScope.launch {
            if (!ensureLocalModelReady()) {
                _uiState.update {
                    it.copy(
                        isRunningSelfTest = false,
                        selfTestStatus = "No local Gemma 4 E4B model loaded.",
                        selfTestResults = listOf(
                            SelfTestScenarioResult(
                                name = "Model Prerequisite Check",
                                description = "Verify actual local Gemma 4 E4B model is loaded (no simulated AI).",
                                passed = false,
                                outcomeStatus = RepairOutcomeStatus.BLOCKED_OR_FAILED,
                                preErrorsCount = 0,
                                postErrorsCount = 0,
                                details = "Blocker: Import or download Gemma 4 E4B in Settings -> Model Manager first."
                            )
                        )
                    )
                }
                return@launch
            }

            val settings = app.settingsStore.settingsFlow.first()
            _uiState.update {
                it.copy(
                    isRunningSelfTest = true,
                    selfTestStatus = "Starting deliberate-bug suite with ${app.inferenceEngine.metrics.value.loadedModelName}...",
                    selfTestResults = emptyList()
                )
            }

            val runner = GemmaRepairSelfTestRunner(
                workspace = workspace,
                inferenceClient = LocalEngineStudioInferenceClient(app.inferenceEngine, app.settingsStore)
            )
            val results = runner.runDeliberateBugSuite(
                useCodingPreset = settings.codingPresetEnabled,
                previewVerifier = { proj, bundle -> runWebViewVerificationForBundle(proj, bundle) },
                onScenarioProgress = { msg -> _uiState.update { it.copy(selfTestStatus = msg) } }
            )

            // Restore selected project's preview cleanly after temp test projects finish
            _uiState.value.selectedProject?.let { openProject(it) }

            val passedCount = results.count { it.passed }
            _uiState.update {
                it.copy(
                    isRunningSelfTest = false,
                    selfTestStatus = "Completed: $passedCount / ${results.size} deliberate-bug scenario(s) verified fixed.",
                    selfTestResults = results
                )
            }
        }
    }

    fun cancelSelfTestSuite() {
        activeSelfTestJob?.cancel()
        app.inferenceEngine.cancelActiveGeneration()
        _uiState.update { it.copy(isRunningSelfTest = false, selfTestStatus = "Self-test cancelled.") }
    }

    fun exportErrorLogTextToUri(uri: Uri) {
        val project = _uiState.value.selectedProject ?: return
        viewModelScope.launch {
            val settings = app.settingsStore.settingsFlow.first()
            val allFiles = workspace.readAllProjectFiles(project)
            val validation = WebCodeValidator.validateProjectFiles(allFiles)
            val history = workspace.loadDebugHistory(project)
            val logText = ErrorLogFormatter.buildErrorLogText(
                projectName = project.name,
                targetPlatformLabel = _uiState.value.targetPlatform.label,
                logs = consoleDeduplicator.snapshot(),
                validationReport = validation,
                lastVerification = _uiState.value.lastVerification,
                history = history,
                includeSensitiveLogs = settings.includeSensitiveLogs
            )
            val res = app.backupManager.writeToUri(uri, logText)
            _uiState.update {
                it.copy(
                    statusMessage = if (res.isSuccess) "Exported error_log.txt for ${project.name}" else "Log export failed: ${res.exceptionOrNull()?.message}"
                )
            }
        }
    }

    fun exportStandaloneHtmlToUri(uri: Uri) {
        val project = _uiState.value.selectedProject ?: return
        viewModelScope.launch {
            if (_uiState.value.hasUnsavedChanges) {
                workspace.writeFile(project, _uiState.value.activeFileName, _uiState.value.editorText)
            }
            val bundled = workspace.buildPreviewHtml(project, injectDebugBridge = false)
            val res = app.backupManager.writeToUri(uri, bundled)
            _uiState.update {
                it.copy(
                    statusMessage = if (res.isSuccess) "Exported self-contained ${project.name}.html" else "Export failed: ${res.exceptionOrNull()?.message}"
                )
            }
        }
    }

    fun exportProjectZipToUri(uri: Uri) {
        val project = _uiState.value.selectedProject ?: return
        viewModelScope.launch {
            if (_uiState.value.hasUnsavedChanges) {
                workspace.writeFile(project, _uiState.value.activeFileName, _uiState.value.editorText)
            }
            val settings = app.settingsStore.settingsFlow.first()
            val zipBytes = workspace.exportProjectZipBytes(
                project = project,
                liveLogs = consoleDeduplicator.snapshot(),
                lastVerification = _uiState.value.lastVerification,
                includeSensitiveLogs = settings.includeSensitiveLogs
            )
            val res = app.backupManager.writeBytesToUri(uri, zipBytes)
            _uiState.update {
                it.copy(
                    statusMessage = if (res.isSuccess) "Exported ${project.name}.zip (source + logs/error_log.txt + repair_history.json)" else "ZIP export failed: ${res.exceptionOrNull()?.message}"
                )
            }
        }
    }

    fun dismissStatus() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    private suspend fun ensureLocalModelReady(): Boolean {
        val settings = app.settingsStore.settingsFlow.first()
        if (app.inferenceEngine.metrics.value.phase != EnginePhase.READY) {
            val path = app.modelManager.resolveModelPath(settings.activeModelId, settings.customModelPath)
            if (path != null) {
                val name = app.modelManager.installedModels.value
                    .firstOrNull { it.absolutePath == path }?.displayName ?: "Local Model"
                app.inferenceEngine.loadModel(path, name, settings.backendPref)
            }
        }
        if (app.inferenceEngine.metrics.value.phase != EnginePhase.READY) {
            _uiState.update {
                it.copy(
                    aiReply = "No local LiteRT-LM model loaded. Import or download Gemma 4 E4B in Settings -> Model Manager for offline coding & debugging assistance."
                )
            }
            return false
        }
        return true
    }

    private fun parseSmokeJson(
        raw: String?,
        expectedToken: String?,
        reportedToken: String?
    ): PreviewVerificationResult {
        if (raw.isNullOrBlank() || raw == "null") {
            return PreviewVerificationResult(
                readyState = "unreadable",
                bridgeTokenValid = expectedToken.isNullOrBlank(),
                passed = false
            )
        }
        val cleanJson = if (raw.startsWith("\"") && raw.endsWith("\"")) {
            JSONObject("{\"v\":$raw}").optString("v", raw)
        } else raw
        return runCatching {
            val obj = JSONObject(cleanJson)
            val payloadToken = obj.optString("token", "")
            val tokenValid = expectedToken.isNullOrBlank() ||
                (reportedToken == expectedToken && payloadToken == expectedToken)
            PreviewVerificationResult(
                readyState = obj.optString("readyState", "unknown"),
                domNodeCount = obj.optInt("domNodeCount", 0),
                canvasCount = obj.optInt("canvasCount", 0),
                nonZeroCanvasCount = obj.optInt("nonZeroCanvasCount", 0),
                context2dOk = obj.optBoolean("context2dOk", true),
                canvasPainted = obj.optBoolean("canvasPainted", true),
                frameTickOk = obj.optBoolean("frameTickOk", false),
                bridgeTokenValid = tokenValid,
                rafFrameCount = obj.optInt("rafFrameCount", 0),
                interactionCount = obj.optInt("interactionCount", 0),
                controlsTestedCount = obj.optInt("controlsTestedCount", 0),
                canvasPixelDelta = obj.optBoolean("canvasPixelDelta", false),
                domStateDelta = obj.optBoolean("domStateDelta", false),
                instantGameOver = obj.optBoolean("instantGameOver", false),
                durationMs = obj.optLong("durationMs", 0L)
            )
        }.getOrDefault(
            PreviewVerificationResult(
                readyState = "parse_error",
                bridgeTokenValid = expectedToken.isNullOrBlank(),
                passed = false
            )
        )
    }
}
