package com.astra.player.model

import java.util.UUID

enum class SourceProtocol(val scheme: String, val displayName: String) {
    LOCAL("file", "本地存储"),
    SMB("smb", "SMB / NAS"),
    WEBDAV("webdav", "WebDAV"),
    DLNA("dlna", "DLNA / UPnP"),
}

data class VirtualFile(
    val uri: String,
    val name: String,
    val parentUri: String?,
    val protocol: SourceProtocol,
    val isDirectory: Boolean,
    val sizeBytes: Long = -1L,
    val lastModifiedMs: Long = 0L,
    val createdMs: Long = 0L,
    val mimeType: String? = null,
    val serverId: String? = null,
    val objectId: String? = null,
    val streamUrl: String? = null,
    val thumbnailUrl: String? = null,
) {
    val extension: String
        get() = name.substringAfterLast('.', "").lowercase()

    val isTiledManifest: Boolean
        get() = !isDirectory && (extension == "astratiled" || name.equals("astra_tiled.json", ignoreCase = true))

    val isAstv: Boolean
        get() = !isDirectory && extension == "astv"

    val isTiledMedia: Boolean
        get() = isTiledManifest || isAstv

    val isVideo: Boolean
        get() = !isDirectory && (extension in VIDEO_EXTENSIONS || isTiledMedia)

    val isSubtitle: Boolean
        get() = !isDirectory && extension in SUBTITLE_EXTENSIONS

    companion object {
        val VIDEO_EXTENSIONS = setOf(
            "mp4", "mkv", "mov", "webm", "avi", "m4v", "ts", "m2ts",
            "mts", "flv", "wmv", "mpg", "mpeg", "3gp", "vob", "ogv",
            "astratiled", "astv",
        )
        val SUBTITLE_EXTENSIONS = setOf(
            "srt", "ass", "ssa", "vtt", "sub", "lrc"
        )
    }
}

data class NasServerConfig(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val protocol: SourceProtocol,
    val host: String,
    val port: Int = defaultPort(protocol),
    val shareName: String = "",
    val basePath: String = "/",
    val username: String = "",
    val password: String = "",
    val domain: String = "",
    val useHttps: Boolean = false,
    val isGuest: Boolean = false,
    val rememberCredentials: Boolean = true,
) {
    fun rootUri(): String = when (protocol) {
        SourceProtocol.SMB -> {
            val cleanShare = shareName.trim('/')
            val cleanPath = basePath.trim('/')
            buildString {
                append("smb://")
                append(id)
                append("/")
                if (cleanShare.isNotEmpty()) {
                    append(cleanShare)
                    if (cleanPath.isNotEmpty()) {
                        append("/").append(cleanPath)
                    }
                }
            }
        }
        SourceProtocol.WEBDAV -> {
            val cleanPath = basePath.trimStart('/')
            "webdav://$id/$cleanPath"
        }
        SourceProtocol.DLNA -> "dlna://$id/0"
        SourceProtocol.LOCAL -> "file://$basePath"
    }

    companion object {
        fun defaultPort(protocol: SourceProtocol): Int = when (protocol) {
            SourceProtocol.SMB -> 445
            SourceProtocol.WEBDAV -> 80
            SourceProtocol.DLNA -> 8200
            SourceProtocol.LOCAL -> 0
        }
    }
}

enum class VideoProjection(val label: String, val isImmersive: Boolean) {
    FLAT("平面", false),
    CURVED("曲面巨幕", false),
    EQUIRECT_180("VR 180°", true),
    EQUIRECT_360("VR 360°", true),
    FISHEYE_180("鱼眼 180°", true),
    FISHEYE_190("鱼眼 190°", true),
    FISHEYE_200("鱼眼 200° (MKX)", true),
    FISHEYE_220("鱼眼 220° (VRCA)", true),
}

enum class StereoLayout(val label: String, val isStereo: Boolean) {
    MONO("2D", false),
    SBS_LR("3D 左右 (SBS)", true),
    SBS_RL("3D 右左 (RL)", true),
    TB_LR("3D 上下 (OU)", true),
    TB_RL("3D 下上 (BT)", true),
    MV_HEVC("MV-HEVC", true),
}

enum class AspectMode(val label: String) {
    AUTO("自动"),
    FULL_FRAME("全宽/全高 (Full)"),
    HALF_FRAME("半宽/半高 (Half)"),
}

enum class DetectionSource(val label: String) {
    USER_MEMORY("已记忆"),
    DIRECTORY_MEMORY("目录记忆"),
    CONTAINER_METADATA("容器元数据"),
    FILENAME_HEURISTIC("文件名规则"),
    VISUAL_HEURISTIC("画面/比例分析"),
    DEFAULT("自动识别"),
}

