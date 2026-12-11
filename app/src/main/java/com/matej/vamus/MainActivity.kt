package com.matej.vamus

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.system.Os
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.matej.vamus.data.Track
import com.matej.vamus.ui.VamusApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : ComponentActivity() {

    private val viewModel: VamusViewModel by viewModels()

    private var pendingImagePrefix: String? = null
    private var pendingImageAction: ((String) -> Unit)? = null

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Granted or declined — playback still works */ }

    private val pickImageLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        val action = pendingImageAction
        val prefix = pendingImagePrefix ?: "img"
        pendingImageAction = null
        pendingImagePrefix = null
        if (uri != null && action != null) {
            lifecycleScope.launch {
                val savedPath = withContext(Dispatchers.IO) {
                    copyDownsampledImageToInternalStorage(uri, prefix)
                }
                if (savedPath != null) {
                    action(savedPath)
                } else {
                    viewModel.showToast("Could not load selected image")
                }
            }
        }
    }

    private val exportBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch(Dispatchers.IO) {
            val result = runCatching {
                val json = viewModel.userStore.exportBackupJson()
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(json.toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            }
            withContext(Dispatchers.Main) {
                result.onSuccess {
                    viewModel.showToast("Backup exported successfully")
                }.onFailure {
                    viewModel.showToast("Export failed: ${it.message}")
                }
            }
        }
    }

    private val importBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch(Dispatchers.IO) {
            val result = runCatching {
                val raw = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: error("Empty file")
                viewModel.userStore.importBackupJson(raw).getOrThrow()
            }
            withContext(Dispatchers.Main) {
                result.onSuccess { summary ->
                    viewModel.showToast(summary)
                }.onFailure {
                    viewModel.showToast("Import failed: ${it.message}")
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )

        PlaybackBridge.init(applicationContext)
        requestNotificationPermissionIfNeeded()
        startEmbeddedPythonServerOnce()

        setContent {
            VamusApp(
                viewModel = viewModel,
                onPickWallpaper = {
                    pendingImagePrefix = "wallpaper"
                    pendingImageAction = { path ->
                        viewModel.userStore.updateTheme { it.copy(wallpaperUri = path) }
                        viewModel.showToast("Wallpaper updated")
                    }
                    pickImageLauncher.launch("image/*")
                },
                onPickPlaylistCover = { playlistId ->
                    val safeId = playlistId.replace(Regex("[^a-zA-Z0-9_-]"), "")
                    pendingImagePrefix = "pl_${safeId}_cover"
                    pendingImageAction = { path ->
                        viewModel.userStore.updatePlaylistCustomization(playlistId, customCover = path)
                        viewModel.showToast("Playlist cover updated")
                    }
                    pickImageLauncher.launch("image/*")
                },
                onPickPlaylistBanner = { playlistId ->
                    val safeId = playlistId.replace(Regex("[^a-zA-Z0-9_-]"), "")
                    pendingImagePrefix = "pl_${safeId}_banner"
                    pendingImageAction = { path ->
                        viewModel.userStore.updatePlaylistCustomization(playlistId, customBanner = path)
                        viewModel.showToast("Playlist banner updated")
                    }
                    pickImageLauncher.launch("image/*")
                },
                onExportBackup = {
                    exportBackupLauncher.launch("vamus_backup.json")
                },
                onImportBackup = {
                    importBackupLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                },
                onShareTrack = { track ->
                    shareTrack(track)
                }
            )
        }

        // Silent background update check after launch
        window.decorView.postDelayed({
            if (!isFinishing && !isDestroyed) {
                viewModel.checkForUpdates(this, silent = true)
            }
        }, 4500L)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun startEmbeddedPythonServerOnce() {
        if (PYTHON_SERVER_STARTED.compareAndSet(false, true)) {
            val appCtx = applicationContext
            Thread({
                try {
                    if (!Python.isStarted()) {
                        Os.setenv("VAMUS_DATA_DIR", backendDataDir(appCtx).path, true)
                        Python.start(AndroidPlatform(appCtx))
                    }
                    val py = Python.getInstance()
                    py.getModule("app").callAttr("start_server", "127.0.0.1", 5000)
                } catch (e: Exception) {
                    Log.e("VamusPython", "Failed to start local Python server", e)
                }
            }, "vamus-python-server").start()
        }
        viewModel.onBackendServerStarted()
    }

    /**
     * Where the backend keeps downloads and the library copy. They used to sit
     * next to app.py, in a folder Chaquopy deletes whenever the APK changes, so
     * every app update threw away all offline songs. Moves them out of there
     * once; must run before Python starts, because that is what deletes them.
     */
    private fun backendDataDir(ctx: Context): File {
        val dir = File(ctx.filesDir, "vamus").apply { mkdirs() }
        val old = File(ctx.filesDir, "chaquopy/AssetFinder/app")
        for (name in listOf("downloads", "vamus_user_data.json")) {
            val from = File(old, name)
            val to = File(dir, name)
            if (from.exists() && !to.exists()) from.renameTo(to)
        }
        return dir
    }

    private fun copyDownsampledImageToInternalStorage(uri: Uri, prefix: String): String? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { input ->
                BitmapFactory.decodeStream(input, null, bounds)
            } ?: return null

            var sample = 1
            val maxDim = 1600
            while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) {
                sample *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bitmap = contentResolver.openInputStream(uri)?.use { input ->
                BitmapFactory.decodeStream(input, null, decodeOpts)
            } ?: return null

            try {
                val dir = File(filesDir, "custom_images").apply { mkdirs() }
                // Clean up previous images for the same target slot so there is no disk leak
                dir.listFiles()?.forEach { existing ->
                    if (existing.name.startsWith("${prefix}_")) {
                        existing.delete()
                    }
                }
                val outFile = File(dir, "${prefix}_${System.currentTimeMillis()}.jpg")
                FileOutputStream(outFile).use { output ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 88, output)
                    output.flush()
                }
                Uri.fromFile(outFile).toString()
            } finally {
                bitmap.recycle()
            }
        }.getOrNull()
    }

    private fun shareTrack(track: Track) {
        val url = track.url.ifBlank { "https://www.youtube.com/watch?v=${track.id}" }
        val text = "${track.title} — ${track.artist}\n$url"
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, track.title)
            putExtra(Intent.EXTRA_TEXT, text)
        }
        runCatching {
            startActivity(Intent.createChooser(intent, "Share Track"))
        }
    }

    companion object {
        private val PYTHON_SERVER_STARTED = AtomicBoolean(false)
    }
}
