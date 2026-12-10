package com.example.ui.studio

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.PocketPalApplication
import com.example.ai.EnginePhase
import com.example.data.db.CodingProjectEntity
import com.example.data.prefs.AppSettings
import com.example.studio.CodeBundleExtractor
import com.example.studio.ExtractedCodeBundle
import com.example.studio.ProjectFileItem
import com.example.studio.ProjectTemplate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class ConsoleSeverity { LOG, WARN, ERROR }

data class DebugLogEntry(
    val id: Long,
    val severity: ConsoleSeverity,
    val message: String,
    val source: String = "",
    val timestamp: String
)

enum class StudioPane { CODE, PREVIEW, AI_DEBUG }

enum class StudioTargetPlatform(val label: String) {
    HTML5_TOUCH("HTML5 Procedural + Touch"),
    RG35XXSP_HTML5("RG35XXSP HTML5 (640x480)"),
    RG35XXSP_NATIVE("RG35XXSP Native (launch.sh)")
}

data class StudioUiState(
    val selectedProject: CodingProjectEntity? = null,
    val files: List<ProjectFileItem> = emptyList(),
    val activeFileName: String = "index.html",
    val editorText: String = "",
    val previousEditorText: String? = null, // for single-tap undo after AI apply
    val hasUnsavedChanges: Boolean = false,
    val previewHtml: String = "",
    val previewNonce: Int = 0,
    val activePane: StudioPane = StudioPane.CODE,
    val targetPlatform: StudioTargetPlatform = StudioTargetPlatform.HTML5_TOUCH,
    val rg35xxspPadEnabled: Boolean = false,
    val debugLogs: List<DebugLogEntry> = emptyList(),
    val severityFilter: ConsoleSeverity? = null,
    val aiPrompt: String = "",
    val aiReply: String = "",
    val aiExtractedCode: String? = null,
    val aiExtractedBundle: ExtractedCodeBundle? = null,
    val isAiGenerating: Boolean = false,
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

    private var logCounter = 0L

    init {
        viewModelScope.launch {
            workspace.ensureStarterProjectIfEmpty()
            projects.collect { list ->
                val current = _uiState.value.selectedProject
                if (current == null && list.isNotEmpty()) {
                    openProject(list.first())
                } else if (current != null) {
                    val refreshed = list.firstOrNull { it.id == current.id }
                    if (refreshed == null) {
                        list.firstOrNull()?.let { openProject(it) } ?: _uiState.update {
                            it.copy(selectedProject = null, files = emptyList(), editorText = "")
                        }
                    }
                }
            }
        }
    }

    fun openProject(project: CodingProjectEntity) {
        viewModelScope.launch {
            val files = workspace.listProjectFiles(project)
            val targetFile = files.firstOrNull { it.name == "main.py" }?.name
                ?: files.firstOrNull { it.name == "game.js" }?.name
                ?: files.firstOrNull()?.name
                ?: "index.html"
            val text = workspace.readFile(project, targetFile)
            val preview = workspace.buildPreviewHtml(project)
            val inferredPlatform = inferTargetPlatform(project, files)
            _uiState.update {
                it.copy(
                    selectedProject = project,
                    files = files,
                    activeFileName = targetFile,
                    editorText = text,
                    previousEditorText = null,
                    hasUnsavedChanges = false,
                    previewHtml = preview,
                    previewNonce = it.previewNonce + 1,
                    targetPlatform = inferredPlatform,
                    rg35xxspPadEnabled = inferredPlatform == StudioTargetPlatform.RG35XXSP_HTML5 && !text.contains("data-key="),
                    debugLogs = emptyList()
                )
            }
        }
    }

    private fun inferTargetPlatform(project: CodingProjectEntity, files: List<ProjectFileItem>): StudioTargetPlatform {
        val hasWeb = files.any { it.name == "index.html" }
        val hasNative = files.any { it.name == "launch.sh" || it.name.endsWith(".py") || it.name.endsWith(".c") }
        return when {
            !hasWeb && (hasNative || project.templateType.contains("NATIVE")) -> StudioTargetPlatform.RG35XXSP_NATIVE
            project.templateType.contains("RG35XXSP") -> StudioTargetPlatform.RG35XXSP_HTML5
            else -> StudioTargetPlatform.HTML5_TOUCH
        }
    }

    fun setTargetPlatform(platform: StudioTargetPlatform) {
        _uiState.update { it.copy(targetPlatform = platform) }
    }

    fun toggleRg35xxspPad() {
        _uiState.update { it.copy(rg35xxspPadEnabled = !it.rg35xxspPadEnabled) }
    }

    fun selectFile(fileName: String) {
        val project = _uiState.value.selectedProject ?: return
        viewModelScope.launch {
            // Auto-save current file before switching
            if (_uiState.value.hasUnsavedChanges) {
                workspace.writeFile(project, _uiState.value.activeFileName, _uiState.value.editorText)
            }
            val text = workspace.readFile(project, fileName)
            val files = workspace.listProjectFiles(project)
            _uiState.update {
                it.copy(
                    files = files,
                    activeFileName = fileName,
                    editorText = text,
                    hasUnsavedChanges = false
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
            val html = workspace.buildPreviewHtml(project)
            _uiState.update {
                it.copy(
                    files = files,
                    hasUnsavedChanges = false,
                    previewHtml = html,
                    previewNonce = it.previewNonce + 1,
                    debugLogs = if (switchToPreview) emptyList() else it.debugLogs,
                    activePane = if (switchToPreview) StudioPane.PREVIEW else it.activePane,
                    statusMessage = "Saved $fileName"
                )
            }
        }
    }

    fun createProject(name: String, description: String, template: ProjectTemplate) {
        viewModelScope.launch {
            val created = workspace.createProject(name, description, template)
            openProject(created)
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
        if (clean.isEmpty() || clean.contains("..") || clean.contains("/")) return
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

    fun appendDebugLog(severity: ConsoleSeverity, message: String, source: String = "") {
        val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        val entry = DebugLogEntry(
            id = ++logCounter,
            severity = severity,
            message = message,
            source = source,
            timestamp = stamp
        )
        _uiState.update {
            it.copy(debugLogs = (it.debugLogs + entry).takeLast(120))
        }
    }

    fun clearDebugLogs() {
        _uiState.update { it.copy(debugLogs = emptyList()) }
    }

    fun setSeverityFilter(filter: ConsoleSeverity?) {
        _uiState.update { it.copy(severityFilter = filter) }
    }

    fun updateAiPrompt(prompt: String) {
        _uiState.update { it.copy(aiPrompt = prompt) }
    }

    fun receiveExternalCodeSnippet(code: String) {
        val clean = code.trim()
        val targetFile = when {
            clean.contains("<!DOCTYPE", ignoreCase = true) || clean.contains("<html", ignoreCase = true) -> "index.html"
            clean.contains("{") && !clean.contains("function") && clean.contains(":") && !clean.contains("const ") -> "style.css"
            else -> _uiState.value.activeFileName
        }
        val project = _uiState.value.selectedProject ?: return
        viewModelScope.launch {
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
        viewModelScope.launch {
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
                val files = workspace.listProjectFiles(created)
                val entry = files.firstOrNull { it.name == "main.py" }?.name
                    ?: files.firstOrNull { it.name == "game.js" }?.name
                    ?: files.firstOrNull()?.name
                    ?: "index.html"
                val text = workspace.readFile(created, entry)
                val html = workspace.buildPreviewHtml(created)
                val platform = inferTargetPlatform(created, files)
                _uiState.update {
                    it.copy(
                        selectedProject = created,
                        files = files,
                        activeFileName = entry,
                        editorText = text,
                        previousEditorText = null,
                        hasUnsavedChanges = false,
                        previewHtml = html,
                        previewNonce = it.previewNonce + 1,
                        targetPlatform = platform,
                        debugLogs = emptyList(),
                        activePane = StudioPane.PREVIEW,
                        statusMessage = "Created '${created.name}' (${bundle.files.keys.joinToString(", ")})!"
                    )
                }
            } else {
                val firstCode = bundle.files.values.firstOrNull() ?: return@launch
                receiveExternalCodeSnippet(firstCode)
            }
        }
    }

    fun askAiCodingAssistant(customTask: String? = null) {
        val project = _uiState.value.selectedProject ?: return
        val task = (customTask ?: _uiState.value.aiPrompt).trim()
        if (task.isEmpty() || _uiState.value.isAiGenerating) return

        viewModelScope.launch {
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
                return@launch
            }

            val errorsText = _uiState.value.debugLogs
                .filter { it.severity != ConsoleSeverity.LOG }
                .takeLast(8)
                .joinToString("\n") { "[${it.severity}] ${it.message} ${it.source}" }

            val retrieved = app.memoryRetriever.retrieveForQuery(
                query = "coding html game ${project.name} $task",
                maxResults = 4,
                maxCharsBudget = 1000
            )

            val targetPlatform = _uiState.value.targetPlatform
            val systemPrompt = buildString {
                appendLine("You are PocketPal Coding & Game Studio Assistant running locally on Android.")
                appendLine("NEVER say you cannot build, create, or test games or apps. Never rely on external URLs, CDNs, or external image files.")
                when (targetPlatform) {
                    StudioTargetPlatform.HTML5_TOUCH -> {
                        appendLine("Target: Self-contained HTML5 game (single-file exportable). Generate procedural maps (BSP/cellular-automata/noise) and procedural Canvas pixel/vector graphics + WebAudio SFX. Use `touch-action: none` and `pointerdown`/`pointermove`/`pointerup`.")
                    }
                    StudioTargetPlatform.RG35XXSP_HTML5 -> {
                        appendLine("Target: Anbernic RG35XXSP 640x480 (4:3) self-contained HTML5 game. Generate procedural maps and Canvas pixel/tile art + WebAudio SFX with zero external assets. Bind Arrow keys, KeyZ/KeyX/KeyA/KeyS (A/B/Y/X), Enter (Start), Shift (Select), `navigator.getGamepads()`, AND touch buttons (`pointerdown`).")
                    }
                    StudioTargetPlatform.RG35XXSP_NATIVE -> {
                        appendLine("Target: Standalone Native Anbernic RG35XXSP Linux app (Allwinner H700 ARM64, 1GB RAM, 640x480 4:3, muOS/Knulli/Stock OS). Output `launch.sh` (`#!/bin/sh` launching `python3`) and `main.py` (Pygame 640x480, 60fps, procedural maps & procedural surface pixel art, `pygame.joystick` D-pad/ABXY/Start/Select + keyboard fallback).")
                    }
                }
                appendLine("Label each updated file clearly before its ``` code block (e.g., index.html, style.css, game.js or launch.sh, main.py) so the user can apply all files in one tap.")
                if (retrieved.formattedBlock.isNotBlank()) {
                    appendLine()
                    appendLine(retrieved.formattedBlock)
                }
            }

            // Include all core files so AI can see HTML/CSS/JS together
            val fileSummaries = buildString {
                for (f in _uiState.value.files.take(4)) {
                    val content = if (f.name == _uiState.value.activeFileName) {
                        _uiState.value.editorText
                    } else {
                        workspace.readFile(project, f.name)
                    }
                    appendLine("--- ${f.name} ---")
                    appendLine("```")
                    appendLine(content.take(2200))
                    appendLine("```")
                }
            }

            val fullPrompt = buildString {
                appendLine("Project: ${project.name} | Active file: ${_uiState.value.activeFileName}")
                appendLine("Task: $task")
                if (errorsText.isNotBlank()) {
                    appendLine("\nRecent WebView Console Errors/Warnings:\n$errorsText")
                }
                appendLine("\nProject Files:\n$fileSummaries")
            }

            _uiState.update {
                it.copy(
                    isAiGenerating = true,
                    aiReply = "",
                    aiExtractedCode = null,
                    aiExtractedBundle = null,
                    activePane = StudioPane.AI_DEBUG
                )
            }

            val result = app.inferenceEngine.generateStreaming(
                systemInstruction = systemPrompt,
                historyMessages = emptyList(),
                userPrompt = fullPrompt,
                settings = settings,
                onChunk = { partial ->
                    _uiState.update { it.copy(aiReply = partial) }
                }
            )

            val finalText = result.text.ifBlank { result.error ?: "(Stopped)" }
            val bundle = CodeBundleExtractor.extract(finalText)
            val singleCode = bundle?.files?.get(_uiState.value.activeFileName)
                ?: bundle?.files?.values?.firstOrNull()

            _uiState.update {
                it.copy(
                    isAiGenerating = false,
                    aiReply = finalText,
                    aiExtractedCode = singleCode,
                    aiExtractedBundle = bundle
                )
            }
        }
    }

    fun applyAiExtractedCode() {
        val project = _uiState.value.selectedProject ?: return
        val bundle = _uiState.value.aiExtractedBundle
        if (bundle != null && bundle.files.size > 1) {
            viewModelScope.launch {
                val activeBackup = _uiState.value.editorText
                workspace.writeMultipleFiles(project, bundle.files)
                val files = workspace.listProjectFiles(project)
                val activeName = if (_uiState.value.activeFileName in bundle.files) {
                    _uiState.value.activeFileName
                } else {
                    bundle.files.keys.first()
                }
                val newText = workspace.readFile(project, activeName)
                val html = workspace.buildPreviewHtml(project)
                _uiState.update {
                    it.copy(
                        files = files,
                        activeFileName = activeName,
                        previousEditorText = activeBackup,
                        editorText = newText,
                        hasUnsavedChanges = false,
                        previewHtml = html,
                        previewNonce = it.previewNonce + 1,
                        debugLogs = emptyList(),
                        activePane = StudioPane.PREVIEW,
                        statusMessage = "Updated ${bundle.files.keys.joinToString(", ")} and launched Preview!"
                    )
                }
            }
            return
        }

        val code = _uiState.value.aiExtractedCode ?: return
        _uiState.update {
            it.copy(
                previousEditorText = it.editorText,
                editorText = code,
                hasUnsavedChanges = true,
                activePane = StudioPane.CODE,
                statusMessage = "Applied AI code to ${it.activeFileName}. Tap Preview to test!"
            )
        }
    }

    fun undoLastAiApply() {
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
        app.inferenceEngine.cancelActiveGeneration()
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
            val zipBytes = workspace.exportProjectZipBytes(project)
            val res = app.backupManager.writeBytesToUri(uri, zipBytes)
            _uiState.update {
                it.copy(
                    statusMessage = if (res.isSuccess) "Exported ${project.name}.zip bundle (LF line endings preserved for RG35XXSP)" else "ZIP export failed: ${res.exceptionOrNull()?.message}"
                )
            }
        }
    }

    fun dismissStatus() {
        _uiState.update { it.copy(statusMessage = null) }
    }
}
