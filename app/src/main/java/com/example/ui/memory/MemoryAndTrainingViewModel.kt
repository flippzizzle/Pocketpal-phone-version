package com.example.ui.memory

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.PocketPalApplication
import com.example.ai.EnginePhase
import com.example.data.db.LessonEntity
import com.example.data.db.MemoryCategory
import com.example.data.db.MemoryEntry
import com.example.data.db.MemorySourceType
import com.example.data.db.QuizAttemptEntity
import com.example.data.db.VerificationStatus
import com.example.data.memory.ConflictCandidate
import com.example.data.prefs.AppSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class MemorySubTab(val label: String) {
    BANK("Memory Bank"),
    TRAINING("Training Lab"),
    DASHBOARD("Dashboard")
}

data class MemoryUiState(
    val activeTab: MemorySubTab = MemorySubTab.BANK,
    val searchQuery: String = "",
    val selectedCategoryFilter: String = "ACTIVE",
    val pendingConflicts: List<ConflictCandidate> = emptyList(),
    val pendingSaveTitle: String = "",
    val pendingSaveContent: String = "",
    val pendingSaveCategory: MemoryCategory = MemoryCategory.TAUGHT_FACT,
    val pendingSaveTags: String = "",
    val pendingSaveImportance: Int = 3,
    val pendingSaveSourceType: MemorySourceType = MemorySourceType.USER_SUPPLIED,
    val quizRunningId: Long? = null,
    val statusBanner: String? = null
)

class MemoryAndTrainingViewModel(private val app: PocketPalApplication) : ViewModel() {

