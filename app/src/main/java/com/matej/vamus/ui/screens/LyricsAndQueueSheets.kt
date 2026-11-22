package com.matej.vamus.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.matej.vamus.data.*
import com.matej.vamus.ui.components.ArtworkImage
import com.matej.vamus.ui.components.EmptyState
import com.matej.vamus.ui.components.VamusSpinner
import com.matej.vamus.ui.theme.LocalVamusColors
import kotlinx.coroutines.flow.StateFlow

/** .lyrics-overlay — near-black full screen, centred lines, tap outside to close. */
@Composable
fun LyricsOverlay(
    lyrics: LyricsData?,
    progressFlow: StateFlow<PlaybackProgress>,
    onSeek: (Long) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = LocalVamusColors.current
    val progressState by progressFlow.collectAsStateWithLifecycle()
    val positionMs = progressState.positionMs

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.92f))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss)
            .statusBarsPadding()
            .navigationBarsPadding(),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(16.dp)
                .size(44.dp)
                .clip(CircleShape)
                .clickable(onClick = onDismiss),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Rounded.Close, contentDescription = "Close lyrics", tint = colors.textSecondary, modifier = Modifier.size(22.dp))
        }

        // .lyrics-container — 70% height, faded at top and bottom
        Box(
            modifier = Modifier
                .widthIn(max = 600.dp)
                .fillMaxWidth()
                .fillMaxHeight(0.7f)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { }
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                .drawWithContent {
                    drawContent()
                    drawRect(
                        brush = Brush.verticalGradient(
                            0f to Color.Transparent,
                            0.15f to Color.Black,
                            0.85f to Color.Black,
                            1f to Color.Transparent
                        ),
                        blendMode = BlendMode.DstIn
                    )
                },
            contentAlignment = Alignment.Center
        ) {
            when {
                lyrics == null || lyrics.isLoading -> VamusSpinner()
                lyrics.synced.isNotEmpty() -> {
                    val activeIndex = remember(lyrics.synced, positionMs) {
                        var idx = -1
                        for (i in lyrics.synced.indices) {
                            if (lyrics.synced[i].timeMs <= positionMs + 250L) idx = i else break
                        }
                        idx
                    }
                    val listState = rememberLazyListState()
                    var lastUserScrollMs by remember { mutableLongStateOf(0L) }

                    LaunchedEffect(listState.isScrollInProgress) {
                        if (listState.isScrollInProgress) lastUserScrollMs = System.currentTimeMillis()
                    }
                    LaunchedEffect(activeIndex) {
                        if (activeIndex >= 0 && System.currentTimeMillis() - lastUserScrollMs > 3000L) {
                            listState.animateScrollToItem(activeIndex, -listState.layoutInfo.viewportSize.height / 3)
                        }
                    }

                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(horizontal = 32.dp, vertical = 96.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.fillMaxSize()
                    ) {
                        itemsIndexed(lyrics.synced, key = { idx, line -> "${idx}_${line.timeMs}" }) { index, line ->
                            val isActive = index == activeIndex
                            val textColor by animateColorAsState(
                                targetValue = if (isActive) Color.White else Color.White.copy(alpha = 0.35f),
                                label = "lyricLineColor"
                            )
                            val scale by animateFloatAsState(if (isActive) 1.04f else 1f, label = "lyricScale")
                            Text(
                                text = line.text,
                                fontSize = 21.6.sp,
                                lineHeight = 31.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = textColor,
                                textAlign = TextAlign.Center,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .graphicsLayer {
                                        scaleX = scale
                                        scaleY = scale
                                    }
                                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                                        onSeek(line.timeMs)
                                    }
                                    .padding(vertical = 10.dp)
                            )
                        }
                    }
                }
                lyrics.plain.isNotBlank() -> {
                    Text(
                        text = lyrics.plain,
                        fontSize = 18.sp,
                        lineHeight = 28.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color.White.copy(alpha = 0.75f),
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 32.dp, vertical = 64.dp)
                    )
                }
                else -> {
                    Text("No lyrics found for this song", fontSize = 16.sp, color = colors.textSecondary)
                }
            }
        }
    }
}

