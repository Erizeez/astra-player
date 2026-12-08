package com.astra.player.vfs

import android.content.Context
import android.os.Environment
import com.astra.player.model.SourceProtocol
import com.astra.player.model.VirtualFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes

class LocalMediaProvider(
    private val context: Context,
) : MediaSourceProvider {

    override val protocol: SourceProtocol = SourceProtocol.LOCAL

    fun defaultRootPaths(): List<Pair<String, String>> {
        val ext = Environment.getExternalStorageDirectory()
        val appExt = context.getExternalFilesDir(null)
        return buildList {
            if (ext != null && ext.exists()) {
                val movies = File(ext, "Movies")
                if (movies.exists()) add("本机 Movies" to toUri(movies))
                val download = File(ext, "Download")
                if (download.exists()) add("本机 Download" to toUri(download))
                add("本机存储根目录" to toUri(ext))
            }
            if (appExt != null) {
                appExt.mkdirs()
                add("应用专属目录" to toUri(appExt))
            }
        }
    }

    override suspend fun listDirectory(uri: String): List<VirtualFile> = withContext(Dispatchers.IO) {
        val dir = toFile(uri)
        if (!dir.exists() || !dir.isDirectory) return@withContext emptyList()
        val children = dir.listFiles() ?: return@withContext emptyList()
        children
            .filter { !it.name.startsWith(".") }
            .sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() })
            .map { file ->
                val modMs = file.lastModified()
                VirtualFile(
                    uri = toUri(file),
                    name = file.name,
                    parentUri = dir.let(::toUri),
                    protocol = SourceProtocol.LOCAL,
                    isDirectory = file.isDirectory,
                    sizeBytes = if (file.isFile) file.length() else -1L,
                    lastModifiedMs = modMs,
                    createdMs = readCreationTimeMs(file, modMs),
                )
            }
    }

    override suspend fun getFileInfo(uri: String): VirtualFile? = withContext(Dispatchers.IO) {
        val file = toFile(uri)
        if (!file.exists()) return@withContext null
        val modMs = file.lastModified()
        VirtualFile(
            uri = toUri(file),
            name = file.name,
            parentUri = file.parentFile?.let(::toUri),
            protocol = SourceProtocol.LOCAL,
            isDirectory = file.isDirectory,
            sizeBytes = if (file.isFile) file.length() else -1L,
            lastModifiedMs = modMs,
            createdMs = readCreationTimeMs(file, modMs),
        )
    }

    override fun openRandomAccess(uri: String): RandomAccessMediaStream {
        val file = toFile(uri)
        if (!file.exists() || !file.isFile) {
            throw IOException("Local file not found: ${file.absolutePath}")
        }
        return LocalRandomAccessStream(file, toUri(file))
    }

    override suspend fun readSmallFile(uri: String, maxBytes: Long): ByteArray = withContext(Dispatchers.IO) {
        val file = toFile(uri)
        if (!file.exists() || !file.isFile) {
            throw IOException("Local file not found: ${file.absolutePath}")
        }
        val len = file.length()
        if (len > maxBytes) {
            throw IOException("File exceeds small-file cap ($len > $maxBytes): ${file.name}")
        }
        file.readBytes()
    }

    private class LocalRandomAccessStream(
        file: File,
        override val resolvedUri: String,
    ) : RandomAccessMediaStream {
        private val raf = RandomAccessFile(file, "r")
        override val contentLength: Long = raf.length()
        override val supportsSeek: Boolean = true

        @Synchronized
        override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, length: Int): Int {
            if (offset >= contentLength) return -1
            raf.seek(offset)
            return raf.read(buffer, dstOffset, length)
        }

        @Synchronized
        override fun close() {
            runCatching { raf.close() }
        }
    }

    companion object {
        private fun readCreationTimeMs(file: File, fallbackMs: Long): Long {
            return runCatching {
                val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
                val ct = attrs.creationTime().toMillis()
                if (ct > 0L) ct else fallbackMs
            }.getOrDefault(fallbackMs)
        }

        fun toUri(file: File): String = "file://${file.absolutePath}"

        fun toFile(uri: String): File {
            val clean = if (uri.startsWith("file://")) uri.removePrefix("file://") else uri
            return File(clean)
        }
    }
}
