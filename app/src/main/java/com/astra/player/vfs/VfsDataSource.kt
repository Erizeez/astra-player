package com.astra.player.vfs

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.ContentDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import java.io.IOException
import kotlin.math.min

/**
 * Media3 [DataSource] backed by Astra's 64-bit [VfsRegistry].
 *
 * - For local `file://` URIs, delegates directly to Media3's native [FileDataSource] for zero-copy
 *   random pread seeking (~10 ms keyframe access without 1 MB ring-buffer overhead).
 * - For SMB/WebDAV/DLNA URIs, retains the active [ReadAheadRingStream] across rapid seek re-opens
 *   and propagates scrubbing mode so background prefetch halts during slider drags.
 */
@OptIn(UnstableApi::class)
class VfsDataSource(
    private val vfsRegistry: VfsRegistry,
    private val streamHolder: SharedStreamHolder,
    private val context: Context? = null,
) : BaseDataSource(/* isNetwork = */ true) {

    private var currentUri: Uri? = null
    private var currentStream: RandomAccessMediaStream? = null
    private var platformDelegate: DataSource? = null
    private var readPosition: Long = 0L
    private var bytesRemaining: Long = C.LENGTH_UNSET.toLong()
    private var opened: Boolean = false

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        val uri = dataSpec.uri
        val delegate: DataSource? = when {
            uri.scheme.equals("file", ignoreCase = true) -> FileDataSource()
            uri.scheme.equals("content", ignoreCase = true) && context != null -> ContentDataSource(context)
            else -> null
        }
        if (delegate != null) {
            platformDelegate = delegate
            currentUri = uri
            return delegate.open(dataSpec)
        }

        transferInitializing(dataSpec)
        val uriString = uri.toString()
        val stream = streamHolder.acquire(uriString, vfsRegistry)
        currentUri = uri
        currentStream = stream
        readPosition = dataSpec.position

        val totalLength = stream.contentLength
        if (totalLength >= 0L && readPosition > totalLength) {
            throw IOException("Position out of range: $readPosition > $totalLength")
        }

        bytesRemaining = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            totalLength >= 0L -> totalLength - readPosition
            else -> C.LENGTH_UNSET.toLong()
        }

        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        platformDelegate?.let { return it.read(buffer, offset, length) }
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val stream = currentStream ?: return C.RESULT_END_OF_INPUT

        val toRead = if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
            length
        } else {
            min(bytesRemaining, length.toLong()).toInt()
        }

        val read = stream.readAt(readPosition, buffer, offset, toRead)
        if (read <= 0) {
            return C.RESULT_END_OF_INPUT
        }

        readPosition += read.toLong()
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            bytesRemaining -= read.toLong()
        }
        bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri? = platformDelegate?.uri ?: currentUri

    override fun close() {
        platformDelegate?.let {
            runCatching { it.close() }
            platformDelegate = null
            currentUri = null
            return
        }
        currentUri = null
        currentStream = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    class Factory(
        private val vfsRegistry: VfsRegistry,
        private val streamHolder: SharedStreamHolder,
        private val context: Context? = null,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = VfsDataSource(vfsRegistry, streamHolder, context)
    }
}

/**
 * Retains the active [RandomAccessMediaStream] (including its 16 MB ReadAheadRingStream) across
 * ExoPlayer's repeated close()+open(newOffset) calls during seeking on 20GB files, and propagates
 * scrubbing state so background prefetch does not compete with live slider drags.
 */
class SharedStreamHolder(
    private val lightweight: Boolean = false,
) {
    private var activeUri: String? = null
    private var activeStream: RandomAccessMediaStream? = null
    @Volatile
    private var scrubbingMode: Boolean = false

    @Synchronized
    @Throws(IOException::class)
    fun acquire(uri: String, vfsRegistry: VfsRegistry): RandomAccessMediaStream {
        val existing = activeStream
        if (existing != null && activeUri == uri) {
            (existing as? ReadAheadRingStream)?.setScrubbingMode(scrubbingMode)
            return existing
        }
        releaseAllAsync()
        val opened = if (lightweight) {
            vfsRegistry.openRandomAccessLightweight(uri)
        } else {
            vfsRegistry.openRandomAccess(uri)
        }
        (opened as? ReadAheadRingStream)?.setScrubbingMode(scrubbingMode)
        activeUri = uri
        activeStream = opened
        return opened
    }

    @Synchronized
    fun getActiveStreamIfMatching(uri: String): RandomAccessMediaStream? {
        return if (activeUri == uri) activeStream else null
    }

    @Synchronized
    fun setScrubbingMode(active: Boolean) {
        scrubbingMode = active
        (activeStream as? ReadAheadRingStream)?.setScrubbingMode(active)
    }

    /**
     * Detaches the active stream immediately without blocking the caller (e.g. Android Main Thread)
     * and closes the underlying SMB/HTTP socket on a background daemon thread.
     */
    fun releaseAllAsync() {
        val toClose: RandomAccessMediaStream?
        synchronized(this) {
            toClose = activeStream
            activeStream = null
            activeUri = null
        }
        if (toClose != null) {
            closeExecutor.execute {
                runCatching { toClose.close() }
            }
        }
    }

    @Synchronized
    fun releaseAll() {
        runCatching { activeStream?.close() }
        activeStream = null
        activeUri = null
    }

    companion object {
        private val closeExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "AstraStreamCloser").apply { isDaemon = true }
        }
    }
}