/** .queue-overlay — full screen list: Now Playing, then Next Up. */
@Composable
fun QueueOverlay(
    playback: PlaybackUiState,
    onDismiss: () -> Unit,
    onPlayTrack: (Track) -> Unit,
    onMoveItem: (Int, Int) -> Unit,
    onRemoveItem: (String) -> Unit,
    onClearQueue: () -> Unit
) {
    val colors = LocalVamusColors.current

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { }
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 60.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item(key = "q_header") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Play Queue", fontSize = 25.6.sp, fontWeight = FontWeight.Bold, color = colors.textPrimary)
                    if (playback.queue.isNotEmpty()) {
                        Text(
                            "Clear All",
                            fontSize = 12.8.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.textPrimary,
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(Color.White.copy(alpha = 0.07f))
                                .border(1.dp, colors.glassBorder, CircleShape)
                                .clickable(onClick = onClearQueue)
                                .padding(horizontal = 13.dp, vertical = 6.dp)
                        )
                    }
                }
            }

            playback.currentTrack?.let { cur ->
                item(key = "q_now_label") { QueueSectionLabel("Now Playing") }
                item(key = "q_now") {
                    QueueItem(track = cur, playing = true, onClick = {}) {
                        Text("♫", color = colors.primary, fontWeight = FontWeight.Bold, modifier = Modifier.padding(end = 8.dp))
                    }
                }
            }

            item(key = "q_next_label") { QueueSectionLabel("Next Up", Modifier.padding(top = 16.dp)) }

            if (playback.queue.isEmpty()) {
                val auto = playback.nextAutoTrack
                if (auto != null) {
                    item(key = "q_auto") {
                        QueueItem(track = auto, playing = false, subtitle = "${auto.artist} • Autoplay", onClick = { onPlayTrack(auto) })
                    }
                } else {
                    item(key = "q_empty") {
                        EmptyState(
                            title = "Queue is empty",
                            subtitle = "Similar songs will auto-play when your song ends",
                            minHeight = 160.dp
                        )
                    }
                }
            } else {
                itemsIndexed(playback.queue, key = { idx, t -> "q_${idx}_${t.id}" }) { index, track ->
                    QueueItem(track = track, playing = false, onClick = { onPlayTrack(track) }) {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            QueueActionButton(Icons.Rounded.KeyboardArrowUp, "Move up", enabled = index > 0) {
                                onMoveItem(index, index - 1)
                            }
                            QueueActionButton(Icons.Rounded.KeyboardArrowDown, "Move down", enabled = index < playback.queue.lastIndex) {
                                onMoveItem(index, index + 1)
                            }
                            QueueActionButton(Icons.Rounded.Close, "Remove", tint = colors.danger) { onRemoveItem(track.id) }
                        }
                    }
                }
            }
        }

        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 12.dp, end = 16.dp)
                .size(44.dp)
                .clip(CircleShape)
                .clickable(onClick = onDismiss),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Rounded.Close, contentDescription = "Close queue", tint = colors.textPrimary, modifier = Modifier.size(22.dp))
        }
    }
}

@Composable
private fun QueueSectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(),
        fontSize = 14.4.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.7.sp,
        color = LocalVamusColors.current.textSecondary,
        modifier = modifier.padding(bottom = 4.dp)
    )
}

/** .queue-item */
@Composable
private fun QueueItem(
    track: Track,
    playing: Boolean,
    onClick: () -> Unit,
    subtitle: String = track.artist,
    trailing: (@Composable () -> Unit)? = null
) {
    val colors = LocalVamusColors.current
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (playing) colors.primary.copy(alpha = 0.05f) else Color.White.copy(alpha = 0.02f))
            .border(1.dp, if (playing) colors.primary.copy(alpha = 0.3f) else Color.White.copy(alpha = 0.03f), shape)
            .clickable(onClick = onClick)
            .padding(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ArtworkImage(primaryUrl = track.thumbnail, contentDescription = track.title, modifier = Modifier.size(44.dp))
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(track.title, fontSize = 14.4.sp, fontWeight = FontWeight.SemiBold, color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(2.dp))
            Text(subtitle, fontSize = 12.5.sp, color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        trailing?.invoke()
    }
}

/** .queue-action-btn */
@Composable
private fun QueueActionButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean = true,
    tint: Color = LocalVamusColors.current.textSecondary,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(32.dp)
            .alpha(if (enabled) 1f else 0.2f)
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.05f))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription = contentDescription, tint = tint, modifier = Modifier.size(18.dp))
    }
}
