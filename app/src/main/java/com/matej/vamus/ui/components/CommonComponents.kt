package com.matej.vamus.ui.components

import android.graphics.Color as AndroidColor
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.Book
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.matej.vamus.VamusRoute
import com.matej.vamus.data.*
import com.matej.vamus.ui.theme.LocalVamusColors
import com.matej.vamus.ui.theme.colorToHex
import com.matej.vamus.ui.theme.parseHexColor
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.math.*

// The original web UI (static/css/app.css) is the reference for every size and
// colour in this file; comments name the CSS rule a value comes from.

fun pluralize(count: Int, singular: String, plural: String = singular + "s"): String =
    "$count ${if (count == 1) singular else plural}"

/** Image with an optional second URL to try, and a plain placeholder tile. */
@Composable
fun ArtworkImage(
    primaryUrl: String,
    fallbackUrl: String = "",
    contentDescription: String?,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(4.dp),
    placeholderIcon: ImageVector = Icons.Rounded.MusicNote
) {
    val colors = LocalVamusColors.current
    val context = LocalContext.current
    var activeUrl by remember(primaryUrl, fallbackUrl) {
        mutableStateOf(primaryUrl.ifBlank { fallbackUrl })
    }
    var triedFallback by remember(primaryUrl, fallbackUrl) {
        mutableStateOf(primaryUrl.isBlank())
    }

    Box(
        modifier = modifier
            .clip(shape)
            .background(colors.surfaceElevated),
        contentAlignment = Alignment.Center
    ) {
        // Placeholder sits underneath; the image covers it once loaded. This
        // replaces SubcomposeAsyncImage, whose per-item subcomposition caused
        // dropped frames when flinging long track lists.
        Icon(
            imageVector = placeholderIcon,
            contentDescription = if (activeUrl.isBlank()) contentDescription else null,
            tint = colors.textMuted,
            modifier = Modifier.fillMaxSize(0.45f)
        )
        if (activeUrl.isNotBlank()) {
            val request = remember(activeUrl) {
                ImageRequest.Builder(context).data(activeUrl).crossfade(200).build()
            }
            AsyncImage(
                model = request,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
                onError = {
                    if (!triedFallback && fallbackUrl.isNotBlank() && fallbackUrl != activeUrl) {
                        triedFallback = true
                        activeUrl = fallbackUrl
                    }
                }
            )
        }
    }
}

// ---- Small building blocks ----

/** .spinner — 32px ring, 3px border, accent top. */
@Composable
fun VamusSpinner(modifier: Modifier = Modifier, size: Dp = 32.dp, strokeWidth: Dp = 3.dp) {
    val colors = LocalVamusColors.current
    CircularProgressIndicator(
        modifier = modifier.size(size),
        strokeWidth = strokeWidth,
        color = colors.primary,
        trackColor = colors.glassBorder
    )
}

/** .page-loader */
@Composable
fun PageLoader(text: String? = null, modifier: Modifier = Modifier, height: Dp = 240.dp) {
    val colors = LocalVamusColors.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .height(height),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        VamusSpinner()
        if (text != null) {
            Spacer(Modifier.height(16.dp))
            Text(text, style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
        }
    }
}

fun Modifier.dashedBorder(color: Color, radius: Dp): Modifier = drawBehind {
    drawRoundRect(
        color = color,
        style = Stroke(
            width = 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx()))
        ),
        cornerRadius = CornerRadius(radius.toPx())
    )
}

/** .empty-state — dashed, faintly filled box with a title and a hint line. */
@Composable
fun EmptyState(
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    minHeight: Dp = 220.dp,
    action: (@Composable () -> Unit)? = null
) {
    val colors = LocalVamusColors.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = minHeight)
            .clip(RoundedCornerShape(12.dp))
            .background(Color.White.copy(alpha = 0.02f))
            .dashedBorder(colors.glassBorder, 12.dp)
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = colors.textSecondary, modifier = Modifier.size(22.dp))
            Spacer(Modifier.height(12.dp))
        }
        Text(title, style = MaterialTheme.typography.titleMedium, color = colors.textPrimary, textAlign = TextAlign.Center)
        if (subtitle != null) {
            Spacer(Modifier.height(6.dp))
            Text(subtitle, fontSize = 13.8.sp, color = colors.textMuted, textAlign = TextAlign.Center)
        }
        if (action != null) {
            Spacer(Modifier.height(14.dp))
            action()
        }
    }
}

/** .section-title */
@Composable
fun SectionTitle(
    text: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null
) {
    val colors = LocalVamusColors.current
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.titleLarge,
            color = colors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        trailing?.invoke()
    }
}

enum class PillStyle { Primary, Secondary, Danger }

