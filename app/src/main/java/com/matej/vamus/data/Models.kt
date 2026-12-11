package com.matej.vamus.data

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale

@Immutable
data class Track(
    val id: String,
    val title: String,
    val artist: String,
    val artistId: String = "",
    val thumbnail: String = "",
    val durationRaw: String = "",
    val durationSec: Int = 0,
    val url: String = "",
    val offlineUrl: String = "",
    val fileSize: Long = 0L,
    val downloadedAt: Long = 0L
) {
    /** YT Music hands out 60-120 px covers; the same image is served at any size. */
    val artworkLarge: String
        get() = if ("googleusercontent.com" in thumbnail) {
            thumbnail.replace(ARTWORK_SIZE, "=w544-h544-l90-rj")
        } else thumbnail

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("artist", artist)
        put("channel", JSONObject().put("name", artist))
        if (artistId.isNotEmpty()) put("artistId", artistId)
        put("thumbnail", thumbnail)
        if (durationRaw.isNotEmpty()) put("durationRaw", durationRaw)
        if (durationSec > 0) put("durationInSec", durationSec)
        put("url", url.ifEmpty { "https://www.youtube.com/watch?v=$id" })
        if (offlineUrl.isNotEmpty()) put("offlineUrl", offlineUrl)
        if (fileSize > 0) put("fileSize", fileSize)
        if (downloadedAt > 0) put("downloadedAt", downloadedAt)
    }

    companion object {
        private val ARTWORK_SIZE = Regex("=(w\\d+-h\\d+|s\\d+)[^?]*$")

        fun fromJson(obj: JSONObject?): Track? {
            if (obj == null) return null
            val id = obj.optString("id", "").trim()
            if (id.isEmpty()) return null
            val channelName = obj.optJSONObject("channel")?.optString("name", "") ?: ""
            val artist = obj.optString("artist", "").ifBlank { channelName }.ifBlank { "Unknown Artist" }
            val thumb = obj.optString("thumbnail", "")
                .ifBlank {
                    obj.optJSONArray("thumbnails")?.let { arr ->
                        if (arr.length() > 0) arr.optJSONObject(arr.length() - 1)?.optString("url", "") else ""
                    } ?: ""
                }
                .ifBlank { "https://i.ytimg.com/vi/$id/hqdefault.jpg" }
            val durSec = obj.optInt("durationInSec", obj.optInt("duration_seconds", 0))
            val durRaw = obj.optString("durationRaw", "").ifBlank {
                if (durSec > 0) formatDurationSec(durSec) else ""
            }
            return Track(
                id = id,
                title = obj.optString("title", "Unknown Title").ifBlank { "Unknown Title" },
                artist = artist,
                artistId = obj.optString("artistId", ""),
                thumbnail = thumb,
                durationRaw = durRaw,
                durationSec = durSec,
                url = obj.optString("url", "https://www.youtube.com/watch?v=$id"),
                offlineUrl = obj.optString("offlineUrl", ""),
                fileSize = obj.optLong("fileSize", 0L),
                downloadedAt = obj.optLong("downloadedAt", 0L)
            )
        }

        fun listFromJson(arr: JSONArray?): List<Track> {
            if (arr == null) return emptyList()
            val out = ArrayList<Track>(arr.length())
            val seen = HashSet<String>()
            for (i in 0 until arr.length()) {
                // Lazy lists key rows by id; a duplicate from the backend, a
                // backup or cloud sync would crash the screen showing it.
                fromJson(arr.optJSONObject(i))?.let { if (seen.add(it.id)) out.add(it) }
            }
            return out
        }
    }
}

@Immutable
data class ArtistSummary(
    val id: String,
    val name: String,
    val thumbnail: String = "",
    val thumbnailFallback: String = ""
) {
    companion object {
        fun fromJson(obj: JSONObject?): ArtistSummary? {
            if (obj == null) return null
            val name = obj.optString("name", obj.optString("title", "")).trim()
            val id = obj.optString("id", "").trim()
            if (name.isEmpty() && id.isEmpty()) return null
            return ArtistSummary(
                id = id,
                name = name.ifEmpty { id },
                thumbnail = obj.optString("thumbnail", ""),
                thumbnailFallback = obj.optString("thumbnailFallback", "")
            )
        }
    }
}

