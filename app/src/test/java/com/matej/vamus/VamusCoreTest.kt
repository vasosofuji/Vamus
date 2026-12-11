package com.matej.vamus

import com.matej.vamus.data.*
import org.junit.Assert.*
import org.junit.Test

class VamusCoreTest {

    @Test
    fun unicodeFingerprintingPreservesNonLatinScriptsAndStripsNoise() {
        val balkan1 = Track(id = "1", title = "Lane Moje (Official Video)", artist = "Željko Joksimović - Topic")
        val balkan2 = Track(id = "2", title = "Lane Moje [HD]", artist = "Zeljko Joksimovic")
        assertEquals(getSongFingerprint(balkan1), getSongFingerprint(balkan2))

        val japanese = Track(id = "3", title = "First Love (Remastered)", artist = "宇多田ヒカル")
        val jpFp = getSongFingerprint(japanese)
        assertTrue("Japanese script must be preserved, got: $jpFp", jpFp.contains("宇多田ヒカル"))
        assertTrue(jpFp.contains("first love"))

        val cyrillic = Track(id = "4", title = "Сансара (Official Music Video)", artist = "Баста Official")
        val cyrFp = getSongFingerprint(cyrillic)
        assertTrue("Cyrillic script must be preserved, got: $cyrFp", cyrFp.contains("баста"))
        assertTrue(cyrFp.contains("сансара"))
    }

    @Test
    fun lrcParserHandlesTimestampsAndMultiTagLines() {
        val sample = """
            [ti:Test Song]
            [00:12.50]First line
            [00:05.5][01:02.125]Repeated chorus
            [00:20.00]
            [00:30.00]Second verse
        """.trimIndent()

        val parsed = parseLrc(sample)
        assertEquals(4, parsed.size)
        assertEquals(5500L, parsed[0].timeMs)
        assertEquals("Repeated chorus", parsed[0].text)
        assertEquals(12500L, parsed[1].timeMs)
        assertEquals("First line", parsed[1].text)
        assertEquals(30000L, parsed[2].timeMs)
        assertEquals(62125L, parsed[3].timeMs)
        assertEquals("Repeated chorus", parsed[3].text)
    }

    @Test
    fun cloudSyncThreeWayMergeRespectsAdditionsAndDeletions() {
        val t1 = Track(id = "a", title = "Song A", artist = "Artist A")
        val t2 = Track(id = "b", title = "Song B", artist = "Artist B")
        val t3 = Track(id = "c", title = "Song C", artist = "Artist C")
        val t4 = Track(id = "d", title = "Song D", artist = "Artist D")

        val base = CloudSyncState(
            likedSongs = listOf(t1, t2),
            playlists = listOf(Playlist("pl1", "Chill", listOf(t1, t2)))
        )
        // Local deleted t2, added t3
        val local = CloudSyncState(
            likedSongs = listOf(t1, t3),
            playlists = listOf(Playlist("pl1", "Chill Vibes", listOf(t1, t3)))
        )
        // Remote kept t1, t2 and added t4
        val remote = CloudSyncState(
            likedSongs = listOf(t1, t2, t4),
            playlists = listOf(Playlist("pl1", "Chill", listOf(t1, t2, t4)))
        )

        val merged = CloudSyncLogic.mergeState(base, local, remote)
        val mergedIds = merged.likedSongs.map { it.id }.toSet()
        assertEquals(setOf("a", "c", "d"), mergedIds)
        assertFalse("Locally deleted track should stay deleted", mergedIds.contains("b"))

        assertEquals(1, merged.playlists.size)
        assertEquals("Chill Vibes", merged.playlists[0].name)
        assertEquals(setOf("a", "c", "d"), merged.playlists[0].tracks.map { it.id }.toSet())
    }

    @Test
    fun cloudSyncPairingEncodeDecodeRoundTrip() {
        val original = CloudSyncConfig(
            supabaseUrl = "https://example.supabase.co",
            anonKey = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.test",
            syncCode = "my-secret-passphrase-123"
        )
        val encoded = CloudSyncLogic.encodePairing(original)
        assertTrue(encoded.startsWith("vamus1:"))
        val decoded = CloudSyncLogic.decodePairing(encoded)
        assertEquals(original, decoded)
        assertNull(CloudSyncLogic.decodePairing("invalid:payload"))
    }

    @Test
    fun formattingHelpersProduceReadableStrings() {
        assertEquals("0:00", formatDurationMs(-500L))
        assertEquals("3:05", formatDurationMs(185_000L))
        assertEquals("1:02:03", formatDurationMs((3600 + 120 + 3) * 1000L))

        assertEquals("—", formatBytes(-1L))
        assertEquals("512 B", formatBytes(512L))
        assertEquals("2.0 KB", formatBytes(2048L))
        assertEquals("5.0 MB", formatBytes(5L * 1024L * 1024L))
        assertEquals("1.50 GB", formatBytes((1.5 * 1024 * 1024 * 1024).toLong()))
    }

