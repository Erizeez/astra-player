package com.astra.astv.core

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle

enum class AstvSourceMode {
    PFD_URI,
    BRIDGE_HTTP,
    DIRECT_PATH,
}

data class AstvLaunchParams(
    val protocolVersion: Int = AstvContract.PROTOCOL_VERSION,
    val sourceMode: AstvSourceMode,
    val sourceUri: String,
    val originalMediaUri: String,
    val mediaKey: String,
    val title: String,
    val startPositionMs: Long = 0L,
    val loopEnabled: Boolean = true,
    val volume: Float = 1.0f,
    val playbackSpeed: Float = 1.0f,
    val debugTileGrid: Boolean = false,
    val colorSpacePref: String = "P3",
    val callerPackage: String = AstvContract.BRIDGE_SERVICE_PACKAGE,
    val callerActivity: String = AstvContract.CALLER_LAUNCH_ACTIVITY,
    val autoExitSec: Int = 0,
    val showHudOnStart: Boolean = false,
)

data class AstvPlaybackResult(
    val mediaKey: String,
    val originalMediaUri: String,
    val lastPositionMs: Long,
    val durationMs: Long,
    val exitReason: String,
    val avgFps: Float,
    val avgGpuMs: Float,
    val completed: Boolean,
)

object AstvContract {
    const val PROTOCOL_VERSION = 1

    const val COMPANION_PACKAGE = "com.eriz.astraplayer.xr"
    const val COMPANION_ACTIVITY = "com.astra.xrplayer.AstvOpenXrPlayerActivity"
    const val ACTION_PLAY_ASTV = "com.eriz.astraplayer.xr.ACTION_PLAY_ASTV"
    const val ACTION_ASTV_RESULT = "com.eriz.astraplayer.ACTION_ASTV_PLAYBACK_RESULT"

    const val BRIDGE_SERVICE_PACKAGE = "com.eriz.astraplayer"
    const val CALLER_LAUNCH_ACTIVITY = "com.astra.player.platform.LaunchActivity"
    const val BRIDGE_SERVICE_CLASS = "com.astra.player.xrbridge.AstvStreamBridgeService"
    const val BRIDGE_PERMISSION = "com.eriz.astraplayer.permission.ASTV_XR_BRIDGE"
    const val FILE_PROVIDER_AUTHORITY = "com.eriz.astraplayer.astvfileprovider"

    // Messenger IPC constants between :astv-xr-player and :app AstvStreamBridgeService
    const val MSG_PING = 1
    const val MSG_REPORT_RESULT = 2
    const val MSG_REGISTER_URI = 3
    const val MSG_REGISTER_URI_REPLY = 4
    const val KEY_VFS_URI = "vfs_uri"
    const val KEY_STREAM_URL = "stream_url"

    const val EXTRA_PROTOCOL_VERSION = "astv_protocol_version"
    const val EXTRA_SOURCE_MODE = "astv_source_mode"
    const val EXTRA_SOURCE_URI = "astv_source_uri"
    const val EXTRA_ORIGINAL_MEDIA_URI = "astv_original_media_uri"
    const val EXTRA_MEDIA_KEY = "astv_media_key"
    const val EXTRA_TITLE = "astv_title"
    const val EXTRA_START_POSITION_MS = "astv_start_position_ms"
    const val EXTRA_LOOP_ENABLED = "astv_loop_enabled"
    const val EXTRA_VOLUME = "astv_volume"
    const val EXTRA_PLAYBACK_SPEED = "astv_playback_speed"
    const val EXTRA_DEBUG_TILE_GRID = "astv_debug_tile_grid"
    const val EXTRA_COLOR_SPACE_PREF = "astv_color_space_pref"
    const val EXTRA_CALLER_PACKAGE = "astv_caller_package"
    const val EXTRA_CALLER_ACTIVITY = "astv_caller_activity"
    const val EXTRA_AUTO_EXIT_SEC = "auto_exit_sec"
    const val EXTRA_SHOW_HUD_ON_START = "show_hud_on_start"

    const val EXTRA_RESULT_POSITION_MS = "astv_result_position_ms"
    const val EXTRA_RESULT_DURATION_MS = "astv_result_duration_ms"
    const val EXTRA_RESULT_EXIT_REASON = "astv_result_exit_reason"
    const val EXTRA_RESULT_AVG_FPS = "astv_result_avg_fps"
    const val EXTRA_RESULT_AVG_GPU_MS = "astv_result_avg_gpu_ms"
    const val EXTRA_RESULT_COMPLETED = "astv_result_completed"

