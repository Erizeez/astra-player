package com.astra.player.tiled

import com.pico.spatial.core.ecs.BoundingBox
import com.pico.spatial.core.ecs.resource.MeshModel
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Vector2
import com.pico.spatial.core.math.Vector3
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

data class TileMeshGeometry(
    val positions: List<Vector3>,
    val normals: List<Vector3>,
    val uvs: List<Vector2>,
    val colors: List<Color4>,
    val indices: List<Int>,
)

/**
 * Generates curved spherical sub-patch meshes for individual 12K/16K VR180 tiles, aligned
 * sub-pixel accurately to the outer [com.astra.player.vr.ProjectionMeshFactory.createEquirectDome]
 * coordinate system, with smoothstep per-vertex alpha feathering across overlap borders.
 */
object TiledProjectionMeshFactory {

    /** Outer base dome sits at 18.00 m; tile patches sit 20 cm inside so even 360° base-dome
     *  triangle chord sagitta (~1 cm at 144x64) can NEVER poke through any high-res tile in the
     *  depth buffer, while stereo parallax discrepancy remains < 0.05 px at 18 m. */
    const val BASE_DOME_RADIUS_METERS = 18.00f
    const val MID_DOME_RADIUS_METERS = 17.90f
    const val TILE_DOME_RADIUS_METERS = 17.80f
    private const val TILE_LAYER_RADIUS_STEP_METERS = 0.015f
    private const val MID_LAYER_RADIUS_STEP_METERS = 0.010f
    private const val EAC_MID_DOME_RADIUS_METERS = 17.920f
    private const val EAC_LAYER_RADIUS_STEP_METERS = 0.006f
    private const val EAC_MID_LAYER_RADIUS_STEP_METERS = 0.004f

    data class EacFaceBasis(
        val u: Vector3,
        val v: Vector3,
        val n: Vector3,
    )

    private val EAC_FACE_BASES = arrayOf(
        // Face 0: FRONT (-Z)
        EacFaceBasis(u = Vector3(1f, 0f, 0f), v = Vector3(0f, 1f, 0f), n = Vector3(0f, 0f, -1f)),
        // Face 1: RIGHT (+X)
        EacFaceBasis(u = Vector3(0f, 0f, 1f), v = Vector3(0f, 1f, 0f), n = Vector3(1f, 0f, 0f)),
        // Face 2: BACK (+Z)
        EacFaceBasis(u = Vector3(-1f, 0f, 0f), v = Vector3(0f, 1f, 0f), n = Vector3(0f, 0f, 1f)),
        // Face 3: LEFT (-X)
        EacFaceBasis(u = Vector3(0f, 0f, -1f), v = Vector3(0f, 1f, 0f), n = Vector3(-1f, 0f, 0f)),
        // Face 4: TOP (+Y)
        EacFaceBasis(u = Vector3(1f, 0f, 0f), v = Vector3(0f, 0f, 1f), n = Vector3(0f, 1f, 0f)),
        // Face 5: BOTTOM (-Y)
        EacFaceBasis(u = Vector3(1f, 0f, 0f), v = Vector3(0f, 0f, -1f), n = Vector3(0f, -1f, 0f)),
    )

    fun eacFaceBasis(faceId: Int): EacFaceBasis =
        EAC_FACE_BASES[faceId.coerceIn(0, EAC_FACE_BASES.lastIndex)]

    fun eacDirection(faceId: Int, alphaDeg: Float, betaDeg: Float): Vector3 {
        val basis = eacFaceBasis(faceId)
        val ta = tan(alphaDeg * PI / 180.0)
        val tb = tan(betaDeg * PI / 180.0)
        val dx = ta * basis.u.x + tb * basis.v.x + basis.n.x
        val dy = ta * basis.u.y + tb * basis.v.y + basis.n.y
        val dz = ta * basis.u.z + tb * basis.v.z + basis.n.z
        val invLen = 1.0 / sqrt(dx * dx + dy * dy + dz * dz).coerceAtLeast(1e-12)
        return Vector3((dx * invLen).toFloat(), (dy * invLen).toFloat(), (dz * invLen).toFloat())
    }

