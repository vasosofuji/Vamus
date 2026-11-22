'use strict';

// Vamus desktop shell.
//
// The Android build runs the Flask backend in-process through Chaquopy and
// shows the SPA in a Capacitor WebView. Desktop does the same two things with
// the same two pieces of code — there is no second frontend and no second
// backend — but it has to wire them up itself: spawn the backend as a child
// process, wait for it, and point a BrowserWindow at it.
//
// The SPA needs no desktop-specific build. window.AndroidMediaSession does not
// exist here, and player.js already falls back to the HTML5 <audio> element
// whenever it is missing, which is the path the app used back when it ran in
// a browser.

const { app, BrowserWindow, globalShortcut, shell, dialog, ipcMain } = require('electron');
const path = require('path');
const fs = require('fs');
const net = require('net');
const http = require('http');
const { spawn } = require('child_process');
const updater = require('./updater');

const REPO_ROOT = path.join(__dirname, '..');
const IS_PACKAGED = app.isPackaged;

// Pin the name before anything reads app.getPath('userData'). Electron derives
// that directory from the app name, which is the package.json `name`
// ("vamus-desktop") in development but the electron-builder productName
// ("Vamus") once packaged — so without this, a library built up while running
// from source would be invisible to the installed build.
app.setName('Vamus');

let backend = null;         // the Flask child process
let mainWindow = null;
let origin = null;          // http://127.0.0.1:<port>, once the backend is up
let quitting = false;

// Backend stdout/stderr, kept so a startup failure can show the user why
// instead of an empty window. Capped: yt-dlp is chatty over a long session.
const backendLog = [];

// Mirroring the backend's output to our own stdout must never be able to take
// the app down with it. When Vamus is started from a terminal whose reader has
// gone away -- `npm start | head`, a closed console, a detached debugger --
// the next write to that pipe raises EPIPE, and an unhandled one here reached
// the user as Electron's "A JavaScript error occurred in the main process"
// dialog while the app itself was working perfectly. The log mirror is a
// development convenience; losing it is not worth a crash.
process.stdout.on('error', function () { /* EPIPE: nobody is reading */ });

function logBackend(chunk) {
  const text = chunk.toString();
  try {
    process.stdout.write(text);
  } catch (_) { /* see above */ }
  backendLog.push(text);
  if (backendLog.length > 400) backendLog.splice(0, backendLog.length - 400);
}

// ---------------------------------------------------------------------------
// Locations
// ---------------------------------------------------------------------------

// Writable state — library JSON, offline downloads, caches — goes to the OS
// per-user app data directory (%APPDATA%\Vamus, ~/Library/Application Support,
// ~/.config). It must NOT go next to the code: the install directory is
// read-only for a normal user, and under PyInstaller the code lives in a temp
// directory that is deleted on exit, which would throw the library away on
// every quit.
function dataDir() {
  const dir = app.getPath('userData');
  fs.mkdirSync(dir, { recursive: true });
  return dir;
}

// The SPA to serve. In development this is the canonical copy that also ships
// in the APK, so running the desktop app exercises the exact frontend Android
// users get. app/src/main/py/static/ is an older fork of the same files and is
// deliberately not used.
function staticDir() {
  return IS_PACKAGED
    ? path.join(process.resourcesPath, 'public')
    : path.join(REPO_ROOT, 'app', 'src', 'main', 'assets', 'public');
}

// Packaged builds carry a self-contained backend built by PyInstaller, so the
// user never needs Python. In development we run the Chaquopy sources straight
// from the tree with whatever interpreter is on PATH (override with
// VAMUS_PYTHON) — that way a backend edit needs no rebuild step.
function backendCommand() {
  if (IS_PACKAGED) {
    const exe = process.platform === 'win32' ? 'vamus-backend.exe' : 'vamus-backend';
    return { command: path.join(process.resourcesPath, 'backend', exe), args: [] };
  }
  const python = process.env.VAMUS_PYTHON ||
    (process.platform === 'win32' ? 'python' : 'python3');
  return { command: python, args: [path.join(REPO_ROOT, 'app', 'src', 'main', 'py', 'app.py')] };
}

// ---------------------------------------------------------------------------
// Backend lifecycle
// ---------------------------------------------------------------------------

// Ask the OS for a free port rather than hardcoding 5000. A desktop machine is
// far more likely than a phone to already have something on a given port — not
// least a second copy of this backend left over from a development run.
function freePort() {
  return new Promise((resolve, reject) => {
    const probe = net.createServer();
    probe.unref();
    probe.on('error', reject);
    probe.listen(0, '127.0.0.1', () => {
      const { port } = probe.address();
      probe.close(() => resolve(port));
    });
  });
}

function healthy(port) {
  return new Promise((resolve) => {
    const req = http.get(
      { host: '127.0.0.1', port, path: '/api/health', timeout: 1500 },
      (res) => {
        res.resume();
        resolve(res.statusCode === 200);
      }
    );
    req.on('error', () => resolve(false));
    req.on('timeout', () => { req.destroy(); resolve(false); });
  });
}

