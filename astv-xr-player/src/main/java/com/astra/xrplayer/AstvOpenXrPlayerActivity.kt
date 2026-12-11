package com.astra.xrplayer

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import com.astra.astv.core.AstvContract
import com.astra.astv.core.AstvCoreHeader
import com.astra.astv.core.AstvDecoderEngine
import com.astra.astv.core.AstvFramePacingTracker
import com.astra.astv.core.AstvLaunchParams
import com.astra.astv.core.AstvPlaybackResult
import com.astra.astv.core.AstvProjection
import com.astra.astv.core.AstvRandomAccessStream
import com.astra.astv.core.AstvSourceMode
import com.astra.astv.core.AstvStereoLayout
import com.astra.astv.core.FileAstvStream
import com.astra.astv.core.HttpRangeAstvStream
import com.astra.astv.core.PfdAstvStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class AstvOpenXrPlayerActivity : ComponentActivity(), XrPlayerNativeCallbacks {
    companion object {
        private const val TAG = "AstvXrActivity"
        private const val EYE_TRACKING_PERMISSION = "com.picovr.permission.EYE_TRACKING"
        private const val HAND_TRACKING_PERMISSION = "com.picovr.permission.HAND_TRACKING"
        private const val REQ_EYE_PERMISSION = 5101
        private const val PERMISSION_TIMEOUT_MS = 3000L
        private const val HUD_AUTO_HIDE_MS = 8000L

        private const val BTN_PLAY_PAUSE = 1 shl 0
        private const val BTN_EXIT = 1 shl 1
        private const val BTN_DEBUG_TOGGLE = 1 shl 2
        private const val BTN_HUD_TOGGLE = 1 shl 3
        private const val BTN_RECENTER = 1 shl 4
        private const val BTN_PINCH_HELD = 1 shl 5
        private const val BTN_POINTER_DOWN = 1 shl 6
        private const val BTN_POINTER_UP = 1 shl 7
        private const val BTN_POINTER_CANCEL = 1 shl 8
        private const val BTN_EMPTY_TAP = 1 shl 9
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val startedOnce = AtomicBoolean(false)
    private val exitingStarted = AtomicBoolean(false)

    private lateinit var launchParams: AstvLaunchParams
    private var astvStream: AstvRandomAccessStream? = null
    private var astvHeader: AstvCoreHeader? = null
    private var decoderEngine: AstvDecoderEngine? = null

    private var baseSurfaceTexture: SurfaceTexture? = null
    private var baseSurface: Surface? = null
    private var tileSurfaceTextures: Array<SurfaceTexture> = emptyArray()
    private var tileSurfaces: Array<Surface> = emptyArray()
    private var stCallbackThread: HandlerThread? = null
    private var stCallbackHandler: Handler? = null
    private val stAvailableSeq = Array(7) { AtomicLong(0L) }
    private val stConsumedSeq = LongArray(7)
    private val tileDrainedScratch = IntArray(6)
    private val texMatrixScratch = FloatArray(16)
    private val pacingTracker = AstvFramePacingTracker()
    private val pacingSummaryLogged = AtomicBoolean(false)
    private var prevBaseDrops = 0L
    private var prevTileDrops = 0L
    private var prevBaseReleased = 0L

    private var composeHudHost: ComposeXrHudHost? = null
    @Volatile private var hudVisibleState = false
    @Volatile private var tileDebugState = false
    @Volatile private var showPerfState = false
    @Volatile private var activeColorSpace = "P3"
    @Volatile private var lastHudInteractionMs = 0L
    @Volatile private var lastEyeTracked = false
    @Volatile private var lastFpsNow = 0f
    @Volatile private var lastGpuMsNow = -1f
    @Volatile private var lastActiveTilesCount = 0
    private var lastStickSeekMs = 0L
    private var lastStickVolMs = 0L

    private val intsScratch = IntArray(28)
    private val floatsScratch = FloatArray(88)

    // Optional Bridge Service Keepalive + Result Messenger to :app
    private var bridgeMessenger: Messenger? = null
    private var bridgeBound = false
    private val bridgeConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            bridgeMessenger = service?.let { Messenger(it) }
            Log.i(TAG, "Bound to Astra StreamBridgeService")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bridgeMessenger = null
        }
    }

    private val permTimeoutRunnable = Runnable {
        Log.w(TAG, "Eye tracking permission dialog timeout; proceeding")
        beginPlaybackPipeline()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val parsed = AstvContract.fromLaunchIntent(intent)
        if (parsed == null) {
            Log.e(TAG, "Missing ASTV launch parameters in Intent")
            finish()
            return
        }
        launchParams = parsed
        tileDebugState = parsed.debugTileGrid
        hudVisibleState = parsed.showHudOnStart
        activeColorSpace = parsed.colorSpacePref.ifBlank { "P3" }
        lastHudInteractionMs = SystemClock.elapsedRealtime()

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        root.addView(
            TextView(this).apply {
                setBackgroundColor(Color.BLACK)
                setTextColor(Color.WHITE)
                textSize = 18f
                gravity = Gravity.CENTER
                text = "Astra XR Player\n${parsed.title}\nLoading OpenXR..."
            }
        )
        setContentView(root)
        composeHudHost = ComposeXrHudHost(this, root) { action, frac ->
            val d = decoderEngine ?: return@ComposeXrHudHost
            Log.i(TAG, "Compose HUD action=$action frac=${"%.2f".format(frac)}")
            handleHudAction(action, frac, d)
            lastHudInteractionMs = SystemClock.elapsedRealtime()
            composeHudHost?.updateState(
                buildHudSnapshot(
                    dec = d,
                    eyeTracked = lastEyeTracked,
                    fpsNow = lastFpsNow,
                    gpuMsNow = lastGpuMsNow,
                    activeTiles = lastActiveTilesCount,
                ),
                lastHudInteractionMs,
            )
        }.apply {
            setHudVisible(hudVisibleState)
        }

        Log.i(
            TAG,
            "onCreate mode=${parsed.sourceMode} title=${parsed.title} startMs=${parsed.startPositionMs} " +
                "loop=${parsed.loopEnabled} autoExit=${parsed.autoExitSec}s caller=${parsed.callerPackage}"
        )

        bindBridgeServiceIfNeeded()

        val missingPermissions = ArrayList<String>(2).apply {
            if (checkSelfPermission(EYE_TRACKING_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
                add(EYE_TRACKING_PERMISSION)
            }
            if (checkSelfPermission(HAND_TRACKING_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
                add(HAND_TRACKING_PERMISSION)
            }
        }
        if (missingPermissions.isEmpty()) {
            beginPlaybackPipeline()
        } else {
            mainHandler.postDelayed(permTimeoutRunnable, PERMISSION_TIMEOUT_MS)
            requestPermissions(missingPermissions.toTypedArray(), REQ_EYE_PERMISSION)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_EYE_PERMISSION) {
            mainHandler.removeCallbacks(permTimeoutRunnable)
            beginPlaybackPipeline()
        }
    }

    private fun bindBridgeServiceIfNeeded() {
        val shouldBind = launchParams.sourceMode == AstvSourceMode.BRIDGE_HTTP ||
            launchParams.callerPackage == AstvContract.BRIDGE_SERVICE_PACKAGE
        if (!shouldBind) return
        val bindIntent = Intent().apply {
            component = ComponentName(AstvContract.BRIDGE_SERVICE_PACKAGE, AstvContract.BRIDGE_SERVICE_CLASS)
        }
        runCatching {
            bridgeBound = bindService(
                bindIntent,
                bridgeConn,
                Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
            )
            Log.i(TAG, "bindService(AstvStreamBridgeService) => $bridgeBound")
        }.onFailure { t ->
            Log.w(TAG, "Unable to bind bridge service: ${t.message}")
        }
    }

    private fun beginPlaybackPipeline() {
        if (!startedOnce.compareAndSet(false, true)) return
        mainHandler.removeCallbacks(permTimeoutRunnable)

        if (!NativeAstvXrBridge.ensureLoaded()) {
            Log.e(TAG, "Native OpenXR library load failed")
            returnToCaller(AstvPlaybackResult(launchParams.mediaKey, launchParams.originalMediaUri, launchParams.startPositionMs, 0L, "native_load_error", 0f, -1f, false))
            return
        }

        Thread({
            try {
                val stream = openSourceStream(launchParams)
                val header = AstvCoreHeader.open(stream)
                astvStream = stream
                astvHeader = header
                Log.i(
                    TAG,
                    "ASTV Header opened: ${header.title} ${header.sourceWidth}x${header.sourceHeight} " +
                        "base=${header.baseWidth}x${header.baseHeight} (${header.baseProjection}) tiles=${header.tiles.size} slots=${header.maxActiveSlots} " +
                        "coding=${header.tileCoding} color=${header.colorTransfer} range=${header.colorRange} fps=${header.fps} durMs=${header.durationUs / 1000}"
                )

                val stereoInt = when (header.stereoLayout) {
                    AstvStereoLayout.MONO -> 0
                    AstvStereoLayout.SBS_LR -> 1
                    AstvStereoLayout.SBS_RL -> 2
                    AstvStereoLayout.TB_LR -> 3
                    AstvStereoLayout.TB_RL -> 4
                }
                val hFovRad = if (header.projection == AstvProjection.EQUIRECT_360) 6.2831853f else 3.1415927f
                val lapMode = when (header.tileCoding) {
                    AstvCoreHeader.TILE_CODING_LAPLACIAN_YUV_V1 -> 1
                    AstvCoreHeader.TILE_CODING_LAPLACIAN_YUV_V2 -> 2
                    AstvCoreHeader.TILE_CODING_LAPLACIAN_YUV_V3 -> 3
                    else -> 0
                }
                val hdrMode = when {
                    header.isHlg -> 3
                    header.isPq -> 4
                    else -> 0
                }
                val tileRefW = header.tiles.firstOrNull()?.spec?.width ?: 1280
                val tileRefH = header.tiles.firstOrNull()?.spec?.height ?: 1280

                val packedLapMode = (lapMode and 0x0F) or (if (header.isBaseEac) 0x10 else 0)

                NativeAstvXrBridge.nativeStartSession(
                    activity = this,
                    stereoLayout = stereoInt,
                    baseHFovRad = hFovRad,
                    baseWidth = header.baseWidth,
                    baseHeight = header.baseHeight,
                    tileWidth = tileRefW,
                    tileHeight = tileRefH,
                    laplacianMode = packedLapMode,
                    residualGainHi = header.residualGainHi,
                    residualGainMid = header.residualGainMid,
                    hdrMode = hdrMode,
                    debugTileGrid = launchParams.debugTileGrid,
                    showHudOnStart = launchParams.showHudOnStart,
                    targetHz = 90.0f,
                    colorSpacePref = activeColorSpace,
                    autoExitSec = launchParams.autoExitSec,
                    callbackObj = this,
                )
            } catch (t: Throwable) {
                Log.e(TAG, "Failed opening ASTV stream/header: ${t.message}", t)
                returnToCaller(
                    AstvPlaybackResult(
                        mediaKey = launchParams.mediaKey,
                        originalMediaUri = launchParams.originalMediaUri,
                        lastPositionMs = launchParams.startPositionMs,
                        durationMs = 0L,
                        exitReason = "open_error:${t.message}",
                        avgFps = 0f,
                        avgGpuMs = -1f,
                        completed = false,
                    )
                )
            }
        }, "AstvXrOpenStream").start()
    }

    private fun openSourceStream(params: AstvLaunchParams): AstvRandomAccessStream {
        return when (params.sourceMode) {
            AstvSourceMode.PFD_URI -> {
                val uri = Uri.parse(params.sourceUri)
                val pfd = contentResolver.openFileDescriptor(uri, "r")
                    ?: throw IllegalStateException("openFileDescriptor returned null for ${params.sourceUri}")
                PfdAstvStream(pfd, params.sourceUri)
            }
            AstvSourceMode.BRIDGE_HTTP -> {
                HttpRangeAstvStream(params.sourceUri)
            }
            AstvSourceMode.DIRECT_PATH -> {
                val parsedPath = Uri.parse(params.sourceUri).path ?: params.sourceUri.removePrefix("file://")
                FileAstvStream(File(parsedPath))
            }
        }
    }

    override fun onNativeOesTexturesCreated(texIds: IntArray) {
        val header = astvHeader ?: return
        val stream = astvStream ?: return
        if (texIds.size < 7) return

        val tileRefW = header.tiles.firstOrNull()?.spec?.width ?: 1280
        val tileRefH = header.tiles.firstOrNull()?.spec?.height ?: 1280

        for (i in stAvailableSeq.indices) {
            stAvailableSeq[i].set(0L)
            stConsumedSeq[i] = 0L
        }
        prevBaseDrops = 0L
        prevTileDrops = 0L
        prevBaseReleased = 0L

        stCallbackHandler = null
        runCatching { stCallbackThread?.quitSafely() }
        val cbThread = HandlerThread("AstvStCallback", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        val cbHandler = Handler(cbThread.looper)
        stCallbackThread = cbThread
        stCallbackHandler = cbHandler

        val bSt = SurfaceTexture(texIds[0]).apply {
            setDefaultBufferSize(header.baseWidth, header.baseHeight)
            setOnFrameAvailableListener({ stAvailableSeq[0].incrementAndGet() }, cbHandler)
        }
        val bSurf = Surface(bSt)

        val tSts = Array(6) { idx ->
            SurfaceTexture(texIds[idx + 1]).apply {
                setDefaultBufferSize(tileRefW, tileRefH)
                setOnFrameAvailableListener({ stAvailableSeq[idx + 1].incrementAndGet() }, cbHandler)
            }
        }
        val tSurfs = Array(6) { idx -> Surface(tSts[idx]) }

        baseSurfaceTexture = bSt
        baseSurface = bSurf
        tileSurfaceTextures = tSts
        tileSurfaces = tSurfs

        decoderEngine = AstvDecoderEngine(
            stream = stream,
            header = header,
            baseSurface = bSurf,
            tileSurfaces = tSurfs.toList(),
            startPositionMs = launchParams.startPositionMs,
            initialLoopEnabled = launchParams.loopEnabled,
            initialVolume = launchParams.volume,
            initialSpeed = launchParams.playbackSpeed,
            onFirstBaseFrame = { Log.i(TAG, "ASTV first base decoded frame released") },
            onEnded = { Log.i(TAG, "ASTV playback reached non-looping end") },
            onError = { err -> Log.e(TAG, "ASTV decoder error: $err") },
            tileAvailableSeqProvider = { idx -> stAvailableSeq[idx + 1].get() },
        ).apply { start() }
    }

    override fun onNativePrepareFrame(
        gazeYawDeg: Float,
        gazePitchDeg: Float,
        headYawDeg: Float,
        headPitchDeg: Float,
        eyeTracked: Boolean,
        hudVisible: Boolean,
        hoverValid: Boolean,
        triggerClicked: Boolean,
        hoverU: Float,
        hoverV: Float,
        buttonMask: Int,
        thumbX: Float,
        thumbY: Float,
        fpsNow: Float,
        gpuMsNow: Float,
        colorSpaceName: String,
        outInts: IntArray,
        outFloats: FloatArray,
        outTexMatrices: FloatArray,
    ): Boolean {
        val dec = decoderEngine
        val nowMs = SystemClock.elapsedRealtime()
        activeColorSpace = colorSpaceName

        if (dec != null) {
            dec.updateGaze(gazeYawDeg, gazePitchDeg, headYawDeg, headPitchDeg, eyeTracked)

            // Handle direct controller button shortcuts
            if ((buttonMask and BTN_EXIT) != 0) {
                NativeAstvXrBridge.nativeStopSession(false, "controller_exit")
            }
            if ((buttonMask and BTN_DEBUG_TOGGLE) != 0) {
                tileDebugState = !tileDebugState
                NativeAstvXrBridge.nativeSetDebugTileGrid(tileDebugState)
            }
            if ((buttonMask and BTN_HUD_TOGGLE) != 0) {
                hudVisibleState = !hudVisibleState
                NativeAstvXrBridge.nativeSetHudVisible(hudVisibleState)
                composeHudHost?.setHudVisible(hudVisibleState)
                lastHudInteractionMs = nowMs
            }
            if ((buttonMask and BTN_RECENTER) != 0) {
                NativeAstvXrBridge.nativeRecenter()
            }
            if ((buttonMask and BTN_PLAY_PAUSE) != 0) {
                if (!hudVisibleState || !hoverValid) {
                    dec.togglePause()
                }
            }

            // Empty-sky tap (or button tap when HUD hidden) toggles Compose HUD visibility
            if ((buttonMask and BTN_EMPTY_TAP) != 0 || (triggerClicked && (!hudVisibleState || !hoverValid))) {
                hudVisibleState = !hudVisibleState
                NativeAstvXrBridge.nativeSetHudVisible(hudVisibleState)
                composeHudHost?.setHudVisible(hudVisibleState)
                lastHudInteractionMs = nowMs
                Log.i(TAG, "Empty tap toggled HUD visible=$hudVisibleState")
            }

            // Inject real Android hover/touch/drag MotionEvents into offscreen Jetpack Compose HUD
            val pointerDown = (buttonMask and BTN_POINTER_DOWN) != 0
            val pointerUp = (buttonMask and BTN_POINTER_UP) != 0
            val pointerCancel = (buttonMask and BTN_POINTER_CANCEL) != 0
            val pointerHeld = (buttonMask and BTN_PINCH_HELD) != 0
            composeHudHost?.dispatchPointerFrame(
                hudVisible = hudVisibleState,
                hoverValid = hoverValid,
                u = hoverU,
                v = hoverV,
                pointerDown = pointerDown,
                pointerHeld = pointerHeld,
                pointerUp = pointerUp,
                pointerCancel = pointerCancel,
            )

            // Thumbstick left/right = +/- 5s seek; up/down = volume
            if (kotlin.math.abs(thumbX) > 0.65f && (nowMs - lastStickSeekMs) >= 420L) {
                lastStickSeekMs = nowMs
                dec.seekRelativeMs(if (thumbX > 0f) 5_000L else -5_000L)
                lastHudInteractionMs = nowMs
            }
            if (kotlin.math.abs(thumbY) > 0.65f && (nowMs - lastStickVolMs) >= 140L) {
                lastStickVolMs = nowMs
                dec.setVolume(dec.getVolume() + if (thumbY > 0f) 0.08f else -0.08f)
            }

            if (hudVisibleState && (hoverValid || pointerHeld)) {
                lastHudInteractionMs = nowMs
            } else if (hudVisibleState && !dec.isPaused() && (nowMs - lastHudInteractionMs) > HUD_AUTO_HIDE_MS) {
                hudVisibleState = false
                NativeAstvXrBridge.nativeSetHudVisible(false)
                composeHudHost?.setHudVisible(false)
            }

            // Drain SurfaceTextures BEFORE fillNativeRenderState so consumed sequence numbers strictly
            // gate tile visibility until the newly released BufferQueue frame is latched onto OES.
            var baseDrainedNow = 0
            baseSurfaceTexture?.let { st ->
                val targetSeq = stAvailableSeq[0].get()
                while (stConsumedSeq[0] < targetSeq && baseDrainedNow < 8) {
                    val ok = runCatching { st.updateTexImage() }.isSuccess
                    if (!ok) break
                    stConsumedSeq[0]++
                    baseDrainedNow++
                }
                st.getTransformMatrix(texMatrixScratch)
                System.arraycopy(texMatrixScratch, 0, outTexMatrices, 0, 16)
            }
            for (i in tileSurfaceTextures.indices) {
                val st = tileSurfaceTextures[i]
                val seqIdx = i + 1
                val targetSeq = stAvailableSeq[seqIdx].get()
                var drained = 0
                while (stConsumedSeq[seqIdx] < targetSeq && drained < 8) {
                    val ok = runCatching { st.updateTexImage() }.isSuccess
                    if (!ok) break
                    stConsumedSeq[seqIdx]++
                    drained++
                }
                if (i < tileDrainedScratch.size) {
                    tileDrainedScratch[i] = drained
                }
                st.getTransformMatrix(texMatrixScratch)
                System.arraycopy(texMatrixScratch, 0, outTexMatrices, seqIdx * 16, 16)
            }

            dec.onRenderFrameConsumed()
            dec.fillNativeRenderState(intsScratch, floatsScratch, stConsumedSeq)
            System.arraycopy(intsScratch, 0, outInts, 0, minOf(intsScratch.size, outInts.size))
            System.arraycopy(floatsScratch, 0, outFloats, 0, minOf(floatsScratch.size, outFloats.size))

            if (dec.isBaseReady() && !dec.isPaused()) {
                val frameNowNs = System.nanoTime()
                val baseDropsNow = dec.getBaseSteadyDropCount()
                val tileDropsNow = dec.getTileSteadyDropCount()
                val baseDropDelta = (baseDropsNow - prevBaseDrops).coerceAtLeast(0L)
                val tileDropDelta = (tileDropsNow - prevTileDrops).coerceAtLeast(0L)
                prevBaseDrops = baseDropsNow
                prevTileDrops = tileDropsNow
                val baseReleasedNow = dec.getBaseRenderedFrames()
                val baseReleasedDelta = (baseReleasedNow - prevBaseReleased).coerceAtLeast(0L)
                prevBaseReleased = baseReleasedNow

                val coreSlotIdx = dec.getCurrentGazeCoreSlotIndex()
                val coreReady = coreSlotIdx in 0..5 && intsScratch[4 + coreSlotIdx * 4] != 0
                val coreDrained = if (coreReady) tileDrainedScratch[coreSlotIdx] else 0
                val basePts = dec.getBaseLastRenderedPtsUs()
                val corePts = if (coreReady) dec.getSlotLastRenderedPtsUs(coreSlotIdx) else -1L
                pacingTracker.onRenderedFrame(
                    nowNs = frameNowNs,
                    baseDrained = baseDrainedNow,
                    coreSlotIdx = coreSlotIdx,
                    coreReady = coreReady,
                    coreDrained = coreDrained,
                    baseLastPtsUs = basePts,
                    coreLastPtsUs = corePts,
                    baseCodecDropsDelta = baseDropDelta,
                    tileCodecDropsDelta = tileDropDelta,
                    baseReleasedDelta = baseReleasedDelta,
                )
                pacingTracker.maybeFormatPeriodicTick(frameNowNs)?.let {
                    Log.i("AstvPacing", it)
                }
            } else {
                pacingTracker.onPausedOrReset()
            }

            lastEyeTracked = eyeTracked
            lastFpsNow = fpsNow
            lastGpuMsNow = gpuMsNow
            if (hudVisibleState) {
                var activeTiles = 0
                for (i in 0 until 6) {
                    if (intsScratch[4 + i * 4] != 0) activeTiles++
                }
                lastActiveTilesCount = activeTiles
                composeHudHost?.updateState(
                    buildHudSnapshot(
                        dec = dec,
                        eyeTracked = eyeTracked,
                        fpsNow = fpsNow,
                        gpuMsNow = gpuMsNow,
                        activeTiles = activeTiles,
                        hoverValid = hoverValid,
                        hoverU = hoverU,
                        hoverV = hoverV,
                        pinchHeld = pointerHeld,
                    ),
                    nowMs,
                )
            }
        }
        return true
    }

    private fun handleHudAction(action: HudAction, frac: Float, dec: AstvDecoderEngine) {
        when (action) {
            HudAction.NONE -> Unit
            HudAction.TOGGLE_PLAY_PAUSE -> dec.togglePause()
            HudAction.SEEK_BACK_10S -> dec.seekRelativeMs(-15_000L)
            HudAction.SEEK_FWD_10S -> dec.seekRelativeMs(15_000L)
            HudAction.SEEK_FRACTION -> dec.seekToMs((dec.getDurationMs().toFloat() * frac).toLong())
            HudAction.TOGGLE_LOOP -> dec.setLooping(!dec.isLooping())
            HudAction.CYCLE_COLOR_SPACE -> {
                val next = when (activeColorSpace) {
                    "P3" -> "REC2020"
                    "REC2020" -> "REC709"
                    else -> "P3"
                }
                activeColorSpace = next
                NativeAstvXrBridge.nativeSetColorSpace(next)
            }
            HudAction.TOGGLE_TILE_DEBUG -> {
                tileDebugState = !tileDebugState
                NativeAstvXrBridge.nativeSetDebugTileGrid(tileDebugState)
            }
            HudAction.TOGGLE_PERF -> {
                showPerfState = !showPerfState
            }
            HudAction.RECENTER -> NativeAstvXrBridge.nativeRecenter()
            HudAction.EXIT_TO_HALL -> NativeAstvXrBridge.nativeStopSession(false, "hud_exit")
        }
    }

    private fun buildHudSnapshot(
        dec: AstvDecoderEngine,
        eyeTracked: Boolean,
        fpsNow: Float,
        gpuMsNow: Float,
        activeTiles: Int,
        hoverValid: Boolean = false,
        hoverU: Float = 0.5f,
        hoverV: Float = 0.5f,
        pinchHeld: Boolean = false,
    ): HudStateSnapshot = HudStateSnapshot(
        title = astvHeader?.title ?: launchParams.title,
        positionMs = dec.getPositionMs(),
        durationMs = dec.getDurationMs(),
        paused = dec.isPaused(),
        looping = dec.isLooping(),
        colorSpace = activeColorSpace,
        tileDebug = tileDebugState,
        showPerf = showPerfState,
        fps = fpsNow,
        gpuMs = gpuMsNow,
        eyeTracked = eyeTracked,
        activeTiles = activeTiles,
        hotSwaps = dec.getHotSwapCount(),
        lastSwapMs = dec.getLastHotSwapMs(),
        audioLoops = dec.getAudioLoopCount(),
        hoverValid = hoverValid,
        hoverU = hoverU,
        hoverV = hoverV,
        volume = dec.getVolume(),
        pinchHeld = pinchHeld,
    )

    override fun onNativePullHudRgba(dstBytes: ByteArray): Boolean {
        return composeHudHost?.copyRgbaIfDirty(dstBytes) ?: false
    }

    override fun onNativeSessionFinished(
        ok: Boolean,
        errorMsg: String,
        avgFps: Float,
        avgGpuMs: Float,
        exitReason: String,
    ) {
        val dec = decoderEngine
        val posMs = dec?.getPositionMs() ?: launchParams.startPositionMs
        val durMs = dec?.getDurationMs() ?: (astvHeader?.durationUs ?: 0L) / 1000L
        val loops = dec?.getAudioLoopCount() ?: 0
        val swaps = dec?.getHotSwapCount() ?: 0
        val baseFrames = dec?.getBaseRenderedFrames() ?: 0L

        Log.i(
            TAG,
            "ASTV_XR_SESSION_DONE ok=$ok reason=$exitReason avgFps=${"%.2f".format(avgFps)} " +
                "avgGpuMs=${"%.2f".format(avgGpuMs)} posMs=$posMs durMs=$durMs baseFrames=$baseFrames " +
                "swaps=$swaps audioLoops=$loops err=$errorMsg"
        )
        emitPacingSummaryOnce()

        releaseDecodersAndSurfaces()
        returnToCaller(
            AstvPlaybackResult(
                mediaKey = launchParams.mediaKey,
                originalMediaUri = launchParams.originalMediaUri,
                lastPositionMs = posMs,
                durationMs = durMs,
                exitReason = if (ok) exitReason else "error:$errorMsg",
                avgFps = avgFps,
                avgGpuMs = avgGpuMs,
                completed = !launchParams.loopEnabled && durMs > 0L && posMs >= durMs - 1000L,
            )
        )
    }

    private fun releaseDecodersAndSurfaces() {
        runCatching { decoderEngine?.stop() }
        decoderEngine = null
        runCatching { baseSurface?.release() }
        baseSurface = null
        runCatching { baseSurfaceTexture?.release() }
        baseSurfaceTexture = null
        tileSurfaces.forEach { runCatching { it.release() } }
        tileSurfaces = emptyArray()
        tileSurfaceTextures.forEach { runCatching { it.release() } }
        tileSurfaceTextures = emptyArray()
        stCallbackHandler = null
        runCatching { stCallbackThread?.quitSafely() }
        stCallbackThread = null
        runCatching { astvStream?.close() }
        astvStream = null
    }

    private fun returnToCaller(result: AstvPlaybackResult) {
        if (!exitingStarted.compareAndSet(false, true)) return

        val bundle = AstvContract.toResultBundle(result)
        // 1. Report over bound Messenger bridge (instantaneous SQLite history update while :app is awake)
        bridgeMessenger?.let { m ->
            runCatching {
                val msg = Message.obtain(null, AstvContract.MSG_REPORT_RESULT).apply {
                    data = bundle
                }
                m.send(msg)
            }
        }
        // 2. Also send signed explicit broadcast fallback
        if (launchParams.callerPackage.isNotBlank()) {
            runCatching {
                val bIntent = Intent(AstvContract.ACTION_ASTV_RESULT).apply {
                    setPackage(launchParams.callerPackage)
                    putExtras(bundle)
                }
                sendBroadcast(bIntent, AstvContract.BRIDGE_PERMISSION)
            }
        }

        mainHandler.post {
            if (bridgeBound) {
                runCatching { unbindService(bridgeConn) }
                bridgeBound = false
            }
            if (launchParams.callerPackage.isNotBlank() && launchParams.callerActivity.isNotBlank()) {
                runCatching {
                    val backIntent = Intent().apply {
                        component = ComponentName(launchParams.callerPackage, launchParams.callerActivity)
                        addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP
                        )
                        putExtras(bundle)
                    }
                    startActivity(backIntent)
                }.onFailure { t ->
                    Log.w(TAG, "Return to caller failed: ${t.message}")
                }
            }
            if (!isFinishing && !isDestroyed) {
                finish()
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        NativeAstvXrBridge.stopSessionIfLoaded(false, "back_pressed")
        super.onBackPressed()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(permTimeoutRunnable)
        composeHudHost?.destroy()
        composeHudHost = null
        emitPacingSummaryOnce()
        NativeAstvXrBridge.stopSessionIfLoaded(true, "activity_destroyed")
        releaseDecodersAndSurfaces()
        if (bridgeBound) {
            runCatching { unbindService(bridgeConn) }
            bridgeBound = false
        }
        super.onDestroy()
    }

    private fun emitPacingSummaryOnce() {
        if (pacingSummaryLogged.compareAndSet(false, true)) {
            for (line in pacingTracker.formatFinalSummaryLines()) {
                Log.i("AstvPacing", line)
            }
        }
    }
}