/** .action-btn (primary / secondary / danger) — fully rounded pill. */
@Composable
fun PillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: PillStyle = PillStyle.Primary,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    compact: Boolean = false
) {
    val colors = LocalVamusColors.current
    val (bg, fg, border) = when (style) {
        PillStyle.Primary -> Triple(colors.primary, MaterialTheme.colorScheme.onPrimary, Color.Transparent)
        PillStyle.Secondary -> Triple(Color.White.copy(alpha = 0.07f), colors.textPrimary, Color.White.copy(alpha = 0.15f))
        PillStyle.Danger -> Triple(colors.danger.copy(alpha = 0.1f), colors.danger, colors.danger.copy(alpha = 0.2f))
    }
    Row(
        modifier = modifier
            .heightIn(min = if (compact) 32.dp else 40.dp)
            .clip(CircleShape)
            .background(bg)
            .border(1.dp, border, CircleShape)
            .clickable(enabled = enabled, onClick = onClick)
            .alpha(if (enabled) 1f else 0.5f)
            .padding(horizontal = if (compact) 14.dp else 20.dp, vertical = if (compact) 6.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(if (compact) 16.dp else 18.dp))
            Spacer(Modifier.width(6.dp))
        }
        Text(
            text = text,
            color = fg,
            fontSize = if (compact) 13.sp else 14.4.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** Round icon button used for back/close (.back-btn, .popup-search-back-btn). */
@Composable
fun CircleIconButton(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    iconSize: Dp = 20.dp,
    tint: Color = LocalVamusColors.current.textPrimary,
    background: Color = Color.White.copy(alpha = 0.08f),
    bordered: Boolean = true
) {
    val colors = LocalVamusColors.current
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(background)
            .then(if (bordered) Modifier.border(1.dp, colors.glassBorder, CircleShape) else Modifier)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription = contentDescription, tint = tint, modifier = Modifier.size(iconSize))
    }
}

/** .chip — outlined pill; the active one is filled with the text colour. */
@Composable
fun VamusChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: ImageVector? = null,
    onTrailingClick: (() -> Unit)? = null
) {
    val colors = LocalVamusColors.current
    val shape = RoundedCornerShape(30.dp)
    val fg = if (selected) colors.background else colors.textSecondary
    Row(
        modifier = modifier
            .heightIn(min = 36.dp)
            .clip(shape)
            .background(if (selected) colors.textPrimary else Color.Transparent)
            .border(1.dp, if (selected) colors.textPrimary else colors.glassBorder, shape)
            .clickable(onClick = onClick)
            .padding(start = if (leadingIcon != null) 12.dp else 18.dp, end = if (onTrailingClick != null) 8.dp else 18.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (leadingIcon != null) {
            Icon(leadingIcon, contentDescription = null, tint = fg, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
        }
        Text(text, color = fg, fontSize = 14.4.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (onTrailingClick != null) {
            Box(
                modifier = Modifier
                    .padding(start = 4.dp)
                    .size(24.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onTrailingClick),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Rounded.Close, contentDescription = "Remove", tint = fg, modifier = Modifier.size(14.dp))
            }
        }
    }
}

/** .search-page-bar input — pill search field with leading icon and clear button. */
@Composable
fun PillSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    onSearch: () -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "Search songs, artists...",
    focusRequester: FocusRequester? = null
) {
    val colors = LocalVamusColors.current
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        textStyle = TextStyle(fontSize = 15.sp, color = colors.textPrimary),
        cursorBrush = SolidColor(colors.primary),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onSearch() }),
        interactionSource = interaction,
        modifier = modifier.then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
    ) { inner ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 46.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = if (focused) 0.12f else 0.07f))
                .border(1.dp, if (focused) colors.primary else colors.glassBorder, CircleShape)
                .padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Rounded.Search, contentDescription = null, tint = colors.textMuted, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(10.dp))
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) {
                    Text(placeholder, fontSize = 15.sp, color = colors.textMuted, maxLines = 1)
                }
                inner()
            }
            if (value.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .clickable { onValueChange("") },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = "Clear search", tint = colors.textSecondary, modifier = Modifier.size(16.dp))
                }
            } else {
                Spacer(Modifier.width(8.dp))
            }
        }
    }
}

@Composable
fun vamusTextFieldColors(): TextFieldColors {
    val colors = LocalVamusColors.current
    return OutlinedTextFieldDefaults.colors(
        focusedBorderColor = colors.primary,
        unfocusedBorderColor = colors.glassBorder,
        focusedContainerColor = Color.White.copy(alpha = 0.07f),
        unfocusedContainerColor = Color.White.copy(alpha = 0.07f),
        cursorColor = colors.primary,
        focusedLabelColor = colors.primary,
        unfocusedLabelColor = colors.textMuted,
        focusedTextColor = colors.textPrimary,
        unfocusedTextColor = colors.textPrimary,
        focusedPlaceholderColor = colors.textMuted,
        unfocusedPlaceholderColor = colors.textMuted
    )
}