// Poll /api/health rather than sleeping a fixed amount. start_server() kicks
// off yt-dlp and ytmusicapi pre-warm threads before it serves, and how long
// that takes varies with disk and network.
async function waitForBackend(port, timeoutMs = 60000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (backend && backend.exitCode !== null) {
      throw new Error('Backend exited with code ' + backend.exitCode + ' before it was ready.');
    }
    if (await healthy(port)) return;
    await new Promise((r) => setTimeout(r, 250));
  }
  throw new Error('Backend did not answer /api/health within ' + (timeoutMs / 1000) + 's.');
}

async function startBackend() {
  const port = await freePort();
  const { command, args } = backendCommand();

  backend = spawn(command, args, {
    windowsHide: true,
    stdio: ['ignore', 'pipe', 'pipe'],
    env: Object.assign({}, process.env, {
      // Bind to loopback only. The Android build listens on 0.0.0.0 because
      // it is sandboxed per-app; a desktop is often on a shared network, and
      // this backend has no authentication of any kind.
      VAMUS_HOST: '127.0.0.1',
      VAMUS_PORT: String(port),
      VAMUS_STATIC_DIR: staticDir(),
      VAMUS_DATA_DIR: dataDir(),
      // Belt and braces for stopBackend(). A clean quit kills the child from
      // here; a force-quit or a crash never runs that code, and Windows does
      // not reap children with their parent, so the backend also watches this
      // process and exits on its own when it disappears.
      VAMUS_PARENT_PID: String(process.pid),
      PYTHONUNBUFFERED: '1',
      PYTHONIOENCODING: 'utf-8',
    }),
  });

  backend.stdout.on('data', logBackend);
  backend.stderr.on('data', logBackend);
  backend.on('exit', (code, signal) => {
    backend = null;
    if (!quitting) {
      logBackend('\n[vamus] backend exited unexpectedly (code=' + code + ' signal=' + signal + ')\n');
    }
  });

  await waitForBackend(port);
  return 'http://127.0.0.1:' + port;
}

function stopBackend() {
  if (!backend) return;
  const child = backend;
  backend = null;
  // SIGTERM is not a real signal on Windows; Node maps kill() to
  // TerminateProcess there, which is what we want for a werkzeug server that
  // has no graceful-shutdown hook wired up anyway.
  try { child.kill(); } catch (_) { /* already gone */ }
}

// The preload script asks for this synchronously on every navigation, so that
// it can rewrite localStorage.apiServerUrl before the SPA reads it. Answering
// with '' is fine: the only page that loads before the backend is up is the
// splash, which makes no API calls.
ipcMain.on('vamus:origin', (event) => {
  event.returnValue = origin || '';
});

// ---------------------------------------------------------------------------
// Update bridge
// ---------------------------------------------------------------------------

// The update UI is the SPA's `Updates` module -- the same sheet, release
// notes and progress bar the phone shows -- so these three channels mirror the
// Android JS bridge methods (checkForUpdate / downloadAndInstallUpdate) rather
// than inventing a desktop-shaped API.
ipcMain.on('vamus:update-check', () => { updater.check(true); });
ipcMain.on('vamus:update-download', () => { updater.download(); });
ipcMain.on('vamus:update-install', () => { updater.quitAndInstall(); });

// ---------------------------------------------------------------------------
// Window
// ---------------------------------------------------------------------------

// Remember size and position. A music app gets opened and closed constantly,
// and reverting to a default rectangle every launch is a small, daily
// annoyance that costs almost nothing to remove.
function boundsFile() {
  return path.join(dataDir(), 'window-state.json');
}

function readBounds() {
  try {
    const saved = JSON.parse(fs.readFileSync(boundsFile(), 'utf-8'));
    if (typeof saved.width === 'number' && typeof saved.height === 'number') return saved;
  } catch (_) { /* first run, or the file was corrupted — fall through */ }
  return { width: 1280, height: 840 };
}

function saveBounds() {
  if (!mainWindow || mainWindow.isDestroyed() || mainWindow.isMinimized()) return;
  try {
    const { x, y, width, height } = mainWindow.getNormalBounds();
    fs.writeFileSync(
      boundsFile(),
      JSON.stringify({ x: x, y: y, width: width, height: height, maximized: mainWindow.isMaximized() })
    );
  } catch (_) { /* losing window position is not worth surfacing */ }
}

