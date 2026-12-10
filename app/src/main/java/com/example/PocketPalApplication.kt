package com.example

import android.app.Application
import com.example.ai.LocalInferenceEngine
import com.example.ai.ModelManager
import com.example.backup.BackupManager
import com.example.data.db.PocketPalDatabase
import com.example.data.memory.LearningEngine
import com.example.data.memory.MemoryRepository
import com.example.data.memory.MemoryRetriever
import com.example.data.prefs.SettingsStore
import com.example.research.WebResearchService
import com.example.studio.ProjectWorkspaceManager
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

class PocketPalApplication : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val database: PocketPalDatabase by lazy { PocketPalDatabase.getInstance(this) }
    val settingsStore: SettingsStore by lazy { SettingsStore(this) }

    val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    val memoryRepository: MemoryRepository by lazy { MemoryRepository(database.memoryDao()) }
    val memoryRetriever: MemoryRetriever by lazy { MemoryRetriever(memoryRepository) }
    val learningEngine: LearningEngine by lazy { LearningEngine(memoryRepository) }

    val diagnosticLogger: com.example.diagnostics.DiagnosticLogger by lazy {
        com.example.diagnostics.DiagnosticLogger(this)
    }
    val modelManager: ModelManager by lazy { ModelManager(this, httpClient) }
    val inferenceEngine: LocalInferenceEngine by lazy { LocalInferenceEngine(this, diagnosticLogger) }
    val webResearchService: WebResearchService by lazy { WebResearchService(this, httpClient) }
    val projectWorkspaceManager: ProjectWorkspaceManager by lazy {
        ProjectWorkspaceManager(this, database.projectDao())
    }
    val backupManager: BackupManager by lazy {
        BackupManager(
            context = this,
            memoryRepository = memoryRepository,
            chatDao = database.chatDao(),
            trainingDao = database.trainingDao(),
            database = database,
            projectDao = database.projectDao(),
            settingsStore = settingsStore
        )
    }

    override fun onCreate() {
        super.onCreate()
        com.example.diagnostics.DiagnosticLogger.installCrashHandler(diagnosticLogger) {
            val m = inferenceEngine.metrics.value
            "phase=${m.phase}, model=${m.loadedModelName}, backend=${m.activeBackend}, window=${m.contextWindowTokens}"
        }
        appScope.launch {
            settingsStore.settingsFlow.collect { s ->
                diagnosticLogger.includeSensitiveLogs = s.includeSensitiveLogs
            }
        }
        appScope.launch {
            projectWorkspaceManager.ensureStarterProjectIfEmpty()
        }
    }

    override fun onTerminate() {
        super.onTerminate()
        inferenceEngine.shutdown()
    }
}
