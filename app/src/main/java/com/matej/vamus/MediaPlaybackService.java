package com.matej.vamus;

import android.app.Notification;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.SeekParameters;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;

/**
 * Audio playback service backed by ExoPlayer (Media3).
 *
 * Why ExoPlayer instead of MediaPlayer:
 *  - YouTube stream URLs are throttled to ~2x realtime. MediaPlayer insists on
 *    buffering ~10s before it starts, so first sound took ~7s. ExoPlayer lets us
 *    start after a 1s buffer (see the LoadControl below).
 *  - ExoPlayer follows http->https redirects itself (setAllowCrossProtocolRedirects),
 *    so we can hand it the local Flask endpoint directly.
 *  - ExoPlayer's getCurrentPosition/getDuration don't corrupt state when called
 *    off the player thread — but they DO require single-threaded access, so the
 *    JS bridge reads cached values updated by a main-thread ticker instead.
 */
@OptIn(markerClass = UnstableApi.class)
public class MediaPlaybackService extends Service {
    private static final int NOTIFICATION_ID = 1001;

    private static final int MAX_SAME_TRACK_RETRIES = 3;
    // Connection drops (tunnel, Wi-Fi handover, backend still booting) retry
    // the same track with growing delays instead of skipping: skipping used to
    // burn through up to six queued songs during a ten-second outage.
    private static final int MAX_CONNECTIVITY_RETRIES = 8;
    private static final int MAX_CONSECUTIVE_SKIPS = 6;
    private static final long MIN_PLAYED_MS_FOR_SUCCESS = 5000;
    private static final long RETRY_DELAY_MS = 700;

    private static MediaPlaybackService instance;
    private static SimpleCache audioCache;

    /** Audio disk cache budget. Evicted least-recently-used first. */
    public static final long AUDIO_CACHE_BYTES = 250 * 1024 * 1024L;   // 250 MB

    /**
     * Shared on-disk audio cache.
     *
     * This is created once per process. Opening a second SimpleCache over the
     * same directory throws, so the crossfade player and the main player must
     * both go through here.
     */
    private static synchronized SimpleCache getCache(android.content.Context context) {
        if (audioCache == null && context != null) {
            try {
                java.io.File cacheDir = new java.io.File(context.getCacheDir(), "media_cache");
                LeastRecentlyUsedCacheEvictor evictor =
                        new LeastRecentlyUsedCacheEvictor(AUDIO_CACHE_BYTES);
                audioCache = new SimpleCache(cacheDir, evictor,
                        new StandaloneDatabaseProvider(context.getApplicationContext()));
            } catch (Exception e) {
                dbg("Failed to initialize SimpleCache: " + e);
            }
        }
        return audioCache;
    }

    private static DefaultHttpDataSource.Factory newHttpFactory() {
        return new DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(30000)
                .setReadTimeoutMs(30000)
                .setUserAgent("Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36");
    }

    /** Network source for streams: http(s) with open-ended reads split into ranges. */
    private static androidx.media3.datasource.DataSource.Factory newNetworkFactory(android.content.Context context) {
        final androidx.media3.datasource.DataSource.Factory base =
                new androidx.media3.datasource.DefaultDataSource.Factory(context, newHttpFactory());
        return new androidx.media3.datasource.DataSource.Factory() {
            @Override public androidx.media3.datasource.DataSource createDataSource() {
                return new ChunkedRangeDataSource(base.createDataSource());
            }
        };
    }

    /**
     * Reads a stream as a series of bounded Range requests.
     *
     * googlevideo throttles open-ended requests ("Range: bytes=N-") to roughly
     * 2x realtime, but serves bounded ranges at full line speed (measured: 4 MB
     * in under a second vs ~35 KB/s open-ended). ExoPlayer only ever asks for
     * open-ended reads, so the buffer filled at a crawl: slow starts, stalls on
     * any network hiccup, and forward seeks that waited on the network. Each
     * open-ended read is served here as consecutive 4 MB ranges against the
     * already-redirected googlevideo URL.
     *
     * Falls back to a plain pass-through whenever the server does not answer
     * with a Content-Range (e.g. offline files served whole).
     */
    static final class ChunkedRangeDataSource implements androidx.media3.datasource.DataSource {
        static final long CHUNK_BYTES = 4L * 1024 * 1024;

        private final androidx.media3.datasource.DataSource upstream;
        private androidx.media3.datasource.DataSpec spec;
        private android.net.Uri chunkUri;
        private long position;
        private long end;             // exclusive; C.LENGTH_UNSET while unknown
        private long chunkRemaining;
        private boolean passthrough;
        private boolean upstreamOpen;

        ChunkedRangeDataSource(androidx.media3.datasource.DataSource upstream) {
            this.upstream = upstream;
        }

        @Override
        public void addTransferListener(androidx.media3.datasource.TransferListener listener) {
            upstream.addTransferListener(listener);
        }

        @Override
        public long open(androidx.media3.datasource.DataSpec dataSpec) throws java.io.IOException {
            spec = dataSpec;
            chunkUri = dataSpec.uri;
            position = dataSpec.position;
            end = dataSpec.length == C.LENGTH_UNSET ? C.LENGTH_UNSET : dataSpec.position + dataSpec.length;
            passthrough = isOfflineUrl(String.valueOf(dataSpec.uri));
            if (passthrough) {
                upstreamOpen = true;
                return upstream.open(dataSpec);
            }
            openChunk();
            long total = parseTotalLength(upstream.getResponseHeaders());
            if (total == C.LENGTH_UNSET) {
                // Not a ranged response, so the bounded request would cut the
                // stream short: reopen exactly as asked and pass reads through.
                passthrough = true;
                upstreamOpen = false;
                upstream.close();
                long len = upstream.open(dataSpec);
                upstreamOpen = true;
                return len;
            }
            // Later chunks go straight to the final (post-redirect) URL.
            android.net.Uri finalUri = upstream.getUri();
            if (finalUri != null) chunkUri = finalUri;
            if (end == C.LENGTH_UNSET || end > total) end = total;
            return end - dataSpec.position;
        }

        private void openChunk() throws java.io.IOException {
            if (upstreamOpen) {
                upstreamOpen = false;
                upstream.close();
            }
            long chunkEnd = position + CHUNK_BYTES;
            if (end != C.LENGTH_UNSET) chunkEnd = Math.min(chunkEnd, end);
            androidx.media3.datasource.DataSpec chunk = spec.buildUpon()
                    .setUri(chunkUri)
                    .setPosition(position)
                    .setLength(chunkEnd - position)
                    .build();
            long opened = upstream.open(chunk);
            upstreamOpen = true;
            chunkRemaining = opened != C.LENGTH_UNSET ? opened : chunkEnd - position;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws java.io.IOException {
            if (length == 0) return 0;
            if (passthrough) return upstream.read(buffer, offset, length);
            if (position >= end) return C.RESULT_END_OF_INPUT;
            boolean freshChunk = false;
            if (chunkRemaining <= 0) {
                openChunk();
                freshChunk = true;
            }
            int n = upstream.read(buffer, offset, (int) Math.min(length, chunkRemaining));
            if (n == C.RESULT_END_OF_INPUT) {
                // A chunk that came back short continues in a new one; a chunk
                // that is empty from the start means the server has no more.
                if (freshChunk) return C.RESULT_END_OF_INPUT;
                chunkRemaining = 0;
                return read(buffer, offset, length);
            }
            position += n;
            chunkRemaining -= n;
            return n;
        }

        @Override
        public android.net.Uri getUri() {
            return upstream.getUri();
        }

        @Override
        public java.util.Map<String, java.util.List<String>> getResponseHeaders() {
            return upstream.getResponseHeaders();
        }

        @Override
        public void close() throws java.io.IOException {
            spec = null;
            if (upstreamOpen) {
                upstreamOpen = false;
                upstream.close();
            }
        }

        /** Total size from "Content-Range: bytes a-b/TOTAL", or C.LENGTH_UNSET. */
        static long parseTotalLength(java.util.Map<String, java.util.List<String>> headers) {
            if (headers == null) return C.LENGTH_UNSET;
            for (java.util.Map.Entry<String, java.util.List<String>> e : headers.entrySet()) {
                if (e.getKey() == null || !"content-range".equalsIgnoreCase(e.getKey())) continue;
                for (String v : e.getValue()) {
                    int slash = v == null ? -1 : v.lastIndexOf('/');
                    if (slash < 0) continue;
                    try {
                        return Long.parseLong(v.substring(slash + 1).trim());
                    } catch (NumberFormatException ignored) {}
                }
            }
            return C.LENGTH_UNSET;
        }
    }

