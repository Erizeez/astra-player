package com.astra.player.vr

import com.astra.player.data.AstraDatabase
import com.astra.player.model.DetectionSource
import com.astra.player.model.StereoLayout
import com.astra.player.model.VideoProjection
import com.astra.player.model.VirtualFile
import com.astra.player.model.VrFormatDecision
import com.astra.player.model.VrFormatSpec
import com.astra.player.vfs.RandomAccessMediaStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 4-Layer VR Format Auto-Detection Pipeline:
 * - L0: User persisted override (SQLite)
 * - L1: Container metadata (MP4 st3d/sv3d/GSpherical, MKV StereoMode/ProjectionType) + Media3 Format
 * - L2: Filename & parent folder token heuristics
 * - L3: Resolution/aspect ratio & lightweight grayscale visual NCC/fisheye heuristic
 */
class VrFormatDetector(
    private val database: AstraDatabase,
    private val metadataProber: ContainerMetadataProber = ContainerMetadataProber(),
) {

    /**
     * Zero-I/O synchronous fast classification (L2 filename & folder heuristics, < 0.05 ms)
     * so opening a video transitions the UI and Stage instantaneously on frame 0.
     */
    fun classifyFastSync(
        file: VirtualFile,
        parentFolderName: String?,
    ): VrFormatDecision {
        FilenameVrClassifier.classify(file.name, parentFolderName)?.let { return it }
        return VrFormatDecision(
            spec = VrFormatSpec.FLAT_2D,
            source = DetectionSource.DEFAULT,
            confidence = 0.5f,
            reason = "未命中元数据或标签，默认平面 2D",
        )
    }

    /**
     * Non-blocking background L1 container metadata probe (MP4 st3d/sv3d/GSpherical, MKV StereoMode)
     * merged cleanly with L2 filename hints.
     */
    suspend fun probeContainerMetadataAsync(
        file: VirtualFile,
        parentFolderName: String?,
        stream: RandomAccessMediaStream,
    ): VrFormatDecision? = withContext(Dispatchers.IO) {
        val metaDecision = runCatching {
            metadataProber.probe(stream, file.extension)
        }.getOrNull() ?: return@withContext null

        val filenameDecision = FilenameVrClassifier.classify(file.name, parentFolderName)
        if (
            metaDecision.spec.projection == VideoProjection.FLAT &&
            filenameDecision != null &&
            filenameDecision.spec.projection != VideoProjection.FLAT
        ) {
            metaDecision.copy(
                spec = metaDecision.spec.copy(projection = filenameDecision.spec.projection),
                reason = "${metaDecision.reason} + ${filenameDecision.reason}",
            )
        } else {
            metaDecision
        }
    }

    suspend fun detectInitial(
        file: VirtualFile,
        parentFolderName: String?,
        openStreamForProbe: (() -> RandomAccessMediaStream)? = null,
    ): VrFormatDecision = withContext(Dispatchers.IO) {
        // L0a: User persisted file-level override
        database.getVrOverrideForFile(file.uri, file.sizeBytes)?.let { saved ->
            return@withContext VrFormatDecision(
                spec = saved,
                source = DetectionSource.USER_MEMORY,
                confidence = 1.0f,
                reason = "已应用上次手动保存的播放模式",
            )
        }

        // L0b: User persisted directory-level default override
        file.parentUri?.let { dirUri ->
            database.getDirVrOverride(dirUri)?.let { dirSaved ->
                return@withContext VrFormatDecision(
                    spec = dirSaved,
                    source = DetectionSource.DIRECTORY_MEMORY,
                    confidence = 0.99f,
                    reason = "已应用当前目录记住的默认播放模式",
                )
            }
        }

        // L1: Bounded 64-bit container metadata probe (skips mdat, <= 4MB cap)
        val metaDecision = if (openStreamForProbe != null) {
            runCatching {
                openStreamForProbe().use { stream ->
                    metadataProber.probe(stream, file.extension)
                }
            }.getOrNull()
        } else {
            null
        }

        // L2: Filename & parent directory rules
        val filenameDecision = FilenameVrClassifier.classify(file.name, parentFolderName)

        // Merge L1 + L2 smartly:
        // If container metadata found stereo/projection, prefer it; if metadata only found stereo
        // (e.g., MKV StereoMode=SBS) while filename specifies VR180/Fisheye, combine them!
        if (metaDecision != null) {
            val combined = if (
                metaDecision.spec.projection == VideoProjection.FLAT &&
                filenameDecision != null &&
                filenameDecision.spec.projection != VideoProjection.FLAT
            ) {
                metaDecision.copy(
                    spec = metaDecision.spec.copy(projection = filenameDecision.spec.projection),
                    reason = "${metaDecision.reason} + ${filenameDecision.reason}",
                )
            } else {
                metaDecision
            }
            return@withContext combined
        }

        if (filenameDecision != null) {
            return@withContext filenameDecision
        }

        // Default before video track dimensions arrive (refined in refineWithVideoDimensions)
        VrFormatDecision(
            spec = VrFormatSpec.FLAT_2D,
            source = DetectionSource.DEFAULT,
            confidence = 0.5f,
            reason = "未命中元数据或标签，默认平面 2D",
        )
    }

    /**
     * Called once Media3 exposes decoded video dimensions and container stereoMode.
     * Only refines if current decision came from DEFAULT (never overrides L0/L1/L2).
     */
    fun refineWithMedia3Format(
        current: VrFormatDecision,
        videoWidth: Int,
        videoHeight: Int,
        media3StereoMode: Int,
    ): VrFormatDecision {
        if (
            current.source == DetectionSource.USER_MEMORY ||
            current.source == DetectionSource.DIRECTORY_MEMORY ||
            current.source == DetectionSource.CONTAINER_METADATA
        ) {
            return current
        }

        // Media3 C.STEREO_MODE_* constants: 0=MONO, 1=TOP_BOTTOM, 2=LEFT_RIGHT
        val media3Stereo = when (media3StereoMode) {
            1 -> StereoLayout.TB_LR
            2 -> StereoLayout.SBS_LR
            else -> null
        }

        if (media3Stereo != null && current.source == DetectionSource.DEFAULT) {
            return VrFormatDecision(
                spec = current.spec.copy(stereoLayout = media3Stereo),
                source = DetectionSource.CONTAINER_METADATA,
                confidence = 0.92f,
                reason = "Media3 轨道立体标记 (${media3Stereo.label})",
            )
        }

        if (current.source == DetectionSource.DEFAULT) {
            VisualStereoHeuristic.classifyByDimensions(videoWidth, videoHeight)?.let { return it }
        }

        return current
    }

    fun saveUserOverride(file: VirtualFile, spec: VrFormatSpec) {
        val key = AstraDatabase.buildMediaKey(file.uri, file.sizeBytes)
        database.saveVrOverride(key, spec)
    }

    fun clearUserOverride(file: VirtualFile) {
        database.clearVrOverrideForFile(file.uri, file.sizeBytes)
    }

    fun saveDirectoryOverride(dirUri: String, spec: VrFormatSpec) {
        database.saveDirVrOverride(dirUri, spec)
    }

    fun clearDirectoryOverride(dirUri: String) {
        database.clearDirVrOverride(dirUri)
    }
}
