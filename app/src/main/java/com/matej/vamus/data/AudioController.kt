package com.matej.vamus.data

import android.content.Context
import androidx.compose.runtime.Immutable
import com.matej.vamus.MediaPlaybackService
import com.matej.vamus.PlaybackBridge
import com.matej.vamus.PlaybackQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@Immutable
data class PlaybackUiState(
    val currentTrack: Track? = null,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val queue: List<Track> = emptyList(),
    val originalQueue: List<Track> = emptyList(),
    val history: List<Track> = emptyList(),
    val shuffle: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.NONE,
    val nextAutoTrack: Track? = null
)

@Immutable
data class PlaybackProgress(
    val positionMs: Long = 0L,
    val durationMs: Long = 0L
)

/**
 * The track native should start when the current one ends.
 *
 * Repeat One hands back the current track; Repeat All with an empty queue
 * returns null so native wraps around its own context. Pushing the radio pick
 * in those cases made the native advance ignore both repeat modes.
 */
internal fun nativeNextHint(s: PlaybackUiState): Track? = when {
    s.repeatMode == RepeatMode.ONE -> s.currentTrack
    s.queue.isNotEmpty() -> s.queue.first()
    s.repeatMode == RepeatMode.ALL && s.originalQueue.isNotEmpty() -> null
    else -> s.nextAutoTrack
}