@Composable
fun vamusSliderColors(): SliderColors {
    val colors = LocalVamusColors.current
    return SliderDefaults.colors(
        thumbColor = colors.primary,
        activeTrackColor = colors.primary,
        inactiveTrackColor = Color.White.copy(alpha = 0.12f),
        activeTickColor = Color.Transparent,
        inactiveTickColor = Color.Transparent
    )
}

/** .toggle-switch — white knob, accent track when on. */
@Composable
fun vamusSwitchColors(): SwitchColors {
    val colors = LocalVamusColors.current
    return SwitchDefaults.colors(
        checkedThumbColor = Color.White,
        checkedTrackColor = colors.primary,
        checkedBorderColor = Color.Transparent,
        uncheckedThumbColor = Color.White,
        uncheckedTrackColor = Color.White.copy(alpha = 0.12f),
        uncheckedBorderColor = Color.Transparent
    )
}

/** Mobile .modal-box — a bottom drawer with 20dp top corners. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VamusDrawer(
    onDismiss: () -> Unit,
    title: String? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = LocalVamusColors.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        // Opaque: the translucent sheet let the page and mini player behind it
        // show through the drawer's own text.
        containerColor = Color(0xFF18181C),
        contentColor = colors.textPrimary,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        tonalElevation = 0.dp,
        dragHandle = null
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .imePadding()
                .padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 28.dp)
        ) {
            if (title != null) {
                Text(title, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
                Spacer(Modifier.height(16.dp))
            }
            content()
        }
    }
}

/** Gradient (or image) hero card used by Liked, Downloads, Playlist and Album pages. */
@Composable
fun CollectionHero(
    title: String,
    meta: String,
    background: Brush,
    modifier: Modifier = Modifier,
    typeLabel: String? = null,
    backgroundImage: String = "",
    metaContent: (@Composable () -> Unit)? = null,
    art: @Composable () -> Unit
) {
    val colors = LocalVamusColors.current
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(background)
    ) {
        if (backgroundImage.isNotBlank()) {
            AsyncImage(
                model = ImageRequest.Builder(LocalContext.current).data(backgroundImage).crossfade(200).build(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize()
            )
            // .playlist-banner-bg uses filter: brightness(0.65)
            Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = 0.35f)))
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            art()
            Spacer(Modifier.height(18.dp))
            if (typeLabel != null) {
                Text(
                    typeLabel.uppercase(),
                    fontSize = 12.8.sp,
                    letterSpacing = 1.3.sp,
                    color = colors.textSecondary
                )
                Spacer(Modifier.height(4.dp))
            }
            Text(
                text = title,
                fontSize = 28.sp,
                lineHeight = 34.sp,
                fontWeight = FontWeight.ExtraBold,
                color = Color.White,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(4.dp))
            if (metaContent != null) metaContent() else {
                Text(meta, fontSize = 14.4.sp, color = colors.textSecondary, textAlign = TextAlign.Center)
            }
        }
    }
}

/** .hero-icon — gradient square holding a large glyph. */
@Composable
fun HeroIconBox(icon: ImageVector, background: Brush, size: Dp = 120.dp, corner: Dp = 12.dp) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(corner))
            .background(background),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(size * 0.53f))
    }
}

// ---- Track row ----

