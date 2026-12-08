package com.astra.player.preview

import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Pure Kotlin layout & sampling helpers for 20-frame compact sprite strips,
 * adaptive-width filmstrip rendering, and two-phase breadth-first extraction.
 */
object PreviewStripLayout {

    const val CACHE_SCHEMA_VERSION = 2
    const val DEFAULT_FRAME_COUNT = 20
    const val TILE_WIDTH_PX = 192
    const val TILE_HEIGHT_PX = 108
    const val PHASE1_FAST_SLOTS = 4

    // Dedicated high-resolution single cover spec (independent of compact 20-frame scrub strips)
    const val HD_COVER_CACHE_SCHEMA_VERSION = 1
    const val HD_COVER_WIDTH_PX = 512
    const val HD_COVER_HEIGHT_PX = 288
    private const val HD_COVER_KEY_SUFFIX = "::hdcover_v1"

    fun hdCoverCacheKey(mediaKey: String): String = "$mediaKey$HD_COVER_KEY_SUFFIX"

    fun isHdCoverCacheKey(cacheKey: String): Boolean = cacheKey.endsWith(HD_COVER_KEY_SUFFIX)

    fun isValidHdCoverRecord(
        schemaVersion: Int,
        frameCount: Int,
        width: Int,
        height: Int,
        durationMs: Long,
    ): Boolean = schemaVersion == HD_COVER_CACHE_SCHEMA_VERSION &&
        frameCount == 1 &&
        width == HD_COVER_WIDTH_PX &&
        height == HD_COVER_HEIGHT_PX &&
        durationMs > 0L

    /**
     * Single source of truth for how many preview frames a video of [durationMs] should have.
     */
    fun expectedFrameCount(
        durationMs: Long,
        targetCount: Int = DEFAULT_FRAME_COUNT,
    ): Int {
        if (durationMs <= 0L || targetCount <= 0) return 0
        return when {
            durationMs < 5_000L -> targetCount.coerceAtMost(5)
            durationMs < 12_000L -> targetCount.coerceAtMost(10)
            else -> targetCount
        }
    }

    fun fullMaskForCount(frameCount: Int): Long {
        if (frameCount <= 0) return 0L
        return if (frameCount >= 62) Long.MAX_VALUE else (1L shl frameCount) - 1L
    }

    /**
     * Checks whether cached strip metadata matches current schema version, tile dimensions,
     * and expected frame count for [durationMs] (regardless of whether all frames are populated yet).
     */
    fun isValidCacheMetadata(
        schemaVersion: Int,
        frameCount: Int,
        tileWidth: Int,
        tileHeight: Int,
        durationMs: Long,
    ): Boolean {
        if (schemaVersion != CACHE_SCHEMA_VERSION) return false
        if (durationMs <= 0L) return false
        if (tileWidth != TILE_WIDTH_PX || tileHeight != TILE_HEIGHT_PX) return false
        val expected = expectedFrameCount(durationMs)
        return expected > 0 && frameCount == expected
    }

    /**
     * Validates whether a persisted preview strip is complete (every expected frame populated).
     */
    fun isValidCacheRecord(
        schemaVersion: Int,
        frameCount: Int,
        tileWidth: Int,
        tileHeight: Int,
        durationMs: Long,
        populatedCount: Int,
    ): Boolean {
        if (!isValidCacheMetadata(schemaVersion, frameCount, tileWidth, tileHeight, durationMs)) return false
        return populatedCount >= frameCount
    }

    /**
     * Validates whether a persisted preview strip is valid for incremental resume (>= 1 frame
     * populated with matching current schema, tile dimensions, and frame count).
     */
    fun isValidIncrementalCacheRecord(
        schemaVersion: Int,
        frameCount: Int,
        tileWidth: Int,
        tileHeight: Int,
        durationMs: Long,
        populatedMask: Long,
    ): Boolean {
        if (!isValidCacheMetadata(schemaVersion, frameCount, tileWidth, tileHeight, durationMs)) return false
        val validMask = populatedMask and fullMaskForCount(frameCount)
        return validMask != 0L
    }