class AudioController(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val api: VamusApiClient,
    private val userStore: UserStore,
    private val onToast: (String) -> Unit
) : PlaybackBridge.Listener {

    private val _state = MutableStateFlow(PlaybackUiState())
    val state: StateFlow<PlaybackUiState> = _state.asStateFlow()

    private val _progress = MutableStateFlow(PlaybackProgress())
    val progress: StateFlow<PlaybackProgress> = _progress.asStateFlow()

    private val playedSessionIds = LinkedHashSet<String>()
    private val playedTitles = LinkedHashSet<String>()
    private val playedFingerprints = LinkedHashSet<String>()
    private var radioJob: Job? = null
    // Autoplay station. Every radio pick used to seed the next fetch, so the
    // music random-walked away from what the user chose within a few songs.
    // Now one station is built from the last song the user actually picked
    // (the anchor, kept in PlaybackQueue so it outlives this controller) and
    // consumed in order; it is only re-seeded when it runs dry.
    private var radioStationSeedId: String? = null
    private val radioStation = ArrayDeque<Track>()
    private val radioPickIds = LinkedHashSet<String>()
    private var crossfadeTriggeredForId: String? = null
    private var precachedHintId: String? = null
    private var lastCloudPushMs: Long = 0L

    var onNowPlayingChanged: ((Track, Int, Boolean) -> Unit)? = null

    fun attachToBridge() {
        syncApiBaseUrl()
        syncCrossfadePrefs()
        val bridge = PlaybackBridge.getInstance() ?: return
        bridge.setListener(this)
        restoreFromNative(bridge)
    }

    fun detachFromBridge() {
        PlaybackBridge.getInstance()?.clearListener(this)
    }

    /**
     * Music keeps playing in the service after the Activity is finished (Back
     * on Android < 12, swiped from recents). Reopening the app built a fresh
     * controller with no track, so the mini player vanished while audio played
     * on. Rebuild the UI state from what native is actually playing.
     */
    private fun restoreFromNative(bridge: PlaybackBridge) {
        if (_state.value.currentTrack != null) return
        val svc = MediaPlaybackService.getInstance() ?: return
        if (!svc.hasPlayer()) return
        val pq = bridge.playbackQueue
        val cur = pq.currentTrack?.toModelTrack() ?: return
        _state.value = PlaybackUiState(
            currentTrack = cur,
            isPlaying = svc.isPlayingNow(),
            queue = pq.upcomingSnapshot().map { it.toModelTrack() },
            originalQueue = pq.contextSnapshot().map { it.toModelTrack() },
            history = pq.historySnapshot().map { it.toModelTrack() },
            shuffle = pq.isShuffle,
            repeatMode = RepeatMode.fromWire(pq.repeat)
        )
        _progress.value = PlaybackProgress(svc.currentPosition.toLong(), svc.duration.toLong())
        _state.value.history.forEach(::rememberPlayed)
        rememberPlayed(cur)
        prepareNextTrack()
    }

    fun syncApiBaseUrl() {
        PlaybackBridge.getInstance()?.setApiBaseUrl(api.baseUrl())
    }

    fun resolveStreamUrl(track: Track): String {
        return if (userStore.isDownloaded(track.id) || track.offlineUrl.isNotBlank()) {
            api.offlineAudioUrlFor(track.id)
        } else {
            api.streamUrlFor(track.id)
        }
    }

    private fun Track.toNativeTrack(): PlaybackQueue.Track = PlaybackQueue.Track(
        id,
        resolveStreamUrl(this),
        title,
        artist,
        artworkLarge
    )

    private fun PlaybackQueue.Track.toModelTrack(): Track {
        val s = _state.value
        val existing = (listOfNotNull(s.currentTrack, s.nextAutoTrack) + s.queue + s.originalQueue + s.history)
            .firstOrNull { it.id == trackId }
        return existing ?: Track(
            id = trackId,
            title = title.ifBlank { "Unknown Track" },
            artist = artist.ifBlank { "Unknown Artist" },
            thumbnail = thumbnail.ifBlank { "https://i.ytimg.com/vi/$trackId/hqdefault.jpg" }
        )
    }

    fun playTrack(
        track: Track,
        contextTracks: List<Track> = emptyList(),
        fromHistory: Boolean = false,
        isCrossfade: Boolean = false,
        seekToSec: Int = 0,
        quickFade: Boolean = false
    ) {
        val current = _state.value
        val newHistory = if (!fromHistory && current.currentTrack != null && current.currentTrack.id != track.id) {
            (current.history.filterNot { it.id == current.currentTrack.id } + current.currentTrack).takeLast(100)
        } else if (fromHistory) {
            current.history.filterNot { it.id == track.id }
        } else {
            current.history
        }

        val (newQueue, newOriginal) = if (contextTracks.isNotEmpty()) {
            val dedupContext = contextTracks.distinctBy { it.id }
            val idx = dedupContext.indexOfFirst { it.id == track.id }
            val upcoming = if (idx >= 0) dedupContext.drop(idx + 1) else dedupContext.filterNot { it.id == track.id }
            val finalUpcoming = if (current.shuffle) upcoming.shuffled() else upcoming
            finalUpcoming to dedupContext
        } else {
            val updatedQueue = if (fromHistory && current.currentTrack != null && current.currentTrack.id != track.id) {
                listOf(current.currentTrack) + current.queue.filterNot { it.id == track.id || it.id == current.currentTrack.id }
            } else {
                current.queue.filterNot { it.id == track.id }
            }
            val updatedOrig = if (current.originalQueue.isEmpty()) listOf(track) else current.originalQueue
            updatedQueue to updatedOrig
        }

        rememberPlayed(track)
        crossfadeTriggeredForId = null

        val startPosMs = (seekToSec.coerceAtLeast(0)) * 1000L
        val durationHintMs = if (track.durationSec > 0) track.durationSec * 1000L else 0L
        _progress.value = PlaybackProgress(positionMs = startPosMs, durationMs = durationHintMs)
        _state.update {
            it.copy(
                currentTrack = track,
                isPlaying = true,
                isBuffering = true,
                queue = newQueue,
                originalQueue = newOriginal,
                history = newHistory,
                nextAutoTrack = null
            )
        }

        userStore.recordRecentlyPlayed(track)

        val settings = userStore.state.value.settings
        val fadeMs = if (quickFade) minOf(settings.crossfadeDurationSec * 1000, MediaPlaybackService.MAX_SKIP_FADE_MS)
            else settings.crossfadeDurationSec * 1000
        val bridge = PlaybackBridge.getInstance()
        val nativeTrack = track.toNativeTrack()
        bridge?.updateMetadata(track.title, track.artist, track.artworkLarge, durationHintMs)
        bridge?.publishPlaybackState(true, startPosMs, durationHintMs)
        bridge?.playUri(
            nativeTrack.streamUrl,
            track.id,
            nativeTrack,
            fromHistory,
            isCrossfade && settings.crossfadeEnabled && startPosMs <= 0L,
            fadeMs,
            startPosMs
        )
        // Anything that isn't an autoplay pick is a song the user chose, and
        // anchors the next autoplay station.
        if (track.id !in radioPickIds) bridge?.playbackQueue?.setRadioAnchor(nativeTrack)

        syncBridgeQueue()
        prepareNextTrack()
        onNowPlayingChanged?.invoke(track, seekToSec, true)
    }

    /**
     * A song tapped in a list that isn't an album or playlist (search results,
     * Recently Played). Queueing the rest of such a list made "autoplay" run
     * through old plays, or ten covers of the same song, before the radio ever
     * got a turn. With autoplay off the list is still better than silence.
     */
    fun playSingle(track: Track, list: List<Track>) {
        val autoplay = userStore.state.value.settings.autoplayEnabled
        playTrack(track, contextTracks = if (autoplay) listOf(track) else list)
    }

    fun playList(tracks: List<Track>, startIndex: Int = 0, shuffle: Boolean = false) {
        if (tracks.isEmpty()) return
        val ordered = if (shuffle) tracks.shuffled() else tracks
        val safeIdx = startIndex.coerceIn(0, ordered.lastIndex)
        _state.update { it.copy(shuffle = shuffle) }
        playTrack(ordered[safeIdx], contextTracks = ordered)
    }

    fun togglePlayPause() {
        val current = _state.value.currentTrack ?: return
        val svc = MediaPlaybackService.getInstance()
        val prog = _progress.value
        // No live player (service gone, or a stall released it): resuming would
        // be a silent no-op behind a Pause icon, so restart the stream at the playhead.
        if (svc == null || (!_state.value.isPlaying && !svc.hasPlayer())) {
            playTrack(current, seekToSec = (prog.positionMs / 1000L).toInt())
            return
        }
        val bridge = PlaybackBridge.getInstance()
        if (_state.value.isPlaying) {
            svc.pausePlayback()
            _state.update { it.copy(isPlaying = false, isBuffering = false) }
            bridge?.publishPlaybackState(false, prog.positionMs, prog.durationMs)
            onNowPlayingChanged?.invoke(current, (prog.positionMs / 1000L).toInt(), false)
        } else {
            svc.resumePlayback()
            _state.update { it.copy(isPlaying = true) }
            bridge?.publishPlaybackState(true, prog.positionMs, prog.durationMs)
            onNowPlayingChanged?.invoke(current, (prog.positionMs / 1000L).toInt(), true)
        }
    }

    fun seekTo(positionMs: Long) {
        val clamped = positionMs.coerceAtLeast(0L)
        _progress.update { it.copy(positionMs = clamped) }
        MediaPlaybackService.getInstance()?.seekTo(clamped.toInt())
        PlaybackBridge.getInstance()?.publishPlaybackState(
            _state.value.isPlaying,
            clamped,
            _progress.value.durationMs
        )
    }

    fun playNext(isCrossfade: Boolean = false, manual: Boolean = true) {
        val s = _state.value
        val cur = s.currentTrack
        val settings = userStore.state.value.settings
        val quickFade = manual && !isCrossfade && settings.crossfadeEnabled && settings.crossfadeOnSkip
        @Suppress("NAME_SHADOWING")
        val isCrossfade = isCrossfade || quickFade

        if (s.repeatMode == RepeatMode.ONE && cur != null && !manual && !isCrossfade) {
            seekTo(0)
            MediaPlaybackService.getInstance()?.resumePlayback()
            return
        }

        if (s.queue.isNotEmpty()) {
            val next = s.queue.first()
            playTrack(next, isCrossfade = isCrossfade, quickFade = quickFade)
            return
        }

        if (s.repeatMode == RepeatMode.ALL && s.originalQueue.isNotEmpty()) {
            val list = if (s.shuffle) s.originalQueue.shuffled() else s.originalQueue
            playTrack(list.first(), contextTracks = list, isCrossfade = isCrossfade, quickFade = quickFade)
            return
        }

        val autoplay = userStore.state.value.settings.autoplayEnabled
        if (autoplay) {
            s.nextAutoTrack?.let { auto ->
                playTrack(auto, isCrossfade = isCrossfade, quickFade = quickFade)
                return
            }
            if (cur != null) {
                scope.launch {
                    val fetched = fetchNextRadioTrack(cur)
                    // Tapped again, or picked another song, while this loaded.
                    if (_state.value.currentTrack?.id != cur.id) return@launch
                    if (fetched != null) {
                        playTrack(fetched, isCrossfade = isCrossfade, quickFade = quickFade)
                    } else {
                        onToast("No more tracks in queue")
                    }
                }
                return
            }
        }
        onToast("End of queue")
    }

    /** [alwaysChangeTrack]: the cover swipe must land on the previous song, never just rewind. */
    fun playPrevious(alwaysChangeTrack: Boolean = false) {
        val s = _state.value
        if (!alwaysChangeTrack && _progress.value.positionMs > 3000L) {
            seekTo(0L)
            return
        }
        val prev = s.history.lastOrNull()
        if (prev != null) {
            playTrack(prev, fromHistory = true)
        } else {
            seekTo(0L)
        }
    }

    fun toggleShuffle() {
        _state.update { s ->
            val nextShuffle = !s.shuffle
            val newQueue = if (nextShuffle) {
                s.queue.shuffled()
            } else if (s.originalQueue.isNotEmpty() && s.currentTrack != null) {
                val idx = s.originalQueue.indexOfFirst { it.id == s.currentTrack.id }
                if (idx >= 0) s.originalQueue.drop(idx + 1) else s.queue
            } else {
                s.queue
            }
            s.copy(shuffle = nextShuffle, queue = newQueue)
        }
        syncBridgeQueue()
        prepareNextTrack()
    }

    fun cycleRepeatMode() {
        _state.update { it.copy(repeatMode = it.repeatMode.next()) }
        syncBridgeQueue()
        prepareNextTrack()
    }

    fun addToQueue(track: Track) {
        _state.update { s ->
            if (s.queue.any { it.id == track.id }) s else s.copy(queue = s.queue + track)
        }
        syncBridgeQueue()
        prepareNextTrack()
    }

    fun removeFromQueue(trackId: String) {
        _state.update { s -> s.copy(queue = s.queue.filterNot { it.id == trackId }) }
        syncBridgeQueue()
        prepareNextTrack()
    }

    fun moveQueueItem(fromIndex: Int, toIndex: Int) {
        _state.update { s ->
            if (fromIndex !in s.queue.indices || toIndex !in s.queue.indices || fromIndex == toIndex) return@update s
            val mutable = s.queue.toMutableList()
            val item = mutable.removeAt(fromIndex)
            mutable.add(toIndex, item)
            s.copy(queue = mutable)
        }
        syncBridgeQueue()
        prepareNextTrack()
    }

    fun clearQueue() {
        _state.update { it.copy(queue = emptyList(), nextAutoTrack = null) }
        syncBridgeQueue()
        prepareNextTrack()
    }

    fun syncSettingsToBridge() {
        syncCrossfadePrefs()
        if (!userStore.state.value.settings.autoplayEnabled) {
            // Switched off mid-song: the pick already lined up must not play.
            radioJob?.cancel()
            _state.update { it.copy(nextAutoTrack = null) }
        }
        syncBridgeQueue()
        prepareNextTrack()
    }

    private fun syncCrossfadePrefs() {
        val st = userStore.state.value.settings
        MediaPlaybackService.setCrossfadePrefs(
            st.crossfadeEnabled,
            st.crossfadeDurationSec * 1000,
            st.crossfadeCurve.wire,
            st.crossfadeOnSkip
        )
    }

    private fun syncBridgeQueue() {
        val s = _state.value
        val pq = PlaybackBridge.getInstance()?.playbackQueue ?: return
        val autoplay = userStore.state.value.settings.autoplayEnabled
        pq.setContext(
            s.queue.map { it.toNativeTrack() },
            s.originalQueue.map { it.toNativeTrack() },
            s.currentTrack?.id,
            s.repeatMode.wireValue,
            s.shuffle,
            autoplay
        )
        pq.setPendingNext(nativeNextHint(s)?.toNativeTrack())
    }

    private fun prepareNextTrack() {
        val s = _state.value
        val cur = s.currentTrack ?: return
        val prefetchIds = s.queue
            .take(2)
            .filter { !userStore.isDownloaded(it.id) && it.offlineUrl.isBlank() }
            .map { it.id }
        if (prefetchIds.isNotEmpty()) {
            scope.launch(Dispatchers.IO) {
                // Let the song that was just tapped resolve alone first: sharing
                // the phone with two prefetches doubled its start time.
                delay(1500)
                api.prefetchTracks(prefetchIds)
            }
        }
        if (s.queue.isNotEmpty()) return
        // Repeat All wraps to the start of the list; a radio pick would never play.
        if (s.repeatMode == RepeatMode.ALL && s.originalQueue.isNotEmpty()) return

        if (!userStore.state.value.settings.autoplayEnabled) return
        // Keep an autoplay pick that is already lined up (and pre-cached).
        if (s.nextAutoTrack != null) return
        radioJob?.cancel()
        radioJob = scope.launch {
            val picked = fetchNextRadioTrack(cur)
            if (picked != null && _state.value.currentTrack?.id == cur.id) {
                _state.update { it.copy(nextAutoTrack = picked) }
                syncBridgeQueue()
                if (!userStore.isDownloaded(picked.id)) {
                    api.prefetchTrack(picked.id)
                }
            }
        }
    }

    /** Pull the head of the next song to disk once the current one is safely under way. */
    private fun precacheNextIfDue(s: PlaybackUiState, positionMs: Long) {
        if (positionMs < 6_000L) return
        val next = nativeNextHint(s) ?: return
        if (next.id == s.currentTrack?.id || next.id == precachedHintId) return
        precachedHintId = next.id
        val url = resolveStreamUrl(next)
        MediaPlaybackService.precacheHead(appContext, url)
    }

    private suspend fun fetchNextRadioTrack(seed: Track): Track? {
        val queue = PlaybackBridge.getInstance()?.playbackQueue
        val anchor = queue?.radioAnchor?.toModelTrack() ?: seed
        if (radioStationSeedId != anchor.id) {
            refillStation(anchor)
        }
        pickFromStation(seed)?.let { return it }
        // Station used up: start a new one from the song playing now, which is
        // still in the same neighbourhood as the original pick.
        if (seed.id != radioStationSeedId) {
            queue?.setRadioAnchor(seed.toNativeTrack())
            refillStation(seed)
            pickFromStation(seed)?.let { return it }
        }
        return null
    }

    private suspend fun refillStation(seed: Track) {
        val fetched = api.getRadio(
            seed = seed,
            excludeIds = playedSessionIds,
            excludeTitles = playedTitles
        )
        radioStationSeedId = seed.id
        radioStation.clear()
        radioStation.addAll(fetched)
    }

    /**
     * Next station song that isn't junk and hasn't been heard recently.
     * Songs already played this session are never repeated. The last few from
     * before a restart wait until nothing else is left; skipping the whole
     * saved list threw out the closest matches of artists played often.
     */
    private fun pickFromStation(seed: Track): Track? {
        val recent = userStore.state.value.recentlyPlayed.take(20)
        val recentIds = recent.mapTo(HashSet()) { it.id }
        val recentPrints = recent.mapTo(HashSet()) { getSongFingerprint(it) }
        val usable = radioStation.filter { cand ->
            cand.id != seed.id &&
                cand.id !in playedSessionIds &&
                getSongFingerprint(cand) !in playedFingerprints &&
                !cand.isLikelyAiMusic() &&
                // Same bounds as the server: no skits, no hour-long mixes.
                (cand.durationSec <= 0 || cand.durationSec in 60..900)
        }
        val pick = usable.firstOrNull { it.id !in recentIds && getSongFingerprint(it) !in recentPrints }
            ?: usable.firstOrNull()
            ?: return null
        radioStation.remove(pick)
        radioPickIds.add(pick.id)
        while (radioPickIds.size > 200) radioPickIds.remove(radioPickIds.first())
        return pick
    }

    private fun rememberPlayed(track: Track) {
        playedSessionIds.add(track.id)
        playedTitles.add(normalizeSongTitle(track.title).ifBlank { track.title })
        playedFingerprints.add(getSongFingerprint(track))
        while (playedSessionIds.size > 60) {
            playedSessionIds.remove(playedSessionIds.first())
        }
        while (playedTitles.size > 60) {
            playedTitles.remove(playedTitles.first())
        }
        while (playedFingerprints.size > 60) {
            playedFingerprints.remove(playedFingerprints.first())
        }
    }

    // ---- PlaybackBridge.Listener callbacks (invoked on Main thread) ----

    override fun onNativeAdvanced(track: PlaybackQueue.Track?) {
        if (track == null) return
        val model = track.toModelTrack()
        val prev = _state.value.currentTrack
        rememberPlayed(model)
        crossfadeTriggeredForId = null
        val durHint = if (model.durationSec > 0) model.durationSec * 1000L else 0L
        _progress.value = PlaybackProgress(0L, durHint)
        _state.update { s ->
            val newHist = if (prev != null && prev.id != model.id) {
                (s.history.filterNot { it.id == prev.id } + prev).takeLast(100)
            } else s.history
            s.copy(
                currentTrack = model,
                isPlaying = true,
                isBuffering = true,
                queue = s.queue.filterNot { it.id == model.id },
                history = newHist,
                nextAutoTrack = null
            )
        }
        userStore.recordRecentlyPlayed(model)
        syncBridgeQueue()
        prepareNextTrack()
        onNowPlayingChanged?.invoke(model, 0, true)
    }

    override fun onNativeWentBack(track: PlaybackQueue.Track?) {
        if (track == null) return
        val model = track.toModelTrack()
        val prev = _state.value.currentTrack
        crossfadeTriggeredForId = null
        val durHint = if (model.durationSec > 0) model.durationSec * 1000L else 0L
        _progress.value = PlaybackProgress(0L, durHint)
        _state.update { s ->
            val newQueue = if (prev != null && prev.id != model.id) {
                listOf(prev) + s.queue.filterNot { it.id == prev.id || it.id == model.id }
            } else s.queue
            s.copy(
                currentTrack = model,
                isPlaying = true,
                isBuffering = true,
                queue = newQueue,
                history = s.history.filterNot { it.id == model.id },
                nextAutoTrack = null
            )
        }
        syncBridgeQueue()
        prepareNextTrack()
    }

    override fun onNativePlaybackToggled(isPlaying: Boolean) {
        _state.update { it.copy(isPlaying = isPlaying, isBuffering = if (!isPlaying) false else it.isBuffering) }
        _state.value.currentTrack?.let { cur ->
            onNowPlayingChanged?.invoke(cur, (_progress.value.positionMs / 1000L).toInt(), isPlaying)
        }
    }

    override fun onPlaybackFinished() {
        _state.update { it.copy(isPlaying = false, isBuffering = false) }
    }

    override fun onPlaybackStalled() {
        _state.update { it.copy(isPlaying = false, isBuffering = false) }
        onToast("Playback stalled — tap Play to retry")
    }

    override fun onPlaybackTick(positionMs: Long, durationMs: Long, isPlaying: Boolean, isBuffering: Boolean) {
        val nextDur = if (durationMs > 0) durationMs else _progress.value.durationMs
        _progress.value = PlaybackProgress(positionMs = positionMs, durationMs = nextDur)

        val curState = _state.value
        if (curState.isPlaying != isPlaying || curState.isBuffering != isBuffering) {
            _state.update { s ->
                s.copy(isPlaying = isPlaying, isBuffering = isBuffering)
            }
        }

        val cur = curState.currentTrack ?: return
        if (isPlaying && !isBuffering) precacheNextIfDue(curState, positionMs)
        val settings = userStore.state.value.settings
        if (
            isPlaying &&
            settings.crossfadeEnabled &&
            curState.repeatMode != RepeatMode.ONE &&
            nextDur > 12_000L &&
            crossfadeTriggeredForId != cur.id
        ) {
            val remainingMs = nextDur - positionMs
            val triggerMs = settings.crossfadeDurationSec * 1000L
            val hasNext = curState.queue.isNotEmpty() || curState.nextAutoTrack != null ||
                (curState.repeatMode == RepeatMode.ALL && curState.originalQueue.isNotEmpty())
            if (remainingMs in 600L..triggerMs && hasNext) {
                crossfadeTriggeredForId = cur.id
                playNext(isCrossfade = true, manual = false)
            }
        }

        val now = System.currentTimeMillis()
        if (isPlaying && now - lastCloudPushMs > 20_000L) {
            lastCloudPushMs = now
            onNowPlayingChanged?.invoke(cur, (positionMs / 1000L).toInt(), true)
        }
    }
}