function createWindow() {
  const saved = readBounds();

  mainWindow = new BrowserWindow({
    x: saved.x,
    y: saved.y,
    width: saved.width,
    height: saved.height,
    minWidth: 480,
    minHeight: 560,
    title: 'Vamus',
    backgroundColor: '#121212', // --spotify-bg-main, so there is no white flash
    autoHideMenuBar: true,
    show: true,
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      // The renderer only ever loads our own loopback origin, but the SPA
      // pulls album art and the Inter webfont from the public internet, so
      // this stays on.
      webSecurity: true,
    },
  });

  if (saved.maximized) mainWindow.maximize();

  // The backend takes a moment to pre-warm. Show a splash immediately rather
  // than leaving the user with no window at all and wondering whether the
  // click registered.
  mainWindow.loadFile(path.join(__dirname, 'loading.html'));

  mainWindow.on('resize', saveBounds);
  mainWindow.on('move', saveBounds);
  mainWindow.on('close', saveBounds);
  mainWindow.on('closed', () => { mainWindow = null; });

  // Anything that is not our own origin — a shared YouTube Music link, an
  // artist page — belongs in the user's real browser, not in a chromeless
  // Electron window with no address bar or back button.
  mainWindow.webContents.setWindowOpenHandler((details) => {
    if (!origin || !details.url.startsWith(origin)) {
      shell.openExternal(details.url);
      return { action: 'deny' };
    }
    return { action: 'allow' };
  });

  mainWindow.webContents.on('will-navigate', (event, url) => {
    if (origin && !url.startsWith(origin)) {
      event.preventDefault();
      shell.openExternal(url);
    }
  });
}

function escapeHtml(s) {
  return s.replace(/[&<>]/g, function (c) {
    return { '&': '&amp;', '<': '&lt;', '>': '&gt;' }[c];
  });
}

function showBackendError(err) {
  const detail = backendLog.join('').slice(-4000) || '(no backend output)';
  const message = String(err && err.message ? err.message : err);

  if (mainWindow && !mainWindow.isDestroyed()) {
    const html =
      '<html><body style="margin:0;background:#121212;color:#fff;' +
      'font:14px/1.6 Inter,system-ui,sans-serif;padding:40px">' +
      '<h1 style="color:#ef4444;font-size:20px;margin:0 0 12px">' +
      'Vamus could not start its backend</h1>' +
      '<p style="color:#B3B3B3;margin:0 0 20px">' + escapeHtml(message) + '</p>' +
      '<pre style="background:#181818;padding:16px;border-radius:8px;overflow:auto;' +
      'max-height:50vh;color:#B3B3B3;font-size:12px;white-space:pre-wrap">' +
      escapeHtml(detail) + '</pre></body></html>';
    mainWindow.loadURL('data:text/html;charset=utf-8,' + encodeURIComponent(html));
  } else {
    dialog.showErrorBox('Vamus could not start its backend', message);
  }
}

// ---------------------------------------------------------------------------
// Media keys
// ---------------------------------------------------------------------------

// On Android the lock-screen controls are handled natively by
// MediaPlaybackService. Desktop has no equivalent, so the keyboard's transport
// keys are bound here and forwarded to the same Player methods the on-screen
// buttons call. Player is a top-level `const` in a classic script, so it
// resolves in the main world that executeJavaScript runs in.
function registerMediaKeys() {
  const bindings = {
    MediaPlayPause: 'Player.togglePlay()',
    MediaNextTrack: 'Player.playNext()',
    MediaPreviousTrack: 'Player.playPrev(true)',
    MediaStop: 'Player.togglePlay()',
  };

  Object.keys(bindings).forEach(function (accelerator) {
    const js = bindings[accelerator];
    // Registration fails when another media player already owns the key.
    // That is the OS working as intended, not an error worth surfacing.
    globalShortcut.register(accelerator, function () {
      if (!mainWindow || mainWindow.isDestroyed()) return;
      mainWindow.webContents
        .executeJavaScript('try { ' + js + ' } catch (e) {}', true)
        .catch(function () { /* page not loaded yet */ });
    });
  });
}

// ---------------------------------------------------------------------------
// App lifecycle
// ---------------------------------------------------------------------------

// A second launch must not start a second backend against the same data
// directory — two processes writing vamus_user_data.json would lose playlists.
if (!app.requestSingleInstanceLock()) {
  app.quit();
} else {
  app.on('second-instance', function () {
    if (mainWindow) {
      if (mainWindow.isMinimized()) mainWindow.restore();
      mainWindow.focus();
    }
  });

  app.whenReady().then(async function () {
    createWindow();
    registerMediaKeys();
    updater.init(() => mainWindow);

    try {
      origin = await startBackend();
      if (mainWindow && !mainWindow.isDestroyed()) mainWindow.loadURL(origin);
    } catch (err) {
      showBackendError(err);
    }

    app.on('activate', function () {
      if (BrowserWindow.getAllWindows().length === 0) {
        createWindow();
        if (origin) mainWindow.loadURL(origin);
      }
    });
  });

  app.on('window-all-closed', function () {
    if (process.platform !== 'darwin') app.quit();
  });

  app.on('before-quit', function () { quitting = true; });

  app.on('will-quit', function () {
    quitting = true;
    globalShortcut.unregisterAll();
    updater.dispose();
    stopBackend();
  });

  // A crash or a SIGINT from the terminal during development must not leave an
  // orphaned Python process holding the port.
  process.on('exit', stopBackend);
  process.on('SIGINT', function () { stopBackend(); process.exit(0); });
  process.on('SIGTERM', function () { stopBackend(); process.exit(0); });
}
