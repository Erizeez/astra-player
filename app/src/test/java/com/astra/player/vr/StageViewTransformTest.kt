package com.astra.player.vr

import com.astra.player.model.VideoProjection
import com.astra.player.player.AstraSpatialAudioMode
import com.astra.player.player.AstraUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class StageViewTransformTest {

    @Test
    fun `default ui state keeps view orientation locked and enhancement off`() {
        val state = AstraUiState()
        assertTrue(state.isViewOrientationLocked)
        assertFalse(state.videoSharpenEnabled)
        assertEquals(1.0f, state.stageImmersionRatio, 1e-4f)
        assertEquals(0.0f, state.lastPassthroughImmersionRatio, 1e-4f)
        assertEquals(0f, state.stereoDisparity, 1e-4f)
        assertEquals(AstraSpatialAudioMode.AUTO, state.spatialAudioMode)
        val orientation = StageViewOrientation()
        assertEquals(0f, orientation.yawDeg, 1e-4f)
        assertEquals(0f, orientation.pitchDeg, 1e-4f)
    }

    @Test
    fun `drag right yaws negative and drag up pitches positive`() {
        val start = StageViewOrientation(yawDeg = 0f, pitchDeg = 0f)
        // Drag right (+dx) rotates front (-Z) right (+X) -> negative Euler yaw around +Y
        val right = StageViewTransform.applyDragDelta(start, deltaMetersX = 0.1f, deltaMetersY = 0f)
        assertTrue("Expected negative yaw when dragging right, got ${right.yawDeg}", right.yawDeg < 0f)
        assertEquals(0f, right.pitchDeg, 1e-4f)

        // Drag up in screen space (-dy) pitches front (-Z) upward (+Y) -> positive Euler pitch around +X
        val up = StageViewTransform.applyDragDelta(start, deltaMetersX = 0f, deltaMetersY = -0.1f)
        assertEquals(0f, up.yawDeg, 1e-4f)
        assertTrue("Expected positive pitch when dragging up, got ${up.pitchDeg}", up.pitchDeg > 0f)
    }

    @Test
    fun `pitch clamps cleanly and yaw wraps into minus 180 to 180`() {
        var orientation = StageViewOrientation(yawDeg = 170f, pitchDeg = 70f)
        orientation = StageViewTransform.applyDragDelta(orientation, deltaMetersX = -0.2f, deltaMetersY = -0.2f)
        assertEquals(StageViewTransform.MAX_PITCH_DEG, orientation.pitchDeg, 1e-4f)
        assertTrue(orientation.yawDeg in -180f..180f)

        val down = StageViewTransform.applyDragDelta(
            StageViewOrientation(0f, -70f),
            deltaMetersX = 0f,
            deltaMetersY = 0.2f,
        )
        assertEquals(StageViewTransform.MIN_PITCH_DEG, down.pitchDeg, 1e-4f)
    }

    @Test
    fun `cinema screen placement orbits toward drag direction`() {
        val center = StageViewTransform.computeCinemaPlacement(StageViewOrientation())
        assertEquals(0f, center.x, 1e-4f)
        assertEquals(1.55f, center.y, 1e-4f)
        assertEquals(-3.4f, center.z, 1e-4f)

        val draggedRight = StageViewTransform.applyDragDelta(StageViewOrientation(), deltaMetersX = 0.15f, deltaMetersY = 0f)
        val rightPlace = StageViewTransform.computeCinemaPlacement(draggedRight)
        assertTrue("Expected screen to move +X on right drag, got ${rightPlace.x}", rightPlace.x > 0f)

        val draggedUp = StageViewTransform.applyDragDelta(StageViewOrientation(), deltaMetersX = 0f, deltaMetersY = -0.15f)
        val upPlace = StageViewTransform.computeCinemaPlacement(draggedUp)
        assertTrue("Expected screen to rise +Y on up drag, got ${upPlace.y}", upPlace.y > center.y)
    }

    @Test
    fun `opaque black backdrop enabled for partial immersive domes when passthrough is off`() {
        assertTrue(StageViewTransform.shouldShowOpaqueBlackBackdrop(VideoProjection.EQUIRECT_180, usePassthroughInStage = false))
        assertTrue(StageViewTransform.shouldShowOpaqueBlackBackdrop(VideoProjection.FISHEYE_180, usePassthroughInStage = false))
        assertTrue(StageViewTransform.shouldShowOpaqueBlackBackdrop(VideoProjection.FISHEYE_200, usePassthroughInStage = false))
        assertTrue(StageViewTransform.shouldShowOpaqueBlackBackdrop(VideoProjection.FISHEYE_220, usePassthroughInStage = false))

        assertFalse(StageViewTransform.shouldShowOpaqueBlackBackdrop(VideoProjection.EQUIRECT_180, usePassthroughInStage = true))
        assertFalse(StageViewTransform.shouldShowOpaqueBlackBackdrop(VideoProjection.EQUIRECT_360, usePassthroughInStage = false))
        assertFalse(StageViewTransform.shouldShowOpaqueBlackBackdrop(VideoProjection.FLAT, usePassthroughInStage = false))
        assertFalse(StageViewTransform.shouldShowOpaqueBlackBackdrop(VideoProjection.CURVED, usePassthroughInStage = false))
        assertNull(StageViewTransform.backdropFovDegrees(VideoProjection.EQUIRECT_360))
    }

    @Test
    fun `180 complementary backdrop seals rear hemisphere without covering front video center`() {
        val mesh = StageViewTransform.buildComplementaryBackdropMeshData(fovDegrees = 180)
        assertTrue(mesh.positions.isNotEmpty())
        assertTrue(mesh.triangleIndices.isNotEmpty())
        assertEquals(0, mesh.triangleIndices.size % 3)

        // All vertices lie on exact radiusMeters sphere
        for (p in mesh.positions) {
            val r = sqrt(p[0] * p[0] + p[1] * p[1] + p[2] * p[2])
            assertEquals(mesh.radiusMeters, r, 1e-3f)
            // Must never intrude deep into the front hemisphere (-Z)
            assertTrue("Backdrop vertex z=${p[2]} intruded into front dome", p[2] >= -0.6f)
        }
        // Directly behind viewer (0, 0, +R) must be sealed
        assertTrue(mesh.positions.any { it[2] > mesh.radiusMeters - 0.1f })
    }

    @Test
    fun `progressive dimming mode and 360 shell behave consistently`() {
        assertEquals(StageViewTransform.DimmingRenderMode.OFF, StageViewTransform.resolveDimmingRenderMode(0f))
        assertEquals(StageViewTransform.DimmingRenderMode.TRANSPARENT, StageViewTransform.resolveDimmingRenderMode(0.35f))
        assertEquals(StageViewTransform.DimmingRenderMode.OPAQUE, StageViewTransform.resolveDimmingRenderMode(1.0f))

        val sphere = StageViewTransform.buildFullSphereMeshData()
        assertTrue(sphere.positions.any { it[2] > sphere.radiusMeters - 0.5f })
        assertTrue(sphere.positions.any { it[2] < -sphere.radiusMeters + 0.5f })
        assertTrue(sphere.positions.any { it[1] > sphere.radiusMeters - 0.5f })
        assertTrue(sphere.positions.any { it[1] < -sphere.radiusMeters + 0.5f })

        assertEquals(-40f, StageViewTransform.clampStereoDisparity(-99f), 1e-4f)
        assertEquals(40f, StageViewTransform.clampStereoDisparity(99f), 1e-4f)
        assertEquals(0f, StageViewTransform.clampStereoDisparity(Float.NaN), 1e-4f)
    }
}
