package com.matej.vamus.data

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.TimeUnit

data class CloudSyncState(
    val likedSongs: List<Track> = emptyList(),
    val playlists: List<Playlist> = emptyList(),
    val recentlyPlayed: List<Track> = emptyList(),
    val theme: ThemeConfig = ThemeConfig()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("likedSongs", JSONArray().apply { likedSongs.forEach { put(it.toJson()) } })
        put("playlists", JSONArray().apply { playlists.forEach { put(it.toJson()) } })
        put("recentlyPlayed", JSONArray().apply { recentlyPlayed.forEach { put(it.toJson()) } })
        put("theme", theme.toJson())
    }

    companion object {
        fun fromJson(obj: JSONObject?): CloudSyncState {
            if (obj == null) return CloudSyncState()
            val liked = Track.listFromJson(obj.optJSONArray("likedSongs"))
            val playlists = Playlist.listFromJson(obj.optJSONArray("playlists"))
            val recent = Track.listFromJson(obj.optJSONArray("recentlyPlayed"))
            val theme = ThemeConfig.fromJson(obj.optJSONObject("theme"))
            return CloudSyncState(liked, playlists, recent, theme)
        }
    }
}

/**
 * Pure-Kotlin 3-way merge & pairing codec (100% JVM unit-testable, API 24+ safe)
 * matching the semantics of Vamus desktop/web sync.js.
 */
object CloudSyncLogic {
    private const val PAIRING_PREFIX = "vamus1:"

    fun mergeTrackList(base: List<Track>, local: List<Track>, remote: List<Track>): List<Track> {
        val baseIds = base.mapTo(HashSet()) { it.id }
        val localIds = local.mapTo(HashSet()) { it.id }
        val remoteIds = remote.mapTo(HashSet()) { it.id }

        val deletedLocally = baseIds.filterTo(HashSet()) { it !in localIds }
        val deletedRemotely = baseIds.filterTo(HashSet()) { it !in remoteIds }

        val out = ArrayList<Track>()
        val seen = HashSet<String>()

        // Remote additions / surviving items first (preserving order)
        for (t in remote) {
            if (t.id in deletedLocally) continue
            if (seen.add(t.id)) out.add(t)
        }
        // Local additions / surviving items
        for (t in local) {
            if (t.id in deletedRemotely) continue
            if (seen.add(t.id)) out.add(t)
        }
        return out
    }

    /**
     * Newest-first lists. [mergeTrackList] lists its last argument first, so a
     * list changed on this device has to go there: otherwise songs just played
     * or liked land at the bottom, where the length cap then drops them.
     */
    private fun mergeNewestFirst(base: List<Track>, local: List<Track>, remote: List<Track>): List<Track> =
        if (local != base) mergeTrackList(base, remote, local) else mergeTrackList(base, local, remote)

    fun mergePlaylists(base: List<Playlist>, local: List<Playlist>, remote: List<Playlist>): List<Playlist> {
        val baseById = base.associateBy { it.id }
        val localById = local.associateBy { it.id }
        val remoteById = remote.associateBy { it.id }

        val deletedLocally = baseById.keys.filterTo(HashSet()) { it !in localById }
        val deletedRemotely = baseById.keys.filterTo(HashSet()) { it !in remoteById }

        val allIds = LinkedHashSet<String>()
        remote.forEach { allIds.add(it.id) }
        local.forEach { allIds.add(it.id) }

        val out = ArrayList<Playlist>()
        for (id in allIds) {
            if (id in deletedLocally || id in deletedRemotely) continue
            val b = baseById[id]
            val l = localById[id]
            val r = remoteById[id]
            val merged = when {
                l != null && r != null -> Playlist(
                    id = id,
                    name = if (b != null && l.name != b.name) l.name else r.name,
                    tracks = mergeTrackList(b?.tracks ?: emptyList(), l.tracks, r.tracks),
                    customCover = l.customCover.ifBlank { r.customCover },
                    customBanner = l.customBanner.ifBlank { r.customBanner },
                    customColor = l.customColor.ifBlank { r.customColor }
                )
                l != null -> l
                r != null -> r
                else -> continue
            }
            out.add(merged)
        }
        return out
    }

