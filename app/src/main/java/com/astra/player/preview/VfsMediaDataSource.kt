package com.astra.player.preview

import android.media.MediaDataSource
import com.astra.player.vfs.RandomAccessMediaStream
import com.astra.player.vfs.ReadAheadRingStream
import java.io.IOException

/**
 * 64-bit [MediaDataSource] bridge backed by Astra's [RandomAccessMediaStream] so Android's
 * hardware [android.media.MediaMetadataRetriever] can extract keyframes directly from 20GB+
 * local, SMB2/3, WebDAV, and DLNA videos without downloading the full file.
 *
 * Keeps 1 MB block caching enabled during initial header/index (`moov` / `Cues`) parsing to avoid
 * small-packet RTT stalls, then switches to small on-demand keyframe slices via
 * [enterKeyframeScrubMode] once frame extraction begins.
 */
class VfsMediaDataSource(
    private val stream: RandomAccessMediaStream,
) : MediaDataSource() {

    fun enterKeyframeScrubMode() {
        (stream as? ReadAheadRingStream)?.setScrubbingMode(true)
    }

    @Throws(IOException::class)
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size <= 0) return 0
        val total = stream.contentLength
        if (total >= 0L && position >= total) return -1
        val read = stream.readAt(position, buffer, offset, size)
        return if (read <= 0) -1 else read
    }

    override fun getSize(): Long = stream.contentLength

    @Throws(IOException::class)
    override fun close() {
        runCatching { stream.close() }
    }
}
