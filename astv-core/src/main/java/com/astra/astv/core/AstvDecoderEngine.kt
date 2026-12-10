package com.astra.astv.core

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.PlaybackParams
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Pure Android hardware MediaCodec + AudioTrack ASTV decoder engine decoupled from Spatial SDK.
 *
 * - Drives 1 Base HEVC Surface + up to 6 Tile HEVC Surfaces locked to 1 AudioTrack/monotonic master clock.
 * - Keeps surviving tiles sticky across async `AstvCodecFlush` hot-swaps (22ms peripheral pacing).
 * - Exposes a zero-allocation `fillNativeRenderState(...)` snapshot for 90Hz C++ OpenXR single-pass shaders.
 */
class AstvDecoderEngine(
    private val stream: AstvRandomAccessStream,
    private val header: AstvCoreHeader,
    private val baseSurface: Surface,
    private val tileSurfaces: List<Surface>,
    startPositionMs: Long = 0L,
    initialLoopEnabled: Boolean = true,
    initialVolume: Float = 1.0f,
    initialSpeed: Float = 1.0f,
    private val onFirstBaseFrame: () -> Unit = {},
    private val onEnded: () -> Unit = {},
    private val onError: (String) -> Unit = {},
    private val tileAvailableSeqProvider: (Int) -> Long = { Long.MAX_VALUE / 2 },
) {
    data class RenderTileMeta(
        val valid: Boolean = false,
        val trackId: Int = -1,
        val cubeFace: Int = -1,
        val slotGen: Long = 0L,
        val lonMinRad: Float = 0f,
        val lonSpanRad: Float = 0.5f,
        val latMinRad: Float = 0f,
        val latSpanRad: Float = 0.5f,
        val midLonMinRad: Float = 0f,
        val midLonSpanRad: Float = 0.5f,
        val midLatMinRad: Float = 0f,
        val midLatSpanRad: Float = 0.5f,
        val featherL: Float = 0f,
        val featherR: Float = 0f,
        val featherT: Float = 0f,
        val featherB: Float = 0f,
        val gridCode: Int = 0,
        val fadeStartMs: Long = 0L,
        val fadeDurMs: Long = CENTER_FADE_IN_MS,
        val instantOnFirst: Boolean = true,
        val maxDriftMs: Long = 0L,
    )

    private class VideoSlotState(
        val isBase: Boolean,
        val slotIndex: Int,
    ) {
        var codec: MediaCodec? = null
        @Volatile var trackId: Int = -1
        @Volatile var tileId: String? = null
        var feedGopIdx: Int = 0
        var feedFrameIdx: Int = 0
        var needsCsd: Boolean = true
        var pendingOutIdx: Int = -1
        var pendingOutPtsUs: Long = -1L
        var lastRenderedPtsUs: Long = -1L
        @Volatile var lastReleasedRenderSeq: Long = -1L
        @Volatile var swapGen: Long = 0L
        @Volatile var releasedFirstFrameGen: Long = -1L
        @Volatile var firstFrameRendered: Boolean = false
        @Volatile var firstFrameMinSeq: Long = Long.MAX_VALUE
        @Volatile var latchedSwapGen: Long = -1L
        @Volatile var sharpReportedGen: Long = -1L
        @Volatile var fadePromotedGen: Long = -1L
        @Volatile var latchedWallMs: Long = 0L
        @Volatile var lastSwapMs: Long = 0L
        @Volatile var seekTargetPtsUs: Long = -1L
        var lastDriftMs: Long = 0L
        @Volatile var swapStartMs: Long = 0L
        @Volatile var swapDecodeMs: Long = 0L
        @Volatile var meta: RenderTileMeta = RenderTileMeta()

        val codecLock = Any()
        val flushing = AtomicBoolean(false)
        val flushToken = AtomicLong(0L)
        @Volatile var pendingAsyncConfig: AsyncSlotSwapConfig? = null
    }

    private data class AsyncSlotSwapConfig(
        val trackId: Int,
        val tileId: String,
        val targetGop: Int,
        val targetPts: Long,
        val swapGen: Long,
    )

    private val running = AtomicBoolean(false)
    private val activeSlotCount = header.maxActiveSlots.coerceIn(1, minOf(AstvCoreHeader.MAX_TILE_SLOTS, tileSurfaces.size))
    private val baseSlot = VideoSlotState(isBase = true, slotIndex = -1)
    private val tileSlots = Array(activeSlotCount) { i -> VideoSlotState(isBase = false, slotIndex = i) }

    // GOP cache: gopIdx -> (trackId -> frames)
    private val gopCache = ConcurrentHashMap<Int, ConcurrentHashMap<Int, List<AstvCoreFrame>>>()
    private val readerWakeLock = Object()
    private var readerThread: Thread? = null
    private var engineThread: Thread? = null
    private val flushPool = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "AstvXrCodecFlush").apply { isDaemon = true }
    }

    @Volatile private var currentActiveGopIdx = 0
    @Volatile private var desiredPlaying = true
    @Volatile private var loopEnabled = initialLoopEnabled
    @Volatile private var desiredVolume = initialVolume.coerceIn(0f, 1f)
    @Volatile private var desiredSpeed = initialSpeed.coerceIn(0.25f, 3.0f)
    @Volatile private var gazeYawDeg = 0f
    @Volatile private var gazePitchDeg = 0f
    @Volatile private var headYawDeg = 0f
    @Volatile private var headPitchDeg = 0f
    @Volatile private var eyeTracked = false
    @Volatile private var currentGazeCoreTileId: String? = null
    @Volatile private var lastGazeUpdateMs = 0L
    @Volatile private var yawVelDegPerSec = 0f
    @Volatile private var pitchVelDegPerSec = 0f
    @Volatile private var headYawVelDegPerSec = 0f
    @Volatile private var headPitchVelDegPerSec = 0f

    private val latencyTracker = AstvLatencyTracker(
        onEventLog = { line -> Log.i("AstvLatency", line) },
    )
    private val latencySummaryLogged = AtomicBoolean(false)

    private fun maxSeekablePtsUs(): Long {
        val frameDurUs = (1_000_000L * header.fpsDen) / header.fpsNum.coerceAtLeast(1)
        return (header.durationUs - frameDurUs).coerceAtLeast(0L)
    }

    private val pendingSeekPtsUs = AtomicLong(
        if (startPositionMs > 0L && header.durationUs > 0L) (startPositionMs * 1000L).coerceIn(0L, maxSeekablePtsUs()) else -1L
    )
    private val currentMasterPtsUs = AtomicLong(
        if (startPositionMs > 0L) (startPositionMs * 1000L).coerceAtLeast(0L) else 0L
    )
    private val hotSwapCount = AtomicInteger(0)
    private val lastHotSwapMs = AtomicLong(0L)
    private val audioLoopCount = AtomicInteger(0)
    private val baseRenderedFrames = AtomicLong(0L)
    private val baseFirstFrameNotified = AtomicBoolean(false)
    private val baseSteadyDropCount = AtomicLong(0L)
    private val tileSteadyDropCount = AtomicLong(0L)
    private val renderFrameSeq = AtomicLong(0L)

    // Audio
    private var audioCodec: MediaCodec? = null
    private var audioTrack: AudioTrack? = null
    private var audioFeedGopIdx = 0
    private var audioFeedFrameIdx = 0
    private var audioSampleRate = header.audio.sampleRate.coerceAtLeast(8000)
    private var audioStartPtsUs = 0L
    private var audioStartPtsAnchored = false
    private var audioSeekSkipBeforePtsUs = -1L
    private var audioClockAnchored = false
    private var audioFramesWritten = 0L
    private var lastAudioHead = 0L
    private var audioHeadOrigin = 0L
    private var lastAudioHeadAdvanceMs = 0L
    private var audioTrackPaused = true
    private var pendingPcmBytes: ByteArray? = null
    private var pendingPcmOffset = 0
    private var pendingPcmRemaining = 0

    // Snapshot array exposed to C++ (thread-safe double-buffered reference)
    @Volatile
    private var publishedTileMetas: Array<RenderTileMeta> = Array(activeSlotCount) { RenderTileMeta() }
    @Volatile
    private var baseReady = false

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val startUs = currentMasterPtsUs.get().coerceIn(0L, (header.durationUs - 1L).coerceAtLeast(0L))
        currentActiveGopIdx = header.findGopForPts(startUs)

        val initSchedule = AstvCoreTileScheduler.selectActiveTiles(
            header = header,
            gazeYawDeg = gazeYawDeg,
            gazePitchDeg = gazePitchDeg,
            yawVelDegPerSec = 0f,
            pitchVelDegPerSec = 0f,
            previousSlotTileIds = List(activeSlotCount) { null },
            slotCount = activeSlotCount,
        )
        for (i in 0 until activeSlotCount) {
            tileSlots[i].tileId = initSchedule.slotTileIds[i]
            tileSlots[i].trackId = initSchedule.slotTrackIds[i] ?: -1
            tileSlots[i].meta = buildSlotMeta(tileSlots[i], instant = true)
        }
        publishSlotMetas()

        readerThread = Thread({ runReaderLoop() }, "AstvXrReader").apply { isDaemon = true; start() }
        engineThread = Thread({ runEngineLoop(startUs) }, "AstvXrEngine").apply { isDaemon = true; start() }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        emitLatencySummaryOnce()
        synchronized(readerWakeLock) { readerWakeLock.notifyAll() }
        runCatching { readerThread?.join(1_500L) }
        runCatching { engineThread?.join(1_500L) }
        readerThread = null
        engineThread = null
        flushPool.shutdownNow()
        gopCache.clear()
    }

    fun getLatencySummaryLines(): List<String> = latencyTracker.formatFinalSummaryLines()

    private fun emitLatencySummaryOnce() {
        if (latencySummaryLogged.compareAndSet(false, true)) {
            for (line in latencyTracker.formatFinalSummaryLines()) {
                Log.i("AstvLatency", line)
            }
        }
    }

    fun setPaused(paused: Boolean) {
        desiredPlaying = !paused
    }

    fun togglePause(): Boolean {
        val nextPaused = desiredPlaying
        desiredPlaying = !nextPaused
        return nextPaused
    }

    fun isPaused(): Boolean = !desiredPlaying
    fun isLooping(): Boolean = loopEnabled
    fun setLooping(enabled: Boolean) { loopEnabled = enabled }
    fun getPositionMs(): Long = currentMasterPtsUs.get() / 1000L
    fun getDurationMs(): Long = header.durationUs / 1000L
    fun getHotSwapCount(): Int = hotSwapCount.get()
    fun getLastHotSwapMs(): Long = lastHotSwapMs.get()
    fun getAudioLoopCount(): Int = audioLoopCount.get()
    fun getBaseRenderedFrames(): Long = baseRenderedFrames.get()
    fun isBaseReady(): Boolean = baseReady
    fun getBaseSteadyDropCount(): Long = baseSteadyDropCount.get()
    fun getTileSteadyDropCount(): Long = tileSteadyDropCount.get()
    fun getBaseLastRenderedPtsUs(): Long = baseSlot.lastRenderedPtsUs
    fun getSlotLastRenderedPtsUs(slotIndex: Int): Long = tileSlots.getOrNull(slotIndex)?.lastRenderedPtsUs ?: -1L
    fun onRenderFrameConsumed() {
        renderFrameSeq.incrementAndGet()
        engineThread?.let { LockSupport.unpark(it) }
    }
    fun getCurrentGazeCoreSlotIndex(): Int {
        val coreId = currentGazeCoreTileId ?: return -1
        for (i in 0 until activeSlotCount) {
            if (tileSlots[i].tileId == coreId) return i
        }
        return -1
    }

    fun setVolume(vol: Float) {
        val clamped = vol.coerceIn(0f, 1f)
        desiredVolume = clamped
        runCatching { audioTrack?.setVolume(clamped) }
    }

    fun getVolume(): Float = desiredVolume

    fun seekToMs(positionMs: Long) {
        val target = (positionMs * 1000L).coerceIn(0L, maxSeekablePtsUs())
        pendingSeekPtsUs.set(target)
    }

    fun seekRelativeMs(deltaMs: Long) {
        val curMs = currentMasterPtsUs.get() / 1000L
        seekToMs(curMs + deltaMs)
    }

    fun updateGaze(
        gazeYawDeg: Float,
        gazePitchDeg: Float,
        headYawDeg: Float,
        headPitchDeg: Float,
        eyeTracked: Boolean,
    ) {
        val nowMs = SystemClock.elapsedRealtime()
        val nowNs = System.nanoTime()
        val dtSec = ((nowMs - lastGazeUpdateMs).coerceIn(4L, 120L)).toFloat() / 1000f
        if (lastGazeUpdateMs > 0L) {
            val dYaw = AstvCoreTileScheduler.wrapLon180(gazeYawDeg - this.gazeYawDeg)
            val dPitch = gazePitchDeg - this.gazePitchDeg
            yawVelDegPerSec = (yawVelDegPerSec * 0.5f + (dYaw / dtSec) * 0.5f).coerceIn(-900f, 900f)
            pitchVelDegPerSec = (pitchVelDegPerSec * 0.5f + (dPitch / dtSec) * 0.5f).coerceIn(-900f, 900f)

            val dHeadYaw = AstvCoreTileScheduler.wrapLon180(headYawDeg - this.headYawDeg)
            val dHeadPitch = headPitchDeg - this.headPitchDeg
            headYawVelDegPerSec = (headYawVelDegPerSec * 0.65f + (dHeadYaw / dtSec) * 0.35f).coerceIn(-720f, 720f)
            headPitchVelDegPerSec = (headPitchVelDegPerSec * 0.65f + (dHeadPitch / dtSec) * 0.35f).coerceIn(-720f, 720f)
        }
        lastGazeUpdateMs = nowMs
        this.gazeYawDeg = gazeYawDeg
        this.gazePitchDeg = gazePitchDeg
        this.headYawDeg = headYawDeg
        this.headPitchDeg = headPitchDeg
        this.eyeTracked = eyeTracked

        if (baseReady && running.get()) {
            val coreTileId = AstvCoreTileScheduler.findCoreTileId(header, gazeYawDeg, gazePitchDeg)
            currentGazeCoreTileId = coreTileId
            var isReadyNow = false
            if (coreTileId != null) {
                for (i in 0 until activeSlotCount) {
                    val slot = tileSlots[i]
                    if (slot.tileId == coreTileId &&
                        !slot.flushing.get() &&
                        slot.firstFrameRendered &&
                        slot.latchedSwapGen == slot.swapGen
                    ) {
                        isReadyNow = true
                        break
                    }
                }
            }
            val headSpeed = hypot(headYawVelDegPerSec.toDouble(), headPitchVelDegPerSec.toDouble()).toFloat()
            val gazeSpeed = hypot(yawVelDegPerSec.toDouble(), pitchVelDegPerSec.toDouble()).toFloat()
            latencyTracker.onGazeCoreTile(coreTileId, isReadyNow, headSpeed, gazeSpeed, nowNs)
        }
    }

    /**
     * Populates dense native arrays for zero-GC C++ rendering on the OpenXR GL thread.
     *
     * [outInts] size >= 4 + 6 * 4 = 28:
     *   [0] baseReady (0/1), [1] activeSlotCount, [2] eyeTracked (0/1), [3] paused (0/1)
     *   Per slot i (0..5) at offset 4 + i*4:
     *     [0] valid (0/1), [1] cubeFace (-1 or 0..5), [2] gridCode, [3] hasValidFrame (0/1)
     *
     * [outFloats] size >= 4 + 6 * 14 = 88:
     *   [0] gazeYawDeg, [1] gazePitchDeg, [2] headYawDeg, [3] headPitchDeg
     *   Per slot i (0..5) at offset 4 + i*14:
     *     [0..3] lonMinRad, lonSpanRad, latMinRad, latSpanRad
     *     [4..7] midLonMinRad, midLonSpanRad, midLatMinRad, midLatSpanRad
     *     [8..11] featherL, featherR, featherT, featherB (normalized UV 0..1)
     *     [12] fadeAlpha (0..1)
     *     [13] reserved (0f)
     */
    fun fillNativeRenderState(
        outInts: IntArray,
        outFloats: FloatArray,
        consumedSurfaceSeqs: LongArray? = null,
    ) {
        val metas = publishedTileMetas
        val nowMs = SystemClock.elapsedRealtime()
        val gazeCore = currentGazeCoreTileId
        outInts[0] = if (baseReady) 1 else 0
        outInts[1] = activeSlotCount
        outInts[2] = if (eyeTracked) 1 else 0
        outInts[3] = if (!desiredPlaying) 1 else 0

        outFloats[0] = gazeYawDeg
        outFloats[1] = gazePitchDeg
        outFloats[2] = headYawDeg
        outFloats[3] = headPitchDeg

        for (i in 0 until AstvCoreHeader.MAX_TILE_SLOTS) {
            val ib = 4 + i * 4
            val fb = 4 + i * 14
            if (i >= metas.size) {
                outInts[ib] = 0
                outInts[ib + 1] = -1
                outInts[ib + 2] = 0
                outInts[ib + 3] = 0
                outFloats[fb + 12] = 0f
                continue
            }
            val m = metas[i]
            val slot = tileSlots[i]
            val releasedForGen = m.valid &&
                slot.swapGen == m.slotGen &&
                slot.releasedFirstFrameGen == m.slotGen
            val latchedNow = if (!releasedForGen) {
                false
            } else if (consumedSurfaceSeqs != null && (i + 1) < consumedSurfaceSeqs.size) {
                consumedSurfaceSeqs[i + 1] >= slot.firstFrameMinSeq
            } else {
                slot.firstFrameRendered
            }
            if (latchedNow && slot.latchedSwapGen != m.slotGen) {
                slot.latchedSwapGen = m.slotGen
                slot.latchedWallMs = nowMs
                latencyTracker.onRenderFirstVisible(i, m.slotGen, System.nanoTime())
            }
            val slotReady = latchedNow && slot.latchedSwapGen == m.slotGen
            outInts[ib] = if (slotReady) 1 else 0
            outInts[ib + 1] = m.cubeFace
            outInts[ib + 2] = m.gridCode
            outInts[ib + 3] = if (slotReady) 1 else 0

            outFloats[fb + 0] = m.lonMinRad
            outFloats[fb + 1] = m.lonSpanRad
            outFloats[fb + 2] = m.latMinRad
            outFloats[fb + 3] = m.latSpanRad
            outFloats[fb + 4] = m.midLonMinRad
            outFloats[fb + 5] = m.midLonSpanRad
            outFloats[fb + 6] = m.midLatMinRad
            outFloats[fb + 7] = m.midLatSpanRad
            outFloats[fb + 8] = m.featherL
            outFloats[fb + 9] = m.featherR
            outFloats[fb + 10] = m.featherT
            outFloats[fb + 11] = m.featherB
            if (m.valid &&
                slot.swapGen == m.slotGen &&
                gazeCore != null &&
                slot.tileId == gazeCore &&
                slot.fadePromotedGen != m.slotGen
            ) {
                slot.fadePromotedGen = m.slotGen
            }
            val alpha = if (!slotReady) {
                0f
            } else {
                computeTileFadeAlpha(
                    elapsedMs = (nowMs - slot.latchedWallMs).coerceAtLeast(0L),
                    baseFadeDurMs = m.fadeDurMs,
                    instantOnFirst = m.instantOnFirst,
                    promotedToCenter = (slot.fadePromotedGen == m.slotGen),
                )
            }
            if (slotReady && alpha >= 0.99f && slot.sharpReportedGen != m.slotGen) {
                slot.sharpReportedGen = m.slotGen
                latencyTracker.onRenderFullSharp(i, m.slotGen, System.nanoTime())
            }
            outFloats[fb + 12] = alpha
            outFloats[fb + 13] = 0f
        }
    }

    private fun runReaderLoop() {
        try {
            while (running.get()) {
                val activeGop = currentActiveGopIdx.coerceIn(0, header.gopCount - 1)
                val requestedTracks = HashSet<Int>(10).apply {
                    if (header.hasAudio) add(AstvCoreHeader.TRACK_AUDIO)
                    add(AstvCoreHeader.TRACK_BASE_VIDEO)
                    for (i in 0 until activeSlotCount) {
                        val tid = tileSlots[i].trackId
                        if (tid >= 2) add(tid)
                    }
                    // Also warm immediate neighboring + head look-ahead tiles to keep hot-swap I/O under 10ms
                    val plan = AstvCoreTileScheduler.selectActiveTiles(
                        header = header,
                        gazeYawDeg = gazeYawDeg,
                        gazePitchDeg = gazePitchDeg,
                        yawVelDegPerSec = yawVelDegPerSec,
                        pitchVelDegPerSec = pitchVelDegPerSec,
                        previousSlotTileIds = tileSlots.map { it.tileId },
                        slotCount = minOf(header.tiles.size, activeSlotCount + 2),
                        headYawDeg = headYawDeg,
                        headPitchDeg = headPitchDeg,
                        headYawVelDegPerSec = headYawVelDegPerSec,
                        headPitchVelDegPerSec = headPitchVelDegPerSec,
                    )
                    for (tid in plan.slotTrackIds) {
                        if (tid != null && tid >= 2) add(tid)
                    }
                }

                // Determine 3-GOP sliding window (+ GOP 0 when looping)
                val desiredGops = ArrayList<Int>(4)
                for (d in 0..2) {
                    val g = activeGop + d
                    if (g < header.gopCount) desiredGops += g
                    else if (loopEnabled) desiredGops += (g % header.gopCount)
                }

                var didWork = false
                for (gIdx in desiredGops) {
                    if (!running.get()) break
                    val gMap = gopCache.computeIfAbsent(gIdx) { ConcurrentHashMap() }
                    val missing = requestedTracks.filter { !gMap.containsKey(it) }
                    if (missing.isNotEmpty()) {
                        val readMap = header.readCoalescedGopTracks(stream, gIdx, missing)
                        for ((tid, frames) in readMap) {
                            gMap[tid] = frames
                        }
                        didWork = true
                        break // Re-check active GOP / gaze immediately after each I/O batch
                    }
                }

                // Prune old GOPs outside sliding window
                if (gopCache.size > 10) {
                    val keepSet = desiredGops.toHashSet()
                    val iter = gopCache.keys.iterator()
                    while (iter.hasNext()) {
                        val k = iter.next()
                        if (k !in keepSet && k != activeGop) {
                            iter.remove()
                        }
                    }
                }

                if (!didWork) {
                    synchronized(readerWakeLock) {
                        readerWakeLock.wait(25L)
                    }
                }
            }
        } catch (t: Throwable) {
            if (running.get()) {
                Log.e(TAG, "Reader loop error: ${t.message}", t)
                onError("ASTV读取失败: ${t.message}")
            }
        }
    }

    private fun runEngineLoop(initialStartUs: Long) {
        val bufInfo = MediaCodec.BufferInfo()
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
        try {
            initCodecs()

            // Wait briefly for initial GOP chunks
            val initGop = header.findGopForPts(initialStartUs)
            val initWaitDeadline = SystemClock.elapsedRealtime() + 4_000L
            while (running.get() && SystemClock.elapsedRealtime() < initWaitDeadline) {
                val gm = gopCache[initGop]
                if (gm != null && gm.containsKey(AstvCoreHeader.TRACK_BASE_VIDEO)) break
                Thread.sleep(10L)
            }

            resetAllSlotsForGop(initGop, initialStartUs, flushCodecs = false)
            primeSlotsToTargetPts(initialStartUs, bufInfo, maxWaitMs = 600L)

            var masterPtsUs = initialStartUs
            currentMasterPtsUs.set(masterPtsUs)
            var lastWallNs = SystemClock.elapsedRealtimeNanos()
            var lastGazeCheckMs = 0L
            var lastPeripheralSwapMs = 0L
            var wasPlaying = false
            val frameDurUs = (1_000_000L * header.fpsDen) / header.fpsNum.coerceAtLeast(1)
            val releaseThresholdBiasUs = (frameDurUs / 3L).coerceIn(2_500L, 5_500L)

            while (running.get()) {
                val nowMs = SystemClock.elapsedRealtime()
                val nowNs = SystemClock.elapsedRealtimeNanos()

                // 1. Apply Seek Requests
                val seekReq = pendingSeekPtsUs.getAndSet(-1L)
                if (seekReq >= 0L) {
                    val targetPts = seekReq.coerceIn(0L, maxSeekablePtsUs())
                    val targetGop = header.findGopForPts(targetPts)
                    currentActiveGopIdx = targetGop
                    synchronized(readerWakeLock) { readerWakeLock.notifyAll() }
                    resetAllSlotsForGop(targetGop, targetPts, flushCodecs = true)
                    val waitEnd = SystemClock.elapsedRealtime() + 1_500L
                    while (running.get() && SystemClock.elapsedRealtime() < waitEnd) {
                        if (gopCache[targetGop]?.containsKey(AstvCoreHeader.TRACK_BASE_VIDEO) == true) break
                        Thread.sleep(8L)
                    }
                    primeSlotsToTargetPts(targetPts, bufInfo, maxWaitMs = 450L)
                    masterPtsUs = targetPts
                    currentMasterPtsUs.set(masterPtsUs)
                    lastWallNs = SystemClock.elapsedRealtimeNanos()
                    continue
                }

                // 2. Advance Master Clock
                val playingNow = desiredPlaying
                if (playingNow) {
                    if (!wasPlaying) {
                        wasPlaying = true
                        lastWallNs = nowNs
                    }
                    if (header.hasAudio && audioTrackPaused) {
                        val at = audioTrack
                        if (at != null && at.state == AudioTrack.STATE_INITIALIZED) {
                            runCatching { at.play() }
                            audioTrackPaused = false
                        }
                    }
                    val dtUs = ((nowNs - lastWallNs).coerceIn(0L, 100_000_000L) / 1000L * desiredSpeed).toLong()
                    lastWallNs = nowNs

                    val at = audioTrack
                    if (header.hasAudio && at != null && abs(desiredSpeed - 1.0f) < 0.005f && audioFramesWritten > 0L) {
                        val rawHead = at.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                        val step = stepAudioPlaybackHead(rawHead, lastAudioHead, audioHeadOrigin)
                        audioHeadOrigin = step.headOrigin
                        if (step.advanced) {
                            lastAudioHead = step.lastHead
                            lastAudioHeadAdvanceMs = nowMs
                            val audioPts = audioStartPtsUs + (step.playedFrames * 1_000_000L) / audioSampleRate.toLong()
                            if (!audioClockAnchored) {
                                audioClockAnchored = true
                                masterPtsUs = audioPts
                            } else {
                                masterPtsUs = stepAudioClockPll(masterPtsUs, dtUs, audioPts)
                            }
                        } else if (audioClockAnchored && (nowMs - lastAudioHeadAdvanceMs) < 120L) {
                            masterPtsUs += dtUs
                        } else {
                            audioClockAnchored = false
                            masterPtsUs += dtUs
                        }
                    } else {
                        masterPtsUs += dtUs
                    }

                    // Loop Wrap-Around
                    if (masterPtsUs >= header.durationUs) {
                        if (loopEnabled) {
                            audioLoopCount.incrementAndGet()
                            Log.i(TAG, "ASTV loop wrap #${audioLoopCount.get()} -> GOP 0 (hasAudio=${header.hasAudio})")
                            masterPtsUs = 0L
                            currentActiveGopIdx = 0
                            synchronized(readerWakeLock) { readerWakeLock.notifyAll() }
                            resetAllSlotsForGop(0, 0L, flushCodecs = true)
                            primeSlotsToTargetPts(0L, bufInfo, maxWaitMs = 250L)
                            currentMasterPtsUs.set(0L)
                            lastWallNs = SystemClock.elapsedRealtimeNanos()
                            continue
                        } else {
                            masterPtsUs = header.durationUs
                            desiredPlaying = false
                            onEnded()
                        }
                    }
                } else {
                    if (wasPlaying) {
                        wasPlaying = false
                        if (!audioTrackPaused) {
                            runCatching { audioTrack?.pause() }
                            audioTrackPaused = true
                        }
                    }
                    lastWallNs = nowNs
                }

                currentMasterPtsUs.set(masterPtsUs)
                val newGop = header.findGopForPts(masterPtsUs)
                if (newGop != currentActiveGopIdx) {
                    currentActiveGopIdx = newGop
                    synchronized(readerWakeLock) { readerWakeLock.notifyAll() }
                }

                // 3. Gaze & Head-Predictive Hot-Swap Tile Scheduling (~83 Hz)
                if ((nowMs - lastGazeCheckMs) >= 12L) {
                    lastGazeCheckMs = nowMs
                    latencyTracker.maybeFormatPeriodicSummary(System.nanoTime())?.let {
                        Log.i("AstvLatency", it)
                    }
                    val prevIds = tileSlots.map { it.tileId }
                    val blockedMask = BooleanArray(activeSlotCount) { i ->
                        val s = tileSlots[i]
                        s.flushing.get() || (nowMs - s.lastSwapMs) < 65L
                    }
                    val plan = AstvCoreTileScheduler.selectActiveTiles(
                        header = header,
                        gazeYawDeg = gazeYawDeg,
                        gazePitchDeg = gazePitchDeg,
                        yawVelDegPerSec = yawVelDegPerSec,
                        pitchVelDegPerSec = pitchVelDegPerSec,
                        previousSlotTileIds = prevIds,
                        slotCount = activeSlotCount,
                        headYawDeg = headYawDeg,
                        headPitchDeg = headPitchDeg,
                        headYawVelDegPerSec = headYawVelDegPerSec,
                        headPitchVelDegPerSec = headPitchVelDegPerSec,
                        slotCooldownBlocked = blockedMask,
                    )
                    if (plan.changedSlots.isNotEmpty()) {
                        val gazeDir = AstvCoreTileScheduler.gazeDirection(gazeYawDeg, gazePitchDeg)
                        val prioritized = plan.changedSlots.sortedBy { idx ->
                            val tidStr = plan.slotTileIds[idx] ?: return@sortedBy 999f
                            val spec = header.tileById[tidStr]?.spec ?: return@sortedBy 999f
                            AstvCoreTileScheduler.angularDistanceDeg(
                                AstvCoreTileScheduler.tileCenterDirection(spec),
                                gazeDir,
                            )
                        }
                        val targetGop = header.findGopForPts(masterPtsUs)
                        val headSpeedDegPerSec = hypot(headYawVelDegPerSec.toDouble(), headPitchVelDegPerSec.toDouble()).toFloat()
                        val gazeSpeedDegPerSec = hypot(yawVelDegPerSec.toDouble(), pitchVelDegPerSec.toDouble()).toFloat()
                        val highSpeedSpin = headSpeedDegPerSec > 180f
                        var inFlightFlushes = tileSlots.count { it.flushing.get() }
                        val pausedAnchorPtsUs = if (!playingNow) {
                            val rawAnchor = if (baseSlot.lastRenderedPtsUs >= 0L) baseSlot.lastRenderedPtsUs else masterPtsUs
                            rawAnchor.coerceIn(0L, maxSeekablePtsUs())
                        } else {
                            -1L
                        }
                        for (idx in prioritized) {
                            val newTileId = plan.slotTileIds[idx]
                            val newTrackId = plan.slotTrackIds[idx] ?: -1
                            val slot = tileSlots[idx]
                            if (newTileId == null || newTrackId < 2) continue
                            if (slot.flushing.get() || inFlightFlushes >= 4) continue
                            val tileInfo = header.tileById[newTileId]
                            val angDeg = if (tileInfo != null) {
                                AstvCoreTileScheduler.angularDistanceDeg(
                                    AstvCoreTileScheduler.tileCenterDirection(tileInfo.spec),
                                    gazeDir,
                                )
                            } else 0f
                            val isUrgent = angDeg < 26f
                            if (highSpeedSpin && !isUrgent) {
                                continue
                            }
                            val urgentCooldownMs = if (highSpeedSpin) 120L else 65L
                            if (isUrgent && (nowMs - slot.lastSwapMs) < urgentCooldownMs) {
                                continue
                            }
                            if (!isUrgent && ((nowMs - lastPeripheralSwapMs) < 15L || (nowMs - slot.lastSwapMs) < 90L)) {
                                continue
                            }
                            if (!isUrgent) {
                                lastPeripheralSwapMs = nowMs
                            }
                            slot.tileId = newTileId
                            slot.trackId = newTrackId
                            slot.swapGen++
                            slot.swapStartMs = nowMs
                            slot.lastSwapMs = nowMs
                            slot.firstFrameRendered = false
                            slot.releasedFirstFrameGen = -1L
                            slot.firstFrameMinSeq = Long.MAX_VALUE
                            slot.latchedSwapGen = -1L
                            slot.sharpReportedGen = -1L
                            slot.meta = buildSlotMeta(slot, instant = false, urgent = isUrgent)
                            publishSlotMetas()
                            latencyTracker.onSwapDispatched(
                                slotIndex = idx,
                                tileId = newTileId,
                                swapGen = slot.swapGen,
                                headSpeedDegPerSec = headSpeedDegPerSec,
                                gazeSpeedDegPerSec = gazeSpeedDegPerSec,
                                nowNs = System.nanoTime(),
                            )
                            inFlightFlushes++
                            launchAsyncSlotFlush(slot, newTrackId, newTileId, pausedAnchorPtsUs)
                            synchronized(readerWakeLock) { readerWakeLock.notifyAll() }
                        }
                    }
                }

                // 4. Complete finished async flushes & decode inputs/outputs
                for (i in 0 until activeSlotCount) {
                    val slot = tileSlots[i]
                    val doneCfg = slot.pendingAsyncConfig
                    if (doneCfg != null && !slot.flushing.get()) {
                        slot.pendingAsyncConfig = null
                        slot.swapDecodeMs = 0L
                    }
                }

                if (playingNow) {
                    pumpAudio(bufInfo, loopEnabled)
                    pumpVideoSlotInput(baseSlot, loopEnabled)
                    for (i in 0 until activeSlotCount) {
                        pumpVideoSlotInput(tileSlots[i], loopEnabled)
                    }
                } else {
                    for (i in 0 until activeSlotCount) {
                        val s = tileSlots[i]
                        if (s.trackId >= 2 && s.releasedFirstFrameGen != s.swapGen) {
                            pumpVideoSlotInput(s, loopEnabled)
                        }
                    }
                }

                dequeueVideoSlotOutput(baseSlot, masterPtsUs, bufInfo, playingNow, frameDurUs)
                for (i in 0 until activeSlotCount) {
                    dequeueVideoSlotOutput(tileSlots[i], masterPtsUs, bufInfo, playingNow, frameDurUs)
                }

                val curRenderSeq = renderFrameSeq.get()
                val activeBiasUs = if (curRenderSeq > 0L) {
                    (frameDurUs * 85L / 100L).coerceIn(6_000L, 10_000L)
                } else {
                    releaseThresholdBiasUs
                }
                val releaseThresholdUs = masterPtsUs + activeBiasUs
                releaseDueOutput(baseSlot, releaseThresholdUs, masterPtsUs, playingNow, frameDurUs, curRenderSeq)
                for (i in 0 until activeSlotCount) {
                    releaseDueOutput(tileSlots[i], releaseThresholdUs, masterPtsUs, playingNow, frameDurUs, curRenderSeq)
                }

                val anyCatchup = tileSlots.any { it.trackId >= 2 && !it.firstFrameRendered }
                LockSupport.parkNanos(if (anyCatchup) 700_000L else if (playingNow) 1_200_000L else 10_000_000L)
            }
        } catch (t: Throwable) {
            if (running.get()) {
                Log.e(TAG, "Engine loop error: ${t.message}", t)
                onError("解码引擎异常: ${t.message}")
            }
        } finally {
            releaseCodecs()
        }
    }

    private fun initCodecs() {
        baseSlot.trackId = AstvCoreHeader.TRACK_BASE_VIDEO
        baseSlot.codec = createHevcDecoder(
            width = header.baseWidth,
            height = header.baseHeight,
            csd0 = header.codecConfigs.getOrNull(AstvCoreHeader.TRACK_BASE_VIDEO),
            surface = baseSurface,
            colorTransfer = header.colorTransfer,
            fullColorRange = header.isFullColorRange,
        )

        val tileRefW = header.tiles.firstOrNull()?.spec?.width ?: 1280
        val tileRefH = header.tiles.firstOrNull()?.spec?.height ?: 1280
        val sampleTileCsd = header.tiles.firstOrNull()?.let { header.codecConfigs.getOrNull(it.trackId) }
        for (i in 0 until activeSlotCount) {
            tileSlots[i].codec = createHevcDecoder(
                width = tileRefW,
                height = tileRefH,
                csd0 = sampleTileCsd,
                surface = tileSurfaces[i],
                colorTransfer = header.colorTransfer,
                fullColorRange = header.isFullColorRange,
            )
        }

        if (header.hasAudio) {
            val mime = header.audio.mime.ifBlank { MediaFormat.MIMETYPE_AUDIO_AAC }
            audioSampleRate = header.audio.sampleRate.coerceAtLeast(8000)
            val chCount = header.audio.channels.coerceIn(1, 2)
            val af = MediaFormat.createAudioFormat(mime, audioSampleRate, chCount).apply {
                header.codecConfigs.getOrNull(AstvCoreHeader.TRACK_AUDIO)?.let {
                    if (it.isNotEmpty()) setByteBuffer("csd-0", ByteBuffer.wrap(it))
                }
            }
            audioCodec = MediaCodec.createDecoderByType(mime).apply {
                configure(af, null, null, 0)
                start()
            }
            val chMask = if (chCount == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
            val minBuf = AudioTrack.getMinBufferSize(audioSampleRate, chMask, AudioFormat.ENCODING_PCM_16BIT)
                .coerceAtLeast(audioSampleRate * chCount * 2 / 10)
            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(audioSampleRate)
                        .setChannelMask(chMask)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
                .apply {
                    setVolume(desiredVolume)
                    if (abs(desiredSpeed - 1.0f) > 0.005f) {
                        runCatching { playbackParams = PlaybackParams().setSpeed(desiredSpeed) }
                    }
                    if (desiredPlaying) {
                        play()
                        audioTrackPaused = false
                    }
                }
        }
    }

    private fun createHevcDecoder(
        width: Int,
        height: Int,
        csd0: ByteArray?,
        surface: Surface,
        colorTransfer: String,
        fullColorRange: Boolean,
    ): MediaCodec {
        fun buildFormat(withLowLatency: Boolean): MediaFormat {
            return MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height).apply {
                if (csd0 != null && csd0.isNotEmpty()) {
                    setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
                }
                val isPq = colorTransfer.equals(AstvCoreHeader.COLOR_TRANSFER_PQ_BT2020, ignoreCase = true)
                val isHlg = colorTransfer.equals(AstvCoreHeader.COLOR_TRANSFER_HLG_BT2020, ignoreCase = true)
                if (isPq || isHlg) {
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                    setInteger(
                        MediaFormat.KEY_COLOR_TRANSFER,
                        if (isPq) MediaFormat.COLOR_TRANSFER_ST2084 else MediaFormat.COLOR_TRANSFER_HLG,
                    )
                    setInteger(
                        MediaFormat.KEY_COLOR_RANGE,
                        if (fullColorRange) MediaFormat.COLOR_RANGE_FULL else MediaFormat.COLOR_RANGE_LIMITED,
                    )
                } else if (fullColorRange) {
                    setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
                }
                if (withLowLatency) {
                    if (Build.VERSION.SDK_INT >= 30) {
                        setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    }
                    setInteger(MediaFormat.KEY_OPERATING_RATE, 180)
                }
                setInteger(MediaFormat.KEY_PRIORITY, 0)
            }
        }

        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
        return try {
            codec.configure(buildFormat(withLowLatency = true), surface, null, 0)
            codec.start()
            codec
        } catch (t: Throwable) {
            Log.w(TAG, "Low-latency configure fallback (${width}x$height): ${t.message}")
            runCatching { codec.reset() }
            codec.configure(buildFormat(withLowLatency = false), surface, null, 0)
            codec.start()
            codec
        }
    }

    private fun launchAsyncSlotFlush(
        slot: VideoSlotState,
        newTrackId: Int,
        newTileId: String,
        pausedAnchorPtsUs: Long,
    ) {
        if (!slot.flushing.compareAndSet(false, true)) return
        val myGen = slot.swapGen
        val myToken = slot.flushToken.incrementAndGet()
        flushPool.execute {
            try {
                synchronized(slot.codecLock) {
                    if (slot.swapGen == myGen && slot.flushToken.get() == myToken && running.get()) {
                        runCatching { slot.codec?.flush() }
                        if (slot.swapGen == myGen && slot.flushToken.get() == myToken && running.get()) {
                            val livePts = if (pausedAnchorPtsUs >= 0L) {
                                pausedAnchorPtsUs
                            } else {
                                currentMasterPtsUs.get().coerceIn(0L, maxSeekablePtsUs())
                            }
                            val liveGop = header.findGopForPts(livePts)
                            slot.pendingOutIdx = -1
                            slot.pendingOutPtsUs = -1L
                            slot.lastReleasedRenderSeq = -1L
                            slot.feedGopIdx = liveGop
                            slot.feedFrameIdx = 0
                            slot.needsCsd = true
                            slot.seekTargetPtsUs = livePts
                            slot.pendingAsyncConfig = AsyncSlotSwapConfig(newTrackId, newTileId, liveGop, livePts, myGen)
                            latencyTracker.onFlushDone(slot.slotIndex, myGen, System.nanoTime())
                        }
                    }
                }
            } finally {
                if (slot.flushToken.get() == myToken) {
                    slot.flushing.set(false)
                }
            }
        }
    }

    private fun resetAllSlotsForGop(gopIdx: Int, targetPtsUs: Long, flushCodecs: Boolean) {
        latencyTracker.resetPendingTransitions()
        val all = listOf(baseSlot) + tileSlots
        for (slot in all) {
            synchronized(slot.codecLock) {
                slot.flushToken.incrementAndGet()
                slot.flushing.set(false)
                slot.pendingAsyncConfig = null
                if (flushCodecs) {
                    runCatching { slot.codec?.flush() }
                }
                slot.pendingOutIdx = -1
                slot.pendingOutPtsUs = -1L
                slot.lastReleasedRenderSeq = -1L
                slot.feedGopIdx = gopIdx
                slot.feedFrameIdx = 0
                slot.needsCsd = true
                slot.seekTargetPtsUs = targetPtsUs
                if (slot.trackId >= 1) {
                    slot.swapGen++
                    if (!slot.isBase) {
                        slot.firstFrameRendered = false
                        slot.releasedFirstFrameGen = -1L
                        slot.firstFrameMinSeq = Long.MAX_VALUE
                        slot.latchedSwapGen = -1L
                        slot.meta = buildSlotMeta(slot, instant = true)
                    }
                }
            }
        }
        publishSlotMetas()

        if (header.hasAudio) {
            val ac = audioCodec
            val at = audioTrack
            if (flushCodecs && ac != null) {
                runCatching { ac.flush() }
                val csd = header.codecConfigs.getOrNull(AstvCoreHeader.TRACK_AUDIO)
                if (csd != null && csd.isNotEmpty()) {
                    val inIdx = ac.dequeueInputBuffer(15_000L)
                    if (inIdx >= 0) {
                        val ib = ac.getInputBuffer(inIdx)
                        if (ib != null) {
                            ib.clear()
                            ib.put(csd)
                            ac.queueInputBuffer(inIdx, 0, csd.size, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                        }
                    }
                }
            }
            if (flushCodecs && at != null) {
                runCatching { at.pause() }
                runCatching { at.flush() }
                audioTrackPaused = true
                lastAudioHead = at.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                audioHeadOrigin = lastAudioHead
            } else {
                lastAudioHead = 0L
                audioHeadOrigin = 0L
            }
            audioFeedGopIdx = gopIdx
            audioFeedFrameIdx = 0
            audioStartPtsUs = targetPtsUs
            audioStartPtsAnchored = false
            audioSeekSkipBeforePtsUs = targetPtsUs
            audioClockAnchored = false
            audioFramesWritten = 0L
            lastAudioHeadAdvanceMs = SystemClock.elapsedRealtime()
            pendingPcmBytes = null
            pendingPcmOffset = 0
            pendingPcmRemaining = 0
        }
    }

    private fun primeSlotsToTargetPts(
        targetPtsUs: Long,
        bufInfo: MediaCodec.BufferInfo,
        maxWaitMs: Long,
    ) {
        val deadline = SystemClock.elapsedRealtime() + maxWaitMs
        val activeSlots = listOf(baseSlot) + tileSlots.filter { it.trackId >= 2 }
        val frameDurUs = (1_000_000L * header.fpsDen) / header.fpsNum.coerceAtLeast(1)

        while (running.get() && SystemClock.elapsedRealtime() < deadline) {
            var allPrimed = true
            for (slot in activeSlots) {
                pumpVideoSlotInput(slot, loopEnabled)
                if (slot.pendingOutIdx < 0) {
                    dequeueVideoSlotOutput(slot, targetPtsUs, bufInfo, isPlaying = false, frameDurUs = frameDurUs)
                }
                if (slot.pendingOutIdx < 0) allPrimed = false
            }
            if (allPrimed) break
            Thread.sleep(3L)
        }

        for (slot in activeSlots) {
            val idx = slot.pendingOutIdx
            if (idx >= 0) {
                val pts = slot.pendingOutPtsUs
                slot.pendingOutIdx = -1
                slot.pendingOutPtsUs = -1L
                slot.seekTargetPtsUs = -1L
                slot.lastRenderedPtsUs = pts
                slot.lastReleasedRenderSeq = -1L
                if (!slot.isBase && slot.releasedFirstFrameGen != slot.swapGen) {
                    val seqBeforeRelease = tileAvailableSeqProvider(slot.slotIndex)
                    slot.firstFrameMinSeq = if (seqBeforeRelease < Long.MAX_VALUE / 4) seqBeforeRelease + 1L else 0L
                }
                runCatching { slot.codec?.releaseOutputBuffer(idx, true) }
                slot.releasedFirstFrameGen = slot.swapGen
                slot.firstFrameRendered = true
                if (!slot.isBase) {
                    latencyTracker.onDecodeFirstRelease(slot.slotIndex, slot.swapGen, System.nanoTime())
                }
                if (slot.isBase) {
                    baseReady = true
                    baseRenderedFrames.incrementAndGet()
                    if (baseFirstFrameNotified.compareAndSet(false, true)) {
                        onFirstBaseFrame()
                    }
                }
            }
        }
    }

    private fun pumpVideoSlotInput(slot: VideoSlotState, shouldLoop: Boolean) {
        if (slot.flushing.get()) return
        val tid = slot.trackId
        if (tid < 1) return
        val activeGop = currentActiveGopIdx.coerceIn(0, header.gopCount - 1)
        var shouldWakeReader = false

        synchronized(slot.codecLock) {
            val codec = slot.codec ?: return
            if (slot.flushing.get()) return
            var gIdx = slot.feedGopIdx
            if (gIdx !in 0 until header.gopCount) return

            var frames = gopCache[gIdx]?.get(tid)
            if (frames == null) {
                if (gIdx < activeGop) {
                    Log.i(TAG, "Slot#${slot.slotIndex} self-heal GOP $gIdx -> $activeGop (track=$tid)")
                    gIdx = activeGop
                    slot.feedGopIdx = activeGop
                    slot.feedFrameIdx = 0
                    slot.needsCsd = true
                    slot.seekTargetPtsUs = currentMasterPtsUs.get().coerceIn(0L, maxSeekablePtsUs())
                    frames = gopCache[activeGop]?.get(tid)
                }
                if (frames == null) {
                    shouldWakeReader = true
                }
            } else if (!slot.isBase && !slot.firstFrameRendered && (activeGop - gIdx) >= 2) {
                val activeFrames = gopCache[activeGop]?.get(tid)
                if (activeFrames != null) {
                    Log.i(TAG, "Slot#${slot.slotIndex} skip stale GOP $gIdx -> $activeGop (track=$tid)")
                    gIdx = activeGop
                    slot.feedGopIdx = activeGop
                    slot.feedFrameIdx = 0
                    slot.needsCsd = true
                    slot.seekTargetPtsUs = currentMasterPtsUs.get().coerceIn(0L, maxSeekablePtsUs())
                    frames = activeFrames
                }
            }

            if (frames != null) {
                if (slot.needsCsd) {
                    val csd = header.codecConfigs.getOrNull(tid)
                    if (csd != null && csd.isNotEmpty()) {
                        val inIdx = codec.dequeueInputBuffer(0L)
                        if (inIdx < 0) return
                        val ib = codec.getInputBuffer(inIdx) ?: return
                        ib.clear()
                        ib.put(csd)
                        codec.queueInputBuffer(inIdx, 0, csd.size, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                    }
                    slot.needsCsd = false
                }

                val feedBurst = if (!slot.isBase && !slot.firstFrameRendered) 8 else 3
                for (step in 0 until feedBurst) {
                    val curFrames = frames ?: break
                    if (slot.feedFrameIdx >= curFrames.size) {
                        val nextGop = slot.feedGopIdx + 1
                        if (nextGop < header.gopCount) {
                            slot.feedGopIdx = nextGop
                            slot.feedFrameIdx = 0
                            frames = gopCache[nextGop]?.get(tid)
                            if (frames == null) {
                                shouldWakeReader = true
                                break
                            }
                        } else {
                            // Do not feed GOP 0 early while master clock has not wrapped yet
                            break
                        }
                    }
                    val activeCurFrames = frames ?: break
                    val frame = activeCurFrames[slot.feedFrameIdx]
                    val inIdx = codec.dequeueInputBuffer(0L)
                    if (inIdx < 0) break
                    val ib = codec.getInputBuffer(inIdx) ?: break
                    ib.clear()
                    if (frame.data.size <= ib.capacity()) {
                        ib.put(frame.data)
                        val flags = if (frame.isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        codec.queueInputBuffer(inIdx, 0, frame.data.size, frame.ptsUs, flags)
                    } else {
                        codec.queueInputBuffer(inIdx, 0, 0, frame.ptsUs, 0)
                    }
                    slot.feedFrameIdx++
                }
            }
        }

        if (shouldWakeReader) {
            synchronized(readerWakeLock) { readerWakeLock.notifyAll() }
        }
    }

    private fun dequeueVideoSlotOutput(
        slot: VideoSlotState,
        masterPtsUs: Long,
        bufInfo: MediaCodec.BufferInfo,
        isPlaying: Boolean,
        frameDurUs: Long,
    ) {
        if (slot.flushing.get()) return
        synchronized(slot.codecLock) {
            val codec = slot.codec ?: return
            if (slot.pendingOutIdx >= 0) return
            val drainBurst = if (!slot.isBase && !slot.firstFrameRendered) 18 else 6
            val staleWindowUs = (frameDurUs * 22L / 10L).coerceIn(22_000L, 35_000L)
            repeat(drainBurst) {
                val outIdx = codec.dequeueOutputBuffer(bufInfo, 0L)
                if (outIdx < 0) return
                val pts = bufInfo.presentationTimeUs
                val seekTarget = slot.seekTargetPtsUs
                val halfFrameUs = (frameDurUs / 2L).coerceIn(4_000L, 8_000L)
                val maxDropUs = (maxSeekablePtsUs() - halfFrameUs).coerceAtLeast(0L)
                val rawDropThreshold = if (seekTarget >= 0L) {
                    if (isPlaying) {
                        maxOf(seekTarget - halfFrameUs, masterPtsUs - staleWindowUs)
                    } else {
                        seekTarget - halfFrameUs
                    }
                } else if (isPlaying) {
                    masterPtsUs - staleWindowUs
                } else {
                    Long.MIN_VALUE
                }
                val dropThreshold = if (rawDropThreshold == Long.MIN_VALUE) {
                    Long.MIN_VALUE
                } else {
                    rawDropThreshold.coerceAtMost(maxDropUs)
                }
                if (pts < dropThreshold) {
                    if (isPlaying && seekTarget < 0L && (slot.isBase || slot.firstFrameRendered)) {
                        if (slot.isBase) {
                            baseSteadyDropCount.incrementAndGet()
                        } else {
                            tileSteadyDropCount.incrementAndGet()
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                } else {
                    slot.pendingOutIdx = outIdx
                    slot.pendingOutPtsUs = pts
                    return
                }
            }
        }
    }

    private fun releaseDueOutput(
        slot: VideoSlotState,
        releaseThresholdUs: Long,
        masterPtsUs: Long,
        playingNow: Boolean,
        frameDurUs: Long,
        curRenderSeq: Long = 0L,
    ) {
        if (slot.flushing.get()) return
        val outIdx = slot.pendingOutIdx
        if (outIdx < 0) return
        val pts = slot.pendingOutPtsUs
        val awaitingFirstRelease = (slot.releasedFirstFrameGen != slot.swapGen)
        if (shouldGateRenderCycleRelease(
                playingNow = playingNow,
                curRenderSeq = curRenderSeq,
                lastReleasedRenderSeq = slot.lastReleasedRenderSeq,
                awaitingFirstRelease = awaitingFirstRelease,
                ptsUs = pts,
                masterPtsUs = masterPtsUs,
                frameDurUs = frameDurUs,
                desiredSpeed = desiredSpeed,
            )
        ) {
            return
        }
        val effectiveThreshold = if (!playingNow) {
            if (awaitingFirstRelease) {
                // Frame already passed seekTarget filtering in dequeueVideoSlotOutput; release immediately
                // so paused tile swaps never deadlock when masterPtsUs > baseSlot.lastRenderedPtsUs.
                Long.MAX_VALUE
            } else {
                Long.MIN_VALUE
            }
        } else {
            releaseThresholdUs
        }

        if (pts <= effectiveThreshold) {
            slot.pendingOutIdx = -1
            slot.pendingOutPtsUs = -1L
            slot.seekTargetPtsUs = -1L
            slot.lastRenderedPtsUs = pts
            slot.lastDriftMs = (pts - masterPtsUs) / 1000L
            slot.lastReleasedRenderSeq = curRenderSeq
            if (!slot.isBase && awaitingFirstRelease) {
                val seqBeforeRelease = tileAvailableSeqProvider(slot.slotIndex)
                slot.firstFrameMinSeq = if (seqBeforeRelease < Long.MAX_VALUE / 4) seqBeforeRelease + 1L else 0L
            }
            synchronized(slot.codecLock) {
                runCatching { slot.codec?.releaseOutputBuffer(outIdx, true) }
            }
            slot.releasedFirstFrameGen = slot.swapGen
            if (slot.isBase) {
                baseReady = true
                baseRenderedFrames.incrementAndGet()
                if (baseFirstFrameNotified.compareAndSet(false, true)) {
                    onFirstBaseFrame()
                }
            } else {
                if (!slot.firstFrameRendered) {
                    slot.firstFrameRendered = true
                    latencyTracker.onDecodeFirstRelease(slot.slotIndex, slot.swapGen, System.nanoTime())
                    val nowMs = SystemClock.elapsedRealtime()
                    val swapTotal = (nowMs - slot.swapStartMs).coerceAtLeast(0L)
                    slot.meta = slot.meta.copy(fadeStartMs = nowMs)
                    publishSlotMetas()
                    if (slot.swapStartMs > 0L) {
                        hotSwapCount.incrementAndGet()
                        lastHotSwapMs.set(swapTotal)
                    }
                }
            }
        }
    }

    private fun pumpAudio(bufInfo: MediaCodec.BufferInfo, shouldLoop: Boolean) {
        val codec = audioCodec ?: return
        val track = audioTrack ?: return
        val bytesPerFrame = header.audio.channels.coerceIn(1, 2) * 2

        if (pendingPcmRemaining > 0 && pendingPcmBytes != null) {
            val written = track.write(pendingPcmBytes!!, pendingPcmOffset, pendingPcmRemaining, AudioTrack.WRITE_NON_BLOCKING)
            if (written > 0) {
                pendingPcmOffset += written
                pendingPcmRemaining -= written
                audioFramesWritten += written.toLong() / bytesPerFrame.toLong()
            }
            if (pendingPcmRemaining > 0) return
            pendingPcmBytes = null
            pendingPcmOffset = 0
        }

        repeat(4) {
            val gIdx = audioFeedGopIdx
            if (gIdx !in 0 until header.gopCount) return@repeat
            val frames = gopCache[gIdx]?.get(AstvCoreHeader.TRACK_AUDIO) ?: return@repeat
            if (audioFeedFrameIdx >= frames.size) {
                if (gIdx + 1 < header.gopCount) {
                    audioFeedGopIdx = gIdx + 1
                    audioFeedFrameIdx = 0
                }
                return@repeat
            }
            val frame = frames[audioFeedFrameIdx]
            if (!audioStartPtsAnchored && audioSeekSkipBeforePtsUs > 0L && frame.ptsUs + 22_000L < audioSeekSkipBeforePtsUs) {
                audioFeedFrameIdx++
                return@repeat
            }
            val inIdx = codec.dequeueInputBuffer(0L)
            if (inIdx < 0) return@repeat
            val inBuf = codec.getInputBuffer(inIdx) ?: return@repeat
            inBuf.clear()
            inBuf.put(frame.data)
            codec.queueInputBuffer(inIdx, 0, frame.data.size, frame.ptsUs, 0)
            if (!audioStartPtsAnchored) {
                audioStartPtsUs = frame.ptsUs
                audioStartPtsAnchored = true
            }
            audioFeedFrameIdx++
        }

        repeat(4) {
            if (pendingPcmRemaining > 0) return@repeat
            val outIdx = codec.dequeueOutputBuffer(bufInfo, 0L)
            if (outIdx < 0) return@repeat
            val outBuf = codec.getOutputBuffer(outIdx)
            if (outBuf != null && bufInfo.size > 0) {
                val pcm = ByteArray(bufInfo.size)
                outBuf.position(bufInfo.offset)
                outBuf.get(pcm, 0, bufInfo.size)
                val written = track.write(pcm, 0, pcm.size, AudioTrack.WRITE_NON_BLOCKING)
                if (written > 0) {
                    audioFramesWritten += written.toLong() / bytesPerFrame.toLong()
                }
                val rem = pcm.size - written.coerceAtLeast(0)
                if (rem > 0) {
                    pendingPcmBytes = pcm
                    pendingPcmOffset = written.coerceAtLeast(0)
                    pendingPcmRemaining = rem
                }
            }
            codec.releaseOutputBuffer(outIdx, false)
        }
    }

    private fun buildSlotMeta(
        slot: VideoSlotState,
        instant: Boolean,
        urgent: Boolean = instant,
    ): RenderTileMeta {
        val tidStr = slot.tileId ?: return RenderTileMeta()
        val info = header.tileById[tidStr] ?: return RenderTileMeta()
        val s = info.spec
        val lonSpanDeg = (s.lonMaxDeg - s.lonMinDeg).coerceAtLeast(1e-3f)
        val latSpanDeg = (s.latMaxDeg - s.latMinDeg).coerceAtLeast(1e-3f)
        val midLonSpanDeg = (info.midLonMaxDeg - info.midLonMinDeg).coerceAtLeast(1e-3f)
        val midLatSpanDeg = (info.midLatMaxDeg - info.midLatMinDeg).coerceAtLeast(1e-3f)
        val deg2Rad = (PI / 180.0).toFloat()
        return RenderTileMeta(
            valid = true,
            trackId = info.trackId,
            cubeFace = s.cubeFace,
            slotGen = slot.swapGen,
            lonMinRad = s.lonMinDeg * deg2Rad,
            lonSpanRad = lonSpanDeg * deg2Rad,
            latMinRad = s.latMinDeg * deg2Rad,
            latSpanRad = latSpanDeg * deg2Rad,
            midLonMinRad = info.midLonMinDeg * deg2Rad,
            midLonSpanRad = midLonSpanDeg * deg2Rad,
            midLatMinRad = info.midLatMinDeg * deg2Rad,
            midLatSpanRad = midLatSpanDeg * deg2Rad,
            featherL = (s.featherLeftDeg / lonSpanDeg).coerceIn(0f, 0.45f),
            featherR = (s.featherRightDeg / lonSpanDeg).coerceIn(0f, 0.45f),
            featherT = (s.featherTopDeg / latSpanDeg).coerceIn(0f, 0.45f),
            featherB = (s.featherBottomDeg / latSpanDeg).coerceIn(0f, 0.45f),
            gridCode = (s.row.coerceIn(0, 9)) * 10 + s.col.coerceIn(0, 9),
            fadeStartMs = SystemClock.elapsedRealtime(),
            fadeDurMs = if (urgent) CENTER_FADE_IN_MS else PERIPHERAL_FADE_IN_MS,
            instantOnFirst = instant,
            maxDriftMs = slot.lastDriftMs,
        )
    }

    private fun publishSlotMetas() {
        publishedTileMetas = Array(activeSlotCount) { i -> tileSlots[i].meta }
    }

    private fun releaseCodecs() {
        val all = listOf(baseSlot) + tileSlots
        for (slot in all) {
            synchronized(slot.codecLock) {
                runCatching { slot.codec?.stop() }
                runCatching { slot.codec?.release() }
                slot.codec = null
                slot.flushing.set(false)
            }
            slot.pendingOutIdx = -1
            slot.pendingOutPtsUs = -1L
            slot.firstFrameRendered = false
            slot.tileId = null
            slot.trackId = -1
        }
        runCatching { audioCodec?.stop() }
        runCatching { audioCodec?.release() }
        audioCodec = null
        runCatching { audioTrack?.pause() }
        runCatching { audioTrack?.flush() }
        runCatching { audioTrack?.release() }
        audioTrack = null
        audioTrackPaused = true
    }

    companion object {
        private const val TAG = "AstvDecoder"
        const val CENTER_FADE_IN_MS = 33L
        const val PERIPHERAL_FADE_IN_MS = 150L

        internal fun computeTileFadeAlpha(
            elapsedMs: Long,
            baseFadeDurMs: Long,
            instantOnFirst: Boolean,
            promotedToCenter: Boolean,
        ): Float {
            if (instantOnFirst) return 1f
            val effectiveDurMs = if (promotedToCenter) minOf(baseFadeDurMs, CENTER_FADE_IN_MS) else baseFadeDurMs
            if (effectiveDurMs <= 0L) return 1f
            return (elapsedMs.coerceAtLeast(0L).toFloat() / effectiveDurMs.toFloat()).coerceIn(0f, 1f)
        }

        internal fun stepAudioClockPll(
            masterPtsUs: Long,
            dtUs: Long,
            audioPtsUs: Long,
        ): Long {
            val predicted = masterPtsUs + dtUs.coerceAtLeast(0L)
            val delta = audioPtsUs - predicted
            if (abs(delta) > 80_000L) return audioPtsUs
            val corr = (delta / 16L).coerceIn(-800L, 800L)
            return maxOf(masterPtsUs, predicted + corr)
        }

        internal fun shouldGateRenderCycleRelease(
            playingNow: Boolean,
            curRenderSeq: Long,
            lastReleasedRenderSeq: Long,
            awaitingFirstRelease: Boolean,
            ptsUs: Long,
            masterPtsUs: Long,
            frameDurUs: Long,
            desiredSpeed: Float,
        ): Boolean {
            if (!playingNow || curRenderSeq <= 0L || awaitingFirstRelease || desiredSpeed > 1.05f || lastReleasedRenderSeq != curRenderSeq) {
                return false
            }
            // Catch-up escape: allow releasing a lagging frame even in the same render cycle
            if (ptsUs < masterPtsUs - frameDurUs) {
                return false
            }
            return true
        }

        internal data class AudioHeadClockStep(
            val headOrigin: Long,
            val lastHead: Long,
            val playedFrames: Long,
            val advanced: Boolean,
        )

        internal fun stepAudioPlaybackHead(
            head: Long,
            lastHead: Long,
            headOrigin: Long,
        ): AudioHeadClockStep {
            if (head < lastHead) {
                val played = head.coerceAtLeast(0L)
                return AudioHeadClockStep(0L, head, played, played > 0L)
            }
            val played = (head - headOrigin).coerceAtLeast(0L)
            return AudioHeadClockStep(headOrigin, head, played, head > lastHead && played > 0L)
        }
    }
}
