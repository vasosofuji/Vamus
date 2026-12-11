package com.matej.vamus.data

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.util.Base64
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

@Immutable
data class UserDataState(
    val likedSongs: List<Track> = emptyList(),
    val likedIds: Set<String> = emptySet(),
    val playlists: List<Playlist> = emptyList(),
    val recentlyPlayed: List<Track> = emptyList(),
    val downloadedTracks: List<Track> = emptyList(),
    val downloadedIds: Set<String> = emptySet(),
    val recentSearches: List<String> = emptyList(),
    val theme: ThemeConfig = ThemeConfig(),
    val settings: AppSettings = AppSettings(),
    val loadedFromDisk: Boolean = false
)

@OptIn(ExperimentalCoroutinesApi::class)
class UserStore(
    context: Context,
    private val scope: CoroutineScope,
    private val api: VamusApiClient
) {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val persistDispatcher = Dispatchers.IO.limitedParallelism(1)

    private val _state = MutableStateFlow(loadFromPrefs())
    val state: StateFlow<UserDataState> = _state.asStateFlow()

    private var backendSyncJob: Job? = null
    @Volatile private var backendRestoreComplete = false
    @Volatile private var pendingSyncAfterRestore = false
    var onStateMutatedForCloudSync: (() -> Unit)? = null

    private fun loadFromPrefs(): UserDataState {
        val liked = runCatching {
            Track.listFromJson(JSONArray(prefs.getString(KEY_LIKED, "[]") ?: "[]"))
        }.getOrDefault(emptyList())

        val playlists = runCatching {
            Playlist.listFromJson(JSONArray(prefs.getString(KEY_PLAYLISTS, "[]") ?: "[]"))
        }.getOrDefault(emptyList())

        val recent = runCatching {
            Track.listFromJson(JSONArray(prefs.getString(KEY_RECENT, "[]") ?: "[]"))
        }.getOrDefault(emptyList())

        val downloads = runCatching {
            Track.listFromJson(JSONArray(prefs.getString(KEY_DOWNLOADS, "[]") ?: "[]"))
        }.getOrDefault(emptyList())

        val recentSearches = runCatching {
            val arr = JSONArray(prefs.getString(KEY_RECENT_SEARCHES, "[]") ?: "[]")
            (0 until arr.length()).mapNotNull { arr.optString(it).trim().takeIf { s -> s.isNotEmpty() } }
        }.getOrDefault(emptyList())

        val theme = runCatching {
            ThemeConfig.fromJson(JSONObject(prefs.getString(KEY_THEME, "{}") ?: "{}"))
        }.getOrDefault(ThemeConfig())

        val settings = AppSettings(
            serverUrl = prefs.getString(KEY_SERVER_URL, "http://127.0.0.1:5000")
                ?.ifBlank { "http://127.0.0.1:5000" } ?: "http://127.0.0.1:5000",
            autoplayEnabled = prefs.getBoolean(KEY_AUTOPLAY, true),
            crossfadeEnabled = prefs.getBoolean(KEY_CROSSFADE_ENABLED, false),
            crossfadeDurationSec = prefs.getInt(KEY_CROSSFADE_DURATION, 5).coerceIn(1, 12),
            crossfadeCurve = CrossfadeCurve.fromWire(prefs.getInt(KEY_CROSSFADE_CURVE, 0)),
            crossfadeOnSkip = prefs.getBoolean(KEY_CROSSFADE_ON_SKIP, false),
            devModeEnabled = prefs.getBoolean(KEY_DEV_MODE, false)
        )

        return UserDataState(
            likedSongs = liked,
            likedIds = liked.mapTo(HashSet()) { it.id },
            playlists = playlists,
            recentlyPlayed = recent,
            downloadedTracks = downloads,
            downloadedIds = downloads.mapTo(HashSet()) { it.id },
            recentSearches = recentSearches,
            theme = theme,
            settings = settings,
            loadedFromDisk = true
        )
    }

    private fun persistToPrefs(s: UserDataState) {
        val likedArr = JSONArray().apply { s.likedSongs.forEach { put(it.toJson()) } }
        val plArr = JSONArray().apply { s.playlists.forEach { put(it.toJson()) } }
        val recArr = JSONArray().apply { s.recentlyPlayed.forEach { put(it.toJson()) } }
        val dlArr = JSONArray().apply { s.downloadedTracks.forEach { put(it.toJson()) } }
        val searchArr = JSONArray().apply { s.recentSearches.forEach { put(it) } }

        prefs.edit()
            .putString(KEY_LIKED, likedArr.toString())
            .putString(KEY_PLAYLISTS, plArr.toString())
            .putString(KEY_RECENT, recArr.toString())
            .putString(KEY_DOWNLOADS, dlArr.toString())
            .putString(KEY_RECENT_SEARCHES, searchArr.toString())
            .putString(KEY_THEME, s.theme.toJson().toString())
            .putString(KEY_SERVER_URL, s.settings.serverUrl)
            .putBoolean(KEY_AUTOPLAY, s.settings.autoplayEnabled)
            .putBoolean(KEY_CROSSFADE_ENABLED, s.settings.crossfadeEnabled)
            .putInt(KEY_CROSSFADE_DURATION, s.settings.crossfadeDurationSec)
            .putInt(KEY_CROSSFADE_CURVE, s.settings.crossfadeCurve.wire)
            .putBoolean(KEY_CROSSFADE_ON_SKIP, s.settings.crossfadeOnSkip)
            .putBoolean(KEY_DEV_MODE, s.settings.devModeEnabled)
            .apply()
    }

    // Conflated: a slider drag fires dozens of mutations a second, and each one
    // used to queue a full JSON re-serialisation of the library. Now only the
    // latest state is written, and always the latest state.
    private val persistRequests = Channel<Unit>(Channel.CONFLATED).also { ch ->
        scope.launch(persistDispatcher) {
            for (ignored in ch) persistToPrefs(_state.value)
        }
    }

    private fun mutate(notifyCloud: Boolean = true, transform: (UserDataState) -> UserDataState) {
        val next = transform(_state.value)
        _state.value = next
        persistRequests.trySend(Unit)
        scheduleBackendSync()
        if (notifyCloud) {
            onStateMutatedForCloudSync?.invoke()
        }
    }

    private fun scheduleBackendSync() {
        if (!backendRestoreComplete) {
            pendingSyncAfterRestore = true
            return
        }
        backendSyncJob?.cancel()
        backendSyncJob = scope.launch(Dispatchers.IO) {
            delay(1500)
            api.saveUserData(buildBackendPayload(_state.value))
        }
    }

    private fun buildBackendPayload(s: UserDataState): JSONObject = JSONObject().apply {
        put("likedSongs", JSONArray().apply { s.likedSongs.forEach { put(it.toJson()) } })
        put("playlists", JSONArray().apply { s.playlists.forEach { put(it.toJson()) } })
        put("recentlyPlayed", JSONArray().apply { s.recentlyPlayed.forEach { put(it.toJson()) } })
        put("downloadedTracks", JSONArray().apply { s.downloadedTracks.forEach { put(it.toJson()) } })
        put("theme", s.theme.toJson())
        put("autoplayEnabled", s.settings.autoplayEnabled)
        put("crossfadeEnabled", s.settings.crossfadeEnabled)
        put("crossfadeDuration", s.settings.crossfadeDurationSec)
        put("crossfadeCurve", s.settings.crossfadeCurve.wire)
        put("crossfadeOnSkip", s.settings.crossfadeOnSkip)
    }

    private suspend fun materializeLegacyDataUri(raw: String, prefix: String): String {
        if (raw.isBlank()) return ""
        if (!raw.startsWith("data:image/")) return raw
        val commaIdx = raw.indexOf(',')
        if (commaIdx < 0) return ""
        return withContext(Dispatchers.IO) {
            runCatching {
                val b64 = raw.substring(commaIdx + 1)
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                val dir = File(appContext.filesDir, "custom_images").apply { mkdirs() }
                val outFile = File(dir, "${prefix}_migrated.jpg")
                FileOutputStream(outFile).use { it.write(bytes) }
                Uri.fromFile(outFile).toString()
            }.getOrDefault("")
        }
    }

    /**
     * Auto-restores existing Capacitor/Flask user data from vamus_user_data.json
     * and offline downloads from /api/downloads so upgrading users keep everything.
     */
    suspend fun restoreFromBackend() {
        try {
            val current = _state.value
            val hasLocalLibrary = current.likedSongs.isNotEmpty() ||
                current.playlists.isNotEmpty() ||
                current.recentlyPlayed.isNotEmpty()

            val remoteData = api.loadUserData()
            val diskDownloads = api.listDownloads()

            if (remoteData != null && !hasLocalLibrary) {
                val liked = Track.listFromJson(remoteData.optJSONArray("likedSongs"))
                val playlists = Playlist.listFromJson(remoteData.optJSONArray("playlists"))
                val migratedPlaylists = playlists.map { pl ->
                    val safeId = pl.id.replace(Regex("[^a-zA-Z0-9_-]"), "")
                    pl.copy(
                        customCover = materializeLegacyDataUri(pl.customCover, "pl_${safeId}_cover"),
                        customBanner = materializeLegacyDataUri(pl.customBanner, "pl_${safeId}_banner")
                    )
                }
                val recent = Track.listFromJson(remoteData.optJSONArray("recentlyPlayed"))
                val latest = _state.value
                val rawTheme = remoteData.optJSONObject("theme")?.let { ThemeConfig.fromJson(it) } ?: latest.theme
                val migratedTheme = rawTheme.copy(
                    wallpaperUri = materializeLegacyDataUri(rawTheme.wallpaperUri, "wallpaper")
                )
                val mergedLiked = (latest.likedSongs + liked).distinctBy { it.id }
                val mergedPlaylists = (latest.playlists + migratedPlaylists).distinctBy { it.id }
                val mergedRecent = (latest.recentlyPlayed + recent).distinctBy { it.id }.take(MAX_RECENT)
                val mergedDownloads = diskDownloads?.takeIf { it.isNotEmpty() } ?: latest.downloadedTracks

                val updatedSettings = latest.settings.copy(
                    autoplayEnabled = remoteData.optBoolean("autoplayEnabled", latest.settings.autoplayEnabled),
                    crossfadeEnabled = remoteData.optBoolean("crossfadeEnabled", latest.settings.crossfadeEnabled),
                    crossfadeDurationSec = remoteData.optInt("crossfadeDuration", latest.settings.crossfadeDurationSec)
                        .coerceIn(1, 12),
                    crossfadeCurve = CrossfadeCurve.fromWire(remoteData.optInt("crossfadeCurve", latest.settings.crossfadeCurve.wire)),
                    crossfadeOnSkip = remoteData.optBoolean("crossfadeOnSkip", latest.settings.crossfadeOnSkip)
                )
                val restored = latest.copy(
                    likedSongs = mergedLiked,
                    likedIds = mergedLiked.mapTo(HashSet()) { it.id },
                    playlists = mergedPlaylists,
                    recentlyPlayed = mergedRecent,
                    downloadedTracks = mergedDownloads,
                    downloadedIds = mergedDownloads.mapTo(HashSet()) { it.id },
                    theme = migratedTheme,
                    settings = updatedSettings
                )
                _state.value = restored
                scope.launch(persistDispatcher) { persistToPrefs(restored) }
            } else if (diskDownloads != null && (diskDownloads.isNotEmpty() || current.downloadedTracks.isNotEmpty())) {
                val reconciled = _state.value.copy(
                    downloadedTracks = diskDownloads,
                    downloadedIds = diskDownloads.mapTo(HashSet()) { it.id }
                )
                _state.value = reconciled
                scope.launch(persistDispatcher) { persistToPrefs(reconciled) }
            }
        } finally {
            backendRestoreComplete = true
            if (pendingSyncAfterRestore) {
                pendingSyncAfterRestore = false
                scheduleBackendSync()
            }
        }
    }

    suspend fun refreshDownloadsFromBackend() {
        // A failed request used to come back as an empty list and wipe every
        // download from the library (and from prefs) until the next restart.
        val diskDownloads = api.listDownloads() ?: return
        mutate(notifyCloud = false) { s ->
            s.copy(
                downloadedTracks = diskDownloads,
                downloadedIds = diskDownloads.mapTo(HashSet()) { it.id }
            )
        }
    }

    fun isLiked(trackId: String): Boolean = _state.value.likedIds.contains(trackId)
    fun isDownloaded(trackId: String): Boolean = _state.value.downloadedIds.contains(trackId)

    fun toggleLike(track: Track): Boolean {
        var nowLiked = false
        mutate { s ->
            val exists = s.likedIds.contains(track.id)
            val updated = if (exists) {
                nowLiked = false
                s.likedSongs.filterNot { it.id == track.id }
            } else {
                nowLiked = true
                listOf(track) + s.likedSongs.filterNot { it.id == track.id }
            }
            s.copy(
                likedSongs = updated,
                likedIds = updated.mapTo(HashSet()) { it.id }
            )
        }
        return nowLiked
    }

    fun recordRecentlyPlayed(track: Track) {
        mutate { s ->
            val updated = (listOf(track) + s.recentlyPlayed.filterNot { it.id == track.id }).take(MAX_RECENT)
            s.copy(recentlyPlayed = updated)
        }
    }

    fun addRecentSearch(query: String) {
        val clean = query.trim()
        if (clean.length < 2) return
        mutate(notifyCloud = false) { s ->
            val updated = (listOf(clean) + s.recentSearches.filterNot {
                foldUnicode(it) == foldUnicode(clean)
            }).take(MAX_RECENT_SEARCHES)
            s.copy(recentSearches = updated)
        }
    }

    fun removeRecentSearch(query: String) {
        mutate(notifyCloud = false) { s ->
            s.copy(recentSearches = s.recentSearches.filterNot { it == query })
        }
    }

    fun clearRecentSearches() {
        mutate(notifyCloud = false) { s ->
            s.copy(recentSearches = emptyList())
        }
    }

    fun createPlaylist(name: String, initialTrack: Track? = null): Playlist {
        val clean = name.trim().ifEmpty { "My Playlist" }
        val pl = Playlist(
            id = "pl_${UUID.randomUUID().toString().take(8)}",
            name = clean,
            tracks = listOfNotNull(initialTrack)
        )
        mutate { s -> s.copy(playlists = listOf(pl) + s.playlists) }
        return pl
    }

    fun deletePlaylist(playlistId: String) {
        mutate { s -> s.copy(playlists = s.playlists.filterNot { it.id == playlistId }) }
    }

    fun addTrackToPlaylist(playlistId: String, track: Track): Boolean {
        var added = false
        mutate { s ->
            val updated = s.playlists.map { pl ->
                if (pl.id == playlistId) {
                    if (pl.tracks.any { it.id == track.id }) {
                        pl
                    } else {
                        added = true
                        pl.copy(tracks = pl.tracks + track)
                    }
                } else pl
            }
            s.copy(playlists = updated)
        }
        return added
    }

    fun removeTrackFromPlaylist(playlistId: String, trackId: String) {
        mutate { s ->
            s.copy(
                playlists = s.playlists.map { pl ->
                    if (pl.id == playlistId) pl.copy(tracks = pl.tracks.filterNot { it.id == trackId }) else pl
                }
            )
        }
    }

    fun updatePlaylistCustomization(
        playlistId: String,
        name: String? = null,
        customCover: String? = null,
        customBanner: String? = null,
        customColor: String? = null
    ) {
        mutate { s ->
            s.copy(
                playlists = s.playlists.map { pl ->
                    if (pl.id == playlistId) {
                        pl.copy(
                            name = name?.trim()?.ifEmpty { pl.name } ?: pl.name,
                            customCover = customCover ?: pl.customCover,
                            customBanner = customBanner ?: pl.customBanner,
                            customColor = customColor ?: pl.customColor
                        )
                    } else pl
                }
            )
        }
    }

    fun markDownloaded(track: Track) {
        mutate(notifyCloud = false) { s ->
            val updated = listOf(track) + s.downloadedTracks.filterNot { it.id == track.id }
            s.copy(
                downloadedTracks = updated,
                downloadedIds = updated.mapTo(HashSet()) { it.id }
            )
        }
    }

    fun removeDownloaded(trackId: String) {
        mutate(notifyCloud = false) { s ->
            val updated = s.downloadedTracks.filterNot { it.id == trackId }
            s.copy(
                downloadedTracks = updated,
                downloadedIds = updated.mapTo(HashSet()) { it.id }
            )
        }
    }

    fun updateTheme(transform: (ThemeConfig) -> ThemeConfig) {
        mutate { s -> s.copy(theme = transform(s.theme)) }
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        mutate(notifyCloud = false) { s -> s.copy(settings = transform(s.settings)) }
    }

    fun clearAllUserData() {
        mutate { s ->
            s.copy(
                likedSongs = emptyList(),
                likedIds = emptySet(),
                playlists = emptyList(),
                recentlyPlayed = emptyList(),
                theme = ThemeConfig()
            )
        }
    }

    fun exportBackupJson(): String {
        val s = _state.value
        val obj = buildBackendPayload(s).apply {
            put("vamusBackupVersion", 2)
            put("exportedAt", System.currentTimeMillis())
        }
        return obj.toString(2)
    }

    fun importBackupJson(rawJson: String): Result<String> = runCatching {
        val obj = JSONObject(rawJson)
        val liked = Track.listFromJson(obj.optJSONArray("likedSongs"))
        val playlists = Playlist.listFromJson(obj.optJSONArray("playlists"))
        val recent = Track.listFromJson(obj.optJSONArray("recentlyPlayed"))
        val theme = obj.optJSONObject("theme")?.let { ThemeConfig.fromJson(it) }

        mutate { s ->
            s.copy(
                likedSongs = liked,
                likedIds = liked.mapTo(HashSet()) { it.id },
                playlists = playlists,
                recentlyPlayed = recent.take(MAX_RECENT),
                theme = theme ?: s.theme,
                settings = s.settings.copy(
                    autoplayEnabled = obj.optBoolean("autoplayEnabled", s.settings.autoplayEnabled),
                    crossfadeEnabled = obj.optBoolean("crossfadeEnabled", s.settings.crossfadeEnabled),
                    crossfadeDurationSec = obj.optInt("crossfadeDuration", s.settings.crossfadeDurationSec)
                        .coerceIn(1, 12),
                    crossfadeCurve = CrossfadeCurve.fromWire(obj.optInt("crossfadeCurve", s.settings.crossfadeCurve.wire)),
                    crossfadeOnSkip = obj.optBoolean("crossfadeOnSkip", s.settings.crossfadeOnSkip)
                )
            )
        }
        "Imported ${liked.size} liked songs and ${playlists.size} playlists"
    }

    // ---- Cloud Sync Integration ----

    fun toCloudSyncState(): CloudSyncState {
        val s = _state.value
        return CloudSyncState(
            likedSongs = s.likedSongs,
            playlists = s.playlists,
            recentlyPlayed = s.recentlyPlayed,
            theme = s.theme
        )
    }

    fun applyCloudSyncState(merged: CloudSyncState) {
        mutate(notifyCloud = false) { s ->
            s.copy(
                likedSongs = merged.likedSongs,
                likedIds = merged.likedSongs.mapTo(HashSet()) { it.id },
                playlists = merged.playlists,
                recentlyPlayed = merged.recentlyPlayed.take(MAX_RECENT),
                theme = merged.theme
            )
        }
    }

    companion object {
        private const val PREFS_NAME = "vamus_native_store"
        private const val MAX_RECENT = 60
        private const val MAX_RECENT_SEARCHES = 8

        private const val KEY_LIKED = "liked_songs"
        private const val KEY_PLAYLISTS = "playlists"
        private const val KEY_RECENT = "recently_played"
        private const val KEY_DOWNLOADS = "downloaded_tracks"
        private const val KEY_RECENT_SEARCHES = "recent_searches"
        private const val KEY_THEME = "theme_config"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_AUTOPLAY = "autoplay_enabled"
        private const val KEY_CROSSFADE_ENABLED = "crossfade_enabled"
        private const val KEY_CROSSFADE_DURATION = "crossfade_duration_sec"
        private const val KEY_CROSSFADE_CURVE = "crossfade_curve"
        private const val KEY_CROSSFADE_ON_SKIP = "crossfade_on_skip"
        private const val KEY_DEV_MODE = "dev_mode_enabled"
    }
}