@Immutable
data class AlbumSummary(
    val id: String,
    val name: String,
    val thumbnail: String = "",
    val year: String = "",
    val type: String = "Album"
) {
    companion object {
        fun fromJson(obj: JSONObject?): AlbumSummary? {
            if (obj == null) return null
            val id = obj.optString("id", "").trim()
            val name = obj.optString("name", obj.optString("title", "")).trim()
            if (id.isEmpty() || name.isEmpty()) return null
            val thumb = obj.optString("thumbnail", "").ifBlank {
                obj.optJSONArray("thumbnails")?.let { arr ->
                    if (arr.length() > 0) arr.optJSONObject(arr.length() - 1)?.optString("url", "") else ""
                } ?: ""
            }
            return AlbumSummary(
                id = id,
                name = name,
                thumbnail = thumb,
                year = obj.optString("year", ""),
                type = obj.optString("type", "Album").ifBlank { "Album" }
            )
        }
    }
}

@Immutable
data class ArtistDetail(
    val id: String,
    val name: String,
    val avatar: String = "",
    val avatarFallback: String = "",
    val banner: String = "",
    val songs: List<Track> = emptyList(),
    val hasMoreSongs: Boolean = false,
    val showingAll: Boolean = false,
    val topAlbums: List<AlbumSummary> = emptyList(),
    val singles: List<AlbumSummary> = emptyList()
)

@Immutable
data class AlbumDetail(
    val id: String,
    val name: String,
    val artistName: String,
    val artistId: String = "",
    val thumbnail: String = "",
    val year: String = "",
    val type: String = "Album",
    val songs: List<Track> = emptyList()
)

@Immutable
data class Playlist(
    val id: String,
    val name: String,
    val tracks: List<Track> = emptyList(),
    val customCover: String = "",
    val customBanner: String = "",
    val customColor: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        val arr = JSONArray()
        tracks.forEach { arr.put(it.toJson()) }
        put("tracks", arr)
        if (customCover.isNotEmpty()) put("customCover", customCover)
        if (customBanner.isNotEmpty()) put("customBanner", customBanner)
        if (customColor.isNotEmpty()) put("customColor", customColor)
    }

    companion object {
        fun fromJson(obj: JSONObject?): Playlist? {
            if (obj == null) return null
            val id = obj.optString("id", "").trim()
            val name = obj.optString("name", "").trim()
            if (id.isEmpty() || name.isEmpty()) return null
            return Playlist(
                id = id,
                name = name,
                tracks = Track.listFromJson(obj.optJSONArray("tracks")),
                customCover = obj.optString("customCover", "").ifBlank { obj.optString("coverImage", "") },
                customBanner = obj.optString("customBanner", "").ifBlank { obj.optString("bannerImage", "") },
                customColor = obj.optString("customColor", "").ifBlank { obj.optString("customBgColor", "") }
            )
        }

        fun listFromJson(arr: JSONArray?): List<Playlist> {
            if (arr == null) return emptyList()
            return (0 until arr.length()).mapNotNull { fromJson(arr.optJSONObject(it)) }.distinctBy { it.id }
        }
    }
}

@Immutable
data class LyricLine(
    val timeMs: Long,
    val text: String
)

@Immutable
data class LyricsData(
    val trackId: String,
    val synced: List<LyricLine> = emptyList(),
    val plain: String = "",
    val isLoading: Boolean = false,
    val notFound: Boolean = false
)

enum class RepeatMode(val wireValue: String) {
    NONE("none"),
    ALL("all"),
    ONE("one");

    fun next(): RepeatMode = when (this) {
        NONE -> ALL
        ALL -> ONE
        ONE -> NONE
    }

    companion object {
        fun fromWire(value: String?): RepeatMode = entries.firstOrNull { it.wireValue == value } ?: NONE
    }
}

@Immutable
data class ThemePreset(
    val id: String,
    val name: String,
    val primaryHex: String,
    val secondaryHex: String,
    val bgHex: String,
    val surfaceHex: String,
    val surfaceHoverHex: String,
    val textPrimaryHex: String,
    val textSecondaryHex: String,
    val borderHex: String
)

const val DEFAULT_THEME_PRESET = "default"