    fun toLaunchIntent(params: AstvLaunchParams): Intent {
        return Intent(ACTION_PLAY_ASTV).apply {
            component = ComponentName(COMPANION_PACKAGE, COMPANION_ACTIVITY)
            putExtra(EXTRA_PROTOCOL_VERSION, params.protocolVersion)
            putExtra(EXTRA_SOURCE_MODE, params.sourceMode.name)
            putExtra(EXTRA_SOURCE_URI, params.sourceUri)
            putExtra(EXTRA_ORIGINAL_MEDIA_URI, params.originalMediaUri)
            putExtra(EXTRA_MEDIA_KEY, params.mediaKey)
            putExtra(EXTRA_TITLE, params.title)
            putExtra(EXTRA_START_POSITION_MS, params.startPositionMs)
            putExtra(EXTRA_LOOP_ENABLED, params.loopEnabled)
            putExtra(EXTRA_VOLUME, params.volume)
            putExtra(EXTRA_PLAYBACK_SPEED, params.playbackSpeed)
            putExtra(EXTRA_DEBUG_TILE_GRID, params.debugTileGrid)
            putExtra(EXTRA_COLOR_SPACE_PREF, params.colorSpacePref)
            putExtra(EXTRA_CALLER_PACKAGE, params.callerPackage)
            putExtra(EXTRA_CALLER_ACTIVITY, params.callerActivity)
            putExtra(EXTRA_AUTO_EXIT_SEC, params.autoExitSec)
            putExtra(EXTRA_SHOW_HUD_ON_START, params.showHudOnStart)
        }
    }

    fun fromLaunchIntent(intent: Intent?): AstvLaunchParams? {
        if (intent == null) return null
        val extras = intent.extras
        val rawUri = intent.getStringExtra(EXTRA_SOURCE_URI)
            ?: intent.data?.toString()
            ?: return null
        val modeStr = intent.getStringExtra(EXTRA_SOURCE_MODE)
        val sourceMode = when {
            modeStr != null -> runCatching { AstvSourceMode.valueOf(modeStr) }.getOrNull()
            rawUri.startsWith("content://") -> AstvSourceMode.PFD_URI
            rawUri.startsWith("http://") || rawUri.startsWith("https://") -> AstvSourceMode.BRIDGE_HTTP
            else -> AstvSourceMode.DIRECT_PATH
        } ?: AstvSourceMode.DIRECT_PATH

        val origUri = intent.getStringExtra(EXTRA_ORIGINAL_MEDIA_URI) ?: rawUri
        return AstvLaunchParams(
            protocolVersion = readInt(extras, EXTRA_PROTOCOL_VERSION, PROTOCOL_VERSION),
            sourceMode = sourceMode,
            sourceUri = rawUri,
            originalMediaUri = origUri,
            mediaKey = intent.getStringExtra(EXTRA_MEDIA_KEY) ?: origUri,
            title = intent.getStringExtra(EXTRA_TITLE) ?: rawUri.substringAfterLast('/').ifEmpty { "ASTV Video" },
            startPositionMs = readLong(extras, EXTRA_START_POSITION_MS, 0L).coerceAtLeast(0L),
            loopEnabled = readBoolean(extras, EXTRA_LOOP_ENABLED, true),
            volume = readFloat(extras, EXTRA_VOLUME, 1.0f).coerceIn(0f, 1f),
            playbackSpeed = readFloat(extras, EXTRA_PLAYBACK_SPEED, 1.0f).coerceIn(0.25f, 3.0f),
            debugTileGrid = readBoolean(extras, EXTRA_DEBUG_TILE_GRID, false),
            colorSpacePref = intent.getStringExtra(EXTRA_COLOR_SPACE_PREF) ?: "P3",
            callerPackage = intent.getStringExtra(EXTRA_CALLER_PACKAGE) ?: "",
            callerActivity = intent.getStringExtra(EXTRA_CALLER_ACTIVITY) ?: "",
            autoExitSec = readInt(extras, EXTRA_AUTO_EXIT_SEC, 0).coerceIn(0, 36000),
            showHudOnStart = readBoolean(extras, EXTRA_SHOW_HUD_ON_START, false),
        )
    }

    fun toResultJson(result: AstvPlaybackResult): String {
        return org.json.JSONObject().apply {
            put(EXTRA_MEDIA_KEY, result.mediaKey)
            put(EXTRA_ORIGINAL_MEDIA_URI, result.originalMediaUri)
            put(EXTRA_RESULT_POSITION_MS, result.lastPositionMs)
            put(EXTRA_RESULT_DURATION_MS, result.durationMs)
            put(EXTRA_RESULT_EXIT_REASON, result.exitReason)
            put(EXTRA_RESULT_AVG_FPS, result.avgFps.toDouble())
            put(EXTRA_RESULT_AVG_GPU_MS, result.avgGpuMs.toDouble())
            put(EXTRA_RESULT_COMPLETED, result.completed)
        }.toString()
    }

