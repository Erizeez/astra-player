package com.astra.player.preview

import com.astra.player.model.StereoLayout
import com.astra.player.model.VirtualFile

enum class PreviewJobPhase {
    PRIORITY_FULL,
    COVER_ONLY,
    PHASE1_FAST,
    PHASE2_FILL,
}

data class PreviewTask(
    val file: VirtualFile,
    val mediaKey: String,
    val dirUri: String,
    val stereoHint: StereoLayout,
    val phase: PreviewJobPhase,
    val dirVersion: Long,
)

data class DirectoryQueueSnapshot(
    val dirUri: String,
    val dirTitle: String,
    val totalVideos: Int,
    val completedVideos: Int,
    val activeCount: Int,
    val pendingCount: Int,
    val isCurrentDir: Boolean,
    val lastVisitedMs: Long,
) {
    val remainingVideos: Int
        get() = (totalVideos - completedVideos).coerceAtLeast(0)
}

data class PreviewQueueSummary(
    val directories: List<DirectoryQueueSnapshot> = emptyList(),
    val activeWorkers: Int = 0,
) {
    val totalRemaining: Int
        get() = directories.sumOf { it.remainingVideos }

    val hasWork: Boolean
        get() = directories.isNotEmpty()
}

/**
 * Pure thread-safe (externally synchronized) directory-grouped preview task scheduler.
 *
 * Scheduling rules:
 * 1. Tasks are ONLY added for directories the user actually visited.
 * 2. Strict priority order:
 *    - Active playing video (`PRIORITY_FULL`)
 *    - User's currently viewed directory (`currentDirUri`), Phase 1 fast pass before Phase 2 fill
 *    - Previously visited directories in most-recently-visited order (Phase 1 before Phase 2)
 * 3. Batch cancellation by directory (`cancelDirectory(dirUri)`) immediately drops all pending
 *    tasks for that directory and increments its `dirVersion` so in-flight workers abort at the
 *    next frame boundary.
 */
class DirectoryPreviewScheduler {

    private class DirBucket(
        val dirUri: String,
        var dirTitle: String,
        var dirVersion: Long,
        var lastVisitedMs: Long,
        val trackedKeys: LinkedHashSet<String> = LinkedHashSet(),
        val completedKeys: HashSet<String> = HashSet(),
        val activeKeys: HashSet<String> = HashSet(),
        val phase1: ArrayDeque<PreviewTask> = ArrayDeque(),
        val phase2: ArrayDeque<PreviewTask> = ArrayDeque(),
    ) {
        fun isFinished(): Boolean = phase1.isEmpty() && phase2.isEmpty() && activeKeys.isEmpty()
    }

    private val buckets = LinkedHashMap<String, DirBucket>()
    private val cancelledVersions = HashMap<String, Long>()
    private val priorityQueue = ArrayDeque<PreviewTask>()
    private val inFlightKeys = HashSet<String>()

    var currentDirUri: String? = null
        private set
    private var versionCounter: Long = 1L

    fun setCurrentDirectory(dirUri: String?, nowMs: Long = System.currentTimeMillis()) {
        currentDirUri = dirUri
        if (dirUri != null) {
            buckets[dirUri]?.lastVisitedMs = nowMs
        }
    }

