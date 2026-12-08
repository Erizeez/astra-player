package com.astra.player.player

import com.astra.player.model.NasServerConfig
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI

data class DirectoryNavEntry(
    val title: String,
    val uri: String,
)

/**
 * Immutable browser-style Back / Forward directory navigation history.
 */
data class DirectoryHistory(
    val entries: List<DirectoryNavEntry> = emptyList(),
    val index: Int = -1,
) {
    val current: DirectoryNavEntry?
        get() = entries.getOrNull(index)

    val canGoBack: Boolean
        get() = index > 0

    val canGoForward: Boolean
        get() = index >= 0 && index < entries.lastIndex

    fun reset(title: String, uri: String): DirectoryHistory =
        DirectoryHistory(entries = listOf(DirectoryNavEntry(title, uri)), index = 0)

    fun push(title: String, uri: String): DirectoryHistory {
        if (current?.uri == uri) {
            return if (current?.title == title) {
                this
            } else {
                val updated = entries.toMutableList()
                updated[index] = DirectoryNavEntry(title, uri)
                copy(entries = updated)
            }
        }
        val prefix = if (index >= 0) entries.take(index + 1) else emptyList()
        val next = prefix + DirectoryNavEntry(title, uri)
        return DirectoryHistory(entries = next, index = next.lastIndex)
    }

    fun back(): DirectoryHistory =
        if (canGoBack) copy(index = index - 1) else this

    fun forward(): DirectoryHistory =
        if (canGoForward) copy(index = index + 1) else this

    fun clear(): DirectoryHistory = DirectoryHistory()
}

enum class ServerReachability {
    UNKNOWN,
    CHECKING,
    ONLINE,
    OFFLINE,
}

object ServerReachabilityProbe {
    /**
     * Extracts (host, port) for a lightweight TCP reachability check without deleting or mutating configs.
     */
    fun resolveEndpoint(config: NasServerConfig): Pair<String, Int>? {
        val rawHost = config.host.trim()
        if (rawHost.isEmpty()) return null
        if (rawHost.startsWith("http://", ignoreCase = true) || rawHost.startsWith("https://", ignoreCase = true)) {
            return runCatching {
                val parsed = URI(rawHost)
                val host = parsed.host?.takeIf { it.isNotBlank() } ?: return null
                val port = when {
                    parsed.port > 0 -> parsed.port
                    parsed.scheme.equals("https", ignoreCase = true) -> 443
                    else -> 80
                }
                host to port
            }.getOrNull()
        }
        val port = if (config.port > 0) config.port else NasServerConfig.defaultPort(config.protocol)
        if (port <= 0) return null
        return rawHost to port
    }

    fun isReachable(config: NasServerConfig, timeoutMs: Int = 1500): Boolean {
        val (host, port) = resolveEndpoint(config) ?: return false
        return runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
            }
            true
        }.getOrDefault(false)
    }
}
