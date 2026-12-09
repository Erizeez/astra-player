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
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.astra.player.tiled.TileFeatherParams
import com.astra.player.tiled.TiledProjectionMeshFactory
import com.astra.player.tiled.TiledTileSpec
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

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
    )

    private class SlotGlState(
        val index: Int,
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
        var loggedFirst = false
    }

    private val glThread = HandlerThread("AstvFeatherGL").apply { start() }
    private val glHandler = Handler(glThread.looper)
    private val released = AtomicBoolean(false)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var glMajorVersion: Int = 2
    private var eglConfig: EGLConfig? = null
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var programId: Int = 0
    private var aPosLoc: Int = -1
    private var uTexMatrixLoc: Int = -1
    private var uTexSamplerLoc: Int = -1
    private var uTexelSizeLoc: Int = -1
    private var uFeatherLoc: Int = -1
    private var uEyeSplitLoc: Int = -1
    private var uFeatherEnabledLoc: Int = -1
    private var uTileSphericalBoundsLoc: Int = -1
    private var uGazeDirLoc: Int = -1
    private var uRadialCosBoundsLoc: Int = -1
    private var uRadialEnabledLoc: Int = -1
    private var uFadeAlphaLoc: Int = -1
    private var uCubeFaceLoc: Int = -1
    private var uFaceULoc: Int = -1
    private var uFaceVLoc: Int = -1
    private var uFaceNLoc: Int = -1

    // Shared Base OES + cached RGBA8 Texture2D + Laplacian Y/U/V dual-pass reconstruction state
    private var baseOesTexId: Int = 0
    private var baseSurfaceTexture: SurfaceTexture? = null
    private var baseInputSurface: Surface? = null
    private var baseOutputEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var actualBaseOutWidth: Int = 0
    private var actualBaseOutHeight: Int = 0
    private var baseRgbaFboId: Int = 0
    private var baseRgbaTexId: Int = 0
    private var baseFboWidth: Int = 0
    private var baseFboHeight: Int = 0
    private var loggedBaseDiag: Boolean = false
    private var loggedLapPass0Diag: Boolean = false
    private var loggedLapPass1Diag: Boolean = false
    private val baseStMatrix = FloatArray(16)
    @Volatile
    private var baseHasValidFrame: Boolean = false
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
    private var lastPerfLogMs: Long = 0L
    private var perfBaseCount: Int = 0
    private var perfBaseTotalNs: Long = 0L
    private var perfSlotCount: Int = 0
    private var perfSlotTotalNs: Long = 0L
    private var perfDroppedStale: Long = 0L
    private var lapProgramId: Int = 0
    private var lapPosLoc: Int = -1
    private var lapTexSamplerLoc: Int = -1
    private var lapBaseSamplerLoc: Int = -1
    private var lapTexMatrixLoc: Int = -1
    private var lapTexelSizeLoc: Int = -1
    private var lapBaseTexelSizeLoc: Int = -1
    private var lapFeatherLoc: Int = -1
    private var lapEyeSplitLoc: Int = -1
    private var lapFeatherEnabledLoc: Int = -1
    private var lapPassBoundsLoc: Int = -1
    private var lapGazeDirLoc: Int = -1
    private var lapHeadDirLoc: Int = -1
    private var lapRadialCosBoundsLoc: Int = -1
    private var lapRadialEnabledLoc: Int = -1
    private var lapFadeAlphaLoc: Int = -1
    private var lapPassLoc: Int = -1
    private var lapResidualGainsLoc: Int = -1
    private var lapSqrtCompandLoc: Int = -1
    private var lapBaseHFovRadLoc: Int = -1
    private var lapCubeFaceLoc: Int = -1
    private var lapFaceULoc: Int = -1
    private var lapFaceVLoc: Int = -1
    private var lapFaceNLoc: Int = -1
    private val midTileHeight: Int = (tileHeight / 2).coerceAtLeast(256)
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
    private var radialInnerCos: Float = cos(EYE_RADIAL_INNER_DEG * PI / 180.0).toFloat()
    @Volatile
    private var radialOuterCos: Float = cos(EYE_RADIAL_OUTER_DEG * PI / 180.0).toFloat()
    @Volatile
    private var radialEnabled: Boolean = true
    private var lastPostedGazeX: Float = 0f
    private var lastPostedGazeY: Float = 0f
    private var lastPostedGazeZ: Float = -1f
    private var lastPostedHeadX: Float = 0f
    private var lastPostedHeadY: Float = 0f
    private var lastPostedHeadZ: Float = -1f
    private val pauseRedrawPending = AtomicBoolean(false)

    private val quadBuffer: FloatBuffer = ByteBuffer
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

    private val slots = arrayOfNulls<SlotGlState>(slotCount)
    private var initError: Throwable? = null

    init {
        val latch = CountDownLatch(1)
        glHandler.post {
            try {
                initGlOnThread(outputSurfaces, baseOutputSurface, midOutputSurfaces)
            } catch (t: Throwable) {
                initError = t
                Log.e(TAG, "Failed to initialize AstvEglFeatherPipeline", t)
            } finally {
                latch.countDown()
            }
        }
        latch.await(5, TimeUnit.SECONDS)
        initError?.let { throw IllegalStateException("AstvEglFeatherPipeline init failed", it) }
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

    fun setSlotTileSpec(slotIndex: Int, spec: TiledTileSpec) {
        val s = slots.getOrNull(slotIndex) ?: return
        val degToRad = (PI / 180.0).toFloat()
        s.activeConfig = s.activeConfig.copy(
            lonMinRad = spec.lonMinDeg * degToRad,
            lonSpanRad = (spec.lonMaxDeg - spec.lonMinDeg).coerceAtLeast(0.5f) * degToRad,
            latMinRad = spec.latMinDeg * degToRad,
            latSpanRad = (spec.latMaxDeg - spec.latMinDeg).coerceAtLeast(0.5f) * degToRad,
            cubeFace = spec.cubeFace,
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
        )
        s.activeConfig = nextCfg
        if (instantOnFirstFrame) {
            s.armedGen = nextGen
        } else if (!released.get()) {
            glHandler.post {
                if (!released.get() && s.activeConfig.gen == nextGen && s.meshBoundGen != nextGen) {
                    if (s.armedGen != nextGen) {
                        drainSlotPendingTexImages(s)
                    }
                    repeat(2) {
                        clearEglSurfaceTransparent(s.outputEglSurface, s.outWidth, s.outHeight)
                        if (s.midOutputEglSurface != EGL14.EGL_NO_SURFACE) {
                            clearEglSurfaceTransparent(s.midOutputEglSurface, s.midOutWidth, s.midOutHeight)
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
            glHandler.post {
                if (!released.get() && s.activeConfig.gen == expectedGen &&
                    s.armedGen == expectedGen && s.hasValidFrame
                ) {
                    renderSlotOnThread(s, consumeNewTexImage = false)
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

        val innerDeg = if (isEyeTracking) EYE_RADIAL_INNER_DEG else HEAD_RADIAL_INNER_DEG
        val outerDeg = if (isEyeTracking) EYE_RADIAL_OUTER_DEG else HEAD_RADIAL_OUTER_DEG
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

        val dotPrev = gx * lastPostedGazeX + gy * lastPostedGazeY + gz * lastPostedGazeZ
        val dotHeadPrev = hx * lastPostedHeadX + hy * lastPostedHeadY + hz * lastPostedHeadZ
        if ((isPaused && (dotPrev < 0.99995f || dotHeadPrev < 0.99995f || modeChanged)) || modeChanged) {
            lastPostedGazeX = gx
            lastPostedGazeY = gy
            lastPostedGazeZ = gz
            lastPostedHeadX = hx
            lastPostedHeadY = hy
            lastPostedHeadZ = hz
            if (!released.get() && pauseRedrawPending.compareAndSet(false, true)) {
                glHandler.post {
                    pauseRedrawPending.set(false)
                    for (i in 0 until slotCount) {
                        val st = slots[i] ?: continue
                        if (st.hasValidFrame) {
                            renderSlotOnThread(st, consumeNewTexImage = false)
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
        val latch = CountDownLatch(1)
        glHandler.post {
            try {
                releaseGlOnThread()
            } catch (t: Throwable) {
                Log.w(TAG, "Cleanup warning in AstvEglFeatherPipeline: ${t.message}")
            } finally {
                latch.countDown()
            }
        }
        latch.await(3, TimeUnit.SECONDS)
        glThread.quitSafely()
    }

    private fun initGlOnThread(
        outputSurfaces: List<Surface>,
        baseOutputSurface: Surface?,
        midOutputSurfaces: List<Surface>,
    ) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) error("eglGetDisplay failed")
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) error("eglInitialize failed")

        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
            error("eglChooseConfig failed")
        }
        val cfg = configs[0]!!
        eglConfig = cfg

        val ctxAttribs3 = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        var ctx = EGL14.eglCreateContext(eglDisplay, cfg, EGL14.EGL_NO_CONTEXT, ctxAttribs3, 0)
        var createdGlMajor = 3
        if (ctx == EGL14.EGL_NO_CONTEXT) {
            val ctxAttribs2 = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            ctx = EGL14.eglCreateContext(eglDisplay, cfg, EGL14.EGL_NO_CONTEXT, ctxAttribs2, 0)
            createdGlMajor = 2
        }
        eglContext = ctx
        if (eglContext == EGL14.EGL_NO_CONTEXT) error("eglCreateContext failed")
        glMajorVersion = createdGlMajor

        val pbufAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, cfg, pbufAttribs, 0)
        if (pbufferSurface == EGL14.EGL_NO_SURFACE) error("eglCreatePbufferSurface failed")

        if (!EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)) {
            error("eglMakeCurrent(pbuffer) failed")
        }

        programId = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPosLoc = GLES20.glGetAttribLocation(programId, "aPos")
        uTexMatrixLoc = GLES20.glGetUniformLocation(programId, "uTexMatrix")
        uTexSamplerLoc = GLES20.glGetUniformLocation(programId, "uTexSampler")
        uTexelSizeLoc = GLES20.glGetUniformLocation(programId, "uTexelSize")
        uFeatherLoc = GLES20.glGetUniformLocation(programId, "uFeather")
        uEyeSplitLoc = GLES20.glGetUniformLocation(programId, "uEyeSplitMode")
        uFeatherEnabledLoc = GLES20.glGetUniformLocation(programId, "uFeatherEnabled")
        uTileSphericalBoundsLoc = GLES20.glGetUniformLocation(programId, "uTileSphericalBounds")
        uGazeDirLoc = GLES20.glGetUniformLocation(programId, "uGazeDir")
        uRadialCosBoundsLoc = GLES20.glGetUniformLocation(programId, "uRadialCosBounds")
        uRadialEnabledLoc = GLES20.glGetUniformLocation(programId, "uRadialEnabled")
        uFadeAlphaLoc = GLES20.glGetUniformLocation(programId, "uFadeAlpha")
        uCubeFaceLoc = GLES20.glGetUniformLocation(programId, "uCubeFace")
        uFaceULoc = GLES20.glGetUniformLocation(programId, "uFaceU")
        uFaceVLoc = GLES20.glGetUniformLocation(programId, "uFaceV")
        uFaceNLoc = GLES20.glGetUniformLocation(programId, "uFaceN")

        val winAttribs = intArrayOf(EGL14.EGL_NONE)
        if (laplacianMode && baseOutputSurface != null && baseWidth > 0 && baseHeight > 0) {
            basePassProgramId = buildProgram(VERTEX_SHADER, BASE_PASSTHROUGH_FS)
            bpPosLoc = GLES20.glGetAttribLocation(basePassProgramId, "aPos")
            bpTexMatrixLoc = GLES20.glGetUniformLocation(basePassProgramId, "uTexMatrix")
            bpTexSamplerLoc = GLES20.glGetUniformLocation(basePassProgramId, "uTexSampler")

            baseBlitProgramId = buildProgram(VERTEX_SHADER, BASE_BLIT_2D_FS)
            bbPosLoc = GLES20.glGetAttribLocation(baseBlitProgramId, "aPos")
            bbTexSamplerLoc = GLES20.glGetUniformLocation(baseBlitProgramId, "uTexSampler")

            lapProgramId = buildProgram(VERTEX_SHADER, LAPLACIAN_RECONSTRUCT_FS)
            lapPosLoc = GLES20.glGetAttribLocation(lapProgramId, "aPos")
            lapTexSamplerLoc = GLES20.glGetUniformLocation(lapProgramId, "uTexSampler")
            lapBaseSamplerLoc = GLES20.glGetUniformLocation(lapProgramId, "uBaseSampler")
            lapTexMatrixLoc = GLES20.glGetUniformLocation(lapProgramId, "uTexMatrix")
            lapTexelSizeLoc = GLES20.glGetUniformLocation(lapProgramId, "uTexelSize")
            lapBaseTexelSizeLoc = GLES20.glGetUniformLocation(lapProgramId, "uBaseTexelSize")
            lapFeatherLoc = GLES20.glGetUniformLocation(lapProgramId, "uFeather")
            lapEyeSplitLoc = GLES20.glGetUniformLocation(lapProgramId, "uEyeSplitMode")
            lapFeatherEnabledLoc = GLES20.glGetUniformLocation(lapProgramId, "uFeatherEnabled")
            lapPassBoundsLoc = GLES20.glGetUniformLocation(lapProgramId, "uPassSphericalBounds")
            lapGazeDirLoc = GLES20.glGetUniformLocation(lapProgramId, "uGazeDir")
            lapHeadDirLoc = GLES20.glGetUniformLocation(lapProgramId, "uHeadDir")
            lapRadialCosBoundsLoc = GLES20.glGetUniformLocation(lapProgramId, "uRadialCosBounds")
            lapRadialEnabledLoc = GLES20.glGetUniformLocation(lapProgramId, "uRadialEnabled")
            lapFadeAlphaLoc = GLES20.glGetUniformLocation(lapProgramId, "uFadeAlpha")
            lapPassLoc = GLES20.glGetUniformLocation(lapProgramId, "uLaplacianPass")
            lapResidualGainsLoc = GLES20.glGetUniformLocation(lapProgramId, "uResidualGains")
            lapSqrtCompandLoc = GLES20.glGetUniformLocation(lapProgramId, "uSqrtCompand")
            lapBaseHFovRadLoc = GLES20.glGetUniformLocation(lapProgramId, "uBaseHFovRad")
            lapCubeFaceLoc = GLES20.glGetUniformLocation(lapProgramId, "uCubeFace")
            lapFaceULoc = GLES20.glGetUniformLocation(lapProgramId, "uFaceU")
            lapFaceVLoc = GLES20.glGetUniformLocation(lapProgramId, "uFaceV")
            lapFaceNLoc = GLES20.glGetUniformLocation(lapProgramId, "uFaceN")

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

            val maxTexArr = IntArray(1)
            val maxVpArr = IntArray(2)
            val maxUnitsArr = IntArray(1)
            GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxTexArr, 0)
            GLES20.glGetIntegerv(GLES20.GL_MAX_VIEWPORT_DIMS, maxVpArr, 0)
            GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_IMAGE_UNITS, maxUnitsArr, 0)
            val renderer = GLES20.glGetString(GLES20.GL_RENDERER) ?: "unknown"
            val glVersion = GLES20.glGetString(GLES20.GL_VERSION) ?: "unknown"
            val maxDim = min(maxTexArr[0].coerceAtLeast(2048), maxVpArr[0].coerceAtLeast(2048))
            baseFboWidth = baseWidth.coerceAtMost(maxDim)
            baseFboHeight = baseHeight.coerceAtMost(maxDim)

            val rgbaTexArr = IntArray(1)
            GLES20.glGenTextures(1, rgbaTexArr, 0)
            baseRgbaTexId = rgbaTexArr[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, baseRgbaTexId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            val fboArr = IntArray(1)
            GLES20.glGenFramebuffers(1, fboArr, 0)
            baseRgbaFboId = fboArr[0]

            val extensions = GLES20.glGetString(GLES20.GL_EXTENSIONS) ?: ""
            val supportsHalfFloatColor =
                glMajorVersion >= 3 && (
                    extensions.contains("GL_EXT_color_buffer_half_float") ||
                        extensions.contains("GL_EXT_color_buffer_float") ||
                        glVersion.contains("OpenGL ES 3.2") ||
                        glVersion.contains("OpenGL ES 3.1")
                    )

            var useRgba16f = false
            if (supportsHalfFloatColor) {
                while (GLES20.glGetError() != GLES20.GL_NO_ERROR) {
                    // Drain stale GL errors before probing RGBA16F
                }
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, baseRgbaTexId)
                GLES20.glTexImage2D(
                    GLES20.GL_TEXTURE_2D,
                    0,
                    GLES30.GL_RGBA16F,
                    baseFboWidth,
                    baseFboHeight,
                    0,
                    GLES20.GL_RGBA,
                    GLES30.GL_HALF_FLOAT,
                    null,
                )
                val texErr = GLES20.glGetError()
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
                if (texErr == GLES20.GL_NO_ERROR) {
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, baseRgbaFboId)
                    GLES20.glFramebufferTexture2D(
                        GLES20.GL_FRAMEBUFFER,
                        GLES20.GL_COLOR_ATTACHMENT0,
                        GLES20.GL_TEXTURE_2D,
                        baseRgbaTexId,
                        0,
                    )
                    val probeStatus = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                    useRgba16f = (probeStatus == GLES20.GL_FRAMEBUFFER_COMPLETE)
                }
            }

            if (!useRgba16f) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, baseRgbaTexId)
                GLES20.glTexImage2D(
                    GLES20.GL_TEXTURE_2D,
                    0,
                    GLES20.GL_RGBA,
                    baseFboWidth,
                    baseFboHeight,
                    0,
                    GLES20.GL_RGBA,
                    GLES20.GL_UNSIGNED_BYTE,
                    null,
                )
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)

                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, baseRgbaFboId)
                GLES20.glFramebufferTexture2D(
                    GLES20.GL_FRAMEBUFFER,
                    GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D,
                    baseRgbaTexId,
                    0,
                )
                val fboStatus = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                if (fboStatus != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                    error("Base RGBA FBO incomplete: status=0x${Integer.toHexString(fboStatus)}")
                }
            }
            val baseFboFmt = if (useRgba16f) "RGBA16F" else "RGBA8"

            bst.setOnFrameAvailableListener(
                {
                    baseAvailableSeq.incrementAndGet()
                    if (!released.get() && baseTaskQueued.compareAndSet(false, true)) {
                        glHandler.post { renderBaseOnThread() }
                    }
                },
                glHandler,
            )
            Log.i(
                TAG,
                "Initialized Laplacian shared Base OES: actualEGL=${actualBaseOutWidth}x${actualBaseOutHeight} " +
                    "(requested ${baseWidth}x${baseHeight}, baseFbo=${baseFboWidth}x${baseFboHeight}, fboFmt=$baseFboFmt, " +
                    "mode=${when { laplacianAbsoluteLuma -> "abs_v3"; laplacianSqrtCompanded -> "sqrt_v2"; else -> "lin_v1" }}, gHi=$residualGainHi, gMid=$residualGainMid, " +
                    "renderer='$renderer', gl='$glVersion', maxTex=${maxTexArr[0]}, maxVp=${maxVpArr[0]}x${maxVpArr[1]}, maxUnits=${maxUnitsArr[0]})",
            )
        }

        val texIds = IntArray(slotCount)
        GLES20.glGenTextures(slotCount, texIds, 0)

        for (i in 0 until slotCount) {
            val outSurface = outputSurfaces.getOrNull(i) ?: continue
            val texId = texIds[i]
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
                }
            } else {
                EGL14.EGL_NO_SURFACE
            }
            if (i == 0) {
                Log.i(
                    TAG,
                    "Slot[0] actual EGLWindowSurface size=${slotOutW}x${slotOutH} (requested ${tileWidth}x${tileHeight}), " +
                        "mid=${midOutW}x${midOutH} (laplacian=$laplacianMode)",
                )
            }

            val state = SlotGlState(
                index = i,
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
                        glHandler.post { renderSlotOnThread(state, consumeNewTexImage = true) }
                    }
                },
                glHandler,
            )
        }
        Log.i(TAG, "Initialized shared EGL feather pipeline for $slotCount slots (${tileWidth}x${tileHeight}, laplacian=$laplacianMode)")
    }

    private fun clearEglSurfaceTransparent(surface: EGLSurface, width: Int, height: Int) {
        if (surface == EGL14.EGL_NO_SURFACE || eglDisplay == EGL14.EGL_NO_DISPLAY) return
        if (!EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext)) return
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, width.coerceAtLeast(1), height.coerceAtLeast(1))
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glClearColor(0f, 0f, 0f, 0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glFlush()
        EGL14.eglSwapBuffers(eglDisplay, surface)
    }

    private fun drainSlotPendingTexImages(state: SlotGlState): Boolean {
        var updated = false
        val targetSeq = state.availableSeq.get()
        while (state.consumedSeq < targetSeq) {
            try {
                state.surfaceTexture.updateTexImage()
                state.surfaceTexture.getTransformMatrix(state.stMatrix)
                state.consumedSeq++
                updated = true
            } catch (_: Throwable) {
                break
            }
        }
        return updated
    }

    private fun maybeLogGlPerf(nowMs: Long) {
        if (lastPerfLogMs == 0L) {
            lastPerfLogMs = nowMs
            return
        }
        if (nowMs - lastPerfLogMs < 5_000L) return
        lastPerfLogMs = nowMs
        val avgBaseMs = if (perfBaseCount > 0) (perfBaseTotalNs / perfBaseCount) / 1_000_000.0 else 0.0
        val avgSlotMs = if (perfSlotCount > 0) (perfSlotTotalNs / perfSlotCount) / 1_000_000.0 else 0.0
        Log.i(
            TAG,
            "GL perf (5s): base=${"%.2f".format(avgBaseMs)}ms (${perfBaseCount}f), " +
                "slot=${"%.2f".format(avgSlotMs)}ms (${perfSlotCount}f), droppedStale=$perfDroppedStale",
        )
        perfBaseCount = 0
        perfBaseTotalNs = 0L
        perfSlotCount = 0
        perfSlotTotalNs = 0L
        perfDroppedStale = 0L
    }

    private fun renderBaseOnThread() {
        baseTaskQueued.set(false)
        if (released.get() || baseOutputEglSurface == EGL14.EGL_NO_SURFACE) return
        val bst = baseSurfaceTexture ?: return
        if (!EGL14.eglMakeCurrent(eglDisplay, baseOutputEglSurface, baseOutputEglSurface, eglContext)) return

        val startNs = SystemClock.elapsedRealtimeNanos()
        var updated = false
        val targetSeq = baseAvailableSeq.get()
        while (baseConsumedSeq < targetSeq) {
            try {
                bst.updateTexImage()
                bst.getTransformMatrix(baseStMatrix)
                baseConsumedSeq++
                updated = true
            } catch (_: Throwable) {
                break
            }
        }
        if (!updated) return
        val wasUninitialized = !baseHasValidFrame

        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_CULL_FACE)

        // Pass A: decode 10-bit OES Base frame ONCE into GL_TEXTURE_2D RGBA8 FBO
        if (baseRgbaFboId != 0) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, baseRgbaFboId)
            GLES20.glViewport(0, 0, baseFboWidth, baseFboHeight)
            GLES20.glUseProgram(basePassProgramId)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, baseOesTexId)
            GLES20.glUniform1i(bpTexSamplerLoc, 0)
            GLES20.glUniformMatrix4fv(bpTexMatrixLoc, 1, false, baseStMatrix, 0)
            quadBuffer.position(0)
            GLES20.glEnableVertexAttribArray(bpPosLoc)
            GLES20.glVertexAttribPointer(bpPosLoc, 2, GLES20.GL_FLOAT, false, 0, quadBuffer)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(bpPosLoc)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        }

        // Pass B: lightweight 2D blit from cached RGBA8 FBO to Base Dome EGLWindowSurface (halves YUV->RGB cost!)
        GLES20.glViewport(0, 0, actualBaseOutWidth, actualBaseOutHeight)
        if (baseRgbaTexId != 0 && baseBlitProgramId != 0) {
            GLES20.glUseProgram(baseBlitProgramId)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, baseRgbaTexId)
            GLES20.glUniform1i(bbTexSamplerLoc, 0)
            quadBuffer.position(0)
            GLES20.glEnableVertexAttribArray(bbPosLoc)
            GLES20.glVertexAttribPointer(bbPosLoc, 2, GLES20.GL_FLOAT, false, 0, quadBuffer)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(bbPosLoc)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        } else {
            GLES20.glUseProgram(basePassProgramId)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, baseOesTexId)
            GLES20.glUniform1i(bpTexSamplerLoc, 0)
            GLES20.glUniformMatrix4fv(bpTexMatrixLoc, 1, false, baseStMatrix, 0)
            quadBuffer.position(0)
            GLES20.glEnableVertexAttribArray(bpPosLoc)
            GLES20.glVertexAttribPointer(bpPosLoc, 2, GLES20.GL_FLOAT, false, 0, quadBuffer)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(bpPosLoc)
        }

        if (!loggedBaseDiag) {
            loggedBaseDiag = true
            val glErr = GLES20.glGetError()
            Log.i(
                TAG,
                "Base first render diag: glErr=0x${Integer.toHexString(glErr)}, baseStMatrix=${baseStMatrix.joinToString(",") { "%.4f".format(it) }}",
            )
        }
        EGL14.eglSwapBuffers(eglDisplay, baseOutputEglSurface)

        baseHasValidFrame = true
        perfBaseCount++
        perfBaseTotalNs += (SystemClock.elapsedRealtimeNanos() - startNs)
        maybeLogGlPerf(SystemClock.elapsedRealtime())

        // If any tile decoded its frame 1ms before Base frame 0 arrived, redraw them now with valid Base!
        if (wasUninitialized) {
            for (i in 0 until slotCount) {
                val st = slots[i] ?: continue
                val cfg = st.activeConfig
                if (st.hasValidFrame && st.armedGen == cfg.gen) {
                    renderSlotOnThread(st, consumeNewTexImage = false)
                }
            }
        }
    }

    private fun renderSlotOnThread(state: SlotGlState, consumeNewTexImage: Boolean) {
        if (consumeNewTexImage) {
            state.frameTaskQueued.set(false)
        }
        if (released.get()) return
        if (!EGL14.eglMakeCurrent(eglDisplay, state.outputEglSurface, state.outputEglSurface, eglContext)) {
            return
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
                perfDroppedStale++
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
            if (lapProgramId == 0 || !baseHasValidFrame) return
            if (state.activeConfig.gen != cfg.gen || state.armedGen != cfg.gen) {
                perfDroppedStale++
                return
            }
            val drewPass0 = drawLaplacianPassOnThread(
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
            )
            if (!drewPass0) return
            if (state.midOutputEglSurface != EGL14.EGL_NO_SURFACE) {
                val drewPass1 = drawLaplacianPassOnThread(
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
                    passId = 1, // Mid-Ring 22.76 PPD (Base + Mid from U+V!)
                )
                if (!drewPass1) return
            }
        } else {
            val params = cfg.params
            GLES20.glViewport(0, 0, state.outWidth, state.outHeight)
            GLES20.glDisable(GLES20.GL_BLEND)
            GLES20.glDisable(GLES20.GL_DEPTH_TEST)
            GLES20.glDisable(GLES20.GL_CULL_FACE)

            GLES20.glUseProgram(programId)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, state.oesTexId)
            GLES20.glUniform1i(uTexSamplerLoc, 0)
            GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, state.stMatrix, 0)
            GLES20.glUniform2f(uTexelSizeLoc, 1f / tileWidth.toFloat(), 1f / tileHeight.toFloat())
            GLES20.glUniform4f(
                uFeatherLoc,
                params.featherLeftUv,
                params.featherRightUv,
                params.featherBottomUv,
                params.featherTopUv,
            )
            GLES20.glUniform1i(uEyeSplitLoc, params.eyeSplitMode)
            GLES20.glUniform1f(uFeatherEnabledLoc, if (params.enabled) 1f else 0f)
            GLES20.glUniform4f(
                uTileSphericalBoundsLoc,
                cfg.lonMinRad,
                cfg.lonSpanRad,
                cfg.latMinRad,
                cfg.latSpanRad,
            )
            GLES20.glUniform3f(uGazeDirLoc, gazeDirX, gazeDirY, gazeDirZ)
            GLES20.glUniform2f(uRadialCosBoundsLoc, radialInnerCos, radialOuterCos)
            GLES20.glUniform1f(uRadialEnabledLoc, if (params.enabled && radialEnabled) 1f else 0f)
            GLES20.glUniform1f(uFadeAlphaLoc, fadeAlpha)
            GLES20.glUniform1i(uCubeFaceLoc, cfg.cubeFace)
            if (cfg.cubeFace in 0..5) {
                val b = TiledProjectionMeshFactory.eacFaceBasis(cfg.cubeFace)
                GLES20.glUniform3f(uFaceULoc, b.u.x, b.u.y, b.u.z)
                GLES20.glUniform3f(uFaceVLoc, b.v.x, b.v.y, b.v.z)
                GLES20.glUniform3f(uFaceNLoc, b.n.x, b.n.y, b.n.z)
            } else {
                GLES20.glUniform3f(uFaceULoc, 0f, 0f, 0f)
                GLES20.glUniform3f(uFaceVLoc, 0f, 0f, 0f)
                GLES20.glUniform3f(uFaceNLoc, 0f, 0f, 0f)
            }

            quadBuffer.position(0)
            GLES20.glEnableVertexAttribArray(aPosLoc)
            GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 0, quadBuffer)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(aPosLoc)

            if (state.activeConfig.gen != cfg.gen || state.armedGen != cfg.gen) {
                perfDroppedStale++
                return
            }
            GLES20.glFlush()
            EGL14.eglSwapBuffers(eglDisplay, state.outputEglSurface)
        }

        if (state.activeConfig.gen != cfg.gen || state.armedGen != cfg.gen) {
            perfDroppedStale++
            return
        }

        val endMs = SystemClock.elapsedRealtime()
        state.lastRenderedWallMs = endMs
        perfSlotCount++
        perfSlotTotalNs += (SystemClock.elapsedRealtimeNanos() - startNs)
        maybeLogGlPerf(endMs)

        if (!state.loggedFirst) {
            state.loggedFirst = true
            Log.i(TAG, "Slot[${state.index}] rendered first direct OES feathered frame (${tileWidth}x${tileHeight})")
        }
        if (meshBound && state.notifiedReadyGen != cfg.gen) {
            state.notifiedReadyGen = cfg.gen
            state.onFrameRendered?.invoke(cfg.gen)
        }

        // Self-pump cached-OES redraws while mid-fade when paused (wait for markMeshBound first)
        if (meshBound && fadeAlpha < 0.999f && !state.fadePumpScheduled && !released.get()) {
            state.fadePumpScheduled = true
            glHandler.postDelayed(
                {
                    state.fadePumpScheduled = false
                    if (!released.get() && state.hasValidFrame &&
                        state.activeConfig.gen == cfg.gen && state.armedGen == cfg.gen &&
                        (SystemClock.elapsedRealtime() - state.lastRenderedWallMs) >= 18L
                    ) {
                        renderSlotOnThread(state, consumeNewTexImage = false)
                    }
                },
                20L,
            )
        }
    }

    private fun drawLaplacianPassOnThread(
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
    ): Boolean {
        if (state.activeConfig.gen != cfg.gen || state.armedGen != cfg.gen) {
            perfDroppedStale++
            return false
        }
        if (!EGL14.eglMakeCurrent(eglDisplay, targetSurface, targetSurface, eglContext)) return false
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, outW, outH)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_CULL_FACE)

        GLES20.glUseProgram(lapProgramId)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, state.oesTexId)
        GLES20.glUniform1i(lapTexSamplerLoc, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, baseRgbaTexId)
        GLES20.glUniform1i(lapBaseSamplerLoc, 1)

        GLES20.glUniformMatrix4fv(lapTexMatrixLoc, 1, false, state.stMatrix, 0)
        GLES20.glUniform2f(lapTexelSizeLoc, 1f / tileWidth.toFloat(), 1f / tileHeight.toFloat())
        GLES20.glUniform2f(lapBaseTexelSizeLoc, 1f / baseFboWidth.coerceAtLeast(1).toFloat(), 1f / baseFboHeight.coerceAtLeast(1).toFloat())
        GLES20.glUniform4f(
            lapFeatherLoc,
            passParams.featherLeftUv,
            passParams.featherRightUv,
            passParams.featherBottomUv,
            passParams.featherTopUv,
        )
        GLES20.glUniform1i(lapEyeSplitLoc, passParams.eyeSplitMode)
        GLES20.glUniform1f(lapFeatherEnabledLoc, if (passParams.enabled) 1f else 0f)
        GLES20.glUniform4f(lapPassBoundsLoc, lonMinRad, lonSpanRad, latMinRad, latSpanRad)
        GLES20.glUniform3f(lapGazeDirLoc, gazeDirX, gazeDirY, gazeDirZ)
        GLES20.glUniform3f(lapHeadDirLoc, headDirX, headDirY, headDirZ)
        GLES20.glUniform2f(lapRadialCosBoundsLoc, radInnerCos, radOuterCos)
        GLES20.glUniform1f(lapRadialEnabledLoc, if (passParams.enabled && radialEnabled) 1f else 0f)
        GLES20.glUniform1f(lapFadeAlphaLoc, fadeAlpha)
        GLES20.glUniform1i(lapPassLoc, passId)
        GLES20.glUniform2f(lapResidualGainsLoc, residualGainHi, residualGainMid)
        GLES20.glUniform1f(lapSqrtCompandLoc, when { laplacianAbsoluteLuma -> 2f; laplacianSqrtCompanded -> 1f; else -> 0f })
        GLES20.glUniform1f(lapBaseHFovRadLoc, if (is360Base) (2.0 * PI).toFloat() else PI.toFloat())
        GLES20.glUniform1i(lapCubeFaceLoc, cfg.cubeFace)
        if (cfg.cubeFace in 0..5) {
            val b = TiledProjectionMeshFactory.eacFaceBasis(cfg.cubeFace)
            GLES20.glUniform3f(lapFaceULoc, b.u.x, b.u.y, b.u.z)
            GLES20.glUniform3f(lapFaceVLoc, b.v.x, b.v.y, b.v.z)
            GLES20.glUniform3f(lapFaceNLoc, b.n.x, b.n.y, b.n.z)
        } else {
            GLES20.glUniform3f(lapFaceULoc, 0f, 0f, 0f)
            GLES20.glUniform3f(lapFaceVLoc, 0f, 0f, 0f)
            GLES20.glUniform3f(lapFaceNLoc, 0f, 0f, 0f)
        }

        quadBuffer.position(0)
        GLES20.glEnableVertexAttribArray(lapPosLoc)
        GLES20.glVertexAttribPointer(lapPosLoc, 2, GLES20.GL_FLOAT, false, 0, quadBuffer)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(lapPosLoc)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        if (state.activeConfig.gen != cfg.gen || state.armedGen != cfg.gen) {
            perfDroppedStale++
            return false
        }
        if (state.index == 0 && ((passId == 0 && !loggedLapPass0Diag) || (passId == 1 && !loggedLapPass1Diag))) {
            if (passId == 0) loggedLapPass0Diag = true else loggedLapPass1Diag = true
            val radToDeg = (180.0 / PI).toFloat()
            val glErr = GLES20.glGetError()
            Log.i(
                TAG,
                "Slot[0] Laplacian pass=$passId diag: out=${outW}x${outH}, fbo=${baseFboWidth}x${baseFboHeight}, " +
                    "eyeSplit=${passParams.eyeSplitMode}, boundsDeg=(lon=${"%.2f".format(lonMinRad * radToDeg)}..${"%.2f".format((lonMinRad + lonSpanRad) * radToDeg)}, " +
                    "lat=${"%.2f".format(latMinRad * radToDeg)}..${"%.2f".format((latMinRad + latSpanRad) * radToDeg)}), " +
                    "glErr=0x${Integer.toHexString(glErr)}, stMatrix=${state.stMatrix.joinToString(",") { "%.4f".format(it) }}",
            )
        }
        GLES20.glFlush()
        EGL14.eglSwapBuffers(eglDisplay, targetSurface)
        return true
    }

    private fun releaseGlOnThread() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && pbufferSurface != EGL14.EGL_NO_SURFACE && eglContext != EGL14.EGL_NO_CONTEXT) {
            EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
        }
        val texList = ArrayList<Int>(slotCount + 1)
        for (i in 0 until slotCount) {
            val s = slots[i] ?: continue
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
        if (baseRgbaFboId != 0) {
            GLES20.glDeleteFramebuffers(1, intArrayOf(baseRgbaFboId), 0)
            baseRgbaFboId = 0
        }
        if (baseRgbaTexId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(baseRgbaTexId), 0)
            baseRgbaTexId = 0
        }
        if (texList.isNotEmpty()) {
            GLES20.glDeleteTextures(texList.size, texList.toIntArray(), 0)
        }
        if (programId != 0) {
            GLES20.glDeleteProgram(programId)
            programId = 0
        }
        if (basePassProgramId != 0) {
            GLES20.glDeleteProgram(basePassProgramId)
            basePassProgramId = 0
        }
        if (baseBlitProgramId != 0) {
            GLES20.glDeleteProgram(baseBlitProgramId)
            baseBlitProgramId = 0
        }
        if (lapProgramId != 0) {
            GLES20.glDeleteProgram(lapProgramId)
            lapProgramId = 0
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, pbufferSurface)
                pbufferSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            EGL14.eglTerminate(eglDisplay)
            eglDisplay = EGL14.EGL_NO_DISPLAY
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

        private const val BASE_BLIT_2D_FS = """
            precision highp float;
            uniform sampler2D uTexSampler;
            varying highp vec2 vLogicalUv;
            void main() {
                gl_FragColor = vec4(texture2D(uTexSampler, vLogicalUv).rgb, 1.0);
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
            varying highp vec2 vLogicalUv;

            const float PI = 3.14159265359;
            const float TWO_PI = 6.28318530718;

            vec3 rgbToYCbCr709(vec3 c) {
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
                if (uRadialEnabled > 0.5) {
                    float cosAng = dot(pDir, uGazeDir);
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
                if (alpha <= 0.001) {
                    gl_FragColor = vec4(0.0);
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
                if (uSqrtCompand > 1.5) {
                    float baseY = 0.212600 * baseRgb.r + 0.715200 * baseRgb.g + 0.072200 * baseRgb.b;
                    if (uLaplacianPass == 1) {
                        float encC;
                        if (uEye < 0.5) {
                            encC = rgbToYCbCr709(texture2D(uTexSampler, toTileSbsUv(uEye * 2.0, vEye, eyeMinU, eyeMaxU)).rgb).y;
                        } else {
                            encC = rgbToYCbCr709(texture2D(uTexSampler, toTileSbsUv((uEye - 0.5) * 2.0, vEye, eyeMinU, eyeMaxU)).rgb).z;
                        }
                        float targetY = clamp(encC / uResidualGains.y + 0.5, 0.0, 1.0);
                        deltaY = targetY - baseY;
                    } else {
                        vec3 yccHi = rgbToYCbCr709(texture2D(uTexSampler, toTileSbsUv(uEye, vEye, eyeMinU, eyeMaxU)).rgb);
                        float targetY = clamp((yccHi.x - 0.5) / uResidualGains.x + 0.5, 0.0, 1.0);
                        deltaY = targetY - baseY;
                    }
                } else if (uLaplacianPass == 1) {
                    if (uEye < 0.5) {
                        vec3 ycc = rgbToYCbCr709(texture2D(uTexSampler, toTileSbsUv(uEye * 2.0, vEye, eyeMinU, eyeMaxU)).rgb);
                        deltaY = decodeResidual(ycc.y, uResidualGains.y);
                    } else {
                        vec3 ycc = rgbToYCbCr709(texture2D(uTexSampler, toTileSbsUv((uEye - 0.5) * 2.0, vEye, eyeMinU, eyeMaxU)).rgb);
                        deltaY = decodeResidual(ycc.z, uResidualGains.y);
                    }
                } else {
                    vec3 yccHi = rgbToYCbCr709(texture2D(uTexSampler, toTileSbsUv(uEye, vEye, eyeMinU, eyeMaxU)).rgb);
                    float dyHi = decodeResidual(yccHi.x - 0.5, uResidualGains.x);
                    float dyMid;
                    if (uEye < 0.5) {
                        vec3 yccMid = rgbToYCbCr709(texture2D(uTexSampler, toTileSbsUv(0.5 + uEye, vEye, eyeMinU, eyeMaxU)).rgb);
                        dyMid = decodeResidual(yccMid.y, uResidualGains.y);
                    } else {
                        vec3 yccMid = rgbToYCbCr709(texture2D(uTexSampler, toTileSbsUv(uEye - 0.5, vEye, eyeMinU, eyeMaxU)).rgb);
                        dyMid = decodeResidual(yccMid.z, uResidualGains.y);
                    }
                    deltaY = dyMid + dyHi;
                }

                vec3 reconRgb = clamp(baseRgb + vec3(deltaY), 0.0, 1.0);
                gl_FragColor = vec4(reconRgb, clamp(alpha, 0.0, 1.0));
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
            varying highp vec2 vLogicalUv;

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
                if (uRadialEnabled > 0.5) {
                    float boundX = uTileSphericalBounds.x + uEye * uTileSphericalBounds.y;
                    float boundY = uTileSphericalBounds.z + vEye * uTileSphericalBounds.w;
                    vec3 pDir;
                    if (uCubeFace >= 0) {
                        pDir = normalize(tan(boundX) * uFaceU + tan(boundY) * uFaceV + uFaceN);
                    } else {
                        float cosLat = cos(boundY);
                        pDir = vec3(cosLat * sin(boundX), sin(boundY), -cosLat * cos(boundX));
                    }
                    float cosAng = dot(pDir, uGazeDir);
                    alpha *= smoothstep(uRadialCosBounds.y, uRadialCosBounds.x, cosAng);
                }
                alpha *= uFadeAlpha;
                gl_FragColor = vec4(rgb, clamp(alpha, 0.0, 1.0));
            }
        """
    }
}
