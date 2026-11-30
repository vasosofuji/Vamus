package com.matej.vamus;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import androidx.core.content.FileProvider;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * In-app updates for a sideloaded APK.
 *
 * Vamus is distributed as an APK rather than through a store, so there is no
 * platform update channel. Without this, shipping a fix means telling every
 * user to go and find the new file themselves — which in practice means most
 * of them never update.
 *
 * The flow is:
 *   1. Fetch a small JSON manifest from the release repo over HTTPS.
 *   2. Compare its versionCode against the installed one.
 *   3. If newer, download the APK into the app's own cache directory.
 *   4. Hand it to the system package installer via FileProvider.
 *
 * What this deliberately does NOT do is install anything by itself. Android
 * shows its own confirmation screen and verifies that the new APK is signed
 * with the same key as the installed one; an update signed with a different
 * key is refused rather than silently replacing the app. That check is the
 * security boundary here, which is why the manifest URL only decides *what*
 * to download, never whether it is trusted.
 */
public final class UpdateManager {

    /**
     * Update manifest. Must be HTTPS: over plain HTTP anyone on the network
     * could point the app at an APK of their choosing. It would still have to
     * pass Android's signature check to install, but there is no reason to
     * hand out that opportunity.
     */
    static final String UPDATE_MANIFEST_URL =
            "https://raw.githubusercontent.com/vasosofuji/vamus-apk/main/update.json";

    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int READ_TIMEOUT_MS = 30000;
    private static final long MAX_APK_BYTES = 300L * 1024 * 1024;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean DOWNLOAD_IN_PROGRESS = new AtomicBoolean(false);

    private UpdateManager() {}