// Same six presets as the original web app (static/js/store.js THEME_PRESETS).
// secondaryHex carries the web theme's primaryHover.
val THEME_PRESETS = listOf(
    ThemePreset("default", "Vamus Dark", "#1DB954", "#1ED760", "#121212", "#181818", "#282828", "#ffffff", "#b3b3b3", "#282828"),
    ThemePreset("oled", "OLED Black", "#1DB954", "#1ED760", "#000000", "#0a0a0a", "#141414", "#ffffff", "#888888", "#1a1a1a"),
    ThemePreset("sunset", "Sunset Crimson", "#ff4b2b", "#ff416c", "#1a090d", "#2b0f16", "#421721", "#fff0f2", "#d697a3", "#421721"),
    ThemePreset("lavender", "Lavender Dream", "#a855f7", "#c084fc", "#120d1c", "#1d172e", "#2c2345", "#f5f3ff", "#a78bfa", "#2c2345"),
    ThemePreset("emerald", "Emerald Forest", "#10b981", "#34d399", "#061712", "#0c261e", "#153d31", "#ecfdf5", "#6ee7b7", "#153d31"),
    ThemePreset("amber", "Electric Amber", "#f59e0b", "#fbbf24", "#1c150c", "#2e2213", "#45341c", "#fffbeb", "#fcd34d", "#45341c")
)

@Immutable
data class ThemeConfig(
    val preset: String = DEFAULT_THEME_PRESET,
    val primaryHex: String = "#1DB954",
    val secondaryHex: String = "#1ED760",
    val bgHex: String = "#121212",
    val surfaceHex: String = "#181818",
    val wallpaperUri: String = "",
    val wallpaperBlur: Float = 10f,
    val wallpaperDim: Float = 0.6f,
    val glassOpacity: Float = 0.68f
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("preset", preset)
        put("primary", primaryHex)
        put("secondary", secondaryHex)
        put("bg", bgHex)
        put("surface", surfaceHex)
        put("wallpaperUri", wallpaperUri)
        put("wallpaperBlur", wallpaperBlur.toDouble())
        put("wallpaperDim", wallpaperDim.toDouble())
        put("glassOpacity", glassOpacity.toDouble())
    }

    companion object {
        fun fromJson(obj: JSONObject?): ThemeConfig {
            if (obj == null) return ThemeConfig()
            val dimVal = if (obj.has("wallpaperDim")) {
                obj.optDouble("wallpaperDim", 0.6).toFloat().coerceIn(0f, 0.92f)
            } else if (obj.has("wallpaperOpacity")) {
                (1.0 - obj.optDouble("wallpaperOpacity", 50.0).coerceIn(0.0, 100.0) / 100.0)
                    .toFloat().coerceIn(0.15f, 0.90f)
            } else {
                0.6f
            }
            val rawGlass = obj.optDouble("glassOpacity", 0.68)
            val glassVal = if (rawGlass > 1.0) {
                (0.55 + (rawGlass.coerceIn(0.0, 100.0) / 250.0)).toFloat().coerceIn(0.55f, 0.92f)
            } else {
                rawGlass.toFloat().coerceIn(0.35f, 0.96f)
            }
            val defaults = ThemeConfig()
            val parsed = ThemeConfig(
                preset = obj.optString("preset", DEFAULT_THEME_PRESET).ifBlank { DEFAULT_THEME_PRESET },
                primaryHex = obj.optString("primary", "")
                    .ifBlank { obj.optString("primaryColor", "") }
                    .ifBlank { defaults.primaryHex },
                secondaryHex = obj.optString("secondary", "")
                    .ifBlank { obj.optString("secondaryColor", "") }
                    .ifBlank { obj.optString("primaryHover", "") }
                    .ifBlank { defaults.secondaryHex },
                bgHex = obj.optString("bg", "")
                    .ifBlank { obj.optString("bgColor", "") }
                    .ifBlank { defaults.bgHex },
                surfaceHex = obj.optString("surface", "")
                    .ifBlank { obj.optString("surfaceColor", "") }
                    .ifBlank { defaults.surfaceHex },
                wallpaperUri = obj.optString("wallpaperUri", "")
                    .ifBlank { obj.optString("backgroundImage", "") }
                    .ifBlank { obj.optString("wallpaperData", "") },
                wallpaperBlur = obj.optDouble("wallpaperBlur", 10.0).toFloat().coerceIn(0f, 30f),
                wallpaperDim = dimVal,
                glassOpacity = glassVal
            )
            // "midnight" (violet) was the native rewrite's default and no longer
            // exists; move those users back to the original Vamus Dark colours.
            return if (parsed.preset == "midnight") {
                parsed.copy(
                    preset = defaults.preset,
                    primaryHex = defaults.primaryHex,
                    secondaryHex = defaults.secondaryHex,
                    bgHex = defaults.bgHex,
                    surfaceHex = defaults.surfaceHex
                )
            } else parsed
        }
    }
}