    /**
     * Computes how many filmstrip tiles fit cleanly across [availableWidthDp] at [stripHeightDp]
     * without stretching or leaving awkward gaps.
     */
    fun computeAdaptiveTileCount(
        availableWidthDp: Float,
        stripHeightDp: Float,
        tileAspectRatio: Float = 16f / 9f,
        minTiles: Int = 4,
        maxTiles: Int = DEFAULT_FRAME_COUNT,
    ): Int {
        if (availableWidthDp <= 0f || stripHeightDp <= 0f || tileAspectRatio <= 0f) {
            return minTiles.coerceAtMost(maxTiles)
        }
        val idealTileWidth = stripHeightDp * tileAspectRatio
        val fit = floor(availableWidthDp / idealTileWidth).toInt()
        return fit.coerceIn(minTiles.coerceAtMost(maxTiles), maxTiles)
    }

    /**
     * Evenly resamples [visibleTileCount] source tile indices from a sprite strip containing
     * [cachedFrameCount] frames (covering first to last frame smoothly).
     */
    fun sampleTileIndices(cachedFrameCount: Int, visibleTileCount: Int): List<Int> {
        if (cachedFrameCount <= 0 || visibleTileCount <= 0) return emptyList()
        if (visibleTileCount == 1) return listOf((cachedFrameCount / 2).coerceIn(0, cachedFrameCount - 1))
        if (cachedFrameCount == 1) return List(visibleTileCount) { 0 }
        return List(visibleTileCount) { i ->
            val frac = i.toFloat() / (visibleTileCount - 1).toFloat()
            (frac * (cachedFrameCount - 1)).roundToInt().coerceIn(0, cachedFrameCount - 1)
        }
    }

    /**
     * Computes evenly spaced extraction timestamps (in microseconds) skipping the first and last
     * 4% of the video to avoid dark intro/outro frames.
     */
    fun computeExtractTimestampsUs(
        durationMs: Long,
        targetCount: Int = DEFAULT_FRAME_COUNT,
    ): List<Long> {
        val count = expectedFrameCount(durationMs, targetCount)
        if (count <= 0) return emptyList()
        if (count == 1) return listOf((durationMs / 2L) * 1000L)
        val startMs = (durationMs * 0.04).toLong().coerceAtLeast(0L)
        val endMs = (durationMs * 0.96).toLong().coerceAtLeast(startMs)
        val span = (endMs - startMs).coerceAtLeast(1L)
        return List(count) { i ->
            val ms = startMs + (span * i) / (count - 1)
            ms.coerceIn(0L, durationMs) * 1000L
        }
    }

    /**
     * Cover-only extraction probe order: checks slot 0 first and only advances deeper into the
     * video when earlier frames are flagged as black.
     */
    fun coverProbeSlotIndices(frameCount: Int): List<Int> {
        if (frameCount <= 0) return emptyList()
        if (frameCount <= 5) return (0 until frameCount).toList()
        return listOf(0, 1, 2, 4, 7).filter { it < frameCount }.distinct()
    }

    /**
     * Phase 1 (fast preview): evenly picks up to [PHASE1_FAST_SLOTS] representative slots so every
     * visible video lights up immediately across the screen before filling all 20 frames.
     */
    fun phase1SlotIndices(count: Int): List<Int> {
        if (count <= 0) return emptyList()
        if (count <= PHASE1_FAST_SLOTS) return (0 until count).toList()
        return sampleTileIndices(count, PHASE1_FAST_SLOTS).distinct()
    }

    /**
     * Phase 2 (detail fill): returns the remaining slots not in Phase 1, ordered via binary-split
     * traversal so gaps fill uniformly from coarse to fine.
     */
    fun phase2SlotIndices(count: Int): List<Int> {
        val p1 = phase1SlotIndices(count).toHashSet()
        return progressiveExtractionOrder(count).filter { it !in p1 }
    }

    /**
     * Returns slot indices in progressive visual fill order (center -> quarters -> remaining)
     * so users immediately see representative frames across the whole strip while extraction runs.
     */
    fun progressiveExtractionOrder(count: Int): List<Int> {
        if (count <= 0) return emptyList()
        val order = ArrayList<Int>(count)
        val seen = BooleanArray(count)

        fun addIfNew(idx: Int) {
            if (idx in 0 until count && !seen[idx]) {
                seen[idx] = true
                order.add(idx)
            }
        }

        val queue = ArrayDeque<Pair<Int, Int>>()
        queue.add(0 to (count - 1))
        while (queue.isNotEmpty()) {
            val (lo, hi) = queue.removeFirst()
            if (lo > hi) continue
            val mid = (lo + hi) / 2
            addIfNew(mid)
            if (lo <= mid - 1) queue.add(lo to (mid - 1))
            if (mid + 1 <= hi) queue.add((mid + 1) to hi)
        }
        return order
    }
}
