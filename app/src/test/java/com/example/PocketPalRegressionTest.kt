package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.backup.BackupManager
import com.example.data.db.MemoryCategory
import com.example.data.db.PocketPalDatabase
import com.example.data.memory.LearningActionResult
import com.example.data.memory.LearningEngine
import com.example.data.memory.MemoryRepository
import com.example.data.memory.MemoryRetriever
import com.example.data.prefs.InternetMode
import com.example.research.WebResearchResult
import com.example.research.WebResearchService
import com.example.studio.ProjectTemplate
import com.example.studio.ProjectWorkspaceManager
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PocketPalRegressionTest {

    private lateinit var context: Context
    private lateinit var db: PocketPalDatabase
    private lateinit var repo: MemoryRepository
    private lateinit var retriever: MemoryRetriever
    private lateinit var learningEngine: LearningEngine

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, PocketPalDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MemoryRepository(db.memoryDao())
        retriever = MemoryRetriever(repo)
        learningEngine = LearningEngine(repo)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `zibble permanent learning and selective retrieval`() = runTest {
        // Teach Zibbles fact + add unrelated noise entries
        val teachMsg = "Remember that Zibbles are fictional creatures with six legs. They eat purple mushrooms, live underground and turn blue when hungry."
        val analysis = learningEngine.analyzeUserMessage(teachMsg)
        assertTrue(analysis is LearningActionResult.Candidate)
        learningEngine.commitProposal((analysis as LearningActionResult.Candidate).proposal, supersedeConflict = false)

        repeat(20) { idx ->
            repo.saveMemory(
                title = "Unrelated Astronomy Note $idx",
                content = "Jupiter has many moons and strong magnetic storms number $idx.",
                category = MemoryCategory.GENERAL_KNOWLEDGE
            )
        }

        val retrieved = retriever.retrieveForQuery(
            query = "I found a blue Zibble. What does that mean, and what should I feed it?",
            maxResults = 4
        )
        assertTrue(retrieved.selectedMemories.isNotEmpty())
        assertTrue(retrieved.selectedMemories.size <= 4)
        assertTrue(retrieved.formattedBlock.contains("purple mushrooms"))
        assertTrue(retrieved.formattedBlock.contains("hungry"))
        assertFalse(retrieved.formattedBlock.contains("Jupiter has many moons and strong magnetic storms number 15"))
    }

    @Test
    fun `correction supersedes older memory while preserving revision history`() = runTest {
        val first = repo.saveMemory(
            title = "Zibble anatomy",
            content = "Zibbles have six legs.",
            category = MemoryCategory.TAUGHT_FACT
        )

        val correctionAnalysis = learningEngine.analyzeUserMessage("Actually, Zibble anatomy: Zibbles have eight legs instead of six.")
        assertTrue(correctionAnalysis is LearningActionResult.Candidate)
        val proposal = (correctionAnalysis as LearningActionResult.Candidate).proposal
        assertTrue(proposal.isCorrection)
        assertNotNull(proposal.conflictingMemory)

        learningEngine.commitProposal(proposal, supersedeConflict = true)

        val oldEntry = repo.getById(first.savedId)!!
        assertNotNull(oldEntry.supersededById)

        val retrieved = retriever.retrieveForQuery("How many legs do Zibbles have?")
        assertTrue(retrieved.formattedBlock.contains("eight legs"))
        assertFalse(retrieved.formattedBlock.contains("Zibbles have six legs"))
    }

    @Test
    fun `learning engine blocks sensitive passwords and api keys`() = runTest {
        val result = learningEngine.analyzeUserMessage("Remember my API key is sk-1234567890abcdef1234567890")
        assertTrue(result is LearningActionResult.BlockedSensitive)
    }

    @Test
    fun `offline only mode blocks external web requests`() = runTest {
        val webService = WebResearchService(context, OkHttpClient())
        val res = webService.search("Spinosaurus", InternetMode.OFFLINE_ONLY, explicitPermissionGranted = true)
        assertTrue(res is WebResearchResult.BlockedOffline)
    }

    @Test
    fun `backup export and restore preserves memories with checksum verification`() = runTest {
        repo.saveMemory(title = "Capital", content = "Capital of kingdom is Silverbrook.", category = MemoryCategory.TAUGHT_FACT)
        val backupManager = BackupManager(context, repo, db.chatDao(), db.trainingDao())
        val exportedJson = backupManager.exportFullBackupJson()

        // Fresh in-memory DB simulating clean restore environment
        val cleanDb = Room.inMemoryDatabaseBuilder(context, PocketPalDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val cleanRepo = MemoryRepository(cleanDb.memoryDao())
            val cleanBackup = BackupManager(context, cleanRepo, cleanDb.chatDao(), cleanDb.trainingDao())
            val summary = cleanBackup.importBackupFromJsonString(exportedJson)
            assertTrue(summary.checksumVerified)
            assertEquals(1, summary.importedMemories)
            val restored = cleanRepo.getActiveMemories()
            assertEquals(1, restored.size)
            assertTrue(restored.first().content.contains("Silverbrook"))
        } finally {
            cleanDb.close()
        }
    }

    @Test
    fun `studio workspace creates html game project and builds debuggable preview`() = runTest {
        val workspace = ProjectWorkspaceManager(context, db.projectDao())
        val proj = workspace.createProject("Test Arcade", "Unit test game", ProjectTemplate.ARCADE)
        val files = workspace.listProjectFiles(proj)
        assertTrue(files.any { it.name == "index.html" })
        assertTrue(files.any { it.name == "game.js" })

        val previewHtml = workspace.buildPreviewHtml(proj, injectDebugBridge = true)
        assertTrue(previewHtml.contains("PocketPalDebug"))
        assertTrue(previewHtml.contains("Star Runner initialized"))
        workspace.deleteProject(proj)
    }
}
