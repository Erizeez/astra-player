package com.astra.player.xrbridge

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import com.astra.astv.core.AstvContract
import com.astra.astv.core.AstvLaunchParams
import com.astra.astv.core.AstvSourceMode
import com.astra.player.model.SourceProtocol
import com.astra.player.vfs.LocalVfsHttpProxy
import java.io.File

object AstvXrHandoffController {
    private const val TAG = "AstvXrHandoff"

    fun isCompanionInstalled(context: Context): Boolean {
        return runCatching {
            val intent = Intent(AstvContract.ACTION_PLAY_ASTV).setPackage(AstvContract.COMPANION_PACKAGE)
            val resolved = context.packageManager.queryIntentActivities(intent, 0)
            resolved.isNotEmpty()
        }.getOrDefault(false)
    }

    fun launchCompanionPlayer(
        context: Context,
        fileUri: String,
        protocol: SourceProtocol,
        mediaKey: String,
        title: String,
        startPositionMs: Long,
        loopEnabled: Boolean,
        volume: Float,
        playbackSpeed: Float,
        debugTileGrid: Boolean,
        httpProxy: LocalVfsHttpProxy,
        forceBridgeHttp: Boolean = false,
        autoExitSec: Int = 0,
        showHudOnStart: Boolean = false,
    ): Boolean {
        return try {
            val (sourceMode, resolvedSourceUri) = if (protocol == SourceProtocol.LOCAL && !forceBridgeHttp) {
                val path = Uri.parse(fileUri).path ?: fileUri.removePrefix("file://")
                val localFile = File(path)
                if (localFile.exists()) {
                    val contentUri: Uri? = runCatching {
                        FileProvider.getUriForFile(context, AstvContract.FILE_PROVIDER_AUTHORITY, localFile)
                    }.onFailure { t ->
                        Log.w(TAG, "FileProvider.getUriForFile failed for $path: ${t.message}")
                    }.getOrNull()
                    if (contentUri != null) {
                        AstvSourceMode.PFD_URI to contentUri.toString()
                    } else {
                        AstvSourceMode.BRIDGE_HTTP to httpProxy.registerUri(fileUri)
                    }
                } else {
                    Log.w(TAG, "Local ASTV file not found at path=$path (uri=$fileUri), falling back to proxy")
                    AstvSourceMode.BRIDGE_HTTP to httpProxy.registerUri(fileUri)
                }
            } else {
                AstvSourceMode.BRIDGE_HTTP to httpProxy.registerUri(fileUri)
            }

            val params = AstvLaunchParams(
                sourceMode = sourceMode,
                sourceUri = resolvedSourceUri,
                originalMediaUri = fileUri,
                mediaKey = mediaKey,
                title = title,
                startPositionMs = startPositionMs,
                loopEnabled = loopEnabled,
                volume = volume,
                playbackSpeed = playbackSpeed,
                debugTileGrid = debugTileGrid,
                showHudOnStart = showHudOnStart,
                autoExitSec = autoExitSec,
            )

            val launchIntent = AstvContract.toLaunchIntent(params).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                if (sourceMode == AstvSourceMode.PFD_URI) {
                    val uri = Uri.parse(resolvedSourceUri)
                    setData(uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    context.grantUriPermission(
                        AstvContract.COMPANION_PACKAGE,
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
            }
            context.startActivity(launchIntent)
            Log.i(TAG, "Handed off ASTV to companion XR player: mode=$sourceMode title=$title startMs=$startPositionMs autoExit=$autoExitSec")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Companion XR handoff failed (falling back to Spatial SDK): ${t.message}", t)
            false
        }
    }
}
