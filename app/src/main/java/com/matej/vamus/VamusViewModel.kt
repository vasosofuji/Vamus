package com.matej.vamus

import android.app.Activity
import android.app.Application
import android.util.LruCache
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.matej.vamus.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

sealed interface VamusRoute {
    data object Home : VamusRoute
    data object Search : VamusRoute
    data object Library : VamusRoute
    data object Liked : VamusRoute
    data object Downloads : VamusRoute
    data object Settings : VamusRoute
    data class PlaylistDetail(val playlistId: String) : VamusRoute
    data class Artist(val artistId: String, val artistName: String) : VamusRoute
    data class Album(val albumId: String) : VamusRoute
}

enum class SearchTab { SONGS, ARTISTS }

@Immutable
data class ToastEvent(val id: Long, val message: String)

@Immutable
data class SearchUiState(
    val query: String = "",
    val tab: SearchTab = SearchTab.SONGS,
    val suggestions: List<String> = emptyList(),
    val showSuggestions: Boolean = false,
    val tracks: List<Track> = emptyList(),
    val artists: List<ArtistSummary> = emptyList(),
    val isLoading: Boolean = false,
    val hasSearched: Boolean = false
)

@Immutable
data class HomeUiState(
    val recommended: List<Track> = emptyList(),
    val isLoadingRecs: Boolean = false
)

@Immutable
data class ArtistUiState(
    val detail: ArtistDetail? = null,
    val isLoading: Boolean = false,
    val isLoadingAllSongs: Boolean = false,
    val error: String? = null
)

@Immutable
data class AlbumUiState(
    val detail: AlbumDetail? = null,
    val isLoading: Boolean = false,
    val error: String? = null
)

@Immutable
data class UpdateUiState(
    val info: UpdateInfo? = null,
    val isChecking: Boolean = false,
    val isDownloading: Boolean = false,
    val downloadPercent: Int = 0,
    val error: String? = null
)

@Immutable
data class OverlayState(
    val showFullPlayer: Boolean = false,
    val showLyricsSheet: Boolean = false,
    val showQueueSheet: Boolean = false,
    val showQuickSearch: Boolean = false,
    val contextTrack: Track? = null,
    val addToPlaylistTrack: Track? = null,
    val showCreatePlaylistDialog: Boolean = false,
    val pendingTrackForNewPlaylist: Track? = null,
    val resumePrompt: NowPlayingResume? = null
)

class VamusViewModel(application: Application) : AndroidViewModel(application) {

    private var serverUrlCache = "http://127.0.0.1:5000"

    val api = VamusApiClient(baseUrlProvider = { serverUrlCache })
    val userStore = UserStore(application, viewModelScope, api)
    val cloudSync = CloudSyncManager(application, userStore)
    val audio = AudioController(
        appContext = application,
        scope = viewModelScope,
        api = api,
        userStore = userStore,
        onToast = { showToast(it) }
    )

    val userState: StateFlow<UserDataState> = userStore.state
    val playbackState: StateFlow<PlaybackUiState> = audio.state
    val playbackProgress: StateFlow<PlaybackProgress> = audio.progress
    val cloudSyncState: StateFlow<CloudSyncUiState> = cloudSync.uiState

    private val _backStack = MutableStateFlow<List<VamusRoute>>(listOf(VamusRoute.Home))
    val currentRoute: StateFlow<VamusRoute> = _backStack
        .map { it.lastOrNull() ?: VamusRoute.Home }
        .stateIn(viewModelScope, SharingStarted.Eagerly, VamusRoute.Home)

    val canNavigateBack: StateFlow<Boolean> = _backStack
        .map { it.size > 1 }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _overlays = MutableStateFlow(OverlayState())
    val overlays: StateFlow<OverlayState> = _overlays.asStateFlow()

    private val _homeState = MutableStateFlow(HomeUiState(isLoadingRecs = true))
    val homeState: StateFlow<HomeUiState> = _homeState.asStateFlow()

    private val _searchState = MutableStateFlow(SearchUiState())
    val searchState: StateFlow<SearchUiState> = _searchState.asStateFlow()

    private val _artistState = MutableStateFlow(ArtistUiState())
    val artistState: StateFlow<ArtistUiState> = _artistState.asStateFlow()