    fun gazeDirection(yawDeg: Float, pitchDeg: Float): Vector3 {
        val theta = yawDeg * PI / 180.0
        val phi = pitchDeg * PI / 180.0
        val cosPhi = cos(phi)
        return Vector3(
            (cosPhi * sin(theta)).toFloat(),
            sin(phi).toFloat(),
            (-cosPhi * cos(theta)).toFloat(),
        )
    }

    fun tileCenterDirection(tile: TiledTileSpec): Vector3 {
        if (tile.cubeFace in 0..5) {
            return eacDirection(tile.cubeFace, tile.centerLonDeg, tile.centerLatDeg)
        }
        return gazeDirection(tile.centerLonDeg, tile.centerLatDeg)
    }

    /**
     * Deterministic 4-layer 15 mm radial separation by `(row % 2, col % 2)` — >6x larger than
     * worst-case tile triangle chord sagitta (~2.2 mm even on 75° polar tiles at 36x32) so no two
     * adjacent overlapping tiles ever interpenetrate or z-fight across feather overlap strips.
     */
    fun tileRadiusFor(row: Int, col: Int): Float {
        val layer = (Math.floorMod(row, 2) * 2) + Math.floorMod(col, 2)
        return TILE_DOME_RADIUS_METERS - layer * TILE_LAYER_RADIUS_STEP_METERS
    }

    /**
     * Concentric Mid-Ring (22.76 PPD) shell cleanly sandwiched between Base (18.00 m) and Fovea (17.80 m).
     * Uses 6 layers `(row % 2) * 3 + (col % 3)` with 10 mm steps (17.900..17.850 m) because each
     * Mid-Ring patch spans 2x column width (67.5 deg) and overlaps same-row col +- 2 neighbors.
     */
    fun midTileRadiusFor(row: Int, col: Int): Float {
        val layer = (Math.floorMod(row, 2) * 3) + Math.floorMod(col, 3)
        return MID_DOME_RADIUS_METERS - layer * MID_LAYER_RADIUS_STEP_METERS
    }

    private fun eacLayerIndex(tile: TiledTileSpec): Int {
        val pair = when (tile.cubeFace) {
            0, 2 -> 0
            1, 3 -> 1
            else -> 2
        }
        return pair * 4 + (Math.floorMod(tile.row, 2) * 2) + Math.floorMod(tile.col, 2)
    }

    fun tileRadiusFor(tile: TiledTileSpec): Float {
        if (tile.cubeFace in 0..5) {
            return TILE_DOME_RADIUS_METERS - eacLayerIndex(tile) * EAC_LAYER_RADIUS_STEP_METERS
        }
        return tileRadiusFor(tile.row, tile.col)
    }

    private fun eacMidLayerIndex(tile: TiledTileSpec): Int {
        val pair = when (tile.cubeFace) {
            0, 2 -> 0
            1, 3 -> 1
            else -> 2
        }
        return pair * 6 + (Math.floorMod(tile.row, 2) * 3) + Math.floorMod(tile.col, 3)
    }

    fun midTileRadiusFor(tile: TiledTileSpec): Float {
        if (tile.cubeFace in 0..5) {
            return EAC_MID_DOME_RADIUS_METERS - eacMidLayerIndex(tile) * EAC_MID_LAYER_RADIUS_STEP_METERS
        }
        return midTileRadiusFor(tile.row, tile.col)
    }

    fun computeFeatherAlpha(
        lonDeg: Float,
        latDeg: Float,
        tile: TiledTileSpec,
        featherEnabled: Boolean,
    ): Float {
        if (!featherEnabled) return 1f
        var alpha = 1f
        if (tile.featherLeftDeg > 0.01f) {
            val t = ((lonDeg - tile.lonMinDeg) / tile.featherLeftDeg).coerceIn(0f, 1f)
            alpha = min(alpha, smoothstep(t))
        }
        if (tile.featherRightDeg > 0.01f) {
            val t = ((tile.lonMaxDeg - lonDeg) / tile.featherRightDeg).coerceIn(0f, 1f)
            alpha = min(alpha, smoothstep(t))
        }
        if (tile.featherBottomDeg > 0.01f) {
            val t = ((latDeg - tile.latMinDeg) / tile.featherBottomDeg).coerceIn(0f, 1f)
            alpha = min(alpha, smoothstep(t))
        }
        if (tile.featherTopDeg > 0.01f) {
            val t = ((tile.latMaxDeg - latDeg) / tile.featherTopDeg).coerceIn(0f, 1f)
            alpha = min(alpha, smoothstep(t))
        }
        return alpha.coerceIn(0f, 1f)
    }