/**
 * .track-row on a phone: 40dp thumb, title + artist, like button, optional
 * remove button, then the duration. Swipe right to queue; long-press for the menu.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TrackRow(
    track: Track,
    isCurrent: Boolean,
    isLiked: Boolean,
    isDownloaded: Boolean,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
    onToggleLike: () -> Unit,
    onSwipeToQueue: () -> Unit,
    modifier: Modifier = Modifier,
    isDownloading: Boolean = false,
    onArtistClick: (() -> Unit)? = null,
    onRemove: (() -> Unit)? = null
) {
    val colors = LocalVamusColors.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val offsetX = remember(track.id) { Animatable(0f) }
    var triggeredHaptic by remember(track.id) { mutableStateOf(false) }
    val shape = RoundedCornerShape(4.dp)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
    ) {
        if (offsetX.value > 4f) {
            // .swipe-bg-queue
            Row(
                modifier = Modifier
                    .matchParentSize()
                    .alpha((offsetX.value / 120f).coerceIn(0f, 1f))
                    .background(Brush.horizontalGradient(0f to colors.primary, 0.5f to Color.Transparent))
                    .padding(start = 24.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Rounded.Add, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Queue", color = Color.White, fontSize = 14.4.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        Row(
            modifier = Modifier
                .offset { IntOffset(offsetX.value.roundToInt(), 0) }
                .fillMaxWidth()
                .background(if (isCurrent) colors.primary.copy(alpha = 0.1f) else colors.background.copy(alpha = if (offsetX.value > 4f) 1f else 0f))
                .pointerInput(track.id) {
                    detectHorizontalDragGestures(
                        onDragEnd = {
                            if (offsetX.value >= 120f) onSwipeToQueue()
                            triggeredHaptic = false
                            scope.launch { offsetX.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow)) }
                        },
                        onDragCancel = {
                            triggeredHaptic = false
                            scope.launch { offsetX.animateTo(0f) }
                        },
                        onHorizontalDrag = { _, dragAmount ->
                            if (dragAmount > 0f || offsetX.value > 0f) {
                                val next = (offsetX.value + dragAmount).coerceIn(0f, 180f)
                                if (next >= 120f && !triggeredHaptic) {
                                    triggeredHaptic = true
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                }
                                scope.launch { offsetX.snapTo(next) }
                            }
                        }
                    )
                }
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onLongPress()
                    }
                )
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ArtworkImage(
                primaryUrl = track.thumbnail,
                contentDescription = track.title,
                modifier = Modifier.size(40.dp)
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (isDownloaded) {
                        Icon(
                            imageVector = Icons.Rounded.DownloadDone,
                            contentDescription = "Downloaded",
                            tint = colors.success,
                            modifier = Modifier
                                .padding(end = 3.dp)
                                .size(13.dp)
                        )
                    }
                    Text(
                        text = track.artist,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = if (onArtistClick != null) Modifier.clickable(onClick = onArtistClick) else Modifier
                    )
                }
            }
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .clickable {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onToggleLike()
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isLiked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                    contentDescription = if (isLiked) "Unlike" else "Like",
                    tint = if (isLiked) colors.primary else colors.textMuted,
                    modifier = Modifier.size(18.dp)
                )
            }
            if (onRemove != null) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onRemove),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = "Remove", tint = colors.textSecondary, modifier = Modifier.size(16.dp))
                }
            }
            if (isDownloading) {
                VamusSpinner(size = 16.dp, strokeWidth = 2.dp, modifier = Modifier.padding(start = 6.dp))
            } else if (track.durationRaw.isNotEmpty()) {
                Text(
                    text = track.durationRaw,
                    fontSize = 12.5.sp,
                    color = colors.textSecondary,
                    maxLines = 1,
                    modifier = Modifier
                        .padding(start = 6.dp)
                        .widthIn(max = 62.dp)
                )
            }
        }
    }
}

// ---- Cards ----

/** .artist-card */
@Composable
fun ArtistCard(
    artist: ArtistSummary,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalVamusColors.current
    val shape = RoundedCornerShape(8.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(colors.surface)
            .border(1.dp, colors.glassBorder, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        ArtworkImage(
            primaryUrl = artist.thumbnail,
            fallbackUrl = artist.thumbnailFallback,
            contentDescription = artist.name,
            shape = CircleShape,
            placeholderIcon = Icons.Rounded.Person,
            modifier = Modifier
                .size(104.dp)
                .border(2.5.dp, Color.White.copy(alpha = 0.16f), CircleShape)
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = artist.name,
            fontSize = 14.7.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.Bold,
            color = colors.textPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = "ARTIST",
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.8.sp,
            color = colors.textSecondary
        )
    }
}

/** .album-card */
@Composable
fun AlbumCard(
    album: AlbumSummary,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    fallbackType: String = "Album"
) {
    val colors = LocalVamusColors.current
    val shape = RoundedCornerShape(8.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(colors.surface)
            .border(1.dp, colors.glassBorder, shape)
            .clickable(onClick = onClick)
            .padding(10.dp)
    ) {
        ArtworkImage(
            primaryUrl = album.thumbnail,
            contentDescription = album.name,
            placeholderIcon = Icons.Rounded.Album,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = album.name,
            fontSize = 14.sp,
            lineHeight = 17.5.sp,
            fontWeight = FontWeight.Bold,
            color = colors.textPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = album.year.ifBlank { album.type.ifBlank { fallbackType } },
            fontSize = 12.sp,
            color = colors.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** .recent-card — 150dp tile in the Recently Played strip. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TrackSquareCard(
    track: Track,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalVamusColors.current
    val haptic = LocalHapticFeedback.current
    val shape = RoundedCornerShape(8.dp)
    Column(
        modifier = modifier
            .width(150.dp)
            .clip(shape)
            .border(1.dp, Color.White.copy(alpha = 0.04f), shape)
            .combinedClickable(
                onClick = onClick,
                onLongClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongPress()
                }
            )
            .padding(8.dp)
    ) {
        ArtworkImage(
            primaryUrl = track.artworkLarge,
            fallbackUrl = track.thumbnail,
            contentDescription = track.title,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = track.title,
            fontSize = 13.6.sp,
            fontWeight = FontWeight.SemiBold,
            color = colors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = track.artist,
            fontSize = 12.sp,
            color = colors.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

// ---- Long-press track menu (.touch-menu-card) ----

@Composable
fun TrackContextMenu(
    track: Track,
    isLiked: Boolean,
    isDownloaded: Boolean,
    isDownloading: Boolean,
    onDismiss: () -> Unit,
    onPlay: () -> Unit,
    onAddToQueue: () -> Unit,
    onToggleLike: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onToggleDownload: () -> Unit,
    onShare: () -> Unit,
    onGoToArtist: () -> Unit
) {
    val colors = LocalVamusColors.current
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .width(290.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(Color(0xF018181E))
                .border(1.dp, Color.White.copy(alpha = 0.15f), RoundedCornerShape(22.dp))
                .padding(16.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ArtworkImage(
                    primaryUrl = track.thumbnail,
                    contentDescription = track.title,
                    modifier = Modifier.size(48.dp),
                    shape = RoundedCornerShape(10.dp)
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(track.title, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(2.dp))
                    Text(track.artist, fontSize = 12.8.sp, color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp), color = Color.White.copy(alpha = 0.08f))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                MenuAction(Icons.Rounded.PlayArrow, "Play Song") { onPlay(); onDismiss() }
                MenuAction(Icons.Rounded.Add, "Add to Queue") { onAddToQueue(); onDismiss() }
                MenuAction(
                    if (isLiked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                    if (isLiked) "Remove from Liked" else "Like Song"
                ) { onToggleLike(); onDismiss() }
                MenuAction(Icons.Rounded.MusicNote, "Add to Playlist") { onAddToPlaylist() }
                MenuAction(
                    if (isDownloaded) Icons.Rounded.DownloadDone else Icons.Rounded.Download,
                    when {
                        isDownloading -> "Downloading…"
                        isDownloaded -> "Remove Offline Download"
                        else -> "Download for Offline"
                    },
                    enabled = !isDownloading
                ) { onToggleDownload(); onDismiss() }
                MenuAction(Icons.Rounded.Share, "Share") { onShare(); onDismiss() }
                if (track.artist.isNotBlank() && track.artist != "Unknown Artist") {
                    MenuAction(Icons.Rounded.Person, "Go to Artist") { onGoToArtist(); onDismiss() }
                }
            }
        }
    }
}

@Composable
private fun MenuAction(
    icon: ImageVector,
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val colors = LocalVamusColors.current
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Color.White.copy(alpha = 0.06f))
            .border(1.dp, Color.White.copy(alpha = 0.04f), shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = colors.primary, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(12.dp))
        Text(label, fontSize = 14.7.sp, fontWeight = FontWeight.Medium, color = colors.textPrimary)
    }
}

// ---- Playlist drawers ----

@Composable
fun AddToPlaylistDialog(
    track: Track,
    playlists: List<Playlist>,
    onDismiss: () -> Unit,
    onSelectPlaylist: (Playlist) -> Unit,
    onCreateNew: () -> Unit
) {
    val colors = LocalVamusColors.current
    VamusDrawer(onDismiss = onDismiss, title = "Add to Playlist") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ArtworkImage(primaryUrl = track.thumbnail, contentDescription = track.title, modifier = Modifier.size(48.dp))
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(track.title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(track.artist, fontSize = 12.8.sp, color = colors.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        HorizontalDivider(modifier = Modifier.padding(top = 12.dp), color = colors.glassBorder)

        if (playlists.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("You don't have any playlists yet.", color = colors.textMuted, fontSize = 14.sp)
                Spacer(Modifier.height(14.dp))
                PillButton("+ Create Playlist", onClick = onCreateNew)
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .padding(vertical = 12.dp)
                    .heightIn(max = 280.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(playlists, key = { it.id }) { pl ->
                    val hasSong = pl.tracks.any { it.id == track.id }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(4.dp))
                            .background(Color.White.copy(alpha = 0.05f))
                            .clickable { onSelectPlaylist(pl) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(pl.name, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(pluralize(pl.tracks.size, "song"), fontSize = 12.8.sp, color = colors.textMuted)
                        }
                        Box(
                            modifier = Modifier
                                .size(26.dp)
                                .clip(CircleShape)
                                .background(if (hasSong) colors.primary else Color.White.copy(alpha = 0.08f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                if (hasSong) Icons.Rounded.Check else Icons.Rounded.Add,
                                contentDescription = null,
                                tint = if (hasSong) Color.Black else Color.White.copy(alpha = 0.3f),
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }
            }
            PillButton(
                "+ Create New Playlist",
                onClick = onCreateNew,
                style = PillStyle.Secondary,
                modifier = Modifier.fillMaxWidth()
            )
        }
        Spacer(Modifier.height(16.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            ModalButton("Close", primary = false, onClick = onDismiss)
        }
    }
}

@Composable
fun CreatePlaylistDialog(
    onDismiss: () -> Unit,
    onCreate: (String) -> Unit
) {
    var name by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    VamusDrawer(onDismiss = onDismiss, title = "Create Playlist") {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            placeholder = { Text("Playlist name...") },
            singleLine = true,
            colors = vamusTextFieldColors(),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { if (name.isNotBlank()) onCreate(name.trim()) }),
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focus)
        )
        Spacer(Modifier.height(24.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)
        ) {
            ModalButton("Cancel", primary = false, onClick = onDismiss)
            ModalButton("Create", primary = true, enabled = name.isNotBlank()) { onCreate(name.trim()) }
        }
    }
}

/** .modal-btn (cancel / create) */
@Composable
fun ModalButton(text: String, primary: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val colors = LocalVamusColors.current
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(30.dp))
            .background(if (primary) colors.primary else Color.White.copy(alpha = 0.07f))
            .clickable(enabled = enabled, onClick = onClick)
            .alpha(if (enabled) 1f else 0.5f)
            .padding(horizontal = 19.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            fontSize = 14.4.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (primary) MaterialTheme.colorScheme.onPrimary else colors.textPrimary
        )
    }
}

// ---- Native Compose HSV Color Wheel Dialog ----

@Composable
fun ColorWheelDialog(
    title: String,
    initialHex: String,
    onDismiss: () -> Unit,
    onColorSelected: (String) -> Unit
) {
    val colors = LocalVamusColors.current
    val initialColor = remember(initialHex) { parseHexColor(initialHex, colors.primary) }
    val initialHsv = remember(initialColor) {
        FloatArray(3).also {
            AndroidColor.RGBToHSV(
                (initialColor.red * 255).toInt(),
                (initialColor.green * 255).toInt(),
                (initialColor.blue * 255).toInt(),
                it
            )
        }
    }

    var hue by remember { mutableFloatStateOf(initialHsv[0]) }
    var sat by remember { mutableFloatStateOf(initialHsv[1]) }
    var value by remember { mutableFloatStateOf(initialHsv[2].coerceAtLeast(0.15f)) }
    val pickedColor = remember(hue, sat, value) {
        Color(AndroidColor.HSVToColor(floatArrayOf(hue, sat, value)))
    }
    var hexText by remember(pickedColor) { mutableStateOf(colorToHex(pickedColor)) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        title = { Text(title, color = colors.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    modifier = Modifier
                        .size(210.dp)
                        .pointerInput(Unit) {
                            fun updateFromPos(pos: Offset) {
                                val cx = size.width / 2f
                                val cy = size.height / 2f
                                val dx = pos.x - cx
                                val dy = pos.y - cy
                                val radius = min(cx, cy)
                                val dist = sqrt(dx * dx + dy * dy).coerceAtMost(radius)
                                val angle = (Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())) + 360.0) % 360.0
                                hue = angle.toFloat()
                                sat = (dist / radius).coerceIn(0f, 1f)
                            }
                            detectTapGestures { updateFromPos(it) }
                        }
                        .pointerInput(Unit) {
                            detectDragGestures { change, _ ->
                                change.consume()
                                val cx = size.width / 2f
                                val cy = size.height / 2f
                                val dx = change.position.x - cx
                                val dy = change.position.y - cy
                                val radius = min(cx, cy)
                                val dist = sqrt(dx * dx + dy * dy).coerceAtMost(radius)
                                val angle = (Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())) + 360.0) % 360.0
                                hue = angle.toFloat()
                                sat = (dist / radius).coerceIn(0f, 1f)
                            }
                        }
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val radius = size.minDimension / 2f
                        val center = Offset(size.width / 2f, size.height / 2f)
                        val hueColors = listOf(
                            Color.Red, Color.Yellow, Color.Green, Color.Cyan, Color.Blue, Color.Magenta, Color.Red
                        )
                        drawCircle(
                            brush = Brush.sweepGradient(hueColors, center),
                            radius = radius,
                            center = center
                        )
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(Color.White, Color.Transparent),
                                center = center,
                                radius = radius
                            ),
                            radius = radius,
                            center = center
                        )
                        // Brightness dim overlay
                        drawCircle(
                            color = Color.Black.copy(alpha = (1f - value).coerceIn(0f, 0.9f)),
                            radius = radius,
                            center = center
                        )
                        // Thumb indicator
                        val rad = Math.toRadians(hue.toDouble())
                        val tx = center.x + (cos(rad) * sat * radius).toFloat()
                        val ty = center.y + (sin(rad) * sat * radius).toFloat()
                        drawCircle(Color.White, radius = 12f, center = Offset(tx, ty))
                        drawCircle(pickedColor, radius = 8f, center = Offset(tx, ty))
                    }
                }
                Spacer(Modifier.height(14.dp))
                Text("Brightness", style = MaterialTheme.typography.labelMedium, color = colors.textSecondary)
                Slider(
                    value = value,
                    onValueChange = { value = it },
                    valueRange = 0.05f..1f,
                    colors = vamusSliderColors()
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(pickedColor)
                            .border(1.5.dp, Color.White.copy(alpha = 0.4f), CircleShape)
                    )
                    OutlinedTextField(
                        value = hexText,
                        onValueChange = { raw ->
                            hexText = raw
                            val parsed = parseHexColor(raw, Color.Unspecified)
                            if (parsed != Color.Unspecified) {
                                val hsv = FloatArray(3)
                                AndroidColor.RGBToHSV(
                                    (parsed.red * 255).toInt(),
                                    (parsed.green * 255).toInt(),
                                    (parsed.blue * 255).toInt(),
                                    hsv
                                )
                                hue = hsv[0]
                                sat = hsv[1]
                                value = hsv[2]
                            }
                        },
                        singleLine = true,
                        label = { Text("Hex") },
                        colors = vamusTextFieldColors(),
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        },
        confirmButton = {
            ModalButton("Apply", primary = true) { onColorSelected(colorToHex(pickedColor)) }
        },
        dismissButton = {
            ModalButton("Cancel", primary = false, onClick = onDismiss)
        }
    )
}

