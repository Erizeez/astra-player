package com.astra.player.vfs

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.astra.player.data.ServerConfigStore
import com.astra.player.model.NasServerConfig
import com.astra.player.model.SourceProtocol
import com.astra.player.model.VirtualFile
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.share.File as SmbFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.min

/**
 * SMB2/SMB3 provider backed by [SmbConnectionPool] and [ReadAheadRingStream].
 *
 * URI format: `smb://<serverId>/<shareName>/<relative/path>`
 */
class SmbMediaProvider(
    private val context: Context,
    private val serverStore: ServerConfigStore,
    private val pool: SmbConnectionPool = SmbConnectionPool(),
) : MediaSourceProvider {

    override val protocol: SourceProtocol = SourceProtocol.SMB

    private data class ParsedSmbUri(
        val server: NasServerConfig,
        val shareName: String,
        val relativePath: String, // forward-slash normalized, no leading/trailing slash
    )

    private fun parseUri(uri: String): ParsedSmbUri {
        val withoutScheme = uri.removePrefix("smb://").removePrefix("SMB://")
        val firstSlash = withoutScheme.indexOf('/')
        val serverId = if (firstSlash >= 0) withoutScheme.substring(0, firstSlash) else withoutScheme
        val server = serverStore.getById(serverId)
            ?: throw IOException("SMB server configuration not found: $serverId")

        val rest = if (firstSlash >= 0) withoutScheme.substring(firstSlash + 1).trim('/') else ""
        val shareSlash = rest.indexOf('/')
        val shareName = when {
            shareSlash >= 0 -> rest.substring(0, shareSlash)
            rest.isNotEmpty() -> rest
            else -> server.shareName.trim('/')
        }
        val relativePath = if (shareSlash >= 0) rest.substring(shareSlash + 1).trim('/') else ""
        return ParsedSmbUri(server, shareName, relativePath)
    }

    private fun buildUri(serverId: String, shareName: String, relativePath: String): String {
        val cleanShare = shareName.trim('/')
        val cleanPath = relativePath.trim('/')
        return if (cleanPath.isEmpty()) {
            "smb://$serverId/$cleanShare"
        } else {
            "smb://$serverId/$cleanShare/$cleanPath"
        }
    }

    override suspend fun listDirectory(uri: String): List<VirtualFile> = withContext(Dispatchers.IO) {
        val parsed = parseUri(uri)
        if (parsed.shareName.isEmpty()) {
            throw IOException("请先为 SMB 服务器「${parsed.server.name}」填写共享目录名称（例如 Media 或 Public）")
        }
        val smbDirPath = parsed.relativePath.replace('/', '\\')
        var lastError: Throwable? = null
        repeat(2) {
            try {
                val share = pool.acquireShare(parsed.server, parsed.shareName)
                val entries = share.list(smbDirPath)
                val parentUri = buildUri(parsed.server.id, parsed.shareName, parsed.relativePath)
                return@withContext entries
                    .filter { info ->
                        val name = info.fileName
                        name != "." && name != ".." && !name.startsWith(".") &&
                            (info.fileAttributes and FileAttributes.FILE_ATTRIBUTE_HIDDEN.value) == 0L
                    }
                    .map { info ->
                        val isDir = (info.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
                        val childRel = if (parsed.relativePath.isEmpty()) {
                            info.fileName
                        } else {
                            "${parsed.relativePath}/${info.fileName}"
                        }
                        VirtualFile(
                            uri = buildUri(parsed.server.id, parsed.shareName, childRel),
                            name = info.fileName,
                            parentUri = parentUri,
                            protocol = SourceProtocol.SMB,
                            isDirectory = isDir,
                            sizeBytes = if (isDir) -1L else info.endOfFile,
                            lastModifiedMs = info.lastWriteTime.toEpochMillis(),
                            createdMs = info.creationTime.toEpochMillis().takeIf { it > 0L }
                                ?: info.lastWriteTime.toEpochMillis(),
                            serverId = parsed.server.id,
                        )
                    }
                    .sortedWith(compareByDescending<VirtualFile> { it.isDirectory }.thenBy { it.name.lowercase() })
            } catch (t: Throwable) {
                lastError = t
                pool.invalidateShare(parsed.server.id, parsed.shareName)
            }
        }
        throw IOException("无法列出 SMB 目录 ($uri): ${lastError?.message}", lastError)
    }

    override suspend fun getFileInfo(uri: String): VirtualFile? = withContext(Dispatchers.IO) {
        val parsed = parseUri(uri)
        if (parsed.shareName.isEmpty() || parsed.relativePath.isEmpty()) return@withContext null
        val smbPath = parsed.relativePath.replace('/', '\\')
        runCatching {
            val share = pool.acquireShare(parsed.server, parsed.shareName)
            val info = share.getFileInformation(smbPath)
            val isDir = (info.basicInformation.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
            val name = parsed.relativePath.substringAfterLast('/')
            val parentRel = parsed.relativePath.substringBeforeLast('/', "")
            VirtualFile(
                uri = buildUri(parsed.server.id, parsed.shareName, parsed.relativePath),
                name = name,
                parentUri = buildUri(parsed.server.id, parsed.shareName, parentRel),
                protocol = SourceProtocol.SMB,
                isDirectory = isDir,
                sizeBytes = if (isDir) -1L else info.standardInformation.endOfFile,
                lastModifiedMs = info.basicInformation.lastWriteTime.toEpochMillis(),
                createdMs = info.basicInformation.creationTime.toEpochMillis().takeIf { it > 0L }
                    ?: info.basicInformation.lastWriteTime.toEpochMillis(),
                serverId = parsed.server.id,
            )
        }.getOrNull()
    }

    @Throws(IOException::class)
    override fun openRandomAccess(uri: String): RandomAccessMediaStream {
        val parsed = parseUri(uri)
        val raw = SmbRandomAccessStream(
            pool = pool,
            server = parsed.server,
            shareName = parsed.shareName,
            smbPath = parsed.relativePath.replace('/', '\\'),
            resolvedUri = uri,
        )
        // Wrap in 16 MB in-memory ReadAheadRingStream for smooth 20GB+ 4K/8K LAN streaming & fast seek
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
        val raw = SmbRandomAccessStream(
            pool = pool,
            server = parsed.server,
            shareName = parsed.shareName,
            smbPath = parsed.relativePath.replace('/', '\\'),
            resolvedUri = uri,
        )
        // Lightweight non-prefetch stream (256 KB blocks, 0 prefetch threads) for thumbnails & probes
        return ReadAheadRingStream(
            upstream = raw,
            chunkSizeBytes = 256 * 1024,
            maxCachedChunks = 4,
            prefetchAheadChunks = 0,
        )
    }

    override suspend fun readSmallFile(uri: String, maxBytes: Long): ByteArray = withContext(Dispatchers.IO) {
        val parsed = parseUri(uri)
        pool.openReadOnlyFile(parsed.server, parsed.shareName, parsed.relativePath).use { smbFile ->
            val eof = smbFile.fileInformation.standardInformation.endOfFile
            if (eof > maxBytes) {
                throw IOException("SMB sidecar file too large ($eof > $maxBytes): ${parsed.relativePath}")
            }
            val out = ByteArrayOutputStream(eof.coerceAtLeast(1024L).toInt())
            val buf = ByteArray(64 * 1024)
            var offset = 0L
            while (offset < eof) {
                val toRead = min(buf.size.toLong(), eof - offset).toInt()
                val n = smbFile.read(buf, offset, 0, toRead)
                if (n <= 0) break
                out.write(buf, 0, n)
                offset += n.toLong()
            }
            out.toByteArray()
        }
    }

    /**
     * Discovers SMB servers on the LAN via mDNS (`_smb._tcp.`) plus lightweight subnet port-445
     * probing (gracefully handles Android Emulator NAT by returning whatever responds).
     */
    suspend fun discoverLanServers(timeoutMs: Long = 2800L): List<NasServerConfig> = withContext(Dispatchers.IO) {
        val found = CopyOnWriteArrayList<NasServerConfig>()
        val seenHosts = HashSet<String>()

        // 1. Android NsdManager mDNS discovery for _smb._tcp.
        val nsdManager = runCatching { context.getSystemService(Context.NSD_SERVICE) as? NsdManager }.getOrNull()
        var discoveryListener: NsdManager.DiscoveryListener? = null
        if (nsdManager != null) {
            discoveryListener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) = Unit
                override fun onServiceFound(service: NsdServiceInfo) {
                    runCatching {
                        @Suppress("DEPRECATION")
                        nsdManager.resolveService(service, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
                            override fun onServiceResolved(resolved: NsdServiceInfo) {
                                @Suppress("DEPRECATION")
                                val hostAddr = resolved.host?.hostAddress ?: return
                                synchronized(seenHosts) {
                                    if (seenHosts.add(hostAddr)) {
                                        found.add(
                                            NasServerConfig(
                                                name = resolved.serviceName.ifBlank { hostAddr },
                                                protocol = SourceProtocol.SMB,
                                                host = hostAddr,
                                                port = if (resolved.port > 0) resolved.port else 445,
                                            )
                                        )
                                    }
                                }
                            }
                        })
                    }
                }
                override fun onServiceLost(service: NsdServiceInfo) = Unit
                override fun onDiscoveryStopped(serviceType: String) = Unit
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            }
            runCatching {
                nsdManager.discoverServices("_smb._tcp.", NsdManager.PROTOCOL_DNS_SD, discoveryListener)
            }
        }

        // 2. Parallel lightweight TCP 445 probe on local /24 subnet + emulator host 10.0.2.2
        val localIp = findLocalIpv4()
        val probeCandidates = buildList {
            if (localIp != null && localIp.startsWith("10.0.2.")) {
                add("10.0.2.2")
            } else if (localIp != null) {
                val prefix = localIp.substringBeforeLast('.')
                for (hostSuffix in 1..254) {
                    val candidate = "$prefix.$hostSuffix"
                    if (candidate != localIp) add(candidate)
                }
            }
        }

        coroutineScope {
            val probeJob = async {
                probeCandidates.chunked(32).forEach { batch ->
                    batch.map { ip ->
                        async {
                            if (isTcpPortOpen(ip, 445, 220)) {
                                synchronized(seenHosts) {
                                    if (seenHosts.add(ip)) {
                                        found.add(
                                            NasServerConfig(
                                                name = "SMB ($ip)",
                                                protocol = SourceProtocol.SMB,
                                                host = ip,
                                                port = 445,
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    }.awaitAll()
                }
            }
            delay(timeoutMs)
            probeJob.cancel()
        }

        if (nsdManager != null && discoveryListener != null) {
            runCatching { nsdManager.stopServiceDiscovery(discoveryListener) }
        }
        found.toList()
    }

    fun invalidateServer(serverId: String) {
        pool.invalidateServer(serverId)
    }

    fun invalidateAllSessions() {
        pool.invalidateAllShares()
    }

    fun close() {
        pool.closeAll()
    }

    /**
     * Direct 64-bit random-offset SMB2/3 reader.
     * Uses [SmbFile.read] with exact [Long] fileOffset (NEVER InputStream.skip!) and transparently
     * reconnects once if the underlying SMB transport drops mid-stream.
     */
    private class SmbRandomAccessStream(
        private val pool: SmbConnectionPool,
        private val server: NasServerConfig,
        private val shareName: String,
        private val smbPath: String,
        override val resolvedUri: String,
    ) : RandomAccessMediaStream {

        @Volatile
        private var handle: SmbConnectionPool.OpenedSmbFile = pool.openReadOnlyHandle(server, shareName, smbPath)
        override val contentLength: Long = handle.file.fileInformation.standardInformation.endOfFile
        override val supportsSeek: Boolean = true
        @Volatile
        private var closed = false

        @Synchronized
        @Throws(IOException::class)
        override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, length: Int): Int {
            if (closed) throw InterruptedIOException("SmbRandomAccessStream closed")
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedIOException("SMB readAt cancelled by interrupt")
            }
            if (offset >= contentLength) return -1
            val toRead = min(length.toLong(), contentLength - offset).toInt()
            if (toRead <= 0) return -1

            var lastErr: Throwable? = null
            repeat(2) { attempt ->
                if (closed || Thread.currentThread().isInterrupted) {
                    throw InterruptedIOException("SMB readAt cancelled")
                }
                try {
                    val read = handle.file.read(buffer, offset, dstOffset, toRead)
                    return if (read <= 0) -1 else read
                } catch (e: SMBApiException) {
                    if (closed || SmbConnectionPool.isInterruptCancellation(e)) {
                        throw InterruptedIOException("SMB readAt cancelled").apply { initCause(e) }
                    }
                    lastErr = e
                    Log.w(TAG, "SMB readAt($offset) API error (attempt ${attempt + 1}): ${e.status}")
                    reopen(forceInvalidateShare = !runCatching { handle.share.isConnected }.getOrDefault(false))
                } catch (t: Throwable) {
                    if (closed || SmbConnectionPool.isInterruptCancellation(t)) {
                        throw (t as? InterruptedIOException)
                            ?: InterruptedIOException("SMB readAt cancelled").apply { initCause(t) }
                    }
                    lastErr = t
                    Log.w(TAG, "SMB readAt($offset) IO error (attempt ${attempt + 1}): ${t.message}")
                    reopen(forceInvalidateShare = true)
                }
            }
            throw IOException("SMB readAt failed at offset=$offset on $smbPath", lastErr)
        }

        @Throws(IOException::class)
        private fun reopen(forceInvalidateShare: Boolean) {
            if (closed || Thread.currentThread().isInterrupted) {
                throw InterruptedIOException("SMB reopen cancelled")
            }
            val current = handle
            runCatching { current.file.close() }
            if (forceInvalidateShare) {
                pool.invalidateShareIfCurrent(server.id, shareName, current.share)
            }
            handle = pool.openReadOnlyHandle(server, shareName, smbPath)
        }

        @Synchronized
        override fun close() {
            if (closed) return
            closed = true
            runCatching { handle.file.close() }
        }
    }

    companion object {
        private const val TAG = "SmbMediaProvider"

        private fun isTcpPortOpen(host: String, port: Int, timeoutMs: Int): Boolean {
            return try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), timeoutMs)
                    true
                }
            } catch (_: Throwable) {
                false
            }
        }

        private fun findLocalIpv4(): String? {
            return runCatching {
                NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                    .filter { it.isUp && !it.isLoopback }
                    .flatMap { it.inetAddresses.toList() }
                    .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                    ?.hostAddress
            }.getOrNull()
        }
    }
}
