# Vamus Desktop

A Windows / macOS / Linux build of Vamus, made from the same two pieces of code
as the Android app — no second frontend, no second backend.

| | Android | Desktop |
|---|---|---|
| UI | `app/src/main/assets/public` in a Capacitor WebView | the same files, in an Electron window |
| Backend | `app/src/main/py/app.py` via Chaquopy, in-process | the same file, as a child process |
| Playback | native ExoPlayer (`MediaPlaybackService.java`) | HTML5 `<audio>` |
| Library | `vamus_user_data.json` next to `app.py` | `vamus_user_data.json` in the OS app-data dir |

No porting was needed for the UI. `player.js` has always branched on
`window.AndroidMediaSession` and fallen back to the `<audio>` element when it is
absent — the path the app used when it ran in a browser — so the desktop build
takes that branch automatically.

## Running from source

```bash
cd desktop
npm install
npm start
```

Requires Python on `PATH` with the backend's dependencies:

```bash
pip install flask requests yt-dlp ytmusicapi
```

Point at a specific interpreter with `VAMUS_PYTHON=/path/to/python npm start`.
Packaged builds bundle their own, so end users never need this.

## Auto-updates

Packaged builds check GitHub Releases for a newer version 12 seconds after
launch and every six hours after that, and show the same update sheet the phone
shows — release notes, a progress bar, Later/Update now. `npm start` never
checks: an unpackaged run has no installer to replace.

The mechanism is `electron-updater` (`updater.js`) rather than a copy of
Android's `UpdateManager`, because the two pieces it needs already exist: the
`latest.yml` that `electron-builder` writes at build time, and the SHA-512 in
it, which every download is verified against before anything runs. On Android
the signature check is the security boundary; here it is that hash.

The UI is shared, not duplicated: `preload.js` exposes an `updates` bridge
shaped like the Android JS bridge, and the SPA's `Updates` module in
`app/src/main/assets/public/js/app.js` drives both. Adding the desktop path
meant teaching that module a second bridge, not writing a second sheet.

Declining is cheap — `autoInstallOnAppQuit` applies a downloaded update on the
next quit — so "Later" delays the restart rather than skipping the fix. That is
also why the download is never silent: a music app that restarted itself
mid-song would be worse than one that asks.

### Publishing a release

```bash
# desktop/package.json version must be higher than the installed one,
# or nothing will consider it an update
export GH_TOKEN=<a token with repo scope>
npm run release
```

That builds the backend, the installer and `latest.yml`, then uploads all three
to a GitHub release in `vasosofuji/vamus-apk`. It is created as a draft:
electron-updater ignores drafts, so nothing reaches users until the release is
published from the GitHub UI — which doubles as the last chance to check the
notes, since they become the text in the update sheet.

`npm run dist` is the same build without the upload, and still writes
`latest.yml` into `dist/` if you want to inspect it.

Android and desktop version independently. The APK is driven by `update.json`
plus `versionCode`; the desktop by `latest.yml` plus the `version` in
`desktop/package.json`. Neither reads the other's manifest.

### One rule, because both platforms share this repo's releases

**Every GitHub release must carry a `latest.yml`.** electron-updater looks only
at the *newest* release and fetches `latest.yml` from it; it does not search
backwards for one that has it. So publishing an APK-only release silently
breaks desktop update checks — every client then gets

```
Cannot find latest.yml in the latest release artifacts (…/releases/download/vX/latest.yml): HttpError: 404
```

which is handled (no crash, and a manual check reports it) but means no desktop
update is ever offered again until a release with `latest.yml` is on top.

In practice: bump `desktop/package.json`, run `npm run release`, and attach the
APK to that same release rather than making a separate one. Keeping both
artifacts in one release is also how a user ends up with matching versions on
their phone and PC.

## Building an installer

```bash
pip install pyinstaller
npm run dist
```

`npm run backend` freezes `app.py` and its dependencies into
`dist-backend/vamus-backend/` (PyInstaller, onedir — see the comments in
`backend.spec` for why not onefile), then `electron-builder` wraps that plus the
SPA into a native installer in `dist/`.

Cross-compiling is not supported by either tool: build each platform's installer
on that platform.

## How the shell works

`main.js` picks a free port, starts the backend on it, polls `/api/health`, and
then points the window at it. A splash (`loading.html`) is shown in the meantime
so the app appears instantly even though the backend needs a second to pre-warm
yt-dlp and ytmusicapi.

Three things exist only because the desktop has no Android to lean on:

- **`preload.js` rewrites `localStorage.apiServerUrl`.** `store.js:getApiUrl()`
  treats any page on `127.0.0.1` as the Android build and sends API calls to a
  hardcoded port 5000. The desktop backend uses a free port that differs every
  launch, so the value is refreshed before any page script runs. This
  intentionally overrides whatever is typed into Settings → server endpoint.
- **Media keys are bound in `main.js`.** `MediaPlayPause` / `MediaNextTrack` /
  `MediaPreviousTrack` call the same `Player` methods as the on-screen buttons.
  Registration silently fails if another player already owns those keys.
- **The backend watches its parent.** Force-quitting Electron never runs the
  clean-shutdown path, and Windows does not reap child processes, so `app.py`
  polls `VAMUS_PARENT_PID` and exits on its own when the shell disappears.
  Otherwise an orphan would keep the port and race the next launch over the
  library file.

## Environment variables

These are read by `app/src/main/py/app.py`. All are unset on Android, where they
resolve to the original paths, so the APK is unaffected.

| Variable | Purpose |
|---|---|
| `VAMUS_STATIC_DIR` | SPA to serve. Desktop points it at the canonical `assets/public`, not the older `py/static/` fork. |
| `VAMUS_DATA_DIR` | Library, downloads, caches. Desktop uses the OS app-data dir, because the install directory is read-only and a PyInstaller temp dir is deleted on exit. |
| `VAMUS_HOST` / `VAMUS_PORT` | Bind address. Desktop binds loopback only — this backend has no authentication, and a desktop is often on a shared network. |
| `VAMUS_PARENT_PID` | Process to watch; the backend exits when it is gone. |

`GH_TOKEN` is read by `npm run release` only, to upload the built installer.
It is never read by the app.

## Cloud sync

Settings → Cloud Sync keeps playlists, liked songs, theme, history and the
playhead the same on this machine and the phone. It is off until configured,
and the local library file remains the source of truth — sync reconciles, it
does not replace.

Setup is documented in `supabase/README.md`; the short version is that it talks
to a Supabase project you own, and pairing the second device is one paste of one
string. Everything in the sync layer lives in the shared frontend
(`app/src/main/assets/public/js/sync.js`), so the APK and this build got the
feature from the same code, exactly like the rest of the UI.

The merge is three-way (base/local/remote) rather than last-write-wins,
because two devices editing offline is the normal case here. Its cases are
pinned by `tests/test_sync_merge.js` — `node tests/test_sync_merge.js`.

Offline downloads deliberately do not sync: they are hundreds of megabytes of
audio, and they stay per-device.

## Where your library lives

- Windows — `%APPDATA%\Vamus\vamus_user_data.json`
- macOS — `~/Library/Application Support/Vamus/vamus_user_data.json`
- Linux — `~/.config/Vamus/vamus_user_data.json`

Offline downloads go to `downloads/` beside it. Settings → Export still produces
the same portable JSON as on Android, so a library moves between the two by hand
today.