    @Test
    fun mergePlaylistsHandlesDeletedPlaylistAndRenamedRemoteConflict() {
        val t1 = Track(id = "t1", title = "One", artist = "A")
        val plKeep = Playlist(id = "p1", name = "Favorites", tracks = listOf(t1))
        val plDeletedLocally = Playlist(id = "p2", name = "Old", tracks = listOf(t1))
        val plDeletedRemotely = Playlist(id = "p3", name = "DropMe", tracks = listOf(t1))
        val plNewRemote = Playlist(id = "p4", name = "Discovery", tracks = listOf(t1))

        val base = listOf(plKeep, plDeletedLocally, plDeletedRemotely)
        val local = listOf(plKeep, plDeletedRemotely) // user deleted p2 locally
        val remote = listOf(
            plKeep.copy(name = "Top Favorites"), // remote renamed p1
            plDeletedLocally, // still present remotely
            plNewRemote // added remotely
        )

        val merged = CloudSyncLogic.mergePlaylists(base, local, remote)
        val byId = merged.associateBy { it.id }

        assertEquals(setOf("p1", "p4"), byId.keys)
        assertEquals("Top Favorites", byId["p1"]?.name)
        assertNull(byId["p2"])
        assertNull(byId["p3"])
        assertNotNull(byId["p4"])
    }

    @Test
    fun aiMusicFilterBlocksSlopAndPreservesRealArtists() {
        assertTrue(isLikelyAiMusic("Neon Nights (AI Cover)", "Anon"))
        assertTrue(isLikelyAiMusic("Chill Beats", "Suno AI Records"))
        assertTrue(isLikelyAiMusic("Track - Made with AI", "Creator"))
        assertTrue(isLikelyAiMusic("Udio Synthwave Mix", "Channel"))

        assertFalse(isLikelyAiMusic("Story", "AI"))
        assertFalse(isLikelyAiMusic("Amish Paradise", "Weird Al Yankovic"))
        assertFalse(isLikelyAiMusic("Sexy Boy", "Air"))
        assertFalse(isLikelyAiMusic("Pain", "Three Days Grace"))
        assertFalse(isLikelyAiMusic("Brain Damage", "Pink Floyd"))
        assertFalse(isLikelyAiMusic("Get Lucky", "Daft Punk"))
    }

    @Test
    fun legacyStoreJsonMigratesThemeAndPlaylistVisuals() {
        val legacyPlJson = org.json.JSONObject()
            .put("id", "pl_123")
            .put("name", "Road Trip")
            .put("coverImage", "https://example.com/cover.jpg")
            .put("bannerImage", "https://example.com/banner.jpg")
            .put("customBgColor", "#1db954")
        val pl = Playlist.fromJson(legacyPlJson)
        assertNotNull(pl)
        assertEquals("https://example.com/cover.jpg", pl?.customCover)
        assertEquals("https://example.com/banner.jpg", pl?.customBanner)
        assertEquals("#1db954", pl?.customColor)

        val legacyThemeJson = org.json.JSONObject()
            .put("preset", "default")
            .put("primaryColor", "#1DB954")
            .put("bgColor", "#121212")
            .put("surfaceColor", "#181818")
            .put("wallpaperOpacity", 30.0)
            .put("glassOpacity", 15.0)
        val theme = ThemeConfig.fromJson(legacyThemeJson)
        assertEquals("#1DB954", theme.primaryHex)
        assertEquals("#121212", theme.bgHex)
        assertEquals("#181818", theme.surfaceHex)
        assertEquals(0.70f, theme.wallpaperDim, 0.01f)
        assertEquals(0.61f, theme.glassOpacity, 0.01f)
    }

    @Test
    fun removedMidnightPresetFallsBackToVamusDarkButKeepsWallpaper() {
        val saved = ThemeConfig(
            preset = "midnight",
            primaryHex = "#9d7bff",
            secondaryHex = "#5b8dff",
            bgHex = "#0a0a0f",
            surfaceHex = "#141420",
            wallpaperUri = "content://wallpaper"
        ).toJson()
        val theme = ThemeConfig.fromJson(saved)
        assertEquals(DEFAULT_THEME_PRESET, theme.preset)
        assertEquals("#1DB954", theme.primaryHex)
        assertEquals("#121212", theme.bgHex)
        assertEquals("content://wallpaper", theme.wallpaperUri)

        // Any other saved colours are left alone.
        val lavender = ThemeConfig.fromJson(ThemeConfig(preset = "lavender", primaryHex = "#a855f7").toJson())
        assertEquals("#a855f7", lavender.primaryHex)
    }

