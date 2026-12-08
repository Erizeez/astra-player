package com.astra.player.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import com.astra.player.vfs.RandomAccessMediaStream
import java.util.concurrent.atomic.AtomicInteger
import com.astra.player.model.AudioTrackInfo
import com.astra.player.model.StereoLayout
import com.astra.player.model.SubtitleSourceType
import com.astra.player.model.SubtitleTrackInfo
import com.astra.player.model.VrFormatSpec
import com.astra.player.subtitle.SubtitleParser
import com.astra.player.vfs.LocalVfsHttpProxy
import com.astra.player.vfs.SharedStreamHolder
import com.astra.player.vfs.VfsDataSource
import com.astra.player.vfs.VfsRegistry
import com.astra.player.vr.ProjectionMeshFactory
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.VideoComponent
import com.pico.spatial.core.ecs.VideoPlayerComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.SurfaceRenderTexture
import com.pico.spatial.core.ecs.resource.VideoMaterial
import com.pico.spatial.core.ecs.video.CypressMediaPlayer
import com.pico.spatial.core.ecs.video.CypressMediaPlayerCallback
import com.pico.spatial.core.ecs.video.CypressMediaPlayerErrorCode
import com.pico.spatial.core.ecs.video.DisplayMode
import com.pico.spatial.core.ecs.video.VideoDimensionMode
import com.pico.spatial.core.math.Color4

enum class EnginePlaybackState {
    IDLE,
    PREPARING,
    BUFFERING,
    READY,
    PLAYING,
    PAUSED,
    ENDED,
    ERROR,
}

/**
 * Core Media3 ExoPlayer + PICO Spatial SDK `SurfaceRenderTexture` / `VideoComponent` engine.
 *
 * Designed for 20GB+ 4K/8K LAN playback:
 * - Hard 80 MB Media3 buffer ceiling (`prioritizeTimeOverSizeThresholds = false`) prevents OOM on
 *   100+ Mbps VR streams.
 * - Enables optional Media3 FFmpeg extension audio renderers (`EXTENSION_RENDERER_MODE_ON`) when
 *   an extension AAR is provided at build time, while keeping MediaCodec hardware video decoding.
 * - Binds a single global `SurfaceRenderTexture` that can be attached seamlessly to either the
 *   planar panel entity or the immersive 180°/360°/Fisheye dome entity.
 */
