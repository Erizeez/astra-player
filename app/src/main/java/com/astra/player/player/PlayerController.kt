package com.astra.player.player

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.astra.player.data.AstraDatabase
import com.astra.player.data.CredentialStatus
import com.astra.player.data.ServerConfigStore
import com.astra.player.data.VaultSecurityStore
import com.astra.player.model.AudioTrackInfo
import com.astra.player.model.DetectionSource
import com.astra.player.model.FavoriteDirItem
import com.astra.player.model.FileSortField
import com.astra.player.model.FileSortSpec
import com.astra.player.model.FileSorter
import com.astra.player.model.FrequentDirItem
import com.astra.player.model.LibraryViewMode
import com.astra.player.model.ListThumbnailStyle
import com.astra.player.model.NasServerConfig
import com.astra.player.model.PlaybackHistoryItem
import com.astra.player.model.SortDirection
import com.astra.player.model.SourceProtocol
import com.astra.player.model.SubtitleRenderConfig
import com.astra.player.model.SubtitleSourceType
import com.astra.player.model.SubtitleTrackInfo
import com.astra.player.model.VaultLockPolicy
import com.astra.player.model.VirtualFile
import com.astra.player.model.VrFormatDecision
import com.astra.player.model.VrFormatSpec
import com.astra.player.platform.StoragePermissions
import com.astra.player.preview.LoadedHdCover
import com.astra.player.preview.LoadedPreviewStrip
import com.astra.player.preview.PreviewCacheStore
import com.astra.player.preview.PreviewQueueSummary
import com.astra.player.preview.VideoPreviewManager
import com.astra.player.subtitle.SubtitleManager
import com.astra.astv.core.AstvContract
import com.astra.astv.core.AstvPlaybackResult
import com.astra.player.astv.AstvFileHeader
import com.astra.player.vfs.LocalVfsHttpProxy
import com.astra.player.vfs.SharedStreamHolder
import com.astra.player.xrbridge.AstvXrHandoffController
import com.astra.player.tiled.TiledDiagnosticsState
import com.astra.player.tiled.TiledManifest
import com.astra.player.tiled.TiledVideoEngine
import com.astra.player.vfs.DlnaMediaProvider
import com.astra.player.vfs.LocalMediaProvider
import com.astra.player.vfs.SmbMediaProvider
import com.astra.player.vfs.VfsRegistry
import com.astra.player.vfs.WebDavMediaProvider
import com.astra.player.vr.StageViewOrientation
import com.astra.player.vr.StageViewTransform
import com.astra.player.vr.VrFormatDetector
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.ui.platform.ability.UpperLimbRenderMode
import com.pico.spatial.ui.platform.containers.SpatialNavigator
import com.pico.spatial.ui.platform.containers.StageStyle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class SidebarDestination {
    LOCAL,
    SERVER,
    RECENT,
    FAVORITES,
    SETTINGS,
}

data class CredentialPromptRequest(
    val server: NasServerConfig,
    val targetUri: String? = null,
    val targetTitle: String? = null,
    val reason: String? = null,
)

enum class HoldSpeedMode {
    NONE,
    FORWARD_2X,
    REWIND_2X,
}

data class PlaybackProgressState(
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val bufferedMs: Long = 0L,
)

data class ScrubPreviewState(
    val isScrubbing: Boolean = false,
    val startPositionMs: Long = 0L,
    val targetPositionMs: Long = 0L,
    val durationMs: Long = 0L,
)

data class AstraUiState(
    val activeDestination: SidebarDestination = SidebarDestination.LOCAL,
    val selectedServerId: String? = null,
    val isPlayerOpen: Boolean = false,
    val isImmersiveStageOpen: Boolean = false,
    val isStageSwitching: Boolean = false,
    val usePassthroughInStage: Boolean = false,
    val stageImmersionRatio: Float = 1.0f,
    val lastPassthroughImmersionRatio: Float = 0.0f,
    val hideHandsInStage: Boolean = false,
    val isViewOrientationLocked: Boolean = true,
    val stereoDisparity: Float = 0f,
    val spatialAudioMode: AstraSpatialAudioMode = AstraSpatialAudioMode.AUTO,
    val spatialAudioFallbackHint: String? = null,
    val videoSharpenEnabled: Boolean = false,
    val videoSharpenStrength: Float = VideoEnhanceRuntimeParams.DEFAULT_SHARPEN_STRENGTH,
    val autoImmersiveRequestToken: Int = 0,
    val stageSwitchRequestToken: Int = 0,
    val requestedPassthrough: Boolean = false,
    val stageExitRequestToken: Int = 0,
    val stageExitClosePlayer: Boolean = false,

    // Library & source browser state
    val savedServers: List<NasServerConfig> = emptyList(),
    val serverReachability: Map<String, ServerReachability> = emptyMap(),
    val discoveredServers: List<NasServerConfig> = emptyList(),
    val isDiscovering: Boolean = false,
    val discoverError: String? = null,
    val currentDirUri: String? = null,
    val currentDirTitle: String = "本机存储",
    val navHistory: DirectoryHistory = DirectoryHistory(),
    val entries: List<VirtualFile> = emptyList(),
    val sortSpec: FileSortSpec = FileSortSpec(),
    val sortResetToken: Int = 0,
    val libraryViewMode: LibraryViewMode = LibraryViewMode.GRID,
    val listThumbnailStyle: ListThumbnailStyle = ListThumbnailStyle.SINGLE_COVER,
    val multiFrameLibraryPreviewEnabled: Boolean = false,
    val playbackScrubPreviewEnabled: Boolean = true,
    val skipBlackCoverFrames: Boolean = true,
    val isLoadingDir: Boolean = false,
    val browserError: String? = null,
    val hasLocalMediaPermission: Boolean = true,
    val hasAllFilesPermission: Boolean = false,
    val recentHistory: List<PlaybackHistoryItem> = emptyList(),
    val favoriteDirs: List<FavoriteDirItem> = emptyList(),
    val frequentDirs: List<FrequentDirItem> = emptyList(),
    val defaultAutoSaveCredentials: Boolean = true,
    val previewDiskCacheEnabled: Boolean = true,
    val previewConcurrency: Int = PreviewCacheStore.DEFAULT_PREVIEW_CONCURRENCY,
    val credentialStatuses: Map<String, CredentialStatus> = emptyMap(),
    val pendingCredentialPrompt: CredentialPromptRequest? = null,

    // Onboarding & contextual feature guides
    val showOnboarding: Boolean = false,
    val showListFilmstripPrompt: Boolean = false,
    val showStageFeatureTip: Boolean = false,

    // Global application PIN vault
    val isVaultEnabled: Boolean = false,
    val vaultPinLength: Int = VaultSecurityStore.DEFAULT_PIN_LENGTH,
    val vaultAutoLockPolicy: VaultLockPolicy = VaultLockPolicy.IMMEDIATE,
    val isAppLocked: Boolean = false,

    // Active playback state
    val currentFile: VirtualFile? = null,
    val hasPreviousVideo: Boolean = false,
    val hasNextVideo: Boolean = false,
    val playbackState: EnginePlaybackState = EnginePlaybackState.IDLE,
    val playbackError: String? = null,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val bufferedMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
    val holdSpeedMode: HoldSpeedMode = HoldSpeedMode.NONE,
    val volume: Float = 0.85f,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,

    // VR format detection & display
    val vrDecision: VrFormatDecision = VrFormatDecision(
        spec = VrFormatSpec.FLAT_2D,
        source = DetectionSource.DEFAULT,
        confidence = 0.5f,
        reason = "默认 2D",
    ),
    val vrBannerMessage: String? = null,
    val meshRevision: Int = 0,
    val savedFileVrOverrides: Map<String, VrFormatSpec> = emptyMap(),
    val savedDirVrOverrides: Map<String, VrFormatSpec> = emptyMap(),

    // Subtitles & Audio
    val externalSubtitles: List<SubtitleTrackInfo> = emptyList(),
    val embeddedSubtitles: List<SubtitleTrackInfo> = emptyList(),
    val activeSubtitle: SubtitleTrackInfo? = null,
    val activeSubtitleText: String? = null,
    val subtitleConfig: SubtitleRenderConfig = SubtitleRenderConfig(),
    val audioTracks: List<AudioTrackInfo> = emptyList(),
) {
    val allSubtitles: List<SubtitleTrackInfo>
        get() = externalSubtitles + embeddedSubtitles

    val isPlaying: Boolean
        get() = playbackState == EnginePlaybackState.PLAYING

    val canGoBack: Boolean
        get() = navHistory.canGoBack

    val canGoForward: Boolean
        get() = navHistory.canGoForward

    val selectedServer: NasServerConfig?
        get() = selectedServerId?.let { id -> savedServers.firstOrNull { it.id == id } }
}

data class LibraryScrollPosition(
    val firstVisibleItemIndex: Int = 0,
    val firstVisibleItemScrollOffset: Int = 0,
)

/**
 * Remembers library scroll offsets per directory URI and top-level tab across destination switches
 * and player open/close transitions. Pure-Kotlin so it can be verified directly in JVM unit tests.
 */
class LibraryScrollMemory {
    private val positions = mutableMapOf<String, LibraryScrollPosition>()

    @Synchronized
    fun get(scopeKey: String, itemCount: Int = Int.MAX_VALUE): LibraryScrollPosition {
        if (scopeKey.isBlank()) return LibraryScrollPosition()
        val raw = positions[scopeKey] ?: return LibraryScrollPosition()
        if (itemCount <= 0) return LibraryScrollPosition()
        val clampedIndex = raw.firstVisibleItemIndex.coerceIn(0, (itemCount - 1).coerceAtLeast(0))
        val offset = if (clampedIndex == raw.firstVisibleItemIndex) {
            raw.firstVisibleItemScrollOffset.coerceAtLeast(0)
        } else {
            0
        }
        return LibraryScrollPosition(clampedIndex, offset)
    }

    @Synchronized
    fun save(scopeKey: String, firstVisibleItemIndex: Int, firstVisibleItemScrollOffset: Int) {
        if (scopeKey.isBlank()) return
        positions[scopeKey] = LibraryScrollPosition(
            firstVisibleItemIndex = firstVisibleItemIndex.coerceAtLeast(0),
            firstVisibleItemScrollOffset = firstVisibleItemScrollOffset.coerceAtLeast(0),
        )
    }

    @Synchronized
    fun clearDirectoryScopes() {
        positions.keys.removeAll { it.startsWith(DIR_PREFIX) }
    }

    companion object {
        private const val DIR_PREFIX = "dir:"
        const val RECENT_SCOPE_KEY = "tab:recent"
        const val FAVORITES_SCOPE_KEY = "tab:favorites"

        fun directoryScopeKey(dirUri: String?): String =
            DIR_PREFIX + AstraDatabase.normalizeDirUri(dirUri.orEmpty())
    }
}

