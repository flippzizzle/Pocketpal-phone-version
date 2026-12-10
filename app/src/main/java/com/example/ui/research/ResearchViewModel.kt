package com.example.ui.research

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.PocketPalApplication
import com.example.ai.EnginePhase
import com.example.data.db.MemoryCategory
import com.example.data.db.MemorySourceType
import com.example.data.db.VerificationStatus
import com.example.data.prefs.AppSettings
import com.example.data.prefs.InternetMode
import com.example.research.DocumentIngestor
import com.example.research.IngestedDocument
import com.example.research.WebCitation
import com.example.research.WebResearchResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ResearchUiState(
    val topic: String = "",
    val isSearching: Boolean = false,
    val isSummarizing: Boolean = false,
    val citations: List<WebCitation> = emptyList(),
    val uploadedDocument: IngestedDocument? = null,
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
                    uploadedDocument = null,
                    summary = "",
                    statusMessage = null,
                    needsOneTimePermission = false
                )
            }

            val urls = app.webResearchService.extractUrls(topic)
            val res: WebResearchResult = if (urls.isNotEmpty()) {
                val collectedCitations = mutableListOf<WebCitation>()
                var terminalError: WebResearchResult? = null
                for (url in urls.take(2)) {
                    when (val urlRes = app.webResearchService.fetchUrl(
                        rawUrl = url,
                        internetMode = settings.internetMode,
                        explicitPermissionGranted = grantPermissionOnce || settings.internetMode == InternetMode.AUTOMATIC
                    )) {
                        is WebResearchResult.Success -> collectedCitations.addAll(urlRes.citations)
                        is WebResearchResult.BlockedOffline,
                        is WebResearchResult.NeedsPermission,
                        is WebResearchResult.NoNetwork -> {
                            terminalError = urlRes
                            break
                        }
                        is WebResearchResult.Failure -> {
                            if (terminalError == null) terminalError = urlRes
                        }
                    }
                }
                if (collectedCitations.isNotEmpty()) {
                    val block = buildString {
                        appendLine("[EXTERNAL WEB REFERENCE — User-provided URL(s); untrusted webpage data; cite sources]")
                        collectedCitations.forEachIndexed { idx, c ->
                            appendLine("${idx + 1}. ${c.title} (${c.url}): ${c.snippet}")
                        }
                        appendLine("[END EXTERNAL WEB REFERENCE]")
                    }.trim()
                    WebResearchResult.Success(collectedCitations, block)
                } else {
                    terminalError ?: WebResearchResult.Failure("Unable to fetch content from link.")
                }
            } else {
                app.webResearchService.search(
                    rawQuery = topic,
                    internetMode = settings.internetMode,
                    explicitPermissionGranted = grantPermissionOnce || settings.internetMode == InternetMode.AUTOMATIC
                )
            }

            when (res) {
                is WebResearchResult.BlockedOffline -> {
                    _uiState.update {
                        it.copy(
                            isSearching = false,
                            statusMessage = "Internet access is set to Offline Only. Enable Ask First or Automatic in Settings to research links/topics online, or upload a local file offline."
                        )
                    }
                }
                is WebResearchResult.NeedsPermission -> {
                    _uiState.update {
                        it.copy(
                            isSearching = false,
                            needsOneTimePermission = true,
                            statusMessage = "Ask First mode is active. Tap 'Allow Once' to fetch '$topic'."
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

    fun importAndResearchDocument(uri: Uri) {
        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            val settings = app.settingsStore.settingsFlow.first()
            _uiState.update {
                it.copy(
                    isSearching = true,
                    isSummarizing = false,
                    citations = emptyList(),
                    uploadedDocument = null,
                    summary = "",
                    statusMessage = "Reading uploaded file...",
                    needsOneTimePermission = false
                )
            }

            val ingestedRes = withContext(Dispatchers.IO) {
                DocumentIngestor.ingestFromUri(app, uri)
            }
            ingestedRes.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isSearching = false,
                        statusMessage = err.message ?: "Could not read file."
                    )
                }
                return@launch
            }

            val doc = ingestedRes.getOrThrow()
            _uiState.update {
                it.copy(
                    isSearching = false,
                    topic = doc.fileName,
                    uploadedDocument = doc,
                    statusMessage = "Loaded '${doc.fileName}' (${doc.extractedText.length} chars, ${doc.chunks.size} memory chunk${if (doc.chunks.size == 1) "" else "s"})."
                )
            }

            val refBlock = buildString {
                appendLine("[UPLOADED DOCUMENT: ${doc.fileName}]")
                appendLine(doc.extractedText.take(3600))
                appendLine("[END UPLOADED DOCUMENT]")
            }
            summarizeWithLocalModelIfReady(doc.fileName, refBlock, settings)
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
                    summary = "Sources ready below. Save directly to Permanent Memory now, or load Gemma 4 E4B in Settings to generate an offline study summary."
                )
            }
            return
        }

        _uiState.update { it.copy(isSummarizing = true) }
        val sys = "Summarize the provided research source into clear, well-organized study notes and key facts. Stay strictly faithful to the provided text."
        val prompt = "Source / Topic: $topic\n\n$referenceBlock"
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
            val chunks = DocumentIngestor.chunkForMemory(citation.snippet, maxChunkChars = 1100)
            chunks.forEachIndexed { index, chunk ->
                val suffix = if (chunks.size > 1) " (Part ${index + 1}/${chunks.size})" else ""
                app.memoryRepository.saveMemory(
                    title = "${citation.title}$suffix",
                    content = chunk,
                    category = MemoryCategory.RESEARCH_FINDING,
                    tags = "research, link, ${citation.provider.lowercase()}",
                    sourceType = MemorySourceType.VERIFIED_EXTERNAL,
                    verificationStatus = VerificationStatus.EXTERNAL_CITED,
                    citationUrl = citation.url,
                    importance = 4
                )
            }
            _uiState.update {
                it.copy(statusMessage = "Saved '${citation.title}' (${chunks.size} memory entry) for offline retrieval!")
            }
        }
    }

    fun saveAllCitationsToMemory() {
        val list = _uiState.value.citations
        if (list.isEmpty()) return
        viewModelScope.launch {
            var totalSaved = 0
            list.forEach { citation ->
                val chunks = DocumentIngestor.chunkForMemory(citation.snippet, maxChunkChars = 1100)
                chunks.forEachIndexed { index, chunk ->
                    val suffix = if (chunks.size > 1) " (Part ${index + 1}/${chunks.size})" else ""
                    app.memoryRepository.saveMemory(
                        title = "${citation.title}$suffix",
                        content = chunk,
                        category = MemoryCategory.RESEARCH_FINDING,
                        tags = "research, link, ${citation.provider.lowercase()}",
                        sourceType = MemorySourceType.VERIFIED_EXTERNAL,
                        verificationStatus = VerificationStatus.EXTERNAL_CITED,
                        citationUrl = citation.url,
                        importance = 4
                    )
                    totalSaved++
                }
            }
            _uiState.update { it.copy(statusMessage = "Saved $totalSaved research entries from ${list.size} link(s)/source(s) to Permanent Memory!") }
        }
    }

    fun saveUploadedDocumentToMemory() {
        val doc = _uiState.value.uploadedDocument ?: return
        viewModelScope.launch {
            doc.chunks.forEachIndexed { index, chunk ->
                val partTitle = if (doc.chunks.size > 1) {
                    "${doc.fileName} (Part ${index + 1}/${doc.chunks.size})"
                } else {
                    doc.fileName
                }
                app.memoryRepository.saveMemory(
                    title = partTitle,
                    content = chunk,
                    category = MemoryCategory.RESEARCH_FINDING,
                    tags = "uploaded-file, research, ${doc.fileName.lowercase()}",
                    sourceType = MemorySourceType.USER_SUPPLIED,
                    verificationStatus = VerificationStatus.USER_CONFIRMED,
                    citationUrl = "file://${doc.fileName}",
                    importance = 4
                )
            }
            _uiState.update {
                it.copy(statusMessage = "Saved '${doc.fileName}' (${doc.chunks.size} indexed chunk${if (doc.chunks.size == 1) "" else "s"}) to Permanent Memory!")
            }
        }
    }

    fun saveSummaryToMemory() {
        val st = _uiState.value
        if (st.summary.isBlank()) return
        viewModelScope.launch {
            val topUrl = st.citations.firstOrNull()?.url
                ?: st.uploadedDocument?.let { "file://${it.fileName}" }
                ?: ""
            app.memoryRepository.saveMemory(
                title = "Study Notes: ${st.topic}",
                content = st.summary,
                category = MemoryCategory.RESEARCH_FINDING,
                tags = "study, ${st.topic.lowercase()}",
                sourceType = if (st.uploadedDocument != null) MemorySourceType.USER_SUPPLIED else MemorySourceType.VERIFIED_EXTERNAL,
                verificationStatus = if (st.uploadedDocument != null) VerificationStatus.USER_CONFIRMED else VerificationStatus.EXTERNAL_CITED,
                citationUrl = topUrl,
                importance = 4
            )
            _uiState.update { it.copy(statusMessage = "Saved study summary for '${st.topic}' to Permanent Memory!") }
        }
    }
}
