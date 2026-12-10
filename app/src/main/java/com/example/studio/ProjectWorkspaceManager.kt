package com.example.studio

import android.content.Context
import com.example.data.db.CodingProjectEntity
import com.example.data.db.ProjectDao
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

enum class ProjectTemplate(val label: String, val description: String) {
    RG35XXSP_PROCEDURAL_HTML("RG35XXSP Procedural Dungeon (HTML5)", "Self-contained 640x480 procedural HTML5 dungeon with canvas pixel sprites, WebAudio SFX & D-pad/ABXY controls."),
    RG35XXSP_NATIVE_PYGAME("RG35XXSP Native App (launch.sh + Pygame)", "Standalone native Linux app bundle (launch.sh + main.py) for muOS, Knulli, and Stock Anbernic OS."),
    SIDE_SCROLLER("Side-Scroller Runner", "Mobile touch side-scroller with scrolling world, platforms, coins, obstacles, and jump/move controls."),
    ARCADE("Star Runner (HTML5 Arcade)", "Touch/swipe space dodger with score, particles, and 60fps Canvas loop."),
    PLATFORMER("Hop Bot (Platformer)", "Side-view jump game with gravity, platforms, coins, and touch controls."),
    PUZZLE("Neon Grid (4x4 Puzzle)", "Interactive sliding/matching logic puzzle with move counter."),
    BLANK("Blank HTML5 Canvas", "Minimal HTML + CSS + JS starter ready for custom experiments.")
}

data class ProjectFileItem(
    val name: String,
    val absolutePath: String,
    val sizeBytes: Long
)

