package com.astra.player.preview

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Process
import android.util.Log
import android.util.LruCache
import com.astra.player.data.AstraDatabase
import com.astra.player.model.SourceProtocol
import com.astra.player.model.StereoLayout
import com.astra.player.model.VirtualFile
import com.astra.player.vfs.VfsRegistry
import com.astra.player.vr.FilenameVrClassifier
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class LoadedPreviewStrip(
    val mediaKey: String,
    val spriteBitmap: Bitmap,
    val frameCount: Int,
    val tileWidth: Int,
    val tileHeight: Int,
    val populatedMask: Long, // 64-bit mask supporting up to 62 frames (default 20 frames)
    val durationMs: Long,
    val revision: Int,
    val isComplete: Boolean,
    val blackFrameMask: Long = 0L,
    val preferredCoverSlot: Int? = null,
) {
    fun isSlotPopulated(slot: Int): Boolean =
        slot in 0 until 62 && (populatedMask and (1L shl slot)) != 0L

    fun resolveCoverSlot(skipBlackFrames: Boolean): Int? {
        if (populatedMask == 0L) return null
        if (!skipBlackFrames) {
            return BlackFrameDetector.resolvePreferredCoverSlot(
                frameCount = frameCount,
                populatedMask = populatedMask,
                blackFrameMask = 0L,
                skipBlackFrames = false,
            )
        }
        if (preferredCoverSlot != null && isSlotPopulated(preferredCoverSlot) &&
            (blackFrameMask and (1L shl preferredCoverSlot)) == 0L
        ) {
            return preferredCoverSlot
        }
        return BlackFrameDetector.resolvePreferredCoverSlot(
            frameCount = frameCount,
            populatedMask = populatedMask,
            blackFrameMask = blackFrameMask,
            skipBlackFrames = true,
        )
    }

    /**
     * Finds the nearest populated slot for smooth fallback during progressive Phase 1 -> Phase 2 fill.
     */
    fun nearestPopulatedSlot(targetSlot: Int): Int? {
        if (populatedMask == 0L) return null
        if (isSlotPopulated(targetSlot)) return targetSlot
        for (delta in 1 until frameCount) {
            val left = targetSlot - delta
            if (left >= 0 && isSlotPopulated(left)) return left
            val right = targetSlot + delta
            if (right < frameCount && isSlotPopulated(right)) return right
        }
        return null
    }
}

data class LoadedHdCover(
    val mediaKey: String,
    val bitmap: Bitmap,
    val durationMs: Long,
    val coverSlot: Int,
    val topLeftLuma: Float = -1f,
    val bottomRightLuma: Float = -1f,
    val revision: Int = 1,
)

/**
 * High-concurrency (configurable 1–20, default 10), directory-grouped two-phase 20-frame sprite
 * strip generator.
 *
 * - Only queues directories actually visited by the user; never crawls unvisited subdirectories.
 * - Always schedules the user's currently viewed directory first, then previously visited
 *   directories in most-recently-visited order.
 * - Supports instant batch cancellation per directory ([cancelDirectoryQueue]) or all queues.
 */
