package com.example.ui.studio

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.PocketPalApplication
import com.example.ai.EnginePhase
import com.example.data.db.CodingProjectEntity
import com.example.data.prefs.AppSettings
import com.example.studio.ProjectFileItem
import com.example.studio.ProjectTemplate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    val debugLogs: List<DebugLogEntry> = emptyList(),
    val severityFilter: ConsoleSeverity? = null,
    val aiPrompt: String = "",
    val aiReply: String = "",
    val aiExtractedCode: String? = null,
    val isAiGenerating: Boolean = false,
    val statusMessage: String? = null
)

class StudioViewModel(private val app: PocketPalApplication) : ViewModel() {

    private val workspace = app.projectWorkspaceManager
    private val settingsFlow = app.settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppSettings())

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
            val targetFile = files.firstOrNull { it.name == "game.js" }?.name
                ?: files.firstOrNull()?.name
                ?: "index.html"
            val text = workspace.readFile(project, targetFile)
            val preview = workspace.buildPreviewHtml(project)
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
                    debugLogs = emptyList()
                )
            }
        }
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

    fun askAiCodingAssistant(customTask: String? = null) {
        val project = _uiState.value.selectedProject ?: return
        val task = (customTask ?: _uiState.value.aiPrompt).trim()
        if (task.isEmpty() || _uiState.value.isAiGenerating) return

        viewModelScope.launch {
            val settings = settingsFlow.value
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

            val systemPrompt = buildString {
                appendLine("You are PocketPal Coding & HTML5 Game Studio Assistant.")
                appendLine("Be practical, clear, and accurate for a young game developer on Android.")
                appendLine("When returning updated file code, put the complete updated file inside one markdown ``` code block.")
                if (retrieved.formattedBlock.isNotBlank()) {
                    appendLine()
                    appendLine(retrieved.formattedBlock)
                }
            }

            val currentFileSnippet = _uiState.value.editorText.take(3600)
            val fullPrompt = buildString {
                appendLine("Project: ${project.name} | Active file: ${_uiState.value.activeFileName}")
                appendLine("Task: $task")
                if (errorsText.isNotBlank()) {
                    appendLine("\nRecent WebView Console Errors/Warnings:\n$errorsText")
                }
                appendLine("\nCurrent file contents:\n```\n$currentFileSnippet\n```")
            }

            _uiState.update {
                it.copy(isAiGenerating = true, aiReply = "", aiExtractedCode = null, activePane = StudioPane.AI_DEBUG)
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
            val codeMatch = Regex("```[a-zA-Z0-9_-]*\\n?([\\s\\S]*?)```").find(finalText)
            val extracted = codeMatch?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

            _uiState.update {
                it.copy(
                    isAiGenerating = false,
                    aiReply = finalText,
                    aiExtractedCode = extracted
                )
            }
        }
    }

    fun applyAiExtractedCode() {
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
                    statusMessage = if (res.isSuccess) "Exported ${project.name}.html" else "Export failed: ${res.exceptionOrNull()?.message}"
                )
            }
        }
    }

    fun dismissStatus() {
        _uiState.update { it.copy(statusMessage = null) }
    }
}