    fun mergeState(base: CloudSyncState?, local: CloudSyncState, remote: CloudSyncState): CloudSyncState {
        val b = base ?: CloudSyncState()
        val theme = if (base != null && local.theme != b.theme) local.theme else remote.theme
        return CloudSyncState(
            likedSongs = mergeNewestFirst(b.likedSongs, local.likedSongs, remote.likedSongs),
            playlists = mergePlaylists(b.playlists, local.playlists, remote.playlists),
            recentlyPlayed = mergeNewestFirst(b.recentlyPlayed, local.recentlyPlayed, remote.recentlyPlayed).take(60),
            theme = theme
        )
    }

    fun encodePairing(config: CloudSyncConfig): String {
        val json = JSONObject()
            .put("u", config.supabaseUrl.trim().trimEnd('/'))
            .put("k", config.anonKey.trim())
            .put("c", config.syncCode.trim())
            .toString()
        return PAIRING_PREFIX + base64Encode(json.toByteArray(StandardCharsets.UTF_8))
    }

    fun decodePairing(raw: String): CloudSyncConfig? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith(PAIRING_PREFIX)) return null
        val payload = trimmed.removePrefix(PAIRING_PREFIX).trim()
        val decoded = base64Decode(payload) ?: return null
        return runCatching {
            val obj = JSONObject(String(decoded, StandardCharsets.UTF_8))
            val u = obj.optString("u", "").trim().trimEnd('/')
            val k = obj.optString("k", "").trim()
            val c = obj.optString("c", "").trim()
            if (u.isEmpty() || k.isEmpty() || c.isEmpty()) null else CloudSyncConfig(u, k, c)
        }.getOrNull()
    }

    private const val B64_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    private fun base64Encode(input: ByteArray): String {
        val out = StringBuilder((input.size + 2) / 3 * 4)
        var i = 0
        while (i < input.size) {
            val b0 = input[i].toInt() and 0xFF
            val b1 = if (i + 1 < input.size) input[i + 1].toInt() and 0xFF else 0
            val b2 = if (i + 2 < input.size) input[i + 2].toInt() and 0xFF else 0
            val triple = (b0 shl 16) or (b1 shl 8) or b2
            out.append(B64_CHARS[(triple shr 18) and 0x3F])
            out.append(B64_CHARS[(triple shr 12) and 0x3F])
            out.append(if (i + 1 < input.size) B64_CHARS[(triple shr 6) and 0x3F] else '=')
            out.append(if (i + 2 < input.size) B64_CHARS[triple and 0x3F] else '=')
            i += 3
        }
        return out.toString()
    }

    private fun base64Decode(input: String): ByteArray? {
        val clean = input.replace(Regex("\\s+"), "").replace('-', '+').replace('_', '/')
        val padded = when (clean.length % 4) {
            0 -> clean
            2 -> "$clean=="
            3 -> "$clean="
            else -> return null
        }
        val out = ArrayList<Byte>(padded.length * 3 / 4)
        var i = 0
        while (i < padded.length) {
            val c0 = B64_CHARS.indexOf(padded[i])
            val c1 = B64_CHARS.indexOf(padded[i + 1])
            val c2 = if (padded[i + 2] == '=') -1 else B64_CHARS.indexOf(padded[i + 2])
            val c3 = if (padded[i + 3] == '=') -1 else B64_CHARS.indexOf(padded[i + 3])
            if (c0 < 0 || c1 < 0 || (padded[i + 2] != '=' && c2 < 0) || (padded[i + 3] != '=' && c3 < 0)) {
                return null
            }
            val n = (c0 shl 18) or (c1 shl 12) or ((if (c2 < 0) 0 else c2) shl 6) or (if (c3 < 0) 0 else c3)
            out.add(((n shr 16) and 0xFF).toByte())
            if (c2 >= 0) out.add(((n shr 8) and 0xFF).toByte())
            if (c3 >= 0) out.add((n and 0xFF).toByte())
            i += 4
        }
        return out.toByteArray()
    }
}