    private val _albumState = MutableStateFlow(AlbumUiState())
    val albumState: StateFlow<AlbumUiState> = _albumState.asStateFlow()

    private val _lyricsState = MutableStateFlow<LyricsData?>(null)
    val lyricsState: StateFlow<LyricsData?> = _lyricsState.asStateFlow()

    private val _downloadingIds = MutableStateFlow<Set<String>>(emptySet())
    val downloadingIds: StateFlow<Set<String>> = _downloadingIds.asStateFlow()

    private val _cacheStats = MutableStateFlow<CacheStats?>(null)
    val cacheStats: StateFlow<CacheStats?> = _cacheStats.asStateFlow()

    private val _debugLogs = MutableStateFlow<List<String>>(emptyList())
    val debugLogs: StateFlow<List<String>> = _debugLogs.asStateFlow()

    private val _updateState = MutableStateFlow(UpdateUiState())
    val updateState: StateFlow<UpdateUiState> = _updateState.asStateFlow()

    private val _backendReady = MutableStateFlow(false)
    val backendReady: StateFlow<Boolean> = _backendReady.asStateFlow()

    private val _toast = MutableStateFlow<ToastEvent?>(null)
    val toast: StateFlow<ToastEvent?> = _toast.asStateFlow()

    private val artistCache = LruCache<String, ArtistDetail>(20)
    private val albumCache = LruCache<String, AlbumDetail>(20)
    private val lyricsCache = LruCache<String, LyricsData>(30)

    private var suggestionJob: Job? = null
    private var searchJob: Job? = null
    private var artistJob: Job? = null
    private var albumJob: Job? = null
    private var homeRecsJob: Job? = null
    private var lyricsJob: Job? = null
    private var cloudDebounceJob: Job? = null
    private var debugPollJob: Job? = null
    private var initialized = false
    private var lastResumeSyncMs = 0L

    init {
        serverUrlCache = userStore.state.value.settings.serverUrl
        MediaPlaybackService.setDebugLoggingEnabled(userStore.state.value.settings.devModeEnabled)
        audio.attachToBridge()

        userStore.onStateMutatedForCloudSync = {
            if (cloudSync.uiState.value.config.isConfigured) {
                cloudDebounceJob?.cancel()
                cloudDebounceJob = viewModelScope.launch {
                    delay(4000)
                    cloudSync.syncNow()
                }
            }
        }

        audio.onNowPlayingChanged = { track, posSec, isPlaying ->
            if (cloudSync.uiState.value.config.isConfigured) {
                viewModelScope.launch {
                    cloudSync.pushNowPlaying(track, posSec, isPlaying)
                }
            }
        }

        // Keep lyrics synced when the track changes while lyrics sheet is open
        viewModelScope.launch {
            audio.state
                .map { it.currentTrack }
                .distinctUntilChangedBy { it?.id }
                .collect { track ->
                    if (track != null && _overlays.value.showLyricsSheet) {
                        loadLyricsFor(track)
                    }
                }
        }
    }

    fun onBackendServerStarted() {
        if (initialized) return
        initialized = true
        viewModelScope.launch {
            // First launch after install unpacks the Python runtime, which can
            // take far longer than the ~7 s first wait. Giving up there left
            // Home without recommendations and the library never restored.
            var ready = api.waitForBackendReady()
            if (!ready) {
                showToast("Starting audio engine…")
                ready = api.waitForBackendReady(maxAttempts = 300)
            }
            _backendReady.value = ready
            if (ready) {
                userStore.restoreFromBackend()
                loadHomeRecommendations(refresh = false)
                if (cloudSync.uiState.value.config.isConfigured) {
                    launch {
                        lastResumeSyncMs = System.currentTimeMillis()
                        cloudSync.syncNow()
                        val remoteNp = cloudSync.fetchRemoteNowPlaying()
                        if (remoteNp != null && audio.state.value.currentTrack == null) {
                            _overlays.update { it.copy(resumePrompt = remoteNp) }
                        }
                    }
                }
            } else {
                _homeState.update { it.copy(isLoadingRecs = false) }
                showToast("Local audio engine is taking longer than expected")
            }
        }
    }

