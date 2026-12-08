package com.astra.player.vfs

import com.astra.player.data.ServerConfigStore
import com.astra.player.model.NasServerConfig
import com.astra.player.model.SourceProtocol
import com.astra.player.model.VirtualFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.IOException
import java.io.StringReader
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * WebDAV provider supporting Alist / OpenList / Synology / fnOS / QNAP / Nextcloud / Apache / Nginx.
 *
 * - Uses 64-bit HTTP Range streaming (`Range: bytes=<Long>-<Long>`) with `Accept-Encoding: identity`.
 * - Handles 302 cross-host redirects (common in Alist/cloud-drive mounts).
 * - Wraps streams in [ReadAheadRingStream] (16 MB bounded RAM) for smooth 20GB+ playback.
 */
class WebDavMediaProvider(
    private val serverStore: ServerConfigStore,
    private val httpClient: OkHttpClient = defaultHttpClient(),
) : MediaSourceProvider {

    override val protocol: SourceProtocol = SourceProtocol.WEBDAV

    private data class ParsedWebDavUri(
        val server: NasServerConfig,
        val path: String, // starts with "/"
    )

    private fun parseUri(uri: String): ParsedWebDavUri {
        val rest = uri.removePrefix("webdav://").removePrefix("WEBDAV://")
        val slash = rest.indexOf('/')
        val serverId = if (slash >= 0) rest.substring(0, slash) else rest
        val server = serverStore.getById(serverId)
            ?: throw IOException("WebDAV server configuration not found: $serverId")
        val path = if (slash >= 0) {
            "/" + rest.substring(slash + 1).trimStart('/')
        } else {
            "/" + server.basePath.trimStart('/')
        }
        return ParsedWebDavUri(server, path)
    }

    private fun buildHttpUrl(server: NasServerConfig, decodedPath: String): String {
        val scheme = if (server.useHttps) "https" else "http"
        val defaultPort = if (server.useHttps) 443 else 80
        val portPart = if (server.port > 0 && server.port != defaultPort) ":${server.port}" else ""
        val cleanHost = server.host.removePrefix("http://").removePrefix("https://").trimEnd('/')
        val encodedPath = decodedPath.split('/').joinToString("/") { segment ->
            if (segment.isEmpty()) "" else URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
        }
        val normalizedPath = if (encodedPath.startsWith("/")) encodedPath else "/$encodedPath"
        return "$scheme://$cleanHost$portPart$normalizedPath"
    }

    private fun addAuthHeader(builder: Request.Builder, server: NasServerConfig): Request.Builder {
        if (!server.isGuest && server.username.isNotBlank()) {
            builder.header("Authorization", Credentials.basic(server.username, server.password))
        }
        return builder
    }

    override suspend fun listDirectory(uri: String): List<VirtualFile> = withContext(Dispatchers.IO) {
        val parsed = parseUri(uri)
        val dirPath = if (parsed.path.endsWith("/")) parsed.path else "${parsed.path}/"
        val url = buildHttpUrl(parsed.server, dirPath)
        val propfindBody = PROPFIND_XML.toRequestBody("application/xml; charset=utf-8".toMediaType())
        val req = addAuthHeader(
            Request.Builder()
                .url(url)
                .method("PROPFIND", propfindBody)
                .header("Depth", "1")
                .header("Accept", "application/xml, text/xml"),
            parsed.server
        ).build()

        httpClient.newCall(req).execute().use { resp ->
            if (resp.code !in 200..299) {
                throw IOException("WebDAV PROPFIND failed (${resp.code} ${resp.message}) for $url")
            }
            val xml = resp.body?.string().orEmpty()
            parsePropfindResponse(xml, parsed.server, dirPath)
        }
    }

    override suspend fun getFileInfo(uri: String): VirtualFile? = withContext(Dispatchers.IO) {
        val parsed = parseUri(uri)
        val url = buildHttpUrl(parsed.server, parsed.path)
        val req = addAuthHeader(
            Request.Builder()
                .url(url)
                .head()
                .header("Accept-Encoding", "identity"),
            parsed.server
        ).build()
        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val size = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                val name = parsed.path.trimEnd('/').substringAfterLast('/')
                val parentPath = parsed.path.trimEnd('/').substringBeforeLast('/', "")
                VirtualFile(
                    uri = "webdav://${parsed.server.id}${parsed.path}",
                    name = name,
                    parentUri = "webdav://${parsed.server.id}/${parentPath.trimStart('/')}",
                    protocol = SourceProtocol.WEBDAV,
                    isDirectory = parsed.path.endsWith("/"),
                    sizeBytes = size,
                    mimeType = resp.header("Content-Type"),
                    serverId = parsed.server.id,
                )
            }
        }.getOrNull()
    }

    @Throws(IOException::class)
    override fun openRandomAccess(uri: String): RandomAccessMediaStream {
        val parsed = parseUri(uri)
        val url = buildHttpUrl(parsed.server, parsed.path)
        val authHeader = if (!parsed.server.isGuest && parsed.server.username.isNotBlank()) {
            Credentials.basic(parsed.server.username, parsed.server.password)
        } else {
            null
        }
        val raw = HttpRangeRandomAccessStream(
            httpClient = httpClient,
            url = url,
            authHeader = authHeader,
            resolvedUri = uri,
        )
        return ReadAheadRingStream(
            upstream = raw,
            chunkSizeBytes = ReadAheadRingStream.DEFAULT_CHUNK_SIZE,
            maxCachedChunks = ReadAheadRingStream.DEFAULT_MAX_CHUNKS,
            prefetchAheadChunks = ReadAheadRingStream.DEFAULT_PREFETCH_AHEAD,
        )
    }

    @Throws(IOException::class)
    override fun openRandomAccessLightweight(uri: String): RandomAccessMediaStream {
        val parsed = parseUri(uri)
        val url = buildHttpUrl(parsed.server, parsed.path)
        val authHeader = if (!parsed.server.isGuest && parsed.server.username.isNotBlank()) {
            Credentials.basic(parsed.server.username, parsed.server.password)
        } else {
            null
        }
        val raw = HttpRangeRandomAccessStream(
            httpClient = httpClient,
            url = url,
            authHeader = authHeader,
            resolvedUri = uri,
        )
        return ReadAheadRingStream(
            upstream = raw,
            chunkSizeBytes = 256 * 1024,
            maxCachedChunks = 4,
            prefetchAheadChunks = 0,
        )
    }

    override suspend fun readSmallFile(uri: String, maxBytes: Long): ByteArray = withContext(Dispatchers.IO) {
        val parsed = parseUri(uri)
        val url = buildHttpUrl(parsed.server, parsed.path)
        val req = addAuthHeader(
            Request.Builder()
                .url(url)
                .get()
                .header("Accept-Encoding", "identity"),
            parsed.server
        ).build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("WebDAV GET failed (${resp.code}) for $url")
            }
            val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
            if (len > maxBytes) {
                throw IOException("WebDAV sidecar file too large ($len > $maxBytes)")
            }
            val body = resp.body ?: throw IOException("Empty WebDAV response body")
            val bytes = body.bytes()
            if (bytes.size.toLong() > maxBytes) {
                throw IOException("WebDAV sidecar body exceeded cap (${bytes.size} > $maxBytes)")
            }
            bytes
        }
    }

    internal fun parsePropfindResponse(
        xml: String,
        server: NasServerConfig,
        requestedDirPath: String,
    ): List<VirtualFile> {
        val results = mutableListOf<VirtualFile>()
        val normalizedRequestDir = requestedDirPath.trimEnd('/').ifEmpty { "/" }
        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
        val parser = factory.newPullParser()
        parser.setInput(StringReader(xml))

        var inResponse = false
        var href: String? = null
        var displayName: String? = null
        var contentLength: Long = -1L
        var isCollection = false
        var lastModifiedMs = 0L
        var contentType: String? = null

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val local = parser.name.substringAfter(':').lowercase(Locale.US)
                    when (local) {
                        "response" -> {
                            inResponse = true
                            href = null
                            displayName = null
                            contentLength = -1L
                            isCollection = false
                            lastModifiedMs = 0L
                            contentType = null
                        }
                        "href" -> if (inResponse) href = parser.nextText().trim()
                        "displayname" -> if (inResponse) displayName = parser.nextText().trim()
                        "getcontentlength" -> if (inResponse) {
                            contentLength = parser.nextText().trim().toLongOrNull() ?: -1L
                        }
                        "getcontenttype" -> if (inResponse) contentType = parser.nextText().trim()
                        "getlastmodified" -> if (inResponse) {
                            lastModifiedMs = parseHttpDate(parser.nextText().trim())
                        }
                        "collection" -> if (inResponse) isCollection = true
                    }
                }
                XmlPullParser.END_TAG -> {
                    val local = parser.name.substringAfter(':').lowercase(Locale.US)
                    if (local == "response" && inResponse) {
                        inResponse = false
                        val rawHref = href
                        if (!rawHref.isNullOrBlank()) {
                            val decodedPath = extractDecodedPath(rawHref)
                            val trimmedPath = decodedPath.trimEnd('/').ifEmpty { "/" }
                            // Skip the directory itself returned as first element in Depth: 1
                            if (trimmedPath != normalizedRequestDir) {
                                val fallbackName = trimmedPath.substringAfterLast('/')
                                val itemName = displayName?.takeIf { it.isNotBlank() } ?: fallbackName
                                if (itemName.isNotBlank() && !itemName.startsWith(".")) {
                                    val parentUri = "webdav://${server.id}${if (normalizedRequestDir == "/") "/" else normalizedRequestDir}"
                                    val itemUri = "webdav://${server.id}$trimmedPath"
                                    results += VirtualFile(
                                        uri = itemUri,
                                        name = itemName,
                                        parentUri = parentUri,
                                        protocol = SourceProtocol.WEBDAV,
                                        isDirectory = isCollection || rawHref.endsWith("/"),
                                        sizeBytes = if (isCollection) -1L else contentLength,
                                        lastModifiedMs = lastModifiedMs,
                                        mimeType = contentType,
                                        serverId = server.id,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            event = parser.next()
        }

        return results.sortedWith(compareByDescending<VirtualFile> { it.isDirectory }.thenBy { it.name.lowercase() })
    }

    private fun extractDecodedPath(rawHref: String): String {
        val pathOnly = if (rawHref.startsWith("http://", true) || rawHref.startsWith("https://", true)) {
            val schemeEnd = rawHref.indexOf("://") + 3
            val pathStart = rawHref.indexOf('/', schemeEnd)
            if (pathStart >= 0) rawHref.substring(pathStart) else "/"
        } else {
            rawHref
        }
        return runCatching {
            URLDecoder.decode(pathOnly.replace("+", "%2B"), "UTF-8")
        }.getOrDefault(pathOnly)
    }

    private fun parseHttpDate(value: String): Long {
        if (value.isBlank()) return 0L
        return runCatching {
            val sdf = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
            sdf.timeZone = TimeZone.getTimeZone("GMT")
            sdf.parse(value)?.time ?: 0L
        }.getOrDefault(0L)
    }

    companion object {
        private const val PROPFIND_XML = """<?xml version="1.0" encoding="utf-8"?>
<D:propfind xmlns:D="DAV:">
  <D:prop>
    <D:displayname/>
    <D:getcontentlength/>
    <D:getcontenttype/>
    <D:getlastmodified/>
    <D:resourcetype/>
  </D:prop>
</D:propfind>"""

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }
}

/**
 * Shared 64-bit HTTP Range [RandomAccessMediaStream] used by both WebDAV and DLNA providers.
 * Always sends `Accept-Encoding: identity` so byte ranges match raw media bytes accurately even
 * on 20GB+ files.
 */
class HttpRangeRandomAccessStream(
    private val httpClient: OkHttpClient,
    private val url: String,
    private val authHeader: String?,
    override val resolvedUri: String,
    knownContentLength: Long = -1L,
) : RandomAccessMediaStream {

    override val contentLength: Long
    override val supportsSeek: Boolean

    @Volatile
    private var closed = false

    init {
        var probedLength = knownContentLength
        var probedSeek = true
        if (probedLength < 0L) {
            val headReq = Request.Builder()
                .url(url)
                .head()
                .header("Accept-Encoding", "identity")
                .apply { if (authHeader != null) header("Authorization", authHeader) }
                .build()
            runCatching {
                httpClient.newCall(headReq).execute().use { resp ->
                    if (resp.isSuccessful) {
                        resp.header("Content-Length")?.toLongOrNull()?.let { probedLength = it }
                        val acceptRanges = resp.header("Accept-Ranges")
                        if (acceptRanges != null && acceptRanges.equals("none", ignoreCase = true)) {
                            probedSeek = false
                        }
                    }
                }
            }
        }
        // Fallback probe with Range: bytes=0-0 (also resolves exact 64-bit total from Content-Range)
        if (probedLength < 0L) {
            val rangeReq = Request.Builder()
                .url(url)
                .get()
                .header("Range", "bytes=0-0")
                .header("Accept-Encoding", "identity")
                .apply { if (authHeader != null) header("Authorization", authHeader) }
                .build()
            runCatching {
                httpClient.newCall(rangeReq).execute().use { resp ->
                    if (resp.code == 206) {
                        probedSeek = true
                        val cr = resp.header("Content-Range")
                        val total = cr?.substringAfter('/', "")?.toLongOrNull()
                        if (total != null && total >= 0L) probedLength = total
                    } else if (resp.isSuccessful) {
                        resp.header("Content-Length")?.toLongOrNull()?.let { probedLength = it }
                    }
                }
            }
        }
        contentLength = probedLength
        supportsSeek = probedSeek
    }

    @Throws(IOException::class)
    override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, length: Int): Int {
        if (closed) throw IOException("HttpRangeRandomAccessStream is closed")
        if (length <= 0) return 0
        if (contentLength >= 0L && offset >= contentLength) return -1

        val endByte = if (contentLength >= 0L) {
            min(offset + length.toLong() - 1L, contentLength - 1L)
        } else {
            offset + length.toLong() - 1L
        }
        if (endByte < offset) return -1

        val req = Request.Builder()
            .url(url)
            .get()
            .header("Range", "bytes=$offset-$endByte")
            .header("Accept-Encoding", "identity")
            .apply { if (authHeader != null) header("Authorization", authHeader) }
            .build()

        httpClient.newCall(req).execute().use { resp ->
            if (resp.code == 416) return -1
            if (resp.code != 206 && resp.code != 200) {
                throw IOException("HTTP range read failed (${resp.code} ${resp.message}) at bytes=$offset-$endByte")
            }
            val body = resp.body ?: return -1
            val input = body.byteStream()
            // If server ignored Range (HTTP 200), guard against trying to skip gigabytes on HTTP 200
            if (resp.code == 200 && offset > 0L) {
                throw IOException("Server returned HTTP 200 instead of 206 Partial Content for offset=$offset")
            }
            val expected = (endByte - offset + 1L).toInt().coerceAtMost(length)
            var totalRead = 0
            while (totalRead < expected && !closed) {
                val n = input.read(buffer, dstOffset + totalRead, expected - totalRead)
                if (n <= 0) break
                totalRead += n
            }
            return if (totalRead == 0) -1 else totalRead
        }
    }

    override fun close() {
        closed = true
    }
}