class ProjectWorkspaceManager(
    private val context: Context,
    private val projectDao: ProjectDao
) {
    val projectsRoot: File = File(context.filesDir, "projects").apply { mkdirs() }

    val projectsFlow: Flow<List<CodingProjectEntity>> = projectDao.observeProjects()

    suspend fun ensureStarterProjectIfEmpty() = withContext(Dispatchers.IO) {
        if (projectDao.getProjectsOnce().isEmpty()) {
            createProject(
                name = "Star Runner",
                description = "Playable HTML5 Canvas arcade game — edit code, preview live, and debug!",
                template = ProjectTemplate.ARCADE
            )
        }
    }

    suspend fun createProject(
        name: String,
        description: String,
        template: ProjectTemplate
    ): CodingProjectEntity = withContext(Dispatchers.IO) {
        createProjectFromFiles(
            name = name,
            description = description.ifBlank { template.description },
            templateType = template.name,
            files = templateFiles(name.trim().ifEmpty { "Untitled Game" }, template)
        )
    }

    suspend fun createProjectFromFiles(
        name: String,
        description: String,
        templateType: String = "CUSTOM_AI",
        files: Map<String, String>
    ): CodingProjectEntity = withContext(Dispatchers.IO) {
        val cleanName = name.trim().ifEmpty { "AI Game" }
        val slug = cleanName.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "project" }
        val dirName = "${slug}_${System.currentTimeMillis()}"
        val dir = File(projectsRoot, dirName).apply { mkdirs() }

        val normalizedFiles = files.toMutableMap()
        val hasWebFiles = normalizedFiles.keys.any {
            it.endsWith(".html", ignoreCase = true) ||
                it.endsWith(".css", ignoreCase = true) ||
                it.endsWith(".js", ignoreCase = true)
        }
        val isNativeAnbernic = !hasWebFiles && normalizedFiles.keys.any {
            it.endsWith(".sh", ignoreCase = true) ||
                it.endsWith(".py", ignoreCase = true) ||
                it.endsWith(".c", ignoreCase = true) ||
                it.endsWith(".cpp", ignoreCase = true) ||
                it.endsWith(".lua", ignoreCase = true)
        }

        if (!isNativeAnbernic && "index.html" !in normalizedFiles) {
            val hasCss = "style.css" in normalizedFiles
            val hasJs = "game.js" in normalizedFiles
            normalizedFiles["index.html"] = buildString {
                appendLine("<!DOCTYPE html>")
                appendLine("<html lang=\"en\"><head><meta charset=\"UTF-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1.0,maximum-scale=1.0,user-scalable=no\"><title>$cleanName</title>")
                if (hasCss) appendLine("<link rel=\"stylesheet\" href=\"style.css\">")
                appendLine("</head><body><canvas id=\"game\"></canvas>")
                if (hasJs) appendLine("<script src=\"game.js\"></script>")
                appendLine("</body></html>")
            }
        }

        for ((fileName, content) in normalizedFiles) {
            val safeName = fileName.trim().substringAfterLast('/').ifEmpty { "file.txt" }
            val normalizedText = if (safeName.endsWith(".sh") || safeName.endsWith(".py")) {
                content.replace("\r\n", "\n")
            } else {
                content
            }
            File(dir, safeName).writeText(normalizedText)
        }

        val entryFile = when {
            "index.html" in normalizedFiles -> "index.html"
            "launch.sh" in normalizedFiles -> "launch.sh"
            "main.py" in normalizedFiles -> "main.py"
            else -> normalizedFiles.keys.firstOrNull() ?: "index.html"
        }

        val now = System.currentTimeMillis()
        val entity = CodingProjectEntity(
            name = cleanName,
            description = description.ifBlank { "Created in PocketPal Studio" },
            templateType = if (isNativeAnbernic && templateType == "CUSTOM_AI") "RG35XXSP_NATIVE_AI" else templateType,
            rootDirName = dirName,
            entryFile = entryFile,
            createdAt = now,
            updatedAt = now
        )
        val id = projectDao.insert(entity)
        entity.copy(id = id)
    }

    suspend fun writeMultipleFiles(project: CodingProjectEntity, files: Map<String, String>) = withContext(Dispatchers.IO) {
        for ((fileName, content) in files) {
            val file = safeResolve(project, fileName) ?: continue
            file.parentFile?.mkdirs()
            val normalizedText = if (fileName.endsWith(".sh") || fileName.endsWith(".py")) {
                content.replace("\r\n", "\n")
            } else {
                content
            }
            file.writeText(normalizedText)
        }
        projectDao.update(project.copy(updatedAt = System.currentTimeMillis()))
    }

    suspend fun exportProjectZipBytes(project: CodingProjectEntity): ByteArray = withContext(Dispatchers.IO) {
        val slug = project.name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "pocketpal_app" }
        val files = listProjectFiles(project)
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            for (item in files) {
                val entry = ZipEntry("$slug/${item.name}")
                zip.putNextEntry(entry)
                val rawText = File(item.absolutePath).readText()
                val outText = if (item.name.endsWith(".sh") || item.name.endsWith(".py")) {
                    rawText.replace("\r\n", "\n")
                } else {
                    rawText
                }
                zip.write(outText.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        baos.toByteArray()
    }

    suspend fun deleteProject(project: CodingProjectEntity) = withContext(Dispatchers.IO) {
        File(projectsRoot, project.rootDirName).deleteRecursively()
        projectDao.deleteById(project.id)
    }

    suspend fun listProjectFiles(project: CodingProjectEntity): List<ProjectFileItem> = withContext(Dispatchers.IO) {
        val dir = File(projectsRoot, project.rootDirName)
        if (!dir.exists()) return@withContext emptyList()
        dir.listFiles()?.filter { it.isFile }?.sortedWith(
            compareBy<File> { it.name != "index.html" }.thenBy { it.name }
        )?.map {
            ProjectFileItem(it.name, it.absolutePath, it.length())
        } ?: emptyList()
    }

    suspend fun readFile(project: CodingProjectEntity, fileName: String): String = withContext(Dispatchers.IO) {
        val file = safeResolve(project, fileName) ?: return@withContext ""
        if (file.exists()) file.readText() else ""
    }

    suspend fun writeFile(project: CodingProjectEntity, fileName: String, content: String): Boolean = withContext(Dispatchers.IO) {
        val file = safeResolve(project, fileName) ?: return@withContext false
        file.parentFile?.mkdirs()
        file.writeText(content)
        projectDao.update(project.copy(updatedAt = System.currentTimeMillis()))
        true
    }

    suspend fun deleteFile(project: CodingProjectEntity, fileName: String): Boolean = withContext(Dispatchers.IO) {
        if (fileName == "index.html") return@withContext false
        val file = safeResolve(project, fileName) ?: return@withContext false
        val ok = file.delete()
        if (ok) projectDao.update(project.copy(updatedAt = System.currentTimeMillis()))
        ok
    }

    /**
     * Produces a self-contained HTML document combining index.html + inline local CSS/JS
     * and an optional non-intrusive debug console bridge for WebView preview.
     */
    suspend fun buildPreviewHtml(project: CodingProjectEntity, injectDebugBridge: Boolean = true): String =
        withContext(Dispatchers.IO) {
            val dir = File(projectsRoot, project.rootDirName)
            val indexFile = File(dir, "index.html")
            if (!indexFile.exists()) {
                return@withContext buildNativeInspectorHtml(project, dir)
            }
            var html = indexFile.readText()

            // Inline relative <link href="..."> and <script src="..."> cleanly from the project directory
            val cssRegex = Regex("""<link\s+[^>]*href=["']([^"']+\.css)["'][^>]*>""", RegexOption.IGNORE_CASE)
            html = cssRegex.replace(html) { match ->
                val ref = match.groupValues[1]
                val cssFile = safeResolve(project, ref)
                if (cssFile != null && cssFile.exists()) {
                    "<style>\n${cssFile.readText()}\n</style>"
                } else match.value
            }

            val jsRegex = Regex("""<script\s+[^>]*src=["']([^"']+\.js)["'][^>]*>\s*</script>""", RegexOption.IGNORE_CASE)
            html = jsRegex.replace(html) { match ->
                val ref = match.groupValues[1]
                val jsFile = safeResolve(project, ref)
                if (jsFile != null && jsFile.exists()) {
                    "<script>\n${jsFile.readText()}\n</script>"
                } else match.value
            }

            if (injectDebugBridge) {
                val bridgeScript = """
                    <script>
                    (function() {
                        function notify(level, msg) {
                            if (window.PocketPalDebug && window.PocketPalDebug.postLog) {
                                window.PocketPalDebug.postLog(level, String(msg));
                            }
                        }
                        window.addEventListener('error', function(e) {
                            notify('ERROR', (e.message || 'Script error') + ' (line ' + (e.lineno || '?') + ')');
                        });
                        window.addEventListener('unhandledrejection', function(e) {
                            notify('ERROR', 'Unhandled Promise: ' + (e.reason && e.reason.message ? e.reason.message : e.reason));
                        });
                        var origWarn = console.warn;
                        console.warn = function() {
                            notify('WARN', Array.prototype.slice.call(arguments).join(' '));
                            origWarn.apply(console, arguments);
                        };
                        var origError = console.error;
                        console.error = function() {
                            notify('ERROR', Array.prototype.slice.call(arguments).join(' '));
                            origError.apply(console, arguments);
                        };
                    })();
                    </script>
                """.trimIndent()
                html = if (html.contains("<head>", ignoreCase = true)) {
                    html.replaceFirst(Regex("<head>", RegexOption.IGNORE_CASE), "<head>\n$bridgeScript")
                } else {
                    "$bridgeScript\n$html"
                }
            }
            html
        }

    private fun buildNativeInspectorHtml(project: CodingProjectEntity, dir: File): String {
        val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }.orEmpty()
        val hasLaunchSh = files.any { it.name == "launch.sh" }
        val launchText = files.firstOrNull { it.name == "launch.sh" }?.readText().orEmpty()
        val mainText = files.firstOrNull { it.name.endsWith(".py") || it.name.endsWith(".c") || it.name.endsWith(".lua") }?.readText().orEmpty()
        val has640x480 = mainText.contains("640") && mainText.contains("480")
        val hasJoystick = mainText.contains("joystick", ignoreCase = true) || mainText.contains("SDL", ignoreCase = true)
        val hasShebang = launchText.startsWith("#!/bin/")
        val escapedName = project.name.replace("<", "&lt;")
        val fileRows = files.joinToString("") { f ->
            "<li><code>${f.name}</code> (${f.length()} bytes)</li>"
        }
        return """
            <!DOCTYPE html>
            <html><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1.0">
            <style>
              body { margin: 0; padding: 16px; background: #0f172a; color: #e2e8f0; font-family: system-ui, sans-serif; }
              .card { background: #1e293b; border: 1px solid #334155; border-radius: 12px; padding: 14px; margin-bottom: 12px; }
              h2 { margin: 0 0 6px; color: #5eead4; font-size: 18px; }
              .ok { color: #4ade80; font-weight: 600; }
              .warn { color: #fbbf24; font-weight: 600; }
              code { background: #0b1120; padding: 2px 6px; border-radius: 4px; color: #93c5fd; }
            </style></head>
            <body>
              <div class="card">
                <h2>Anbernic RG35XXSP Native App: $escapedName</h2>
                <p>This is a standalone Linux/ARM64 app bundle (not a browser webpage). Tap the ZIP export button in the toolbar to save a ready-to-deploy bundle for muOS, Knulli, or Anbernic Stock OS.</p>
              </div>
              <div class="card">
                <strong>Preflight Checks</strong>
                <ul>
                  <li class="${if (hasLaunchSh && hasShebang) "ok" else "warn"}">${if (hasLaunchSh && hasShebang) "PASS" else "CHECK"}: launch.sh entrypoint &amp; POSIX shebang</li>
                  <li class="${if (has640x480) "ok" else "warn"}">${if (has640x480) "PASS" else "INFO"}: 640x480 (4:3) RG35XXSP display configuration</li>
                  <li class="${if (hasJoystick) "ok" else "warn"}">${if (hasJoystick) "PASS" else "INFO"}: Joystick / SDL GameController / D-Pad handling</li>
                </ul>
              </div>
              <div class="card">
                <strong>Bundle Files (${files.size})</strong>
                <ul>$fileRows</ul>
              </div>
            </body></html>
        """.trimIndent()
    }

    private fun safeResolve(project: CodingProjectEntity, relativeName: String): File? {
        val clean = relativeName.trim().removePrefix("./")
        if (clean.isEmpty() || clean.contains("..") || clean.startsWith("/")) return null
        val root = File(projectsRoot, project.rootDirName).canonicalFile
        val target = File(root, clean).canonicalFile
        return if (target.path.startsWith(root.path)) target else null
    }

    private fun templateFiles(title: String, template: ProjectTemplate): Map<String, String> = when (template) {
        ProjectTemplate.RG35XXSP_PROCEDURAL_HTML -> AnbernicTemplates.proceduralHtmlDungeon(title)
        ProjectTemplate.RG35XXSP_NATIVE_PYGAME -> AnbernicTemplates.nativePygameApp(title)
        ProjectTemplate.SIDE_SCROLLER -> mapOf(
            "index.html" to """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                  <meta charset="UTF-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
                  <title>$title</title>
                  <link rel="stylesheet" href="style.css" />
                </head>
                <body>
                  <div id="hud">
                    <span id="score">Score: 0</span>
                    <span id="coins">Coins: 0</span>
                  </div>
                  <canvas id="game"></canvas>
                  <div id="controls">
                    <div id="joy"><div id="knob"></div></div>
                    <button id="jumpBtn">JUMP</button>
                  </div>
                  <button id="restartBtn" hidden>Play Again</button>
                  <script src="game.js"></script>
                </body>
                </html>
            """.trimIndent(),
            "style.css" to """
                * { box-sizing: border-box; margin: 0; padding: 0; user-select: none; -webkit-user-select: none; }
                body {
                  background: #0b1220;
                  color: #f8fafc;
                  font-family: system-ui, sans-serif;
                  height: 100vh;
                  display: flex;
                  flex-direction: column;
                  overflow: hidden;
                  touch-action: none;
                }
                #hud {
                  display: flex;
                  justify-content: space-between;
                  padding: 10px 16px;
                  background: #111827;
                  border-bottom: 1px solid #1e293b;
                  font-weight: 700;
                }
                #game { flex: 1; width: 100%; display: block; touch-action: none; }
                #controls {
                  height: 128px;
                  background: #0f172a;
                  border-top: 1px solid #1e293b;
                  display: flex;
                  align-items: center;
                  justify-content: space-between;
                  padding: 12px 24px;
                }
                #joy {
                  width: 96px;
                  height: 96px;
                  border-radius: 50%;
                  background: rgba(56, 189, 248, 0.16);
                  border: 2px solid #38bdf8;
                  position: relative;
                  touch-action: none;
                }
                #knob {
                  width: 40px;
                  height: 40px;
                  border-radius: 50%;
                  background: #38bdf8;
                  position: absolute;
                  left: 50%;
                  top: 50%;
                  transform: translate(-50%, -50%);
                }
                #jumpBtn {
                  padding: 20px 34px;
                  border: none;
                  border-radius: 16px;
                  background: #34d399;
                  color: #022c22;
                  font-size: 18px;
                  font-weight: 800;
                  touch-action: none;
                }
                #restartBtn {
                  position: fixed;
                  left: 50%;
                  top: 46%;
                  transform: translate(-50%, -50%);
                  padding: 14px 28px;
                  border: none;
                  border-radius: 14px;
                  background: #38bdf8;
                  color: #042f48;
                  font-size: 17px;
                  font-weight: 800;
                }
            """.trimIndent(),
            "game.js" to """
                const canvas = document.getElementById('game');
                const ctx = canvas.getContext('2d');
                const scoreEl = document.getElementById('score');
                const coinsEl = document.getElementById('coins');
                const joy = document.getElementById('joy');
                const knob = document.getElementById('knob');
                const jumpBtn = document.getElementById('jumpBtn');
                const restartBtn = document.getElementById('restartBtn');

                let w = 0, h = 0;
                function fit() { w = canvas.width = canvas.clientWidth; h = canvas.height = canvas.clientHeight; }
                window.addEventListener('resize', fit);
                fit();

                let moveX = 0, cameraX = 0, score = 0, coinsCount = 0, alive = true;
                const player = { x: 100, y: 100, w: 30, h: 42, vx: 0, vy: 0, grounded: false };
                let platforms = [], coins = [], spikes = [];

                function seedWorld() {
                  cameraX = 0; score = 0; coinsCount = 0; alive = true;
                  player.x = 100; player.y = 60; player.vx = 0; player.vy = 0;
                  platforms = []; coins = []; spikes = [];
                  for (let i = 0; i < 40; i++) {
                    const px = 220 + i * 210 + Math.random() * 40;
                    const py = h - 90 - (i % 3) * 58;
                    platforms.push({ x: px, y: py, w: 110, h: 14 });
                    coins.push({ x: px + 55, y: py - 24, r: 9, taken: false });
                    if (i > 0 && i % 2 === 0) spikes.push({ x: px + 145, w: 22, h: 24 });
                  }
                  restartBtn.hidden = true;
                }

                function doJump() {
                  if (alive && player.grounded) { player.vy = -12.5; player.grounded = false; }
                }

                function updateJoy(clientX) {
                  const rect = joy.getBoundingClientRect();
                  const maxR = rect.width / 2;
                  let dx = clientX - (rect.left + maxR);
                  if (dx > maxR) dx = maxR;
                  if (dx < -maxR) dx = -maxR;
                  knob.style.left = (maxR + dx) + 'px';
                  moveX = dx / maxR;
                }

                joy.addEventListener('pointerdown', (e) => { joy.setPointerCapture(e.pointerId); updateJoy(e.clientX); });
                joy.addEventListener('pointermove', (e) => { if (e.buttons > 0) updateJoy(e.clientX); });
                joy.addEventListener('pointerup', () => { moveX = 0; knob.style.left = '50%'; });
                joy.addEventListener('pointercancel', () => { moveX = 0; knob.style.left = '50%'; });
                jumpBtn.addEventListener('pointerdown', (e) => { e.preventDefault(); doJump(); });
                restartBtn.addEventListener('click', seedWorld);

                window.addEventListener('keydown', (e) => {
                  if (e.key === 'ArrowRight' || e.key === 'd') moveX = 1;
                  if (e.key === 'ArrowLeft' || e.key === 'a') moveX = -1;
                  if (e.key === 'ArrowUp' || e.key === 'w' || e.key === ' ') doJump();
                });
                window.addEventListener('keyup', (e) => {
                  if (['ArrowRight','d','ArrowLeft','a'].includes(e.key)) moveX = 0;
                });

                function loop() {
                  const groundY = h - 38;
                  if (alive) {
                    player.vx = moveX * 5.2;
                    player.x = Math.max(20, player.x + player.vx);
                    player.vy += 0.58;
                    const prevBottom = player.y + player.h;
                    player.y += player.vy;
                    player.grounded = false;

                    if (player.y + player.h >= groundY) {
                      player.y = groundY - player.h;
                      player.vy = 0;
                      player.grounded = true;
                    }
                    for (const p of platforms) {
                      if (player.x + player.w > p.x && player.x < p.x + p.w &&
                          prevBottom <= p.y + 6 && player.y + player.h >= p.y && player.vy >= 0) {
                        player.y = p.y - player.h;
                        player.vy = 0;
                        player.grounded = true;
                      }
                    }
                    cameraX = Math.max(0, player.x - w * 0.3);
                    score = Math.max(score, Math.floor(player.x / 10));

                    for (const c of coins) {
                      if (!c.taken && Math.hypot(player.x + player.w / 2 - c.x, player.y + player.h / 2 - c.y) < c.r + 18) {
                        c.taken = true;
                        coinsCount++;
                      }
                    }
                    for (const s of spikes) {
                      if (player.x + player.w - 4 > s.x && player.x + 4 < s.x + s.w &&
                          player.y + player.h > groundY - s.h + 4) {
                        alive = false;
                        restartBtn.hidden = false;
                        console.log('Hit obstacle at distance', score);
                      }
                    }
                    scoreEl.textContent = 'Score: ' + score;
                    coinsEl.textContent = 'Coins: ' + coinsCount;
                  }

                  // Sky & parallax hills
                  const grad = ctx.createLinearGradient(0, 0, 0, h);
                  grad.addColorStop(0, '#0f172a');
                  grad.addColorStop(1, '#1e3a8a');
                  ctx.fillStyle = grad;
                  ctx.fillRect(0, 0, w, h);

                  ctx.fillStyle = '#1e293b';
                  for (let i = -1; i < 6; i++) {
                    const hx = ((i * 220) - (cameraX * 0.3) % 220);
                    ctx.beginPath();
                    ctx.arc(hx + 110, groundY, 130, Math.PI, 0);
                    ctx.fill();
                  }

                  // Ground
                  ctx.fillStyle = '#059669';
                  ctx.fillRect(0, groundY, w, 6);
                  ctx.fillStyle = '#064e3b';
                  ctx.fillRect(0, groundY + 6, w, h - groundY);

                  ctx.save();
                  ctx.translate(-cameraX, 0);
                  ctx.fillStyle = '#38bdf8';
                  for (const p of platforms) ctx.fillRect(p.x, p.y, p.w, p.h);

                  ctx.fillStyle = '#fbbf24';
                  for (const c of coins) {
                    if (!c.taken) { ctx.beginPath(); ctx.arc(c.x, c.y, c.r, 0, Math.PI * 2); ctx.fill(); }
                  }

                  ctx.fillStyle = '#fb7185';
                  for (const s of spikes) {
                    ctx.beginPath();
                    ctx.moveTo(s.x, groundY);
                    ctx.lineTo(s.x + s.w / 2, groundY - s.h);
                    ctx.lineTo(s.x + s.w, groundY);
                    ctx.closePath();
                    ctx.fill();
                  }

                  // Player
                  ctx.fillStyle = alive ? '#34d399' : '#fb7185';
                  ctx.fillRect(player.x, player.y, player.w, player.h);
                  ctx.fillStyle = '#0f172a';
                  ctx.fillRect(player.x + 18, player.y + 8, 6, 6);
                  ctx.restore();

                  if (!alive) {
                    ctx.fillStyle = '#f8fafc';
                    ctx.font = 'bold 26px system-ui';
                    ctx.textAlign = 'center';
                    ctx.fillText('Game Over!', w / 2, h * 0.36);
                  }
                  requestAnimationFrame(loop);
                }
                seedWorld();
                console.log('Side-Scroller Runner ready');
                loop();
            """.trimIndent()
        )
        ProjectTemplate.ARCADE -> mapOf(
            "index.html" to """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                  <meta charset="UTF-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
                  <title>$title</title>
                  <link rel="stylesheet" href="style.css" />
                </head>
                <body>
                  <div id="hud">
                    <span id="score">Score: 0</span>
                    <span id="best">Best: 0</span>
                  </div>
                  <canvas id="game"></canvas>
                  <button id="restartBtn" hidden>Play Again</button>
                  <script src="game.js"></script>
                </body>
                </html>
            """.trimIndent(),
            "style.css" to """
                * { box-sizing: border-box; margin: 0; padding: 0; user-select: none; }
                body {
                  background: #090d1a;
                  color: #e2e8f0;
                  font-family: system-ui, sans-serif;
                  overflow: hidden;
                  touch-action: none;
                  display: flex;
                  flex-direction: column;
                  height: 100vh;
                }
                #hud {
                  display: flex;
                  justify-content: space-between;
                  padding: 12px 18px;
                  font-weight: 700;
                  font-size: 16px;
                  background: rgba(15, 23, 42, 0.85);
                  border-bottom: 1px solid #1e293b;
                }
                #game { flex: 1; width: 100%; display: block; }
                #restartBtn {
                  position: fixed;
                  left: 50%;
                  top: 56%;
                  transform: translate(-50%, -50%);
                  padding: 14px 28px;
                  border: none;
                  border-radius: 14px;
                  background: #38bdf8;
                  color: #042f48;
                  font-size: 17px;
                  font-weight: 800;
                }
            """.trimIndent(),
            "game.js" to """
                const canvas = document.getElementById('game');
                const ctx = canvas.getContext('2d');
                const scoreEl = document.getElementById('score');
                const bestEl = document.getElementById('best');
                const restartBtn = document.getElementById('restartBtn');

                let w = 0, h = 0;
                function resize() {
                  w = canvas.width = canvas.clientWidth;
                  h = canvas.height = canvas.clientHeight;
                }
                window.addEventListener('resize', resize);
                resize();

                let player = { x: w / 2, y: h * 0.8, r: 16 };
                let meteors = [];
                let stars = Array.from({ length: 40 }, () => ({
                  x: Math.random() * w, y: Math.random() * h, s: 1 + Math.random() * 2
                }));
                let score = 0, best = 0, alive = true, spawnTimer = 0;

                function resetGame() {
                  player.x = w / 2;
                  player.y = h * 0.8;
                  meteors = [];
                  score = 0;
                  alive = true;
                  restartBtn.hidden = true;
                  console.log('Game started');
                }

                canvas.addEventListener('pointermove', (e) => {
                  const rect = canvas.getBoundingClientRect();
                  player.x = Math.max(player.r, Math.min(w - player.r, e.clientX - rect.left));
                });
                canvas.addEventListener('pointerdown', (e) => {
                  const rect = canvas.getBoundingClientRect();
                  player.x = Math.max(player.r, Math.min(w - player.r, e.clientX - rect.left));
                });
                restartBtn.addEventListener('click', resetGame);

                function loop() {
                  ctx.fillStyle = '#090d1a';
                  ctx.fillRect(0, 0, w, h);

                  ctx.fillStyle = '#475569';
                  for (const st of stars) {
                    st.y += st.s;
                    if (st.y > h) { st.y = 0; st.x = Math.random() * w; }
                    ctx.fillRect(st.x, st.y, st.s, st.s);
                  }

                  if (alive) {
                    score += 1;
                    if (score > best) best = score;
                    scoreEl.textContent = 'Score: ' + score;
                    bestEl.textContent = 'Best: ' + best;

                    spawnTimer++;
                    if (spawnTimer > 22) {
                      spawnTimer = 0;
                      meteors.push({
                        x: Math.random() * (w - 30) + 15,
                        y: -20,
                        r: 12 + Math.random() * 14,
                        vy: 3.2 + Math.min(5, score / 450)
                      });
                    }

                    for (let i = meteors.length - 1; i >= 0; i--) {
                      const m = meteors[i];
                      m.y += m.vy;
                      ctx.beginPath();
                      ctx.arc(m.x, m.y, m.r, 0, Math.PI * 2);
                      ctx.fillStyle = '#fb7185';
                      ctx.fill();

                      const dx = m.x - player.x, dy = m.y - player.y;
                      if (Math.hypot(dx, dy) < m.r + player.r - 2) {
                        alive = false;
                        restartBtn.hidden = false;
                        console.log('Crash at score', score);
                      }
                      if (m.y > h + 40) meteors.splice(i, 1);
                    }
                  }

                  ctx.beginPath();
                  ctx.arc(player.x, player.y, player.r, 0, Math.PI * 2);
                  ctx.fillStyle = alive ? '#38bdf8' : '#fbbf24';
                  ctx.fill();

                  if (!alive) {
                    ctx.fillStyle = '#f8fafc';
                    ctx.font = 'bold 26px system-ui';
                    ctx.textAlign = 'center';
                    ctx.fillText('Game Over!', w / 2, h * 0.44);
                  }
                  requestAnimationFrame(loop);
                }
                console.log('Star Runner initialized');
                loop();
            """.trimIndent()
        )
        ProjectTemplate.PLATFORMER -> mapOf(
            "index.html" to """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                  <meta charset="UTF-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
                  <title>$title</title>
                  <link rel="stylesheet" href="style.css" />
                </head>
                <body>
                  <canvas id="c"></canvas>
                  <div id="controls">
                    <button id="leftBtn">◀</button>
                    <button id="jumpBtn">JUMP</button>
                    <button id="rightBtn">▶</button>
                  </div>
                  <script src="game.js"></script>
                </body>
                </html>
            """.trimIndent(),
            "style.css" to """
                * { margin: 0; padding: 0; box-sizing: border-box; user-select: none; }
                body { background: #0f172a; display: flex; flex-direction: column; height: 100vh; overflow: hidden; }
                #c { flex: 1; width: 100%; display: block; }
                #controls { display: flex; gap: 12px; padding: 12px; background: #1e293b; }
                button { flex: 1; padding: 16px; border: none; border-radius: 12px; background: #38bdf8; color: #042f48; font-weight: 800; font-size: 16px; }
            """.trimIndent(),
            "game.js" to """
                const c = document.getElementById('c');
                const ctx = c.getContext('2d');
                function fit() { c.width = c.clientWidth; c.height = c.clientHeight; }
                window.addEventListener('resize', fit); fit();
                const keys = { left: false, right: false };
                const bot = { x: 60, y: 120, vx: 0, vy: 0, size: 28, grounded: false };
                function bind(id, prop) {
                  const el = document.getElementById(id);
                  el.addEventListener('pointerdown', () => keys[prop] = true);
                  el.addEventListener('pointerup', () => keys[prop] = false);
                  el.addEventListener('pointerleave', () => keys[prop] = false);
                }
                bind('leftBtn', 'left'); bind('rightBtn', 'right');
                document.getElementById('jumpBtn').addEventListener('pointerdown', () => {
                  if (bot.grounded) { bot.vy = -12; bot.grounded = false; }
                });
                function tick() {
                  const floorY = c.height - 40;
                  bot.vx = (keys.right ? 4.5 : 0) - (keys.left ? 4.5 : 0);
                  bot.vy += 0.6;
                  bot.x = Math.max(0, Math.min(c.width - bot.size, bot.x + bot.vx));
                  bot.y += bot.vy;
                  if (bot.y + bot.size >= floorY) { bot.y = floorY - bot.size; bot.vy = 0; bot.grounded = true; }
                  ctx.fillStyle = '#0f172a'; ctx.fillRect(0, 0, c.width, c.height);
                  ctx.fillStyle = '#334155'; ctx.fillRect(0, floorY, c.width, 40);
                  ctx.fillStyle = '#34d399'; ctx.fillRect(bot.x, bot.y, bot.size, bot.size);
                  requestAnimationFrame(tick);
                }
                console.log('Hop Bot ready');
                tick();
            """.trimIndent()
        )
        ProjectTemplate.PUZZLE -> mapOf(
            "index.html" to """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                  <meta charset="UTF-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
                  <title>$title</title>
                  <link rel="stylesheet" href="style.css" />
                </head>
                <body>
                  <h2>$title</h2>
                  <p id="moves">Moves: 0</p>
                  <div id="grid"></div>
                  <script src="game.js"></script>
                </body>
                </html>
            """.trimIndent(),
            "style.css" to """
                body { background: #0a0f1c; color: #f1f5f9; font-family: system-ui, sans-serif; display: flex; flex-direction: column; align-items: center; justify-content: center; height: 100vh; gap: 12px; }
                #grid { display: grid; grid-template-columns: repeat(4, 68px); gap: 8px; }
                .tile { height: 68px; border-radius: 12px; border: none; font-size: 20px; font-weight: 800; background: #1e293b; color: #38bdf8; }
                .tile.on { background: #34d399; color: #022c22; }
            """.trimIndent(),
            "game.js" to """
                const grid = document.getElementById('grid');
                const movesEl = document.getElementById('moves');
                let state = Array.from({ length: 16 }, () => Math.random() > 0.5);
                let moves = 0;
                function toggle(idx) {
                  const r = Math.floor(idx / 4), c = idx % 4;
                  [[r,c],[r-1,c],[r+1,c],[r,c-1],[r,c+1]].forEach(([rr,cc]) => {
                    if (rr >= 0 && rr < 4 && cc >= 0 && cc < 4) state[rr*4+cc] = !state[rr*4+cc];
                  });
                  moves++;
                  movesEl.textContent = 'Moves: ' + moves;
                  render();
                }
                function render() {
                  grid.innerHTML = '';
                  state.forEach((on, i) => {
                    const b = document.createElement('button');
                    b.className = 'tile' + (on ? ' on' : '');
                    b.textContent = on ? '★' : '·';
                    b.onclick = () => toggle(i);
                    grid.appendChild(b);
                  });
                }
                console.log('Lights Puzzle ready');
                render();
            """.trimIndent()
        )
        ProjectTemplate.BLANK -> mapOf(
            "index.html" to """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                  <meta charset="UTF-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
                  <title>$title</title>
                  <link rel="stylesheet" href="style.css" />
                </head>
                <body>
                  <canvas id="canvas"></canvas>
                  <script src="game.js"></script>
                </body>
                </html>
            """.trimIndent(),
            "style.css" to "body { margin: 0; background: #0f172a; } canvas { display: block; width: 100vw; height: 100vh; }",
            "game.js" to "const c = document.getElementById('canvas'); const ctx = c.getContext('2d'); console.log('Blank canvas ready');"
        )
    }
}
