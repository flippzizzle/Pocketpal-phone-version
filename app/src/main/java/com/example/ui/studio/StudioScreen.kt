package com.example.ui.studio

import android.annotation.SuppressLint
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Undo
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.studio.ProjectTemplate
import com.example.ui.theme.JetBrainsMonoFontFamily

import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.SportsEsports

@Composable
fun StudioScreen(
    viewModel: StudioViewModel
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val projects by viewModel.projects.collectAsStateWithLifecycle()

    var showProjectPicker by remember { mutableStateOf(false) }
    var showNewProjectDialog by remember { mutableStateOf(false) }
    var showNewFileDialog by remember { mutableStateOf(false) }
    var showExportMenu by remember { mutableStateOf(false) }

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

    val errorCount = remember(uiState.debugLogs) {
        uiState.debugLogs.count { it.severity == ConsoleSeverity.ERROR }
    }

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
                                text = { Text("+ New Project") },
                                onClick = {
                                    showProjectPicker = false
                                    showNewProjectDialog = true
                                }
                            )
                        }
                    }

                    Spacer(Modifier.weight(1f))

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
                            val baseName = (uiState.selectedProject?.name ?: "game").replace(Regex("[^a-zA-Z0-9_-]"), "_")
                            if (uiState.targetPlatform != StudioTargetPlatform.RG35XXSP_NATIVE) {
                                DropdownMenuItem(
                                    text = { Text("Export Self-Contained .HTML") },
                                    leadingIcon = { Icon(Icons.Default.Download, contentDescription = null) },
                                    onClick = {
                                        showExportMenu = false
                                        exportHtmlLauncher.launch("$baseName.html")
                                    }
                                )
                            }
                            DropdownMenuItem(
                                text = { Text("Export .ZIP Bundle (RG35XXSP Ready)") },
                                leadingIcon = { Icon(Icons.Default.Archive, contentDescription = null) },
                                onClick = {
                                    showExportMenu = false
                                    exportZipLauncher.launch("$baseName.zip")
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

                // Mode Switcher: Code | Play Preview | Debug & AI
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

        // Pane Content
        when (uiState.activePane) {
            StudioPane.CODE -> {
                CodeEditorPane(
                    uiState = uiState,
                    onSelectFile = { viewModel.selectFile(it) },
                    onAddFile = { showNewFileDialog = true },
                    onDeleteFile = { viewModel.deleteFile(it) },
                    onTextChanged = { viewModel.onEditorTextChanged(it) },
                    onRunPreview = { viewModel.reloadPreview() },
                    onUndo = { viewModel.undoLastAiApply() }
                )
            }
            StudioPane.PREVIEW -> {
                LivePreviewPane(
                    html = uiState.previewHtml,
                    reloadNonce = uiState.previewNonce,
                    errorCount = errorCount,
                    targetPlatform = uiState.targetPlatform,
                    rg35xxspPadEnabled = uiState.rg35xxspPadEnabled,
                    onTogglePad = { viewModel.toggleRg35xxspPad() },
                    onReload = { viewModel.reloadPreview() },
                    onOpenDebug = { viewModel.setActivePane(StudioPane.AI_DEBUG) },
                    onConsoleLog = { sev, msg, src -> viewModel.appendDebugLog(sev, msg, src) }
                )
            }
            StudioPane.AI_DEBUG -> {
                DebugAndAiPane(
                    uiState = uiState,
                    onTargetPlatformChanged = { viewModel.setTargetPlatform(it) },
                    onFilterChanged = { viewModel.setSeverityFilter(it) },
                    onClearLogs = { viewModel.clearDebugLogs() },
                    onPromptChanged = { viewModel.updateAiPrompt(it) },
                    onAskAi = { viewModel.askAiCodingAssistant(it) },
                    onStopAi = { viewModel.stopAiCodingAssistant() },
                    onApplyCode = { viewModel.applyAiExtractedCode() }
                )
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
}

@Composable
private fun CodeEditorPane(
    uiState: StudioUiState,
    onSelectFile: (String) -> Unit,
    onAddFile: () -> Unit,
    onDeleteFile: (String) -> Unit,
    onTextChanged: (String) -> Unit,
    onRunPreview: () -> Unit,
    onUndo: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        // File tabs row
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
            if (uiState.previousEditorText != null) {
                item {
                    AssistChip(
                        onClick = onUndo,
                        label = { Text("Undo AI") },
                        leadingIcon = { Icon(Icons.Default.Undo, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    )
                }
            }
        }

        // Quick Coding Symbols Bar for fast touch editing on S25 Ultra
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
                    onClick = { onTextChanged(uiState.editorText + sym) },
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
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "${uiState.activeFileName} • $lineCount lines",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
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

        OutlinedTextField(
            value = uiState.editorText,
            onValueChange = onTextChanged,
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
    reloadNonce: Int,
    errorCount: Int,
    targetPlatform: StudioTargetPlatform,
    rg35xxspPadEnabled: Boolean,
    onTogglePad: () -> Unit,
    onReload: () -> Unit,
    onOpenDebug: () -> Unit,
    onConsoleLog: (ConsoleSeverity, String, String) -> Unit
) {
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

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
            Text(
                if (targetPlatform == StudioTargetPlatform.RG35XXSP_NATIVE) {
                    "RG35XXSP Native Preflight"
                } else if (rg35xxspPadEnabled) {
                    "RG35XXSP 4:3 Simulator"
                } else {
                    "Sandboxed HTML5 Runtime"
                },
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.weight(1f)
            )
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
                    Icon(Icons.Default.Refresh, contentDescription = "Reload preview")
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
                                fun postLog(level: String, message: String) {
                                    val sev = when (level.uppercase()) {
                                        "ERROR" -> ConsoleSeverity.ERROR
                                        "WARN" -> ConsoleSeverity.WARN
                                        else -> ConsoleSeverity.LOG
                                    }
                                    post { onConsoleLog(sev, message, "runtime") }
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
                                onConsoleLog(sev, cm.message(), "line ${cm.lineNumber()}")
                                return true
                            }
                        }

                        webViewClient = object : WebViewClient() {
                            override fun onReceivedError(
                                view: WebView,
                                request: WebResourceRequest,
                                error: WebResourceError
                            ) {
                                onConsoleLog(
                                    ConsoleSeverity.ERROR,
                                    error.description?.toString() ?: "WebView load error",
                                    request.url?.toString() ?: ""
                                )
                            }
                        }
                    }
                },
                update = { webView ->
                    val tag = "nonce:$reloadNonce:${html.hashCode()}"
                    if (webView.tag != tag) {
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
    onFilterChanged: (ConsoleSeverity?) -> Unit,
    onClearLogs: () -> Unit,
    onPromptChanged: (String) -> Unit,
    onAskAi: (String?) -> Unit,
    onStopAi: () -> Unit,
    onApplyCode: () -> Unit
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
        // Target Platform selector for AI code generation
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(StudioTargetPlatform.entries) { platform ->
                FilterChip(
                    selected = uiState.targetPlatform == platform,
                    onClick = { onTargetPlatformChanged(platform) },
                    label = { Text(platform.label, style = MaterialTheme.typography.labelSmall) }
                )
            }
        }

        // Console Header + Filters
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text("Live Console", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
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
            TextButton(onClick = onClearLogs) { Text("Clear") }
        }

        // Console Log List
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
            modifier = Modifier
                .fillMaxWidth()
                .height(160.dp)
        ) {
            if (filteredLogs.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        "No console events yet. Run Preview to capture logs & errors.",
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
                        Text(
                            text = "[${log.timestamp}] ${log.severity.name}: ${log.message} ${if (log.source.isNotBlank()) "(${log.source})" else ""}",
                            fontFamily = JetBrainsMonoFontFamily,
                            style = MaterialTheme.typography.bodySmall,
                            color = color
                        )
                    }
                }
            }
        }

        // Offline AI Coding Assistant
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            OutlinedButton(
                onClick = { onAskAi("Fix any bugs or console errors in this project and return the full corrected files.") },
                enabled = !uiState.isAiGenerating,
                modifier = Modifier.weight(1f).testTag("ai_fix_errors_button")
            ) {
                Icon(Icons.Default.AutoFixHigh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Fix Bugs", maxLines = 1)
            }
            OutlinedButton(
                onClick = { onAskAi("Add procedural map generation and procedural sprite graphics with zero external assets.") },
                enabled = !uiState.isAiGenerating,
                modifier = Modifier.weight(1f)
            ) {
                Text("Proc-Gen", maxLines = 1)
            }
            OutlinedButton(
                onClick = { onAskAi("Explain how this code works step by step.") },
                enabled = !uiState.isAiGenerating,
                modifier = Modifier.weight(1f)
            ) {
                Text("Explain", maxLines = 1)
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
                placeholder = { Text("Ask PocketPal to modify ${uiState.activeFileName}...") },
                singleLine = true,
                modifier = Modifier.weight(1f).testTag("studio_ai_prompt_input")
            )
            if (uiState.isAiGenerating) {
                Button(onClick = onStopAi) {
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
                                Text(if (fileCount > 1) "Apply All ($fileCount) & Play" else "Apply to ${uiState.activeFileName}")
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
