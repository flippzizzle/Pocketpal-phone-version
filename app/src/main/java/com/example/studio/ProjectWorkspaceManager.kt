package com.example.studio

import android.content.Context
import com.example.data.db.CodingProjectEntity
import com.example.data.db.ProjectDao
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

enum class ProjectTemplate(val label: String, val description: String) {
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
        val cleanName = name.trim().ifEmpty { "Untitled Game" }
        val slug = cleanName.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "project" }
        val dirName = "${slug}_${System.currentTimeMillis()}"
        val dir = File(projectsRoot, dirName).apply { mkdirs() }

        val files = templateFiles(cleanName, template)
        for ((fileName, content) in files) {
            File(dir, fileName).writeText(content)
        }

        val now = System.currentTimeMillis()
        val entity = CodingProjectEntity(
            name = cleanName,
            description = description.ifBlank { template.description },
            templateType = template.name,
            rootDirName = dirName,
            entryFile = "index.html",
            createdAt = now,
            updatedAt = now
        )
        val id = projectDao.insert(entity)
        entity.copy(id = id)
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
            val indexFile = File(dir, project.entryFile)
            var html = if (indexFile.exists()) indexFile.readText() else "<html><body><h3>No index.html</h3></body></html>"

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

    private fun safeResolve(project: CodingProjectEntity, relativeName: String): File? {
        val clean = relativeName.trim().removePrefix("./")
        if (clean.isEmpty() || clean.contains("..") || clean.startsWith("/")) return null
        val root = File(projectsRoot, project.rootDirName).canonicalFile
        val target = File(root, clean).canonicalFile
        return if (target.path.startsWith(root.path)) target else null
    }

    private fun templateFiles(title: String, template: ProjectTemplate): Map<String, String> = when (template) {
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