@Immutable
data class AppSettings(
    val serverUrl: String = "http://127.0.0.1:5000",
    val autoplayEnabled: Boolean = true,
    val crossfadeEnabled: Boolean = false,
    val crossfadeDurationSec: Int = 5,
    val crossfadeCurve: CrossfadeCurve = CrossfadeCurve.EQUAL_POWER,
    val crossfadeOnSkip: Boolean = false,
    val devModeEnabled: Boolean = false
)

/** Volume shape of a crossfade. [wire] matches MediaPlaybackService.CURVE_*. */
enum class CrossfadeCurve(val wire: Int, val label: String, val description: String) {
    EQUAL_POWER(0, "Smooth", "Constant loudness, no dip in the middle"),
    LINEAR(1, "Linear", "Even, straight-line blend"),
    SMOOTH(2, "Gentle", "Slow start and finish, softer middle"),
    PUNCHY(3, "Quick", "Old song drops fast, new song comes in early");

    companion object {
        fun fromWire(v: Int): CrossfadeCurve = entries.firstOrNull { it.wire == v } ?: EQUAL_POWER
    }
}

@Immutable
data class CacheEntryStat(
    val name: String,
    val entries: Int,
    val maxsize: Int,
    val ttlSeconds: Int,
    val hits: Int,
    val misses: Int
)

@Immutable
data class CacheStats(
    val caches: List<CacheEntryStat> = emptyList(),
    val streamUrlEntries: Int = 0,
    val downloadedTracks: Int = 0,
    val downloadedBytes: Long = 0L,
    val audioCacheBytes: Long = -1L,
    val audioCacheMaxBytes: Long = 250L * 1024 * 1024
)

@Immutable
data class UpdateInfo(
    val updateAvailable: Boolean = false,
    val installedVersionCode: Long = 0,
    val versionCode: Long = 0,
    val versionName: String = "",
    val releaseNotes: String = "",
    val apkUrl: String = "",
    val sizeBytes: Long = 0L,
    val mandatory: Boolean = false
)

@Immutable
data class CloudSyncConfig(
    val supabaseUrl: String = "",
    val anonKey: String = "",
    val syncCode: String = ""
) {
    val isConfigured: Boolean
        get() = supabaseUrl.isNotBlank() && anonKey.isNotBlank() && syncCode.isNotBlank()
}

@Immutable
data class CloudSyncUiState(
    val config: CloudSyncConfig = CloudSyncConfig(),
    val status: String = "Not connected",
    val isSyncing: Boolean = false,
    val lastSyncedAt: Long = 0L
)

@Immutable
data class NowPlayingResume(
    val track: Track,
    val positionSec: Int,
    val deviceName: String,
    val updatedAt: Long
)

@Immutable
data class GenreCard(
    val title: String,
    val query: String,
    val colorStartHex: String,
    val colorEndHex: String
)

// Same genre tiles as the original web app (static/js/pages.js GENRES).
val EXPLORE_GENRES = listOf(
    GenreCard("Techno", "Techno", "#00F2FE", "#4FACFE"),
    GenreCard("Grunge", "Grunge", "#434343", "#000000"),
    GenreCard("Rock", "Rock", "#4A00E0", "#8E2DE2"),
    GenreCard("Hip Hop", "Hip Hop", "#11998E", "#38EF7D"),
    GenreCard("Electronic", "Electronic", "#2193b0", "#6dd5ed"),
    GenreCard("R&B", "R&B", "#cc2b5e", "#753a88"),
    GenreCard("Jazz", "Jazz", "#B79891", "#94716B"),
    GenreCard("Indie", "Indie", "#3a7bd5", "#3a6073"),
    GenreCard("Country", "Country", "#f2994a", "#f2c94c"),
    GenreCard("Metal", "Metal", "#4b6cb7", "#182848")
)

// ---- Shared Utilities ----

private val BRACKET_NOISE = Regex("""[\(\[]([^\)\]]*(official|video|audio|lyric|lyrics|hd|4k|hq|mv|remaster|remastered|visualizer|explicit|clean|feat|ft\.|prod\.|music video|live|version)[^\)\]]*)[\)\]]""", RegexOption.IGNORE_CASE)
private val FEAT_TAIL = Regex("""\s+(feat\.?|ft\.?|featuring)\s+.*$""", RegexOption.IGNORE_CASE)
private val ARTIST_SUFFIX = Regex("""\s*[-–—]?\s*(topic|vevo|official(\s+(music|artist|channel))?)$""", RegexOption.IGNORE_CASE)
private val NON_WORD_UNICODE = Regex("""[^\p{L}\p{N}]+""")
private val DIACRITICS_REGEX = Regex("""\p{Mn}+""")

