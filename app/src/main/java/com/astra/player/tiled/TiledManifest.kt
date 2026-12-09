package com.astra.player.tiled

import com.astra.player.model.StereoLayout
import com.astra.player.model.VideoProjection
import org.json.JSONObject

data class TiledBaseSpec(
    val file: String,
    val width: Int,
    val height: Int,
)

data class TiledTileSpec(
    val id: String,
    val row: Int,
    val col: Int,
    val file: String,
    val width: Int,
    val height: Int,
    val lonMinDeg: Float,
    val lonMaxDeg: Float,
    val latMinDeg: Float,
    val latMaxDeg: Float,
    val coreLonMinDeg: Float,
    val coreLonMaxDeg: Float,
    val coreLatMinDeg: Float,
    val coreLatMaxDeg: Float,
    val featherLeftDeg: Float = 0f,
    val featherRightDeg: Float = 0f,
    val featherTopDeg: Float = 0f,
    val featherBottomDeg: Float = 0f,
    val cubeFace: Int = -1,
) {
    val centerLonDeg: Float get() = (coreLonMinDeg + coreLonMaxDeg) * 0.5f
    val centerLatDeg: Float get() = (coreLatMinDeg + coreLatMaxDeg) * 0.5f
}

data class TiledManifest(
    val schemaVersion: Int,
    val format: String,
    val title: String,
    val projection: VideoProjection,
    val stereoLayout: StereoLayout,
    val sourceWidth: Int,
    val sourceHeight: Int,
    val fps: Float,
    val durationSec: Float,
    val gopFrames: Int,
    val gridCols: Int,
    val gridRows: Int,
    val activeWindowCols: Int,
    val activeWindowRows: Int,
    val base: TiledBaseSpec,
    val tiles: List<TiledTileSpec>,
) {
    val maxActiveSlots: Int
        get() = (activeWindowCols * activeWindowRows).coerceIn(1, 6)

    fun tileAt(row: Int, col: Int): TiledTileSpec? =
        tiles.firstOrNull { it.row == row && it.col == col }

    companion object {
        const val MANIFEST_EXTENSION = "astratiled"

        fun isTiledManifestName(name: String): Boolean {
            val lower = name.lowercase()
            return lower.endsWith(".$MANIFEST_EXTENSION") || lower == "astra_tiled.json"
        }

        fun parse(jsonText: String): TiledManifest {
            val root = JSONObject(jsonText)
            val baseObj = root.getJSONObject("base")
            val tilesArr = root.getJSONArray("tiles")
            val tiles = ArrayList<TiledTileSpec>(tilesArr.length())
            for (i in 0 until tilesArr.length()) {
                val t = tilesArr.getJSONObject(i)
                tiles += TiledTileSpec(
                    id = t.getString("id"),
                    row = t.getInt("row"),
                    col = t.getInt("col"),
                    file = t.getString("file"),
                    width = t.optInt("width", 0),
                    height = t.optInt("height", 0),
                    lonMinDeg = t.getDouble("lonMinDeg").toFloat(),
                    lonMaxDeg = t.getDouble("lonMaxDeg").toFloat(),
                    latMinDeg = t.getDouble("latMinDeg").toFloat(),
                    latMaxDeg = t.getDouble("latMaxDeg").toFloat(),
                    coreLonMinDeg = t.optDouble("coreLonMinDeg", t.getDouble("lonMinDeg")).toFloat(),
                    coreLonMaxDeg = t.optDouble("coreLonMaxDeg", t.getDouble("lonMaxDeg")).toFloat(),
                    coreLatMinDeg = t.optDouble("coreLatMinDeg", t.getDouble("latMinDeg")).toFloat(),
                    coreLatMaxDeg = t.optDouble("coreLatMaxDeg", t.getDouble("latMaxDeg")).toFloat(),
                    featherLeftDeg = t.optDouble("featherLeftDeg", 0.0).toFloat(),
                    featherRightDeg = t.optDouble("featherRightDeg", 0.0).toFloat(),
                    featherTopDeg = t.optDouble("featherTopDeg", 0.0).toFloat(),
                    featherBottomDeg = t.optDouble("featherBottomDeg", 0.0).toFloat(),
                    cubeFace = t.optInt("cubeFace", -1),
                )
            }
            val projName = root.optString("projection", "EQUIRECT_180")
            val stereoName = root.optString("stereoLayout", "SBS_LR")
            return TiledManifest(
                schemaVersion = root.optInt("schemaVersion", 1),
                format = root.optString("format", "astra-tiled-vr180-sbs"),
                title = root.optString("title", "Tiled VR"),
                projection = VideoProjection.entries.firstOrNull { it.name == projName } ?: VideoProjection.EQUIRECT_180,
                stereoLayout = StereoLayout.entries.firstOrNull { it.name == stereoName } ?: StereoLayout.SBS_LR,
                sourceWidth = root.optInt("sourceWidth", 12288),
                sourceHeight = root.optInt("sourceHeight", 6144),
                fps = root.optDouble("fps", 59.94).toFloat(),
                durationSec = root.optDouble("durationSec", 0.0).toFloat(),
                gopFrames = root.optInt("gopFrames", 15),
                gridCols = root.getInt("gridCols"),
                gridRows = root.getInt("gridRows"),
                activeWindowCols = root.optInt("activeWindowCols", 2),
                activeWindowRows = root.optInt("activeWindowRows", 2),
                base = TiledBaseSpec(
                    file = baseObj.getString("file"),
                    width = baseObj.optInt("width", 4096),
                    height = baseObj.optInt("height", 2048),
                ),
                tiles = tiles,
            )
        }

        /**
         * Resolves a relative path inside a tiled package (e.g. `base.mp4` or `tiles/tile_r0_c1.mp4`)
         * against the manifest's VFS URI across `file://`, `smb://`, and `webdav://`.
         */
        fun resolveRelativeUri(manifestUri: String, relativePath: String): String {
            val cleanRel = relativePath.trimStart('/')
            val slashIdx = manifestUri.lastIndexOf('/')
            val parent = if (slashIdx >= 0) manifestUri.substring(0, slashIdx) else manifestUri
            return "$parent/$cleanRel"
        }
    }
}
