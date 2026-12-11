package com.matej.vamus.ui.screens

import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.matej.vamus.data.*
import com.matej.vamus.ui.components.ArtworkImage
import com.matej.vamus.ui.components.VamusSpinner
import com.matej.vamus.ui.theme.LocalVamusColors
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.math.absoluteValue
import kotlin.math.roundToInt

private val PlayerBase = Color(0xFF09090B)

/** Mobile fullscreen player (.mobile-player-overlay in the original). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FullPlayerSheet(
    playback: PlaybackUiState,
    progressFlow: StateFlow<PlaybackProgress>,
    isLiked: Boolean,
    isDownloaded: Boolean,
    isDownloading: Boolean,
    onDismiss: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onSwipePrevious: () -> Unit,
    onSeek: (Long) -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    onToggleLike: (Track) -> Unit,
    onToggleDownload: (Track) -> Unit,
    onOpenArtist: (String, String) -> Unit,
    onOpenLyrics: () -> Unit,
    onOpenQueue: () -> Unit,
    onAddToPlaylist: (Track) -> Unit,
    onShare: (Track) -> Unit,
    onOpenMore: (Track) -> Unit
) {
    val track = playback.currentTrack ?: return
    val colors = LocalVamusColors.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    val dismissOffsetY = remember { Animatable(0f) }
    var lastDragDelta by remember { mutableFloatStateOf(0f) }
    var screenHeightPx by remember { mutableFloatStateOf(2000f) }

    val prevTrack = playback.history.lastOrNull()
    val nextTrack = playback.queue.firstOrNull() ?: playback.nextAutoTrack

    val pages = remember(track.id, prevTrack?.id, nextTrack?.id) {
        buildList {
            if (prevTrack != null) add("prev" to prevTrack)
            add("cur" to track)
            if (nextTrack != null) add("next" to nextTrack)
        }
    }
    val curPageIdx = remember(pages) { pages.indexOfFirst { it.first == "cur" }.coerceAtLeast(0) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { if (it.height > 0) screenHeightPx = it.height.toFloat() }
            .offset { IntOffset(0, dismissOffsetY.value.roundToInt()) }
            .background(PlayerBase)
            .pointerInput(Unit) {
                detectVerticalDragGestures(
                    onDragEnd = {
                        if (dismissOffsetY.value > 200f || lastDragDelta > 32f) {
                            lastDragDelta = 0f
                            scope.launch {
                                dismissOffsetY.animateTo(screenHeightPx, tween(200))
                                onDismiss()
                            }
                        } else {
                            lastDragDelta = 0f
                            scope.launch { dismissOffsetY.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow)) }
                        }
                    },
                    onDragCancel = {
                        lastDragDelta = 0f
                        scope.launch { dismissOffsetY.animateTo(0f) }
                    },
                    onVerticalDrag = { _, dragAmount ->
                        lastDragDelta = dragAmount
                        val next = (dismissOffsetY.value + dragAmount).coerceAtLeast(0f)
                        scope.launch { dismissOffsetY.snapTo(next) }
                    }
                )
            }
    ) {
        // .mobile-player-bg-image: blurred, darkened cover art
        if (track.thumbnail.isNotBlank()) {
            AsyncImage(
                model = ImageRequest.Builder(LocalContext.current).data(track.thumbnail).crossfade(400).build(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = 1.15f
                        scaleY = 1.15f
                        alpha = 0.45f
                    }
                    .then(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Modifier.blur(36.dp) else Modifier)
            )
        }
        // .mobile-player-bg-gradient
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Brush.radialGradient(listOf(Color.Black.copy(alpha = 0.15f), PlayerBase.copy(alpha = 0.75f))))
                .background(Brush.verticalGradient(listOf(PlayerBase.copy(alpha = 0.45f), PlayerBase.copy(alpha = 0.9f))))
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            // .mobile-player-header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                PlayerIconButton(Icons.Rounded.KeyboardArrowDown, "Close player", size = 36.dp, iconSize = 30.dp, onClick = onDismiss)
                Text(
                    "NOW PLAYING",
                    fontSize = 12.8.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp,
                    color = colors.textSecondary
                )
                PlayerIconButton(Icons.Rounded.MoreHoriz, "More options", size = 36.dp, iconSize = 24.dp) { onOpenMore(track) }
            }

            // .mobile-player-content
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically)
            ) {
                key(track.id, prevTrack?.id, nextTrack?.id) {
                    val pagerState = rememberPagerState(initialPage = curPageIdx, pageCount = { pages.size })

                    LaunchedEffect(pagerState.settledPage) {
                        when (pages.getOrNull(pagerState.settledPage)?.first) {
                            "next" -> {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onNext()
                            }
                            "prev" -> {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                // Plain Previous only rewinds past 3 s, which left the
                                // pager parked on the previous cover while this song restarted.
                                onSwipePrevious()
                            }
                        }
                    }

                    HorizontalPager(
                        state = pagerState,
                        pageSpacing = 32.dp,
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .widthIn(max = 340.dp)
                            .aspectRatio(1f, matchHeightConstraintsFirst = true)
                    ) { page ->
                        val displayTrack = pages[page].second
                        val pageOffset = ((pagerState.currentPage - page) + pagerState.currentPageOffsetFraction)
                            .absoluteValue.coerceIn(0f, 1f)
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    // .slide-prev / .slide-next: scale(0.88), opacity 0.5
                                    val s = 1f - 0.12f * pageOffset
                                    scaleX = s
                                    scaleY = s
                                    alpha = 1f - 0.5f * pageOffset
                                }
                                .shadow(20.dp, RoundedCornerShape(12.dp))
                        ) {
                            ArtworkImage(
                                primaryUrl = displayTrack.artworkLarge,
                                fallbackUrl = displayTrack.thumbnail,
                                contentDescription = displayTrack.title,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                }

                // .mobile-player-info
                Row(
                    modifier = Modifier
                        .widthIn(max = 340.dp)
                        .fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = track.title,
                            fontSize = 21.sp,
                            lineHeight = 26.sp,
                            fontWeight = FontWeight.Bold,
                            color = colors.textPrimary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = track.artist,
                            fontSize = 14.4.sp,
                            color = colors.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.clickable {
                                onDismiss()
                                onOpenArtist(track.artistId, track.artist)
                            }
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    PlayerIconButton(
                        icon = if (isLiked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                        contentDescription = if (isLiked) "Unlike" else "Like",
                        tint = if (isLiked) colors.primary else colors.textMuted,
                        iconSize = 24.dp
                    ) {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onToggleLike(track)
                    }
                }

                PlayerScrubber(
                    trackId = track.id,
                    progressFlow = progressFlow,
                    onSeek = onSeek,
                    modifier = Modifier
                        .widthIn(max = 340.dp)
                        .fillMaxWidth()
                )

                // .mobile-player-controls
                Row(
                    modifier = Modifier.widthIn(max = 340.dp),
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    PlayerIconButton(
                        Icons.Rounded.Shuffle, "Shuffle",
                        tint = if (playback.shuffle) colors.primary else colors.textSecondary,
                        iconSize = 24.dp,
                        onClick = onToggleShuffle
                    )
                    PlayerIconButton(Icons.Rounded.SkipPrevious, "Previous", iconSize = 34.dp, onClick = onPrevious)
                    Box(
                        modifier = Modifier
                            .size(72.dp)
                            .shadow(8.dp, CircleShape)
                            .clip(CircleShape)
                            .background(Color.White)
                            .clickable(onClick = onTogglePlayPause),
                        contentAlignment = Alignment.Center
                    ) {
                        if (playback.isBuffering) {
                            CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 3.dp, color = Color(0xFF121212))
                        } else {
                            Icon(
                                imageVector = if (playback.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = if (playback.isPlaying) "Pause" else "Play",
                                tint = Color(0xFF121212),
                                modifier = Modifier.size(38.dp)
                            )
                        }
                    }
                    PlayerIconButton(Icons.Rounded.SkipNext, "Next", iconSize = 34.dp, onClick = onNext)
                    PlayerIconButton(
                        if (playback.repeatMode == RepeatMode.ONE) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat,
                        "Repeat",
                        tint = if (playback.repeatMode != RepeatMode.NONE) colors.primary else colors.textSecondary,
                        iconSize = 24.dp,
                        onClick = onCycleRepeat
                    )
                }

                // .mobile-player-footer
                Row(
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    PlayerIconButton(
                        Icons.AutoMirrored.Rounded.QueueMusic, "Queue",
                        size = 36.dp,
                        tint = if (playback.queue.isNotEmpty()) colors.primary else colors.textSecondary,
                        onClick = onOpenQueue
                    )
                    if (isDownloading) {
                        Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                            VamusSpinner(size = 20.dp, strokeWidth = 2.dp)
                        }
                    } else {
                        PlayerIconButton(
                            if (isDownloaded) Icons.Rounded.DownloadDone else Icons.Rounded.Download,
                            if (isDownloaded) "Remove download" else "Download",
                            size = 36.dp,
                            tint = if (isDownloaded) colors.primary else colors.textSecondary
                        ) { onToggleDownload(track) }
                    }
                    PlayerIconButton(Icons.AutoMirrored.Rounded.PlaylistAdd, "Add to playlist", size = 36.dp) { onAddToPlaylist(track) }
                    PlayerIconButton(Icons.Rounded.Share, "Share", size = 36.dp) { onShare(track) }
                    PlayerIconButton(Icons.Rounded.Mic, "Lyrics", size = 36.dp, onClick = onOpenLyrics)
                }
            }
        }
    }
}

/** .btn-icon — bare glyph, secondary text colour by default. */
@Composable
private fun PlayerIconButton(
    icon: ImageVector,
    contentDescription: String,
    size: Dp = 44.dp,
    iconSize: Dp = 24.dp,
    tint: Color = LocalVamusColors.current.textSecondary,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription = contentDescription, tint = tint, modifier = Modifier.size(iconSize))
    }
}