class PlayerController(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val database = AstraDatabase(appContext)
    val serverStore = ServerConfigStore(appContext)
    val vaultStore = VaultSecurityStore(appContext)
    private val playerPrefs = appContext.getSharedPreferences(PLAYER_PREFS_NAME, Context.MODE_PRIVATE)
    val localProvider = LocalMediaProvider(appContext)
    val smbProvider = SmbMediaProvider(appContext, serverStore)
    val webDavProvider = WebDavMediaProvider(serverStore)
    val dlnaProvider = DlnaMediaProvider(appContext, serverStore)
    val vfsRegistry = VfsRegistry(listOf(localProvider, smbProvider, webDavProvider, dlnaProvider))
    val vrDetector = VrFormatDetector(database)
    val subtitleManager = SubtitleManager(vfsRegistry)
    val previewCacheStore = PreviewCacheStore(appContext)
    val previewManager = VideoPreviewManager(vfsRegistry, previewCacheStore)

    private val _uiState = MutableStateFlow(AstraUiState())
    val uiState: StateFlow<AstraUiState> = _uiState.asStateFlow()

    // Dedicated high-frequency progress stream so 10Hz ticker updates only recompose the scrubber
    // instead of the entire player control card and button row.
    private val _progressFlow = MutableStateFlow(PlaybackProgressState())
    val progressFlow: StateFlow<PlaybackProgressState> = _progressFlow.asStateFlow()

    // Independent live scrub preview state so floating preview strip updates smoothly without
    // changing the control card's height or interrupting pointer drag gestures.
    private val _scrubPreviewFlow = MutableStateFlow(ScrubPreviewState())
    val scrubPreviewFlow: StateFlow<ScrubPreviewState> = _scrubPreviewFlow.asStateFlow()

    // Dedicated high-frequency stage viewing direction (yaw/pitch) so pinch-drag re-orientation
    // updates 3D entities smoothly without forcing full UI recomposition on every drag frame.
    private val _viewOrientationFlow = MutableStateFlow(StageViewOrientation())
    val viewOrientationFlow: StateFlow<StageViewOrientation> = _viewOrientationFlow.asStateFlow()

    private val scrollMemory = LibraryScrollMemory()

    fun getSavedScrollPosition(scopeKey: String, itemCount: Int = Int.MAX_VALUE): LibraryScrollPosition =
        scrollMemory.get(scopeKey, itemCount)

    fun saveScrollPosition(scopeKey: String, firstVisibleItemIndex: Int, firstVisibleItemScrollOffset: Int) {
        scrollMemory.save(scopeKey, firstVisibleItemIndex, firstVisibleItemScrollOffset)
    }

    val previewStripsFlow: StateFlow<Map<String, LoadedPreviewStrip>>
        get() = previewManager.stripsFlow

    val hdCoversFlow: StateFlow<Map<String, LoadedHdCover>>
        get() = previewManager.hdCoversFlow

    val previewQueueSummaryFlow: StateFlow<PreviewQueueSummary>
        get() = previewManager.queueSummaryFlow

    val previewCacheBytesFlow: StateFlow<Long>
        get() = previewManager.cacheStatsFlow

    // Shared ECS video entities (bound from PlanarPlayerScreen and ImmersiveStageScreen)
    var planarVideoEntity: Entity? = null
    var immersiveVideoEntity: Entity? = null
    private var immersiveTileEntities: List<Entity> = emptyList()

    // Bound from DefaultWindowContainer so Stage can reliably restore the main window
    // even when the minimized window's Choreographer/recomposition is paused.
    var mainWindowNavigator: SpatialNavigator? = null

    private var embeddedCueText: String? = null
    private var subtitleLoadJob: Job? = null
    private var subtitleSelectGeneration: Long = 0L
    private var userSelectedSubtitleInSession: Boolean = false
    private var tickJob: Job? = null
    private var browseJob: Job? = null
    private var probeJob: Job? = null
    private var discoverJob: Job? = null
    private var openVideoJob: Job? = null
    private var holdRewindJob: Job? = null
    private var playbackPlaylist: List<VirtualFile> = emptyList()
    private var playbackPlaylistIndex: Int = -1
    private var preHoldSpeed: Float = 1.0f
    private var preHoldWasPlaying: Boolean = false
    private var holdRewindCurrentMs: Long = 0L
    private var openSessionId: Long = 0L
    private var lastSavedPosMs: Long = -1L
    private var astvBridgeStreamHolder: SharedStreamHolder? = null
    private var astvBridgeHttpProxy: LocalVfsHttpProxy? = null
    @Volatile private var lastCompanionFile: VirtualFile? = null
    @Volatile private var companionHandoffActive = false
    private val companionResultLock = Any()
    private var lastCompanionResultKey: String? = null

    val engine: AstraPlayerEngine = AstraPlayerEngine(
        context = appContext,
        vfsRegistry = vfsRegistry,
        onStateChanged = { state, error ->
            _uiState.update {
                it.copy(
                    playbackState = state,
                    playbackError = error ?: if (state != EnginePlaybackState.ERROR) null else it.playbackError,
                )
            }
            if (state == EnginePlaybackState.PLAYING || state == EnginePlaybackState.READY) {
                startPlaybackTicker()
            } else if (state == EnginePlaybackState.IDLE || state == EnginePlaybackState.ENDED || state == EnginePlaybackState.ERROR) {
                previewManager.setPausedForOpening(false)
                if (state == EnginePlaybackState.IDLE || state == EnginePlaybackState.ENDED) {
                    persistPlaybackProgress()
                }
            }
        },
        onVideoFormatReady = { w, h, _, stereoMode ->
            val current = _uiState.value.vrDecision
            val refined = vrDetector.refineWithMedia3Format(current, w, h, stereoMode)
            val changed = refined.spec != current.spec
            _uiState.update {
                it.copy(
                    videoWidth = w,
                    videoHeight = h,
                    vrDecision = refined,
                    vrBannerMessage = if (changed) refined.spec.displayLabel else it.vrBannerMessage,
                    meshRevision = it.meshRevision + 1,
                )
            }
            rebindActiveVideoEntity()
        },
        onTracksUpdated = { audio, embeddedSubs ->
            val audioCfg = engine.getSpatialAudioResolvedConfig()
            _uiState.update {
                it.copy(
                    audioTracks = audio,
                    embeddedSubtitles = embeddedSubs,
                    spatialAudioFallbackHint = audioCfg.fallbackReason,
                )
            }
            val active = _uiState.value.activeSubtitle
            if (!userSelectedSubtitleInSession && active == null && embeddedSubs.isNotEmpty()) {
                selectSubtitle(embeddedSubs.first(), isUserSelection = false)
            }
        },
        onEmbeddedCueText = { text ->
            embeddedCueText = text
            if (_uiState.value.activeSubtitle?.sourceType == SubtitleSourceType.EMBEDDED_TRACK) {
                _uiState.update {
                    it.copy(activeSubtitleText = if (it.subtitleConfig.enabled) text else null)
                }
            }
        },
        onFirstFrameRendered = {
            previewManager.setPausedForOpening(false)
            val activeFile = _uiState.value.currentFile
            if (activeFile != null) {
                previewManager.prioritizeForPlayback(activeFile, _uiState.value.vrDecision.spec.stereoLayout)
            }
        },
        onMvHevcTrackDetected = {
            val current = _uiState.value.vrDecision
            if (current.source != DetectionSource.USER_MEMORY &&
                current.source != DetectionSource.DIRECTORY_MEMORY &&
                current.spec.stereoLayout != com.astra.player.model.StereoLayout.MV_HEVC
            ) {
                val updated = VrFormatDecision(
                    spec = current.spec.copy(stereoLayout = com.astra.player.model.StereoLayout.MV_HEVC),
                    source = DetectionSource.CONTAINER_METADATA,
                    confidence = 0.98f,
                    reason = "Media3 检测到 MV-HEVC 多视角轨道",
                )
                _uiState.update {
                    it.copy(
                        vrDecision = updated,
                        vrBannerMessage = updated.spec.displayLabel,
                        meshRevision = it.meshRevision + 1,
                    )
                }
                engine.switchBackendIfNeeded(wantMvHevc = true)
                rebindActiveVideoEntity()
            }
        },
    )

    val tiledEngine: TiledVideoEngine = TiledVideoEngine(
        context = appContext,
        vfsRegistry = vfsRegistry,
        scope = scope,
        domeOrientationProvider = { _viewOrientationFlow.value },
        onStateChanged = { state, error ->
            _uiState.update {
                it.copy(
                    playbackState = state,
                    playbackError = error ?: if (state != EnginePlaybackState.ERROR) null else it.playbackError,
                )
            }
            if (state == EnginePlaybackState.PLAYING || state == EnginePlaybackState.READY) {
                startPlaybackTicker()
            } else if (state == EnginePlaybackState.IDLE || state == EnginePlaybackState.ENDED || state == EnginePlaybackState.ERROR) {
                previewManager.setPausedForOpening(false)
            }
        },
        onFirstFrameRendered = {
            previewManager.setPausedForOpening(false)
        },
    )

    val tiledDiagnosticsFlow: StateFlow<TiledDiagnosticsState>
        get() = tiledEngine.diagnosticsFlow

    init {
        val savedHideHands = playerPrefs.getBoolean(KEY_HIDE_HANDS_IN_STAGE, false)
        val savedSortField = playerPrefs.getString(KEY_SORT_FIELD, null)
            ?.let { runCatching { FileSortField.valueOf(it) }.getOrNull() }
            ?: FileSortField.NAME
        val savedSortDir = playerPrefs.getString(KEY_SORT_DIRECTION, null)
            ?.let { runCatching { SortDirection.valueOf(it) }.getOrNull() }
            ?: SortDirection.ASC
        val savedViewMode = playerPrefs.getString(KEY_LIBRARY_VIEW_MODE, null)
            ?.let { runCatching { LibraryViewMode.valueOf(it) }.getOrNull() }
            ?: LibraryViewMode.GRID
        val savedMultiFrameEnabled = playerPrefs.getBoolean(KEY_MULTI_FRAME_PREVIEW, false)
        val savedListThumbStyle = playerPrefs.getString(KEY_LIST_THUMB_STYLE, null)
            ?.let { runCatching { ListThumbnailStyle.valueOf(it) }.getOrNull() }
            ?.let { style ->
                if (!savedMultiFrameEnabled && style == ListThumbnailStyle.MULTI_STRIP) {
                    ListThumbnailStyle.SINGLE_COVER
                } else {
                    style
                }
            }
            ?: if (savedMultiFrameEnabled) ListThumbnailStyle.MULTI_STRIP else ListThumbnailStyle.SINGLE_COVER
        val savedPlaybackScrub = playerPrefs.getBoolean(KEY_PLAYBACK_SCRUB_PREVIEW, true)
        val savedSkipBlack = playerPrefs.getBoolean(KEY_SKIP_BLACK_COVER, true)
        val completedOnboardingVersion = playerPrefs.getInt(KEY_ONBOARDING_VERSION, 0)
        val vaultEnabled = vaultStore.isVaultEnabled()
        val vaultPinLength = vaultStore.getPinLength()
        val vaultPolicy = vaultStore.getAutoLockPolicy()
        val permSnap = StoragePermissions.checkSnapshot(appContext)

        previewManager.setMultiFrameLibraryPreviewEnabled(savedMultiFrameEnabled)
        previewManager.setSkipBlackCoverFrames(savedSkipBlack)
        previewManager.setPlaybackScrubPreviewEnabled(savedPlaybackScrub)

        _uiState.update {
            it.copy(
                hasLocalMediaPermission = permSnap.hasMediaReadPermission,
                hasAllFilesPermission = permSnap.hasAllFilesPermission,
                hideHandsInStage = savedHideHands,
                sortSpec = FileSortSpec(savedSortField, savedSortDir),
                libraryViewMode = savedViewMode,
                listThumbnailStyle = savedListThumbStyle,
                multiFrameLibraryPreviewEnabled = savedMultiFrameEnabled,
                playbackScrubPreviewEnabled = savedPlaybackScrub,
                skipBlackCoverFrames = savedSkipBlack,
                showOnboarding = completedOnboardingVersion < CURRENT_ONBOARDING_VERSION,
                isVaultEnabled = vaultEnabled,
                vaultPinLength = vaultPinLength,
                vaultAutoLockPolicy = vaultPolicy,
                isAppLocked = vaultEnabled,
            )
        }
        refreshSavedMetadata(probeReachability = true)
        selectLocalSource()
        // Pre-warm ExoPlayer + SurfaceRenderTexture right after startup so the very first video
        // click never pays cold initialization latency (~200-300 ms).
        scope.launch(Dispatchers.Main) {
            delay(250L)
            runCatching { engine.ensureInitialized() }
        }
    }

    fun refreshSavedMetadata(probeReachability: Boolean = false) {
        scope.launch {
            val servers = withContext(Dispatchers.IO) { serverStore.getAll() }
            val defaultAutoSave = withContext(Dispatchers.IO) { serverStore.isDefaultAutoSaveEnabled() }
            val previewCacheEnabled = withContext(Dispatchers.IO) { previewCacheStore.isDiskCacheEnabled() }
            val previewConc = withContext(Dispatchers.IO) { previewManager.getConcurrency() }
            val statuses = withContext(Dispatchers.IO) {
                servers.associate { it.id to serverStore.getCredentialStatus(it.id) }
            }
            val history = withContext(Dispatchers.IO) { database.getRecentHistory() }
            val favorites = withContext(Dispatchers.IO) { database.getFavorites() }
            val frequent = withContext(Dispatchers.IO) { database.getFrequentDirs(limit = 15) }
            val fileOverrides = withContext(Dispatchers.IO) { database.getAllVrOverrides() }
            val dirOverrides = withContext(Dispatchers.IO) { database.getAllDirVrOverrides() }
            previewManager.refreshCacheStats()
            _uiState.update { state ->
                val validIds = servers.mapTo(HashSet()) { it.id }
                val prunedReachability = state.serverReachability.filterKeys { it in validIds }
                state.copy(
                    savedServers = servers,
                    serverReachability = prunedReachability,
                    defaultAutoSaveCredentials = defaultAutoSave,
                    previewDiskCacheEnabled = previewCacheEnabled,
                    previewConcurrency = previewConc,
                    credentialStatuses = statuses,
                    recentHistory = history,
                    favoriteDirs = favorites,
                    frequentDirs = frequent,
                    savedFileVrOverrides = fileOverrides,
                    savedDirVrOverrides = dirOverrides,
                )
            }
            if (probeReachability && servers.isNotEmpty()) {
                probeAllServersReachability(servers)
            }
        }
    }

    /**
     * Probes every configured network source in parallel without ever removing offline sources.
     */
    fun probeAllServersReachability(serversOverride: List<NasServerConfig>? = null) {
        probeJob?.cancel()
        probeJob = scope.launch {
            val servers = serversOverride ?: withContext(Dispatchers.IO) { serverStore.getAll() }
            if (servers.isEmpty()) return@launch
            val results = withContext(Dispatchers.IO) {
                coroutineScope {
                    servers.map { srv ->
                        async {
                            srv.id to if (ServerReachabilityProbe.isReachable(srv)) {
                                ServerReachability.ONLINE
                            } else {
                                ServerReachability.OFFLINE
                            }
                        }
                    }.awaitAll().toMap()
                }
            }
            _uiState.update { state ->
                state.copy(serverReachability = state.serverReachability + results)
            }
        }
    }

    private fun probeSingleServer(server: NasServerConfig) {
        scope.launch {
            val status = withContext(Dispatchers.IO) {
                if (ServerReachabilityProbe.isReachable(server)) ServerReachability.ONLINE else ServerReachability.OFFLINE
            }
            _uiState.update { it.copy(serverReachability = it.serverReachability + (server.id to status)) }
        }
    }

    fun selectLocalSource() {
        val roots = localProvider.defaultRootPaths()
        val first = roots.firstOrNull()
        if (first != null) {
            selectLocalRoot(first.second, first.first)
        } else {
            browseJob?.cancel()
            _uiState.update {
                it.copy(
                    activeDestination = SidebarDestination.LOCAL,
                    selectedServerId = null,
                    browserError = null,
                    entries = emptyList(),
                    navHistory = DirectoryHistory(),
                    currentDirUri = null,
                    currentDirTitle = "本机存储",
                )
            }
        }
    }

    fun selectLocalRoot(uri: String, title: String) {
        browseJob?.cancel()
        _uiState.update {
            it.copy(
                activeDestination = SidebarDestination.LOCAL,
                selectedServerId = null,
                browserError = null,
                entries = emptyList(),
                navHistory = DirectoryHistory(),
            )
        }
        browseDirectory(uri, title, resetHistory = true)
    }

    fun selectServerSource(serverId: String) {
        val latest = serverStore.getById(serverId)
            ?: _uiState.value.savedServers.firstOrNull { it.id == serverId }
            ?: return
        browseJob?.cancel()
        _uiState.update {
            it.copy(
                activeDestination = SidebarDestination.SERVER,
                selectedServerId = latest.id,
                currentDirUri = latest.rootUri(),
                currentDirTitle = latest.name,
                navHistory = DirectoryHistory().reset(latest.name, latest.rootUri()),
                entries = emptyList(),
                browserError = null,
            )
        }
        if (serverStore.needsCredentialPrompt(latest)) {
            _uiState.update {
                it.copy(
                    pendingCredentialPrompt = CredentialPromptRequest(
                        server = latest,
                        targetUri = latest.rootUri(),
                        targetTitle = latest.name,
                        reason = "请输入连接凭证",
                    )
                )
            }
            return
        }
        loadDirectoryInternal(latest.rootUri(), latest.name, recordMode = HistoryRecordMode.Reset)
    }

    fun selectRecent() {
        browseJob?.cancel()
        previewManager.setCurrentDirectory(null)
        refreshSavedMetadata()
        _uiState.update {
            it.copy(
                activeDestination = SidebarDestination.RECENT,
                selectedServerId = null,
                currentDirUri = null,
                currentDirTitle = "最近播放",
                browserError = null,
            )
        }
    }

    fun selectFavorites() {
        browseJob?.cancel()
        previewManager.setCurrentDirectory(null)
        refreshSavedMetadata()
        _uiState.update {
            it.copy(
                activeDestination = SidebarDestination.FAVORITES,
                selectedServerId = null,
                currentDirUri = null,
                currentDirTitle = "收藏",
                browserError = null,
            )
        }
    }

    fun selectSettings() {
        browseJob?.cancel()
        previewManager.setCurrentDirectory(null)
        refreshSavedMetadata()
        _uiState.update {
            it.copy(
                activeDestination = SidebarDestination.SETTINGS,
                selectedServerId = null,
                currentDirUri = null,
                currentDirTitle = "设置",
                browserError = null,
            )
        }
    }

    fun selectCredentials() = selectSettings()

    fun jumpToQueuedDirectory(dirUri: String, dirTitle: String) {
        openDirectoryTarget(
            uri = dirUri,
            name = dirTitle,
            protocol = VfsRegistry.detectProtocol(dirUri),
        )
    }

    fun openFavoriteDirectory(fav: FavoriteDirItem) {
        openDirectoryTarget(uri = fav.uri, name = fav.name, protocol = fav.protocol)
    }

    fun openFrequentDirectory(freq: FrequentDirItem) {
        openDirectoryTarget(uri = freq.uri, name = freq.name, protocol = freq.protocol)
    }

    private fun openDirectoryTarget(uri: String, name: String, protocol: SourceProtocol) {
        val localRoots = localProvider.defaultRootPaths()
        if (protocol == SourceProtocol.LOCAL) {
            val chain = DirectoryAncestorBuilder.buildChain(
                targetUri = uri,
                targetTitle = name,
                protocol = SourceProtocol.LOCAL,
                localRoots = localRoots,
            )
            _uiState.update {
                it.copy(
                    activeDestination = SidebarDestination.LOCAL,
                    selectedServerId = null,
                    browserError = null,
                )
            }
            loadDirectoryInternal(
                uri = uri,
                title = name,
                recordMode = HistoryRecordMode.Seed(chain),
            )
            return
        }
        val srv = findServerForUri(uri)
        val chain = DirectoryAncestorBuilder.buildChain(
            targetUri = uri,
            targetTitle = name,
            protocol = protocol,
            localRoots = localRoots,
            server = srv,
        )
        _uiState.update {
            it.copy(
                activeDestination = SidebarDestination.SERVER,
                selectedServerId = srv?.id,
                browserError = null,
            )
        }
        if (srv != null && serverStore.needsCredentialPrompt(srv)) {
            _uiState.update {
                it.copy(
                    pendingCredentialPrompt = CredentialPromptRequest(
                        server = srv,
                        targetUri = uri,
                        targetTitle = name,
                        reason = "请输入连接凭证",
                    )
                )
            }
            return
        }
        loadDirectoryInternal(
            uri = uri,
            title = name,
            recordMode = HistoryRecordMode.Seed(chain),
        )
    }

    fun browseDirectory(uri: String, title: String, resetHistory: Boolean = false) {
        loadDirectoryInternal(
            uri = uri,
            title = title,
            recordMode = if (resetHistory) HistoryRecordMode.Reset else HistoryRecordMode.Push,
        )
    }

    fun navigateBack() {
        val prevHistory = _uiState.value.navHistory
        if (!prevHistory.canGoBack) return
        val nextHistory = prevHistory.back()
        val target = nextHistory.current ?: return
        _uiState.update { it.copy(navHistory = nextHistory) }
        loadDirectoryInternal(target.uri, target.title, recordMode = HistoryRecordMode.Keep)
    }

    fun navigateForward() {
        val prevHistory = _uiState.value.navHistory
        if (!prevHistory.canGoForward) return
        val nextHistory = prevHistory.forward()
        val target = nextHistory.current ?: return
        _uiState.update { it.copy(navHistory = nextHistory) }
        loadDirectoryInternal(target.uri, target.title, recordMode = HistoryRecordMode.Keep)
    }

    fun refreshCurrentDirectory() {
        val state = _uiState.value
        val uri = state.currentDirUri ?: run {
            state.selectedServer?.let { selectServerSource(it.id) }
            return
        }
        loadDirectoryInternal(uri, state.currentDirTitle, recordMode = HistoryRecordMode.Keep)
    }

    private sealed interface HistoryRecordMode {
        data object Reset : HistoryRecordMode
        data object Push : HistoryRecordMode
        data object Keep : HistoryRecordMode
        data class Seed(val chain: List<DirectoryNavEntry>) : HistoryRecordMode
    }

    private fun loadDirectoryInternal(uri: String, title: String, recordMode: HistoryRecordMode) {
        browseJob?.cancel()
        // Immediately elevate the user's current directory to #1 preview scheduling priority
        previewManager.setCurrentDirectory(uri)
        browseJob = scope.launch {
            _uiState.update { state ->
                val updatedHistory = when (recordMode) {
                    HistoryRecordMode.Reset -> state.navHistory.reset(title, uri)
                    HistoryRecordMode.Push -> state.navHistory.push(title, uri)
                    HistoryRecordMode.Keep -> state.navHistory
                    is HistoryRecordMode.Seed -> state.navHistory.seed(recordMode.chain)
                }
                state.copy(
                    currentDirUri = uri,
                    currentDirTitle = title,
                    navHistory = updatedHistory,
                    isLoadingDir = true,
                    browserError = null,
                )
            }
            val serverId = extractServerId(uri)
            try {
                val rawList = vfsRegistry.listDirectory(uri)
                val sortedList = FileSorter.sortEntries(rawList, _uiState.value.sortSpec)
                _uiState.update { state ->
                    val updatedReachability = if (serverId != null) {
                        state.serverReachability + (serverId to ServerReachability.ONLINE)
                    } else {
                        state.serverReachability
                    }
                    state.copy(
                        entries = sortedList,
                        isLoadingDir = false,
                        browserError = null,
                        serverReachability = updatedReachability,
                    )
                }
                // Queue only videos inside this explicitly visited directory under its own group
                previewManager.enqueueVisitedDirectory(dirUri = uri, dirTitle = title, entries = sortedList)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to list directory $uri", t)
                val msg = t.message.orEmpty()
                val isAuthError = msg.contains("401", ignoreCase = true) ||
                    msg.contains("Unauthorized", ignoreCase = true) ||
                    msg.contains("LOGON_FAILURE", ignoreCase = true) ||
                    msg.contains("ACCESS_DENIED", ignoreCase = true) ||
                    msg.contains("auth", ignoreCase = true)
                val server = serverId?.let { serverStore.getById(it) }
                _uiState.update { state ->
                    // Never delete an unreachable server; mark it OFFLINE so the sidebar shows the red disconnected icon
                    val updatedReachability = when {
                        serverId == null -> state.serverReachability
                        isAuthError -> state.serverReachability + (serverId to ServerReachability.ONLINE)
                        else -> state.serverReachability + (serverId to ServerReachability.OFFLINE)
                    }
                    state.copy(
                        entries = emptyList(),
                        isLoadingDir = false,
                        browserError = if (isAuthError) "认证失败" else "无法连接",
                        serverReachability = updatedReachability,
                        pendingCredentialPrompt = if (isAuthError && server != null) {
                            CredentialPromptRequest(
                                server = server,
                                targetUri = uri,
                                targetTitle = title,
                                reason = "认证失败，请重新输入凭证",
                            )
                        } else {
                            state.pendingCredentialPrompt
                        },
                    )
                }
            }
        }
    }

    fun promptEditCredentials(server: NasServerConfig) {
        val latest = serverStore.getById(server.id) ?: server
        _uiState.update {
            it.copy(
                pendingCredentialPrompt = CredentialPromptRequest(
                    server = latest,
                    targetUri = null,
                    targetTitle = null,
                    reason = null,
                )
            )
        }
    }

    fun dismissCredentialPrompt() {
        _uiState.update { it.copy(pendingCredentialPrompt = null) }
    }

    fun submitCredentials(
        serverId: String,
        username: String,
        password: String,
        domain: String,
        isGuest: Boolean,
        rememberCredentials: Boolean,
    ) {
        val pending = _uiState.value.pendingCredentialPrompt
        scope.launch {
            withContext(Dispatchers.IO) {
                serverStore.updateCredentials(
                    serverId = serverId,
                    username = username,
                    password = password,
                    domain = domain,
                    isGuest = isGuest,
                    rememberCredentials = rememberCredentials,
                )
                smbProvider.invalidateServer(serverId)
            }
            _uiState.update { it.copy(pendingCredentialPrompt = null, browserError = null) }
            refreshSavedMetadata()
            if (pending != null && pending.server.id == serverId && !pending.targetUri.isNullOrBlank()) {
                val targetTitle = pending.targetTitle ?: pending.server.name
                val chain = DirectoryAncestorBuilder.buildChain(
                    targetUri = pending.targetUri,
                    targetTitle = targetTitle,
                    protocol = pending.server.protocol,
                    localRoots = localProvider.defaultRootPaths(),
                    server = findServerForUri(pending.targetUri) ?: pending.server,
                )
                loadDirectoryInternal(
                    uri = pending.targetUri,
                    title = targetTitle,
                    recordMode = if (_uiState.value.navHistory.entries.isEmpty()) {
                        HistoryRecordMode.Seed(chain)
                    } else {
                        HistoryRecordMode.Keep
                    },
                )
            }
        }
    }

    fun setDefaultAutoSaveCredentials(enabled: Boolean) {
        scope.launch {
            withContext(Dispatchers.IO) { serverStore.setDefaultAutoSaveEnabled(enabled) }
            refreshSavedMetadata()
        }
    }

    fun setPreviewDiskCacheEnabled(enabled: Boolean) {
        scope.launch {
            withContext(Dispatchers.IO) { previewCacheStore.setDiskCacheEnabled(enabled) }
            _uiState.update { it.copy(previewDiskCacheEnabled = enabled) }
        }
    }

    fun setPreviewConcurrency(value: Int) {
        val applied = previewManager.setConcurrency(value)
        _uiState.update { it.copy(previewConcurrency = applied) }
    }

    fun setLibraryViewMode(mode: LibraryViewMode, triggerContextualPrompt: Boolean = true) {
        val prev = _uiState.value.libraryViewMode
        if (prev != mode) {
            playerPrefs.edit().putString(KEY_LIBRARY_VIEW_MODE, mode.name).apply()
            _uiState.update { it.copy(libraryViewMode = mode) }
        }
        if (triggerContextualPrompt &&
            mode == LibraryViewMode.LIST &&
            !_uiState.value.multiFrameLibraryPreviewEnabled &&
            !playerPrefs.getBoolean(KEY_PROMPTED_LIST_FILMSTRIP, false)
        ) {
            _uiState.update { it.copy(showListFilmstripPrompt = true) }
        }
    }

    fun setListThumbnailStyle(style: ListThumbnailStyle) {
        if (style == ListThumbnailStyle.MULTI_STRIP) {
            playerPrefs.edit().putBoolean(KEY_PROMPTED_LIST_FILMSTRIP, true).apply()
            setMultiFrameLibraryPreviewEnabled(true)
        }
        playerPrefs.edit().putString(KEY_LIST_THUMB_STYLE, style.name).apply()
        _uiState.update { it.copy(listThumbnailStyle = style, showListFilmstripPrompt = false) }
    }

    fun respondToListFilmstripPrompt(enableMultiFrame: Boolean) {
        playerPrefs.edit().putBoolean(KEY_PROMPTED_LIST_FILMSTRIP, true).apply()
        if (enableMultiFrame) {
            setMultiFrameLibraryPreviewEnabled(true)
            playerPrefs.edit().putString(KEY_LIST_THUMB_STYLE, ListThumbnailStyle.MULTI_STRIP.name).apply()
            _uiState.update {
                it.copy(
                    listThumbnailStyle = ListThumbnailStyle.MULTI_STRIP,
                    showListFilmstripPrompt = false,
                )
            }
        } else {
            playerPrefs.edit().putString(KEY_LIST_THUMB_STYLE, ListThumbnailStyle.SINGLE_COVER.name).apply()
            _uiState.update {
                it.copy(
                    listThumbnailStyle = ListThumbnailStyle.SINGLE_COVER,
                    showListFilmstripPrompt = false,
                )
            }
        }
    }

    fun setMultiFrameLibraryPreviewEnabled(enabled: Boolean) {
        playerPrefs.edit().putBoolean(KEY_MULTI_FRAME_PREVIEW, enabled).apply()
        previewManager.setMultiFrameLibraryPreviewEnabled(enabled)
        _uiState.update { state ->
            val nextStyle = if (!enabled && state.listThumbnailStyle == ListThumbnailStyle.MULTI_STRIP) {
                playerPrefs.edit().putString(KEY_LIST_THUMB_STYLE, ListThumbnailStyle.SINGLE_COVER.name).apply()
                ListThumbnailStyle.SINGLE_COVER
            } else {
                state.listThumbnailStyle
            }
            state.copy(
                multiFrameLibraryPreviewEnabled = enabled,
                listThumbnailStyle = nextStyle,
            )
        }
        if (enabled) {
            val state = _uiState.value
            val dirUri = state.currentDirUri
            if (!dirUri.isNullOrBlank() && state.entries.isNotEmpty()) {
                previewManager.enqueueVisitedDirectory(
                    dirUri = dirUri,
                    dirTitle = state.currentDirTitle,
                    entries = state.entries,
                )
            }
        }
    }

    fun setPlaybackScrubPreviewEnabled(enabled: Boolean) {
        playerPrefs.edit().putBoolean(KEY_PLAYBACK_SCRUB_PREVIEW, enabled).apply()
        previewManager.setPlaybackScrubPreviewEnabled(enabled)
        _uiState.update { it.copy(playbackScrubPreviewEnabled = enabled) }
    }

    fun setSkipBlackCoverFrames(enabled: Boolean) {
        playerPrefs.edit().putBoolean(KEY_SKIP_BLACK_COVER, enabled).apply()
        previewManager.setSkipBlackCoverFrames(enabled)
        _uiState.update { it.copy(skipBlackCoverFrames = enabled) }
        if (enabled) {
            val state = _uiState.value
            val dirUri = state.currentDirUri
            if (!dirUri.isNullOrBlank() && state.entries.isNotEmpty()) {
                previewManager.enqueueVisitedDirectory(
                    dirUri = dirUri,
                    dirTitle = state.currentDirTitle,
                    entries = state.entries,
                )
            }
        }
    }

    fun completeOnboarding() {
        playerPrefs.edit().putInt(KEY_ONBOARDING_VERSION, CURRENT_ONBOARDING_VERSION).apply()
        _uiState.update { it.copy(showOnboarding = false) }
    }

    fun openOnboardingReplay() {
        _uiState.update { it.copy(showOnboarding = true) }
    }

    fun resetContextualFeaturePrompts() {
        playerPrefs.edit()
            .putBoolean(KEY_PROMPTED_LIST_FILMSTRIP, false)
            .putBoolean(KEY_SHOWN_STAGE_TIP, false)
            .apply()
    }

    fun maybeTriggerStageFeatureTip() {
        if (!playerPrefs.getBoolean(KEY_SHOWN_STAGE_TIP, false)) {
            playerPrefs.edit().putBoolean(KEY_SHOWN_STAGE_TIP, true).apply()
            _uiState.update { it.copy(showStageFeatureTip = true) }
        }
    }

    fun dismissStageFeatureTip() {
        _uiState.update { it.copy(showStageFeatureTip = false) }
    }

    fun verifyVaultPin(pin: String): VaultSecurityStore.VerifyResult {
        val result = vaultStore.verifyPin(pin)
        if (result is VaultSecurityStore.VerifyResult.Success) {
            _uiState.update { it.copy(isAppLocked = false) }
        }
        return result
    }

    fun setupVaultPin(newPin: String): Boolean {
        val ok = vaultStore.setupPin(newPin)
        if (ok) {
            _uiState.update {
                it.copy(
                    isVaultEnabled = true,
                    vaultPinLength = newPin.length,
                    isAppLocked = false,
                )
            }
        }
        return ok
    }

    fun changeVaultPin(currentPin: String, newPin: String): VaultSecurityStore.VerifyResult {
        val res = vaultStore.changePin(currentPin, newPin)
        if (res is VaultSecurityStore.VerifyResult.Success) {
            _uiState.update {
                it.copy(
                    isVaultEnabled = true,
                    vaultPinLength = newPin.length,
                )
            }
        }
        return res
    }

    fun disableVault(currentPin: String): VaultSecurityStore.VerifyResult {
        val res = vaultStore.disableVault(currentPin)
        if (res is VaultSecurityStore.VerifyResult.Success) {
            _uiState.update {
                it.copy(
                    isVaultEnabled = false,
                    isAppLocked = false,
                )
            }
        }
        return res
    }

    fun setVaultAutoLockPolicy(policy: VaultLockPolicy) {
        vaultStore.setAutoLockPolicy(policy)
        _uiState.update { it.copy(vaultAutoLockPolicy = policy) }
    }

    fun lockAppNow() {
        if (!_uiState.value.isVaultEnabled) return
        onAppBackgrounded()
        if (_uiState.value.isImmersiveStageOpen) {
            requestStageExit(closePlayer = false)
        }
        _uiState.update { it.copy(isAppLocked = true) }
    }

    fun prioritizeVisibleVideos(dirUri: String?, visibleVideos: List<VirtualFile>) {
        if (dirUri.isNullOrBlank()) return
        previewManager.prioritizeVisibleVideos(dirUri, visibleVideos)
    }

    fun cancelDirectoryPreviewQueue(dirUri: String) {
        previewManager.cancelDirectoryQueue(dirUri)
    }

    fun cancelAllPreviewQueues() {
        previewManager.cancelAllDirectoryQueues()
    }

    fun clearPreviewCache() {
        scope.launch {
            withContext(Dispatchers.IO) { previewManager.clearAllCaches() }
        }
    }

    fun setServerRememberCredentials(serverId: String, remember: Boolean) {
        scope.launch {
            val updated = withContext(Dispatchers.IO) {
                serverStore.setRememberCredentials(serverId, remember, keepSessionWhenDisabled = true)
            }
            refreshSavedMetadata()
            if (remember && updated != null && serverStore.needsCredentialPrompt(updated)) {
                promptEditCredentials(updated)
            }
        }
    }

    fun clearServerCredentials(serverId: String) {
        scope.launch {
            withContext(Dispatchers.IO) {
                serverStore.clearCredentials(serverId)
                smbProvider.invalidateServer(serverId)
            }
            refreshSavedMetadata()
        }
    }

    fun clearAllCredentials() {
        scope.launch {
            withContext(Dispatchers.IO) {
                serverStore.clearAllCredentials()
                smbProvider.invalidateAllSessions()
            }
            refreshSavedMetadata()
        }
    }

    private fun extractServerId(uri: String): String? {
        val stripped = when {
            uri.startsWith("smb://", true) -> uri.substring(6)
            uri.startsWith("webdav://", true) -> uri.substring(9)
            uri.startsWith("dlna://", true) -> uri.substring(7)
            else -> return null
        }
        return stripped.substringBefore('/').takeIf { it.isNotBlank() }
    }

    private fun findServerForUri(uri: String): NasServerConfig? =
        extractServerId(uri)?.let { serverStore.getById(it) }

    fun saveServer(config: NasServerConfig, openAfterSave: Boolean = true) {
        scope.launch {
            withContext(Dispatchers.IO) {
                serverStore.save(config)
                smbProvider.invalidateServer(config.id)
            }
            refreshSavedMetadata()
            probeSingleServer(config)
            if (openAfterSave) {
                selectServerSource(config.id)
            }
        }
    }

    fun deleteServer(serverId: String) {
        val wasSelected = _uiState.value.selectedServerId == serverId
        scope.launch {
            withContext(Dispatchers.IO) {
                serverStore.delete(serverId)
                smbProvider.invalidateServer(serverId)
            }
            refreshSavedMetadata()
            if (wasSelected) {
                selectLocalSource()
            }
        }
    }

    fun discoverServers(protocol: SourceProtocol) {
        discoverJob?.cancel()
        discoverJob = scope.launch {
            _uiState.update { it.copy(isDiscovering = true, discoveredServers = emptyList(), discoverError = null) }
            try {
                val results = when (protocol) {
                    SourceProtocol.SMB -> smbProvider.discoverLanServers()
                    SourceProtocol.DLNA -> dlnaProvider.discoverLanServers()
                    else -> emptyList()
                }
                _uiState.update { it.copy(discoveredServers = results, isDiscovering = false) }
            } catch (t: Throwable) {
                _uiState.update { it.copy(isDiscovering = false, discoverError = "扫描失败") }
            }
        }
    }

    fun clearDiscoveredServers() {
        discoverJob?.cancel()
        _uiState.update { it.copy(isDiscovering = false, discoveredServers = emptyList(), discoverError = null) }
    }

    fun toggleFavoriteCurrentDir() {
        val uri = _uiState.value.currentDirUri ?: return
        val title = _uiState.value.currentDirTitle
        val protocol = VfsRegistry.detectProtocol(uri)
        scope.launch {
            withContext(Dispatchers.IO) {
                val exists = database.getFavorites().any { it.uri == uri }
                if (exists) {
                    database.removeFavorite(uri)
                } else {
                    database.addFavorite(FavoriteDirItem(uri = uri, name = title, protocol = protocol))
                }
            }
            refreshSavedMetadata()
        }
    }

    fun openVideo(file: VirtualFile, cachedSiblings: List<VirtualFile>? = null) {
        if (_uiState.value.isAppLocked) return
        openVideoJob?.cancel()
        val sessionId = ++openSessionId

        // 0 ms synchronous response: immediately pause all background preview workers so ExoPlayer
        // gets 100% of Wi-Fi SMB & hardware MediaCodec bandwidth, classify VR format from filename,
        // and open the Immersive Stage directly (zero PlanarPlayerScreen round-trip!).
        previewManager.setPausedForOpening(true)
        subtitleLoadJob?.cancel()
        subtitleLoadJob = null
        subtitleSelectGeneration++
        userSelectedSubtitleInSession = false
        subtitleManager.clear()
        embeddedCueText = null
        lastSavedPosMs = -1L

        val parentFolderName = _uiState.value.navHistory.current?.title
            ?: file.parentUri?.trimEnd('/')?.substringAfterLast('/')
        recordFrequentDirectoryPlay(file, parentFolderName)
        val memoryDecisionSync = resolvePersistedMemorySync(file)
        if (file.isAstv && AstvXrHandoffController.isCompanionInstalled(appContext)) {
            engine.stop()
            engine.detachActiveVideoEntity()
            tiledEngine.stop()
            tiledEngine.detachStageEntities()
            lastCompanionFile = file
            val mediaKey = AstraDatabase.buildMediaKey(file.uri, file.sizeBytes)
            val debugTiles = tiledDiagnosticsFlow.value.debugOverlayEnabled
            val vol = _uiState.value.volume
            val spd = _uiState.value.playbackSpeed
            val loop = true
            val proxy = ensureAstvBridgeProxy()
            openVideoJob = scope.launch {
                val resumeMs = withContext(Dispatchers.IO) {
                    database.getHistoryItem(mediaKey)?.let { item ->
                        if (item.durationMs > 0L && item.positionMs in 5_000L..(item.durationMs - 10_000L)) {
                            item.positionMs
                        } else {
                            0L
                        }
                    } ?: 0L
                }
                if (sessionId != openSessionId) return@launch
                companionHandoffActive = true
                val launched = AstvXrHandoffController.launchCompanionPlayer(
                    context = appContext,
                    fileUri = file.uri,
                    protocol = file.protocol,
                    mediaKey = mediaKey,
                    title = file.name,
                    startPositionMs = resumeMs,
                    loopEnabled = loop,
                    volume = vol,
                    playbackSpeed = spd,
                    debugTileGrid = debugTiles,
                    httpProxy = proxy,
                )
                if (!launched) {
                    companionHandoffActive = false
                    previewManager.setPausedForOpening(false)
                }
            }
            return
        }

        val fastDecision = if (file.isTiledMedia) {
            VrFormatDecision(
                spec = VrFormatSpec.VR180_SBS,
                source = DetectionSource.CONTAINER_METADATA,
                confidence = 1.0f,
                reason = if (file.isAstv) "ASTV 原生单文件眼动分片" else "Astra 12K/16K 动态切片清单",
            )
        } else {
            memoryDecisionSync ?: vrDetector.classifyFastSync(file, parentFolderName)
        }

        val nav = mainWindowNavigator
        val stageAlreadyOpen = _uiState.value.isImmersiveStageOpen || immersiveVideoEntity != null
        val upperLimbMode = currentUpperLimbRenderMode()
        val directStageOpened = if (!stageAlreadyOpen) {
            if (nav != null) {
                // Ensure any stale planar entity is detached before entering the Immersive Stage
                engine.detachVideoFromEntity(planarVideoEntity)
                // scope uses Dispatchers.Main.immediate so openStage() starts on the exact click frame
                scope.launch {
                    runCatching {
                        nav.openStage(
                            IMMERSIVE_STAGE_ID,
                            style = StageStyle.Mixed,
                            upperLimbRenderMode = upperLimbMode,
                        )
                    }
                }
                true
            } else {
                false
            }
        } else {
            true
        }

        val siblings = cachedSiblings ?: _uiState.value.entries.takeIf {
            _uiState.value.currentDirUri == file.parentUri
        }
        val siblingVideos = FileSorter.sortEntries(
            siblings?.filter { it.isVideo }.orEmpty(),
            _uiState.value.sortSpec,
        )
        if (siblingVideos.isNotEmpty() && siblingVideos.any { it.uri == file.uri }) {
            playbackPlaylist = siblingVideos
            playbackPlaylistIndex = siblingVideos.indexOfFirst { it.uri == file.uri }
        } else {
            val existingSorted = FileSorter.sortEntries(playbackPlaylist, _uiState.value.sortSpec)
            val existingIdx = existingSorted.indexOfFirst { it.uri == file.uri }
            if (existingIdx >= 0) {
                playbackPlaylist = existingSorted
                playbackPlaylistIndex = existingIdx
            } else {
                playbackPlaylist = listOf(file)
                playbackPlaylistIndex = 0
            }
        }
        val hasPrevNow = playbackPlaylistIndex > 0
        val hasNextNow = playbackPlaylistIndex in 0 until (playbackPlaylist.size - 1)

        _progressFlow.value = PlaybackProgressState(positionMs = 0L, durationMs = 0L, bufferedMs = 0L)
        _viewOrientationFlow.value = StageViewOrientation()
        engine.setStereoDisparity(0f)
        engine.updateEnhanceStereoLayout(fastDecision.spec.stereoLayout)
        val audioCfg = engine.setSpatialAudioMode(_uiState.value.spatialAudioMode)
        _uiState.update {
            it.copy(
                isPlayerOpen = true,
                isImmersiveStageOpen = directStageOpened,
                usePassthroughInStage = false,
                stageImmersionRatio = 1.0f,
                isViewOrientationLocked = true,
                stereoDisparity = 0f,
                spatialAudioFallbackHint = audioCfg.fallbackReason,
                autoImmersiveRequestToken = if (directStageOpened) it.autoImmersiveRequestToken else it.autoImmersiveRequestToken + 1,
                currentFile = file,
                hasPreviousVideo = hasPrevNow,
                hasNextVideo = hasNextNow,
                playbackState = EnginePlaybackState.PREPARING,
                playbackError = null,
                positionMs = 0L,
                durationMs = 0L,
                bufferedMs = 0L,
                vrDecision = fastDecision,
                vrBannerMessage = fastDecision.spec.displayLabel,
                externalSubtitles = emptyList(),
                embeddedSubtitles = emptyList(),
                activeSubtitle = null,
                activeSubtitleText = null,
                audioTracks = emptyList(),
                meshRevision = it.meshRevision + 1,
            )
        }

        openVideoJob = scope.launch {
            // If opened from history (no sibling list yet), populate parent directory playlist asynchronously
            // so Prev / Next buttons still work seamlessly.
            if (playbackPlaylist.size <= 1 && !file.parentUri.isNullOrBlank()) {
                launch {
                    val parentVideos = withContext(Dispatchers.IO) {
                        runCatching {
                            val listed = vfsRegistry.listDirectory(file.parentUri)
                            FileSorter.sortEntries(listed, _uiState.value.sortSpec).filter { it.isVideo }
                        }.getOrNull()
                    }
                    if (sessionId == openSessionId && !parentVideos.isNullOrEmpty()) {
                        val idx = parentVideos.indexOfFirst { it.uri == file.uri }
                        if (idx >= 0) {
                            playbackPlaylist = parentVideos
                            playbackPlaylistIndex = idx
                            _uiState.update {
                                it.copy(
                                    hasPreviousVideo = idx > 0,
                                    hasNextVideo = idx < parentVideos.lastIndex,
                                )
                            }
                        }
                    }
                }
            }
            val mediaKey = AstraDatabase.buildMediaKey(file.uri, file.sizeBytes)
            // Fast local SQLite read only (~1-2 ms); NEVER block openMedia() on a network metadata probe!
            val (resumeMs, savedDecision) = withContext(Dispatchers.IO) {
                val resume = database.getHistoryItem(mediaKey)?.let { item ->
                    if (item.durationMs > 0L && item.positionMs in 5_000L..(item.durationMs - 10_000L)) {
                        item.positionMs
                    } else {
                        0L
                    }
                } ?: 0L
                val fileOverride = database.getVrOverrideForFile(file.uri, file.sizeBytes)
                val resolved = when {
                    fileOverride != null -> VrFormatDecision(
                        spec = fileOverride,
                        source = DetectionSource.USER_MEMORY,
                        confidence = 1.0f,
                        reason = "已应用上次手动保存的播放模式",
                    )
                    file.parentUri != null -> database.getDirVrOverride(file.parentUri)?.let { dirSpec ->
                        VrFormatDecision(
                            spec = dirSpec,
                            source = DetectionSource.DIRECTORY_MEMORY,
                            confidence = 0.99f,
                            reason = "已应用当前目录记住的默认播放模式",
                        )
                    }
                    else -> null
                }
                resume to resolved
            }
            if (sessionId != openSessionId) return@launch

            val initialDecision = savedDecision ?: fastDecision

            if (resumeMs > 0L || (savedDecision != null && savedDecision != fastDecision)) {
                _progressFlow.value = PlaybackProgressState(positionMs = resumeMs, durationMs = 0L, bufferedMs = 0L)
                _uiState.update {
                    it.copy(
                        positionMs = resumeMs,
                        vrDecision = initialDecision,
                        vrBannerMessage = initialDecision.spec.displayLabel,
                        meshRevision = if (savedDecision != null && savedDecision.spec != fastDecision.spec) it.meshRevision + 1 else it.meshRevision,
                    )
                }
            }

            if (file.isAstv) {
                engine.stop()
                engine.detachActiveVideoEntity()
                val parsed = withContext(Dispatchers.IO) {
                    runCatching {
                        vfsRegistry.openRandomAccessLightweight(file.uri).use { stream ->
                            AstvFileHeader.open(stream)
                        }
                    }
                }
                if (sessionId != openSessionId) return@launch
                val header = parsed.getOrNull()
                if (header == null) {
                    val errMsg = parsed.exceptionOrNull()?.message ?: "解析 ASTV 索引头失败"
                    _uiState.update {
                        it.copy(
                            playbackState = EnginePlaybackState.ERROR,
                            playbackError = "ASTV 文件解析失败: $errMsg",
                        )
                    }
                    return@launch
                }
                val astvSpec = VrFormatSpec(
                    projection = header.projection,
                    stereoLayout = header.stereoLayout,
                )
                val astvDecision = VrFormatDecision(
                    spec = astvSpec,
                    source = DetectionSource.CONTAINER_METADATA,
                    confidence = 1.0f,
                    reason = "ASTV ${header.sourceWidth}x${header.sourceHeight} (${header.tiles.size}T PTS-Lock)",
                )
                val resK = ((header.sourceWidth + 512) / 1024).coerceAtLeast(4)
                _uiState.update {
                    it.copy(
                        videoWidth = header.sourceWidth,
                        videoHeight = header.sourceHeight,
                        vrDecision = astvDecision,
                        vrBannerMessage = "ASTV ${resK}K 眼动热切 · ${header.tiles.size}片",
                        meshRevision = it.meshRevision + 1,
                    )
                }
                immersiveVideoEntity?.let { dome ->
                    tiledEngine.attachStageEntities(dome, immersiveTileEntities)
                }
                tiledEngine.setVolume(_uiState.value.volume)
                tiledEngine.setPlaybackSpeed(_uiState.value.playbackSpeed)
                tiledEngine.openAstvMedia(file.uri, header, startPositionMs = 0L)
                return@launch
            }

            if (file.isTiledManifest) {
                engine.stop()
                engine.detachActiveVideoEntity()
                val parsed = withContext(Dispatchers.IO) {
                    runCatching {
                        val bytes = vfsRegistry.readSmallFile(file.uri)
                        TiledManifest.parse(bytes.toString(Charsets.UTF_8))
                    }
                }
                if (sessionId != openSessionId) return@launch
                val manifest = parsed.getOrNull()
                if (manifest == null) {
                    val errMsg = parsed.exceptionOrNull()?.message ?: "解析切片清单失败"
                    _uiState.update {
                        it.copy(
                            playbackState = EnginePlaybackState.ERROR,
                            playbackError = "切片包解析失败: $errMsg",
                        )
                    }
                    return@launch
                }
                val tiledSpec = VrFormatSpec(
                    projection = manifest.projection,
                    stereoLayout = manifest.stereoLayout,
                )
                val tiledDecision = VrFormatDecision(
                    spec = tiledSpec,
                    source = DetectionSource.CONTAINER_METADATA,
                    confidence = 1.0f,
                    reason = "Astra Tiled ${manifest.sourceWidth}x${manifest.sourceHeight} (${manifest.gridCols}x${manifest.gridRows})",
                )
                _uiState.update {
                    it.copy(
                        videoWidth = manifest.sourceWidth,
                        videoHeight = manifest.sourceHeight,
                        vrDecision = tiledDecision,
                        vrBannerMessage = "12K 眼动切片 · ${manifest.gridCols}×${manifest.gridRows}",
                        meshRevision = it.meshRevision + 1,
                    )
                }
                immersiveVideoEntity?.let { dome ->
                    tiledEngine.attachStageEntities(dome, immersiveTileEntities)
                }
                tiledEngine.setVolume(_uiState.value.volume)
                tiledEngine.setPlaybackSpeed(_uiState.value.playbackSpeed)
                tiledEngine.openTiledMedia(file.uri, manifest, startPositionMs = 0L)
                return@launch
            }

            tiledEngine.stop()
            val preferMvHevc = initialDecision.spec.stereoLayout == com.astra.player.model.StereoLayout.MV_HEVC
            engine.openMedia(
                file.uri,
                startPositionMs = resumeMs,
                preferMvHevc = preferMvHevc,
                titleHint = file.name,
            )
            engine.setVolume(_uiState.value.volume)
            engine.setPlaybackSpeed(_uiState.value.playbackSpeed)
            rebindActiveVideoEntity()

            // Safety valve: if first frame hasn't arrived within 1.5s (e.g. MV-HEVC / slow stream),
            // allow background 20-frame scrub strip extraction for the active video to start.
            launch {
                delay(1_500L)
                if (sessionId == openSessionId) {
                    previewManager.setPausedForOpening(false)
                    previewManager.prioritizeForPlayback(file, _uiState.value.vrDecision.spec.stereoLayout)
                }
            }

            // Non-blocking background L1 container metadata probe (MP4 st3d/sv3d/GSpherical, MKV StereoMode)
            // reuses ExoPlayer's already-pinned ReadAheadRingStream for network sources (zero extra SMB open!).
            if (savedDecision == null) {
                launch {
                    delay(180L)
                    if (sessionId != openSessionId) return@launch
                    val l1Decision = withContext(Dispatchers.IO) {
                        val shared = engine.getActiveStreamIfMatching(file.uri)
                        if (shared != null) {
                            vrDetector.probeContainerMetadataAsync(file, parentFolderName, shared)
                        } else if (file.protocol == SourceProtocol.LOCAL) {
                            runCatching {
                                vfsRegistry.openRandomAccessLightweight(file.uri).use { localStream ->
                                    vrDetector.probeContainerMetadataAsync(file, parentFolderName, localStream)
                                }
                            }.getOrNull()
                        } else {
                            null
                        }
                    }
                    if (sessionId == openSessionId && l1Decision != null) {
                        val current = _uiState.value.vrDecision
                        if (
                            current.source != DetectionSource.USER_MEMORY &&
                            current.source != DetectionSource.DIRECTORY_MEMORY &&
                            l1Decision.spec != current.spec
                        ) {
                            _uiState.update {
                                it.copy(
                                    vrDecision = l1Decision,
                                    vrBannerMessage = l1Decision.spec.displayLabel,
                                    meshRevision = it.meshRevision + 1,
                                )
                            }
                            if (l1Decision.spec.stereoLayout == com.astra.player.model.StereoLayout.MV_HEVC) {
                                engine.switchBackendIfNeeded(wantMvHevc = true)
                            }
                            rebindActiveVideoEntity()
                        }
                    }
                }
            }

            launch {
                val matchedSubs = subtitleManager.discoverExternalSubtitles(file, siblings)
                if (sessionId != openSessionId) return@launch
                _uiState.update { it.copy(externalSubtitles = matchedSubs) }
                if (matchedSubs.isNotEmpty() && !userSelectedSubtitleInSession) {
                    val curActive = _uiState.value.activeSubtitle
                    if (curActive == null || curActive.sourceType == SubtitleSourceType.EMBEDDED_TRACK) {
                        selectSubtitle(matchedSubs.first(), isUserSelection = false)
                    }
                }
            }
        }
    }

    fun openFromHistory(item: PlaybackHistoryItem) {
        val vf = VirtualFile(
            uri = item.uri,
            name = item.title,
            parentUri = item.parentUri,
            protocol = item.protocol,
            isDirectory = false,
            sizeBytes = item.sizeBytes,
            serverId = item.serverId,
            streamUrl = item.streamUrl,
        )
        openVideo(vf)
    }

    fun resolveRememberedSpecForEntry(
        file: VirtualFile,
        fileOverrides: Map<String, VrFormatSpec> = _uiState.value.savedFileVrOverrides,
        dirOverrides: Map<String, VrFormatSpec> = _uiState.value.savedDirVrOverrides,
    ): VrFormatSpec? {
        return resolvePersistedMemorySync(file, fileOverrides, dirOverrides)?.spec
    }

    private fun recordFrequentDirectoryPlay(file: VirtualFile, fallbackTitle: String?) {
        val rawParent = file.parentUri ?: return
        val dirUri = AstraDatabase.normalizeDirUri(rawParent)
        if (dirUri.isBlank()) return
        val curState = _uiState.value
        val dirName = if (curState.currentDirUri != null &&
            AstraDatabase.normalizeDirUri(curState.currentDirUri) == dirUri &&
            curState.currentDirTitle.isNotBlank()
        ) {
            curState.currentDirTitle
        } else {
            fallbackTitle?.takeIf { it.isNotBlank() }
                ?: dirUri.substringAfterLast('/').ifBlank { file.protocol.displayName }
        }
        scope.launch {
            val updated = withContext(Dispatchers.IO) {
                database.recordDirectoryVideoPlay(
                    dirUri = dirUri,
                    name = dirName,
                    protocol = file.protocol,
                    serverId = file.serverId,
                )
                database.getFrequentDirs(limit = 15)
            }
            _uiState.update { it.copy(frequentDirs = updated) }
        }
    }

    private fun resolvePersistedMemorySync(
        file: VirtualFile,
        fileOverrides: Map<String, VrFormatSpec> = _uiState.value.savedFileVrOverrides,
        dirOverrides: Map<String, VrFormatSpec> = _uiState.value.savedDirVrOverrides,
    ): VrFormatDecision? {
        val exactKey = AstraDatabase.buildMediaKey(file.uri, file.sizeBytes)
        val fileSpec = fileOverrides[exactKey]
            ?: fileOverrides[file.uri]
            ?: fileOverrides.entries.firstOrNull { it.key.startsWith("${file.uri}#") }?.value
        if (fileSpec != null) {
            return VrFormatDecision(
                spec = fileSpec,
                source = DetectionSource.USER_MEMORY,
                confidence = 1.0f,
                reason = "已应用上次手动保存的播放模式",
            )
        }
        val dirKey = file.parentUri?.let { AstraDatabase.normalizeDirUri(it) }
        val dirSpec = dirKey?.let { dirOverrides[it] }
        if (dirSpec != null) {
            return VrFormatDecision(
                spec = dirSpec,
                source = DetectionSource.DIRECTORY_MEMORY,
                confidence = 0.99f,
                reason = "已应用当前目录记住的默认播放模式",
            )
        }
        return null
    }

    fun applyManualVrFormat(spec: VrFormatSpec) {
        val file = _uiState.value.currentFile
        val decision = VrFormatDecision(
            spec = spec,
            source = DetectionSource.USER_MEMORY,
            confidence = 1.0f,
            reason = "用户手动设置",
        )
        val mediaKey = file?.let { AstraDatabase.buildMediaKey(it.uri, it.sizeBytes) }
        _uiState.update { state ->
            val updatedFileMap = if (mediaKey != null) {
                state.savedFileVrOverrides + (mediaKey to spec)
            } else {
                state.savedFileVrOverrides
            }
            state.copy(
                vrDecision = decision,
                vrBannerMessage = spec.displayLabel,
                meshRevision = state.meshRevision + 1,
                savedFileVrOverrides = updatedFileMap,
            )
        }
        if (file != null) {
            scope.launch(Dispatchers.IO) {
                vrDetector.saveUserOverride(file, spec)
            }
        }
        engine.updateEnhanceStereoLayout(spec.stereoLayout)
        engine.switchBackendIfNeeded(wantMvHevc = spec.stereoLayout == com.astra.player.model.StereoLayout.MV_HEVC)
        rebindActiveVideoEntity()
    }

    /**
     * Toggles remembering the active playback format as the default for every video in the current
     * directory. When toggled off, clears the directory default without losing the active screen.
     */
    fun toggleDirectoryFormatMemory() {
        val state = _uiState.value
        val file = state.currentFile ?: return
        val dirUri = file.parentUri ?: return
        val normDir = AstraDatabase.normalizeDirUri(dirUri)
        val currentSpec = state.vrDecision.spec
        val alreadyRemembered = state.savedDirVrOverrides[normDir] == currentSpec

        if (alreadyRemembered) {
            _uiState.update { cur ->
                val nextDirs = cur.savedDirVrOverrides - normDir
                val nextDecision = if (cur.vrDecision.source == DetectionSource.DIRECTORY_MEMORY) {
                    cur.vrDecision.copy(source = DetectionSource.USER_MEMORY, reason = "已取消目录默认，保留当前文件记忆")
                } else {
                    cur.vrDecision
                }
                cur.copy(savedDirVrOverrides = nextDirs, vrDecision = nextDecision)
            }
            scope.launch(Dispatchers.IO) {
                vrDetector.clearDirectoryOverride(normDir)
            }
        } else {
            val decision = VrFormatDecision(
                spec = currentSpec,
                source = DetectionSource.DIRECTORY_MEMORY,
                confidence = 0.99f,
                reason = "已记住为当前目录默认播放模式",
            )
            _uiState.update { cur ->
                cur.copy(
                    savedDirVrOverrides = cur.savedDirVrOverrides + (normDir to currentSpec),
                    vrDecision = decision,
                    vrBannerMessage = "${currentSpec.displayLabel} · 目录已记忆",
                )
            }
            scope.launch(Dispatchers.IO) {
                vrDetector.saveDirectoryOverride(normDir, currentSpec)
            }
        }
    }

    /**
     * Clears persisted format memory for the active file (and its directory default if currently
     * inherited from the directory) and immediately re-runs automatic format detection.
     */
    fun resetCurrentVideoFormatMemory() {
        val state = _uiState.value
        val file = state.currentFile ?: return
        val dirUri = file.parentUri?.let { AstraDatabase.normalizeDirUri(it) }
        val clearDirToo = state.vrDecision.source == DetectionSource.DIRECTORY_MEMORY && dirUri != null
        val parentFolderName = state.navHistory.current?.title
            ?: file.parentUri?.trimEnd('/')?.substringAfterLast('/')
        val autoDecision = vrDetector.classifyFastSync(file, parentFolderName).let { base ->
            if (state.videoWidth > 0 && state.videoHeight > 0) {
                vrDetector.refineWithMedia3Format(base, state.videoWidth, state.videoHeight, 0)
            } else {
                base
            }
        }

        _uiState.update { cur ->
            val prunedFiles = cur.savedFileVrOverrides.filterKeys { k ->
                k != AstraDatabase.buildMediaKey(file.uri, file.sizeBytes) &&
                    k != file.uri &&
                    !k.startsWith("${file.uri}#")
            }
            val prunedDirs = if (clearDirToo && dirUri != null) {
                cur.savedDirVrOverrides - dirUri
            } else {
                cur.savedDirVrOverrides
            }
            cur.copy(
                savedFileVrOverrides = prunedFiles,
                savedDirVrOverrides = prunedDirs,
                vrDecision = autoDecision,
                vrBannerMessage = autoDecision.spec.displayLabel,
                meshRevision = cur.meshRevision + 1,
            )
        }

        scope.launch(Dispatchers.IO) {
            vrDetector.clearUserOverride(file)
            if (clearDirToo && dirUri != null) {
                vrDetector.clearDirectoryOverride(dirUri)
            }
        }
        engine.switchBackendIfNeeded(wantMvHevc = autoDecision.spec.stereoLayout == com.astra.player.model.StereoLayout.MV_HEVC)
        rebindActiveVideoEntity()
    }

    fun currentUpperLimbRenderMode(): UpperLimbRenderMode =
        if (_uiState.value.hideHandsInStage) UpperLimbRenderMode.Hidden else UpperLimbRenderMode.Default

    fun setSortField(field: FileSortField) {
        updateSortSpec(_uiState.value.sortSpec.copy(field = field))
    }

    fun setSortDirection(direction: SortDirection) {
        updateSortSpec(_uiState.value.sortSpec.copy(direction = direction))
    }

    private fun updateSortSpec(nextSpec: FileSortSpec) {
        if (_uiState.value.sortSpec == nextSpec) return
        playerPrefs.edit()
            .putString(KEY_SORT_FIELD, nextSpec.field.name)
            .putString(KEY_SORT_DIRECTION, nextSpec.direction.name)
            .apply()
        val reordered = FileSorter.sortEntries(_uiState.value.entries, nextSpec)
        val activeUri = _uiState.value.currentFile?.uri
        if (playbackPlaylist.isNotEmpty()) {
            playbackPlaylist = FileSorter.sortEntries(playbackPlaylist, nextSpec)
            if (activeUri != null) {
                val newIdx = playbackPlaylist.indexOfFirst { it.uri == activeUri }
                if (newIdx >= 0) {
                    playbackPlaylistIndex = newIdx
                }
            }
        }
        val hasPrev = playbackPlaylistIndex > 0
        val hasNext = playbackPlaylistIndex in 0 until (playbackPlaylist.size - 1)
        scrollMemory.clearDirectoryScopes()
        _uiState.update { state ->
            state.copy(
                sortSpec = nextSpec,
                sortResetToken = state.sortResetToken + 1,
                entries = reordered,
                hasPreviousVideo = hasPrev,
                hasNextVideo = hasNext,
            )
        }
        val dirUri = _uiState.value.currentDirUri
        if (dirUri != null && reordered.isNotEmpty()) {
            previewManager.prioritizeVisibleVideos(dirUri, reordered.filter { it.isVideo }.take(12))
        }
    }

    fun setHideHandsInStage(hidden: Boolean) {
        if (_uiState.value.hideHandsInStage == hidden) return
        _uiState.update { it.copy(hideHandsInStage = hidden) }
        playerPrefs.edit().putBoolean(KEY_HIDE_HANDS_IN_STAGE, hidden).apply()
    }

    fun setViewOrientationLocked(locked: Boolean) {
        if (_uiState.value.isViewOrientationLocked == locked) return
        _uiState.update { it.copy(isViewOrientationLocked = locked) }
    }

    fun nudgeViewOrientation(deltaMetersX: Float, deltaMetersY: Float) {
        if (_uiState.value.isViewOrientationLocked) return
        _viewOrientationFlow.update { current ->
            StageViewTransform.applyDragDelta(
                current = current,
                deltaMetersX = deltaMetersX,
                deltaMetersY = deltaMetersY,
            )
        }
    }

    fun resetViewOrientation() {
        _viewOrientationFlow.value = StageViewOrientation()
    }

    fun setStereoDisparity(disparity: Float) {
        val clamped = StageViewTransform.clampStereoDisparity(disparity)
        if (_uiState.value.stereoDisparity == clamped) return
        _uiState.update { it.copy(stereoDisparity = clamped) }
        engine.setStereoDisparity(clamped)
    }

    fun setSpatialAudioMode(mode: AstraSpatialAudioMode) {
        val resolved = engine.setSpatialAudioMode(mode)
        _uiState.update {
            it.copy(
                spatialAudioMode = mode,
                spatialAudioFallbackHint = resolved.fallbackReason,
            )
        }
    }

    fun setVideoEnhance(enabled: Boolean, strength: Float = _uiState.value.videoSharpenStrength) {
        val clampedStrength = strength.coerceIn(0f, 1f)
        val layout = _uiState.value.vrDecision.spec.stereoLayout
        _uiState.update {
            it.copy(
                videoSharpenEnabled = enabled,
                videoSharpenStrength = clampedStrength,
            )
        }
        engine.setVideoEnhanceConfig(
            enabled = enabled,
            strength = clampedStrength,
            stereoLayout = layout,
        )
    }

    fun setStageImmersionRatio(ratio: Float) {
        val clamped = if (ratio.isFinite()) ratio.coerceIn(0f, 1f) else 1f
        val isPassthrough = clamped < StageViewTransform.OPAQUE_IMMERSION_THRESHOLD
        _uiState.update { state ->
            val rememberedPassthrough = if (isPassthrough) clamped else state.lastPassthroughImmersionRatio
            state.copy(
                stageImmersionRatio = clamped,
                lastPassthroughImmersionRatio = rememberedPassthrough,
                usePassthroughInStage = isPassthrough,
                requestedPassthrough = isPassthrough,
            )
        }
    }

    fun togglePassthroughMode(enablePassthrough: Boolean) {
        val targetRatio = if (enablePassthrough) {
            _uiState.value.lastPassthroughImmersionRatio.coerceIn(0f, 0.85f)
        } else {
            1.0f
        }
        setStageImmersionRatio(targetRatio)
    }

    private var isSwitchingStageStyle = false
    private var isClosingOldStageForSwitch = false
    private var isExitingStage = false
    private var pendingStageDisposeSignal: CompletableDeferred<Unit>? = null

    fun isSwitchingStageStyle(): Boolean = isSwitchingStageStyle

    fun isExitingStage(): Boolean = isExitingStage

    fun onImmersiveStageMounted(entity: Entity, tileEntities: List<Entity> = emptyList()) {
        val prev = immersiveVideoEntity
        if (prev != null && prev !== entity) {
            engine.detachVideoFromEntity(prev)
        }
        engine.detachVideoFromEntity(planarVideoEntity)
        immersiveVideoEntity = entity
        immersiveTileEntities = tileEntities
        tiledEngine.attachStageEntities(entity, tileEntities)
        if (!_uiState.value.isImmersiveStageOpen) {
            _uiState.update { it.copy(isImmersiveStageOpen = true) }
        }
        if (!isClosingOldStageForSwitch && !isExitingStage) {
            rebindActiveVideoEntity()
        }
    }

    fun onImmersiveStageDisposed(entity: Entity) {
        if (tiledEngine.isActive()) {
            tiledEngine.detachStageEntities()
        }
        engine.detachVideoFromEntity(entity)
        if (immersiveVideoEntity === entity) {
            immersiveVideoEntity = null
            immersiveTileEntities = emptyList()
        }
        pendingStageDisposeSignal?.complete(Unit)
        ensureMainWindowRestoredOnStageDispose()
    }

    fun updateTiledStageTransform(orientation: StageViewOrientation) {
        if (tiledEngine.isActive()) {
            tiledEngine.updateTransform(orientation)
        }
    }

    fun toggleTiledOverlayVisible() {
        tiledEngine.setTilesVisible(!tiledDiagnosticsFlow.value.tilesVisible)
    }

    fun toggleTiledFrozen() {
        tiledEngine.setTilesFrozen(!tiledDiagnosticsFlow.value.tilesFrozen)
    }

    fun toggleTiledFeather() {
        tiledEngine.setFeatherEnabled(!tiledDiagnosticsFlow.value.featherEnabled)
    }

    fun toggleTiledDebugOverlay() {
        tiledEngine.setDebugOverlayEnabled(!tiledDiagnosticsFlow.value.debugOverlayEnabled)
    }

    fun exitImmersiveStage(stageNavigator: SpatialNavigator?, closePlayer: Boolean) {
        if (isExitingStage || isSwitchingStageStyle) return
        scope.launch {
            isExitingStage = true
            try {
                engine.detachActiveVideoEntity()
                val mainNav = mainWindowNavigator
                val restoredById = runCatching {
                    stageNavigator?.restoreWindowContainer(MAIN_WINDOW_ID) ?: false
                }.getOrDefault(false)
                if (!restoredById) {
                    runCatching { mainNav?.restoreWindowContainer(MAIN_WINDOW_ID) }
                    runCatching { mainNav?.restoreWindowContainer() }
                }
                Log.i(TAG, "exitImmersiveStage restoredById=$restoredById closePlayer=$closePlayer")
                delay(80L)
                runCatching { (stageNavigator ?: mainNav)?.closeStage() }
                setImmersiveStageOpen(false)
                if (closePlayer) {
                    closePlayer()
                }
            } finally {
                isExitingStage = false
            }
        }
    }

    fun ensureMainWindowRestoredOnStageDispose() {
        if (isSwitchingStageStyle) return
        if (_uiState.value.isImmersiveStageOpen) {
            runCatching { mainWindowNavigator?.restoreWindowContainer(MAIN_WINDOW_ID) }
            runCatching { mainWindowNavigator?.restoreWindowContainer() }
            closePlayer()
        }
    }

    fun switchImmersiveStageStyle(stageNavigator: SpatialNavigator?, passthrough: Boolean) {
        if (isExitingStage) return
        // With StageStyle.Mixed + zero-flicker 360° dimming shells, passthrough switches instantaneously
        // with zero Stage restart or playback interruption.
        togglePassthroughMode(passthrough)
        val _ignored = stageNavigator
    }

    fun requestStageStyleSwitch(passthrough: Boolean) {
        _uiState.update {
            it.copy(
                stageSwitchRequestToken = it.stageSwitchRequestToken + 1,
                requestedPassthrough = passthrough,
            )
        }
    }

    /**
     * Requests the long-lived DefaultWindowContainer to restore itself before closing the Stage,
     * so exiting video playback reliably returns to the library (or planar player) instead of
     * leaving the main window minimized.
     */
    fun requestStageExit(closePlayer: Boolean) {
        _uiState.update {
            it.copy(
                stageExitRequestToken = it.stageExitRequestToken + 1,
                stageExitClosePlayer = closePlayer,
            )
        }
    }

    fun setImmersiveStageOpen(open: Boolean, passthrough: Boolean = _uiState.value.usePassthroughInStage) {
        _uiState.update {
            it.copy(
                isImmersiveStageOpen = open,
                usePassthroughInStage = passthrough,
                meshRevision = it.meshRevision + 1,
            )
        }
        rebindActiveVideoEntity()
    }

    fun rebindActiveVideoEntity() {
        if (isClosingOldStageForSwitch || isExitingStage) return
        val state = _uiState.value
        val spec = state.vrDecision.spec
        if (tiledEngine.isActive()) {
            tiledEngine.setForce2D(spec.force2D)
            val dome = immersiveVideoEntity
            if (dome != null) {
                tiledEngine.attachStageEntities(dome, immersiveTileEntities)
            }
            return
        }
        if (state.isImmersiveStageOpen) {
            val dome = immersiveVideoEntity
            if (dome != null) {
                engine.attachVideoToEntity(
                    entity = dome,
                    spec = spec,
                    screenWidthMeters = 3.6f,
                    domeRadiusMeters = 18f,
                )
            }
        } else {
            val panel = planarVideoEntity
            if (panel != null && !spec.projection.isImmersive) {
                engine.attachVideoToEntity(
                    entity = panel,
                    spec = spec,
                    screenWidthMeters = 1.15f,
                    domeRadiusMeters = 0.55f,
                )
            }
        }
    }

    fun selectSubtitle(track: SubtitleTrackInfo?, isUserSelection: Boolean = true) {
        if (isUserSelection) {
            userSelectedSubtitleInSession = true
        }
        subtitleLoadJob?.cancel()
        val selectGen = ++subtitleSelectGeneration
        val sessionSnapshot = openSessionId
        subtitleLoadJob = scope.launch {
            if (track == null) {
                subtitleManager.selectEmbeddedOrOff(null)
                engine.selectEmbeddedSubtitleTrack(null)
                embeddedCueText = null
                _uiState.update { it.copy(activeSubtitle = null, activeSubtitleText = null) }
                return@launch
            }

            when (track.sourceType) {
                SubtitleSourceType.EXTERNAL_SIDECAR -> {
                    engine.selectEmbeddedSubtitleTrack(null)
                    embeddedCueText = null
                    try {
                        val loaded = subtitleManager.loadExternalTrack(
                            track = track,
                            charsetOverride = _uiState.value.subtitleConfig.charsetOverride,
                        )
                        if (selectGen != subtitleSelectGeneration || sessionSnapshot != openSessionId) {
                            return@launch
                        }
                        val updatedList = _uiState.value.externalSubtitles.map {
                            if (it.id == loaded.id) loaded else it
                        }
                        val posNow = engine.getCurrentPositionMs()
                        _uiState.update {
                            it.copy(
                                externalSubtitles = updatedList,
                                activeSubtitle = loaded,
                                activeSubtitleText = subtitleManager.getActiveExternalCueText(
                                    posNow,
                                    it.subtitleConfig,
                                ),
                            )
                        }
                    } catch (t: Throwable) {
                        Log.e(TAG, "Failed to load subtitle ${track.title}", t)
                    }
                }
                SubtitleSourceType.EMBEDDED_TRACK -> {
                    subtitleManager.selectEmbeddedOrOff(track)
                    engine.selectEmbeddedSubtitleTrack(track)
                    _uiState.update {
                        it.copy(
                            activeSubtitle = track,
                            activeSubtitleText = if (it.subtitleConfig.enabled) embeddedCueText else null,
                        )
                    }
                }
            }
        }
    }

    fun updateSubtitleConfig(transform: (SubtitleRenderConfig) -> SubtitleRenderConfig) {
        val prev = _uiState.value.subtitleConfig
        val next = transform(prev)
        val charsetChanged = prev.charsetOverride != next.charsetOverride
        var updatedActive = _uiState.value.activeSubtitle
        if (charsetChanged && updatedActive?.sourceType == SubtitleSourceType.EXTERNAL_SIDECAR) {
            updatedActive = subtitleManager.redecodeCurrent(next.charsetOverride)
        }
        val posNow = engine.getCurrentPositionMs()
        _uiState.update { state ->
            val liveText = when {
                !next.enabled -> null
                updatedActive?.sourceType == SubtitleSourceType.EXTERNAL_SIDECAR ->
                    subtitleManager.getActiveExternalCueText(posNow, next)
                updatedActive?.sourceType == SubtitleSourceType.EMBEDDED_TRACK -> embeddedCueText
                else -> null
            }
            state.copy(
                subtitleConfig = next,
                activeSubtitle = updatedActive,
                activeSubtitleText = liveText,
            )
        }
    }

    fun selectAudioTrack(track: AudioTrackInfo) {
        engine.selectAudioTrack(track)
        _uiState.update { state ->
            state.copy(audioTracks = state.audioTracks.map { it.copy(selected = it.id == track.id) })
        }
    }

    fun togglePlayPause() {
        if (tiledEngine.isActive()) tiledEngine.togglePlayPause() else engine.togglePlayPause()
    }

    fun seekTo(ms: Long) {
        if (_uiState.value.activeSubtitle?.sourceType == SubtitleSourceType.EMBEDDED_TRACK) {
            embeddedCueText = null
        }
        if (tiledEngine.isActive()) tiledEngine.seekTo(ms) else engine.seekTo(ms)
        updatePositionAndSubtitlePreview(ms)
    }

    fun beginScrubbing(startPositionMs: Long, durationMs: Long) {
        previewManager.setPausedForScrubbing(true)
        if (_uiState.value.activeSubtitle?.sourceType == SubtitleSourceType.EMBEDDED_TRACK) {
            embeddedCueText = null
        }
        if (tiledEngine.isActive()) tiledEngine.beginScrubbing() else engine.beginScrubbing()
        _scrubPreviewFlow.value = ScrubPreviewState(
            isScrubbing = true,
            startPositionMs = startPositionMs,
            targetPositionMs = startPositionMs,
            durationMs = durationMs,
        )
    }

    fun updateScrubPosition(ms: Long) {
        if (tiledEngine.isActive()) tiledEngine.updateScrubPosition(ms) else engine.updateScrubPosition(ms)
        _scrubPreviewFlow.update { it.copy(isScrubbing = true, targetPositionMs = ms) }
        updatePositionAndSubtitlePreview(ms)
    }

    fun endScrubbing(finalMs: Long) {
        if (_uiState.value.activeSubtitle?.sourceType == SubtitleSourceType.EMBEDDED_TRACK) {
            embeddedCueText = null
        }
        if (tiledEngine.isActive()) tiledEngine.endScrubbing(finalMs) else engine.endScrubbing(finalMs)
        _scrubPreviewFlow.value = ScrubPreviewState(isScrubbing = false)
        previewManager.setPausedForScrubbing(false)
        updatePositionAndSubtitlePreview(finalMs)
    }

    private fun updatePositionAndSubtitlePreview(ms: Long) {
        _progressFlow.update { it.copy(positionMs = ms) }
        val state = _uiState.value
        val liveSub = when {
            !state.subtitleConfig.enabled -> null
            state.activeSubtitle?.sourceType == SubtitleSourceType.EXTERNAL_SIDECAR ->
                subtitleManager.getActiveExternalCueText(ms, state.subtitleConfig)
            state.activeSubtitle?.sourceType == SubtitleSourceType.EMBEDDED_TRACK -> embeddedCueText
            else -> null
        }
        if (liveSub != state.activeSubtitleText) {
            _uiState.update { it.copy(activeSubtitleText = liveSub) }
        }
    }

    fun seekRelative(deltaMs: Long) {
        val cur = if (tiledEngine.isActive()) tiledEngine.getCurrentPositionMs() else engine.getCurrentPositionMs()
        seekTo((cur + deltaMs).coerceAtLeast(0L))
    }

    fun playNextVideo(): Boolean {
        stopHoldSpeed()
        if (playbackPlaylistIndex < 0 || playbackPlaylistIndex >= playbackPlaylist.lastIndex) {
            return false
        }
        persistPlaybackProgress()
        val nextFile = playbackPlaylist[playbackPlaylistIndex + 1]
        openVideo(nextFile, cachedSiblings = playbackPlaylist)
        return true
    }

    fun playPreviousVideo(): Boolean {
        stopHoldSpeed()
        if (playbackPlaylistIndex > 0 && playbackPlaylistIndex < playbackPlaylist.size) {
            persistPlaybackProgress()
            val prevFile = playbackPlaylist[playbackPlaylistIndex - 1]
            openVideo(prevFile, cachedSiblings = playbackPlaylist)
            return true
        }
        return false
    }

    fun setVolume(vol: Float) {
        val clamped = vol.coerceIn(0f, 1f)
        if (tiledEngine.isActive()) tiledEngine.setVolume(clamped) else engine.setVolume(clamped)
        _uiState.update { it.copy(volume = clamped) }
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 4.0f)
        preHoldSpeed = clamped
        if (_uiState.value.holdSpeedMode == HoldSpeedMode.NONE) {
            if (tiledEngine.isActive()) tiledEngine.setPlaybackSpeed(clamped) else engine.setPlaybackSpeed(clamped)
        }
        _uiState.update { it.copy(playbackSpeed = clamped) }
    }

    /**
     * Long-press Next button: temporarily boosts playback to 4.0x while held, restoring the
     * user's prior speed and play/pause state immediately upon release.
     */
    fun startHoldForward2x() {
        if (_uiState.value.holdSpeedMode == HoldSpeedMode.FORWARD_2X) return
        stopHoldSpeed()
        preHoldSpeed = _uiState.value.playbackSpeed
        preHoldWasPlaying = engine.isPlaying()
        _uiState.update { it.copy(holdSpeedMode = HoldSpeedMode.FORWARD_2X) }
        engine.setPlaybackSpeed(HOLD_SPEED_MULTIPLIER)
        if (!preHoldWasPlaying) {
            engine.play()
        }
    }

    /**
     * Long-press Rewind button: smoothly scrubs backwards at 2.0x real-time rate using the
     * frame-rendered ScrubSeekCoalescer so frames update continuously on screen while held,
     * restoring normal playback & audio immediately upon release.
     */
    fun startHoldRewind2x() {
        if (_uiState.value.holdSpeedMode == HoldSpeedMode.REWIND_2X) return
        stopHoldSpeed()
        preHoldSpeed = _uiState.value.playbackSpeed
        preHoldWasPlaying = engine.isPlaying()
        val startPos = engine.getCurrentPositionMs()
        holdRewindCurrentMs = startPos
        val startElapsed = android.os.SystemClock.elapsedRealtime()
        _uiState.update { it.copy(holdSpeedMode = HoldSpeedMode.REWIND_2X) }
        previewManager.setPausedForScrubbing(true)
        engine.beginScrubbing()
        holdRewindJob = scope.launch {
            while (isActive && _uiState.value.holdSpeedMode == HoldSpeedMode.REWIND_2X) {
                val elapsedMs = (android.os.SystemClock.elapsedRealtime() - startElapsed).coerceAtLeast(0L)
                val targetMs = (startPos - (elapsedMs * HOLD_SPEED_MULTIPLIER).toLong()).coerceAtLeast(0L)
                holdRewindCurrentMs = targetMs
                engine.updateScrubPosition(targetMs)
                updatePositionAndSubtitlePreview(targetMs)
                if (targetMs <= 0L) break
                delay(HOLD_REWIND_TICK_MS)
            }
        }
    }

    fun stopHoldSpeed() {
        val mode = _uiState.value.holdSpeedMode
        holdRewindJob?.cancel()
        holdRewindJob = null
        if (mode == HoldSpeedMode.NONE) return
        _uiState.update { it.copy(holdSpeedMode = HoldSpeedMode.NONE) }
        when (mode) {
            HoldSpeedMode.FORWARD_2X -> {
                engine.setPlaybackSpeed(preHoldSpeed)
                if (!preHoldWasPlaying) {
                    engine.pause()
                }
            }
            HoldSpeedMode.REWIND_2X -> {
                engine.endScrubbing(holdRewindCurrentMs)
                previewManager.setPausedForScrubbing(false)
                engine.setPlaybackSpeed(preHoldSpeed)
                updatePositionAndSubtitlePreview(holdRewindCurrentMs)
            }
            HoldSpeedMode.NONE -> Unit
        }
    }

    fun closePlayer() {
        stopHoldSpeed()
        openVideoJob?.cancel()
        openVideoJob = null
        openSessionId++
        persistPlaybackProgress()
        tickJob?.cancel()
        tickJob = null
        previewManager.setPausedForOpening(false)
        previewManager.setPausedForScrubbing(false)
        previewManager.clearPlaybackPriority()
        _scrubPreviewFlow.value = ScrubPreviewState(isScrubbing = false)
        subtitleLoadJob?.cancel()
        subtitleLoadJob = null
        subtitleSelectGeneration++
        userSelectedSubtitleInSession = false
        embeddedCueText = null
        tiledEngine.stop()
        engine.stop()
        subtitleManager.clear()
        _progressFlow.value = PlaybackProgressState()
        _viewOrientationFlow.value = StageViewOrientation()
        engine.setStereoDisparity(0f)
        _uiState.update {
            it.copy(
                isPlayerOpen = false,
                isImmersiveStageOpen = false,
                isViewOrientationLocked = true,
                usePassthroughInStage = false,
                stageImmersionRatio = 1.0f,
                stereoDisparity = 0f,
                spatialAudioFallbackHint = null,
                currentFile = null,
                activeSubtitleText = null,
                playbackError = null,
            )
        }
        refreshSavedMetadata()
    }

    private var backgroundLockJob: Job? = null
    private var backgroundedAtElapsedMs: Long = -1L

    fun onProcessBackgrounded() {
        backgroundLockJob?.cancel()
        backgroundLockJob = scope.launch {
            // Debounce 1.5s so container transitions (AstraMainWindow <-> ASTRA_IMMERSIVE_STAGE)
            // never register as leaving the application.
            delay(1_500L)
            if (isSwitchingStageStyle || isExitingStage) return@launch
            backgroundedAtElapsedMs = SystemClock.elapsedRealtime()
            onAppBackgrounded()
        }
    }

    fun refreshLocalPermissionState(refreshIfChanged: Boolean = true) {
        val snap = StoragePermissions.checkSnapshot(appContext)
        val prev = _uiState.value
        val changed = snap.hasMediaReadPermission != prev.hasLocalMediaPermission ||
            snap.hasAllFilesPermission != prev.hasAllFilesPermission
        if (changed) {
            _uiState.update {
                it.copy(
                    hasLocalMediaPermission = snap.hasMediaReadPermission,
                    hasAllFilesPermission = snap.hasAllFilesPermission,
                )
            }
        }
        if (refreshIfChanged &&
            prev.activeDestination == SidebarDestination.LOCAL &&
            (changed || (snap.hasMediaReadPermission && prev.entries.isEmpty()))
        ) {
            if (prev.currentDirUri != null) {
                refreshCurrentDirectory()
            } else {
                selectLocalSource()
            }
        }
    }

    fun onProcessForegrounded() {
        refreshLocalPermissionState(refreshIfChanged = true)
        backgroundLockJob?.cancel()
        backgroundLockJob = null
        val bgAt = backgroundedAtElapsedMs
        backgroundedAtElapsedMs = -1L
        val state = _uiState.value
        if (!state.isVaultEnabled || state.isAppLocked || bgAt <= 0L) return

        val policy = state.vaultAutoLockPolicy
        val shouldLock = when (policy) {
            VaultLockPolicy.LAUNCH_ONLY -> false
            VaultLockPolicy.IMMEDIATE -> true
            VaultLockPolicy.AFTER_1_MIN, VaultLockPolicy.AFTER_5_MIN -> {
                (SystemClock.elapsedRealtime() - bgAt) >= policy.timeoutMs
            }
        }
        if (shouldLock) {
            if (engine.isPlaying()) {
                engine.pause()
            }
            if (state.isImmersiveStageOpen) {
                requestStageExit(closePlayer = false)
            }
            _uiState.update { it.copy(isAppLocked = true) }
        }
    }

    fun onAppBackgrounded() {
        stopHoldSpeed()
        if (tiledEngine.isActive() && tiledEngine.isPlaying()) {
            tiledEngine.pause()
        }
        if (engine.isPlaying()) {
            engine.pause()
        }
        persistPlaybackProgress()
    }

    fun shutdown() {
        persistPlaybackProgress()
        tickJob?.cancel()
        browseJob?.cancel()
        probeJob?.cancel()
        discoverJob?.cancel()
        previewManager.shutdown()
        tiledEngine.release()
        runCatching { astvBridgeHttpProxy?.close() }
        runCatching { astvBridgeStreamHolder?.releaseAllAsync() }
        engine.release()
        smbProvider.close()
    }

    private fun startPlaybackTicker() {
        if (tickJob?.isActive == true) return
        tickJob = scope.launch {
            var ticks = 0
            while (isActive) {
                val isTiled = tiledEngine.isActive()
                val scrubbing = if (isTiled) tiledEngine.isScrubbing() else engine.isScrubbing()
                if (!scrubbing) {
                    val pos = if (isTiled) tiledEngine.getCurrentPositionMs() else engine.getCurrentPositionMs()
                    val dur = if (isTiled) tiledEngine.getDurationMs() else engine.getDurationMs()
                    val buf = if (isTiled) tiledEngine.getBufferedPositionMs() else engine.getBufferedPositionMs()
                    val prevProg = _progressFlow.value
                    val resolvedDur = if (dur > 0L) dur else prevProg.durationMs
                    _progressFlow.value = PlaybackProgressState(
                        positionMs = pos,
                        durationMs = resolvedDur,
                        bufferedMs = buf,
                    )

                    val state = _uiState.value
                    val liveSub = when {
                        !state.subtitleConfig.enabled -> null
                        state.activeSubtitle?.sourceType == SubtitleSourceType.EXTERNAL_SIDECAR ->
                            subtitleManager.getActiveExternalCueText(pos, state.subtitleConfig)
                        state.activeSubtitle?.sourceType == SubtitleSourceType.EMBEDDED_TRACK ->
                            embeddedCueText
                        else -> null
                    }
                    if (liveSub != state.activeSubtitleText) {
                        _uiState.update { it.copy(activeSubtitleText = liveSub) }
                    }
                    ticks++
                    if (ticks % 50 == 0) {
                        persistPlaybackProgress()
                    }
                }
                delay(100L)
            }
        }
    }

    private fun persistPlaybackProgress() {
        val file = _uiState.value.currentFile ?: return
        val pos = engine.getCurrentPositionMs()
        val dur = engine.getDurationMs()
        if (pos == lastSavedPosMs && pos == 0L) return
        lastSavedPosMs = pos
        val item = PlaybackHistoryItem(
            mediaKey = AstraDatabase.buildMediaKey(file.uri, file.sizeBytes),
            uri = file.uri,
            title = file.name,
            protocol = file.protocol,
            sizeBytes = file.sizeBytes,
            positionMs = pos,
            durationMs = dur,
            lastPlayedMs = System.currentTimeMillis(),
            serverId = file.serverId,
            parentUri = file.parentUri,
            streamUrl = file.streamUrl,
        )
        scope.launch(Dispatchers.IO) {
            runCatching { database.upsertHistory(item) }
        }
    }

    fun ensureAstvBridgeProxy(): LocalVfsHttpProxy {
        astvBridgeHttpProxy?.let { return it }
        val holder = astvBridgeStreamHolder ?: SharedStreamHolder().also { astvBridgeStreamHolder = it }
        return LocalVfsHttpProxy(vfsRegistry, holder).also { astvBridgeHttpProxy = it }
    }

    fun onCompanionAstvPlaybackResult(result: AstvPlaybackResult) {
        companionHandoffActive = false
        previewManager.setPausedForOpening(false)
        val dedupSig = "${result.mediaKey}:${result.lastPositionMs}:${result.exitReason}"
        synchronized(companionResultLock) {
            if (lastCompanionResultKey == dedupSig) return
            lastCompanionResultKey = dedupSig
        }
        val file = lastCompanionFile
        val uri = file?.uri ?: result.originalMediaUri
        val title = file?.name ?: uri.substringAfterLast('/').ifEmpty { "ASTV" }
        val proto = file?.protocol ?: VfsRegistry.detectProtocol(uri)
        val item = PlaybackHistoryItem(
            mediaKey = result.mediaKey,
            uri = uri,
            title = title,
            protocol = proto,
            sizeBytes = file?.sizeBytes ?: -1L,
            positionMs = result.lastPositionMs,
            durationMs = result.durationMs,
            lastPlayedMs = System.currentTimeMillis(),
            serverId = file?.serverId,
            parentUri = file?.parentUri,
            streamUrl = file?.streamUrl,
        )
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching { database.upsertHistory(item) }
            }
            refreshSavedMetadata()
        }
    }

    fun onHostActivityResumed() {
        if (companionHandoffActive) {
            companionHandoffActive = false
            previewManager.setPausedForOpening(false)
        }
    }

    fun debugLaunchLocalAstv(fileUri: String, forceBridgeHttp: Boolean, autoExitSec: Int, showHudOnStart: Boolean = false) {
        val cleanPath = fileUri.removePrefix("file://")
        val f = java.io.File(cleanPath)
        val sizeBytes = if (f.exists()) f.length() else -1L
        val vf = VirtualFile(
            uri = if (fileUri.startsWith("file://")) fileUri else android.net.Uri.fromFile(f).toString(),
            name = f.name.ifEmpty { "debug.astv" },
            parentUri = f.parentFile?.let { android.net.Uri.fromFile(it).toString() },
            protocol = SourceProtocol.LOCAL,
            isDirectory = false,
            sizeBytes = sizeBytes,
        )
        lastCompanionFile = vf
        val mediaKey = AstraDatabase.buildMediaKey(vf.uri, vf.sizeBytes)
        previewManager.setPausedForOpening(true)
        companionHandoffActive = true
        val launched = AstvXrHandoffController.launchCompanionPlayer(
            context = appContext,
            fileUri = vf.uri,
            protocol = SourceProtocol.LOCAL,
            mediaKey = mediaKey,
            title = vf.name,
            startPositionMs = 0L,
            loopEnabled = true,
            volume = _uiState.value.volume,
            playbackSpeed = _uiState.value.playbackSpeed,
            debugTileGrid = false,
            httpProxy = ensureAstvBridgeProxy(),
            forceBridgeHttp = forceBridgeHttp,
            autoExitSec = autoExitSec,
            showHudOnStart = showHudOnStart,
        )
        if (!launched) {
            companionHandoffActive = false
            previewManager.setPausedForOpening(false)
        }
    }

    companion object {
        private const val TAG = "PlayerController"
        const val MAIN_WINDOW_ID = "AstraMainWindow"
        const val IMMERSIVE_STAGE_ID = "ASTRA_IMMERSIVE_STAGE"
        private const val PLAYER_PREFS_NAME = "astra_player_prefs"
        private const val KEY_HIDE_HANDS_IN_STAGE = "hide_hands_in_stage_v1"
        private const val KEY_SORT_FIELD = "file_sort_field_v1"
        private const val KEY_SORT_DIRECTION = "file_sort_direction_v1"
        private const val KEY_LIBRARY_VIEW_MODE = "library_view_mode_v1"
        private const val KEY_LIST_THUMB_STYLE = "list_thumbnail_style_v1"
        private const val KEY_MULTI_FRAME_PREVIEW = "multi_frame_library_preview_v1"
        private const val KEY_PLAYBACK_SCRUB_PREVIEW = "playback_scrub_preview_v1"
        private const val KEY_SKIP_BLACK_COVER = "skip_black_cover_frames_v1"
        private const val KEY_ONBOARDING_VERSION = "onboarding_completed_version_v1"
        private const val KEY_PROMPTED_LIST_FILMSTRIP = "prompted_list_filmstrip_v1"
        private const val KEY_SHOWN_STAGE_TIP = "shown_stage_feature_tip_v1"
        private const val CURRENT_ONBOARDING_VERSION = 1
        const val HOLD_SPEED_MULTIPLIER = 4.0f
        private const val HOLD_REWIND_TICK_MS = 50L
    }
}
