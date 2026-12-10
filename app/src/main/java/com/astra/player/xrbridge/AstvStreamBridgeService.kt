package com.astra.player.xrbridge

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import com.astra.astv.core.AstvContract
import com.astra.player.platform.AstraApp

/**
 * Signature-permission protected bridge Service hosted in `:app` (`com.eriz.astraplayer`).
 *
 * 1. While `:astv-xr-player` streams NAS `.astv` (SMB2/3, WebDAV, DLNA) over `LocalVfsHttpProxy`,
 *    binding with `BIND_AUTO_CREATE | BIND_IMPORTANT` prevents Android 15/16 App Freezer from
 *    freezing `:app`'s loopback proxy threads.
 * 2. Receives playback results / resume positions over Messenger IPC.
 */
class AstvStreamBridgeService : Service() {
    companion object {
        private const val TAG = "AstvStreamBridgeSvc"
    }

    private val handler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                AstvContract.MSG_PING -> Unit
                AstvContract.MSG_REPORT_RESULT -> {
                    val result = AstvContract.fromResultBundle(msg.data)
                    if (result != null) {
                        Log.i(TAG, "Received Messenger result: pos=${result.lastPositionMs}ms fps=${result.avgFps} reason=${result.exitReason}")
                        AstraApp.controllerIfInitialized()?.onCompanionAstvPlaybackResult(result)
                    }
                }
                AstvContract.MSG_REGISTER_URI -> {
                    val vfsUri = msg.data?.getString(AstvContract.KEY_VFS_URI)
                    val replyTo = msg.replyTo
                    if (!vfsUri.isNullOrBlank() && replyTo != null) {
                        val proxyUrl = runCatching {
                            AstraApp.controller.ensureAstvBridgeProxy().registerUri(vfsUri)
                        }.getOrNull()
                        val reply = Message.obtain(null, AstvContract.MSG_REGISTER_URI_REPLY).apply {
                            data = Bundle().apply {
                                putString(AstvContract.KEY_STREAM_URL, proxyUrl ?: "")
                            }
                        }
                        runCatching { replyTo.send(reply) }
                    }
                }
                else -> super.handleMessage(msg)
            }
        }
    }

    private val messenger = Messenger(handler)

    override fun onBind(intent: Intent?): IBinder {
        Log.i(TAG, "Client bound to AstvStreamBridgeService")
        return messenger.binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Log.i(TAG, "Client unbound from AstvStreamBridgeService")
        return super.onUnbind(intent)
    }
}