    fun onAppResumed() {
        if (!backendReady.value || !cloudSync.uiState.value.config.isConfigured) return
        val now = System.currentTimeMillis()
        if (now - lastResumeSyncMs < 60_000L) return
        lastResumeSyncMs = now
        viewModelScope.launch {
            cloudSync.syncNow()
            val remoteNp = cloudSync.fetchRemoteNowPlaying()
            if (remoteNp != null && audio.state.value.currentTrack == null) {
                _overlays.update { it.copy(resumePrompt = remoteNp) }
            }
        }
    }

    override fun onCleared() {
        audio.detachFromBridge()
        super.onCleared()
    }

    // ---- Toast ----

    fun showToast(message: String) {
        _toast.value = ToastEvent(System.nanoTime(), message)
    }

    fun clearToast(id: Long) {
        if (_toast.value?.id == id) _toast.value = null
    }

    // ---- Navigation ----

    fun navigateTo(route: VamusRoute, clearStack: Boolean = false) {
        _overlays.update { it.copy(showFullPlayer = false, showQuickSearch = false) }
        _backStack.update { stack ->
            if (clearStack) {
                listOf(route)
            } else if (stack.lastOrNull() == route) {
                stack
            } else {
                (stack + route).takeLast(20)
            }
        }
        when (route) {
            is VamusRoute.Artist -> loadArtist(route.artistId, route.artistName, loadAll = false)
            is VamusRoute.Album -> loadAlbum(route.albumId)
            is VamusRoute.Downloads -> viewModelScope.launch { userStore.refreshDownloadsFromBackend() }
            is VamusRoute.Settings -> refreshCacheStats()
            else -> Unit
        }
    }

    fun openArtist(artistId: String = "", artistName: String) {
        val cleanName = artistName.trim()
        if (cleanName.isEmpty() && artistId.isBlank()) return
        navigateTo(VamusRoute.Artist(artistId = artistId.trim(), artistName = cleanName))
    }

    fun openAlbum(albumId: String) {
        if (albumId.isBlank()) return
        navigateTo(VamusRoute.Album(albumId))
    }

    fun navigateBack(): Boolean {
        val ov = _overlays.value
        when {
            ov.contextTrack != null -> {
                _overlays.update { it.copy(contextTrack = null) }
                return true
            }
            ov.addToPlaylistTrack != null -> {
                _overlays.update { it.copy(addToPlaylistTrack = null) }
                return true
            }
            ov.showCreatePlaylistDialog -> {
                _overlays.update { it.copy(showCreatePlaylistDialog = false, pendingTrackForNewPlaylist = null) }
                return true
            }
            ov.showQuickSearch -> {
                _overlays.update { it.copy(showQuickSearch = false) }
                return true
            }
            ov.showLyricsSheet -> {
                _overlays.update { it.copy(showLyricsSheet = false) }
                return true
            }
            ov.showQueueSheet -> {
                _overlays.update { it.copy(showQueueSheet = false) }
                return true
            }
            ov.showFullPlayer -> {
                _overlays.update { it.copy(showFullPlayer = false) }
                return true
            }
        }
        val stack = _backStack.value
        if (stack.size > 1) {
            val popped = stack.dropLast(1)
            _backStack.value = popped
            when (val top = popped.last()) {
                is VamusRoute.Artist -> loadArtist(top.artistId, top.artistName, loadAll = false)
                is VamusRoute.Album -> loadAlbum(top.albumId)
                else -> Unit
            }
            return true
        }
        if (stack.lastOrNull() != VamusRoute.Home) {
            _backStack.value = listOf(VamusRoute.Home)
            return true
        }
        return false
    }

    // ---- Overlay Controls ----

    fun openFullPlayer() = _overlays.update { it.copy(showFullPlayer = true) }
    fun closeFullPlayer() = _overlays.update { it.copy(showFullPlayer = false) }

    fun openLyrics() {
        val cur = audio.state.value.currentTrack ?: return
        _overlays.update { it.copy(showLyricsSheet = true) }
        loadLyricsFor(cur)
    }

    fun closeLyrics() = _overlays.update { it.copy(showLyricsSheet = false) }

