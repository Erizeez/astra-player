package com.astra.player.vfs

import android.util.Log
import com.astra.player.model.NasServerConfig
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File as SmbFile
import java.io.IOException
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Thread-safe SMB2/SMB3 connection, session, and share pool optimized for 20GB+ LAN streaming.
 *
 * - Configures 1 MB SMB2/3 read/write buffers for high-throughput Wi-Fi 6/6E transfers.
 * - Reuses active [Connection], [Session], and [DiskShare] instances across rapid seeks and
 *   directory/subtitle queries.
 * - Automatically invalidates and reconnects stale shares after headset sleep or Wi-Fi drops.
 */
class SmbConnectionPool {

    private data class PooledShare(
        val connection: Connection,
        val session: Session,
        val share: DiskShare,
    ) {
        fun isConnected(): Boolean =
            runCatching { connection.isConnected && share.isConnected }.getOrDefault(false)

        fun closeQuietly() {
            runCatching { share.close() }
            runCatching { session.close() }
            runCatching { connection.close() }
        }
    }

    private val client: SMBClient = SMBClient(
        SmbConfig.builder()
            .withMultiProtocolNegotiate(true)
            .withSigningRequired(false)
            .withBufferSize(SMB_BUFFER_SIZE)
            .withReadBufferSize(SMB_BUFFER_SIZE)
            .withWriteBufferSize(SMB_BUFFER_SIZE)
            .withTimeout(30, TimeUnit.SECONDS)
            .withSoTimeout(60, TimeUnit.SECONDS)
            .build()
    )

    private val shares = ConcurrentHashMap<String, PooledShare>()
    private val connectLock = Any()

    @Throws(IOException::class)
    fun acquireShare(server: NasServerConfig, shareName: String): DiskShare {
        val cleanShare = shareName.trim('/')
        if (cleanShare.isEmpty()) {
            throw IOException("SMB share name is empty for server ${server.name}")
        }
        val key = "${server.id}:$cleanShare"
        shares[key]?.let { existing ->
            if (existing.isConnected()) return existing.share
            invalidateShare(server.id, cleanShare)
        }
        synchronized(connectLock) {
            shares[key]?.let { existing ->
                if (existing.isConnected()) return existing.share
                existing.closeQuietly()
                shares.remove(key)
            }
            val pooled = connectShareInternal(server, cleanShare)
            shares[key] = pooled
            return pooled.share
        }
    }

    @Throws(IOException::class)
    fun openReadOnlyFile(server: NasServerConfig, shareName: String, smbPath: String): SmbFile {
        val cleanPath = smbPath.trimStart('/', '\\').replace('/', '\\')
        var lastError: Throwable? = null
        repeat(2) { attempt ->
            try {
                val share = acquireShare(server, shareName)
                return share.openFile(
                    cleanPath,
                    EnumSet.of(AccessMask.GENERIC_READ),
                    EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null
                )
            } catch (t: Throwable) {
                lastError = t
                Log.w(TAG, "SMB openFile attempt ${attempt + 1} failed for $cleanPath: ${t.message}")
                invalidateShare(server.id, shareName)
            }
        }
        throw IOException("Failed to open SMB file '$cleanPath' on ${server.host}", lastError)
    }

    fun invalidateShare(serverId: String, shareName: String) {
        val key = "$serverId:${shareName.trim('/')}"
        shares.remove(key)?.closeQuietly()
    }

    fun invalidateServer(serverId: String) {
        val prefix = "$serverId:"
        shares.keys.filter { it.startsWith(prefix) }.forEach { key ->
            shares.remove(key)?.closeQuietly()
        }
    }

    fun invalidateAllShares() {
        shares.values.forEach { it.closeQuietly() }
        shares.clear()
    }

    fun closeAll() {
        invalidateAllShares()
        runCatching { client.close() }
    }

    @Throws(IOException::class)
    private fun connectShareInternal(server: NasServerConfig, shareName: String): PooledShare {
        val port = if (server.port > 0) server.port else 445
        val connection = try {
            client.connect(server.host, port)
        } catch (t: Throwable) {
            throw IOException("Cannot connect to SMB host ${server.host}:$port", t)
        }
        try {
            val auth = when {
                server.isGuest -> AuthenticationContext.guest()
                server.username.isBlank() -> AuthenticationContext.anonymous()
                else -> AuthenticationContext(
                    server.username,
                    server.password.toCharArray(),
                    server.domain.ifBlank { null }
                )
            }
            val session = connection.authenticate(auth)
            val connectedShare = session.connectShare(shareName)
            if (connectedShare !is DiskShare) {
                runCatching { connectedShare.close() }
                throw IOException("SMB share '$shareName' on ${server.host} is not a DiskShare")
            }
            return PooledShare(connection, session, connectedShare)
        } catch (t: Throwable) {
            runCatching { connection.close() }
            if (t is IOException) throw t
            throw IOException("SMB auth/connect failed for ${server.host}/$shareName: ${t.message}", t)
        }
    }

    companion object {
        private const val TAG = "SmbConnectionPool"
        private const val SMB_BUFFER_SIZE = 1024 * 1024 // 1 MB
    }
}