    /** Bytes of the next track pulled to disk ahead of time (~40-90s of audio). */
    private static final long PRECACHE_BYTES = 1536 * 1024L;
    private static final java.util.concurrent.ExecutorService precacheExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private static volatile String lastPrecachedKey = null;

    /**
     * Writes the first ~1.5 MB of a stream into the shared audio cache.
     *
     * The track's URL is only resolved by the backend ahead of time; the
     * audio itself was fetched from scratch when the track started, which put
     * a network round trip plus ExoPlayer's initial buffer into every track
     * change and let a crossfade's outgoing song end before the incoming one
     * was audible. With the head on disk, the next track starts from local
     * storage and the network catches up behind it.
     */
    public static void precacheHead(android.content.Context context, final String url) {
        if (url == null || url.isEmpty() || isOfflineUrl(url)) return;
        final SimpleCache cache = getCache(context);
        if (cache == null) return;
        final String key = "vamus:" + shortId(url);
        if (key.equals(lastPrecachedKey)) return;
        lastPrecachedKey = key;
        final android.content.Context appCtx = context.getApplicationContext();
        precacheExecutor.execute(new Runnable() {
            @Override public void run() {
                try {
                    if (cache.getCachedBytes(key, 0, PRECACHE_BYTES) >= PRECACHE_BYTES) return;
                    CacheDataSource source = new CacheDataSource.Factory()
                            .setCache(cache)
                            .setUpstreamDataSourceFactory(newNetworkFactory(appCtx))
                            .setCacheKeyFactory(VAMUS_CACHE_KEY_FACTORY)
                            .createDataSource();
                    androidx.media3.datasource.DataSpec spec = new androidx.media3.datasource.DataSpec.Builder()
                            .setUri(url)
                            .setPosition(0)
                            .setLength(PRECACHE_BYTES)
                            .build();
                    new androidx.media3.datasource.cache.CacheWriter(source, spec, null, null).cache();
                    dbg("precached head id=" + shortId(url));
                } catch (Exception e) {
                    // Best effort: playback simply streams it as before.
                    if (key.equals(lastPrecachedKey)) lastPrecachedKey = null;
                    dbg("precache failed id=" + shortId(url) + ": " + e);
                }
            }
        });
    }

    /** Bytes currently held by the audio cache, or -1 on error. */
    public static long getAudioCacheBytes() {
        return getAudioCacheBytes(null);
    }

    public static long getAudioCacheBytes(android.content.Context context) {
        try {
            if (audioCache != null) return audioCache.getCacheSpace();
            if (context != null) {
                java.io.File dir = new java.io.File(context.getCacheDir(), "media_cache");
                return dir.exists() ? folderSizeBytes(dir) : 0L;
            }
            return -1;
        } catch (Exception e) {
            return -1;
        }
    }

    private static long folderSizeBytes(java.io.File dir) {
        long sum = 0L;
        java.io.File[] files = dir.listFiles();
        if (files == null) return 0L;
        for (java.io.File f : files) {
            sum += f.isDirectory() ? folderSizeBytes(f) : f.length();
        }
        return sum;
    }

    /**
     * Drop every cached audio chunk.
     *
     * Keys are removed one at a time rather than deleting the directory,
     * because SimpleCache holds an open index over it - wiping the folder
     * underneath a live instance corrupts that index and breaks playback until
     * the process restarts.
     */
    public static synchronized int clearAudioCache() {
        if (audioCache == null) return 0;
        int removed = 0;
        try {
            for (String key : new java.util.HashSet<>(audioCache.getKeys())) {
                for (androidx.media3.datasource.cache.CacheSpan span : audioCache.getCachedSpans(key)) {
                    try {
                        audioCache.removeSpan(span);
                        removed++;
                    } catch (Exception ignored) {}
                }
            }
        } catch (Exception e) {
            dbg("clearAudioCache error: " + e);
        }
        return removed;
    }

    public static synchronized int clearAudioCache(android.content.Context context) {
        if (audioCache != null) return clearAudioCache();
        if (context == null) return 0;
        java.io.File dir = new java.io.File(context.getCacheDir(), "media_cache");
        return dir.exists() ? deleteChildrenCount(dir) : 0;
    }

    private static int deleteChildrenCount(java.io.File dir) {
        int count = 0;
        java.io.File[] files = dir.listFiles();
        if (files == null) return 0;
        for (java.io.File f : files) {
            if (f.isDirectory()) {
                count += deleteChildrenCount(f);
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            } else if (f.delete()) {
                count++;
            }
        }
        return count;
    }
    /**
     * Cache key derived from the track id rather than the full URL.
     *
     * Playback URLs are not stable: the error path retries with `&refresh=1`
     * and the JS layer appends a `&t=<timestamp>` cache-buster. Keying on the
     * raw URL would file each of those as a separate cache entry, so a retried
     * track would be downloaded again and stored twice while the copy already
     * on disk went unused. Keying on the id means every variant of the same
     * song shares one entry.
     *
     */
    private static final androidx.media3.datasource.cache.CacheKeyFactory VAMUS_CACHE_KEY_FACTORY =
            new androidx.media3.datasource.cache.CacheKeyFactory() {
                @Override
                public String buildCacheKey(androidx.media3.datasource.DataSpec dataSpec) {
                    if (dataSpec.key != null) return dataSpec.key;
                    String url = dataSpec.uri != null ? dataSpec.uri.toString() : "";
                    String id = shortId(url);
                    return (id != null && !id.isEmpty()) ? "vamus:" + id : url;
                }
            };

    /** True for URLs served from the offline downloads folder. */
    private static boolean isOfflineUrl(String url) {
        return url != null && url.contains("/api/downloads/audio/");
    }