@OptIn(UnstableApi::class)
class AstraPlayerEngine(
    context: Context,
    private val vfsRegistry: VfsRegistry,
    private val onStateChanged: (EnginePlaybackState, String?) -> Unit,
    private val onVideoFormatReady: (width: Int, height: Int, pixelRatio: Float, stereoMode: Int) -> Unit,
    private val onTracksUpdated: (audio: List<AudioTrackInfo>, embeddedSubs: List<SubtitleTrackInfo>) -> Unit,
    private val onEmbeddedCueText: (String?) -> Unit,
    private val onFirstFrameRendered: () -> Unit = {},
    private val onMvHevcTrackDetected: () -> Unit = {},
) {
    private enum class ActiveBackend {
        EXO_PLAYER,
        CYPRESS_MV_HEVC,
    }

    private val appContext = context.applicationContext
    private val streamHolder = SharedStreamHolder()
    private val localHttpProxy = LocalVfsHttpProxy(vfsRegistry, streamHolder)
    private var trackSelector: DefaultTrackSelector? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scrubCoalescer = ScrubSeekCoalescer(minStepMs = 60L)
    private val spatialAudioBridge = SpatialAudioBridge(appContext)

    @Volatile
    private var activeBackend: ActiveBackend = ActiveBackend.EXO_PLAYER
    private var activeUriString: String? = null
    private var activeTitleHint: String? = null
    private var exoPlayer: ExoPlayer? = null
    private var surfaceRenderTexture: SurfaceRenderTexture? = null
    private var boundSurface: Surface? = null
    private var boundSurfaceHolder: SurfaceRenderHolder? = null

    @Volatile
    private var stereoDisparity: Float = 0f
    @Volatile
    private var videoEnhanceEnabled: Boolean = false
    @Volatile
    private var videoEnhanceParams = VideoEnhanceRuntimeParams()
    private val sharpenGlEffect = VideoSharpenGlEffect { videoEnhanceParams }

    // Native PICO OS 6 CypressMediaPlayer backend used exclusively for double-buffer MV-HEVC
    private var cypressPlayer: CypressMediaPlayer? = null
    private var cypressPrepared: Boolean = false
    private var cypressNeedsPrepare: Boolean = false
    private var cypressPendingStartPosMs: Long = 0L
    private var cypressFallbackAttempted: Boolean = false
    private var desiredVolume: Float = 0.85f
    private var desiredSpeed: Float = 1.0f

    private var wasPlayingBeforeScrub: Boolean = false
    private var savedVolumeBeforeScrub: Float = 0.85f
    @Volatile
    private var preScrubPositionMs: Long = -1L
    @Volatile
    private var scrubBeginElapsedMs: Long = 0L
    private val scrubSeekGeneration = AtomicInteger(0)
    private val settledGeneration = AtomicInteger(0)
    private var scrubWatchdogRunnable: Runnable? = null
    private var scrubPostReadyFallbackRunnable: Runnable? = null

    private var lastVideoWidth: Int = 1920
    private var lastVideoHeight: Int = 1080
    private var lastPixelRatio: Float = 1f
    private var lastMedia3StereoMode: Int = C.STEREO_MODE_MONO

    private var activeMesh: MeshResource? = null
    private var activeMaterial: VideoMaterial? = null
    private var activeVideoComponent: VideoComponent? = null
    private var activeCypressComponent: VideoPlayerComponent? = null
    private var lastBoundSignature: String? = null
    private var lastBoundEntity: Entity? = null

    fun ensureInitialized() {
        if (exoPlayer != null) return

        val renderersFactory = object : DefaultRenderersFactory(appContext) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioTrackProvider(spatialAudioBridge.createAudioTrackProvider())
                .build()
        }
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)
            .forceEnableMediaCodecAsynchronousQueueing()

        val loadControl = DefaultLoadControl.Builder()
            .setAllocator(DefaultAllocator(true, 64 * 1024))
            .setBufferDurationsMs(
                /* minBufferMs = */ 12_000,
                /* maxBufferMs = */ 45_000,
                /* bufferForPlaybackMs = */ 150,
                /* bufferForPlaybackAfterRebufferMs = */ 500,
            )
            .setTargetBufferBytes(80 * 1024 * 1024) // 80 MB hard cap (safe for 20GB+ 8K streams)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        val dataSourceFactory = VfsDataSource.Factory(vfsRegistry, streamHolder, appContext)
        val mediaSourceFactory = DefaultMediaSourceFactory(appContext)
            .setDataSourceFactory(dataSourceFactory)

        val selector = DefaultTrackSelector(appContext)
        trackSelector = selector
        val player = ExoPlayer.Builder(appContext, renderersFactory)
            .setTrackSelector(selector)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()

        player.addListener(playerListener)
        player.setVideoFrameMetadataListener(videoFrameMetadataListener)
        if (videoEnhanceEnabled) {
            player.setVideoEffects(listOf(sharpenGlEffect))
        }
        exoPlayer = player

        ensureSurfaceCreated()
        attachVideoOutputToPlayer(player)
    }

    private fun ensureSurfaceCreated() {
        val existingSrt = surfaceRenderTexture
        val existingSurface = boundSurface
        if (existingSrt != null && existingSrt.valid && existingSurface != null && existingSurface.isValid) {
            if (boundSurfaceHolder == null) {
                boundSurfaceHolder = SurfaceRenderHolder(
                    surface = existingSurface,
                    initialWidth = lastVideoWidth.coerceAtLeast(1920),
                    initialHeight = lastVideoHeight.coerceAtLeast(1080),
                )
            }
            return
        }
        val srt = SurfaceRenderTexture().apply { toGlobal() }
        if (srt.valid) {
            val surf = srt.acquireSurface()
            surfaceRenderTexture = srt
            boundSurface = surf
            boundSurfaceHolder = surf?.let {
                SurfaceRenderHolder(
                    surface = it,
                    initialWidth = lastVideoWidth.coerceAtLeast(1920),
                    initialHeight = lastVideoHeight.coerceAtLeast(1080),
                )
            }
            exoPlayer?.let { attachVideoOutputToPlayer(it) }
        } else {
            Log.e(TAG, "SurfaceRenderTexture creation returned invalid handle")
        }
    }

    private fun attachVideoOutputToPlayer(player: ExoPlayer) {
        val holder = boundSurfaceHolder
        if (holder != null) {
            // Use SurfaceHolder instead of raw setVideoSurface(Surface) so ExoPlayer sends a
            // positive SurfaceInfo(width, height) rather than Size.UNKNOWN (-1, -1); Media3's
            // VideoFrameProcessor/FinalShaderProgramWrapper otherwise drops every GL-effect frame.
            player.setVideoSurfaceHolder(holder)
        } else {
            boundSurface?.let { player.setVideoSurface(it) }
        }
    }

    /**
     * Immediately removes any video rendering components from [entity] and hides it so no stale
     * hemisphere or screen can ever linger when switching or closing stages.
     */
    fun detachVideoFromEntity(entity: Entity?) {
        if (entity == null) return
        runCatching { entity.components.remove(VideoComponent::class.java) }
        runCatching { entity.components.remove(VideoPlayerComponent::class.java) }
        runCatching { entity.enabled = false }
        if (lastBoundEntity === entity) {
            lastBoundEntity = null
            lastBoundSignature = null
            activeVideoComponent = null
            activeCypressComponent = null
            spatialAudioBridge.setActiveEntity(null)
        }
    }

    /** Detaches whichever ECS entity currently owns video rendering. */
    fun detachActiveVideoEntity() {
        detachVideoFromEntity(lastBoundEntity)
    }

    /**
     * Attaches (or rebuilds) a [VideoComponent] onto [entity] with the requested [spec] geometry
     * and stereoscopic material mode, sharing the live decoded [SurfaceRenderTexture].
     * Enforces single-entity ownership: any previously bound entity is detached first so two
     * video domes can never coexist on screen.
     */
    fun attachVideoToEntity(
        entity: Entity,
        spec: VrFormatSpec,
        screenWidthMeters: Float = 1.4f,
        domeRadiusMeters: Float = 18f,
    ) {
        val prevEntity = lastBoundEntity
        if (prevEntity != null && prevEntity !== entity) {
            detachVideoFromEntity(prevEntity)
        }

        val useCypress = activeBackend == ActiveBackend.CYPRESS_MV_HEVC && cypressPlayer?.valid == true
        if (!useCypress) {
            ensureInitialized()
            ensureSurfaceCreated()
        }

        val bindSig = "$activeBackend|${spec.projection}|${spec.stereoLayout}|${spec.aspectMode}|${spec.force2D}|" +
            "$lastVideoWidth|$lastVideoHeight|$lastPixelRatio|$screenWidthMeters|$domeRadiusMeters"
        if (lastBoundEntity === entity && lastBoundSignature == bindSig && activeMesh != null) {
            runCatching { entity.enabled = true }
            spatialAudioBridge.setActiveEntity(entity)
            return
        }

        val displayAspect = ProjectionMeshFactory.computeDisplayAspect(
            videoWidth = lastVideoWidth,
            videoHeight = lastVideoHeight,
            pixelAspectRatio = lastPixelRatio,
            spec = spec,
        )

        val mesh = ProjectionMeshFactory.createMesh(
            projection = spec.projection,
            displayAspect = displayAspect,
            screenWidthMeters = screenWidthMeters,
            domeRadiusMeters = domeRadiusMeters,
        )

        val dimensionMode = when {
            useCypress -> VideoDimensionMode.MULTIPLE_VIEW
            spec.force2D -> VideoDimensionMode.MONO
            spec.stereoLayout == StereoLayout.MV_HEVC -> VideoDimensionMode.MULTIPLE_VIEW
            spec.stereoLayout == StereoLayout.SBS_LR || spec.stereoLayout == StereoLayout.SBS_RL ->
                VideoDimensionMode.SIDE_BY_SIDE
            spec.stereoLayout == StereoLayout.TB_LR || spec.stereoLayout == StereoLayout.TB_RL ->
                VideoDimensionMode.TOP_AND_DOWN
            else -> VideoDimensionMode.MONO
        }

        // Use NONE culling on procedural meshes to guarantee visibility regardless of viewer orientation
        val culling = if (spec.projection.isImmersive) MaterialCullingMode.NONE else MaterialCullingMode.BACK

        if (useCypress) {
            val cp = cypressPlayer ?: return
            runCatching { entity.components.remove(VideoComponent::class.java) }
            val material = VideoMaterial(
                BlendingMode.OPAQUE,
                dimensionMode,
                culling,
                Color4.BLACK,
            )
            val component = VideoPlayerComponent(cp, mesh, material)
            component.setDisplayMode(if (spec.force2D) DisplayMode.MONO else DisplayMode.STEREO)
            if (!spec.force2D) {
                component.setStereoDisparity(stereoDisparity.coerceIn(-40f, 40f))
            }
            entity.components.set(component)
            runCatching { entity.enabled = true }
            activeMesh = mesh
            activeMaterial = material
            activeCypressComponent = component
            activeVideoComponent = null
            lastBoundEntity = entity
            lastBoundSignature = bindSig
            spatialAudioBridge.setActiveEntity(entity)
            if (cypressNeedsPrepare && cp.valid) {
                cypressNeedsPrepare = false
                runCatching { cp.prepareAsync() }
            }
            return
        }

        val srt = surfaceRenderTexture ?: return
        if (!srt.valid) return
        runCatching { entity.components.remove(VideoPlayerComponent::class.java) }

        val material = VideoMaterial(
            BlendingMode.OPAQUE,
            dimensionMode,
            culling,
            Color4.BLACK,
        ).apply {
            bindSurfaceRenderTexture(srt)
        }

        val component = VideoComponent(mesh, material)
        if (spec.stereoLayout.isStereo) {
            component.setDisplayMode(if (spec.force2D) DisplayMode.MONO else DisplayMode.STEREO)
            if (!spec.force2D) {
                component.setStereoDisparity(stereoDisparity.coerceIn(-40f, 40f))
            }
        }
        entity.components.set(component)
        runCatching { entity.enabled = true }
        activeMesh = mesh
        activeMaterial = material
        activeVideoComponent = component
        activeCypressComponent = null
        lastBoundEntity = entity
        lastBoundSignature = bindSig
        spatialAudioBridge.setActiveEntity(entity)
    }

    fun setStereoDisparity(disparity: Float) {
        val clamped = disparity.coerceIn(-40f, 40f)
        stereoDisparity = clamped
        activeVideoComponent?.let { runCatching { it.setStereoDisparity(clamped) } }
        activeCypressComponent?.let { runCatching { it.setStereoDisparity(clamped) } }
    }

    fun setSpatialAudioMode(mode: AstraSpatialAudioMode): ResolvedSpatialAudioConfig {
        val needsReload = spatialAudioBridge.setMode(mode)
        if (needsReload && activeBackend == ActiveBackend.EXO_PLAYER) {
            val uri = activeUriString
            val player = exoPlayer
            if (uri != null && player != null && player.playbackState != Player.STATE_IDLE) {
                val pos = player.currentPosition.coerceAtLeast(0L)
                val playWhenReady = player.playWhenReady
                openExoMediaInternal(uri, pos)
                player.playWhenReady = playWhenReady
            }
        }
        return spatialAudioBridge.currentResolvedConfig()
    }

    fun getSpatialAudioResolvedConfig(): ResolvedSpatialAudioConfig =
        spatialAudioBridge.currentResolvedConfig()

    fun setVideoEnhanceConfig(enabled: Boolean, strength: Float, stereoLayout: StereoLayout) {
        videoEnhanceParams = videoEnhanceParams.copy(
            sharpenStrength = strength.coerceIn(0f, 1f),
            eyeBounds = SharpenEyeBounds.fromStereoLayout(stereoLayout),
        )
        if (videoEnhanceEnabled == enabled) return
        videoEnhanceEnabled = enabled
        val player = exoPlayer ?: return
        val resumeUri = activeUriString
        val wasActive = activeBackend == ActiveBackend.EXO_PLAYER &&
            resumeUri != null &&
            player.playbackState != Player.STATE_IDLE
        val pos = if (wasActive) player.currentPosition.coerceAtLeast(0L) else 0L
        val playWhenReady = player.playWhenReady

        // Re-create ExoPlayer on every GL-effect toggle so MediaCodecVideoRenderer starts with a
        // fresh VideoSink state (zero-copy passthrough when disabled; VideoFrameProcessor with
        // positive SurfaceRenderHolder dimensions BEFORE prepare() when enabled).
        runCatching {
            player.clearVideoFrameMetadataListener(videoFrameMetadataListener)
            player.removeListener(playerListener)
            boundSurfaceHolder?.let { player.clearVideoSurfaceHolder(it) } ?: player.setVideoSurface(null)
            player.release()
        }
        exoPlayer = null
        trackSelector = null
        ensureInitialized()
        if (wasActive && resumeUri != null) {
            openMedia(resumeUri, startPositionMs = pos, titleHint = activeTitleHint)
            exoPlayer?.playWhenReady = playWhenReady
        }
    }

    fun updateEnhanceStereoLayout(stereoLayout: StereoLayout) {
        videoEnhanceParams = videoEnhanceParams.copy(
            eyeBounds = SharpenEyeBounds.fromStereoLayout(stereoLayout),
        )
    }

    fun getActiveStreamIfMatching(uri: String): RandomAccessMediaStream? =
        streamHolder.getActiveStreamIfMatching(uri)

    fun isUsingMvHevcBackend(): Boolean = activeBackend == ActiveBackend.CYPRESS_MV_HEVC

    fun openMedia(
        uriString: String,
        startPositionMs: Long = 0L,
        preferMvHevc: Boolean = false,
        titleHint: String? = null,
    ) {
        val resolvedTitleHint = titleHint ?: uriString
        activeUriString = uriString
        activeTitleHint = resolvedTitleHint
        cypressFallbackAttempted = false
        spatialAudioBridge.updateMediaContext(channelCount = 2, titleOrUri = resolvedTitleHint)
        cancelScrubbingState()
        onEmbeddedCueText(null)
        if (preferMvHevc) {
            openCypressMvHevcInternal(uriString, startPositionMs)
        } else {
            openExoMediaInternal(uriString, startPositionMs)
        }
    }

    /**
     * Switches between native PICO MV-HEVC (`CypressMediaPlayer` double-buffer) and Media3
     * `ExoPlayer` seamlessly at the current playback position when MV-HEVC is detected or toggled.
     */
    fun switchBackendIfNeeded(wantMvHevc: Boolean): Boolean {
        val uri = activeUriString ?: return false
        val currentlyMvHevc = activeBackend == ActiveBackend.CYPRESS_MV_HEVC
        if (wantMvHevc == currentlyMvHevc) return false
        if (wantMvHevc && cypressFallbackAttempted) return false
        val currentPos = getCurrentPositionMs()
        cancelScrubbingState()
        lastBoundSignature = null
        if (wantMvHevc) {
            openCypressMvHevcInternal(uri, currentPos)
        } else {
            openExoMediaInternal(uri, currentPos)
        }
        return true
    }

    private fun openExoMediaInternal(uriString: String, startPositionMs: Long) {
        stopCypressQuietly()
        activeBackend = ActiveBackend.EXO_PLAYER
        lastBoundSignature = null
        ensureInitialized()
        val player = exoPlayer ?: return
        streamHolder.releaseAllAsync()
        onStateChanged(EnginePlaybackState.PREPARING, null)

        val item = MediaItem.Builder()
            .setUri(Uri.parse(uriString))
            .build()
        player.setSeekParameters(SeekParameters.DEFAULT)
        player.setMediaItem(item, startPositionMs.coerceAtLeast(0L))
        player.prepare()
        player.playWhenReady = true
    }

    private fun openCypressMvHevcInternal(uriString: String, startPositionMs: Long) {
        runCatching {
            exoPlayer?.stop()
            exoPlayer?.clearMediaItems()
        }
        activeBackend = ActiveBackend.CYPRESS_MV_HEVC
        lastBoundSignature = null
        cypressPrepared = false
        cypressPendingStartPosMs = startPositionMs.coerceAtLeast(0L)
        onStateChanged(EnginePlaybackState.PREPARING, null)

        val dataSource = resolveCypressDataSource(uriString)
        if (dataSource == null) {
            Log.w(TAG, "Cannot resolve Cypress data source for $uriString; falling back to ExoPlayer")
            cypressFallbackAttempted = true
            openExoMediaInternal(uriString, startPositionMs)
            return
        }

        val cp = ensureCypressPlayer()
        if (cp == null || !cp.valid) {
            Log.w(TAG, "CypressMediaPlayer unavailable; falling back to ExoPlayer")
            cypressFallbackAttempted = true
            openExoMediaInternal(uriString, startPositionMs)
            return
        }

        val configured = runCatching {
            cp.reset()
            cp.setDataSource(dataSource)
        }.getOrDefault(false)
        if (!configured) {
            Log.w(TAG, "CypressMediaPlayer.setDataSource failed for $dataSource; falling back to ExoPlayer")
            cypressFallbackAttempted = true
            openExoMediaInternal(uriString, startPositionMs)
            return
        }

        cypressNeedsPrepare = true
        Log.i(TAG, "MV-HEVC CypressMediaPlayer configured (source=${if (dataSource.startsWith("http://127.0.0.1")) "loopback-proxy" else "local"})")
    }

    private fun resolveCypressDataSource(uriString: String): String? {
        if (uriString.startsWith("file://", ignoreCase = true)) {
            return Uri.parse(uriString).path
        }
        return runCatching { localHttpProxy.registerUri(uriString) }.getOrNull()
    }

    private fun ensureCypressPlayer(): CypressMediaPlayer? {
        cypressPlayer?.let { if (it.valid) return it }
        return runCatching {
            CypressMediaPlayer().also { cp ->
                if (cp.valid) {
                    cp.registerCypressMediaPlayerCallback(cypressCallback)
                    cypressPlayer = cp
                }
            }
        }.getOrNull()
    }

    private fun stopCypressQuietly() {
        cypressPrepared = false
        cypressNeedsPrepare = false
        cypressPlayer?.let { cp ->
            if (cp.valid) {
                runCatching { cp.stop() }
                runCatching { cp.reset() }
            }
        }
    }

    fun play() {
        if (activeBackend == ActiveBackend.CYPRESS_MV_HEVC) {
            cypressPlayer?.takeIf { it.valid }?.let { cp ->
                if (cypressPrepared) {
                    runCatching { if (!cp.resume()) cp.play() }
                }
            }
            return
        }
        exoPlayer?.play()
    }

    fun pause() {
        if (activeBackend == ActiveBackend.CYPRESS_MV_HEVC) {
            cypressPlayer?.takeIf { it.valid && cypressPrepared }?.let { runCatching { it.pause() } }
            return
        }
        exoPlayer?.pause()
    }

    fun togglePlayPause() {
        if (activeBackend == ActiveBackend.CYPRESS_MV_HEVC) {
            val cp = cypressPlayer?.takeIf { it.valid && cypressPrepared } ?: return
            if (runCatching { cp.isPlaying() }.getOrDefault(false)) {
                runCatching { cp.pause() }
            } else {
                runCatching { if (!cp.resume()) cp.play() }
            }
            return
        }
        val player = exoPlayer ?: return
        if (player.isPlaying) player.pause() else player.play()
    }

    fun seekTo(positionMs: Long) {
        if (activeBackend == ActiveBackend.CYPRESS_MV_HEVC) {
            val cp = cypressPlayer?.takeIf { it.valid && cypressPrepared } ?: return
            val dur = getDurationMs()
            val clamped = if (dur > 0L) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
            runCatching { cp.seekTo(clamped) }
            return
        }
        val player = exoPlayer ?: return
        val dur = player.duration
        val clamped = if (dur > 0L) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
        player.setSeekParameters(SeekParameters.DEFAULT)
        player.seekTo(clamped)
    }

    /**
     * Enters Scrubbing Mode: pauses active playback + mutes audio + switches to CLOSEST_SYNC
     * keyframe seeking + halts network read-ahead prefetch so each seek renders a single I-frame
     * to the Surface immediately without waiting for bufferForPlaybackMs or audio sync.
     */
    fun beginScrubbing() {
        if (scrubCoalescer.isScrubbing) return
        if (activeBackend == ActiveBackend.CYPRESS_MV_HEVC) {
            val cp = cypressPlayer?.takeIf { it.valid && cypressPrepared } ?: return
            wasPlayingBeforeScrub = runCatching { cp.isPlaying() }.getOrDefault(false)
            savedVolumeBeforeScrub = desiredVolume
            preScrubPositionMs = getCurrentPositionMs()
            scrubBeginElapsedMs = android.os.SystemClock.elapsedRealtime()
            scrubCoalescer.begin()
            streamHolder.setScrubbingMode(true)
            runCatching { cp.setVolume(0f) }
            if (wasPlayingBeforeScrub) runCatching { cp.pause() }
            return
        }
        val player = exoPlayer ?: return
        wasPlayingBeforeScrub = player.playWhenReady
        savedVolumeBeforeScrub = player.volume
        preScrubPositionMs = player.currentPosition.coerceAtLeast(0L)
        scrubBeginElapsedMs = android.os.SystemClock.elapsedRealtime()
        scrubCoalescer.begin()
        streamHolder.setScrubbingMode(true)
        player.volume = 0f
        player.playWhenReady = false
        player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
    }

    /**
     * Feeds live drag positions into the completion-driven coalescer so frames update rapidly
     * like fast-forwarding without ever flushing an in-flight decode prematurely.
     */
    fun updateScrubPosition(positionMs: Long) {
        if (!scrubCoalescer.isScrubbing) {
            beginScrubbing()
        }
        val dur = getDurationMs()
        val clamped = if (dur > 0L) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
        val dispatchTarget = scrubCoalescer.request(clamped)
        if (dispatchTarget != null) {
            dispatchScrubSeek(dispatchTarget)
        }
    }

    /**
     * Exits Scrubbing Mode, restores normal read-ahead & audio, and performs one accurate seek
     * to [finalPositionMs] before restoring the prior play/pause state.
     */
    fun endScrubbing(finalPositionMs: Long) {
        val resumePlay = wasPlayingBeforeScrub
        val restoreVol = savedVolumeBeforeScrub
        val wasInScrub = scrubCoalescer.isScrubbing
        cancelScrubbingState()

        if (activeBackend == ActiveBackend.CYPRESS_MV_HEVC) {
            val cp = cypressPlayer?.takeIf { it.valid && cypressPrepared } ?: return
            val dur = getDurationMs()
            val clamped = if (dur > 0L) finalPositionMs.coerceIn(0L, dur) else finalPositionMs.coerceAtLeast(0L)
            if (wasInScrub) {
                runCatching { cp.setVolume(restoreVol) }
            }
            runCatching { cp.seekTo(clamped) }
            if (wasInScrub) {
                if (resumePlay) {
                    runCatching { if (!cp.resume()) cp.play() }
                    onStateChanged(EnginePlaybackState.PLAYING, null)
                } else {
                    onStateChanged(EnginePlaybackState.PAUSED, null)
                }
            }
            return
        }

        val player = exoPlayer ?: return
        val dur = player.duration
        val clamped = if (dur > 0L) finalPositionMs.coerceIn(0L, dur) else finalPositionMs.coerceAtLeast(0L)
        player.setSeekParameters(SeekParameters.DEFAULT)
        if (wasInScrub) {
            player.volume = restoreVol
        }
        player.seekTo(clamped)
        if (wasInScrub) {
            player.playWhenReady = resumePlay
            val mapped = when {
                player.playbackState == Player.STATE_ENDED -> EnginePlaybackState.ENDED
                resumePlay -> EnginePlaybackState.PLAYING
                else -> EnginePlaybackState.PAUSED
            }
            onStateChanged(mapped, null)
        }
    }

    private fun dispatchScrubSeek(targetMs: Long) {
        clearScrubTimers()
        val gen = scrubSeekGeneration.incrementAndGet()
        if (activeBackend == ActiveBackend.CYPRESS_MV_HEVC) {
            cypressPlayer?.takeIf { it.valid && cypressPrepared }?.let { runCatching { it.seekTo(targetMs) } }
        } else {
            exoPlayer?.seekTo(targetMs)
        }
        val watchdog = Runnable { onScrubSeekSettled(gen) }
        scrubWatchdogRunnable = watchdog
        mainHandler.postDelayed(watchdog, SCRUB_WATCHDOG_MS)
    }

    private fun schedulePostReadyFallback() {
        val gen = scrubSeekGeneration.get()
        if (gen == 0 || settledGeneration.get() >= gen) return
        scrubPostReadyFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        val fallback = Runnable { onScrubSeekSettled(gen) }
        scrubPostReadyFallbackRunnable = fallback
        mainHandler.postDelayed(fallback, SCRUB_POST_READY_FALLBACK_MS)
    }

    private fun onScrubSeekSettled(expectedGen: Int) {
        if (!scrubCoalescer.isScrubbing) return
        if (expectedGen != scrubSeekGeneration.get()) return
        if (!settledGeneration.compareAndSet(expectedGen - 1, expectedGen)) {
            if (settledGeneration.get() >= expectedGen) return
            settledGeneration.set(expectedGen)
        }
        clearScrubTimers()
        val next = scrubCoalescer.onSeekSettled()
        if (next != null) {
            dispatchScrubSeek(next)
        }
    }

    private fun clearScrubTimers() {
        scrubWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        scrubWatchdogRunnable = null
        scrubPostReadyFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        scrubPostReadyFallbackRunnable = null
    }

    private fun cancelScrubbingState() {
        clearScrubTimers()
        scrubSeekGeneration.incrementAndGet()
        settledGeneration.set(scrubSeekGeneration.get())
        scrubCoalescer.end()
        streamHolder.setScrubbingMode(false)
    }

    fun isScrubbing(): Boolean = scrubCoalescer.isScrubbing

    fun seekRelative(deltaMs: Long) {
        seekTo(getCurrentPositionMs() + deltaMs)
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 4.0f)
        desiredSpeed = clamped
        if (activeBackend == ActiveBackend.CYPRESS_MV_HEVC) {
            cypressPlayer?.takeIf { it.valid && cypressPrepared }?.let { runCatching { it.setPlaybackSpeed(clamped) } }
        } else {
            exoPlayer?.setPlaybackSpeed(clamped)
        }
    }

    fun setVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        desiredVolume = clamped
        savedVolumeBeforeScrub = clamped
        if (!scrubCoalescer.isScrubbing) {
            if (activeBackend == ActiveBackend.CYPRESS_MV_HEVC) {
                cypressPlayer?.takeIf { it.valid && cypressPrepared }?.let { runCatching { it.setVolume(clamped) } }
            } else {
                exoPlayer?.volume = clamped
            }
        }
    }

    fun getCurrentPositionMs(): Long {
        if (activeBackend == ActiveBackend.CYPRESS_MV_HEVC) {
            val cp = cypressPlayer?.takeIf { it.valid && cypressPrepared } ?: return cypressPendingStartPosMs
            return runCatching { cp.getCurrentPosition() }.getOrDefault(0L).coerceAtLeast(0L)
        }
        return exoPlayer?.currentPosition?.coerceAtLeast(0L) ?: 0L
    }

    fun getDurationMs(): Long {
        if (activeBackend == ActiveBackend.CYPRESS_MV_HEVC) {
            val cp = cypressPlayer?.takeIf { it.valid && cypressPrepared } ?: return 0L
            return runCatching { cp.getDuration() }.getOrDefault(0L).coerceAtLeast(0L)
        }
        val d = exoPlayer?.duration ?: C.TIME_UNSET
        return if (d == C.TIME_UNSET || d < 0L) 0L else d
    }

    fun getBufferedPositionMs(): Long {
        if (activeBackend == ActiveBackend.CYPRESS_MV_HEVC) {
            return getCurrentPositionMs()
        }
        return exoPlayer?.bufferedPosition?.coerceAtLeast(0L) ?: 0L
    }

    fun isPlaying(): Boolean {
        if (activeBackend == ActiveBackend.CYPRESS_MV_HEVC) {
            val cp = cypressPlayer?.takeIf { it.valid && cypressPrepared } ?: return false
            return runCatching { cp.isPlaying() }.getOrDefault(false)
        }
        return exoPlayer?.isPlaying == true
    }

    fun selectAudioTrack(track: AudioTrackInfo) {
        val player = exoPlayer ?: return
        val groups = player.currentTracks.groups
        val group = groups.getOrNull(track.groupIndex) ?: return
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, track.trackIndex))
            .build()
    }

    fun selectEmbeddedSubtitleTrack(track: SubtitleTrackInfo?) {
        val player = exoPlayer ?: return
        if (track == null || track.sourceType != SubtitleSourceType.EMBEDDED_TRACK) {
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
            onEmbeddedCueText(null)
            return
        }
        val group = player.currentTracks.groups.getOrNull(track.embeddedTrackGroupIndex) ?: return
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, track.embeddedTrackIndex))
            .build()
    }

    fun stop() {
        cancelScrubbingState()
        detachActiveVideoEntity()
        stopCypressQuietly()
        exoPlayer?.stop()
        exoPlayer?.clearMediaItems()
        activeUriString = null
        streamHolder.releaseAllAsync()
        onEmbeddedCueText(null)
        onStateChanged(EnginePlaybackState.IDLE, null)
    }

    fun release() {
        cancelScrubbingState()
        cypressPlayer?.let { cp ->
            runCatching { cp.unregisterCypressMediaPlayerCallback() }
            runCatching { cp.close() }
        }
        cypressPlayer = null
        cypressPrepared = false
        cypressNeedsPrepare = false
        runCatching { localHttpProxy.close() }
        runCatching { exoPlayer?.clearVideoFrameMetadataListener(videoFrameMetadataListener) }
        runCatching { exoPlayer?.removeListener(playerListener) }
        runCatching {
            boundSurfaceHolder?.let { exoPlayer?.clearVideoSurfaceHolder(it) }
        }
        runCatching { exoPlayer?.release() }
        exoPlayer = null
        trackSelector = null
        boundSurfaceHolder = null
        boundSurface = null
        surfaceRenderTexture = null
        activeMesh = null
        activeMaterial = null
        activeVideoComponent = null
        activeCypressComponent = null
        lastBoundEntity = null
        lastBoundSignature = null
        activeUriString = null
        spatialAudioBridge.release()
        streamHolder.releaseAllAsync()
    }

    private val cypressCallback = object : CypressMediaPlayerCallback {
        override fun onPrepared() {
            mainHandler.post {
                if (activeBackend != ActiveBackend.CYPRESS_MV_HEVC) return@post
                val cp = cypressPlayer?.takeIf { it.valid } ?: return@post
                cypressPrepared = true
                runCatching { cp.setVolume(desiredVolume) }
                runCatching { cp.setPlaybackSpeed(desiredSpeed) }
                if (cypressPendingStartPosMs > 0L) {
                    runCatching { cp.seekTo(cypressPendingStartPosMs) }
                    cypressPendingStartPosMs = 0L
                }
                val w = runCatching { cp.getVideoWidth() }.getOrDefault(0)
                val h = runCatching { cp.getVideoHeight() }.getOrDefault(0)
                if (w > 0 && h > 0) {
                    lastVideoWidth = w
                    lastVideoHeight = h
                    lastPixelRatio = 1f
                    onVideoFormatReady(w, h, 1f, C.STEREO_MODE_MONO)
                }
                runCatching { cp.play() }
            }
        }

        override fun onStarted() {
            mainHandler.post {
                if (activeBackend != ActiveBackend.CYPRESS_MV_HEVC) return@post
                if (!scrubCoalescer.isScrubbing) {
                    onStateChanged(EnginePlaybackState.PLAYING, null)
                    onFirstFrameRendered()
                }
            }
        }

        override fun onPaused() {
            mainHandler.post {
                if (activeBackend != ActiveBackend.CYPRESS_MV_HEVC) return@post
                if (!scrubCoalescer.isScrubbing) {
                    onStateChanged(EnginePlaybackState.PAUSED, null)
                }
            }
        }

        override fun onStopped() {
            mainHandler.post {
                if (activeBackend != ActiveBackend.CYPRESS_MV_HEVC) return@post
                if (!scrubCoalescer.isScrubbing) {
                    onStateChanged(EnginePlaybackState.IDLE, null)
                }
            }
        }

        override fun onCompleted() {
            mainHandler.post {
                if (activeBackend != ActiveBackend.CYPRESS_MV_HEVC) return@post
                if (!scrubCoalescer.isScrubbing) {
                    onStateChanged(EnginePlaybackState.ENDED, null)
                }
            }
        }

        override fun onSeekToCompleted() {
            mainHandler.post {
                if (activeBackend != ActiveBackend.CYPRESS_MV_HEVC) return@post
                if (scrubCoalescer.isScrubbing) {
                    onScrubSeekSettled(scrubSeekGeneration.get())
                }
            }
        }

        override fun onVideoSizeChanged(width: Int, height: Int) {
            mainHandler.post {
                if (activeBackend != ActiveBackend.CYPRESS_MV_HEVC) return@post
                if (width > 0 && height > 0) {
                    lastVideoWidth = width
                    lastVideoHeight = height
                    lastPixelRatio = 1f
                    onVideoFormatReady(width, height, 1f, C.STEREO_MODE_MONO)
                }
            }
        }

        override fun onError(error: CypressMediaPlayerErrorCode) {
            mainHandler.post {
                if (activeBackend != ActiveBackend.CYPRESS_MV_HEVC) return@post
                Log.w(TAG, "CypressMediaPlayer MV-HEVC error ($error); falling back to ExoPlayer base layer")
                val uri = activeUriString
                if (uri != null && !cypressFallbackAttempted) {
                    cypressFallbackAttempted = true
                    openExoMediaInternal(uri, getCurrentPositionMs())
                } else {
                    onStateChanged(EnginePlaybackState.ERROR, "MV-HEVC 解码错误 ($error)")
                }
            }
        }
    }

    /**
     * Fires on MediaCodecVideoRenderer's thread at the EXACT instant a decoded video frame is
     * released to SurfaceRenderTexture. Driving ScrubSeekCoalescer from this real render callback
     * guarantees every sought keyframe actually paints on screen during continuous slider drags
     * instead of getting flushed mid-decode by STATE_READY or a short fixed timer.
     */
    private val videoFrameMetadataListener = VideoFrameMetadataListener { presentationTimeUs, _, _, _ ->
        if (scrubCoalescer.isScrubbing && scrubCoalescer.isSeekInFlight) {
            val gen = scrubSeekGeneration.get()
            if (gen > 0 && settledGeneration.get() < gen) {
                // Ignore a stale in-flight frame from right before beginScrubbing() so we never
                // prematurely flush the very first scrub seek.
                val frameMs = presentationTimeUs / 1000L
                val prePos = preScrubPositionMs
                val targetMs = scrubCoalescer.lastDispatchedMs
                val justStarted = (android.os.SystemClock.elapsedRealtime() - scrubBeginElapsedMs) < 40L
                val isStalePreScrubFrame = justStarted &&
                    prePos >= 0L &&
                    targetMs >= 0L &&
                    kotlin.math.abs(frameMs - prePos) < 500L &&
                    kotlin.math.abs(targetMs - prePos) > 2_000L
                if (!isStalePreScrubFrame) {
                    mainHandler.postAtFrontOfQueue { onScrubSeekSettled(gen) }
                }
            }
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (scrubCoalescer.isScrubbing) {
                if (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED) {
                    // Do NOT immediately flush MediaCodec on STATE_READY (frame may still be decoding);
                    // schedule a short fallback ONLY for same-keyframe seeks where no new frame renders.
                    schedulePostReadyFallback()
                }
                return
            }
            val playing = exoPlayer?.isPlaying == true
            val mapped = when (playbackState) {
                Player.STATE_IDLE -> EnginePlaybackState.IDLE
                Player.STATE_BUFFERING -> EnginePlaybackState.BUFFERING
                Player.STATE_READY -> if (playing) EnginePlaybackState.PLAYING else EnginePlaybackState.PAUSED
                Player.STATE_ENDED -> EnginePlaybackState.ENDED
                else -> EnginePlaybackState.IDLE
            }
            onStateChanged(mapped, null)
        }

        override fun onRenderedFirstFrame() {
            if (scrubCoalescer.isScrubbing) {
                onScrubSeekSettled(scrubSeekGeneration.get())
            } else {
                onFirstFrameRendered()
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (scrubCoalescer.isScrubbing) return
            val state = exoPlayer?.playbackState ?: return
            if (state == Player.STATE_READY) {
                onStateChanged(if (isPlaying) EnginePlaybackState.PLAYING else EnginePlaybackState.PAUSED, null)
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                lastVideoWidth = videoSize.width
                lastVideoHeight = videoSize.height
                lastPixelRatio = videoSize.pixelWidthHeightRatio
                boundSurfaceHolder?.updateFrameSize(videoSize.width, videoSize.height)
                onVideoFormatReady(lastVideoWidth, lastVideoHeight, lastPixelRatio, lastMedia3StereoMode)
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            val audioList = mutableListOf<AudioTrackInfo>()
            val embeddedSubs = mutableListOf<SubtitleTrackInfo>()

            var foundMvHevcTrack = false
            tracks.groups.forEachIndexed { groupIdx, group ->
                when (group.type) {
                    C.TRACK_TYPE_VIDEO -> {
                        for (i in 0 until group.length) {
                            val fmt = group.getTrackFormat(i)
                            if (fmt.sampleMimeType == MimeTypes.VIDEO_MV_HEVC) {
                                foundMvHevcTrack = true
                            }
                            if (fmt.stereoMode != C.STEREO_MODE_MONO && fmt.stereoMode != -1) {
                                lastMedia3StereoMode = fmt.stereoMode
                            }
                        }
                    }
                    C.TRACK_TYPE_AUDIO -> {
                        for (i in 0 until group.length) {
                            val fmt = group.getTrackFormat(i)
                            val lang = fmt.language?.uppercase()
                            val codec = fmt.sampleMimeType?.substringAfter('/')?.uppercase()
                            val channels = if (fmt.channelCount > 0) "${fmt.channelCount}ch" else ""
                            val labelParts = listOfNotNull(
                                fmt.label?.takeIf { it.isNotBlank() },
                                lang,
                                codec,
                                channels.takeIf { it.isNotBlank() },
                            )
                            audioList += AudioTrackInfo(
                                id = "aud:$groupIdx:$i",
                                label = labelParts.joinToString(" · ").ifBlank { "音轨 ${audioList.size + 1}" },
                                language = fmt.language,
                                codec = codec,
                                channelCount = fmt.channelCount,
                                groupIndex = groupIdx,
                                trackIndex = i,
                                selected = group.isTrackSelected(i),
                            )
                        }
                    }
                    C.TRACK_TYPE_TEXT -> {
                        for (i in 0 until group.length) {
                            val fmt = group.getTrackFormat(i)
                            val mime = fmt.sampleMimeType.orEmpty()
                            val formatTag = when {
                                mime.contains("ssa", true) || mime.contains("ass", true) -> "ASS"
                                mime.contains("subrip", true) -> "SRT"
                                mime.contains("vtt", true) -> "VTT"
                                mime.contains("pgs", true) -> "PGS"
                                else -> mime.substringAfter('/').uppercase().ifBlank { "TEXT" }
                            }
                            val titleParts = listOfNotNull(
                                fmt.label?.takeIf { it.isNotBlank() },
                                fmt.language?.uppercase(),
                                formatTag,
                            )
                            embeddedSubs += SubtitleTrackInfo(
                                id = "emb:$groupIdx:$i",
                                title = "[内封] ${titleParts.joinToString(" · ").ifBlank { "字幕 ${embeddedSubs.size + 1}" }}",
                                language = fmt.language,
                                format = formatTag,
                                sourceType = SubtitleSourceType.EMBEDDED_TRACK,
                                embeddedTrackGroupIndex = groupIdx,
                                embeddedTrackIndex = i,
                            )
                        }
                    }
                }
            }

            val selectedAudio = audioList.firstOrNull { it.selected } ?: audioList.firstOrNull()
            if (selectedAudio != null) {
                spatialAudioBridge.updateMediaContext(
                    channelCount = selectedAudio.channelCount.coerceAtLeast(1),
                    titleOrUri = activeTitleHint ?: activeUriString.orEmpty(),
                )
            }
            onTracksUpdated(audioList, embeddedSubs)
            if (foundMvHevcTrack && activeBackend == ActiveBackend.EXO_PLAYER && !cypressFallbackAttempted) {
                onMvHevcTrackDetected()
            } else if (lastVideoWidth > 0 && lastVideoHeight > 0) {
                onVideoFormatReady(lastVideoWidth, lastVideoHeight, lastPixelRatio, lastMedia3StereoMode)
            }
        }

        override fun onCues(cueGroup: CueGroup) {
            val text = cueGroup.cues
                .mapNotNull { cue ->
                    cue.text?.toString()?.let { SubtitleParser.cleanAssText(it) }?.takeIf { it.isNotEmpty() }
                }
                .distinct()
                .joinToString("\n")
                .takeIf { it.isNotEmpty() }
            onEmbeddedCueText(text)
        }

        override fun onPlayerError(error: PlaybackException) {
            val detail = error.cause?.message ?: error.message ?: error.errorCodeName
            Log.e(TAG, "ExoPlayer error (${error.errorCodeName}): $detail", error)
            onStateChanged(EnginePlaybackState.ERROR, "${error.errorCodeName}: $detail")
        }
    }

    /**
     * Lightweight [SurfaceHolder] adapter over PICO's off-screen [SurfaceRenderTexture] Surface.
     * Exposes explicit positive frame bounds so Media3 [androidx.media3.effect.FinalShaderProgramWrapper]
     * receives a valid `SurfaceInfo(width, height)` when video effects are enabled, rather than
     * `Size.UNKNOWN (-1, -1)` from `ExoPlayer.setVideoSurface`.
     */
    private class SurfaceRenderHolder(
        private val surface: Surface,
        initialWidth: Int,
        initialHeight: Int,
    ) : SurfaceHolder {
        private val callbacks = java.util.concurrent.CopyOnWriteArrayList<SurfaceHolder.Callback>()
        private val frame = Rect(0, 0, initialWidth.coerceAtLeast(1), initialHeight.coerceAtLeast(1))

        fun updateFrameSize(width: Int, height: Int) {
            val w = width.coerceAtLeast(1)
            val h = height.coerceAtLeast(1)
            synchronized(frame) {
                if (frame.width() == w && frame.height() == h) return
                frame.set(0, 0, w, h)
            }
            for (cb in callbacks) {
                cb.surfaceChanged(this, PixelFormat.RGBA_8888, w, h)
            }
        }

        override fun addCallback(callback: SurfaceHolder.Callback) {
            callbacks.addIfAbsent(callback)
        }

        override fun removeCallback(callback: SurfaceHolder.Callback) {
            callbacks.remove(callback)
        }

        override fun isCreating(): Boolean = false

        @Deprecated("Deprecated in Java")
        override fun setType(type: Int) {}

        override fun setFixedSize(width: Int, height: Int) {
            updateFrameSize(width, height)
        }

        override fun setSizeFromLayout() {}

        override fun setFormat(format: Int) {}

        override fun setKeepScreenOn(screenOn: Boolean) {}

        override fun lockCanvas(): Canvas? = null

        override fun lockCanvas(dirty: Rect?): Canvas? = null

        override fun unlockCanvasAndPost(canvas: Canvas?) {}

        override fun getSurfaceFrame(): Rect = synchronized(frame) { Rect(frame) }

        override fun getSurface(): Surface = surface
    }

    companion object {
        private const val TAG = "AstraPlayerEngine"
        private const val SCRUB_POST_READY_FALLBACK_MS = 180L
        private const val SCRUB_WATCHDOG_MS = 750L
    }
}