data class VrFormatSpec(
    val projection: VideoProjection = VideoProjection.FLAT,
    val stereoLayout: StereoLayout = StereoLayout.MONO,
    val aspectMode: AspectMode = AspectMode.AUTO,
    val force2D: Boolean = false,
) {
    val displayLabel: String
        get() {
            val stereoTag = if (force2D && stereoLayout.isStereo) {
                "${stereoLayout.label}→2D"
            } else {
                stereoLayout.label
            }
            return "${projection.label} · $stereoTag"
        }

    companion object {
        val FLAT_2D = VrFormatSpec(VideoProjection.FLAT, StereoLayout.MONO)
        val CURVED_2D = VrFormatSpec(VideoProjection.CURVED, StereoLayout.MONO)
        val FLAT_3D_SBS = VrFormatSpec(VideoProjection.FLAT, StereoLayout.SBS_LR)
        val FLAT_3D_TB = VrFormatSpec(VideoProjection.FLAT, StereoLayout.TB_LR)
        val VR180_SBS = VrFormatSpec(VideoProjection.EQUIRECT_180, StereoLayout.SBS_LR)
        val VR180_FISHEYE_SBS = VrFormatSpec(VideoProjection.FISHEYE_180, StereoLayout.SBS_LR)
        val VR200_FISHEYE_SBS = VrFormatSpec(VideoProjection.FISHEYE_200, StereoLayout.SBS_LR)
        val VR360_MONO = VrFormatSpec(VideoProjection.EQUIRECT_360, StereoLayout.MONO)
        val VR360_TB = VrFormatSpec(VideoProjection.EQUIRECT_360, StereoLayout.TB_LR)
        val VR360_SBS = VrFormatSpec(VideoProjection.EQUIRECT_360, StereoLayout.SBS_LR)
        val MV_HEVC_SPATIAL = VrFormatSpec(VideoProjection.FLAT, StereoLayout.MV_HEVC)
        val MV_HEVC_180 = VrFormatSpec(VideoProjection.EQUIRECT_180, StereoLayout.MV_HEVC)
    }
}

data class VrFormatDecision(
    val spec: VrFormatSpec,
    val source: DetectionSource,
    val confidence: Float,
    val reason: String,
)

enum class FileSortField(val label: String) {
    NAME("名称"),
    CREATED_TIME("创建时间"),
    MODIFIED_TIME("修改时间"),
    SIZE("文件大小"),
}

enum class SortDirection(val label: String) {
    ASC("升序"),
    DESC("降序"),
}

data class FileSortSpec(
    val field: FileSortField = FileSortField.NAME,
    val direction: SortDirection = SortDirection.ASC,
)

enum class SubtitleSourceType {
    EXTERNAL_SIDECAR,
    EMBEDDED_TRACK,
}

data class SubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
)

data class SubtitleTrackInfo(
    val id: String,
    val title: String,
    val language: String?,
    val format: String,
    val sourceType: SubtitleSourceType,
    val file: VirtualFile? = null,
    val matchScore: Int = 0,
    val detectedCharset: String? = null,
    val embeddedTrackGroupIndex: Int = -1,
    val embeddedTrackIndex: Int = -1,
)

data class SubtitleRenderConfig(
    val enabled: Boolean = true,
    val timeOffsetMs: Long = 0L,
    val fontSizeSp: Float = 26f,
    val backgroundAlpha: Float = 0.62f,
    val distanceMeters: Float = 2.0f,
    val verticalOffsetDegrees: Float = -16f,
    val lazyFollowEnabled: Boolean = true,
    val charsetOverride: String? = null,
)

data class AudioTrackInfo(
    val id: String,
    val label: String,
    val language: String?,
    val codec: String?,
    val channelCount: Int,
    val groupIndex: Int,
    val trackIndex: Int,
    val selected: Boolean,
)

data class PlaybackHistoryItem(
    val mediaKey: String,
    val uri: String,
    val title: String,
    val protocol: SourceProtocol,
    val sizeBytes: Long,
    val positionMs: Long,
    val durationMs: Long,
    val lastPlayedMs: Long,
    val serverId: String? = null,
    val parentUri: String? = null,
    val streamUrl: String? = null,
)

data class FavoriteDirItem(
    val uri: String,
    val name: String,
    val protocol: SourceProtocol,
    val serverId: String? = null,
    val addedAtMs: Long = System.currentTimeMillis(),
)

data class FrequentDirItem(
    val uri: String,
    val name: String,
    val protocol: SourceProtocol,
    val serverId: String? = null,
    val playCount: Int = 1,
    val lastPlayedMs: Long = System.currentTimeMillis(),
)

enum class LibraryViewMode(val label: String) {
    GRID("网格视图"),
    LIST("列表视图"),
}

enum class ListThumbnailStyle(val label: String) {
    SINGLE_COVER("单张缩略图"),
    MULTI_STRIP("多张缩略图"),
}

enum class VaultLockPolicy(val label: String, val timeoutMs: Long) {
    IMMEDIATE("每次切出立即锁定", 0L),
    AFTER_1_MIN("后台 1 分钟后锁定", 60_000L),
    AFTER_5_MIN("后台 5 分钟后锁定", 300_000L),
    LAUNCH_ONLY("仅启动应用时锁定", -1L),
}

fun formatByteSize(bytes: Long): String {
    if (bytes < 0L) return ""
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    val tb = gb * 1024.0
    return when {
        bytes >= tb -> String.format("%.2f TB", bytes / tb)
        bytes >= gb -> String.format("%.2f GB", bytes / gb)
        bytes >= mb -> String.format("%.1f MB", bytes / mb)
        bytes >= kb -> String.format("%.0f KB", bytes / kb)
        else -> "$bytes B"
    }
}

fun formatDurationMs(ms: Long): String {
    if (ms <= 0L) return "00:00"
    val totalSec = ms / 1000L
    val hours = totalSec / 3600L
    val minutes = (totalSec % 3600L) / 60L
    val seconds = totalSec % 60L
    return if (hours > 0L) {
        String.format("%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format("%02d:%02d", minutes, seconds)
    }
}
