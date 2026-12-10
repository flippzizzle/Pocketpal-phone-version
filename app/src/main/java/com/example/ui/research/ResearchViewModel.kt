package com.example.ui.research

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.PocketPalApplication
import com.example.ai.EnginePhase
import com.example.data.db.MemoryCategory
import com.example.data.db.MemorySourceType
import com.example.data.db.VerificationStatus
import com.example.data.prefs.AppSettings
import com.example.data.prefs.InternetMode
import com.example.research.WebCitation
import com.example.research.WebResearchResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ResearchUiState(
    val topic: String = "",
    val isSearching: Boolean = false,
    val isSummarizing: Boolean = false,
    val citations: List<WebCitation> = emptyList(),
    val summary: String = "",
    val statusMessage: String? = null,
    val needsOneTimePermission: Boolean = false
)

class ResearchViewModel(private val app: PocketPalApplication) : ViewModel() {

    private val settingsFlow = app.settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())

    private val _uiState = MutableStateFlow(ResearchUiState())
    val uiState: StateFlow<ResearchUiState> = _uiState.asStateFlow()

    private var activeJob: Job? = null

    fun updateTopic(topic: String) {
        _uiState.update { it.copy(topic = topic) }
    }

    fun startResearch(grantPermissionOnce: Boolean = false) {
        val topic = _uiState.value.topic.trim()
        if (topic.isEmpty()) return

        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            val settings = app.settingsStore.settingsFlow.first()
            _uiState.update {
                it.copy(
                    isSearching = true,
                    isSummarizing = false,
                    citations = emptyList(),
                    summary = "",
                    statusMessage = null,
                    needsOneTimePermission = false
                )
            }

            when (val res = app.webResearchService.search(
                rawQuery = topic,
                internetMode = settings.internetMode,
                explicitPermissionGranted = grantPermissionOnce || settings.internetMode == InternetMode.AUTOMATIC
            )) {
                is WebResearchResult.BlockedOffline -> {
                    _uiState.update {
                        it.copy(
                            isSearching = false,
                            statusMessage = "Internet access is set to Offline Only. Enable Ask First or Automatic in Settings to research online."
                        )
                    }
                }
                is WebResearchResult.NeedsPermission -> {
                    _uiState.update {
                        it.copy(
                            isSearching = false,
                            needsOneTimePermission = true,
                            statusMessage = "Ask First mode is active. Tap 'Allow Once' to look up '$topic' on Wikimedia/Open-Meteo."
                        )
                    }
                }
                is WebResearchResult.NoNetwork -> {
                    _uiState.update { it.copy(isSearching = false, statusMessage = res.message) }
                }
                is WebResearchResult.Failure -> {
                    _uiState.update { it.copy(isSearching = false, statusMessage = res.error) }
                }
                is WebResearchResult.Success -> {
                    _uiState.update { it.copy(isSearching = false, citations = res.citations) }
                    summarizeWithLocalModelIfReady(topic, res.formattedReferenceBlock, settings)
                }
            }
        }
    }

    private suspend fun summarizeWithLocalModelIfReady(
        topic: String,
        referenceBlock: String,
        settings: AppSettings
    ) {
        if (app.inferenceEngine.metrics.value.phase != EnginePhase.READY) {
            _uiState.update {
                it.copy(
                    summary = "Sources retrieved below. (Load Gemma 4 E4B in Model Manager to generate an offline study summary.)"
                )
            }
            return
        }

        _uiState.update { it.copy(isSummarizing = true) }
        val sys = "Summarize the verified external snippets into clear, kid-friendly study bullets. Do not invent facts beyond the snippets."
        val prompt = "Topic: $topic\n\n$referenceBlock"
        val res = app.inferenceEngine.generateStreaming(
            systemInstruction = sys,
            historyMessages = emptyList(),
            userPrompt = prompt,
            settings = settings,
            onChunk = { partial -> _uiState.update { it.copy(summary = partial) } }
        )
        _uiState.update {
            it.copy(
                isSummarizing = false,
                summary = res.text.ifBlank { res.error ?: "" }
            )
        }
    }

    fun cancelResearch() {
        activeJob?.cancel()
        app.inferenceEngine.cancelActiveGeneration()
        _uiState.update { it.copy(isSearching = false, isSummarizing = false, statusMessage = "Research cancelled.") }
    }

    fun saveCitationToMemory(citation: WebCitation) {
        viewModelScope.launch {
            app.memoryRepository.saveMemory(
                title = citation.title,
                content = citation.snippet,
                category = MemoryCategory.RESEARCH_FINDING,
                tags = "research, ${citation.provider.lowercase()}",
                sourceType = MemorySourceType.VERIFIED_EXTERNAL,
                verificationStatus = VerificationStatus.EXTERNAL_CITED,
                citationUrl = citation.url,
                importance = 4
            )
            _uiState.update { it.copy(statusMessage = "Saved '${citation.title}' to Permanent Memory for offline retrieval!") }
        }
    }

    fun saveSummaryToMemory() {
        val st = _uiState.value
        if (st.summary.isBlank()) return
        viewModelScope.launch {
            val topUrl = st.citations.firstOrNull()?.url ?: ""
            app.memoryRepository.saveMemory(
                title = "Study Notes: ${st.topic}",
                content = st.summary,
                category = MemoryCategory.RESEARCH_FINDING,
                tags = "study, ${st.topic.lowercase()}",
                sourceType = MemorySourceType.VERIFIED_EXTERNAL,
                verificationStatus = VerificationStatus.EXTERNAL_CITED,
                citationUrl = topUrl,
                importance = 4
            )
            _uiState.update { it.copy(statusMessage = "Saved study summary for '${st.topic}' to Permanent Memory!") }
        }
    }
}