    fun fromResultJson(jsonText: String): AstvPlaybackResult? {
        val obj = org.json.JSONObject(jsonText)
        val key = obj.optString(EXTRA_MEDIA_KEY, "")
        if (key.isEmpty()) return null
        return AstvPlaybackResult(
            mediaKey = key,
            originalMediaUri = obj.optString(EXTRA_ORIGINAL_MEDIA_URI, key),
            lastPositionMs = obj.optLong(EXTRA_RESULT_POSITION_MS, 0L),
            durationMs = obj.optLong(EXTRA_RESULT_DURATION_MS, 0L),
            exitReason = obj.optString(EXTRA_RESULT_EXIT_REASON, "unknown"),
            avgFps = obj.optDouble(EXTRA_RESULT_AVG_FPS, 0.0).toFloat(),
            avgGpuMs = obj.optDouble(EXTRA_RESULT_AVG_GPU_MS, -1.0).toFloat(),
            completed = obj.optBoolean(EXTRA_RESULT_COMPLETED, false),
        )
    }

    fun toResultBundle(result: AstvPlaybackResult): Bundle {
        return Bundle().apply {
            putString(EXTRA_MEDIA_KEY, result.mediaKey)
            putString(EXTRA_ORIGINAL_MEDIA_URI, result.originalMediaUri)
            putLong(EXTRA_RESULT_POSITION_MS, result.lastPositionMs)
            putLong(EXTRA_RESULT_DURATION_MS, result.durationMs)
            putString(EXTRA_RESULT_EXIT_REASON, result.exitReason)
            putFloat(EXTRA_RESULT_AVG_FPS, result.avgFps)
            putFloat(EXTRA_RESULT_AVG_GPU_MS, result.avgGpuMs)
            putBoolean(EXTRA_RESULT_COMPLETED, result.completed)
        }
    }

    fun fromResultBundle(bundle: Bundle?): AstvPlaybackResult? {
        if (bundle == null) return null
        val mediaKey = bundle.getString(EXTRA_MEDIA_KEY) ?: return null
        return AstvPlaybackResult(
            mediaKey = mediaKey,
            originalMediaUri = bundle.getString(EXTRA_ORIGINAL_MEDIA_URI) ?: mediaKey,
            lastPositionMs = bundle.getLong(EXTRA_RESULT_POSITION_MS, 0L),
            durationMs = bundle.getLong(EXTRA_RESULT_DURATION_MS, 0L),
            exitReason = bundle.getString(EXTRA_RESULT_EXIT_REASON) ?: "unknown",
            avgFps = bundle.getFloat(EXTRA_RESULT_AVG_FPS, 0f),
            avgGpuMs = bundle.getFloat(EXTRA_RESULT_AVG_GPU_MS, -1f),
            completed = bundle.getBoolean(EXTRA_RESULT_COMPLETED, false),
        )
    }

    @Suppress("DEPRECATION")
    private fun readInt(extras: Bundle?, key: String, fallback: Int): Int {
        if (extras == null || !extras.containsKey(key)) return fallback
        return when (val v = extras.get(key)) {
            is Number -> v.toInt()
            is String -> v.toIntOrNull() ?: fallback
            else -> fallback
        }
    }

    @Suppress("DEPRECATION")
    private fun readLong(extras: Bundle?, key: String, fallback: Long): Long {
        if (extras == null || !extras.containsKey(key)) return fallback
        return when (val v = extras.get(key)) {
            is Number -> v.toLong()
            is String -> v.toLongOrNull() ?: fallback
            else -> fallback
        }
    }

    @Suppress("DEPRECATION")
    private fun readFloat(extras: Bundle?, key: String, fallback: Float): Float {
        if (extras == null || !extras.containsKey(key)) return fallback
        return when (val v = extras.get(key)) {
            is Number -> v.toFloat()
            is String -> v.toFloatOrNull() ?: fallback
            else -> fallback
        }
    }

    @Suppress("DEPRECATION")
    private fun readBoolean(extras: Bundle?, key: String, fallback: Boolean): Boolean {
        if (extras == null || !extras.containsKey(key)) return fallback
        return when (val v = extras.get(key)) {
            is Boolean -> v
            is String -> v.equals("true", ignoreCase = true) || v == "1"
            is Number -> v.toInt() != 0
            else -> fallback
        }
    }
}
