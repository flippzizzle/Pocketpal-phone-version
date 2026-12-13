package com.example.ui.chat

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.BookmarkAdded
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.PublicOff
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ai.EnginePhase
import com.example.data.db.ChatMessageEntity
import com.example.data.db.ConversationEntity
import com.example.data.prefs.AppSettings
import com.example.data.prefs.InternetMode
import com.example.research.WebCitation
import com.example.studio.CodeBundleExtractor
import com.example.studio.ExtractedCodeBundle
import com.example.ui.components.CompanionFaceBadge
import com.example.ui.theme.JetBrainsMonoFontFamily
import kotlinx.coroutines.launch
import org.json.JSONArray

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ChatScreen(
    viewModel: ChatViewModel,
    settings: AppSettings,
    onNavigateToModels: () -> Unit,
    onCreateProjectInStudio: (String, ExtractedCodeBundle) -> Unit
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val messages by viewModel.messages.collectAsStateWithLifecycle()
    val conversations by viewModel.filteredConversations.collectAsStateWithLifecycle()
    val engineMetrics by viewModel.engineMetrics.collectAsStateWithLifecycle()
    val installedModels by viewModel.installedModels.collectAsStateWithLifecycle()

    var input by remember { mutableStateOf("") }
    var showThreadsSheet by remember { mutableStateOf(false) }
    var editingMessage by remember { mutableStateOf<ChatMessageEntity?>(null) }
    var renamingConversation by remember { mutableStateOf<ConversationEntity?>(null) }

    val listState = rememberLazyListState()
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var autoFollowBottom by remember { mutableStateOf(true) }

    val attachFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.attachDocument(uri)
        }
    }

    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) {
                autoFollowBottom = false
            }
        }
    }

    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress to listState.canScrollForward }
            .collect { (scrolling, canScrollForward) ->
                if (!scrolling && !canScrollForward) {
                    autoFollowBottom = true
                }
            }
    }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            autoFollowBottom = true
            listState.scrollToItem(messages.lastIndex)
        }
    }

    LaunchedEffect(uiState.streamingText) {
        if (uiState.streamingText.isNotEmpty() && autoFollowBottom && !listState.isScrollInProgress && messages.isNotEmpty()) {
            listState.scrollToItem(messages.lastIndex, 1_000_000)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
    ) {
        // Compact functional top bar
        Surface(
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CompanionFaceBadge(phase = engineMetrics.phase, size = 38.dp)
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = settings.companionName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val statusLine = when (engineMetrics.phase) {
                        EnginePhase.READY -> "${engineMetrics.loadedModelName} • ${engineMetrics.activeBackend}"
                        EnginePhase.LOADING -> "Loading ${engineMetrics.loadedModelName}..."
                        EnginePhase.GENERATING -> "Generating locally..."
                        EnginePhase.ERROR -> "Engine error • Tap Setup"
                        EnginePhase.UNLOADED -> if (installedModels.isEmpty()) "No local model installed" else "Model idle • Tap Load"
                    }
                    Text(
                        text = statusLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (engineMetrics.phase == EnginePhase.READY || engineMetrics.phase == EnginePhase.GENERATING) {
                            MaterialTheme.colorScheme.secondary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clickable {
                            if (installedModels.isEmpty()) onNavigateToModels()
                            else viewModel.loadConfiguredModelIfNeeded()
                        }
                    )
                }

                // Internet mode badge
                AssistChip(
                    onClick = onNavigateToModels,
                    label = {
                        Text(
                            when (settings.internetMode) {
                                InternetMode.OFFLINE_ONLY -> "Offline"
                                InternetMode.ASK_FIRST -> "Web:Ask"
                                InternetMode.AUTOMATIC -> "Web:Auto"
                            },
                            style = MaterialTheme.typography.labelMedium
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = if (settings.internetMode == InternetMode.OFFLINE_ONLY) {
                                Icons.Default.PublicOff
                            } else {
                                Icons.Default.Public
                            },
                            contentDescription = "Internet mode",
                            modifier = Modifier.size(16.dp)
                        )
                    }
                )

                IconButton(
                    onClick = { showThreadsSheet = true },
                    modifier = Modifier.testTag("chat_history_button")
                ) {
                    Icon(Icons.Default.History, contentDescription = "Conversations")
                }

                IconButton(
                    onClick = { viewModel.createNewConversation() },
                    modifier = Modifier.testTag("new_chat_button")
                ) {
                    Icon(Icons.Default.Add, contentDescription = "New conversation")
                }
            }
        }

        // Model setup notice if no model is installed yet
        if (installedModels.isEmpty() && engineMetrics.phase != EnginePhase.READY) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.Memory, contentDescription = null)
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Offline Model Required (Gemma 4 E4B)",
                            style = MaterialTheme.typography.labelLarge
                        )
                        Text(
                            "Import or download a .litertlm model to run real local AI inference.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Button(
                        onClick = onNavigateToModels,
                        modifier = Modifier.testTag("setup_model_button")
                    ) {
                        Text("Setup")
                    }
                }
            }
        }

        uiState.statusBanner?.let { banner ->
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = banner,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = { viewModel.dismissBanner() }) {
                        Text("OK")
                    }
                }
            }
        }

        // Messages list with user-respecting auto-follow & Jump-to-bottom control
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (messages.isEmpty()) {
                    item {
                        EmptyChatGuide(
                            companionName = settings.companionName,
                            onQuickPrompt = { input = it }
                        )
                    }
                }

                itemsIndexed(messages, key = { _, msg -> msg.id }) { idx, msg ->
                    val displayText = if (uiState.isGenerating && msg.role == "assistant" && msg == messages.lastOrNull() && uiState.streamingText.isNotEmpty()) {
                        uiState.streamingText
                    } else {
                        msg.content
                    }
                    val precedingUserPrompt = if (idx > 0 && messages[idx - 1].role == "user") {
                        messages[idx - 1].content
                    } else {
                        null
                    }
                    ChatMessageCard(
                        message = msg,
                        displayContent = displayText,
                        precedingUserPrompt = precedingUserPrompt,
                        companionName = settings.companionName,
                        isLastAssistant = msg.role == "assistant" && msg == messages.lastOrNull(),
                        isGenerating = uiState.isGenerating,
                        onCopy = { clipboard.setText(AnnotatedString(displayText)) },
                        onEdit = { editingMessage = msg },
                        onRegenerate = { viewModel.regenerateLastResponse() },
                        onDelete = { viewModel.deleteMessage(msg.id) },
                        onInspectMemories = { viewModel.inspectUsedMemories(msg.usedMemoryIdsJson) },
                        onSaveCitationsToMemory = { viewModel.saveCitationsToMemory(it) },
                        onCreateProjectInStudio = onCreateProjectInStudio
                    )
                }
            }

            if (listState.canScrollForward && !autoFollowBottom) {
                SmallFloatingActionButton(
                    onClick = {
                        autoFollowBottom = true
                        if (messages.isNotEmpty()) {
                            scope.launch { listState.animateScrollToItem(messages.lastIndex, 1_000_000) }
                        }
                    },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(12.dp)
                        .testTag("jump_to_bottom_button")
                ) {
                    Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Jump to latest message")
                }
            }
        }

        // Pending Automatic Learning Proposal card
        uiState.pendingProposal?.let { proposal ->
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.BookmarkAdded, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (proposal.conflictingMemory != null) {
                                "Memory Update Detected (${proposal.category.label})"
                            } else {
                                "Save to Permanent Memory? (${proposal.category.label})"
                            },
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(proposal.content, style = MaterialTheme.typography.bodySmall)
                    proposal.conflictingMemory?.let { old ->
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Existing: \"${old.content}\"",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.8f)
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (proposal.conflictingMemory != null) {
                            Button(
                                onClick = { viewModel.acceptLearningProposal(supersedeConflict = true) },
                                modifier = Modifier.testTag("supersede_memory_button")
                            ) {
                                Text("Replace & Keep History")
                            }
                        } else {
                            Button(
                                onClick = { viewModel.acceptLearningProposal(supersedeConflict = false) },
                                modifier = Modifier.testTag("confirm_save_memory_button")
                            ) {
                                Text("Save")
                            }
                        }
                        TextButton(onClick = { viewModel.dismissLearningProposal() }) {
                            Text("Skip")
                        }
                    }
                }
            }
        }

        // Forget confirmation card
        if (uiState.pendingForgetCandidates.isNotEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        "Forget ${uiState.pendingForgetCandidates.size} matching memory item(s)?",
                        style = MaterialTheme.typography.labelLarge
                    )
                    uiState.pendingForgetCandidates.take(2).forEach {
                        Text("• ${it.title}: ${it.content}", style = MaterialTheme.typography.bodySmall)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            viewModel.confirmForgetMemories(uiState.pendingForgetCandidates.map { it.id })
                        }) { Text("Forget") }
                        TextButton(onClick = { viewModel.dismissForgetPrompt() }) { Text("Keep") }
                    }
                }
            }
        }

        // Web permission prompt if Ask First triggered
        uiState.pendingWebPermissionPrompt?.let { pendingQuery ->
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Allow one-time Wikimedia/Open-Meteo lookup for this question?",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = { viewModel.sendMessage(pendingQuery, grantWebPermissionOnce = true) }) {
                        Text("Allow")
                    }
                }
            }
        }

        // Composer bar
        Surface(
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 4.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                uiState.attachedDocument?.let { doc ->
                    Surface(
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(Icons.Default.AttachFile, contentDescription = null, modifier = Modifier.size(16.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(doc.fileName, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${doc.extractedText.length} chars • ${doc.chunks.size} chunk(s)", style = MaterialTheme.typography.labelSmall)
                            }
                            TextButton(
                                onClick = { viewModel.saveAttachedDocumentToMemory() },
                                modifier = Modifier.testTag("save_chat_attachment_memory_button")
                            ) {
                                Text("Save to Memory")
                            }
                            IconButton(onClick = { viewModel.clearAttachedDocument() }, modifier = Modifier.size(32.dp)) {
                                Icon(Icons.Default.Close, contentDescription = "Remove attachment", modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }

                Row(
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    IconButton(
                        onClick = {
                            attachFileLauncher.launch(
                                arrayOf("text/*", "application/pdf", "application/json", "application/xml", "*/*")
                            )
                        },
                        modifier = Modifier.size(48.dp).testTag("attach_chat_file_button")
                    ) {
                        Icon(Icons.Default.AttachFile, contentDescription = "Attach file for research")
                    }

                    if (settings.internetMode != InternetMode.OFFLINE_ONLY) {
                        FilterChip(
                            selected = uiState.webLookupForNextMessage,
                            onClick = { viewModel.toggleWebLookupForNextMessage() },
                            label = { Text("Web") },
                            leadingIcon = {
                                Icon(Icons.Default.Public, contentDescription = "Toggle web lookup", modifier = Modifier.size(16.dp))
                            },
                            modifier = Modifier.testTag("toggle_web_lookup_chip")
                        )
                    }

                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        placeholder = { Text("Ask, paste link, attach file, or build game...") },
                        maxLines = 5,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("chat_input")
                    )

                    if (uiState.isGenerating) {
                        FilledIconButton(
                            onClick = { viewModel.stopGeneration() },
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("stop_generation_button")
                        ) {
                            Icon(Icons.Default.Stop, contentDescription = "Stop generation")
                        }
                    } else {
                        FilledIconButton(
                            onClick = {
                                val prompt = input
                                input = ""
                                viewModel.sendMessage(prompt)
                            },
                            enabled = input.isNotBlank() || uiState.attachedDocument != null,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("send_message_button")
                        ) {
                            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send message")
                        }
                    }
                }
            }
        }
    }

    // Memory inspector dialog
    if (uiState.inspectedMemories.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { viewModel.closeMemoryInspector() },
            title = { Text("Memories Used in Response") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    uiState.inspectedMemories.forEach { mem ->
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                            Column(modifier = Modifier.padding(10.dp)) {
                                Text(mem.title, style = MaterialTheme.typography.labelLarge)
                                Text(mem.content, style = MaterialTheme.typography.bodySmall)
                                Text(
                                    "${mem.category} • ${mem.sourceType}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.closeMemoryInspector() }) { Text("Close") }
            }
        )
    }

    // Edit user message dialog
    editingMessage?.let { target ->
        var editedText by remember(target.id) { mutableStateOf(target.content) }
        AlertDialog(
            onDismissRequest = { editingMessage = null },
            title = { Text("Edit & Resend") },
            text = {
                OutlinedTextField(
                    value = editedText,
                    onValueChange = { editedText = it },
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(onClick = {
                    editingMessage = null
                    viewModel.editUserMessageAndResend(target, editedText)
                }) { Text("Resend") }
            },
            dismissButton = {
                TextButton(onClick = { editingMessage = null }) { Text("Cancel") }
            }
        )
    }

    // Conversations history sheet
    if (showThreadsSheet) {
        ModalBottomSheet(onDismissRequest = { showThreadsSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Conversations", style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = {
                        clipboard.setText(AnnotatedString(viewModel.buildExportMarkdown()))
                        showThreadsSheet = false
                    }) {
                        Text("Copy Markdown")
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = uiState.searchQuery,
                    onValueChange = { viewModel.updateSearchQuery(it) },
                    placeholder = { Text("Search conversations...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                LazyColumn(
                    modifier = Modifier.height(320.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(conversations, key = { it.id }) { conv ->
                        val selected = conv.id == uiState.activeConversationId
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = if (selected) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                }
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    viewModel.selectConversation(conv.id)
                                    showThreadsSheet = false
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    conv.title,
                                    style = MaterialTheme.typography.bodyLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(onClick = { renamingConversation = conv }) {
                                    Icon(Icons.Default.Edit, contentDescription = "Rename")
                                }
                                IconButton(onClick = { viewModel.deleteConversation(conv.id) }) {
                                    Icon(Icons.Default.Delete, contentDescription = "Delete")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    renamingConversation?.let { conv ->
        var newName by remember(conv.id) { mutableStateOf(conv.title) }
        AlertDialog(
            onDismissRequest = { renamingConversation = null },
            title = { Text("Rename Conversation") },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = {
                    viewModel.renameConversation(conv, newName)
                    renamingConversation = null
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { renamingConversation = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun EmptyChatGuide(
    companionName: String,
    onQuickPrompt: (String) -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                "$companionName Offline Lab (Galaxy S25 Ultra)",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                "Runs genuine local inference via LiteRT-LM, remembers facts & corrections permanently in SQLite, and helps code & debug HTML5 games in Studio.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            HorizontalDivider()
            Text("Try a prompt:", style = MaterialTheme.typography.labelLarge)
            val samples = listOf(
                "Remember that my favorite dinosaur is a Spinosaurus.",
                "Write a simple HTML5 Canvas bounce ball game.",
                "Explain how a game loop uses requestAnimationFrame."
            )
            samples.forEach { sample ->
                OutlinedButton(
                    onClick = { onQuickPrompt(sample) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(sample, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChatMessageCard(
    message: ChatMessageEntity,
    displayContent: String,
    precedingUserPrompt: String?,
    companionName: String,
    isLastAssistant: Boolean,
    isGenerating: Boolean,
    onCopy: () -> Unit,
    onEdit: () -> Unit,
    onRegenerate: () -> Unit,
    onDelete: () -> Unit,
    onInspectMemories: () -> Unit,
    onSaveCitationsToMemory: (List<WebCitation>) -> Unit,
    onCreateProjectInStudio: (String, ExtractedCodeBundle) -> Unit
) {
    val isUser = message.role == "user"
    val usedMemCount = remember(message.usedMemoryIdsJson) {
        runCatching { JSONArray(message.usedMemoryIdsJson).length() }.getOrDefault(0)
    }
    val citations = remember(message.citationsJson) { parseCitations(message.citationsJson) }
    val uriHandler = LocalUriHandler.current
    val extractedBundle = remember(displayContent, isGenerating) {
        if (isGenerating && isLastAssistant) null else CodeBundleExtractor.extract(displayContent)
    }

    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = if (isUser) Alignment.CenterEnd else Alignment.CenterStart
    ) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = if (isUser) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.widthIn(max = 580.dp)
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isUser) "You" else companionName,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (isUser) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.primary
                    )
                    if (!isUser && message.ttftMs > 0L) {
                        Text(
                            text = "${message.ttftMs}ms TTFT • ${"%.1f".format(message.tokensPerSec)} tok/s",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Spacer(Modifier.height(4.dp))
                MessageFormattedBody(text = displayContent)

                if (!isUser && (usedMemCount > 0 || citations.isNotEmpty())) {
                    Spacer(Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (usedMemCount > 0) {
                            AssistChip(
                                onClick = onInspectMemories,
                                label = { Text("Used $usedMemCount memory(s)") },
                                leadingIcon = {
                                    Icon(Icons.Default.Memory, contentDescription = null, modifier = Modifier.size(16.dp))
                                }
                            )
                        }
                        citations.forEach { cite ->
                            AssistChip(
                                onClick = { runCatching { uriHandler.openUri(cite.url) } },
                                label = { Text(cite.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                leadingIcon = {
                                    Icon(Icons.Default.Public, contentDescription = null, modifier = Modifier.size(16.dp))
                                }
                            )
                        }
                        if (citations.isNotEmpty()) {
                            AssistChip(
                                onClick = { onSaveCitationsToMemory(citations) },
                                label = { Text("Save to Memory") },
                                leadingIcon = {
                                    Icon(Icons.Default.BookmarkAdd, contentDescription = null, modifier = Modifier.size(16.dp))
                                }
                            )
                        }
                    }
                }

                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    IconButton(onClick = onCopy, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Default.ContentCopy, contentDescription = "Copy message", modifier = Modifier.size(16.dp))
                    }
                    if (isUser) {
                        IconButton(onClick = onEdit, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Default.Edit, contentDescription = "Edit message", modifier = Modifier.size(16.dp))
                        }
                    }
                    if (isLastAssistant && !isGenerating) {
                        IconButton(onClick = onRegenerate, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Default.Refresh, contentDescription = "Regenerate", modifier = Modifier.size(16.dp))
                        }
                    }
                    if (extractedBundle != null) {
                        val projectTitle = remember(extractedBundle, precedingUserPrompt) {
                            deriveStudioProjectTitle(extractedBundle, precedingUserPrompt)
                        }
                        val bundleNeedsRepair = remember(extractedBundle) {
                            extractedBundle.isWebProject && (
                                extractedBundle.recoveredFromUnclosedFence ||
                                    !com.example.studio.WebCodeValidator.isCompleteAndValid(extractedBundle.files)
                                )
                        }
                        TextButton(
                            onClick = { onCreateProjectInStudio(projectTitle, extractedBundle) },
                            modifier = Modifier.testTag("build_in_studio_button")
                        ) {
                            Icon(
                                imageVector = if (extractedBundle.isWebProject) Icons.Default.PlayArrow else Icons.Default.Code,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                when {
                                    extractedBundle.isNativeAnbernicProject ->
                                        "Save RG35XXSP App (${extractedBundle.files.size} files)"
                                    extractedBundle.isWebProject && bundleNeedsRepair ->
                                        "Repair & Run in Studio (${extractedBundle.files.size} file${if (extractedBundle.files.size == 1) "" else "s"})"
                                    extractedBundle.isWebProject ->
                                        "Build & Play in Studio (${extractedBundle.files.size} file${if (extractedBundle.files.size == 1) "" else "s"})"
                                    else -> "Open in Studio"
                                },
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }
                    IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete message", modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun MessageFormattedBody(text: String) {
    val parts = remember(text) { splitMarkdownCodeBlocks(text) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        parts.forEach { part ->
            if (part.isCode) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.background,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = part.content,
                        fontFamily = JetBrainsMonoFontFamily,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            } else if (part.content.isNotBlank()) {
                Text(
                    text = part.content,
                    style = MaterialTheme.typography.bodyLarge
                )
            }
        }
    }
}

private data class TextSegment(val content: String, val isCode: Boolean)

private fun splitMarkdownCodeBlocks(input: String): List<TextSegment> {
    if (!input.contains("```")) return listOf(TextSegment(input, false))
    val segments = mutableListOf<TextSegment>()
    val regex = Regex("```[a-zA-Z0-9_-]*\\n?([\\s\\S]*?)```")
    var lastIndex = 0
    for (match in regex.findAll(input)) {
        if (match.range.first > lastIndex) {
            segments.add(TextSegment(input.substring(lastIndex, match.range.first).trim(), false))
        }
        segments.add(TextSegment(match.groupValues[1].trim(), true))
        lastIndex = match.range.last + 1
    }
    if (lastIndex < input.length) {
        segments.add(TextSegment(input.substring(lastIndex).trim(), false))
    }
    return segments
}

private fun deriveStudioProjectTitle(bundle: ExtractedCodeBundle, prompt: String?): String {
    val html = bundle.files["index.html"]
    if (!html.isNullOrBlank()) {
        val titleMatch = Regex("<title>([^<]{2,40})</title>", RegexOption.IGNORE_CASE).find(html)
        val parsed = titleMatch?.groupValues?.get(1)?.trim()
        if (!parsed.isNullOrBlank()) return parsed
    }
    val cleanPrompt = prompt?.trim()?.take(28)?.replace(Regex("[^a-zA-Z0-9 _-]"), "")?.trim()
    return if (!cleanPrompt.isNullOrBlank()) cleanPrompt else "AI Studio Game"
}

private fun parseCitations(json: String): List<WebCitation> {
    return runCatching {
        val arr = JSONArray(json)
        List(arr.length()) { idx ->
            val o = arr.getJSONObject(idx)
            WebCitation(
                title = o.optString("title"),
                url = o.optString("url"),
                snippet = o.optString("snippet"),
                provider = o.optString("provider"),
                retrievedAt = o.optLong("retrievedAt")
            )
        }
    }.getOrDefault(emptyList())
}