/** .progress-track: thin bar that thickens and shows a thumb while scrubbing. */
@Composable
private fun PlayerScrubber(
    trackId: String,
    progressFlow: StateFlow<PlaybackProgress>,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalVamusColors.current
    val density = LocalDensity.current
    val progressState by progressFlow.collectAsStateWithLifecycle()
    var isScrubbing by remember(trackId) { mutableStateOf(false) }
    var scrubFraction by remember(trackId) { mutableFloatStateOf(0f) }
    var widthPx by remember { mutableIntStateOf(1) }

    val durationMs = progressState.durationMs.coerceAtLeast(1000L)
    val currentDuration by rememberUpdatedState(durationMs)
    val playedFraction = (progressState.positionMs.toFloat() / durationMs).coerceIn(0f, 1f)
    val fraction = if (isScrubbing) scrubFraction else playedFraction
    val displayPosMs = (fraction * durationMs).toLong()

    Column(modifier = modifier) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(24.dp)
                .onSizeChanged { widthPx = it.width.coerceAtLeast(1) }
                .pointerInput(trackId) {
                    detectTapGestures { pos ->
                        onSeek(((pos.x / size.width).coerceIn(0f, 1f) * currentDuration).toLong())
                    }
                }
                .pointerInput(trackId) {
                    detectHorizontalDragGestures(
                        onDragStart = { pos ->
                            isScrubbing = true
                            scrubFraction = (pos.x / size.width).coerceIn(0f, 1f)
                        },
                        onHorizontalDrag = { change, _ ->
                            change.consume()
                            scrubFraction = (change.position.x / size.width).coerceIn(0f, 1f)
                        },
                        onDragEnd = {
                            onSeek((scrubFraction * currentDuration).toLong())
                            isScrubbing = false
                        },
                        onDragCancel = { isScrubbing = false }
                    )
                },
            contentAlignment = Alignment.CenterStart
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(if (isScrubbing) 6.dp else 4.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(colors.glassBorder)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(fraction)
                        .background(if (isScrubbing) Color.White else colors.primary)
                )
            }
            if (isScrubbing) {
                val thumbPx = with(density) { 12.dp.roundToPx() }
                Box(
                    modifier = Modifier
                        .offset { IntOffset((fraction * widthPx).roundToInt() - thumbPx / 2, 0) }
                        .size(12.dp)
                        .shadow(2.dp, CircleShape)
                        .clip(CircleShape)
                        .background(Color.White)
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(formatDurationMs(displayPosMs), fontSize = 11.5.sp, color = colors.textSecondary)
            Text(formatDurationMs(progressState.durationMs), fontSize = 11.5.sp, color = colors.textSecondary)
        }
    }
}
