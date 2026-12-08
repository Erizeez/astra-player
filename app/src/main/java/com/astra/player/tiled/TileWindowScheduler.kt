package com.astra.player.tiled

import kotlin.math.abs

data class TileWindowBounds(
    val startCol: Int,
    val startRow: Int,
    val windowCols: Int,
    val windowRows: Int,
)

data class TileSlotPlan(
    val window: TileWindowBounds,
    val slotAssignments: List<String?>,
    val keptCount: Int,
    val switchedCount: Int,
)

/**
 * Pure gaze/viewport tile-window scheduler with:
 * 1. Angular-velocity lookahead prediction (120 ms lead clamped to +/-15 deg).
 * 2. Spatial hysteresis margin so gaze jitter near tile boundaries never causes thrashing.
 * 3. Sticky slot assignment so tiles remaining in the active 2x2 window stay pinned to their
 *    existing MediaCodec decoder slot with zero reload or flicker.
 */
object TileWindowScheduler {

    const val PREDICTION_LEAD_SEC = 0.12f
    const val MAX_PREDICTION_OFFSET_DEG = 15f
    const val HYSTERESIS_SAFE_MARGIN_DEG = 14f

    fun computeTargetWindow(
        manifest: TiledManifest,
        gazeYawDeg: Float,
        gazePitchDeg: Float,
        yawVelDegPerSec: Float = 0f,
        pitchVelDegPerSec: Float = 0f,
        currentWindow: TileWindowBounds? = null,
    ): TileWindowBounds {
        val winCols = manifest.activeWindowCols.coerceIn(1, manifest.gridCols)
        val winRows = manifest.activeWindowRows.coerceIn(1, manifest.gridRows)
        val maxStartCol = (manifest.gridCols - winCols).coerceAtLeast(0)
        val maxStartRow = (manifest.gridRows - winRows).coerceAtLeast(0)

        val predYaw = (gazeYawDeg + (yawVelDegPerSec * PREDICTION_LEAD_SEC)
            .coerceIn(-MAX_PREDICTION_OFFSET_DEG, MAX_PREDICTION_OFFSET_DEG))
            .coerceIn(-90f, 90f)
        val predPitch = (gazePitchDeg + (pitchVelDegPerSec * PREDICTION_LEAD_SEC)
            .coerceIn(-MAX_PREDICTION_OFFSET_DEG, MAX_PREDICTION_OFFSET_DEG))
            .coerceIn(-90f, 90f)

        // Hysteresis: if current 2x2 window already keeps the predicted gaze comfortably inside
        // its covered angular bounds (with safe margin from every interior cut edge), stay put.
        if (currentWindow != null &&
            currentWindow.windowCols == winCols &&
            currentWindow.windowRows == winRows
        ) {
            val activeTiles = collectWindowTiles(manifest, currentWindow)
            if (activeTiles.isNotEmpty()) {
                val minLon = activeTiles.minOf { it.coreLonMinDeg }
                val maxLon = activeTiles.maxOf { it.coreLonMaxDeg }
                val minLat = activeTiles.minOf { it.coreLatMinDeg }
                val maxLat = activeTiles.maxOf { it.coreLatMaxDeg }

                val leftMargin = if (currentWindow.startCol == 0) 0f else HYSTERESIS_SAFE_MARGIN_DEG
                val rightMargin = if (currentWindow.startCol == maxStartCol) 0f else HYSTERESIS_SAFE_MARGIN_DEG
                val topMargin = if (currentWindow.startRow == 0) 0f else HYSTERESIS_SAFE_MARGIN_DEG
                val bottomMargin = if (currentWindow.startRow == maxStartRow) 0f else HYSTERESIS_SAFE_MARGIN_DEG

                val insideLon = predYaw >= (minLon + leftMargin) && predYaw <= (maxLon - rightMargin)
                val insideLat = predPitch >= (minLat + bottomMargin) && predPitch <= (maxLat - topMargin)
                if (insideLon && insideLat) {
                    return currentWindow
                }
            }
        }

        // Choose the contiguous (winCols x winRows) block whose angular center is closest to predicted gaze.
        var bestCol = 0
        var bestRow = 0
        var bestScore = Float.MAX_VALUE
        for (sr in 0..maxStartRow) {
            for (sc in 0..maxStartCol) {
                val cand = TileWindowBounds(sc, sr, winCols, winRows)
                val tiles = collectWindowTiles(manifest, cand)
                if (tiles.isEmpty()) continue
                val centerLon = (tiles.minOf { it.coreLonMinDeg } + tiles.maxOf { it.coreLonMaxDeg }) * 0.5f
                val centerLat = (tiles.minOf { it.coreLatMinDeg } + tiles.maxOf { it.coreLatMaxDeg }) * 0.5f
                val dLon = predYaw - centerLon
                val dLat = predPitch - centerLat
                // Slightly prioritize horizontal centering because human stereo gaze is wider horizontally
                val score = dLon * dLon * 1.15f + dLat * dLat
                if (score < bestScore) {
                    bestScore = score
                    bestCol = sc
                    bestRow = sr
                }
            }
        }
        return TileWindowBounds(bestCol, bestRow, winCols, winRows)
    }

