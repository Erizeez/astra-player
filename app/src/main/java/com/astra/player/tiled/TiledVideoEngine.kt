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
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultAllocator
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
    val totalSwitches: Int = 0,
    val maxDriftMs: Long = 0L,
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

    private var manifest: TiledManifest? = null
    private var manifestUri: String? = null
    private var tileById: Map<String, TiledTileSpec> = emptyMap()

    // Base master player + dome entity
    private var basePlayer: ExoPlayer? = null
    private var baseSrt: SurfaceRenderTexture? = null
    private var baseSurface: Surface? = null
    private var baseMesh: MeshResource? = null
    private var baseMaterial: VideoMaterial? = null
    private var baseEntity: Entity? = null

    // Pooled high-res tile slots (up to 4)
    private class TileSlot(val index: Int) {
        var player: ExoPlayer? = null
        var srt: SurfaceRenderTexture? = null
        var surface: Surface? = null
        var entity: Entity? = null
        var currentTileId: String? = null
        var currentMesh: MeshResource? = null
        var currentMaterial: VideoMaterial? = null
        var isFirstFrameRendered: Boolean = false
        var switchStartedAtMs: Long = 0L
        var lastSwitchLatencyMs: Long = 0L
        var lastDriftMs: Long = 0L
        var appliedSpeed: Float = 1f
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
    private var totalSwitches: Int = 0
    private var baseFirstFrameNotified: Boolean = false
    private var isScrubbingFlag: Boolean = false
    private var wasPlayingBeforeScrub: Boolean = false
    private var lastBasePosMs: Long = 0L

    fun isActive(): Boolean = manifest != null

    fun attachStageEntities(baseDome: Entity, tileEntities: List<Entity>) {
        baseEntity = baseDome
        slots.forEachIndexed { idx, slot ->
            slot.entity = tileEntities.getOrNull(idx)
            slot.entity?.enabled = false
        }
        if (manifest != null) {
            bindBaseEntity()
            rebindAllActiveSlots(rebuildMesh = false)
        }
    }

    fun detachStageEntities() {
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

    fun openTiledMedia(
        manifestUriString: String,
        parsedManifest: TiledManifest,
        startPositionMs: Long = 0L,
    ) {
        stopInternal(keepPlayers = true)
        manifest = parsedManifest
        manifestUri = manifestUriString
        tileById = parsedManifest.tiles.associateBy { it.id }
        currentWindow = null
        totalSwitches = 0
        baseFirstFrameNotified = false
        lastBasePosMs = startPositionMs

        ensurePlayersInitialized(slotCount = parsedManifest.maxActiveSlots)
        bindBaseEntity()

        val baseUri = TiledManifest.resolveRelativeUri(manifestUriString, parsedManifest.base.file)
        val mp = basePlayer ?: return
        val shouldLoop = parsedManifest.durationSec in 1f..60f
        mp.repeatMode = if (shouldLoop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        mp.setMediaItem(MediaItem.fromUri(Uri.parse(baseUri)), startPositionMs.coerceAtLeast(0L))
        mp.volume = desiredVolume
        mp.playbackParameters = PlaybackParameters(desiredSpeed)
        mp.playWhenReady = true
        mp.prepare()

        // Immediately schedule initial 2x2 center tiles so they start buffering in parallel with base!
        val initWindow = TileWindowScheduler.computeTargetWindow(
            manifest = parsedManifest,
            gazeYawDeg = 0f,
            gazePitchDeg = 0f,
        )
        applyTargetWindow(initWindow, gazeYawDeg = 0f, gazePitchDeg = 0f, targetPosMs = startPositionMs)

        gazeTracker.start()
        startSyncAndScheduleLoop()
        onStateChanged(EnginePlaybackState.PREPARING, null)
        publishDiagnostics()
    }

    private fun ensurePlayersInitialized(slotCount: Int) {
        if (basePlayer == null) {
            val srt = SurfaceRenderTexture().apply { toGlobal() }
            if (srt.valid) {
                baseSrt = srt
                baseSurface = srt.acquireSurface()
            }
            val player = createConfiguredExoPlayer(isTileSlot = false)
            player.addListener(basePlayerListener)
            baseSurface?.let { player.setVideoSurface(it) }
            basePlayer = player
        }

        for (i in 0 until slotCount.coerceAtMost(MAX_TILE_SLOTS)) {
            val slot = slots[i]
            if (slot.player == null) {
                val srt = SurfaceRenderTexture().apply { toGlobal() }
                if (srt.valid) {
                    slot.srt = srt
                    slot.surface = srt.acquireSurface()
                }
                val tp = createConfiguredExoPlayer(isTileSlot = true)
                tp.volume = 0f
                tp.addListener(createTileSlotListener(slot))
                slot.surface?.let { tp.setVideoSurface(it) }
                slot.player = tp
            }
        }
    }

    private fun createConfiguredExoPlayer(isTileSlot: Boolean): ExoPlayer {
        val renderersFactory = DefaultRenderersFactory(appContext)
            .setExtensionRendererMode(
                if (isTileSlot) DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
                else DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
            )
            .setEnableDecoderFallback(true)
            .forceEnableMediaCodecAsynchronousQueueing()

        val loadControl = DefaultLoadControl.Builder()
            .setAllocator(DefaultAllocator(true, 64 * 1024))
            .setBufferDurationsMs(
                /* minBufferMs = */ if (isTileSlot) 2_000 else 6_000,
                /* maxBufferMs = */ if (isTileSlot) 8_000 else 20_000,
                /* bufferForPlaybackMs = */ if (isTileSlot) 50 else 120,
                /* bufferForPlaybackAfterRebufferMs = */ if (isTileSlot) 100 else 250,
            )
            .setTargetBufferBytes(if (isTileSlot) 18 * 1024 * 1024 else 32 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        // Each decoder player gets its own SharedStreamHolder to avoid stream-sharing contention
        val dsFactory = VfsDataSource.Factory(vfsRegistry, SharedStreamHolder())
        val msFactory = DefaultMediaSourceFactory(appContext).setDataSourceFactory(dsFactory)

        return ExoPlayer.Builder(appContext, renderersFactory)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(msFactory)
            .build().apply {
                if (isTileSlot) {
                    setSeekParameters(SeekParameters.CLOSEST_SYNC)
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

        val cacheKey = "${tile.id}_f${if (featherEnabled) 1 else 0}"
        val mesh = meshCache.getOrPut(cacheKey) {
            TiledProjectionMeshFactory.createTilePatchMesh(
                tile = tile,
                radius = TiledProjectionMeshFactory.TILE_DOME_RADIUS_METERS,
                featherEnabled = featherEnabled,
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

        val shouldPlay = basePlayer?.playWhenReady == true && !isScrubbingFlag
        val shouldLoop = m.durationSec in 1f..60f

        for (i in 0 until slotCount) {
            val slot = slots[i]
            val nextId = plan.slotAssignments[i]
            if (nextId == slot.currentTileId) continue

            slot.currentTileId = nextId
            slot.isFirstFrameRendered = false
            slot.entity?.enabled = false

            if (nextId == null) {
                slot.player?.stop()
                continue
            }
            val spec = tileById[nextId] ?: continue
            val tileUri = TiledManifest.resolveRelativeUri(mUri, spec.file)
            slot.switchStartedAtMs = SystemClock.elapsedRealtime()
            totalSwitches++

            bindSlotEntity(slot, spec)

            val tp = slot.player ?: continue
            val seekTarget = (targetPosMs + SWITCH_LEAD_MS).coerceAtLeast(0L)
            tp.repeatMode = if (shouldLoop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            tp.setMediaItem(MediaItem.fromUri(Uri.parse(tileUri)), seekTarget)
            tp.playbackParameters = PlaybackParameters(desiredSpeed)
            slot.appliedSpeed = desiredSpeed
            tp.playWhenReady = shouldPlay
            tp.prepare()
        }
    }

    private fun startSyncAndScheduleLoop() {
        syncAndScheduleJob?.cancel()
        syncAndScheduleJob = scope.launch {
            while (isActive && manifest != null) {
                val m = manifest ?: break
                val mp = basePlayer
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

                // 2. Master-slave clock sync across active tile slots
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
                        continue
                    }

                    if (tp.playbackState == Player.STATE_READY || tp.playbackState == Player.STATE_BUFFERING) {
                        val tilePos = tp.currentPosition.coerceAtLeast(0L)
                        val drift = tilePos - masterPos // positive = tile ahead, negative = tile behind
                        slot.lastDriftMs = drift

                        if (!masterPlaying && abs(drift) > 40L) {
                            tp.seekTo(masterPos)
                        } else if (masterPlaying) {
                            when {
                                abs(drift) > HARD_RESYNC_THRESHOLD_MS -> {
                                    tp.seekTo((masterPos + RESYNC_LEAD_MS).coerceAtLeast(0L))
                                    if (slot.appliedSpeed != desiredSpeed) {
                                        tp.playbackParameters = PlaybackParameters(desiredSpeed)
                                        slot.appliedSpeed = desiredSpeed
                                    }
                                }
                                abs(drift) > SOFT_SYNC_THRESHOLD_MS -> {
                                    // Smooth playback rate nudge avoids stutter while pulling drift back to zero
                                    val factor = if (drift > 0L) 0.94f else 1.06f
                                    val targetSpd = (desiredSpeed * factor).coerceIn(0.5f, 4.0f)
                                    if (abs(slot.appliedSpeed - targetSpd) > 0.005f) {
                                        tp.playbackParameters = PlaybackParameters(targetSpd)
                                        slot.appliedSpeed = targetSpd
                                    }
                                }
                                else -> {
                                    if (abs(slot.appliedSpeed - desiredSpeed) > 0.005f) {
                                        tp.playbackParameters = PlaybackParameters(desiredSpeed)
                                        slot.appliedSpeed = desiredSpeed
                                    }
                                }
                            }
                        }
                    }

                    slot.entity?.enabled = tilesVisible && slot.isFirstFrameRendered
                }

                publishDiagnostics()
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
            totalSwitches = totalSwitches,
            maxDriftMs = maxDrift,
            slots = slotDiag,
        )
    }

    // --- Interactive PoC Debug Toggles ---

    fun setTilesVisible(visible: Boolean) {
        tilesVisible = visible
        slots.forEach { slot ->
            slot.entity?.enabled = visible && slot.isFirstFrameRendered
        }
        publishDiagnostics()
    }

    fun setTilesFrozen(frozen: Boolean) {
        tilesFrozen = frozen
        publishDiagnostics()
    }

    fun setFeatherEnabled(enabled: Boolean) {
        if (featherEnabled == enabled) return
        featherEnabled = enabled
        rebindAllActiveSlots(rebuildMesh = false)
        publishDiagnostics()
    }

    fun setForce2D(enabled: Boolean) {
        if (force2D == enabled) return
        force2D = enabled
        bindBaseEntity()
        rebindAllActiveSlots(rebuildMesh = false)
    }

    // --- Standard Transport Controls ---

    fun play() {
        basePlayer?.play()
        slots.forEach { if (it.currentTileId != null) it.player?.play() }
    }

    fun pause() {
        basePlayer?.pause()
        slots.forEach { it.player?.pause() }
    }

    fun togglePlayPause() {
        if (isPlaying()) pause() else play()
    }

    fun isPlaying(): Boolean = basePlayer?.isPlaying == true

    fun isScrubbing(): Boolean = isScrubbingFlag

    fun seekTo(ms: Long) {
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
        isScrubbingFlag = true
        wasPlayingBeforeScrub = isPlaying()
        pause()
    }

    fun updateScrubPosition(ms: Long) {
        basePlayer?.seekTo(ms.coerceAtLeast(0L))
    }

    fun endScrubbing(finalMs: Long) {
        isScrubbingFlag = false
        seekTo(finalMs)
        if (wasPlayingBeforeScrub) play()
    }

    fun setVolume(vol: Float) {
        desiredVolume = vol.coerceIn(0f, 1f)
        basePlayer?.volume = desiredVolume
    }

    fun setPlaybackSpeed(speed: Float) {
        desiredSpeed = speed.coerceIn(0.5f, 4.0f)
        basePlayer?.playbackParameters = PlaybackParameters(desiredSpeed)
        slots.forEach { slot ->
            slot.appliedSpeed = desiredSpeed
            slot.player?.playbackParameters = PlaybackParameters(desiredSpeed)
        }
    }

    fun getCurrentPositionMs(): Long = basePlayer?.currentPosition?.coerceAtLeast(0L) ?: 0L
    fun getDurationMs(): Long = basePlayer?.duration?.takeIf { it > 0L } ?: ((manifest?.durationSec ?: 0f) * 1000f).toLong()
    fun getBufferedPositionMs(): Long = basePlayer?.bufferedPosition?.coerceAtLeast(0L) ?: 0L

    fun stop() {
        stopInternal(keepPlayers = true)
    }

    fun release() {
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
            slot.entity?.enabled = false
            slot.player?.stop()
            slot.player?.clearMediaItems()
        }

        if (!keepPlayers) {
            basePlayer?.release()
            basePlayer = null
            baseSurface?.release()
            baseSurface = null
            baseSrt = null

            slots.forEach { slot ->
                slot.player?.release()
                slot.player = null
                slot.surface?.release()
                slot.surface = null
                slot.srt = null
            }
            meshCache.clear()
        }

        _diagnosticsFlow.value = TiledDiagnosticsState(active = false)
    }

    private val basePlayerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (manifest == null) return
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
        const val MAX_TILE_SLOTS = 4
        private const val SYNC_TICK_MS = 100L
        private const val SOFT_SYNC_THRESHOLD_MS = 28L
        private const val HARD_RESYNC_THRESHOLD_MS = 140L
        private const val SWITCH_LEAD_MS = 70L
        private const val RESYNC_LEAD_MS = 40L

        private fun resolveDimensionMode(layout: StereoLayout, force2D: Boolean): VideoDimensionMode = when {
            force2D -> VideoDimensionMode.MONO
            layout == StereoLayout.SBS_LR || layout == StereoLayout.SBS_RL -> VideoDimensionMode.SIDE_BY_SIDE
            layout == StereoLayout.TB_LR || layout == StereoLayout.TB_RL -> VideoDimensionMode.TOP_AND_DOWN
            layout == StereoLayout.MV_HEVC -> VideoDimensionMode.MULTIPLE_VIEW
            else -> VideoDimensionMode.MONO
        }
    }
}