    private static boolean isTrustedApkUrl(String apkUrl) {
        if (apkUrl == null || !apkUrl.startsWith("https://")) return false;
        try {
            URL u = new URL(apkUrl);
            String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.US);
            if ("github.com".equals(host)) {
                // The repo was renamed vamus-apk -> Vamus; GitHub redirects the old path.
                String path = u.getPath() == null ? "" : u.getPath().toLowerCase(Locale.US);
                return path.startsWith("/vasosofuji/vamus-apk/releases/")
                        || path.startsWith("/vasosofuji/vamus/releases/");
            }
            return host.endsWith(".githubusercontent.com");
        } catch (Exception e) {
            return false;
        }
    }

    public interface Callback {
        void onResult(String json);
    }

    private static String jsonError(String message) {
        try {
            return new JSONObject().put("ok", false).put("error", message).toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"unknown\"}";
        }
    }

    /**
     * Fetch the manifest and compare versions. Runs off the main thread and
     * reports back on it.
     */
    public static void checkForUpdate(final Activity activity, final long installedVersionCode,
                               final Callback callback) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                String result;
                HttpURLConnection conn = null;
                try {
                    URL url = new URL(UPDATE_MANIFEST_URL);
                    if (!"https".equalsIgnoreCase(url.getProtocol())) {
                        throw new SecurityException("update manifest must be served over HTTPS");
                    }
                    conn = (HttpURLConnection) url.openConnection();
                    conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                    conn.setReadTimeout(READ_TIMEOUT_MS);
                    conn.setRequestProperty("Accept", "application/json");
                    conn.setRequestProperty("Cache-Control", "no-cache");

                    int code = conn.getResponseCode();
                    if (code != 200) {
                        result = jsonError("manifest HTTP " + code);
                    } else {
                        StringBuilder sb = new StringBuilder();
                        try (InputStream in = conn.getInputStream()) {
                            byte[] buf = new byte[4096];
                            int n;
                            // Cap the read: a manifest is a few hundred bytes, and
                            // an unbounded read of an unexpected response would
                            // happily fill memory.
                            while ((n = in.read(buf)) > 0 && sb.length() < 64 * 1024) {
                                sb.append(new String(buf, 0, n, "UTF-8"));
                            }
                        }

                        JSONObject manifest = new JSONObject(sb.toString());
                        long latest = manifest.optLong("versionCode", 0);
                        String apkUrl = manifest.optString("apkUrl", "");
                        boolean secureApkUrl = isTrustedApkUrl(apkUrl);

                        JSONObject out = new JSONObject()
                                .put("ok", true)
                                .put("updateAvailable", latest > installedVersionCode && secureApkUrl)
                                .put("installedVersionCode", installedVersionCode)
                                .put("versionCode", latest)
                                .put("versionName", manifest.optString("versionName", ""))
                                .put("releaseNotes", manifest.optString("releaseNotes", ""))
                                .put("apkUrl", secureApkUrl ? apkUrl : "")
                                .put("sizeBytes", manifest.optLong("sizeBytes", 0))
                                .put("mandatory", manifest.optBoolean("mandatory", false));
                        if (latest > installedVersionCode && !secureApkUrl) {
                            out.put("warning", "apkUrl is not https; refusing to offer it");
                        }
                        result = out.toString();
                    }
                } catch (Exception e) {
                    result = jsonError(String.valueOf(e.getMessage()));
                } finally {
                    if (conn != null) conn.disconnect();
                }

                final String finalResult = result;
                MAIN.post(new Runnable() {
                    @Override public void run() { callback.onResult(finalResult); }
                });
            }
        }, "vamus-update-check").start();
    }

    /**
     * Download the APK, reporting progress into the WebView, then open the
     * installer.
     */
    public static void downloadAndInstall(final Activity activity, final String apkUrl,
                                   final ProgressReporter reporter) {
        if (!DOWNLOAD_IN_PROGRESS.compareAndSet(false, true)) {
            reporter.onError("update download already in progress");
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                HttpURLConnection conn = null;
                File target = null;
                try {
                    if (!isTrustedApkUrl(apkUrl)) {
                        throw new SecurityException("refusing untrusted or non-HTTPS APK URL");
                    }

                    File dir = new File(activity.getCacheDir(), "updates");
                    if (!dir.exists() && !dir.mkdirs()) {
                        throw new java.io.IOException("could not create update directory");
                    }
                    // Only ever one update file: a previous partial download
                    // must not be mistaken for a complete one.
                    for (File old : dir.listFiles() != null ? dir.listFiles() : new File[0]) {
                        //noinspection ResultOfMethodCallIgnored
                        old.delete();
                    }
                    target = new File(dir, "vamus-update.apk");

                    URL url = new URL(apkUrl);
                    conn = (HttpURLConnection) url.openConnection();
                    conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                    conn.setReadTimeout(READ_TIMEOUT_MS);
                    conn.setInstanceFollowRedirects(true);
                    int code = conn.getResponseCode();
                    if (code != 200) throw new java.io.IOException("HTTP " + code);
                    if (!"https".equalsIgnoreCase(conn.getURL().getProtocol())) {
                        throw new SecurityException("update redirected to non-HTTPS URL");
                    }

                    long total = conn.getContentLengthLong();
                    long written = 0;
                    try (InputStream in = conn.getInputStream();
                         FileOutputStream out = new FileOutputStream(target)) {
                        byte[] buf = new byte[16 * 1024];
                        int n;
                        int lastPercent = -1;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                            written += n;
                            if (written > MAX_APK_BYTES) {
                                throw new java.io.IOException("update exceeds size limit");
                            }
                            if (total > 0) {
                                int percent = (int) ((written * 100) / total);
                                // Only report on change, or the JS bridge is hit
                                // hundreds of times a second for no benefit.
                                if (percent != lastPercent) {
                                    lastPercent = percent;
                                    reporter.onProgress(percent, written, total);
                                }
                            }
                        }
                        out.flush();
                    }

                    if (written == 0) throw new java.io.IOException("empty download");
                    if (total > 0 && written != total) {
                        throw new java.io.IOException("truncated download");
                    }

                    install(activity, target);
                    reporter.onComplete();
                } catch (Exception e) {
                    if (target != null && target.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        target.delete();
                    }
                    reporter.onError(String.valueOf(e.getMessage()));
                } finally {
                    if (conn != null) conn.disconnect();
                    DOWNLOAD_IN_PROGRESS.set(false);
                }
            }
        }, "vamus-update-download").start();
    }

    private static void install(final Activity activity, final File apk) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Uri uri = FileProvider.getUriForFile(
                            activity, activity.getPackageName() + ".fileprovider", apk);
                    Intent intent = new Intent(Intent.ACTION_VIEW);
                    intent.setDataAndType(uri, "application/vnd.android.package-archive");
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    activity.startActivity(intent);
                } catch (Exception e) {
                    android.util.Log.e("VamusUpdate", "install intent failed", e);
                }
            }
        });
    }

    /**
     * On Android 8+ the app needs the user's permission to install packages.
     * Returns true when it already has it.
     */
    public static boolean canRequestInstall(Activity activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true;
        try {
            return activity.getPackageManager().canRequestPackageInstalls();
        } catch (Exception e) {
            return false;
        }
    }

    /** Send the user to the "allow from this source" settings screen. */
    public static void openInstallPermissionSettings(Activity activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        try {
            Intent intent = new Intent(
                    android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + activity.getPackageName()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (Exception e) {
            android.util.Log.e("VamusUpdate", "could not open install settings", e);
        }
    }

    public interface ProgressReporter {
        void onProgress(int percent, long written, long total);
        void onComplete();
        void onError(String message);
    }
}
