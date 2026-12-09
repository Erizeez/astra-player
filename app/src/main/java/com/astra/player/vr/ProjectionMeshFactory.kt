package com.astra.player.vr

import com.astra.player.model.AspectMode
import com.astra.player.model.StereoLayout
import com.astra.player.model.VideoProjection
import com.astra.player.model.VrFormatSpec
import com.pico.spatial.core.ecs.BoundingBox
import com.pico.spatial.core.ecs.resource.MeshModel
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.math.Vector2
import com.pico.spatial.core.math.Vector3
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Procedural [MeshResource] generator for all Astra Player projection geometries.
 *
 * Coordinate convention (PICO Spatial SDK right-handed meters):
 * - +X right, +Y up, -Z forward (away from viewer), +Z toward viewer.
 * - UV0: u in [0, 1] left->right, v in [0, 1] bottom->top (verified against Spatial SDK VideoComponent).
 * - All immersive domes/spheres use inward-facing triangle winding so the viewer inside sees the surface cleanly.
 */
object ProjectionMeshFactory {

    /**
     * Computes effective display aspect ratio (width / height) of a flat or curved cinema screen,
     * correcting for Full-SBS / Full-TB vs Half-SBS / Half-TB stereo packing.
     */
    fun computeDisplayAspect(
        videoWidth: Int,
        videoHeight: Int,
        pixelAspectRatio: Float,
        spec: VrFormatSpec,
    ): Float {
        if (videoWidth <= 0 || videoHeight <= 0) return 16f / 9f
        val rawAspect = (videoWidth.toFloat() / videoHeight.toFloat()) * pixelAspectRatio.coerceAtLeast(0.1f)
        val isSbs = spec.stereoLayout == StereoLayout.SBS_LR || spec.stereoLayout == StereoLayout.SBS_RL
        val isTb = spec.stereoLayout == StereoLayout.TB_LR || spec.stereoLayout == StereoLayout.TB_RL

        return when (spec.aspectMode) {
            AspectMode.FULL_FRAME -> when {
                isSbs -> rawAspect * 0.5f
                isTb -> rawAspect * 2.0f
                else -> rawAspect
            }
            AspectMode.HALF_FRAME -> rawAspect
            AspectMode.AUTO -> when {
                // Full-SBS typically has aspect >= 2.8 (e.g. 3840x1080 = 3.55)
                isSbs && rawAspect >= 2.75f -> rawAspect * 0.5f
                // Full-TB typically has aspect <= 1.15 (e.g. 1920x2160 = 0.89)
                isTb && rawAspect <= 1.15f -> rawAspect * 2.0f
                else -> rawAspect
            }
        }.coerceIn(0.4f, 4.0f)
    }

    fun createMesh(
        projection: VideoProjection,
        displayAspect: Float = 16f / 9f,
        screenWidthMeters: Float = 1.6f,
        domeRadiusMeters: Float = 18f,
    ): MeshResource = when (projection) {
        VideoProjection.FLAT -> createFlatPlane(
            width = screenWidthMeters,
            height = screenWidthMeters / displayAspect.coerceIn(0.4f, 4.0f),
        )
        VideoProjection.CURVED -> createCurvedCinema(
            arcWidth = screenWidthMeters * 1.45f,
            height = (screenWidthMeters * 1.45f) / displayAspect.coerceIn(0.4f, 4.0f),
            curveRadius = screenWidthMeters * 1.9f,
        )
        VideoProjection.EQUIRECT_180 -> createEquirectDome(
            radius = domeRadiusMeters,
            horizontalFovDeg = 180f,
            name = "astra_equirect_180",
            lonSegments = 72,
            latSegments = 64,
        )
        VideoProjection.EQUIRECT_360 -> createEquirectDome(
            radius = domeRadiusMeters,
            horizontalFovDeg = 360f,
            name = "astra_equirect_360",
            lonSegments = 144,
            latSegments = 64,
        )
        VideoProjection.FISHEYE_180 -> createFisheyeDome(domeRadiusMeters, 180f, "astra_fisheye_180")
        VideoProjection.FISHEYE_190 -> createFisheyeDome(domeRadiusMeters, 190f, "astra_fisheye_190")
        VideoProjection.FISHEYE_200 -> createFisheyeDome(domeRadiusMeters, 200f, "astra_fisheye_200")
        VideoProjection.FISHEYE_220 -> createFisheyeDome(domeRadiusMeters, 220f, "astra_fisheye_220")
    }

