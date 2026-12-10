package com.example.studio

/**
 * Templates tailored for Anbernic RG35XXSP (Allwinner H700 ARM64, 1GB RAM, 640x480 4:3, D-pad + ABXY + Start/Select):
 * 1. Self-contained 640x480 HTML5 procedural dungeon game (procedural BSP map, pixel-art canvas sprites, WebAudio SFX, zero external files).
 * 2. Native Anbernic standalone Linux app bundle (launch.sh + main.py Pygame/SDL2 with RG35XXSP joystick/keyboard bindings & procedural cavern generator).
 */
object AnbernicTemplates {

    fun proceduralHtmlDungeon(title: String): Map<String, String> = mapOf(
        "index.html" to """
<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="UTF-8">
  <meta name="viewport" content="width=device-width,initial-scale=1.0,maximum-scale=1.0,user-scalable=no">
  <title>$title</title>
  <link rel="stylesheet" href="style.css">
</head>
<body>
  <div id="handheld">
    <div id="hud">
      <span id="title">$title</span>
      <span id="stats">LVL 1 • HP 5 • GOLD 0</span>
    </div>
    <canvas id="screen" width="640" height="480"></canvas>
    <div id="controls">
      <div class="dpad">
        <button data-key="ArrowUp" class="up">▲</button>
        <button data-key="ArrowLeft" class="left">◀</button>
        <button data-key="ArrowRight" class="right">▶</button>
        <button data-key="ArrowDown" class="down">▼</button>
      </div>
      <div class="meta-btns">
        <button data-key="Shift" class="pill">SEED</button>
        <button data-key="Enter" class="pill">RESTART</button>
      </div>
      <div class="abxy">
        <button data-key="KeyX" class="btn x">X</button>
        <button data-key="KeyA" class="btn y">Y</button>
        <button data-key="KeyZ" class="btn a">A</button>
        <button data-key="KeyS" class="btn b">B</button>
      </div>
    </div>
  </div>
  <script src="game.js"></script>
</body>
</html>
        """.trimIndent(),
        "style.css" to """
* { box-sizing: border-box; user-select: none; -webkit-user-select: none; }
html, body {
  margin: 0; padding: 0; width: 100%; height: 100%; overflow: hidden;
  background: #0d1017; color: #e2e8f0; font-family: monospace;
  display: flex; align-items: center; justify-content: center;
}
#handheld {
  width: 100%; max-width: 680px; height: 100%; max-height: 100vh;
  display: flex; flex-direction: column; align-items: center; justify-content: space-between;
  padding: 6px 8px;
}
#hud {
  width: 100%; display: flex; justify-content: space-between; align-items: center;
  font-size: 13px; color: #5eead4; padding: 2px 4px;
}
#screen {
  width: 100%; max-height: 62vh; aspect-ratio: 4 / 3; object-fit: contain;
  background: #12151f; border: 2px solid #2b354b; border-radius: 8px;
  image-rendering: pixelated; touch-action: none;
}
#controls {
  width: 100%; display: flex; align-items: center; justify-content: space-between;
  padding: 6px 4px 4px; gap: 8px;
}
.dpad {
  display: grid; grid-template-columns: 44px 44px 44px; grid-template-rows: 40px 40px 40px;
  gap: 2px;
}
.dpad button {
  background: #1e293b; color: #f8fafc; border: 2px solid #475569; border-radius: 8px;
  font-size: 16px; touch-action: none;
}
.dpad .up { grid-column: 2; grid-row: 1; }
.dpad .left { grid-column: 1; grid-row: 2; }
.dpad .right { grid-column: 3; grid-row: 2; }
.dpad .down { grid-column: 2; grid-row: 3; }
.meta-btns { display: flex; flex-direction: column; gap: 8px; }
.pill {
  background: #334155; color: #cbd5e1; border: 1px solid #64748b;
  border-radius: 999px; padding: 8px 12px; font-size: 11px; font-weight: bold; touch-action: none;
}
.abxy {
  display: grid; grid-template-columns: 44px 44px 44px; grid-template-rows: 40px 40px 40px;
  gap: 2px;
}
.btn {
  border-radius: 50%; border: 2px solid rgba(255,255,255,0.25); color: #0f172a;
  font-weight: bold; font-size: 14px; touch-action: none;
}
.btn.x { grid-column: 2; grid-row: 1; background: #60a5fa; }
.btn.y { grid-column: 1; grid-row: 2; background: #4ade80; }
.btn.a { grid-column: 3; grid-row: 2; background: #f87171; }
.btn.b { grid-column: 2; grid-row: 3; background: #facc15; }
button:active { transform: scale(0.94); filter: brightness(1.2); }
        """.trimIndent(),
        "game.js" to """
// Self-contained RG35XXSP Procedural Dungeon (640x480 4:3, zero external assets)
const canvas = document.getElementById('screen');
const ctx = canvas.getContext('2d');
ctx.imageSmoothingEnabled = false;
const statsEl = document.getElementById('stats');

const TILE = 16;
const COLS = 40; // 40 * 16 = 640
const ROWS = 30; // 30 * 16 = 480

let seed = (Date.now() & 0xffffff);
function rng() {
  seed = (seed * 1664525 + 1013904223) >>> 0;
  return seed / 4294967296;
}

// Procedural 16x16 pixel art tiles rendered to offscreen canvases
function makeSprite(drawFn) {
  const c = document.createElement('canvas');
  c.width = TILE; c.height = TILE;
  drawFn(c.getContext('2d'));
  return c;
}

const sprWall = makeSprite((g) => {
  g.fillStyle = '#252b3b'; g.fillRect(0, 0, 16, 16);
  g.fillStyle = '#364156'; g.fillRect(1, 1, 14, 6); g.fillRect(1, 9, 6, 6); g.fillRect(9, 9, 6, 6);
  g.fillStyle = '#181c26'; g.fillRect(0, 7, 16, 1); g.fillRect(7, 8, 1, 8);
});
const sprFloor = makeSprite((g) => {
  g.fillStyle = '#141923'; g.fillRect(0, 0, 16, 16);
  g.fillStyle = '#1d2534'; g.fillRect(3, 4, 2, 2); g.fillRect(11, 11, 2, 1);
});
const sprHero = makeSprite((g) => {
  g.fillStyle = '#38bdf8'; g.fillRect(4, 5, 8, 8);
  g.fillStyle = '#fde68a'; g.fillRect(5, 2, 6, 4);
  g.fillStyle = '#0f172a'; g.fillRect(6, 3, 1, 1); g.fillRect(9, 3, 1, 1);
  g.fillStyle = '#94a3b8'; g.fillRect(12, 6, 2, 6);
});
const sprSlime = makeSprite((g) => {
  g.fillStyle = '#ef4444'; g.fillRect(3, 6, 10, 8); g.fillRect(5, 4, 6, 2);
  g.fillStyle = '#ffffff'; g.fillRect(5, 8, 2, 2); g.fillRect(9, 8, 2, 2);
});
const sprCoin = makeSprite((g) => {
  g.fillStyle = '#facc15'; g.fillRect(5, 4, 6, 8);
  g.fillStyle = '#fef08a'; g.fillRect(6, 5, 2, 6);
});
const sprStairs = makeSprite((g) => {
  g.fillStyle = '#2dd4bf'; g.fillRect(2, 2, 12, 12);
  g.fillStyle = '#0f172a';
  g.fillRect(4, 4, 8, 2); g.fillRect(4, 7, 8, 2); g.fillRect(4, 10, 8, 2);
});

// Tiny WebAudio chiptune synth (no external sound files)
let audioCtx = null;
function beep(freq, dur = 0.06, type = 'square') {
  try {
    if (!audioCtx) audioCtx = new (window.AudioContext || window.webkitAudioContext)();
    const osc = audioCtx.createOscillator();
    const gain = audioCtx.createGain();
    osc.type = type; osc.frequency.value = freq;
    gain.gain.setValueAtTime(0.05, audioCtx.currentTime);
    gain.gain.exponentialRampToValueAtTime(0.001, audioCtx.currentTime + dur);
    osc.connect(gain); gain.connect(audioCtx.destination);
    osc.start(); osc.stop(audioCtx.currentTime + dur);
  } catch (_) {}
}

let map = [];
let rooms = [];
let level = 1, hp = 5, gold = 0, gameOver = false;
let player = { x: 2, y: 2, cooldown: 0 };
let enemies = [];
let coins = [];
let stairs = { x: 10, y: 10 };
let slashTimer = 0;

function generateDungeon() {
  map = Array.from({ length: ROWS }, () => Array(COLS).fill(1));
  rooms = [];
  const attempts = 28;
  for (let i = 0; i < attempts; i++) {
    const w = 4 + Math.floor(rng() * 6);
    const h = 4 + Math.floor(rng() * 5);
    const x = 1 + Math.floor(rng() * (COLS - w - 2));
    const y = 1 + Math.floor(rng() * (ROWS - h - 2));
    const overlaps = rooms.some(r => x <= r.x + r.w + 1 && x + w + 1 >= r.x && y <= r.y + r.h + 1 && y + h + 1 >= r.y);
    if (!overlaps) {
      for (let ry = y; ry < y + h; ry++) {
        for (let rx = x; rx < x + w; rx++) map[ry][rx] = 0;
      }
      const cx = Math.floor(x + w / 2), cy = Math.floor(y + h / 2);
      if (rooms.length > 0) {
        const prev = rooms[rooms.length - 1];
        let tx = prev.cx, ty = prev.cy;
        while (tx !== cx) { map[ty][tx] = 0; tx += tx < cx ? 1 : -1; }
        while (ty !== cy) { map[ty][tx] = 0; ty += ty < cy ? 1 : -1; }
      }
      rooms.push({ x, y, w, h, cx, cy });
    }
  }
  const start = rooms[0] || { cx: 3, cy: 3 };
  const end = rooms[rooms.length - 1] || { cx: 35, cy: 25 };
  player.x = start.cx; player.y = start.cy;
  stairs = { x: end.cx, y: end.cy };

  enemies = [];
  coins = [];
  for (let i = 1; i < rooms.length; i++) {
    const r = rooms[i];
    if (rng() < 0.75) coins.push({ x: r.cx, y: r.cy });
    if (i > 0 && rng() < 0.65) {
      enemies.push({ x: r.x + 1, y: r.y + 1, tick: 0 });
    }
  }
  updateHud();
}

function updateHud() {
  statsEl.textContent = 'LVL ' + level + ' • HP ' + hp + ' • GOLD ' + gold;
}

const keys = {};
function setKey(code, down) {
  keys[code] = down;
  if (down && code === 'KeyZ') attackAdjacent();
  if (down && code === 'Enter' && gameOver) restartGame();
  if (down && code === 'Shift') { seed = (Date.now() ^ 0x5f3759df) >>> 0; level = 1; hp = 5; gold = 0; gameOver = false; generateDungeon(); }
}

window.addEventListener('keydown', (e) => setKey(e.code, true));
window.addEventListener('keyup', (e) => setKey(e.code, false));

document.querySelectorAll('[data-key]').forEach((btn) => {
  const code = btn.getAttribute('data-key');
  btn.addEventListener('pointerdown', (e) => { e.preventDefault(); setKey(code, true); });
  btn.addEventListener('pointerup', (e) => { e.preventDefault(); setKey(code, false); });
  btn.addEventListener('pointercancel', () => setKey(code, false));
});

function pollGamepad() {
  const pads = navigator.getGamepads ? navigator.getGamepads() : [];
  const gp = pads && pads[0];
  if (!gp || !gp.buttons) return;
  const axes = gp.axes || [0, 0];
  keys.ArrowUp = axes[1] < -0.5 || !!(gp.buttons[12] && gp.buttons[12].pressed);
  keys.ArrowDown = axes[1] > 0.5 || !!(gp.buttons[13] && gp.buttons[13].pressed);
  keys.ArrowLeft = axes[0] < -0.5 || !!(gp.buttons[14] && gp.buttons[14].pressed);
  keys.ArrowRight = axes[0] > 0.5 || !!(gp.buttons[15] && gp.buttons[15].pressed);
  if (gp.buttons[0] && gp.buttons[0].pressed) attackAdjacent();
  if (gp.buttons[9] && gp.buttons[9].pressed && gameOver) restartGame();
}

function attackAdjacent() {
  if (gameOver || slashTimer > 0) return;
  slashTimer = 10;
  beep(520, 0.05, 'triangle');
  enemies = enemies.filter((e) => {
    const dist = Math.abs(e.x - player.x) + Math.abs(e.y - player.y);
    if (dist <= 1) { gold += 5; beep(780, 0.08); return false; }
    return true;
  });
  updateHud();
}

function restartGame() {
  level = 1; hp = 5; gold = 0; gameOver = false;
  generateDungeon();
}

function step() {
  pollGamepad();
  if (slashTimer > 0) slashTimer--;
  if (gameOver) return;

  if (player.cooldown > 0) {
    player.cooldown--;
  } else {
    let dx = 0, dy = 0;
    if (keys.ArrowUp) dy = -1;
    else if (keys.ArrowDown) dy = 1;
    else if (keys.ArrowLeft) dx = -1;
    else if (keys.ArrowRight) dx = 1;
    if (dx !== 0 || dy !== 0) {
      const nx = player.x + dx, ny = player.y + dy;
      if (map[ny] && map[ny][nx] === 0) {
        player.x = nx; player.y = ny;
        player.cooldown = 7;
      }
    }
  }

  coins = coins.filter((c) => {
    if (c.x === player.x && c.y === player.y) {
      gold += 10; beep(920, 0.07); updateHud();
      return false;
    }
    return true;
  });

  if (player.x === stairs.x && player.y === stairs.y) {
    level++; hp = Math.min(5, hp + 1); beep(660, 0.12);
    generateDungeon();
    return;
  }

  enemies.forEach((e) => {
    e.tick++;
    if (e.tick % 24 === 0) {
      const dx = Math.sign(player.x - e.x);
      const dy = Math.sign(player.y - e.y);
      const tryX = rng() < 0.5;
      const nx = tryX ? e.x + dx : e.x;
      const ny = tryX ? e.y : e.y + dy;
      if (map[ny] && map[ny][nx] === 0) { e.x = nx; e.y = ny; }
      if (e.x === player.x && e.y === player.y) {
        hp--; beep(160, 0.14, 'sawtooth'); updateHud();
        if (hp <= 0) gameOver = true;
      }
    }
  });
}

function render() {
  for (let y = 0; y < ROWS; y++) {
    for (let x = 0; x < COLS; x++) {
      ctx.drawImage(map[y][x] === 1 ? sprWall : sprFloor, x * TILE, y * TILE);
    }
  }
  ctx.drawImage(sprStairs, stairs.x * TILE, stairs.y * TILE);
  coins.forEach((c) => ctx.drawImage(sprCoin, c.x * TILE, c.y * TILE));
  enemies.forEach((e) => ctx.drawImage(sprSlime, e.x * TILE, e.y * TILE));
  ctx.drawImage(sprHero, player.x * TILE, player.y * TILE);

  if (slashTimer > 0) {
    ctx.strokeStyle = '#7dd3fc';
    ctx.lineWidth = 2;
    ctx.strokeRect((player.x - 1) * TILE, (player.y - 1) * TILE, TILE * 3, TILE * 3);
  }

  if (gameOver) {
    ctx.fillStyle = 'rgba(0,0,0,0.72)';
    ctx.fillRect(140, 170, 360, 130);
    ctx.fillStyle = '#f87171'; ctx.font = 'bold 24px monospace'; ctx.textAlign = 'center';
    ctx.fillText('GAME OVER', 320, 220);
    ctx.fillStyle = '#e2e8f0'; ctx.font = '14px monospace';
    ctx.fillText('Press START / ENTER to retry', 320, 260);
  }
}

function loop() {
  step();
  render();
  requestAnimationFrame(loop);
}

generateDungeon();
console.log('RG35XXSP Procedural Dungeon initialized (640x480)');
requestAnimationFrame(loop);
        """.trimIndent()
    )

