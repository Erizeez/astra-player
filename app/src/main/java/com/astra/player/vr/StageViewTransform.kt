package com.astra.player.vr

import com.astra.player.model.VideoProjection
import com.pico.spatial.core.ecs.BoundingBox
import com.pico.spatial.core.ecs.ModelEntity
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshModel
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Vector3
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

data class StageViewOrientation(
    val yawDeg: Float = 0f,
    val pitchDeg: Float = 0f,
)

data class StagePlacement(
    val x: Float,
    val y: Float,
    val z: Float,
    val pitchDeg: Float,
    val yawDeg: Float,
)

data class BackdropMeshData(
    val fovDegrees: Int,
    val radiusMeters: Float,
    val positions: List<FloatArray>,
    val normals: List<FloatArray>,
    val triangleIndices: List<Int>,
)

/**
 * Pure geometry and view-orientation math helpers for immersive Stage playback:
 * - Clamped/wrapped pinch-drag orientation deltas for domes, cinema screens, and subtitles.
 * - Opaque pure-black complementary rear backdrop caps for partial-FOV VR domes (180° / Fisheye).
 */
object StageViewTransform {
    const val EYE_HEIGHT_METERS = 1.45f
    const val CINEMA_BASE_OFFSET_Y_METERS = 0.10f
    const val CINEMA_DISTANCE_METERS = 3.4f
    const val BACKDROP_RADIUS_METERS = 18.25f

    const val DRAG_SENSITIVITY_DEG_PER_METER = 180f
    const val MAX_DRAG_STEP_DEG = 24f
    const val MIN_PITCH_DEG = -75f
    const val MAX_PITCH_DEG = 75f

    val SUPPORTED_BACKDROP_FOVS = listOf(180, 190, 200, 220)

    fun applyDragDelta(
        current: StageViewOrientation,
        deltaMetersX: Float,
        deltaMetersY: Float,
        sensitivityDegPerMeter: Float = DRAG_SENSITIVITY_DEG_PER_METER,
    ): StageViewOrientation {
        if (!deltaMetersX.isFinite() || !deltaMetersY.isFinite()) return current
        val yawStep = (-deltaMetersX * sensitivityDegPerMeter).coerceIn(-MAX_DRAG_STEP_DEG, MAX_DRAG_STEP_DEG)
        // Pixel/view Y points downward when dragging down, so positive (-deltaY) pitches view up (+pitchDeg).
        val pitchStep = (-deltaMetersY * sensitivityDegPerMeter).coerceIn(-MAX_DRAG_STEP_DEG, MAX_DRAG_STEP_DEG)
        return StageViewOrientation(
            yawDeg = normalizeYawDeg(current.yawDeg + yawStep),
            pitchDeg = (current.pitchDeg + pitchStep).coerceIn(MIN_PITCH_DEG, MAX_PITCH_DEG),
        )
    }

    fun normalizeYawDeg(yawDeg: Float): Float {
        if (!yawDeg.isFinite()) return 0f
        var normalized = yawDeg % 360f
        if (normalized <= -180f) normalized += 360f
        if (normalized > 180f) normalized -= 360f
        return normalized
    }

    /**
     * Computes world position and facing orientation for 2D/3D cinema screens orbiting the viewer
     * at [eyeY] using PICO `EulerAngles(pitch, yaw, 0)` extrinsic ZXY order (`M_yaw_Y * M_pitch_X`).
     */
    fun computeCinemaPlacement(
        orientation: StageViewOrientation,
        eyeY: Float = EYE_HEIGHT_METERS,
        baseOffsetY: Float = CINEMA_BASE_OFFSET_Y_METERS,
        distanceMeters: Float = CINEMA_DISTANCE_METERS,
    ): StagePlacement {
        val pitchRad = orientation.pitchDeg * PI / 180.0
        val yawRad = orientation.yawDeg * PI / 180.0
        val cosP = cos(pitchRad)
        val sinP = sin(pitchRad)
        val y1 = baseOffsetY * cosP + distanceMeters * sinP
        val z1 = baseOffsetY * sinP - distanceMeters * cosP
        val x2 = z1 * sin(yawRad)
        val z2 = z1 * cos(yawRad)
        return StagePlacement(
            x = x2.toFloat(),
            y = eyeY + y1.toFloat(),
            z = z2.toFloat(),
            pitchDeg = orientation.pitchDeg,
            yawDeg = orientation.yawDeg,
        )
    }

    /**
     * Computes subtitle anchor placement that follows both the user's vertical subtitle offset
     * and any unlocked pinch-drag video re-orientation.
     */
    fun computeSubtitlePlacement(
        orientation: StageViewOrientation,
        distanceMeters: Float,
        verticalOffsetDegrees: Float,
        eyeY: Float = EYE_HEIGHT_METERS,
    ): StagePlacement {
        val dist = distanceMeters.coerceIn(1.2f, 4.0f)
        val totalPitchDeg = (orientation.pitchDeg + verticalOffsetDegrees).coerceIn(-85f, 85f)
        val pitchRad = totalPitchDeg * PI / 180.0
        val yawRad = orientation.yawDeg * PI / 180.0
        val cosP = cos(pitchRad)
        val sinP = sin(pitchRad)
        val yOffset = sinP * dist
        val zLocal = -cosP * dist
        return StagePlacement(
            x = (zLocal * sin(yawRad)).toFloat(),
            y = eyeY + yOffset.toFloat(),
            z = (zLocal * cos(yawRad)).toFloat(),
            pitchDeg = totalPitchDeg,
            yawDeg = orientation.yawDeg,
        )
    }

