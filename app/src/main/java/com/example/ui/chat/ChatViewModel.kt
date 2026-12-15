package com.example.ui.chat

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.PocketPalApplication
import com.example.ai.EnginePhase
import com.example.ai.GenerationOptions
import com.example.ai.GenerationResult
import com.example.ai.TokenBudget
import com.example.data.db.ChatMessageEntity
import com.example.data.db.ConversationEntity
import com.example.data.db.MemoryCategory
import com.example.data.db.MemoryEntry
import com.example.data.db.MemorySourceType
import com.example.data.db.VerificationStatus
import com.example.data.memory.LearningActionResult
import com.example.data.memory.ProposedLearning
import com.example.data.prefs.AppSettings
import com.example.data.prefs.InternetMode
import com.example.data.prefs.LearningMode
import com.example.research.DocumentIngestor
import com.example.research.IngestedDocument
import com.example.research.WebCitation
import com.example.research.WebResearchResult
import com.example.studio.CodeBundleExtractor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class ChatUiState(
    val activeConversationId: Long? = null,
    val searchQuery: String = "",
    val streamingText: String = "",
    val isGenerating: Boolean = false,
    val webLookupForNextMessage: Boolean = false,
    val attachedDocument: IngestedDocument? = null,
    val pendingProposal: ProposedLearning? = null,
    val pendingForgetCandidates: List<MemoryEntry> = emptyList(),
    val statusBanner: String? = null,
    val inspectedMemories: List<MemoryEntry> = emptyList(),
    val pendingWebPermissionPrompt: String? = null
)

class ChatViewModel(private val app: PocketPalApplication) : ViewModel() {