    fun openQueue() = _overlays.update { it.copy(showQueueSheet = true) }
    fun closeQueue() = _overlays.update { it.copy(showQueueSheet = false) }

    fun openQuickSearch() = _overlays.update { it.copy(showQuickSearch = true) }
    fun closeQuickSearch() = _overlays.update { it.copy(showQuickSearch = false) }

    fun openTrackContext(track: Track) = _overlays.update { it.copy(contextTrack = track) }
    fun closeTrackContext() = _overlays.update { it.copy(contextTrack = null) }

    fun openAddToPlaylist(track: Track) = _overlays.update {
        it.copy(contextTrack = null, addToPlaylistTrack = track)
    }

    fun closeAddToPlaylist() = _overlays.update { it.copy(addToPlaylistTrack = null) }

    fun openCreatePlaylistDialog(initialTrack: Track? = null) = _overlays.update {
        it.copy(
            addToPlaylistTrack = null,
            showCreatePlaylistDialog = true,
            pendingTrackForNewPlaylist = initialTrack
        )
    }

    fun closeCreatePlaylistDialog() = _overlays.update {
        it.copy(showCreatePlaylistDialog = false, pendingTrackForNewPlaylist = null)
    }

    fun dismissResumePrompt() = _overlays.update { it.copy(resumePrompt = null) }

    fun acceptResumePrompt() {
        val prompt = _overlays.value.resumePrompt ?: return
        _overlays.update { it.copy(resumePrompt = null) }
        audio.playTrack(prompt.track, seekToSec = prompt.positionSec)
        showToast("Resumed from ${prompt.deviceName}")
    }

    // ---- Home ----

    fun loadHomeRecommendations(refresh: Boolean = false) {
        homeRecsJob?.cancel()
        homeRecsJob = viewModelScope.launch {
            _homeState.update { it.copy(isLoadingRecs = true) }
            val user = userStore.state.value
            // Likes get a seat too: seeding from recent plays alone let one odd
            // autoplay pick steer the whole feed.
            val seedTracks = (user.recentlyPlayed.take(3) + user.likedSongs.shuffled().take(2) +
                user.recentlyPlayed.drop(3).take(6)).distinctBy { it.id }
            val seedIds = seedTracks.map { it.id }.take(5)
            val artistNames = seedTracks.map { it.artist }.filter { it.isNotBlank() && it != "Unknown Artist" }
                .distinct().take(5)
            val known = (user.recentlyPlayed + user.likedSongs).mapTo(HashSet()) { it.id }
            val recs = api.getHomeRecommendations(seedIds = seedIds, artistNames = artistNames, refresh = refresh)
                .filterNot { it.isLikelyAiMusic() || it.id in known }
                .take(20)
            _homeState.update { it.copy(recommended = recs, isLoadingRecs = false) }
        }
    }

    // ---- Search ----

    fun updateSearchQuery(newQuery: String) {
        // The keyboard re-sends the same text as it closes after Enter, which
        // reopened the suggestions on top of the results.
        if (newQuery == _searchState.value.query) return
        if (newQuery.isBlank()) {
            suggestionJob?.cancel()
            searchJob?.cancel()
            _searchState.update {
                it.copy(
                    query = newQuery,
                    suggestions = emptyList(),
                    showSuggestions = false,
                    tracks = emptyList(),
                    artists = emptyList(),
                    isLoading = false,
                    hasSearched = false
                )
            }
            return
        }
        _searchState.update { it.copy(query = newQuery, showSuggestions = true) }
        suggestionJob?.cancel()
        if (newQuery.trim().length < 2) {
            _searchState.update { it.copy(suggestions = emptyList()) }
            return
        }
        suggestionJob = viewModelScope.launch {
            delay(220)
            val list = api.getSuggestions(newQuery.trim())
            _searchState.update { it.copy(suggestions = list.take(6)) }
        }
    }

    fun hideSearchSuggestions() {
        _searchState.update { it.copy(showSuggestions = false) }
    }

    fun setSearchTab(tab: SearchTab) {
        _searchState.update { it.copy(tab = tab) }
        val q = _searchState.value.query.trim()
        if (q.isNotEmpty()) performSearch(q, tab = tab)
    }

