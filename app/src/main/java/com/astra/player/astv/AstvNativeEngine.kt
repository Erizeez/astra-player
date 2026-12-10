package com.astra.player.astv

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.PlaybackParams
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.astra.player.model.StereoLayout
import com.astra.player.player.EnginePlaybackState
import com.astra.player.tiled.GazeViewportTracker
import com.astra.player.tiled.TileFeatherParams
import com.astra.player.tiled.TileSlotDiagnostics
import com.astra.player.tiled.TiledDiagnosticsState
import com.astra.player.tiled.TiledProjectionMeshFactory
import com.astra.player.tiled.TiledTileSpec
import com.astra.player.tiled.TrackingSource
import com.astra.player.vfs.RandomAccessMediaStream
import com.astra.player.vfs.VfsRegistry
import com.astra.player.vr.ProjectionMeshFactory
import com.astra.player.vr.StageViewOrientation
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.VideoComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.SurfaceRenderTexture
import com.pico.spatial.core.ecs.resource.VideoMaterial
import com.pico.spatial.core.ecs.video.DisplayMode
import com.pico.spatial.core.ecs.video.VideoDimensionMode
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.min

/**
 * Native Route-A Ultimate Playback Engine for single-file `.astv` (Astra Spatial Tiled Video):
 *
 * - Single SMB/VFS file handle + single `AstvReader` thread using offset-sorted coalesced sequential
 *   reads (eliminates multi-player SMB monitor contention & moov/open RTT storms).
 * - 1 resident Base hardware HEVC `MediaCodec` + up to 4 resident same-resolution Tile hardware
 *   `MediaCodec` slots: eye-tracked tile switching performs zero-reconfigure `codec.flush()` hot-swaps!
 * - Single shared `AstvEglFeatherPipeline` GL thread (1 OES->EGL pass, < 1.5 ms, 0 intermediate FBOs).
 * - Physical 0-frame PTS lockstep driven by 1 single master clock (AudioTrack / monotonic clock):
 *   Base and all 4 Tiles release matching `presentationTimeUs` frames in the exact same tick!
 */