    fun createFlatPlane(width: Float, height: Float): MeshResource {
        val hw = width * 0.5f
        val hh = height * 0.5f
        val positions = listOf(
            Vector3(-hw, -hh, 0f),
            Vector3(hw, -hh, 0f),
            Vector3(hw, hh, 0f),
            Vector3(-hw, hh, 0f),
        )
        val normals = List(4) { Vector3(0f, 0f, 1f) }
        val uvs = listOf(
            Vector2(0f, 0f),
            Vector2(1f, 0f),
            Vector2(1f, 1f),
            Vector2(0f, 1f),
        )
        val indices = listOf(0, 1, 2, 0, 2, 3)
        return buildMeshResource(positions, normals, uvs, indices, "astra_flat_${width}_${height}")
    }

    /**
     * Concave cylindrical cinema screen centered in front of viewer.
     */
    fun createCurvedCinema(
        arcWidth: Float,
        height: Float,
        curveRadius: Float,
        columns: Int = 48,
        rows: Int = 8,
    ): MeshResource {
        val positions = ArrayList<Vector3>((columns + 1) * (rows + 1))
        val normals = ArrayList<Vector3>((columns + 1) * (rows + 1))
        val uvs = ArrayList<Vector2>((columns + 1) * (rows + 1))
        val indices = ArrayList<Int>(columns * rows * 6)

        val totalAngle = (arcWidth / curveRadius).coerceIn(0.15f, (PI * 0.85).toFloat())
        val hh = height * 0.5f

        for (r in 0..rows) {
            val v = r.toFloat() / rows.toFloat()
            val y = -hh + v * height
            for (c in 0..columns) {
                val u = c.toFloat() / columns.toFloat()
                val theta = (u - 0.5f) * totalAngle
                val sinT = sin(theta)
                val cosT = cos(theta)
                // Center of screen sits at z = 0; edges curve forward (+Z) toward viewer
                val x = curveRadius * sinT
                val z = curveRadius * (1f - cosT)
                positions += Vector3(x, y, z)
                normals += Vector3(-sinT, 0f, cosT)
                uvs += Vector2(u, v)
            }
        }

        val stride = columns + 1
        for (r in 0 until rows) {
            for (c in 0 until columns) {
                val i00 = r * stride + c
                val i10 = i00 + 1
                val i01 = i00 + stride
                val i11 = i01 + 1
                indices += i00
                indices += i10
                indices += i11
                indices += i00
                indices += i11
                indices += i01
            }
        }
        return buildMeshResource(positions, normals, uvs, indices, "astra_curved")
    }

    /**
     * Equirectangular 180° hemisphere or 360° sphere centered at origin (viewer inside looking along -Z).
     */
    fun createEquirectDome(
        radius: Float,
        horizontalFovDeg: Float,
        name: String,
        lonSegments: Int = 72,
        latSegments: Int = 40,
    ): MeshResource {
        val positions = ArrayList<Vector3>((lonSegments + 1) * (latSegments + 1))
        val normals = ArrayList<Vector3>((lonSegments + 1) * (latSegments + 1))
        val uvs = ArrayList<Vector2>((lonSegments + 1) * (latSegments + 1))
        val indices = ArrayList<Int>(lonSegments * latSegments * 6)

        val hFovRad = (horizontalFovDeg * PI / 180.0)
        val vFovRad = PI // -90° to +90°

        for (lat in 0..latSegments) {
            val v = lat.toFloat() / latSegments.toFloat() // 0 = bottom (-90°), 1 = top (+90°)
            val phi = (v - 0.5) * vFovRad
            val sinPhi = sin(phi)
            val cosPhi = cos(phi)

            for (lon in 0..lonSegments) {
                val u = lon.toFloat() / lonSegments.toFloat() // 0 = left, 0.5 = forward (-Z), 1 = right
                val theta = (u - 0.5) * hFovRad
                val sinTheta = sin(theta)
                val cosTheta = cos(theta)

                val nx = (cosPhi * sinTheta).toFloat()
                val ny = sinPhi.toFloat()
                val nz = (-cosPhi * cosTheta).toFloat()

                positions += Vector3(radius * nx, radius * ny, radius * nz)
                // Inward-facing normal pointing toward viewer at origin
                normals += Vector3(-nx, -ny, -nz)
                uvs += Vector2(u, v)
            }
        }

        val stride = lonSegments + 1
        for (lat in 0 until latSegments) {
            for (lon in 0 until lonSegments) {
                val i00 = lat * stride + lon
                val i10 = i00 + 1
                val i01 = i00 + stride
                val i11 = i01 + 1
                // Inward-facing CCW when viewed from inside origin looking toward -Z
                indices += i00
                indices += i10
                indices += i11
                indices += i00
                indices += i11
                indices += i01
            }
        }
        return buildMeshResource(positions, normals, uvs, indices, name)
    }

