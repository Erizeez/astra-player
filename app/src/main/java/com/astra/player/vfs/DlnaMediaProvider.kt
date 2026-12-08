package com.astra.player.vfs

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import com.astra.player.data.ServerConfigStore
import com.astra.player.model.NasServerConfig
import com.astra.player.model.SourceProtocol
import com.astra.player.model.VirtualFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.IOException
import java.io.StringReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Lightweight, dependency-free DLNA / UPnP ContentDirectory provider.
 *
 * - Supports SSDP multicast LAN discovery (`urn:schemas-upnp-org:service:ContentDirectory:1`)
 *   AND manual Device Description XML URL configuration (ideal for Emulator testing via 10.0.2.2).
 * - Browses containers & media items via standard UPnP SOAP `BrowseDirectChildren`.
 * - Streams 20GB+ DLNA video items over 64-bit HTTP Range + 16 MB [ReadAheadRingStream].
 */
class DlnaMediaProvider(
    private val context: Context,
    private val serverStore: ServerConfigStore,
    private val httpClient: OkHttpClient = WebDavMediaProvider.defaultHttpClient(),
) : MediaSourceProvider {

    override val protocol: SourceProtocol = SourceProtocol.DLNA

    internal data class ResolvedDlnaService(
        val friendlyName: String,
        val controlUrl: String,
    )

    private val serviceCache = ConcurrentHashMap<String, ResolvedDlnaService>()
    private val itemCache = ConcurrentHashMap<String, VirtualFile>()

    private fun parseUri(uri: String): Pair<NasServerConfig, String> {
        val rest = uri.removePrefix("dlna://").removePrefix("DLNA://")
        val slash = rest.indexOf('/')
        val serverId = if (slash >= 0) rest.substring(0, slash) else rest
        val objectId = if (slash >= 0) rest.substring(slash + 1).ifBlank { "0" } else "0"
        val server = serverStore.getById(serverId)
            ?: throw IOException("DLNA server configuration not found: $serverId")
        return server to objectId
    }

    private fun deviceDescriptionUrl(server: NasServerConfig): String {
        val host = server.host.trim()
        if (host.startsWith("http://", true) || host.startsWith("https://", true)) {
            return host
        }
        val scheme = if (server.useHttps) "https" else "http"
        val port = if (server.port > 0) server.port else 8200
        val path = server.basePath.ifBlank { "/rootDesc.xml" }.let { if (it.startsWith("/")) it else "/$it" }
        return "$scheme://$host:$port$path"
    }

    @Throws(IOException::class)
    private fun resolveContentDirectory(server: NasServerConfig): ResolvedDlnaService {
        serviceCache[server.id]?.let { return it }
        val descUrl = deviceDescriptionUrl(server)
        val req = Request.Builder().url(descUrl).get().build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("DLNA device description fetch failed (${resp.code}) for $descUrl")
            }
            val xml = resp.body?.string().orEmpty()
            val parsed = parseDeviceDescription(xml, descUrl)
                ?: throw IOException("ContentDirectory service not found in DLNA XML: $descUrl")
            serviceCache[server.id] = parsed
            return parsed
        }
    }

    override suspend fun listDirectory(uri: String): List<VirtualFile> = withContext(Dispatchers.IO) {
        val (server, objectId) = parseUri(uri)
        val service = resolveContentDirectory(server)

        val allItems = mutableListOf<VirtualFile>()
        var startIndex = 0
        val pageSize = 200

        while (true) {
            val soapBody = buildBrowseSoap(objectId, startIndex, pageSize)
                .toRequestBody("text/xml; charset=utf-8".toMediaType())
            val req = Request.Builder()
                .url(service.controlUrl)
                .post(soapBody)
                .header("SOAPACTION", "\"urn:schemas-upnp-org:service:ContentDirectory:1#Browse\"")
                .build()

            val page = httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("DLNA Browse failed (${resp.code} ${resp.message})")
                }
                val xml = resp.body?.string().orEmpty()
                val didl = extractBrowseResultDidl(xml)
                parseDidlLite(didl, server.id, parentUri = "dlna://${server.id}/$objectId")
            }

            allItems.addAll(page.items)
            page.items.forEach { itemCache[it.uri] = it }

            startIndex += page.numberReturned
            if (page.numberReturned <= 0 || startIndex >= page.totalMatches || allItems.size >= 2000) {
                break
            }
        }

        allItems.sortedWith(compareByDescending<VirtualFile> { it.isDirectory }.thenBy { it.name.lowercase() })
    }

    override suspend fun getFileInfo(uri: String): VirtualFile? = withContext(Dispatchers.IO) {
        itemCache[uri]
    }

    @Throws(IOException::class)
    override fun openRandomAccess(uri: String): RandomAccessMediaStream {
        val cached = itemCache[uri]
        val streamUrl = cached?.streamUrl
            ?: throw IOException("DLNA item stream URL not resolved; please browse folder first ($uri)")
        val raw = HttpRangeRandomAccessStream(
            httpClient = httpClient,
            url = streamUrl,
            authHeader = null,
            resolvedUri = uri,
            knownContentLength = cached.sizeBytes,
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
        val cached = itemCache[uri]
        val streamUrl = cached?.streamUrl
            ?: throw IOException("DLNA item stream URL not resolved; please browse folder first ($uri)")
        val raw = HttpRangeRandomAccessStream(
            httpClient = httpClient,
            url = streamUrl,
            authHeader = null,
            resolvedUri = uri,
            knownContentLength = cached.sizeBytes,
        )
        return ReadAheadRingStream(
            upstream = raw,
            chunkSizeBytes = 256 * 1024,
            maxCachedChunks = 4,
            prefetchAheadChunks = 0,
        )
    }

    override suspend fun readSmallFile(uri: String, maxBytes: Long): ByteArray = withContext(Dispatchers.IO) {
        val cached = itemCache[uri]
        val streamUrl = cached?.streamUrl
            ?: throw IOException("DLNA file URL missing: $uri")
        val req = Request.Builder()
            .url(streamUrl)
            .get()
            .header("Accept-Encoding", "identity")
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("DLNA GET failed (${resp.code}) for $streamUrl")
            val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
            if (len > maxBytes) throw IOException("DLNA file exceeds small-file cap ($len > $maxBytes)")
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            if (bytes.size.toLong() > maxBytes) throw IOException("DLNA body exceeded cap")
            bytes
        }
    }

    /**
     * Discovers DLNA MediaServers on LAN via SSDP M-SEARCH multicast.
     * Note: On Android Emulator virtual NAT, multicast may not traverse to host LAN; users can
     * always add a DLNA description XML URL manually (e.g. `http://10.0.2.2:8200/rootDesc.xml`).
     */
    suspend fun discoverLanServers(timeoutMs: Long = 2600L): List<NasServerConfig> = withContext(Dispatchers.IO) {
        val wifiManager = runCatching {
            context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        }.getOrNull()
        val multicastLock = runCatching {
            wifiManager?.createMulticastLock("AstraDlnaSsdp")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()

        val locations = LinkedHashSet<String>()
        try {
            val mSearch = buildString {
                append("M-SEARCH * HTTP/1.1\r\n")
                append("HOST: 239.255.255.250:1900\r\n")
                append("MAN: \"ssdp:discover\"\r\n")
                append("MX: 2\r\n")
                append("ST: urn:schemas-upnp-org:service:ContentDirectory:1\r\n")
                append("\r\n")
            }.toByteArray(Charsets.UTF_8)

            DatagramSocket().use { socket ->
                socket.soTimeout = 500
                val group = InetAddress.getByName("239.255.255.250")
                socket.send(DatagramPacket(mSearch, mSearch.size, group, 1900))

                val deadline = System.currentTimeMillis() + timeoutMs
                val recvBuf = ByteArray(4096)
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val packet = DatagramPacket(recvBuf, recvBuf.size)
                        socket.receive(packet)
                        val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        val location = text.lineSequence()
                            .firstOrNull { it.startsWith("LOCATION:", ignoreCase = true) }
                            ?.substringAfter(':')
                            ?.trim()
                        if (!location.isNullOrBlank()) {
                            locations.add(location)
                        }
                    } catch (_: SocketTimeoutException) {
                        // continue until deadline
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "SSDP discovery error: ${t.message}")
        } finally {
            runCatching { multicastLock?.release() }
        }

        locations.mapNotNull { loc ->
            runCatching {
                val req = Request.Builder().url(loc).get().build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val xml = resp.body?.string().orEmpty()
                    val parsed = parseDeviceDescription(xml, loc) ?: return@use null
                    val parsedUri = URI(loc)
                    NasServerConfig(
                        name = parsed.friendlyName.ifBlank { parsedUri.host ?: "DLNA Server" },
                        protocol = SourceProtocol.DLNA,
                        host = loc,
                        port = if (parsedUri.port > 0) parsedUri.port else 80,
                        basePath = parsedUri.path ?: "/rootDesc.xml",
                    )
                }
            }.getOrNull()
        }
    }

    internal fun parseDeviceDescription(xml: String, baseUrl: String): ResolvedDlnaService? {
        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
        val parser = factory.newPullParser()
        parser.setInput(StringReader(xml))

        var friendlyName = ""
        var inService = false
        var serviceType = ""
        var controlUrl = ""
        var matchedControlUrl: String? = null

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (parser.name.substringAfter(':').lowercase(Locale.US)) {
                        "friendlyname" -> if (friendlyName.isEmpty()) friendlyName = parser.nextText().trim()
                        "service" -> {
                            inService = true
                            serviceType = ""
                            controlUrl = ""
                        }
                        "servicetype" -> if (inService) serviceType = parser.nextText().trim()
                        "controlurl" -> if (inService) controlUrl = parser.nextText().trim()
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name.substringAfter(':').equals("service", ignoreCase = true) && inService) {
                        inService = false
                        if (serviceType.contains("ContentDirectory", ignoreCase = true) && controlUrl.isNotBlank()) {
                            matchedControlUrl = resolveUrl(baseUrl, controlUrl)
                        }
                    }
                }
            }
            event = parser.next()
        }

        val finalUrl = matchedControlUrl ?: return null
        return ResolvedDlnaService(friendlyName = friendlyName, controlUrl = finalUrl)
    }

    private data class DidlPage(
        val items: List<VirtualFile>,
        val numberReturned: Int,
        val totalMatches: Int,
    )

    private fun extractBrowseResultDidl(soapXml: String): Triple<String, Int, Int> {
        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
        val parser = factory.newPullParser()
        parser.setInput(StringReader(soapXml))

        var resultDidl = ""
        var returned = 0
        var total = 0
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (parser.name.substringAfter(':').lowercase(Locale.US)) {
                    "result" -> resultDidl = parser.nextText()
                    "numberreturned" -> returned = parser.nextText().trim().toIntOrNull() ?: 0
                    "totalmatches" -> total = parser.nextText().trim().toIntOrNull() ?: 0
                }
            }
            event = parser.next()
        }
        return Triple(resultDidl, returned, total)
    }

    private fun parseDidlLite(
        triple: Triple<String, Int, Int>,
        serverId: String,
        parentUri: String,
    ): DidlPage {
        val (didlXml, returned, total) = triple
        if (didlXml.isBlank()) return DidlPage(emptyList(), 0, 0)

        val items = mutableListOf<VirtualFile>()
        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
        val parser = factory.newPullParser()
        parser.setInput(StringReader(didlXml))

        var inContainer = false
        var inItem = false
        var currentId = ""
        var title = ""
        var bestResUrl: String? = null
        var bestSize = -1L
        var bestMime: String? = null
        var thumbUrl: String? = null

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val local = parser.name.substringAfter(':').lowercase(Locale.US)
                    when (local) {
                        "container" -> {
                            inContainer = true
                            currentId = parser.getAttributeValue(null, "id").orEmpty()
                            title = ""
                        }
                        "item" -> {
                            inItem = true
                            currentId = parser.getAttributeValue(null, "id").orEmpty()
                            title = ""
                            bestResUrl = null
                            bestSize = -1L
                            bestMime = null
                            thumbUrl = null
                        }
                        "title" -> if (inContainer || inItem) title = parser.nextText().trim()
                        "albumarturi" -> if (inItem) thumbUrl = parser.nextText().trim()
                        "res" -> if (inItem) {
                            val sizeAttr = parser.getAttributeValue(null, "size")?.toLongOrNull() ?: -1L
                            val protoInfo = parser.getAttributeValue(null, "protocolInfo").orEmpty()
                            val url = parser.nextText().trim()
                            val mime = protoInfo.split(':').getOrNull(2)
                            if (url.isNotBlank() && (bestResUrl == null || mime?.startsWith("video/") == true)) {
                                bestResUrl = url
                                bestSize = sizeAttr
                                bestMime = mime
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    val local = parser.name.substringAfter(':').lowercase(Locale.US)
                    if (local == "container" && inContainer) {
                        inContainer = false
                        if (currentId.isNotBlank()) {
                            items += VirtualFile(
                                uri = "dlna://$serverId/$currentId",
                                name = title.ifBlank { currentId },
                                parentUri = parentUri,
                                protocol = SourceProtocol.DLNA,
                                isDirectory = true,
                                serverId = serverId,
                                objectId = currentId,
                            )
                        }
                    } else if (local == "item" && inItem) {
                        inItem = false
                        if (currentId.isNotBlank() && !bestResUrl.isNullOrBlank()) {
                            val finalName = ensureExtension(title.ifBlank { currentId }, bestResUrl, bestMime)
                            items += VirtualFile(
                                uri = "dlna://$serverId/$currentId",
                                name = finalName,
                                parentUri = parentUri,
                                protocol = SourceProtocol.DLNA,
                                isDirectory = false,
                                sizeBytes = bestSize,
                                mimeType = bestMime,
                                serverId = serverId,
                                objectId = currentId,
                                streamUrl = bestResUrl,
                                thumbnailUrl = thumbUrl,
                            )
                        }
                    }
                }
            }
            event = parser.next()
        }
        return DidlPage(items, returned, total)
    }

    private fun ensureExtension(title: String, url: String, mime: String?): String {
        val lower = title.lowercase(Locale.US)
        if (lower.contains('.')) {
            val ext = lower.substringAfterLast('.')
            if (ext in VirtualFile.VIDEO_EXTENSIONS || ext in VirtualFile.SUBTITLE_EXTENSIONS) {
                return title
            }
        }
        val urlExt = url.substringBefore('?').substringAfterLast('.', "").lowercase(Locale.US)
        if (urlExt in VirtualFile.VIDEO_EXTENSIONS || urlExt in VirtualFile.SUBTITLE_EXTENSIONS) {
            return "$title.$urlExt"
        }
        val mimeExt = when {
            mime == null -> null
            mime.contains("matroska", true) -> "mkv"
            mime.contains("mp4", true) -> "mp4"
            mime.contains("quicktime", true) -> "mov"
            mime.contains("webm", true) -> "webm"
            mime.contains("mpeg", true) -> "mpg"
            mime.contains("mp2t", true) -> "ts"
            mime.contains("subrip", true) || mime.contains("srt", true) -> "srt"
            mime.contains("ssa", true) || mime.contains("ass", true) -> "ass"
            mime.contains("vtt", true) -> "vtt"
            else -> null
        }
        return if (mimeExt != null) "$title.$mimeExt" else title
    }

    private fun resolveUrl(baseUrl: String, relative: String): String {
        return runCatching { URI(baseUrl).resolve(relative).toString() }.getOrDefault(relative)
    }

    private fun buildBrowseSoap(objectId: String, startIndex: Int, requestedCount: Int): String =
        """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:Browse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1">
      <ObjectID>${escapeXml(objectId)}</ObjectID>
      <BrowseFlag>BrowseDirectChildren</BrowseFlag>
      <Filter>*</Filter>
      <StartingIndex>$startIndex</StartingIndex>
      <RequestedCount>$requestedCount</RequestedCount>
      <SortCriteria></SortCriteria>
    </u:Browse>
  </s:Body>
</s:Envelope>"""

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    companion object {
        private const val TAG = "DlnaMediaProvider"
    }
}
