package com.astra.player.tiled

import com.astra.player.model.StereoLayout
import com.astra.player.model.VideoProjection
import com.astra.player.vr.StageViewOrientation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class TiledFoveatedEngineTest {

    private fun buildSampleManifest(): TiledManifest {
        val eyeW = 6144f
        val eyeH = 6144f
        val colX = intArrayOf(0, 1408, 2944, 4352)
        val rowY = intArrayOf(0, 1920, 3840)
        val tiles = buildList {
            for (r in 0 until 3) {
                val y0 = rowY[r]
                val y1 = y0 + 2304
                val latMax = 90f - (y0 / eyeH) * 180f
                val latMin = 90f - (y1 / eyeH) * 180f
                val coreLatMax = 90f - (r / 3f) * 180f
                val coreLatMin = 90f - ((r + 1) / 3f) * 180f
                for (c in 0 until 4) {
                    val x0 = colX[c]
                    val x1 = x0 + 1792
                    val lonMin = -90f + (x0 / eyeW) * 180f
                    val lonMax = -90f + (x1 / eyeW) * 180f
                    val coreLonMin = -90f + (c / 4f) * 180f
                    val coreLonMax = -90f + ((c + 1) / 4f) * 180f
                    add(
                        TiledTileSpec(
                            id = "r${r}_c${c}",
                            row = r,
                            col = c,
                            file = "tiles/tile_r${r}_c${c}.mp4",
                            width = 3584,
                            height = 2304,
                            lonMinDeg = lonMin,
                            lonMaxDeg = lonMax,
                            latMinDeg = latMin,
                            latMaxDeg = latMax,
                            coreLonMinDeg = coreLonMin,
                            coreLonMaxDeg = coreLonMax,
                            coreLatMinDeg = coreLatMin,
                            coreLatMaxDeg = coreLatMax,
                            featherLeftDeg = if (c == 0) 0f else 5.5f,
                            featherRightDeg = if (c == 3) 0f else 5.5f,
                            featherTopDeg = if (r == 0) 0f else 5.5f,
                            featherBottomDeg = if (r == 2) 0f else 5.5f,
                        )
                    )
                }
            }
        }
        return TiledManifest(
            schemaVersion = 1,
            format = "astra-tiled-vr180-sbs",
            title = "Test 12K",
            projection = VideoProjection.EQUIRECT_180,
            stereoLayout = StereoLayout.SBS_LR,
            sourceWidth = 12288,
            sourceHeight = 6144,
            fps = 59.94f,
            durationSec = 20f,
            gopFrames = 15,
            gridCols = 4,
            gridRows = 3,
            activeWindowCols = 2,
            activeWindowRows = 2,
            base = TiledBaseSpec("base.mp4", 4096, 2048),
            tiles = tiles,
        )
    }

    @Test
    fun resolveRelativeUriWorksAcrossProtocols() {
        assertEquals(
            "file:///sdcard/Movies/poc/tiles/tile_r0_c1.mp4",
            TiledManifest.resolveRelativeUri("file:///sdcard/Movies/poc/demo.astratiled", "tiles/tile_r0_c1.mp4"),
        )
        assertEquals(
            "smb://srv1/share/vr/base.mp4",
            TiledManifest.resolveRelativeUri("smb://srv1/share/vr/demo.astratiled", "base.mp4"),
        )
    }

    @Test
    fun schedulerCenters2x2WindowAndHoldsInsideHysteresisMargin() {
        val m = buildSampleManifest()
        val initial = TileWindowScheduler.computeTargetWindow(m, gazeYawDeg = 0f, gazePitchDeg = 0f)
        assertEquals(1, initial.startCol)
        assertEquals(2, initial.windowCols)
        assertEquals(2, initial.windowRows)

        // Small jitter (+12 deg) stays well inside hysteresis safe zone -> zero switch!
        val held = TileWindowScheduler.computeTargetWindow(
            m,
            gazeYawDeg = 12f,
            gazePitchDeg = 8f,
            currentWindow = initial,
        )
        assertEquals(initial, held)

        // Turning gaze strongly right (+58 deg) shifts window right to cols [2, 3]
        val shiftedRight = TileWindowScheduler.computeTargetWindow(
            m,
            gazeYawDeg = 58f,
            gazePitchDeg = 0f,
            currentWindow = initial,
        )
        assertEquals(2, shiftedRight.startCol)
    }

    @Test
    fun stickySlotAssignmentKeepsOverlappingTilesInOriginalSlots() {
        val m = buildSampleManifest()
        val prevSlots = listOf("r0_c1", "r0_c2", "r1_c1", "r1_c2")
        val targetRight = listOf("r0_c2", "r0_c3", "r1_c2", "r1_c3")
        val plan = TileWindowScheduler.assignStickySlots(
            previousSlots = prevSlots,
            targetTileIds = targetRight,
            slotCount = 4,
            manifest = m,
            gazeYawDeg = 55f,
            gazePitchDeg = 10f,
        )
        assertEquals(2, plan.keptCount)
        assertEquals(2, plan.switchedCount)
        // r0_c2 must remain pinned to slot 1, r1_c2 must remain pinned to slot 3
        assertEquals("r0_c2", plan.slotAssignments[1])
        assertEquals("r1_c2", plan.slotAssignments[3])
        assertEquals(targetRight.toSet(), plan.slotAssignments.filterNotNull().toSet())
    }

    @Test
    fun tileFeatherAlphaIsZeroAtInteriorCutAndOneInCenter() {
        val m = buildSampleManifest()
        val centerTile = m.tileAt(1, 1)!!
        val alphaLeftEdge = TiledProjectionMeshFactory.computeFeatherAlpha(
            lonDeg = centerTile.lonMinDeg,
            latDeg = centerTile.centerLatDeg,
            tile = centerTile,
            featherEnabled = true,
        )
        val alphaCenter = TiledProjectionMeshFactory.computeFeatherAlpha(
            lonDeg = centerTile.centerLonDeg,
            latDeg = centerTile.centerLatDeg,
            tile = centerTile,
            featherEnabled = true,
        )
        val alphaNoFeather = TiledProjectionMeshFactory.computeFeatherAlpha(
            lonDeg = centerTile.lonMinDeg,
            latDeg = centerTile.centerLatDeg,
            tile = centerTile,
            featherEnabled = false,
        )
        assertEquals(0f, alphaLeftEdge, 1e-4f)
        assertEquals(1f, alphaCenter, 1e-4f)
        assertEquals(1f, alphaNoFeather, 1e-4f)
    }

    @Test
    fun gazeInverseDomeTransformRecoversDomeCenter() {
        // Dome rotated by yaw=+30 deg moves dome forward (-Z) to (-sin30, 0, -cos30) in world space
        val yawRad = 30.0 * PI / 180.0
        val wx = (-sin(yawRad)).toFloat()
        val wz = (-cos(yawRad)).toFloat()
        val (yawDeg, pitchDeg) = GazeViewportTracker.worldDirectionToDomeYawPitch(
            dx = wx,
            dy = 0f,
            dz = wz,
            domeOrientation = StageViewOrientation(yawDeg = 30f, pitchDeg = 0f),
        )
        assertTrue("Expected yaw ~0 deg, got $yawDeg", abs(yawDeg) < 0.05f)
        assertTrue("Expected pitch ~0 deg, got $pitchDeg", abs(pitchDeg) < 0.05f)
    }

    @Test
    fun tileLayerRadiiSeparateAllFourAdjacentOverlapNeighbors() {
        val radii = listOf(
            TiledProjectionMeshFactory.tileRadiusFor(0, 0),
            TiledProjectionMeshFactory.tileRadiusFor(0, 1),
            TiledProjectionMeshFactory.tileRadiusFor(1, 0),
            TiledProjectionMeshFactory.tileRadiusFor(1, 1),
        ).sorted()
        assertEquals(4, radii.toSet().size)
        // Worst-case 360° Base Dome (144x64) chord center radius must stay strictly BEHIND outermost tile
        val baseMinChordR = TiledProjectionMeshFactory.BASE_DOME_RADIUS_METERS *
            cos((360.0 / 144.0 / 2.0) * PI / 180.0).toFloat() *
            cos((180.0 / 64.0 / 2.0) * PI / 180.0).toFloat()
        assertTrue(
            "Outermost tile (${radii.last()}m) must clear 360° base chord ($baseMinChordR m) by > 10 cm",
            baseMinChordR - radii.last() > 0.10f,
        )
        // Adjacent tile layer separation must exceed worst-case polar tile (75°x52.5° @ 36x32) chord sagitta
        val polarSagitta = radii.last() * (1f - cos((75.0 / 36.0 / 2.0) * PI / 180.0).toFloat() *
            cos((52.5 / 32.0 / 2.0) * PI / 180.0).toFloat())
        for (i in 0 until radii.size - 1) {
            assertTrue(
                "Tile layer gap (${radii[i + 1] - radii[i]}m) must exceed polar sagitta ($polarSagitta m)",
                (radii[i + 1] - radii[i]) > polarSagitta * 3f,
            )
        }
    }

    @Test
    fun midRingLayerRadiiSeparateAllSixOverlapNeighbors() {
        val radii = buildList {
            for (r in 0..1) {
                for (c in 0..2) {
                    add(TiledProjectionMeshFactory.midTileRadiusFor(r, c))
                }
            }
        }.sorted()
        assertEquals(6, radii.toSet().size)
        val baseMinChordR = TiledProjectionMeshFactory.BASE_DOME_RADIUS_METERS *
            cos((360.0 / 144.0 / 2.0) * PI / 180.0).toFloat() *
            cos((180.0 / 64.0 / 2.0) * PI / 180.0).toFloat()
        assertTrue(
            "Outermost Mid-Ring (${radii.last()}m) must stay inside 360° base chord ($baseMinChordR m)",
            baseMinChordR - radii.last() > 0.05f,
        )
        assertTrue(
            "Innermost Mid-Ring (${radii.first()}m) must stay outside Fovea (${TiledProjectionMeshFactory.TILE_DOME_RADIUS_METERS}m)",
            radii.first() - TiledProjectionMeshFactory.TILE_DOME_RADIUS_METERS >= 0.04f,
        )
        val midSagitta = radii.last() * (1f - cos((67.5 / 48.0 / 2.0) * PI / 180.0).toFloat() *
            cos((50.625 / 32.0 / 2.0) * PI / 180.0).toFloat())
        for (i in 0 until radii.size - 1) {
            assertTrue(
                "Mid-Ring layer gap (${radii[i + 1] - radii[i]}m) must exceed chord sagitta ($midSagitta m)",
                (radii[i + 1] - radii[i]) > midSagitta * 3f,
            )
        }
    }

    @Test
    fun tileFeatherGlParamsNormalizeBorderWidthsAndEyeSplit() {
        val m = buildSampleManifest()
        val centerTile = m.tileAt(1, 1)!!
        val params = TileFeatherParams.fromTile(
            tile = centerTile,
            stereoLayout = m.stereoLayout,
            enabled = true,
        )
        assertEquals(TileFeatherParams.EYE_SPLIT_SBS, params.eyeSplitMode)
        assertTrue(params.enabled)
        assertTrue(params.featherLeftUv > 0.05f && params.featherLeftUv < 0.25f)
        assertTrue(params.featherRightUv > 0.05f && params.featherRightUv < 0.25f)
        assertTrue(params.featherBottomUv > 0.05f && params.featherBottomUv < 0.25f)
        assertTrue(params.featherTopUv > 0.05f && params.featherTopUv < 0.25f)

        val cornerTile = m.tileAt(0, 0)!!
        val cornerParams = TileFeatherParams.fromTile(cornerTile, m.stereoLayout, enabled = true)
        assertEquals(0f, cornerParams.featherLeftUv, 1e-5f)
        assertEquals(0f, cornerParams.featherTopUv, 1e-5f)
        assertTrue(cornerParams.featherRightUv > 0.05f)
        assertTrue(cornerParams.featherBottomUv > 0.05f)
    }
}