fun foldUnicode(text: String): String {
    if (text.isBlank()) return ""
    val nfd = Normalizer.normalize(text, Normalizer.Form.NFD)
    return DIACRITICS_REGEX.replace(nfd, "")
        .replace('đ', 'd').replace('Đ', 'D')
        .replace('ł', 'l').replace('Ł', 'L')
        .replace('ß', 's')
        .lowercase(Locale.ROOT)
        .trim()
}

/**
 * Unicode-safe song title normalization that preserves Cyrillic, CJK, Arabic,
 * Greek, and Balkan scripts while stripping "(Official Video)" noise.
 */
fun normalizeSongTitle(title: String): String {
    var s = title.trim()
    s = BRACKET_NOISE.replace(s, " ")
    s = FEAT_TAIL.replace(s, "")
    s = foldUnicode(s)
    return NON_WORD_UNICODE.replace(s, " ").trim()
}

fun normalizeArtistName(artist: String): String {
    var s = ARTIST_SUFFIX.replace(artist.trim(), "")
    s = foldUnicode(s)
    return NON_WORD_UNICODE.replace(s, " ").trim()
}

fun getSongFingerprint(track: Track): String {
    val normTitle = normalizeSongTitle(track.title)
    val normArtist = normalizeArtistName(track.artist)
    return if (normTitle.isEmpty()) track.id else "$normArtist::$normTitle"
}

private val AI_MUSIC_REGEX = Regex(
    """(?:\b(?:suno(?:\s*ai)?|udio(?:\s*ai)?|riffusion|musicgen|boomy|mubert|soundraw|elevenlabs|aimusic)\b|\ba\.?i\.?[\s\-_]+(?:music|generated|cover|covers|song|songs|version|vocals?|voice|remix|parody|band|singer|artist|slop|tracks?|mix|radio|beats?|lo[\-\s]?fi|jazz|rock|metal|pop|rap|blues|country|soul|funk|synthwave|ambient|chill|records|tunes|sounds?|melod(?:y|ies))\b|\b(?:made|created|generated|sung|performed)\s+(?:with|by|using)\s+a\.?i\.?\b|\b(?:cover|song|music|version|vocals?|voice|remix|beats?)\s+(?:by\s+)?a\.?i\.?\b|[\(\[\|]\s*a\.?i\.?\s*[\)\]\|\-])""",
    RegexOption.IGNORE_CASE
)

fun isLikelyAiMusic(title: String, artist: String = ""): Boolean {
    val combined = "$title $artist".trim()
    if (combined.isEmpty()) return false
    return AI_MUSIC_REGEX.containsMatchIn(combined)
}

fun Track.isLikelyAiMusic(): Boolean = isLikelyAiMusic(title, artist)

private val LRC_TIME_REGEX = Regex("""\[(\d{1,3}):(\d{2})(?:\.(\d{1,3}))?]""")

fun parseLrc(lrc: String): List<LyricLine> {
    if (lrc.isBlank()) return emptyList()
    val result = ArrayList<LyricLine>()
    for (rawLine in lrc.lineSequence()) {
        val matches = LRC_TIME_REGEX.findAll(rawLine).toList()
        if (matches.isEmpty()) continue
        val text = LRC_TIME_REGEX.replace(rawLine, "").trim()
        if (text.isEmpty()) continue
        for (m in matches) {
            val mins = m.groupValues[1].toLongOrNull() ?: 0L
            val secs = m.groupValues[2].toLongOrNull() ?: 0L
            val fracRaw = m.groupValues[3]
            val millis = when (fracRaw.length) {
                0 -> 0L
                1 -> (fracRaw.toLongOrNull() ?: 0L) * 100L
                2 -> (fracRaw.toLongOrNull() ?: 0L) * 10L
                else -> fracRaw.take(3).toLongOrNull() ?: 0L
            }
            result.add(LyricLine(mins * 60_000L + secs * 1_000L + millis, text))
        }
    }
    return result.sortedBy { it.timeMs }
}

fun formatDurationMs(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L).toInt()
    return formatDurationSec(totalSec)
}

fun formatDurationSec(totalSec: Int): String {
    val clamped = totalSec.coerceAtLeast(0)
    val hours = clamped / 3600
    val mins = (clamped % 3600) / 60
    val secs = clamped % 60
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
    } else {
        String.format(Locale.US, "%d:%02d", mins, secs)
    }
}

fun formatBytes(bytes: Long): String {
    if (bytes < 0) return "—"
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
    return String.format(Locale.US, "%.2f GB", mb / 1024.0)
}