// ---- Update & Cross-Device Resume Dialogs ----

@Composable
fun UpdateSheetDialog(
    info: UpdateInfo,
    isDownloading: Boolean,
    progressPercent: Int,
    error: String?,
    onDismiss: () -> Unit,
    onInstall: () -> Unit
) {
    val colors = LocalVamusColors.current
    AlertDialog(
        onDismissRequest = { if (!info.mandatory && !isDownloading) onDismiss() },
        containerColor = colors.surface,
        title = { Text("Update available — v${info.versionName}", color = colors.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (info.releaseNotes.isNotBlank()) {
                    Text(info.releaseNotes, style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
                }
                if (info.sizeBytes > 0) {
                    Text(
                        "Package size: ${formatBytes(info.sizeBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textMuted
                    )
                }
                if (isDownloading) {
                    LinearProgressIndicator(
                        progress = { (progressPercent / 100f).coerceIn(0f, 1f) },
                        color = colors.primary,
                        trackColor = colors.glassBorder,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                    )
                    Text("Downloading... $progressPercent%", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                }
                if (!error.isNullOrBlank()) {
                    Text(error, color = colors.danger, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            ModalButton(if (isDownloading) "Downloading..." else "Download & Install", primary = true, enabled = !isDownloading, onClick = onInstall)
        },
        dismissButton = {
            if (!info.mandatory && !isDownloading) {
                ModalButton("Later", primary = false, onClick = onDismiss)
            }
        }
    )
}

@Composable
fun ResumeSheetDialog(
    resume: NowPlayingResume,
    onDismiss: () -> Unit,
    onResume: () -> Unit
) {
    val colors = LocalVamusColors.current
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        title = { Text("Carry on listening?", color = colors.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ArtworkImage(
                    primaryUrl = resume.track.thumbnail,
                    contentDescription = resume.track.title,
                    modifier = Modifier.size(56.dp)
                )
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(resume.track.title, fontWeight = FontWeight.SemiBold, color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(resume.track.artist, style = MaterialTheme.typography.bodySmall, color = colors.textSecondary, maxLines = 1)
                    Text(
                        "From ${resume.deviceName} at ${formatDurationSec(resume.positionSec)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.primary
                    )
                }
            }
        },
        confirmButton = {
            ModalButton("Resume", primary = true, onClick = onResume)
        },
        dismissButton = {
            ModalButton("Not now", primary = false, onClick = onDismiss)
        }
    )
}

// ---- Mini player bar + bottom navigation, conjoined (mobile .player-bar / .bottom-nav) ----

@Composable
fun BottomPlayerAndNavDock(
    currentRoute: VamusRoute,
    playback: PlaybackUiState,
    progressFlow: StateFlow<PlaybackProgress>,
    isLiked: Boolean,
    onOpenFullPlayer: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onToggleLike: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onNavigate: (VamusRoute) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalVamusColors.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val track = playback.currentTrack
    val edge = Color.White.copy(alpha = 0.08f)

    Column(
        modifier = modifier
            .fillMaxWidth()
            // Fades the list out under the bars and the gesture area below them.
            .background(Brush.verticalGradient(0f to Color.Transparent, 0.6f to colors.background.copy(alpha = 0.85f), 1f to colors.background))
            .navigationBarsPadding()
            .padding(start = 10.dp, end = 10.dp, bottom = 8.dp)
    ) {
        if (track != null) {
            val swipeOffsetX = remember(track.id) { Animatable(0f) }
            var totalDragY by remember(track.id) { mutableFloatStateOf(0f) }
            var triggeredHaptic by remember(track.id) { mutableStateOf(false) }
            val topShape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .clip(topShape)
                    .background(colors.glassSurface)
                    .border(1.dp, edge, topShape)
                    .pointerInput(track.id) {
                        detectDragGestures(
                            onDragEnd = {
                                val dx = swipeOffsetX.value
                                val dy = totalDragY
                                when {
                                    dx <= -90f -> onNext()
                                    dx >= 90f -> onPrevious()
                                    dy <= -60f && abs(dx) < 50f -> onOpenFullPlayer()
                                }
                                totalDragY = 0f
                                triggeredHaptic = false
                                scope.launch { swipeOffsetX.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow)) }
                            },
                            onDragCancel = {
                                totalDragY = 0f
                                triggeredHaptic = false
                                scope.launch { swipeOffsetX.animateTo(0f) }
                            },
                            onDrag = { change, dragAmount ->
                                change.consume()
                                totalDragY += dragAmount.y
                                val nextX = (swipeOffsetX.value + dragAmount.x).coerceIn(-150f, 150f)
                                if (abs(nextX) >= 90f && !triggeredHaptic) {
                                    triggeredHaptic = true
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                                scope.launch { swipeOffsetX.snapTo(nextX) }
                            }
                        )
                    }
                    .clickable(onClick = onOpenFullPlayer)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .offset { IntOffset(swipeOffsetX.value.roundToInt(), 0) }
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ArtworkImage(
                        primaryUrl = track.thumbnail,
                        contentDescription = track.title,
                        modifier = Modifier.size(44.dp)
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = track.title,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = track.artist,
                            fontSize = 12.5.sp,
                            color = colors.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    // .play-btn — white disc with a dark glyph
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(Color.White)
                            .clickable(onClick = onTogglePlayPause),
                        contentAlignment = Alignment.Center
                    ) {
                        if (playback.isBuffering) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = Color(0xFF121212)
                            )
                        } else {
                            Icon(
                                imageVector = if (playback.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = if (playback.isPlaying) "Pause" else "Play",
                                tint = Color(0xFF121212),
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.05f))
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onToggleLike()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (isLiked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                            contentDescription = if (isLiked) "Unlike" else "Like",
                            tint = if (isLiked) colors.primary else colors.textPrimary,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
                MiniPlayerProgressBar(
                    progressFlow = progressFlow,
                    color = colors.primary,
                    modifier = Modifier.align(Alignment.TopCenter)
                )
            }
        }

        val navShape = if (track != null) {
            RoundedCornerShape(bottomStart = 16.dp, bottomEnd = 16.dp)
        } else RoundedCornerShape(16.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .clip(navShape)
                .background(colors.glassSurface)
                .border(1.dp, edge, navShape),
            verticalAlignment = Alignment.CenterVertically
        ) {
            NavDockItem(Icons.Outlined.Home, "Home", currentRoute == VamusRoute.Home) { onNavigate(VamusRoute.Home) }
            NavDockItem(Icons.Rounded.Search, "Search", currentRoute == VamusRoute.Search) { onNavigate(VamusRoute.Search) }
            NavDockItem(
                Icons.Outlined.Book,
                "Library",
                currentRoute == VamusRoute.Library ||
                    currentRoute == VamusRoute.Liked ||
                    currentRoute == VamusRoute.Downloads ||
                    currentRoute is VamusRoute.PlaylistDetail
            ) { onNavigate(VamusRoute.Library) }
            NavDockItem(Icons.Outlined.Settings, "Settings", currentRoute == VamusRoute.Settings) { onNavigate(VamusRoute.Settings) }
        }
    }
}

@Composable
private fun MiniPlayerProgressBar(
    progressFlow: StateFlow<PlaybackProgress>,
    color: Color,
    modifier: Modifier = Modifier
) {
    val prog by progressFlow.collectAsStateWithLifecycle()
    val fraction = if (prog.durationMs > 0L) {
        (prog.positionMs.toFloat() / prog.durationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(2.dp)
            .background(Color.White.copy(alpha = 0.08f))
    ) {
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .fillMaxWidth(fraction)
                .background(color)
        )
    }
}

@Composable
private fun RowScope.NavDockItem(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val colors = LocalVamusColors.current
    val tint = if (selected) colors.textPrimary else colors.textSecondary
    Column(
        modifier = Modifier
            .weight(1f)
            .fillMaxHeight()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(24.dp))
        Spacer(Modifier.height(4.dp))
        Text(text = label, fontSize = 11.sp, fontWeight = FontWeight.Medium, color = tint)
    }
}

// ---- Popup search (.popup-search-overlay) ----

@Composable
fun QuickSearchOverlay(
    onDismiss: () -> Unit,
    onSubmitQuery: (String) -> Unit
) {
    val colors = LocalVamusColors.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    var q by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xF209090B))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { }
            .statusBarsPadding()
            .imePadding()
            .padding(start = 20.dp, end = 20.dp, top = 12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircleIconButton(
                icon = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = "Back",
                onClick = onDismiss,
                size = 42.dp,
                iconSize = 22.dp
            )
            Spacer(Modifier.width(12.dp))
            PillSearchField(
                value = q,
                onValueChange = { q = it },
                onSearch = {
                    if (q.isNotBlank()) {
                        keyboard?.hide()
                        onSubmitQuery(q.trim())
                    }
                },
                focusRequester = focus,
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(Modifier.height(16.dp))
        EmptyState(
            title = "Quick Search",
            subtitle = "Type to find songs, artists, and playlists instantly",
            minHeight = 300.dp
        )
    }
}
