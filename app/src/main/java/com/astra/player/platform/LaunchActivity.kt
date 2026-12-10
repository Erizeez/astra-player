package com.astra.player.platform

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.astra.astv.core.AstvContract
import com.pico.spatial.ui.platform.stub.SpatialLaunchActivity

class LaunchActivity : SpatialLaunchActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestEyeTrackingPermissionIfDeclared()
        handleCompanionIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleCompanionIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        AstraApp.controllerIfInitialized()?.onHostActivityResumed()
    }

    private fun handleCompanionIntent(inIntent: Intent?) {
        val result = AstvContract.fromResultBundle(inIntent?.extras)
        if (result != null) {
            AstraApp.controllerIfInitialized()?.onCompanionAstvPlaybackResult(result)
        }
        val isDebuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val debugAstvUri = inIntent?.getStringExtra("debug_open_astv_uri")
        if (isDebuggable && !debugAstvUri.isNullOrBlank()) {
            val forceBridge = inIntent.getBooleanExtra("debug_force_bridge_http", false)
            val autoExitSec = inIntent.getIntExtra("debug_auto_exit_sec", 0)
            val showHud = inIntent.getBooleanExtra("debug_show_hud", false)
            window.decorView.postDelayed({
                AstraApp.controllerIfInitialized()?.debugLaunchLocalAstv(
                    fileUri = debugAstvUri,
                    forceBridgeHttp = forceBridge,
                    autoExitSec = autoExitSec,
                    showHudOnStart = showHud,
                )
            }, 600L)
        }
    }

    private fun requestEyeTrackingPermissionIfDeclared() {
        val perms = arrayOf(
            "com.picovr.permission.EYE_TRACKING",
            "com.pico.permission.EYE_TRACKING",
        )
        val missing = perms.filter { perm ->
            runCatching {
                ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
        }
        if (missing.isNotEmpty()) {
            runCatching {
                ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQ_EYE_TRACKING)
            }
        }
    }

    companion object {
        private const val REQ_EYE_TRACKING = 1042
    }
}