    fun enqueueDirectory(
        dirUri: String,
        dirTitle: String,
        videos: List<Triple<VirtualFile, String, StereoLayout>>,
        alreadyComplete: (String) -> Boolean,
        hasPartialMemory: (String) -> Boolean,
        coverOnly: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        currentDirUri = dirUri
        val existing = buckets[dirUri]
        val bucket = if (existing != null) {
            existing.dirTitle = dirTitle
            existing.lastVisitedMs = nowMs
            existing
        } else {
            val nextVer = (cancelledVersions[dirUri] ?: 0L).coerceAtLeast(versionCounter++) + 1L
            versionCounter = maxOf(versionCounter, nextVer + 1L)
            DirBucket(
                dirUri = dirUri,
                dirTitle = dirTitle,
                dirVersion = nextVer,
                lastVisitedMs = nowMs,
            ).also { buckets[dirUri] = it }
        }

        for ((vf, key, stereo) in videos) {
            if (alreadyComplete(key)) continue
            if (!coverOnly) {
                bucket.completedKeys.remove(key)
            }
            bucket.trackedKeys.add(key)
            if (key in bucket.completedKeys || key in bucket.activeKeys) continue
            val alreadyQueued = bucket.phase1.any { it.mediaKey == key } || bucket.phase2.any { it.mediaKey == key }
            if (alreadyQueued) continue

            val phase = when {
                coverOnly -> PreviewJobPhase.COVER_ONLY
                hasPartialMemory(key) -> PreviewJobPhase.PHASE2_FILL
                else -> PreviewJobPhase.PHASE1_FAST
            }
            val task = PreviewTask(vf, key, dirUri, stereo, phase, bucket.dirVersion)
            if (phase == PreviewJobPhase.PHASE1_FAST || phase == PreviewJobPhase.COVER_ONLY) {
                bucket.phase1.addLast(task)
            } else {
                bucket.phase2.addLast(task)
            }
        }

        if (bucket.isFinished()) {
            buckets.remove(dirUri)
        }
    }

    fun prioritizeVisibleInDirectory(
        dirUri: String,
        visibleKeys: List<String>,
    ) {
        val bucket = buckets[dirUri] ?: return
        for (key in visibleKeys.asReversed()) {
            val p1 = bucket.phase1.firstOrNull { it.mediaKey == key }
            if (p1 != null) {
                bucket.phase1.remove(p1)
                bucket.phase1.addFirst(p1)
            }
            val p2 = bucket.phase2.firstOrNull { it.mediaKey == key }
            if (p2 != null) {
                bucket.phase2.remove(p2)
                bucket.phase2.addFirst(p2)
            }
        }
    }

    fun enqueuePlaybackPriority(file: VirtualFile, mediaKey: String, stereo: StereoLayout) {
        priorityQueue.clear()
        priorityQueue.addFirst(
            PreviewTask(
                file = file,
                mediaKey = mediaKey,
                dirUri = file.parentUri ?: "",
                stereoHint = stereo,
                phase = PreviewJobPhase.PRIORITY_FULL,
                dirVersion = 0L,
            )
        )
    }

    fun clearPlaybackPriority() {
        priorityQueue.clear()
    }

    fun pollNext(playingVideo: Boolean): PreviewTask? {
        // 1. Active playback video always goes first
        pollNonBusy(priorityQueue)?.let { task ->
            inFlightKeys.add(task.mediaKey)
            return task
        }
        if (playingVideo) return null

        // 2. User's current directory has strict first scheduling priority
        val curUri = currentDirUri
        if (curUri != null) {
            buckets[curUri]?.let { curBucket ->
                pollFromBucket(curBucket)?.let { return it }
            }
        }

        // 3. Previously visited directories ordered by most recently visited
        val others = buckets.values
            .filter { it.dirUri != curUri }
            .sortedByDescending { it.lastVisitedMs }

        for (bucket in others) {
            pollFromBucket(bucket)?.let { return it }
        }
        return null
    }

    private fun pollFromBucket(bucket: DirBucket): PreviewTask? {
        val task = pollNonBusy(bucket.phase1) ?: pollNonBusy(bucket.phase2) ?: return null
        inFlightKeys.add(task.mediaKey)
        bucket.activeKeys.add(task.mediaKey)
        return task
    }

    private fun pollNonBusy(q: ArrayDeque<PreviewTask>): PreviewTask? {
        val iter = q.iterator()
        while (iter.hasNext()) {
            val candidate = iter.next()
            if (!inFlightKeys.contains(candidate.mediaKey)) {
                iter.remove()
                return candidate
            }
        }
        return null
    }

    fun isCancelled(task: PreviewTask): Boolean {
        if (task.phase == PreviewJobPhase.PRIORITY_FULL) return false
        val bucket = buckets[task.dirUri] ?: return true
        return bucket.dirVersion != task.dirVersion
    }

