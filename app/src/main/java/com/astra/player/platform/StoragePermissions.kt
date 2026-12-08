package com.astra.player.platform

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

data class LocalStoragePermissionSnapshot(
    val hasMediaReadPermission: Boolean,
    val hasAllFilesPermission: Boolean,
)

object StoragePermissions {
    const val ACTION_REQUEST_MEDIA = "media"
    const val ACTION_REQUEST_ALL_FILES = "all_files"
    const val EXTRA_MODE = "mode"
    const val EXTRA_ALLOW_SETTINGS_FALLBACK = "allow_settings_fallback"

    fun requiredMediaPermissionForSdk(sdkInt: Int = Build.VERSION.SDK_INT): String =
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_VIDEO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

    fun resolveSnapshot(
        sdkInt: Int,
        isExternalStorageManager: Boolean,
        mediaReadGranted: Boolean,
    ): LocalStoragePermissionSnapshot {
        val allFiles = sdkInt >= Build.VERSION_CODES.R && isExternalStorageManager
        return LocalStoragePermissionSnapshot(
            hasMediaReadPermission = allFiles || mediaReadGranted,
            hasAllFilesPermission = allFiles,
        )
    }

    fun checkSnapshot(context: Context): LocalStoragePermissionSnapshot {
        val sdkInt = Build.VERSION.SDK_INT
        val allFiles = sdkInt >= Build.VERSION_CODES.R && runCatching {
            Environment.isExternalStorageManager()
        }.getOrDefault(false)
        val perm = requiredMediaPermissionForSdk(sdkInt)
        val mediaGranted = ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
        return resolveSnapshot(
            sdkInt = sdkInt,
            isExternalStorageManager = allFiles,
            mediaReadGranted = mediaGranted,
        )
    }

    fun requestMediaPermission(context: Context, allowSettingsFallback: Boolean = false) {
        launchPermissionProxy(context, ACTION_REQUEST_MEDIA, allowSettingsFallback)
    }

    fun openAllFilesPermissionSettings(context: Context) {
        launchPermissionProxy(context, ACTION_REQUEST_ALL_FILES, allowSettingsFallback = true)
    }

    private fun launchPermissionProxy(
        context: Context,
        mode: String,
        allowSettingsFallback: Boolean,
    ) {
        val intent = Intent(context, StoragePermissionActivity::class.java).apply {
            putExtra(EXTRA_MODE, mode)
            putExtra(EXTRA_ALLOW_SETTINGS_FALLBACK, allowSettingsFallback)
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        runCatching { context.startActivity(intent) }
    }
}

/**
 * Lightweight translucent Activity used by Spatial panels (whose WindowContext may not be an
 * Activity) to show system runtime permission dialogs or "All files access" settings and refresh
 * the active directory immediately upon completion.
 */
class StoragePermissionActivity : Activity() {
    private var launchedAllFilesSettings = false
    private var requestStartedElapsedMs = 0L
    private var allowSettingsFallback = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val mode = intent?.getStringExtra(StoragePermissions.EXTRA_MODE) ?: StoragePermissions.ACTION_REQUEST_MEDIA
        allowSettingsFallback = intent?.getBooleanExtra(StoragePermissions.EXTRA_ALLOW_SETTINGS_FALLBACK, false) ?: false
        if (mode == StoragePermissions.ACTION_REQUEST_ALL_FILES && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (Environment.isExternalStorageManager()) {
                AstraApp.controller.refreshLocalPermissionState(refreshIfChanged = true)
                finish()
                return
            }
            launchedAllFilesSettings = true
            val settingsIntent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:$packageName")
            }
            val fallbackIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
            runCatching { startActivityForResult(settingsIntent, REQ_ALL_FILES) }
                .onFailure {
                    runCatching { startActivityForResult(fallbackIntent, REQ_ALL_FILES) }
                        .onFailure { finish() }
                }
            return
        }

        val perm = StoragePermissions.requiredMediaPermissionForSdk()
        if (StoragePermissions.checkSnapshot(this).hasMediaReadPermission) {
            AstraApp.controller.refreshLocalPermissionState(refreshIfChanged = true)
            finish()
            return
        }
        markRequestedBefore()
        requestStartedElapsedMs = android.os.SystemClock.elapsedRealtime()
        ActivityCompat.requestPermissions(this, arrayOf(perm), REQ_MEDIA)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = StoragePermissions.checkSnapshot(this).hasMediaReadPermission
        val perm = StoragePermissions.requiredMediaPermissionForSdk()
        val elapsedMs = android.os.SystemClock.elapsedRealtime() - requestStartedElapsedMs
        val suppressedBySystem = !granted &&
            allowSettingsFallback &&
            elapsedMs < 400L &&
            !ActivityCompat.shouldShowRequestPermissionRationale(this, perm)
        if (suppressedBySystem) {
            val detailsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
            runCatching {
                startActivityForResult(detailsIntent, REQ_ALL_FILES)
                return
            }
        }
        AstraApp.controller.refreshLocalPermissionState(refreshIfChanged = true)
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        launchedAllFilesSettings = false
        AstraApp.controller.refreshLocalPermissionState(refreshIfChanged = true)
        finish()
    }

    override fun onResume() {
        super.onResume()
        if (launchedAllFilesSettings && isFinishing.not()) {
            // Some OS builds return cleanly via onActivityResult; keep safe fallback only if needed.
        }
    }

    private fun wasRequestedBefore(): Boolean =
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getBoolean(KEY_REQUESTED_MEDIA, false)

    private fun markRequestedBefore() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().putBoolean(KEY_REQUESTED_MEDIA, true).apply()
    }

    companion object {
        private const val REQ_MEDIA = 4101
        private const val REQ_ALL_FILES = 4102
        private const val PREFS_NAME = "astra_perm_prefs"
        private const val KEY_REQUESTED_MEDIA = "requested_media_before"
    }
}
