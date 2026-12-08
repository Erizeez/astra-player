package com.astra.player.vfs

import android.util.Log
import java.io.IOException
import java.io.InterruptedIOException
import java.util.LinkedHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

/**
 * Bounded in-memory chunked LRU + asynchronous read-ahead buffer for 20GB+ LAN streaming.
 *
 * Key properties:
 * - Strictly 64-bit [Long] chunk indices and byte offsets (safe for 20GB–1TB+ files).
 * - Hard RAM ceiling: [maxCachedChunks] * [chunkSizeBytes] + up to 4 pinned header/tail index blocks.
 * - Eliminates RTT stalls over Wi-Fi SMB/WebDAV by prefetching ahead in 1 MB blocks.
 * - Pins first 2 and last 2 chunks (MP4 moov / MKV Cues) so repeated long seeks never re-download indices.
 * - Scrubbing-aware: when [setScrubbingMode] is enabled, halts background prefetch and bypasses full
 *   1 MB block fills on cache miss so keyframe reads return immediately (~64–256 KB).
 * - Zero disk writes to headset flash storage.
 */
class ReadAheadRingStream(
    private val upstream: RandomAccessMediaStream,
    private val chunkSizeBytes: Int = DEFAULT_CHUNK_SIZE,
    private val maxCachedChunks: Int = DEFAULT_MAX_CHUNKS,
    private val prefetchAheadChunks: Int = DEFAULT_PREFETCH_AHEAD,
) : RandomAccessMediaStream {

    private data class CachedChunk(
        val data: ByteArray,
        val validLength: Int,
    )

    private val lock = Object()
    private val closed = AtomicBoolean(false)
    private val scrubbing = AtomicBoolean(false)
    private val desiredStartChunk = AtomicLong(-1L)

    // Pinned header/tail chunks (first 2 & last 2 blocks) so MP4 moov / MKV Cues stay in RAM across seeks
    private val pinnedChunks = HashMap<Long, CachedChunk>(4)

    // Access-ordered LRU cache bounded strictly by maxCachedChunks
    private val cache = object : LinkedHashMap<Long, CachedChunk>(maxCachedChunks + 2, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, CachedChunk>?): Boolean {
            return size > maxCachedChunks
        }
    }

    // Track in-flight chunk fetches so reader and prefetcher don't duplicate SMB/HTTP reads
    private val inFlight = HashSet<Long>()
    // Count active foreground readers so background prefetch yields and never steals SMB lock during open/seek
    private val foregroundReaders = java.util.concurrent.atomic.AtomicInteger(0)
    private val executor = if (prefetchAheadChunks > 0) {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "AstraReadAhead").apply { isDaemon = true }
        }
    } else {
        null
    }
    @Volatile
    private var prefetchTask: Future<*>? = null

    override val contentLength: Long
        get() = upstream.contentLength

    override val supportsSeek: Boolean
        get() = upstream.supportsSeek

    override val resolvedUri: String
        get() = upstream.resolvedUri

    fun setScrubbingMode(active: Boolean) {
        val prev = scrubbing.getAndSet(active)
        if (active && !prev) {
            desiredStartChunk.set(-1L)
            prefetchTask?.cancel(false)
        }
    }

    fun isScrubbingMode(): Boolean = scrubbing.get()

    private fun isPinnedChunkIndex(chunkIndex: Long): Boolean {
        if (chunkIndex < 2L) return true
        val totalLen = contentLength
        if (totalLen <= 0L) return false
        val lastChunk = (totalLen - 1L) / chunkSizeBytes.toLong()
        return chunkIndex >= (lastChunk - 1L).coerceAtLeast(0L)
    }

    @Throws(IOException::class)
    override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, length: Int): Int {
        if (closed.get()) throw IOException("ReadAheadRingStream is closed")
        if (length <= 0) return 0
        val totalLen = contentLength
        if (totalLen >= 0L && offset >= totalLen) return -1

        val chunkSizeLong = chunkSizeBytes.toLong()
        val chunkIndex = offset / chunkSizeLong
        val offsetInChunk = (offset % chunkSizeLong).toInt()

        // Fast path: check pinned or LRU cache first
        val cached = synchronized(lock) {
            pinnedChunks[chunkIndex] ?: cache[chunkIndex]
        }
        if (cached != null) {
            if (!scrubbing.get()) {
                triggerPrefetch(chunkIndex + 1L)
            }
            if (offsetInChunk >= cached.validLength) return -1
            val toCopy = min(length, cached.validLength - offsetInChunk)
            System.arraycopy(cached.data, offsetInChunk, buffer, dstOffset, toCopy)
            return toCopy
        }

        // During active scrubbing, bypass full 1 MB block fetch on cache miss (except pinned index blocks)
        // so ExoPlayer receives the exact keyframe slice immediately without waiting for 1 MB over Wi-Fi.
        if (scrubbing.get() && !isPinnedChunkIndex(chunkIndex)) {
            val cappedLen = min(length, SCRUB_DIRECT_READ_MAX_BYTES)
            return upstream.readAt(offset, buffer, dstOffset, cappedLen)
        }

        // Always fetch the foreground chunk FIRST before triggering background prefetch so prefetch
        // never races or blocks initial file-open / moov seeks on synchronized SMB handles.
        foregroundReaders.incrementAndGet()
        val chunk = try {
            getOrFetchChunk(chunkIndex)
        } finally {
            foregroundReaders.decrementAndGet()
        } ?: return -1

        if (!scrubbing.get()) {
            triggerPrefetch(chunkIndex + 1L)
        }
        if (offsetInChunk >= chunk.validLength) return -1

        val available = chunk.validLength - offsetInChunk
        val toCopy = min(length, available)
        System.arraycopy(chunk.data, offsetInChunk, buffer, dstOffset, toCopy)
        return toCopy
    }

    @Throws(IOException::class)
    private fun getOrFetchChunk(chunkIndex: Long): CachedChunk? {
        while (true) {
            if (closed.get()) throw IOException("Stream closed")
            var shouldFetch = false
            synchronized(lock) {
                pinnedChunks[chunkIndex]?.let { return it }
                cache[chunkIndex]?.let { return it }
                if (!inFlight.contains(chunkIndex)) {
                    inFlight.add(chunkIndex)
                    shouldFetch = true
                } else {
                    try {
                        lock.wait(250L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException("Interrupted waiting for chunk $chunkIndex")
                    }
                }
            }
            if (shouldFetch) {
                return fetchChunkIntoCache(chunkIndex)
            }
        }
    }

    @Throws(IOException::class)
    private fun fetchChunkIntoCache(chunkIndex: Long): CachedChunk? {
        val chunkOffset = chunkIndex * chunkSizeBytes.toLong()
        val totalLen = contentLength
        if (totalLen >= 0L && chunkOffset >= totalLen) {
            synchronized(lock) {
                inFlight.remove(chunkIndex)
                lock.notifyAll()
            }
            return null
        }

        val targetLen = if (totalLen >= 0L) {
            min(chunkSizeBytes.toLong(), totalLen - chunkOffset).toInt()
        } else {
            chunkSizeBytes
        }

        val buf = ByteArray(targetLen)
        var filled = 0
        try {
            while (filled < targetLen && !closed.get()) {
                val n = upstream.readAt(chunkOffset + filled.toLong(), buf, filled, targetLen - filled)
                if (n <= 0) break
                filled += n
            }
        } catch (e: IOException) {
            synchronized(lock) {
                inFlight.remove(chunkIndex)
                lock.notifyAll()
            }
            throw e
        } catch (t: Throwable) {
            synchronized(lock) {
                inFlight.remove(chunkIndex)
                lock.notifyAll()
            }
            throw IOException("Upstream read failed at chunk $chunkIndex (offset=$chunkOffset)", t)
        }

        val chunk = if (filled > 0) CachedChunk(buf, filled) else null
        synchronized(lock) {
            inFlight.remove(chunkIndex)
            if (chunk != null && !closed.get()) {
                if (isPinnedChunkIndex(chunkIndex)) {
                    pinnedChunks[chunkIndex] = chunk
                } else {
                    cache[chunkIndex] = chunk
                }
            }
            lock.notifyAll()
        }
        return chunk
    }

    private fun triggerPrefetch(nextChunk: Long) {
        val exec = executor ?: return
        if (closed.get() || scrubbing.get() || prefetchAheadChunks <= 0) return
        val totalLen = contentLength
        if (totalLen >= 0L && nextChunk * chunkSizeBytes.toLong() >= totalLen) return

        val prev = desiredStartChunk.getAndSet(nextChunk)
        val existing = prefetchTask
        val jumped = prev < 0L || nextChunk < prev || nextChunk > prev + prefetchAheadChunks
        if (!jumped && existing != null && !existing.isDone) return

        prefetchTask = exec.submit {
            runPrefetchWindow()
        }
    }

    private fun runPrefetchWindow() {
        while (!closed.get() && !scrubbing.get()) {
            if (foregroundReaders.get() > 0) return
            val start = desiredStartChunk.get()
            if (start < 0L) return
            var fetchedAny = false
            for (i in 0 until prefetchAheadChunks) {
                if (closed.get() || scrubbing.get() || foregroundReaders.get() > 0) return
                val currentDesired = desiredStartChunk.get()
                if (currentDesired < start || currentDesired > start + prefetchAheadChunks) {
                    break
                }
                val idx = start + i.toLong()
                val totalLen = contentLength
                if (totalLen >= 0L && idx * chunkSizeBytes.toLong() >= totalLen) return

                var claimed = false
                synchronized(lock) {
                    if (!pinnedChunks.containsKey(idx) && !cache.containsKey(idx) && !inFlight.contains(idx)) {
                        inFlight.add(idx)
                        claimed = true
                    }
                }
                if (claimed) {
                    fetchedAny = true
                    try {
                        fetchChunkIntoCache(idx)
                    } catch (_: InterruptedIOException) {
                        return
                    } catch (e: IOException) {
                        if (!closed.get()) {
                            Log.w(TAG, "Prefetch chunk $idx failed: ${e.message}")
                        }
                        return
                    }
                }
            }
            if (!fetchedAny) return
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        prefetchTask?.cancel(true)
        executor?.shutdownNow()
        synchronized(lock) {
            pinnedChunks.clear()
            cache.clear()
            inFlight.clear()
            lock.notifyAll()
        }
        runCatching { upstream.close() }
    }

    companion object {
        private const val TAG = "ReadAheadRingStream"
        const val DEFAULT_CHUNK_SIZE = 1024 * 1024 // 1 MB per block
        const val DEFAULT_MAX_CHUNKS = 16 // 16 MB hard RAM cap
        const val DEFAULT_PREFETCH_AHEAD = 6 // 6 MB background read-ahead
        const val SCRUB_DIRECT_READ_MAX_BYTES = 256 * 1024 // 256 KB max direct slice while scrubbing
    }
}
