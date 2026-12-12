package com.example.ui.studio

import android.annotation.SuppressLint
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.studio.ConsoleSeverity
import com.example.studio.ProjectTemplate
import com.example.studio.RepairOutcomeStatus
import com.example.ui.theme.JetBrainsMonoFontFamily
import java.io.ByteArrayInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun StudioScreen(
    viewModel: StudioViewModel
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val projects by viewModel.projects.collectAsStateWithLifecycle()

    var showProjectPicker by remember { mutableStateOf(false) }
    var showNewProjectDialog by remember { mutableStateOf(false) }
    var showBuildGameDialog by remember { mutableStateOf(false) }
    var showNewFileDialog by remember { mutableStateOf(false) }
    var showExportMenu by remember { mutableStateOf(false) }
    var showHistoryDialog by remember { mutableStateOf(false) }
    var showSelfTestDialog by remember { mutableStateOf(false) }

    val exportHtmlLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/html")
    ) { uri ->
        if (uri != null) viewModel.exportStandaloneHtmlToUri(uri)
    }

    val exportZipLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) viewModel.exportProjectZipToUri(uri)
    }

    val exportErrorLogLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) viewModel.exportErrorLogTextToUri(uri)
    }

    val errorCount = remember(uiState.debugLogs, uiState.validationReport) {
        uiState.debugLogs.count { it.severity == ConsoleSeverity.ERROR } +
            (uiState.validationReport?.errors?.size ?: 0)
    }

    val projectBaseName = (uiState.selectedProject?.name ?: "game").replace(Regex("[^a-zA-Z0-9_-]"), "_")

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
    ) {
        // Studio Project & Action Toolbar
        Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box {
                        OutlinedButton(
                            onClick = { showProjectPicker = true },
                            modifier = Modifier.testTag("project_picker_button")
                        ) {
                            Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                uiState.selectedProject?.name ?: "Select Project",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        DropdownMenu(
                            expanded = showProjectPicker,
                            onDismissRequest = { showProjectPicker = false }
                        ) {
                            projects.forEach { proj ->
                                DropdownMenuItem(
                                    text = { Text(proj.name) },
                                    onClick = {
                                        showProjectPicker = false
                                        viewModel.openProject(proj)
                                    }
                                )
                            }
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text("+ New Template Project") },
                                onClick = {
                                    showProjectPicker = false
                                    showNewProjectDialog = true
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("+ Build Page / Game with AI") },
                                onClick = {
                                    showProjectPicker = false
                                    showBuildGameDialog = true
                                }
                            )
                        }
                    }

                    Spacer(Modifier.weight(1f))

                    IconButton(
                        onClick = { showHistoryDialog = true },
                        modifier = Modifier.testTag("checkpoints_history_button")
                    ) {
                        Icon(Icons.Default.History, contentDescription = "Checkpoints & Repair History")
                    }

                    IconButton(
                        onClick = { viewModel.saveCurrentFileAndRefreshPreview(switchToPreview = false) },
                        modifier = Modifier.testTag("save_file_button")
                    ) {
                        Icon(
                            Icons.Default.Save,
                            contentDescription = "Save file",
                            tint = if (uiState.hasUnsavedChanges) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurface
                        )
                    }

                    Box {
                        IconButton(
                            onClick = { showExportMenu = true },
                            modifier = Modifier.testTag("export_html_button")
                        ) {
                            Icon(Icons.Default.Download, contentDescription = "Export project")
                        }
                        DropdownMenu(
                            expanded = showExportMenu,
                            onDismissRequest = { showExportMenu = false }
                        ) {
                            if (uiState.targetPlatform != StudioTargetPlatform.RG35XXSP_NATIVE) {
                                DropdownMenuItem(
                                    text = { Text("Export Self-Contained .HTML") },
                                    leadingIcon = { Icon(Icons.Default.Download, contentDescription = null) },
                                    onClick = {
                                        showExportMenu = false
                                        exportHtmlLauncher.launch("$projectBaseName.html")
                                    }
                                )
                            }
                            DropdownMenuItem(
                                text = { Text("Export .ZIP Bundle (Source + Logs)") },
                                leadingIcon = { Icon(Icons.Default.Archive, contentDescription = null) },
                                onClick = {
                                    showExportMenu = false
                                    exportZipLauncher.launch("$projectBaseName.zip")
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Download error_log.txt") },
                                leadingIcon = { Icon(Icons.Default.Description, contentDescription = null) },
                                onClick = {
                                    showExportMenu = false
                                    exportErrorLogLauncher.launch("${projectBaseName}_error_log.txt")
                                }
                            )
                        }
                    }

                    IconButton(
                        onClick = { viewModel.deleteCurrentProject() },
                        enabled = projects.size > 1
                    ) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete project")
                    }
                }

                Spacer(Modifier.height(6.dp))

                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    SegmentedButton(
                        selected = uiState.activePane == StudioPane.CODE,
                        onClick = { viewModel.setActivePane(StudioPane.CODE) },
                        shape = SegmentedButtonDefaults.itemShape(0, 3),
                        icon = { Icon(Icons.Default.Code, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        modifier = Modifier.testTag("studio_tab_code")
                    ) { Text("Code") }

                    SegmentedButton(
                        selected = uiState.activePane == StudioPane.PREVIEW,
                        onClick = { viewModel.setActivePane(StudioPane.PREVIEW) },
                        shape = SegmentedButtonDefaults.itemShape(1, 3),
                        icon = { Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        modifier = Modifier.testTag("studio_tab_preview")
                    ) { Text("Preview") }

                    SegmentedButton(
                        selected = uiState.activePane == StudioPane.AI_DEBUG,
                        onClick = { viewModel.setActivePane(StudioPane.AI_DEBUG) },
                        shape = SegmentedButtonDefaults.itemShape(2, 3),
                        icon = { Icon(Icons.Default.BugReport, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        modifier = Modifier.testTag("studio_tab_debug")
                    ) {
                        Text(if (errorCount > 0) "Debug ($errorCount)" else "Debug & AI")
                    }
                }
            }
        }

        uiState.statusMessage?.let { msg ->
            Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(msg, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = { viewModel.dismissStatus() }) { Text("OK") }
                }
            }
        }

        // Keep LivePreviewPane mounted at full viewport dimensions so autonomous repair & self-test
        // can execute real WebView smoke checks without tab-switching flicker.
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val isPreviewVisible = uiState.activePane == StudioPane.PREVIEW
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .alpha(if (isPreviewVisible) 1f else 0f)
            ) {
                LivePreviewPane(
                    html = uiState.previewHtml,
                    verificationToken = uiState.previewVerificationToken,
                    projectFiles = uiState.allProjectFiles,
                    isVisiblePane = isPreviewVisible,
                    reloadNonce = uiState.previewNonce,
                    errorCount = errorCount,
                    lastVerification = uiState.lastVerification,
                    targetPlatform = uiState.targetPlatform,
                    rg35xxspPadEnabled = uiState.rg35xxspPadEnabled,
                    onTogglePad = { viewModel.toggleRg35xxspPad() },
                    onReload = { viewModel.reloadPreview() },
                    onOpenDebug = { viewModel.setActivePane(StudioPane.AI_DEBUG) },
                    onConsoleLog = { sev, msg, src, line -> viewModel.appendDebugLog(sev, msg, src, line) },
                    onSmokeTestCompleted = { nonce, token, json -> viewModel.onPreviewSmokeTestCompleted(nonce, token, json) }
                )
            }

            if (uiState.activePane == StudioPane.CODE) {
                Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
                    CodeEditorPane(
                        uiState = uiState,
                        onSelectFile = { viewModel.selectFile(it) },
                        onJumpToError = { file, line -> viewModel.jumpToFileAndLine(file, line) },
                        onAddFile = { showNewFileDialog = true },
                        onDeleteFile = { viewModel.deleteFile(it) },
                        onTextChanged = { viewModel.onEditorTextChanged(it) },
                        onRunPreview = { viewModel.reloadPreview() },
                        onUndo = { viewModel.undoLastAiApply() },
                        onOpenDebug = { viewModel.setActivePane(StudioPane.AI_DEBUG) }
                    )
                }
            } else if (uiState.activePane == StudioPane.AI_DEBUG) {
                Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
                    DebugAndAiPane(
                        uiState = uiState,
                        onTargetPlatformChanged = { viewModel.setTargetPlatform(it) },
                        onToggleCodingPreset = { viewModel.toggleCodingPreset() },
                        onFilterChanged = { viewModel.setSeverityFilter(it) },
                        onClearLogs = { viewModel.clearDebugLogs() },
                        onExportLogTxt = { exportErrorLogLauncher.launch("${projectBaseName}_error_log.txt") },
                        onOpenBuildGame = { showBuildGameDialog = true },
                        onOpenHistory = { showHistoryDialog = true },
                        onOpenSelfTest = { showSelfTestDialog = true },
                        onJumpToError = { file, line -> viewModel.jumpToFileAndLine(file, line) },
                        onPromptChanged = { viewModel.updateAiPrompt(it) },
                        onAskAi = { viewModel.askAiCodingAssistant(it) },
                        onAutoFix = {
                            viewModel.runAutonomousAiFix(
                                "Diagnose and fix all static validation and runtime console errors cleanly."
                            )
                        },
                        onStopAi = { viewModel.stopAiCodingAssistant() },
                        onApplyCode = { viewModel.applyAiExtractedCode() },
                        onRollbackCheckpoint = { viewModel.rollbackToCheckpoint(it) }
                    )
                }
            }
        }
    }

    if (showNewProjectDialog) {
        var name by remember { mutableStateOf("") }
        var selectedTemplate by remember { mutableStateOf(ProjectTemplate.RG35XXSP_PROCEDURAL_HTML) }
        AlertDialog(
            onDismissRequest = { showNewProjectDialog = false },
            title = { Text("New Game / RG35XXSP Project") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("Project Name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("new_project_name_input")
                    )
                    Text("Template:", style = MaterialTheme.typography.labelLarge)
                    ProjectTemplate.entries.forEach { tpl ->
                        FilterChip(
                            selected = selectedTemplate == tpl,
                            onClick = { selectedTemplate = tpl },
                            label = { Text(tpl.label) },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Text(
                        selectedTemplate.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.createProject(name.ifBlank { "My HTML Game" }, "", selectedTemplate)
                        showNewProjectDialog = false
                    },
                    modifier = Modifier.testTag("create_project_confirm_button")
                ) { Text("Create") }
            },
            dismissButton = {
                TextButton(onClick = { showNewProjectDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showNewFileDialog) {
        var fileName by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showNewFileDialog = false },
            title = { Text("New Project File") },
            text = {
                OutlinedTextField(
                    value = fileName,
                    onValueChange = { fileName = it },
                    label = { Text("e.g. levels.js or sprites.css") },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = {
                    viewModel.createNewFile(fileName)
                    showNewFileDialog = false
                }) { Text("Create") }
            },
            dismissButton = {
                TextButton(onClick = { showNewFileDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showHistoryDialog) {
        AlertDialog(
            onDismissRequest = { showHistoryDialog = false },
            title = { Text("Checkpoints & Repair History") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Project Checkpoints (${uiState.checkpoints.size}):", style = MaterialTheme.typography.labelLarge)
                    if (uiState.checkpoints.isEmpty()) {
                        Text("No checkpoints created yet.", style = MaterialTheme.typography.bodySmall)
                    } else {
                        uiState.checkpoints.take(8).forEach { cp ->
                            val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(cp.createdAt))
                            Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("$ts • ${cp.fileCount} files", style = MaterialTheme.typography.labelMedium)
                                        Text(cp.reason, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                    TextButton(onClick = {
                                        viewModel.rollbackToCheckpoint(cp.id)
                                        showHistoryDialog = false
                                    }) { Text("Restore") }
                                }
                            }
                        }
                    }

                    HorizontalDivider()
                    val attempts = uiState.debugHistory?.repairAttempts.orEmpty()
                    Text("Persistent Repair Attempts (${attempts.size}):", style = MaterialTheme.typography.labelLarge)
                    if (attempts.isEmpty()) {
                        Text("No automated repair attempts recorded yet.", style = MaterialTheme.typography.bodySmall)
                    } else {
                        attempts.takeLast(8).reversed().forEach { att ->
                            Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(8.dp)) {
                                Column(modifier = Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("${att.status.label} (${att.iterationCount} iter)", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                                    Text("Before: ${att.preErrorSignatures.size} -> After: ${att.postErrorSignatures.size} errors", style = MaterialTheme.typography.bodySmall)
                                    Text(att.summary, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showHistoryDialog = false }) { Text("Close") }
            }
        )
    }

    if (showSelfTestDialog) {
        AlertDialog(
            onDismissRequest = { if (!uiState.isRunningSelfTest) showSelfTestDialog = false },
            title = { Text("Gemma 4 E4B Deliberate-Bug Self-Test") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "Runs 3 real temporary projects containing deliberately injected HTML, CSS, and JavaScript bugs through your actual loaded Gemma 4 E4B model + live WebView smoke verification (zero simulated AI).",
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (uiState.isRunningSelfTest) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    if (uiState.selfTestStatus.isNotBlank()) {
                        Text(uiState.selfTestStatus, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.secondary)
                    }
                    uiState.selfTestResults.forEach { res ->
                        Surface(
                            color = if (res.passed) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.errorContainer,
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Column(modifier = Modifier.fillMaxWidth().padding(8.dp)) {
                                Text(
                                    "${if (res.passed) "PASS" else "FAIL"}: ${res.name}",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    "${res.outcomeStatus.label} | Errors ${res.preErrorsCount} -> ${res.postErrorsCount}",
                                    style = MaterialTheme.typography.labelSmall
                                )
                                Text(res.details, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                if (uiState.isRunningSelfTest) {
                    Button(onClick = { viewModel.cancelSelfTestSuite() }) { Text("Stop") }
                } else {
                    Button(
                        onClick = { viewModel.runGemmaSelfTestSuite() },
                        modifier = Modifier.testTag("run_gemma_selftest_button")
                    ) { Text("Run Real Test") }
                }
            },
            dismissButton = {
                if (!uiState.isRunningSelfTest) {
                    TextButton(onClick = { showSelfTestDialog = false }) { Text("Close") }
                }
            }
        )
    }

    if (showBuildGameDialog) {
        var gameTitle by remember { mutableStateOf("") }
        var gameIdea by remember { mutableStateOf("") }
        var selectedPlatform by remember { mutableStateOf(uiState.targetPlatform) }
        AlertDialog(
            onDismissRequest = { showBuildGameDialog = false },
            title = { Text("AI Studio Builder") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "PocketPal generates complete HTML/CSS/JS pages, games, or Anbernic RG35XXSP apps using the Coding Preset, validates syntax, and runs live Preview verification.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = gameTitle,
                        onValueChange = { gameTitle = it },
                        label = { Text("Project Name") },
                        placeholder = { Text("e.g. Pixel Dungeon or Habit Tracker") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("build_game_name_input")
                    )
                    OutlinedTextField(
                        value = gameIdea,
                        onValueChange = { gameIdea = it },
                        label = { Text("What should PocketPal build?") },
                        placeholder = { Text("Procedural 4x4 puzzle game, retro RG35XXSP shooter, or responsive web dashboard") },
                        minLines = 3,
                        maxLines = 5,
                        modifier = Modifier.fillMaxWidth().testTag("build_game_idea_input")
                    )
                    Text("Target Platform:", style = MaterialTheme.typography.labelLarge)
                    StudioTargetPlatform.entries.forEach { plat ->
                        FilterChip(
                            selected = selectedPlatform == plat,
                            onClick = { selectedPlatform = plat },
                            label = { Text(plat.label) },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val idea = gameIdea.trim().ifEmpty { "Interactive ${selectedPlatform.label} project called ${gameTitle.ifBlank { "Studio Creation" }}" }
                        showBuildGameDialog = false
                        viewModel.runBuildNewGameWithAi(gameTitle, idea, selectedPlatform)
                    },
                    modifier = Modifier.testTag("build_game_confirm_button")
                ) { Text("Build & Verify") }
            },
            dismissButton = {
                TextButton(onClick = { showBuildGameDialog = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun CodeEditorPane(
    uiState: StudioUiState,
    onSelectFile: (String) -> Unit,
    onJumpToError: (String, Int?) -> Unit,
    onAddFile: () -> Unit,
    onDeleteFile: (String) -> Unit,
    onTextChanged: (String) -> Unit,
    onRunPreview: () -> Unit,
    onUndo: () -> Unit,
    onOpenDebug: () -> Unit
) {
    var editorFieldValue by remember(uiState.activeFileName) {
        mutableStateOf(TextFieldValue(uiState.editorText))
    }

    LaunchedEffect(uiState.editorText, uiState.activeFileName) {
        if (editorFieldValue.text != uiState.editorText) {
            val safePos = editorFieldValue.selection.start.coerceIn(0, uiState.editorText.length)
            editorFieldValue = TextFieldValue(uiState.editorText, TextRange(safePos))
        }
    }

    LaunchedEffect(uiState.editorJumpNonce, uiState.editorTargetLine, uiState.activeFileName) {
        val targetLine = uiState.editorTargetLine ?: return@LaunchedEffect
        val text = uiState.editorText
        var offset = 0
        var line = 1
        while (line < targetLine && offset < text.length) {
            val nl = text.indexOf('\n', startIndex = offset)
            if (nl < 0) {
                offset = text.length
                break
            }
            offset = nl + 1
            line++
        }
        val clamped = offset.coerceIn(0, text.length)
        editorFieldValue = TextFieldValue(text, TextRange(clamped))
    }

    Column(modifier = Modifier.fillMaxSize()) {
        LazyRow(
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            items(uiState.files, key = { it.name }) { file ->
                val selected = file.name == uiState.activeFileName
                FilterChip(
                    selected = selected,
                    onClick = { onSelectFile(file.name) },
                    label = { Text(file.name, fontFamily = JetBrainsMonoFontFamily) },
                    trailingIcon = if (selected && file.name != "index.html") {
                        {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = "Delete ${file.name}",
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    } else null
                )
            }
            item {
                AssistChip(
                    onClick = onAddFile,
                    label = { Text("File") },
                    leadingIcon = { Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp)) }
                )
            }
            if (uiState.checkpoints.isNotEmpty() || uiState.previousEditorText != null) {
                item {
                    AssistChip(
                        onClick = onUndo,
                        label = { Text("Rollback") },
                        leadingIcon = { Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    )
                }
            }
        }

        val quickSymbols = listOf("<", ">", "/", "{", "}", "(", ")", ";", "=", "\"", "'", "=>")
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            quickSymbols.forEach { sym ->
                Surface(
                    onClick = {
                        val current = editorFieldValue
                        val start = minOf(current.selection.start, current.selection.end).coerceIn(0, current.text.length)
                        val end = maxOf(current.selection.start, current.selection.end).coerceIn(start, current.text.length)
                        val updatedText = current.text.substring(0, start) + sym + current.text.substring(end)
                        val newCursor = start + sym.length
                        editorFieldValue = TextFieldValue(updatedText, TextRange(newCursor))
                        onTextChanged(updatedText)
                    },
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surface
                ) {
                    Text(
                        text = sym,
                        fontFamily = JetBrainsMonoFontFamily,
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }
        }

        val lineCount = remember(uiState.editorText) { uiState.editorText.count { it == '\n' } + 1 }
        val staticErrors = uiState.validationReport?.errors.orEmpty()
        val runtimeErrors = remember(uiState.debugLogs) {
            uiState.debugLogs.filter { it.severity == ConsoleSeverity.ERROR }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "${uiState.activeFileName} • $lineCount lines",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (staticErrors.isNotEmpty() || runtimeErrors.isNotEmpty()) {
                    Text(
                        "${staticErrors.size + runtimeErrors.size} error(s) — tap chip to jump or open Debug",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.clickable { onOpenDebug() }
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (uiState.activeFileName != "index.html") {
                    TextButton(onClick = { onDeleteFile(uiState.activeFileName) }) {
                        Text("Delete File", style = MaterialTheme.typography.labelMedium)
                    }
                }
                Button(
                    onClick = onRunPreview,
                    modifier = Modifier.testTag("run_preview_button")
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Save & Run")
                }
            }
        }

        if (staticErrors.isNotEmpty() || runtimeErrors.isNotEmpty()) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(staticErrors.take(5)) { err ->
                    val loc = if (err.line != null) "${err.fileName}:${err.line}" else err.fileName
                    AssistChip(
                        onClick = { onJumpToError(err.fileName, err.line) },
                        label = { Text(loc, fontFamily = JetBrainsMonoFontFamily, style = MaterialTheme.typography.labelSmall) }
                    )
                }
                items(runtimeErrors.take(4)) { log ->
                    if (log.mappedFile.isNotBlank()) {
                        AssistChip(
                            onClick = { onJumpToError(log.mappedFile, log.mappedLine) },
                            label = { Text(log.displayLocation, fontFamily = JetBrainsMonoFontFamily, style = MaterialTheme.typography.labelSmall) }
                        )
                    }
                }
            }
        }

        OutlinedTextField(
            value = editorFieldValue,
            onValueChange = { nextVal ->
                val textChanged = nextVal.text != editorFieldValue.text
                editorFieldValue = nextVal
                if (textChanged) {
                    onTextChanged(nextVal.text)
                }
            },
            textStyle = TextStyle(
                fontFamily = JetBrainsMonoFontFamily,
                fontSize = 13.sp,
                lineHeight = 19.sp
            ),
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp)
                .testTag("code_editor_input")
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun LivePreviewPane(
    html: String,
    verificationToken: String,
    projectFiles: Map<String, String>,
    isVisiblePane: Boolean,
    reloadNonce: Int,
    errorCount: Int,
    lastVerification: com.example.studio.PreviewVerificationResult?,
    targetPlatform: StudioTargetPlatform,
    rg35xxspPadEnabled: Boolean,
    onTogglePad: () -> Unit,
    onReload: () -> Unit,
    onOpenDebug: () -> Unit,
    onConsoleLog: (ConsoleSeverity, String, String, Int?) -> Unit,
    onSmokeTestCompleted: (Int, String?, String?) -> Unit
) {
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    val completedReportNonce = remember { mutableStateOf(-1) }
    val latestNonce by rememberUpdatedState(reloadNonce)
    val latestToken by rememberUpdatedState(verificationToken)
    val latestProjectFiles by rememberUpdatedState(projectFiles)
    val latestConsoleLog by rememberUpdatedState(onConsoleLog)
    val latestSmokeCompleted by rememberUpdatedState(onSmokeTestCompleted)

    fun sendVirtualKey(code: String, down: Boolean) {
        val type = if (down) "keydown" else "keyup"
        val js = "window.dispatchEvent(new KeyboardEvent('$type', {code: '$code', key: '$code', bubbles: true}));"
        webViewRef?.evaluateJavascript(js, null)
    }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.apply {
                stopLoading()
                loadUrl("about:blank")
                destroy()
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                .padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    if (targetPlatform == StudioTargetPlatform.RG35XXSP_NATIVE) {
                        "RG35XXSP Native Preflight"
                    } else if (rg35xxspPadEnabled) {
                        "RG35XXSP 4:3 Simulator"
                    } else {
                        "Sandboxed HTML5 Runtime"
                    },
                    style = MaterialTheme.typography.labelMedium
                )
                lastVerification?.let { v ->
                    Text(
                        if (v.passed) "Verified OK • ${v.nonZeroCanvasCount}/${v.canvasCount} canvas • ${v.domNodeCount} nodes"
                        else "Check failed • ${v.functionalCheckNotes.firstOrNull().orEmpty()}",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (v.passed) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (targetPlatform != StudioTargetPlatform.RG35XXSP_NATIVE) {
                    FilterChip(
                        selected = rg35xxspPadEnabled,
                        onClick = onTogglePad,
                        label = { Text("4:3 Pad") },
                        leadingIcon = { Icon(Icons.Default.SportsEsports, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        modifier = Modifier.testTag("toggle_rg35xxsp_pad_chip")
                    )
                }
                AssistChip(
                    onClick = onOpenDebug,
                    label = { Text(if (errorCount > 0) "Err: $errorCount" else "Console") },
                    leadingIcon = { Icon(Icons.Default.BugReport, contentDescription = null, modifier = Modifier.size(16.dp)) }
                )
                IconButton(onClick = onReload) {
                    Icon(Icons.Default.Refresh, contentDescription = "Reload & Verify preview")
                }
            }
        }

        Box(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            AndroidView(
                modifier = if (rg35xxspPadEnabled && targetPlatform != StudioTargetPlatform.RG35XXSP_NATIVE) {
                    Modifier.fillMaxWidth().aspectRatio(4f / 3f).testTag("html_preview_webview")
                } else {
                    Modifier.fillMaxSize().testTag("html_preview_webview")
                },
                factory = { ctx ->
                    WebView(ctx).apply {
                        webViewRef = this
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.cacheMode = WebSettings.LOAD_NO_CACHE

                        addJavascriptInterface(
                            object {
                                @JavascriptInterface
                                fun postLog(level: String, message: String, sourceHint: String) {
                                    val sev = when (level.uppercase()) {
                                        "ERROR" -> ConsoleSeverity.ERROR
                                        "WARN" -> ConsoleSeverity.WARN
                                        else -> ConsoleSeverity.LOG
                                    }
                                    post { latestConsoleLog(sev, message, sourceHint, null) }
                                }

                                @JavascriptInterface
                                fun reportVerification(token: String, payloadJson: String) {
                                    val capturedNonce = latestNonce
                                    post {
                                        if (capturedNonce == latestNonce && completedReportNonce.value != capturedNonce) {
                                            completedReportNonce.value = capturedNonce
                                            latestSmokeCompleted(capturedNonce, token, payloadJson)
                                        }
                                    }
                                }
                            },
                            "PocketPalDebug"
                        )

                        webChromeClient = object : WebChromeClient() {
                            override fun onConsoleMessage(cm: ConsoleMessage): Boolean {
                                val sev = when (cm.messageLevel()) {
                                    ConsoleMessage.MessageLevel.ERROR -> ConsoleSeverity.ERROR
                                    ConsoleMessage.MessageLevel.WARNING -> ConsoleSeverity.WARN
                                    else -> ConsoleSeverity.LOG
                                }
                                val lineNum = cm.lineNumber().takeIf { it > 0 }
                                latestConsoleLog(sev, cm.message(), "line ${cm.lineNumber()}", lineNum)
                                return true
                            }
                        }

                        webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(
                                view: WebView,
                                request: WebResourceRequest
                            ): WebResourceResponse? {
                                val rawUrl = request.url?.toString().orEmpty()
                                val lower = rawUrl.lowercase()
                                if (lower.endsWith("/favicon.ico") || lower.contains("favicon.ico")) {
                                    return WebResourceResponse("image/x-icon", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                                }
                                if (lower.startsWith("https://pocketpal.local/")) {
                                    val relPath = rawUrl.substringAfter("https://pocketpal.local/")
                                        .substringBefore('?')
                                        .substringBefore('#')
                                        .trimStart('/')
                                    val localContent = latestProjectFiles[relPath]
                                    if (localContent != null) {
                                        val mime = when (relPath.substringAfterLast('.', "").lowercase()) {
                                            "html", "htm" -> "text/html"
                                            "css" -> "text/css"
                                            "js" -> "application/javascript"
                                            "json" -> "application/json"
                                            "svg" -> "image/svg+xml"
                                            else -> "text/plain"
                                        }
                                        return WebResourceResponse(mime, "UTF-8", ByteArrayInputStream(localContent.toByteArray(Charsets.UTF_8)))
                                    }
                                } else if (lower.startsWith("http://") || lower.startsWith("https://")) {
                                    // Keep preview 100% offline-sandboxed so stray external requests never hang
                                    return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                                }
                                return super.shouldInterceptRequest(view, request)
                            }

                            override fun onReceivedError(
                                view: WebView,
                                request: WebResourceRequest,
                                error: WebResourceError
                            ) {
                                val url = request.url?.toString().orEmpty()
                                if (url.contains("favicon.ico", ignoreCase = true)) return
                                latestConsoleLog(
                                    ConsoleSeverity.ERROR,
                                    error.description?.toString() ?: "WebView load error",
                                    url,
                                    null
                                )
                            }

                            override fun onPageFinished(view: WebView, url: String?) {
                                super.onPageFinished(view, url)
                                val scheduledNonce = latestNonce
                                val scheduledToken = latestToken
                                if (scheduledToken.isNotBlank()) {
                                    view.postDelayed(
                                        {
                                            if (scheduledNonce == latestNonce) {
                                                view.evaluateJavascript(
                                                    "(function(){ var r = window['__ppRun_$scheduledToken']; if (r && typeof r.run === 'function') { r.run(); return 'started'; } return 'missing'; })();",
                                                    null
                                                )
                                            }
                                        },
                                        120L
                                    )
                                    view.postDelayed(
                                        {
                                            if (scheduledNonce == latestNonce && completedReportNonce.value != scheduledNonce) {
                                                completedReportNonce.value = scheduledNonce
                                                latestSmokeCompleted(
                                                    scheduledNonce,
                                                    "",
                                                    "{\"readyState\":\"bridge_missing\",\"domNodeCount\":0}"
                                                )
                                            }
                                        },
                                        1700L
                                    )
                                } else {
                                    view.postDelayed(
                                        {
                                            if (scheduledNonce == latestNonce && completedReportNonce.value != scheduledNonce) {
                                                view.evaluateJavascript(
                                                    "(function(){ return JSON.stringify({ readyState: document.readyState, domNodeCount: document.body ? document.body.querySelectorAll('*').length : 0, canvasCount: 0, nonZeroCanvasCount: 0, context2dOk: true, canvasPainted: true, frameTickOk: true }); })();"
                                                ) { raw ->
                                                    completedReportNonce.value = scheduledNonce
                                                    latestSmokeCompleted(scheduledNonce, "", raw)
                                                }
                                            }
                                        },
                                        250L
                                    )
                                }
                            }
                        }
                    }
                },
                update = { webView ->
                    val targetVis = if (isVisiblePane) View.VISIBLE else View.INVISIBLE
                    if (webView.visibility != targetVis) {
                        webView.visibility = targetVis
                    }
                    webView.isEnabled = isVisiblePane
                    webView.isFocusable = isVisiblePane
                    webView.isFocusableInTouchMode = isVisiblePane

                    val tag = "nonce:$reloadNonce:${html.hashCode()}"
                    if (webView.tag != tag && html.isNotEmpty()) {
                        webView.tag = tag
                        webView.loadDataWithBaseURL("https://pocketpal.local/", html, "text/html", "UTF-8", null)
                    }
                }
            )
        }

        if (rg35xxspPadEnabled && targetPlatform != StudioTargetPlatform.RG35XXSP_NATIVE) {
            Surface(color = MaterialTheme.colorScheme.surfaceVariant, tonalElevation = 4.dp) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        HandheldKeyButton("▲", "ArrowUp", ::sendVirtualKey)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            HandheldKeyButton("◀", "ArrowLeft", ::sendVirtualKey)
                            HandheldKeyButton("▶", "ArrowRight", ::sendVirtualKey)
                        }
                        HandheldKeyButton("▼", "ArrowDown", ::sendVirtualKey)
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        HandheldKeyButton("SELECT", "Shift", ::sendVirtualKey)
                        HandheldKeyButton("START", "Enter", ::sendVirtualKey)
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        HandheldKeyButton("X", "KeyX", ::sendVirtualKey, filled = true)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            HandheldKeyButton("Y", "KeyA", ::sendVirtualKey, filled = true)
                            HandheldKeyButton("A", "KeyZ", ::sendVirtualKey, filled = true)
                        }
                        HandheldKeyButton("B", "KeyS", ::sendVirtualKey, filled = true)
                    }
                }
            }
        }
    }
}

@Composable
private fun HandheldKeyButton(
    label: String,
    keyCode: String,
    onKeyEvent: (String, Boolean) -> Unit,
    filled: Boolean = false
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (filled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface,
        tonalElevation = 2.dp,
        modifier = Modifier.pointerInput(keyCode) {
            detectTapGestures(
                onPress = {
                    onKeyEvent(keyCode, true)
                    try {
                        awaitRelease()
                    } finally {
                        onKeyEvent(keyCode, false)
                    }
                }
            )
        }
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = if (filled) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
        )
    }
}

@Composable
private fun DebugAndAiPane(
    uiState: StudioUiState,
    onTargetPlatformChanged: (StudioTargetPlatform) -> Unit,
    onToggleCodingPreset: () -> Unit,
    onFilterChanged: (ConsoleSeverity?) -> Unit,
    onClearLogs: () -> Unit,
    onExportLogTxt: () -> Unit,
    onOpenBuildGame: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenSelfTest: () -> Unit,
    onJumpToError: (String, Int?) -> Unit,
    onPromptChanged: (String) -> Unit,
    onAskAi: (String?) -> Unit,
    onAutoFix: () -> Unit,
    onStopAi: () -> Unit,
    onApplyCode: () -> Unit,
    onRollbackCheckpoint: (String) -> Unit
) {
    val filteredLogs = remember(uiState.debugLogs, uiState.severityFilter) {
        val f = uiState.severityFilter
        if (f == null) uiState.debugLogs else uiState.debugLogs.filter { it.severity == f }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(StudioTargetPlatform.entries) { platform ->
                FilterChip(
                    selected = uiState.targetPlatform == platform,
                    onClick = { onTargetPlatformChanged(platform) },
                    label = { Text(platform.label, style = MaterialTheme.typography.labelSmall) }
                )
            }
            item {
                FilterChip(
                    selected = uiState.codingPresetEnabled,
                    onClick = onToggleCodingPreset,
                    label = {
                        Text(
                            if (uiState.codingPresetEnabled) "Coding ${"%.2f".format(uiState.codingTemperature)}°"
                            else "Standard Temp",
                            style = MaterialTheme.typography.labelSmall
                        )
                    },
                    modifier = Modifier.testTag("coding_preset_chip")
                )
            }
        }

        // Static validation banner if issues exist
        val staticReport = uiState.validationReport
        if (staticReport != null && !staticReport.isValid) {
            Surface(color = MaterialTheme.colorScheme.errorContainer, shape = RoundedCornerShape(10.dp)) {
                Column(modifier = Modifier.fillMaxWidth().padding(8.dp)) {
                    Text(
                        "Static Validation: ${staticReport.errors.size} error(s)",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                    staticReport.errors.take(3).forEach { err ->
                        val loc = if (err.line != null) "${err.fileName}:${err.line}" else err.fileName
                        Text(
                            "• $loc — ${err.message}",
                            fontFamily = JetBrainsMonoFontFamily,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onJumpToError(err.fileName, err.line) }
                                .padding(vertical = 2.dp)
                        )
                    }
                }
            }
        }

        // Console Header + Filters + Export error_log.txt
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text("Console", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            FilterChip(
                selected = uiState.severityFilter == null,
                onClick = { onFilterChanged(null) },
                label = { Text("All (${uiState.debugLogs.size})") }
            )
            FilterChip(
                selected = uiState.severityFilter == ConsoleSeverity.ERROR,
                onClick = { onFilterChanged(ConsoleSeverity.ERROR) },
                label = { Text("Errors") }
            )
            IconButton(
                onClick = onExportLogTxt,
                modifier = Modifier.testTag("export_error_log_button")
            ) {
                Icon(Icons.Default.Description, contentDescription = "Export error_log.txt")
            }
            TextButton(onClick = onClearLogs) { Text("Clear") }
        }

        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
            modifier = Modifier
                .fillMaxWidth()
                .height(132.dp)
        ) {
            if (filteredLogs.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        "No console events yet. Run Preview to capture logs & source-mapped errors.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(filteredLogs, key = { it.id }) { log ->
                        val color = when (log.severity) {
                            ConsoleSeverity.ERROR -> MaterialTheme.colorScheme.error
                            ConsoleSeverity.WARN -> MaterialTheme.colorScheme.tertiary
                            ConsoleSeverity.LOG -> MaterialTheme.colorScheme.secondary
                        }
                        val countTag = if (log.occurrenceCount > 1) " [x${log.occurrenceCount}]" else ""
                        val locTag = log.displayLocation.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
                        Text(
                            text = "[${log.lastTimestamp}] ${log.severity.name}$locTag$countTag: ${log.message}",
                            fontFamily = JetBrainsMonoFontFamily,
                            style = MaterialTheme.typography.bodySmall,
                            color = color,
                            modifier = if (log.mappedFile.isNotBlank()) {
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { onJumpToError(log.mappedFile, log.mappedLine) }
                                    .padding(vertical = 2.dp)
                            } else {
                                Modifier.fillMaxWidth()
                            }
                        )
                    }
                }
            }
        }

        // Autonomous repair, AI Builder & Diagnostic Buttons (scrollable row prevents clipping on narrow screens)
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                Button(
                    onClick = onAutoFix,
                    enabled = !uiState.isAiGenerating,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    modifier = Modifier.testTag("ai_fix_errors_button")
                ) {
                    Icon(Icons.Default.AutoFixHigh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Auto-Fix & Verify", maxLines = 1)
                }
            }
            item {
                OutlinedButton(
                    onClick = onOpenBuildGame,
                    enabled = !uiState.isAiGenerating,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    modifier = Modifier.testTag("open_build_game_button")
                ) {
                    Icon(Icons.Default.SportsEsports, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("AI Builder", maxLines = 1)
                }
            }
            item {
                OutlinedButton(
                    onClick = onOpenSelfTest,
                    enabled = !uiState.isAiGenerating,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    modifier = Modifier.testTag("open_gemma_selftest_button")
                ) {
                    Icon(Icons.Default.Science, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Self-Test", maxLines = 1)
                }
            }
            item {
                OutlinedButton(
                    onClick = onOpenHistory,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Icon(Icons.Default.History, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("History", maxLines = 1)
                }
            }
        }

        // Autonomous repair live progress or verified result card
        uiState.repairProgress?.let { prog ->
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                Column(modifier = Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(prog.phaseLabel, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                    LinearProgressIndicator(
                        progress = { prog.iteration.toFloat() / prog.maxIterations.coerceAtLeast(1) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (prog.toolsExecuted.isNotEmpty()) {
                        Text(
                            "Tools: ${prog.toolsExecuted.joinToString(" -> ")}",
                            fontFamily = JetBrainsMonoFontFamily,
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }
        } ?: uiState.lastRepairReport?.let { rep ->
            val containerColor = when (rep.outcomeStatus) {
                RepairOutcomeStatus.VERIFIED_FIXED -> MaterialTheme.colorScheme.secondaryContainer
                RepairOutcomeStatus.ROLLED_BACK_REGRESSION,
                RepairOutcomeStatus.ROLLED_BACK_VALIDATION,
                RepairOutcomeStatus.BLOCKED_OR_FAILED -> MaterialTheme.colorScheme.errorContainer
                else -> MaterialTheme.colorScheme.surfaceVariant
            }
            Card(colors = CardDefaults.cardColors(containerColor = containerColor)) {
                Column(modifier = Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            if (rep.outcomeStatus == RepairOutcomeStatus.VERIFIED_FIXED) Icons.Default.CheckCircle else Icons.Default.BugReport,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "${rep.outcomeStatus.label} • Errors ${rep.preErrorCount} -> ${rep.postErrorCount}",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        if (!rep.rolledBack) {
                            TextButton(onClick = { onRollbackCheckpoint(rep.checkpointId) }) {
                                Text("Rollback")
                            }
                        }
                    }
                    Text(rep.summary, style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = uiState.aiPrompt,
                onValueChange = onPromptChanged,
                placeholder = { Text("Build a web page, game, Anbernic app, or edit ${uiState.activeFileName}...") },
                singleLine = true,
                modifier = Modifier.weight(1f).testTag("studio_ai_prompt_input")
            )
            if (uiState.isAiGenerating) {
                Button(onClick = onStopAi, modifier = Modifier.testTag("studio_ai_stop_button")) {
                    Icon(Icons.Default.Stop, contentDescription = "Stop")
                }
            } else {
                Button(
                    onClick = { onAskAi(null) },
                    enabled = uiState.aiPrompt.isNotBlank(),
                    modifier = Modifier.testTag("studio_ai_send_button")
                ) {
                    Text("Ask")
                }
            }
        }

        if (uiState.aiReply.isNotBlank()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.weight(1f).fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp).fillMaxSize()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("AI Coding Response", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                        if ((uiState.aiExtractedCode != null || uiState.aiExtractedBundle != null) && !uiState.isAiGenerating) {
                            val fileCount = uiState.aiExtractedBundle?.files?.size ?: 1
                            Button(
                                onClick = onApplyCode,
                                modifier = Modifier.testTag("apply_ai_code_button")
                            ) {
                                Text(if (fileCount > 1) "Apply All ($fileCount) & Verify" else "Apply & Verify")
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = uiState.aiReply,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f).verticalScroll(rememberScrollState())
                    )
                }
            }
        } else {
            Spacer(Modifier.weight(1f))
        }
    }
}