    fun collectWindowTiles(manifest: TiledManifest, window: TileWindowBounds): List<TiledTileSpec> {
        val out = ArrayList<TiledTileSpec>(window.windowCols * window.windowRows)
        for (r in window.startRow until (window.startRow + window.windowRows)) {
            for (c in window.startCol until (window.startCol + window.windowCols)) {
                manifest.tileAt(r, c)?.let { out += it }
            }
        }
        return out
    }

    /**
     * Maps [targetTileIds] onto [slotCount] fixed decoder slots while preserving existing
     * assignments for tiles that remain in the active window (sticky slot reuse).
     */
    fun assignStickySlots(
        previousSlots: List<String?>,
        targetTileIds: List<String>,
        slotCount: Int,
        manifest: TiledManifest,
        gazeYawDeg: Float,
        gazePitchDeg: Float,
    ): TileSlotPlan {
        val normalizedPrev = List(slotCount) { i -> previousSlots.getOrNull(i) }
        val targetSet = targetTileIds.take(slotCount).toSet()
        val nextSlots = MutableList<String?>(slotCount) { null }
        val alreadyPlaced = HashSet<String>()

        var kept = 0
        for (i in 0 until slotCount) {
            val prevId = normalizedPrev[i]
            if (prevId != null && prevId in targetSet && alreadyPlaced.add(prevId)) {
                nextSlots[i] = prevId
                kept++
            }
        }

        // Prioritize newly entering tiles closest to gaze center first
        val tileById = manifest.tiles.associateBy { it.id }
        val incoming = targetTileIds
            .filter { it !in alreadyPlaced }
            .sortedBy { id ->
                val spec = tileById[id]
                if (spec == null) Float.MAX_VALUE
                else abs(spec.centerLonDeg - gazeYawDeg) + abs(spec.centerLatDeg - gazePitchDeg)
            }

        var switched = 0
        var inIdx = 0
        for (i in 0 until slotCount) {
            if (nextSlots[i] == null && inIdx < incoming.size) {
                nextSlots[i] = incoming[inIdx++]
                switched++
            }
        }

        val win = TileWindowBounds(
            startCol = targetTileIds.mapNotNull { tileById[it]?.col }.minOrNull() ?: 0,
            startRow = targetTileIds.mapNotNull { tileById[it]?.row }.minOrNull() ?: 0,
            windowCols = manifest.activeWindowCols.coerceIn(1, manifest.gridCols),
            windowRows = manifest.activeWindowRows.coerceIn(1, manifest.gridRows),
        )
        return TileSlotPlan(
            window = win,
            slotAssignments = nextSlots,
            keptCount = kept,
            switchedCount = switched,
        )
    }
}