    @Test
    fun nativeNextHintHonoursRepeatModes() {
        val cur = Track(id = "cur", title = "Now", artist = "A")
        val queued = Track(id = "q", title = "Queued", artist = "A")
        val radio = Track(id = "r", title = "Radio", artist = "B")
        val base = PlaybackUiState(currentTrack = cur, queue = listOf(queued), nextAutoTrack = radio)

        assertEquals("q", nativeNextHint(base)?.id)
        // Repeat One replays the current song even with a queue and a radio pick.
        assertEquals("cur", nativeNextHint(base.copy(repeatMode = RepeatMode.ONE))?.id)
        // Repeat All with nothing queued lets native wrap; the radio pick must not win.
        val wrap = base.copy(queue = emptyList(), originalQueue = listOf(cur, queued), repeatMode = RepeatMode.ALL)
        assertNull(nativeNextHint(wrap))
        // No repeat, empty queue: autoplay takes over.
        assertEquals("r", nativeNextHint(base.copy(queue = emptyList()))?.id)
    }

    @Test
    fun duplicateIdsAreDroppedWhenParsing() {
        val arr = org.json.JSONArray()
            .put(org.json.JSONObject().put("id", "x").put("title", "One"))
            .put(org.json.JSONObject().put("id", "x").put("title", "Dup"))
            .put(org.json.JSONObject().put("id", "y").put("title", "Two"))
        assertEquals(listOf("x", "y"), Track.listFromJson(arr).map { it.id })

        val pls = org.json.JSONArray()
            .put(org.json.JSONObject().put("id", "p").put("name", "A"))
            .put(org.json.JSONObject().put("id", "p").put("name", "B"))
        assertEquals(1, Playlist.listFromJson(pls).size)
    }

    @Test
    fun crossfadeCurvesStartAndEndAtTheRightVolumes() {
        for (curve in CrossfadeCurve.entries) {
            val c = curve.wire
            assertEquals(curve.name, 1f, MediaPlaybackService.fadeOutGain(c, 0f), 0.001f)
            assertEquals(curve.name, 0f, MediaPlaybackService.fadeOutGain(c, 1f), 0.001f)
            assertEquals(curve.name, 0f, MediaPlaybackService.fadeInGain(c, 0f), 0.001f)
            assertEquals(curve.name, 1f, MediaPlaybackService.fadeInGain(c, 1f), 0.001f)
            var lastOut = 2f
            var lastIn = -1f
            for (i in 0..20) {
                val p = i / 20f
                val out = MediaPlaybackService.fadeOutGain(c, p)
                val inn = MediaPlaybackService.fadeInGain(c, p)
                assertTrue("${curve.name} fade-out must only go down", out <= lastOut)
                assertTrue("${curve.name} fade-in must only go up", inn >= lastIn)
                lastOut = out
                lastIn = inn
            }
        }
        assertEquals(CrossfadeCurve.EQUAL_POWER, CrossfadeCurve.fromWire(99))
    }

    @Test
    fun cloudSyncKeepsWhatWasJustPlayedOnTop() {
        fun t(id: String) = Track(id = id, title = id, artist = "x")
        val base = CloudSyncState(recentlyPlayed = listOf(t("a"), t("b")))
        val playedHere = CloudSyncState(recentlyPlayed = listOf(t("new"), t("a"), t("b")))
        val playedThere = CloudSyncState(recentlyPlayed = listOf(t("other"), t("a"), t("b")))

        val both = CloudSyncLogic.mergeState(base, playedHere, playedThere).recentlyPlayed.map { it.id }
        assertEquals("new", both.first())
        assertTrue("other" in both)
        val onlyThere = CloudSyncLogic.mergeState(base, base, playedThere).recentlyPlayed.map { it.id }
        assertEquals(listOf("other", "a", "b"), onlyThere)
    }

    @Test
    fun largeArtworkOnlyResizesYouTubeMusicCovers() {
        fun large(url: String) = Track(id = "i", title = "t", artist = "a", thumbnail = url).artworkLarge
        assertEquals(
            "https://lh3.googleusercontent.com/abc=w544-h544-l90-rj",
            large("https://lh3.googleusercontent.com/abc=w60-h60-l90-rj")
        )
        val video = "https://i.ytimg.com/vi/x/hq720.jpg?sqp=-oaymwEXCNUGEOADIAQ&rs=AMzJL3k"
        assertEquals(video, large(video))
    }
}
