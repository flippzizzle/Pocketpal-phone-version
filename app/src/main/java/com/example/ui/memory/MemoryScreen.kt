package com.example.ui.memory

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Quiz
import androidx.compose.material.icons.filled.School
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.db.LessonEntity
import com.example.data.db.MemoryCategory
import com.example.data.db.MemoryEntry
import com.example.data.db.MemorySourceType
import com.example.data.db.QuizAttemptEntity
import org.json.JSONArray

@Composable
fun MemoryScreen(
    viewModel: MemoryAndTrainingViewModel
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val filteredMemories by viewModel.filteredMemories.collectAsStateWithLifecycle()
    val allMemories by viewModel.allMemories.collectAsStateWithLifecycle()
    val lessons by viewModel.lessons.collectAsStateWithLifecycle()
    val quizAttempts by viewModel.quizAttempts.collectAsStateWithLifecycle()

    var showCreateMemoryDialog by remember { mutableStateOf(false) }
    var editingMemory by remember { mutableStateOf<MemoryEntry?>(null) }
    var inspectingRevisions by remember { mutableStateOf<MemoryEntry?>(null) }
    var showCreateLessonDialog by remember { mutableStateOf(false) }

    Scaffold(
        floatingActionButton = {
            if (uiState.activeTab == MemorySubTab.BANK) {
                FloatingActionButton(
                    onClick = { showCreateMemoryDialog = true },
                    modifier = Modifier.testTag("add_memory_fab")
                ) {
                    Icon(Icons.Default.Add, contentDescription = "Add memory")
                }
            } else if (uiState.activeTab == MemorySubTab.TRAINING) {
                FloatingActionButton(
                    onClick = { showCreateLessonDialog = true },
                    modifier = Modifier.testTag("add_lesson_fab")
                ) {
                    Icon(Icons.Default.School, contentDescription = "Teach lesson")
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
                Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        MemorySubTab.entries.forEachIndexed { idx, tab ->
                            SegmentedButton(
                                selected = uiState.activeTab == tab,
                                onClick = { viewModel.setActiveTab(tab) },
                                shape = SegmentedButtonDefaults.itemShape(idx, MemorySubTab.entries.size),
                                modifier = Modifier.testTag("memory_subtab_${tab.name.lowercase()}")
                            ) {
                                Text(tab.label, maxLines = 1)
                            }
                        }
                    }
                }
            }

            uiState.statusBanner?.let { banner ->
                Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(banner, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = { viewModel.dismissBanner() }) { Text("OK") }
                    }
                }
            }

            when (uiState.activeTab) {
                MemorySubTab.BANK -> {
                    MemoryBankTab(
                        uiState = uiState,
                        memories = filteredMemories,
                        onSearchChanged = { viewModel.updateSearchQuery(it) },
                        onFilterChanged = { viewModel.setCategoryFilter(it) },
                        onTogglePin = { viewModel.togglePin(it) },
                        onEdit = { editingMemory = it },
                        onInspectRevisions = { inspectingRevisions = it },
                        onDelete = { viewModel.deleteMemory(it.id) }
                    )
                }
                MemorySubTab.TRAINING -> {
                    TrainingLabTab(
                        lessons = lessons,
                        attempts = quizAttempts,
                        quizRunningId = uiState.quizRunningId,
                        onRunQuiz = { viewModel.runKnowledgeQuiz(it) },
                        onDeleteLesson = { viewModel.deleteLesson(it.id) }
                    )
                }
                MemorySubTab.DASHBOARD -> {
                    LearningDashboardTab(
                        allMemories = allMemories,
                        lessons = lessons,
                        attempts = quizAttempts
                    )
                }
            }
        }
    }

    if (showCreateMemoryDialog) {
        MemoryEditorDialog(
            initial = null,
            onDismiss = { showCreateMemoryDialog = false },
            onConfirm = { title, content, cat, tags, imp, src ->
                showCreateMemoryDialog = false
                viewModel.requestCreateMemory(title, content, cat, tags, imp, src)
            }
        )
    }

    editingMemory?.let { target ->
        MemoryEditorDialog(
            initial = target,
            onDismiss = { editingMemory = null },
            onConfirm = { title, content, cat, tags, imp, _ ->
                editingMemory = null
                viewModel.updateMemory(target, title, content, cat.name, tags, imp, target.isPinned)
            }
        )
    }

    if (uiState.pendingConflicts.isNotEmpty()) {
        val top = uiState.pendingConflicts.first()
        AlertDialog(
            onDismissRequest = { viewModel.dismissConflict() },
            title = { Text("Similar / Conflicting Memory Found") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${top.reason}:", style = MaterialTheme.typography.labelLarge)
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Text(top.existing.title, fontWeight = FontWeight.Bold)
                            Text(top.existing.content, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Text("Supersede the older memory (preserving revision history) or save alongside?")
                }
            },
            confirmButton = {
                Button(onClick = { viewModel.resolveConflict(supersedeId = top.existing.id) }) {
                    Text("Supersede Old")
                }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { viewModel.resolveConflict(supersedeId = null) }) { Text("Save Both") }
                    TextButton(onClick = { viewModel.dismissConflict() }) { Text("Cancel") }
                }
            }
        )
    }

    inspectingRevisions?.let { mem ->
        val revisions = remember(mem.revisionHistoryJson) { parseRevisions(mem.revisionHistoryJson) }
        AlertDialog(
            onDismissRequest = { inspectingRevisions = null },
            title = { Text("Revision History: ${mem.title}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (revisions.isEmpty()) {
                        Text("No revision records yet.")
                    } else {
                        revisions.forEach { rev ->
                            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                                Column(modifier = Modifier.padding(8.dp)) {
                                    Text(rev.reason, style = MaterialTheme.typography.labelLarge)
                                    if (rev.previous.isNotBlank()) {
                                        Text("Before: ${rev.previous}", style = MaterialTheme.typography.bodySmall)
                                    }
                                    Text("After: ${rev.updated}", style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { inspectingRevisions = null }) { Text("Close") }
            }
        )
    }

    if (showCreateLessonDialog) {
        LessonEditorDialog(
            onDismiss = { showCreateLessonDialog = false },
            onSave = { t, s, i, ex, rel, q, a ->
                showCreateLessonDialog = false
                viewModel.createLesson(t, s, i, ex, rel, q, a)
            }
        )
    }
}

@Composable
private fun MemoryBankTab(
    uiState: MemoryUiState,
    memories: List<MemoryEntry>,
    onSearchChanged: (String) -> Unit,
    onFilterChanged: (String) -> Unit,
    onTogglePin: (MemoryEntry) -> Unit,
    onEdit: (MemoryEntry) -> Unit,
    onInspectRevisions: (MemoryEntry) -> Unit,
    onDelete: (MemoryEntry) -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = uiState.searchQuery,
            onValueChange = onSearchChanged,
            placeholder = { Text("Search memories, tags, facts...") },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp)
                .testTag("memory_search_input")
        )

        val filters = listOf(
            "ACTIVE" to "Active",
            "PINNED" to "Pinned",
            MemoryCategory.TAUGHT_FACT.name to "Facts",
            MemoryCategory.CORRECTION.name to "Corrections",
            MemoryCategory.PERSONAL_PREFERENCE.name to "Preferences",
            MemoryCategory.CODING_PATTERN.name to "Coding",
            MemoryCategory.RESEARCH_FINDING.name to "Research",
            "SUPERSEDED" to "Superseded"
        )
        LazyRow(
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            items(filters) { (key, label) ->
                FilterChip(
                    selected = uiState.selectedCategoryFilter == key,
                    onClick = { onFilterChanged(key) },
                    label = { Text(label) }
                )
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (memories.isEmpty()) {
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text("No memories in this view yet.", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Teach PocketPal in Chat (e.g. 'Remember that...') or tap + to add a permanent memory.",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }
            items(memories, key = { it.id }) { mem ->
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (mem.supersededById != null) {
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        }
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = mem.title,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(onClick = { onTogglePin(mem) }, modifier = Modifier.size(36.dp)) {
                                Icon(
                                    Icons.Default.PushPin,
                                    contentDescription = "Pin memory",
                                    tint = if (mem.isPinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            IconButton(onClick = { onInspectRevisions(mem) }, modifier = Modifier.size(36.dp)) {
                                Icon(Icons.Default.History, contentDescription = "Revision history")
                            }
                            IconButton(onClick = { onEdit(mem) }, modifier = Modifier.size(36.dp)) {
                                Icon(Icons.Default.Edit, contentDescription = "Edit memory")
                            }
                            IconButton(onClick = { onDelete(mem) }, modifier = Modifier.size(36.dp)) {
                                Icon(Icons.Default.Delete, contentDescription = "Delete memory")
                            }
                        }
                        Text(mem.content, style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "${mem.category} • ${mem.sourceType} • Imp ${mem.importance}/5 • Used ${mem.retrievalCount}x" +
                                if (mem.supersededById != null) " • SUPERSEDED" else "",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TrainingLabTab(
    lessons: List<LessonEntity>,
    attempts: List<QuizAttemptEntity>,
    quizRunningId: Long?,
    onRunQuiz: (LessonEntity) -> Unit,
    onDeleteLesson: (LessonEntity) -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Text("Structured Lessons & Quizzes", style = MaterialTheme.typography.titleMedium)
            Text(
                "Tap the graduation cap button to create a lesson with expected quiz answers. Lessons are indexed into Permanent Memory.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        items(lessons, key = { it.id }) { lesson ->
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(lesson.title, style = MaterialTheme.typography.titleMedium)
                            Text("Subject: ${lesson.subject}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                        IconButton(onClick = { onDeleteLesson(lesson) }) {
                            Icon(Icons.Default.Delete, contentDescription = "Delete lesson")
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(lesson.information, style = MaterialTheme.typography.bodySmall)
                    if (lesson.question.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        HorizontalDivider()
                        Spacer(Modifier.height(6.dp))
                        Text("Quiz: ${lesson.question}", style = MaterialTheme.typography.labelLarge)
                        Text("Expected keywords: ${lesson.expectedAnswer}", style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(6.dp))
                        Button(
                            onClick = { onRunQuiz(lesson) },
                            enabled = quizRunningId == null
                        ) {
                            if (quizRunningId == lesson.id) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(6.dp))
                                Text("Testing...")
                            } else {
                                Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Run Offline Quiz")
                            }
                        }
                    }
                }
            }
        }
        if (attempts.isNotEmpty()) {
            item {
                Spacer(Modifier.height(6.dp))
                Text("Recent Quiz Results", style = MaterialTheme.typography.titleMedium)
            }
            items(attempts.take(10), key = { it.id }) { attempt ->
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (attempt.passedObjective) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.errorContainer
                        }
                    )
                ) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                if (attempt.passedObjective) Icons.Default.CheckCircle else Icons.Default.Quiz,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (attempt.passedObjective) "PASSED (Objective)" else "FAILED (Objective)",
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                        Text("Q: ${attempt.question}", style = MaterialTheme.typography.bodySmall)
                        Text("Model: ${attempt.modelAnswer}", style = MaterialTheme.typography.bodySmall)
                        Text(attempt.evaluationNotes, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun LearningDashboardTab(
    allMemories: List<MemoryEntry>,
    lessons: List<LessonEntity>,
    attempts: List<QuizAttemptEntity>
) {
    val active = allMemories.filter { it.supersededById == null }
    val corrections = active.count { it.category == MemoryCategory.CORRECTION.name }
    val passedCount = attempts.count { it.passedObjective }
    val passRate = if (attempts.isEmpty()) 0 else (passedCount * 100) / attempts.size
    val topRetrieved = active.sortedByDescending { it.retrievalCount }.take(4)

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Measured Knowledge Totals", style = MaterialTheme.typography.titleMedium)
                    Text("Active Memories: ${active.size} (Total incl. history: ${allMemories.size})")
                    Text("Active Corrections: $corrections")
                    Text("Structured Lessons: ${lessons.size}")
                    Text("Knowledge Tests Run: ${attempts.size} • Objective Pass Rate: $passRate%")
                }
            }
        }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("How PocketPal Learns (RAG vs Retraining)", style = MaterialTheme.typography.labelLarge)
                    Text(
                        "Saving memories does not alter Gemma 4 E4B's neural network weights. Instead, PocketPal stores your facts, corrections, and lessons in a permanent SQLite database and retrieves the best-matching entries into the model's context window on every question—meaning your knowledge persists forever across app restarts and model swaps.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }
        if (topRetrieved.isNotEmpty()) {
            item { Text("Most Frequently Retrieved Memories", style = MaterialTheme.typography.titleMedium) }
            items(topRetrieved, key = { it.id }) { mem ->
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Row(modifier = Modifier.padding(10.dp).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(mem.title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        Text("${mem.retrievalCount}x", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
    }
}

@Composable
private fun MemoryEditorDialog(
    initial: MemoryEntry?,
    onDismiss: () -> Unit,
    onConfirm: (String, String, MemoryCategory, String, Int, MemorySourceType) -> Unit
) {
    var title by remember { mutableStateOf(initial?.title ?: "") }
    var content by remember { mutableStateOf(initial?.content ?: "") }
    var tags by remember { mutableStateOf(initial?.tags ?: "") }
    var category by remember {
        mutableStateOf(
            runCatching { MemoryCategory.valueOf(initial?.category ?: MemoryCategory.TAUGHT_FACT.name) }
                .getOrDefault(MemoryCategory.TAUGHT_FACT)
        )
    }
    var sourceType by remember {
        mutableStateOf(
            runCatching { MemorySourceType.valueOf(initial?.sourceType ?: MemorySourceType.USER_SUPPLIED.name) }
                .getOrDefault(MemorySourceType.USER_SUPPLIED)
        )
    }
    var importance by remember { mutableIntStateOf(initial?.importance ?: 3) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "Add Permanent Memory" else "Edit Memory") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Title / Subject") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("memory_title_input")
                )
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    label = { Text("Fact, Preference, or Instruction") },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth().testTag("memory_content_input")
                )
                OutlinedTextField(
                    value = tags,
                    onValueChange = { tags = it },
                    label = { Text("Tags (comma separated)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(MemoryCategory.entries) { cat ->
                        FilterChip(
                            selected = category == cat,
                            onClick = { category = cat },
                            label = { Text(cat.label) }
                        )
                    }
                }
                Text("Importance: $importance / 5", style = MaterialTheme.typography.labelMedium)
                Slider(
                    value = importance.toFloat(),
                    onValueChange = { importance = it.toInt().coerceIn(1, 5) },
                    valueRange = 1f..5f,
                    steps = 3
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(title, content, category, tags, importance, sourceType) },
                enabled = content.isNotBlank(),
                modifier = Modifier.testTag("save_memory_dialog_button")
            ) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
private fun LessonEditorDialog(
    onDismiss: () -> Unit,
    onSave: (String, String, String, String, String, String, String) -> Unit
) {
    var title by remember { mutableStateOf("") }
    var subject by remember { mutableStateOf("") }
    var info by remember { mutableStateOf("") }
    var examples by remember { mutableStateOf("") }
    var related by remember { mutableStateOf("") }
    var question by remember { mutableStateOf("") }
    var expected by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Teach a Structured Lesson") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("Lesson Title") }, singleLine = true)
                OutlinedTextField(value = subject, onValueChange = { subject = it }, label = { Text("Subject (e.g. HTML5, Dinosaurs)") }, singleLine = true)
                OutlinedTextField(value = info, onValueChange = { info = it }, label = { Text("Core Information") }, minLines = 2)
                OutlinedTextField(value = examples, onValueChange = { examples = it }, label = { Text("Examples (optional)") }, singleLine = true)
                OutlinedTextField(value = question, onValueChange = { question = it }, label = { Text("Quiz Question (optional)") }, singleLine = true)
                OutlinedTextField(value = expected, onValueChange = { expected = it }, label = { Text("Expected Answer Keywords") }, singleLine = true)
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(title, subject, info, examples, related, question, expected) },
                enabled = title.isNotBlank() && info.isNotBlank()
            ) { Text("Save Lesson") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

private data class RevisionItem(val reason: String, val previous: String, val updated: String)

private fun parseRevisions(json: String): List<RevisionItem> {
    return runCatching {
        val arr = JSONArray(json)
        List(arr.length()) { idx ->
            val o = arr.getJSONObject(idx)
            RevisionItem(
                reason = o.optString("reason"),
                previous = o.optString("previous"),
                updated = o.optString("updated")
            )
        }
    }.getOrDefault(emptyList())
}
