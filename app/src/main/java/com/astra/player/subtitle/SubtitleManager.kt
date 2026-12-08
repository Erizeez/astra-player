package com.astra.player.subtitle

import android.util.Log
import com.astra.player.model.SubtitleCue
import com.astra.player.model.SubtitleRenderConfig
import com.astra.player.model.SubtitleSourceType
import com.astra.player.model.SubtitleTrackInfo
import com.astra.player.model.VirtualFile
import com.astra.player.vfs.MediaSourceProvider
import com.astra.player.vfs.VfsRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Coordinates cross-protocol same-directory subtitle discovery, 10MB-capped loading,
 * multi-encoding normalization, fault-tolerant parsing, and live timestamp cue lookup.
 */
class SubtitleManager(
    private val vfsRegistry: VfsRegistry,
) {
    @Volatile
    private var activeCues: List<SubtitleCue> = emptyList()

    @Volatile
    private var cachedRawBytes: ByteArray? = null

    @Volatile
    private var cachedExtension: String = ""

    @Volatile
    private var activeTrack: SubtitleTrackInfo? = null

    /**
     * Scans the video's parent directory (reusing [cachedSiblingFiles] if already listed by the
     * browser) plus common subtitle subdirectories (`Subs/`, `Subtitles/`, `字幕/`).
     */
    suspend fun discoverExternalSubtitles(
        videoFile: VirtualFile,
        cachedSiblingFiles: List<VirtualFile>? = null,
    ): List<SubtitleTrackInfo> = withContext(Dispatchers.IO) {
        val parentUri = videoFile.parentUri ?: return@withContext emptyList()
        val siblings = cachedSiblingFiles ?: runCatching {
            vfsRegistry.listDirectory(parentUri)
        }.getOrElse {
            Log.w(TAG, "Failed to list sibling dir for subtitles ($parentUri): ${it.message}")
            emptyList()
        }

        val subDirCandidates = siblings
            .filter { it.isDirectory && it.name.lowercase() in SubtitleMatcher.SUBTITLE_SUBDIRS }
            .take(2)

        val extraEntries = mutableListOf<VirtualFile>()
        for (subDir in subDirCandidates) {
            runCatching {
                extraEntries += vfsRegistry.listDirectory(subDir.uri)
            }
        }

        SubtitleMatcher.matchSubtitles(
            videoFile = videoFile,
            directoryEntries = siblings,
            extraSubdirEntries = extraEntries,
        )
    }

    /**
     * Loads and parses an external sidecar subtitle via VFS with a 10 MB hard safety cap.
     */
    suspend fun loadExternalTrack(
        track: SubtitleTrackInfo,
        charsetOverride: String? = null,
    ): SubtitleTrackInfo = withContext(Dispatchers.IO) {
        val file = track.file ?: throw IllegalArgumentException("External track missing VirtualFile")
        val rawBytes = vfsRegistry.readSmallFile(file.uri, MediaSourceProvider.DEFAULT_SMALL_FILE_CAP)
        val decoded = CharsetNormalizer.decode(rawBytes, charsetOverride)
        val cues = SubtitleParser.parse(decoded.text, file.extension)

        cachedRawBytes = rawBytes
        cachedExtension = file.extension
        activeCues = cues
        val updated = track.copy(detectedCharset = decoded.charsetName)
        activeTrack = updated
        Log.i(TAG, "Loaded subtitle '${file.name}' (${decoded.charsetName}, ${cues.size} cues)")
        updated
    }

    /**
     * Re-decodes the already-loaded external subtitle with a different charset without network IO.
     */
    fun redecodeCurrent(charsetOverride: String?): SubtitleTrackInfo? {
        val raw = cachedRawBytes ?: return activeTrack
        val current = activeTrack ?: return null
        val decoded = CharsetNormalizer.decode(raw, charsetOverride)
        activeCues = SubtitleParser.parse(decoded.text, cachedExtension)
        val updated = current.copy(detectedCharset = decoded.charsetName)
        activeTrack = updated
        return updated
    }

    fun selectEmbeddedOrOff(track: SubtitleTrackInfo?) {
        activeTrack = track
        if (track == null || track.sourceType == SubtitleSourceType.EMBEDDED_TRACK) {
            activeCues = emptyList()
            cachedRawBytes = null
        }
    }

    fun getActiveExternalCueText(positionMs: Long, config: SubtitleRenderConfig): String? {
        if (!config.enabled) return null
        if (activeTrack?.sourceType != SubtitleSourceType.EXTERNAL_SIDECAR) return null
        return SubtitleParser.findActiveText(activeCues, positionMs, config.timeOffsetMs)
    }

    fun clear() {
        activeCues = emptyList()
        cachedRawBytes = null
        cachedExtension = ""
        activeTrack = null
    }

    companion object {
        private const val TAG = "SubtitleManager"
    }
}
