package com.astra.player.player

import android.Manifest
import android.os.Build
import com.astra.player.model.StereoLayout
import com.astra.player.platform.StoragePermissions
import com.pico.spatial.audio.SpatialAudioTrackExtension.SpatialAudioMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoEnhanceAndAudioTest {

    @Test
    fun `sbs and tb uv clamping isolates eye boundaries`() {
        assertEquals(SharpenEyeBounds.SBS, SharpenEyeBounds.fromStereoLayout(StereoLayout.SBS_LR))
        assertEquals(SharpenEyeBounds.TB, SharpenEyeBounds.fromStereoLayout(StereoLayout.TB_RL))
        assertEquals(SharpenEyeBounds.FULL, SharpenEyeBounds.fromStereoLayout(StereoLayout.MONO))

        val leftClamped = VideoSharpenGlEffect.clampHalfFrameUv(0.6f, 0.5f, SharpenEyeBounds.SBS)
        assertTrue(leftClamped.first in 0.5f..1f)

        val rightCheck = VideoSharpenGlEffect.clampHalfFrameUv(0.49f, 0.5f, SharpenEyeBounds.SBS)
        assertTrue(rightCheck.first in 0f..0.5f)
    }

    @Test
    fun `spatial audio preserves stereo separation and resolves surround vs ambisonics safely`() {
        val off = SpatialAudioBridge.resolveSdkConfig(AstraSpatialAudioMode.OFF, 2, "movie.mp4")
        assertFalse(off.enabled)
        assertEquals(SpatialAudioMode.CHANNEL, off.sdkMode)
        assertFalse(off.isAmbisonic)

        // Stereo & binaural VR videos must use native CHANNEL (never OBJECT mono downmix)
        val autoStereoVr = SpatialAudioBridge.resolveSdkConfig(AstraSpatialAudioMode.AUTO, 2, "VR180_SBS_Binaural.mp4")
        assertFalse(autoStereoVr.enabled)
        assertEquals(SpatialAudioMode.CHANNEL, autoStereoVr.sdkMode)
        assertFalse(autoStereoVr.isAmbisonic)

        // 5.1/7.1 multichannel uses AMBIENT (non-ambisonic) rather than OBJECT mono downmix
        val surroundAuto = SpatialAudioBridge.resolveSdkConfig(AstraSpatialAudioMode.AUTO, 6, "Demo_5.1.mp4")
        assertTrue(surroundAuto.enabled)
        assertEquals(SpatialAudioMode.AMBIENT, surroundAuto.sdkMode)
        assertFalse(surroundAuto.isAmbisonic)

        // 4ch+ Ambisonics uses head-tracked AMBIENT + isAmbisonic=true
        val autoAmbi = SpatialAudioBridge.resolveSdkConfig(AstraSpatialAudioMode.AUTO, 4, "VR360_Ambisonics_FOA.mp4")
        assertTrue(autoAmbi.enabled)
        assertEquals(SpatialAudioMode.AMBIENT, autoAmbi.sdkMode)
        assertTrue(autoAmbi.isAmbisonic)

        // Explicit OBJECT works when user opts in, with downmix warning on multichannel
        val explicitObj = SpatialAudioBridge.resolveSdkConfig(AstraSpatialAudioMode.OBJECT, 2, "cinema.mp4")
        assertTrue(explicitObj.enabled)
        assertEquals(SpatialAudioMode.OBJECT, explicitObj.sdkMode)
        assertNotNull(explicitObj.fallbackReason)

        // Low-channel Ambisonics falls back cleanly to CHANNEL (keeping stereo separation)
        val forcedAmbiLowCh = SpatialAudioBridge.resolveSdkConfig(AstraSpatialAudioMode.AMBISONICS, 2, "stereo.mp4")
        assertFalse(forcedAmbiLowCh.enabled)
        assertEquals(SpatialAudioMode.CHANNEL, forcedAmbiLowCh.sdkMode)
        assertFalse(forcedAmbiLowCh.isAmbisonic)
        assertNotNull(forcedAmbiLowCh.fallbackReason)

        val forcedAmbiOk = SpatialAudioBridge.resolveSdkConfig(AstraSpatialAudioMode.AMBISONICS, 4, "ambi.mp4")
        assertTrue(forcedAmbiOk.isAmbisonic)
        assertEquals(SpatialAudioMode.AMBIENT, forcedAmbiOk.sdkMode)
        assertNull(forcedAmbiOk.fallbackReason)
    }

    @Test
    fun `storage permissions resolve properly across sdk levels`() {
        assertEquals(
            Manifest.permission.READ_MEDIA_VIDEO,
            StoragePermissions.requiredMediaPermissionForSdk(Build.VERSION_CODES.TIRAMISU),
        )
        assertEquals(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            StoragePermissions.requiredMediaPermissionForSdk(Build.VERSION_CODES.S_V2),
        )

        val denied = StoragePermissions.resolveSnapshot(
            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            isExternalStorageManager = false,
            mediaReadGranted = false,
        )
        assertFalse(denied.hasMediaReadPermission)
        assertFalse(denied.hasAllFilesPermission)

        val mediaOnly = StoragePermissions.resolveSnapshot(
            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            isExternalStorageManager = false,
            mediaReadGranted = true,
        )
        assertTrue(mediaOnly.hasMediaReadPermission)
        assertFalse(mediaOnly.hasAllFilesPermission)

        val allFiles = StoragePermissions.resolveSnapshot(
            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            isExternalStorageManager = true,
            mediaReadGranted = false,
        )
        assertTrue(allFiles.hasMediaReadPermission)
        assertTrue(allFiles.hasAllFilesPermission)
    }
}
