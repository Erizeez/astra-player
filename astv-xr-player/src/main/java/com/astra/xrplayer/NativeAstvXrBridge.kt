package com.astra.xrplayer

import android.app.Activity
import android.util.Log

interface XrPlayerNativeCallbacks {
    fun onNativeOesTexturesCreated(texIds: IntArray)

    fun onNativePrepareFrame(
        gazeYawDeg: Float,
        gazePitchDeg: Float,
        headYawDeg: Float,
        headPitchDeg: Float,
        eyeTracked: Boolean,
        hudVisible: Boolean,
        hoverValid: Boolean,
        triggerClicked: Boolean,
        hoverU: Float,
        hoverV: Float,
        buttonMask: Int,
        thumbX: Float,
        thumbY: Float,
        fpsNow: Float,
        gpuMsNow: Float,
        colorSpaceName: String,
        outInts: IntArray,
        outFloats: FloatArray,
        outTexMatrices: FloatArray,
    ): Boolean

    fun onNativePullHudRgba(dstBytes: ByteArray): Boolean

    fun onNativeSessionFinished(
        ok: Boolean,
        errorMsg: String,
        avgFps: Float,
        avgGpuMs: Float,
        exitReason: String,
    )
}

object NativeAstvXrBridge {
    private const val TAG = "NativeAstvXrBridge"

    @Volatile
    private var loaded = false

    fun isLoaded(): Boolean = loaded

    fun stopSessionIfLoaded(waitJoin: Boolean, reason: String) {
        if (!loaded) return
        runCatching { nativeStopSession(waitJoin, reason) }
    }

    fun ensureLoaded(): Boolean {
        if (loaded) return true
        synchronized(this) {
            if (loaded) return true
            try {
                System.loadLibrary("openxr_loader")
            } catch (t: UnsatisfiedLinkError) {
                Log.w(TAG, "Optional explicit openxr_loader load: ${t.message}")
            }
            return try {
                System.loadLibrary("astv_xr_player")
                loaded = true
                true
            } catch (t: UnsatisfiedLinkError) {
                Log.e(TAG, "Failed to load astv_xr_player: ${t.message}", t)
                false
            }
        }
    }

    external fun nativeStartSession(
        activity: Activity,
        stereoLayout: Int,
        baseHFovRad: Float,
        baseWidth: Int,
        baseHeight: Int,
        tileWidth: Int,
        tileHeight: Int,
        laplacianMode: Int,
        residualGainHi: Float,
        residualGainMid: Float,
        hdrMode: Int,
        debugTileGrid: Boolean,
        showHudOnStart: Boolean,
        targetHz: Float,
        colorSpacePref: String,
        autoExitSec: Int,
        callbackObj: XrPlayerNativeCallbacks,
    )

    external fun nativeSetDebugTileGrid(enabled: Boolean)
    external fun nativeSetHudVisible(visible: Boolean)
    external fun nativeSetColorSpace(csName: String)
    external fun nativeRecenter()
    external fun nativeStopSession(waitJoin: Boolean, reason: String)
}