    private fun smoothstep(t: Float): Float = t * t * (3f - 2f * t)

    fun buildTilePatchGeometry(
        tile: TiledTileSpec,
        radius: Float = TILE_DOME_RADIUS_METERS,
        featherEnabled: Boolean = true,
        lonSegments: Int = 36,
        latSegments: Int = 32,
    ): TileMeshGeometry {
        val vertCount = (lonSegments + 1) * (latSegments + 1)
        val positions = ArrayList<Vector3>(vertCount)
        val normals = ArrayList<Vector3>(vertCount)
        val uvs = ArrayList<Vector2>(vertCount)
        val colors = ArrayList<Color4>(vertCount)
        val indices = ArrayList<Int>(lonSegments * latSegments * 6)

        val lonSpan = tile.lonMaxDeg - tile.lonMinDeg
        val latSpan = tile.latMaxDeg - tile.latMinDeg

        val isEac = tile.cubeFace in 0..5
        for (latIdx in 0..latSegments) {
            val v = latIdx.toFloat() / latSegments.toFloat()
            val latDeg = tile.latMinDeg + v * latSpan
            val phi = latDeg * PI / 180.0
            val sinPhi = sin(phi)
            val cosPhi = cos(phi)

            for (lonIdx in 0..lonSegments) {
                val u = lonIdx.toFloat() / lonSegments.toFloat()
                val lonDeg = tile.lonMinDeg + u * lonSpan

                val nx: Float
                val ny: Float
                val nz: Float
                if (isEac) {
                    val dir = eacDirection(tile.cubeFace, lonDeg, latDeg)
                    nx = dir.x
                    ny = dir.y
                    nz = dir.z
                } else {
                    val theta = lonDeg * PI / 180.0
                    nx = (cosPhi * sin(theta)).toFloat()
                    ny = sinPhi.toFloat()
                    nz = (-cosPhi * cos(theta)).toFloat()
                }

                positions += Vector3(radius * nx, radius * ny, radius * nz)
                normals += Vector3(-nx, -ny, -nz)
                uvs += Vector2(u, v)

                val alpha = computeFeatherAlpha(lonDeg, latDeg, tile, featherEnabled)
                colors += Color4(1f, 1f, 1f, alpha)
            }
        }

        val stride = lonSegments + 1
        for (latIdx in 0 until latSegments) {
            for (lonIdx in 0 until lonSegments) {
                val i00 = latIdx * stride + lonIdx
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

        return TileMeshGeometry(
            positions = positions,
            normals = normals,
            uvs = uvs,
            colors = colors,
            indices = indices,
        )
    }

    fun createTilePatchMesh(
        tile: TiledTileSpec,
        radius: Float = TILE_DOME_RADIUS_METERS,
        featherEnabled: Boolean = true,
        lonSegments: Int = 36,
        latSegments: Int = 32,
    ): MeshResource {
        val geom = buildTilePatchGeometry(
            tile = tile,
            radius = radius,
            featherEnabled = featherEnabled,
            lonSegments = lonSegments,
            latSegments = latSegments,
        )
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY
        for (p in geom.positions) {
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
        val model = MeshModel(
            positions = geom.positions,
            triangleIndices = geom.indices,
            normals = geom.normals,
            tangents = null,
            uv0 = geom.uvs,
            uv1 = null,
            colors = geom.colors,
        )
        val bounds = BoundingBox(center = center, halfExtent = halfExtent)
        return MeshResource.createWithMeshModel(
            model = model,
            bounds = bounds,
            name = "astra_tile_${tile.id}_f${if (featherEnabled) 1 else 0}",
        ).apply {
            toGlobal()
        }
    }
}