    fun nativePygameApp(title: String): Map<String, String> = mapOf(
        "launch.sh" to """
#!/bin/sh
progdir=${'$'}(dirname "${'$'}0")
cd "${'$'}progdir" || exit 1
export SDL_GAMECONTROLLERCONFIG="${'$'}{SDL_GAMECONTROLLERCONFIG:-}"
export PYTHONUNBUFFERED=1
exec python3 "${'$'}progdir/main.py"
        """.trimIndent(),
        "main.py" to """
#!/usr/bin/env python3
\"\"\"
$title — Native Anbernic RG35XXSP Standalone App (640x480, Pygame/SDL2)
Procedural Dungeon Generator + Procedural Pixel Surfaces + RG35XXSP Gamepad & Keyboard Input
\"\"\"
import random
import sys
import pygame

SCREEN_W, SCREEN_H = 640, 480
TILE = 16
COLS, ROWS = SCREEN_W // TILE, SCREEN_H // TILE

def generate_map(seed_val):
    rng = random.Random(seed_val)
    grid = [[1] * COLS for _ in range(ROWS)]
    rooms = []
    for _ in range(28):
        w = rng.randint(4, 9)
        h = rng.randint(4, 8)
        x = rng.randint(1, COLS - w - 2)
        y = rng.randint(1, ROWS - h - 2)
        if any(x <= r[0] + r[2] + 1 and x + w + 1 >= r[0] and y <= r[1] + r[3] + 1 and y + h + 1 >= r[1] for r in rooms):
            continue
        for ry in range(y, y + h):
            for rx in range(x, x + w):
                grid[ry][rx] = 0
        cx, cy = x + w // 2, y + h // 2
        if rooms:
            px, py = rooms[-1][4], rooms[-1][5]
            tx, ty = px, py
            while tx != cx:
                grid[ty][tx] = 0
                tx += 1 if tx < cx else -1
            while ty != cy:
                grid[ty][tx] = 0
                ty += 1 if ty < cy else -1
        rooms.append((x, y, w, h, cx, cy))
    return grid, rooms

def main():
    pygame.init()
    pygame.joystick.init()
    screen = pygame.display.set_mode((SCREEN_W, SCREEN_H))
    pygame.display.set_caption("$title")
    clock = pygame.time.Clock()
    font = pygame.font.SysFont("monospace", 16, bold=True)

    joysticks = [pygame.joystick.Joystick(i) for i in range(pygame.joystick.get_count())]
    for js in joysticks:
        js.init()

    level = 1
    gold = 0
    seed_val = random.randint(1, 999999)
    grid, rooms = generate_map(seed_val)
    px, py = (rooms[0][4], rooms[0][5]) if rooms else (2, 2)
    sx, sy = (rooms[-1][4], rooms[-1][5]) if rooms else (COLS - 3, ROWS - 3)
    coins = [(r[4], r[5]) for r in rooms[1:-1]]

    move_cd = 0
    running = True
    while running:
        for event in pygame.event.get():
            if event.type == pygame.QUIT:
                running = False
            elif event.type == pygame.KEYDOWN:
                if event.key in (pygame.K_ESCAPE, pygame.K_q):
                    running = False
                elif event.key == pygame.K_r:
                    seed_val = random.randint(1, 999999)
                    grid, rooms = generate_map(seed_val)
                    px, py = (rooms[0][4], rooms[0][5]) if rooms else (2, 2)
                    sx, sy = (rooms[-1][4], rooms[-1][5]) if rooms else (COLS - 3, ROWS - 3)
                    coins = [(r[4], r[5]) for r in rooms[1:-1]]
            elif event.type == pygame.JOYBUTTONDOWN:
                # Select+Start or Menu button exit convention on RG35XXSP
                if event.button in (8, 10):
                    running = False

        dx = dy = 0
        keys = pygame.key.get_pressed()
        if keys[pygame.K_UP]: dy = -1
        elif keys[pygame.K_DOWN]: dy = 1
        elif keys[pygame.K_LEFT]: dx = -1
        elif keys[pygame.K_RIGHT]: dx = 1

        if dx == 0 and dy == 0 and joysticks:
            js = joysticks[0]
            if js.get_numhats() > 0:
                hx, hy = js.get_hat(0)
                dx, dy = hx, -hy
            elif js.get_numaxes() >= 2:
                ax, ay = js.get_axis(0), js.get_axis(1)
                if ax < -0.5: dx = -1
                elif ax > 0.5: dx = 1
                if ay < -0.5: dy = -1
                elif ay > 0.5: dy = 1

        if move_cd > 0:
            move_cd -= 1
        elif (dx or dy) and 0 <= px + dx < COLS and 0 <= py + dy < ROWS:
            if grid[py + dy][px + dx] == 0:
                px += dx
                py += dy
                move_cd = 6

        if (px, py) in coins:
            coins.remove((px, py))
            gold += 10

        if (px, py) == (sx, sy):
            level += 1
            seed_val += 1337
            grid, rooms = generate_map(seed_val)
            px, py = (rooms[0][4], rooms[0][5]) if rooms else (2, 2)
            sx, sy = (rooms[-1][4], rooms[-1][5]) if rooms else (COLS - 3, ROWS - 3)
            coins = [(r[4], r[5]) for r in rooms[1:-1]]

        screen.fill((16, 20, 30))
        for y in range(ROWS):
            for x in range(COLS):
                color = (42, 52, 72) if grid[y][x] == 1 else (20, 26, 38)
                pygame.draw.rect(screen, color, (x * TILE, y * TILE, TILE - 1, TILE - 1))

        pygame.draw.rect(screen, (45, 212, 191), (sx * TILE + 2, sy * TILE + 2, TILE - 4, TILE - 4))
        for cx, cy in coins:
            pygame.draw.circle(screen, (250, 204, 21), (cx * TILE + 8, cy * TILE + 8), 5)
        pygame.draw.rect(screen, (56, 189, 248), (px * TILE + 2, py * TILE + 2, TILE - 4, TILE - 4))

        hud = font.render(f"$title | LVL {level} | GOLD {gold} | SEED {seed_val}", True, (94, 234, 212))
        screen.blit(hud, (10, 6))
        pygame.display.flip()
        clock.tick(60)

    pygame.quit()
    sys.exit(0)

if __name__ == "__main__":
    main()
        """.trimIndent(),
        "README_RG35XXSP.txt" to """
$title — Anbernic RG35XXSP Standalone App Installation
=====================================================
Target Hardware: Anbernic RG35XXSP (Allwinner H700 ARM64, 1 GB RAM, 640x480 4:3)

1. Export this project as a .ZIP bundle from PocketPal Studio.
2. Unzip the folder into your SD card apps directory:
   - muOS: /mnt/mmc/MUOS/application/ (or Roms/APPS)
   - Knulli / Batocera: /userdata/roms/ports/ or APPS/
   - Stock Anbernic OS: /mnt/sdcard/Roms/APPS/
3. Ensure launch.sh has execute permission (`chmod +x launch.sh`) if copying from FAT32.
4. Launch directly from the Apps menu — D-Pad moves, Menu/Select quits cleanly.
        """.trimIndent()
    )
}
