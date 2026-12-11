package com.matej.vamus.data

import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class VamusApiClient(
    private val baseUrlProvider: () -> String
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val downloadClient: OkHttpClient = client.newBuilder()
        // The local server answers once the whole file is saved, and gives up
        // by itself when the connection stalls.
        .readTimeout(15, TimeUnit.MINUTES)
        .build()

    private val searchTrackCache = LruCache<String, List<Track>>(30)
    private val searchArtistCache = LruCache<String, List<ArtistSummary>>(30)

    fun baseUrl(): String {
        val candidate = baseUrlProvider().trim().trimEnd('/')
        return if (candidate.startsWith("http://") || candidate.startsWith("https://")) {
            candidate
        } else {
            "http://127.0.0.1:5000"
        }
    }

    fun streamUrlFor(videoId: String): String =
        "${baseUrl()}/api/stream?id=${encode(videoId)}"

    fun offlineAudioUrlFor(videoId: String): String =
        "${baseUrl()}/api/downloads/audio/${encode(videoId)}"

    private fun encode(v: String): String = URLEncoder.encode(v, "UTF-8")

    private suspend fun OkHttpClient.executeCancellable(request: Request): Response =
        suspendCancellableCoroutine { cont ->
            val call = newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) {
                        cont.resume(response)
                    } else {
                        response.close()
                    }
                }
            })
        }

    suspend fun waitForBackendReady(maxAttempts: Int = 35): Boolean = withContext(Dispatchers.IO) {
        repeat(maxAttempts) {
            try {
                val req = Request.Builder().url("${baseUrl()}/api/health").get().build()
                client.executeCancellable(req).use { resp ->
                    if (resp.isSuccessful) return@withContext true
                }
            } catch (_: Exception) {
            }
            delay(200)
        }
        false
    }

    private suspend fun getText(
        pathAndQuery: String,
        headers: Map<String, String> = emptyMap(),
        retries: Int = 1,
        useDownloadClient: Boolean = false
    ): String? = withContext(Dispatchers.IO) {
        val http = if (useDownloadClient) downloadClient else client
        val base = baseUrl()
        val isLoopback = base.contains("://127.0.0.1") || base.contains("://localhost")
        var attempt = 0
        var connectRetries = 0
        while (true) {
            try {
                val b = Request.Builder().url("$base$pathAndQuery").get()
                headers.forEach { (k, v) -> b.addHeader(k, v) }
                http.executeCancellable(b.build()).use { resp ->
                    if (resp.isSuccessful) {
                        return@withContext resp.body?.string()
                    }
                    if (resp.code in 400..499) return@withContext null
                }
            } catch (_: ConnectException) {
                if (isLoopback && connectRetries < 4) {
                    connectRetries++
                    delay(350L)
                    continue
                }
                return@withContext null
            } catch (_: Exception) {
            }
            if (attempt >= retries) break
            attempt++
            delay(300L * attempt)
        }
        null
    }

    private suspend fun postJson(
        path: String,
        body: JSONObject,
        headers: Map<String, String> = emptyMap(),
        useDownloadClient: Boolean = false
    ): String? = withContext(Dispatchers.IO) {
        val http = if (useDownloadClient) downloadClient else client
        try {
            val reqBody = body.toString().toRequestBody(jsonMediaType)
            val b = Request.Builder().url("${baseUrl()}$path").post(reqBody)
            headers.forEach { (k, v) -> b.addHeader(k, v) }
            http.executeCancellable(b.build()).use { resp ->
                resp.body?.string()
            }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun searchTracks(query: String, bypassCache: Boolean = false): List<Track> {
        val key = foldUnicode(query)
        if (key.isEmpty()) return emptyList()
        if (!bypassCache) searchTrackCache.get(key)?.let { return it }
        val text = getText("/api/search?q=${encode(query)}&type=songs") ?: return emptyList()
        val parsed = runCatching { Track.listFromJson(JSONArray(text)) }.getOrDefault(emptyList())
        if (parsed.isNotEmpty()) searchTrackCache.put(key, parsed)
        return parsed
    }

    suspend fun searchArtists(query: String, bypassCache: Boolean = false): List<ArtistSummary> {
        val key = foldUnicode(query)
        if (key.isEmpty()) return emptyList()
        if (!bypassCache) searchArtistCache.get(key)?.let { return it }
        val text = getText("/api/search?q=${encode(query)}&type=artists") ?: return emptyList()
        val parsed = runCatching {
            val arr = JSONArray(text)
            buildList {
                for (i in 0 until arr.length()) {
                    ArtistSummary.fromJson(arr.optJSONObject(i))?.let { add(it) }
                }
            }.distinctBy { "${it.id}_${it.name}" }
        }.getOrDefault(emptyList())
        if (parsed.isNotEmpty()) searchArtistCache.put(key, parsed)
        return parsed
    }

    suspend fun getSuggestions(query: String): List<String> {
        if (query.isBlank()) return emptyList()
        val text = getText("/api/suggestions?q=${encode(query)}", retries = 0) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(text)
            buildList {
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i, "").trim()
                    if (s.isNotEmpty()) add(s)
                }
            }
        }.getOrDefault(emptyList())
    }

    suspend fun getArtist(id: String = "", name: String = "", loadAll: Boolean = false): ArtistDetail? {
        val effectiveId = id.trim().ifBlank { name.trim() }
        if (effectiveId.isEmpty()) return null
        val qs = buildList {
            add("id=${encode(effectiveId)}")
            if (name.isNotBlank()) add("name=${encode(name.trim())}")
            if (loadAll) add("all=1")
        }.joinToString("&")
        val text = getText("/api/artist?$qs") ?: return null
        return runCatching {
            val obj = JSONObject(text)
            if (obj.has("error") && !obj.has("songs")) return null
            val albums = obj.optJSONArray("topAlbums")?.let { arr ->
                (0 until arr.length()).mapNotNull { AlbumSummary.fromJson(arr.optJSONObject(it)) }.distinctBy { it.id }
            } ?: emptyList()
            val singles = obj.optJSONArray("singles")?.let { arr ->
                (0 until arr.length()).mapNotNull { AlbumSummary.fromJson(arr.optJSONObject(it)) }.distinctBy { it.id }
            } ?: emptyList()
            val fallbackThumb = obj.optString("avatarFallback", "")
                .ifBlank { obj.optString("thumbnail", "") }
            ArtistDetail(
                id = obj.optString("id", id),
                name = obj.optString("name", name).ifBlank { name },
                avatar = obj.optString("avatar", "").ifBlank { fallbackThumb },
                avatarFallback = fallbackThumb,
                banner = obj.optString("banner", ""),
                songs = Track.listFromJson(obj.optJSONArray("songs")),
                hasMoreSongs = obj.optBoolean("hasMoreSongs", false),
                showingAll = loadAll,
                topAlbums = albums,
                singles = singles
            )
        }.getOrNull()
    }

    suspend fun getAlbum(albumId: String): AlbumDetail? {
        if (albumId.isBlank()) return null
        val text = getText("/api/album?id=${encode(albumId)}") ?: return null
        return runCatching {
            val obj = JSONObject(text)
            val artistObj = obj.optJSONObject("artist")
            val artistName = artistObj?.optString("name", "")
                ?.ifBlank { obj.optString("artist", "") }
                ?: obj.optString("artist", "Unknown Artist")
            val artistId = artistObj?.optString("artistId", "") ?: ""
            val thumb = obj.optString("thumbnail", "").ifBlank {
                obj.optJSONArray("thumbnails")?.let { arr ->
                    if (arr.length() > 0) arr.optJSONObject(arr.length() - 1)?.optString("url", "") else ""
                } ?: ""
            }
            val rawSongs = Track.listFromJson(obj.optJSONArray("songs")).map { t ->
                t.copy(
                    artist = if (t.artist == "Unknown Artist" && artistName.isNotBlank()) artistName else t.artist,
                    artistId = t.artistId.ifBlank { artistId },
                    thumbnail = t.thumbnail.ifBlank { thumb }
                )
            }
            AlbumDetail(
                id = obj.optString("id", albumId),
                name = obj.optString("name", "Album"),
                artistName = artistName.ifBlank { "Unknown Artist" },
                artistId = artistId,
                thumbnail = thumb,
                year = obj.optString("year", ""),
                type = obj.optString("type", "Album").ifBlank { "Album" },
                songs = rawSongs
            )
        }.getOrNull()
    }

    suspend fun getLyrics(track: Track): LyricsData {
        val text = getText(
            "/api/lyrics?track=${encode(track.title)}&artist=${encode(track.artist)}",
            retries = 0
        ) ?: return LyricsData(trackId = track.id, notFound = true)
        return runCatching {
            val obj = JSONObject(text)
            val syncedRaw = obj.optString("syncedLyrics", "")
            val plainRaw = obj.optString("plainLyrics", "")
            val parsed = parseLrc(syncedRaw)
            LyricsData(
                trackId = track.id,
                synced = parsed,
                plain = plainRaw,
                notFound = parsed.isEmpty() && plainRaw.isBlank()
            )
        }.getOrDefault(LyricsData(trackId = track.id, notFound = true))
    }

    suspend fun getRadio(
        seed: Track,
        excludeIds: Collection<String> = emptyList(),
        excludeTitles: Collection<String> = emptyList()
    ): List<Track> {
        if (seed.id.isBlank()) return emptyList()
        val qs = buildList {
            add("id=${encode(seed.id)}")
            if (seed.title.isNotBlank()) add("title=${encode(seed.title)}")
            if (seed.artist.isNotBlank() && seed.artist != "Unknown Artist") add("artist=${encode(seed.artist)}")
            val exIds = excludeIds.toList().takeLast(60).joinToString(",")
            if (exIds.isNotEmpty()) add("excludeIds=${encode(exIds)}")
            // The server splits titles on "|": titles themselves contain commas.
            val exTitles = excludeTitles.toList().takeLast(30).joinToString("|")
            if (exTitles.isNotEmpty()) add("excludeTitles=${encode(exTitles)}")
        }.joinToString("&")
        val text = getText("/api/radio?$qs", retries = 0) ?: return emptyList()
        return runCatching { Track.listFromJson(JSONArray(text)) }.getOrDefault(emptyList())
    }

    suspend fun getHomeRecommendations(
        seedIds: List<String>,
        artistNames: List<String> = emptyList(),
        refresh: Boolean = false
    ): List<Track> {
        val qs = buildList {
            if (seedIds.isNotEmpty()) add("seedIds=${encode(seedIds.take(5).joinToString(","))}")
            if (artistNames.isNotEmpty()) add("artistNames=${encode(artistNames.take(5).joinToString(","))}")
            if (refresh) add("refresh=1")
        }.joinToString("&")
        val path = if (qs.isEmpty()) "/api/home-recommendations" else "/api/home-recommendations?$qs"
        val text = getText(path, retries = 1) ?: return emptyList()
        return runCatching { Track.listFromJson(JSONArray(text)) }.getOrDefault(emptyList())
    }

    suspend fun prefetchTracks(videoIds: List<String>) {
        val clean = videoIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(5)
        if (clean.isEmpty()) return
        getText("/api/prefetch?ids=${encode(clean.joinToString(","))}", retries = 0)
    }

    suspend fun prefetchTrack(videoId: String) = prefetchTracks(listOf(videoId))

    suspend fun loadUserData(): JSONObject? {
        val text = getText("/api/user/data", retries = 2) ?: return null
        return runCatching {
            val obj = JSONObject(text)
            if (obj.optBoolean("ok", false)) obj.optJSONObject("data") else null
        }.getOrNull()
    }

    suspend fun saveUserData(payload: JSONObject): Boolean {
        val text = postJson("/api/user/sync", payload) ?: return false
        return runCatching { JSONObject(text).optBoolean("ok", false) }.getOrDefault(false)
    }

    /** Null when the backend could not be asked — distinct from "no downloads". */
    suspend fun listDownloads(): List<Track>? {
        val text = getText("/api/downloads", retries = 1) ?: return null
        return runCatching { Track.listFromJson(JSONArray(text)) }.getOrNull()
    }

    suspend fun downloadTrack(track: Track): Result<Track> {
        val body = JSONObject().apply {
            put("id", track.id)
            put("title", track.title)
            put("artist", track.artist)
            put("thumbnail", track.thumbnail)
            put("durationRaw", track.durationRaw)
            put("durationInSec", track.durationSec)
            put("artistId", track.artistId)
        }
        val text = postJson("/api/download", body, useDownloadClient = true)
            ?: return Result.failure(IllegalStateException("Download request failed"))
        return runCatching {
            val obj = JSONObject(text)
            if (obj.has("error")) {
                error(obj.optString("error", "Download failed"))
            }
            val meta = obj.optJSONObject("track") ?: obj
            Track.fromJson(meta)?.copy(
                offlineUrl = meta.optString("offlineUrl", "/api/downloads/audio/${track.id}")
            ) ?: track.copy(offlineUrl = "/api/downloads/audio/${track.id}")
        }
    }

    suspend fun deleteDownload(videoId: String): Boolean {
        val text = postJson("/api/downloads/delete", JSONObject().put("id", videoId)) ?: return false
        return runCatching { JSONObject(text).optBoolean("ok", true) }.getOrDefault(false)
    }

    suspend fun getCacheStats(audioCacheBytes: Long, audioCacheMaxBytes: Long): CacheStats? {
        val text = getText("/api/cache/stats", retries = 0) ?: return null
        return runCatching {
            val obj = JSONObject(text)
            val cachesArr = obj.optJSONArray("caches") ?: JSONArray()
            val caches = buildList {
                for (i in 0 until cachesArr.length()) {
                    val c = cachesArr.optJSONObject(i) ?: continue
                    add(
                        CacheEntryStat(
                            name = c.optString("name", ""),
                            entries = c.optInt("entries", 0),
                            maxsize = c.optInt("maxsize", 0),
                            ttlSeconds = c.optInt("ttlSeconds", 0),
                            hits = c.optInt("hits", 0),
                            misses = c.optInt("misses", 0)
                        )
                    )
                }
            }
            val dl = obj.optJSONObject("downloads")
            CacheStats(
                caches = caches,
                streamUrlEntries = obj.optInt("streamUrlEntries", 0),
                downloadedTracks = dl?.optInt("tracks", 0) ?: 0,
                downloadedBytes = dl?.optLong("bytes", 0L) ?: 0L,
                audioCacheBytes = audioCacheBytes,
                audioCacheMaxBytes = audioCacheMaxBytes
            )
        }.getOrNull()
    }

    suspend fun clearBackendCache(): Boolean {
        searchTrackCache.evictAll()
        searchArtistCache.evictAll()
        val text = postJson("/api/cache/clear", JSONObject()) ?: return false
        return runCatching { JSONObject(text).optBoolean("ok", true) }.getOrDefault(false)
    }

    suspend fun fetchDebugLogs(): List<String> {
        val text = getText("/api/debug/log", retries = 0) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(text)
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotEmpty() } }
        }.getOrDefault(emptyList())
    }

    suspend fun clearDebugLogs(): Boolean {
        val text = getText("/api/debug/clear", retries = 0) ?: return false
        return runCatching { JSONObject(text).optBoolean("ok", true) }.getOrDefault(false)
    }
}
