package com.example.ui.settings

import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.BuildConfig
import com.example.ai.EnginePhase
import com.example.data.prefs.CompanionPersonality
import com.example.data.prefs.InferenceBackendPref
import com.example.data.prefs.InternetMode
import com.example.data.prefs.LearningMode
import com.example.data.prefs.ThemeMode
import com.example.ui.theme.JetBrainsMonoFontFamily

@Composable
fun SettingsScreen(
    viewModel: SettingsAndModelsViewModel
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val installedModels by viewModel.installedModels.collectAsStateWithLifecycle()
    val downloadState by viewModel.downloadState.collectAsStateWithLifecycle()
    val engineMetrics by viewModel.engineMetrics.collectAsStateWithLifecycle()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    var showSpecDialog by remember { mutableStateOf(false) }
    var showPinDialog by remember { mutableStateOf(false) }
    var pinEntry by remember { mutableStateOf("") }
    var nameDraft by remember(settings.companionName) { mutableStateOf(settings.companionName) }

    val importModelLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) viewModel.importModelUri(uri)
    }

    val exportJsonLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) viewModel.exportFullBackupJsonToUri(uri)
    }

    val exportMdLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/markdown")
    ) { uri ->
        if (uri != null) viewModel.exportMemoriesMarkdownToUri(uri)
    }

    val importBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) viewModel.importBackupJsonFromUri(uri)
    }

    val exportDiagLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) viewModel.exportDiagnosticsToUri(uri)
    }

    LaunchedEffect(Unit) {
        viewModel.refreshDiagnostics()
    }

    Column(modifier = Modifier.fillMaxSize()) {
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

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 1. Model Manager Section
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Memory, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Model Manager (LiteRT-LM)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { importModelLauncher.launch(arrayOf("*/*")) },
                                modifier = Modifier.testTag("import_litertlm_button")
                            ) {
                                Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Import .litertlm")
                            }
                            if (engineMetrics.phase == EnginePhase.READY) {
                                OutlinedButton(onClick = { viewModel.unloadModel() }) {
                                    Text("Unload")
                                }
                            }
                        }

                        if (downloadState.isDownloading || downloadState.isImporting) {
                            val mbDone = downloadState.downloadedBytes / (1024 * 1024)
                            val mbTotal = downloadState.totalBytes / (1024 * 1024)
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = if (downloadState.isImporting) {
                                        "Importing ${downloadState.fileName}: $mbDone MB"
                                    } else {
                                        "Downloading ${downloadState.fileName}: $mbDone / $mbTotal MB"
                                    },
                                    style = MaterialTheme.typography.labelMedium
                                )
                                LinearProgressIndicator(
                                    progress = { downloadState.progressFraction },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                if (downloadState.isDownloading) {
                                    TextButton(onClick = { viewModel.cancelDownload() }) { Text("Pause / Cancel") }
                                }
                            }
                        }

                        if (installedModels.isNotEmpty()) {
                            Text("Installed Models:", style = MaterialTheme.typography.labelLarge)
                            installedModels.forEach { model ->
                                val isLoaded = engineMetrics.loadedModelPath == model.absolutePath &&
                                    engineMetrics.phase == EnginePhase.READY
                                val shaPrefix = uiState.shaPreviewByFile[model.fileName] ?: model.sha256Short.takeIf { it.isNotBlank() }
                                val checksumMsg = uiState.checksumStatusByFile[model.fileName]
                                Surface(
                                    shape = MaterialTheme.shapes.small,
                                    color = MaterialTheme.colorScheme.surface
                                ) {
                                    Column(modifier = Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(model.displayName, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                                                Text(
                                                    "${model.fileName} • ${model.sizeBytes / (1024 * 1024)} MB" +
                                                        if (shaPrefix != null) " • sha256:$shaPrefix…" else "",
                                                    style = MaterialTheme.typography.labelSmall
                                                )
                                                if (checksumMsg != null) {
                                                    Text(checksumMsg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                                                }
                                            }
                                            if (isLoaded) {
                                                Icon(Icons.Default.CheckCircle, contentDescription = "Loaded", tint = MaterialTheme.colorScheme.secondary)
                                            }
                                            IconButton(onClick = { viewModel.deleteModel(model) }) {
                                                Icon(Icons.Default.Delete, contentDescription = "Delete model")
                                            }
                                        }
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Button(
                                                onClick = { viewModel.loadModel(model) },
                                                enabled = !isLoaded && engineMetrics.phase != EnginePhase.LOADING
                                            ) {
                                                Text(if (isLoaded) "Active" else "Load Model")
                                            }
                                            OutlinedButton(onClick = { viewModel.verifyChecksum(model) }) {
                                                Text("Checksum")
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        HorizontalDivider()
                        Text("Verified Hugging Face Catalog:", style = MaterialTheme.typography.labelLarge)
                        viewModel.catalog.forEach { catModel ->
                            val alreadyInstalled = installedModels.any { it.fileName.equals(catModel.fileName, ignoreCase = true) }
                            Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surface) {
                                Column(modifier = Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        catModel.displayName + if (catModel.isRecommendedForS25Ultra) " ★ S25 Ultra" else "",
                                        style = MaterialTheme.typography.labelLarge
                                    )
                                    Text("${catModel.family} • ${catModel.expectedSizeLabel} • ${catModel.repoId}", style = MaterialTheme.typography.labelSmall)
                                    Text(catModel.description, style = MaterialTheme.typography.bodySmall)
                                    if (!alreadyInstalled) {
                                        OutlinedButton(
                                            onClick = { viewModel.downloadModel(catModel) },
                                            enabled = !downloadState.isDownloading && !downloadState.isImporting
                                        ) {
                                            Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("Download (${catModel.expectedSizeLabel})")
                                        }
                                    } else {
                                        Text("Installed locally", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.secondary)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 2. Inference Hardware & Sampler Parameters
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Inference Hardware & Sampling", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            InferenceBackendPref.entries.forEach { pref ->
                                FilterChip(
                                    selected = settings.backendPref == pref,
                                    onClick = { viewModel.updateBackend(pref) },
                                    label = { Text(pref.label) }
                                )
                            }
                        }
                        Text("Temperature: ${"%.2f".format(settings.temperature)}", style = MaterialTheme.typography.labelMedium)
                        Slider(
                            value = settings.temperature,
                            onValueChange = { viewModel.updateSampler(it, settings.topK, settings.topP, settings.maxContextChars) },
                            valueRange = 0.1f..1.3f
                        )
                        Text("Top-K: ${settings.topK}", style = MaterialTheme.typography.labelMedium)
                        Slider(
                            value = settings.topK.toFloat(),
                            onValueChange = { viewModel.updateSampler(settings.temperature, it.toInt(), settings.topP, settings.maxContextChars) },
                            valueRange = 1f..80f
                        )
                        HorizontalDivider()
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Studio Low-Temperature Coding Preset", style = MaterialTheme.typography.labelLarge)
                                Text("Deterministic sampling for targeted patches & repair", style = MaterialTheme.typography.bodySmall)
                            }
                            Switch(
                                checked = settings.codingPresetEnabled,
                                onCheckedChange = {
                                    viewModel.updateCodingPreset(it, settings.codingTemperature, settings.codingTopK, settings.codingTopP)
                                }
                            )
                        }
                        if (settings.codingPresetEnabled) {
                            Text("Coding Temperature: ${"%.2f".format(settings.codingTemperature)} (Top-K: ${settings.codingTopK})", style = MaterialTheme.typography.labelMedium)
                            Slider(
                                value = settings.codingTemperature,
                                onValueChange = { viewModel.updateCodingPreset(true, it, settings.codingTopK, settings.codingTopP) },
                                valueRange = 0.05f..0.45f
                            )
                        }
                    }
                }
            }

            // 3. Companion, Learning & Theme
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Companion & Learning", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = nameDraft,
                                onValueChange = { nameDraft = it },
                                label = { Text("Companion Name") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            Button(onClick = { viewModel.updateCompanionName(nameDraft) }) { Text("Save") }
                        }
                        Text("Personality:", style = MaterialTheme.typography.labelLarge)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(CompanionPersonality.entries) { p ->
                                FilterChip(
                                    selected = settings.personality == p,
                                    onClick = { viewModel.updatePersonality(p) },
                                    label = { Text(p.label) }
                                )
                            }
                        }
                        Text("Learning Mode:", style = MaterialTheme.typography.labelLarge)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(LearningMode.entries) { mode ->
                                FilterChip(
                                    selected = settings.learningMode == mode,
                                    onClick = { viewModel.updateLearningMode(mode) },
                                    label = { Text(mode.label) }
                                )
                            }
                        }
                        Text("Theme:", style = MaterialTheme.typography.labelLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            ThemeMode.entries.forEach { t ->
                                FilterChip(
                                    selected = settings.themeMode == t,
                                    onClick = { viewModel.updateThemeMode(t) },
                                    label = { Text(t.label) }
                                )
                            }
                        }
                    }
                }
            }

            // 4. Internet Access & Parental Safeguards
            item {
                val canEditInternet = !settings.hasParentalPin || uiState.parentalUnlocked
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Lock, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Internet & Parental Controls", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                            TextButton(onClick = { showPinDialog = true }) {
                                Text(if (settings.hasParentalPin && !uiState.parentalUnlocked) "Unlock PIN" else "Set/Clear PIN")
                            }
                        }
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(InternetMode.entries) { mode ->
                                FilterChip(
                                    selected = settings.internetMode == mode,
                                    onClick = {
                                        if (canEditInternet) viewModel.updateInternetMode(mode)
                                        else showPinDialog = true
                                    },
                                    label = { Text(mode.label) },
                                    modifier = Modifier.testTag("internet_mode_${mode.name.lowercase()}")
                                )
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Safe Search Filtering", modifier = Modifier.weight(1f))
                            Switch(
                                checked = settings.safeSearchEnabled,
                                onCheckedChange = { if (canEditInternet) viewModel.updateSafeSearch(it) else showPinDialog = true }
                            )
                        }
                    }
                }
            }

            // 5. Backup & Restore
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Backup & Data Portability", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            "Export your permanent memories and lessons to JSON (with SHA-256 verification) or Markdown. Model files stay separate.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { exportJsonLauncher.launch("pocketpal_backup.json") },
                                modifier = Modifier.testTag("export_json_backup_button")
                            ) {
                                Icon(Icons.Default.Backup, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Export JSON")
                            }
                            OutlinedButton(
                                onClick = { importBackupLauncher.launch(arrayOf("application/json", "*/*")) },
                                modifier = Modifier.testTag("import_json_backup_button")
                            ) {
                                Icon(Icons.Default.Restore, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Restore")
                            }
                        }
                        OutlinedButton(onClick = { exportMdLauncher.launch("pocketpal_memories.md") }) {
                            Text("Export Readable Markdown")
                        }
                    }
                }
            }

            // 6. Real Diagnostics & Preserved Specification
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Diagnostics & Spec", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            OutlinedButton(onClick = { showSpecDialog = true }) {
                                Text("Master Spec")
                            }
                        }
                        Text("App Version: ${BuildConfig.VERSION_NAME} | Device: ${Build.MANUFACTURER} ${Build.MODEL}")
                        Text("RAM: ${engineMetrics.availableRamMb} MB free / ${engineMetrics.totalRamMb} MB total")
                        Text("Internal Storage Free: ${"%.2f".format(viewModel.availableStorageGb())} GB")
                        Text("Engine Phase: ${engineMetrics.phase.name} • Backend: ${engineMetrics.activeBackend}")
                        Text("Context Window: ${engineMetrics.contextWindowTokens} tok • Prefill/Decode: ${engineMetrics.lastPrefillTokens}/${engineMetrics.lastDecodeTokens} tok")
                        Text("Last TTFT: ${engineMetrics.lastTtftMs} ms • Speed: ${"%.1f".format(engineMetrics.lastTokensPerSec)} tok/s (${engineMetrics.telemetrySource})")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { exportDiagLauncher.launch("pocketpal_diagnostics.txt") }) {
                                Text("Export Diagnostics")
                            }
                            if (uiState.lastCrashSummary != null) {
                                TextButton(onClick = { viewModel.dismissCrashReport() }) {
                                    Text("Clear Crash Note")
                                }
                            }
                        }
                        uiState.lastCrashSummary?.let { crash ->
                            Text(
                                "Last Crash Recovered:\n${crash.lines().take(4).joinToString("\n")}",
                                fontFamily = JetBrainsMonoFontFamily,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        if (engineMetrics.recentLogs.isNotEmpty()) {
                            HorizontalDivider()
                            Text("Persistent Engine Logs:", style = MaterialTheme.typography.labelLarge)
                            engineMetrics.recentLogs.take(6).forEach { log ->
                                Text(log, fontFamily = JetBrainsMonoFontFamily, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showPinDialog) {
        val hasPin = settings.hasParentalPin && !uiState.parentalUnlocked
        AlertDialog(
            onDismissRequest = { showPinDialog = false },
            title = { Text(if (hasPin) "Enter Parental PIN" else "Set or Clear Parental PIN") },
            text = {
                OutlinedTextField(
                    value = pinEntry,
                    onValueChange = { pinEntry = it },
                    label = { Text(if (hasPin) "PIN" else "New PIN (leave blank to clear)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = {
                    if (hasPin) {
                        viewModel.unlockParentalPin(pinEntry)
                    } else {
                        viewModel.setParentalPin(pinEntry)
                    }
                    pinEntry = ""
                    showPinDialog = false
                }) { Text("Confirm") }
            },
            dismissButton = {
                TextButton(onClick = { showPinDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showSpecDialog) {
        AlertDialog(
            onDismissRequest = { showSpecDialog = false },
            title = { Text("PocketPal Preserved Specification") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Target Hardware: Adapted for Samsung Galaxy S25 Ultra (12 GB RAM, ARM64) while preserving tablet/landscape compatibility.", style = MaterialTheme.typography.bodySmall)
                    Text("Implemented Foundations (v${BuildConfig.VERSION_NAME}):", style = MaterialTheme.typography.labelLarge)
                    Text("• Genuine offline LiteRT-LM engine (Gemma 4 E4B / E2B / Qwen3) with GPU->CPU fallback, streaming, cancellation, RAM & TTFT/tok-s telemetry.", style = MaterialTheme.typography.bodySmall)
                    Text("• Room Permanent Memory Bank with categories, tags, source classification, RAG retrieval, automatic/confirmation learning, contradiction superseding, and revision history.", style = MaterialTheme.typography.bodySmall)
                    Text("• HTML5 Game & Coding Studio: project file manager, monospace editor, live WebView preview, JS error/console debugger, and offline AI fix/apply.", style = MaterialTheme.typography.bodySmall)
                    Text("• Optional Internet Research (Wikimedia & Open-Meteo) gated by Offline Only / Ask First / Automatic + Parental PIN.", style = MaterialTheme.typography.bodySmall)
                    Text("• Training Lab (Lessons, Quizzes, Learning Dashboard) & SHA-256 JSON/Markdown Backups.", style = MaterialTheme.typography.bodySmall)
                    Text("Preserved Roadmap for Future Updates: Full-screen customizable animated companion, Voice TTS/STT, and Game Room (Chess/Checkers/Connect Four).", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = { showSpecDialog = false }) { Text("Close") }
            }
        )
    }
}
