'use strict';

// Runs in the renderer before any page script, with access to the same DOM
// (and therefore the same localStorage) as the SPA.

const { contextBridge, ipcRenderer } = require('electron');

// Synchronous on purpose. The backend port is only known after the backend has
// started, which is after the window was created, so it cannot be baked in at
// construction time via additionalArguments. It has to be fetched here — and
// it has to be in hand before the first page script runs, which rules out the
// async variants.
let origin = '';
try {
  origin = ipcRenderer.sendSync('vamus:origin') || '';
} catch (_) { /* main process is shutting down */ }

// store.js:getApiUrl() treats a page served from 127.0.0.1 as the Android
// build, and routes every API call through localStorage.apiServerUrl —
// defaulting to port 5000. The desktop backend deliberately binds to a free
// port that changes between launches, so that key has to be rewritten on every
// start, before the SPA reads it. Preload is the only place early enough.
//
// This does overwrite a custom server URL typed into Settings. On desktop that
// is the correct outcome: the backend is a child of this process, and pointing
// the window at a different one would leave an orphaned server running with
// nothing talking to it.
if (origin) {
  try {
    window.localStorage.setItem('apiServerUrl', origin);
  } catch (_) {
    // loading.html is a file:// page where localStorage can be unavailable.
    // It makes no API calls, and preload runs again for the real origin.
  }
}

// A marker for the SPA to branch on if it ever needs to: Android is detected
// via window.AndroidMediaSession, the browser by the absence of both.
//
// `updates` intentionally mirrors the shape of the Android JS bridge
// (checkForUpdate / downloadAndInstallUpdate plus native callbacks into
// Updates._on*), so app.js can treat the two platforms as one code path
// instead of carrying a second update UI.
contextBridge.exposeInMainWorld('VamusDesktop', {
  origin: origin,
  platform: process.platform,

  updates: {
    checkForUpdate: function () { ipcRenderer.send('vamus:update-check'); },
    downloadUpdate: function () { ipcRenderer.send('vamus:update-download'); },
    // Quits and relaunches into the installer, so nothing after this runs.
    installUpdate: function () { ipcRenderer.send('vamus:update-install'); },

    /**
     * Hand the page a callback per event. Called once by app.js at startup.
     * Listeners are registered here rather than exposing ipcRenderer itself,
     * which would give page scripts a channel to the main process.
     */
    subscribe: function (handlers) {
      const wire = function (channel, fn) {
        if (typeof fn !== 'function') return;
        ipcRenderer.on(channel, function (_event, payload) {
          // Never let a renderer exception surface as an IPC error in main.
          try { fn(payload); } catch (_) {}
        });
      };
      wire('vamus:update-check', handlers.onCheckResult);
      wire('vamus:update-progress', handlers.onProgress);
      wire('vamus:update-downloaded', handlers.onDownloaded);
      wire('vamus:update-error', handlers.onError);
    },
  },
});