    fun searchGenre(query: String) {
        _searchState.update { it.copy(query = query, tab = SearchTab.SONGS, showSuggestions = false) }
        navigateTo(VamusRoute.Search)
        performSearch(query, tab = SearchTab.SONGS)
    }

    fun performSearch(rawQuery: String = _searchState.value.query, tab: SearchTab = _searchState.value.tab) {
        val q = rawQuery.trim()
        if (q.isEmpty()) return
        suggestionJob?.cancel()
        searchJob?.cancel()
        userStore.addRecentSearch(q)
        _searchState.update {
            it.copy(query = q, tab = tab, showSuggestions = false, isLoading = true, hasSearched = true)
        }
        searchJob = viewModelScope.launch {
            if (tab == SearchTab.SONGS) {
                val results = api.searchTracks(q)
                _searchState.update { it.copy(tracks = results, isLoading = false) }
                // The top hits are what gets tapped; resolved now, they start at once.
                api.prefetchTracks(results.take(2).map { it.id })
            } else {
                val results = api.searchArtists(q)
                _searchState.update { it.copy(artists = results, isLoading = false) }
            }
        }
    }

    // ---- Artist & Album ----

    private fun loadArtist(artistId: String, artistName: String, loadAll: Boolean) {
        artistJob?.cancel()
        val cacheKey = "${artistId.ifBlank { foldUnicode(artistName) }}::$loadAll"
        artistCache.get(cacheKey)?.let { cached ->
            _artistState.value = ArtistUiState(detail = cached, isLoading = false)
            return
        }
        artistJob = viewModelScope.launch {
            if (loadAll) {
                _artistState.update { it.copy(isLoadingAllSongs = true) }
            } else {
                _artistState.value = ArtistUiState(isLoading = true)
            }
            val detail = api.getArtist(id = artistId, name = artistName, loadAll = loadAll)
            if (detail != null) {
                artistCache.put(cacheKey, detail)
                _artistState.value = ArtistUiState(detail = detail, isLoading = false, isLoadingAllSongs = false)
            } else {
                _artistState.update {
                    it.copy(
                        isLoading = false,
                        isLoadingAllSongs = false,
                        error = if (it.detail == null) "Could not load artist page" else null
                    )
                }
            }
        }
    }

    fun toggleArtistAllSongs() {
        val cur = _artistState.value.detail ?: return
        loadArtist(cur.id, cur.name, loadAll = !cur.showingAll)
    }

    private fun loadAlbum(albumId: String) {
        albumJob?.cancel()
        albumCache.get(albumId)?.let { cached ->
            _albumState.value = AlbumUiState(detail = cached, isLoading = false)
            return
        }
        albumJob = viewModelScope.launch {
            _albumState.value = AlbumUiState(isLoading = true)
            val detail = api.getAlbum(albumId)
            if (detail != null) {
                albumCache.put(albumId, detail)
                _albumState.value = AlbumUiState(detail = detail, isLoading = false)
            } else {
                _albumState.value = AlbumUiState(isLoading = false, error = "Could not load album")
            }
        }
    }

    // ---- Lyrics ----

    private fun loadLyricsFor(track: Track) {
        lyricsJob?.cancel()
        lyricsCache.get(track.id)?.let { cached ->
            _lyricsState.value = cached
            return
        }
        _lyricsState.value = LyricsData(trackId = track.id, isLoading = true)
        lyricsJob = viewModelScope.launch {
            val loaded = api.getLyrics(track)
            lyricsCache.put(track.id, loaded)
            if (audio.state.value.currentTrack?.id == track.id) {
                _lyricsState.value = loaded
            }
        }
    }

    // ---- Library & Downloads ----

    fun toggleLike(track: Track) {
        val nowLiked = userStore.toggleLike(track)
        showToast(if (nowLiked) "Added to Liked Songs" else "Removed from Liked Songs")
    }