    /**
     * Maps partial-FOV VR projections to the sealed rear black backdrop FOV bucket (null when 360° or cinema).
     */
    fun backdropFovDegrees(projection: VideoProjection): Int? = when (projection) {
        VideoProjection.EQUIRECT_180,
        VideoProjection.FISHEYE_180 -> 180
        VideoProjection.FISHEYE_190 -> 190
        VideoProjection.FISHEYE_200 -> 200
        VideoProjection.FISHEYE_220 -> 220
        VideoProjection.EQUIRECT_360,
        VideoProjection.FLAT,
        VideoProjection.CURVED -> null
    }

    fun shouldShowOpaqueBlackBackdrop(
        projection: VideoProjection,
        usePassthroughInStage: Boolean,
    ): Boolean = !usePassthroughInStage && backdropFovDegrees(projection) != null

    /**
     * Builds the complementary rear spherical cap centered on `+Z` (behind the viewer) so partial-FOV
     * domes (180° equirectangular or 180°–220° fisheye) never leave transparent voids behind the user.
     * Sits slightly outside the 18m video dome (`radiusMeters = 18.25f`) with ~0.85° rim tuck so it
     * seals seams cleanly without ever overlapping the active video pixels.
     */
    fun buildComplementaryBackdropMeshData(
        fovDegrees: Int,
        radiusMeters: Float = BACKDROP_RADIUS_METERS,
        ringSegments: Int = 20,
        sliceSegments: Int = 48,
    ): BackdropMeshData {
        val clampedFov = fovDegrees.coerceIn(90, 340)
        val halfFovRad = (clampedFov * 0.5) * PI / 180.0
        val overlapRad = 0.015 // ~0.86 deg tuck behind outer video dome edge
        val maxAlpha = (PI - halfFovRad + overlapRad).coerceIn(0.05, PI - 0.02)

        val positions = ArrayList<FloatArray>((ringSegments + 1) * (sliceSegments + 1))
        val normals = ArrayList<FloatArray>((ringSegments + 1) * (sliceSegments + 1))
        val indices = ArrayList<Int>(ringSegments * sliceSegments * 6)

        for (r in 0..ringSegments) {
            val alpha = (r.toDouble() / ringSegments) * maxAlpha
            val sinA = sin(alpha)
            val cosA = cos(alpha)
            for (s in 0..sliceSegments) {
                val beta = (s.toDouble() / sliceSegments) * (2.0 * PI)
                val nx = (sinA * cos(beta)).toFloat()
                val ny = (sinA * sin(beta)).toFloat()
                val nz = cosA.toFloat()
                positions += floatArrayOf(nx * radiusMeters, ny * radiusMeters, nz * radiusMeters)
                normals += floatArrayOf(-nx, -ny, -nz)
            }
        }

        val stride = sliceSegments + 1
        for (r in 0 until ringSegments) {
            for (s in 0 until sliceSegments) {
                val v00 = r * stride + s
                val v10 = (r + 1) * stride + s
                val v01 = v00 + 1
                val v11 = v10 + 1
                indices += v00
                indices += v10
                indices += v01
                indices += v10
                indices += v11
                indices += v01
            }
        }

        return BackdropMeshData(
            fovDegrees = clampedFov,
            radiusMeters = radiusMeters,
            positions = positions,
            normals = normals,
            triangleIndices = indices,
        )
    }

    fun createBlackBackdropEntities(
        radiusMeters: Float = BACKDROP_RADIUS_METERS,
    ): Map<Int, ModelEntity> {
        val material = UnlitMaterial.create(BlendingMode.OPAQUE).apply {
            setBaseColor(Color4(0f, 0f, 0f, 1f))
            setApplyToneMapping(false)
            setCullingMode(MaterialCullingMode.NONE)
            setDepthTest(true)
            setDepthWrite(true)
        }
        return SUPPORTED_BACKDROP_FOVS.associateWith { fovDeg ->
            val data = buildComplementaryBackdropMeshData(fovDeg, radiusMeters)
            val meshModel = MeshModel(
                positions = data.positions.map { Vector3(it[0], it[1], it[2]) },
                normals = data.normals.map { Vector3(it[0], it[1], it[2]) },
                triangleIndices = data.triangleIndices,
            )
            val bounds = BoundingBox(
                center = Vector3(0f, 0f, 0f),
                halfExtent = Vector3(radiusMeters, radiusMeters, radiusMeters),
            )
            val mesh = MeshResource.createWithMeshModel(
                model = meshModel,
                bounds = bounds,
                name = "astra_black_backdrop_$fovDeg",
            )
            ModelEntity(mesh, material).apply {
                setName("AstraBlackBackdrop_$fovDeg")
                enabled = false
            }
        }
    }
}