class CloudSyncManager(
    context: Context,
    private val userStore: UserStore
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val deviceId: String = prefs.getString(KEY_DEVICE_ID, null) ?: run {
        val created = "android_${UUID.randomUUID().toString().take(10)}"
        prefs.edit().putString(KEY_DEVICE_ID, created).apply()
        created
    }

    private val deviceName: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Android" }

    private val _uiState = MutableStateFlow(
        CloudSyncUiState(
            config = loadConfig(),
            status = if (loadConfig().isConfigured) "Connected" else "Not connected",
            lastSyncedAt = prefs.getLong(KEY_LAST_SYNCED, 0L)
        )
    )
    val uiState: StateFlow<CloudSyncUiState> = _uiState.asStateFlow()

    private fun loadConfig(): CloudSyncConfig = CloudSyncConfig(
        supabaseUrl = prefs.getString(KEY_URL, "") ?: "",
        anonKey = prefs.getString(KEY_KEY, "") ?: "",
        syncCode = prefs.getString(KEY_CODE, "") ?: ""
    )

    private fun loadBaseState(): CloudSyncState? {
        val raw = prefs.getString(KEY_BASE_STATE, null) ?: return null
        return runCatching { CloudSyncState.fromJson(JSONObject(raw)) }.getOrNull()
    }

    private fun saveBaseState(state: CloudSyncState) {
        prefs.edit().putString(KEY_BASE_STATE, state.toJson().toString()).apply()
    }

    fun saveConfig(config: CloudSyncConfig) {
        val clean = CloudSyncConfig(
            supabaseUrl = config.supabaseUrl.trim().trimEnd('/'),
            anonKey = config.anonKey.trim(),
            syncCode = config.syncCode.trim()
        )
        val statusMsg = when {
            clean.supabaseUrl.isNotEmpty() && !clean.supabaseUrl.startsWith("https://") ->
                "Supabase URL must start with https://"
            clean.isConfigured -> "Connected"
            else -> "Not connected"
        }
        prefs.edit()
            .putString(KEY_URL, clean.supabaseUrl)
            .putString(KEY_KEY, clean.anonKey)
            .putString(KEY_CODE, clean.syncCode)
            .apply()
        _uiState.value = _uiState.value.copy(
            config = clean,
            status = statusMsg
        )
    }

    fun disconnect() {
        prefs.edit()
            .remove(KEY_URL)
            .remove(KEY_KEY)
            .remove(KEY_CODE)
            .remove(KEY_BASE_STATE)
            .remove(KEY_LAST_SYNCED)
            .apply()
        _uiState.value = CloudSyncUiState(status = "Not connected")
    }

    private suspend fun callRpc(config: CloudSyncConfig, fnName: String, body: JSONObject): String? =
        withContext(Dispatchers.IO) {
            if (!config.isConfigured) return@withContext null
            val url = "${config.supabaseUrl}/rest/v1/rpc/$fnName"
            if (!url.startsWith("https://")) return@withContext null
            try {
                val req = Request.Builder()
                    .url(url)
                    .addHeader("apikey", config.anonKey)
                    .addHeader("Authorization", "Bearer ${config.anonKey}")
                    .addHeader("Content-Type", "application/json")
                    .post(body.toString().toRequestBody(jsonType))
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string() else null
                }
            } catch (_: Exception) {
                null
            }
        }

    suspend fun syncNow(): Boolean {
        val cfg = _uiState.value.config
        if (!cfg.isConfigured) return false
        if (!cfg.supabaseUrl.startsWith("https://")) {
            _uiState.value = _uiState.value.copy(
                isSyncing = false,
                status = "Supabase URL must start with https://"
            )
            return false
        }
        _uiState.value = _uiState.value.copy(isSyncing = true, status = "Syncing...")

        val pulledRaw = callRpc(cfg, "vamus_pull", JSONObject().put("p_code", cfg.syncCode))
        if (pulledRaw == null) {
            _uiState.value = _uiState.value.copy(isSyncing = false, status = "Sync failed (check credentials)")
            return false
        }

        val local = userStore.toCloudSyncState()
        val base = loadBaseState()
        val remoteState = parsePulledState(pulledRaw)
        val merged = if (remoteState != null) {
            CloudSyncLogic.mergeState(base, local, remoteState)
        } else {
            local
        }

        userStore.applyCloudSyncState(merged)
        val pushBody = JSONObject()
            .put("p_code", cfg.syncCode)
            .put("p_state", merged.toJson())
        val pushed = callRpc(cfg, "vamus_push", pushBody)
        val now = System.currentTimeMillis()
        if (pushed != null) {
            saveBaseState(merged)
            prefs.edit().putLong(KEY_LAST_SYNCED, now).apply()
            _uiState.value = _uiState.value.copy(
                isSyncing = false,
                status = "Synced",
                lastSyncedAt = now
            )
            return true
        }
        _uiState.value = _uiState.value.copy(isSyncing = false, status = "Push failed")
        return false
    }

    private fun parsePulledState(raw: String): CloudSyncState? = runCatching {
        val trimmed = raw.trim()
        if (trimmed == "null" || trimmed.isEmpty() || trimmed == "[]") return null
        val root = if (trimmed.startsWith("[")) {
            JSONArray(trimmed).optJSONObject(0)
        } else {
            JSONObject(trimmed)
        } ?: return null
        val stateObj = root.optJSONObject("state") ?: root
        if (!stateObj.has("likedSongs") && !stateObj.has("playlists") && !stateObj.has("recentlyPlayed")) {
            return null
        }
        CloudSyncState.fromJson(stateObj)
    }.getOrNull()

    suspend fun pushNowPlaying(track: Track, positionSec: Int, isPlaying: Boolean) {
        val cfg = _uiState.value.config
        if (!cfg.isConfigured) return
        val payload = JSONObject()
            .put("track", track.toJson())
            .put("position", positionSec)
            .put("isPlaying", isPlaying)
            .put("deviceId", deviceId)
            .put("deviceName", deviceName)
            .put("updatedAt", System.currentTimeMillis())
        callRpc(
            cfg,
            "vamus_set_now_playing",
            JSONObject()
                .put("p_code", cfg.syncCode)
                .put("p_now_playing", payload)
        )
    }

    suspend fun fetchRemoteNowPlaying(): NowPlayingResume? {
        val cfg = _uiState.value.config
        if (!cfg.isConfigured) return null
        val raw = callRpc(cfg, "vamus_get_now_playing", JSONObject().put("p_code", cfg.syncCode)) ?: return null
        return runCatching {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed == "null" || trimmed == "[]") return null
            val root = if (trimmed.startsWith("[")) JSONArray(trimmed).optJSONObject(0) else JSONObject(trimmed)
            val np = root?.optJSONObject("now_playing") ?: root ?: return null
            if (np.optString("deviceId", "") == deviceId) return null
            val updatedAt = np.optLong("updatedAt", 0L)
            // Only offer resume if fresh within last 6 hours
            if (updatedAt > 0 && System.currentTimeMillis() - updatedAt > 6 * 3600 * 1000L) return null
            val track = Track.fromJson(np.optJSONObject("track")) ?: return null
            NowPlayingResume(
                track = track,
                positionSec = np.optInt("position", 0).coerceAtLeast(0),
                deviceName = np.optString("deviceName", "Another device").ifBlank { "Another device" },
                updatedAt = updatedAt
            )
        }.getOrNull()
    }

    companion object {
        private const val PREFS_NAME = "vamus_cloud_sync"
        private const val KEY_URL = "supabase_url"
        private const val KEY_KEY = "supabase_key"
        private const val KEY_CODE = "sync_code"
        private const val KEY_BASE_STATE = "base_state"
        private const val KEY_LAST_SYNCED = "last_synced_at"
        private const val KEY_DEVICE_ID = "device_id"
    }
}