    fun onTaskFinished(
        task: PreviewTask,
        completedFullStrip: Boolean,
        schedulePhase2: Boolean,
        requeueInterrupted: Boolean = false,
    ) {
        inFlightKeys.remove(task.mediaKey)
        if (task.phase == PreviewJobPhase.PRIORITY_FULL) {
            if (completedFullStrip) {
                buckets.values.forEach { b ->
                    if (task.mediaKey in b.trackedKeys) {
                        b.phase1.removeAll { it.mediaKey == task.mediaKey }
                        b.phase2.removeAll { it.mediaKey == task.mediaKey }
                        b.completedKeys.add(task.mediaKey)
                    }
                }
                pruneFinishedBuckets()
            } else if (requeueInterrupted && priorityQueue.none { it.mediaKey == task.mediaKey }) {
                priorityQueue.addFirst(task)
            }
            return
        }

        val bucket = buckets[task.dirUri] ?: return
        bucket.activeKeys.remove(task.mediaKey)
        if (bucket.dirVersion != task.dirVersion) {
            pruneFinishedBuckets()
            return
        }

        if (completedFullStrip) {
            bucket.phase1.removeAll { it.mediaKey == task.mediaKey }
            bucket.phase2.removeAll { it.mediaKey == task.mediaKey }
            bucket.completedKeys.add(task.mediaKey)
        } else if (requeueInterrupted) {
            // Politely interrupted (e.g. video opening/scrubbing/playback yield): put back at head
            // of Phase 2 (or keep COVER_ONLY) so it resumes incrementally from its saved mask.
            val nextPhase = if (task.phase == PreviewJobPhase.COVER_ONLY) {
                PreviewJobPhase.COVER_ONLY
            } else {
                PreviewJobPhase.PHASE2_FILL
            }
            if (bucket.phase1.none { it.mediaKey == task.mediaKey } &&
                bucket.phase2.none { it.mediaKey == task.mediaKey }
            ) {
                if (nextPhase == PreviewJobPhase.COVER_ONLY) {
                    bucket.phase1.addFirst(task.copy(phase = nextPhase))
                } else {
                    bucket.phase2.addFirst(task.copy(phase = nextPhase))
                }
            }
        } else if (schedulePhase2) {
            if (bucket.phase2.none { it.mediaKey == task.mediaKey }) {
                bucket.phase2.addLast(task.copy(phase = PreviewJobPhase.PHASE2_FILL))
            }
        }
        pruneFinishedBuckets()
    }

    fun cancelDirectory(dirUri: String) {
        val existing = buckets.remove(dirUri)
        if (existing != null) {
            cancelledVersions[dirUri] = existing.dirVersion
            existing.phase1.clear()
            existing.phase2.clear()
            existing.activeKeys.clear()
        }
    }

    fun cancelAllDirectories() {
        buckets.forEach { (uri, b) ->
            cancelledVersions[uri] = b.dirVersion
            b.phase1.clear()
            b.phase2.clear()
            b.activeKeys.clear()
        }
        buckets.clear()
    }

    fun snapshot(activeWorkerCount: Int): PreviewQueueSummary {
        val curUri = currentDirUri
        val items = buckets.values
            .filter { !it.isFinished() }
            .sortedWith(
                compareByDescending<DirBucket> { it.dirUri == curUri }
                    .thenByDescending { it.lastVisitedMs }
            )
            .map { b ->
                val pendingUnique = HashSet<String>().apply {
                    b.phase1.forEach { add(it.mediaKey) }
                    b.phase2.forEach { add(it.mediaKey) }
                }.size
                DirectoryQueueSnapshot(
                    dirUri = b.dirUri,
                    dirTitle = b.dirTitle,
                    totalVideos = b.trackedKeys.size,
                    completedVideos = b.completedKeys.size.coerceAtMost(b.trackedKeys.size),
                    activeCount = b.activeKeys.size,
                    pendingCount = pendingUnique,
                    isCurrentDir = b.dirUri == curUri,
                    lastVisitedMs = b.lastVisitedMs,
                )
            }
        return PreviewQueueSummary(directories = items, activeWorkers = activeWorkerCount)
    }

    private fun pruneFinishedBuckets() {
        val iter = buckets.entries.iterator()
        while (iter.hasNext()) {
            if (iter.next().value.isFinished()) {
                iter.remove()
            }
        }
    }
}