    private val repo = app.memoryRepository
    private val trainingDao = app.database.trainingDao()
    private val settingsFlow = app.settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())

    private val _uiState = MutableStateFlow(MemoryUiState())
    val uiState: StateFlow<MemoryUiState> = _uiState.asStateFlow()

    val allMemories: StateFlow<List<MemoryEntry>> = repo.allMemories
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val lessons: StateFlow<List<LessonEntity>> = trainingDao.observeLessons()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val quizAttempts: StateFlow<List<QuizAttemptEntity>> = trainingDao.observeQuizAttempts()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val filteredMemories: StateFlow<List<MemoryEntry>> = combine(allMemories, _uiState) { list, state ->
        val q = state.searchQuery.trim()
        list.filter { m ->
            val matchesFilter = when (state.selectedCategoryFilter) {
                "ACTIVE" -> m.supersededById == null
                "PINNED" -> m.isPinned && m.supersededById == null
                "SUPERSEDED" -> m.supersededById != null
                else -> m.category == state.selectedCategoryFilter && m.supersededById == null
            }
            val matchesQuery = q.isEmpty() ||
                m.title.contains(q, ignoreCase = true) ||
                m.content.contains(q, ignoreCase = true) ||
                m.tags.contains(q, ignoreCase = true)
            matchesFilter && matchesQuery
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun setActiveTab(tab: MemorySubTab) {
        _uiState.update { it.copy(activeTab = tab) }
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun setCategoryFilter(filter: String) {
        _uiState.update { it.copy(selectedCategoryFilter = filter) }
    }

    fun requestCreateMemory(
        title: String,
        content: String,
        category: MemoryCategory,
        tags: String,
        importance: Int,
        sourceType: MemorySourceType
    ) {
        if (content.isBlank()) return
        viewModelScope.launch {
            val conflicts = repo.findPotentialConflicts(title, content)
            if (conflicts.isNotEmpty()) {
                _uiState.update {
                    it.copy(
                        pendingConflicts = conflicts,
                        pendingSaveTitle = title,
                        pendingSaveContent = content,
                        pendingSaveCategory = category,
                        pendingSaveTags = tags,
                        pendingSaveImportance = importance,
                        pendingSaveSourceType = sourceType
                    )
                }
            } else {
                repo.saveMemory(
                    title = title,
                    content = content,
                    category = category,
                    tags = tags,
                    sourceType = sourceType,
                    verificationStatus = VerificationStatus.USER_CONFIRMED,
                    importance = importance
                )
                _uiState.update { it.copy(statusBanner = "Saved memory '${title.ifBlank { content.take(30) }}'") }
            }
        }
    }

    fun resolveConflict(supersedeId: Long?) {
        val st = _uiState.value
        viewModelScope.launch {
            repo.saveMemory(
                title = st.pendingSaveTitle,
                content = st.pendingSaveContent,
                category = if (supersedeId != null) MemoryCategory.CORRECTION else st.pendingSaveCategory,
                tags = st.pendingSaveTags,
                sourceType = st.pendingSaveSourceType,
                verificationStatus = VerificationStatus.USER_CONFIRMED,
                importance = st.pendingSaveImportance,
                supersedeExistingId = supersedeId
            )
            _uiState.update {
                it.copy(
                    pendingConflicts = emptyList(),
                    statusBanner = if (supersedeId != null) "Updated memory & preserved revision history." else "Saved alongside existing memory."
                )
            }
        }
    }

    fun dismissConflict() {
        _uiState.update { it.copy(pendingConflicts = emptyList()) }
    }

    fun updateMemory(
        entry: MemoryEntry,
        newTitle: String,
        newContent: String,
        newCategory: String,
        newTags: String,
        newImportance: Int,
        newPinned: Boolean
    ) {
        viewModelScope.launch {
            repo.updateMemory(entry, newTitle, newContent, newCategory, newTags, newImportance, newPinned)
            _uiState.update { it.copy(statusBanner = "Updated '${newTitle.trim()}'") }
        }
    }

    fun togglePin(entry: MemoryEntry) {
        viewModelScope.launch { repo.togglePin(entry) }
    }

    fun deleteMemory(id: Long) {
        viewModelScope.launch {
            repo.deleteMemory(id)
            _uiState.update { it.copy(statusBanner = "Memory deleted.") }
        }
    }

    fun createLesson(
        title: String,
        subject: String,
        information: String,
        examples: String,
        relatedConcepts: String,
        question: String,
        expectedAnswer: String
    ) {
        if (title.isBlank() || information.isBlank()) return
        viewModelScope.launch {
            val lessonId = trainingDao.insertLesson(
                LessonEntity(
                    title = title.trim(),
                    subject = subject.trim().ifEmpty { "General" },
                    information = information.trim(),
                    examples = examples.trim(),
                    relatedConcepts = relatedConcepts.trim(),
                    question = question.trim(),
                    expectedAnswer = expectedAnswer.trim()
                )
            )
            // Also index into Permanent Memory Bank so RAG retrieves it offline across threads
            val fullBody = buildString {
                append(information.trim())
                if (examples.isNotBlank()) append("\nExamples: ${examples.trim()}")
                if (relatedConcepts.isNotBlank()) append("\nRelated: ${relatedConcepts.trim()}")
            }
            repo.saveMemory(
                title = title.trim(),
                content = fullBody,
                category = MemoryCategory.LESSON,
                tags = "${subject.trim().lowercase()}, lesson_$lessonId",
                sourceType = MemorySourceType.USER_SUPPLIED,
                verificationStatus = VerificationStatus.USER_CONFIRMED,
                importance = 4
            )
            _uiState.update { it.copy(statusBanner = "Lesson '${title.trim()}' saved & indexed into Permanent Memory.") }
        }
    }

    fun deleteLesson(id: Long) {
        viewModelScope.launch { trainingDao.deleteLesson(id) }
    }

    fun runKnowledgeQuiz(lesson: LessonEntity) {
        if (lesson.question.isBlank() || _uiState.value.quizRunningId != null) return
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
                    it.copy(statusBanner = "Load a local model in Settings -> Model Manager before running a quiz.")
                }
                return@launch
            }

            _uiState.update { it.copy(quizRunningId = lesson.id) }

            val retrieved = app.memoryRetriever.retrieveForQuery(lesson.question, maxResults = 5)
            val sysPrompt = buildString {
                appendLine("You are taking a memory recall and reasoning quiz.")
                appendLine("Answer using ONLY verified facts from [PERMANENT MEMORY CONTEXT]. If the answer is not in memory, say 'I do not know'.")
                if (retrieved.formattedBlock.isNotBlank()) {
                    appendLine()
                    appendLine(retrieved.formattedBlock)
                }
            }

            val res = app.inferenceEngine.generateStreaming(
                systemInstruction = sysPrompt,
                historyMessages = emptyList(),
                userPrompt = lesson.question,
                settings = settings,
                onChunk = {}
            )

            val answer = res.text.ifBlank { res.error ?: "No response" }
            val expectedTokens = lesson.expectedAnswer.lowercase()
                .split(Regex("[,\\s]+"))
                .filter { it.length >= 2 }
            val passed = expectedTokens.isNotEmpty() && expectedTokens.all { tok ->
                answer.contains(tok, ignoreCase = true)
            }

            trainingDao.insertQuizAttempt(
                QuizAttemptEntity(
                    lessonId = lesson.id,
                    question = lesson.question,
                    expectedAnswer = lesson.expectedAnswer,
                    modelAnswer = answer,
                    passedObjective = passed,
                    evaluationNotes = if (passed) {
                        "Objective keyword check matched all expected terms (${expectedTokens.joinToString(", ")})."
                    } else {
                        "Objective check missed one or more expected terms (${expectedTokens.joinToString(", ")})."
                    }
                )
            )
            _uiState.update {
                it.copy(
                    quizRunningId = null,
                    statusBanner = if (passed) "Quiz PASSED for '${lesson.title}'!" else "Quiz completed (review answer in history)."
                )
            }
        }
    }

    fun dismissBanner() {
        _uiState.update { it.copy(statusBanner = null) }
    }
}
