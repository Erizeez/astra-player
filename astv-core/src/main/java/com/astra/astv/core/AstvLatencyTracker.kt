package com.astra.astv.core

import java.util.Arrays
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 4-class × 5-stage end-to-end latency telemetry for tiled VR360 playback.
 *
 * Motion categories:
 * - [WARM_HIT]: gaze moved onto a tile already decoded and visible in an active slot.
 * - [EYE_COLD]: gaze entered an unready tile while head angular speed < 45 deg/s.
 * - [HEAD_TURN]: gaze entered an unready tile during moderate head rotation (45..180 deg/s).
 * - [FAST_SPIN]: gaze entered an unready tile during rapid head spin (> 180 deg/s), also tracking
 *   the time after head speed settles below 60 deg/s (`settleToFirstMs`).
 *
 * All public methods use primitive arrays and monotonic nanosecond timestamps (`System.nanoTime()`)
 * with zero per-frame allocations on the GL render thread.
 */
class AstvLatencyTracker(
    private val capacityPerCategory: Int = DEFAULT_CAPACITY,
    private val periodicIntervalNs: Long = 5_000_000_000L,
    private val onEventLog: ((String) -> Unit)? = null,
) {
    enum class LatencyCategory {
        WARM_HIT,
        EYE_COLD,
        HEAD_TURN,
        FAST_SPIN,
    }

    data class CategoryStats(
        val category: LatencyCategory,
        val count: Int,
        val firstP50Ms: Float,
        val firstP90Ms: Float,
        val firstP95Ms: Float,
        val firstP99Ms: Float,
        val firstMaxMs: Float,
        val sharpP50Ms: Float,
        val sharpP95Ms: Float,
        val avgSchedMs: Float,
        val avgFlushMs: Float,
        val avgDecMs: Float,
        val avgSyncMs: Float,
        val avgFadeMs: Float,
        val settleP50Ms: Float = -1f,
        val settleP95Ms: Float = -1f,
        val settleCount: Int = 0,
    )

    private class RingStats(val capacity: Int) {
        var totalCount: Long = 0L
        var size: Int = 0
        var cursor: Int = 0
        val firstMs = FloatArray(capacity)
        val sharpMs = FloatArray(capacity)
        val schedMs = FloatArray(capacity)
        val flushMs = FloatArray(capacity)
        val decMs = FloatArray(capacity)
        val syncMs = FloatArray(capacity)
        val fadeMs = FloatArray(capacity)
        val settleMs = FloatArray(capacity)

        fun record(
            first: Float,
            sharp: Float,
            sched: Float,
            flush: Float,
            dec: Float,
            sync: Float,
            fade: Float,
            settle: Float,
        ) {
            totalCount++
            val idx = cursor
            firstMs[idx] = first
            sharpMs[idx] = sharp
            schedMs[idx] = sched
            flushMs[idx] = flush
            decMs[idx] = dec
            syncMs[idx] = sync
            fadeMs[idx] = fade
            settleMs[idx] = settle
            cursor = (idx + 1) % capacity
            if (size < capacity) size++
        }

        fun clear() {
            totalCount = 0L
            size = 0
            cursor = 0
        }
    }

    private class PendingTransition(
        val tileId: String,
        var slotIndex: Int = -1,
        var swapGen: Long = -1L,
        var category: LatencyCategory = LatencyCategory.EYE_COLD,
        var wasGazed: Boolean = false,
        var headSpeedAtEntry: Float = 0f,
        var gazeSpeedAtEntry: Float = 0f,
        var tEnterNs: Long = 0L,
        var tSettleNs: Long = -1L,
        var tSchedNs: Long = -1L,
        var tFlushNs: Long = -1L,
        var tDecodeNs: Long = -1L,
        var tVisibleNs: Long = -1L,
        var completedSharp: Boolean = false,
    )

    private val lock = Any()
    private val rings = Array(LatencyCategory.entries.size) { RingStats(capacityPerCategory.coerceAtLeast(16)) }
    private val pendingByTile = HashMap<String, PendingTransition>(16)
    private val activeBySlot = ConcurrentHashMap<Int, PendingTransition>(8)
    private val warmHitCount = AtomicInteger(0)

    @Volatile
    private var currentGazeTileId: String? = null
    private var lastPeriodicSummaryNs: Long = 0L

    /**
     * Records a gaze core-tile sample. If the core tile changed onto a ready tile, logs a [WARM_HIT].
     * If it entered an unready tile (or one with an active prefetch still in flight), marks/updates
     * the pending cold-transition record.
     */
    fun onGazeCoreTile(
        tileId: String?,
        isReadyNow: Boolean,
        headSpeedDegPerSec: Float,
        gazeSpeedDegPerSec: Float,
        nowNs: Long,
    ) {
        if (tileId == null) {
            currentGazeTileId = null
            return
        }
        synchronized(lock) {
            val prevTile = currentGazeTileId
            if (tileId != prevTile) {
                currentGazeTileId = tileId
                if (isReadyNow) {
                    warmHitCount.incrementAndGet()
                    rings[LatencyCategory.WARM_HIT.ordinal].record(
                        first = 0f,
                        sharp = 0f,
                        sched = 0f,
                        flush = 0f,
                        dec = 0f,
                        sync = 0f,
                        fade = 0f,
                        settle = -1f,
                    )
                    pendingByTile.remove(tileId)
                    return
                }

                val cat = classifyMotion(headSpeedDegPerSec)
                val existingInFlight = findInFlightForTileLocked(tileId)
                if (existingInFlight != null) {
                    if (!existingInFlight.wasGazed) {
                        existingInFlight.wasGazed = true
                        existingInFlight.tEnterNs = nowNs
                        existingInFlight.category = cat
                        existingInFlight.headSpeedAtEntry = headSpeedDegPerSec
                        existingInFlight.gazeSpeedAtEntry = gazeSpeedDegPerSec
                        existingInFlight.tSettleNs = if (cat == LatencyCategory.FAST_SPIN && headSpeedDegPerSec < SPIN_SETTLE_DEG_PER_SEC) {
                            nowNs
                        } else {
                            -1L
                        }
                    }
                } else {
                    val p = PendingTransition(
                        tileId = tileId,
                        category = cat,
                        wasGazed = true,
                        headSpeedAtEntry = headSpeedDegPerSec,
                        gazeSpeedAtEntry = gazeSpeedDegPerSec,
                        tEnterNs = nowNs,
                        tSettleNs = -1L,
                    )
                    pendingByTile[tileId] = p
                }
            } else if (!isReadyNow) {
                // Same unready tile still under gaze: check if FAST_SPIN head motion settled
                val tr = pendingByTile[tileId] ?: findInFlightForTileLocked(tileId)
                if (tr != null &&
                    tr.category == LatencyCategory.FAST_SPIN &&
                    tr.tSettleNs < 0L &&
                    headSpeedDegPerSec < SPIN_SETTLE_DEG_PER_SEC
                ) {
                    tr.tSettleNs = nowNs
                }
            }
        }
    }

    /** Called by decoder engine when slot [slotIndex] commits a hot-swap to [tileId] at [swapGen]. */
    fun onSwapDispatched(
        slotIndex: Int,
        tileId: String,
        swapGen: Long,
        headSpeedDegPerSec: Float,
        gazeSpeedDegPerSec: Float,
        nowNs: Long,
    ) {
        synchronized(lock) {
            val fromPending = pendingByTile.remove(tileId)
            val tr = if (fromPending != null) {
                fromPending.slotIndex = slotIndex
                fromPending.swapGen = swapGen
                fromPending.tSchedNs = maxOf(nowNs, fromPending.tEnterNs)
                fromPending
            } else {
                // Speculative prefetch (not yet gazed at): track stages so partial prefetch hits work
                PendingTransition(
                    tileId = tileId,
                    slotIndex = slotIndex,
                    swapGen = swapGen,
                    category = classifyMotion(headSpeedDegPerSec),
                    wasGazed = false,
                    headSpeedAtEntry = headSpeedDegPerSec,
                    gazeSpeedAtEntry = gazeSpeedDegPerSec,
                    tEnterNs = nowNs,
                    tSchedNs = nowNs,
                )
            }
            activeBySlot[slotIndex] = tr
        }
    }

    /** Called when async `codec.flush()` + seek reset finishes on flush thread. */
    fun onFlushDone(slotIndex: Int, swapGen: Long, nowNs: Long) {
        synchronized(lock) {
            val tr = activeBySlot[slotIndex] ?: return
            if (tr.swapGen != swapGen) return
            tr.tFlushNs = maxOf(nowNs, tr.tSchedNs)
        }
    }

    /** Called when hardware codec releases the first frame of [swapGen] to SurfaceTexture. */
    fun onDecodeFirstRelease(slotIndex: Int, swapGen: Long, nowNs: Long) {
        synchronized(lock) {
            val tr = activeBySlot[slotIndex] ?: return
            if (tr.swapGen != swapGen) return
            if (tr.tFlushNs < 0L) tr.tFlushNs = maxOf(nowNs, tr.tSchedNs)
            tr.tDecodeNs = maxOf(nowNs, tr.tFlushNs)
        }
    }

    /** Called on OpenXR render thread when SurfaceTexture latches the first frame of [swapGen]. */
    fun onRenderFirstVisible(slotIndex: Int, swapGen: Long, nowNs: Long) {
        synchronized(lock) {
            val tr = activeBySlot[slotIndex] ?: return
            if (tr.swapGen != swapGen) return
            if (tr.tFlushNs < 0L) tr.tFlushNs = maxOf(tr.tSchedNs, tr.tEnterNs)
            if (tr.tDecodeNs < 0L) tr.tDecodeNs = maxOf(tr.tFlushNs, nowNs)
            tr.tVisibleNs = maxOf(nowNs, tr.tDecodeNs)
        }
    }

    /**
     * Called on OpenXR render thread when `fadeAlpha >= 0.99f` (or instant reveal) completes.
     * Commits metrics to the category ring buffer and emits [onEventLog] if the user gazed at it.
     */
    fun onRenderFullSharp(slotIndex: Int, swapGen: Long, nowNs: Long) {
        var eventLine: String? = null
        synchronized(lock) {
            val tr = activeBySlot[slotIndex] ?: return
            if (tr.swapGen != swapGen || tr.completedSharp) return
            tr.completedSharp = true
            activeBySlot.remove(slotIndex)
            if (!tr.wasGazed) return

            val t0 = tr.tEnterNs
            val t1 = maxOf(t0, tr.tSchedNs)
            val t2 = maxOf(t1, if (tr.tFlushNs >= 0L) tr.tFlushNs else t1)
            val t3 = maxOf(t2, if (tr.tDecodeNs >= 0L) tr.tDecodeNs else t2)
            val t4 = maxOf(t3, if (tr.tVisibleNs >= 0L) tr.tVisibleNs else nowNs)
            val t5 = maxOf(t4, nowNs)

            val sched = (t1 - t0) / 1_000_000f
            val flush = (t2 - t1) / 1_000_000f
            val dec = (t3 - t2) / 1_000_000f
            val sync = (t4 - t3) / 1_000_000f
            val fade = (t5 - t4) / 1_000_000f
            val first = (t4 - t0) / 1_000_000f
            val sharp = (t5 - t0) / 1_000_000f
            val settle = if (tr.category == LatencyCategory.FAST_SPIN && tr.tSettleNs >= 0L && t4 >= tr.tSettleNs) {
                (t4 - tr.tSettleNs) / 1_000_000f
            } else {
                -1f
            }

            rings[tr.category.ordinal].record(
                first = first,
                sharp = sharp,
                sched = sched,
                flush = flush,
                dec = dec,
                sync = sync,
                fade = fade,
                settle = settle,
            )

            if (onEventLog != null) {
                val settlePart = if (settle >= 0f) String.format(Locale.US, " settle=%.1f", settle) else ""
                eventLine = String.format(
                    Locale.US,
                    "ASTV_LAT_EVENT cat=%s tile=%s slot=%d headVel=%.0f gazeVel=%.0f " +
                        "e2eFirst=%.1f e2eSharp=%.1f sched=%.1f flush=%.1f dec=%.1f sync=%.1f fade=%.1f%s",
                    tr.category.name,
                    tr.tileId,
                    slotIndex,
                    tr.headSpeedAtEntry,
                    tr.gazeSpeedAtEntry,
                    first,
                    sharp,
                    sched,
                    flush,
                    dec,
                    sync,
                    fade,
                    settlePart,
                )
            }
        }
        if (eventLine != null) {
            onEventLog?.invoke(eventLine!!)
        }
    }

    /** Clears pending transitions during seeks or loop restarts so stale timestamps never pollute metrics. */
    fun resetPendingTransitions() {
        synchronized(lock) {
            pendingByTile.clear()
            activeBySlot.clear()
            currentGazeTileId = null
        }
    }

    fun maybeFormatPeriodicSummary(nowNs: Long): String? {
        synchronized(lock) {
            if (lastPeriodicSummaryNs == 0L) {
                lastPeriodicSummaryNs = nowNs
                return null
            }
            if (nowNs - lastPeriodicSummaryNs < periodicIntervalNs) return null
            lastPeriodicSummaryNs = nowNs

            val warm = rings[LatencyCategory.WARM_HIT.ordinal].totalCount
            val eye = rings[LatencyCategory.EYE_COLD.ordinal].totalCount
            val head = rings[LatencyCategory.HEAD_TURN.ordinal].totalCount
            val spin = rings[LatencyCategory.FAST_SPIN.ordinal].totalCount
            val totalTransitions = warm + eye + head + spin
            val warmPct = if (totalTransitions > 0L) (warm * 100f / totalTransitions) else 100f
            val headStats = computeStatsLocked(LatencyCategory.HEAD_TURN)
            val eyeStats = computeStatsLocked(LatencyCategory.EYE_COLD)
            return String.format(
                Locale.US,
                "ASTV_LAT_TICK warm=%d (%.1f%%) eyeCold=%d (p50=%.1f p95=%.1f) headTurn=%d (p50=%.1f p95=%.1f) fastSpin=%d",
                warm,
                warmPct,
                eye,
                eyeStats?.firstP50Ms ?: 0f,
                eyeStats?.firstP95Ms ?: 0f,
                head,
                headStats?.firstP50Ms ?: 0f,
                headStats?.firstP95Ms ?: 0f,
                spin,
            )
        }
    }

    fun getCategoryStats(category: LatencyCategory): CategoryStats? {
        synchronized(lock) {
            return computeStatsLocked(category)
        }
    }

    fun getWarmHitTotalCount(): Long = synchronized(lock) { rings[LatencyCategory.WARM_HIT.ordinal].totalCount }

    fun formatFinalSummaryLines(): List<String> {
        synchronized(lock) {
            val lines = ArrayList<String>(5)
            val warm = rings[LatencyCategory.WARM_HIT.ordinal].totalCount
            val eye = rings[LatencyCategory.EYE_COLD.ordinal].totalCount
            val head = rings[LatencyCategory.HEAD_TURN.ordinal].totalCount
            val spin = rings[LatencyCategory.FAST_SPIN.ordinal].totalCount
            val totalTransitions = warm + eye + head + spin
            val warmPct = if (totalTransitions > 0L) (warm * 100f / totalTransitions) else 100f
            lines += String.format(
                Locale.US,
                "ASTV_LAT_WARM_SUMMARY total_gaze_transitions=%d warm_hits=%d cold_swaps=%d warm_hit_pct=%.1f%%",
                totalTransitions,
                warm,
                eye + head + spin,
                warmPct,
            )
            for (cat in listOf(LatencyCategory.EYE_COLD, LatencyCategory.HEAD_TURN, LatencyCategory.FAST_SPIN)) {
                val st = computeStatsLocked(cat) ?: continue
                val settleSuffix = if (st.settleCount > 0) {
                    String.format(Locale.US, " settle_n=%d settle_p50=%.1f settle_p95=%.1f", st.settleCount, st.settleP50Ms, st.settleP95Ms)
                } else {
                    ""
                }
                lines += String.format(
                    Locale.US,
                    "ASTV_LAT_SUMMARY cat=%s n=%d first_p50=%.1f first_p90=%.1f first_p95=%.1f first_p99=%.1f first_max=%.1f " +
                        "sharp_p50=%.1f sharp_p95=%.1f avg_sched=%.1f avg_flush=%.1f avg_dec=%.1f avg_sync=%.1f avg_fade=%.1f%s",
                    st.category.name,
                    st.count,
                    st.firstP50Ms,
                    st.firstP90Ms,
                    st.firstP95Ms,
                    st.firstP99Ms,
                    st.firstMaxMs,
                    st.sharpP50Ms,
                    st.sharpP95Ms,
                    st.avgSchedMs,
                    st.avgFlushMs,
                    st.avgDecMs,
                    st.avgSyncMs,
                    st.avgFadeMs,
                    settleSuffix,
                )
            }
            return lines
        }
    }

    private fun findInFlightForTileLocked(tileId: String): PendingTransition? {
        for (tr in activeBySlot.values) {
            if (tr.tileId == tileId && !tr.completedSharp) return tr
        }
        return null
    }

    private fun computeStatsLocked(category: LatencyCategory): CategoryStats? {
        val ring = rings[category.ordinal]
        val n = ring.size
        if (n <= 0) return null

        val fSorted = ring.firstMs.copyOf(n)
        val sSorted = ring.sharpMs.copyOf(n)
        Arrays.sort(fSorted)
        Arrays.sort(sSorted)

        var sumSched = 0.0
        var sumFlush = 0.0
        var sumDec = 0.0
        var sumSync = 0.0
        var sumFade = 0.0
        val validSettle = FloatArray(n)
        var sCount = 0
        for (i in 0 until n) {
            sumSched += ring.schedMs[i]
            sumFlush += ring.flushMs[i]
            sumDec += ring.decMs[i]
            sumSync += ring.syncMs[i]
            sumFade += ring.fadeMs[i]
            if (ring.settleMs[i] >= 0f) {
                validSettle[sCount++] = ring.settleMs[i]
            }
        }
        var settleP50 = -1f
        var settleP95 = -1f
        if (sCount > 0) {
            val stArr = validSettle.copyOf(sCount)
            Arrays.sort(stArr)
            settleP50 = percentileSorted(stArr, 0.50f)
            settleP95 = percentileSorted(stArr, 0.95f)
        }

        return CategoryStats(
            category = category,
            count = n,
            firstP50Ms = percentileSorted(fSorted, 0.50f),
            firstP90Ms = percentileSorted(fSorted, 0.90f),
            firstP95Ms = percentileSorted(fSorted, 0.95f),
            firstP99Ms = percentileSorted(fSorted, 0.99f),
            firstMaxMs = fSorted[n - 1],
            sharpP50Ms = percentileSorted(sSorted, 0.50f),
            sharpP95Ms = percentileSorted(sSorted, 0.95f),
            avgSchedMs = (sumSched / n).toFloat(),
            avgFlushMs = (sumFlush / n).toFloat(),
            avgDecMs = (sumDec / n).toFloat(),
            avgSyncMs = (sumSync / n).toFloat(),
            avgFadeMs = (sumFade / n).toFloat(),
            settleP50Ms = settleP50,
            settleP95Ms = settleP95,
            settleCount = sCount,
        )
    }

    companion object {
        const val DEFAULT_CAPACITY = 2048
        const val HEAD_TURN_MIN_DEG_PER_SEC = 45.0f
        const val FAST_SPIN_MIN_DEG_PER_SEC = 180.0f
        const val SPIN_SETTLE_DEG_PER_SEC = 60.0f

        fun classifyMotion(headSpeedDegPerSec: Float): LatencyCategory = when {
            headSpeedDegPerSec > FAST_SPIN_MIN_DEG_PER_SEC -> LatencyCategory.FAST_SPIN
            headSpeedDegPerSec >= HEAD_TURN_MIN_DEG_PER_SEC -> LatencyCategory.HEAD_TURN
            else -> LatencyCategory.EYE_COLD
        }

        internal fun percentileSorted(sorted: FloatArray, q: Float): Float {
            if (sorted.isEmpty()) return 0f
            val clamped = q.coerceIn(0f, 1f)
            val pos = clamped * (sorted.size - 1)
            val lo = pos.toInt()
            val hi = (lo + 1).coerceAtMost(sorted.size - 1)
            val frac = pos - lo
            return sorted[lo] * (1f - frac) + sorted[hi] * frac
        }
    }
}