    fun toggleDownload(track: Track) {
        if (_downloadingIds.value.contains(track.id)) return
        if (userStore.isDownloaded(track.id)) {
            viewModelScope.launch {
                val ok = api.deleteDownload(track.id)
                userStore.removeDownloaded(track.id)
                showToast(if (ok) "Removed offline download" else "Removed from downloads list")
                refreshCacheStats()
            }
        } else {
            _downloadingIds.update { it + track.id }
            showToast("Downloading \"${track.title}\"...")
            viewModelScope.launch {
                val res = api.downloadTrack(track)
                _downloadingIds.update { it - track.id }
                res.onSuccess { saved ->
                    userStore.markDownloaded(saved)
                    showToast("Downloaded for offline playback")
                    refreshCacheStats()
                }.onFailure { err ->
                    showToast(err.message ?: "Download failed")
                }
            }
        }
    }

    fun createPlaylist(name: String, initialTrack: Track? = null) {
        val pl = userStore.createPlaylist(name, initialTrack)
        closeCreatePlaylistDialog()
        showToast("Created playlist \"${pl.name}\"")
    }

    fun addTrackToPlaylist(playlistId: String, track: Track) {
        val added = userStore.addTrackToPlaylist(playlistId, track)
        closeAddToPlaylist()
        showToast(if (added) "Added to playlist" else "Already in playlist")
    }

    // ---- Settings, Cache, Updates, Developer Logs ----

    fun updateServerUrl(newUrl: String) {
        val clean = newUrl.trim().trimEnd('/').ifBlank { "http://127.0.0.1:5000" }
        serverUrlCache = clean
        audio.syncApiBaseUrl()
        userStore.updateSettings { it.copy(serverUrl = clean) }
        showToast("Server URL saved")
    }

    fun setAutoplayEnabled(enabled: Boolean) {
        userStore.updateSettings { it.copy(autoplayEnabled = enabled) }
        audio.syncSettingsToBridge()
    }

    fun setCrossfadeEnabled(enabled: Boolean) {
        userStore.updateSettings { it.copy(crossfadeEnabled = enabled) }
        audio.syncSettingsToBridge()
    }

    fun setCrossfadeDuration(seconds: Int) {
        userStore.updateSettings { it.copy(crossfadeDurationSec = seconds.coerceIn(1, 12)) }
        audio.syncSettingsToBridge()
    }

    fun setCrossfadeCurve(curve: CrossfadeCurve) {
        userStore.updateSettings { it.copy(crossfadeCurve = curve) }
        audio.syncSettingsToBridge()
    }

    fun setCrossfadeOnSkip(enabled: Boolean) {
        userStore.updateSettings { it.copy(crossfadeOnSkip = enabled) }
        audio.syncSettingsToBridge()
    }

    fun setDevModeEnabled(enabled: Boolean) {
        userStore.updateSettings { it.copy(devModeEnabled = enabled) }
        MediaPlaybackService.setDebugLoggingEnabled(enabled)
        if (enabled) {
            startDebugLogPolling()
        } else {
            stopDebugLogPolling()
        }
    }

    fun startDebugLogPolling() {
        debugPollJob?.cancel()
        debugPollJob = viewModelScope.launch {
            while (userStore.state.value.settings.devModeEnabled) {
                _debugLogs.value = api.fetchDebugLogs()
                delay(2000)
            }
        }
    }

    fun stopDebugLogPolling() {
        debugPollJob?.cancel()
        debugPollJob = null
    }

    fun clearDebugLogs() {
        viewModelScope.launch {
            api.clearDebugLogs()
            _debugLogs.value = emptyList()
            showToast("Debug logs cleared")
        }
    }

    fun refreshCacheStats() {
        viewModelScope.launch {
            val audioBytes = withContext(Dispatchers.IO) {
                MediaPlaybackService.getAudioCacheBytes(getApplication())
            }
            val stats = api.getCacheStats(audioBytes, MediaPlaybackService.AUDIO_CACHE_BYTES)
            _cacheStats.value = stats
        }
    }

    fun clearMetadataCache() {
        viewModelScope.launch {
            artistCache.evictAll()
            albumCache.evictAll()
            lyricsCache.evictAll()
            api.clearBackendCache()
            showToast("Metadata & search cache cleared")
            refreshCacheStats()
        }
    }

    fun clearAudioCache() {
        viewModelScope.launch(Dispatchers.IO) {
            MediaPlaybackService.clearAudioCache(getApplication())
            launch(Dispatchers.Main) {
                showToast("Audio stream cache cleared")
                refreshCacheStats()
            }
        }
    }

