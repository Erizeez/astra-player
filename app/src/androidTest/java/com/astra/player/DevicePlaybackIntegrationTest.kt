package com.astra.player

import android.Manifest
import android.content.ContentUris
import android.provider.MediaStore
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.astra.player.model.AudioTrackInfo
import com.astra.player.model.StereoLayout
import com.astra.player.model.VideoProjection
import com.astra.player.model.VrFormatSpec
import com.astra.player.platform.AstraApp
import com.astra.player.player.AstraPlayerEngine
import com.astra.player.player.AstraSpatialAudioMode
import com.astra.player.player.EnginePlaybackState
import com.astra.player.vr.StageViewTransform
import com.pico.spatial.audio.SpatialAudioTrackExtension.SpatialAudioMode
import com.pico.spatial.core.ecs.Entity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class DevicePlaybackIntegrationTest {

    @Before
    fun grantVideoPermission() {
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.uiAutomation.grantRuntimePermission(
            inst.targetContext.packageName,
            Manifest.permission.READ_MEDIA_VIDEO,
        )
    }

    private fun resolveMediaStoreOrFileUri(fileName: String): String {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val uri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        ctx.contentResolver.query(
            uri,
            arrayOf(MediaStore.Video.Media._ID),
            "${MediaStore.Video.Media.DISPLAY_NAME} = ?",
            arrayOf(fileName),
            null,
        )?.use { c ->
            if (c.moveToFirst()) {
                val id = c.getLong(0)
                return ContentUris.withAppendedId(uri, id).toString()
            }
        }
        val f = File("/sdcard/Movies/AstraDemo", fileName)
        assertNotNull(f)
        assertTrue("Missing $fileName in MediaStore or file path", f.isFile)
        return "file://${f.absolutePath}"
    }

    private fun runEngineCase(
        fileName: String,
        vrSpec: VrFormatSpec,
        timeoutSec: Long = 15L,
        afterActionWaitMs: Long = 600L,
        requireAudio: Boolean = true,
        onPlaying: (AstraPlayerEngine, List<AudioTrackInfo>) -> Unit,
    ) {
        val uriString = resolveMediaStoreOrFileUri(fileName)
        Log.i(TAG, "[$fileName] resolved uri=$uriString")
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val controller = AstraApp.controller

        val playingLatch = CountDownLatch(1)
        val tracksLatch = CountDownLatch(1)
        val videoLatch = CountDownLatch(1)
        val errorRef = AtomicReference<String?>(null)
        val audioRef = AtomicReference<List<AudioTrackInfo>>(emptyList())
        lateinit var engine: AstraPlayerEngine
        lateinit var testEntity: Entity

        inst.runOnMainSync {
            testEntity = Entity().apply { setName("AstraTestEntity_$fileName") }
            engine = AstraPlayerEngine(
                context = ctx,
                vfsRegistry = controller.vfsRegistry,
                onStateChanged = { state, err ->
                    Log.i(TAG, "[$fileName] state=$state err=$err")
                    if (state == EnginePlaybackState.ERROR) {
                        errorRef.compareAndSet(null, err ?: "unknown error")
                        playingLatch.countDown()
                        tracksLatch.countDown()
                        videoLatch.countDown()
                    } else if (state == EnginePlaybackState.PLAYING) {
                        playingLatch.countDown()
                    }
                },
                onVideoFormatReady = { w, h, _, _ ->
                    Log.i(TAG, "[$fileName] videoFormat=${w}x${h}")
                    if (w > 0 && h > 0) {
                        videoLatch.countDown()
                    }
                },
                onTracksUpdated = { audio, _ ->
                    if (audio.isNotEmpty()) {
                        audioRef.set(audio)
                        tracksLatch.countDown()
                    }
                },
                onEmbeddedCueText = {},
            )
            engine.openMedia(uriString, startPositionMs = 0L, titleHint = fileName)
            engine.attachVideoToEntity(testEntity, vrSpec)
        }

        try {
            assertTrue("Timed out waiting for PLAYING on $fileName", playingLatch.await(timeoutSec, TimeUnit.SECONDS))
            assertTrue("Timed out waiting for video format on $fileName", videoLatch.await(timeoutSec, TimeUnit.SECONDS))
            if (requireAudio) {
                assertTrue("Timed out waiting for audio tracks on $fileName", tracksLatch.await(timeoutSec, TimeUnit.SECONDS))
            }
            assertNull("Unexpected playback error on $fileName: ${errorRef.get()}", errorRef.get())

            Thread.sleep(400L)
            inst.runOnMainSync {
                onPlaying(engine, audioRef.get())
            }
            Thread.sleep(afterActionWaitMs)
            assertNull("Unexpected post-action playback error on $fileName: ${errorRef.get()}", errorRef.get())
        } finally {
            inst.runOnMainSync {
                engine.detachVideoFromEntity(testEntity)
                engine.stop()
                engine.release()
                testEntity.destroy()
            }
        }
    }

    @Test
    fun testLocalDirectoryListingWithMediaVideoPermissionOnDevice() = kotlinx.coroutines.runBlocking {
        val controller = AstraApp.controller
        val moviesEntries = controller.localProvider.listDirectory("file:///sdcard/Movies")
        assertTrue(
            "Expected AstraDemo dir under /sdcard/Movies, got ${moviesEntries.map { it.name }}",
            moviesEntries.any { it.isDirectory && it.name == "AstraDemo" },
        )
        val demoEntries = controller.localProvider.listDirectory("file:///sdcard/Movies/AstraDemo")
        val names = demoEntries.map { it.name }.toSet()
        Log.i(TAG, "[AstraDemo] listed entries=${demoEntries.map { "${it.name}(dir=${it.isDirectory},video=${it.isVideo})" }}")
        assertTrue("Missing Astra_Case1 in $names", "Astra_Case1_VR180_SBS_51Audio.mp4" in names)
        assertTrue("Missing Astra_Case2 in $names", "Astra_Case2_3D_SBS_Disparity.mp4" in names)
        assertTrue("Missing Astra_Case3 in $names", "Astra_Case3_DetailChart_Sharpen.mp4" in names)
        assertTrue("Missing Astra_Case4 in $names", "Astra_Case4_VR360_Ambisonics_FOA.mp4" in names)
        assertTrue("Missing Test_8K in $names", "Test_8K_HEVC_60fps_3min.mp4" in names)
    }

    @Test
    fun testAllFourGeneratedCasesAnd8kPlaybackOnDevice() {
        // Case 1: VR180 SBS + 5.1 surround audio -> SpatialAudioMode.OBJECT
        runEngineCase(
            fileName = "Astra_Case1_VR180_SBS_51Audio.mp4",
            vrSpec = VrFormatSpec(VideoProjection.EQUIRECT_180, StereoLayout.SBS_LR),
        ) { engine, audio ->
            assertTrue("Expected 6ch track, got ${audio.map { it.channelCount }}", audio.any { it.channelCount == 6 })
            val cfg = engine.setSpatialAudioMode(AstraSpatialAudioMode.AUTO)
            assertTrue(cfg.enabled)
            assertEquals(SpatialAudioMode.OBJECT, cfg.sdkMode)
            assertFalse(cfg.isAmbisonic)
        }

        // Case 2: 3D SBS Disparity (-25 -> +25 -> 0)
        runEngineCase(
            fileName = "Astra_Case2_3D_SBS_Disparity.mp4",
            vrSpec = VrFormatSpec(VideoProjection.FLAT, StereoLayout.SBS_LR),
        ) { engine, _ ->
            engine.setStereoDisparity(-25f)
            engine.setStereoDisparity(25f)
            engine.setStereoDisparity(0f)
        }

        // Case 3: GL Adaptive Sharpening (compile GLSL on Adreno GPU & draw frames)
        runEngineCase(
            fileName = "Astra_Case3_DetailChart_Sharpen.mp4",
            vrSpec = VrFormatSpec.FLAT_2D,
            afterActionWaitMs = 1_200L,
        ) { engine, _ ->
            engine.setVideoEnhanceConfig(enabled = true, strength = 0.65f, stereoLayout = StereoLayout.MONO)
        }

        // Case 4: VR360 + 4ch Ambisonics FOA -> SpatialAudioMode.AMBIENT + isAmbisonic
        runEngineCase(
            fileName = "Astra_Case4_VR360_Ambisonics_FOA.mp4",
            vrSpec = VrFormatSpec(VideoProjection.EQUIRECT_360, StereoLayout.MONO),
        ) { engine, audio ->
            assertTrue("Expected 4ch track, got ${audio.map { it.channelCount }}", audio.any { it.channelCount == 4 })
            val cfg = engine.setSpatialAudioMode(AstraSpatialAudioMode.AUTO)
            assertTrue(cfg.enabled)
            assertEquals(SpatialAudioMode.AMBIENT, cfg.sdkMode)
            assertTrue(cfg.isAmbisonic)
        }

        // Case 5: Real 8K HEVC 60fps stream (video-only) reaches PLAYING on Qualcomm HEVC decoder
        runEngineCase(
            fileName = "Test_8K_HEVC_60fps_3min.mp4",
            vrSpec = VrFormatSpec(VideoProjection.EQUIRECT_180, StereoLayout.SBS_LR),
            timeoutSec = 20L,
            requireAudio = false,
        ) { _, _ -> }

        // Case 6 & 7: Generated normal 8K 30fps HEVC VR180 SBS (7680x3840) & 2D UHD (7680x4320) with stereo audio
        runEngineCase(
            fileName = "Astra_8K_VR180_SBS_Scenic_30fps.mp4",
            vrSpec = VrFormatSpec(VideoProjection.EQUIRECT_180, StereoLayout.SBS_LR),
            timeoutSec = 20L,
            afterActionWaitMs = 1_200L,
        ) { engine, audio ->
            assertTrue("Expected stereo audio on 8K VR180, got $audio", audio.any { it.channelCount >= 2 })
            engine.setStereoDisparity(-10f)
            engine.setStereoDisparity(0f)
        }

        runEngineCase(
            fileName = "Astra_8K_2D_Cinema_CityNight_30fps.mp4",
            vrSpec = VrFormatSpec.FLAT_2D,
            timeoutSec = 20L,
            afterActionWaitMs = 1_200L,
        ) { _, audio ->
            assertTrue("Expected stereo audio on 8K 2D, got $audio", audio.any { it.channelCount >= 2 })
        }
    }

    @Test
    fun testProgressiveImmersionAndControllerStateDefaultsOnDevice() {
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.runOnMainSync {
            val controller = AstraApp.controller
            assertFalse("Sharpen must default OFF", controller.uiState.value.videoSharpenEnabled)
            assertTrue("View lock must default ON", controller.uiState.value.isViewOrientationLocked)
            assertEquals(1.0f, controller.uiState.value.stageImmersionRatio, 1e-4f)

            controller.setStageImmersionRatio(0.30f)
            assertTrue(controller.uiState.value.usePassthroughInStage)
            controller.setStageImmersionRatio(0.0f)
            controller.togglePassthroughMode(false)
            assertEquals(1.0f, controller.uiState.value.stageImmersionRatio, 1e-4f)
            assertFalse(controller.uiState.value.usePassthroughInStage)

            val backdrops = StageViewTransform.createBlackBackdropEntities()
            assertEquals(4, backdrops.size)
            val shells = StageViewTransform.createEnvironmentDimmingShells()
            StageViewTransform.applyEnvironmentImmersion(shells, 1.0f)
            assertTrue(shells.opaqueShell.selfEnabled)
            assertFalse(shells.transparentShell.selfEnabled)

            StageViewTransform.applyEnvironmentImmersion(shells, 0.35f)
            assertFalse(shells.opaqueShell.selfEnabled)
            assertTrue(shells.transparentShell.selfEnabled)

            StageViewTransform.applyEnvironmentImmersion(shells, 0.0f)
            assertFalse(shells.opaqueShell.selfEnabled)
            assertFalse(shells.transparentShell.selfEnabled)

            backdrops.values.forEach { it.destroy() }
            shells.opaqueShell.destroy()
            shells.transparentShell.destroy()
        }
    }

    @Test
    fun testPassthroughToggleAndAllProjectionModesSwitchLiveOnDevice() {
        val inst = InstrumentationRegistry.getInstrumentation()
        runEngineCase(
            fileName = "Astra_8K_2D_Cinema_CityNight_30fps.mp4",
            vrSpec = VrFormatSpec.FLAT_2D,
            timeoutSec = 20L,
            afterActionWaitMs = 600L,
        ) { engine, _ ->
            val controller = AstraApp.controller
            val shells = StageViewTransform.createEnvironmentDimmingShells()
            val backdrops = StageViewTransform.createBlackBackdropEntities()
            val liveEntity = Entity().apply { setName("ModeSwitchEntity") }
            try {
                // 1. Default opaque 100% -> tap rightmost "透视" -> drops directly to 0% full passthrough
                controller.setStageImmersionRatio(0.0f)
                controller.togglePassthroughMode(false)
                assertEquals(1.0f, controller.uiState.value.stageImmersionRatio, 1e-4f)
                assertFalse(controller.uiState.value.usePassthroughInStage)
                StageViewTransform.applyEnvironmentImmersion(shells, controller.uiState.value.stageImmersionRatio)
                assertTrue(shells.opaqueShell.selfEnabled)
                assertFalse(shells.transparentShell.selfEnabled)

                controller.togglePassthroughMode(true)
                assertEquals(0.0f, controller.uiState.value.stageImmersionRatio, 1e-4f)
                assertTrue(controller.uiState.value.usePassthroughInStage)
                StageViewTransform.applyEnvironmentImmersion(shells, controller.uiState.value.stageImmersionRatio)
                assertFalse(shells.opaqueShell.selfEnabled)
                assertFalse(shells.transparentShell.selfEnabled)

                // 2. Customize dim passthrough 0.30f in Sparkle drawer, toggle off and back on -> remembers 0.30f
                controller.setStageImmersionRatio(0.30f)
                StageViewTransform.applyEnvironmentImmersion(shells, controller.uiState.value.stageImmersionRatio)
                assertFalse(shells.opaqueShell.selfEnabled)
                assertTrue(shells.transparentShell.selfEnabled)

                controller.togglePassthroughMode(false)
                controller.togglePassthroughMode(true)
                assertEquals(0.30f, controller.uiState.value.stageImmersionRatio, 1e-4f)

                // 3. Rebind across all Cinema / VR180 / Fisheye / VR360 + Stereo modes live without errors
                val allModes = listOf(
                    VrFormatSpec(VideoProjection.FLAT, StereoLayout.MONO),
                    VrFormatSpec(VideoProjection.CURVED, StereoLayout.SBS_LR),
                    VrFormatSpec(VideoProjection.EQUIRECT_180, StereoLayout.SBS_LR),
                    VrFormatSpec(VideoProjection.FISHEYE_200, StereoLayout.TB_LR),
                    VrFormatSpec(VideoProjection.EQUIRECT_360, StereoLayout.MONO),
                    VrFormatSpec(VideoProjection.FLAT, StereoLayout.SBS_LR, force2D = true),
                )
                for (spec in allModes) {
                    engine.attachVideoToEntity(liveEntity, spec, screenWidthMeters = 3.6f, domeRadiusMeters = 18f)
                    val wantBackdrop = StageViewTransform.shouldShowOpaqueBlackBackdrop(
                        projection = spec.projection,
                        usePassthroughInStage = false,
                        stageImmersionRatio = 1.0f,
                    )
                    val expectedFov = if (wantBackdrop) StageViewTransform.backdropFovDegrees(spec.projection) else null
                    assertEquals(expectedFov != null, spec.projection == VideoProjection.EQUIRECT_180 || spec.projection == VideoProjection.FISHEYE_200)
                }

                // Reset default state
                controller.setStageImmersionRatio(1.0f)
                controller.setStageImmersionRatio(0.0f)
                controller.togglePassthroughMode(false)
            } finally {
                engine.detachVideoFromEntity(liveEntity)
                liveEntity.destroy()
                backdrops.values.forEach { it.destroy() }
                shells.opaqueShell.destroy()
                shells.transparentShell.destroy()
            }
        }
    }

    @Test
    fun testSharpenToggleRendersFramesAndScrollMemoryPersistsOnDevice() {
        val uriString = resolveMediaStoreOrFileUri("Astra_Case3_DetailChart_Sharpen.mp4")
        val uri8k = resolveMediaStoreOrFileUri("Astra_8K_VR180_SBS_Scenic_30fps.mp4")
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val controller = AstraApp.controller

        val firstFrameLatch = CountDownLatch(1)
        val afterSharpenOnLatch = CountDownLatch(1)
        val afterSharpenOffLatch = CountDownLatch(1)
        val after8kSharpenLatch = CountDownLatch(1)
        val stage = java.util.concurrent.atomic.AtomicInteger(0)
        val errorRef = AtomicReference<String?>(null)
        lateinit var engine: AstraPlayerEngine
        lateinit var entity: Entity

        inst.runOnMainSync {
            controller.saveScrollPosition(
                com.astra.player.player.LibraryScrollMemory.directoryScopeKey("smb://demo/Movies"),
                firstVisibleItemIndex = 18,
                firstVisibleItemScrollOffset = 64,
            )
            val saved = controller.getSavedScrollPosition(
                com.astra.player.player.LibraryScrollMemory.directoryScopeKey("smb://demo/Movies/"),
                itemCount = 30,
            )
            assertEquals(18, saved.firstVisibleItemIndex)
            assertEquals(64, saved.firstVisibleItemScrollOffset)

            entity = Entity().apply { setName("AstraSharpenVerifyEntity") }
            engine = AstraPlayerEngine(
                context = ctx,
                vfsRegistry = controller.vfsRegistry,
                onStateChanged = { state, err ->
                    if (state == EnginePlaybackState.ERROR) {
                        errorRef.compareAndSet(null, err ?: "unknown error")
                        firstFrameLatch.countDown()
                        afterSharpenOnLatch.countDown()
                        afterSharpenOffLatch.countDown()
                        after8kSharpenLatch.countDown()
                    }
                },
                onVideoFormatReady = { _, _, _, _ -> },
                onTracksUpdated = { _, _ -> },
                onEmbeddedCueText = {},
                onFirstFrameRendered = {
                    when (stage.get()) {
                        0 -> firstFrameLatch.countDown()
                        1 -> afterSharpenOnLatch.countDown()
                        2 -> afterSharpenOffLatch.countDown()
                        3 -> after8kSharpenLatch.countDown()
                    }
                },
            )
            engine.openMedia(uriString, startPositionMs = 0L)
            engine.attachVideoToEntity(entity, VrFormatSpec.FLAT_2D)
        }

        try {
            assertTrue("Initial frame timed out", firstFrameLatch.await(15, TimeUnit.SECONDS))
            assertNull("Initial playback error: ${errorRef.get()}", errorRef.get())

            // Toggle sharpen ON: FinalShaderProgramWrapper MUST receive valid SurfaceHolder bounds and render frames
            stage.set(1)
            inst.runOnMainSync {
                engine.setVideoEnhanceConfig(enabled = true, strength = 0.65f, stereoLayout = StereoLayout.MONO)
            }
            assertTrue("Sharpen ON failed to render frame (Output surface and size missing?)", afterSharpenOnLatch.await(15, TimeUnit.SECONDS))
            Thread.sleep(600L)
            assertNull("Sharpen ON playback error: ${errorRef.get()}", errorRef.get())

            // Toggle sharpen OFF: returns to zero-copy passthrough cleanly
            stage.set(2)
            inst.runOnMainSync {
                engine.setVideoEnhanceConfig(enabled = false, strength = 0.65f, stereoLayout = StereoLayout.MONO)
            }
            assertTrue("Sharpen OFF failed to render frame", afterSharpenOffLatch.await(15, TimeUnit.SECONDS))
            assertNull("Sharpen OFF playback error: ${errorRef.get()}", errorRef.get())

            // Open 8K VR180 SBS with sharpen ON
            stage.set(3)
            inst.runOnMainSync {
                engine.setVideoEnhanceConfig(enabled = true, strength = 0.55f, stereoLayout = StereoLayout.SBS_LR)
                engine.openMedia(uri8k, startPositionMs = 0L)
                engine.attachVideoToEntity(entity, VrFormatSpec(VideoProjection.EQUIRECT_180, StereoLayout.SBS_LR))
            }
            assertTrue("8K VR180 with sharpen ON failed to render frame", after8kSharpenLatch.await(20, TimeUnit.SECONDS))
            assertNull("8K sharpen playback error: ${errorRef.get()}", errorRef.get())
        } finally {
            inst.runOnMainSync {
                engine.detachVideoFromEntity(entity)
                engine.stop()
                engine.release()
                entity.destroy()
            }
        }
    }

    companion object {
        private const val TAG = "AstraDeviceTest"
    }
}