class AstvNativeEngine(
    private val vfsRegistry: VfsRegistry,
    private val scope: CoroutineScope,
    private val domeOrientationProvider: () -> StageViewOrientation,
    private val onStateChanged: (EnginePlaybackState, String?) -> Unit,
    private val onFirstFrameRendered: () -> Unit = {},
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val gazeTracker = GazeViewportTracker(scope, domeOrientationProvider)

    private val _diagnosticsFlow = MutableStateFlow(TiledDiagnosticsState())
    val diagnosticsFlow: StateFlow<TiledDiagnosticsState> = _diagnosticsFlow.asStateFlow()

    @Volatile
    private var activeHeader: AstvFileHeader? = null
    @Volatile
    private var activeSlotCount: Int = 4
    @Volatile
    private var activeUri: String? = null
    private var mediaStream: RandomAccessMediaStream? = null

    // Entities owned by ImmersiveStageScreen
    private var baseEntity: Entity? = null
    private var tileEntities: List<Entity> = emptyList()
    private val meshCache = HashMap<String, MeshResource>()

    // Base output surface
    private var baseSrt: SurfaceRenderTexture? = null
    private var baseSurface: Surface? = null

    // Tile output surfaces + single shared EGL OES feathering pipeline
    private val tileSrts = arrayOfNulls<SurfaceRenderTexture>(MAX_TILE_SLOTS)
    private val tileOutputSurfaces = arrayOfNulls<Surface>(MAX_TILE_SLOTS)
    // Optional Mid-Ring (22.76 PPD) surfaces when playing Trick-1 `laplacian_yuv_v1` files (0 extra decoders!)
    private val midTileSrts = arrayOfNulls<SurfaceRenderTexture>(MAX_TILE_SLOTS)
    private val midTileOutputSurfaces = arrayOfNulls<Surface>(MAX_TILE_SLOTS)
    private var eglPipeline: AstvEglFeatherPipeline? = null

    // Resident hardware decoder slot state (accessed exclusively on engineThread once started)
    private class VideoSlotState(
        val isBase: Boolean,
        val slotIndex: Int, // -1 for base, 0..3 for tiles
    ) {
        var codec: MediaCodec? = null
        @Volatile
        var trackId: Int = -1
        @Volatile
        var tileId: String? = null
        var feedGopIdx: Int = 0
        var feedFrameIdx: Int = 0
        var needsCsd: Boolean = true
        var pendingOutIdx: Int = -1
        var pendingOutPtsUs: Long = -1L
        var lastRenderedPtsUs: Long = -1L
        @Volatile
        var swapGen: Long = 0L
        /** Synchronously updated on engineThread when this generation's first frame is released to Surface. */
        var releasedFirstFrameGen: Long = -1L
        @Volatile
        var firstFrameRendered: Boolean = false
        @Volatile
        var switchStartedAtMs: Long = 0L
        @Volatile
        var ioReadyAtMs: Long = 0L
        @Volatile
        var lastSwitchLatencyMs: Long = 0L
        @Volatile
        var lastIoMs: Long = 0L
        @Volatile
        var lastDecodeMs: Long = 0L
        @Volatile
        var lastFadeMs: Long = 0L
        @Volatile
        var lastDriftMs: Long = 0L
        var seekTargetPtsUs: Long = -1L
        val codecLock = Any()
        val flushing = AtomicBoolean(false)
    }

    private val baseSlot = VideoSlotState(isBase = true, slotIndex = -1)
    private val tileSlots = List(MAX_TILE_SLOTS) { VideoSlotState(isBase = false, slotIndex = it) }

    // Audio decoder + AudioTrack master clock
    private var audioCodec: MediaCodec? = null
    private var audioTrack: AudioTrack? = null
    private var audioFeedGopIdx: Int = 0
    private var audioFeedFrameIdx: Int = 0
    private var audioStartPtsUs: Long = 0L
    private var audioClockAnchored: Boolean = false
    private var audioStartPtsAnchored: Boolean = false
    private var audioSeekSkipBeforePtsUs: Long = 0L
    private var audioTrackPaused: Boolean = true
    private var audioFramesWritten: Long = 0L
    private var audioSampleRate: Int = 48000
    private var audioHeadOrigin: Long = 0L
    private var lastAudioHead: Long = 0L
    private var lastAudioHeadAdvanceMs: Long = 0L
    private var pendingPcmBytes: ByteArray? = null
    private var pendingPcmOffset: Int = 0
    private var pendingPcmRemaining: Int = 0

    // Bounded GOP packet cache: gopIdx -> (trackId -> frames)
    private val gopCache = ConcurrentHashMap<Int, ConcurrentHashMap<Int, List<AstvFrame>>>()
    private val readerWakeLock = Object()
    private val running = AtomicBoolean(false)
    private var readerThread: Thread? = null
    private var engineThread: Thread? = null
    private val sessionGen = AtomicLong(0L)
    private val lifecycleExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AstvLifecycle").apply { isDaemon = true }
    }
    private val codecFlushExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "AstvCodecFlush").apply { isDaemon = true }
    }
    @Volatile
    private var startupCurtainRevealed: Boolean = false

    // Playback transport & clock state
    @Volatile
    private var desiredPlaying: Boolean = true
    @Volatile
    private var desiredVolume: Float = 0.85f
    @Volatile
    private var desiredSpeed: Float = 1.0f
    @Volatile
    private var force2D: Boolean = false
    @Volatile
    private var tilesVisible: Boolean = true
    @Volatile
    private var tilesFrozen: Boolean = false
    @Volatile
    private var featherEnabled: Boolean = true
    @Volatile
    private var debugOverlayEnabled: Boolean = false
    @Volatile
    private var isScrubbingFlag: Boolean = false
    private var wasPlayingBeforeScrub: Boolean = false
    private var baseFirstFrameNotified: Boolean = false
    private var totalSwitches: Int = 0

    // Shared atomic position & seek requests
    private val currentMasterPtsUs = AtomicLong(0L)
    private val pendingSeekPtsUs = AtomicLong(-1L)
    private val pendingTileToggleRefresh = AtomicBoolean(false)
    @Volatile
    private var currentActiveGopIdx: Int = 0
    @Volatile
    private var requestedTrackIds: Set<Int> = emptySet()
    @Volatile
    private var urgentTrackIds: Set<Int> = emptySet()
    @Volatile
    private var latestSwapTotalMs: Long = 0L
    @Volatile
    private var latestSwapIoMs: Long = 0L
    @Volatile
    private var latestSwapDecodeMs: Long = 0L
    @Volatile
    private var latestSwapFadeMs: Long = 0L

    fun isActive(): Boolean = activeHeader != null

    fun attachStageEntities(baseDome: Entity, tiles: List<Entity>) {
        baseEntity = baseDome
        tileEntities = tiles
        tileEntities.forEach { it.enabled = false }
        val h = activeHeader
        if (h != null) {
            bindBaseEntity(h)
            rebindAllTileEntities(h)
        }
        updateTransform(domeOrientationProvider())
    }

    fun detachStageEntities() {
        baseEntity?.let { ent ->
            runCatching { ent.components.remove(VideoComponent::class.java) }
            runCatching { ent.enabled = false }
        }
        baseEntity = null
        tileEntities.forEach { ent ->
            runCatching { ent.components.remove(VideoComponent::class.java) }
            runCatching { ent.enabled = false }
        }
        tileEntities = emptyList()
    }

    fun updateTransform(orientation: StageViewOrientation) {
        val pos = Vector3(0f, com.astra.player.vr.StageViewTransform.EYE_HEIGHT_METERS, 0f)
        val rot = EulerAngles(orientation.pitchDeg, orientation.yawDeg, 0f)
        baseEntity?.components?.get(TransformComponent::class.java)?.apply {
            setPosition(pos)
            setEulerAngles(rot)
        }
        tileEntities.forEach { ent ->
            ent.components.get(TransformComponent::class.java)?.apply {
                setPosition(pos)
                setEulerAngles(rot)
            }
        }
    }

    private fun runOnMainSyncOrBail(expectedGen: Long, block: () -> Unit): Boolean {
        if (sessionGen.get() != expectedGen) return false
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
            return sessionGen.get() == expectedGen
        }
        val latch = CountDownLatch(1)
        var err: Throwable? = null
        mainHandler.post {
            try {
                if (sessionGen.get() == expectedGen) {
                    block()
                }
            } catch (t: Throwable) {
                err = t
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(3_000L, TimeUnit.MILLISECONDS)) return false
        err?.let { throw it }
        return sessionGen.get() == expectedGen
    }

    fun openAstvMedia(
        uriString: String,
        header: AstvFileHeader,
        startPositionMs: Long = 0L,
    ) {
        stop()
        val myGen = sessionGen.incrementAndGet()
        activeUri = uriString
        activeHeader = header
        activeSlotCount = header.maxActiveSlots.coerceIn(1, MAX_TILE_SLOTS)
        baseFirstFrameNotified = false
        startupCurtainRevealed = false
        totalSwitches = 0
        latestSwapTotalMs = 0L
        latestSwapIoMs = 0L
        latestSwapDecodeMs = 0L
        latestSwapFadeMs = 0L
        desiredPlaying = true
        isScrubbingFlag = false

        val startUs = (startPositionMs.coerceAtLeast(0L) * 1000L).coerceIn(0L, (header.durationUs - 1L).coerceAtLeast(0L))
        currentMasterPtsUs.set(startUs)
        currentActiveGopIdx = header.findGopForPts(startUs)

        // Start tracking early without blocking UI thread so initial pose is ready in background
        runCatching { gazeTracker.start() }
        onStateChanged(EnginePlaybackState.PREPARING, null)

        lifecycleExecutor.execute {
            if (sessionGen.get() != myGen) return@execute
            try {
                // Wait briefly (up to 60ms) in background for live HMD/EYE orientation so we don't guess (0,0)
                val poseWaitDeadline = SystemClock.elapsedRealtime() + 60L
                while (sessionGen.get() == myGen && SystemClock.elapsedRealtime() < poseWaitDeadline) {
                    val cur = gazeTracker.sampleFlow.value
                    if (cur.source != TrackingSource.NONE || cur.hasHmd) break
                    Thread.sleep(10L)
                }
                if (sessionGen.get() != myGen) return@execute

                val initGaze = gazeTracker.sampleFlow.value
                val initSchedule = AstvTileScheduler.selectActiveTiles(
                    header = header,
                    gazeYawDeg = initGaze.yawDeg,
                    gazePitchDeg = initGaze.pitchDeg,
                    slotCountOverride = activeSlotCount,
                    hasHmd = initGaze.hasHmd,
                    hmdYawDeg = initGaze.hmdYawDeg,
                    hmdPitchDeg = initGaze.hmdPitchDeg,
                )
                val nowWall = SystemClock.elapsedRealtime()
                baseSlot.releasedFirstFrameGen = -1L
                baseSlot.lastRenderedPtsUs = -1L
                baseSlot.flushing.set(false)
                for (i in 0 until activeSlotCount) {
                    val slot = tileSlots[i]
                    slot.tileId = initSchedule.slotTileIds[i]
                    slot.trackId = initSchedule.slotTrackIds[i] ?: -1
                    slot.releasedFirstFrameGen = -1L
                    slot.flushing.set(false)
                    slot.firstFrameRendered = false
                    slot.switchStartedAtMs = nowWall
                    slot.ioReadyAtMs = 0L
                    slot.lastFadeMs = 0L
                }
                updateRequestedTracks(header)

                // Launch IO reader IMMEDIATELY so GOP 0 reads overlap in parallel with surface/EGL setup
                running.set(true)
                readerThread = Thread({ runReaderLoop(uriString, header) }, "AstvReader").apply {
                    isDaemon = true
                    start()
                }

                // Allocate Surfaces on main thread safely, then spin up EGL/shaders in background
                if (!runOnMainSyncOrBail(myGen) { createRenderSurfaces(header) }) {
                    return@execute
                }
                initEglPipeline(header, initGaze)
                if (sessionGen.get() != myGen) return@execute

                // Bind Base + Tile meshes on main thread with startup curtain STILL CLOSED (enabled = false)
                if (!runOnMainSyncOrBail(myGen) {
                        bindBaseEntity(header)
                        for (i in 0 until activeSlotCount) {
                            val tid = tileSlots[i].tileId ?: continue
                            val info = header.tileById[tid] ?: continue
                            bindTileEntity(i, header, info.spec, expectedGen = tileSlots[i].swapGen)
                        }
                    }
                ) {
                    return@execute
                }

                engineThread = Thread({ runEngineLoop(header, startUs, myGen) }, "AstvEngineLoop").apply {
                    isDaemon = true
                    priority = Thread.MAX_PRIORITY - 1
                    start()
                }

                publishDiagnostics(header)
                Log.i(
                    TAG,
                    "Opened ASTV '${header.title}' (${header.sourceWidth}x${header.sourceHeight}, " +
                        "${header.tiles.size} tiles, ${header.gopCount} GOPs, audio=${header.hasAudio}) " +
                        "initGaze=(${"%.1f".format(initGaze.yawDeg)},${"%.1f".format(initGaze.pitchDeg)}) uri=$uriString",
                )
            } catch (t: Throwable) {
                if (sessionGen.get() == myGen) {
                    Log.e(TAG, "Failed to open ASTV media: ${t.message}", t)
                    stop()
                    mainHandler.post { onStateChanged(EnginePlaybackState.ERROR, "ASTV 打开失败: ${t.message}") }
                }
            }
        }
    }

    private fun shouldUseMidRing(header: AstvFileHeader): Boolean =
        header.isLaplacianResidual && !(header.fpsNum > 65 && activeSlotCount >= 6)

    private fun baseSurfaceDims(header: AstvFileHeader): Pair<Int, Int> {
        val fullW = header.baseWidth.coerceAtLeast(1920)
        val fullH = header.baseHeight.coerceAtLeast(1080)
        return if (header.isLaplacianResidual && header.fpsNum > 65 && activeSlotCount >= 6) {
            min(fullW, 3840) to min(fullH, 960)
        } else {
            fullW to fullH
        }
    }

    private fun createRenderSurfaces(header: AstvFileHeader) {
        val (baseOutW, baseOutH) = baseSurfaceDims(header)
        val bSrt = SurfaceRenderTexture(
            width = baseOutW,
            height = baseOutH,
        ).apply { toGlobal() }
        if (!bSrt.valid) error("Failed to create base SurfaceRenderTexture")
        baseSrt = bSrt
        baseSurface = bSrt.acquireSurface() ?: error("Failed to acquire base Surface")

        val tileW = header.tiles.firstOrNull()?.spec?.width?.coerceAtLeast(1024) ?: 3072
        val tileH = header.tiles.firstOrNull()?.spec?.height?.coerceAtLeast(1024) ?: 2304
        val midH = (tileH / 2).coerceAtLeast(256)
        val useMidRing = shouldUseMidRing(header)
        for (i in 0 until activeSlotCount) {
            val tSrt = SurfaceRenderTexture(width = tileW, height = tileH).apply { toGlobal() }
            if (!tSrt.valid) error("Failed to create tile[$i] SurfaceRenderTexture")
            tileSrts[i] = tSrt
            tileOutputSurfaces[i] = tSrt.acquireSurface() ?: error("Failed to acquire tile[$i] Surface")

            if (useMidRing) {
                val mSrt = SurfaceRenderTexture(width = tileW, height = midH).apply { toGlobal() }
                if (!mSrt.valid) error("Failed to create midTile[$i] SurfaceRenderTexture")
                midTileSrts[i] = mSrt
                midTileOutputSurfaces[i] = mSrt.acquireSurface() ?: error("Failed to acquire midTile[$i] Surface")
            }
        }
    }

    private fun initEglPipeline(header: AstvFileHeader, initGaze: com.astra.player.tiled.GazeViewportSample) {
        val tileW = header.tiles.firstOrNull()?.spec?.width?.coerceAtLeast(1024) ?: 3072
        val tileH = header.tiles.firstOrNull()?.spec?.height?.coerceAtLeast(1024) ?: 2304
        val isLaplacian = header.isLaplacianResidual
        val useMidRing = shouldUseMidRing(header)
        val outList = (0 until activeSlotCount).map {
            tileOutputSurfaces[it] ?: error("Missing tile[$it] surface")
        }
        val midOutList = if (useMidRing) {
            (0 until activeSlotCount).map { midTileOutputSurfaces[it] ?: error("Missing midTile[$it] surface") }
        } else {
            emptyList()
        }

        val pipe = AstvEglFeatherPipeline(
            slotCount = activeSlotCount,
            tileWidth = tileW,
            tileHeight = tileH,
            outputSurfaces = outList,
            laplacianMode = isLaplacian,
            baseWidth = header.baseWidth.coerceAtLeast(1920),
            baseHeight = header.baseHeight.coerceAtLeast(1080),
            baseOutputSurface = if (isLaplacian) baseSurface else null,
            midOutputSurfaces = midOutList,
            residualGainHi = header.residualGainHi,
            residualGainMid = header.residualGainMid,
            laplacianSqrtCompanded = header.isLaplacianSqrtCompanded,
            laplacianAbsoluteLuma = header.isLaplacianAbsoluteLuma,
            is360Base = header.projection == com.astra.player.model.VideoProjection.EQUIRECT_360,
            hdrMode = when {
                header.isHlg -> AstvEglFeatherPipeline.HDR_MODE_HLG
                header.isPq -> AstvEglFeatherPipeline.HDR_MODE_PQ
                else -> AstvEglFeatherPipeline.HDR_MODE_SDR
            },
        ).also { p ->
            for (i in 0 until activeSlotCount) {
                val slot = tileSlots[i]
                p.setSlotFrameCallback(i) { renderedGen ->
                    if (slot.swapGen != renderedGen) return@setSlotFrameCallback
                    if (!slot.firstFrameRendered && slot.tileId != null) {
                        slot.firstFrameRendered = true
                        val nowMs = SystemClock.elapsedRealtime()
                        if (slot.switchStartedAtMs > 0L) {
                            val totalMs = (nowMs - slot.switchStartedAtMs).coerceAtLeast(0L)
                            val ioMs = if (slot.ioReadyAtMs >= slot.switchStartedAtMs) {
                                (slot.ioReadyAtMs - slot.switchStartedAtMs).coerceAtMost(totalMs)
                            } else {
                                0L
                            }
                            val decMs = (totalMs - ioMs).coerceAtLeast(0L)
                            slot.lastSwitchLatencyMs = totalMs
                            slot.lastIoMs = ioMs
                            slot.lastDecodeMs = decMs
                            latestSwapTotalMs = totalMs
                            latestSwapIoMs = ioMs
                            latestSwapDecodeMs = decMs
                            latestSwapFadeMs = slot.lastFadeMs
                        }
                        if (startupCurtainRevealed) {
                            mainHandler.post {
                                if (activeHeader != null && slot.swapGen == renderedGen && slot.tileId != null && startupCurtainRevealed) {
                                    tileEntities.getOrNull(i)?.enabled = tilesVisible
                                    if (useMidRing) {
                                        tileEntities.getOrNull(i + MID_ENTITY_OFFSET)?.enabled = tilesVisible
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        val frameDurUs = (1_000_000L * header.fpsDen) / header.fpsNum.coerceAtLeast(1)
        pipe.setFrameDurationUs(frameDurUs)
        pipe.setDebugOverlayEnabled(debugOverlayEnabled)
        eglPipeline = pipe

        pipe.updateGazeMask(
            gazeYawDeg = initGaze.yawDeg,
            gazePitchDeg = initGaze.pitchDeg,
            radialMaskEnabled = featherEnabled && !tilesFrozen,
            isEyeTracking = initGaze.source == TrackingSource.EYE,
            isPaused = true,
            headYawDeg = if (initGaze.hasHmd) initGaze.hmdYawDeg else initGaze.yawDeg,
            headPitchDeg = if (initGaze.hasHmd) initGaze.hmdPitchDeg else initGaze.pitchDeg,
        )

        for (i in 0 until activeSlotCount) {
            val tid = tileSlots[i].tileId ?: continue
            val info = header.tileById[tid] ?: continue
            val midSpec = if (useMidRing) info.toMidRingSpec() else null
            val gen = pipe.beginHotSwap(
                slotIndex = i,
                spec = info.spec,
                params = TileFeatherParams.fromTile(info.spec, header.stereoLayout, featherEnabled),
                midSpec = midSpec,
                midParams = midSpec?.let { TileFeatherParams.fromTile(it, header.stereoLayout, featherEnabled) }
                    ?: TileFeatherParams.DISABLED,
                instantOnFirstFrame = true,
            )
            tileSlots[i].swapGen = gen
        }
    }

    private fun bindBaseEntity(header: AstvFileHeader) {
        val ent = baseEntity ?: return
        val srt = baseSrt ?: return
        if (!srt.valid) return

        val mesh = ProjectionMeshFactory.createMesh(
            projection = header.projection,
            displayAspect = 2f,
            domeRadiusMeters = TiledProjectionMeshFactory.BASE_DOME_RADIUS_METERS,
        )
        val dimMode = resolveDimensionMode(header.stereoLayout, force2D)
        val material = VideoMaterial(
            BlendingMode.OPAQUE,
            dimMode,
            MaterialCullingMode.NONE,
            Color4.BLACK,
        ).apply {
            bindSurfaceRenderTexture(srt)
        }
        val comp = VideoComponent(mesh, material)
        ent.components.set(comp)
        if (header.stereoLayout.isStereo) {
            comp.setDisplayMode(if (force2D) DisplayMode.MONO else DisplayMode.STEREO)
        }
        ent.enabled = startupCurtainRevealed
    }

    private fun bindTileEntity(
        slotIdx: Int,
        header: AstvFileHeader,
        spec: TiledTileSpec,
        expectedGen: Long = -1L,
        updateGlFeather: Boolean = false,
    ) {
        val slotState = tileSlots.getOrNull(slotIdx) ?: return
        if (expectedGen >= 0L && slotState.swapGen != expectedGen) return
        if (slotState.tileId != spec.id) return
        val ent = tileEntities.getOrNull(slotIdx) ?: return
        val srt = tileSrts.getOrNull(slotIdx) ?: return
        if (!srt.valid) return

        if (updateGlFeather) {
            eglPipeline?.setSlotTileSpec(slotIdx, spec)
            eglPipeline?.setSlotFeatherParams(
                slotIdx,
                TileFeatherParams.fromTile(
                    tile = spec,
                    stereoLayout = header.stereoLayout,
                    enabled = featherEnabled,
                ),
            )
        }

        val dimMode = resolveDimensionMode(header.stereoLayout, force2D)
        val blending = if (featherEnabled) BlendingMode.TRANSPARENT else BlendingMode.OPAQUE
        val readyNow = startupCurtainRevealed && tilesVisible && slotState.firstFrameRendered && (expectedGen < 0L || slotState.swapGen == expectedGen)

        // Bind concentric 22.76 PPD Mid-Ring entity FIRST so its material/entity creation order
        // precedes Fovea (keeping Fovea strictly on top even inside the 19..26 deg transition ring).
        if (shouldUseMidRing(header)) {
            val midEnt = tileEntities.getOrNull(slotIdx + MID_ENTITY_OFFSET)
            val midSrt = midTileSrts.getOrNull(slotIdx)
            val info = header.tileById[spec.id]
            if (midEnt != null && midSrt != null && midSrt.valid && info != null) {
                val midSpec = info.toMidRingSpec()
                if (updateGlFeather) {
                    eglPipeline?.setSlotMidTileSpec(slotIdx, midSpec)
                    eglPipeline?.setSlotMidFeatherParams(
                        slotIdx,
                        TileFeatherParams.fromTile(
                            tile = midSpec,
                            stereoLayout = header.stereoLayout,
                            enabled = featherEnabled,
                        ),
                    )
                }
                val midRadius = TiledProjectionMeshFactory.midTileRadiusFor(midSpec)
                val midKey = "${midSpec.id}_r${(midRadius * 1000f).toInt()}"
                val midMesh = meshCache.getOrPut(midKey) {
                    TiledProjectionMeshFactory.createTilePatchMesh(
                        tile = midSpec,
                        radius = midRadius,
                        featherEnabled = true,
                        lonSegments = if (midSpec.cubeFace >= 0) 64 else 48,
                        latSegments = if (midSpec.cubeFace >= 0) 24 else 32,
                    )
                }
                val midMat = VideoMaterial(
                    blending,
                    dimMode,
                    MaterialCullingMode.NONE,
                    Color4.TRANSPARENT,
                ).apply {
                    setDepthTest(true)
                    setDepthWrite(false)
                    bindSurfaceRenderTexture(midSrt)
                }
                val midComp = VideoComponent(midMesh, midMat)
                midEnt.components.set(midComp)
                if (header.stereoLayout.isStereo) {
                    midComp.setDisplayMode(if (force2D) DisplayMode.MONO else DisplayMode.STEREO)
                }
                midEnt.enabled = readyNow
            }
        }

        val tileRadius = TiledProjectionMeshFactory.tileRadiusFor(spec)
        val cacheKey = "${spec.id}_r${(tileRadius * 1000f).toInt()}"
        val mesh = meshCache.getOrPut(cacheKey) {
            TiledProjectionMeshFactory.createTilePatchMesh(
                tile = spec,
                radius = tileRadius,
                featherEnabled = true,
                lonSegments = if (spec.cubeFace >= 0) 32 else 36,
                latSegments = 32,
            )
        }
        val material = VideoMaterial(
            blending,
            dimMode,
            MaterialCullingMode.NONE,
            Color4.TRANSPARENT,
        ).apply {
            setDepthTest(true)
            setDepthWrite(false)
            bindSurfaceRenderTexture(srt)
        }
        val comp = VideoComponent(mesh, material)
        ent.components.set(comp)
        if (header.stereoLayout.isStereo) {
            comp.setDisplayMode(if (force2D) DisplayMode.MONO else DisplayMode.STEREO)
        }
        ent.enabled = readyNow
    }

    private fun rebindAllTileEntities(header: AstvFileHeader, updateGlFeather: Boolean = false) {
        for (i in 0 until activeSlotCount) {
            val slot = tileSlots[i]
            val tid = slot.tileId
            val info = tid?.let { header.tileById[it] }
            if (info != null) {
                bindTileEntity(i, header, info.spec, expectedGen = slot.swapGen, updateGlFeather = updateGlFeather)
            } else {
                tileEntities.getOrNull(i)?.enabled = false
                tileEntities.getOrNull(i + MID_ENTITY_OFFSET)?.enabled = false
            }
        }
    }

    private fun updateRequestedTracks(header: AstvFileHeader) {
        val set = HashSet<Int>(10)
        val urgent = HashSet<Int>(6)
        if (header.hasAudio) set += AstvFileHeader.TRACK_AUDIO
        set += AstvFileHeader.TRACK_BASE_VIDEO
        for (i in 0 until activeSlotCount) {
            val slot = tileSlots[i]
            val tid = slot.trackId
            if (tid >= 2) {
                set += tid
                if (!slot.firstFrameRendered) urgent += tid
            }
        }
        requestedTrackIds = set
        urgentTrackIds = urgent
        synchronized(readerWakeLock) { readerWakeLock.notifyAll() }
    }

    /**
     * Single I/O thread owning the lone SMB/VFS file handle.
     * Coalesces nearby tracks for each GOP into 1-2 sequential reads and keeps a bounded 5-GOP window.
     */
    private fun runReaderLoop(uriString: String, header: AstvFileHeader) {
        var stream: RandomAccessMediaStream? = null
        try {
            // Lightweight direct random-access stream (0 background AstraReadAhead contention on SMB!)
            stream = vfsRegistry.openRandomAccessLightweight(uriString)
            mediaStream = stream
            val shouldLoop = header.durationUs <= 60_000_000L

            while (running.get()) {
                val baseGop = currentActiveGopIdx.coerceIn(0, header.gopCount - 1)
                val tracks = requestedTrackIds
                var didWork = false

                for (ahead in 0..PREFETCH_GOPS_AHEAD) {
                    if (!running.get()) break
                    // Priority preemption: before reading future prefetch GOPs, ALWAYS serve
                    // urgent hot-swapped tracks for the active GOP immediately!
                    val urgent = urgentTrackIds
                    if (ahead > 0 && urgent.isNotEmpty()) {
                        val curGopNow = currentActiveGopIdx.coerceIn(0, header.gopCount - 1)
                        val curExisting = gopCache.computeIfAbsent(curGopNow) { ConcurrentHashMap() }
                        val urgentMissing = urgent.filter { !curExisting.containsKey(it) }
                        if (urgentMissing.isNotEmpty()) {
                            val fetched = header.readCoalescedGopTracks(stream, curGopNow, urgentMissing)
                            for ((tid, frames) in fetched) {
                                curExisting[tid] = frames
                            }
                            didWork = true
                        }
                    }

                    val gIdx = if (shouldLoop) (baseGop + ahead) % header.gopCount else (baseGop + ahead)
                    if (gIdx >= header.gopCount) break

                    val existing = gopCache.computeIfAbsent(gIdx) { ConcurrentHashMap() }
                    val missing = tracks.filter { !existing.containsKey(it) }
                    if (missing.isNotEmpty()) {
                        val fetched = header.readCoalescedGopTracks(stream, gIdx, missing)
                        for ((tid, frames) in fetched) {
                            existing[tid] = frames
                        }
                        didWork = true
                    }
                }

                // Evict GOPs outside [baseGop - 1, baseGop + PREFETCH_GOPS_AHEAD + 1]
                if (gopCache.size > MAX_CACHED_GOPS) {
                    val keep = HashSet<Int>(MAX_CACHED_GOPS)
                    for (delta in -1..(PREFETCH_GOPS_AHEAD + 1)) {
                        val g = if (shouldLoop) Math.floorMod(baseGop + delta, header.gopCount) else (baseGop + delta)
                        if (g in 0 until header.gopCount) keep += g
                    }
                    gopCache.keys.removeIf { it !in keep }
                }

                if (!didWork) {
                    synchronized(readerWakeLock) {
                        if (running.get()) {
                            runCatching { readerWakeLock.wait(25L) }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            if (running.get()) {
                Log.e(TAG, "AstvReader error: ${t.message}", t)
                mainHandler.post { onStateChanged(EnginePlaybackState.ERROR, "ASTV 读取失败: ${t.message}") }
            }
        } finally {
            runCatching { stream?.close() }
            if (mediaStream === stream) mediaStream = null
        }
    }

    /**
     * Single real-time decode + PTS-lockstep loop driving Base + 4 Hot-Swap Tile hardware MediaCodecs
     * and the AudioTrack master clock.
     */
    private fun runEngineLoop(header: AstvFileHeader, initialStartUs: Long, expectedGen: Long) {
        val bufInfo = MediaCodec.BufferInfo()
        val audioBufInfo = MediaCodec.BufferInfo()
        val shouldLoop = header.durationUs <= 60_000_000L
        val frameDurUs = (1_000_000L * header.fpsDen) / header.fpsNum.coerceAtLeast(1)
        val lockstepLeadUs = (frameDurUs / 4L).coerceIn(2_000L, 4_000L)

        try {
            val warmupStartMs = SystemClock.elapsedRealtime()
            initCodecs(header)
            val startGop = header.findGopForPts(initialStartUs)
            resetAllSlotsForGop(header, startGop, initialStartUs, flushCodecs = false)

            // Phase 1: Wait briefly for initial GOP to arrive in cache (fast over both Local & SMB!)
            val waitDeadline = SystemClock.elapsedRealtime() + 5_000L
            while (running.get() && sessionGen.get() == expectedGen && SystemClock.elapsedRealtime() < waitDeadline) {
                val cached = gopCache[startGop]
                if (cached != null && requestedTrackIds.all { tid ->
                        header.chunkSize(startGop, tid) <= 0 || cached.containsKey(tid)
                    }
                ) {
                    break
                }
                Thread.sleep(10L)
            }

            // Phase 2: Pre-decode base + all active tile slots to initial frame while curtain stays closed!
            primeSlotsToTargetPts(header, initialStartUs, bufInfo, maxWaitMs = 1_500L)

            // Phase 3: Full Pre-Roll Warmup Gate — pre-buffer up to 3 GOPs, prime 6/6 Tile GPU surfaces,
            // feed codec DPBs, and pre-fill initial AudioTrack PCM before revealing and starting playback clock!
            val prebufferGopCount = header.gopCount.coerceAtMost(3)
            val requiredReadyTiles = activeSlotCount
            val curtainDeadline = SystemClock.elapsedRealtime() + 1_200L
            while (running.get() && sessionGen.get() == expectedGen) {
                pumpVideoSlotInput(header, baseSlot, shouldLoop)
                dequeueVideoSlotOutput(baseSlot, initialStartUs, bufInfo, isPlaying = false, frameDurUs = frameDurUs)
                releaseDueOutput(baseSlot, initialStartUs + lockstepLeadUs, initialStartUs, playingNow = false, frameDurUs = frameDurUs)
                for (i in 0 until activeSlotCount) {
                    val slot = tileSlots[i]
                    pumpVideoSlotInput(header, slot, shouldLoop)
                    dequeueVideoSlotOutput(slot, initialStartUs, bufInfo, isPlaying = false, frameDurUs = frameDurUs)
                    releaseDueOutput(slot, initialStartUs + lockstepLeadUs, initialStartUs, playingNow = false, frameDurUs = frameDurUs)
                }
                if (header.hasAudio && audioFramesWritten < 2048L) {
                    pumpAudio(header, audioBufInfo, shouldLoop)
                }
                val baseReady = eglPipeline?.isBaseFrameReady() == true
                val readyTiles = (0 until activeSlotCount).count { tileSlots[it].firstFrameRendered }
                var cachedPrebufferGops = 0
                for (delta in 0 until prebufferGopCount) {
                    val gIdx = if (shouldLoop) (startGop + delta) % header.gopCount else (startGop + delta)
                    if (gIdx in 0 until header.gopCount &&
                        gopCache[gIdx]?.containsKey(AstvFileHeader.TRACK_BASE_VIDEO) == true
                    ) {
                        cachedPrebufferGops++
                    }
                }
                val audioReady = !header.hasAudio || audioFramesWritten > 0L
                val timedOut = SystemClock.elapsedRealtime() >= curtainDeadline
                if ((baseReady && readyTiles >= requiredReadyTiles && cachedPrebufferGops >= prebufferGopCount && audioReady) ||
                    timedOut
                ) {
                    val elapsedWarmupMs = SystemClock.elapsedRealtime() - warmupStartMs
                    Log.i(
                        TAG,
                        "Startup warmup ready: gopCache=$cachedPrebufferGops/$prebufferGopCount " +
                            "(total=${gopCache.size}), readyTiles=$readyTiles/$activeSlotCount, " +
                            "baseReady=$baseReady, audioPreFilled=${audioFramesWritten}f, " +
                            "timedOut=$timedOut, elapsed=${elapsedWarmupMs}ms",
                    )
                    break
                }
                Thread.sleep(6L)
            }

            if (!running.get() || sessionGen.get() != expectedGen) return

            // Atomically reveal Base + all ready Fovea/Mid-Ring shells in a SINGLE UI frame!
            startupCurtainRevealed = true
            baseFirstFrameNotified = true
            val useMidRing = shouldUseMidRing(header)
            mainHandler.post {
                if (sessionGen.get() == expectedGen && activeHeader != null) {
                    baseEntity?.enabled = true
                    for (i in 0 until activeSlotCount) {
                        val show = tilesVisible && tileSlots[i].firstFrameRendered
                        tileEntities.getOrNull(i)?.enabled = show
                        if (useMidRing) {
                            tileEntities.getOrNull(i + MID_ENTITY_OFFSET)?.enabled = show
                        }
                    }
                    onFirstFrameRendered()
                    onStateChanged(
                        if (desiredPlaying) EnginePlaybackState.PLAYING else EnginePlaybackState.PAUSED,
                        null,
                    )
                }
            }

            var masterPtsUs = initialStartUs
            var lastWallNs = SystemClock.elapsedRealtimeNanos()
            var lastGazeMaskMs = 0L
            var lastGazeCheckMs = 0L
            var lastDiagMs = 0L
            var lastLogMs = 0L
            var barrierTargetPtsUs = -1L
            var barrierStartMs = 0L
            var lastPeripheralSwapMs = 0L
            var wasPlaying = false

            while (running.get()) {
                val nowMs = SystemClock.elapsedRealtime()
                val nowNs = SystemClock.elapsedRealtimeNanos()

                // 1. Handle seek requests atomically across all 5 video slots + audio
                val seekReq = pendingSeekPtsUs.getAndSet(-1L)
                if (seekReq >= 0L) {
                    val targetPts = seekReq.coerceIn(0L, (header.durationUs - 1L).coerceAtLeast(0L))
                    val targetGop = header.findGopForPts(targetPts)
                    currentActiveGopIdx = targetGop
                    synchronized(readerWakeLock) { readerWakeLock.notifyAll() }
                    resetAllSlotsForGop(header, targetGop, targetPts, flushCodecs = true)
                    // Wait briefly for target GOP if not cached yet
                    val seekWaitEnd = SystemClock.elapsedRealtime() + 1_500L
                    while (running.get() && SystemClock.elapsedRealtime() < seekWaitEnd) {
                        if (gopCache[targetGop]?.containsKey(AstvFileHeader.TRACK_BASE_VIDEO) == true) break
                        Thread.sleep(8L)
                    }
                    primeSlotsToTargetPts(header, targetPts, bufInfo, maxWaitMs = 450L)
                    masterPtsUs = targetPts
                    currentMasterPtsUs.set(masterPtsUs)
                    lastWallNs = SystemClock.elapsedRealtimeNanos()
                    continue
                }

                // 2. Advance master clock (AudioTrack when anchored at 1.0x, monotonic wall-clock otherwise)
                val playingNow = desiredPlaying && !isScrubbingFlag
                if (playingNow) {
                    if (!wasPlaying) {
                        wasPlaying = true
                        lastWallNs = nowNs
                        mainHandler.post { onStateChanged(EnginePlaybackState.PLAYING, null) }
                    }
                    // Also covers resume right after loop-wrap or in-playback seek (which pause+flush AudioTrack)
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
                                val delta = audioPts - masterPtsUs
                                masterPtsUs = if (abs(delta) > 60_000L) audioPts else (masterPtsUs + dtUs + delta / 4L)
                            }
                        } else if (audioClockAnchored && (nowMs - lastAudioHeadAdvanceMs) < 120L) {
                            // Head updates in discrete AudioTrack blocks; smoothly integrate wall dt between updates
                            masterPtsUs += dtUs
                        } else {
                            // AudioTrack reached EOF or stalled: fall back to smooth monotonic clock so video never freezes
                            audioClockAnchored = false
                            masterPtsUs += dtUs
                        }
                    } else {
                        masterPtsUs += dtUs
                    }

                    // Handle loop wrap-around cleanly across ALL 5 decoders in the exact same tick!
                    if (masterPtsUs >= header.durationUs) {
                        if (shouldLoop) {
                            Log.i(TAG, "ASTV loop wrap -> GOP 0 (hasAudio=${header.hasAudio})")
                            masterPtsUs = 0L
                            currentActiveGopIdx = 0
                            synchronized(readerWakeLock) { readerWakeLock.notifyAll() }
                            resetAllSlotsForGop(header, 0, 0L, flushCodecs = true)
                            primeSlotsToTargetPts(header, 0L, bufInfo, maxWaitMs = 250L)
                            currentMasterPtsUs.set(0L)
                            lastWallNs = SystemClock.elapsedRealtimeNanos()
                            continue
                        } else {
                            masterPtsUs = header.durationUs
                            desiredPlaying = false
                            mainHandler.post { onStateChanged(EnginePlaybackState.ENDED, null) }
                        }
                    }
                } else {
                    if (wasPlaying) {
                        wasPlaying = false
                        if (!audioTrackPaused) {
                            runCatching { audioTrack?.pause() }
                            audioTrackPaused = true
                        }
                        mainHandler.post { onStateChanged(EnginePlaybackState.PAUSED, null) }
                    }
                    lastWallNs = nowNs
                }

                currentMasterPtsUs.set(masterPtsUs)
                val newGop = header.findGopForPts(masterPtsUs)
                if (newGop != currentActiveGopIdx) {
                    currentActiveGopIdx = newGop
                    synchronized(readerWakeLock) { readerWakeLock.notifyAll() }
                }

                // 3a. Update 90 Hz circular radial fovea mask on GPU shader
                if ((nowMs - lastGazeMaskMs) >= 11L) {
                    lastGazeMaskMs = nowMs
                    val gaze = gazeTracker.sampleFlow.value
                    eglPipeline?.updateGazeMask(
                        gazeYawDeg = gaze.yawDeg,
                        gazePitchDeg = gaze.pitchDeg,
                        radialMaskEnabled = featherEnabled && !tilesFrozen,
                        isEyeTracking = gaze.source == TrackingSource.EYE,
                        isPaused = !playingNow,
                        headYawDeg = if (gaze.hasHmd) gaze.hmdYawDeg else gaze.yawDeg,
                        headPitchDeg = if (gaze.hasHmd) gaze.hmdPitchDeg else gaze.pitchDeg,
                    )
                }

                // 3b. Gaze-driven hot-swap tile scheduling (~83 Hz / 12ms — fast response without chatter)
                if (!tilesFrozen && (nowMs - lastGazeCheckMs) >= 12L) {
                    lastGazeCheckMs = nowMs
                    val gaze = gazeTracker.sampleFlow.value
                    val prevIds = (0 until activeSlotCount).map { tileSlots[it].tileId }
                    val plan = AstvTileScheduler.selectActiveTiles(
                        header = header,
                        gazeYawDeg = gaze.yawDeg,
                        gazePitchDeg = gaze.pitchDeg,
                        yawVelDegPerSec = gaze.yawVelDegPerSec,
                        pitchVelDegPerSec = gaze.pitchVelDegPerSec,
                        previousSlotTileIds = prevIds,
                        slotCountOverride = activeSlotCount,
                        hasHmd = gaze.hasHmd,
                        hmdYawDeg = gaze.hmdYawDeg,
                        hmdPitchDeg = gaze.hmdPitchDeg,
                        hmdYawVelDegPerSec = gaze.hmdYawVelDegPerSec,
                        hmdPitchVelDegPerSec = gaze.hmdPitchVelDegPerSec,
                    )
                    if (plan.changedSlots.isNotEmpty()) {
                        val gazeAlreadyCovered = isGazeCoveredByActiveSlots(header, gaze.yawDeg, gaze.pitchDeg)
                        var anySwapped = false
                        val is360 = header.projection == com.astra.player.model.VideoProjection.EQUIRECT_360
                        for (slotIdx in plan.changedSlots) {
                            val slot = tileSlots[slotIdx]
                            var isPeripheralSwap = false
                            if (gazeAlreadyCovered && slot.tileId != null) {
                                val nextInfo = plan.slotTileIds[slotIdx]?.let { header.tileById[it] }
                                val edgeDistDeg = if (nextInfo != null) {
                                    distanceToTileCoreDeg(nextInfo.spec, gaze.yawDeg, gaze.pitchDeg, is360)
                                } else {
                                    Float.MAX_VALUE
                                }
                                isPeripheralSwap = edgeDistDeg > FOVEAL_URGENT_EDGE_DEG
                                val cooldownMs = if (isPeripheralSwap) {
                                    PERIPHERAL_SWAP_COOLDOWN_MS
                                } else {
                                    SLOT_SWAP_COOLDOWN_MS
                                }
                                if ((nowMs - slot.switchStartedAtMs) < cooldownMs) {
                                    continue
                                }
                                if (isPeripheralSwap && (nowMs - lastPeripheralSwapMs) < 22L) {
                                    continue
                                }
                            }
                            hotSwapTileSlot(
                                header = header,
                                slotIdx = slotIdx,
                                newTileId = plan.slotTileIds[slotIdx],
                                newTrackId = plan.slotTrackIds[slotIdx] ?: -1,
                                currentPtsUs = masterPtsUs,
                                shouldLoop = shouldLoop,
                                playingNow = playingNow,
                                gazeYawDeg = gaze.yawDeg,
                                gazePitchDeg = gaze.pitchDeg,
                            )
                            if (isPeripheralSwap) {
                                lastPeripheralSwapMs = nowMs
                            }
                            anySwapped = true
                        }
                        if (anySwapped) {
                            updateRequestedTracks(header)
                        }
                    }
                }

                // 4. Feed AudioTrack when playing
                if (playingNow && header.hasAudio) {
                    pumpAudio(header, audioBufInfo, shouldLoop)
                }

                // 5. Feed Base + up to 6 Tile hardware decoders (non-blocking; whole-GOP burst during hot catch-up)
                pumpVideoSlotInput(header, baseSlot, shouldLoop)
                for (i in 0 until activeSlotCount) {
                    pumpVideoSlotInput(header, tileSlots[i], shouldLoop)
                }

                // 6. Physical 0-Frame PTS Lockstep Output Release across ALL decoders in ONE pass!
                dequeueVideoSlotOutput(baseSlot, masterPtsUs, bufInfo, playingNow, frameDurUs)
                for (i in 0 until activeSlotCount) {
                    dequeueVideoSlotOutput(tileSlots[i], masterPtsUs, bufInfo, playingNow, frameDurUs)
                }

                val releaseThresholdUs = masterPtsUs + lockstepLeadUs
                val halfFrameUs = (frameDurUs / 2L).coerceIn(4_000L, 8_000L)
                var holdSteadyRelease = false
                if (playingNow && baseSlot.pendingOutIdx >= 0 && baseSlot.pendingOutPtsUs <= releaseThresholdUs) {
                    val targetPts = baseSlot.pendingOutPtsUs
                    var allSteadyReady = true
                    for (i in 0 until activeSlotCount) {
                        val s = tileSlots[i]
                        if (s.trackId >= 2 && s.firstFrameRendered && s.codec != null && s.seekTargetPtsUs < 0L) {
                            if (s.pendingOutIdx < 0 || s.pendingOutPtsUs > targetPts + halfFrameUs) {
                                allSteadyReady = false
                                break
                            }
                        }
                    }
                    if (!allSteadyReady) {
                        if (barrierTargetPtsUs != targetPts) {
                            barrierTargetPtsUs = targetPts
                            barrierStartMs = nowMs
                        }
                        if ((nowMs - barrierStartMs) < LOCKSTEP_BARRIER_MAX_WAIT_MS) {
                            holdSteadyRelease = true
                        }
                    }
                }
                if (holdSteadyRelease) {
                    // Never stall hot-swapping tiles waiting for their first frame!
                    for (i in 0 until activeSlotCount) {
                        val s = tileSlots[i]
                        if (!s.firstFrameRendered) {
                            releaseDueOutput(s, releaseThresholdUs, masterPtsUs, playingNow, frameDurUs)
                        }
                    }
                } else {
                    barrierTargetPtsUs = -1L
                    releaseDueOutput(baseSlot, releaseThresholdUs, masterPtsUs, playingNow, frameDurUs)
                    for (i in 0 until activeSlotCount) {
                        releaseDueOutput(tileSlots[i], releaseThresholdUs, masterPtsUs, playingNow, frameDurUs)
                    }
                }

                // 7. Periodic diagnostics UI & logcat
                if (nowMs - lastDiagMs >= 200L || pendingTileToggleRefresh.getAndSet(false)) {
                    lastDiagMs = nowMs
                    publishDiagnostics(header)
                }
                if (nowMs - lastLogMs >= 5_000L) {
                    lastLogMs = nowMs
                    val diag = _diagnosticsFlow.value
                    val slotSummary = diag.slots.joinToString(" ") { s ->
                        "${s.tileId ?: "-"}(${if (s.ready) "${s.driftMs}ms/${s.lastSwitchMs}ms[io${s.lastIoMs}+d${s.lastDecodeMs}]" else "hot"})"
                    }
                    Log.i(
                        TAG,
                        "ASTV track=${diag.trackingSource} pts=${masterPtsUs / 1000}ms " +
                            "gaze=(${"%.1f".format(diag.gazeYawDeg)},${"%.1f".format(diag.gazePitchDeg)}) " +
                            "maxDrift=${diag.maxDriftMs}ms lastSwap=${diag.lastSwapTotalMs}ms(io=${diag.lastSwapIoMs}+dec=${diag.lastSwapDecodeMs}+fade=${diag.lastSwapFadeMs}) " +
                            "switches=${diag.totalSwitches} gopCache=${gopCache.size} slots=[$slotSummary]",
                    )
                }

                val anyHotCatchup = (0 until activeSlotCount).any {
                    val s = tileSlots[it]
                    s.trackId >= 2 && !s.firstFrameRendered
                }
                LockSupport.parkNanos(if (holdSteadyRelease) 400_000L else if (anyHotCatchup) 800_000L else if (playingNow) 1_500_000L else 10_000_000L)
            }
        } catch (t: Throwable) {
            if (running.get()) {
                Log.e(TAG, "AstvEngineLoop error: ${t.message}", t)
                mainHandler.post { onStateChanged(EnginePlaybackState.ERROR, "ASTV 解码异常: ${t.message}") }
            }
        } finally {
            releaseCodecs()
        }
    }

    private fun initCodecs(header: AstvFileHeader) {
        // 1. Base HEVC hardware decoder -> direct zero-copy to baseSurface (RGB mode) or shared EGL Base OES (Laplacian mode)
        baseSlot.trackId = AstvFileHeader.TRACK_BASE_VIDEO
        val baseDecoderSurface = eglPipeline?.getBaseInputSurface() ?: baseSurface!!
        baseSlot.codec = createHevcDecoder(
            width = header.baseWidth,
            height = header.baseHeight,
            csd0 = header.codecConfigs[AstvFileHeader.TRACK_BASE_VIDEO],
            surface = baseDecoderSurface,
            colorTransfer = header.colorTransfer,
        )

        // 2. Up to 6 uniform-resolution Tile HEVC hardware decoders (4 primary + 2 directional pre-warm)
        val tileW = header.tiles.firstOrNull()?.spec?.width ?: 3072
        val tileH = header.tiles.firstOrNull()?.spec?.height ?: 2304
        val defaultTileCsd = header.codecConfigs.getOrElse(2) { ByteArray(0) }
        for (i in 0 until activeSlotCount) {
            val inSurf = eglPipeline?.getInputSurface(i) ?: error("Missing EGL input surface for slot $i")
            val slot = tileSlots[i]
            val csd = header.codecConfigs.getOrNull(slot.trackId) ?: defaultTileCsd
            try {
                slot.codec = createHevcDecoder(tileW, tileH, csd, inSurf, header.colorTransfer)
            } catch (t: Throwable) {
                if (i >= 4) {
                    // Graceful fallback if device VPU caps concurrent HEVC instances below 6
                    Log.w(TAG, "Tile slot[$i] codec alloc hit device limit; capping activeSlotCount=$i: ${t.message}")
                    for (j in i until activeSlotCount) {
                        tileSlots[j].tileId = null
                        tileSlots[j].trackId = -1
                        mainHandler.post { tileEntities.getOrNull(j)?.enabled = false }
                    }
                    activeSlotCount = i
                    updateRequestedTracks(header)
                    break
                } else {
                    throw t
                }
            }
        }

        // 3. Optional AAC Audio decoder + AudioTrack master clock
        if (header.hasAudio) {
            audioSampleRate = header.audio.sampleRate
            val ch = header.audio.channels.coerceIn(1, 2)
            val aFmt = MediaFormat.createAudioFormat(header.audio.mime, audioSampleRate, ch).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(header.codecConfigs[AstvFileHeader.TRACK_AUDIO]))
            }
            audioCodec = MediaCodec.createDecoderByType(header.audio.mime).apply {
                configure(aFmt, null, null, 0)
                start()
            }
            val chMask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
            val minBuf = AudioTrack.getMinBufferSize(audioSampleRate, chMask, AudioFormat.ENCODING_PCM_16BIT)
            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(audioSampleRate)
                        .setChannelMask(chMask)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build(),
                )
                .setBufferSizeInBytes((minBuf * 4).coerceAtLeast(32 * 1024))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build().apply {
                    setVolume(desiredVolume)
                }
            audioTrackPaused = true
            audioHeadOrigin = 0L
            lastAudioHead = 0L
            audioFramesWritten = 0L
            audioClockAnchored = false
            audioStartPtsAnchored = false
            audioSeekSkipBeforePtsUs = 0L
            audioStartPtsUs = 0L
            pendingPcmBytes = null
            pendingPcmOffset = 0
            pendingPcmRemaining = 0
        }
    }

    private fun createHevcDecoder(
        width: Int,
        height: Int,
        csd0: ByteArray,
        surface: Surface,
        colorTransfer: String = AstvFileHeader.COLOR_TRANSFER_SDR_BT709,
    ): MediaCodec {
        fun buildFormat(includeLowLatencyHints: Boolean): MediaFormat =
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height).apply {
                if (csd0.isNotEmpty()) {
                    setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
                }
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, (width * height).coerceAtLeast(2 * 1024 * 1024))
                setInteger(MediaFormat.KEY_PRIORITY, 0) // real-time priority
                if (includeLowLatencyHints) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    }
                    setInteger(MediaFormat.KEY_OPERATING_RATE, 180)
                }
                val isPq = colorTransfer.equals(AstvFileHeader.COLOR_TRANSFER_PQ_BT2020, ignoreCase = true)
                val isHlg = colorTransfer.equals(AstvFileHeader.COLOR_TRANSFER_HLG_BT2020, ignoreCase = true)
                if (isPq || isHlg) {
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                    setInteger(
                        MediaFormat.KEY_COLOR_TRANSFER,
                        if (isPq) MediaFormat.COLOR_TRANSFER_ST2084 else MediaFormat.COLOR_TRANSFER_HLG,
                    )
                    setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                }
            }
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
        val preferredFormat = buildFormat(includeLowLatencyHints = true)
        val configured = runCatching {
            codec.configure(preferredFormat, surface, null, 0)
        }.onFailure { err ->
            Log.w(TAG, "HEVC low-latency/operating-rate hints rejected (${width}x${height}); retrying base format: ${err.message}")
            runCatching { codec.reset() }
        }.isSuccess
        if (!configured) {
            codec.configure(buildFormat(includeLowLatencyHints = false), surface, null, 0)
        }
        return codec.apply {
            start()
        }
    }

    private fun isGazeCoveredByActiveSlots(
        header: AstvFileHeader,
        yawDeg: Float,
        pitchDeg: Float,
    ): Boolean {
        val is360 = header.projection == com.astra.player.model.VideoProjection.EQUIRECT_360
        for (i in 0 until activeSlotCount) {
            val tid = tileSlots[i].tileId ?: continue
            val spec = header.tileById[tid]?.spec ?: continue
            if (distanceToTileCoreDeg(spec, yawDeg, pitchDeg, is360) <= 2f) {
                return true
            }
        }
        return false
    }

    private fun hotSwapTileSlot(
        header: AstvFileHeader,
        slotIdx: Int,
        newTileId: String?,
        newTrackId: Int,
        currentPtsUs: Long,
        shouldLoop: Boolean,
        playingNow: Boolean,
        gazeYawDeg: Float,
        gazePitchDeg: Float,
    ) {
        val slot = tileSlots[slotIdx]
        val info = newTileId?.let { header.tileById[it] }
        val is360 = header.projection == com.astra.player.model.VideoProjection.EQUIRECT_360
        // Gaze-adaptive fade using distance to the tile's CORE bounds (0° when gaze is already
        // inside the tile core!): urgent foveal center tiles recover clarity in 38 ms, while
        // peripheral tiles cross-fade invisibly over 150 ms.
        val fadeMs = if (info != null) {
            val edgeDistDeg = distanceToTileCoreDeg(info.spec, gazeYawDeg, gazePitchDeg, is360)
            if (edgeDistDeg <= FOVEAL_URGENT_EDGE_DEG) {
                AstvEglFeatherPipeline.CENTER_FADE_IN_MS
            } else {
                AstvEglFeatherPipeline.PERIPHERAL_FADE_IN_MS
            }
        } else {
            AstvEglFeatherPipeline.PERIPHERAL_FADE_IN_MS
        }
        slot.lastFadeMs = fadeMs

        val midSpec = if (info != null && shouldUseMidRing(header)) info.toMidRingSpec() else null
        val gen = eglPipeline?.beginHotSwap(
            slotIndex = slotIdx,
            spec = info?.spec,
            params = info?.let { TileFeatherParams.fromTile(it.spec, header.stereoLayout, featherEnabled) }
                ?: TileFeatherParams.DISABLED,
            midSpec = midSpec,
            midParams = midSpec?.let { TileFeatherParams.fromTile(it, header.stereoLayout, featherEnabled) }
                ?: TileFeatherParams.DISABLED,
            instantOnFirstFrame = false,
            fadeDurationMs = fadeMs,
        ) ?: (slot.swapGen + 1L)

        slot.swapGen = gen
        slot.releasedFirstFrameGen = -1L
        slot.tileId = newTileId
        slot.trackId = newTrackId
        slot.firstFrameRendered = false
        slot.switchStartedAtMs = SystemClock.elapsedRealtime()
        slot.ioReadyAtMs = 0L
        totalSwitches++

        submitAsyncCodecFlush(slot)

        if (newTileId == null || newTrackId < 2) {
            mainHandler.postDelayed(
                {
                    if (slot.swapGen == gen) {
                        tileEntities.getOrNull(slotIdx)?.enabled = false
                        tileEntities.getOrNull(slotIdx + MID_ENTITY_OFFSET)?.enabled = false
                    }
                },
                COMPOSITOR_CLEAR_DELAY_MS,
            )
            return
        }

        // Stage 1 -> Stage 2: Keep old entities enabled for COMPOSITOR_CLEAR_DELAY_MS (~28ms) while GL
        // flushes (0,0,0,0) into the live BufferQueue, so compositor drains stale frontTexture BEFORE rebinding!
        if (info != null) {
            mainHandler.postDelayed(
                {
                    if (activeHeader != null && slot.swapGen == gen) {
                        tileEntities.getOrNull(slotIdx)?.enabled = false
                        tileEntities.getOrNull(slotIdx + MID_ENTITY_OFFSET)?.enabled = false
                        bindTileEntity(slotIdx, header, info.spec, expectedGen = gen, updateGlFeather = false)
                        eglPipeline?.markMeshBound(slotIdx, gen)
                    }
                },
                COMPOSITOR_CLEAR_DELAY_MS,
            )
        }

        // Choose current GOP (skip to next GOP ONLY when playing & literally on the final frame >93%).
        // When paused, anchor hot-swapped tiles strictly to the exact frozen Base frame PTS!
        val anchorPtsUs = if (!playingNow && baseSlot.lastRenderedPtsUs >= 0L) {
            baseSlot.lastRenderedPtsUs
        } else {
            currentPtsUs
        }
        val curGop = header.findGopForPts(anchorPtsUs)
        val gopStartPts = header.gopBasePtsUs[curGop]
        val gopDurUs = (header.gopFrames * 1_000_000L * header.fpsDen) / header.fpsNum
        val progressInGop = (anchorPtsUs - gopStartPts).toFloat() / gopDurUs.coerceAtLeast(1L).toFloat()
        val targetGop = if (playingNow && progressInGop > 0.93f) {
            if (shouldLoop) (curGop + 1) % header.gopCount else (curGop + 1).coerceAtMost(header.gopCount - 1)
        } else {
            curGop
        }

        slot.feedGopIdx = targetGop
        slot.feedFrameIdx = 0
        slot.needsCsd = true
        slot.seekTargetPtsUs = anchorPtsUs
    }

    private fun submitAsyncCodecFlush(slot: VideoSlotState) {
        if (slot.pendingOutIdx >= 0) {
            runCatching { slot.codec?.releaseOutputBuffer(slot.pendingOutIdx, false) }
            slot.pendingOutIdx = -1
            slot.pendingOutPtsUs = -1L
        }
        val codec = slot.codec ?: return
        if (slot.flushing.compareAndSet(false, true)) {
            codecFlushExecutor.execute {
                try {
                    synchronized(slot.codecLock) {
                        if (slot.codec === codec) {
                            runCatching { codec.flush() }
                        }
                    }
                } finally {
                    if (slot.codec === codec || slot.codec == null) {
                        slot.flushing.set(false)
                    }
                }
            }
        }
    }

    private fun resetAllSlotsForGop(
        header: AstvFileHeader,
        gopIdx: Int,
        targetPtsUs: Long,
        flushCodecs: Boolean,
    ) {
        val allSlots = listOf(baseSlot) + tileSlots.take(activeSlotCount)
        for (slot in allSlots) {
            synchronized(slot.codecLock) {
                if (slot.pendingOutIdx >= 0) {
                    runCatching { slot.codec?.releaseOutputBuffer(slot.pendingOutIdx, false) }
                    slot.pendingOutIdx = -1
                    slot.pendingOutPtsUs = -1L
                }
                if (flushCodecs) {
                    runCatching { slot.codec?.flush() }
                    slot.flushing.set(false)
                }
            }
            slot.feedGopIdx = gopIdx
            slot.feedFrameIdx = 0
            slot.needsCsd = flushCodecs
            slot.seekTargetPtsUs = targetPtsUs
            slot.releasedFirstFrameGen = -1L
            slot.lastDriftMs = 0L
        }

        if (header.hasAudio) {
            if (flushCodecs) {
                runCatching { audioCodec?.flush() }
                runCatching {
                    audioTrack?.pause()
                    audioTrack?.flush()
                }
                audioTrackPaused = true
                val flushedHead = runCatching {
                    (audioTrack?.playbackHeadPosition?.toLong() ?: 0L) and 0xFFFFFFFFL
                }.getOrDefault(0L)
                audioHeadOrigin = flushedHead
                lastAudioHead = flushedHead
            } else {
                audioHeadOrigin = 0L
                lastAudioHead = 0L
            }
            audioFeedGopIdx = gopIdx
            audioFeedFrameIdx = 0
            audioStartPtsUs = header.gopBasePtsUs.getOrElse(gopIdx) { targetPtsUs }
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

    /**
     * Pre-decodes base + all active tiles from the GOP IDR up to [targetPtsUs] and releases
     * the exact matching frame on all 5 slots simultaneously!
     */
    private fun primeSlotsToTargetPts(
        header: AstvFileHeader,
        targetPtsUs: Long,
        bufInfo: MediaCodec.BufferInfo,
        maxWaitMs: Long,
    ) {
        val deadline = SystemClock.elapsedRealtime() + maxWaitMs
        val activeSlots = listOf(baseSlot) + tileSlots.take(activeSlotCount).filter { it.trackId >= 2 }
        val shouldLoop = header.durationUs <= 60_000_000L
        val frameDurUs = (1_000_000L * header.fpsDen) / header.fpsNum.coerceAtLeast(1)

        while (running.get() && SystemClock.elapsedRealtime() < deadline) {
            var allPrimed = true
            for (slot in activeSlots) {
                pumpVideoSlotInput(header, slot, shouldLoop)
                if (slot.pendingOutIdx < 0) {
                    dequeueVideoSlotOutput(slot, targetPtsUs, bufInfo, isPlaying = false, frameDurUs = frameDurUs)
                }
                if (slot.pendingOutIdx < 0) {
                    allPrimed = false
                }
            }
            if (allPrimed) break
            Thread.sleep(3L)
        }

        // Release all 5 primed frames in the exact same millisecond (0-frame delta!)
        for (slot in activeSlots) {
            if (slot.pendingOutIdx >= 0) {
                val idx = slot.pendingOutIdx
                val pts = slot.pendingOutPtsUs
                slot.pendingOutIdx = -1
                slot.pendingOutPtsUs = -1L
                slot.seekTargetPtsUs = -1L
                slot.releasedFirstFrameGen = slot.swapGen
                slot.lastRenderedPtsUs = pts
                slot.lastDriftMs = (pts - targetPtsUs) / 1000L
                if (!slot.isBase) {
                    eglPipeline?.armSlotForNewFrame(slot.slotIndex, slot.swapGen)
                }
                runCatching { slot.codec?.releaseOutputBuffer(idx, true) }
                if (slot.isBase && !baseFirstFrameNotified) {
                    baseFirstFrameNotified = true
                    mainHandler.post { onFirstFrameRendered() }
                }
            }
        }
    }

    private fun pumpVideoSlotInput(header: AstvFileHeader, slot: VideoSlotState, shouldLoop: Boolean) {
        if (slot.flushing.get()) return
        val codec = slot.codec ?: return
        val tid = slot.trackId
        if (tid < 1) return

        // Recover automatically if any track lags >= 2 GOPs behind active playback (prevents Base/Tile starvation)
        if (header.gopCount > 4) {
            val behindGops = if (shouldLoop) {
                (currentActiveGopIdx - slot.feedGopIdx + header.gopCount) % header.gopCount
            } else {
                (currentActiveGopIdx - slot.feedGopIdx).coerceAtLeast(0)
            }
            val halfGops = (header.gopCount / 2).coerceAtLeast(3)
            if (behindGops in 2..halfGops) {
                Log.w(TAG, "Slot[${slot.slotIndex}] track=$tid fell $behindGops GOPs behind ($currentActiveGopIdx vs ${slot.feedGopIdx}); snapping catch-up")
                submitAsyncCodecFlush(slot)
                slot.feedGopIdx = currentActiveGopIdx
                slot.feedFrameIdx = 0
                slot.needsCsd = true
                slot.seekTargetPtsUs = currentMasterPtsUs.get()
                return
            }
        }

        // Only throttle when genuinely ahead of playback (never starve lagging tracks due to modulo wrap!)
        if (shouldThrottleFeedGop(slot.feedGopIdx, currentActiveGopIdx, header.gopCount, shouldLoop)) return

        val steadyBurst = if (header.fpsNum > 65) 6 else 4
        val feedBurst = if (!slot.isBase && !slot.firstFrameRendered) 18 else steadyBurst
        repeat(feedBurst) {
            if (slot.needsCsd) {
                val csd = header.codecConfigs.getOrNull(tid)
                if (csd != null && csd.isNotEmpty()) {
                    val inIdx = codec.dequeueInputBuffer(0L)
                    if (inIdx < 0) return
                    val inBuf = codec.getInputBuffer(inIdx) ?: return
                    inBuf.clear()
                    inBuf.put(csd)
                    codec.queueInputBuffer(inIdx, 0, csd.size, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                }
                slot.needsCsd = false
            }

            val gIdx = slot.feedGopIdx
            if (gIdx !in 0 until header.gopCount) return
            val gopFrames = gopCache[gIdx]?.get(tid) ?: return
            if (!slot.isBase && !slot.firstFrameRendered && slot.ioReadyAtMs == 0L) {
                slot.ioReadyAtMs = SystemClock.elapsedRealtime()
            }
            if (slot.feedFrameIdx >= gopFrames.size) {
                val nextGop = gIdx + 1
                if (nextGop < header.gopCount) {
                    slot.feedGopIdx = nextGop
                    slot.feedFrameIdx = 0
                } else {
                    return
                }
                return@repeat
            }

            val inIdx = codec.dequeueInputBuffer(0L)
            if (inIdx < 0) return
            val frame = gopFrames[slot.feedFrameIdx]
            val inBuf = codec.getInputBuffer(inIdx) ?: return
            inBuf.clear()
            if (frame.data.size <= inBuf.capacity()) {
                inBuf.put(frame.data)
                val flags = if (frame.isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                codec.queueInputBuffer(inIdx, 0, frame.data.size, frame.ptsUs, flags)
            } else {
                codec.queueInputBuffer(inIdx, 0, 0, frame.ptsUs, 0)
            }
            slot.feedFrameIdx++
        }
    }

    private fun dequeueVideoSlotOutput(
        slot: VideoSlotState,
        masterPtsUs: Long,
        bufInfo: MediaCodec.BufferInfo,
        isPlaying: Boolean,
        frameDurUs: Long = 16_667L,
    ) {
        if (slot.flushing.get()) return
        val codec = slot.codec ?: return
        if (slot.pendingOutIdx >= 0) return

        val drainBurst = if (!slot.isBase && !slot.firstFrameRendered) 18 else 6
        val staleWindowUs = (frameDurUs * 22L / 10L).coerceIn(22_000L, 35_000L)
        repeat(drainBurst) {
            val outIdx = codec.dequeueOutputBuffer(bufInfo, 0L)
            if (outIdx < 0) return
            val pts = bufInfo.presentationTimeUs
            val seekTarget = slot.seekTargetPtsUs

            // Fast-skip pre-target frames during seek or hot-swap catch-up without rendering!
            val halfFrameUs = (frameDurUs / 2L).coerceIn(4_000L, 8_000L)
            val dropThreshold = if (seekTarget >= 0L) {
                seekTarget - halfFrameUs
            } else if (isPlaying) {
                masterPtsUs - staleWindowUs
            } else {
                Long.MIN_VALUE
            }

            if (pts < dropThreshold) {
                codec.releaseOutputBuffer(outIdx, false)
            } else {
                slot.pendingOutIdx = outIdx
                slot.pendingOutPtsUs = pts
                return
            }
        }
    }

    private fun releaseDueOutput(
        slot: VideoSlotState,
        releaseThresholdUs: Long,
        masterPtsUs: Long,
        playingNow: Boolean,
        frameDurUs: Long = 16_667L,
    ) {
        if (slot.flushing.get()) return
        val outIdx = slot.pendingOutIdx
        if (outIdx < 0) return
        val pts = slot.pendingOutPtsUs
        val awaitingFirstRelease = (slot.releasedFirstFrameGen != slot.swapGen)
        val halfFrameUs = (frameDurUs / 2L).coerceIn(4_000L, 8_000L)
        val effectiveThreshold = if (!playingNow) {
            if (awaitingFirstRelease) {
                val anchorPts = if (!slot.isBase && baseSlot.lastRenderedPtsUs >= 0L) {
                    baseSlot.lastRenderedPtsUs
                } else {
                    masterPtsUs
                }
                anchorPts + halfFrameUs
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
            slot.releasedFirstFrameGen = slot.swapGen
            slot.lastRenderedPtsUs = pts
            val refPts = if (!playingNow && !slot.isBase && baseSlot.lastRenderedPtsUs >= 0L) {
                baseSlot.lastRenderedPtsUs
            } else {
                masterPtsUs
            }
            slot.lastDriftMs = (pts - refPts) / 1000L
            if (!slot.isBase && awaitingFirstRelease) {
                // Arm the EGL frame gate right before releasing the first genuine post-swap frame!
                eglPipeline?.armSlotForNewFrame(slot.slotIndex, slot.swapGen)
            }
            runCatching { slot.codec?.releaseOutputBuffer(outIdx, true) }
            if (slot.isBase && startupCurtainRevealed && !baseFirstFrameNotified) {
                baseFirstFrameNotified = true
                mainHandler.post { onFirstFrameRendered() }
            }
        }
    }

    private fun pumpAudio(header: AstvFileHeader, bufInfo: MediaCodec.BufferInfo, shouldLoop: Boolean) {
        val codec = audioCodec ?: return
        val track = audioTrack ?: return
        val bytesPerFrame = header.audio.channels.coerceIn(1, 2) * 2

        // 1. Flush any leftover PCM bytes from previous tick before dequeuing new decoded PCM (never drop PCM!)
        val leftover = pendingPcmBytes
        if (leftover != null && pendingPcmRemaining > 0) {
            val written = track.write(leftover, pendingPcmOffset, pendingPcmRemaining, AudioTrack.WRITE_NON_BLOCKING)
            if (written > 0) {
                pendingPcmOffset += written
                pendingPcmRemaining -= written
                audioFramesWritten += written.toLong() / bytesPerFrame.toLong()
            }
            if (pendingPcmRemaining > 0) {
                return // AudioTrack buffer still full; wait until next 4ms tick
            }
            pendingPcmBytes = null
            pendingPcmOffset = 0
        }

        // 2. Feed up to 4 AAC frames into decoder
        repeat(4) {
            val gIdx = audioFeedGopIdx
            if (gIdx !in 0 until header.gopCount) return@repeat
            val frames = gopCache[gIdx]?.get(AstvFileHeader.TRACK_AUDIO) ?: return@repeat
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

        // 3. Drain decoded PCM into AudioTrack, preserving any unwritten tail if buffer fills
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

    private fun releaseCodecs() {
        val allSlots = listOf(baseSlot) + tileSlots
        for (slot in allSlots) {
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

    private fun publishDiagnostics(header: AstvFileHeader) {
        val gaze = gazeTracker.sampleFlow.value
        val slotDiag = (0 until activeSlotCount).map { i ->
            val s = tileSlots[i]
            TileSlotDiagnostics(
                slotIndex = i,
                tileId = s.tileId,
                ready = s.firstFrameRendered,
                visible = tilesVisible && s.firstFrameRendered,
                driftMs = s.lastDriftMs,
                lastSwitchMs = s.lastSwitchLatencyMs,
                lastIoMs = s.lastIoMs,
                lastDecodeMs = s.lastDecodeMs,
            )
        }
        val maxDrift = slotDiag.filter { it.ready }.maxOfOrNull { abs(it.driftMs) } ?: 0L
        _diagnosticsFlow.value = TiledDiagnosticsState(
            active = true,
            title = header.title,
            sourceResolutionLabel = "${header.sourceWidth}x${header.sourceHeight} (ASTV ${header.tiles.size}T${if (header.isLaplacianResidual) " LAP" else ""}${if (header.isHlg) " HLG" else if (header.isPq) " PQ" else ""})",
            trackingSource = gaze.source,
            eyeSupportState = gaze.eyeSupportState,
            eyeStartResult = gaze.eyeStartResult,
            gazeYawDeg = gaze.yawDeg,
            gazePitchDeg = gaze.pitchDeg,
            tilesVisible = tilesVisible,
            tilesFrozen = tilesFrozen,
            featherEnabled = featherEnabled,
            debugOverlayEnabled = debugOverlayEnabled,
            totalSwitches = totalSwitches,
            maxDriftMs = maxDrift,
            lastSwapTotalMs = latestSwapTotalMs,
            lastSwapIoMs = latestSwapIoMs,
            lastSwapDecodeMs = latestSwapDecodeMs,
            lastSwapFadeMs = latestSwapFadeMs,
            slots = slotDiag,
        )
    }

    // --- Interactive PoC Debug Toggles ---

    fun setTilesVisible(visible: Boolean) {
        tilesVisible = visible
        val useMidRing = activeHeader?.let { shouldUseMidRing(it) } == true
        mainHandler.post {
            for (i in 0 until activeSlotCount) {
                val show = startupCurtainRevealed && visible && tileSlots[i].firstFrameRendered
                tileEntities.getOrNull(i)?.enabled = show
                if (useMidRing) {
                    tileEntities.getOrNull(i + MID_ENTITY_OFFSET)?.enabled = show
                }
            }
        }
        pendingTileToggleRefresh.set(true)
    }

    fun setTilesFrozen(frozen: Boolean) {
        tilesFrozen = frozen
        pendingTileToggleRefresh.set(true)
    }

    fun setFeatherEnabled(enabled: Boolean) {
        if (featherEnabled == enabled) return
        featherEnabled = enabled
        val h = activeHeader ?: return
        mainHandler.post { rebindAllTileEntities(h, updateGlFeather = true) }
        pendingTileToggleRefresh.set(true)
    }

    fun setDebugOverlayEnabled(enabled: Boolean) {
        if (debugOverlayEnabled == enabled) return
        debugOverlayEnabled = enabled
        eglPipeline?.setDebugOverlayEnabled(enabled)
        pendingTileToggleRefresh.set(true)
    }

    fun setForce2D(enabled: Boolean) {
        if (force2D == enabled) return
        force2D = enabled
        val h = activeHeader ?: return
        mainHandler.post {
            bindBaseEntity(h)
            rebindAllTileEntities(h)
        }
    }

    // --- Transport Controls ---

    fun play() {
        desiredPlaying = true
    }

    fun pause() {
        desiredPlaying = false
    }

    fun togglePlayPause() {
        desiredPlaying = !desiredPlaying
    }

    fun isPlaying(): Boolean = desiredPlaying && !isScrubbingFlag && activeHeader != null

    fun isScrubbing(): Boolean = isScrubbingFlag

    fun seekTo(ms: Long) {
        pendingSeekPtsUs.set(ms.coerceAtLeast(0L) * 1000L)
    }

    fun beginScrubbing() {
        isScrubbingFlag = true
        wasPlayingBeforeScrub = desiredPlaying
        desiredPlaying = false
    }

    fun updateScrubPosition(ms: Long) {
        pendingSeekPtsUs.set(ms.coerceAtLeast(0L) * 1000L)
    }

    fun endScrubbing(finalMs: Long) {
        isScrubbingFlag = false
        pendingSeekPtsUs.set(finalMs.coerceAtLeast(0L) * 1000L)
        desiredPlaying = wasPlayingBeforeScrub
    }

    fun setVolume(vol: Float) {
        desiredVolume = vol.coerceIn(0f, 1f)
        runCatching { audioTrack?.setVolume(desiredVolume) }
    }

    fun setPlaybackSpeed(speed: Float) {
        desiredSpeed = speed.coerceIn(0.5f, 4.0f)
        runCatching {
            audioTrack?.playbackParams = PlaybackParams().setSpeed(desiredSpeed)
        }
    }

    fun getCurrentPositionMs(): Long = (currentMasterPtsUs.get() / 1000L).coerceAtLeast(0L)
    fun getDurationMs(): Long = ((activeHeader?.durationUs ?: 0L) / 1000L).coerceAtLeast(0L)
    fun getBufferedPositionMs(): Long {
        val h = activeHeader ?: return 0L
        val maxGop = gopCache.keys.maxOrNull() ?: return getCurrentPositionMs()
        val nextGop = (maxGop + 1).coerceAtMost(h.gopCount)
        return if (nextGop >= h.gopCount) getDurationMs() else (h.gopBasePtsUs[nextGop] / 1000L)
    }

    fun stop() {
        sessionGen.incrementAndGet()
        running.set(false)
        startupCurtainRevealed = false
        baseFirstFrameNotified = false
        synchronized(readerWakeLock) { readerWakeLock.notifyAll() }
        runCatching { gazeTracker.stop() }

        activeHeader = null
        activeUri = null
        _diagnosticsFlow.value = TiledDiagnosticsState(active = false)

        // Hide all spatial shells IMMEDIATELY with zero main-thread blocking
        if (Looper.myLooper() == Looper.getMainLooper()) {
            baseEntity?.enabled = false
            tileEntities.forEach { it.enabled = false }
            meshCache.clear()
        } else {
            mainHandler.post {
                baseEntity?.enabled = false
                tileEntities.forEach { it.enabled = false }
                meshCache.clear()
            }
        }

        // Snapshot heavy resources and detach fields synchronously (< 1 ms)
        val oldEngine = engineThread
        val oldReader = readerThread
        engineThread = null
        readerThread = null

        val oldEgl = eglPipeline
        eglPipeline = null

        val oldBaseSurf = baseSurface
        val oldBaseSrt = baseSrt
        baseSurface = null
        baseSrt = null

        val oldSurfaces = ArrayList<Surface>(MAX_TILE_SLOTS * 2)
        val oldSrts = ArrayList<SurfaceRenderTexture>(MAX_TILE_SLOTS * 2)
        for (i in 0 until MAX_TILE_SLOTS) {
            tileOutputSurfaces[i]?.let { oldSurfaces += it }; tileOutputSurfaces[i] = null
            tileSrts[i]?.let { oldSrts += it }; tileSrts[i] = null
            midTileOutputSurfaces[i]?.let { oldSurfaces += it }; midTileOutputSurfaces[i] = null
            midTileSrts[i]?.let { oldSrts += it }; midTileSrts[i] = null
        }

        // Serial background teardown guarantees zero UI freeze AND safe sequential VPU release before next open()
        lifecycleExecutor.execute {
            runCatching { oldEngine?.join(1500L) }
            runCatching { oldReader?.join(1500L) }
            gopCache.clear()
            runCatching { oldEgl?.release() }
            runCatching { oldBaseSurf?.release() }
            for (s in oldSurfaces) {
                runCatching { s.release() }
            }
            if (oldBaseSrt != null || oldSrts.isNotEmpty()) {
                mainHandler.post {
                    runCatching { oldBaseSrt?.close() }
                    for (srt in oldSrts) {
                        runCatching { srt.close() }
                    }
                }
            }
        }
    }

    fun release() {
        stop()
    }

    companion object {
        private const val TAG = "AstvNativeEngine"
        const val MAX_TILE_SLOTS = 6
        private const val MID_ENTITY_OFFSET = MAX_TILE_SLOTS
        private const val FOVEAL_URGENT_EDGE_DEG = 8f
        private const val SLOT_SWAP_COOLDOWN_MS = 220L
        private const val PERIPHERAL_SWAP_COOLDOWN_MS = 450L
        private const val COMPOSITOR_CLEAR_DELAY_MS = 28L
        private const val PREFETCH_GOPS_AHEAD = 2
        private const val MAX_CACHED_GOPS = 5
        private const val PTS_LOCKSTEP_LEAD_US = 4_000L
        private const val LOCKSTEP_BARRIER_MAX_WAIT_MS = 3L

        /**
         * Returns true ONLY when [feedGopIdx] is more than 2 GOPs ahead of [activeGopIdx].
         * Trailing tracks (`active - feed >= 1`) are never throttled by loop-mode modulo wrap.
         */
        internal fun shouldThrottleFeedGop(
            feedGopIdx: Int,
            activeGopIdx: Int,
            gopCount: Int,
            shouldLoop: Boolean,
        ): Boolean {
            if (!shouldLoop) {
                return feedGopIdx >= gopCount || feedGopIdx > (activeGopIdx + 2)
            }
            if (gopCount <= 4) return false
            val aheadGops = (feedGopIdx - activeGopIdx + gopCount) % gopCount
            val maxAheadWindow = (gopCount / 2).coerceAtLeast(3)
            return aheadGops in 3..maxAheadWindow
        }

        internal data class AudioHeadClockStep(
            val headOrigin: Long,
            val lastHead: Long,
            val playedFrames: Long,
            val advanced: Boolean,
        )

        /**
         * Tracks AudioTrack frames played since the last flush, tolerating HALs that reset
         * playbackHeadPosition synchronously, asynchronously on resume, or keep accumulating.
         */
        internal fun stepAudioPlaybackHead(
            head: Long,
            lastHead: Long,
            headOrigin: Long,
        ): AudioHeadClockStep {
            if (head < lastHead) {
                val played = head.coerceAtLeast(0L)
                return AudioHeadClockStep(
                    headOrigin = 0L,
                    lastHead = head,
                    playedFrames = played,
                    advanced = played > 0L,
                )
            }
            val played = (head - headOrigin).coerceAtLeast(0L)
            return AudioHeadClockStep(
                headOrigin = headOrigin,
                lastHead = head,
                playedFrames = played,
                advanced = head > lastHead && played > 0L,
            )
        }

        /** Angular distance in degrees from `(gazeYaw, gazePitch)` to the nearest edge of [spec]'s core box (0 if inside). */
        internal fun distanceToTileCoreDeg(
            spec: TiledTileSpec,
            gazeYawDeg: Float,
            gazePitchDeg: Float,
            wrap360: Boolean,
        ): Float {
            if (spec.cubeFace in 0..5) {
                val gDir = TiledProjectionMeshFactory.gazeDirection(gazeYawDeg, gazePitchDeg)
                val basis = TiledProjectionMeshFactory.eacFaceBasis(spec.cubeFace)
                val dn = gDir.x * basis.n.x + gDir.y * basis.n.y + gDir.z * basis.n.z
                if (dn <= 0.05f) {
                    return AstvTileScheduler.angularDistanceDeg(TiledProjectionMeshFactory.tileCenterDirection(spec), gDir)
                }
                val du = gDir.x * basis.u.x + gDir.y * basis.u.y + gDir.z * basis.u.z
                val dv = gDir.x * basis.v.x + gDir.y * basis.v.y + gDir.z * basis.v.z
                val alphaDeg = (atan2(du.toDouble(), dn.toDouble()) * 180.0 / PI).toFloat()
                val betaDeg = (atan2(dv.toDouble(), dn.toDouble()) * 180.0 / PI).toFloat()
                val dAlpha = when {
                    alphaDeg < spec.coreLonMinDeg -> spec.coreLonMinDeg - alphaDeg
                    alphaDeg > spec.coreLonMaxDeg -> alphaDeg - spec.coreLonMaxDeg
                    else -> 0f
                }
                val dBeta = when {
                    betaDeg < spec.coreLatMinDeg -> spec.coreLatMinDeg - betaDeg
                    betaDeg > spec.coreLatMaxDeg -> betaDeg - spec.coreLatMaxDeg
                    else -> 0f
                }
                return kotlin.math.hypot(dAlpha, dBeta)
            }
            val dLat = when {
                gazePitchDeg < spec.coreLatMinDeg -> spec.coreLatMinDeg - gazePitchDeg
                gazePitchDeg > spec.coreLatMaxDeg -> gazePitchDeg - spec.coreLatMaxDeg
                else -> 0f
            }
            val centerLon = (spec.coreLonMinDeg + spec.coreLonMaxDeg) * 0.5f
            val halfLon = abs(spec.coreLonMaxDeg - spec.coreLonMinDeg) * 0.5f
            val relLon = if (wrap360) AstvTileScheduler.wrapLon180(gazeYawDeg - centerLon) else (gazeYawDeg - centerLon)
            val dLon = (abs(relLon) - halfLon).coerceAtLeast(0f)
            return kotlin.math.hypot(dLon, dLat)
        }

        private fun resolveDimensionMode(layout: StereoLayout, force2D: Boolean): VideoDimensionMode = when {
            force2D -> VideoDimensionMode.MONO
            layout == StereoLayout.SBS_LR || layout == StereoLayout.SBS_RL -> VideoDimensionMode.SIDE_BY_SIDE
            layout == StereoLayout.TB_LR || layout == StereoLayout.TB_RL -> VideoDimensionMode.TOP_AND_DOWN
            layout == StereoLayout.MV_HEVC -> VideoDimensionMode.MULTIPLE_VIEW
            else -> VideoDimensionMode.MONO
        }
    }
}
