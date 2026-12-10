package com.astra.player.tiled

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultAllocator
import com.astra.player.astv.AstvFileHeader
import com.astra.player.astv.AstvNativeEngine
import com.astra.player.model.StereoLayout
import com.astra.player.model.VrFormatSpec
import com.astra.player.player.EnginePlaybackState
import com.astra.player.vfs.SharedStreamHolder
import com.astra.player.vfs.VfsDataSource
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
import com.pico.spatial.core.math.Vector3
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

data class TileSlotDiagnostics(
    val slotIndex: Int,
    val tileId: String?,
    val ready: Boolean,
    val visible: Boolean,
    val driftMs: Long,
    val lastSwitchMs: Long,
    val lastIoMs: Long = 0L,
    val lastDecodeMs: Long = 0L,
)

data class TiledDiagnosticsState(
    val active: Boolean = false,
    val title: String = "",
    val sourceResolutionLabel: String = "",
    val trackingSource: TrackingSource = TrackingSource.NONE,
    val eyeSupportState: String = "",
    val eyeStartResult: String = "",
    val gazeYawDeg: Float = 0f,
    val gazePitchDeg: Float = 0f,
    val tilesVisible: Boolean = true,
    val tilesFrozen: Boolean = false,
    val featherEnabled: Boolean = true,
    val debugOverlayEnabled: Boolean = false,
    val totalSwitches: Int = 0,
    val maxDriftMs: Long = 0L,
    val lastSwapTotalMs: Long = 0L,
    val lastSwapIoMs: Long = 0L,
    val lastSwapDecodeMs: Long = 0L,
    val lastSwapFadeMs: Long = 0L,
    val slots: List<TileSlotDiagnostics> = emptyList(),
)

/**
 * Multi-decoder Gaze/Viewport-Driven 12K/16K Tiled VR180 playback engine:
 * - 1 master base dome ExoPlayer (4K panoramic fallback + audio master clock) bound to outer dome (18.00 m).
 * - Up to 4 warm pooled tile ExoPlayer slots (silent, short-GOP 10-bit HEVC) bound to curved inner
 *   sub-spherical patches (17.98 m) with per-vertex smoothstep alpha feathering.
 * - Sticky slot reuse + hysteresis windowing + first-frame gated reveal + master-slave clock sync.
 */
