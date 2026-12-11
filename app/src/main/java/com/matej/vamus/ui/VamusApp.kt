package com.matej.vamus.ui

import android.app.Activity
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.matej.vamus.*
import com.matej.vamus.data.Track
import com.matej.vamus.ui.components.*
import com.matej.vamus.ui.screens.*
import com.matej.vamus.ui.theme.LocalVamusColors
import com.matej.vamus.ui.theme.VamusTheme

@Composable
fun VamusApp(
    viewModel: VamusViewModel,
    onPickWallpaper: () -> Unit,
    onPickPlaylistCover: (String) -> Unit,
    onPickPlaylistBanner: (String) -> Unit,
    onExportBackup: () -> Unit,
    onImportBackup: () -> Unit,
    onShareTrack: (Track) -> Unit
) {
    val activity = LocalContext.current as? Activity
    val userState by viewModel.userState.collectAsStateWithLifecycle()
    val playback by viewModel.playbackState.collectAsStateWithLifecycle()
    val currentRoute by viewModel.currentRoute.collectAsStateWithLifecycle()
    val canGoBack by viewModel.canNavigateBack.collectAsStateWithLifecycle()
    val overlays by viewModel.overlays.collectAsStateWithLifecycle()
    val homeState by viewModel.homeState.collectAsStateWithLifecycle()
    val searchState by viewModel.searchState.collectAsStateWithLifecycle()
    val artistState by viewModel.artistState.collectAsStateWithLifecycle()
    val albumState by viewModel.albumState.collectAsStateWithLifecycle()
    val lyricsState by viewModel.lyricsState.collectAsStateWithLifecycle()
    val downloadingIds by viewModel.downloadingIds.collectAsStateWithLifecycle()
    val cacheStats by viewModel.cacheStats.collectAsStateWithLifecycle()
    val cloudSyncState by viewModel.cloudSyncState.collectAsStateWithLifecycle()
    val updateState by viewModel.updateState.collectAsStateWithLifecycle()
    val debugLogs by viewModel.debugLogs.collectAsStateWithLifecycle()
    val toastEvent by viewModel.toast.collectAsStateWithLifecycle()

    val snackbarHostState = remember { SnackbarHostState() }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.onAppResumed()
        activity?.let { viewModel.checkForUpdatesIfStale(it) }
    }

    LaunchedEffect(toastEvent) {
        toastEvent?.let { ev ->
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(ev.message, duration = SnackbarDuration.Short)
            viewModel.clearToast(ev.id)
        }
    }

    val hasAnyOverlay = overlays.showFullPlayer || overlays.showLyricsSheet ||
        overlays.showQueueSheet || overlays.showQuickSearch ||
        overlays.contextTrack != null || overlays.addToPlaylistTrack != null ||
        overlays.showCreatePlaylistDialog

    BackHandler(enabled = hasAnyOverlay || canGoBack || currentRoute != VamusRoute.Home) {
        viewModel.navigateBack()
    }

    VamusTheme(themeConfig = userState.theme) {
        val colors = LocalVamusColors.current
        // Mini player 56 + nav 52 + 8 bottom margin (or nav + margin alone), above the system nav bar.
        val navInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        val bottomDockHeight = navInset + if (playback.currentTrack != null) 116.dp else 60.dp
        val bottomPadding = PaddingValues(bottom = bottomDockHeight)
        val toggleLike: (Track) -> Unit = { viewModel.toggleLike(it) }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.background)
        ) {
            // Optional Custom Wallpaper Layer with Blur & Dim Scrim
            if (userState.theme.wallpaperUri.isNotBlank()) {
                AsyncImage(
                    model = ImageRequest.Builder(LocalContext.current)
                        .data(userState.theme.wallpaperUri)
                        .crossfade(300)
                        .build(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .then(
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && userState.theme.wallpaperBlur > 0.5f) {
                                Modifier.blur(userState.theme.wallpaperBlur.dp)
                            } else Modifier
                        )
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(colors.background.copy(alpha = userState.theme.wallpaperDim))
                )
            } else {
                // .main-content: linear-gradient(180deg, rgba(30,30,30,0.8) 0%, var(--bg-color) 100%)
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(Color(0xFF1E1E1E).copy(alpha = 0.8f), colors.background)
                            )
                        )
                )
            }

            // Keeps each page's scroll position and UI state while it is off
            // screen, so Back lands where you left instead of at the top.
            val routeStates = rememberSaveableStateHolder()

            // Main Animated Route Content
            AnimatedContent(
                targetState = currentRoute,
                transitionSpec = {
                    // Short fade with a slight settle. The old page leaves
                    // quickly so two heavy pages overlap for as few frames as possible.
                    (fadeIn(animationSpec = tween(170, delayMillis = 30)) +
                        scaleIn(animationSpec = tween(200), initialScale = 0.985f))
                        .togetherWith(fadeOut(animationSpec = tween(90)))
                },
                label = "routeTransition",
                modifier = Modifier.fillMaxSize()
            ) { route ->
              routeStates.SaveableStateProvider(route.toString()) {
                when (route) {
                    VamusRoute.Home -> HomeScreen(
                        userState = userState,
                        playback = playback,
                        homeState = homeState,
                        downloadingIds = downloadingIds,
                        onNavigate = { viewModel.navigateTo(it) },
                        onPlayTrack = { t, ctx -> viewModel.audio.playTrack(t, contextTracks = ctx) },
                        onPlaySingle = { t, list -> viewModel.audio.playSingle(t, list) },
                        onTrackLongPress = { viewModel.openTrackContext(it) },
                        onToggleLike = toggleLike,
                        onSwipeToQueue = {
                            viewModel.audio.addToQueue(it)
                            viewModel.showToast("Added \"${it.title}\" to queue")
                        },
                        onOpenArtist = { id, name -> viewModel.openArtist(id, name) },
                        onRefreshRecs = { viewModel.loadHomeRecommendations(refresh = true) },
                        onGenreClick = { viewModel.searchGenre(it) },
                        onOpenQuickSearch = { viewModel.openQuickSearch() },
                        bottomPadding = bottomPadding
                    )

                    VamusRoute.Search -> SearchScreen(
                        searchState = searchState,
                        userState = userState,
                        playback = playback,
                        downloadingIds = downloadingIds,
                        onQueryChange = { viewModel.updateSearchQuery(it) },
                        onSearchSubmit = { viewModel.performSearch(it) },
                        onTabChange = { viewModel.setSearchTab(it) },
                        onPlayTrack = { t, list -> viewModel.audio.playSingle(t, list) },
                        onTrackLongPress = { viewModel.openTrackContext(it) },
                        onToggleLike = toggleLike,
                        onSwipeToQueue = {
                            viewModel.audio.addToQueue(it)
                            viewModel.showToast("Added \"${it.title}\" to queue")
                        },
                        onOpenArtist = { id, name -> viewModel.openArtist(id, name) },
                        onRemoveRecentSearch = { viewModel.userStore.removeRecentSearch(it) },
                        onClearRecentSearches = { viewModel.userStore.clearRecentSearches() },
                        bottomPadding = bottomPadding
                    )

                    VamusRoute.Library -> LibraryScreen(
                        userState = userState,
                        onNavigate = { viewModel.navigateTo(it) },
                        onCreatePlaylistClick = { viewModel.openCreatePlaylistDialog() },
                        bottomPadding = bottomPadding
                    )

                    VamusRoute.Liked -> TrackCollectionScreen(
                        title = "Liked Songs",
                        tracks = userState.likedSongs,
                        heroBackground = Brush.linearGradient(listOf(Color(0xFF1E3A8A), Color(0xFF1D4ED8))),
                        iconBackground = Brush.linearGradient(listOf(Color(0xFF1E3A8A), Color(0xFF3B82F6))),
                        icon = Icons.Rounded.Favorite,
                        emptyTitle = "No liked songs yet",
                        emptySubtitle = "Tap the heart on any song to save it here",
                        userState = userState,
                        playback = playback,
                        downloadingIds = downloadingIds,
                        onPlayTrack = { t, ctx -> viewModel.audio.playTrack(t, contextTracks = ctx) },
                        onPlayAll = { list, shuf -> viewModel.audio.playList(list, shuffle = shuf) },
                        onTrackLongPress = { viewModel.openTrackContext(it) },
                        onToggleLike = toggleLike,
                        onSwipeToQueue = {
                            viewModel.audio.addToQueue(it)
                            viewModel.showToast("Added \"${it.title}\" to queue")
                        },
                        onOpenArtist = { id, name -> viewModel.openArtist(id, name) },
                        bottomPadding = bottomPadding
                    )

                    VamusRoute.Downloads -> TrackCollectionScreen(
                        title = "Downloaded Songs",
                        tracks = userState.downloadedTracks,
                        heroBackground = Brush.linearGradient(listOf(Color(0xFF059669), Color(0xFF10B981))),
                        iconBackground = Brush.linearGradient(listOf(Color.White.copy(alpha = 0.18f), Color.White.copy(alpha = 0.18f))),
                        icon = Icons.Rounded.Download,
                        emptyTitle = "No downloaded songs yet",
                        emptySubtitle = "Downloaded songs will appear here",
                        onRemoveTrack = { viewModel.toggleDownload(it) },
                        userState = userState,
                        playback = playback,
                        downloadingIds = downloadingIds,
                        onPlayTrack = { t, ctx -> viewModel.audio.playTrack(t, contextTracks = ctx) },
                        onPlayAll = { list, shuf -> viewModel.audio.playList(list, shuffle = shuf) },
                        onTrackLongPress = { viewModel.openTrackContext(it) },
                        onToggleLike = toggleLike,
                        onSwipeToQueue = {
                            viewModel.audio.addToQueue(it)
                            viewModel.showToast("Added \"${it.title}\" to queue")
                        },
                        onOpenArtist = { id, name -> viewModel.openArtist(id, name) },
                        bottomPadding = bottomPadding
                    )

                    is VamusRoute.PlaylistDetail -> {
                        val pl = userState.playlists.firstOrNull { it.id == route.playlistId }
                        PlaylistDetailScreen(
                            playlist = pl,
                            userState = userState,
                            playback = playback,
                            downloadingIds = downloadingIds,
                            onBack = { viewModel.navigateBack() },
                            onPlayTrack = { t, ctx -> viewModel.audio.playTrack(t, contextTracks = ctx) },
                            onPlayAll = { list, shuf -> viewModel.audio.playList(list, shuffle = shuf) },
                            onRemoveTrack = { pid, tid -> viewModel.userStore.removeTrackFromPlaylist(pid, tid) },
                            onDeletePlaylist = { pid -> viewModel.userStore.deletePlaylist(pid) },
                            onUpdateCustomization = { pid, name, cover, banner, color ->
                                viewModel.userStore.updatePlaylistCustomization(pid, name, cover, banner, color)
                            },
                            onPickCoverImage = onPickPlaylistCover,
                            onPickBannerImage = onPickPlaylistBanner,
                            onTrackLongPress = { viewModel.openTrackContext(it) },
                            onToggleLike = toggleLike,
                            onSwipeToQueue = {
                                viewModel.audio.addToQueue(it)
                                viewModel.showToast("Added \"${it.title}\" to queue")
                            },
                            onOpenArtist = { id, name -> viewModel.openArtist(id, name) },
                            bottomPadding = bottomPadding
                        )
                    }

                    is VamusRoute.Artist -> ArtistScreen(
                        artistState = artistState,
                        userState = userState,
                        playback = playback,
                        downloadingIds = downloadingIds,
                        onBack = { viewModel.navigateBack() },
                        onPlayTrack = { t, ctx -> viewModel.audio.playTrack(t, contextTracks = ctx) },
                        onPlayAll = { list, shuf -> viewModel.audio.playList(list, shuffle = shuf) },
                        onToggleAllSongs = { viewModel.toggleArtistAllSongs() },
                        onOpenAlbum = { viewModel.openAlbum(it) },
                        onTrackLongPress = { viewModel.openTrackContext(it) },
                        onToggleLike = toggleLike,
                        onSwipeToQueue = {
                            viewModel.audio.addToQueue(it)
                            viewModel.showToast("Added \"${it.title}\" to queue")
                        },
                        bottomPadding = bottomPadding
                    )

                    is VamusRoute.Album -> AlbumScreen(
                        albumState = albumState,
                        userState = userState,
                        playback = playback,
                        downloadingIds = downloadingIds,
                        onBack = { viewModel.navigateBack() },
                        onOpenArtist = { id, name -> viewModel.openArtist(id, name) },
                        onPlayTrack = { t, ctx -> viewModel.audio.playTrack(t, contextTracks = ctx) },
                        onPlayAll = { list, shuf -> viewModel.audio.playList(list, shuffle = shuf) },
                        onTrackLongPress = { viewModel.openTrackContext(it) },
                        onToggleLike = toggleLike,
                        onSwipeToQueue = {
                            viewModel.audio.addToQueue(it)
                            viewModel.showToast("Added \"${it.title}\" to queue")
                        },
                        bottomPadding = bottomPadding
                    )

                    VamusRoute.Settings -> SettingsScreen(
                        userState = userState,
                        cloudSyncState = cloudSyncState,
                        cacheStats = cacheStats,
                        updateState = updateState,
                        debugLogs = debugLogs,
                        onBack = { viewModel.navigateBack() },
                        onUpdateTheme = { viewModel.userStore.updateTheme(it) },
                        onPickWallpaper = onPickWallpaper,
                        onSetAutoplay = { viewModel.setAutoplayEnabled(it) },
                        onSetCrossfade = { viewModel.setCrossfadeEnabled(it) },
                        onSetCrossfadeDuration = { viewModel.setCrossfadeDuration(it) },
                        onSetCrossfadeCurve = { viewModel.setCrossfadeCurve(it) },
                        onSetCrossfadeOnSkip = { viewModel.setCrossfadeOnSkip(it) },
                        onSaveServerUrl = { viewModel.updateServerUrl(it) },
                        onConnectCloudSync = { u, k, c -> viewModel.connectCloudSync(u, k, c) },
                        onImportPairing = { viewModel.importPairingString(it) },
                        onSyncCloudNow = { viewModel.syncCloudNow() },
                        onDisconnectCloudSync = { viewModel.disconnectCloudSync() },
                        onRefreshCacheStats = { viewModel.refreshCacheStats() },
                        onClearMetadataCache = { viewModel.clearMetadataCache() },
                        onClearAudioCache = { viewModel.clearAudioCache() },
                        onSetDevMode = { viewModel.setDevModeEnabled(it) },
                        onStartDebugPolling = { viewModel.startDebugLogPolling() },
                        onStopDebugPolling = { viewModel.stopDebugLogPolling() },
                        onClearDebugLogs = { viewModel.clearDebugLogs() },
                        onCheckUpdates = { activity?.let { viewModel.checkForUpdates(it, silent = false) } },
                        onExportBackup = onExportBackup,
                        onImportBackup = onImportBackup,
                        onClearAllData = {
                            viewModel.userStore.clearAllUserData()
                            viewModel.showToast("All local user data cleared")
                        },
                        onShowToast = { viewModel.showToast(it) },
                        bottomPadding = bottomPadding
                    )
                }
              }
            }

            // Conjoined Floating Mini-Player + Bottom Nav Dock
            BottomPlayerAndNavDock(
                currentRoute = currentRoute,
                playback = playback,
                progressFlow = viewModel.playbackProgress,
                isLiked = playback.currentTrack?.let { userState.likedIds.contains(it.id) } == true,
                onOpenFullPlayer = { viewModel.openFullPlayer() },
                onTogglePlayPause = { viewModel.audio.togglePlayPause() },
                onToggleLike = { playback.currentTrack?.let(toggleLike) },
                onNext = { viewModel.audio.playNext() },
                onPrevious = { viewModel.audio.playPrevious() },
                onNavigate = { target ->
                    val isTopTab = target == VamusRoute.Home || target == VamusRoute.Search ||
                        target == VamusRoute.Library || target == VamusRoute.Settings
                    viewModel.navigateTo(target, clearStack = isTopTab)
                },
                modifier = Modifier.align(Alignment.BottomCenter)
            )

            // Fullscreen Player Overlay
            AnimatedVisibility(
                visible = overlays.showFullPlayer && playback.currentTrack != null,
                enter = slideInVertically(animationSpec = tween(280)) { it } + fadeIn(tween(200)),
                exit = slideOutVertically(animationSpec = tween(240)) { it } + fadeOut(tween(180))
            ) {
                val cur = playback.currentTrack
                FullPlayerSheet(
                    playback = playback,
                    progressFlow = viewModel.playbackProgress,
                    isLiked = cur != null && userState.likedIds.contains(cur.id),
                    isDownloaded = cur != null && userState.downloadedIds.contains(cur.id),
                    isDownloading = cur != null && downloadingIds.contains(cur.id),
                    onDismiss = { viewModel.closeFullPlayer() },
                    onTogglePlayPause = { viewModel.audio.togglePlayPause() },
                    onNext = { viewModel.audio.playNext() },
                    onPrevious = { viewModel.audio.playPrevious() },
                    onSwipePrevious = { viewModel.audio.playPrevious(alwaysChangeTrack = true) },
                    onSeek = { viewModel.audio.seekTo(it) },
                    onToggleShuffle = { viewModel.audio.toggleShuffle() },
                    onCycleRepeat = { viewModel.audio.cycleRepeatMode() },
                    onToggleLike = { viewModel.toggleLike(it) },
                    onToggleDownload = { viewModel.toggleDownload(it) },
                    onOpenArtist = { id, name -> viewModel.openArtist(id, name) },
                    onOpenLyrics = { viewModel.openLyrics() },
                    onOpenQueue = { viewModel.openQueue() },
                    onAddToPlaylist = { viewModel.openAddToPlaylist(it) },
                    onShare = onShareTrack,
                    onOpenMore = { viewModel.openTrackContext(it) }
                )
            }

            // Lyrics, queue and quick search are full-screen layers, as in the web app.
            AnimatedVisibility(
                visible = overlays.showQueueSheet,
                enter = slideInVertically(tween(220)) { it / 40 } + fadeIn(tween(220)),
                exit = fadeOut(tween(150))
            ) {
                QueueOverlay(
                    playback = playback,
                    onDismiss = { viewModel.closeQueue() },
                    onPlayTrack = { viewModel.audio.playTrack(it) },
                    onMoveItem = { from, to -> viewModel.audio.moveQueueItem(from, to) },
                    onRemoveItem = { viewModel.audio.removeFromQueue(it) },
                    onClearQueue = { viewModel.audio.clearQueue() }
                )
            }

            AnimatedVisibility(
                visible = overlays.showLyricsSheet,
                enter = fadeIn(tween(200)),
                exit = fadeOut(tween(150))
            ) {
                LyricsOverlay(
                    lyrics = lyricsState,
                    progressFlow = viewModel.playbackProgress,
                    onSeek = { viewModel.audio.seekTo(it) },
                    onDismiss = { viewModel.closeLyrics() }
                )
            }

            AnimatedVisibility(
                visible = overlays.showQuickSearch,
                enter = slideInVertically(tween(220)) { it / 40 } + fadeIn(tween(220)),
                exit = fadeOut(tween(150))
            ) {
                QuickSearchOverlay(
                    onDismiss = { viewModel.closeQuickSearch() },
                    onSubmitQuery = { q ->
                        viewModel.closeQuickSearch()
                        viewModel.searchGenre(q)
                    }
                )
            }

            // .toast - dark pill above the player dock
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = bottomDockHeight + 12.dp, start = 24.dp, end = 24.dp)
            ) { data ->
                Text(
                    text = data.visuals.message,
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(Color(0xEB141419))
                        .border(1.dp, Color.White.copy(alpha = 0.15f), CircleShape)
                        .padding(horizontal = 22.dp, vertical = 12.dp)
                )
            }
        }

        // ---- Dialogs & drawers ----

        overlays.contextTrack?.let { track ->
            TrackContextMenu(
                track = track,
                isLiked = userState.likedIds.contains(track.id),
                isDownloaded = userState.downloadedIds.contains(track.id),
                isDownloading = downloadingIds.contains(track.id),
                onDismiss = { viewModel.closeTrackContext() },
                onPlay = { viewModel.audio.playTrack(track) },
                onAddToQueue = {
                    viewModel.audio.addToQueue(track)
                    viewModel.showToast("Added \"${track.title}\" to queue")
                },
                onToggleLike = { viewModel.toggleLike(track) },
                onAddToPlaylist = { viewModel.openAddToPlaylist(track) },
                onToggleDownload = { viewModel.toggleDownload(track) },
                onShare = { onShareTrack(track) },
                onGoToArtist = { viewModel.openArtist(track.artistId, track.artist) }
            )
        }

        overlays.addToPlaylistTrack?.let { track ->
            AddToPlaylistDialog(
                track = track,
                playlists = userState.playlists,
                onDismiss = { viewModel.closeAddToPlaylist() },
                onSelectPlaylist = { pl -> viewModel.addTrackToPlaylist(pl.id, track) },
                onCreateNew = { viewModel.openCreatePlaylistDialog(initialTrack = track) }
            )
        }

        if (overlays.showCreatePlaylistDialog) {
            CreatePlaylistDialog(
                onDismiss = { viewModel.closeCreatePlaylistDialog() },
                onCreate = { name -> viewModel.createPlaylist(name, overlays.pendingTrackForNewPlaylist) }
            )
        }

        updateState.info?.let { info ->
            UpdateSheetDialog(
                info = info,
                isDownloading = updateState.isDownloading,
                progressPercent = updateState.downloadPercent,
                error = updateState.error,
                onDismiss = { viewModel.dismissUpdateSheet() },
                onInstall = { activity?.let { viewModel.startUpdateDownload(it) } }
            )
        }

        overlays.resumePrompt?.let { prompt ->
            ResumeSheetDialog(
                resume = prompt,
                onDismiss = { viewModel.dismissResumePrompt() },
                onResume = { viewModel.acceptResumePrompt() }
            )
        }
    }
}
