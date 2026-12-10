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

    fun verifyChecksum(model: InstalledModelInfo) {
        viewModelScope.launch {
            val prefix = app.modelManager.computeSha256Prefix(model.absolutePath)
            _uiState.update {
                it.copy(shaPreviewByFile = it.shaPreviewByFile + (model.fileName to prefix))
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
        viewModelScope.launch { app.settingsStore.updateBackend(b) }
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
                val sig = if (summary.checksumVerified) "checksum verified" else "no checksum"
                _uiState.update {
                    it.copy(
                        statusBanner = "Restored ${summary.importedMemories} memories, ${summary.importedLessons} lessons ($sig)."
                    )
                }
            }.onFailure { err ->
                _uiState.update { it.copy(statusBanner = "Restore failed: ${err.message}") }
            }
        }
    }

    fun dismissBanner() {
        _uiState.update { it.copy(statusBanner = null) }
    }
}
