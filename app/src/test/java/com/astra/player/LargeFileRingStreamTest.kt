package com.astra.player

import com.astra.player.vfs.RandomAccessMediaStream
import com.astra.player.vfs.ReadAheadRingStream
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.min

class LargeFileRingStreamTest {

    @Test
    fun readAheadRingStream_handles24GbOffsetsWithoutOverflow() {
        val total24Gb = 24L * 1024L * 1024L * 1024L // 24 GB (> 2GB Int max and > 4GB UInt max)

        // Deterministic synthetic byte pattern based on 64-bit offset
        fun expectedByte(offset: Long): Byte = ((offset * 31L + (offset ushr 20)) and 0xFFL).toByte()

        val upstream = object : RandomAccessMediaStream {
            override val contentLength: Long = total24Gb
            override val supportsSeek: Boolean = true
            override val resolvedUri: String = "smb://nas/share/24gb_8k_vr.mkv"

            override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, length: Int): Int {
                if (offset >= total24Gb) return -1
                val n = min(length.toLong(), total24Gb - offset).toInt()
                for (i in 0 until n) {
                    buffer[dstOffset + i] = expectedByte(offset + i.toLong())
                }
                return n
            }

            override fun close() = Unit
        }

        ReadAheadRingStream(
            upstream = upstream,
            chunkSizeBytes = 256 * 1024, // 256 KB blocks for fast unit test
            maxCachedChunks = 8,
            prefetchAheadChunks = 2,
        ).use { ring ->
            val testOffsets = listOf(
                0L,
                2L * 1024L * 1024L * 1024L + 12345L, // > 2 GB
                5L * 1024L * 1024L * 1024L + 99999L, // > 4 GB
                21L * 1024L * 1024L * 1024L + 777L,  // > 20 GB
                total24Gb - 64L,                     // near 24 GB EOF
            )
            val buf = ByteArray(128)
            for (pos in testOffsets) {
                val read = ring.readAt(pos, buf, 0, buf.size)
                val expectedLen = min(buf.size.toLong(), total24Gb - pos).toInt()
                assertEquals("Unexpected read length at offset $pos", expectedLen, read)
                for (i in 0 until read) {
                    assertEquals("Byte mismatch at ${pos + i}", expectedByte(pos + i), buf[i])
                }
            }
            assertEquals(-1, ring.readAt(total24Gb, buf, 0, 16))
        }
    }
}
