package com.astra.player.astv

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import com.astra.player.tiled.TileFeatherParams
import com.astra.player.tiled.TiledProjectionMeshFactory
import com.astra.player.tiled.TiledTileSpec
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Single-thread, single-EGLContext, zero-FBO OpenGL ES 2.0 OES feathering compositor for up to
 * 4 concurrent ASTV tile hardware decoders.
 *
 * Replaces 4 heavyweight Media3 `VideoFrameProcessor` pipelines with 1 lightweight GL thread:
 * - Each `MediaCodec` decodes zero-copy directly into its `SurfaceTexture` (`GL_TEXTURE_EXTERNAL_OES`).
 * - On `onFrameAvailable`, a single OES->EGL draw pass clamps per-eye SBS/TB seams 1.5 texels inward
 *   and writes 4-border `smoothstep` alpha directly into PICO's `SurfaceRenderTexture` RGBA buffer.
 * - Sub-2ms GPU latency, zero intermediate FBOs, zero Media3 3-frame buffering lag.
 */
class AstvEglFeatherPipeline(
    private val slotCount: Int,
    private val tileWidth: Int,
    private val tileHeight: Int,
    outputSurfaces: List<Surface>,
    private val laplacianMode: Boolean = false,
    private val baseWidth: Int = 0,
    private val baseHeight: Int = 0,
    baseOutputSurface: Surface? = null,
    midOutputSurfaces: List<Surface> = emptyList(),
    private val residualGainHi: Float = 0.65f,
    private val residualGainMid: Float = 0.24f,
    private val laplacianSqrtCompanded: Boolean = false,
    private val laplacianAbsoluteLuma: Boolean = false,
    private val is360Base: Boolean = true,
    private val hdrMode: Int = HDR_MODE_SDR,
) {
    private data class SlotConfig(
        val gen: Long = 0L,
        val params: TileFeatherParams = TileFeatherParams.DISABLED,
        val midParams: TileFeatherParams = TileFeatherParams.DISABLED,
        val lonMinRad: Float = -0.3f,
        val lonSpanRad: Float = 0.6f,
        val latMinRad: Float = -0.3f,
        val latSpanRad: Float = 0.6f,
        val midLonMinRad: Float = -0.6f,
        val midLonSpanRad: Float = 1.2f,
        val midLatMinRad: Float = -0.3f,
        val midLatSpanRad: Float = 0.6f,
        val fadeDurationMs: Long = PERIPHERAL_FADE_IN_MS,
        val instantOnFirstFrame: Boolean = false,
        val cubeFace: Int = -1,
        val tileGridCode: Int = 0,
    )

    private class SlotGlState(
        val index: Int,
        val ownerWorker: GlWorker,
        val oesTexId: Int,
        val surfaceTexture: SurfaceTexture,
        val inputSurface: Surface,
        val outputEglSurface: EGLSurface,
        val outWidth: Int,
        val outHeight: Int,
        val midOutputEglSurface: EGLSurface,
        val midOutWidth: Int,
        val midOutHeight: Int,
    ) {
        val swapGenCounter = AtomicLong(0L)
        @Volatile
        var activeConfig: SlotConfig = SlotConfig()
        /** Monotonic generation armed by engineThread once a genuine post-flush frame is released. */
        @Volatile
        var armedGen: Long = -1L
        @Volatile
        var onFrameRendered: ((Long) -> Unit)? = null
        @Volatile
        var fadeStartMs: Long = 0L
        @Volatile
        var hasValidFrame: Boolean = false
        val availableSeq = AtomicLong(0L)
        var consumedSeq: Long = 0L
        val frameTaskQueued = AtomicBoolean(false)
        var lastRenderedWallMs: Long = 0L
        var fadePumpScheduled: Boolean = false
        @Volatile
        var meshBoundGen: Long = -1L
        @Volatile
        var notifiedReadyGen: Long = -1L
        val stMatrix = FloatArray(16)
        var texPtsUs: Long = -1L
        @Volatile
        var waitingForBaseMatch: Boolean = false
        var waitBaseStartWallMs: Long = 0L
        var loggedFirst = false
        var pass0Culled = false
        var pass1Culled = false
        var pass0PendingSwap = false
        var pass1PendingSwap = false
        var pendingNotifyGen: Long = -1L
        var renderedBatchPtsUs: Long = -1L
    }

    private class GlWorker(
        val workerIndex: Int,
        name: String,
    ) {
        val thread = HandlerThread(name).apply { start() }
        val handler = Handler(thread.looper)
        val pauseRedrawPending = AtomicBoolean(false)
        val wakeQueued = AtomicBoolean(false)
        val forceWakePending = AtomicBoolean(false)
        var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE

        var programId: Int = 0
        var aPosLoc: Int = -1
        var uTexMatrixLoc: Int = -1
        var uTexSamplerLoc: Int = -1
        var uTexelSizeLoc: Int = -1
        var uFeatherLoc: Int = -1
        var uEyeSplitLoc: Int = -1
        var uFeatherEnabledLoc: Int = -1
        var uTileSphericalBoundsLoc: Int = -1
        var uGazeDirLoc: Int = -1
        var uRadialCosBoundsLoc: Int = -1
        var uRadialEnabledLoc: Int = -1
        var uFadeAlphaLoc: Int = -1
        var uCubeFaceLoc: Int = -1
        var uFaceULoc: Int = -1
        var uFaceVLoc: Int = -1
        var uFaceNLoc: Int = -1
        var uDebugInfoLoc: Int = -1
        var uDebugSyncLoc: Int = -1
        var uHdrModeLoc: Int = -1
        var uOutputBitsLoc: Int = -1

        var lapProgramId: Int = 0
        var lapPosLoc: Int = -1
        var lapTexSamplerLoc: Int = -1
        var lapBaseSamplerLoc: Int = -1
        var lapTexMatrixLoc: Int = -1
        var lapTexelSizeLoc: Int = -1
        var lapBaseTexelSizeLoc: Int = -1
        var lapFeatherLoc: Int = -1
        var lapEyeSplitLoc: Int = -1
        var lapFeatherEnabledLoc: Int = -1
        var lapPassBoundsLoc: Int = -1
        var lapGazeDirLoc: Int = -1
        var lapHeadDirLoc: Int = -1
        var lapRadialCosBoundsLoc: Int = -1
        var lapRadialEnabledLoc: Int = -1
        var lapFadeAlphaLoc: Int = -1
        var lapPassLoc: Int = -1
        var lapResidualGainsLoc: Int = -1
        var lapSqrtCompandLoc: Int = -1
        var lapBaseHFovRadLoc: Int = -1
        var lapCubeFaceLoc: Int = -1
        var lapFaceULoc: Int = -1
        var lapFaceVLoc: Int = -1
        var lapFaceNLoc: Int = -1
        var lapDebugInfoLoc: Int = -1
        var lapDebugSyncLoc: Int = -1
        var lapHdrModeLoc: Int = -1
        var lapOutputBitsLoc: Int = -1

        val quadBuffer: FloatBuffer = ByteBuffer
            .allocateDirect(8 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(
                    floatArrayOf(
                        -1f, -1f,
                        1f, -1f,
                        -1f, 1f,
                        1f, 1f,
                    ),
                )
                position(0)
            }
    }

    private data class BaseFrameSnapshot(
        val texId: Int,
        val ptsUs: Long,
        val bufIdx: Int,
        val fenceSync: Long,
    )

    private val worker0 = GlWorker(0, "AstvFeatherGL-0")
    // Single GL thread avoids Adreno shared-EGLContext internal mutex contention when 90fps 6-slot skips Mid-Ring
    private val worker1: GlWorker? = null
    @Volatile
    private var worker1Active: Boolean = false
    private val activeWorkers: List<GlWorker>
        get() = if (worker1Active && worker1 != null) listOf(worker0, worker1) else listOf(worker0)

    private val released = AtomicBoolean(false)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var glMajorVersion: Int = 2
    private var eglConfig: EGLConfig? = null

    // Shared Base OES + 3-slot Ping-Pong Texture2D Ring + GL fence sync for dual shared EGLContext workers
    private var baseOesTexId: Int = 0
    private var baseSurfaceTexture: SurfaceTexture? = null
    private var baseInputSurface: Surface? = null
    private var baseOutputEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var actualBaseOutWidth: Int = 0
    private var actualBaseOutHeight: Int = 0
    private val baseRgbaFboIds = IntArray(BASE_RING_SIZE)
    private val baseRgbaTexIds = IntArray(BASE_RING_SIZE)
    private val basePingPongFences = LongArray(BASE_RING_SIZE)
    private var baseWriteCursor: Int = 0
    private val baseSyncLock = Any()
    @Volatile
    private var baseSnapshot: BaseFrameSnapshot = BaseFrameSnapshot(0, -1L, -1, 0L)
    private var baseFboWidth: Int = 0
    private var baseFboHeight: Int = 0
    private var loggedBaseDiag: Boolean = false
    private var loggedLapPass0Diag: Boolean = false
    private var loggedLapPass1Diag: Boolean = false
    private val baseStMatrix = FloatArray(16)
    @Volatile
    private var baseHasValidFrame: Boolean = false
    private var baseTexPtsUs: Long = -1L
    private val baseAvailableSeq = AtomicLong(0L)
    private var baseConsumedSeq: Long = 0L
    private val baseTaskQueued = AtomicBoolean(false)
    private var basePassProgramId: Int = 0
    private var bpPosLoc: Int = -1
    private var bpTexMatrixLoc: Int = -1
    private var bpTexSamplerLoc: Int = -1
    private var baseBlitProgramId: Int = 0
    private var bbPosLoc: Int = -1
    private var bbTexSamplerLoc: Int = -1
    private var bbHdrModeLoc: Int = -1
    private var bbOutputBitsLoc: Int = -1
    private var baseOesColorCompProgramId: Int = 0
    private var bocPosLoc: Int = -1
    private var bocTexMatrixLoc: Int = -1
    private var bocTexSamplerLoc: Int = -1
    private var bocHdrModeLoc: Int = -1
    private var bocOutputBitsLoc: Int = -1
    private var activeWinAttribs: IntArray = intArrayOf(EGL14.EGL_NONE)
    private var activeOutputBits: Float = 8f
    private var activeDirectHdr: Boolean = false
    private val effectiveShaderHdrMode: Int
        get() = resolveEffectiveShaderHdrMode(hdrMode, activeDirectHdr)
    private var lastPerfLogMs: Long = 0L
    private var perfBaseCount: Int = 0
    private var perfBaseTotalNs: Long = 0L
    private val perfSlotCount = AtomicLong(0L)
    private val perfSlotTotalNs = AtomicLong(0L)
    private val perfDroppedStale = AtomicLong(0L)
    private val perfCulledPasses = AtomicLong(0L)
    private val perfDeferredForBase = AtomicLong(0L)
    private val perfSkippedBehindBase = AtomicLong(0L)
    private val perfDesyncFallback = AtomicLong(0L)
    private val perfScissorSaved = AtomicLong(0L)
    private val perfAtomicCommits = AtomicLong(0L)
    private val perfAtomicMaxSwapUs = AtomicLong(0L)
    private val perfAtomicPartial = AtomicLong(0L)
    private val perfVsyncDeferred = AtomicLong(0L)

    @Volatile
    private var vsyncLastNs: Long = 0L
    @Volatile
    private var vsyncPeriodNs: Long = 11_111_111L
    @Volatile
    private var pipelinePaused: Boolean = true
    private var mainHandler: Handler? = null
    private var vsyncCallback: Choreographer.FrameCallback? = null

    private val useAtomicBatch: Boolean
        get() = laplacianMode && activeWorkers.size == 1
    private var basePendingSwap: Boolean = false
    private var batchPtsUs: Long = -1L
    private var batchStartMs: Long = 0L
    private var batchTimeoutPosted: Boolean = false
    private val batchTimeoutRunnable = Runnable {
        batchTimeoutPosted = false
        if (!released.get() && hasPendingBatchSwaps()) {
            perfAtomicPartial.incrementAndGet()
            commitPendingBatchOnThread(force = false)
        }
    }
    private val midTileHeight: Int = (tileHeight / 2).coerceAtLeast(256)
    private val eyeRadialInnerDeg: Double =
        if (laplacianMode && midOutputSurfaces.isEmpty() && slotCount >= 6) 22.0 else EYE_RADIAL_INNER_DEG
    private val eyeRadialOuterDeg: Double =
        if (laplacianMode && midOutputSurfaces.isEmpty() && slotCount >= 6) 36.0 else EYE_RADIAL_OUTER_DEG
    private val midRadialInnerCos: Float = cos(MID_RADIAL_INNER_DEG * PI / 180.0).toFloat()
    private val midRadialOuterCos: Float = cos(MID_RADIAL_OUTER_DEG * PI / 180.0).toFloat()

    // Volatile gaze & radial fovea mask state (updated at ~60 Hz by AstvNativeEngine)
    @Volatile
    private var gazeDirX: Float = 0f
    @Volatile
    private var gazeDirY: Float = 0f
    @Volatile
    private var gazeDirZ: Float = -1f
    @Volatile
    private var headDirX: Float = 0f
    @Volatile
    private var headDirY: Float = 0f
    @Volatile
    private var headDirZ: Float = -1f
    @Volatile
    private var radialInnerCos: Float = cos(eyeRadialInnerDeg * PI / 180.0).toFloat()
    @Volatile
    private var radialOuterCos: Float = cos(eyeRadialOuterDeg * PI / 180.0).toFloat()
    @Volatile
    private var radialEnabled: Boolean = true
    @Volatile
    private var debugOverlayEnabled: Boolean = false
    @Volatile
    private var frameDurationUs: Long = 16_667L
    private var lastPostedGazeX: Float = 0f
    private var lastPostedGazeY: Float = 0f
    private var lastPostedGazeZ: Float = -1f
    private var lastPostedHeadX: Float = 0f
    private var lastPostedHeadY: Float = 0f
    private var lastPostedHeadZ: Float = -1f
    private val slots = arrayOfNulls<SlotGlState>(slotCount)
    private var initError: Throwable? = null

    init {
        val splitSlot = if (worker1 != null) slotCount / 2 else slotCount
        val latch0 = CountDownLatch(1)
        worker0.handler.post {
            try {
                initWorker0GlOnThread(outputSurfaces, baseOutputSurface, midOutputSurfaces, splitSlot)
            } catch (t: Throwable) {
                initError = t
                Log.e(TAG, "Failed to initialize worker0 AstvEglFeatherPipeline", t)
            } finally {
                latch0.countDown()
            }
        }
        latch0.await(5, TimeUnit.SECONDS)
        initError?.let {
            worker1?.thread?.quitSafely()
            worker0.thread.quitSafely()
            throw IllegalStateException("AstvEglFeatherPipeline init failed", it)
        }

        val w1 = worker1
        if (w1 != null && splitSlot < slotCount) {
            var w1SharedOk = false
            val latch1 = CountDownLatch(1)
            w1.handler.post {
                try {
                    w1SharedOk = initWorker1SharedGlOnThread(w1, outputSurfaces, midOutputSurfaces, splitSlot)
                } catch (t: Throwable) {
                    Log.w(TAG, "Shared worker1 EGL init threw, falling back to single worker: ${t.message}")
                    w1SharedOk = false
                } finally {
                    latch1.countDown()
                }
            }
            latch1.await(5, TimeUnit.SECONDS)
            if (w1SharedOk) {
                worker1Active = true
            } else {
                worker1Active = false
                w1.thread.quitSafely()
                val fallbackLatch = CountDownLatch(1)
                worker0.handler.post {
                    try {
                        createSlotsRangeOnWorker(worker0, splitSlot, slotCount, outputSurfaces, midOutputSurfaces)
                    } catch (t: Throwable) {
                        initError = t
                    } finally {
                        fallbackLatch.countDown()
                    }
                }
                fallbackLatch.await(5, TimeUnit.SECONDS)
                initError?.let { throw IllegalStateException("AstvEglFeatherPipeline fallback init failed", it) }
            }
        }
        runCatching {
            val mh = Handler(Looper.getMainLooper())
            val cb = object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    if (released.get()) return
                    val prev = vsyncLastNs
                    if (prev > 0L) {
                        val delta = frameTimeNanos - prev
                        if (delta in 7_000_000L..20_000_000L) {
                            vsyncPeriodNs = (vsyncPeriodNs * 7L + delta) / 8L
                        }
                    }
                    vsyncLastNs = frameTimeNanos
                    if (!released.get()) {
                        runCatching { Choreographer.getInstance().postFrameCallback(this) }
                    }
                }
            }
            mainHandler = mh
            vsyncCallback = cb
            mh.post {
                if (!released.get()) {
                    runCatching { Choreographer.getInstance().postFrameCallback(cb) }
                }
            }
        }
        Log.i(
            TAG,
            "Initialized EGL feather pipeline: $slotCount slots (${tileWidth}x${tileHeight}, laplacian=$laplacianMode, workers=${activeWorkers.size})",
        )
    }

    fun getInputSurface(slotIndex: Int): Surface? = slots.getOrNull(slotIndex)?.inputSurface

    fun getBaseInputSurface(): Surface? = baseInputSurface

    fun isBaseFrameReady(): Boolean = if (laplacianMode) baseHasValidFrame else true

    fun setSlotFeatherParams(slotIndex: Int, params: TileFeatherParams) {
        val s = slots.getOrNull(slotIndex) ?: return
        s.activeConfig = s.activeConfig.copy(params = params)
    }

    fun setSlotMidFeatherParams(slotIndex: Int, params: TileFeatherParams) {
        val s = slots.getOrNull(slotIndex) ?: return
        s.activeConfig = s.activeConfig.copy(midParams = params)
    }

    private fun encodeTileGridCode(spec: TiledTileSpec): Int {
        return if (spec.cubeFace >= 0) {
            spec.cubeFace.coerceIn(0, 9) * 100 + spec.row.coerceIn(0, 9) * 10 + spec.col.coerceIn(0, 9)
        } else {
            spec.row.coerceIn(0, 9) * 100 + spec.col.coerceIn(0, 99)
        }
    }

    fun setFrameDurationUs(durUs: Long) {
        frameDurationUs = durUs.coerceIn(4_000L, 100_000L)
    }

    fun setDebugOverlayEnabled(enabled: Boolean) {
        if (debugOverlayEnabled == enabled) return
        debugOverlayEnabled = enabled
        if (!released.get()) {
            for (w in activeWorkers) {
                w.handler.post {
                    if (released.get()) return@post
                    for (s in slots) {
                        val st = s ?: continue
                        if (st.ownerWorker === w && st.hasValidFrame && !st.waitingForBaseMatch) {
                            renderSlotOnThread(w, st, consumeNewTexImage = false)
                        }
                    }
                }
            }
        }
    }

    fun setSlotTileSpec(slotIndex: Int, spec: TiledTileSpec) {
        val s = slots.getOrNull(slotIndex) ?: return
        val degToRad = (PI / 180.0).toFloat()
        s.activeConfig = s.activeConfig.copy(
            lonMinRad = spec.lonMinDeg * degToRad,
            lonSpanRad = (spec.lonMaxDeg - spec.lonMinDeg).coerceAtLeast(0.5f) * degToRad,
            latMinRad = spec.latMinDeg * degToRad,
            latSpanRad = (spec.latMaxDeg - spec.latMinDeg).coerceAtLeast(0.5f) * degToRad,
            cubeFace = spec.cubeFace,
            tileGridCode = encodeTileGridCode(spec),
        )
    }

    fun setSlotMidTileSpec(slotIndex: Int, midSpec: TiledTileSpec) {
        val s = slots.getOrNull(slotIndex) ?: return
        val degToRad = (PI / 180.0).toFloat()
        s.activeConfig = s.activeConfig.copy(
            midLonMinRad = midSpec.lonMinDeg * degToRad,
            midLonSpanRad = (midSpec.lonMaxDeg - midSpec.lonMinDeg).coerceAtLeast(0.5f) * degToRad,
            midLatMinRad = midSpec.latMinDeg * degToRad,
            midLatSpanRad = (midSpec.latMaxDeg - midSpec.latMinDeg).coerceAtLeast(0.5f) * degToRad,
        )
    }

    /**
     * Atomically advances [slotIndex] to a new hot-swap generation and installs an immutable
     * [SlotConfig] before `codec.flush()`. Any in-flight or pre-flush OES frames from earlier
     * generations are silently drained and never painted onto the new mesh or reported as ready.
     */
    fun beginHotSwap(
        slotIndex: Int,
        spec: TiledTileSpec? = null,
        params: TileFeatherParams = TileFeatherParams.DISABLED,
        midSpec: TiledTileSpec? = null,
        midParams: TileFeatherParams = TileFeatherParams.DISABLED,
        instantOnFirstFrame: Boolean = false,
        fadeDurationMs: Long = PERIPHERAL_FADE_IN_MS,
    ): Long {
        val s = slots.getOrNull(slotIndex) ?: return 0L
        val nextGen = s.swapGenCounter.incrementAndGet()
        s.armedGen = -1L
        s.hasValidFrame = false
        s.meshBoundGen = if (instantOnFirstFrame) nextGen else -1L
        s.notifiedReadyGen = -1L
        s.fadeStartMs = if (instantOnFirstFrame) -1L else 0L

        val prev = s.activeConfig
        val degToRad = (PI / 180.0).toFloat()
        val nextCfg = SlotConfig(
            gen = nextGen,
            params = params,
            midParams = midParams,
            lonMinRad = spec?.let { it.lonMinDeg * degToRad } ?: prev.lonMinRad,
            lonSpanRad = spec?.let { (it.lonMaxDeg - it.lonMinDeg).coerceAtLeast(0.5f) * degToRad } ?: prev.lonSpanRad,
            latMinRad = spec?.let { it.latMinDeg * degToRad } ?: prev.latMinRad,
            latSpanRad = spec?.let { (it.latMaxDeg - it.latMinDeg).coerceAtLeast(0.5f) * degToRad } ?: prev.latSpanRad,
            midLonMinRad = midSpec?.let { it.lonMinDeg * degToRad } ?: prev.midLonMinRad,
            midLonSpanRad = midSpec?.let { (it.lonMaxDeg - it.lonMinDeg).coerceAtLeast(0.5f) * degToRad } ?: prev.midLonSpanRad,
            midLatMinRad = midSpec?.let { it.latMinDeg * degToRad } ?: prev.midLatMinRad,
            midLatSpanRad = midSpec?.let { (it.latMaxDeg - it.latMinDeg).coerceAtLeast(0.5f) * degToRad } ?: prev.midLatSpanRad,
            fadeDurationMs = fadeDurationMs.coerceAtLeast(16L),
            instantOnFirstFrame = instantOnFirstFrame,
            cubeFace = spec?.cubeFace ?: prev.cubeFace,
            tileGridCode = spec?.let { encodeTileGridCode(it) } ?: prev.tileGridCode,
        )
        s.activeConfig = nextCfg
        s.texPtsUs = -1L
        s.waitingForBaseMatch = false
        s.waitBaseStartWallMs = 0L
        s.pass0Culled = false
        s.pass1Culled = false
        s.pass0PendingSwap = false
        s.pass1PendingSwap = false
        s.pendingNotifyGen = -1L
        s.renderedBatchPtsUs = -1L
        if (instantOnFirstFrame) {
            s.armedGen = nextGen
        } else if (!released.get()) {
            val w = s.ownerWorker
            w.handler.post {
                if (!released.get() && s.activeConfig.gen == nextGen && s.meshBoundGen != nextGen) {
                    if (s.armedGen != nextGen) {
                        drainSlotPendingTexImages(s)
                    }
                    s.pass0PendingSwap = false
                    s.pass1PendingSwap = false
                    s.pendingNotifyGen = -1L
                    repeat(2) {
                        clearEglSurfaceTransparent(w, s.outputEglSurface, s.outWidth, s.outHeight)
                        if (s.midOutputEglSurface != EGL14.EGL_NO_SURFACE) {
                            clearEglSurfaceTransparent(w, s.midOutputEglSurface, s.midOutWidth, s.midOutHeight)
                        }
                    }
                }
            }
        }
        return nextGen
    }

    /** Opens the generation gate right as the new tile's first genuine post-flush frame is released. */
    fun armSlotForNewFrame(slotIndex: Int, expectedGen: Long) {
        val s = slots.getOrNull(slotIndex) ?: return
        if (s.activeConfig.gen == expectedGen) {
            s.armedGen = expectedGen
        }
    }

    /**
     * Marks that [slotIndex] entities on the Spatial main thread have finished rebinding to the new
     * tile meshes after the compositor flush window, allowing fade-in & ready notification to begin.
     */
    fun markMeshBound(slotIndex: Int, expectedGen: Long) {
        val s = slots.getOrNull(slotIndex) ?: return
        if (s.activeConfig.gen != expectedGen) return
        s.meshBoundGen = expectedGen
        if (!released.get()) {
            val w = s.ownerWorker
            w.handler.post {
                if (!released.get() && s.activeConfig.gen == expectedGen &&
                    s.armedGen == expectedGen && s.hasValidFrame
                ) {
                    renderSlotOnThread(w, s, consumeNewTexImage = false)
                }
            }
        }
    }

    /**
     * Updates the dome-local gaze unit vector for the circular radial fovea mask and triggers
     * lightweight cached-OES redraws when paused so gaze tracking & fade-ins remain buttery 60 Hz.
     */
    fun updateGazeMask(
        gazeYawDeg: Float,
        gazePitchDeg: Float,
        radialMaskEnabled: Boolean,
        isEyeTracking: Boolean,
        isPaused: Boolean,
        headYawDeg: Float = gazeYawDeg,
        headPitchDeg: Float = gazePitchDeg,
    ) {
        val yawRad = gazeYawDeg * PI / 180.0
        val pitchRad = gazePitchDeg * PI / 180.0
        val cosP = cos(pitchRad)
        val gx = (cosP * sin(yawRad)).toFloat()
        val gy = sin(pitchRad).toFloat()
        val gz = (-cosP * cos(yawRad)).toFloat()

        val hYawRad = headYawDeg * PI / 180.0
        val hPitchRad = headPitchDeg * PI / 180.0
        val hCosP = cos(hPitchRad)
        val hx = (hCosP * sin(hYawRad)).toFloat()
        val hy = sin(hPitchRad).toFloat()
        val hz = (-hCosP * cos(hYawRad)).toFloat()

        val innerDeg = if (isEyeTracking) eyeRadialInnerDeg else HEAD_RADIAL_INNER_DEG
        val outerDeg = if (isEyeTracking) eyeRadialOuterDeg else HEAD_RADIAL_OUTER_DEG
        val nextInnerCos = cos(innerDeg * PI / 180.0).toFloat()
        val nextOuterCos = cos(outerDeg * PI / 180.0).toFloat()

        val modeChanged = (radialEnabled != radialMaskEnabled) ||
            (radialInnerCos != nextInnerCos) ||
            (radialOuterCos != nextOuterCos)
        gazeDirX = gx
        gazeDirY = gy
        gazeDirZ = gz
        headDirX = hx
        headDirY = hy
        headDirZ = hz
        radialInnerCos = nextInnerCos
        radialOuterCos = nextOuterCos
        radialEnabled = radialMaskEnabled
        pipelinePaused = isPaused

        val dotPrev = gx * lastPostedGazeX + gy * lastPostedGazeY + gz * lastPostedGazeZ
        val dotHeadPrev = hx * lastPostedHeadX + hy * lastPostedHeadY + hz * lastPostedHeadZ
        if ((isPaused && (dotPrev < 0.99995f || dotHeadPrev < 0.99995f || modeChanged)) || modeChanged) {
            lastPostedGazeX = gx
            lastPostedGazeY = gy
            lastPostedGazeZ = gz
            lastPostedHeadX = hx
            lastPostedHeadY = hy
            lastPostedHeadZ = hz
            if (!released.get()) {
                for (w in activeWorkers) {
                    if (w.pauseRedrawPending.compareAndSet(false, true)) {
                        w.handler.post {
                            w.pauseRedrawPending.set(false)
                            for (i in 0 until slotCount) {
                                val st = slots[i] ?: continue
                                if (st.ownerWorker === w && st.hasValidFrame && !st.waitingForBaseMatch) {
                                    renderSlotOnThread(w, st, consumeNewTexImage = false)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    fun setSlotFrameCallback(slotIndex: Int, callback: ((Long) -> Unit)?) {
        slots.getOrNull(slotIndex)?.onFrameRendered = callback
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        val cb = vsyncCallback
        val mh = mainHandler
        if (cb != null && mh != null) {
            runCatching {
                mh.post { runCatching { Choreographer.getInstance().removeFrameCallback(cb) } }
            }
        }
        val w1 = worker1
        if (worker1Active && w1 != null) {
            val latch1 = CountDownLatch(1)
            w1.handler.post {
                try {
                    releaseWorkerOnThread(w1, isPrimary = false)
                } catch (t: Throwable) {
                    Log.w(TAG, "Cleanup warning in worker1: ${t.message}")
                } finally {
                    latch1.countDown()
                }
            }
            latch1.await(2, TimeUnit.SECONDS)
            w1.thread.quitSafely()
        } else {
            w1?.thread?.quitSafely()
        }

        val latch0 = CountDownLatch(1)
        worker0.handler.post {
            try {
                releaseWorkerOnThread(worker0, isPrimary = true)
            } catch (t: Throwable) {
                Log.w(TAG, "Cleanup warning in worker0: ${t.message}")
            } finally {
                latch0.countDown()
            }
        }
        latch0.await(3, TimeUnit.SECONDS)
        worker0.thread.quitSafely()
    }

    private fun compileWorkerPrograms(worker: GlWorker) {
        val prog = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        worker.programId = prog
        worker.aPosLoc = GLES20.glGetAttribLocation(prog, "aPos")
        worker.uTexMatrixLoc = GLES20.glGetUniformLocation(prog, "uTexMatrix")
        worker.uTexSamplerLoc = GLES20.glGetUniformLocation(prog, "uTexSampler")
        worker.uTexelSizeLoc = GLES20.glGetUniformLocation(prog, "uTexelSize")
        worker.uFeatherLoc = GLES20.glGetUniformLocation(prog, "uFeather")
        worker.uEyeSplitLoc = GLES20.glGetUniformLocation(prog, "uEyeSplitMode")
        worker.uFeatherEnabledLoc = GLES20.glGetUniformLocation(prog, "uFeatherEnabled")
        worker.uTileSphericalBoundsLoc = GLES20.glGetUniformLocation(prog, "uTileSphericalBounds")
        worker.uGazeDirLoc = GLES20.glGetUniformLocation(prog, "uGazeDir")
        worker.uRadialCosBoundsLoc = GLES20.glGetUniformLocation(prog, "uRadialCosBounds")
        worker.uRadialEnabledLoc = GLES20.glGetUniformLocation(prog, "uRadialEnabled")
        worker.uFadeAlphaLoc = GLES20.glGetUniformLocation(prog, "uFadeAlpha")
        worker.uCubeFaceLoc = GLES20.glGetUniformLocation(prog, "uCubeFace")
        worker.uFaceULoc = GLES20.glGetUniformLocation(prog, "uFaceU")
        worker.uFaceVLoc = GLES20.glGetUniformLocation(prog, "uFaceV")
        worker.uFaceNLoc = GLES20.glGetUniformLocation(prog, "uFaceN")
        worker.uDebugInfoLoc = GLES20.glGetUniformLocation(prog, "uDebugInfo")
        worker.uDebugSyncLoc = GLES20.glGetUniformLocation(prog, "uDebugSync")
        worker.uHdrModeLoc = GLES20.glGetUniformLocation(prog, "uHdrMode")
        worker.uOutputBitsLoc = GLES20.glGetUniformLocation(prog, "uOutputBits")

        if (laplacianMode) {
            val lprog = buildProgram(VERTEX_SHADER, LAPLACIAN_RECONSTRUCT_FS)
            worker.lapProgramId = lprog
            worker.lapPosLoc = GLES20.glGetAttribLocation(lprog, "aPos")
            worker.lapTexSamplerLoc = GLES20.glGetUniformLocation(lprog, "uTexSampler")
            worker.lapBaseSamplerLoc = GLES20.glGetUniformLocation(lprog, "uBaseSampler")
            worker.lapTexMatrixLoc = GLES20.glGetUniformLocation(lprog, "uTexMatrix")
            worker.lapTexelSizeLoc = GLES20.glGetUniformLocation(lprog, "uTexelSize")
            worker.lapBaseTexelSizeLoc = GLES20.glGetUniformLocation(lprog, "uBaseTexelSize")
            worker.lapFeatherLoc = GLES20.glGetUniformLocation(lprog, "uFeather")
            worker.lapEyeSplitLoc = GLES20.glGetUniformLocation(lprog, "uEyeSplitMode")
            worker.lapFeatherEnabledLoc = GLES20.glGetUniformLocation(lprog, "uFeatherEnabled")
            worker.lapPassBoundsLoc = GLES20.glGetUniformLocation(lprog, "uPassSphericalBounds")
            worker.lapGazeDirLoc = GLES20.glGetUniformLocation(lprog, "uGazeDir")
            worker.lapHeadDirLoc = GLES20.glGetUniformLocation(lprog, "uHeadDir")
            worker.lapRadialCosBoundsLoc = GLES20.glGetUniformLocation(lprog, "uRadialCosBounds")
            worker.lapRadialEnabledLoc = GLES20.glGetUniformLocation(lprog, "uRadialEnabled")
            worker.lapFadeAlphaLoc = GLES20.glGetUniformLocation(lprog, "uFadeAlpha")
            worker.lapPassLoc = GLES20.glGetUniformLocation(lprog, "uLaplacianPass")
            worker.lapResidualGainsLoc = GLES20.glGetUniformLocation(lprog, "uResidualGains")
            worker.lapSqrtCompandLoc = GLES20.glGetUniformLocation(lprog, "uSqrtCompand")
            worker.lapBaseHFovRadLoc = GLES20.glGetUniformLocation(lprog, "uBaseHFovRad")
            worker.lapCubeFaceLoc = GLES20.glGetUniformLocation(lprog, "uCubeFace")
            worker.lapFaceULoc = GLES20.glGetUniformLocation(lprog, "uFaceU")
            worker.lapFaceVLoc = GLES20.glGetUniformLocation(lprog, "uFaceV")
            worker.lapFaceNLoc = GLES20.glGetUniformLocation(lprog, "uFaceN")
            worker.lapDebugInfoLoc = GLES20.glGetUniformLocation(lprog, "uDebugInfo")
            worker.lapDebugSyncLoc = GLES20.glGetUniformLocation(lprog, "uDebugSync")
            worker.lapHdrModeLoc = GLES20.glGetUniformLocation(lprog, "uHdrMode")
            worker.lapOutputBitsLoc = GLES20.glGetUniformLocation(lprog, "uOutputBits")
        }
    }

    private fun createSlotsRangeOnWorker(
        worker: GlWorker,
        startIdx: Int,
        endIdx: Int,
        outputSurfaces: List<Surface>,
        midOutputSurfaces: List<Surface>,
    ) {
        val cfg = eglConfig ?: error("Missing eglConfig")
        val count = endIdx - startIdx
        if (count <= 0) return
        val winAttribs = activeWinAttribs
        val texIds = IntArray(count)
        GLES20.glGenTextures(count, texIds, 0)

        for (offset in 0 until count) {
            val i = startIdx + offset
            val outSurface = outputSurfaces.getOrNull(i) ?: continue
            val texId = texIds[offset]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            val st = SurfaceTexture(texId).apply {
                setDefaultBufferSize(tileWidth, tileHeight)
            }
            val inSurf = Surface(st)
            val eglSurf = EGL14.eglCreateWindowSurface(eglDisplay, cfg, outSurface, winAttribs, 0)
            if (eglSurf == EGL14.EGL_NO_SURFACE) error("eglCreateWindowSurface failed for slot $i")
            val outWArr = IntArray(1)
            val outHArr = IntArray(1)
            EGL14.eglQuerySurface(eglDisplay, eglSurf, EGL14.EGL_WIDTH, outWArr, 0)
            EGL14.eglQuerySurface(eglDisplay, eglSurf, EGL14.EGL_HEIGHT, outHArr, 0)
            val slotOutW = outWArr[0].coerceAtLeast(1)
            val slotOutH = outHArr[0].coerceAtLeast(1)
            if (EGL14.eglMakeCurrent(eglDisplay, eglSurf, eglSurf, worker.eglContext)) {
                EGL14.eglSwapInterval(eglDisplay, 0)
            }

            val midOutSurface = if (laplacianMode) midOutputSurfaces.getOrNull(i) else null
            var midOutW = tileWidth
            var midOutH = midTileHeight
            val midEglSurf = if (midOutSurface != null) {
                EGL14.eglCreateWindowSurface(eglDisplay, cfg, midOutSurface, winAttribs, 0).also {
                    if (it == EGL14.EGL_NO_SURFACE) error("eglCreateWindowSurface failed for mid slot $i")
                    val mwArr = IntArray(1)
                    val mhArr = IntArray(1)
                    EGL14.eglQuerySurface(eglDisplay, it, EGL14.EGL_WIDTH, mwArr, 0)
                    EGL14.eglQuerySurface(eglDisplay, it, EGL14.EGL_HEIGHT, mhArr, 0)
                    midOutW = mwArr[0].coerceAtLeast(1)
                    midOutH = mhArr[0].coerceAtLeast(1)
                    if (EGL14.eglMakeCurrent(eglDisplay, it, it, worker.eglContext)) {
                        EGL14.eglSwapInterval(eglDisplay, 0)
                    }
                }
            } else {
                EGL14.EGL_NO_SURFACE
            }
            EGL14.eglMakeCurrent(eglDisplay, worker.pbufferSurface, worker.pbufferSurface, worker.eglContext)

            if (i == 0) {
                Log.i(
                    TAG,
                    "Slot[0] actual EGLWindowSurface size=${slotOutW}x${slotOutH} (requested ${tileWidth}x${tileHeight}), " +
                        "mid=${midOutW}x${midOutH} (laplacian=$laplacianMode)",
                )
            }

            val state = SlotGlState(
                index = i,
                ownerWorker = worker,
                oesTexId = texId,
                surfaceTexture = st,
                inputSurface = inSurf,
                outputEglSurface = eglSurf,
                outWidth = slotOutW,
                outHeight = slotOutH,
                midOutputEglSurface = midEglSurf,
                midOutWidth = midOutW,
                midOutHeight = midOutH,
            )
            slots[i] = state
            st.setOnFrameAvailableListener(
                {
                    state.availableSeq.incrementAndGet()
                    if (!released.get() && state.frameTaskQueued.compareAndSet(false, true)) {
                        worker.handler.post { renderSlotOnThread(worker, state, consumeNewTexImage = true) }
                    }
                },
                worker.handler,
            )
        }
    }

    private fun initWorker0GlOnThread(
        outputSurfaces: List<Surface>,
        baseOutputSurface: Surface?,
        midOutputSurfaces: List<Surface>,
        splitSlot: Int,
    ) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) error("eglGetDisplay failed")
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) error("eglInitialize failed")

        val eglExts = EGL14.eglQueryString(eglDisplay, EGL14.EGL_EXTENSIONS) ?: ""
        val hasFloatCfg = eglExts.contains("EGL_EXT_pixel_format_float")
        val hasColorspace = eglExts.contains("EGL_KHR_gl_colorspace")
        val hasBt2020Hlg = eglExts.contains("EGL_EXT_gl_colorspace_bt2020_hlg")
        val hasBt2020Pq = eglExts.contains("EGL_EXT_gl_colorspace_bt2020_pq")
        val hasScRgb = eglExts.contains("EGL_EXT_gl_colorspace_scrgb_linear")
        Log.i(
            TAG,
            "EGL HDR probe: hdrMode=$hdrMode, floatCfg=$hasFloatCfg, colorspace=$hasColorspace, " +
                "bt2020Hlg=$hasBt2020Hlg, bt2020Pq=$hasBt2020Pq, scRgb=$hasScRgb",
        )

        val cfg8Attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val cfg16fAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 16,
            EGL14.EGL_GREEN_SIZE, 16,
            EGL14.EGL_BLUE_SIZE, 16,
            EGL14.EGL_ALPHA_SIZE, 16,
            EGL_COLOR_COMPONENT_TYPE_EXT, EGL_COLOR_COMPONENT_TYPE_FLOAT_EXT,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )

        data class HdrCandidate(
            val label: String,
            val cfgAttribs: IntArray,
            val winAttribs: IntArray,
            val outputBits: Float,
            val directHdr: Boolean,
        )

        val candidates = ArrayList<HdrCandidate>(4)
        if (hdrMode != HDR_MODE_SDR) {
            val wantPq = hdrMode == HDR_MODE_PQ
            val csExt = if (wantPq) EGL_GL_COLORSPACE_BT2020_PQ_EXT else EGL_GL_COLORSPACE_BT2020_HLG_EXT
            val csName = if (wantPq) "BT2020_PQ" else "BT2020_HLG"
            val hasReqCs = hasColorspace && (if (wantPq) hasBt2020Pq else hasBt2020Hlg)
            val csWinAttribs = intArrayOf(EGL_GL_COLORSPACE_KHR, csExt, EGL14.EGL_NONE)
            if (hasFloatCfg && hasReqCs) {
                candidates += HdrCandidate("RGBA16F+$csName", cfg16fAttribs, csWinAttribs, 16f, true)
            }
            if (hasFloatCfg) {
                candidates += HdrCandidate("RGBA16F+NONE", cfg16fAttribs, intArrayOf(EGL14.EGL_NONE), 16f, false)
            }
            // Note: do NOT treat RGBA8+BT2020_HLG/PQ as directHdr on PICO OS 6, because SurfaceRenderTexture
            // is composited into PXRSurfaceControlPingPongBuffer as V0_SRGB; passing HLG straight through
            // an 8-bit sRGB surface drops diffuse white to ~50% luminance and lifts blacks into grey haze.
        }
        candidates += HdrCandidate("RGBA8+NONE", cfg8Attribs, intArrayOf(EGL14.EGL_NONE), 8f, false)

        val testSurface = baseOutputSurface ?: outputSurfaces.firstOrNull()
        var chosenCfg: EGLConfig? = null
        var chosenCtx: EGLContext = EGL14.EGL_NO_CONTEXT
        var chosenPbuf: EGLSurface = EGL14.EGL_NO_SURFACE
        var chosenGlMajor = 3
        var chosenCand: HdrCandidate? = null

        val pbufAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        for (cand in candidates) {
            val cfgs = arrayOfNulls<EGLConfig>(1)
            val nCfgs = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, cand.cfgAttribs, 0, cfgs, 0, 1, nCfgs, 0) || nCfgs[0] <= 0) {
                continue
            }
            val cCfg = cfgs[0] ?: continue
            var cMajor = 3
            var cCtx = EGL14.EGL_NO_CONTEXT
            try {
                cCtx = EGL14.eglCreateContext(
                    eglDisplay,
                    cCfg,
                    EGL14.EGL_NO_CONTEXT,
                    intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE),
                    0,
                )
                if (cCtx == EGL14.EGL_NO_CONTEXT) {
                    cMajor = 2
                    cCtx = EGL14.eglCreateContext(
                        eglDisplay,
                        cCfg,
                        EGL14.EGL_NO_CONTEXT,
                        intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
                        0,
                    )
                }
                if (cCtx == EGL14.EGL_NO_CONTEXT) continue
                val cPbuf = EGL14.eglCreatePbufferSurface(eglDisplay, cCfg, pbufAttribs, 0)
                if (cPbuf == EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroyContext(eglDisplay, cCtx)
                    continue
                }
                if (testSurface != null) {
                    val probeWin = EGL14.eglCreateWindowSurface(eglDisplay, cCfg, testSurface, cand.winAttribs, 0)
                    if (probeWin == EGL14.EGL_NO_SURFACE) {
                        Log.w(TAG, "HDR candidate ${cand.label} rejected at eglCreateWindowSurface (err=0x${Integer.toHexString(EGL14.eglGetError())})")
                        EGL14.eglDestroySurface(eglDisplay, cPbuf)
                        EGL14.eglDestroyContext(eglDisplay, cCtx)
                        continue
                    }
                    val okMake = EGL14.eglMakeCurrent(eglDisplay, probeWin, probeWin, cCtx)
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    EGL14.eglDestroySurface(eglDisplay, probeWin)
                    if (!okMake) {
                        Log.w(TAG, "HDR candidate ${cand.label} rejected at eglMakeCurrent")
                        EGL14.eglDestroySurface(eglDisplay, cPbuf)
                        EGL14.eglDestroyContext(eglDisplay, cCtx)
                        continue
                    }
                }
                chosenCfg = cCfg
                chosenCtx = cCtx
                chosenPbuf = cPbuf
                chosenGlMajor = cMajor
                chosenCand = cand
                break
            } catch (t: Throwable) {
                Log.w(TAG, "HDR candidate ${cand.label} threw: ${t.message}")
                if (cCtx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, cCtx)
            }
        }

        val cfg = chosenCfg ?: error("eglChooseConfig failed")
        val candFinal = chosenCand!!
        eglConfig = cfg
        worker0.eglContext = chosenCtx
        worker0.pbufferSurface = chosenPbuf
        glMajorVersion = chosenGlMajor
        activeWinAttribs = candFinal.winAttribs
        activeOutputBits = candFinal.outputBits
        activeDirectHdr = candFinal.directHdr
        Log.i(
            TAG,
            "HDR EGL negotiated: config=${candFinal.label}, outputBits=$activeOutputBits, " +
                "directHdr=$activeDirectHdr, shaderHdrMode=$effectiveShaderHdrMode",
        )

        if (!EGL14.eglMakeCurrent(eglDisplay, worker0.pbufferSurface, worker0.pbufferSurface, worker0.eglContext)) {
            error("eglMakeCurrent(pbuffer) failed")
        }

        compileWorkerPrograms(worker0)

        val winAttribs = activeWinAttribs
        if (laplacianMode && baseOutputSurface != null && baseWidth > 0 && baseHeight > 0) {
            basePassProgramId = buildProgram(VERTEX_SHADER, BASE_PASSTHROUGH_FS)
            bpPosLoc = GLES20.glGetAttribLocation(basePassProgramId, "aPos")
            bpTexMatrixLoc = GLES20.glGetUniformLocation(basePassProgramId, "uTexMatrix")
            bpTexSamplerLoc = GLES20.glGetUniformLocation(basePassProgramId, "uTexSampler")

            baseBlitProgramId = buildProgram(VERTEX_SHADER, BASE_BLIT_2D_FS)
            bbPosLoc = GLES20.glGetAttribLocation(baseBlitProgramId, "aPos")
            bbTexSamplerLoc = GLES20.glGetUniformLocation(baseBlitProgramId, "uTexSampler")
            bbHdrModeLoc = GLES20.glGetUniformLocation(baseBlitProgramId, "uHdrMode")
            bbOutputBitsLoc = GLES20.glGetUniformLocation(baseBlitProgramId, "uOutputBits")

            baseOesColorCompProgramId = buildProgram(VERTEX_SHADER, BASE_OES_COLOR_COMP_FS)
            bocPosLoc = GLES20.glGetAttribLocation(baseOesColorCompProgramId, "aPos")
            bocTexMatrixLoc = GLES20.glGetUniformLocation(baseOesColorCompProgramId, "uTexMatrix")
            bocTexSamplerLoc = GLES20.glGetUniformLocation(baseOesColorCompProgramId, "uTexSampler")
            bocHdrModeLoc = GLES20.glGetUniformLocation(baseOesColorCompProgramId, "uHdrMode")
            bocOutputBitsLoc = GLES20.glGetUniformLocation(baseOesColorCompProgramId, "uOutputBits")

            val bTex = IntArray(1)
            GLES20.glGenTextures(1, bTex, 0)
            baseOesTexId = bTex[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, baseOesTexId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            val bst = SurfaceTexture(baseOesTexId).apply {
                setDefaultBufferSize(baseWidth, baseHeight)
            }
            baseSurfaceTexture = bst
            baseInputSurface = Surface(bst)
            baseOutputEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, cfg, baseOutputSurface, winAttribs, 0)
            if (baseOutputEglSurface == EGL14.EGL_NO_SURFACE) error("eglCreateWindowSurface failed for shared Base")
            val bwArr = IntArray(1)
            val bhArr = IntArray(1)
            EGL14.eglQuerySurface(eglDisplay, baseOutputEglSurface, EGL14.EGL_WIDTH, bwArr, 0)
            EGL14.eglQuerySurface(eglDisplay, baseOutputEglSurface, EGL14.EGL_HEIGHT, bhArr, 0)
            actualBaseOutWidth = bwArr[0].coerceAtLeast(1)
            actualBaseOutHeight = bhArr[0].coerceAtLeast(1)
            if (EGL14.eglMakeCurrent(eglDisplay, baseOutputEglSurface, baseOutputEglSurface, worker0.eglContext)) {
                EGL14.eglSwapInterval(eglDisplay, 0)
                EGL14.eglMakeCurrent(eglDisplay, worker0.pbufferSurface, worker0.pbufferSurface, worker0.eglContext)
            }

            val maxTexArr = IntArray(1)
            val maxVpArr = IntArray(2)
            val maxUnitsArr = IntArray(1)
            GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxTexArr, 0)
            GLES20.glGetIntegerv(GLES20.GL_MAX_VIEWPORT_DIMS, maxVpArr, 0)
            GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_IMAGE_UNITS, maxUnitsArr, 0)
            val renderer = GLES20.glGetString(GLES20.GL_RENDERER) ?: "unknown"
            val glVersion = GLES20.glGetString(GLES20.GL_VERSION) ?: "unknown"
            val maxDim = min(maxTexArr[0].coerceAtLeast(2048), maxVpArr[0].coerceAtLeast(2048))
            if (laplacianAbsoluteLuma) {
                // abs_v3 tiles only sample chroma (baseRgb - baseY) from Base FBO; 4:2:0 chroma is natively half-res!
                baseFboWidth = (baseWidth / 2).coerceIn(1024, maxDim)
                baseFboHeight = (baseHeight / 2).coerceIn(512, maxDim)
            } else {
                baseFboWidth = baseWidth.coerceAtMost(maxDim)
                baseFboHeight = baseHeight.coerceAtMost(maxDim)
            }

            GLES20.glGenTextures(BASE_RING_SIZE, baseRgbaTexIds, 0)
            GLES20.glGenFramebuffers(BASE_RING_SIZE, baseRgbaFboIds, 0)

            val extensions = GLES20.glGetString(GLES20.GL_EXTENSIONS) ?: ""
            val supportsHalfFloatColor =
                glMajorVersion >= 3 && (
                    extensions.contains("GL_EXT_color_buffer_half_float") ||
                        extensions.contains("GL_EXT_color_buffer_float") ||
                        glVersion.contains("OpenGL ES 3.2") ||
                        glVersion.contains("OpenGL ES 3.1")
                    )

            fun setupBaseRingSlot(slotIdx: Int, internalFmt: Int, texType: Int): Boolean {
                val texId = baseRgbaTexIds[slotIdx]
                val fboId = baseRgbaFboIds[slotIdx]
                while (GLES20.glGetError() != GLES20.GL_NO_ERROR) {
                    // Drain stale GL errors before probing FBO format
                }
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexImage2D(
                    GLES20.GL_TEXTURE_2D,
                    0,
                    internalFmt,
                    baseFboWidth,
                    baseFboHeight,
                    0,
                    GLES20.GL_RGBA,
                    texType,
                    null,
                )
                val texErr = GLES20.glGetError()
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
                if (texErr != GLES20.GL_NO_ERROR) return false
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
                GLES20.glFramebufferTexture2D(
                    GLES20.GL_FRAMEBUFFER,
                    GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D,
                    texId,
                    0,
                )
                val probeStatus = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                return probeStatus == GLES20.GL_FRAMEBUFFER_COMPLETE
            }

            // Prefer 32-bit RGB10_A2 (full 10-bit color precision, 50% less VRAM bandwidth than RGBA16F)
            val (chosenFmt, chosenType, baseFboFmt) = when {
                glMajorVersion >= 3 && setupBaseRingSlot(0, GLES30.GL_RGB10_A2, GLES30.GL_UNSIGNED_INT_2_10_10_10_REV) ->
                    Triple(GLES30.GL_RGB10_A2, GLES30.GL_UNSIGNED_INT_2_10_10_10_REV, "RGB10_A2")
                supportsHalfFloatColor && setupBaseRingSlot(0, GLES30.GL_RGBA16F, GLES30.GL_HALF_FLOAT) ->
                    Triple(GLES30.GL_RGBA16F, GLES30.GL_HALF_FLOAT, "RGBA16F")
                setupBaseRingSlot(0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE) ->
                    Triple(GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, "RGBA8")
                else -> error("Base RGBA FBO incomplete for all formats")
            }
            for (rIdx in 1 until BASE_RING_SIZE) {
                if (!setupBaseRingSlot(rIdx, chosenFmt, chosenType)) {
                    error("Base RGBA FBO ring slot $rIdx incomplete for $baseFboFmt")
                }
            }

            bst.setOnFrameAvailableListener(
                {
                    baseAvailableSeq.incrementAndGet()
                    if (!released.get() && baseTaskQueued.compareAndSet(false, true)) {
                        worker0.handler.post { renderBaseOnThread() }
                    }
                },
                worker0.handler,
            )
            Log.i(
                TAG,
                "Initialized Laplacian shared Base OES: actualEGL=${actualBaseOutWidth}x${actualBaseOutHeight} " +
                    "(requested ${baseWidth}x${baseHeight}, baseFbo=${baseFboWidth}x${baseFboHeight}x$BASE_RING_SIZE, fboFmt=$baseFboFmt, " +
                    "mode=${when { laplacianAbsoluteLuma -> "abs_v3"; laplacianSqrtCompanded -> "sqrt_v2"; else -> "lin_v1" }}, gHi=$residualGainHi, gMid=$residualGainMid, " +
                    "renderer='$renderer', gl='$glVersion', maxTex=${maxTexArr[0]}, maxVp=${maxVpArr[0]}x${maxVpArr[1]}, maxUnits=${maxUnitsArr[0]})",
            )
        }

        createSlotsRangeOnWorker(worker0, 0, splitSlot.coerceAtMost(slotCount), outputSurfaces, midOutputSurfaces)
    }

    private fun initWorker1SharedGlOnThread(
        worker: GlWorker,
        outputSurfaces: List<Surface>,
        midOutputSurfaces: List<Surface>,
        splitSlot: Int,
    ): Boolean {
        val cfg = eglConfig ?: return false
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || worker0.eglContext == EGL14.EGL_NO_CONTEXT) return false
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, glMajorVersion, EGL14.EGL_NONE)
        val sharedCtx = EGL14.eglCreateContext(eglDisplay, cfg, worker0.eglContext, ctxAttribs, 0)
        if (sharedCtx == EGL14.EGL_NO_CONTEXT) return false
        worker.eglContext = sharedCtx

        val pbufAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        val pbuf = EGL14.eglCreatePbufferSurface(eglDisplay, cfg, pbufAttribs, 0)
        if (pbuf == EGL14.EGL_NO_SURFACE) return false
        worker.pbufferSurface = pbuf
        if (!EGL14.eglMakeCurrent(eglDisplay, pbuf, pbuf, sharedCtx)) return false

        compileWorkerPrograms(worker)
        createSlotsRangeOnWorker(worker, splitSlot, slotCount, outputSurfaces, midOutputSurfaces)
        return true
    }

    private fun clearEglSurfaceTransparent(worker: GlWorker, surface: EGLSurface, width: Int, height: Int) {
        if (surface == EGL14.EGL_NO_SURFACE || eglDisplay == EGL14.EGL_NO_DISPLAY || worker.eglContext == EGL14.EGL_NO_CONTEXT) return
        if (!EGL14.eglMakeCurrent(eglDisplay, surface, surface, worker.eglContext)) return
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, width.coerceAtLeast(1), height.coerceAtLeast(1))
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glClearColor(0f, 0f, 0f, 0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        EGL14.eglSwapBuffers(eglDisplay, surface)
    }

    private fun drainSlotPendingTexImages(state: SlotGlState): Boolean {
        var updated = false
        val targetSeq = state.availableSeq.get()
        while (state.consumedSeq < targetSeq) {
            try {
                state.surfaceTexture.updateTexImage()
                state.surfaceTexture.getTransformMatrix(state.stMatrix)
                val tsNs = state.surfaceTexture.timestamp
                if (tsNs > 0L) {
                    state.texPtsUs = tsNs / 1000L
                }
                state.consumedSeq++
                updated = true
            } catch (_: Throwable) {
                break
            }
        }
        return updated
    }

    private fun maybeLogGlPerf(worker: GlWorker, nowMs: Long) {
        if (worker.workerIndex != 0) return
        if (lastPerfLogMs == 0L) {
            lastPerfLogMs = nowMs
            return
        }
        if (nowMs - lastPerfLogMs < 5_000L) return
        lastPerfLogMs = nowMs
        val sc = perfSlotCount.getAndSet(0L)
        val stNs = perfSlotTotalNs.getAndSet(0L)
        val stale = perfDroppedStale.getAndSet(0L)
        val culled = perfCulledPasses.getAndSet(0L)
        val deferred = perfDeferredForBase.getAndSet(0L)
        val behind = perfSkippedBehindBase.getAndSet(0L)
        val fallback = perfDesyncFallback.getAndSet(0L)
        val scissor = perfScissorSaved.getAndSet(0L)
        val atomicCommits = perfAtomicCommits.getAndSet(0L)
        val atomicMaxSwapUs = perfAtomicMaxSwapUs.getAndSet(0L)
        val atomicPartial = perfAtomicPartial.getAndSet(0L)
        val vsyncWait = perfVsyncDeferred.getAndSet(0L)
        val avgBaseMs = if (perfBaseCount > 0) (perfBaseTotalNs / perfBaseCount) / 1_000_000.0 else 0.0
        val avgSlotMs = if (sc > 0L) (stNs / sc) / 1_000_000.0 else 0.0
        Log.i(
            TAG,
            "GL perf (5s): workers=${activeWorkers.size}, base=${"%.2f".format(avgBaseMs)}ms (${perfBaseCount}f), " +
                "slot=${"%.2f".format(avgSlotMs)}ms (${sc}f), droppedStale=$stale, " +
                "culled=$culled, scissor=$scissor, deferred=$deferred, behind=$behind, fallback=$fallback, " +
                "atomic=$atomicCommits(maxSwap=${atomicMaxSwapUs}us, partial=$atomicPartial, vsyncWait=$vsyncWait)",
        )
        perfBaseCount = 0
        perfBaseTotalNs = 0L
    }

    private fun renderBaseOnThread() {
        baseTaskQueued.set(false)
        if (released.get() || baseOutputEglSurface == EGL14.EGL_NO_SURFACE) return
        val bst = baseSurfaceTexture ?: return
        if (!EGL14.eglMakeCurrent(eglDisplay, baseOutputEglSurface, baseOutputEglSurface, worker0.eglContext)) return

        val startNs = SystemClock.elapsedRealtimeNanos()
        var updated = false
        val targetSeq = baseAvailableSeq.get()
        while (baseConsumedSeq < targetSeq) {
            try {
                bst.updateTexImage()
                bst.getTransformMatrix(baseStMatrix)
                val tsNs = bst.timestamp
                if (tsNs > 0L) {
                    baseTexPtsUs = tsNs / 1000L
                }
                baseConsumedSeq++
                updated = true
            } catch (_: Throwable) {
                break
            }
        }
        if (!updated) return
        val wasUninitialized = !baseHasValidFrame
        if (useAtomicBatch && hasPendingBatchSwaps()) {
            commitPendingBatchOnThread(force = true)
            EGL14.eglMakeCurrent(eglDisplay, baseOutputEglSurface, baseOutputEglSurface, worker0.eglContext)
        }

        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_CULL_FACE)

        // Pass A: decode 10-bit OES Base frame into rotating 3-slot Ping-Pong Texture2D ring
        val writeIdx = baseWriteCursor
        val writeFboId = baseRgbaFboIds[writeIdx]
        val writeTexId = baseRgbaTexIds[writeIdx]
        if (writeFboId != 0) {
            baseWriteCursor = (writeIdx + 1) % BASE_RING_SIZE
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, writeFboId)
            GLES20.glViewport(0, 0, baseFboWidth, baseFboHeight)
            GLES20.glClearColor(0f, 0f, 0f, 0f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glUseProgram(basePassProgramId)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, baseOesTexId)
            GLES20.glUniform1i(bpTexSamplerLoc, 0)
            GLES20.glUniformMatrix4fv(bpTexMatrixLoc, 1, false, baseStMatrix, 0)
            worker0.quadBuffer.position(0)
            GLES20.glEnableVertexAttribArray(bpPosLoc)
            GLES20.glVertexAttribPointer(bpPosLoc, 2, GLES20.GL_FLOAT, false, 0, worker0.quadBuffer)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(bpPosLoc)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

            val w1 = worker1
            if (w1 != null && worker1Active) {
                synchronized(baseSyncLock) {
                    val prevSync = basePingPongFences[writeIdx]
                    if (prevSync != 0L && glMajorVersion >= 3) {
                        GLES30.glDeleteSync(prevSync)
                        basePingPongFences[writeIdx] = 0L
                    }
                    val newSync = if (glMajorVersion >= 3) {
                        GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
                    } else {
                        0L
                    }
                    GLES20.glFlush()
                    basePingPongFences[writeIdx] = newSync
                    baseSnapshot = BaseFrameSnapshot(writeTexId, baseTexPtsUs, writeIdx, newSync)
                }
            } else {
                baseSnapshot = BaseFrameSnapshot(writeTexId, baseTexPtsUs, writeIdx, 0L)
            }
            baseHasValidFrame = true

            // Wake shared worker1 BEFORE Pass B when active
            if (worker1Active && w1 != null) {
                if (wasUninitialized) {
                    w1.forceWakePending.set(true)
                }
                if (w1.wakeQueued.compareAndSet(false, true)) {
                    w1.handler.post {
                        w1.wakeQueued.set(false)
                        val forceWake = w1.forceWakePending.getAndSet(false)
                        flushWaitingSlotsOnWorker(w1, forceAll = forceWake, nowMs = SystemClock.elapsedRealtime())
                    }
                }
            }
        }

        // Pass B: full-resolution Base Dome output (when FBO is half-res chroma cache, draw straight from full-res OES)
        GLES20.glViewport(0, 0, actualBaseOutWidth, actualBaseOutHeight)
        GLES20.glClearColor(0f, 0f, 0f, 0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val useDirectFullResBase = frameDurationUs > 13_000L &&
            (baseFboWidth < actualBaseOutWidth || baseFboHeight < actualBaseOutHeight) &&
            baseOesColorCompProgramId != 0
        if (!useDirectFullResBase && writeTexId != 0 && baseBlitProgramId != 0) {
            GLES20.glUseProgram(baseBlitProgramId)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, writeTexId)
            GLES20.glUniform1i(bbTexSamplerLoc, 0)
            GLES20.glUniform1i(bbHdrModeLoc, effectiveShaderHdrMode)
            GLES20.glUniform1f(bbOutputBitsLoc, activeOutputBits)
            worker0.quadBuffer.position(0)
            GLES20.glEnableVertexAttribArray(bbPosLoc)
            GLES20.glVertexAttribPointer(bbPosLoc, 2, GLES20.GL_FLOAT, false, 0, worker0.quadBuffer)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(bbPosLoc)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        } else {
            val prog = if (baseOesColorCompProgramId != 0) baseOesColorCompProgramId else basePassProgramId
            val posLoc = if (baseOesColorCompProgramId != 0) bocPosLoc else bpPosLoc
            val texLoc = if (baseOesColorCompProgramId != 0) bocTexSamplerLoc else bpTexSamplerLoc
            val matLoc = if (baseOesColorCompProgramId != 0) bocTexMatrixLoc else bpTexMatrixLoc
            GLES20.glUseProgram(prog)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, baseOesTexId)
            GLES20.glUniform1i(texLoc, 0)
            GLES20.glUniformMatrix4fv(matLoc, 1, false, baseStMatrix, 0)
            if (prog == baseOesColorCompProgramId) {
                GLES20.glUniform1i(bocHdrModeLoc, effectiveShaderHdrMode)
                GLES20.glUniform1f(bocOutputBitsLoc, activeOutputBits)
            }
            worker0.quadBuffer.position(0)
            GLES20.glEnableVertexAttribArray(posLoc)
            GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 0, worker0.quadBuffer)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(posLoc)
        }

        if (!loggedBaseDiag) {
            loggedBaseDiag = true
            val glErr = GLES20.glGetError()
            Log.i(
                TAG,
                "Base first render diag: glErr=0x${Integer.toHexString(glErr)}, baseTsUs=$baseTexPtsUs, baseStMatrix=${baseStMatrix.joinToString(",") { "%.4f".format(it) }}",
            )
        }
        if (useAtomicBatch) {
            GLES20.glFlush()
        }
        val nowEndMs = SystemClock.elapsedRealtime()
        if (useAtomicBatch && !wasUninitialized) {
            basePendingSwap = true
            batchPtsUs = baseTexPtsUs
            batchStartMs = nowEndMs
        } else {
            EGL14.eglSwapBuffers(eglDisplay, baseOutputEglSurface)
        }

        baseHasValidFrame = true
        perfBaseCount++
        perfBaseTotalNs += (SystemClock.elapsedRealtimeNanos() - startNs)
        maybeLogGlPerf(worker0, nowEndMs)

        if (useAtomicBatch) {
            flushAndDrainSlotsForBaseOnWorker(worker0, forceAll = wasUninitialized, nowMs = nowEndMs)
            if (hasPendingBatchSwaps()) {
                if (areAllReadySlotsDrawnForBatch(batchPtsUs)) {
                    commitPendingBatchOnThread(force = false)
                } else if (!batchTimeoutPosted) {
                    batchTimeoutPosted = true
                    val timeoutMs = if (frameDurationUs <= 13_000L) BATCH_COMMIT_TIMEOUT_90HZ_MS else BATCH_COMMIT_TIMEOUT_MS
                    worker0.handler.postDelayed(batchTimeoutRunnable, timeoutMs)
                }
            }
        } else {
            flushWaitingSlotsOnWorker(worker0, forceAll = wasUninitialized, nowMs = nowEndMs)
        }
    }

    private fun hasPendingBatchSwaps(): Boolean {
        if (basePendingSwap) return true
        for (i in 0 until slotCount) {
            val st = slots[i] ?: continue
            if (st.pass0PendingSwap || st.pass1PendingSwap) return true
        }
        return false
    }

    private fun areAllReadySlotsDrawnForBatch(targetPtsUs: Long): Boolean {
        if (targetPtsUs < 0L) return false
        for (i in 0 until slotCount) {
            val st = slots[i] ?: continue
            val cfg = st.activeConfig
            val meshBound = cfg.instantOnFirstFrame || st.meshBoundGen == cfg.gen
            if (st.hasValidFrame && st.armedGen == cfg.gen && meshBound && !st.pass0Culled && st.texPtsUs >= 0L) {
                if (st.renderedBatchPtsUs != targetPtsUs) return false
            }
        }
        return true
    }

    private fun updateMaxAtomicSwapUs(swapUs: Long) {
        while (true) {
            val prev = perfAtomicMaxSwapUs.get()
            if (swapUs <= prev || perfAtomicMaxSwapUs.compareAndSet(prev, swapUs)) break
        }
    }

    private fun commitPendingBatchOnThread(force: Boolean) {
        if (batchTimeoutPosted) {
            worker0.handler.removeCallbacks(batchTimeoutRunnable)
            batchTimeoutPosted = false
        }
        if (!hasPendingBatchSwaps()) {
            batchPtsUs = -1L
            return
        }
        if (!force && !pipelinePaused) {
            val isHighFps = frameDurationUs <= 13_000L
            val waitNs = computeVsyncGuardWaitNs(
                nowNs = System.nanoTime(),
                lastVsyncNs = vsyncLastNs,
                periodNs = vsyncPeriodNs,
                guardBeforeNs = if (isHighFps) 650_000L else 1_000_000L,
                guardAfterNs = if (isHighFps) 350_000L else 600_000L,
            )
            if (waitNs > 0L) {
                perfVsyncDeferred.incrementAndGet()
                LockSupport.parkNanos(waitNs)
            }
        }
        val swapStartNs = SystemClock.elapsedRealtimeNanos()
        GLES20.glFlush()

        if (basePendingSwap) {
            basePendingSwap = false
            if (baseOutputEglSurface != EGL14.EGL_NO_SURFACE &&
                EGL14.eglMakeCurrent(eglDisplay, baseOutputEglSurface, baseOutputEglSurface, worker0.eglContext)
            ) {
                EGL14.eglSwapBuffers(eglDisplay, baseOutputEglSurface)
            }
        }
        for (i in 0 until slotCount) {
            val st = slots[i] ?: continue
            if (st.ownerWorker !== worker0) continue
            if (st.pass0PendingSwap) {
                st.pass0PendingSwap = false
                if (EGL14.eglMakeCurrent(eglDisplay, st.outputEglSurface, st.outputEglSurface, worker0.eglContext)) {
                    EGL14.eglSwapBuffers(eglDisplay, st.outputEglSurface)
                }
            }
            if (st.pass1PendingSwap) {
                st.pass1PendingSwap = false
                if (st.midOutputEglSurface != EGL14.EGL_NO_SURFACE &&
                    EGL14.eglMakeCurrent(eglDisplay, st.midOutputEglSurface, st.midOutputEglSurface, worker0.eglContext)
                ) {
                    EGL14.eglSwapBuffers(eglDisplay, st.midOutputEglSurface)
                }
            }
            val notifyGen = st.pendingNotifyGen
            if (notifyGen >= 0L) {
                st.pendingNotifyGen = -1L
                val cfg = st.activeConfig
                if (cfg.gen == notifyGen && st.armedGen == notifyGen && st.notifiedReadyGen != notifyGen) {
                    st.notifiedReadyGen = notifyGen
                    st.onFrameRendered?.invoke(notifyGen)
                }
            }
        }
        val swapBurstUs = ((SystemClock.elapsedRealtimeNanos() - swapStartNs) / 1000L).coerceAtLeast(0L)
        perfAtomicCommits.incrementAndGet()
        updateMaxAtomicSwapUs(swapBurstUs)
        batchPtsUs = -1L
    }

    private fun flushAndDrainSlotsForBaseOnWorker(worker: GlWorker, forceAll: Boolean, nowMs: Long) {
        if (released.get()) return
        val curBasePtsUs = baseSnapshot.ptsUs
        for (i in 0 until slotCount) {
            val st = slots[i] ?: continue
            if (st.ownerWorker !== worker) continue
            val cfg = st.activeConfig
            var drainedNew = false
            if (st.availableSeq.get() > st.consumedSeq) {
                if (drainSlotPendingTexImages(st)) {
                    if (st.activeConfig.gen != cfg.gen || st.armedGen != cfg.gen) {
                        perfDroppedStale.incrementAndGet()
                        continue
                    }
                    st.hasValidFrame = true
                    val mb = cfg.instantOnFirstFrame || st.meshBoundGen == cfg.gen
                    if (mb && st.fadeStartMs == 0L) {
                        st.fadeStartMs = nowMs
                    }
                    drainedNew = true
                }
            }
            if (!st.hasValidFrame || st.armedGen != cfg.gen) continue
            val timedOut = st.waitingForBaseMatch && (nowMs - st.waitBaseStartWallMs) >= FRAME_PTS_WAIT_TIMEOUT_MS
            val ptsMatch = curBasePtsUs < 0L || st.texPtsUs < 0L || abs(st.texPtsUs - curBasePtsUs) <= FRAME_PTS_MATCH_TOL_US
            val readyToDraw = forceAll || (st.waitingForBaseMatch && (ptsMatch || timedOut)) || (drainedNew && ptsMatch)
            if (readyToDraw) {
                st.waitingForBaseMatch = false
                if (timedOut) perfDesyncFallback.incrementAndGet()
                renderSlotOnThread(worker, st, consumeNewTexImage = false)
            } else if (drainedNew && curBasePtsUs >= 0L && st.texPtsUs >= 0L) {
                val diffUs = st.texPtsUs - curBasePtsUs
                if (diffUs in (FRAME_PTS_MATCH_TOL_US + 1L)..FRAME_PTS_GATE_MAX_DIFF_US) {
                    if (!st.waitingForBaseMatch) {
                        st.waitingForBaseMatch = true
                        st.waitBaseStartWallMs = nowMs
                    }
                    perfDeferredForBase.incrementAndGet()
                } else if (diffUs in (-FRAME_PTS_GATE_MAX_DIFF_US) until (-FRAME_PTS_MATCH_TOL_US)) {
                    st.waitingForBaseMatch = false
                    perfSkippedBehindBase.incrementAndGet()
                }
            }
        }
    }

    private fun flushWaitingSlotsOnWorker(worker: GlWorker, forceAll: Boolean, nowMs: Long) {
        if (released.get()) return
        val curBasePtsUs = baseSnapshot.ptsUs
        for (i in 0 until slotCount) {
            val st = slots[i] ?: continue
            if (st.ownerWorker !== worker) continue
            val cfg = st.activeConfig
            if (!st.hasValidFrame || st.armedGen != cfg.gen) continue
            val timedOut = st.waitingForBaseMatch && (nowMs - st.waitBaseStartWallMs) >= FRAME_PTS_WAIT_TIMEOUT_MS
            val matchedNow = st.waitingForBaseMatch && (
                curBasePtsUs < 0L || st.texPtsUs < 0L ||
                    abs(st.texPtsUs - curBasePtsUs) <= FRAME_PTS_MATCH_TOL_US ||
                    timedOut
                )
            if (forceAll || matchedNow) {
                st.waitingForBaseMatch = false
                if (timedOut) perfDesyncFallback.incrementAndGet()
                renderSlotOnThread(worker, st, consumeNewTexImage = false)
            }
        }
    }

    private fun isSlotMidRingRedundant(slotIndex: Int, cfg: SlotConfig): Boolean {
        if (slotCount < 6 || cfg.cubeFace !in 0..5) return false
        val others = ArrayList<FloatArray>(slotCount - 1)
        for (i in 0 until slotCount) {
            if (i == slotIndex) continue
            val other = slots[i] ?: continue
            val oCfg = other.activeConfig
            if (other.hasValidFrame &&
                other.armedGen == oCfg.gen &&
                other.meshBoundGen == oCfg.gen &&
                !other.waitingForBaseMatch &&
                oCfg.cubeFace == cfg.cubeFace &&
                oCfg.midParams.enabled
            ) {
                others += floatArrayOf(
                    oCfg.cubeFace.toFloat(),
                    oCfg.midLonMinRad,
                    oCfg.midLonSpanRad,
                    oCfg.midLatMinRad,
                    oCfg.midLatSpanRad,
                )
            }
        }
        if (others.size < 2) return false
        return isMidRingCoveredBySameFaceNeighbors(
            cubeFace = cfg.cubeFace,
            midLonMinRad = cfg.midLonMinRad,
            midLonSpanRad = cfg.midLonSpanRad,
            midLatMinRad = cfg.midLatMinRad,
            midLatSpanRad = cfg.midLatSpanRad,
            otherBounds = others,
        )
    }

    private fun renderSlotOnThread(worker: GlWorker, state: SlotGlState, consumeNewTexImage: Boolean) {
        if (consumeNewTexImage) {
            state.frameTaskQueued.set(false)
        }
        if (released.get() || worker.eglContext == EGL14.EGL_NO_CONTEXT) return
        if (EGL14.eglGetCurrentContext() != worker.eglContext) {
            if (!EGL14.eglMakeCurrent(eglDisplay, worker.pbufferSurface, worker.pbufferSurface, worker.eglContext)) {
                return
            }
        }
        val cfg = state.activeConfig
        val nowMs = SystemClock.elapsedRealtime()
        val startNs = SystemClock.elapsedRealtimeNanos()
        val meshBound = cfg.instantOnFirstFrame || state.meshBoundGen == cfg.gen

        if (consumeNewTexImage) {
            if (!drainSlotPendingTexImages(state)) {
                return
            }
            if (state.activeConfig.gen != cfg.gen || state.armedGen != cfg.gen) {
                // Stale pre-flush or superseded-generation frame: drained silently, NEVER drawn or reported ready!
                perfDroppedStale.incrementAndGet()
                return
            }
            state.hasValidFrame = true
            if (meshBound && state.fadeStartMs == 0L) {
                state.fadeStartMs = nowMs
            }
        } else {
            if (!state.hasValidFrame || state.activeConfig.gen != cfg.gen || state.armedGen != cfg.gen) {
                return
            }
            if (meshBound && state.fadeStartMs == 0L) {
                state.fadeStartMs = nowMs
            }
        }

        val fadeAlpha = when {
            !meshBound -> 0f
            state.fadeStartMs < 0L -> 1f
            state.fadeStartMs == 0L -> 0f
            else -> {
                val dur = cfg.fadeDurationMs.coerceAtLeast(16L).toFloat()
                val t = ((nowMs - state.fadeStartMs).toFloat() / dur).coerceIn(0f, 1f)
                t * t * (3f - 2f * t)
            }
        }

        if (laplacianMode) {
            // NEVER draw raw gray Y/U/V residual via RGB fallback before Base frame 0 arrives!
            if (worker.lapProgramId == 0 || !baseHasValidFrame) return
            if (state.activeConfig.gen != cfg.gen || state.armedGen != cfg.gen) {
                perfDroppedStale.incrementAndGet()
                return
            }

            // Same-frame PTS fence against thread-safe snapshot of Base FBO ring
            val curBasePtsUs = baseSnapshot.ptsUs
            if (curBasePtsUs >= 0L && state.texPtsUs >= 0L) {
                val diffUs = state.texPtsUs - curBasePtsUs
                if (diffUs in (FRAME_PTS_MATCH_TOL_US + 1L)..FRAME_PTS_GATE_MAX_DIFF_US) {
                    if (!state.waitingForBaseMatch) {
                        state.waitingForBaseMatch = true
                        state.waitBaseStartWallMs = nowMs
                    }
                    if ((nowMs - state.waitBaseStartWallMs) < FRAME_PTS_WAIT_TIMEOUT_MS) {
                        perfDeferredForBase.incrementAndGet()
                        return
                    }
                    state.waitingForBaseMatch = false
                    perfDesyncFallback.incrementAndGet()
                } else if (diffUs in (-FRAME_PTS_GATE_MAX_DIFF_US) until (-FRAME_PTS_MATCH_TOL_US)) {
                    if (consumeNewTexImage && state.hasValidFrame) {
                        state.waitingForBaseMatch = false
                        perfSkippedBehindBase.incrementAndGet()
                        return
                    }
                    if (state.waitingForBaseMatch && (nowMs - state.waitBaseStartWallMs) < FRAME_PTS_WAIT_TIMEOUT_MS) {
                        perfDeferredForBase.incrementAndGet()
                        return
                    }
                    state.waitingForBaseMatch = false
                } else {
                    state.waitingForBaseMatch = false
                }
            }

            val outsideConePass0 = meshBound && radialEnabled && cfg.params.enabled &&
                isTileOutsideRadialCone(
                    cubeFace = cfg.cubeFace,
                    lonMinRad = cfg.lonMinRad,
                    lonSpanRad = cfg.lonSpanRad,
                    latMinRad = cfg.latMinRad,
                    latSpanRad = cfg.latSpanRad,
                    refDirX = gazeDirX,
                    refDirY = gazeDirY,
                    refDirZ = gazeDirZ,
                    outerCos = radialOuterCos,
                )
            val deferLapBatch = useAtomicBatch && basePendingSwap && batchPtsUs >= 0L &&
                state.texPtsUs >= 0L && abs(state.texPtsUs - batchPtsUs) <= FRAME_PTS_MATCH_TOL_US
            val cullPass0 = outsideConePass0 && !debugOverlayEnabled
            if (cullPass0) {
                state.pass0PendingSwap = false
                if (!state.pass0Culled) {
                    clearEglSurfaceTransparent(worker, state.outputEglSurface, state.outWidth, state.outHeight)
                    state.pass0Culled = true
                }
                perfCulledPasses.incrementAndGet()
            } else {
                state.pass0Culled = false
                val drewPass0 = drawLaplacianPassOnThread(
                    worker = worker,
                    state = state,
                    cfg = cfg,
                    targetSurface = state.outputEglSurface,
                    outW = state.outWidth,
                    outH = state.outHeight,
                    passParams = cfg.params,
                    lonMinRad = cfg.lonMinRad,
                    lonSpanRad = cfg.lonSpanRad,
                    latMinRad = cfg.latMinRad,
                    latSpanRad = cfg.latSpanRad,
                    radInnerCos = radialInnerCos,
                    radOuterCos = radialOuterCos,
                    fadeAlpha = fadeAlpha,
                    passId = 0, // Fovea 45.51 PPD (Base + Mid + Hi)
                    outsideCone = outsideConePass0,
                    deferSwap = deferLapBatch,
                )
                if (!drewPass0) return
            }

            if (state.midOutputEglSurface != EGL14.EGL_NO_SURFACE) {
                val outsideConePass1 = meshBound && radialEnabled && cfg.midParams.enabled &&
                    isTileOutsideRadialCone(
                        cubeFace = cfg.cubeFace,
                        lonMinRad = cfg.midLonMinRad,
                        lonSpanRad = cfg.midLonSpanRad,
                        latMinRad = cfg.midLatMinRad,
                        latSpanRad = cfg.midLatSpanRad,
                        refDirX = headDirX,
                        refDirY = headDirY,
                        refDirZ = headDirZ,
                        outerCos = midRadialOuterCos,
                    )
                val redundantPass1 = !outsideConePass1 && meshBound && isSlotMidRingRedundant(state.index, cfg)
                val cullPass1 = outsideConePass1 || redundantPass1
                if (cullPass1) {
                    state.pass1PendingSwap = false
                    if (!state.pass1Culled) {
                        clearEglSurfaceTransparent(worker, state.midOutputEglSurface, state.midOutWidth, state.midOutHeight)
                        state.pass1Culled = true
                    }
                    perfCulledPasses.incrementAndGet()
                } else {
                    state.pass1Culled = false
                    val drewPass1 = drawLaplacianPassOnThread(
                        worker = worker,
                        state = state,
                        cfg = cfg,
                        targetSurface = state.midOutputEglSurface,
                        outW = state.midOutWidth,
                        outH = state.midOutHeight,
                        passParams = cfg.midParams,
                        lonMinRad = cfg.midLonMinRad,
                        lonSpanRad = cfg.midLonSpanRad,
                        latMinRad = cfg.midLatMinRad,
                        latSpanRad = cfg.midLatSpanRad,
                        radInnerCos = midRadialInnerCos,
                        radOuterCos = midRadialOuterCos,
                        fadeAlpha = fadeAlpha,
                        passId = 1, // Mid-Ring (Base + Mid from U+V!)
                        deferSwap = deferLapBatch,
                    )
                    if (!drewPass1) return
                }
            }
            if (deferLapBatch) {
                state.renderedBatchPtsUs = batchPtsUs
                if (meshBound && state.notifiedReadyGen != cfg.gen) {
                    state.pendingNotifyGen = cfg.gen
                }
            }
        } else {
            if (!EGL14.eglMakeCurrent(eglDisplay, state.outputEglSurface, state.outputEglSurface, worker.eglContext)) {
                return
            }
            val params = cfg.params
            GLES20.glViewport(0, 0, state.outWidth, state.outHeight)
            GLES20.glClearColor(0f, 0f, 0f, 0f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glDisable(GLES20.GL_BLEND)
            GLES20.glDisable(GLES20.GL_DEPTH_TEST)
            GLES20.glDisable(GLES20.GL_CULL_FACE)

            GLES20.glUseProgram(worker.programId)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, state.oesTexId)
            GLES20.glUniform1i(worker.uTexSamplerLoc, 0)
            GLES20.glUniformMatrix4fv(worker.uTexMatrixLoc, 1, false, state.stMatrix, 0)
            GLES20.glUniform2f(worker.uTexelSizeLoc, 1f / tileWidth.toFloat(), 1f / tileHeight.toFloat())
            GLES20.glUniform4f(
                worker.uFeatherLoc,
                params.featherLeftUv,
                params.featherRightUv,
                params.featherBottomUv,
                params.featherTopUv,
            )
            GLES20.glUniform1i(worker.uEyeSplitLoc, params.eyeSplitMode)
            GLES20.glUniform1f(worker.uFeatherEnabledLoc, if (params.enabled) 1f else 0f)
            GLES20.glUniform4f(
                worker.uTileSphericalBoundsLoc,
                cfg.lonMinRad,
                cfg.lonSpanRad,
                cfg.latMinRad,
                cfg.latSpanRad,
            )
            GLES20.glUniform3f(worker.uGazeDirLoc, gazeDirX, gazeDirY, gazeDirZ)
            GLES20.glUniform2f(worker.uRadialCosBoundsLoc, radialInnerCos, radialOuterCos)
            GLES20.glUniform1f(worker.uRadialEnabledLoc, if (params.enabled && radialEnabled) 1f else 0f)
            GLES20.glUniform1f(worker.uFadeAlphaLoc, fadeAlpha)
            GLES20.glUniform1i(worker.uCubeFaceLoc, cfg.cubeFace)
            if (cfg.cubeFace in 0..5) {
                val b = TiledProjectionMeshFactory.eacFaceBasis(cfg.cubeFace)
                GLES20.glUniform3f(worker.uFaceULoc, b.u.x, b.u.y, b.u.z)
                GLES20.glUniform3f(worker.uFaceVLoc, b.v.x, b.v.y, b.v.z)
                GLES20.glUniform3f(worker.uFaceNLoc, b.n.x, b.n.y, b.n.z)
            } else {
                GLES20.glUniform3f(worker.uFaceULoc, 0f, 0f, 0f)
                GLES20.glUniform3f(worker.uFaceVLoc, 0f, 0f, 0f)
                GLES20.glUniform3f(worker.uFaceNLoc, 0f, 0f, 0f)
            }
            val rgbDbgOn = debugOverlayEnabled
            val rgbFrameDurUs = frameDurationUs.coerceAtLeast(4_000L)
            val rgbFrameNum = if (state.texPtsUs >= 0L) {
                Math.round(state.texPtsUs.toDouble() / rgbFrameDurUs.toDouble()).toInt().coerceAtLeast(0)
            } else {
                0
            }
            GLES20.glUniform4f(
                worker.uDebugInfoLoc,
                if (rgbDbgOn) 1f else 0f,
                state.index.toFloat(),
                cfg.tileGridCode.toFloat(),
                (rgbFrameNum % 100).toFloat(),
            )
            GLES20.glUniform4f(
                worker.uDebugSyncLoc,
                0f,
                if (cfg.cubeFace >= 0) 1f else 0f,
                0f,
                0f,
            )
            GLES20.glUniform1i(worker.uHdrModeLoc, effectiveShaderHdrMode)
            GLES20.glUniform1f(worker.uOutputBitsLoc, activeOutputBits)

            worker.quadBuffer.position(0)
            GLES20.glEnableVertexAttribArray(worker.aPosLoc)
            GLES20.glVertexAttribPointer(worker.aPosLoc, 2, GLES20.GL_FLOAT, false, 0, worker.quadBuffer)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(worker.aPosLoc)

            if (state.activeConfig.gen != cfg.gen || state.armedGen != cfg.gen) {
                perfDroppedStale.incrementAndGet()
                return
            }
            EGL14.eglSwapBuffers(eglDisplay, state.outputEglSurface)
        }

        if (state.activeConfig.gen != cfg.gen || state.armedGen != cfg.gen) {
            perfDroppedStale.incrementAndGet()
            return
        }

        val endMs = SystemClock.elapsedRealtime()
        state.lastRenderedWallMs = endMs
        perfSlotCount.incrementAndGet()
        perfSlotTotalNs.addAndGet(SystemClock.elapsedRealtimeNanos() - startNs)
        maybeLogGlPerf(worker, endMs)

        if (!state.loggedFirst) {
            state.loggedFirst = true
            Log.i(TAG, "Slot[${state.index}] rendered first direct OES feathered frame on worker${worker.workerIndex} (${tileWidth}x${tileHeight})")
        }
        val deferredNotify = laplacianMode && (state.pass0PendingSwap || state.pass1PendingSwap)
        if (!deferredNotify && meshBound && state.notifiedReadyGen != cfg.gen) {
            state.notifiedReadyGen = cfg.gen
            state.onFrameRendered?.invoke(cfg.gen)
        }
        if (deferredNotify && areAllReadySlotsDrawnForBatch(batchPtsUs)) {
            commitPendingBatchOnThread(force = false)
        }

        // Self-pump cached-OES redraws while mid-fade when paused (wait for markMeshBound first)
        if (meshBound && fadeAlpha < 0.999f && !state.fadePumpScheduled && !released.get()) {
            state.fadePumpScheduled = true
            worker.handler.postDelayed(
                {
                    state.fadePumpScheduled = false
                    if (!released.get() && state.hasValidFrame &&
                        state.activeConfig.gen == cfg.gen && state.armedGen == cfg.gen &&
                        (SystemClock.elapsedRealtime() - state.lastRenderedWallMs) >= 18L
                    ) {
                        renderSlotOnThread(worker, state, consumeNewTexImage = false)
                    }
                },
                20L,
            )
        }
    }

    private fun drawLaplacianPassOnThread(
        worker: GlWorker,
        state: SlotGlState,
        cfg: SlotConfig,
        targetSurface: EGLSurface,
        outW: Int,
        outH: Int,
        passParams: TileFeatherParams,
        lonMinRad: Float,
        lonSpanRad: Float,
        latMinRad: Float,
        latSpanRad: Float,
        radInnerCos: Float,
        radOuterCos: Float,
        fadeAlpha: Float,
        passId: Int,
        outsideCone: Boolean = false,
        deferSwap: Boolean = false,
    ): Boolean {
        if (state.activeConfig.gen != cfg.gen || state.armedGen != cfg.gen) {
            perfDroppedStale.incrementAndGet()
            return false
        }
        val snap = baseSnapshot
        if (snap.texId == 0) return false
        if (!EGL14.eglMakeCurrent(eglDisplay, targetSurface, targetSurface, worker.eglContext)) return false

        if (worker.workerIndex != 0 && glMajorVersion >= 3 && snap.fenceSync != 0L) {
            synchronized(baseSyncLock) {
                if (snap.bufIdx in 0 until BASE_RING_SIZE && basePingPongFences[snap.bufIdx] == snap.fenceSync) {
                    GLES30.glWaitSync(snap.fenceSync, 0, GLES30.GL_TIMEOUT_IGNORED)
                }
            }
        }

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, outW, outH)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glClearColor(0f, 0f, 0f, 0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_CULL_FACE)

        GLES20.glUseProgram(worker.lapProgramId)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, state.oesTexId)
        GLES20.glUniform1i(worker.lapTexSamplerLoc, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, snap.texId)
        GLES20.glUniform1i(worker.lapBaseSamplerLoc, 1)

        GLES20.glUniformMatrix4fv(worker.lapTexMatrixLoc, 1, false, state.stMatrix, 0)
        GLES20.glUniform2f(worker.lapTexelSizeLoc, 1f / tileWidth.toFloat(), 1f / tileHeight.toFloat())
        GLES20.glUniform2f(worker.lapBaseTexelSizeLoc, 1f / baseFboWidth.coerceAtLeast(1).toFloat(), 1f / baseFboHeight.coerceAtLeast(1).toFloat())
        GLES20.glUniform4f(
            worker.lapFeatherLoc,
            passParams.featherLeftUv,
            passParams.featherRightUv,
            passParams.featherBottomUv,
            passParams.featherTopUv,
        )
        GLES20.glUniform1i(worker.lapEyeSplitLoc, passParams.eyeSplitMode)
        GLES20.glUniform1f(worker.lapFeatherEnabledLoc, if (passParams.enabled) 1f else 0f)
        GLES20.glUniform4f(worker.lapPassBoundsLoc, lonMinRad, lonSpanRad, latMinRad, latSpanRad)
        GLES20.glUniform3f(worker.lapGazeDirLoc, gazeDirX, gazeDirY, gazeDirZ)
        GLES20.glUniform3f(worker.lapHeadDirLoc, headDirX, headDirY, headDirZ)
        GLES20.glUniform2f(worker.lapRadialCosBoundsLoc, radInnerCos, radOuterCos)
        GLES20.glUniform1f(worker.lapRadialEnabledLoc, if (passParams.enabled && radialEnabled) 1f else 0f)
        GLES20.glUniform1f(worker.lapFadeAlphaLoc, fadeAlpha)
        GLES20.glUniform1i(worker.lapPassLoc, passId)
        GLES20.glUniform2f(worker.lapResidualGainsLoc, residualGainHi, residualGainMid)
        GLES20.glUniform1f(worker.lapSqrtCompandLoc, when { laplacianAbsoluteLuma -> 2f; laplacianSqrtCompanded -> 1f; else -> 0f })
        GLES20.glUniform1f(worker.lapBaseHFovRadLoc, if (is360Base) (2.0 * PI).toFloat() else PI.toFloat())
        GLES20.glUniform1i(worker.lapCubeFaceLoc, cfg.cubeFace)
        if (cfg.cubeFace in 0..5) {
            val b = TiledProjectionMeshFactory.eacFaceBasis(cfg.cubeFace)
            GLES20.glUniform3f(worker.lapFaceULoc, b.u.x, b.u.y, b.u.z)
            GLES20.glUniform3f(worker.lapFaceVLoc, b.v.x, b.v.y, b.v.z)
            GLES20.glUniform3f(worker.lapFaceNLoc, b.n.x, b.n.y, b.n.z)
        } else {
            GLES20.glUniform3f(worker.lapFaceULoc, 0f, 0f, 0f)
            GLES20.glUniform3f(worker.lapFaceVLoc, 0f, 0f, 0f)
            GLES20.glUniform3f(worker.lapFaceNLoc, 0f, 0f, 0f)
        }
        val dbgOn = debugOverlayEnabled && passId == 0
        val fDurUs = frameDurationUs.coerceAtLeast(4_000L)
        val lapFrameNum = if (state.texPtsUs >= 0L) {
            Math.round(state.texPtsUs.toDouble() / fDurUs.toDouble()).toInt().coerceAtLeast(0)
        } else {
            0
        }
        val driftFrames = if (snap.ptsUs >= 0L && state.texPtsUs >= 0L) {
            (state.texPtsUs - snap.ptsUs).toFloat() / fDurUs.toFloat()
        } else {
            0f
        }
        GLES20.glUniform4f(
            worker.lapDebugInfoLoc,
            if (dbgOn) 1f else 0f,
            state.index.toFloat(),
            cfg.tileGridCode.toFloat(),
            (lapFrameNum % 100).toFloat(),
        )
        GLES20.glUniform4f(
            worker.lapDebugSyncLoc,
            driftFrames,
            if (cfg.cubeFace >= 0) 1f else 0f,
            if (outsideCone) 1f else 0f,
            passId.toFloat(),
        )
        GLES20.glUniform1i(worker.lapHdrModeLoc, effectiveShaderHdrMode)
        GLES20.glUniform1f(worker.lapOutputBitsLoc, activeOutputBits)

        val meshBound = cfg.instantOnFirstFrame || state.meshBoundGen == cfg.gen
        val scissorBounds = if (meshBound && radialEnabled && passParams.enabled && passParams.eyeSplitMode == 1 && outW >= 4 && outH >= 2) {
            val rx = if (passId == 1) headDirX else gazeDirX
            val ry = if (passId == 1) headDirY else gazeDirY
            val rz = if (passId == 1) headDirZ else gazeDirZ
            computeRadialConeUvBounds(
                cubeFace = cfg.cubeFace,
                lonMinRad = lonMinRad,
                lonSpanRad = lonSpanRad,
                latMinRad = latMinRad,
                latSpanRad = latSpanRad,
                refDirX = rx,
                refDirY = ry,
                refDirZ = rz,
                outerCos = radOuterCos,
            )
        } else {
            null
        }
        val useScissor = !dbgOn && scissorBounds != null &&
            ((scissorBounds[1] - scissorBounds[0]) * (scissorBounds[3] - scissorBounds[2])) < 0.88f

        worker.quadBuffer.position(0)
        GLES20.glEnableVertexAttribArray(worker.lapPosLoc)
        GLES20.glVertexAttribPointer(worker.lapPosLoc, 2, GLES20.GL_FLOAT, false, 0, worker.quadBuffer)
        if (scissorBounds != null && useScissor) {
            val halfW = (outW / 2).coerceAtLeast(1)
            val y0 = floor(scissorBounds[2] * outH).toInt().coerceIn(0, outH - 1)
            val y1 = ceil(scissorBounds[3] * outH).toInt().coerceIn(y0 + 1, outH)
            val sh = (y1 - y0).coerceAtLeast(1)
            val lx0 = floor(scissorBounds[0] * halfW).toInt().coerceIn(0, halfW - 1)
            val lx1 = ceil(scissorBounds[1] * halfW).toInt().coerceIn(lx0 + 1, halfW)
            val lw = (lx1 - lx0).coerceAtLeast(1)
            val rx0 = (halfW + lx0).coerceIn(halfW, outW - 1)
            val rx1 = (halfW + lx1).coerceIn(rx0 + 1, outW)
            val rw = (rx1 - rx0).coerceAtLeast(1)
            GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
            GLES20.glScissor(lx0, y0, lw, sh)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glScissor(rx0, y0, rw, sh)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
            perfScissorSaved.incrementAndGet()
        } else {
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        GLES20.glDisableVertexAttribArray(worker.lapPosLoc)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        if (state.activeConfig.gen != cfg.gen || state.armedGen != cfg.gen) {
            perfDroppedStale.incrementAndGet()
            return false
        }
        if (state.index == 0 && ((passId == 0 && !loggedLapPass0Diag) || (passId == 1 && !loggedLapPass1Diag))) {
            if (passId == 0) loggedLapPass0Diag = true else loggedLapPass1Diag = true
            val radToDeg = (180.0 / PI).toFloat()
            val glErr = GLES20.glGetError()
            Log.i(
                TAG,
                "Slot[0] Laplacian pass=$passId diag: out=${outW}x${outH}, fbo=${baseFboWidth}x${baseFboHeight}, " +
                    "slotTsUs=${state.texPtsUs}, baseTsUs=${snap.ptsUs}, " +
                    "eyeSplit=${passParams.eyeSplitMode}, boundsDeg=(lon=${"%.2f".format(lonMinRad * radToDeg)}..${"%.2f".format((lonMinRad + lonSpanRad) * radToDeg)}, " +
                    "lat=${"%.2f".format(latMinRad * radToDeg)}..${"%.2f".format((latMinRad + latSpanRad) * radToDeg)}), " +
                    "glErr=0x${Integer.toHexString(glErr)}, stMatrix=${state.stMatrix.joinToString(",") { "%.4f".format(it) }}",
            )
        }
        if (deferSwap) {
            GLES20.glFlush()
            if (passId == 0) state.pass0PendingSwap = true else state.pass1PendingSwap = true
        } else {
            if (passId == 0) state.pass0PendingSwap = false else state.pass1PendingSwap = false
            EGL14.eglSwapBuffers(eglDisplay, targetSurface)
        }
        return true
    }

    private fun releaseWorkerOnThread(worker: GlWorker, isPrimary: Boolean) {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && worker.pbufferSurface != EGL14.EGL_NO_SURFACE && worker.eglContext != EGL14.EGL_NO_CONTEXT) {
            EGL14.eglMakeCurrent(eglDisplay, worker.pbufferSurface, worker.pbufferSurface, worker.eglContext)
        }
        val texList = ArrayList<Int>(slotCount + 4)
        for (i in 0 until slotCount) {
            val s = slots[i] ?: continue
            if (s.ownerWorker !== worker) continue
            slots[i] = null
            runCatching { s.surfaceTexture.setOnFrameAvailableListener(null) }
            runCatching { s.inputSurface.release() }
            runCatching { s.surfaceTexture.release() }
            if (s.outputEglSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglDestroySurface(eglDisplay, s.outputEglSurface)
            }
            if (s.midOutputEglSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglDestroySurface(eglDisplay, s.midOutputEglSurface)
            }
            texList += s.oesTexId
        }
        if (worker.programId != 0) {
            GLES20.glDeleteProgram(worker.programId)
            worker.programId = 0
        }
        if (worker.lapProgramId != 0) {
            GLES20.glDeleteProgram(worker.lapProgramId)
            worker.lapProgramId = 0
        }

        if (isPrimary) {
            runCatching { baseSurfaceTexture?.setOnFrameAvailableListener(null) }
            runCatching { baseInputSurface?.release() }
            runCatching { baseSurfaceTexture?.release() }
            baseInputSurface = null
            baseSurfaceTexture = null
            if (baseOutputEglSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglDestroySurface(eglDisplay, baseOutputEglSurface)
                baseOutputEglSurface = EGL14.EGL_NO_SURFACE
            }
            if (baseOesTexId != 0) {
                texList += baseOesTexId
                baseOesTexId = 0
            }
            synchronized(baseSyncLock) {
                baseSnapshot = BaseFrameSnapshot(0, -1L, -1, 0L)
                for (rIdx in 0 until BASE_RING_SIZE) {
                    val sync = basePingPongFences[rIdx]
                    if (sync != 0L && glMajorVersion >= 3) {
                        GLES30.glDeleteSync(sync)
                        basePingPongFences[rIdx] = 0L
                    }
                    if (baseRgbaFboIds[rIdx] != 0) {
                        GLES20.glDeleteFramebuffers(1, intArrayOf(baseRgbaFboIds[rIdx]), 0)
                        baseRgbaFboIds[rIdx] = 0
                    }
                    if (baseRgbaTexIds[rIdx] != 0) {
                        texList += baseRgbaTexIds[rIdx]
                        baseRgbaTexIds[rIdx] = 0
                    }
                }
            }
            if (basePassProgramId != 0) {
                GLES20.glDeleteProgram(basePassProgramId)
                basePassProgramId = 0
            }
            if (baseBlitProgramId != 0) {
                GLES20.glDeleteProgram(baseBlitProgramId)
                baseBlitProgramId = 0
            }
            if (baseOesColorCompProgramId != 0) {
                GLES20.glDeleteProgram(baseOesColorCompProgramId)
                baseOesColorCompProgramId = 0
            }
        }

        if (texList.isNotEmpty()) {
            GLES20.glDeleteTextures(texList.size, texList.toIntArray(), 0)
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (worker.pbufferSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, worker.pbufferSurface)
                worker.pbufferSurface = EGL14.EGL_NO_SURFACE
            }
            if (worker.eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, worker.eglContext)
                worker.eglContext = EGL14.EGL_NO_CONTEXT
            }
            if (isPrimary) {
                EGL14.eglTerminate(eglDisplay)
                eglDisplay = EGL14.EGL_NO_DISPLAY
            }
        }
    }

    private fun buildProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSrc)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val status = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (status[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(prog)
            GLES20.glDeleteProgram(prog)
            error("GLSL link failed: $log")
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val id = GLES20.glCreateShader(type)
        GLES20.glShaderSource(id, src)
        GLES20.glCompileShader(id)
        val status = IntArray(1)
        GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(id)
            GLES20.glDeleteShader(id)
            error("GLSL compile failed: $log")
        }
        return id
    }

    companion object {
        private const val TAG = "AstvFeatherGL"
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        const val HDR_MODE_SDR = 0
        const val HDR_MODE_HLG = 1
        const val HDR_MODE_PQ = 2
        private const val SHADER_HDR_SDR = 0
        private const val SHADER_HDR_HLG_DIRECT = 1
        private const val SHADER_HDR_PQ_DIRECT = 2
        private const val SHADER_HDR_HLG_TONEMAP_SDR = 3
        private const val SHADER_HDR_PQ_TONEMAP_SDR = 4
        private const val EGL_COLOR_COMPONENT_TYPE_EXT = 0x3339
        private const val EGL_COLOR_COMPONENT_TYPE_FLOAT_EXT = 0x333B
        private const val EGL_GL_COLORSPACE_KHR = 0x309D
        private const val EGL_GL_COLORSPACE_BT2020_PQ_EXT = 0x3340
        private const val EGL_GL_COLORSPACE_BT2020_HLG_EXT = 0x3540
        private const val EGL_GL_COLORSPACE_SCRGB_LINEAR_EXT = 0x3350

        internal fun evalHdrLutRgb(r: Float, g: Float, b: Float, wantPq: Boolean, outRgb: FloatArray) {
            val sr: Double
            val sg: Double
            val sb: Double
            if (!wantPq) {
                fun hlgInv(v: Float): Double {
                    val c = v.coerceIn(0f, 1f).toDouble()
                    return if (c < 0.5) (c * c) / 3.0 else (exp((c - 0.55991073) / 0.17883277) + 0.28466892) / 12.0
                }
                val s0r = hlgInv(r)
                val s0g = hlgInv(g)
                val s0b = hlgInv(b)
                val ys = max(0.262700 * s0r + 0.678000 * s0g + 0.059300 * s0b, 1e-5)
                val ootf = ys.pow(0.20)
                sr = s0r * ootf
                sg = s0g * ootf
                sb = s0b * ootf
            } else {
                fun pqInv(v: Float): Double {
                    val m1 = 0.1593017578125
                    val m2 = 78.84375
                    val c1 = 0.8359375
                    val c2 = 18.8515625
                    val c3 = 18.6875
                    val p = v.coerceIn(0f, 1f).toDouble().pow(1.0 / m2)
                    val num = max(p - c1, 0.0)
                    val den = max(c2 - c3 * p, 1e-5)
                    return (num / den).pow(1.0 / m1)
                }
                sr = pqInv(r)
                sg = pqInv(g)
                sb = pqInv(b)
            }
            val r7 = max( 1.6604910 * sr - 0.5876411 * sg - 0.0728499 * sb, 0.0)
            val g7 = max(-0.1245505 * sr + 1.1328999 * sg - 0.0083494 * sb, 0.0)
            val b7 = max(-0.0181508 * sr - 0.1005789 * sg + 1.1187297 * sb, 0.0)
            var xr: Double
            var xg: Double
            var xb: Double
            if (!wantPq) {
                xr = r7 * 4.35
                xg = g7 * 4.35
                xb = b7 * 4.35
                val mx = max(xr, max(xg, xb))
                if (mx > 0.76) {
                    val t = mx - 0.76
                    val comp = 0.76 + (0.24 * t) / (0.24 + t * 0.90)
                    val sc = comp / mx
                    xr *= sc
                    xg *= sc
                    xb *= sc
                    val desat = ((mx - 1.35) * 0.10).coerceIn(0.0, 0.22)
                    xr = xr * (1.0 - desat) + comp * desat
                    xg = xg * (1.0 - desat) + comp * desat
                    xb = xb * (1.0 - desat) + comp * desat
                }
            } else {
                val lr = r7 * 18.0
                val lg = g7 * 18.0
                val lb = b7 * 18.0
                xr = lr / (1.0 + lr * 0.85)
                xg = lg / (1.0 + lg * 0.85)
                xb = lb / (1.0 + lb * 0.85)
            }
            val s0 = xr.coerceIn(0.0, 1.0).pow(1.0 / 2.2)
            val s1 = xg.coerceIn(0.0, 1.0).pow(1.0 / 2.2)
            val s2 = xb.coerceIn(0.0, 1.0).pow(1.0 / 2.2)
            val y = 0.212600 * s0 + 0.715200 * s1 + 0.072200 * s2
            val smx = max(s0, max(s1, s2))
            val smn = min(s0, min(s1, s2))
            val sat = if (smx > 0.001) (smx - smn) / smx else 0.0
            val boost = 1.24 + (1.14 - 1.24) * sat
            outRgb[0] = (y + (s0 - y) * boost).coerceIn(0.0, 1.0).toFloat()
            outRgb[1] = (y + (s1 - y) * boost).coerceIn(0.0, 1.0).toFloat()
            outRgb[2] = (y + (s2 - y) * boost).coerceIn(0.0, 1.0).toFloat()
        }

        internal fun resolveEffectiveShaderHdrMode(requestedHdrMode: Int, directHdrSurface: Boolean): Int {
            return when (requestedHdrMode) {
                HDR_MODE_HLG -> if (directHdrSurface) SHADER_HDR_HLG_DIRECT else SHADER_HDR_HLG_TONEMAP_SDR
                HDR_MODE_PQ -> if (directHdrSurface) SHADER_HDR_PQ_DIRECT else SHADER_HDR_PQ_TONEMAP_SDR
                else -> SHADER_HDR_SDR
            }
        }
        const val CENTER_FADE_IN_MS = 38L
        const val PERIPHERAL_FADE_IN_MS = 150L
        // Eye-tracking mode: 0°..20° (40° fovea cone) 100% razor-sharp 45.5 PPD,
        // 20°..34° silky circular dissolve into 10.7 PPD 8K Base (hides rectangular tile swaps!)
        private const val EYE_RADIAL_INNER_DEG = 20.0
        private const val EYE_RADIAL_OUTER_DEG = 34.0
        // Head-tracking fallback mode: wider cone to allow +-15° eye-in-head excursion
        private const val HEAD_RADIAL_INNER_DEG = 28.0
        private const val HEAD_RADIAL_OUTER_DEG = 44.0
        // Laplacian Mid-Ring (22.76 PPD) outer radial envelope: covers full ~112° HMD FOV!
        private const val MID_RADIAL_INNER_DEG = 38.0
        private const val MID_RADIAL_OUTER_DEG = 56.0
        private const val FRAME_PTS_MATCH_TOL_US = 4_000L
        private const val FRAME_PTS_GATE_MAX_DIFF_US = 400_000L
        private const val BASE_RING_SIZE = 1
        private const val FRAME_PTS_WAIT_TIMEOUT_MS = 45L
        private const val BATCH_COMMIT_TIMEOUT_MS = 4L
        private const val BATCH_COMMIT_TIMEOUT_90HZ_MS = 2L

        internal fun computeVsyncGuardWaitNs(
            nowNs: Long,
            lastVsyncNs: Long,
            periodNs: Long,
            guardBeforeNs: Long = 1_000_000L,
            guardAfterNs: Long = 600_000L,
        ): Long {
            if (lastVsyncNs <= 0L || periodNs < 5_000_000L) return 0L
            val elapsed = nowNs - lastVsyncNs
            if (elapsed < 0L || elapsed >= periodNs * 4L) return 0L
            val phase = elapsed % periodNs
            val rawWait = when {
                phase > periodNs - guardBeforeNs -> (periodNs - phase) + guardAfterNs
                phase < guardAfterNs -> guardAfterNs - phase
                else -> 0L
            }
            return rawWait.coerceIn(0L, 2_000_000L)
        }

        private fun tileBoundDirection(
            cubeFace: Int,
            boundX: Float,
            boundY: Float,
        ): Triple<Float, Float, Float> {
            val dx: Float
            val dy: Float
            val dz: Float
            if (cubeFace in 0..5) {
                val b = TiledProjectionMeshFactory.eacFaceBasis(cubeFace)
                val tx = tan(boundX.toDouble()).toFloat()
                val ty = tan(boundY.toDouble()).toFloat()
                dx = tx * b.u.x + ty * b.v.x + b.n.x
                dy = tx * b.u.y + ty * b.v.y + b.n.y
                dz = tx * b.u.z + ty * b.v.z + b.n.z
            } else {
                val cosLat = cos(boundY.toDouble()).toFloat()
                dx = cosLat * sin(boundX.toDouble()).toFloat()
                dy = sin(boundY.toDouble()).toFloat()
                dz = -cosLat * cos(boundX.toDouble()).toFloat()
            }
            val len = sqrt(dx * dx + dy * dy + dz * dz).coerceAtLeast(1e-6f)
            return Triple(dx / len, dy / len, dz / len)
        }

        /**
         * Conservative 9-point CPU-side spherical cone cull (4 corners + 4 edge midpoints + center):
         * returns true ONLY when the closest sample on the tile lies strictly outside [outerCos] + [marginDeg] + 1 deg.
         */
        internal fun isTileOutsideRadialCone(
            cubeFace: Int,
            lonMinRad: Float,
            lonSpanRad: Float,
            latMinRad: Float,
            latSpanRad: Float,
            refDirX: Float,
            refDirY: Float,
            refDirZ: Float,
            outerCos: Float,
            marginDeg: Float = 2.5f,
        ): Boolean {
            if (lonSpanRad <= 0f || latSpanRad <= 0f) return false
            var maxDot = -1f
            val fracs = floatArrayOf(0f, 0.5f, 1f)
            for (uFrac in fracs) {
                val bx = lonMinRad + uFrac * lonSpanRad
                for (vFrac in fracs) {
                    val by = latMinRad + vFrac * latSpanRad
                    val p = tileBoundDirection(cubeFace, bx, by)
                    val dot = (p.first * refDirX + p.second * refDirY + p.third * refDirZ).coerceIn(-1f, 1f)
                    maxDot = max(maxDot, dot)
                }
            }
            val minAngRad = acos(maxDot.toDouble()).toFloat()
            val outerAngRad = acos(outerCos.coerceIn(-1f, 1f).toDouble()).toFloat()
            val marginRad = ((marginDeg.toDouble() + 1.0) * PI / 180.0).toFloat()
            return minAngRad > (outerAngRad + marginRad)
        }

        /**
         * Computes a conservative per-eye `[uMin, uMax, vMin, vMax]` normalized scissor rectangle
         * inside `[0, 1]^2` enclosing all points within [outerCos] + [marginDeg] around `(refDirX, refDirY, refDirZ)`.
         * Returns null when no sampled point falls inside the padded cone.
         */
        internal fun computeRadialConeUvBounds(
            cubeFace: Int,
            lonMinRad: Float,
            lonSpanRad: Float,
            latMinRad: Float,
            latSpanRad: Float,
            refDirX: Float,
            refDirY: Float,
            refDirZ: Float,
            outerCos: Float,
            marginDeg: Float = 3.5f,
        ): FloatArray? {
            if (lonSpanRad <= 0f || latSpanRad <= 0f) return floatArrayOf(0f, 1f, 0f, 1f)
            val steps = 6
            val stepInv = 1f / steps.toFloat()
            val outerAngRad = acos(outerCos.coerceIn(-1f, 1f).toDouble()).toFloat()
            val limitRad = outerAngRad + (marginDeg.toDouble() * PI / 180.0).toFloat()
            val limitCos = cos(limitRad.toDouble().coerceAtMost(PI)).toFloat()

            var uMin = Float.POSITIVE_INFINITY
            var uMax = Float.NEGATIVE_INFINITY
            var vMin = Float.POSITIVE_INFINITY
            var vMax = Float.NEGATIVE_INFINITY
            var anyHit = false
            for (iu in 0..steps) {
                val uFrac = iu * stepInv
                val bx = lonMinRad + uFrac * lonSpanRad
                for (iv in 0..steps) {
                    val vFrac = iv * stepInv
                    val by = latMinRad + vFrac * latSpanRad
                    val p = tileBoundDirection(cubeFace, bx, by)
                    val dot = p.first * refDirX + p.second * refDirY + p.third * refDirZ
                    if (dot >= limitCos) {
                        anyHit = true
                        if (uFrac < uMin) uMin = uFrac
                        if (uFrac > uMax) uMax = uFrac
                        if (vFrac < vMin) vMin = vFrac
                        if (vFrac > vMax) vMax = vFrac
                    }
                }
            }
            if (!anyHit) return null
            return floatArrayOf(
                (uMin - stepInv).coerceIn(0f, 1f),
                (uMax + stepInv).coerceIn(0f, 1f),
                (vMin - stepInv).coerceIn(0f, 1f),
                (vMax + stepInv).coerceIn(0f, 1f),
            )
        }

        /**
         * Returns true when an EAC Mid-Ring tile (2x horizontal span on [cubeFace]) is completely covered
         * by already-ready same-face neighbors in the same row (e.g., center column `c1` covered by `c0` + `c2`).
         */
        internal fun isMidRingCoveredBySameFaceNeighbors(
            cubeFace: Int,
            midLonMinRad: Float,
            midLonSpanRad: Float,
            midLatMinRad: Float,
            midLatSpanRad: Float,
            otherBounds: List<FloatArray>,
        ): Boolean {
            if (cubeFace !in 0..5 || midLonSpanRad <= 0f || midLatSpanRad <= 0f || otherBounds.isEmpty()) {
                return false
            }
            val midMax = midLonMinRad + midLonSpanRad
            val midCenter = midLonMinRad + 0.5f * midLonSpanRad
            val eps = 0.02f
            var leftCovered = false
            var rightCovered = false
            for (b in otherBounds) {
                if (b.size < 5) continue
                if (b[0].toInt() != cubeFace) continue
                if (abs(b[3] - midLatMinRad) >= eps || abs(b[4] - midLatSpanRad) >= eps) continue
                val oMin = b[1]
                val oMax = oMin + b[2]
                if (oMin <= midLonMinRad + eps && oMax >= midCenter - eps) {
                    leftCovered = true
                }
                if (oMin <= midCenter + eps && oMax >= midMax - eps) {
                    rightCovered = true
                }
                if (leftCovered && rightCovered) return true
            }
            return false
        }

        private const val BASE_PASSTHROUGH_FS = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES uTexSampler;
            uniform mat4 uTexMatrix;
            varying highp vec2 vLogicalUv;
            void main() {
                vec2 tc = (uTexMatrix * vec4(vLogicalUv, 0.0, 1.0)).xy;
                gl_FragColor = vec4(texture2D(uTexSampler, tc).rgb, 1.0);
            }
        """

        private const val PICO_COLOR_COMPENSATE_GLSL = """
            vec3 compensatePicoVideoColor(vec3 c) {
                float y = dot(c, vec3(0.212600, 0.715200, 0.072200));
                float mx = max(c.r, max(c.g, c.b));
                float mn = min(c.r, min(c.g, c.b));
                float sat = (mx > 0.001) ? ((mx - mn) / mx) : 0.0;
                float boost = mix(1.24, 1.14, sat);
                return clamp(mix(vec3(y), c, boost), 0.0, 1.0);
            }

            float ignDither(vec2 p) {
                return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));
            }

            vec3 pqToLinearApprox(vec3 n) {
                const float m1 = 0.1593017578125;
                const float m2 = 78.84375;
                const float c1 = 0.8359375;
                const float c2 = 18.8515625;
                const float c3 = 18.6875;
                vec3 p = pow(clamp(n, 0.0, 1.0), vec3(1.0 / m2));
                vec3 num = max(p - vec3(c1), vec3(0.0));
                vec3 den = max(vec3(c2) - c3 * p, vec3(1e-5));
                return pow(num / den, vec3(1.0 / m1));
            }

            mediump vec3 hlgInverseOetfFast(mediump vec3 e) {
                mediump vec3 c = clamp(e, 0.0, 1.0);
                mediump vec3 lo = (c * c) * 0.3333333;
                mediump vec3 t = (c - 0.5) * 2.0;
                mediump vec3 hi = ((((0.678726 * t - 0.358105) * t + 0.455881) * t + 0.140165) * t) + 0.083333;
                return mix(lo, hi, step(vec3(0.5), c));
            }

            mediump vec3 bt2020ToRec709Linear(mediump vec3 c) {
                return max(vec3(
                     1.6604910 * c.r - 0.5876411 * c.g - 0.0728499 * c.b,
                    -0.1245505 * c.r + 1.1328999 * c.g - 0.0083494 * c.b,
                    -0.0181508 * c.r - 0.1005789 * c.g + 1.1187297 * c.b
                ), vec3(0.0));
            }

            vec3 finalizePicoOutputColor(vec3 c, int hdrMode, float outputBits, vec2 fragCoord) {
                vec3 res = c;
                if (hdrMode == 0) {
                    res = compensatePicoVideoColor(c);
                } else if (hdrMode == 1 || hdrMode == 2) {
                    float y = dot(c, vec3(0.262700, 0.678000, 0.059300));
                    float mx = max(c.r, max(c.g, c.b));
                    float mn = min(c.r, min(c.g, c.b));
                    float sat = (mx > 0.001) ? ((mx - mn) / mx) : 0.0;
                    res = clamp(mix(vec3(y), c, mix(1.08, 1.03, sat)), 0.0, 1.0);
                } else if (hdrMode == 3) {
                    mediump vec3 scene2020 = hlgInverseOetfFast(c);
                    mediump float ys = max(dot(scene2020, vec3(0.2627, 0.6780, 0.0593)), 1e-4);
                    mediump float q = sqrt(sqrt(ys));
                    mediump float ootf = q * (1.259507 - 0.259507 * q);
                    mediump vec3 disp2020 = scene2020 * ootf;
                    mediump vec3 lin709 = bt2020ToRec709Linear(disp2020);
                    mediump vec3 x = lin709 * 4.35;
                    mediump float mx = max(x.r, max(x.g, x.b));
                    if (mx > 0.76) {
                        mediump float t = mx - 0.76;
                        mediump float comp = 0.76 + (0.24 * t) / (0.24 + t * 0.90);
                        x *= (comp / mx);
                        mediump float desat = clamp((mx - 1.35) * 0.10, 0.0, 0.22);
                        x = mix(x, vec3(comp), desat);
                    }
                    mediump vec3 sv = sqrt(clamp(x, 0.0, 1.0));
                    mediump vec3 srgb = clamp(sv * (1.126615 - 0.126615 * sv), 0.0, 1.0);
                    res = compensatePicoVideoColor(srgb);
                } else {
                    vec3 lin = bt2020ToRec709Linear(pqToLinearApprox(c)) * 18.0;
                    vec3 mapped = lin / (vec3(1.0) + lin * 0.85);
                    vec3 srgb = pow(clamp(mapped, 0.0, 1.0), vec3(1.0 / 2.2));
                    res = compensatePicoVideoColor(srgb);
                }
                if (outputBits < 12.0) {
                    float d = (ignDither(fragCoord) - 0.5) / 255.0;
                    res = clamp(res + vec3(d), 0.0, 1.0);
                }
                return res;
            }
        """

        private const val TILE_DEBUG_OVERLAY_GLSL = """
            vec3 debugSlotColor(float slotIdx) {
                if (slotIdx < 0.5) return vec3(1.0, 0.25, 0.25);
                if (slotIdx < 1.5) return vec3(0.20, 1.0, 0.35);
                if (slotIdx < 2.5) return vec3(0.25, 0.72, 1.0);
                if (slotIdx < 3.5) return vec3(1.0, 0.88, 0.15);
                if (slotIdx < 4.5) return vec3(1.0, 0.32, 0.92);
                return vec3(1.0, 0.58, 0.15);
            }

            float digitBit3x5(float digit, float gx, float gy) {
                float rowMask = 0.0;
                if (digit < 0.5) {
                    rowMask = (gy < 0.5) ? 7.0 : (gy < 3.5 ? 5.0 : 7.0);
                } else if (digit < 1.5) {
                    rowMask = (gy < 0.5) ? 2.0 : (gy < 1.5 ? 6.0 : (gy < 3.5 ? 2.0 : 7.0));
                } else if (digit < 2.5) {
                    rowMask = (gy < 0.5) ? 7.0 : (gy < 1.5 ? 1.0 : (gy < 2.5 ? 7.0 : (gy < 3.5 ? 4.0 : 7.0)));
                } else if (digit < 3.5) {
                    rowMask = (gy < 0.5) ? 7.0 : (gy < 1.5 ? 1.0 : (gy < 2.5 ? 7.0 : (gy < 3.5 ? 1.0 : 7.0)));
                } else if (digit < 4.5) {
                    rowMask = (gy < 1.5) ? 5.0 : (gy < 2.5 ? 7.0 : 1.0);
                } else if (digit < 5.5) {
                    rowMask = (gy < 0.5) ? 7.0 : (gy < 1.5 ? 4.0 : (gy < 2.5 ? 7.0 : (gy < 3.5 ? 1.0 : 7.0)));
                } else if (digit < 6.5) {
                    rowMask = (gy < 0.5) ? 7.0 : (gy < 1.5 ? 4.0 : (gy < 2.5 ? 7.0 : (gy < 3.5 ? 5.0 : 7.0)));
                } else if (digit < 7.5) {
                    rowMask = (gy < 0.5) ? 7.0 : 1.0;
                } else if (digit < 8.5) {
                    rowMask = (gy < 0.5) ? 7.0 : (gy < 1.5 ? 5.0 : (gy < 2.5 ? 7.0 : (gy < 3.5 ? 5.0 : 7.0)));
                } else {
                    rowMask = (gy < 0.5) ? 7.0 : (gy < 1.5 ? 5.0 : (gy < 2.5 ? 7.0 : (gy < 3.5 ? 1.0 : 7.0)));
                }
                float w = (gx < 0.5) ? 4.0 : (gx < 1.5 ? 2.0 : 1.0);
                return step(0.5, mod(floor(rowMask / w + 0.01), 2.0));
            }

            float sampleDigitCell(float digit, float u, float v, float x0, float x1, float yBot, float yTop) {
                if (u < x0 || u >= x1 || v < yBot || v >= yTop) return 0.0;
                float gx = clamp(floor(((u - x0) / (x1 - x0)) * 3.0), 0.0, 2.0);
                float gy = clamp(floor(((yTop - v) / (yTop - yBot)) * 5.0), 0.0, 4.0);
                return digitBit3x5(digit, gx, gy);
            }

            vec4 computeTileDebugOverlay(
                float uEye,
                float vEye,
                vec4 feather,
                float cosAng,
                vec2 radialCosBounds,
                float radialOn,
                vec4 debugInfo,
                vec4 debugSync
            ) {
                vec3 slotCol = debugSlotColor(debugInfo.y);
                vec4 outCol = vec4(0.0);

                // 1. Outer tile boundary dashed line
                float dxOut = min(uEye, 1.0 - uEye);
                float dyOut = min(vEye, 1.0 - vEye);
                float dOut = min(dxOut, dyOut);
                if (dOut < 0.0055) {
                    float coord = (dxOut < dyOut) ? vEye : uEye;
                    float dash = step(0.42, fract(coord * 28.0));
                    vec3 c = (dash > 0.5) ? slotCol : vec3(0.05, 0.05, 0.06);
                    float a = (dash > 0.5) ? 0.95 : 0.45;
                    outCol = vec4(c, a);
                }

                // 2. Inner non-feathered core border (dual-color white/slot dash)
                float cL = feather.x;
                float cR = 1.0 - feather.y;
                float cB = feather.z;
                float cT = 1.0 - feather.w;
                if (feather.x + feather.y + feather.z + feather.w > 0.02 && cR > cL + 0.04 && cT > cB + 0.04) {
                    float dCoreH = min(abs(uEye - cL), abs(uEye - cR));
                    float dCoreV = min(abs(vEye - cB), abs(vEye - cT));
                    float onCoreV = (dCoreH < 0.0032 && vEye >= cB && vEye <= cT) ? 1.0 : 0.0;
                    float onCoreH = (dCoreV < 0.0032 && uEye >= cL && uEye <= cR) ? 1.0 : 0.0;
                    if (onCoreV > 0.5 || onCoreH > 0.5) {
                        float coord = (onCoreV > 0.5) ? vEye : uEye;
                        float phase = fract(coord * 24.0);
                        vec3 c = (phase < 0.45) ? vec3(1.0) : ((phase < 0.72) ? slotCol : vec3(0.05));
                        float a = (phase < 0.72) ? 0.85 : 0.25;
                        if (a > outCol.a) outCol = vec4(c, a);
                    }
                }

                // 3. Radial eye-tracking cone rings (inner crisp cyan, outer dashed amber)
                if (radialOn > 0.5) {
                    float dInnerCone = abs(cosAng - radialCosBounds.x);
                    if (dInnerCone < 0.0020) {
                        vec4 c = vec4(0.10, 0.95, 1.0, 0.78);
                        outCol = vec4(mix(outCol.rgb, c.rgb, c.a), max(outCol.a, c.a));
                    }
                    float dOuterCone = abs(cosAng - radialCosBounds.y);
                    if (dOuterCone < 0.0026) {
                        float dash = step(0.45, fract((uEye + vEye) * 26.0));
                        if (dash > 0.5) {
                            vec4 c = vec4(1.0, 0.58, 0.12, 0.75);
                            outCol = vec4(mix(outCol.rgb, c.rgb, c.a), max(outCol.a, c.a));
                        }
                    }
                }

                // 4. Compact top-left HUD inside non-feathered core:
                //    [Slot] [GridCode: Face/Row/Col] [Frame%100] + [Sync LED] + [4-Color Pulse]
                if (uEye >= 0.115 && uEye <= 0.505 && vEye >= 0.795 && vEye <= 0.885) {
                    vec3 bg = (uEye < 0.125) ? slotCol : vec3(0.04, 0.05, 0.08);
                    float bgAlpha = (uEye < 0.125) ? 0.92 : 0.76;
                    vec4 hud = vec4(bg, bgAlpha);

                    float grid = floor(debugInfo.z + 0.5);
                    float d0 = mod(floor(grid / 100.0 + 0.001), 10.0);
                    float d1 = mod(floor(grid / 10.0 + 0.001), 10.0);
                    float d2 = mod(grid, 10.0);
                    float frm = floor(debugInfo.w + 0.5);
                    float f1 = mod(floor(frm / 10.0 + 0.001), 10.0);
                    float f0 = mod(frm, 10.0);

                    float yBot = 0.812;
                    float yTop = 0.868;
                    float lit = 0.0;
                    lit = max(lit, sampleDigitCell(debugInfo.y, uEye, vEye, 0.135, 0.168, yBot, yTop));
                    lit = max(lit, sampleDigitCell(d0, uEye, vEye, 0.186, 0.219, yBot, yTop));
                    lit = max(lit, sampleDigitCell(d1, uEye, vEye, 0.226, 0.259, yBot, yTop));
                    lit = max(lit, sampleDigitCell(d2, uEye, vEye, 0.266, 0.299, yBot, yTop));
                    lit = max(lit, sampleDigitCell(f1, uEye, vEye, 0.318, 0.351, yBot, yTop));
                    lit = max(lit, sampleDigitCell(f0, uEye, vEye, 0.358, 0.391, yBot, yTop));
                    if (lit > 0.5) {
                        hud = vec4(1.0, 1.0, 1.0, 0.98);
                    }

                    // Sync status LED: Green (|drift|<=0.5f), Yellow (<=1.5f), Red (>1.5f); dimmed blue tint if culled
                    if (uEye >= 0.408 && uEye <= 0.444 && vEye >= 0.818 && vEye <= 0.862) {
                        float ad = abs(debugSync.x);
                        vec3 ledCol = (ad <= 0.55) ? vec3(0.15, 0.95, 0.35)
                            : ((ad <= 1.55) ? vec3(1.0, 0.85, 0.15) : vec3(1.0, 0.20, 0.20));
                        if (debugSync.z > 0.5) ledCol *= 0.60;
                        hud = vec4(ledCol, 0.98);
                    }

                    // 4-color frame-pulse square (cycles every frameNum % 4 to spot 1-frame cross-tile skew)
                    if (uEye >= 0.456 && uEye <= 0.492 && vEye >= 0.818 && vEye <= 0.862) {
                        float ph = mod(frm, 4.0);
                        vec3 pCol = (ph < 0.5) ? vec3(1.0, 0.22, 0.22)
                            : ((ph < 1.5) ? vec3(0.20, 1.0, 0.35)
                            : ((ph < 2.5) ? vec3(0.15, 0.92, 1.0) : vec3(1.0, 0.92, 0.18)));
                        hud = vec4(pCol, 0.98);
                    }

                    outCol = vec4(mix(outCol.rgb, hud.rgb, hud.a), max(outCol.a, hud.a));
                }

                return outCol;
            }
        """

        private const val BASE_BLIT_2D_FS = """
            precision highp float;
            uniform sampler2D uTexSampler;
            uniform int uHdrMode;
            uniform float uOutputBits;
            varying highp vec2 vLogicalUv;
            $PICO_COLOR_COMPENSATE_GLSL
            void main() {
                vec3 rgb = finalizePicoOutputColor(texture2D(uTexSampler, vLogicalUv).rgb, uHdrMode, uOutputBits, gl_FragCoord.xy);
                gl_FragColor = vec4(rgb, 1.0);
            }
        """

        private const val BASE_OES_COLOR_COMP_FS = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES uTexSampler;
            uniform mat4 uTexMatrix;
            uniform int uHdrMode;
            uniform float uOutputBits;
            varying highp vec2 vLogicalUv;
            $PICO_COLOR_COMPENSATE_GLSL
            void main() {
                vec2 tc = (uTexMatrix * vec4(vLogicalUv, 0.0, 1.0)).xy;
                vec3 rgb = finalizePicoOutputColor(texture2D(uTexSampler, tc).rgb, uHdrMode, uOutputBits, gl_FragCoord.xy);
                gl_FragColor = vec4(rgb, 1.0);
            }
        """

        private const val LAPLACIAN_RECONSTRUCT_FS = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES uTexSampler;
            uniform sampler2D uBaseSampler;
            uniform mat4 uTexMatrix;
            uniform vec2 uTexelSize;
            uniform vec2 uBaseTexelSize;
            uniform vec4 uFeather;
            uniform int uEyeSplitMode;
            uniform float uFeatherEnabled;
            uniform vec4 uPassSphericalBounds;
            uniform vec3 uGazeDir;
            uniform vec3 uHeadDir;
            uniform vec2 uRadialCosBounds;
            uniform float uRadialEnabled;
            uniform float uFadeAlpha;
            uniform int uLaplacianPass;
            uniform vec2 uResidualGains;
            uniform float uSqrtCompand;
            uniform float uBaseHFovRad;
            uniform int uCubeFace;
            uniform vec3 uFaceU;
            uniform vec3 uFaceV;
            uniform vec3 uFaceN;
            uniform vec4 uDebugInfo;
            uniform vec4 uDebugSync;
            uniform int uHdrMode;
            uniform float uOutputBits;
            varying highp vec2 vLogicalUv;

            const float PI = 3.14159265359;
            const float TWO_PI = 6.28318530718;
            $PICO_COLOR_COMPENSATE_GLSL
            $TILE_DEBUG_OVERLAY_GLSL

            vec3 rgbToYCbCrAuto(vec3 c, int hdrMode) {
                if (hdrMode > 0) {
                    float y  =  0.262700 * c.r + 0.678000 * c.g + 0.059300 * c.b;
                    float cb = -0.139630 * c.r - 0.360370 * c.g + 0.500000 * c.b;
                    float cr =  0.500000 * c.r - 0.459786 * c.g - 0.040214 * c.b;
                    return vec3(y, cb, cr);
                }
                float y  =  0.212600 * c.r + 0.715200 * c.g + 0.072200 * c.b;
                float cb = -0.114572 * c.r - 0.385428 * c.g + 0.500000 * c.b;
                float cr =  0.500000 * c.r - 0.454153 * c.g - 0.045847 * c.b;
                return vec3(y, cb, cr);
            }

            float decodeResidual(float encVal, float param) {
                if (uSqrtCompand > 0.5) {
                    // Sqrt companding inverse: sign(v) * Xmax * (|v|/Cmax)^2 = v * |v| * (Xmax / Cmax^2)
                    return encVal * abs(encVal) * param;
                }
                return encVal / param;
            }

            vec2 toTileSbsUv(float uEyeVal, float vEyeVal, float eyeMinU, float eyeMaxU) {
                float rawU = eyeMinU + uEyeVal * (eyeMaxU - eyeMinU);
                float insetX = uTexelSize.x * 1.5;
                float insetY = uTexelSize.y * 1.5;
                vec2 safeUv = vec2(
                    clamp(rawU, eyeMinU + insetX, eyeMaxU - insetX),
                    clamp(vEyeVal, insetY, 1.0 - insetY)
                );
                return (uTexMatrix * vec4(safeUv, 0.0, 1.0)).xy;
            }

            void main() {
                float eyeMinU = 0.0;
                float eyeMaxU = 1.0;
                float uEye = vLogicalUv.x;
                float vEye = vLogicalUv.y;
                float eyeTexelX = uTexelSize.x;
                float eyeTexelY = uTexelSize.y;

                if (uEyeSplitMode == 1) {
                    if (vLogicalUv.x < 0.5) {
                        eyeMinU = 0.0;
                        eyeMaxU = 0.5;
                        uEye = vLogicalUv.x * 2.0;
                    } else {
                        eyeMinU = 0.5;
                        eyeMaxU = 1.0;
                        uEye = (vLogicalUv.x - 0.5) * 2.0;
                    }
                    eyeTexelX = uTexelSize.x * 2.0;
                }

                float boundX = uPassSphericalBounds.x + uEye * uPassSphericalBounds.y;
                float boundY = uPassSphericalBounds.z + vEye * uPassSphericalBounds.w;
                vec3 pDir;
                if (uCubeFace >= 0) {
                    pDir = normalize(tan(boundX) * uFaceU + tan(boundY) * uFaceV + uFaceN);
                } else {
                    float cosLat = cos(boundY);
                    pDir = vec3(cosLat * sin(boundX), sin(boundY), -cosLat * cos(boundX));
                }

                float alpha = 1.0;
                if (uFeatherEnabled > 0.5) {
                    float deadX = eyeTexelX * 2.0;
                    float deadY = eyeTexelY * 2.0;
                    if (uFeather.x > 0.001) alpha *= smoothstep(deadX, max(deadX + 0.001, uFeather.x), uEye);
                    if (uFeather.y > 0.001) alpha *= smoothstep(deadX, max(deadX + 0.001, uFeather.y), 1.0 - uEye);
                    if (uFeather.z > 0.001) alpha *= smoothstep(deadY, max(deadY + 0.001, uFeather.z), vEye);
                    if (uFeather.w > 0.001) alpha *= smoothstep(deadY, max(deadY + 0.001, uFeather.w), 1.0 - vEye);
                }
                float cosAng = dot(pDir, uGazeDir);
                if (uRadialEnabled > 0.5) {
                    if (uLaplacianPass == 1) {
                        // Mid-Ring outer envelope anchors to HMD head direction (physical lens FOV);
                        // inner fovea hole stays locked to 120 Hz eye gaze so 32K center cuts cleanly!
                        float cosHead = dot(pDir, uHeadDir);
                        alpha *= smoothstep(uRadialCosBounds.y, uRadialCosBounds.x, cosHead);
                        float innerHole = 1.0 - smoothstep(0.8988, 0.9455, cosAng);
                        alpha *= innerHole;
                    } else {
                        alpha *= smoothstep(uRadialCosBounds.y, uRadialCosBounds.x, cosAng);
                    }
                }
                alpha *= uFadeAlpha;
                vec4 dbg = (uDebugInfo.x > 0.5)
                    ? computeTileDebugOverlay(uEye, vEye, uFeather, cosAng, uRadialCosBounds, uRadialEnabled, uDebugInfo, uDebugSync)
                    : vec4(0.0);
                if (alpha <= 0.001) {
                    gl_FragColor = dbg;
                    return;
                }

                float lon;
                float lat;
                if (uCubeFace >= 0) {
                    float safeNegZ = (abs(pDir.z) < 1e-6 && abs(pDir.x) < 1e-6) ? 1e-6 : -pDir.z;
                    lon = atan(pDir.x, safeNegZ);
                    lat = asin(clamp(pDir.y, -1.0, 1.0));
                } else {
                    lon = boundX;
                    lat = boundY;
                }

                float baseUEye;
                if (uBaseHFovRad > 4.0) {
                    baseUEye = fract((lon + PI) / TWO_PI);
                } else {
                    baseUEye = clamp((lon + 0.5 * PI) / PI, 0.0, 1.0);
                }
                float baseVEye = clamp((lat + 0.5 * PI) / PI, 0.0, 1.0);
                float baseInsetX = uBaseTexelSize.x * 1.5;
                float baseInsetY = uBaseTexelSize.y * 1.5;
                vec2 baseLogical = vec2(
                    clamp(eyeMinU + baseUEye * (eyeMaxU - eyeMinU), eyeMinU + baseInsetX, eyeMaxU - baseInsetX),
                    clamp(baseVEye, baseInsetY, 1.0 - baseInsetY)
                );
                vec3 baseRgb = texture2D(uBaseSampler, baseLogical).rgb;

                float deltaY = 0.0;
                vec3 lumaWeights = (uHdrMode > 0)
                    ? vec3(0.262700, 0.678000, 0.059300)
                    : vec3(0.212600, 0.715200, 0.072200);
                if (uSqrtCompand > 1.5) {
                    float baseY = dot(baseRgb, lumaWeights);
                    if (uLaplacianPass == 1) {
                        float encC;
                        if (uEye < 0.5) {
                            encC = rgbToYCbCrAuto(texture2D(uTexSampler, toTileSbsUv(uEye * 2.0, vEye, eyeMinU, eyeMaxU)).rgb, uHdrMode).y;
                        } else {
                            encC = rgbToYCbCrAuto(texture2D(uTexSampler, toTileSbsUv((uEye - 0.5) * 2.0, vEye, eyeMinU, eyeMaxU)).rgb, uHdrMode).z;
                        }
                        float targetY = clamp(encC / uResidualGains.y + 0.5, 0.0, 1.0);
                        deltaY = targetY - baseY;
                    } else {
                        vec3 yccHi = rgbToYCbCrAuto(texture2D(uTexSampler, toTileSbsUv(uEye, vEye, eyeMinU, eyeMaxU)).rgb, uHdrMode);
                        float targetY = clamp((yccHi.x - 0.5) / uResidualGains.x + 0.5, 0.0, 1.0);
                        deltaY = targetY - baseY;
                    }
                } else if (uLaplacianPass == 1) {
                    if (uEye < 0.5) {
                        vec3 ycc = rgbToYCbCrAuto(texture2D(uTexSampler, toTileSbsUv(uEye * 2.0, vEye, eyeMinU, eyeMaxU)).rgb, uHdrMode);
                        deltaY = decodeResidual(ycc.y, uResidualGains.y);
                    } else {
                        vec3 ycc = rgbToYCbCrAuto(texture2D(uTexSampler, toTileSbsUv((uEye - 0.5) * 2.0, vEye, eyeMinU, eyeMaxU)).rgb, uHdrMode);
                        deltaY = decodeResidual(ycc.z, uResidualGains.y);
                    }
                } else {
                    vec3 yccHi = rgbToYCbCrAuto(texture2D(uTexSampler, toTileSbsUv(uEye, vEye, eyeMinU, eyeMaxU)).rgb, uHdrMode);
                    float dyHi = decodeResidual(yccHi.x - 0.5, uResidualGains.x);
                    float dyMid;
                    if (uEye < 0.5) {
                        vec3 yccMid = rgbToYCbCrAuto(texture2D(uTexSampler, toTileSbsUv(0.5 + uEye, vEye, eyeMinU, eyeMaxU)).rgb, uHdrMode);
                        dyMid = decodeResidual(yccMid.y, uResidualGains.y);
                    } else {
                        vec3 yccMid = rgbToYCbCrAuto(texture2D(uTexSampler, toTileSbsUv(uEye - 0.5, vEye, eyeMinU, eyeMaxU)).rgb, uHdrMode);
                        dyMid = decodeResidual(yccMid.z, uResidualGains.y);
                    }
                    deltaY = dyMid + dyHi;
                }

                float baseLuma = dot(baseRgb, lumaWeights);
                float targetLuma = clamp(baseLuma + deltaY, 0.0, 1.0);
                // Preserve chroma saturation on bright high-frequency details instead of adding pure white (+deltaY);
                // smoothly blend back to additive in deep shadows (baseLuma < 0.06) to avoid dark-noise amplification.
                float ratioWeight = smoothstep(0.03, 0.12, baseLuma);
                vec3 scaledRgb = baseRgb * clamp(targetLuma / max(baseLuma, 0.03), 0.0, 2.5);
                vec3 addRgb = baseRgb + vec3(deltaY);
                vec3 reconRgb = clamp(mix(addRgb, scaledRgb, ratioWeight), 0.0, 1.0);
                reconRgb = finalizePicoOutputColor(reconRgb, uHdrMode, uOutputBits, gl_FragCoord.xy);
                float outAlpha = clamp(alpha, 0.0, 1.0);
                if (dbg.a > 0.001) {
                    reconRgb = mix(reconRgb, dbg.rgb, dbg.a);
                    outAlpha = max(outAlpha, dbg.a);
                }
                gl_FragColor = vec4(reconRgb, outAlpha);
            }
        """

        private const val VERTEX_SHADER = """
            precision highp float;
            attribute vec2 aPos;
            varying highp vec2 vLogicalUv;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vLogicalUv = aPos * 0.5 + 0.5;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES uTexSampler;
            uniform mat4 uTexMatrix;
            uniform vec2 uTexelSize;
            uniform vec4 uFeather;
            uniform int uEyeSplitMode;
            uniform float uFeatherEnabled;
            uniform vec4 uTileSphericalBounds;
            uniform vec3 uGazeDir;
            uniform vec2 uRadialCosBounds;
            uniform float uRadialEnabled;
            uniform float uFadeAlpha;
            uniform int uCubeFace;
            uniform vec3 uFaceU;
            uniform vec3 uFaceV;
            uniform vec3 uFaceN;
            uniform vec4 uDebugInfo;
            uniform vec4 uDebugSync;
            uniform int uHdrMode;
            uniform float uOutputBits;
            varying highp vec2 vLogicalUv;
            $PICO_COLOR_COMPENSATE_GLSL
            $TILE_DEBUG_OVERLAY_GLSL

            void main() {
                float minU = 0.0;
                float maxU = 1.0;
                float minV = 0.0;
                float maxV = 1.0;
                float uEye = vLogicalUv.x;
                float vEye = vLogicalUv.y;
                float eyeTexelX = uTexelSize.x;
                float eyeTexelY = uTexelSize.y;

                if (uEyeSplitMode == 1) {
                    if (vLogicalUv.x < 0.5) {
                        minU = 0.0;
                        maxU = 0.5;
                        uEye = vLogicalUv.x * 2.0;
                    } else {
                        minU = 0.5;
                        maxU = 1.0;
                        uEye = (vLogicalUv.x - 0.5) * 2.0;
                    }
                    eyeTexelX = uTexelSize.x * 2.0;
                } else if (uEyeSplitMode == 2) {
                    if (vLogicalUv.y < 0.5) {
                        minV = 0.0;
                        maxV = 0.5;
                        vEye = vLogicalUv.y * 2.0;
                    } else {
                        minV = 0.5;
                        maxV = 1.0;
                        vEye = (vLogicalUv.y - 0.5) * 2.0;
                    }
                    eyeTexelY = uTexelSize.y * 2.0;
                }

                float insetX = uTexelSize.x * 1.5;
                float insetY = uTexelSize.y * 1.5;
                vec2 safeLogicalUv = vec2(
                    clamp(vLogicalUv.x, minU + insetX, maxU - insetX),
                    clamp(vLogicalUv.y, minV + insetY, maxV - insetY)
                );
                vec2 texCoord = (uTexMatrix * vec4(safeLogicalUv, 0.0, 1.0)).xy;
                vec3 rgb = texture2D(uTexSampler, texCoord).rgb;

                float alpha = 1.0;
                if (uFeatherEnabled > 0.5) {
                    float deadX = eyeTexelX * 2.0;
                    float deadY = eyeTexelY * 2.0;
                    if (uFeather.x > 0.001) {
                        alpha *= smoothstep(deadX, max(deadX + 0.001, uFeather.x), uEye);
                    }
                    if (uFeather.y > 0.001) {
                        alpha *= smoothstep(deadX, max(deadX + 0.001, uFeather.y), 1.0 - uEye);
                    }
                    if (uFeather.z > 0.001) {
                        alpha *= smoothstep(deadY, max(deadY + 0.001, uFeather.z), vEye);
                    }
                    if (uFeather.w > 0.001) {
                        alpha *= smoothstep(deadY, max(deadY + 0.001, uFeather.w), 1.0 - vEye);
                    }
                }
                float cosAng = 1.0;
                if (uRadialEnabled > 0.5 || uDebugInfo.x > 0.5) {
                    float boundX = uTileSphericalBounds.x + uEye * uTileSphericalBounds.y;
                    float boundY = uTileSphericalBounds.z + vEye * uTileSphericalBounds.w;
                    vec3 pDir;
                    if (uCubeFace >= 0) {
                        pDir = normalize(tan(boundX) * uFaceU + tan(boundY) * uFaceV + uFaceN);
                    } else {
                        float cosLat = cos(boundY);
                        pDir = vec3(cosLat * sin(boundX), sin(boundY), -cosLat * cos(boundX));
                    }
                    cosAng = dot(pDir, uGazeDir);
                    if (uRadialEnabled > 0.5) {
                        alpha *= smoothstep(uRadialCosBounds.y, uRadialCosBounds.x, cosAng);
                    }
                }
                alpha *= uFadeAlpha;
                rgb = finalizePicoOutputColor(rgb, uHdrMode, uOutputBits, gl_FragCoord.xy);
                float outAlpha = clamp(alpha, 0.0, 1.0);
                if (uDebugInfo.x > 0.5) {
                    vec4 dbg = computeTileDebugOverlay(uEye, vEye, uFeather, cosAng, uRadialCosBounds, uRadialEnabled, uDebugInfo, uDebugSync);
                    if (dbg.a > 0.001) {
                        rgb = mix(rgb, dbg.rgb, dbg.a);
                        outAlpha = max(outAlpha, dbg.a);
                    }
                }
                gl_FragColor = vec4(rgb, outAlpha);
            }
        """
    }
}
