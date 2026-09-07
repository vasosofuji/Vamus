# 🎵 Vamus — Modern Mobile Music Experience

<p align="center">
  <img src="app/src/main/res/mipmap-xxhdpi/ic_launcher.png" width="96" alt="Vamus Logo" /><br><br>
  <a href="https://github.com/vasosofuji/vamus-apk/releases/latest">
    <img src="https://img.shields.io/badge/📥_Download_Latest_APK-v1.0.0-1DB954?style=for-the-badge&logo=android&logoColor=white" alt="Download Latest APK" />
  </a>
</p>

**Vamus** is a high-performance, feature-rich Android music application designed for seamless playback, rich customization, and instant streaming. Built with a modern web interface, a local Python Flask backend, and native Android Media3 ExoPlayer integration, Vamus provides a fluid, ad-free listening experience.

---

## ✨ Features

- ⚡ **Instant Playback & Zero-Delay Scrubbing**: A 250 MB LRU ExoPlayer disk cache plus backend stream-URL pre-fetching means a song you have already heard replays and scrubs with no network round trip at all.
- 🔎 **Search That Keeps Up With You**: Typing is debounced and de-duplicated, results are cached client- and server-side, and a slow response can never overwrite a newer one — so the list never flickers or settles on a half-typed query.
- ⤴️ **Share as a YouTube Music Link**: Share any song straight from the long-press menu or the full player.
- ⬆️ **In-App Updates**: Vamus checks for new releases and installs them with one tap — no hunting down APK files.
- 🗄️ **Automatic Cache Management**: Every cache is size-capped and time-limited, and a background janitor sweeps them every 15 minutes. Settings → Storage & Cache shows what is held and frees it on demand.
- 🔁 **Full Queue & Repeat Control**: Interactive play queue with drag-to-reorder, shuffle that never repeats a track within a pass, Repeat One (`'one'`), and Repeat All (`'all'`).
- 👆 **Long-Press Track Menu**: Hold any track for Play, Add to Queue, Like, Add to Playlist, Download for Offline, and Go to Artist.
- 🎨 **Carousel Media Player**: Fullscreen player with swipe carousel gesture controls and pre-loaded album cover artwork previews.
- 🎤 **Synchronized Lyrics**: Real-time lyrics overlay for supported tracks, with a plain-lyrics fallback when no synced version exists.
- ✈️ **Offline Downloads**: Save tracks to device storage for travel and play them with no connection, managed from a dedicated Offline Downloads screen.
- 👉 **Swipe to Queue**: Swipe a track row to the right to drop it straight into the play queue.
- 🖌️ **Custom Themes & Wallpapers**: Six built-in themes (Vamus Dark, OLED Black, Sunset Crimson, Lavender Dream, Emerald Forest, Electric Amber), a full custom color palette with a color wheel, adjustable glassmorphism blur, and custom background wallpapers.
- 📦 **Data Backup & Restore**: One-click JSON Export & Import inside Settings to safeguard your playlists, liked songs, and settings.
- 🤖 **Optional AI Recommendations**: Opt-in Google Gemini API key integration for AI-curated music recommendations based on your listening history.
- 🛠️ **Developer Options**: Opt-in floating diagnostic button (`🐞`) and real-time logging panel for debugging.

---

## 📱 User Guide: How to Use Vamus

### 1. Navigating the App
Use the bottom navigation bar to switch between main views:
- **Home (`/`)**: Browse "Recommended For You", popular playlists, top artists, and recent tracks.
- **Search (`/search`)**: Search for songs, artists, or playlists with instant suggestions and search filters.
- **Library (`/library`)**: Access your Liked Songs, custom Playlists, and Recently Played history.
- **Settings (`/settings`)**: Customize app appearance, playback settings, AI options, server endpoints, and data backups.

### 2. Playback & Media Controls
- **Play / Pause**: Tap the central Play button on the bottom mini-player bar or the full player screen.
- **Next / Previous**: Skip tracks using the control buttons or swipe left/right on the album cover carousel in the full player overlay.
- **Shuffle**: Tap the Shuffle button (`🔀`) to randomly order queue tracks.
- **Repeat Modes**: Tap the Repeat button (`🔁`) to cycle between:
  - **Repeat Off (`none`)**: Plays through the queue once, then triggers auto-radio.
  - **Repeat All (`all`)**: Loops the queue or playlist infinitely.
  - **Repeat One (`one`)**: Replays the current track when it ends. The Next
    button still moves on to the following track.

> [!TIP]
> Starting a song from the middle of a playlist continues with the tracks that
> follow it. Tapping a one-off song (a search result, a recommendation) plays
> just that song without pulling the surrounding list into your queue.