class VideoPreviewManager(
    private val vfsRegistry: VfsRegistry,
    val cacheStore: PreviewCacheStore,
) {
    private val queueLock = Object()
    private val scheduler = DirectoryPreviewScheduler()
    private val perKeyLocks = ConcurrentHashMap<String, Any>()
    private val startupAuditLatch = CountDownLatch(1)

    private val configuredConcurrency = AtomicInteger(cacheStore.getPreviewConcurrency())
    private val multiFrameLibraryEnabled = AtomicBoolean(false)
    private val skipBlackCoverFrames = AtomicBoolean(true)
    private val playbackScrubPreviewEnabled = AtomicBoolean(true)
    private val playingVideo = AtomicBoolean(false)
    private val pausedForScrubbing = AtomicBoolean(false)
    private val pausedForOpening = AtomicBoolean(false)
    private val shutdownFlag = AtomicBoolean(false)
    private var activeWorkers = 0

    @Volatile
    private var priorityMediaKey: String? = null

    // Bounded in-memory cache (max 32 strips * ~810 KB RGB_565 ≈ 25 MB max)
    private val memoryCache = LruCache<String, LoadedPreviewStrip>(MAX_MEMORY_STRIPS)

    // Bounded in-memory HD cover cache (max 64 * ~295 KB RGB_565 ≈ 19 MB max)
    private val hdMemoryCache = LruCache<String, LoadedHdCover>(MAX_MEMORY_HD_COVERS)

    private val _stripsFlow = MutableStateFlow<Map<String, LoadedPreviewStrip>>(emptyMap())
    val stripsFlow: StateFlow<Map<String, LoadedPreviewStrip>> = _stripsFlow.asStateFlow()

    private val _hdCoversFlow = MutableStateFlow<Map<String, LoadedHdCover>>(emptyMap())
    val hdCoversFlow: StateFlow<Map<String, LoadedHdCover>> = _hdCoversFlow.asStateFlow()

    private val _queueSummaryFlow = MutableStateFlow(PreviewQueueSummary())
    val queueSummaryFlow: StateFlow<PreviewQueueSummary> = _queueSummaryFlow.asStateFlow()

    private val _cacheStatsFlow = MutableStateFlow(cacheStore.getTotalDiskBytes())
    val cacheStatsFlow: StateFlow<Long> = _cacheStatsFlow.asStateFlow()

    private val workerPool = Executors.newFixedThreadPool(PreviewCacheStore.MAX_PREVIEW_CONCURRENCY) { r ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            r.run()
        }, "AstraPreviewPool").apply { isDaemon = true }
    }

    private val diskHydratePool = Executors.newFixedThreadPool(2) { r ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            r.run()
        }, "AstraPreviewDisk").apply { isDaemon = true }
    }

    init {
        // Complete startup disk cache audit BEFORE workers begin reading/writing so zero stale
        // v1/wrong-length entries can race past validation.
        diskHydratePool.submit {
            try {
                val purged = runCatching { cacheStore.validateAndPruneInvalidEntries() }.getOrDefault(0)
                if (purged > 0) {
                    Log.i(TAG, "Pruned $purged outdated or invalid preview cache entries on startup")
                    _cacheStatsFlow.value = cacheStore.getTotalDiskBytes()
                }
            } finally {
                startupAuditLatch.countDown()
            }
        }
        repeat(PreviewCacheStore.MAX_PREVIEW_CONCURRENCY) {
            workerPool.submit { workerLoop() }
        }
    }

    fun getConcurrency(): Int = configuredConcurrency.get()

    fun setConcurrency(value: Int): Int {
        val clamped = cacheStore.setPreviewConcurrency(value)
        configuredConcurrency.set(clamped)
        synchronized(queueLock) { queueLock.notifyAll() }
        return clamped
    }

    fun isMultiFrameLibraryPreviewEnabled(): Boolean = multiFrameLibraryEnabled.get()

    fun setMultiFrameLibraryPreviewEnabled(enabled: Boolean) {
        val prev = multiFrameLibraryEnabled.getAndSet(enabled)
        if (prev && !enabled) {
            synchronized(queueLock) {
                scheduler.cancelAllDirectories()
                publishQueueSummaryLocked()
                queueLock.notifyAll()
            }
        }
    }

    fun isSkipBlackCoverFrames(): Boolean = skipBlackCoverFrames.get()

    fun setSkipBlackCoverFrames(enabled: Boolean) {
        val prev = skipBlackCoverFrames.getAndSet(enabled)
        if (prev != enabled) {
            _stripsFlow.update { current ->
                current.mapValues { (_, strip) ->
                    strip.copy(
                        preferredCoverSlot = BlackFrameDetector.resolvePreferredCoverSlot(
                            frameCount = strip.frameCount,
                            populatedMask = strip.populatedMask,
                            blackFrameMask = strip.blackFrameMask,
                            skipBlackFrames = enabled,
                        ),
                        revision = strip.revision + 1,
                    )
                }
            }
        }
    }

    fun isPlaybackScrubPreviewEnabled(): Boolean = playbackScrubPreviewEnabled.get()

    fun setPlaybackScrubPreviewEnabled(enabled: Boolean) {
        playbackScrubPreviewEnabled.set(enabled)
        if (!enabled) {
            synchronized(queueLock) {
                scheduler.clearPlaybackPriority()
                queueLock.notifyAll()
            }
        }
    }

    fun setPausedForScrubbing(paused: Boolean) {
        val prev = pausedForScrubbing.getAndSet(paused)
        if (prev && !paused) {
            synchronized(queueLock) { queueLock.notifyAll() }
        }
    }

    /**
     * Immediately halts all background preview workers while a video is opening so ExoPlayer gets
     * 100% of network bandwidth and Snapdragon XR2 hardware MediaCodec instances for instant start.
     */
    fun setPausedForOpening(paused: Boolean) {
        val prev = pausedForOpening.getAndSet(paused)
        if (prev && !paused) {
            synchronized(queueLock) { queueLock.notifyAll() }
        }
    }

    /**
     * Marks which directory the user is currently viewing (immediately promotes it to #1 priority).
     */
    fun setCurrentDirectory(dirUri: String?) {
        synchronized(queueLock) {
            scheduler.setCurrentDirectory(dirUri)
            publishQueueSummaryLocked()
            queueLock.notifyAll()
        }
    }

    /**
     * Enqueues uncached videos from a directory the user explicitly visited.
     * Preserves previously visited directories in the background queue while promoting [dirUri]
     * to #1 priority.
     */
    fun enqueueVisitedDirectory(dirUri: String, dirTitle: String, entries: List<VirtualFile>) {
        if (shutdownFlag.get()) return
        val coverOnly = !multiFrameLibraryEnabled.get()
        val depthLimit = (configuredConcurrency.get() * 4).coerceAtLeast(MIN_DIRECTORY_QUEUE_DEPTH)
        val videos = entries.asSequence()
            .filter { it.isVideo && !it.isTiledManifest }
            .take(depthLimit)
            .map { vf ->
                val key = AstraDatabase.buildMediaKey(vf.uri, vf.sizeBytes)
                val stereo = FilenameVrClassifier.classify(vf.name)?.spec?.stereoLayout ?: StereoLayout.MONO
                Triple(vf, key, stereo)
            }
            .toList()

        // Split disk hits onto the lightweight disk hydrator so already-finished videos
        // appear in milliseconds without inflating the extraction queue or re-decoding anything.
        val toHydrate = ArrayList<Triple<VirtualFile, String, StereoLayout>>()
        val toExtract = ArrayList<Triple<VirtualFile, String, StereoLayout>>()
        val toHydrateHdOnly = ArrayList<String>()
        for (item in videos) {
            val (_, key, _) = item
            val hasHdMem = isHdCoverReadyInMemory(key)
            val memStrip = synchronized(memoryCache) { memoryCache.get(key) }
            if (coverOnly) {
                if (hasHdMem) continue
                val hasHdDisk = startupAuditLatch.count == 0L && cacheStore.hasHdCoverCached(key)
                if (hasHdDisk) {
                    toHydrate.add(item)
                } else {
                    toExtract.add(item)
                }
                continue
            }

            // Multi-frame library preview enabled: hydrate/extract 20-frame strip AND ensure HD cover ready
            val stripSatisfiedMem = memStrip?.isComplete == true && !memStrip.spriteBitmap.isRecycled
            if (!hasHdMem && startupAuditLatch.count == 0L && cacheStore.hasHdCoverCached(key)) {
                toHydrateHdOnly.add(key)
            }
            if (stripSatisfiedMem) continue

            val diskSatisfied = startupAuditLatch.count == 0L && cacheStore.hasCompleteCached(key)
            if (diskSatisfied) {
                toHydrate.add(item)
            } else {
                toExtract.add(item)
            }
        }

        if (toHydrateHdOnly.isNotEmpty() || toHydrate.isNotEmpty()) {
            diskHydratePool.submit {
                runCatching { startupAuditLatch.await() }
                for (key in toHydrateHdOnly) {
                    if (shutdownFlag.get()) break
                    if (!isHdCoverReadyInMemory(key)) {
                        tryLoadHdCoverFromDisk(key)?.let { publishHdCover(it) }
                    }
                }
                for ((vf, key, stereo) in toHydrate) {
                    if (shutdownFlag.get()) break
                    if (coverOnly) {
                        val loadedHd = synchronized(keyLock(key)) { tryLoadHdCoverFromDisk(key) }
                        if (loadedHd != null) {
                            publishHdCover(loadedHd)
                            continue
                        }
                    } else {
                        val loaded = synchronized(keyLock(key)) {
                            if (!isHdCoverReadyInMemory(key)) {
                                tryLoadHdCoverFromDisk(key)?.let { publishHdCover(it) }
                            }
                            tryLoadFromDiskCache(key)
                        }
                        if (loaded != null && loaded.isComplete) {
                            publishStrip(loaded)
                            continue
                        }
                    }
                    synchronized(queueLock) {
                        scheduler.enqueueDirectory(
                            dirUri = dirUri,
                            dirTitle = dirTitle,
                            videos = listOf(Triple(vf, key, stereo)),
                            alreadyComplete = { k -> isKeySatisfiedInMemory(k, coverOnly) },
                            hasPartialMemory = { k -> hasAnyPartialProgress(k) },
                            coverOnly = coverOnly,
                        )
                        publishQueueSummaryLocked()
                        queueLock.notifyAll()
                    }
                }
            }
        }

        synchronized(queueLock) {
            scheduler.setCurrentDirectory(dirUri)
            if (toExtract.isNotEmpty()) {
                scheduler.enqueueDirectory(
                    dirUri = dirUri,
                    dirTitle = dirTitle,
                    videos = toExtract,
                    alreadyComplete = { key -> isKeySatisfiedInMemory(key, coverOnly) },
                    hasPartialMemory = { key -> hasAnyPartialProgress(key) },
                    coverOnly = coverOnly,
                )
            }
            publishQueueSummaryLocked()
            queueLock.notifyAll()
        }
    }

    private fun isHdCoverReadyInMemory(mediaKey: String): Boolean {
        val cover = synchronized(hdMemoryCache) { hdMemoryCache.get(mediaKey) } ?: return false
        return !cover.bitmap.isRecycled
    }

    private fun isKeySatisfiedInMemory(mediaKey: String, coverOnly: Boolean): Boolean {
        if (coverOnly) return isHdCoverReadyInMemory(mediaKey)
        val strip = synchronized(memoryCache) { memoryCache.get(mediaKey) } ?: return false
        return strip.isComplete && !strip.spriteBitmap.isRecycled
    }

    private fun hasAnyPartialProgress(mediaKey: String): Boolean {
        val memPartial = synchronized(memoryCache) { memoryCache.get(mediaKey)?.let { !it.isComplete } == true }
        return memPartial || cacheStore.hasPartialCached(mediaKey)
    }

    private fun keyLock(mediaKey: String): Any = perKeyLocks.computeIfAbsent(mediaKey) { Any() }

    /**
     * Promotes currently visible videos inside [dirUri] to the head of that directory's queue.
     */
    fun prioritizeVisibleVideos(dirUri: String, visibleVideos: List<VirtualFile>) {
        if (shutdownFlag.get() || visibleVideos.isEmpty()) return
        val keys = visibleVideos.filter { it.isVideo }.map { AstraDatabase.buildMediaKey(it.uri, it.sizeBytes) }
        if (keys.isEmpty()) return
        synchronized(queueLock) {
            scheduler.prioritizeVisibleInDirectory(dirUri, keys)
            queueLock.notifyAll()
        }
    }

    /**
     * Batch-cancels all pending and in-flight preview tasks belonging to [dirUri].
     */
    fun cancelDirectoryQueue(dirUri: String) {
        synchronized(queueLock) {
            scheduler.cancelDirectory(dirUri)
            publishQueueSummaryLocked()
            queueLock.notifyAll()
        }
    }

    /**
     * Batch-cancels all directory preview queues.
     */
    fun cancelAllDirectoryQueues() {
        synchronized(queueLock) {
            scheduler.cancelAllDirectories()
            publishQueueSummaryLocked()
            queueLock.notifyAll()
        }
    }

    /**
     * Promotes the actively playing video to highest priority and throttles background concurrency
     * to 1 so 4K/8K playback never drops frames.
     */
    fun prioritizeForPlayback(file: VirtualFile, stereoHint: StereoLayout) {
        if (shutdownFlag.get() || !playbackScrubPreviewEnabled.get()) return
        val key = AstraDatabase.buildMediaKey(file.uri, file.sizeBytes)
        priorityMediaKey = key
        playingVideo.set(true)
        if (synchronized(memoryCache) { memoryCache.get(key)?.isComplete == true }) {
            return
        }
        synchronized(queueLock) {
            scheduler.enqueuePlaybackPriority(file, key, stereoHint)
            queueLock.notifyAll()
        }
    }

    fun clearPlaybackPriority() {
        priorityMediaKey = null
        playingVideo.set(false)
        synchronized(queueLock) {
            scheduler.clearPlaybackPriority()
            queueLock.notifyAll()
        }
    }

    fun clearAllCaches() {
        synchronized(queueLock) {
            scheduler.cancelAllDirectories()
            scheduler.clearPlaybackPriority()
            publishQueueSummaryLocked()
        }
        synchronized(memoryCache) {
            memoryCache.evictAll()
        }
        synchronized(hdMemoryCache) {
            hdMemoryCache.evictAll()
        }
        cacheStore.clearAll()
        _stripsFlow.value = emptyMap()
        _hdCoversFlow.value = emptyMap()
        _cacheStatsFlow.value = 0L
    }

    fun refreshCacheStats() {
        _cacheStatsFlow.value = cacheStore.getTotalDiskBytes()
    }

    fun shutdown() {
        shutdownFlag.set(true)
        synchronized(queueLock) {
            scheduler.cancelAllDirectories()
            scheduler.clearPlaybackPriority()
            publishQueueSummaryLocked()
            queueLock.notifyAll()
        }
        diskHydratePool.shutdownNow()
        workerPool.shutdownNow()
    }

    private fun currentMaxConcurrencyLocked(): Int {
        if (pausedForScrubbing.get() || pausedForOpening.get()) return 0
        return if (playingVideo.get()) 1 else configuredConcurrency.get()
    }

    private fun publishQueueSummaryLocked() {
        _queueSummaryFlow.value = scheduler.snapshot(activeWorkers)
    }

    private data class TaskOutcome(
        val completedFullStrip: Boolean,
        val schedulePhase2: Boolean,
        val requeueInterrupted: Boolean = false,
    )

    private fun workerLoop() {
        runCatching { startupAuditLatch.await() }
        while (!shutdownFlag.get()) {
            val task = acquireNextTask() ?: continue
            var outcome = TaskOutcome(completedFullStrip = false, schedulePhase2 = false)
            try {
                if (!isTaskCancelled(task)) {
                    outcome = synchronized(keyLock(task.mediaKey)) {
                        processTaskLocked(task)
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Preview task failed for ${task.file.name}: ${t.message}")
            } finally {
                synchronized(queueLock) {
                    activeWorkers = (activeWorkers - 1).coerceAtLeast(0)
                    scheduler.onTaskFinished(
                        task = task,
                        completedFullStrip = outcome.completedFullStrip,
                        schedulePhase2 = outcome.schedulePhase2,
                        requeueInterrupted = outcome.requeueInterrupted,
                    )
                    publishQueueSummaryLocked()
                    queueLock.notifyAll()
                }
            }
        }
    }

    private fun acquireNextTask(): PreviewTask? {
        synchronized(queueLock) {
            while (!shutdownFlag.get()) {
                val limit = currentMaxConcurrencyLocked()
                val next = if (activeWorkers < limit) {
                    scheduler.pollNext(playingVideo = playingVideo.get())
                } else {
                    null
                }
                if (next != null) {
                    activeWorkers++
                    publishQueueSummaryLocked()
                    return next
                }
                try {
                    queueLock.wait(400L)
                } catch (_: InterruptedException) {
                    return null
                }
            }
            return null
        }
    }

    private fun isTaskCancelled(task: PreviewTask): Boolean {
        if (task.phase == PreviewJobPhase.PRIORITY_FULL) {
            return priorityMediaKey != null && priorityMediaKey != task.mediaKey
        }
        return synchronized(queueLock) { scheduler.isCancelled(task) }
    }

    /**
     * Extracts missing frames incrementally under a per-mediaKey lock:
     * - Complete memory/disk hits return immediately with zero decoding.
     * - Partial memory/disk checkpoints resume strictly from unpopulated slots (`populatedMask == 0`).
     * - Polite interruptions (playback open / scrub / yield) persist incremental progress to disk
     *   and requeue cleanly so zero computed frames are ever wasted.
     */
    private fun processTaskLocked(task: PreviewTask): TaskOutcome {
        if (task.phase == PreviewJobPhase.COVER_ONLY) {
            return processHdCoverOnlyTaskLocked(task)
        }

        // Ensure standalone HD cover is hydrated into memory when present on disk
        if (!isHdCoverReadyInMemory(task.mediaKey)) {
            tryLoadHdCoverFromDisk(task.mediaKey)?.let { publishHdCover(it) }
        }

        // 1. Check in-memory strip cache first; if evicted or absent, hydrate from validated disk cache
        var existing = synchronized(memoryCache) { memoryCache.get(task.mediaKey) }
        if (existing == null || existing.spriteBitmap.isRecycled) {
            val fromDisk = tryLoadFromDiskCache(task.mediaKey)
            if (fromDisk != null) {
                publishStrip(fromDisk)
                if (fromDisk.isComplete) {
                    return TaskOutcome(completedFullStrip = true, schedulePhase2 = false)
                }
                existing = fromDisk
            }
        } else if (existing.isComplete) {
            return TaskOutcome(completedFullStrip = true, schedulePhase2 = false)
        }

        val retriever = MediaMetadataRetriever()
        var vfsDataSource: VfsMediaDataSource? = null
        try {
            if (task.file.protocol == SourceProtocol.LOCAL && task.file.uri.startsWith("file://", ignoreCase = true)) {
                val path = Uri.parse(task.file.uri).path ?: return TaskOutcome(true, false)
                if (!File(path).isFile) return TaskOutcome(true, false)
                retriever.setDataSource(path)
            } else {
                // Lightweight non-prefetch stream avoids spawning 10x 6MB Wi-Fi read-ahead storms
                val stream = vfsRegistry.openRandomAccessLightweight(task.file.uri)
                val ds = VfsMediaDataSource(stream)
                vfsDataSource = ds
                retriever.setDataSource(ds)
                ds.enterKeyframeScrubMode()
            }

            val durationMs = existing?.durationMs?.takeIf { it > 0L }
                ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()
                    ?.takeIf { it > 0L }
                ?: return TaskOutcome(true, false)

            val timestampsUs = PreviewStripLayout.computeExtractTimestampsUs(
                durationMs = durationMs,
                targetCount = PreviewStripLayout.DEFAULT_FRAME_COUNT,
            )
            if (timestampsUs.isEmpty()) return TaskOutcome(true, false)

            val frameCount = timestampsUs.size
            val tileW = PreviewStripLayout.TILE_WIDTH_PX
            val tileH = PreviewStripLayout.TILE_HEIGHT_PX
            val fullMask = PreviewStripLayout.fullMaskForCount(frameCount)

            val reusableExisting = existing?.takeIf {
                it.frameCount == frameCount &&
                    it.tileWidth == tileW &&
                    it.tileHeight == tileH &&
                    !it.spriteBitmap.isRecycled
            }
            val sprite = when {
                reusableExisting != null && reusableExisting.spriteBitmap.isMutable -> reusableExisting.spriteBitmap
                reusableExisting != null -> reusableExisting.spriteBitmap.copy(Bitmap.Config.RGB_565, true)
                else -> Bitmap.createBitmap(tileW * frameCount, tileH, Bitmap.Config.RGB_565).also { bmp ->
                    Canvas(bmp).drawColor(0xFF14161A.toInt())
                }
            }

            val canvas = Canvas(sprite)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            val stereo = task.stereoHint
            val reqW = if (stereo == StereoLayout.SBS_LR || stereo == StereoLayout.SBS_RL) tileW * 2 else tileW
            val reqH = if (stereo == StereoLayout.TB_LR || stereo == StereoLayout.TB_RL) tileH * 2 else tileH
            val hdW = PreviewStripLayout.HD_COVER_WIDTH_PX
            val hdH = PreviewStripLayout.HD_COVER_HEIGHT_PX
            val reqHdW = if (stereo == StereoLayout.SBS_LR || stereo == StereoLayout.SBS_RL) hdW * 2 else hdW
            val reqHdH = if (stereo == StereoLayout.TB_LR || stereo == StereoLayout.TB_RL) hdH * 2 else hdH
            var hdCoverSaved = isHdCoverReadyInMemory(task.mediaKey) || cacheStore.hasHdCoverCached(task.mediaKey)

            var populatedMask = (reusableExisting?.populatedMask ?: 0L) and fullMask
            var blackFrameMask = (reusableExisting?.blackFrameMask ?: 0L) and populatedMask
            val slotMeanLumas = FloatArray(frameCount) { -1f }
            var revision = reusableExisting?.revision ?: 0
            val skipBlack = skipBlackCoverFrames.get()
            var preferredCoverSlot = BlackFrameDetector.resolvePreferredCoverSlot(
                frameCount = frameCount,
                populatedMask = populatedMask,
                blackFrameMask = blackFrameMask,
                slotMeanLumas = slotMeanLumas,
                skipBlackFrames = skipBlack,
            )

            val slotsToExtract = when (task.phase) {
                PreviewJobPhase.COVER_ONLY -> PreviewStripLayout.coverProbeSlotIndices(frameCount)
                PreviewJobPhase.PHASE1_FAST -> PreviewStripLayout.phase1SlotIndices(frameCount)
                PreviewJobPhase.PHASE2_FILL -> {
                    // Cover any missing Phase 1 + Phase 2 slots incrementally without repeating populated ones
                    PreviewStripLayout.phase1SlotIndices(frameCount) + PreviewStripLayout.phase2SlotIndices(frameCount)
                }
                PreviewJobPhase.PRIORITY_FULL -> {
                    PreviewStripLayout.phase1SlotIndices(frameCount) + PreviewStripLayout.phase2SlotIndices(frameCount)
                }
            }

            var extractedInPass = 0
            var interruptedPolitely = false
            var coverSatisfiedEarly = false

            for (slot in slotsToExtract) {
                val cancelled = shutdownFlag.get() || isTaskCancelled(task)
                val yieldForPlayback = (playingVideo.get() && task.phase != PreviewJobPhase.PRIORITY_FULL)
                val pausedTemporarily = pausedForScrubbing.get() || pausedForOpening.get() || yieldForPlayback
                if (cancelled || pausedTemporarily) {
                    interruptedPolitely = !cancelled && pausedTemporarily
                    break
                }
                if ((populatedMask and (1L shl slot)) != 0L) {
                    if (task.phase == PreviewJobPhase.COVER_ONLY && (!skipBlack || (blackFrameMask and (1L shl slot)) == 0L)) {
                        coverSatisfiedEarly = true
                        break
                    }
                    continue
                }

                val wantHdForThisSlot = !hdCoverSaved && (
                    task.phase == PreviewJobPhase.PHASE1_FAST ||
                        task.phase == PreviewJobPhase.PRIORITY_FULL ||
                        slot == preferredCoverSlot
                )
                val frame = extractKeyframeWithRetry(
                    retriever,
                    timestampsUs[slot],
                    if (wantHdForThisSlot) reqHdW else reqW,
                    if (wantHdForThisSlot) reqHdH else reqH,
                ) ?: continue
                var pendingHdBmp: Bitmap? = null
                try {
                    if (wantHdForThisSlot) {
                        val candidateHd = createSingleEyeCoverBitmap(frame, stereo, hdW, hdH, paint)
                        val candidateStats = BlackFrameDetector.analyzeBitmapTile(candidateHd, 0, hdW, hdH)
                        if (!skipBlack || !candidateStats.isBlack || slot == slotsToExtract.last()) {
                            pendingHdBmp = candidateHd
                        } else {
                            candidateHd.recycle()
                        }
                    }
                    synchronized(sprite) {
                        val src = pendingHdBmp ?: frame
                        val srcStereo = if (pendingHdBmp != null) StereoLayout.MONO else stereo
                        drawSingleEyeTile(canvas, src, srcStereo, slot, tileW, tileH, paint)
                    }
                } finally {
                    frame.recycle()
                }

                if (pendingHdBmp != null) {
                    val corners = sampleBitmapCornerLumas(pendingHdBmp)
                    persistAndPublishHdCover(
                        mediaKey = task.mediaKey,
                        coverBitmap = pendingHdBmp,
                        durationMs = durationMs,
                        coverSlot = slot,
                        corners = corners,
                    )
                    hdCoverSaved = true
                }

                val lumaStats = synchronized(sprite) {
                    BlackFrameDetector.analyzeBitmapTile(sprite, slot, tileW, tileH)
                }
                if (slot in slotMeanLumas.indices) {
                    slotMeanLumas[slot] = lumaStats.meanLuma
                }
                if (lumaStats.isBlack) {
                    blackFrameMask = blackFrameMask or (1L shl slot)
                } else {
                    blackFrameMask = blackFrameMask and (1L shl slot).inv()
                }

                populatedMask = populatedMask or (1L shl slot)
                preferredCoverSlot = BlackFrameDetector.resolvePreferredCoverSlot(
                    frameCount = frameCount,
                    populatedMask = populatedMask,
                    blackFrameMask = blackFrameMask,
                    slotMeanLumas = slotMeanLumas,
                    skipBlackFrames = skipBlack,
                )
                revision++
                extractedInPass++

                val isDone = (populatedMask == fullMask)
                if (task.phase == PreviewJobPhase.COVER_ONLY) {
                    if (!skipBlack || !lumaStats.isBlack) {
                        coverSatisfiedEarly = true
                        break
                    }
                } else if (task.phase == PreviewJobPhase.PHASE1_FAST || extractedInPass % 2 == 0 || isDone) {
                    publishStrip(
                        LoadedPreviewStrip(
                            mediaKey = task.mediaKey,
                            spriteBitmap = sprite,
                            frameCount = frameCount,
                            tileWidth = tileW,
                            tileHeight = tileH,
                            populatedMask = populatedMask,
                            durationMs = durationMs,
                            revision = revision,
                            isComplete = isDone,
                            blackFrameMask = blackFrameMask,
                            preferredCoverSlot = preferredCoverSlot,
                        )
                    )
                }
            }

            val isNowComplete = (populatedMask == fullMask)
            if (extractedInPass > 0) {
                publishStrip(
                    LoadedPreviewStrip(
                        mediaKey = task.mediaKey,
                        spriteBitmap = sprite,
                        frameCount = frameCount,
                        tileWidth = tileW,
                        tileHeight = tileH,
                        populatedMask = populatedMask,
                        durationMs = durationMs,
                        revision = revision,
                        isComplete = isNowComplete,
                        blackFrameMask = blackFrameMask,
                        preferredCoverSlot = preferredCoverSlot,
                    )
                )
                // Incremental checkpoint write: persist exact populatedMask & blackFrameMask so progress
                // survives LRU eviction or app restarts and never has to be recomputed.
                persistStripCheckpoint(
                    mediaKey = task.mediaKey,
                    sprite = sprite,
                    frameCount = frameCount,
                    tileW = tileW,
                    tileH = tileH,
                    durationMs = durationMs,
                    populatedMask = populatedMask,
                    blackFrameMask = blackFrameMask,
                    coverSlot = preferredCoverSlot ?: -1,
                    isCoverOnly = task.phase == PreviewJobPhase.COVER_ONLY && !isNowComplete,
                )
            }

            if (interruptedPolitely) {
                return TaskOutcome(
                    completedFullStrip = if (task.phase == PreviewJobPhase.COVER_ONLY) coverSatisfiedEarly else isNowComplete,
                    schedulePhase2 = false,
                    requeueInterrupted = if (task.phase == PreviewJobPhase.COVER_ONLY) !coverSatisfiedEarly else !isNowComplete,
                )
            }
            if (shutdownFlag.get() || isTaskCancelled(task)) {
                return TaskOutcome(
                    completedFullStrip = if (task.phase == PreviewJobPhase.COVER_ONLY) coverSatisfiedEarly else isNowComplete,
                    schedulePhase2 = false,
                )
            }

            return when (task.phase) {
                PreviewJobPhase.COVER_ONLY -> TaskOutcome(
                    completedFullStrip = true,
                    schedulePhase2 = false,
                )
                PreviewJobPhase.PHASE1_FAST -> TaskOutcome(
                    completedFullStrip = isNowComplete,
                    schedulePhase2 = !isNowComplete,
                )
                PreviewJobPhase.PHASE2_FILL, PreviewJobPhase.PRIORITY_FULL -> TaskOutcome(
                    completedFullStrip = true,
                    schedulePhase2 = false,
                )
            }
        } finally {
            runCatching { retriever.release() }
            runCatching { vfsDataSource?.close() }
        }
    }

    private fun processHdCoverOnlyTaskLocked(task: PreviewTask): TaskOutcome {
        val memHit = synchronized(hdMemoryCache) { hdMemoryCache.get(task.mediaKey) }
        if (memHit != null && !memHit.bitmap.isRecycled) {
            publishHdCover(memHit)
            return TaskOutcome(completedFullStrip = true, schedulePhase2 = false)
        }
        tryLoadHdCoverFromDisk(task.mediaKey)?.let {
            publishHdCover(it)
            return TaskOutcome(completedFullStrip = true, schedulePhase2 = false)
        }

        val retriever = MediaMetadataRetriever()
        var vfsDataSource: VfsMediaDataSource? = null
        try {
            if (task.file.protocol == SourceProtocol.LOCAL && task.file.uri.startsWith("file://", ignoreCase = true)) {
                val path = Uri.parse(task.file.uri).path ?: return TaskOutcome(true, false)
                if (!File(path).isFile) return TaskOutcome(true, false)
                retriever.setDataSource(path)
            } else {
                val stream = vfsRegistry.openRandomAccessLightweight(task.file.uri)
                val ds = VfsMediaDataSource(stream)
                vfsDataSource = ds
                retriever.setDataSource(ds)
                ds.enterKeyframeScrubMode()
            }

            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.takeIf { it > 0L }
                ?: return TaskOutcome(true, false)

            val timestampsUs = PreviewStripLayout.computeExtractTimestampsUs(
                durationMs = durationMs,
                targetCount = PreviewStripLayout.DEFAULT_FRAME_COUNT,
            )
            if (timestampsUs.isEmpty()) return TaskOutcome(true, false)

            val hdW = PreviewStripLayout.HD_COVER_WIDTH_PX
            val hdH = PreviewStripLayout.HD_COVER_HEIGHT_PX
            val stereo = task.stereoHint
            val reqHdW = if (stereo == StereoLayout.SBS_LR || stereo == StereoLayout.SBS_RL) hdW * 2 else hdW
            val reqHdH = if (stereo == StereoLayout.TB_LR || stereo == StereoLayout.TB_RL) hdH * 2 else hdH
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            val skipBlack = skipBlackCoverFrames.get()
            val probeSlots = PreviewStripLayout.coverProbeSlotIndices(timestampsUs.size)

            var bestBmp: Bitmap? = null
            var bestLuma = -1f
            var bestSlot = probeSlots.firstOrNull() ?: 0
            var interruptedPolitely = false

            for (slot in probeSlots) {
                val cancelled = shutdownFlag.get() || isTaskCancelled(task)
                val yieldForPlayback = playingVideo.get()
                val pausedTemporarily = pausedForScrubbing.get() || pausedForOpening.get() || yieldForPlayback
                if (cancelled || pausedTemporarily) {
                    interruptedPolitely = !cancelled && pausedTemporarily
                    break
                }
                val frame = extractKeyframeWithRetry(retriever, timestampsUs[slot], reqHdW, reqHdH) ?: continue
                val candidate = try {
                    createSingleEyeCoverBitmap(frame, stereo, hdW, hdH, paint)
                } finally {
                    frame.recycle()
                }
                val stats = BlackFrameDetector.analyzeBitmapTile(candidate, 0, hdW, hdH)
                if (!skipBlack || !stats.isBlack) {
                    bestBmp?.recycle()
                    bestBmp = candidate
                    bestSlot = slot
                    bestLuma = stats.meanLuma
                    break
                }
                if (bestBmp == null || stats.meanLuma > bestLuma) {
                    bestBmp?.recycle()
                    bestBmp = candidate
                    bestSlot = slot
                    bestLuma = stats.meanLuma
                } else {
                    candidate.recycle()
                }
            }

            val chosen = bestBmp
            if (chosen != null) {
                val corners = sampleBitmapCornerLumas(chosen)
                persistAndPublishHdCover(
                    mediaKey = task.mediaKey,
                    coverBitmap = chosen,
                    durationMs = durationMs,
                    coverSlot = bestSlot,
                    corners = corners,
                )
                return TaskOutcome(
                    completedFullStrip = true,
                    schedulePhase2 = false,
                )
            }
            if (interruptedPolitely) {
                return TaskOutcome(
                    completedFullStrip = false,
                    schedulePhase2 = false,
                    requeueInterrupted = true,
                )
            }
            return TaskOutcome(completedFullStrip = true, schedulePhase2 = false)
        } finally {
            runCatching { retriever.release() }
            runCatching { vfsDataSource?.close() }
        }
    }

    private fun createSingleEyeCoverBitmap(
        frame: Bitmap,
        stereo: StereoLayout,
        targetW: Int,
        targetH: Int,
        paint: Paint,
    ): Bitmap {
        val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.RGB_565)
        val c = Canvas(out)
        c.drawColor(0xFF14161A.toInt())
        drawSingleEyeTile(c, frame, stereo, slot = 0, tileW = targetW, tileHeight = targetH, paint = paint)
        return out
    }

    private fun sampleBitmapCornerLumas(bmp: Bitmap): CoverCornerLuma {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0 || bmp.isRecycled) return CoverCornerLuma()
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        return CoverBadgeContrast.sampleCornerLumas(pixels, w, h)
    }

    private fun persistAndPublishHdCover(
        mediaKey: String,
        coverBitmap: Bitmap,
        durationMs: Long,
        coverSlot: Int,
        corners: CoverCornerLuma,
    ) {
        val prevRev = synchronized(hdMemoryCache) { hdMemoryCache.get(mediaKey)?.revision ?: 0 }
        publishHdCover(
            LoadedHdCover(
                mediaKey = mediaKey,
                bitmap = coverBitmap,
                durationMs = durationMs,
                coverSlot = coverSlot,
                topLeftLuma = corners.topLeftLuma,
                bottomRightLuma = corners.bottomRightLuma,
                revision = prevRev + 1,
            )
        )
        if (!cacheStore.isDiskCacheEnabled()) return
        val baos = ByteArrayOutputStream(32 * 1024)
        val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
        val compressed = synchronized(coverBitmap) { coverBitmap.compress(fmt, WEBP_HD_QUALITY, baos) }
        if (compressed) {
            cacheStore.putHdCover(
                mediaKey = mediaKey,
                webpBytes = baos.toByteArray(),
                durationMs = durationMs,
                coverSlot = coverSlot,
                topLeftLuma = corners.topLeftLuma,
                bottomRightLuma = corners.bottomRightLuma,
            )
            _cacheStatsFlow.value = cacheStore.getTotalDiskBytes()
        }
    }

    private fun tryLoadHdCoverFromDisk(mediaKey: String): LoadedHdCover? {
        val hit = cacheStore.readHdCover(mediaKey)
        if (hit == null) {
            _cacheStatsFlow.value = cacheStore.getTotalDiskBytes()
            return null
        }
        val (rec, webpBytes) = hit
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val bmp = runCatching {
            BitmapFactory.decodeByteArray(webpBytes, 0, webpBytes.size, opts)
        }.getOrNull()
        if (bmp == null || bmp.isRecycled ||
            bmp.width != PreviewStripLayout.HD_COVER_WIDTH_PX ||
            bmp.height != PreviewStripLayout.HD_COVER_HEIGHT_PX
        ) {
            runCatching { bmp?.recycle() }
            cacheStore.remove(PreviewStripLayout.hdCoverCacheKey(mediaKey))
            _cacheStatsFlow.value = cacheStore.getTotalDiskBytes()
            return null
        }
        val corners = if (rec.topLeftLuma >= 0f && rec.bottomRightLuma >= 0f) {
            CoverCornerLuma(rec.topLeftLuma, rec.bottomRightLuma)
        } else {
            sampleBitmapCornerLumas(bmp)
        }
        return LoadedHdCover(
            mediaKey = mediaKey,
            bitmap = bmp,
            durationMs = rec.durationMs,
            coverSlot = rec.coverSlot.coerceAtLeast(0),
            topLeftLuma = corners.topLeftLuma,
            bottomRightLuma = corners.bottomRightLuma,
            revision = 1,
        )
    }

    private fun publishHdCover(cover: LoadedHdCover) {
        synchronized(hdMemoryCache) {
            hdMemoryCache.put(cover.mediaKey, cover)
        }
        _hdCoversFlow.update { current ->
            val next = LinkedHashMap<String, LoadedHdCover>(current.size + 1)
            next.putAll(current)
            next[cover.mediaKey] = cover
            if (next.size > MAX_MEMORY_HD_COVERS) {
                val eldestKey = next.keys.firstOrNull { it != cover.mediaKey && it != priorityMediaKey }
                if (eldestKey != null) next.remove(eldestKey)
            }
            next
        }
    }

    private fun persistStripCheckpoint(
        mediaKey: String,
        sprite: Bitmap,
        frameCount: Int,
        tileW: Int,
        tileH: Int,
        durationMs: Long,
        populatedMask: Long,
        blackFrameMask: Long,
        coverSlot: Int,
        isCoverOnly: Boolean,
    ) {
        val populatedCount = java.lang.Long.bitCount(populatedMask)
        if (populatedCount <= 0 || !cacheStore.isDiskCacheEnabled()) return
        val baos = ByteArrayOutputStream(64 * 1024)
        val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
        val compressed = synchronized(sprite) { sprite.compress(fmt, WEBP_QUALITY, baos) }
        if (compressed) {
            cacheStore.put(
                mediaKey = mediaKey,
                webpBytes = baos.toByteArray(),
                frameCount = frameCount,
                tileWidth = tileW,
                tileHeight = tileH,
                durationMs = durationMs,
                populatedCount = populatedCount,
                schemaVersion = PreviewStripLayout.CACHE_SCHEMA_VERSION,
                populatedMask = populatedMask,
                blackFrameMask = blackFrameMask,
                coverSlot = coverSlot,
                isCoverOnly = isCoverOnly,
            )
            _cacheStatsFlow.value = cacheStore.getTotalDiskBytes()
        }
    }

    private fun extractKeyframeWithRetry(
        retriever: MediaMetadataRetriever,
        timeUs: Long,
        reqW: Int,
        reqH: Int,
    ): Bitmap? {
        for (attempt in 0..1) {
            val bmp = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    retriever.getScaledFrameAtTime(
                        timeUs,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        reqW,
                        reqH,
                    )
                } else {
                    retriever.getFrameAtTime(
                        timeUs,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    )
                }
            }.getOrNull()
            if (bmp != null) return bmp
            if (attempt == 0 && !shutdownFlag.get()) {
                runCatching { Thread.sleep(100L) }
            }
        }
        return null
    }

    private fun tryLoadFromDiskCache(mediaKey: String): LoadedPreviewStrip? {
        val hit = cacheStore.read(mediaKey)
        if (hit == null) {
            _cacheStatsFlow.value = cacheStore.getTotalDiskBytes()
            return null
        }
        val (rec, webpBytes) = hit
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.RGB_565
            inMutable = !rec.isComplete // Mutable when resuming partial checkpoint onto Canvas
        }
        val bmp = runCatching {
            BitmapFactory.decodeByteArray(webpBytes, 0, webpBytes.size, opts)
        }.getOrNull()

        val expectedWidth = rec.tileWidth * rec.frameCount
        val expectedHeight = rec.tileHeight
        if (bmp == null || bmp.isRecycled || bmp.width != expectedWidth || bmp.height != expectedHeight) {
            Log.w(
                TAG,
                "Invalidating corrupted/mismatched cached strip for $mediaKey " +
                    "(got=${bmp?.width}x${bmp?.height}, expected=${expectedWidth}x$expectedHeight)",
            )
            runCatching { bmp?.recycle() }
            cacheStore.remove(mediaKey)
            _cacheStatsFlow.value = cacheStore.getTotalDiskBytes()
            return null
        }

        val fullMask = PreviewStripLayout.fullMaskForCount(rec.frameCount)
        val validMask = rec.populatedMask and fullMask
        val isComplete = rec.isComplete && (validMask == fullMask)
        var blackMask = rec.blackFrameMask and validMask
        var coverSlot: Int? = rec.coverSlot.takeIf { it in 0 until rec.frameCount && (validMask and (1L shl it)) != 0L }
        if (rec.coverSlot < 0 && validMask != 0L) {
            // Lazy backfill black-frame mask for v2 cache entries created before cover detection
            val means = FloatArray(rec.frameCount) { -1f }
            for (slot in 0 until rec.frameCount.coerceAtMost(62)) {
                if ((validMask and (1L shl slot)) != 0L) {
                    val stats = BlackFrameDetector.analyzeBitmapTile(bmp, slot, rec.tileWidth, rec.tileHeight)
                    means[slot] = stats.meanLuma
                    if (stats.isBlack) blackMask = blackMask or (1L shl slot)
                }
            }
            coverSlot = BlackFrameDetector.resolvePreferredCoverSlot(
                frameCount = rec.frameCount,
                populatedMask = validMask,
                blackFrameMask = blackMask,
                slotMeanLumas = means,
                skipBlackFrames = skipBlackCoverFrames.get(),
            )
        } else if (coverSlot == null && validMask != 0L) {
            coverSlot = BlackFrameDetector.resolvePreferredCoverSlot(
                frameCount = rec.frameCount,
                populatedMask = validMask,
                blackFrameMask = blackMask,
                skipBlackFrames = skipBlackCoverFrames.get(),
            )
        }
        return LoadedPreviewStrip(
            mediaKey = mediaKey,
            spriteBitmap = bmp,
            frameCount = rec.frameCount,
            tileWidth = rec.tileWidth,
            tileHeight = rec.tileHeight,
            populatedMask = validMask,
            durationMs = rec.durationMs,
            revision = 1,
            isComplete = isComplete,
            blackFrameMask = blackMask,
            preferredCoverSlot = coverSlot,
        )
    }

    private fun drawSingleEyeTile(
        canvas: Canvas,
        frame: Bitmap,
        stereo: StereoLayout,
        slot: Int,
        tileW: Int,
        tileHeight: Int,
        paint: Paint,
    ) {
        val fw = frame.width
        val fh = frame.height
        if (fw <= 0 || fh <= 0) return

        val eyeRight = if (stereo == StereoLayout.SBS_LR || stereo == StereoLayout.SBS_RL) fw / 2 else fw
        val eyeBottom = if (stereo == StereoLayout.TB_LR || stereo == StereoLayout.TB_RL) fh / 2 else fh
        val eyeW = eyeRight.coerceAtLeast(1)
        val eyeH = eyeBottom.coerceAtLeast(1)

        val targetAspect = tileW.toFloat() / tileHeight.toFloat()
        val eyeAspect = eyeW.toFloat() / eyeH.toFloat()
        val srcRect = if (eyeAspect > targetAspect) {
            val cropW = (eyeH * targetAspect).toInt().coerceIn(1, eyeW)
            val dx = (eyeW - cropW) / 2
            Rect(dx, 0, dx + cropW, eyeH)
        } else {
            val cropH = (eyeW / targetAspect).toInt().coerceIn(1, eyeH)
            val dy = (eyeH - cropH) / 2
            Rect(0, dy, eyeW, dy + cropH)
        }

        val dstLeft = slot * tileW
        canvas.drawBitmap(frame, srcRect, Rect(dstLeft, 0, dstLeft + tileW, tileHeight), paint)
    }

    private fun publishStrip(strip: LoadedPreviewStrip) {
        synchronized(memoryCache) {
            memoryCache.put(strip.mediaKey, strip)
        }
        _stripsFlow.update { current ->
            val next = LinkedHashMap<String, LoadedPreviewStrip>(current.size + 1)
            next.putAll(current)
            next[strip.mediaKey] = strip
            if (next.size > MAX_MEMORY_STRIPS) {
                val eldestKey = next.keys.firstOrNull { it != strip.mediaKey && it != priorityMediaKey }
                if (eldestKey != null) next.remove(eldestKey)
            }
            next
        }
    }

    companion object {
        private const val TAG = "VideoPreviewManager"
        private const val MIN_DIRECTORY_QUEUE_DEPTH = 30
        private const val MAX_MEMORY_STRIPS = 32
        private const val MAX_MEMORY_HD_COVERS = 64
        private const val WEBP_QUALITY = 70
        private const val WEBP_HD_QUALITY = 88
    }
}