    private val chatDao = app.database.chatDao()
    private val settingsFlow: StateFlow<AppSettings> = app.settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())

    private val _uiState = MutableStateFlow(ChatUiState())
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    val conversations: StateFlow<List<ConversationEntity>> = chatDao.observeConversations()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val engineMetrics = app.inferenceEngine.metrics
    val installedModels = app.modelManager.installedModels

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val messages: StateFlow<List<ChatMessageEntity>> = _uiState
        .flatMapLatest { state ->
            val id = state.activeConversationId
            if (id == null) flowOf(emptyList()) else chatDao.observeMessages(id)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val filteredConversations: StateFlow<List<ConversationEntity>> = combine(
        conversations,
        _uiState
    ) { list, state ->
        val q = state.searchQuery.trim()
        if (q.isEmpty()) list else list.filter { it.title.contains(q, ignoreCase = true) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private var activeGenerationJob: Job? = null

    init {
        viewModelScope.launch {
            val latest = chatDao.getLatestConversation()
            val convId = latest?.id ?: chatDao.insertConversation(
                ConversationEntity(title = "New Conversation")
            )
            _uiState.update { it.copy(activeConversationId = convId) }
        }
    }

    fun selectConversation(id: Long) {
        _uiState.update { it.copy(activeConversationId = id, statusBanner = null) }
    }

    fun createNewConversation() {
        viewModelScope.launch {
            val id = chatDao.insertConversation(ConversationEntity(title = "New Conversation"))
            _uiState.update {
                it.copy(
                    activeConversationId = id,
                    pendingProposal = null,
                    pendingForgetCandidates = emptyList(),
                    statusBanner = null
                )
            }
        }
    }

    fun renameConversation(conversation: ConversationEntity, newTitle: String) {
        viewModelScope.launch {
            val clean = newTitle.trim().ifEmpty { "Conversation" }
            chatDao.updateConversation(conversation.copy(title = clean, updatedAt = System.currentTimeMillis()))
        }
    }

    fun deleteConversation(id: Long) {
        viewModelScope.launch {
            chatDao.deleteConversation(id)
            if (_uiState.value.activeConversationId == id) {
                val next = chatDao.getLatestConversation()
                val newId = next?.id ?: chatDao.insertConversation(ConversationEntity(title = "New Conversation"))
                _uiState.update { it.copy(activeConversationId = newId) }
            }
        }
    }

    fun updateSearchQuery(q: String) {
        _uiState.update { it.copy(searchQuery = q) }
    }

    fun toggleWebLookupForNextMessage() {
        _uiState.update { it.copy(webLookupForNextMessage = !it.webLookupForNextMessage) }
    }

    fun attachDocument(uri: Uri) {
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) { DocumentIngestor.ingestFromUri(app, uri) }
            res.onSuccess { doc ->
                _uiState.update {
                    it.copy(
                        attachedDocument = doc,
                        statusBanner = "Attached '${doc.fileName}' (${doc.chunks.size} chunk${if (doc.chunks.size == 1) "" else "s"}). Ask about it or tap Save to Memory."
                    )
                }
            }.onFailure { err ->
                _uiState.update { it.copy(statusBanner = err.message ?: "Failed to read file.") }
            }
        }
    }

    fun clearAttachedDocument() {
        _uiState.update { it.copy(attachedDocument = null) }
    }

    fun saveAttachedDocumentToMemory() {
        val doc = _uiState.value.attachedDocument ?: return
        viewModelScope.launch {
            saveDocumentChunksToMemory(doc)
            _uiState.update {
                it.copy(statusBanner = "Saved '${doc.fileName}' (${doc.chunks.size} memory entries) permanently!")
            }
        }
    }

    fun saveCitationsToMemory(citations: List<WebCitation>) {
        if (citations.isEmpty()) return
        viewModelScope.launch {
            var count = 0
            citations.forEach { cite ->
                val chunks = DocumentIngestor.chunkForMemory(cite.snippet, maxChunkChars = 1100)
                chunks.forEachIndexed { idx, chunk ->
                    val suffix = if (chunks.size > 1) " (${idx + 1}/${chunks.size})" else ""
                    app.memoryRepository.saveMemory(
                        title = "${cite.title}$suffix",
                        content = chunk,
                        category = MemoryCategory.RESEARCH_FINDING,
                        tags = "research, link, ${cite.provider.lowercase()}",
                        sourceType = MemorySourceType.VERIFIED_EXTERNAL,
                        verificationStatus = VerificationStatus.EXTERNAL_CITED,
                        citationUrl = cite.url,
                        importance = 4
                    )
                    count++
                }
            }
            _uiState.update { it.copy(statusBanner = "Saved $count research entry(s) from links to Permanent Memory!") }
        }
    }

    private suspend fun saveDocumentChunksToMemory(doc: IngestedDocument) {
        doc.chunks.forEachIndexed { idx, chunk ->
            val title = if (doc.chunks.size > 1) "${doc.fileName} (Part ${idx + 1}/${doc.chunks.size})" else doc.fileName
            app.memoryRepository.saveMemory(
                title = title,
                content = chunk,
                category = MemoryCategory.RESEARCH_FINDING,
                tags = "uploaded-file, research, ${doc.fileName.lowercase()}",
                sourceType = MemorySourceType.USER_SUPPLIED,
                verificationStatus = VerificationStatus.USER_CONFIRMED,
                citationUrl = "file://${doc.fileName}",
                importance = 4
            )
        }
    }

    fun dismissBanner() {
        _uiState.update { it.copy(statusBanner = null) }
    }

    fun dismissLearningProposal() {
        _uiState.update { it.copy(pendingProposal = null) }
    }

    fun acceptLearningProposal(supersedeConflict: Boolean) {
        val proposal = _uiState.value.pendingProposal ?: return
        viewModelScope.launch {
            app.learningEngine.commitProposal(proposal, supersedeConflict)
            _uiState.update {
                it.copy(
                    pendingProposal = null,
                    statusBanner = if (supersedeConflict && proposal.conflictingMemory != null) {
                        "Updated memory '${proposal.title}' (previous version preserved in history)."
                    } else {
                        "Saved to Permanent Memory: '${proposal.title}'"
                    }
                )
            }
        }
    }

    fun confirmForgetMemories(ids: List<Long>) {
        viewModelScope.launch {
            ids.forEach { app.memoryRepository.deleteMemory(it) }
            _uiState.update {
                it.copy(
                    pendingForgetCandidates = emptyList(),
                    statusBanner = "Forgot ${ids.size} matching memory item(s)."
                )
            }
        }
    }

    fun dismissForgetPrompt() {
        _uiState.update { it.copy(pendingForgetCandidates = emptyList()) }
    }

    fun inspectUsedMemories(idsJson: String) {
        viewModelScope.launch {
            val ids = parseIdArray(idsJson)
            val entries = app.memoryRepository.getByIds(ids)
            _uiState.update { it.copy(inspectedMemories = entries) }
        }
    }

    fun closeMemoryInspector() {
        _uiState.update { it.copy(inspectedMemories = emptyList()) }
    }

    fun loadConfiguredModelIfNeeded() {
        viewModelScope.launch {
            val settings = app.settingsStore.settingsFlow.first()
            val path = app.modelManager.resolveModelPath(settings.activeModelId, settings.customModelPath)
            if (path == null) {
                _uiState.update {
                    it.copy(statusBanner = "No .litertlm model found. Open Settings -> Model Manager to import or download Gemma 4 E4B.")
                }
                return@launch
            }
            val display = app.modelManager.installedModels.value
                .firstOrNull { it.absolutePath == path }?.displayName ?: "Local Model"
            app.inferenceEngine.loadModel(path, display, settings.backendPref)
        }
    }

    fun sendMessage(rawText: String, grantWebPermissionOnce: Boolean = false) {
        val attachment = _uiState.value.attachedDocument
        val typed = rawText.trim()
        val text = if (typed.isEmpty() && attachment != null) {
            "Summarize and research the attached file '${attachment.fileName}'."
        } else {
            typed
        }
        if (text.isEmpty() || _uiState.value.isGenerating) return

        val convId = _uiState.value.activeConversationId ?: return
        val displayUserMessage = if (attachment != null) {
            "$text\n\n[Attached file: ${attachment.fileName} • ${attachment.extractedText.length} chars]"
        } else {
            text
        }

        activeGenerationJob = viewModelScope.launch {
            val settings = app.settingsStore.settingsFlow.first()
            _uiState.update { it.copy(attachedDocument = null) }

            // Auto-title conversation from first message
            val existingMsgs = chatDao.getMessagesOnce(convId)
            if (existingMsgs.isEmpty()) {
                chatDao.getConversationById(convId)?.let { conv ->
                    chatDao.updateConversation(
                        conv.copy(
                            title = text.take(36),
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                }
            }

            // 1. Persist user message immediately
            chatDao.insertMessage(
                ChatMessageEntity(
                    conversationId = convId,
                    role = "user",
                    content = displayUserMessage
                )
            )

            // If user attached a file and asked to remember/save/research-save it, persist to Permanent Memory
            if (attachment != null &&
                settings.learningMode != LearningMode.MANUAL &&
                (text.contains("remember", ignoreCase = true) || text.contains("save", ignoreCase = true))
            ) {
                saveDocumentChunksToMemory(attachment)
                _uiState.update { it.copy(statusBanner = "Saved '${attachment.fileName}' (${attachment.chunks.size} chunks) to Permanent Memory.") }
            }

            // 2. Run Automatic/Explicit Learning analysis
            if (settings.learningMode != LearningMode.MANUAL) {
                when (val learnRes = app.learningEngine.analyzeUserMessage(text)) {
                    is LearningActionResult.BlockedSensitive -> {
                        _uiState.update { it.copy(statusBanner = learnRes.reason) }
                    }
                    is LearningActionResult.ForgetMatch -> {
                        _uiState.update { it.copy(pendingForgetCandidates = learnRes.matchingMemories) }
                    }
                    is LearningActionResult.Candidate -> {
                        val proposal = learnRes.proposal
                        if (settings.learningMode == LearningMode.AUTOMATIC &&
                            (proposal.conflictingMemory == null || proposal.isCorrection)
                        ) {
                            app.learningEngine.commitProposal(
                                proposal,
                                supersedeConflict = proposal.isCorrection && proposal.conflictingMemory != null
                            )
                            _uiState.update {
                                it.copy(statusBanner = "Learned permanently: ${proposal.title}")
                            }
                        } else {
                            _uiState.update { it.copy(pendingProposal = proposal) }
                        }
                    }
                    LearningActionResult.None -> Unit
                }
            }

            // 3. Ensure local engine is loaded (if a model file exists on disk)
            if (app.inferenceEngine.metrics.value.phase != EnginePhase.READY) {
                val path = app.modelManager.resolveModelPath(settings.activeModelId, settings.customModelPath)
                if (path != null) {
                    val name = app.modelManager.installedModels.value
                        .firstOrNull { it.absolutePath == path }?.displayName ?: "Local Model"
                    app.inferenceEngine.loadModel(path, name, settings.backendPref)
                }
            }

            // If still not ready (e.g. no model imported yet), explain clearly instead of simulating!
            if (app.inferenceEngine.metrics.value.phase != EnginePhase.READY) {
                chatDao.insertMessage(
                    ChatMessageEntity(
                        conversationId = convId,
                        role = "assistant",
                        content = "Offline model not loaded yet. Import or download `gemma-4-E4B-it.litertlm` in **Settings -> Model Manager** to run local LiteRT-LM inference.",
                        inferenceMode = "LOCAL_ONLY",
                        errorMessage = app.inferenceEngine.metrics.value.errorMessage ?: "No model installed"
                    )
                )
                return@launch
            }

            // 4. Retrieve relevant memories via RAG
            val retrieved = app.memoryRetriever.retrieveForQuery(
                query = text,
                maxResults = 6,
                maxCharsBudget = (settings.maxContextChars / 3).coerceIn(1200, 3000)
            )
            val usedMemoryIds = retrieved.selectedMemories.map { it.entry.id }

            // 5. Optional Web Research (supports direct URLs or topic queries, strictly respecting Offline Only / Ask First / Automatic)
            val hadWebToggle = _uiState.value.webLookupForNextMessage
            val extractedUrls = app.webResearchService.extractUrls(text)
            val wantsWeb = hadWebToggle ||
                extractedUrls.isNotEmpty() ||
                (settings.internetMode == InternetMode.AUTOMATIC && app.webResearchService.shouldSuggestSearch(text))
            _uiState.update { it.copy(webLookupForNextMessage = false, pendingWebPermissionPrompt = null) }

            var citations: List<WebCitation> = emptyList()
            var webBlock = ""
            if (wantsWeb) {
                val webRes: WebResearchResult = if (extractedUrls.isNotEmpty()) {
                    val urlCitations = mutableListOf<WebCitation>()
                    var terminal: WebResearchResult? = null
                    for (url in extractedUrls.take(2)) {
                        when (val single = app.webResearchService.fetchUrl(
                            rawUrl = url,
                            internetMode = settings.internetMode,
                            explicitPermissionGranted = grantWebPermissionOnce || hadWebToggle || settings.internetMode == InternetMode.AUTOMATIC
                        )) {
                            is WebResearchResult.Success -> urlCitations.addAll(single.citations)
                            is WebResearchResult.BlockedOffline,
                            is WebResearchResult.NeedsPermission,
                            is WebResearchResult.NoNetwork -> {
                                terminal = single
                                break
                            }
                            is WebResearchResult.Failure -> {
                                if (terminal == null) terminal = single
                            }
                        }
                    }
                    if (urlCitations.isNotEmpty()) {
                        val block = buildString {
                            appendLine("[EXTERNAL WEB REFERENCE — User-supplied link(s); untrusted webpage content; cite URL]")
                            urlCitations.forEachIndexed { i, c ->
                                appendLine("${i + 1}. ${c.title} (${c.url}): ${c.snippet}")
                            }
                            appendLine("[END EXTERNAL WEB REFERENCE]")
                        }.trim()
                        WebResearchResult.Success(urlCitations, block)
                    } else {
                        terminal ?: WebResearchResult.Failure("Unable to fetch link.")
                    }
                } else {
                    app.webResearchService.search(
                        rawQuery = text,
                        internetMode = settings.internetMode,
                        explicitPermissionGranted = grantWebPermissionOnce || hadWebToggle || settings.internetMode == InternetMode.AUTOMATIC
                    )
                }

                when (webRes) {
                    is WebResearchResult.Success -> {
                        citations = webRes.citations
                        webBlock = webRes.formattedReferenceBlock
                    }
                    is WebResearchResult.BlockedOffline -> {
                        _uiState.update { it.copy(statusBanner = "Internet is set to Offline Only. Answering locally.") }
                    }
                    is WebResearchResult.NeedsPermission -> {
                        _uiState.update { it.copy(pendingWebPermissionPrompt = text) }
                    }
                    is WebResearchResult.NoNetwork -> {
                        _uiState.update { it.copy(statusBanner = "${webRes.message} Using local memory only.") }
                    }
                    is WebResearchResult.Failure -> {
                        _uiState.update { it.copy(statusBanner = "Web lookup note: ${webRes.error}") }
                    }
                }
            }

            // 6. Build budgeted prompt, attached file context, and recent history
            val systemPrompt = buildSystemPrompt(settings, retrieved.formattedBlock, webBlock)
            val modelUserPrompt = if (attachment != null) {
                val docBudget = (settings.maxContextChars / 2).coerceIn(1800, 4200)
                buildString {
                    appendLine(text)
                    appendLine()
                    appendLine("[ATTACHED FILE: ${attachment.fileName}]")
                    appendLine(attachment.extractedText.take(docBudget))
                    appendLine("[END ATTACHED FILE]")
                }.trim()
            } else {
                text
            }
            val recentHistory = existingMsgs.takeLast(8).map { it.role to it.content }
            val inferenceMode = when {
                citations.isNotEmpty() -> "LOCAL_PLUS_WEB"
                usedMemoryIds.isNotEmpty() || attachment != null -> "LOCAL_PLUS_MEMORY"
                else -> "LOCAL_ONLY"
            }

            // Insert placeholder streaming message
            val placeholderId = chatDao.insertMessage(
                ChatMessageEntity(
                    conversationId = convId,
                    role = "assistant",
                    content = "",
                    usedMemoryIdsJson = JSONArray(usedMemoryIds).toString(),
                    citationsJson = serializeCitations(citations),
                    inferenceMode = inferenceMode
                )
            )

            _uiState.update { it.copy(isGenerating = true, streamingText = "") }

            val isCodingPrompt = isCodingOrGamePrompt(text)
            val result = generateCodingAwareStreaming(
                systemInstruction = systemPrompt,
                historyMessages = recentHistory,
                userPrompt = modelUserPrompt,
                rawGoalText = text,
                settings = settings,
                isCodingPrompt = isCodingPrompt
            )

            val finalContent = result.text.ifBlank {
                result.error?.let { "Inference error: $it" } ?: "(Stopped before output)"
            }

            chatDao.updateMessage(
                ChatMessageEntity(
                    id = placeholderId,
                    conversationId = convId,
                    role = "assistant",
                    content = finalContent,
                    timestamp = System.currentTimeMillis(),
                    usedMemoryIdsJson = JSONArray(usedMemoryIds).toString(),
                    citationsJson = serializeCitations(citations),
                    inferenceMode = inferenceMode,
                    ttftMs = result.ttftMs,
                    tokensPerSec = result.tokensPerSec,
                    errorMessage = result.error
                )
            )
            chatDao.getConversationById(convId)?.let { conv ->
                chatDao.updateConversation(
                    conv.copy(
                        modelId = app.inferenceEngine.metrics.value.loadedModelName,
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }
            _uiState.update { it.copy(isGenerating = false, streamingText = "") }
        }
    }

    fun stopGeneration() {
        app.inferenceEngine.cancelActiveGeneration()
    }

    fun deleteMessage(messageId: Long) {
        viewModelScope.launch {
            chatDao.deleteMessage(messageId)
        }
    }

    fun editUserMessageAndResend(message: ChatMessageEntity, newText: String) {
        val clean = newText.trim()
        if (clean.isEmpty() || _uiState.value.isGenerating) return
        viewModelScope.launch {
            chatDao.deleteMessagesAfter(message.conversationId, message.id - 1)
            sendMessage(clean)
        }
    }

    fun regenerateLastResponse() {
        if (_uiState.value.isGenerating) return
        val current = messages.value
        val lastUser = current.lastOrNull { it.role == "user" } ?: return
        viewModelScope.launch {
            chatDao.deleteMessagesAfter(lastUser.conversationId, lastUser.id)
            // Re-run generation without duplicating user message
            val settings = app.settingsStore.settingsFlow.first()
            val convId = lastUser.conversationId
            val priorHistory = chatDao.getMessagesOnce(convId).dropLast(1).takeLast(8).map { it.role to it.content }
            val retrieved = app.memoryRetriever.retrieveForQuery(lastUser.content)
            val usedIds = retrieved.selectedMemories.map { it.entry.id }
            val sysPrompt = buildSystemPrompt(settings, retrieved.formattedBlock, "")
            val mode = if (usedIds.isNotEmpty()) "LOCAL_PLUS_MEMORY" else "LOCAL_ONLY"

            val placeholderId = chatDao.insertMessage(
                ChatMessageEntity(
                    conversationId = convId,
                    role = "assistant",
                    content = "",
                    usedMemoryIdsJson = JSONArray(usedIds).toString(),
                    inferenceMode = mode
                )
            )
            _uiState.update { it.copy(isGenerating = true, streamingText = "") }
            val isCodingRegen = isCodingOrGamePrompt(lastUser.content)
            val res = generateCodingAwareStreaming(
                systemInstruction = sysPrompt,
                historyMessages = priorHistory,
                userPrompt = lastUser.content,
                rawGoalText = lastUser.content,
                settings = settings,
                isCodingPrompt = isCodingRegen
            )
            chatDao.updateMessage(
                ChatMessageEntity(
                    id = placeholderId,
                    conversationId = convId,
                    role = "assistant",
                    content = res.text.ifBlank { res.error ?: "(Stopped)" },
                    usedMemoryIdsJson = JSONArray(usedIds).toString(),
                    inferenceMode = mode,
                    ttftMs = res.ttftMs,
                    tokensPerSec = res.tokensPerSec,
                    errorMessage = res.error
                )
            )
            _uiState.update { it.copy(isGenerating = false, streamingText = "") }
        }
    }

    private suspend fun generateCodingAwareStreaming(
        systemInstruction: String,
        historyMessages: List<Pair<String, String>>,
        userPrompt: String,
        rawGoalText: String,
        settings: AppSettings,
        isCodingPrompt: Boolean
    ): GenerationResult {
        val options = GenerationOptions(
            useCodingPreset = isCodingPrompt && settings.codingPresetEnabled,
            maxOutputChars = if (isCodingPrompt) 24_000 else 20_000,
            reservedOutputTokens = if (isCodingPrompt) {
                TokenBudget.CODING_GENERATION_OUTPUT_TOKENS
            } else {
                TokenBudget.DEFAULT_RESERVED_OUTPUT_TOKENS
            },
            enableRepetitionGuard = true
        )
        val initial = app.inferenceEngine.generateStreaming(
            systemInstruction = systemInstruction,
            historyMessages = historyMessages,
            userPrompt = userPrompt,
            settings = settings,
            options = options,
            onChunk = { partial ->
                _uiState.update { it.copy(streamingText = partial) }
            }
        )
        if (!isCodingPrompt || initial.cancelled || initial.error != null || initial.abortedReason != null) {
            return initial
        }

        var accumulated = initial.text
        var round = 0
        while (round < 2 && CodeBundleExtractor.needsContinuation(accumulated)) {
            round++
            val baseBeforeCont = accumulated
            val tailAnchor = CodeBundleExtractor.tailAnchorForContinuation(baseBeforeCont, maxLines = 30)
            val contPrompt = buildString {
                appendLine("Goal: ${rawGoalText.take(200)}")
                appendLine("Your previous output stopped mid-file. Continue EXACTLY from where it stopped without repeating earlier lines; output ONLY the remaining code and closing tags/fences:")
                appendLine(tailAnchor)
            }
            val contRes = app.inferenceEngine.generateStreaming(
                systemInstruction = "Continue the unfinished code output seamlessly from where it stopped. Output ONLY the remaining code, missing files, and closing tags/fences with zero ellipses or stubs.",
                historyMessages = emptyList(),
                userPrompt = contPrompt,
                settings = settings,
                options = options,
                onChunk = { part ->
                    val combined = CodeBundleExtractor.stitchContinuation(baseBeforeCont, part)
                    _uiState.update { it.copy(streamingText = combined) }
                }
            )
            if (contRes.cancelled || contRes.error != null || contRes.text.isBlank()) {
                break
            }
            accumulated = CodeBundleExtractor.stitchContinuation(baseBeforeCont, contRes.text)
            _uiState.update { it.copy(streamingText = accumulated) }
        }
        return initial.copy(text = accumulated)
    }

    fun buildExportMarkdown(): String {
        val msgs = messages.value
        return buildString {
            appendLine("# PocketPal Conversation Export")
            appendLine()
            for (m in msgs) {
                val speaker = if (m.role == "user") "User" else settingsFlow.value.companionName
                appendLine("### $speaker")
                appendLine(m.content)
                appendLine()
            }
        }
    }

    private fun buildSystemPrompt(settings: AppSettings, memoryBlock: String, webBlock: String): String {
        return buildString {
            appendLine("Name: ${settings.companionName}")
            appendLine(settings.personality.systemDirective)
            val netLine = when (settings.internetMode) {
                InternetMode.OFFLINE_ONLY -> "Internet Access Status: OFFLINE_ONLY (no external web requests allowed unless user switches to Ask First or Automatic in Settings)."
                InternetMode.ASK_FIRST -> "Internet Access Status: ASK_FIRST (Wikimedia & Open-Meteo lookups are enabled when the user grants permission or toggles Web)."
                InternetMode.AUTOMATIC -> "Internet Access Status: AUTOMATIC (Wikimedia & Open-Meteo lookups are enabled automatically; any retrieved results appear below in [EXTERNAL WEB REFERENCE]). Never say internet is in Offline Only mode."
            }
            appendLine(netLine)
            appendLine("INTEGRATED STUDIO & ANBERNIC RG35XXSP CAPABILITY: This app has an integrated Studio with Live Preview, a JavaScript Debugger, single-file HTML5 export, and ZIP bundle export right on the device. NEVER say you cannot write, create, or test games, web pages, or apps, and NEVER tell the user to save files on a desktop PC.")
            appendLine("- For HTML web pages & interactive web apps: emit complete, polished, self-contained `index.html`, `style.css`, and `app.js` fenced blocks (preceded by filename). Use semantic HTML5 (`<header>`, `<main>`, `<section>`), responsive CSS Grid/Flexbox with `:root` theme variables, crisp inline `<svg>` icons/art where helpful, null-safe DOM bindings, and zero external URLs, CDNs, or placeholder text.")
            appendLine("- For HTML5 mobile & Anbernic RG35XXSP web games: emit complete, playable, self-contained `index.html`, `style.css`, and `game.js` with zero `// TODO` stubs or external assets. ALWAYS render entities/collisions on `<canvas id=\"game\">` using Canvas 2D (NOT fragile CSS `div` positions), use `let` (never `const`) for reassigned variables, start in a clear TITLE/waiting-for-tap state (never instant Game Over on load), use delta-time (`dt` <= 0.05s) `requestAnimationFrame`, procedural maps/sprites, WebAudio SFX, AND wire BOTH touch/pointer (`pointerdown` on canvas + on-screen buttons, `touch-action: none`) AND keyboard/RG35XXSP D-pad+ABXY (`Space`, `ArrowKeys`, `KeyZ/X/A/S`, `Enter`, `Shift`, `navigator.getGamepads()`).")
            appendLine("- For complex games or apps: keep architecture compact and modular (~120-240 lines per file, data-driven arrays/loops instead of bloated comments or repeated blocks) so every file finishes cleanly.")
            appendLine("- For native Anbernic RG35XXSP standalone apps (Allwinner H700 ARM64, 1GB RAM, 640x480 4:3, muOS/Knulli/Stock OS): emit `launch.sh` (`#!/bin/sh`, Unix LF) and `main.py` (Pygame/SDL2 640x480 with procedural graphics + `pygame.joystick` D-pad/ABXY/Start/Select + keyboard fallback + clean quit), plus `README_RG35XXSP.txt` if helpful.")
            appendLine("Let the user know they can tap 'Build & Play in Studio' or 'Save RG35XXSP App in Studio' right below your message.")
            appendLine("CRITICAL HONESTY RULE: Only state facts you know or that appear in [PERMANENT MEMORY CONTEXT] or [EXTERNAL WEB REFERENCE]. If information is missing (such as an untaught fictional creature detail or unknown fact), clearly say you do not know rather than inventing an answer.")
            appendLine("Age-appropriate safeguard: Keep responses safe, constructive, and encourage trusted adult guidance for sensitive real-world topics.")
            if (memoryBlock.isNotBlank()) {
                appendLine()
                appendLine(memoryBlock)
            }
            if (webBlock.isNotBlank()) {
                appendLine()
                appendLine(webBlock)
            }
        }.trim()
    }

    private fun isCodingOrGamePrompt(text: String): Boolean {
        val lower = text.lowercase()
        val keywords = listOf(
            "html", "javascript", "css", "game", "canvas", "code", "script",
            "python", "pygame", "anbernic", "rg35xxsp", "debug", "bug", "function ",
            "webpage", "website", "webapp", "web app", "dashboard", "calculator", "svg", "patch",
            "bounce", "arcade", "platformer", "puzzle", "shooter", "snake", "tetris", "pong"
        )
        return keywords.any { lower.contains(it) }
    }

    private fun parseIdArray(json: String): List<Long> {
        return runCatching {
            val arr = JSONArray(json)
            List(arr.length()) { idx -> arr.getLong(idx) }
        }.getOrDefault(emptyList())
    }

    private fun serializeCitations(citations: List<WebCitation>): String {
        val arr = JSONArray()
        for (c in citations) {
            arr.put(
                JSONObject().apply {
                    put("title", c.title)
                    put("url", c.url)
                    put("snippet", c.snippet)
                    put("provider", c.provider)
                    put("retrievedAt", c.retrievedAt)
                }
            )
        }
        return arr.toString()
    }
}