### 3. Creating & Managing Playlists
1. Go to **Library** → **Playlists** → **Create New Playlist**.
2. To add songs: press and hold any track row and choose **Add to Playlist**.
3. Customize playlist cover images, colors, and descriptions anytime.

### 4. Track Actions (Long Press)
Press and hold any track row or Recently Played card to open its context menu:
**Play Song**, **Add to Queue**, **Like Song**, **Add to Playlist**,
**Download for Offline**, **Share**, and **Go to Artist** where available.
The same menu opens from the **⋯** button in the full player.

### 4a. Sharing a Song
**Share** hands the song to the Android share sheet as its YouTube Music link
(`https://music.youtube.com/watch?v=…`), so it opens in YouTube Music, a
browser, or anywhere else the recipient prefers. If no share target is
available the link is copied to the clipboard instead.

### 4b. Storage & Cache
**Settings → Storage & Cache** shows what Vamus is holding: cached audio,
search and metadata results, resolved stream links, and offline downloads.

You should never need to touch it — every cache is size-capped, entries expire
on their own, and a background sweep runs every 15 minutes. The buttons are
there for when you want the space back immediately. Neither of them deletes
playlists, liked songs, or offline downloads.

### 5. Backing Up & Restoring Your Data
To ensure you never lose your playlists or liked songs:
1. Go to **Settings** → **Data Management & Danger Zone**.
2. Tap **📥 Export Backup** to download a `vamus_backup_YYYY-MM-DD.json` file.
3. Tap **📤 Import Backup** anytime to restore your data on any device or clean installation.

---

## 🛠️ Building & Installation

### Prerequisites
- **Android SDK**: API Level 24+ (Android 7.0+)
- **JDK**: Java Development Kit 17+
- **Gradle**: Managed automatically via `./gradlew`

### Building

```bash
./gradlew :app:assembleRelease
```

For a quick development build, use `./gradlew :app:assembleDebug` instead.

> [!NOTE]
> The root `build.gradle` relocates Gradle's build directory off the project tree
> (`layout.buildDirectory`), so the APK does **not** land in `app/build/`. It is
> written to `<buildDirectory>/app/outputs/apk/release/app-release.apk` — by default
> `C:/Users/matej/.vamus_build/app/outputs/apk/release/app-release.apk`. Change that
> line if you build on a different machine.

