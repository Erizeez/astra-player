package com.astra.astv.core

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer

/**
 * 64-bit random-access stream abstraction shared between `:astv-core` and `:astv-xr-player`.
 * All offsets are strictly 64-bit [Long] to support 20GB+ files cleanly.
 */
interface AstvRandomAccessStream : Closeable {
    val contentLength: Long
    val resolvedUri: String

    @Throws(IOException::class)
    fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, length: Int): Int
}

/**
 * Zero-copy kernel pread() stream backed by an open [ParcelFileDescriptor] granted via FileProvider.
 * Survives parent process backgrounding/freezing and requires zero storage permission in companion APK.
 */
class PfdAstvStream(
    private val pfd: ParcelFileDescriptor,
    override val resolvedUri: String,
) : AstvRandomAccessStream {
    private val fd = pfd.fileDescriptor

    override val contentLength: Long = try {
        val sz = Os.fstat(fd).st_size
        if (sz >= 0L) sz else pfd.statSize
    } catch (_: Throwable) {
        pfd.statSize
    }

    @Throws(IOException::class)
    override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, length: Int): Int {
        if (length <= 0) return 0
        if (offset < 0L) throw IOException("Negative read offset: $offset")
        if (contentLength >= 0L && offset >= contentLength) return -1
        val maxRead = if (contentLength >= 0L) {
            minOf(length.toLong(), contentLength - offset).toInt()
        } else {
            length
        }
        if (maxRead <= 0) return -1
        return try {
            val n = Os.pread(fd, buffer, dstOffset, maxRead, offset)
            if (n == 0) -1 else n
        } catch (e: ErrnoException) {
            throw IOException("Os.pread failed at offset=$offset len=$maxRead: ${e.message}", e)
        }
    }

    override fun close() {
        runCatching { pfd.close() }
    }
}

class FileAstvStream(
    private val file: File,
) : AstvRandomAccessStream {
    private val raf = RandomAccessFile(file, "r")
    private val channel = raf.channel

    override val resolvedUri: String = file.toURI().toString()
    override val contentLength: Long = file.length()

    @Throws(IOException::class)
    override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, length: Int): Int {
        if (length <= 0) return 0
        if (offset < 0L) throw IOException("Negative read offset: $offset")
        if (offset >= contentLength) return -1
        val maxRead = minOf(length.toLong(), contentLength - offset).toInt()
        val bb = ByteBuffer.wrap(buffer, dstOffset, maxRead)
        var total = 0
        while (total < maxRead) {
            val n = channel.read(bb, offset + total.toLong())
            if (n < 0) break
            if (n == 0) break
            total += n
        }
        return if (total == 0) -1 else total
    }

    override fun close() {
        runCatching { channel.close() }
        runCatching { raf.close() }
    }
}

/**
 * Zero-dependency 64-bit HTTP Range stream designed for streaming over `:app`'s loopback
 * `LocalVfsHttpProxy` (`127.0.0.1`) or direct HTTP servers.
 */
class HttpRangeAstvStream(
    override val resolvedUri: String,
    private val connectTimeoutMs: Int = 8_000,
    private val readTimeoutMs: Int = 25_000,
) : AstvRandomAccessStream {
    override val contentLength: Long = probeContentLength()

    @Throws(IOException::class)
    private fun probeContentLength(): Long {
        val url = URL(resolvedUri)
        val headConn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "HEAD"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("Accept-Encoding", "identity")
        }
        try {
            val code = headConn.responseCode
            val len = headConn.getHeaderFieldLong("Content-Length", -1L)
            if (code in 200..299 && len >= 0L) return len
        } finally {
            headConn.disconnect()
        }

        val probeConn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("Range", "bytes=0-0")
        }
        try {
            val code = probeConn.responseCode
            val cr = probeConn.getHeaderField("Content-Range")
            if (cr != null && '/' in cr) {
                val totalStr = cr.substringAfterLast('/').trim()
                totalStr.toLongOrNull()?.let { return it }
            }
            if (code == 200) {
                val len = probeConn.getHeaderFieldLong("Content-Length", -1L)
                if (len >= 0L) return len
            }
            throw IOException("Unable to determine HTTP content length (code=$code)")
        } finally {
            probeConn.disconnect()
        }
    }

    @Throws(IOException::class)
    override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, length: Int): Int {
        if (length <= 0) return 0
        if (offset < 0L) throw IOException("Negative read offset: $offset")
        if (contentLength >= 0L && offset >= contentLength) return -1
        val maxRead = if (contentLength >= 0L) {
            minOf(length.toLong(), contentLength - offset).toInt()
        } else {
            length
        }
        if (maxRead <= 0) return -1

        var lastErr: IOException? = null
        repeat(2) { attempt ->
            val conn = (URL(resolvedUri).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                setRequestProperty("Accept-Encoding", "identity")
                val endInclusive = offset + maxRead.toLong() - 1L
                setRequestProperty("Range", "bytes=$offset-$endInclusive")
            }
            try {
                val code = conn.responseCode
                if (code != HttpURLConnection.HTTP_PARTIAL && !(code == HttpURLConnection.HTTP_OK && offset == 0L)) {
                    throw IOException("HTTP range failed code=$code offset=$offset len=$maxRead")
                }
                val stream = conn.inputStream
                var readTotal = 0
                while (readTotal < maxRead) {
                    val n = stream.read(buffer, dstOffset + readTotal, maxRead - readTotal)
                    if (n < 0) break
                    readTotal += n
                }
                return if (readTotal == 0) -1 else readTotal
            } catch (e: IOException) {
                lastErr = e
                if (attempt == 0) {
                    runCatching { Thread.sleep(25L) }
                }
            } finally {
                conn.disconnect()
            }
        }
        throw lastErr ?: IOException("HTTP range read failed at offset=$offset")
    }

    override fun close() = Unit
}
