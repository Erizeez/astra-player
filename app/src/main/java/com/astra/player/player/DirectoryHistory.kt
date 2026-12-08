package com.astra.player.player

import com.astra.player.model.NasServerConfig
import com.astra.player.model.SourceProtocol
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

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

    /** Seeds a pre-built root-to-target ancestor chain with the cursor on the target directory. */
    fun seed(chain: List<DirectoryNavEntry>): DirectoryHistory {
        val cleaned = chain.filter { it.uri.isNotBlank() }
        if (cleaned.isEmpty()) return DirectoryHistory()
        return DirectoryHistory(entries = cleaned, index = cleaned.lastIndex)
    }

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

/**
 * Synthesizes a root-to-target ancestor chain for deep jumps (e.g. Recent Browsing or Favorites)
 * so top-bar Back / Forward navigation immediately works across parent folders.
 */
object DirectoryAncestorBuilder {
    fun buildChain(
        targetUri: String,
        targetTitle: String,
        protocol: SourceProtocol,
        localRoots: List<Pair<String, String>> = emptyList(),
        server: NasServerConfig? = null,
    ): List<DirectoryNavEntry> {
        val cleanTargetTitle = targetTitle.trim().ifEmpty { decodeDisplayName(targetUri) }
        if (targetUri.isBlank()) return emptyList()
        val result = when (protocol) {
            SourceProtocol.LOCAL -> buildLocalChain(targetUri, cleanTargetTitle, localRoots)
            SourceProtocol.SMB -> buildPathChain(
                targetUri = targetUri,
                targetTitle = cleanTargetTitle,
                rootUri = server?.rootUri() ?: extractSchemeHostRoot(targetUri, "smb://"),
                rootTitle = server?.name?.takeIf { it.isNotBlank() } ?: "SMB",
            )
            SourceProtocol.WEBDAV -> buildPathChain(
                targetUri = targetUri,
                targetTitle = cleanTargetTitle,
                rootUri = server?.rootUri() ?: extractSchemeHostRoot(targetUri, "webdav://"),
                rootTitle = server?.name?.takeIf { it.isNotBlank() } ?: "WebDAV",
            )
            SourceProtocol.DLNA -> buildDlnaChain(targetUri, cleanTargetTitle, server)
        }
        return result.ifEmpty { listOf(DirectoryNavEntry(cleanTargetTitle, targetUri)) }
    }

    private fun buildLocalChain(
        targetUri: String,
        targetTitle: String,
        localRoots: List<Pair<String, String>>,
    ): List<DirectoryNavEntry> {
        val normTarget = trimTrailingSlash(targetUri)
        val matchedRoot = localRoots
            .map { (title, uri) -> title to trimTrailingSlash(uri) }
            .filter { (_, root) ->
                root.isNotEmpty() && (normTarget == root || normTarget.startsWith("$root/"))
            }
            .maxByOrNull { (_, root) -> root.length }
            ?: return listOf(DirectoryNavEntry(targetTitle, targetUri))

        val (rootTitle, rootUri) = matchedRoot
        return buildPathChain(
            targetUri = targetUri,
            targetTitle = targetTitle,
            rootUri = rootUri,
            rootTitle = rootTitle,
        )
    }

    private fun buildDlnaChain(
        targetUri: String,
        targetTitle: String,
        server: NasServerConfig?,
    ): List<DirectoryNavEntry> {
        val rootUri = server?.rootUri() ?: return listOf(DirectoryNavEntry(targetTitle, targetUri))
        val rootTitle = server.name.ifBlank { "DLNA" }
        if (trimTrailingSlash(targetUri) == trimTrailingSlash(rootUri)) {
            return listOf(DirectoryNavEntry(targetTitle, targetUri))
        }
        return listOf(
            DirectoryNavEntry(rootTitle, rootUri),
            DirectoryNavEntry(targetTitle, targetUri),
        )
    }

    private fun buildPathChain(
        targetUri: String,
        targetTitle: String,
        rootUri: String,
        rootTitle: String,
    ): List<DirectoryNavEntry> {
        val normRoot = trimTrailingSlash(rootUri)
        val normTarget = trimTrailingSlash(targetUri)
        if (normRoot.isEmpty() || (normTarget != normRoot && !normTarget.startsWith("$normRoot/"))) {
            return listOf(DirectoryNavEntry(targetTitle, targetUri))
        }
        if (normTarget == normRoot) {
            return listOf(DirectoryNavEntry(targetTitle, targetUri))
        }

        val entries = mutableListOf(DirectoryNavEntry(rootTitle, rootUri))
        val relative = normTarget.removePrefix("$normRoot/")
        val segments = relative.split('/').filter { it.isNotEmpty() }
        var accUri = normRoot
        segments.forEachIndexed { index, rawSeg ->
            accUri = "$accUri/$rawSeg"
            val isLast = index == segments.lastIndex
            entries += DirectoryNavEntry(
                title = if (isLast) targetTitle else decodeDisplayName(rawSeg),
                uri = if (isLast) targetUri else accUri,
            )
        }
        return entries
    }

    private fun extractSchemeHostRoot(uri: String, prefix: String): String {
        val idx = uri.indexOf(prefix, ignoreCase = true)
        if (idx < 0) return ""
        val after = uri.substring(idx + prefix.length)
        val slash = after.indexOf('/')
        return if (slash >= 0) {
            prefix + after.substring(0, slash) + "/"
        } else {
            prefix + after + "/"
        }
    }

    private fun trimTrailingSlash(uri: String): String {
        val trimmed = uri.trim()
        if (trimmed == "file:///" || trimmed == "/") return trimmed
        return trimmed.trimEnd('/')
    }

    private fun decodeDisplayName(raw: String): String {
        val segment = raw.substringAfterLast('/').ifEmpty { raw }
        return runCatching {
            URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8.name())
        }.getOrDefault(segment)
    }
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
