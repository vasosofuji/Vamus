package com.matej.vamus;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Process-scoped owner of MediaSession, media notification, and PlaybackQueue.
 *
 * Lives on Application context so background playback, lock-screen controls,
 * Bluetooth/car head units, and queue advancement keep working seamlessly even
 * if the UI Activity rotates or is backgrounded.
 */
public final class PlaybackBridge {
    public interface Listener {
        void onNativeAdvanced(PlaybackQueue.Track track);
        void onNativeWentBack(PlaybackQueue.Track track);
        void onNativePlaybackToggled(boolean isPlaying);
        void onPlaybackFinished();
        void onPlaybackStalled();
        void onPlaybackTick(long positionMs, long durationMs, boolean isPlaying, boolean isBuffering);
    }

    public static final String CHANNEL_ID = "vamus_media_channel";
    public static final int NOTIFICATION_ID = 1001;

    private static volatile PlaybackBridge instance;

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService artworkExecutor = Executors.newSingleThreadExecutor();
    private final PlaybackQueue playbackQueue = new PlaybackQueue();

    private MediaSession mediaSession;
    private PlaybackState.Builder stateBuilder;
    private NotificationManager notificationManager;

    private volatile Listener listener;
    private volatile String apiBaseUrl = "http://127.0.0.1:5000";
    private volatile String currentTitle = "";
    private volatile String currentArtist = "";
    private String currentThumbUrl = "";
    private long currentDurationMs = 0;
    private Bitmap currentArtwork = null;
    private Notification lastNotification;
    private String lastNotificationKey = null;

    private PlaybackBridge(Context context) {
        this.appContext = context.getApplicationContext();
        setupMediaSession();
    }

    public static PlaybackBridge init(Context context) {
        if (instance == null) {
            synchronized (PlaybackBridge.class) {
                if (instance == null) {
                    instance = new PlaybackBridge(context);
                }
            }
        }
        return instance;
    }

    public static PlaybackBridge getInstance() {
        return instance;
    }

    public void setApiBaseUrl(String url) {
        if (url == null) {
            apiBaseUrl = "http://127.0.0.1:5000";
            return;
        }
        String clean = url.trim();
        while (clean.endsWith("/")) {
            clean = clean.substring(0, clean.length() - 1);
        }
        apiBaseUrl = clean.isEmpty() ? "http://127.0.0.1:5000" : clean;
    }

    public String getApiBaseUrl() {
        return apiBaseUrl;
    }

    public String getCurrentTitle() {
        return currentTitle;
    }

    public String getCurrentArtist() {
        return currentArtist;
    }

    /** True while the app's UI controller is attached (it drives crossfades itself). */
    public boolean hasListener() {
        return listener != null;
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    /** Detaches only if `l` is still the listener, so a stale owner can't unhook its successor. */
    public void clearListener(Listener l) {
        if (listener == l) listener = null;
    }

    public PlaybackQueue getPlaybackQueue() {
        return playbackQueue;
    }

    public Notification getLastNotification() {
        return lastNotification;
    }

    public PlaybackQueue.Result consumeNextTrackInfo() {
        return playbackQueue.consumeNext();
    }

    private void setupMediaSession() {
        mediaSession = new MediaSession(appContext, "VamusMediaSession");
        stateBuilder = new PlaybackState.Builder()
                .setActions(
                        PlaybackState.ACTION_PLAY |
                        PlaybackState.ACTION_PAUSE |
                        PlaybackState.ACTION_PLAY_PAUSE |
                        PlaybackState.ACTION_SKIP_TO_NEXT |
                        PlaybackState.ACTION_SKIP_TO_PREVIOUS |
                        PlaybackState.ACTION_SEEK_TO
                );
        stateBuilder.setState(PlaybackState.STATE_PAUSED, 0, 0f);
        mediaSession.setPlaybackState(stateBuilder.build());

        mediaSession.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() {
                MediaPlaybackService svc = MediaPlaybackService.getInstance();
                if (svc != null) svc.playOnly();
            }
            @Override public void onPause() {
                MediaPlaybackService svc = MediaPlaybackService.getInstance();
                if (svc != null) svc.pauseOnly();
            }
            @Override public void onSkipToNext() { transport("ACTION_NEXT"); }
            @Override public void onSkipToPrevious() { transport("ACTION_PREV"); }
            @Override public void onStop() {
                MediaPlaybackService svc = MediaPlaybackService.getInstance();
                if (svc != null) svc.pauseOnly();
            }
            @Override public void onSeekTo(long pos) {
                MediaPlaybackService svc = MediaPlaybackService.getInstance();
                if (svc != null) svc.seekTo((int) pos);
            }
        });

        mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS |
                MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        mediaSession.setActive(true);

        notificationManager = (NotificationManager) appContext.getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && notificationManager != null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Media Control",
                    NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("System Media Notification Controls");
            notificationManager.createNotificationChannel(channel);
        }
    }

    private void transport(String action) {
        MediaPlaybackService svc = MediaPlaybackService.getInstance();
        if (svc == null) return;
        switch (action) {
            case "ACTION_NEXT": svc.skipToNext(); break;
            case "ACTION_PREV": svc.skipToPrevious(); break;
            default: svc.togglePlayPause(); break;
        }
    }

    public void playUri(final String url, final String trackId, final PlaybackQueue.Track trackObj,
                        final boolean fromHistory, final boolean isCrossfade, final int crossfadeDurationMs) {
        playUri(url, trackId, trackObj, fromHistory, isCrossfade, crossfadeDurationMs, 0L);
    }

    public void playUri(final String url, final String trackId, final PlaybackQueue.Track trackObj,
                        final boolean fromHistory, final boolean isCrossfade, final int crossfadeDurationMs,
                        final long startPositionMs) {
        playbackQueue.setCurrent(trackId, trackObj, fromHistory);
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                ensureServiceStarted(new Runnable() {
                    @Override
                    public void run() {
                        MediaPlaybackService svc = MediaPlaybackService.getInstance();
                        if (svc != null) {
                            svc.play(url, isCrossfade, crossfadeDurationMs, startPositionMs);
                        }
                    }
                });
            }
        });
    }

    public void ensureServiceStarted(final Runnable then) {
        if (MediaPlaybackService.getInstance() != null) {
            promoteServiceForeground();
            if (then != null) then.run();
            return;
        }

        Notification notification = buildNotification(true);
        this.lastNotification = notification;

        Intent serviceIntent = new Intent(appContext, MediaPlaybackService.class);
        serviceIntent.setAction("START_FOREGROUND");
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appContext.startForegroundService(serviceIntent);
            } else {
                appContext.startService(serviceIntent);
            }
        } catch (Exception e) {
            Log.e("VamusPlayback", "Failed to start MediaPlaybackService", e);
        }

        pollForService(then, 25);
    }

    private void pollForService(final Runnable then, final int attemptsLeft) {
        MediaPlaybackService svc = MediaPlaybackService.getInstance();
        if (svc != null) {
            promoteServiceForeground();
            if (then != null) then.run();
            return;
        }
        if (attemptsLeft <= 0) {
            if (then != null) then.run();
            return;
        }
        mainHandler.postDelayed(new Runnable() {
            @Override public void run() { pollForService(then, attemptsLeft - 1); }
        }, 80);
    }

    private void promoteServiceForeground() {
        MediaPlaybackService svc = MediaPlaybackService.getInstance();
        if (svc == null) return;
        if (lastNotification == null) {
            lastNotification = buildNotification(true);
        }
        svc.promoteToForeground(lastNotification);
    }

    public void updateMetadata(final String title, final String artist, final String thumbUrl, final long durationMs) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                updateNativeMetadata(title, artist, thumbUrl, durationMs);
            }
        });
    }

    public void publishPlaybackState(final boolean isPlaying, final long posMs, final long durMs) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                updateNativePlaybackState(isPlaying, posMs, durMs);
            }
        });
    }

    public void updateNativeDuration(final long durationMs) {
        if (durationMs <= 0 || durationMs == currentDurationMs) return;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                currentDurationMs = durationMs;
                setMetadataOnSession();
            }
        });
    }

    public void updateMetadataFromService(final PlaybackQueue.Track track) {
        if (track == null) return;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                updateNativeMetadata(track.title, track.artist, track.thumbnail, 0);
                updateNativePlaybackState(true, 0, 0);
            }
        });
    }

    public void applyPendingNextMetadata(final PlaybackQueue.Track next) {
        if (next == null) return;
        playbackQueue.adoptExternal(next);
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                updateNativeMetadata(next.title, next.artist, next.thumbnail, 0);
                updateNativePlaybackState(true, 0, 0);
            }
        });
    }

    // ---- Callbacks from MediaPlaybackService to Kotlin UI ----

    public void notifyAdvanced(final PlaybackQueue.Track track) {
        mainHandler.post(new Runnable() {
            @Override public void run() {
                Listener l = listener;
                if (l != null) l.onNativeAdvanced(track);
            }
        });
    }

    public void notifyWentBack(final PlaybackQueue.Track track) {
        mainHandler.post(new Runnable() {
            @Override public void run() {
                Listener l = listener;
                if (l != null) l.onNativeWentBack(track);
            }
        });
    }

    public void notifyPlaybackToggled(final boolean isPlaying) {
        mainHandler.post(new Runnable() {
            @Override public void run() {
                Listener l = listener;
                if (l != null) l.onNativePlaybackToggled(isPlaying);
            }
        });
    }

    public void notifyPlaybackFinished() {
        mainHandler.post(new Runnable() {
            @Override public void run() {
                Listener l = listener;
                if (l != null) l.onPlaybackFinished();
            }
        });
    }

    public void notifyPlaybackStalled() {
        mainHandler.post(new Runnable() {
            @Override public void run() {
                Listener l = listener;
                if (l != null) l.onPlaybackStalled();
            }
        });
    }

    public void notifyTick(final long posMs, final long durMs, final boolean isPlaying, final boolean isBuffering) {
        Listener l = listener;
        if (l != null) {
            l.onPlaybackTick(posMs, durMs, isPlaying, isBuffering);
        }
    }

    // ---- Internal MediaSession & Notification helpers ----

    private void updateNativePlaybackState(boolean isPlaying, long positionMs, long durationMs) {
        if (mediaSession == null || stateBuilder == null) return;
        if (durationMs > 0 && durationMs != currentDurationMs) {
            currentDurationMs = durationMs;
            setMetadataOnSession();
        }
        int state = isPlaying ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED;
        stateBuilder.setState(state, positionMs, isPlaying ? 1.0f : 0.0f, SystemClock.elapsedRealtime());
        mediaSession.setPlaybackState(stateBuilder.build());
        showOrUpdateNotification(isPlaying);
    }

    private void updateNativeMetadata(final String title, final String artist, final String thumbUrl, final long durationMs) {
        if (mediaSession == null) return;
        currentTitle = title != null ? title : "";
        currentArtist = artist != null ? artist : "";
        currentThumbUrl = thumbUrl != null ? thumbUrl : "";
        currentDurationMs = Math.max(0, durationMs);
        currentArtwork = null;

        setMetadataOnSession();
        boolean isPlaying = stateBuilder != null
                && stateBuilder.build().getState() == PlaybackState.STATE_PLAYING;
        showOrUpdateNotification(isPlaying);

        if (thumbUrl != null && (thumbUrl.startsWith("https://")
                || thumbUrl.startsWith("http://127.0.0.1")
                || thumbUrl.startsWith("http://localhost"))) {
            final String targetThumb = thumbUrl;
            artworkExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    HttpURLConnection conn = null;
                    try {
                        conn = (HttpURLConnection) new URL(targetThumb).openConnection();
                        conn.setConnectTimeout(8000);
                        conn.setReadTimeout(8000);
                        conn.setInstanceFollowRedirects(true);
                        if (conn.getResponseCode() != 200) return;

                        ByteArrayOutputStream baos = new ByteArrayOutputStream();
                        try (InputStream in = conn.getInputStream()) {
                            byte[] buf = new byte[8192];
                            int n;
                            int total = 0;
                            final int maxBytes = 4 * 1024 * 1024;
                            while ((n = in.read(buf)) > 0) {
                                total += n;
                                if (total > maxBytes) return;
                                baos.write(buf, 0, n);
                            }
                        }
                        byte[] imgBytes = baos.toByteArray();
                        BitmapFactory.Options bounds = new BitmapFactory.Options();
                        bounds.inJustDecodeBounds = true;
                        BitmapFactory.decodeByteArray(imgBytes, 0, imgBytes.length, bounds);

                        BitmapFactory.Options decodeOpts = new BitmapFactory.Options();
                        int sample = 1;
                        while (bounds.outWidth / sample > 512 || bounds.outHeight / sample > 512) {
                            sample *= 2;
                        }
                        decodeOpts.inSampleSize = sample;
                        final Bitmap bmp = BitmapFactory.decodeByteArray(imgBytes, 0, imgBytes.length, decodeOpts);
                        if (bmp == null) return;

                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (targetThumb.equals(currentThumbUrl)) {
                                    currentArtwork = bmp;
                                    setMetadataOnSession();
                                    boolean nowPlaying = stateBuilder != null
                                            && stateBuilder.build().getState() == PlaybackState.STATE_PLAYING;
                                    showOrUpdateNotification(nowPlaying);
                                }
                            }
                        });
                    } catch (Exception e) {
                        Log.w("VamusArtwork", "Artwork fetch failed", e);
                    } finally {
                        if (conn != null) conn.disconnect();
                    }
                }
            });
        }
    }

    private void setMetadataOnSession() {
        if (mediaSession == null) return;
        MediaMetadata.Builder metaBuilder = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, currentTitle)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, currentArtist);

        long dur = currentDurationMs;
        if (dur <= 0) {
            MediaPlaybackService svc = MediaPlaybackService.getInstance();
            if (svc != null) dur = svc.getDuration();
        }
        if (dur > 0) {
            metaBuilder.putLong(MediaMetadata.METADATA_KEY_DURATION, dur);
        }
        if (currentArtwork != null) {
            metaBuilder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, currentArtwork);
        }
        mediaSession.setMetadata(metaBuilder.build());
    }

    private Notification buildNotification(boolean isPlaying) {
        Intent intent = new Intent(appContext, MainActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pendingIntent = PendingIntent.getActivity(
                appContext, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        Notification.Action prevAction = new Notification.Action.Builder(
                android.R.drawable.ic_media_previous, "Previous",
                createPlaybackPendingIntent("ACTION_PREV")
        ).build();

        Notification.Action playPauseAction = new Notification.Action.Builder(
                isPlaying ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                isPlaying ? "Pause" : "Play",
                createPlaybackPendingIntent("ACTION_PLAY_PAUSE")
        ).build();

        Notification.Action nextAction = new Notification.Action.Builder(
                android.R.drawable.ic_media_next, "Next",
                createPlaybackPendingIntent("ACTION_NEXT")
        ).build();

        Notification.Builder builder = new Notification.Builder(appContext)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setSmallIcon(R.drawable.ic_notification_vamus)
                .addAction(prevAction)
                .addAction(playPauseAction)
                .addAction(nextAction)
                .setStyle(new Notification.MediaStyle()
                        .setShowActionsInCompactView(0, 1, 2)
                        .setMediaSession(mediaSession.getSessionToken()))
                .setContentTitle(currentTitle.isEmpty() ? "Vamus" : currentTitle)
                .setContentText(currentArtist)
                .setContentIntent(pendingIntent)
                .setOngoing(isPlaying);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setChannelId(CHANNEL_ID);
        }
        if (currentArtwork != null) {
            builder.setLargeIcon(currentArtwork);
        }
        return builder.build();
    }

    private void showOrUpdateNotification(boolean isPlaying) {
        if (mediaSession == null || notificationManager == null) return;

        String key = isPlaying + "|" + currentTitle + "|" + currentArtist
                + "|" + System.identityHashCode(currentArtwork);
        MediaPlaybackService svcCheck = MediaPlaybackService.getInstance();
        boolean needsForegroundPromotion = isPlaying && (svcCheck == null || !svcCheck.isForegroundActive());
        if (key.equals(lastNotificationKey) && !needsForegroundPromotion) {
            return;
        }
        lastNotificationKey = key;

        Notification notification = buildNotification(isPlaying);
        this.lastNotification = notification;

        MediaPlaybackService svc = MediaPlaybackService.getInstance();
        if (isPlaying) {
            if (svc == null) {
                Intent serviceIntent = new Intent(appContext, MediaPlaybackService.class);
                serviceIntent.setAction("START_FOREGROUND");
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        appContext.startForegroundService(serviceIntent);
                    } else {
                        appContext.startService(serviceIntent);
                    }
                } catch (Exception e) {
                    Log.e("VamusPlayback", "startForegroundService failed", e);
                }
            } else {
                svc.promoteToForeground(notification);
            }
        }

        try {
            notificationManager.notify(NOTIFICATION_ID, notification);
        } catch (Exception e) {
            Log.w("VamusPlayback", "notify failed", e);
        }
    }

    private PendingIntent createPlaybackPendingIntent(String action) {
        Intent intent = new Intent(appContext, MediaPlaybackService.class);
        intent.setAction(action);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return PendingIntent.getForegroundService(
                    appContext, action.hashCode(), intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        }
        return PendingIntent.getService(
                appContext, action.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