    /**
     * Chooses per-request whether to go through the disk cache.
     *
     * Offline downloads are already complete files on disk; running them
     * through the media cache would store the same audio a second time and
     * evict genuinely useful stream data to do it. The decision can only be
     * made once the URI is known, which is at open() time rather than at
     * factory time — hence this small delegating source.
     */
    private static final class CacheBypassingDataSource
            implements androidx.media3.datasource.DataSource {
        private final androidx.media3.datasource.DataSource cached;
        private final androidx.media3.datasource.DataSource direct;
        private androidx.media3.datasource.DataSource active;

        CacheBypassingDataSource(androidx.media3.datasource.DataSource cached,
                                 androidx.media3.datasource.DataSource direct) {
            this.cached = cached;
            this.direct = direct;
        }

        @Override
        public void addTransferListener(androidx.media3.datasource.TransferListener listener) {
            cached.addTransferListener(listener);
            direct.addTransferListener(listener);
        }

        @Override
        public long open(androidx.media3.datasource.DataSpec dataSpec) throws java.io.IOException {
            String url = dataSpec.uri != null ? dataSpec.uri.toString() : "";
            active = isOfflineUrl(url) ? direct : cached;
            return active.open(dataSpec);
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws java.io.IOException {
            return active.read(buffer, offset, length);
        }

        @Override
        public android.net.Uri getUri() {
            return active != null ? active.getUri() : null;
        }

        @Override
        public java.util.Map<String, java.util.List<String>> getResponseHeaders() {
            return active != null ? active.getResponseHeaders() : java.util.Collections.emptyMap();
        }

        @Override
        public void close() throws java.io.IOException {
            if (active != null) {
                try {
                    active.close();
                } finally {
                    active = null;
                }
            }
        }
    }

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private boolean isForeground = false;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private ExoPlayer player;
    // During a crossfade `player` is already the INCOMING track (so pause,
    // seek, errors and auto-advance all act on the new song) and the outgoing
    // one lives here until its fade-out finishes. The outgoing fade runs on its
    // own clock from the moment the crossfade starts: it used to wait for the
    // incoming stream to buffer, so a slow start let the old song play at full
    // volume to its very end and the fade never happened.
    private ExoPlayer fadingOutPlayer;
    private float fadingOutStartGain = 1f;
    // The in-flight crossfade volume ramp, non-null only while a fade runs.
    // Cancellable so a newer play() can abandon it.
    private Runnable crossfadeRamp;
    private float currentVolume = 1.0f;

    // Crossfade preferences mirrored from the app settings, so the service can
    // also crossfade on its own while the UI is gone (app swiped away).
    public static final int CURVE_EQUAL_POWER = 0;
    public static final int CURVE_LINEAR = 1;
    public static final int CURVE_SMOOTH = 2;
    public static final int CURVE_PUNCHY = 3;
    private static volatile boolean crossfadeEnabled = false;
    private static volatile int crossfadeDurationMs = 5000;
    private static volatile int crossfadeCurve = CURVE_EQUAL_POWER;
    private static volatile boolean crossfadeOnSkip = false;
    private String nativeFadeTriggeredUrl = null;

    /** A skip blends quickly; a full-length fade on every tap feels laggy. */
    public static final int MAX_SKIP_FADE_MS = 3000;

    public static void setCrossfadePrefs(boolean enabled, int durationMs, int curve, boolean onSkip) {
        crossfadeOnSkip = onSkip;
        crossfadeEnabled = enabled;
        crossfadeDurationMs = Math.max(500, durationMs);
        crossfadeCurve = curve;
    }

    /** Gain of the outgoing song at fade progress p (0..1). */
    public static float fadeOutGain(int curve, float p) {
        p = Math.max(0f, Math.min(1f, p));
        switch (curve) {
            case CURVE_LINEAR: return 1f - p;
            case CURVE_SMOOTH: return 1f - p * p * (3f - 2f * p);
            case CURVE_PUNCHY: return (1f - p) * (1f - p) * (1f - p);
            default: return (float) Math.cos(p * Math.PI / 2.0);
        }
    }

    /** Gain of the incoming song at fade progress p (0..1). */
    public static float fadeInGain(int curve, float p) {
        p = Math.max(0f, Math.min(1f, p));
        switch (curve) {
            case CURVE_LINEAR: return p;
            case CURVE_SMOOTH: return p * p * (3f - 2f * p);
            case CURVE_PUNCHY: return 1f - (1f - p) * (1f - p) * (1f - p);
            default: return (float) Math.sin(p * Math.PI / 2.0);
        }
    }

    private long currentTrackStartMs = 0;
    private boolean startReported = false;
    private String currentUrl = null;
    private int sameTrackRetries = 0;
    private int consecutiveSkips = 0;

    // Position/duration are read from the JS bridge on a binder thread; ExoPlayer
    // must only be touched on the main thread, so a main-thread ticker caches
    // these and the bridge returns the cached values.
    private volatile long cachedPositionMs = 0;
    private volatile long cachedDurationMs = 0;
    private Runnable positionTicker;

    // Pending retry/advance runnable so a fresh play() can cancel it precisely
    // (without also cancelling the position ticker).
    private Runnable pendingAction;

    public static MediaPlaybackService getInstance() {
        return instance;
    }

    // ----------------------------------------------------------------- logging
    private static volatile boolean debugLoggingEnabled = false;
    private static final java.util.concurrent.ExecutorService dbgExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    public static void setDebugLoggingEnabled(boolean enabled) {
        debugLoggingEnabled = enabled;
    }

    static void dbg(final String msg) {
        if (!debugLoggingEnabled) return;
        dbgExecutor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    PlaybackBridge bridge = PlaybackBridge.getInstance();
                    String base = (bridge != null) ? bridge.getApiBaseUrl() : "http://127.0.0.1:5000";
                    String u = base + "/api/debug/push?m="
                            + java.net.URLEncoder.encode("[native] " + msg, "UTF-8");
                    java.net.HttpURLConnection c =
                            (java.net.HttpURLConnection) new java.net.URL(u).openConnection();
                    c.setConnectTimeout(2000);
                    c.setReadTimeout(2000);
                    c.getResponseCode();
                    c.disconnect();
                } catch (Exception ignored) {}
            }
        });
    }

    private static String shortId(String url) {
        if (url == null) return "null";
        int i = url.indexOf("id=");
        if (i >= 0) {
            String s = url.substring(i + 3);
            int amp = s.indexOf('&');
            return amp >= 0 ? s.substring(0, amp) : s;
        }
        // Offline playback uses /api/downloads/audio/<videoId>, which has no
        // "id=" query param. Returning a URL prefix here made the radio seed
        // garbage whenever a downloaded track finished.
        int slash = url.lastIndexOf('/');
        if (slash >= 0 && slash < url.length() - 1) {
            String tail = url.substring(slash + 1);
            int q = tail.indexOf('?');
            if (q >= 0) tail = tail.substring(0, q);
            if (!tail.isEmpty()) return tail;
        }
        return url.substring(0, Math.min(40, url.length()));
    }

    // -------------------------------------------------------------- lifecycle
    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;

        PowerManager powerManager = (PowerManager) getSystemService(POWER_SERVICE);
        if (powerManager != null) {
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Vamus::PlaybackWakeLock");
            wakeLock.setReferenceCounted(false);
        }

        WifiManager wifiManager = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wifiManager != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                wifiLock = wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Vamus::PlaybackWifiLock");
            } else {
                wifiLock = wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL, "Vamus::PlaybackWifiLock");
            }
            wifiLock.setReferenceCounted(false);
        }
    }

    private void acquireLocks() {
        try {
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
        } catch (Exception ignored) {}
        try {
            if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
        } catch (Exception ignored) {}
    }

    private void releaseLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {}
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) {}
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        ensureForeground();
        String action = intent != null ? intent.getAction() : null;
        if (action == null) return START_NOT_STICKY;
        switch (action) {
            case "STOP_FOREGROUND": stopSelfSafely(); break;
            // Notification buttons post straight to the service. They used to
            // be Activity PendingIntents, so tapping Next also yanked the app
            // to the foreground.
            case "ACTION_NEXT": skipToNext(); break;
            case "ACTION_PREV": skipToPrevious(); break;
            case "ACTION_PLAY_PAUSE": togglePlayPause(); break;
            default: break;
        }
        // Not sticky: the queue lives in memory, so a service the system
        // restarted after killing the app has nothing to play and would only
        // leave a "Loading playback..." notification behind.
        return START_NOT_STICKY;
    }

    /** Swiped from recents: keep playing if music is on, otherwise leave nothing behind. */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (!cachedIsPlaying) stopSelfSafely();
        super.onTaskRemoved(rootIntent);
    }

    public boolean isForegroundActive() {
        return isForeground;
    }

    public void promoteToForeground(Notification notification) {
        if (notification == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
            isForeground = true;
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void ensureForeground() {
        if (isForeground) return;
        PlaybackBridge bridge = PlaybackBridge.getInstance();
        Notification notification = bridge != null ? bridge.getLastNotification() : null;
        if (notification == null) {
            Notification.Builder builder;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder = new Notification.Builder(this, "vamus_media_channel");
            } else {
                builder = new Notification.Builder(this);
            }
            builder.setContentTitle("Vamus")
                    .setContentText("Loading playback...")
                    .setSmallIcon(R.drawable.ic_notification_vamus)
                    .setOngoing(true);
            notification = builder.build();
        }
        promoteToForeground(notification);
    }

    private void stopSelfSafely() {
        mainHandler.removeCallbacksAndMessages(null);
        pendingAction = null;
        positionTicker = null;
        crossfadeRamp = null;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        releasePlayers();
        currentUrl = null;
        sameTrackRetries = 0;
        consecutiveSkips = 0;
        currentTrackStartMs = 0;
        isForeground = false;
        stopSelf();
    }

    // ----------------------------------------------------------- ExoPlayer
    private static final androidx.media3.common.AudioAttributes MUSIC_ATTRIBUTES =
            new androidx.media3.common.AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build();

    private ExoPlayer buildPlayer() {
        // Fast playback startup (1000ms buffer) and solid re-buffering (1000ms buffer with 30s back-buffer for instant back-seeking).
        DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                        /* minBufferMs= */ 15000,
                        /* maxBufferMs= */ 60000,
                        /* bufferForPlaybackMs= */ 1000,
                        /* bufferForPlaybackAfterRebufferMs= */ 1000)
                .setBackBuffer(30000, true)
                .build();

        androidx.media3.datasource.DataSource.Factory dataSourceFactory = newNetworkFactory(this);

        // Put the LRU disk cache in front of the network.
        //
        // This cache was previously constructed but never attached to
        // anything, so despite the 250 MB budget nothing was ever cached:
        // replaying a song you just heard, or scrubbing backwards in it,
        // re-downloaded the audio every time. Wiring it in means a track
        // played once is served from disk afterwards — instant seeking, no
        // repeat data cost, and it keeps playing across a brief connection
        // drop.
        //
        // FLAG_IGNORE_CACHE_ON_ERROR keeps a cache fault from being fatal:
        // playback falls through to the network instead of failing.
        SimpleCache cache = getCache(this);
        if (cache != null) {
            final androidx.media3.datasource.DataSource.Factory upstream = dataSourceFactory;
            final CacheDataSource.Factory cachedFactory = new CacheDataSource.Factory()
                    .setCache(cache)
                    .setUpstreamDataSourceFactory(upstream)
                    .setCacheKeyFactory(VAMUS_CACHE_KEY_FACTORY)
                    .setCacheWriteDataSinkFactory(
                            new androidx.media3.datasource.cache.CacheDataSink.Factory()
                                    .setCache(cache)
                                    // 5 MB fragments: small enough that a
                                    // partially played track still caches what
                                    // was heard, large enough to avoid churn.
                                    .setFragmentSize(5 * 1024 * 1024L))
                    .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR);

            dataSourceFactory = new androidx.media3.datasource.DataSource.Factory() {
                @Override
                public androidx.media3.datasource.DataSource createDataSource() {
                    return new CacheBypassingDataSource(
                            cachedFactory.createDataSource(), upstream.createDataSource());
                }
            };
        }

        ExoPlayer p = new ExoPlayer.Builder(this)
                .setLoadControl(loadControl)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(dataSourceFactory))
                .setAudioAttributes(MUSIC_ATTRIBUTES, true)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_NETWORK)
                .build();
        p.setSeekParameters(SeekParameters.CLOSEST_SYNC);
        p.setVolume(currentVolume);
        return p;
    }

    private final Player.Listener mainListener = new Player.Listener() {
        @Override
        public void onPlaybackStateChanged(int state) {
            PlaybackBridge bridge = PlaybackBridge.getInstance();
            if (state == Player.STATE_READY) {
                if (!startReported) {
                    startReported = true;
                    currentTrackStartMs = System.currentTimeMillis();
                    long dur = player != null ? player.getDuration() : 0;
                    dbg("PREPARED -> playing (dur=" + (dur == C.TIME_UNSET ? -1 : dur) + "ms)");
                }
                if (player != null) {
                    boolean active = player.getPlayWhenReady();
                    long pos = Math.max(0L, player.getCurrentPosition());
                    long dur = player.getDuration();
                    long validDur = (dur == C.TIME_UNSET || dur < 0L) ? 0L : dur;
                    cachedPositionMs = pos;
                    cachedIsPlaying = active;
                    if (validDur > 0 && validDur != cachedDurationMs) {
                        cachedDurationMs = validDur;
                        if (bridge != null) bridge.updateNativeDuration(validDur);
                    }
                    if (bridge != null) {
                        bridge.notifyTick(cachedPositionMs, cachedDurationMs, active, false);
                        // The session was told "playing from 0" when the song
                        // was requested; without this the lock screen runs
                        // ahead by however long the stream took to start.
                        bridge.publishPlaybackState(active, cachedPositionMs, cachedDurationMs);
                    }
                }
            } else if (state == Player.STATE_BUFFERING) {
                if (player != null) {
                    boolean active = player.getPlayWhenReady();
                    long pos = Math.max(0L, player.getCurrentPosition());
                    cachedPositionMs = pos;
                    cachedIsPlaying = active;
                    if (bridge != null) {
                        bridge.notifyTick(cachedPositionMs, cachedDurationMs, active, true);
                    }
                }
            } else if (state == Player.STATE_ENDED) {
                // Distinguish a track that genuinely reached its end from a
                // stream that died early and also reports ENDED. Without this,
                // any track shorter than the 5s "really played" threshold was
                // treated as a failure and replayed up to three times.
                boolean nearEnd = false;
                try {
                    if (player != null) {
                        long dur = player.getDuration();
                        long pos = player.getCurrentPosition();
                        nearEnd = dur != C.TIME_UNSET && dur > 0 && pos >= dur - 1500;
                    }
                } catch (Exception ignored) {}
                dbg("onCompletion nearEnd=" + nearEnd);
                onTrackFinished(false, nearEnd);
            }
        }

        @Override
        public void onPlaybackSuppressionReasonChanged(int reason) {
            syncFadingOutPlayer();
        }

        @Override
        public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
            syncFadingOutPlayer();
            PlaybackBridge bridge = PlaybackBridge.getInstance();
            if (!playWhenReady) {
                if (player != null) {
                    cachedPositionMs = Math.max(0L, player.getCurrentPosition());
                }
                cachedIsPlaying = false;
                stopPositionTicker();
                releaseLocks();
                if (bridge != null) {
                    bridge.publishPlaybackState(false, cachedPositionMs, cachedDurationMs);
                    bridge.notifyPlaybackToggled(false);
                }
            } else if (reason != Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) {
                acquireLocks();
                cachedIsPlaying = true;
                startPositionTicker();
                if (bridge != null) {
                    bridge.publishPlaybackState(true, cachedPositionMs, cachedDurationMs);
                    bridge.notifyPlaybackToggled(true);
                }
            }
        }

        @Override
        public void onPlayerError(PlaybackException error) {
            dbg("ExoPlayer error: " + error.getErrorCodeName() + " (" + error.errorCode + ") "
                    + (error.getMessage() != null ? error.getMessage() : ""));
            lastErrorWasConnectivity = isConnectivityError(error);
            releasePlayers();
            onTrackFinished(true, false);
        }
    };

    private boolean lastErrorWasConnectivity = false;
    // Only source (2xxx IO) errors can mean a dead stream URL; a decoder glitch
    // retried with refresh=1 paid ~1.5 s of needless backend re-resolution.
    private boolean lastErrorNeedsFreshUrl = true;

    private boolean isConnectivityError(PlaybackException error) {
        int code = error.errorCode;
        lastErrorNeedsFreshUrl = code / 1000 == 2;
        if (code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                || code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT) {
            return true;
        }
        return !isOfflineUrl(currentUrl) && !isOnline();
    }

    private boolean isOnline() {
        try {
            android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            android.net.Network network = cm.getActiveNetwork();
            if (network == null) return false;
            android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            return caps != null && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Exception e) {
            return true;
        }
    }

    /** Entry point called from JS/native. Always runs on the main thread. */
    public void play(final String url, final boolean isCrossfade, final int crossfadeDurationMs) {
        play(url, isCrossfade, crossfadeDurationMs, 0L);
    }

    public void play(final String url, final boolean isCrossfade, final int crossfadeDurationMs,
                     final long startPositionMs) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(new Runnable() {
                @Override public void run() { play(url, isCrossfade, crossfadeDurationMs, startPositionMs); }
            });
            return;
        }

        // Cancel any pending retry/advance so it can't clobber this fresh play.
        if (pendingAction != null) {
            mainHandler.removeCallbacks(pendingAction);
            pendingAction = null;
        }

        if (url != null && !url.equals(currentUrl)) {
            sameTrackRetries = 0;
        }
        currentUrl = url;
        dbg("play id=" + shortId(url) + " cf=" + isCrossfade);

        if (isCrossfade && player != null && crossfadeDurationMs > 0 && startPositionMs <= 0L) {
            startCrossfade(url, crossfadeDurationMs);
        } else {
            startPlayback(url, startPositionMs);
        }
    }

    private void startPlayback(String url) {
        startPlayback(url, 0L);
    }

    private void startPlayback(String url, long startPositionMs) {
        releaseCrossfade();
        stopPositionTicker();
        currentUrl = url;
        startReported = false;
        long safeStart = Math.max(0L, startPositionMs);
        cachedPositionMs = safeStart;
        cachedDurationMs = 0;
        try {
            acquireLocks();
            if (player == null) {
                player = buildPlayer();
            } else {
                player.stop();
                player.setVolume(currentVolume);
                // startCrossfade() detaches mainListener from the outgoing
                // player. Reusing that player (a skip or a retry mid-fade)
                // left it deaf: no auto-advance at the end, no error retry.
                player.removeListener(mainListener);
            }
            player.addListener(mainListener);
            MediaItem mediaItem = new MediaItem.Builder()
                    .setUri(url)
                    .build();
            player.setMediaItem(mediaItem, safeStart);
            player.setPlayWhenReady(true);
            player.prepare();
            cachedIsPlaying = true;
            startPositionTicker();
        } catch (Exception e) {
            dbg("startPlayback EXCEPTION: " + e);
            releasePlayers();
            onTrackFinished(true, false);
        }
    }

    private void startCrossfade(final String url, final int durMs) {
        final ExoPlayer outgoing = player;
        long outRemaining = -1L;
        float outGain = 1f;
        try {
            long d = outgoing.getDuration();
            if (d != C.TIME_UNSET && d > 0) outRemaining = d - outgoing.getCurrentPosition();
            if (currentVolume > 0f) outGain = Math.min(1f, outgoing.getVolume() / currentVolume);
        } catch (Exception ignored) {}
        // The outgoing song must no longer drive auto-advance or error retries.
        try { outgoing.removeListener(mainListener); } catch (Exception ignored) {}
        // Nor may it hold audio focus. Each player requests focus for itself,
        // so the incoming one took it and Android paused the outgoing song on
        // the spot: the volume ramp ran on a track that was already silent.
        try { outgoing.setAudioAttributes(MUSIC_ATTRIBUTES, false); } catch (Exception ignored) {}
        player = null;
        // Builds a fresh `player` for the incoming track (and drops any older fade).
        startPlayback(url, 0L);
        if (player == null) {
            // Start failed; startPlayback already scheduled the retry/skip.
            try { outgoing.release(); } catch (Exception ignored) {}
            return;
        }
        player.setVolume(0f);
        fadingOutPlayer = outgoing;
        fadingOutStartGain = outGain;
        // Fit the fade into what is left of the outgoing song.
        long fadeMs = durMs;
        if (outRemaining > 0) fadeMs = Math.min(fadeMs, outRemaining);
        dbg("crossfade start fadeMs=" + fadeMs + " curve=" + crossfadeCurve);
        rampCrossfade(Math.max(300L, fadeMs));
    }

    /** Paused by the user, or silenced by the system (call, navigation prompt). */
    private static boolean isHeld(ExoPlayer p) {
        return !p.getPlayWhenReady()
                || p.getPlaybackSuppressionReason() != Player.PLAYBACK_SUPPRESSION_REASON_NONE;
    }

    /** The outgoing song no longer reacts to focus itself, so it follows `player`. */
    private void syncFadingOutPlayer() {
        if (fadingOutPlayer != null && player != null) {
            fadingOutPlayer.setPlayWhenReady(!isHeld(player));
        }
    }

    private void cancelCrossfadeRamp() {
        if (crossfadeRamp != null) {
            mainHandler.removeCallbacks(crossfadeRamp);
            crossfadeRamp = null;
        }
    }

    private void rampCrossfade(final long fadeMs) {
        cancelCrossfadeRamp();
        // ~30 ms steps: fine enough that the volume change is inaudible as steps.
        final int interval = 30;
        final int curve = crossfadeCurve;
        final Runnable ramp = new Runnable() {
            long last = SystemClock.elapsedRealtime();
            long outElapsed = 0L;
            long inElapsed = -1L; // -1 until the incoming stream is ready
            long inFadeMs = fadeMs;

            @Override
            public void run() {
                // A newer play() superseded this fade — abandon it.
                if (crossfadeRamp != this) return;
                long now = SystemClock.elapsedRealtime();
                long dt = now - last;
                last = now;
                ExoPlayer in = player;
                float vol = currentVolume;
                float inProgress = 1f;
                try {
                    // Hold the fade while paused so Resume continues it.
                    boolean paused = in != null && isHeld(in);
                    if (!paused) {
                        ExoPlayer out = fadingOutPlayer;
                        if (out != null) {
                            outElapsed += dt;
                            float p = (float) outElapsed / fadeMs;
                            if (p >= 1f || out.getPlaybackState() == Player.STATE_ENDED) {
                                releaseFadingOut();
                            } else {
                                out.setVolume(vol * fadingOutStartGain * fadeOutGain(curve, p));
                            }
                        }
                        if (in != null && inElapsed < 0 && in.getPlaybackState() == Player.STATE_READY) {
                            // Incoming arrived late: finish together with the
                            // outgoing fade, but never snap in faster than 1 s.
                            inElapsed = 0L;
                            inFadeMs = Math.max(Math.min(fadeMs, 1000L), fadeMs - outElapsed);
                        } else if (inElapsed >= 0) {
                            inElapsed += dt;
                        }
                    }
                    inProgress = inElapsed < 0 ? 0f : Math.min(1f, (float) inElapsed / inFadeMs);
                    if (in != null) in.setVolume(vol * fadeInGain(curve, inProgress));
                } catch (Exception ignored) {}

                if (fadingOutPlayer == null && (in == null || inProgress >= 1f)) {
                    crossfadeRamp = null;
                    try { if (in != null) in.setVolume(currentVolume); } catch (Exception ignored) {}
                } else {
                    mainHandler.postDelayed(this, interval);
                }
            }
        };
        crossfadeRamp = ramp;
        mainHandler.postDelayed(ramp, interval);
    }

    /**
     * Crossfade driven by the service itself. The app's controller normally
     * starts the fade, but once the UI is gone (swiped from recents) nobody
     * did, and every song ended in a hard cut. Returns true if a fade started.
     */
    private boolean maybeStartNativeCrossfade(PlaybackBridge bridge, boolean active, boolean buffering) {
        if (!crossfadeEnabled || bridge.hasListener() || !active || buffering) return false;
        if (fadingOutPlayer != null || currentUrl == null || currentUrl.equals(nativeFadeTriggeredUrl)) return false;
        if (cachedDurationMs <= 12_000L) return false;
        long remaining = cachedDurationMs - cachedPositionMs;
        if (remaining < 600L || remaining > crossfadeDurationMs) return false;
        if ("one".equals(bridge.getPlaybackQueue().getRepeat())) return false;
        nativeFadeTriggeredUrl = currentUrl;
        PlaybackQueue.Result r = bridge.consumeNextTrackInfo();
        if (r.outcome != PlaybackQueue.Outcome.TRACK || r.track == null || r.track.streamUrl.isEmpty()) {
            // Radio pick or end of queue: let the song end normally.
            return false;
        }
        dbg("native crossfade -> " + r.track.trackId);
        rememberNativelyPlayed(r.track.trackId);
        bridge.updateMetadataFromService(r.track);
        sameTrackRetries = 0;
        currentUrl = r.track.streamUrl;
        startCrossfade(r.track.streamUrl, crossfadeDurationMs);
        bridge.notifyAdvanced(r.track);
        return true;
    }

    private void startPositionTicker() {
        stopPositionTicker();
        positionTicker = new Runnable() {
            @Override
            public void run() {
                boolean keepTicking = false;
                try {
                    ExoPlayer source = player;
                    if (source != null) {
                        int state = source.getPlaybackState();
                        boolean active = source.getPlayWhenReady()
                                && state != Player.STATE_ENDED
                                && state != Player.STATE_IDLE;
                        boolean buffering = state == Player.STATE_BUFFERING;
                        cachedIsPlaying = active;
                        long pos = source.getCurrentPosition();
                        long dur = source.getDuration();
                        cachedPositionMs = pos < 0 ? 0 : pos;
                        long validDur = (dur == C.TIME_UNSET || dur < 0) ? 0 : dur;
                        PlaybackBridge bridge = PlaybackBridge.getInstance();
                        if (validDur > 0 && validDur != cachedDurationMs) {
                            cachedDurationMs = validDur;
                            if (bridge != null) {
                                bridge.updateNativeDuration(validDur);
                            }
                        }
                        if (bridge != null) {
                            bridge.notifyTick(cachedPositionMs, cachedDurationMs, active, buffering);
                            // startCrossfade() restarts the ticker itself.
                            if (maybeStartNativeCrossfade(bridge, active, buffering)) return;
                            prepareNextNatively(bridge);
                        }
                        keepTicking = active || crossfadeRamp != null;
                    }
                } catch (Exception ignored) {}
                if (keepTicking) {
                    mainHandler.postDelayed(this, 250);
                } else {
                    positionTicker = null;
                }
            }
        };
        mainHandler.post(positionTicker);
    }

    private void stopPositionTicker() {
        if (positionTicker != null) {
            mainHandler.removeCallbacks(positionTicker);
            positionTicker = null;
        }
    }

    // --------------------------------------------------------- advance / retry
    // Bounded FIFO of ids native autoplay has already used. A plain HashSet that
    // was cleared wholesale at 60 entries let the radio immediately re-serve the
    // songs it had just played; LinkedHashSet in access order evicts one at a
    // time so the recent history always stays intact.
    private static final int MAX_NATIVE_PLAYED_IDS = 60;
    private final java.util.Set<String> nativelyPlayedTrackIds =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<String>());

    private void rememberNativelyPlayed(String id) {
        if (id == null || id.isEmpty()) return;
        synchronized (nativelyPlayedTrackIds) {
            nativelyPlayedTrackIds.remove(id);
            nativelyPlayedTrackIds.add(id);
            java.util.Iterator<String> it = nativelyPlayedTrackIds.iterator();
            while (nativelyPlayedTrackIds.size() > MAX_NATIVE_PLAYED_IDS && it.hasNext()) {
                it.next();
                it.remove();
            }
        }
    }

    private void onTrackFinished(final boolean isError, final boolean reachedEnd) {
        long played = currentTrackStartMs > 0
                ? (System.currentTimeMillis() - currentTrackStartMs)
                : 0;
        currentTrackStartMs = 0;

        // Advance rather than rewind when the track actually reached its end,
        // and only when it did NOT encounter an error.
        boolean reallyPlayed = !isError && (reachedEnd || played >= MIN_PLAYED_MS_FOR_SUCCESS);
        dbg("finished isError=" + isError + " played=" + played + "ms"
                + " reachedEnd=" + reachedEnd + " reallyPlayed=" + reallyPlayed
                + " sameRetry=" + sameTrackRetries + " skips=" + consecutiveSkips);

        if (reallyPlayed) {
            consecutiveSkips = 0;
            sameTrackRetries = 0;
            advanceToNext();
            return;
        }

        final boolean connectivity = isError && lastErrorWasConnectivity;
        final boolean freshUrl = !isError || lastErrorNeedsFreshUrl;
        lastErrorWasConnectivity = false;
        lastErrorNeedsFreshUrl = true;
        int maxRetries = connectivity ? MAX_CONNECTIVITY_RETRIES : MAX_SAME_TRACK_RETRIES;
        if (currentUrl != null && sameTrackRetries < maxRetries) {
            sameTrackRetries++;
            String retryUrl = currentUrl;
            // A dead connection says nothing about the resolved stream URL, so
            // only a real stream failure forces the backend to re-resolve.
            if (!connectivity && freshUrl && !retryUrl.contains("refresh=1") && !retryUrl.contains("nocache=1")) {
                retryUrl += (retryUrl.contains("?") ? "&" : "?") + "refresh=1";
            }
            final String urlToPlay = retryUrl;
            // Pick up where the error hit instead of restarting the song.
            final long resumeAt = isError ? cachedPositionMs : 0L;
            scheduleAction(new Runnable() {
                @Override public void run() { startPlayback(urlToPlay, resumeAt); }
            }, connectivity ? Math.min(5000L, RETRY_DELAY_MS * sameTrackRetries) : RETRY_DELAY_MS);
            return;
        }

        sameTrackRetries = 0;
        if (connectivity) {
            // Still offline: stop here, keep the playhead, let Play resume.
            onPlaybackStalled();
            return;
        }
        consecutiveSkips++;
        if (consecutiveSkips > MAX_CONSECUTIVE_SKIPS) {
            consecutiveSkips = 0;
            onPlaybackStalled();
            return;
        }

        scheduleAction(new Runnable() {
            @Override public void run() { advanceToNext(); }
        });
    }

    private void scheduleAction(Runnable r) {
        scheduleAction(r, RETRY_DELAY_MS);
    }

    private void scheduleAction(Runnable r, long delayMs) {
        pendingAction = r;
        mainHandler.postDelayed(r, delayMs);
    }

    /** False after a fatal error released the player (e.g. a stalled stream). */
    public boolean hasPlayer() {
        return player != null;
    }

    private void advanceToNext() {
        PlaybackBridge bridge = PlaybackBridge.getInstance();
        if (bridge == null) return;

        PlaybackQueue.Result result = bridge.consumeNextTrackInfo();

        if (result.outcome == PlaybackQueue.Outcome.TRACK && result.track != null
                && !result.track.streamUrl.isEmpty()) {
            dbg("advance -> native nextId=" + result.track.trackId);
            rememberNativelyPlayed(result.track.trackId);
            bridge.updateMetadataFromService(result.track);
            startPlayback(result.track.streamUrl, 0L);
            bridge.notifyAdvanced(result.track);
            return;
        }

        if (result.outcome == PlaybackQueue.Outcome.STOP) {
            dbg("advance -> queue exhausted and autoplay off, stopping");
            onPlaybackFinished();
            return;
        }

        dbg("advance -> no pre-fetched native next, fetching radio in native Java background thread");
        fetchRadioAndPlayNatively();
    }

    public void skipToNext() {
        runOnPlayer(new Runnable() {
            @Override public void run() {
                PlaybackBridge bridge = PlaybackBridge.getInstance();
                if (bridge == null) return;
                dbg("transport: next");
                cancelPendingAction();
                PlaybackQueue.Result r = bridge.getPlaybackQueue().skipNext();
                if (r.outcome == PlaybackQueue.Outcome.TRACK && r.track != null
                        && !r.track.streamUrl.isEmpty()) {
                    rememberNativelyPlayed(r.track.trackId);
                    bridge.updateMetadataFromService(r.track);
                    play(r.track.streamUrl, crossfadeEnabled && crossfadeOnSkip && cachedIsPlaying,
                            Math.min(crossfadeDurationMs, MAX_SKIP_FADE_MS));
                    bridge.notifyAdvanced(r.track);
                } else if (r.outcome == PlaybackQueue.Outcome.RADIO) {
                    fetchRadioAndPlayNatively();
                } else {
                    onPlaybackFinished();
                }
            }
        });
    }

    public void skipToPrevious() {
        runOnPlayer(new Runnable() {
            @Override public void run() {
                PlaybackBridge bridge = PlaybackBridge.getInstance();
                if (bridge == null) return;
                if (player != null && cachedPositionMs > 3000) {
                    dbg("transport: prev -> restart");
                    player.seekTo(0);
                    cachedPositionMs = 0;
                    player.setPlayWhenReady(true);
                    bridge.publishPlaybackState(true, 0, cachedDurationMs);
                    return;
                }
                PlaybackQueue.Track prev = bridge.getPlaybackQueue().skipPrevious();
                if (prev == null || prev.streamUrl.isEmpty()) {
                    dbg("transport: prev -> no history, restart");
                    if (player != null) {
                        player.seekTo(0);
                        cachedPositionMs = 0;
                        player.setPlayWhenReady(true);
                        bridge.publishPlaybackState(true, 0, cachedDurationMs);
                    }
                    return;
                }
                dbg("transport: prev -> " + prev.trackId);
                cancelPendingAction();
                bridge.updateMetadataFromService(prev);
                startPlayback(prev.streamUrl, 0L);
                bridge.notifyWentBack(prev);
            }
        });
    }

    public void playOnly() {
        runOnPlayer(new Runnable() {
            @Override public void run() {
                if (player == null) return;
                resumePlayback();
                PlaybackBridge bridge = PlaybackBridge.getInstance();
                if (bridge != null) {
                    bridge.publishPlaybackState(true, cachedPositionMs, cachedDurationMs);
                    bridge.notifyPlaybackToggled(true);
                }
            }
        });
    }

    public void pauseOnly() {
        runOnPlayer(new Runnable() {
            @Override public void run() {
                if (player == null) return;
                pausePlayback();
                PlaybackBridge bridge = PlaybackBridge.getInstance();
                if (bridge != null) {
                    bridge.publishPlaybackState(false, cachedPositionMs, cachedDurationMs);
                    bridge.notifyPlaybackToggled(false);
                }
            }
        });
    }

    public void togglePlayPause() {
        runOnPlayer(new Runnable() {
            @Override public void run() {
                if (player == null) {
                    dbg("transport: toggle ignored, no player");
                    return;
                }
                boolean playing = player.getPlayWhenReady();
                dbg("transport: toggle -> " + (playing ? "pause" : "play"));
                if (playing) pausePlayback(); else resumePlayback();
                boolean nowPlaying = player.getPlayWhenReady();
                PlaybackBridge bridge = PlaybackBridge.getInstance();
                if (bridge != null) {
                    bridge.publishPlaybackState(nowPlaying, cachedPositionMs, cachedDurationMs);
                    bridge.notifyPlaybackToggled(nowPlaying);
                }
                cachedIsPlaying = nowPlaying;
            }
        });
    }

    private void cancelPendingAction() {
        if (pendingAction != null) {
            mainHandler.removeCallbacks(pendingAction);
            pendingAction = null;
        }
        sameTrackRetries = 0;
        consecutiveSkips = 0;
    }

    private void onPlaybackFinished() {
        pausePlayback();
        PlaybackBridge bridge = PlaybackBridge.getInstance();
        if (bridge != null) {
            bridge.publishPlaybackState(false, cachedPositionMs, cachedDurationMs);
            bridge.notifyPlaybackFinished();
        }
    }

    private static final java.util.regex.Pattern AI_MUSIC_PATTERN = java.util.regex.Pattern.compile(
            "(?:\\b(?:suno(?:\\s*ai)?|udio(?:\\s*ai)?|riffusion|musicgen|boomy|mubert|soundraw|elevenlabs|aimusic)\\b"
                    + "|\\ba\\.?i\\.?[\\s\\-_]+(?:music|generated|cover|covers|song|songs|version|vocals?|voice|remix|parody|band|singer|artist|slop|tracks?|mix|radio|beats?|lo[\\-\\s]?fi|jazz|rock|metal|pop|rap|blues|country|soul|funk|synthwave|ambient|chill|records|tunes|sounds?|melod(?:y|ies))\\b"
                    + "|\\b(?:made|created|generated|sung|performed)\\s+(?:with|by|using)\\s+a\\.?i\\.?\\b"
                    + "|\\b(?:cover|song|music|version|vocals?|voice|remix|beats?)\\s+(?:by\\s+)?a\\.?i\\.?\\b"
                    + "|[\\(\\[\\|]\\s*a\\.?i\\.?\\s*[\\)\\]\\|\\-])",
            java.util.regex.Pattern.CASE_INSENSITIVE
    );

    private static boolean isLikelyAiTrack(String title, String artist) {
        String combined = ((title != null ? title : "") + " " + (artist != null ? artist : "")).trim();
        return !combined.isEmpty() && AI_MUSIC_PATTERN.matcher(combined).find();
    }

    private interface RadioCallback {
        void onPicked(PlaybackQueue.Track track);
    }

    // Songs of the last radio answer that have not played yet, and the song it
    // was asked for. Used up in order before asking again.
    private final java.util.ArrayDeque<PlaybackQueue.Track> radioStation = new java.util.ArrayDeque<>();
    private String radioStationSeedId = null;
    private String nextPreparedFor = null;

    /**
     * While the UI is gone nobody lines up the next song, so the radio was only
     * asked once the current one had ended: silence, then a hard cut.
     */
    private void prepareNextNatively(PlaybackBridge bridge) {
        if (bridge.hasListener() || currentUrl == null || currentUrl.equals(nextPreparedFor)
                || cachedPositionMs < 6_000L) return;
        nextPreparedFor = currentUrl;
        final PlaybackQueue queue = bridge.getPlaybackQueue();
        if (!queue.needsRadio()) {
            PlaybackQueue.Track next = queue.peekNext();
            if (next != null) precacheHead(this, next.streamUrl);
            return;
        }
        nextRadioTrack(picked -> {
            if (picked == null || !queue.needsRadio()) return;
            dbg("native radio lined up -> " + picked.trackId);
            queue.setPendingNext(picked);
            precacheHead(this, picked.streamUrl);
        });
    }

    private void fetchRadioAndPlayNatively() {
        nextRadioTrack(picked -> {
            PlaybackBridge bridge = PlaybackBridge.getInstance();
            if (picked == null || bridge == null) {
                onPlaybackFinished();
                return;
            }
            dbg("native radio advance -> id=" + picked.trackId);
            rememberNativelyPlayed(picked.trackId);
            bridge.applyPendingNextMetadata(picked);
            bridge.notifyAdvanced(picked);
            startPlayback(picked.streamUrl, 0L);
        });
    }

    /** Hands over the next radio song on the main thread, or null if there is none. */
    private void nextRadioTrack(final RadioCallback callback) {
        final PlaybackBridge bridge = PlaybackBridge.getInstance();
        if (currentUrl == null || bridge == null) return;
        final PlaybackQueue queue = bridge.getPlaybackQueue();
        final String currentId = shortId(currentUrl);
        final PlaybackQueue.Track current = new PlaybackQueue.Track(
                currentId, currentUrl, bridge.getCurrentTitle(), bridge.getCurrentArtist(), "");
        final PlaybackQueue.Track anchor = queue.getRadioAnchor() != null ? queue.getRadioAnchor() : current;

        final java.util.Set<String> heard = new java.util.HashSet<>();
        final java.util.List<String> heardTitles = new java.util.ArrayList<>();
        synchronized (nativelyPlayedTrackIds) {
            heard.addAll(nativelyPlayedTrackIds);
        }
        for (PlaybackQueue.Track t : queue.historySnapshot()) {
            heard.add(t.trackId);
            heardTitles.add(t.title);
        }
        heard.add(currentId);
        heardTitles.add(current.title);

        if (anchor.trackId.equals(radioStationSeedId)) {
            PlaybackQueue.Track ready = pollRadioStation(heard);
            if (ready != null) {
                callback.onPicked(ready);
                return;
            }
        }
        new Thread(() -> {
            PlaybackQueue.Track seed = anchor;
            java.util.List<PlaybackQueue.Track> found = fetchRadio(bridge, seed, heard, heardTitles);
            if (found.isEmpty() && !anchor.trackId.equals(currentId)) {
                // Everything near the chosen song has played; go on from here.
                seed = current;
                found = fetchRadio(bridge, seed, heard, heardTitles);
            }
            final PlaybackQueue.Track usedSeed = seed;
            final java.util.List<PlaybackQueue.Track> station = found;
            mainHandler.post(() -> {
                // The user picked something else while this loaded.
                if (!currentId.equals(shortId(currentUrl))) return;
                radioStation.clear();
                radioStation.addAll(station);
                radioStationSeedId = usedSeed.trackId;
                if (!station.isEmpty()) queue.setRadioAnchor(usedSeed);
                callback.onPicked(pollRadioStation(heard));
            });
        }).start();
    }

    private PlaybackQueue.Track pollRadioStation(java.util.Set<String> heard) {
        PlaybackQueue.Track t;
        while ((t = radioStation.poll()) != null) {
            if (!heard.contains(t.trackId)) return t;
        }
        return null;
    }

    private static java.util.List<PlaybackQueue.Track> fetchRadio(PlaybackBridge bridge,
                                                                  PlaybackQueue.Track seed,
                                                                  java.util.Set<String> heard,
                                                                  java.util.List<String> heardTitles) {
        java.util.List<PlaybackQueue.Track> out = new java.util.ArrayList<>();
        java.net.HttpURLConnection conn = null;
        try {
            String base = bridge.getApiBaseUrl();
            String u = base + "/api/radio?id=" + java.net.URLEncoder.encode(seed.trackId, "UTF-8")
                    + "&excludeIds=" + java.net.URLEncoder.encode(android.text.TextUtils.join(",", heard), "UTF-8")
                    + "&excludeTitles=" + java.net.URLEncoder.encode(android.text.TextUtils.join("|", heardTitles), "UTF-8")
                    + "&title=" + java.net.URLEncoder.encode(seed.title, "UTF-8")
                    + "&artist=" + java.net.URLEncoder.encode(seed.artist, "UTF-8");
            conn = (java.net.HttpURLConnection) new java.net.URL(u).openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(15000);
            if (conn.getResponseCode() != 200) return out;
            StringBuilder sb = new StringBuilder();
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(conn.getInputStream(), "UTF-8"))) {
                String line;
                while ((line = reader.readLine()) != null) sb.append(line);
            }
            org.json.JSONArray arr = new org.json.JSONArray(sb.toString());
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject o = arr.getJSONObject(i);
                String id = o.optString("id");
                String title = o.optString("title", "");
                org.json.JSONObject channel = o.optJSONObject("channel");
                String artist = channel != null ? channel.optString("name", "") : o.optString("artist", "");
                if (id.isEmpty() || isLikelyAiTrack(title, artist)) continue;
                out.add(new PlaybackQueue.Track(id,
                        base + "/api/stream?id=" + java.net.URLEncoder.encode(id, "UTF-8"),
                        title, artist, o.optString("thumbnail", "")));
            }
        } catch (Exception e) {
            dbg("fetchRadio EXCEPTION: " + e);
        } finally {
            if (conn != null) conn.disconnect();
        }
        return out;
    }

    private void onPlaybackStalled() {
        dbg("STALLED (too many consecutive failures) — stopping");
        releaseLocks();
        stopPositionTicker();
        cachedIsPlaying = false;
        PlaybackBridge bridge = PlaybackBridge.getInstance();
        if (bridge != null) {
            bridge.publishPlaybackState(false, cachedPositionMs, cachedDurationMs);
            bridge.notifyPlaybackStalled();
        }
    }

    // ----------------------------------------------------------- transport
    public void pausePlayback() {
        runOnPlayer(new Runnable() {
            @Override public void run() {
                // Pausing during a retry back-off must not be undone by the retry.
                if (pendingAction != null) {
                    mainHandler.removeCallbacks(pendingAction);
                    pendingAction = null;
                }
                if (player != null) {
                    cachedPositionMs = Math.max(0, player.getCurrentPosition());
                    player.setPlayWhenReady(false);
                }
                if (fadingOutPlayer != null) fadingOutPlayer.setPlayWhenReady(false);
                cachedIsPlaying = false;
                stopPositionTicker();
                releaseLocks();
            }
        });
    }

    public void resumePlayback() {
        runOnPlayer(new Runnable() {
            @Override public void run() {
                acquireLocks();
                if (player != null) {
                    // A track that ran to its end leaves ExoPlayer parked in
                    // STATE_ENDED, where playWhenReady alone cannot restart it.
                    // Without the seek, Play was a silent no-op after the queue
                    // finished with Autoplay off.
                    if (player.getPlaybackState() == Player.STATE_ENDED) {
                        player.seekTo(0);
                    }
                    player.setPlayWhenReady(true);
                    cachedIsPlaying = true;
                }
                if (fadingOutPlayer != null) fadingOutPlayer.setPlayWhenReady(true);
                startPositionTicker();
            }
        });
    }

    public void seekTo(final int positionMs) {
        runOnPlayer(new Runnable() {
            @Override public void run() {
                if (player != null) {
                    try {
                        player.seekTo(positionMs);
                        cachedPositionMs = Math.max(0, positionMs);
                        PlaybackBridge bridge = PlaybackBridge.getInstance();
                        if (bridge != null) {
                            bridge.publishPlaybackState(cachedIsPlaying, cachedPositionMs, cachedDurationMs);
                            bridge.notifyTick(cachedPositionMs, cachedDurationMs, cachedIsPlaying, false);
                        }
                    } catch (Exception ignored) {}
                }
            }
        });
    }

    public void setVolume(final float vol) {
        currentVolume = vol;
        runOnPlayer(new Runnable() {
            @Override public void run() {
                try { if (player != null) player.setVolume(vol); } catch (Exception ignored) {}
            }
        });
    }

    /** ExoPlayer must be touched on the main thread; hop there if needed. */
    private void runOnPlayer(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) r.run();
        else mainHandler.post(r);
    }

    // Bridge reads (called off-main): return cached values only.
    public int getCurrentPosition() {
        return (int) cachedPositionMs;
    }

    public int getDuration() {
        return (int) cachedDurationMs;
    }

    // Updated by the main-thread ticker for the same reason as position:
    // ExoPlayer must not be touched from the binder thread the bridge uses.
    private volatile boolean cachedIsPlaying = false;

    public boolean isPlayingNow() {
        return cachedIsPlaying;
    }

    // ----------------------------------------------------------- cleanup
    private void releaseFadingOut() {
        if (fadingOutPlayer != null) {
            try {
                fadingOutPlayer.release();
            } catch (Exception ignored) {}
            fadingOutPlayer = null;
        }
    }

    private void releaseCrossfade() {
        cancelCrossfadeRamp();
        releaseFadingOut();
    }

    private void releasePlayers() {
        stopPositionTicker();
        if (player != null) {
            try {
                player.removeListener(mainListener);
                player.release();
            } catch (Exception ignored) {}
            player = null;
        }
        releaseCrossfade();
    }

    @Override
    public void onDestroy() {
        releasePlayers();
        if (wakeLock != null && wakeLock.isHeld()) {
            try { wakeLock.release(); } catch (Exception ignored) {}
        }
        if (wifiLock != null && wifiLock.isHeld()) {
            try { wifiLock.release(); } catch (Exception ignored) {}
        }
        instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

}