    /**
     * Equidistant circular Fisheye dome (180° / 190° / 200° MKX200 / 220° VRCA220).
     *
     * Bakes the radial fisheye mapping directly into per-vertex UV0 in [0, 1] x [0, 1].
     * When paired with PICO `VideoMaterial(VideoDimensionMode.SIDE_BY_SIDE)`, each eye
     * automatically samples its own circular fisheye disc without needing a custom shader.
     */
    fun createFisheyeDome(
        radius: Float,
        fovDegrees: Float,
        name: String,
        rings: Int = 36,
        sectors: Int = 72,
    ): MeshResource {
        val positions = ArrayList<Vector3>((rings + 1) * (sectors + 1))
        val normals = ArrayList<Vector3>((rings + 1) * (sectors + 1))
        val uvs = ArrayList<Vector2>((rings + 1) * (sectors + 1))
        val indices = ArrayList<Int>(rings * sectors * 6)

        val halfFovRad = (fovDegrees * 0.5) * PI / 180.0

        for (r in 0..rings) {
            val rNorm = r.toFloat() / rings.toFloat() // 0 = center (forward -Z), 1 = outer rim
            val polar = rNorm * halfFovRad
            val sinP = sin(polar)
            val cosP = cos(polar)
            val uvRadius = 0.5 * rNorm // Maps polar [0, fov/2] linearly to UV radius [0, 0.5]

            for (s in 0..sectors) {
                val sNorm = s.toFloat() / sectors.toFloat()
                val roll = sNorm * 2.0 * PI
                val cosR = cos(roll)
                val sinR = sin(roll)

                val nx = (sinP * cosR).toFloat()
                val ny = (sinP * sinR).toFloat()
                val nz = (-cosP).toFloat()

                positions += Vector3(radius * nx, radius * ny, radius * nz)
                normals += Vector3(-nx, -ny, -nz)

                val u = (0.5 + uvRadius * cosR).toFloat().coerceIn(0f, 1f)
                val v = (0.5 + uvRadius * sinR).toFloat().coerceIn(0f, 1f)
                uvs += Vector2(u, v)
            }
        }

        val stride = sectors + 1
        for (r in 0 until rings) {
            for (s in 0 until sectors) {
                val i00 = r * stride + s
                val i10 = i00 + 1
                val i01 = i00 + stride
                val i11 = i01 + 1
                // Inward-facing winding looking from origin along -Z
                indices += i00
                indices += i01
                indices += i11
                indices += i00
                indices += i11
                indices += i10
            }
        }
        return buildMeshResource(positions, normals, uvs, indices, name)
    }

    private fun buildMeshResource(
        positions: List<Vector3>,
        normals: List<Vector3>,
        uvs: List<Vector2>,
        indices: List<Int>,
        name: String,
    ): MeshResource {
        val model = MeshModel(
            positions = positions,
            triangleIndices = indices,
            normals = normals,
            uv0 = uvs,
        )
        val bounds = computeBounds(positions)
        return MeshResource.createWithMeshModel(model = model, bounds = bounds, name = name).apply {
            toGlobal()
        }
    }

    private fun computeBounds(positions: List<Vector3>): BoundingBox {
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY
        for (p in positions) {
            minX = min(minX, p.x)
            minY = min(minY, p.y)
            minZ = min(minZ, p.z)
            maxX = max(maxX, p.x)
            maxY = max(maxY, p.y)
            maxZ = max(maxZ, p.z)
        }
        val center = Vector3((minX + maxX) * 0.5f, (minY + maxY) * 0.5f, (minZ + maxZ) * 0.5f)
        val halfExtent = Vector3(
            max(0.01f, (maxX - minX) * 0.5f),
            max(0.01f, (maxY - minY) * 0.5f),
            max(0.01f, (maxZ - minZ) * 0.5f),
        )
        return BoundingBox(center = center, halfExtent = halfExtent)
    }
}
