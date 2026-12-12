package com.example

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.ai.ChecksumStatus
import com.example.ai.ModelManager
import com.example.backup.BackupIntegrityException
import com.example.backup.BackupManager
import com.example.data.db.CodingProjectEntity
import com.example.data.db.ConversationEntity
import com.example.data.db.MemoryCategory
import com.example.data.db.PocketPalDatabase
import com.example.data.memory.LearningActionResult
import com.example.data.memory.LearningEngine
import com.example.data.memory.MemoryRepository
import com.example.data.memory.MemoryRetriever
import com.example.data.prefs.InternetMode
import com.example.data.prefs.SettingsStore
import com.example.diagnostics.DiagnosticLogger
import com.example.research.DocumentIngestor
import com.example.research.WebResearchResult
import com.example.research.WebResearchService
import com.example.studio.CodeBundleExtractor
import com.example.studio.ProjectTemplate
import com.example.studio.ProjectWorkspaceManager
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlinx.coroutines.flow.first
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

    @Test
    fun `settings store automatic internet mode persists and enables search suggestion`() = runTest {
        val store = SettingsStore(context)
        store.updateInternetMode(InternetMode.AUTOMATIC)
        val loaded = store.settingsFlow.first()
        assertEquals(InternetMode.AUTOMATIC, loaded.internetMode)

        val webService = WebResearchService(context, OkHttpClient())
        assertTrue(webService.shouldSuggestSearch("Can you research Spinosaurus fossils?"))
        assertTrue(webService.shouldSuggestSearch("Tell me about Jupiter moons"))
        assertFalse(webService.shouldSuggestSearch("Build an HTML5 side-scroller game with touch controls"))

        val res = webService.search("Spinosaurus", loaded.internetMode, explicitPermissionGranted = false)
        assertFalse(res is WebResearchResult.BlockedOffline)
        assertFalse(res is WebResearchResult.NeedsPermission)
    }

    @Test
    fun `code bundle extractor parses multi-file html css js game into runnable studio project`() = runTest {
        val sampleReply = """
            ### Step 1: The HTML Skeleton (`index.html`)
            ```html
            <!DOCTYPE html>
            <html><head><title>PocketPal Runner</title><link rel="stylesheet" href="style.css"></head>
            <body><div id="game-container"><div id="player"></div></div><script src="game.js"></script></body></html>
            ```
            ### Step 2: Styling (`style.css`)
            ```css
            body { margin: 0; background: #102030; }
            #player { width: 40px; height: 40px; }
            ```
            ### Step 3: Game Loop (`game.js`)
            ```javascript
            const player = document.getElementById('player');
            function tick() { requestAnimationFrame(tick); }
            console.log('Runner ready');
            ```
        """.trimIndent()

        val bundle = CodeBundleExtractor.extract(sampleReply)
        assertNotNull(bundle)
        assertTrue(bundle!!.isWebProject)
        assertEquals(setOf("index.html", "style.css", "game.js"), bundle.files.keys)

        val workspace = ProjectWorkspaceManager(context, db.projectDao())
        val project = workspace.createProjectFromFiles(
            name = "PocketPal Runner",
            description = "Extracted from AI reply",
            files = bundle.files
        )
        val preview = workspace.buildPreviewHtml(project, injectDebugBridge = true)
        assertTrue(preview.contains("#102030"))
        assertTrue(preview.contains("Runner ready"))
        assertTrue(preview.contains("PocketPalDebug"))
        workspace.deleteProject(project)
    }

    @Test
    fun `side scroller template creates touch-playable html css js files`() = runTest {
        val workspace = ProjectWorkspaceManager(context, db.projectDao())
        val project = workspace.createProject("Turbo Runner", "Side-scroller", ProjectTemplate.SIDE_SCROLLER)
        val files = workspace.listProjectFiles(project).map { it.name }.toSet()
        assertTrue(files.containsAll(setOf("index.html", "style.css", "game.js")))

        val preview = workspace.buildPreviewHtml(project, injectDebugBridge = true)
        assertTrue(preview.contains("pointerdown"))
        assertTrue(preview.contains("Side-Scroller Runner ready"))
        workspace.deleteProject(project)
    }

    @Test
    fun `web research service validates safe public links and detects urls in prompts`() {
        val webService = WebResearchService(context, OkHttpClient())
        val urls = webService.extractUrls("Please research https://en.wikipedia.org/wiki/Anbernic and tell me about it.")
        assertEquals(listOf("https://en.wikipedia.org/wiki/Anbernic"), urls)
        assertTrue(webService.shouldSuggestSearch("Check https://example.com/guide.html"))
        assertTrue(webService.isSafePublicUrl("https://en.wikipedia.org/wiki/Anbernic"))
        assertFalse(webService.isSafePublicUrl("http://localhost:8080/admin"))
        assertFalse(webService.isSafePublicUrl("http://192.168.1.10/"))
        assertFalse(webService.isSafePublicUrl("http://127.0.0.1/"))
    }

    @Test
    fun `document ingestor extracts html pdf and chunks text for permanent memory`() {
        val (title, body) = DocumentIngestor.extractReadableTextFromHtml(
            "<html><head><title>RG35XXSP Notes</title><style>body{color:red}</style></head><body><h1>Allwinner H700</h1><p>Runs Pygame and SDL2 games at 640x480.</p><script>bad()</script></body></html>"
        )
        assertEquals("RG35XXSP Notes", title)
        assertTrue(body.contains("Runs Pygame and SDL2 games"))
        assertFalse(body.contains("bad()"))

        val fakePdf = "%PDF-1.4\n1 0 obj\n<< /Length 44 >>\nstream\nBT (PocketPal Anbernic Research Note) Tj ET\nendstream\nendobj".toByteArray()
        val pdfText = DocumentIngestor.extractReadableTextFromPdfBytes(fakePdf)
        assertTrue(pdfText.contains("PocketPal Anbernic Research Note"))

        val longText = List(12) { idx -> "Paragraph $idx: " + "x".repeat(250) }.joinToString("\n\n")
        val chunks = DocumentIngestor.chunkForMemory(longText, maxChunkChars = 900)
        assertTrue(chunks.size >= 3)
        assertTrue(chunks.all { it.length <= 900 })
    }

    @Test
    fun `anbernic rg35xxsp native and procedural html5 projects build inspect and export zip`() = runTest {
        val aiNativeReply = """
            ### `launch.sh`
            ```sh
            #!/bin/sh
            exec python3 "$(dirname "$0")/main.py"
            ```
            ### `main.py`
            ```python
            import pygame
            screen = pygame.display.set_mode((640, 480))
            pygame.joystick.init()
            ```
        """.trimIndent()

        val bundle = CodeBundleExtractor.extract(aiNativeReply)
        assertNotNull(bundle)
        assertTrue(bundle!!.isNativeAnbernicProject)
        assertFalse(bundle.isWebProject)
        assertEquals(setOf("launch.sh", "main.py"), bundle.files.keys)

        val workspace = ProjectWorkspaceManager(context, db.projectDao())
        val nativeProj = workspace.createProjectFromFiles(
            name = "SP Cavern",
            description = "Native Anbernic test",
            files = bundle.files
        )
        assertEquals("launch.sh", nativeProj.entryFile)
        val inspectorHtml = workspace.buildPreviewHtml(nativeProj, injectDebugBridge = false)
        assertTrue(inspectorHtml.contains("PASS: launch.sh"))
        assertTrue(inspectorHtml.contains("PASS: 640x480"))

        val zipBytes = workspace.exportProjectZipBytes(nativeProj)
        val zipEntries = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                zipEntries.add(entry.name)
                entry = zis.nextEntry
            }
        }
        assertTrue(zipEntries.any { it.endsWith("/launch.sh") })
        assertTrue(zipEntries.any { it.endsWith("/main.py") })
        workspace.deleteProject(nativeProj)

        val htmlProj = workspace.createProject("SP Dungeon", "Procedural", ProjectTemplate.RG35XXSP_PROCEDURAL_HTML)
        val selfContainedHtml = workspace.buildPreviewHtml(htmlProj, injectDebugBridge = false)
        assertTrue(selfContainedHtml.contains("generateDungeon"))
        assertTrue(selfContainedHtml.contains("width=\"640\" height=\"480\""))
        workspace.deleteProject(htmlProj)
    }

    @Test
    fun `tampered backup sha256 is rejected before modifying data and full v2 backup restores settings and projects`() = runTest {
        repo.saveMemory(title = "Capital", content = "Capital of kingdom is Silverbrook.", category = MemoryCategory.TAUGHT_FACT)
        val settingsStore = SettingsStore(context)
        settingsStore.updateCompanionName("Nova")
        val exportedJson = BackupManager(
            context = context,
            memoryRepository = repo,
            chatDao = db.chatDao(),
            trainingDao = db.trainingDao(),
            database = db,
            projectDao = db.projectDao(),
            settingsStore = settingsStore
        ).exportFullBackupJson()

        val tamperedJson = exportedJson.replace("Silverbrook", "TamperedCity")
        val cleanDb = Room.inMemoryDatabaseBuilder(context, PocketPalDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val cleanRepo = MemoryRepository(cleanDb.memoryDao())
            val cleanBackup = BackupManager(
                context = context,
                memoryRepository = cleanRepo,
                chatDao = cleanDb.chatDao(),
                trainingDao = cleanDb.trainingDao(),
                database = cleanDb,
                projectDao = cleanDb.projectDao(),
                settingsStore = settingsStore
            )
            var integrityRejected = false
            try {
                cleanBackup.importBackupFromJsonString(tamperedJson)
            } catch (_: BackupIntegrityException) {
                integrityRejected = true
            }
            assertTrue("Tampered SHA-256 backup must throw BackupIntegrityException", integrityRejected)
            assertEquals("Clean DB must remain untouched on checksum rejection", 0, cleanRepo.getActiveMemories().size)

            // Valid full backup restores memories & portable settings cleanly
            val validSummary = cleanBackup.importBackupFromJsonString(exportedJson)
            assertTrue(validSummary.checksumVerified)
            assertTrue(validSummary.restoredSettings)
            assertEquals(1, validSummary.importedMemories)
            assertEquals("Nova", settingsStore.settingsFlow.first().companionName)
        } finally {
            cleanDb.close()
        }
    }

    @Test
    fun `model manager rejects html payloads and checksum mismatches and accepts valid binary`() = runTest {
        val manager = ModelManager(context, OkHttpClient())
        val htmlSpoof = File(manager.modelsDir, "spoof.litertlm")
        val realPayload = File(manager.modelsDir, "valid_test.litertlm")
        try {
            htmlSpoof.writeText("<!DOCTYPE html><html><body>404 Not Found</body></html>")
            val htmlRes = manager.verifyModelIntegrity(htmlSpoof.absolutePath)
            assertEquals(ChecksumStatus.INVALID_PAYLOAD, htmlRes.status)
            assertFalse(htmlRes.isAcceptable)

            val bytes = ByteArray(256) { (it * 7).toByte() }
            realPayload.writeBytes(bytes)
            val expectedSha = MessageDigest.getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it) }

            val mismatchRes = manager.verifyModelIntegrity(realPayload.absolutePath, "0".repeat(64))
            assertEquals(ChecksumStatus.MISMATCH, mismatchRes.status)
            assertFalse(mismatchRes.isAcceptable)

            val matchRes = manager.verifyModelIntegrity(realPayload.absolutePath, expectedSha)
            assertEquals(ChecksumStatus.VERIFIED_MATCH, matchRes.status)
            assertTrue(matchRes.isAcceptable)
        } finally {
            htmlSpoof.delete()
            realPayload.delete()
            File("${realPayload.absolutePath}.sha256").delete()
        }
    }

    @Test
    fun `nondestructive migration 1 to 2 preserves existing memories conversations and projects`() = runTest {
        val dbName = "migration_test_${System.currentTimeMillis()}.db"
        val factory = FrameworkSQLiteOpenHelperFactory()
        val v1Callback = object : SupportSQLiteOpenHelper.Callback(1) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `memories` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `content` TEXT NOT NULL, `category` TEXT NOT NULL, `tags` TEXT NOT NULL, `sourceType` TEXT NOT NULL, `verificationStatus` TEXT NOT NULL, `citationUrl` TEXT NOT NULL, `importance` INTEGER NOT NULL, `retrievalCount` INTEGER NOT NULL, `lastAccessedAt` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `supersededById` INTEGER, `revisionHistoryJson` TEXT NOT NULL, `isPinned` INTEGER NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_memories_category` ON `memories` (`category`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_memories_isPinned` ON `memories` (`isPinned`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_memories_supersededById` ON `memories` (`supersededById`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_memories_updatedAt` ON `memories` (`updatedAt`)")
                db.execSQL("CREATE TABLE IF NOT EXISTS `conversations` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `summary` TEXT NOT NULL, `modelId` TEXT NOT NULL, `isPinned` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_conversations_updatedAt` ON `conversations` (`updatedAt`)")
                db.execSQL("CREATE TABLE IF NOT EXISTS `chat_messages` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `conversationId` INTEGER NOT NULL, `role` TEXT NOT NULL, `content` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `usedMemoryIdsJson` TEXT NOT NULL, `citationsJson` TEXT NOT NULL, `inferenceMode` TEXT NOT NULL, `ttftMs` INTEGER NOT NULL, `tokensPerSec` REAL NOT NULL, `errorMessage` TEXT, FOREIGN KEY(`conversationId`) REFERENCES `conversations`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_chat_messages_conversationId` ON `chat_messages` (`conversationId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_chat_messages_timestamp` ON `chat_messages` (`timestamp`)")
                db.execSQL("CREATE TABLE IF NOT EXISTS `lessons` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `subject` TEXT NOT NULL, `information` TEXT NOT NULL, `examples` TEXT NOT NULL, `relatedConcepts` TEXT NOT NULL, `question` TEXT NOT NULL, `expectedAnswer` TEXT NOT NULL, `createdAt` INTEGER NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_lessons_subject` ON `lessons` (`subject`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_lessons_createdAt` ON `lessons` (`createdAt`)")
                db.execSQL("CREATE TABLE IF NOT EXISTS `quiz_attempts` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `lessonId` INTEGER, `question` TEXT NOT NULL, `expectedAnswer` TEXT NOT NULL, `modelAnswer` TEXT NOT NULL, `passedObjective` INTEGER NOT NULL, `evaluationNotes` TEXT NOT NULL, `timestamp` INTEGER NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_quiz_attempts_lessonId` ON `quiz_attempts` (`lessonId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_quiz_attempts_timestamp` ON `quiz_attempts` (`timestamp`)")
                db.execSQL("CREATE TABLE IF NOT EXISTS `coding_projects` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `description` TEXT NOT NULL, `templateType` TEXT NOT NULL, `rootDirName` TEXT NOT NULL, `entryFile` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_coding_projects_updatedAt` ON `coding_projects` (`updatedAt`)")
            }
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }
        val helper = factory.create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(v1Callback)
                .build()
        )
        helper.writableDatabase.use { v1Db ->
            v1Db.execSQL("INSERT INTO `memories` (`title`,`content`,`category`,`tags`,`sourceType`,`verificationStatus`,`citationUrl`,`importance`,`retrievalCount`,`lastAccessedAt`,`createdAt`,`updatedAt`,`supersededById`,`revisionHistoryJson`,`isPinned`) VALUES ('V1 Fact','Preserved across migration','TAUGHT_FACT','','USER_SUPPLIED','USER_CONFIRMED','',4,0,0,100,100,NULL,'[]',1)")
            v1Db.execSQL("INSERT INTO `coding_projects` (`name`,`description`,`templateType`,`rootDirName`,`entryFile`,`createdAt`,`updatedAt`) VALUES ('Legacy Game','Pre-v2 project','ARCADE','legacy_dir','index.html',100,100)")
        }
        helper.close()

        val migratedDb = Room.databaseBuilder(context, PocketPalDatabase::class.java, dbName)
            .addMigrations(*PocketPalDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            val mems = migratedDb.memoryDao().getAllMemoriesOnce()
            assertEquals(1, mems.size)
            assertEquals("Preserved across migration", mems.first().content)

            val projs = migratedDb.projectDao().getProjectsOnce()
            assertEquals(1, projs.size)
            assertEquals("Legacy Game", projs.first().name)
            assertEquals("", projs.first().repairTaskStateJson)
        } finally {
            migratedDb.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun `diagnostic logger persists fatal crash trace and redacts secrets`() {
        val logDir = File(context.cacheDir, "diag_test_${System.currentTimeMillis()}")
        try {
            val logger = DiagnosticLogger(context, logDir)
            logger.includeSensitiveLogs = false
            logger.recordFatalException(
                "worker-1",
                IllegalStateException("Crash near sk-secretkey998877665544332211"),
                stateSummary = "phase=PATCH api_key=myTopSecret1234"
            )
            val summary = logger.readCrashSummary()
            assertNotNull(summary)
            assertFalse(summary!!.contains("sk-secretkey998877665544332211"))
            assertFalse(summary.contains("myTopSecret1234"))
            assertTrue(summary.contains("[REDACTED]"))
            assertTrue(logger.exportReport("Engine=OK").contains("PocketPal Crash Report"))
        } finally {
            logDir.deleteRecursively()
        }
    }
}
