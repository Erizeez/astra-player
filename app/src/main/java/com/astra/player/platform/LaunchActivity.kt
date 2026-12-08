package com.astra.player.platform

import android.content.pm.PackageManager
import android.os.Bundle
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.pico.spatial.ui.platform.stub.SpatialLaunchActivity

class LaunchActivity : SpatialLaunchActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestEyeTrackingPermissionIfDeclared()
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
