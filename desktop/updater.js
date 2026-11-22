'use strict';

// Desktop auto-updates.
//
// The Android build ships as a sideloaded APK and rolls its own updater
// (UpdateManager.java): fetch a JSON manifest, compare versionCode, download,
// hand the APK to the system installer. The desktop has the same problem — no
// store, no platform update channel — but it does not need a hand-rolled
// solution, because electron-updater already does exactly this against the
// GitHub Releases that already carry the APK.
//
// What it adds over the Android path, for free:
//   * latest.yml is generated at build time, so the version and the file hash
//     can never drift apart the way a hand-edited update.json can.
//   * The download is verified against the SHA-512 in that manifest before
//     anything is executed. On Android the signature check is the security
//     boundary; here it is the hash.
//   * Differential downloads: only the changed blocks of the 126MB installer
//     are fetched, using the .blockmap beside it.
//
// Deliberately NOT silent-and-automatic. The user is shown the same update
// sheet the phone shows, with the release notes, and chooses. A music app that
// restarts itself mid-song to apply an update would be worse than one that
// asks. `autoInstallOnAppQuit` means a declined update still lands on the next
// natural quit, so declining delays the restart rather than skipping the fix.

const { autoUpdater } = require('electron-updater');
const { app } = require('electron');

// Check once the app has settled rather than during startup: the first seconds
// are already contending for bandwidth with the backend's yt-dlp/ytmusicapi
// pre-warm and the home page's stream prefetch.
const FIRST_CHECK_DELAY_MS = 12000;

// Re-check on a long timer so a session left open for days still notices a
// release. The phone checks at most once a day on launch; a desktop app is
// launched far less often, so it also checks while running.
const RECHECK_INTERVAL_MS = 6 * 60 * 60 * 1000;

let getWindow = null;
let checking = false;
let downloading = false;
let pending = null;     // UpdateInfo for a version that has been downloaded
let timer = null;

function send(channel, payload) {
  const win = getWindow && getWindow();
  if (!win || win.isDestroyed()) return;
  // The SPA may not have loaded yet (splash screen, or a backend failure page).
  // Dropping the event is correct: a check that nobody sees is just a no-op,
  // and the next one is minutes away.
  try {
    win.webContents.send(channel, payload);
  } catch (_) { /* renderer went away mid-send */ }
}

function log(message) {
  process.stdout.write('[vamus-update] ' + message + '\n');
}

/**
 * Wire up the updater. `windowGetter` is a function rather than a window
 * because the window is recreated on macOS activate, and a captured reference
 * would go stale.
 */
function init(windowGetter) {
  getWindow = windowGetter;

  // An unpackaged run has no app-update.yml and no installer to replace, so
  // electron-updater throws rather than no-ops. `npm start` is the common case
  // during development, and it must not produce an error dialog.
  if (!app.isPackaged) {
    log('development run — updates disabled');
    return;
  }

  // The renderer drives the UI, so the automatic flow must not also download.
  // Without this, a background download would start before the user had been
  // shown the sheet, and "Later" would have to throw away a finished file.
  autoUpdater.autoDownload = false;

  // A downloaded-but-declined update is applied on the next quit. This is the
  // whole reason declining is cheap.
  autoUpdater.autoInstallOnAppQuit = true;

  autoUpdater.logger = { info: log, warn: log, error: log, debug: function () {} };

  autoUpdater.on('checking-for-update', function () {
    checking = true;
  });

  autoUpdater.on('update-available', function (info) {
    checking = false;
    send('vamus:update-check', {
      ok: true,
      updateAvailable: true,
      versionName: info.version,
      // The shared UI keys "already dismissed this one" off versionCode. On
      // desktop the semver string is the stable identity of a release, and it
      // compares just as well for equality.
      versionCode: info.version,
      installedVersionCode: app.getVersion(),
      releaseNotes: notesOf(info),
      sizeBytes: sizeOf(info),
      mandatory: false,
    });
  });

  autoUpdater.on('update-not-available', function () {
    checking = false;
    send('vamus:update-check', {
      ok: true,
      updateAvailable: false,
      installedVersionCode: app.getVersion(),
    });
  });

  autoUpdater.on('error', function (err) {
    const message = String((err && err.message) || err);
    log('error: ' + message);
    // One handler for both phases: a failure while downloading has to clear
    // the progress bar, a failure while checking only matters if the check was
    // manual. The renderer distinguishes them.
    if (downloading) {
      downloading = false;
      send('vamus:update-error', message);
    } else {
      checking = false;
      send('vamus:update-check', { ok: false, error: message });
    }
  });

  autoUpdater.on('download-progress', function (p) {
    send('vamus:update-progress', {
      percent: Math.round(p.percent || 0),
      transferred: p.transferred || 0,
      total: p.total || 0,
    });
  });

  autoUpdater.on('update-downloaded', function (info) {
    downloading = false;
    pending = info;
    send('vamus:update-downloaded', { versionName: info.version });
  });

  timer = setInterval(function () { check(false); }, RECHECK_INTERVAL_MS);
  setTimeout(function () { check(false); }, FIRST_CHECK_DELAY_MS);
}

// GitHub release bodies come through as either a string or a list of
// {version, note} objects depending on the provider path taken.
function notesOf(info) {
  const notes = info && info.releaseNotes;
  if (!notes) return '';
  if (typeof notes === 'string') {
    // Release bodies are Markdown; the sheet renders plain text in a <pre>.
    // Stripping the handful of markers that actually appear reads better than
    // pulling in a Markdown parser for a paragraph of text.
    return notes
      .replace(/<[^>]+>/g, '')
      .replace(/^#{1,6}\s*/gm, '')
      .replace(/\*\*/g, '')
      .trim();
  }
  if (Array.isArray(notes)) {
    return notes.map(function (n) { return String(n.note || ''); }).join('\n\n').trim();
  }
  return '';
}

function sizeOf(info) {
  if (!info || !Array.isArray(info.files) || !info.files.length) return 0;
  // files[0] is the full installer; a differential download will transfer less
  // than this, so it is an upper bound on what the sheet promises.
  return info.files[0].size || 0;
}

function check(manual) {
  if (!app.isPackaged) {
    if (manual) {
      send('vamus:update-check', {
        ok: false,
        error: 'Updates are only available in the installed app',
      });
    }
    return;
  }
  // A finished download must not be re-checked out from under the user: the
  // renderer is showing "restart to install" and the file is already on disk.
  if (pending) {
    send('vamus:update-downloaded', { versionName: pending.version });
    return;
  }
  if (checking || downloading) return;
  autoUpdater.checkForUpdates().catch(function (err) {
    // The 'error' event above already reports this; catching only stops an
    // unhandled rejection from reaching the main process.
    log('check rejected: ' + String((err && err.message) || err));
  });
}

function download() {
  if (!app.isPackaged || downloading) return;
  if (pending) {
    send('vamus:update-downloaded', { versionName: pending.version });
    return;
  }
  downloading = true;
  autoUpdater.downloadUpdate().catch(function () { /* reported via 'error' */ });
}

function quitAndInstall() {
  if (!pending) return;
  // isSilent=false so the NSIS progress window is visible, isForceRunAfter=true
  // so the app comes back up — otherwise choosing "Restart now" would quit and
  // leave the user staring at the desktop.
  autoUpdater.quitAndInstall(false, true);
}

function dispose() {
  if (timer) clearInterval(timer);
  timer = null;
}

module.exports = { init: init, check: check, download: download,
                   quitAndInstall: quitAndInstall, dispose: dispose };
