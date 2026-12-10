package com.example.ui.settings

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.PocketPalApplication
import com.example.ai.CatalogModel
import com.example.ai.InstalledModelInfo
import com.example.data.prefs.AppSettings
import com.example.data.prefs.CompanionPersonality
import com.example.data.prefs.InferenceBackendPref
import com.example.data.prefs.InternetMode
import com.example.data.prefs.LearningMode
import com.example.data.prefs.ThemeMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SettingsUiState(
    val statusBanner: String? = null,
    val shaPreviewByFile: Map<String, String> = emptyMap(),
    val checksumStatusByFile: Map<String, String> = emptyMap(),
    val lastCrashSummary: String? = null,
    val parentalUnlocked: Boolean = false
)

class SettingsAndModelsViewModel(private val app: PocketPalApplication) : ViewModel() {

    val settings: StateFlow<AppSettings> = app.settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())

    val installedModels = app.modelManager.installedModels
    val downloadState = app.modelManager.downloadState
    val engineMetrics = app.inferenceEngine.metrics
    val catalog: List<CatalogModel> = app.modelManager.catalog

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    fun refreshDiagnostics() {
        app.inferenceEngine.refreshSystemMemory()
        app.modelManager.refreshInstalledModels()
        _uiState.update { it.copy(lastCrashSummary = app.diagnosticLogger.readCrashSummary()) }
    }

    fun availableStorageGb(): Float {
        return app.modelManager.getAvailableStorageBytes() / (1024f * 1024f * 1024f)
    }

    fun importModelUri(uri: Uri) {
        viewModelScope.launch {
            val res = app.modelManager.importModelFromUri(uri)
            res.onSuccess { info ->
                app.settingsStore.updateActiveModel(info.id, info.absolutePath)
                _uiState.update { it.copy(statusBanner = "Imported ${info.fileName} (${info.sizeBytes / (1024 * 1024)} MB).") }
            }.onFailure { err ->
                _uiState.update { it.copy(statusBanner = "Import failed: ${err.message}") }
            }
        }
    }

    fun downloadModel(model: CatalogModel) {
        viewModelScope.launch {
            val res = app.modelManager.downloadCatalogModel(model)
            res.onSuccess { info ->
                app.settingsStore.updateActiveModel(info.id, info.absolutePath)
                _uiState.update { it.copy(statusBanner = "Downloaded ${info.displayName}!") }
            }.onFailure { err ->
                _uiState.update { it.copy(statusBanner = err.message ?: "Download interrupted.") }
            }
        }
    }

    fun cancelDownload() {
        app.modelManager.cancelDownload()
    }

    fun loadModel(model: InstalledModelInfo) {
        viewModelScope.launch {
            val currentSettings = settings.value
            app.settingsStore.updateActiveModel(model.id, model.absolutePath)
            val res = app.inferenceEngine.loadModel(model.absolutePath, model.displayName, currentSettings.backendPref)
            res.onSuccess {
                _uiState.update { it.copy(statusBanner = "Loaded ${model.displayName} (${app.inferenceEngine.metrics.value.activeBackend}).") }
            }.onFailure { err ->
                _uiState.update { it.copy(statusBanner = "Load failed: ${err.message}") }
            }
        }
    }

    fun unloadModel() {
        viewModelScope.launch {
            app.inferenceEngine.unloadModel()
            _uiState.update { it.copy(statusBanner = "Model unloaded from memory.") }
        }
    }

    fun deleteModel(model: InstalledModelInfo) {
        viewModelScope.launch {
            if (app.inferenceEngine.metrics.value.loadedModelPath == model.absolutePath) {
                app.inferenceEngine.unloadModel()
            }
            app.modelManager.deleteModel(model.fileName)
            _uiState.update { it.copy(statusBanner = "Deleted ${model.fileName}. Memories & chats remain intact.") }
        }
    }

    fun verifyChecksum(model: InstalledModelInfo, expectedSha256: String? = null) {
        viewModelScope.launch {
            val result = app.modelManager.verifyModelIntegrity(model.absolutePath, expectedSha256)
            _uiState.update {
                it.copy(
                    shaPreviewByFile = it.shaPreviewByFile + (model.fileName to result.sha256Full.take(16)),
                    checksumStatusByFile = it.checksumStatusByFile + (model.fileName to result.message),
                    statusBanner = "${model.displayName}: ${result.message}"
                )
            }
        }
    }

    fun updateCompanionName(name: String) {
        viewModelScope.launch { app.settingsStore.updateCompanionName(name) }
    }

    fun updatePersonality(p: CompanionPersonality) {
        viewModelScope.launch { app.settingsStore.updatePersonality(p) }
    }

    fun updateBackend(b: InferenceBackendPref) {
        viewModelScope.launch {
            app.settingsStore.updateBackend(b)
            val current = app.inferenceEngine.metrics.value
            val loadedPath = current.loadedModelPath
            if (loadedPath != null && current.loadedBackendPref != b) {
                _uiState.update { it.copy(statusBanner = "Switching backend to ${b.label}...") }
                val res = app.inferenceEngine.loadModel(loadedPath, current.loadedModelName, b)
                res.onSuccess {
                    _uiState.update {
                        it.copy(statusBanner = "Reloaded ${current.loadedModelName} on ${app.inferenceEngine.metrics.value.activeBackend}.")
                    }
                }.onFailure { err ->
                    _uiState.update { it.copy(statusBanner = "Backend switch failed: ${err.message}") }
                }
            } else {
                _uiState.update { it.copy(statusBanner = "Inference backend preference set to ${b.label}.") }
            }
        }
    }

    fun updateSampler(temp: Float, topK: Int, topP: Float, maxCtx: Int) {
        viewModelScope.launch { app.settingsStore.updateSampler(temp, topK, topP, maxCtx) }
    }

    fun updateCodingPreset(enabled: Boolean, temp: Float, topK: Int, topP: Float) {
        viewModelScope.launch { app.settingsStore.updateCodingPreset(enabled, temp, topK, topP) }
    }

    fun updateLearningMode(mode: LearningMode) {
        viewModelScope.launch { app.settingsStore.updateLearningMode(mode) }
    }

    fun updateThemeMode(mode: ThemeMode) {
        viewModelScope.launch { app.settingsStore.updateThemeMode(mode) }
    }

    fun unlockParentalPin(pin: String): Boolean {
        val ok = app.settingsStore.verifyParentalPin(pin, settings.value.parentalPinHash)
        _uiState.update {
            it.copy(
                parentalUnlocked = ok,
                statusBanner = if (ok) "Parental settings unlocked." else "Incorrect PIN."
            )
        }
        return ok
    }

    fun setParentalPin(newPin: String) {
        viewModelScope.launch {
            app.settingsStore.setParentalPin(newPin)
            _uiState.update {
                it.copy(
                    parentalUnlocked = newPin.isBlank(),
                    statusBanner = if (newPin.isBlank()) "Parental PIN cleared." else "Parental PIN updated."
                )
            }
        }
    }

    fun updateInternetMode(mode: InternetMode) {
        viewModelScope.launch {
            app.settingsStore.updateInternetMode(mode)
            _uiState.update { it.copy(statusBanner = "Internet mode set to ${mode.label}.") }
        }
    }

    fun updateSafeSearch(enabled: Boolean) {
        viewModelScope.launch { app.settingsStore.updateSafeSearch(enabled) }
    }

    fun exportFullBackupJsonToUri(uri: Uri) {
        viewModelScope.launch {
            val json = app.backupManager.exportFullBackupJson()
            val res = app.backupManager.writeToUri(uri, json)
            _uiState.update {
                it.copy(
                    statusBanner = if (res.isSuccess) "Full JSON backup exported with SHA-256 integrity checksum." else "Export failed: ${res.exceptionOrNull()?.message}"
                )
            }
        }
    }

    fun exportMemoriesMarkdownToUri(uri: Uri) {
        viewModelScope.launch {
            val md = app.backupManager.exportMemoriesMarkdown()
            val res = app.backupManager.writeToUri(uri, md)
            _uiState.update {
                it.copy(
                    statusBanner = if (res.isSuccess) "Exported readable Markdown memory archive." else "Export failed: ${res.exceptionOrNull()?.message}"
                )
            }
        }
    }

    fun importBackupJsonFromUri(uri: Uri) {
        viewModelScope.launch {
            val res = app.backupManager.importBackupFromUri(uri)
            res.onSuccess { summary ->
                _uiState.update {
                    it.copy(
                        statusBanner = "Checksum verified: restored ${summary.importedMemories} memories, " +
                            "${summary.importedLessons} lessons, ${summary.importedConversations} chats, " +
                            "${summary.importedProjects} projects."
                    )
                }
            }.onFailure { err ->
                _uiState.update { it.copy(statusBanner = "Restore rejected: ${err.message}") }
            }
        }
    }

    fun exportDiagnosticsToUri(uri: Uri) {
        viewModelScope.launch {
            val m = app.inferenceEngine.metrics.value
            val summary = "Version=${com.example.BuildConfig.VERSION_NAME}, Phase=${m.phase}, Model=${m.loadedModelName}, Backend=${m.activeBackend}, Window=${m.contextWindowTokens}, Prefill=${m.lastPrefillTokens}, Decode=${m.lastDecodeTokens}, Telemetry=${m.telemetrySource}"
            val report = app.diagnosticLogger.exportReport(summary)
            val res = app.backupManager.writeToUri(uri, report)
            _uiState.update {
                it.copy(
                    statusBanner = if (res.isSuccess) "Exported crash-resilient diagnostic log." else "Export failed: ${res.exceptionOrNull()?.message}"
                )
            }
        }
    }

    fun dismissCrashReport() {
        app.diagnosticLogger.clearCrashSummary()
        _uiState.update { it.copy(lastCrashSummary = null) }
    }

    fun dismissBanner() {
        _uiState.update { it.copy(statusBanner = null) }
    }
}
