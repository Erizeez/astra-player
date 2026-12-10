package com.astra.astv.core

import java.util.Arrays
import java.util.Locale
import kotlin.math.abs

/**
 * Zero-GC per-frame pacing and true content-FPS tracker for ASTV playback.
 *
 * Separates Display Render FPS (`xrFps`), Base Track Content FPS (`baseFps`), and
 * Active Gaze Core-Tile Content FPS (`coreFps`), while counting:
 *  - Repeat frames (OpenXR rendered without a fresh decoded BufferQueue frame)
 *  - Overwrite-skipped frames (decoder produced >= 2 frames within one display interval)
 *  - Steady-state MediaCodec drops (`pts < dropThreshold`)
 *  - Max consecutive repeat streak on the active gaze core tile
 *  - Base vs Core-tile PTS synchronization drift
 */
class AstvFramePacingTracker(
    private val periodicIntervalNs: Long = 5_000_000_000L,
) {
    private class FloatRing(private val capacity: Int) {
        private val data = FloatArray(capacity)
        private val scratch = FloatArray(capacity)
        var count: Int = 0
            private set
        private var writeIdx = 0
        var maxVal: Float = 0f
            private set

        fun add(v: Float) {
            if (!v.isFinite() || v < 0f) return
            data[writeIdx] = v
            writeIdx = (writeIdx + 1) % capacity
            if (count < capacity) count++
            if (v > maxVal) maxVal = v
        }

        fun reset() {
            count = 0
            writeIdx = 0
            maxVal = 0f
        }

        fun percentile(p: Float): Float {
            val n = count
            if (n <= 0) return 0f
            System.arraycopy(data, 0, scratch, 0, n)
            Arrays.sort(scratch, 0, n)
            val idx = ((n - 1).toFloat() * p.coerceIn(0f, 100f)) / 100f
            val lo = idx.toInt().coerceIn(0, n - 1)
            val hi = (lo + 1).coerceAtMost(n - 1)
            val frac = idx - lo
            return scratch[lo] * (1f - frac) + scratch[hi] * frac
        }
    }

    // Total lifetime stats (protected against pause/seek gaps)
    private var totalFrames = 0L
    private var totalRenderTimeNs = 0L
    private var totalBaseUnique = 0L
    private var totalBaseRepeat = 0L
    private var totalBaseOverwriteSkip = 0L
    private var totalCoreObservedFrames = 0L
    private var totalCoreTimeNs = 0L
    private var totalCoreUnique = 0L
    private var totalCoreRepeat = 0L
    private var totalCoreOverwriteSkip = 0L
    private var totalBaseCodecDrops = 0L
    private var totalTileCodecDrops = 0L
    private var totalBaseReleased = 0L
    private var maxCoreRepeatStreak = 0

    // Window stats (reset every periodicIntervalNs)
    private var winStartNs = 0L
    private var winFrames = 0L
    private var winRenderTimeNs = 0L
    private var winBaseUnique = 0L
    private var winBaseRepeat = 0L
    private var winBaseOverwriteSkip = 0L
    private var winCoreObservedFrames = 0L
    private var winCoreTimeNs = 0L
    private var winCoreUnique = 0L
    private var winCoreRepeat = 0L
    private var winCoreOverwriteSkip = 0L
    private var winBaseCodecDrops = 0L
    private var winTileCodecDrops = 0L
    private var winBaseReleased = 0L
    private var winMaxCoreRepeatStreak = 0

    // Incremental state
    private var prevRenderNs = 0L
    private var lastBaseAdvanceNs = 0L
    private var lastCoreAdvanceNs = 0L
    private var prevCoreSlotIdx = -1
    private var curCoreRepeatStreak = 0

    // Ring buffers (lifetime & window)
    private val renderDtRing = FloatRing(RING_CAP)
    private val baseDtRing = FloatRing(RING_CAP)
    private val coreDtRing = FloatRing(RING_CAP)
    private val ptsDiffRing = FloatRing(RING_CAP)

    private val winRenderDtRing = FloatRing(WIN_RING_CAP)
    private val winCoreDtRing = FloatRing(WIN_RING_CAP)
    private val winPtsDiffRing = FloatRing(WIN_RING_CAP)

    // 6-bucket histograms (ms): [<9, 9-13, 13-18, 18-26, 26-36, >36]
    private val renderHist = LongArray(HIST_BUCKETS)
    private val coreDtHist = LongArray(HIST_BUCKETS)

    @Synchronized
    fun onPausedOrReset() {
        prevRenderNs = 0L
        lastBaseAdvanceNs = 0L
        lastCoreAdvanceNs = 0L
        prevCoreSlotIdx = -1
        curCoreRepeatStreak = 0
    }

    @Synchronized
    fun onRenderedFrame(
        nowNs: Long,
        baseDrained: Int,
        coreSlotIdx: Int,
        coreReady: Boolean,
        coreDrained: Int,
        baseLastPtsUs: Long,
        coreLastPtsUs: Long,
        baseCodecDropsDelta: Long = 0L,
        tileCodecDropsDelta: Long = 0L,
        baseReleasedDelta: Long = 0L,
    ) {
        if (winStartNs == 0L) {
            winStartNs = nowNs
        }
        val frameDtNs = if (prevRenderNs > 0L) (nowNs - prevRenderNs) else 0L
        prevRenderNs = nowNs

        val validGap = frameDtNs in 1L..500_000_000L
        if (validGap) {
            val dtMs = frameDtNs.toFloat() / 1_000_000f
            totalRenderTimeNs += frameDtNs
            winRenderTimeNs += frameDtNs
            renderDtRing.add(dtMs)
            winRenderDtRing.add(dtMs)
            recordBucket(renderHist, dtMs)
        }

        totalFrames++
        winFrames++

        // 1. Base video track cadence
        if (baseDrained <= 0) {
            totalBaseRepeat++
            winBaseRepeat++
        } else {
            totalBaseUnique++
            winBaseUnique++
            val skipped = (baseDrained - 1).toLong()
            if (skipped > 0L) {
                totalBaseOverwriteSkip += skipped
                winBaseOverwriteSkip += skipped
            }
            if (lastBaseAdvanceNs > 0L) {
                val baseDtNs = nowNs - lastBaseAdvanceNs
                if (baseDtNs in 1L..500_000_000L) {
                    baseDtRing.add(baseDtNs.toFloat() / 1_000_000f)
                }
            }
            lastBaseAdvanceNs = nowNs
        }

        // 2. Active gaze core tile cadence (exclude slot transitions so tile swapping doesn't skew cadence)
        if (coreSlotIdx in 0..5 && coreReady) {
            if (validGap) {
                totalCoreTimeNs += frameDtNs
                winCoreTimeNs += frameDtNs
            }
            totalCoreObservedFrames++
            winCoreObservedFrames++

            if (coreSlotIdx != prevCoreSlotIdx) {
                prevCoreSlotIdx = coreSlotIdx
                curCoreRepeatStreak = 0
                lastCoreAdvanceNs = if (coreDrained > 0) nowNs else 0L
                if (coreDrained > 0) {
                    totalCoreUnique++
                    winCoreUnique++
                    val skip = (coreDrained - 1).toLong()
                    if (skip > 0L) {
                        totalCoreOverwriteSkip += skip
                        winCoreOverwriteSkip += skip
                    }
                }
            } else if (coreDrained <= 0) {
                totalCoreRepeat++
                winCoreRepeat++
                curCoreRepeatStreak++
                if (curCoreRepeatStreak > maxCoreRepeatStreak) maxCoreRepeatStreak = curCoreRepeatStreak
                if (curCoreRepeatStreak > winMaxCoreRepeatStreak) winMaxCoreRepeatStreak = curCoreRepeatStreak
            } else {
                totalCoreUnique++
                winCoreUnique++
                curCoreRepeatStreak = 0
                val skip = (coreDrained - 1).toLong()
                if (skip > 0L) {
                    totalCoreOverwriteSkip += skip
                    winCoreOverwriteSkip += skip
                }
                if (lastCoreAdvanceNs > 0L) {
                    val coreDtNs = nowNs - lastCoreAdvanceNs
                    if (coreDtNs in 1L..500_000_000L) {
                        val coreDtMs = coreDtNs.toFloat() / 1_000_000f
                        coreDtRing.add(coreDtMs)
                        winCoreDtRing.add(coreDtMs)
                        recordBucket(coreDtHist, coreDtMs)
                    }
                }
                lastCoreAdvanceNs = nowNs
            }

            if (baseLastPtsUs >= 0L && coreLastPtsUs >= 0L) {
                val diffMs = abs(coreLastPtsUs - baseLastPtsUs).toFloat() / 1000f
                if (diffMs <= 5000f) {
                    ptsDiffRing.add(diffMs)
                    winPtsDiffRing.add(diffMs)
                }
            }
        } else {
            prevCoreSlotIdx = -1
            lastCoreAdvanceNs = 0L
            curCoreRepeatStreak = 0
        }

        if (baseCodecDropsDelta > 0L) {
            totalBaseCodecDrops += baseCodecDropsDelta
            winBaseCodecDrops += baseCodecDropsDelta
        }
        if (tileCodecDropsDelta > 0L) {
            totalTileCodecDrops += tileCodecDropsDelta
            winTileCodecDrops += tileCodecDropsDelta
        }
        if (baseReleasedDelta > 0L) {
            totalBaseReleased += baseReleasedDelta
            winBaseReleased += baseReleasedDelta
        }
    }

    @Synchronized
    fun maybeFormatPeriodicTick(nowNs: Long): String? {
        if (winStartNs == 0L || (nowNs - winStartNs) < periodicIntervalNs || winFrames <= 0L) {
            return null
        }
        val winSec = (winRenderTimeNs.toDouble() / 1_000_000_000.0).coerceAtLeast(0.05)
        val coreWinSec = (winCoreTimeNs.toDouble() / 1_000_000_000.0).coerceAtLeast(0.05)
        val xrFps = winFrames.toDouble() / winSec
        val relFps = winBaseReleased.toDouble() / winSec
        val baseFps = winBaseUnique.toDouble() / winSec
        val coreFps = if (winCoreObservedFrames > 0L) winCoreUnique.toDouble() / coreWinSec else 0.0
        val baseRepPct = 100.0 * winBaseRepeat.toDouble() / winFrames.toDouble().coerceAtLeast(1.0)
        val coreRepPct = if (winCoreObservedFrames > 0L) {
            100.0 * winCoreRepeat.toDouble() / winCoreObservedFrames.toDouble()
        } else 0.0

        val line = String.format(
            Locale.US,
            "ASTV_PACE_TICK winSec=%.2f xrFps=%.1f relFps=%.1f baseFps=%.1f coreFps=%.1f " +
                "renderP50=%.2f renderP99=%.2f coreDtP50=%.2f coreDtP95=%.2f coreDtP99=%.2f " +
                "baseRep=%.1f%% coreRep=%.1f%% baseSkip=%d coreSkip=%d baseDrop=%d tileDrop=%d " +
                "maxStreak=%d ptsDiffP95=%.1f",
            winSec,
            xrFps,
            relFps,
            baseFps,
            coreFps,
            winRenderDtRing.percentile(50f),
            winRenderDtRing.percentile(99f),
            winCoreDtRing.percentile(50f),
            winCoreDtRing.percentile(95f),
            winCoreDtRing.percentile(99f),
            baseRepPct,
            coreRepPct,
            winBaseOverwriteSkip,
            winCoreOverwriteSkip,
            winBaseCodecDrops,
            winTileCodecDrops,
            winMaxCoreRepeatStreak,
            winPtsDiffRing.percentile(95f),
        )

        winStartNs = nowNs
        winFrames = 0L
        winRenderTimeNs = 0L
        winBaseUnique = 0L
        winBaseRepeat = 0L
        winBaseOverwriteSkip = 0L
        winCoreObservedFrames = 0L
        winCoreTimeNs = 0L
        winCoreUnique = 0L
        winCoreRepeat = 0L
        winCoreOverwriteSkip = 0L
        winBaseCodecDrops = 0L
        winTileCodecDrops = 0L
        winBaseReleased = 0L
        winMaxCoreRepeatStreak = 0
        winRenderDtRing.reset()
        winCoreDtRing.reset()
        winPtsDiffRing.reset()
        return line
    }

    @Synchronized
    fun formatFinalSummaryLines(): List<String> {
        val durSec = (totalRenderTimeNs.toDouble() / 1_000_000_000.0).coerceAtLeast(0.05)
        val coreDurSec = (totalCoreTimeNs.toDouble() / 1_000_000_000.0).coerceAtLeast(0.05)
        val xrFps = if (totalFrames > 0L) totalFrames.toDouble() / durSec else 0.0
        val relFps = if (totalFrames > 0L) totalBaseReleased.toDouble() / durSec else 0.0
        val baseFps = if (totalFrames > 0L) totalBaseUnique.toDouble() / durSec else 0.0
        val coreFps = if (totalCoreObservedFrames > 0L) totalCoreUnique.toDouble() / coreDurSec else 0.0
        val baseRepPct = if (totalFrames > 0L) 100.0 * totalBaseRepeat.toDouble() / totalFrames.toDouble() else 0.0
        val coreRepPct = if (totalCoreObservedFrames > 0L) {
            100.0 * totalCoreRepeat.toDouble() / totalCoreObservedFrames.toDouble()
        } else 0.0

        val summary = String.format(
            Locale.US,
            "ASTV_PACE_SUMMARY frames=%d durSec=%.2f xrFps=%.2f relFps=%.2f baseFps=%.2f coreFps=%.2f " +
                "renderP50=%.2f renderP95=%.2f renderP99=%.2f renderMax=%.2f " +
                "baseDtP50=%.2f baseDtP95=%.2f baseDtP99=%.2f " +
                "coreDtP50=%.2f coreDtP90=%.2f coreDtP95=%.2f coreDtP99=%.2f coreDtMax=%.2f " +
                "baseRepPct=%.2f coreRepPct=%.2f baseSkip=%d coreSkip=%d baseDrop=%d tileDrop=%d " +
                "maxStreak=%d ptsDiffP50=%.1f ptsDiffP95=%.1f ptsDiffMax=%.1f",
            totalFrames,
            durSec,
            xrFps,
            relFps,
            baseFps,
            coreFps,
            renderDtRing.percentile(50f),
            renderDtRing.percentile(95f),
            renderDtRing.percentile(99f),
            renderDtRing.maxVal,
            baseDtRing.percentile(50f),
            baseDtRing.percentile(95f),
            baseDtRing.percentile(99f),
            coreDtRing.percentile(50f),
            coreDtRing.percentile(90f),
            coreDtRing.percentile(95f),
            coreDtRing.percentile(99f),
            coreDtRing.maxVal,
            baseRepPct,
            coreRepPct,
            totalBaseOverwriteSkip,
            totalCoreOverwriteSkip,
            totalBaseCodecDrops,
            totalTileCodecDrops,
            maxCoreRepeatStreak,
            ptsDiffRing.percentile(50f),
            ptsDiffRing.percentile(95f),
            ptsDiffRing.maxVal,
        )

        val renderHistLine = String.format(
            Locale.US,
            "ASTV_PACE_HIST metric=renderDt b0=%d b1=%d b2=%d b3=%d b4=%d b5=%d",
            renderHist[0], renderHist[1], renderHist[2], renderHist[3], renderHist[4], renderHist[5],
        )
        val coreHistLine = String.format(
            Locale.US,
            "ASTV_PACE_HIST metric=coreContentDt b0=%d b1=%d b2=%d b3=%d b4=%d b5=%d",
            coreDtHist[0], coreDtHist[1], coreDtHist[2], coreDtHist[3], coreDtHist[4], coreDtHist[5],
        )
        return listOf(summary, renderHistLine, coreHistLine)
    }

    @Synchronized
    fun getSnapshot(): PacingSnapshot = PacingSnapshot(
        totalFrames = totalFrames,
        baseUnique = totalBaseUnique,
        baseRepeat = totalBaseRepeat,
        baseOverwriteSkip = totalBaseOverwriteSkip,
        coreObserved = totalCoreObservedFrames,
        coreUnique = totalCoreUnique,
        coreRepeat = totalCoreRepeat,
        coreOverwriteSkip = totalCoreOverwriteSkip,
        baseCodecDrops = totalBaseCodecDrops,
        tileCodecDrops = totalTileCodecDrops,
        maxCoreRepeatStreak = maxCoreRepeatStreak,
        renderP50Ms = renderDtRing.percentile(50f),
        renderP99Ms = renderDtRing.percentile(99f),
        coreDtP50Ms = coreDtRing.percentile(50f),
        coreDtP95Ms = coreDtRing.percentile(95f),
        coreDtP99Ms = coreDtRing.percentile(99f),
    )

    data class PacingSnapshot(
        val totalFrames: Long,
        val baseUnique: Long,
        val baseRepeat: Long,
        val baseOverwriteSkip: Long,
        val coreObserved: Long,
        val coreUnique: Long,
        val coreRepeat: Long,
        val coreOverwriteSkip: Long,
        val baseCodecDrops: Long,
        val tileCodecDrops: Long,
        val maxCoreRepeatStreak: Int,
        val renderP50Ms: Float,
        val renderP99Ms: Float,
        val coreDtP50Ms: Float,
        val coreDtP95Ms: Float,
        val coreDtP99Ms: Float,
    )

    companion object {
        private const val RING_CAP = 4096
        private const val WIN_RING_CAP = 1024
        private const val HIST_BUCKETS = 6

        private fun recordBucket(buckets: LongArray, ms: Float) {
            val idx = when {
                ms < 9f -> 0
                ms < 13f -> 1
                ms < 18f -> 2
                ms < 26f -> 3
                ms < 36f -> 4
                else -> 5
            }
            buckets[idx]++
        }
    }
}
