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

    /** Outer base dome sits at 18.00m; tile patches sit 2 cm inside to eliminate z-fighting
     *  while keeping stereo parallax discrepancy below 0.001 px at 18 m. */
    const val BASE_DOME_RADIUS_METERS = 18.00f
    const val TILE_DOME_RADIUS_METERS = 17.98f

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
        lonSegments: Int = 24,
        latSegments: Int = 24,
    ): TileMeshGeometry {
        val vertCount = (lonSegments + 1) * (latSegments + 1)
        val positions = ArrayList<Vector3>(vertCount)
        val normals = ArrayList<Vector3>(vertCount)
        val uvs = ArrayList<Vector2>(vertCount)
        val colors = ArrayList<Color4>(vertCount)
        val indices = ArrayList<Int>(lonSegments * latSegments * 6)

        val lonSpan = tile.lonMaxDeg - tile.lonMinDeg
        val latSpan = tile.latMaxDeg - tile.latMinDeg

        for (latIdx in 0..latSegments) {
            val v = latIdx.toFloat() / latSegments.toFloat()
            val latDeg = tile.latMinDeg + v * latSpan
            val phi = latDeg * PI / 180.0
            val sinPhi = sin(phi)
            val cosPhi = cos(phi)

            for (lonIdx in 0..lonSegments) {
                val u = lonIdx.toFloat() / lonSegments.toFloat()
                val lonDeg = tile.lonMinDeg + u * lonSpan
                val theta = lonDeg * PI / 180.0
                val sinTheta = sin(theta)
                val cosTheta = cos(theta)

                val nx = (cosPhi * sinTheta).toFloat()
                val ny = sinPhi.toFloat()
                val nz = (-cosPhi * cosTheta).toFloat()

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
        lonSegments: Int = 24,
        latSegments: Int = 24,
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