    // ---- Cloud Sync ----

    fun connectCloudSync(url: String, anonKey: String, code: String) {
        cloudSync.saveConfig(CloudSyncConfig(url, anonKey, code))
        viewModelScope.launch {
            val ok = cloudSync.syncNow()
            showToast(if (ok) "Cloud sync connected & synced" else "Failed to sync — verify Supabase config")
        }
    }

    fun importPairingString(pairing: String): Boolean {
        val cfg = CloudSyncLogic.decodePairing(pairing) ?: return false
        connectCloudSync(cfg.supabaseUrl, cfg.anonKey, cfg.syncCode)
        return true
    }

    fun syncCloudNow() {
        viewModelScope.launch {
            val ok = cloudSync.syncNow()
            showToast(if (ok) "Cloud sync complete" else "Cloud sync failed")
        }
    }

    fun disconnectCloudSync() {
        cloudSync.disconnect()
        showToast("Cloud sync disconnected")
    }

    // ---- In-App Updates ----

    private var lastUpdateCheckMs = 0L

    /** Music apps sit in the background for days; re-check when one is reopened. */
    fun checkForUpdatesIfStale(activity: Activity) {
        if (lastUpdateCheckMs == 0L) return // the launch check hasn't run yet
        if (System.currentTimeMillis() - lastUpdateCheckMs < 12 * 60 * 60 * 1000L) return
        checkForUpdates(activity, silent = true)
    }

    fun checkForUpdates(activity: Activity, silent: Boolean = false) {
        if (_updateState.value.isChecking) return
        lastUpdateCheckMs = System.currentTimeMillis()
        _updateState.update { it.copy(isChecking = true, error = null) }
        val installedCode = BuildConfig.VERSION_CODE.toLong()
        UpdateManager.checkForUpdate(activity, installedCode) { rawJson ->
            val parsed = runCatching { JSONObject(rawJson) }.getOrNull()
            if (parsed == null || !parsed.optBoolean("ok", false)) {
                val err = parsed?.optString("error", "Update check failed") ?: "Update check failed"
                _updateState.update { it.copy(isChecking = false, error = err) }
                if (!silent) showToast(err)
                return@checkForUpdate
            }
            val available = parsed.optBoolean("updateAvailable", false)
            if (available) {
                _updateState.value = UpdateUiState(
                    info = UpdateInfo(
                        updateAvailable = true,
                        installedVersionCode = installedCode,
                        versionCode = parsed.optLong("versionCode", 0),
                        versionName = parsed.optString("versionName", ""),
                        releaseNotes = parsed.optString("releaseNotes", ""),
                        apkUrl = parsed.optString("apkUrl", ""),
                        sizeBytes = parsed.optLong("sizeBytes", 0L),
                        mandatory = parsed.optBoolean("mandatory", false)
                    ),
                    isChecking = false
                )
            } else {
                _updateState.update { it.copy(isChecking = false, info = null) }
                if (!silent) showToast("You're on the latest version (${BuildConfig.VERSION_NAME})")
            }
        }
    }

    fun dismissUpdateSheet() {
        if (_updateState.value.info?.mandatory == true) return
        _updateState.update { it.copy(info = null, isDownloading = false, error = null) }
    }

    fun startUpdateDownload(activity: Activity) {
        val info = _updateState.value.info ?: return
        if (!UpdateManager.canRequestInstall(activity)) {
            showToast("Enable 'Allow from this source' then tap Install again")
            UpdateManager.openInstallPermissionSettings(activity)
            return
        }
        _updateState.update { it.copy(isDownloading = true, downloadPercent = 0, error = null) }
        UpdateManager.downloadAndInstall(activity, info.apkUrl, object : UpdateManager.ProgressReporter {
            override fun onProgress(percent: Int, written: Long, total: Long) {
                _updateState.update { it.copy(downloadPercent = percent) }
            }

            override fun onComplete() {
                _updateState.update { it.copy(isDownloading = false, downloadPercent = 100) }
            }

            override fun onError(message: String) {
                _updateState.update { it.copy(isDownloading = false, error = message) }
                showToast("Update failed: $message")
            }
        })
    }
}