Built APKs are **not** committed to this repository — they are published as
[GitHub Release](https://github.com/vasosofuji/vamus-apk/releases) assets, which
is what the download badge above points at. `*.apk` is gitignored so a build
output cannot be committed by accident.

> [!NOTE]
> Releases up to 1.0.29 shipped the APK inside the repo, which grew it to 300 MB
> and made every clone slow. Those binaries have been purged from history; the
> source history itself is intact.

### 🔑 Release Signing — read this before your next release

Release builds are signed with a persistent key described by `keystore.properties`
(both that file and `keystore/` are gitignored).

> [!CAUTION]
> **Back up `keystore/vamus-release.keystore` and `keystore.properties` somewhere
> offline, right now.** Android refuses to install an update signed with a
> different key than the installed app. If you lose these files, no future build
> can ever update an existing Vamus installation — every user would have to
> uninstall first, losing their playlists, liked songs and settings. There is no
> recovery path.

If `keystore.properties` is missing, the release build still succeeds but is
**not** signed with the release key, and Gradle prints a warning. Such an APK
cannot update a real installation.

### Shipping an Update

1. Make your changes.
2. Bump **both** `versionCode` and `versionName` in `app/build.gradle`.
   `versionCode` is what the in-app updater compares, so it must always increase.
3. Build and check the signature:
   ```bash
   ./gradlew :app:assembleRelease
   apksigner verify --print-certs <output>/app-release.apk
   ```
   The certificate DN must read `CN=Vamus, OU=Vamus, O=Vamus, …`.
4. Create the GitHub Release and attach the APK, named `vamus-<version>.apk`:
   ```bash
   gh release create v1.0.1 <output>/app-release.apk#vamus-1.0.1.apk \
     --title "Vamus 1.0.1" --notes "…"
   ```
   (Or use the web UI: **Releases → Draft a new release**.)
5. Update `update.json` at the repo root:
   - `versionCode` / `versionName` — match `app/build.gradle`
   - `apkUrl` — the asset URL from step 4
   - `sizeBytes` — the APK's real byte size, shown in the update sheet
   - `releaseNotes` — displayed verbatim; use `\n` for line breaks
6. Commit and push `update.json`. Installed apps pick the update up within a
   day, or immediately via **Settings → About Vamus → Check for updates**.

> [!IMPORTANT]
> `update.json` is the switch that turns an update on. Publish the Release
> **before** you push it — otherwise the app offers an update whose download
> URL 404s.

Set `"mandatory": true` in `update.json` to remove the "Later" button for a
release users must not skip.

### 📲 How Users Get Updates

Vamus checks `update.json` in this repo at most once a day and, when a newer
`versionCode` is published, offers a sheet that downloads the APK and hands it
to Android's package installer. Users tap once; nothing is installed silently.

Android verifies that the downloaded APK is signed with the same key as the
installed app and shows its own confirmation screen — an APK signed with any
other key is rejected rather than installed. That check, not the manifest URL,
is the security boundary, which is why `update.json` is fetched over HTTPS and
non-HTTPS `apkUrl` values are refused.

On Android 8+ the user must allow Vamus to install apps once; the app detects
this and sends them to the right settings screen instead of failing after a
full download.

In-place updates preserve all user data as long as three things hold:

1. `applicationId` stays `com.matej.vamus`.
2. Every release is signed with the **same** key.
3. `versionCode` increases.

---

## 🏗️ Project Architecture

```
android/
├── app/
│   └── src/
│       └── main/
│           ├── assets/public/           # Web frontend the WebView actually loads (build copy, gitignored)
│           ├── java/com/matej/vamus/    # Native Android layer
│           │   ├── MainActivity.java        # WebView host + the JS<->native bridge
│           │   ├── MediaPlaybackService.java# ExoPlayer, the 250 MB audio disk cache, transport controls
│           │   ├── PlaybackQueue.java       # Native mirror of the JS queue (works while the WebView is throttled)
│           │   └── UpdateManager.java       # Update check, APK download, installer handoff
│           ├── py/                      # Backend Python application logic & Flask APIs
│           │   ├── static/              # Tracked copy of the web frontend (HTML, CSS, JS, Store, Player)
│           │   └── app.py               # Flask app: search, streams, caching, rate limiting, downloads
│           └── res/                     # Scaled Android drawable & launcher assets
├── tests/                               # Backend (Python) and frontend (jsdom) tests
├── update.json                          # Update feed the in-app updater polls
├── keystore.properties                  # Release signing credentials (gitignored — back this up!)
└── build.gradle                         # Gradle app dependencies & Python configuration
```

## 🧪 Tests

```bash
python -m unittest discover -s tests -p "test_*.py"
```

Backend tests. `test_app_e2e.py` exercises the live upstream paths (real
network); `test_cache_ratelimit.py` covers the cache, single-flight and
rate-limiting layer with no network.

```bash
npm install --no-save jsdom
node tests/js/search.test.js
node tests/js/app.integration.test.js
```

Frontend tests. The integration suite loads the real `index.html` and every
shipped script into jsdom and drives the UI by typing into it, which is what
catches the class of bug where a function is correct but re-rendering the page
destroys the input underneath the user.

---

> [!NOTE]
> **The frontend lives in two places.** Capacitor serves the UI from `assets/public/`
> (gitignored build copy), while `py/static/` is the version tracked in git and
> bundled with the Flask backend. Editing only one of them is the most common way to
> make a change that appears to do nothing — keep both in sync.

At runtime `MainActivity` starts the Flask app via Chaquopy on `127.0.0.1:5000`, which
serves the API; audio playback is handled natively by Media3 ExoPlayer.

---

## ⚖️ Legal Disclaimer & Copyright Notice

> [!IMPORTANT]
> **Please read the following legal terms carefully before using or distributing Vamus.**

### 1. Non-Commercial & Educational Purpose Only
Vamus is an open-source software project created strictly for **personal, non-commercial, and educational purposes**. It is not designed, intended, or licensed to generate revenue, display commercial advertising, or engage in commercial distribution of media.

### 2. No Content Hosting or Media Storage
Vamus does **not** host, store, archive, transmit, upload, or re-broadcast any copyrighted music, audio files, or video streams on its servers or within the repository. All search results, stream links, and metadata are indexed dynamically from publicly accessible third-party APIs and public web platforms.

### 3. Fair Use & Third-Party Indexing
All media indexing, stream playback, and metadata retrieval functions within Vamus operate as a client-side interface tool for user convenience. Users are solely responsible for compliance with local copyright laws and third-party terms of service applicable in their jurisdiction.

### 4. Trademark Attributions
- **YouTube** and **YouTube Music** are registered trademarks of **Google LLC** (a subsidiary of **Alphabet Inc.**).
- **Google Gemini** is a trademark of **Google LLC**.
- Vamus is an independent open-source project and is **not** affiliated with, sponsored by, endorsed by, or associated with Google LLC, Alphabet Inc., or any of their subsidiaries or partners.

### 5. Notice & Takedown Policy (DMCA)
If you are a copyright owner or an agent thereof and believe that any metadata indexing or link within this project infringes upon your copyright rights, please submit a formal notification to the repository maintainer. Upon receipt of valid notice, appropriate action will be taken promptly.
