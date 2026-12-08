package com.astra.player.vfs

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

/**
 * Lightweight, zero-dependency 64-bit HTTP/1.1 Range loopback server (`127.0.0.1` only) backed by
 * Astra's [VfsRegistry] + [SharedStreamHolder] (`ReadAheadRingStream`).
 *
 * Allows PICO OS 6's native `CypressMediaPlayer` (which natively decodes double-buffer MV-HEVC
 * spatial videos via `VideoDimensionMode.MULTIPLE_VIEW`) to stream 20GB+ SMB2/3, WebDAV, and DLNA
 * files with full 64-bit byte-range seeking and zero external network exposure.
 */
class LocalVfsHttpProxy(
    private val vfsRegistry: VfsRegistry,
    private val streamHolder: SharedStreamHolder,
) : Closeable {

    private val sessionToken: String = generateToken()
    private val nextStreamId = AtomicLong(1L)
    private val registeredUris = ConcurrentHashMap<String, String>()
    private val running = AtomicBoolean(false)

    @Volatile
    private var serverSocket: ServerSocket? = null
    private val workerPool = Executors.newCachedThreadPool { r ->
        Thread(r, "AstraLoopbackProxy").apply { isDaemon = true }
    }

    @Synchronized
    @Throws(IOException::class)
    fun ensureStarted(): Int {
        serverSocket?.let { sock ->
            if (!sock.isClosed && running.get()) return sock.localPort
        }
        val loopback = InetAddress.getByName("127.0.0.1")
        val sock = ServerSocket(0, 16, loopback)
        serverSocket = sock
        running.set(true)
        workerPool.execute { acceptLoop(sock) }
        return sock.localPort
    }

    /**
     * Registers [vfsUri] for local loopback playback and returns a token-protected localhost URL
     * preserving the original file extension (e.g. `.mov` / `.mp4`) for demuxer sniffing.
     */
    @Throws(IOException::class)
    fun registerUri(vfsUri: String): String {
        val port = ensureStarted()
        val id = nextStreamId.getAndIncrement().toString()
        registeredUris.clear()
        registeredUris[id] = vfsUri
        val ext = vfsUri.substringBefore('?').substringAfterLast('.', "")
            .lowercase(Locale.US)
            .takeIf { it.length in 2..5 && it.all { ch -> ch.isLetterOrDigit() } }
            ?: "mp4"
        return "http://127.0.0.1:$port/$sessionToken/$id/media.$ext"
    }

    private fun acceptLoop(sock: ServerSocket) {
        while (running.get() && !sock.isClosed) {
            try {
                val client = sock.accept()
                workerPool.execute { handleClient(client) }
            } catch (_: SocketException) {
                break
            } catch (_: Throwable) {
                if (!running.get()) break
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 30_000
            val input = BufferedInputStream(sock.getInputStream(), 8 * 1024)
            val output = BufferedOutputStream(sock.getOutputStream(), 64 * 1024)

            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                writeSimpleStatus(output, 400, "Bad Request")
                return
            }
            val method = parts[0].uppercase(Locale.US)
            if (method != "GET" && method != "HEAD") {
                writeSimpleStatus(output, 405, "Method Not Allowed")
                return
            }
            val rawPath = parts[1].substringBefore('?')

            // Read HTTP headers
            var rangeHeader: String? = null
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val name = line.substring(0, colon).trim().lowercase(Locale.US)
                    if (name == "range") {
                        rangeHeader = line.substring(colon + 1).trim()
                    }
                }
            }

            // Validate /<token>/<streamId>/...
            val segs = rawPath.trimStart('/').split('/')
            if (segs.size < 2 || segs[0] != sessionToken) {
                writeSimpleStatus(output, 403, "Forbidden")
                return
            }
            val vfsUri = registeredUris[segs[1]]
            if (vfsUri == null) {
                writeSimpleStatus(output, 404, "Not Found")
                return
            }

            val stream = try {
                streamHolder.acquire(vfsUri, vfsRegistry)
            } catch (_: Throwable) {
                writeSimpleStatus(output, 502, "Bad Gateway")
                return
            }

            val totalLength = stream.contentLength
            val contentType = guessMimeType(rawPath)

            if (totalLength < 0L) {
                writeHeaders(
                    output = output,
                    statusCode = 200,
                    statusText = "OK",
                    contentType = contentType,
                    contentLength = -1L,
                    contentRange = null,
                )
                if (method == "HEAD") return
                streamRange(stream, 0L, Long.MAX_VALUE, output)
                return
            }

            if (rangeHeader != null && rangeHeader.startsWith("bytes=", ignoreCase = true)) {
                val parsed = parseByteRange(rangeHeader.substring(6).trim(), totalLength)
                if (parsed == null) {
                    val resp = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                        "Content-Range: bytes */$totalLength\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: close\r\n\r\n"
                    output.write(resp.toByteArray(Charsets.US_ASCII))
                    output.flush()
                    return
                }
                val (start, end) = parsed
                val length = (end - start) + 1L
                writeHeaders(
                    output = output,
                    statusCode = 206,
                    statusText = "Partial Content",
                    contentType = contentType,
                    contentLength = length,
                    contentRange = "bytes $start-$end/$totalLength",
                )
                if (method == "HEAD") return
                streamRange(stream, start, length, output)
            } else {
                writeHeaders(
                    output = output,
                    statusCode = 200,
                    statusText = "OK",
                    contentType = contentType,
                    contentLength = totalLength,
                    contentRange = null,
                )
                if (method == "HEAD") return
                streamRange(stream, 0L, totalLength, output)
            }
        }
    }

    private fun streamRange(
        stream: RandomAccessMediaStream,
        startOffset: Long,
        lengthToSend: Long,
        output: BufferedOutputStream,
    ) {
        val buf = ByteArray(128 * 1024)
        var offset = startOffset
        var remaining = lengthToSend
        try {
            while (remaining > 0L && running.get()) {
                val toRead = min(buf.size.toLong(), remaining).toInt()
                val n = stream.readAt(offset, buf, 0, toRead)
                if (n <= 0) break
                output.write(buf, 0, n)
                offset += n.toLong()
                if (lengthToSend != Long.MAX_VALUE) {
                    remaining -= n.toLong()
                }
            }
            output.flush()
        } catch (_: IOException) {
            // Client aborted range request (normal during seek/close)
        }
    }

    private fun writeHeaders(
        output: BufferedOutputStream,
        statusCode: Int,
        statusText: String,
        contentType: String,
        contentLength: Long,
        contentRange: String?,
    ) {
        val sb = StringBuilder(256)
        sb.append("HTTP/1.1 ").append(statusCode).append(' ').append(statusText).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        if (contentRange != null) {
            sb.append("Content-Range: ").append(contentRange).append("\r\n")
        }
        if (contentLength >= 0L) {
            sb.append("Content-Length: ").append(contentLength).append("\r\n")
        }
        sb.append("Connection: close\r\n\r\n")
        output.write(sb.toString().toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    private fun writeSimpleStatus(output: BufferedOutputStream, code: Int, text: String) {
        runCatching {
            val resp = "HTTP/1.1 $code $text\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            output.write(resp.toByteArray(Charsets.US_ASCII))
            output.flush()
        }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val sb = StringBuilder(128)
        while (sb.length < 4096) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) {
            runCatching { serverSocket?.close() }
            return
        }
        registeredUris.clear()
        runCatching { serverSocket?.close() }
        serverSocket = null
        workerPool.shutdownNow()
    }

    companion object {
        internal fun parseByteRange(spec: String, totalLength: Long): Pair<Long, Long>? {
            if (totalLength <= 0L) return null
            val firstRange = spec.substringBefore(',').trim()
            val dash = firstRange.indexOf('-')
            if (dash < 0) return null
            val startStr = firstRange.substring(0, dash).trim()
            val endStr = firstRange.substring(dash + 1).trim()

            return if (startStr.isEmpty()) {
                val suffix = endStr.toLongOrNull() ?: return null
                if (suffix <= 0L) return null
                val start = (totalLength - suffix).coerceAtLeast(0L)
                start to (totalLength - 1L)
            } else {
                val start = startStr.toLongOrNull() ?: return null
                if (start < 0L || start >= totalLength) return null
                val end = if (endStr.isEmpty()) {
                    totalLength - 1L
                } else {
                    val parsedEnd = endStr.toLongOrNull() ?: return null
                    if (parsedEnd < start) return null
                    min(parsedEnd, totalLength - 1L)
                }
                start to end
            }
        }

        private fun guessMimeType(path: String): String = when (path.substringAfterLast('.', "").lowercase(Locale.US)) {
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "ts", "m2ts" -> "video/mp2t"
            else -> "video/mp4"
        }

        private fun generateToken(): String {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