@OptIn(UnstableApi::class)
class TiledVideoEngine(
    context: Context,
    private val vfsRegistry: VfsRegistry,
    private val scope: CoroutineScope,
    private val domeOrientationProvider: () -> StageViewOrientation,
    private val onStateChanged: (EnginePlaybackState, String?) -> Unit,
    private val onFirstFrameRendered: () -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val gazeTracker = GazeViewportTracker(scope, domeOrientationProvider)

    private val _diagnosticsFlow = MutableStateFlow(TiledDiagnosticsState())
    val diagnosticsFlow: StateFlow<TiledDiagnosticsState> = _diagnosticsFlow.asStateFlow()

    private val astvEngine = AstvNativeEngine(
        vfsRegistry = vfsRegistry,
        scope = scope,
        domeOrientationProvider = domeOrientationProvider,
        onStateChanged = onStateChanged,
        onFirstFrameRendered = onFirstFrameRendered,
    )

    init {
        scope.launch {
            astvEngine.diagnosticsFlow.collect { diag ->
                if (astvEngine.isActive() || manifest == null) {
                    _diagnosticsFlow.value = diag
                }
            }
        }
    }

    private var manifest: TiledManifest? = null
    private var manifestUri: String? = null
    private var tileById: Map<String, TiledTileSpec> = emptyMap()

    // Base master player + dome entity
    private var basePlayer: ExoPlayer? = null
    private var baseSrt: SurfaceRenderTexture? = null
    private var baseSurface: Surface? = null
    private var baseSrtWidth: Int = 0
    private var baseSrtHeight: Int = 0
    private var baseMesh: MeshResource? = null
    private var baseMaterial: VideoMaterial? = null
    private var baseEntity: Entity? = null

    // Pooled high-res tile slots (up to 4)
    private class TileSlot(val index: Int) {
        var player: ExoPlayer? = null
        var srt: SurfaceRenderTexture? = null
        var surface: Surface? = null
        var surfaceHolder: TileSurfaceHolder? = null
        var srtWidth: Int = 0
        var srtHeight: Int = 0
        var entity: Entity? = null
        var currentTileId: String? = null
        var currentMesh: MeshResource? = null
        var currentMaterial: VideoMaterial? = null
        @Volatile
        var featherParams: TileFeatherParams = TileFeatherParams.DISABLED
        val featherEffect: TileFeatherGlEffect = TileFeatherGlEffect { featherParams }
        var isFirstFrameRendered: Boolean = false
        var switchStartedAtMs: Long = 0L
        var lastSwitchLatencyMs: Long = 0L
        var lastDriftMs: Long = 0L
        var appliedSpeed: Float = 1f
        var softSyncActive: Boolean = false
        var lastResyncElapsedMs: Long = 0L
    }

    private val slots = List(MAX_TILE_SLOTS) { TileSlot(it) }
    private val meshCache = HashMap<String, MeshResource>()

    private var currentWindow: TileWindowBounds? = null
    private var syncAndScheduleJob: Job? = null

    private var desiredVolume: Float = 0.85f
    private var desiredSpeed: Float = 1.0f
    private var force2D: Boolean = false
    private var tilesVisible: Boolean = true
    private var tilesFrozen: Boolean = false
    private var featherEnabled: Boolean = true
    private var debugOverlayEnabled: Boolean = false
    private var totalSwitches: Int = 0
    private var baseFirstFrameNotified: Boolean = false
    private var isScrubbingFlag: Boolean = false
    private var wasPlayingBeforeScrub: Boolean = false
    private var lastBasePosMs: Long = 0L
    private var awaitingStartBarrier: Boolean = false
    private var startBarrierStartedAtMs: Long = 0L
    private var startBarrierTargetPosMs: Long = 0L
    private var lastDiagLogElapsedMs: Long = 0L

    fun isActive(): Boolean = astvEngine.isActive() || manifest != null

    fun attachStageEntities(baseDome: Entity, tileEntities: List<Entity>) {
        baseEntity = baseDome
        slots.forEachIndexed { idx, slot ->
            slot.entity = tileEntities.getOrNull(idx)
            slot.entity?.enabled = false
        }
        astvEngine.attachStageEntities(baseDome, tileEntities)
        if (!astvEngine.isActive() && manifest != null) {
            bindBaseEntity()
            rebindAllActiveSlots(rebuildMesh = false)
        }
    }

    fun detachStageEntities() {
        astvEngine.detachStageEntities()
        baseEntity?.let { ent ->
            runCatching { ent.components.remove(VideoComponent::class.java) }
            runCatching { ent.enabled = false }
        }
        baseEntity = null
        slots.forEach { slot ->
            slot.entity?.let { ent ->
                runCatching { ent.components.remove(VideoComponent::class.java) }
                runCatching { ent.enabled = false }
            }
            slot.entity = null
        }
    }

    fun updateTransform(orientation: StageViewOrientation) {
        if (astvEngine.isActive()) {
            astvEngine.updateTransform(orientation)
            return
        }
        val pos = Vector3(0f, com.astra.player.vr.StageViewTransform.EYE_HEIGHT_METERS, 0f)
        val rot = EulerAngles(orientation.pitchDeg, orientation.yawDeg, 0f)
        baseEntity?.components?.get(TransformComponent::class.java)?.apply {
            setPosition(pos)
            setEulerAngles(rot)
        }
        slots.forEach { slot ->
            slot.entity?.components?.get(TransformComponent::class.java)?.apply {
                setPosition(pos)
                setEulerAngles(rot)
            }
        }
    }

    fun openAstvMedia(
        uriString: String,
        header: AstvFileHeader,
        startPositionMs: Long = 0L,
    ) {
        stopInternal(keepPlayers = false)
        astvEngine.setVolume(desiredVolume)
        astvEngine.setPlaybackSpeed(desiredSpeed)
        astvEngine.openAstvMedia(uriString, header, startPositionMs)
    }

    fun openTiledMedia(
        manifestUriString: String,
        parsedManifest: TiledManifest,
        startPositionMs: Long = 0L,
    ) {
        astvEngine.stop()
        stopInternal(keepPlayers = true)
        manifest = parsedManifest
        manifestUri = manifestUriString
        tileById = parsedManifest.tiles.associateBy { it.id }
        currentWindow = null
        totalSwitches = 0
        baseFirstFrameNotified = false
        lastBasePosMs = startPositionMs
        awaitingStartBarrier = true
        startBarrierStartedAtMs = SystemClock.elapsedRealtime()
        startBarrierTargetPosMs = startPositionMs.coerceAtLeast(0L)
        lastDiagLogElapsedMs = 0L

        val defaultTileW = parsedManifest.tiles.firstOrNull()?.width ?: 3584
        val defaultTileH = parsedManifest.tiles.firstOrNull()?.height ?: 2304
        ensurePlayersInitialized(
            slotCount = parsedManifest.maxActiveSlots,
            baseWidth = parsedManifest.base.width.coerceAtLeast(1920),
            baseHeight = parsedManifest.base.height.coerceAtLeast(1080),
            defaultTileWidth = defaultTileW.coerceAtLeast(1920),
            defaultTileHeight = defaultTileH.coerceAtLeast(1080),
        )
        bindBaseEntity()

        val baseUri = TiledManifest.resolveRelativeUri(manifestUriString, parsedManifest.base.file)
        val mp = basePlayer ?: return
        val shouldLoop = parsedManifest.durationSec in 1f..60f
        mp.repeatMode = if (shouldLoop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        mp.setMediaItem(MediaItem.fromUri(Uri.parse(baseUri)), startBarrierTargetPosMs)
        mp.volume = desiredVolume
        mp.playbackParameters = PlaybackParameters(desiredSpeed)
        // Hold playWhenReady=false until base + initial 4 tiles reach STATE_READY (start barrier)
        mp.playWhenReady = false
        mp.prepare()

        // Immediately schedule initial 2x2 center tiles so they prebuffer in parallel with base
        val initWindow = TileWindowScheduler.computeTargetWindow(
            manifest = parsedManifest,
            gazeYawDeg = 0f,
            gazePitchDeg = 0f,
        )
        applyTargetWindow(
            targetWindow = initWindow,
            gazeYawDeg = 0f,
            gazePitchDeg = 0f,
            targetPosMs = startBarrierTargetPosMs,
            isInitialBarrierLoad = true,
        )

        gazeTracker.start()
        startSyncAndScheduleLoop()
        onStateChanged(EnginePlaybackState.PREPARING, null)
        publishDiagnostics()
        Log.i(
            TAG,
            "Opening tiled media '${parsedManifest.title}' (${parsedManifest.gridCols}x${parsedManifest.gridRows}, " +
                "slots=${parsedManifest.maxActiveSlots}) uri=$manifestUriString",
        )
    }

    private fun ensurePlayersInitialized(
        slotCount: Int,
        baseWidth: Int,
        baseHeight: Int,
        defaultTileWidth: Int,
        defaultTileHeight: Int,
    ) {
        if (basePlayer == null || baseSrtWidth != baseWidth || baseSrtHeight != baseHeight) {
            basePlayer?.release()
            basePlayer = null
            baseSurface?.release()
            baseSurface = null
            runCatching { baseSrt?.close() }
            baseSrt = null

            val srt = SurfaceRenderTexture(width = baseWidth, height = baseHeight).apply { toGlobal() }
            if (srt.valid) {
                baseSrt = srt
                baseSurface = srt.acquireSurface()
                baseSrtWidth = baseWidth
                baseSrtHeight = baseHeight
            }
            val player = createConfiguredExoPlayer(isTileSlot = false, tileSlot = null)
            player.addListener(basePlayerListener)
            baseSurface?.let { player.setVideoSurface(it) }
            basePlayer = player
        }

        for (i in 0 until slotCount.coerceAtMost(LEGACY_MAX_TILE_SLOTS)) {
            val slot = slots[i]
            if (slot.player == null || slot.srtWidth != defaultTileWidth || slot.srtHeight != defaultTileHeight) {
                slot.surfaceHolder?.let { holder ->
                    runCatching { slot.player?.clearVideoSurfaceHolder(holder) }
                }
                slot.player?.release()
                slot.player = null
                slot.surfaceHolder = null
                slot.surface?.release()
                slot.surface = null
                runCatching { slot.srt?.close() }
                slot.srt = null

                // IMPORTANT: SurfaceRenderTexture() defaults to 1920x1080! When Media3 GlEffect
                // (EGL window surface) renders into it instead of raw MediaCodec, EGL does NOT
                // resize the BufferQueue. Initializing SurfaceRenderTexture at the exact tile pixel
                // resolution ensures glViewport matches the backing buffer 1:1 with zero cropping/zoom.
                val srt = SurfaceRenderTexture(
                    width = defaultTileWidth,
                    height = defaultTileHeight,
                ).apply { toGlobal() }
                if (srt.valid) {
                    slot.srt = srt
                    slot.srtWidth = defaultTileWidth
                    slot.srtHeight = defaultTileHeight
                    val surf = srt.acquireSurface()
                    slot.surface = surf
                    slot.surfaceHolder = surf?.let {
                        TileSurfaceHolder(
                            surface = it,
                            initialWidth = defaultTileWidth,
                            initialHeight = defaultTileHeight,
                        )
                    }
                }
                val tp = createConfiguredExoPlayer(isTileSlot = true, tileSlot = slot)
                tp.volume = 0f
                tp.addListener(createTileSlotListener(slot))
                val holder = slot.surfaceHolder
                if (holder != null) {
                    tp.setVideoSurfaceHolder(holder)
                } else {
                    slot.surface?.let { tp.setVideoSurface(it) }
                }
                slot.player = tp
            }
        }
    }

    private fun createConfiguredExoPlayer(isTileSlot: Boolean, tileSlot: TileSlot?): ExoPlayer {
        val renderersFactory = DefaultRenderersFactory(appContext)
            .setExtensionRendererMode(
                if (isTileSlot) DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
                else DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
            )
            .setEnableDecoderFallback(true)
            .forceEnableMediaCodecAsynchronousQueueing()

        // Tight memory ceiling across 5 concurrent streams (12 MB base + 4x 4 MB tiles = 28 MB total)
        // to eliminate ART 256MB LOS GC stalls on headset RAM.
        val loadControl = DefaultLoadControl.Builder()
            .setAllocator(DefaultAllocator(true, 64 * 1024))
            .setBufferDurationsMs(
                /* minBufferMs = */ if (isTileSlot) 1_000 else 2_500,
                /* maxBufferMs = */ if (isTileSlot) 3_000 else 6_000,
                /* bufferForPlaybackMs = */ if (isTileSlot) 80 else 150,
                /* bufferForPlaybackAfterRebufferMs = */ if (isTileSlot) 150 else 250,
            )
            .setTargetBufferBytes(if (isTileSlot) 4 * 1024 * 1024 else 12 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        // Lightweight non-prefetch SMB stream (256 KB x 4 = 1 MB LRU, 0 background prefetch threads)
        // eliminates AstraReadAhead monitor contention on SmbRandomAccessStream.readAt; local file://
        // URIs automatically bypass SharedStreamHolder and use zero-copy FileDataSource.
        val dsFactory = VfsDataSource.Factory(
            vfsRegistry = vfsRegistry,
            streamHolder = SharedStreamHolder(lightweight = true),
            context = appContext,
        )
        val msFactory = DefaultMediaSourceFactory(appContext).setDataSourceFactory(dsFactory)

        return ExoPlayer.Builder(appContext, renderersFactory)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(msFactory)
            .build().apply {
                if (isTileSlot) {
                    setSeekParameters(SeekParameters.CLOSEST_SYNC)
                    if (tileSlot != null) {
                        setVideoEffects(listOf(tileSlot.featherEffect))
                    }
                }
            }
    }

    private fun bindBaseEntity() {
        val ent = baseEntity ?: return
        val m = manifest ?: return
        val srt = baseSrt ?: return
        if (!srt.valid) return

        val mesh = ProjectionMeshFactory.createMesh(
            projection = m.projection,
            displayAspect = 2f,
            domeRadiusMeters = TiledProjectionMeshFactory.BASE_DOME_RADIUS_METERS,
        )
        val dimMode = resolveDimensionMode(m.stereoLayout, force2D)
        val material = VideoMaterial(
            BlendingMode.OPAQUE,
            dimMode,
            MaterialCullingMode.NONE,
            Color4.BLACK,
        ).apply {
            bindSurfaceRenderTexture(srt)
        }
        val comp = VideoComponent(mesh, material).apply {
            if (m.stereoLayout.isStereo) {
                setDisplayMode(if (force2D) DisplayMode.MONO else DisplayMode.STEREO)
            }
        }
        ent.components.set(comp)
        ent.enabled = true
        baseMesh = mesh
        baseMaterial = material
    }

    private fun bindSlotEntity(slot: TileSlot, tile: TiledTileSpec) {
        val ent = slot.entity ?: return
        val m = manifest ?: return
        val srt = slot.srt ?: return
        if (!srt.valid) return

        // Update GPU fragment-shader feathering parameters immediately for this tile
        slot.featherParams = TileFeatherParams.fromTile(
            tile = tile,
            stereoLayout = m.stereoLayout,
            enabled = featherEnabled,
        )
        slot.surfaceHolder?.updateFrameSize(tile.width, tile.height)

        val tileRadius = TiledProjectionMeshFactory.tileRadiusFor(tile.row, tile.col)
        val cacheKey = "${tile.id}_r${(tileRadius * 1000f).toInt()}"
        val mesh = meshCache.getOrPut(cacheKey) {
            TiledProjectionMeshFactory.createTilePatchMesh(
                tile = tile,
                radius = tileRadius,
                featherEnabled = true,
            )
        }
        val dimMode = resolveDimensionMode(m.stereoLayout, force2D)
        val blending = if (featherEnabled) BlendingMode.TRANSPARENT else BlendingMode.OPAQUE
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
        val comp = VideoComponent(mesh, material).apply {
            if (m.stereoLayout.isStereo) {
                setDisplayMode(if (force2D) DisplayMode.MONO else DisplayMode.STEREO)
            }
        }
        ent.components.set(comp)
        slot.currentMesh = mesh
        slot.currentMaterial = material
        ent.enabled = tilesVisible && slot.isFirstFrameRendered
    }

    private fun rebindAllActiveSlots(rebuildMesh: Boolean) {
        if (rebuildMesh) {
            meshCache.clear()
        }
        slots.forEach { slot ->
            val tid = slot.currentTileId
            val spec = tid?.let { tileById[it] }
            if (spec != null) {
                bindSlotEntity(slot, spec)
            } else {
                slot.entity?.enabled = false
            }
        }
    }

    private fun applyTargetWindow(
        targetWindow: TileWindowBounds,
        gazeYawDeg: Float,
        gazePitchDeg: Float,
        targetPosMs: Long,
        isInitialBarrierLoad: Boolean = false,
    ) {
        val m = manifest ?: return
        val mUri = manifestUri ?: return
        val slotCount = m.maxActiveSlots
        val targetTiles = TileWindowScheduler.collectWindowTiles(m, targetWindow)
        val targetIds = targetTiles.map { it.id }

        val prevAssignments = slots.take(slotCount).map { it.currentTileId }
        val plan = TileWindowScheduler.assignStickySlots(
            previousSlots = prevAssignments,
            targetTileIds = targetIds,
            slotCount = slotCount,
            manifest = m,
            gazeYawDeg = gazeYawDeg,
            gazePitchDeg = gazePitchDeg,
        )
        currentWindow = targetWindow

        val shouldPlay = !isInitialBarrierLoad && !awaitingStartBarrier &&
            (basePlayer?.playWhenReady == true) && !isScrubbingFlag
        val shouldLoop = m.durationSec in 1f..60f

        for (i in 0 until slotCount) {
            val slot = slots[i]
            val nextId = plan.slotAssignments[i]
            if (nextId == slot.currentTileId) continue

            slot.currentTileId = nextId
            slot.isFirstFrameRendered = false
            slot.softSyncActive = false
            slot.lastResyncElapsedMs = 0L
            slot.entity?.enabled = false

            if (nextId == null) {
                slot.featherParams = TileFeatherParams.DISABLED
                slot.player?.stop()
                continue
            }
            val spec = tileById[nextId] ?: continue
            val tileUri = TiledManifest.resolveRelativeUri(mUri, spec.file)
            slot.switchStartedAtMs = SystemClock.elapsedRealtime()
            if (!isInitialBarrierLoad) {
                totalSwitches++
            }

            bindSlotEntity(slot, spec)

            val tp = slot.player ?: continue
            val seekTarget = if (isInitialBarrierLoad) {
                targetPosMs.coerceAtLeast(0L)
            } else {
                (targetPosMs + SWITCH_LEAD_MS).coerceAtLeast(0L)
            }
            tp.repeatMode = if (shouldLoop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            tp.setMediaItem(MediaItem.fromUri(Uri.parse(tileUri)), seekTarget)
            tp.playbackParameters = PlaybackParameters(desiredSpeed)
            slot.appliedSpeed = desiredSpeed
            tp.playWhenReady = shouldPlay
            tp.prepare()
        }
    }

    private fun tryReleaseStartBarrier() {
        if (!awaitingStartBarrier) return
        val m = manifest ?: return
        val mp = basePlayer ?: return
        if (mp.playbackState != Player.STATE_READY) return

        val slotCount = m.maxActiveSlots
        val assignedSlots = slots.take(slotCount).filter { it.currentTileId != null }
        val allTilesReady = assignedSlots.all { it.player?.playbackState == Player.STATE_READY }
        val elapsedMs = SystemClock.elapsedRealtime() - startBarrierStartedAtMs
        if (!allTilesReady && elapsedMs < START_BARRIER_TIMEOUT_MS) return

        awaitingStartBarrier = false
        val targetPos = startBarrierTargetPosMs
        if (abs(mp.currentPosition - targetPos) > 25L) {
            mp.seekTo(targetPos)
        }
        assignedSlots.forEach { slot ->
            val tp = slot.player ?: return@forEach
            if (abs(tp.currentPosition - targetPos) > 25L) {
                tp.seekTo(targetPos)
            }
            tp.playbackParameters = PlaybackParameters(desiredSpeed)
            slot.appliedSpeed = desiredSpeed
            slot.softSyncActive = false
            slot.lastResyncElapsedMs = SystemClock.elapsedRealtime()
            tp.playWhenReady = true
        }
        mp.playWhenReady = true
        lastBasePosMs = targetPos
        Log.i(
            TAG,
            "Start barrier released in ${elapsedMs}ms (allTilesReady=$allTilesReady, " +
                "ready=${assignedSlots.count { it.player?.playbackState == Player.STATE_READY }}/${assignedSlots.size})",
        )
    }

    private fun startSyncAndScheduleLoop() {
        syncAndScheduleJob?.cancel()
        syncAndScheduleJob = scope.launch {
            while (isActive && manifest != null) {
                val m = manifest ?: break
                val mp = basePlayer

                if (awaitingStartBarrier) {
                    tryReleaseStartBarrier()
                    publishDiagnostics()
                    delay(80L)
                    continue
                }

                val nowElapsed = SystemClock.elapsedRealtime()
                val masterPos = mp?.currentPosition?.coerceAtLeast(0L) ?: 0L
                val masterPlaying = mp?.isPlaying == true

                // Detect loop wrap-around (20s PoC loop) and hard-resync all tile slots cleanly
                val wrappedAround = lastBasePosMs > 3_000L && masterPos + 2_000L < lastBasePosMs
                lastBasePosMs = masterPos

                // 1. Update gaze-driven 2x2 sliding window (unless frozen for inspection)
                val gaze = gazeTracker.sampleFlow.value
                if (!tilesFrozen) {
                    val nextWindow = TileWindowScheduler.computeTargetWindow(
                        manifest = m,
                        gazeYawDeg = gaze.yawDeg,
                        gazePitchDeg = gaze.pitchDeg,
                        yawVelDegPerSec = gaze.yawVelDegPerSec,
                        pitchVelDegPerSec = gaze.pitchVelDegPerSec,
                        currentWindow = currentWindow,
                    )
                    if (nextWindow != currentWindow) {
                        applyTargetWindow(
                            targetWindow = nextWindow,
                            gazeYawDeg = gaze.yawDeg,
                            gazePitchDeg = gaze.pitchDeg,
                            targetPosMs = masterPos,
                        )
                    }
                }

                // 2. Hysteresis-stabilized master-slave clock sync across active tile slots
                val slotCount = m.maxActiveSlots
                for (i in 0 until slotCount) {
                    val slot = slots[i]
                    val tp = slot.player ?: continue
                    if (slot.currentTileId == null) continue

                    val targetPlayWhenReady = (mp?.playWhenReady == true) && !isScrubbingFlag
                    if (tp.playWhenReady != targetPlayWhenReady) {
                        tp.playWhenReady = targetPlayWhenReady
                    }

                    if (wrappedAround) {
                        tp.seekTo(masterPos)
                        slot.lastDriftMs = 0L
                        slot.softSyncActive = false
                        slot.lastResyncElapsedMs = nowElapsed
                        if (abs(slot.appliedSpeed - desiredSpeed) > 0.002f) {
                            tp.playbackParameters = PlaybackParameters(desiredSpeed)
                            slot.appliedSpeed = desiredSpeed
                        }
                        continue
                    }

                    if (tp.playbackState == Player.STATE_READY) {
                        val tilePos = tp.currentPosition.coerceAtLeast(0L)
                        val drift = tilePos - masterPos // positive = tile ahead, negative = tile behind
                        slot.lastDriftMs = drift
                        val absDrift = abs(drift)

                        if (!masterPlaying && absDrift > 50L) {
                            tp.seekTo(masterPos)
                            slot.lastResyncElapsedMs = nowElapsed
                        } else if (masterPlaying) {
                            if (absDrift > HARD_RESYNC_THRESHOLD_MS &&
                                (nowElapsed - slot.lastResyncElapsedMs) >= HARD_RESYNC_COOLDOWN_MS
                            ) {
                                tp.seekTo((masterPos + RESYNC_LEAD_MS).coerceAtLeast(0L))
                                slot.lastResyncElapsedMs = nowElapsed
                                slot.softSyncActive = false
                                if (abs(slot.appliedSpeed - desiredSpeed) > 0.002f) {
                                    tp.playbackParameters = PlaybackParameters(desiredSpeed)
                                    slot.appliedSpeed = desiredSpeed
                                }
                            } else if (absDrift > SOFT_SYNC_ENTER_MS ||
                                (slot.softSyncActive && absDrift > SOFT_SYNC_EXIT_MS)
                            ) {
                                slot.softSyncActive = true
                                val factor = if (drift > 0L) SOFT_SYNC_SLOW_FACTOR else SOFT_SYNC_FAST_FACTOR
                                val targetSpd = (desiredSpeed * factor).coerceIn(0.5f, 4.0f)
                                if (abs(slot.appliedSpeed - targetSpd) > 0.002f) {
                                    tp.playbackParameters = PlaybackParameters(targetSpd)
                                    slot.appliedSpeed = targetSpd
                                }
                            } else {
                                slot.softSyncActive = false
                                if (abs(slot.appliedSpeed - desiredSpeed) > 0.002f) {
                                    tp.playbackParameters = PlaybackParameters(desiredSpeed)
                                    slot.appliedSpeed = desiredSpeed
                                }
                            }
                        }
                    }

                    slot.entity?.enabled = tilesVisible && slot.isFirstFrameRendered
                }

                publishDiagnostics()
                if (nowElapsed - lastDiagLogElapsedMs >= 5_000L) {
                    lastDiagLogElapsedMs = nowElapsed
                    val diag = _diagnosticsFlow.value
                    val slotSummary = diag.slots.joinToString(" ") { s ->
                        "${s.tileId ?: "-"}(${if (s.ready) "${s.driftMs}ms" else "load"})"
                    }
                    Log.i(
                        TAG,
                        "status track=${diag.trackingSource} gaze=(${"%.1f".format(diag.gazeYawDeg)},${"%.1f".format(diag.gazePitchDeg)}) " +
                            "maxDrift=${diag.maxDriftMs}ms switches=${diag.totalSwitches} feather=${diag.featherEnabled} slots=[$slotSummary]",
                    )
                }
                delay(SYNC_TICK_MS)
            }
        }
    }

    private fun publishDiagnostics() {
        val m = manifest
        if (m == null) {
            _diagnosticsFlow.value = TiledDiagnosticsState(active = false)
            return
        }
        val gaze = gazeTracker.sampleFlow.value
        val slotCount = m.maxActiveSlots
        val slotDiag = (0 until slotCount).map { i ->
            val s = slots[i]
            TileSlotDiagnostics(
                slotIndex = i,
                tileId = s.currentTileId,
                ready = s.isFirstFrameRendered,
                visible = s.entity?.enabled == true,
                driftMs = s.lastDriftMs,
                lastSwitchMs = s.lastSwitchLatencyMs,
            )
        }
        val maxDrift = slotDiag.filter { it.ready }.maxOfOrNull { abs(it.driftMs) } ?: 0L
        _diagnosticsFlow.value = TiledDiagnosticsState(
            active = true,
            title = m.title,
            sourceResolutionLabel = "${m.sourceWidth}x${m.sourceHeight} (${m.gridCols}x${m.gridRows} Tiles)",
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
            slots = slotDiag,
        )
    }

    // --- Interactive PoC Debug Toggles ---

    fun setTilesVisible(visible: Boolean) {
        tilesVisible = visible
        if (astvEngine.isActive()) {
            astvEngine.setTilesVisible(visible)
            return
        }
        slots.forEach { slot ->
            slot.entity?.enabled = visible && slot.isFirstFrameRendered
        }
        publishDiagnostics()
    }

    fun setTilesFrozen(frozen: Boolean) {
        tilesFrozen = frozen
        if (astvEngine.isActive()) {
            astvEngine.setTilesFrozen(frozen)
            return
        }
        publishDiagnostics()
    }

    fun setFeatherEnabled(enabled: Boolean) {
        if (featherEnabled == enabled) return
        featherEnabled = enabled
        if (astvEngine.isActive()) {
            astvEngine.setFeatherEnabled(enabled)
            return
        }
        rebindAllActiveSlots(rebuildMesh = false)
        publishDiagnostics()
    }

    fun setDebugOverlayEnabled(enabled: Boolean) {
        if (debugOverlayEnabled == enabled) return
        debugOverlayEnabled = enabled
        if (astvEngine.isActive()) {
            astvEngine.setDebugOverlayEnabled(enabled)
            return
        }
        publishDiagnostics()
    }

    fun setForce2D(enabled: Boolean) {
        if (force2D == enabled) return
        force2D = enabled
        if (astvEngine.isActive()) {
            astvEngine.setForce2D(enabled)
            return
        }
        bindBaseEntity()
        rebindAllActiveSlots(rebuildMesh = false)
    }

    // --- Standard Transport Controls ---

    fun play() {
        if (astvEngine.isActive()) {
            astvEngine.play()
            return
        }
        basePlayer?.play()
        slots.forEach { if (it.currentTileId != null) it.player?.play() }
    }

    fun pause() {
        if (astvEngine.isActive()) {
            astvEngine.pause()
            return
        }
        basePlayer?.pause()
        slots.forEach { it.player?.pause() }
    }

    fun togglePlayPause() {
        if (astvEngine.isActive()) {
            astvEngine.togglePlayPause()
            return
        }
        if (isPlaying()) pause() else play()
    }

    fun isPlaying(): Boolean = if (astvEngine.isActive()) astvEngine.isPlaying() else (basePlayer?.isPlaying == true)

    fun isScrubbing(): Boolean = if (astvEngine.isActive()) astvEngine.isScrubbing() else isScrubbingFlag

    fun seekTo(ms: Long) {
        if (astvEngine.isActive()) {
            astvEngine.seekTo(ms)
            return
        }
        val target = ms.coerceAtLeast(0L)
        lastBasePosMs = target
        basePlayer?.seekTo(target)
        slots.forEach { slot ->
            if (slot.currentTileId != null) {
                slot.player?.seekTo(target)
            }
        }
    }

    fun beginScrubbing() {
        if (astvEngine.isActive()) {
            astvEngine.beginScrubbing()
            return
        }
        isScrubbingFlag = true
        wasPlayingBeforeScrub = isPlaying()
        pause()
    }

    fun updateScrubPosition(ms: Long) {
        if (astvEngine.isActive()) {
            astvEngine.updateScrubPosition(ms)
            return
        }
        basePlayer?.seekTo(ms.coerceAtLeast(0L))
    }

    fun endScrubbing(finalMs: Long) {
        if (astvEngine.isActive()) {
            astvEngine.endScrubbing(finalMs)
            return
        }
        isScrubbingFlag = false
        seekTo(finalMs)
        if (wasPlayingBeforeScrub) play()
    }

    fun setVolume(vol: Float) {
        desiredVolume = vol.coerceIn(0f, 1f)
        astvEngine.setVolume(desiredVolume)
        basePlayer?.volume = desiredVolume
    }

    fun setPlaybackSpeed(speed: Float) {
        desiredSpeed = speed.coerceIn(0.5f, 4.0f)
        astvEngine.setPlaybackSpeed(desiredSpeed)
        basePlayer?.playbackParameters = PlaybackParameters(desiredSpeed)
        slots.forEach { slot ->
            slot.appliedSpeed = desiredSpeed
            slot.player?.playbackParameters = PlaybackParameters(desiredSpeed)
        }
    }

    fun getCurrentPositionMs(): Long =
        if (astvEngine.isActive()) astvEngine.getCurrentPositionMs()
        else (basePlayer?.currentPosition?.coerceAtLeast(0L) ?: 0L)

    fun getDurationMs(): Long =
        if (astvEngine.isActive()) astvEngine.getDurationMs()
        else (basePlayer?.duration?.takeIf { it > 0L } ?: ((manifest?.durationSec ?: 0f) * 1000f).toLong())

    fun getBufferedPositionMs(): Long =
        if (astvEngine.isActive()) astvEngine.getBufferedPositionMs()
        else (basePlayer?.bufferedPosition?.coerceAtLeast(0L) ?: 0L)

    fun stop() {
        astvEngine.stop()
        stopInternal(keepPlayers = true)
    }

    fun release() {
        astvEngine.release()
        stopInternal(keepPlayers = false)
    }

    private fun stopInternal(keepPlayers: Boolean) {
        syncAndScheduleJob?.cancel()
        syncAndScheduleJob = null
        gazeTracker.stop()
        manifest = null
        manifestUri = null
        tileById = emptyMap()
        currentWindow = null
        isScrubbingFlag = false

        basePlayer?.stop()
        basePlayer?.clearMediaItems()
        baseEntity?.enabled = false

        slots.forEach { slot ->
            slot.currentTileId = null
            slot.isFirstFrameRendered = false
            slot.softSyncActive = false
            slot.lastResyncElapsedMs = 0L
            slot.featherParams = TileFeatherParams.DISABLED
            slot.entity?.enabled = false
            slot.player?.stop()
            slot.player?.clearMediaItems()
        }
        awaitingStartBarrier = false

        if (!keepPlayers) {
            basePlayer?.release()
            basePlayer = null
            baseSurface?.release()
            baseSurface = null
            runCatching { baseSrt?.close() }
            baseSrt = null
            baseSrtWidth = 0
            baseSrtHeight = 0

            slots.forEach { slot ->
                slot.surfaceHolder?.let { holder ->
                    runCatching { slot.player?.clearVideoSurfaceHolder(holder) }
                }
                slot.player?.release()
                slot.player = null
                slot.surfaceHolder = null
                slot.surface?.release()
                slot.surface = null
                runCatching { slot.srt?.close() }
                slot.srt = null
                slot.srtWidth = 0
                slot.srtHeight = 0
            }
            meshCache.clear()
        }

        _diagnosticsFlow.value = TiledDiagnosticsState(active = false)
    }

    private val basePlayerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (manifest == null) return
            if (playbackState == Player.STATE_READY && awaitingStartBarrier) {
                tryReleaseStartBarrier()
            }
            val mapped = when (playbackState) {
                Player.STATE_IDLE -> EnginePlaybackState.IDLE
                Player.STATE_BUFFERING -> EnginePlaybackState.BUFFERING
                Player.STATE_READY -> if (basePlayer?.isPlaying == true) EnginePlaybackState.PLAYING else EnginePlaybackState.PAUSED
                Player.STATE_ENDED -> EnginePlaybackState.ENDED
                else -> EnginePlaybackState.IDLE
            }
            onStateChanged(mapped, null)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (manifest == null) return
            if (basePlayer?.playbackState == Player.STATE_READY) {
                onStateChanged(if (isPlaying) EnginePlaybackState.PLAYING else EnginePlaybackState.PAUSED, null)
            }
        }

        override fun onRenderedFirstFrame() {
            if (manifest != null && !baseFirstFrameNotified) {
                baseFirstFrameNotified = true
                onFirstFrameRendered()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.e(TAG, "Base tiled player error: ${error.errorCodeName}", error)
            onStateChanged(EnginePlaybackState.ERROR, "切片底图播放失败: ${error.errorCodeName}")
        }
    }

    private fun createTileSlotListener(slot: TileSlot) = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY && awaitingStartBarrier) {
                mainHandler.post { tryReleaseStartBarrier() }
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                slot.surfaceHolder?.updateFrameSize(videoSize.width, videoSize.height)
            }
        }

        override fun onRenderedFirstFrame() {
            slot.isFirstFrameRendered = true
            if (slot.switchStartedAtMs > 0L) {
                slot.lastSwitchLatencyMs = (SystemClock.elapsedRealtime() - slot.switchStartedAtMs).coerceAtLeast(0L)
            }
            mainHandler.post {
                if (manifest != null && slot.currentTileId != null) {
                    slot.entity?.enabled = tilesVisible
                    publishDiagnostics()
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.w(TAG, "Tile slot[${slot.index}] (${slot.currentTileId}) error: ${error.errorCodeName}", error)
            slot.isFirstFrameRendered = false
            slot.entity?.enabled = false
        }
    }

    companion object {
        private const val TAG = "TiledVideoEngine"
        // 12 stage overlay entities: slots 0..5 = Fovea (45.5 PPD), slots 6..11 = Mid-Ring (22.76 PPD) in 6-slot EAC/Laplacian mode
        const val MAX_TILE_SLOTS = 12
        private const val LEGACY_MAX_TILE_SLOTS = 4
        private const val START_BARRIER_TIMEOUT_MS = 2_500L
        private const val SYNC_TICK_MS = 250L
        private const val SOFT_SYNC_ENTER_MS = 45L
        private const val SOFT_SYNC_EXIT_MS = 18L
        private const val SOFT_SYNC_SLOW_FACTOR = 0.975f
        private const val SOFT_SYNC_FAST_FACTOR = 1.025f
        private const val HARD_RESYNC_THRESHOLD_MS = 250L
        private const val HARD_RESYNC_COOLDOWN_MS = 1_500L
        private const val SWITCH_LEAD_MS = 60L
        private const val RESYNC_LEAD_MS = 30L

        private fun resolveDimensionMode(layout: StereoLayout, force2D: Boolean): VideoDimensionMode = when {
            force2D -> VideoDimensionMode.MONO
            layout == StereoLayout.SBS_LR || layout == StereoLayout.SBS_RL -> VideoDimensionMode.SIDE_BY_SIDE
            layout == StereoLayout.TB_LR || layout == StereoLayout.TB_RL -> VideoDimensionMode.TOP_AND_DOWN
            layout == StereoLayout.MV_HEVC -> VideoDimensionMode.MULTIPLE_VIEW
            else -> VideoDimensionMode.MONO
        }
    }
}
