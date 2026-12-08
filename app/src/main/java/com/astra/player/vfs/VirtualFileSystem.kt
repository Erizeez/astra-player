package com.astra.player.vfs

import com.astra.player.model.SourceProtocol
import com.astra.player.model.VirtualFile
import java.io.Closeable
import java.io.IOException

/**
 * 64-bit random-access stream abstraction used across Local, SMB2/3, WebDAV, and DLNA.
 * All offsets and lengths strictly use [Long] to support 20GB+ single media files safely.
 */
interface RandomAccessMediaStream : Closeable {
    val contentLength: Long
    val supportsSeek: Boolean
    val resolvedUri: String

    @Throws(IOException::class)
    fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, length: Int): Int
}

interface MediaSourceProvider {
    val protocol: SourceProtocol

    suspend fun listDirectory(uri: String): List<VirtualFile>

    suspend fun getFileInfo(uri: String): VirtualFile?

    @Throws(IOException::class)
    fun openRandomAccess(uri: String): RandomAccessMediaStream

    /**
     * Opens a lightweight random-access stream without background sequential read-ahead prefetch
     * (used by thumbnail extraction & metadata probing so they never cause Wi-Fi prefetch storms).
     */
    @Throws(IOException::class)
    fun openRandomAccessLightweight(uri: String): RandomAccessMediaStream = openRandomAccess(uri)

    /**
     * Reads small sidecar files (subtitles, posters) with a strict byte ceiling so a misnamed
     * multi-gigabyte file can never exhaust headset RAM.
     */
    suspend fun readSmallFile(uri: String, maxBytes: Long = DEFAULT_SMALL_FILE_CAP): ByteArray

    companion object {
        const val DEFAULT_SMALL_FILE_CAP: Long = 10L * 1024L * 1024L // 10 MB hard cap
    }
}

class VfsRegistry(
    providers: List<MediaSourceProvider>,
) {
    private val byProtocol: Map<SourceProtocol, MediaSourceProvider> =
        providers.associateBy { it.protocol }

    fun providerFor(protocol: SourceProtocol): MediaSourceProvider {
        return byProtocol[protocol]
            ?: throw IllegalArgumentException("No VFS provider registered for $protocol")
    }

    fun providerForUri(uri: String): MediaSourceProvider {
        val protocol = detectProtocol(uri)
        return providerFor(protocol)
    }

    suspend fun listDirectory(uri: String): List<VirtualFile> =
        providerForUri(uri).listDirectory(uri)

    suspend fun getFileInfo(uri: String): VirtualFile? =
        providerForUri(uri).getFileInfo(uri)

    @Throws(IOException::class)
    fun openRandomAccess(uri: String): RandomAccessMediaStream =
        providerForUri(uri).openRandomAccess(uri)

    @Throws(IOException::class)
    fun openRandomAccessLightweight(uri: String): RandomAccessMediaStream =
        providerForUri(uri).openRandomAccessLightweight(uri)

    suspend fun readSmallFile(uri: String, maxBytes: Long = MediaSourceProvider.DEFAULT_SMALL_FILE_CAP): ByteArray =
        providerForUri(uri).readSmallFile(uri, maxBytes)

    companion object {
        fun detectProtocol(uri: String): SourceProtocol = when {
            uri.startsWith("smb://", ignoreCase = true) -> SourceProtocol.SMB
            uri.startsWith("webdav://", ignoreCase = true) -> SourceProtocol.WEBDAV
            uri.startsWith("dlna://", ignoreCase = true) -> SourceProtocol.DLNA
            else -> SourceProtocol.LOCAL
        }
    }
}
