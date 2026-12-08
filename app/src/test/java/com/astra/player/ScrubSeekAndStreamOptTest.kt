package com.astra.player

import com.astra.player.player.ScrubSeekCoalescer
import com.astra.player.vfs.RandomAccessMediaStream
import com.astra.player.vfs.ReadAheadRingStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class ScrubSeekAndStreamOptTest {

    @Test
    fun scrubCoalescerDispatchesCompletionDrivenWithoutFlushingInFlightFrame() {
        val coalescer = ScrubSeekCoalescer(minStepMs = 150L)
        coalescer.begin()

        // First drag position dispatches immediately
        assertEquals(10_000L, coalescer.request(10_000L))
        assertTrue(coalescer.isSeekInFlight)

        // Rapid intermediate drags while frame 1 is decoding are coalesced, not dispatched
        assertNull(coalescer.request(12_000L))
        assertNull(coalescer.request(15_000L))
        assertNull(coalescer.request(25_000L))

        // Once frame 1 settles, the latest position (25_000L) dispatches immediately
        assertEquals(25_000L, coalescer.onSeekSettled())
        assertTrue(coalescer.isSeekInFlight)

        // Tiny jitter (< 150ms) does not trigger another redundant seek
        assertNull(coalescer.request(25_050L))
        assertNull(coalescer.onSeekSettled())
        assertFalse(coalescer.isSeekInFlight)

        coalescer.end()
        assertFalse(coalescer.isScrubbing)
    }

    @Test
    fun ringStreamPinsHeaderTailIndicesAndUsesSmallDirectReadsWhileScrubbing() {
        val chunkSize = 64 * 1024 // 64 KB blocks for fast deterministic test
        val totalBytes = 40L * chunkSize.toLong()
        val upstreamReadCalls = AtomicInteger(0)
        val upstreamBytesRead = AtomicLong(0L)

        val fakeUpstream = object : RandomAccessMediaStream {
            override val contentLength: Long = totalBytes
            override val supportsSeek: Boolean = true
            override val resolvedUri: String = "smb://test/large.mkv"

            override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, length: Int): Int {
                upstreamReadCalls.incrementAndGet()
                val avail = (totalBytes - offset).coerceAtMost(length.toLong()).toInt()
                if (avail <= 0) return -1
                for (i in 0 until avail) {
                    buffer[dstOffset + i] = ((offset + i) and 0xFF).toByte()
                }
                upstreamBytesRead.addAndGet(avail.toLong())
                return avail
            }

            override fun close() = Unit
        }

        val ring = ReadAheadRingStream(
            upstream = fakeUpstream,
            chunkSizeBytes = chunkSize,
            maxCachedChunks = 4,
            prefetchAheadChunks = 0,
        )

        try {
            val buf = ByteArray(4096)

            // Read header (chunk 0) and tail (last chunk 39) -> both should be pinned
            assertEquals(4096, ring.readAt(0L, buf, 0, 4096))
            assertEquals(4096, ring.readAt(totalBytes - 4096L, buf, 0, 4096))

            // Thrash LRU cache with 10 middle chunks (far exceeding maxCachedChunks = 4)
            for (c in 5 until 15) {
                ring.readAt(c.toLong() * chunkSize.toLong(), buf, 0, 4096)
            }

            // Re-read header and tail -> MUST hit pinned cache with ZERO upstream reads
            val callsBeforePinnedCheck = upstreamReadCalls.get()
            assertEquals(4096, ring.readAt(1024L, buf, 0, 4096))
            assertEquals(2048, ring.readAt(totalBytes - 2048L, buf, 0, 4096))
            assertEquals(callsBeforePinnedCheck, upstreamReadCalls.get())

            // Enable scrubbing mode -> cache-miss read in middle should only fetch requested 4 KB (not full 64 KB chunk!)
            ring.setScrubbingMode(true)
            val bytesBeforeScrubRead = upstreamBytesRead.get()
            assertEquals(4096, ring.readAt(25L * chunkSize.toLong(), buf, 0, 4096))
            assertEquals(4096L, upstreamBytesRead.get() - bytesBeforeScrubRead)
        } finally {
            ring.close()
        }
    }
}
