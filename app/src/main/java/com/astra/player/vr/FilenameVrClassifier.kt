package com.astra.player.vr

import com.astra.player.model.AspectMode
import com.astra.player.model.DetectionSource
import com.astra.player.model.StereoLayout
import com.astra.player.model.VideoProjection
import com.astra.player.model.VrFormatDecision
import com.astra.player.model.VrFormatSpec
import java.util.Locale

/**
 * L2 Filename & Parent-Directory VR/3D Heuristic Classifier.
 *
 * Follows standard DeoVR / Skybox / 4XVR / SLR / scene-release naming tags while guarding against
 * resolution/codec false positives (`360p`, `1080p`, `2160p`, `x264`, `x265`, etc.).
 */
object FilenameVrClassifier {

    private val SPLIT_REGEX = Regex("""[\s._\-\[\]()【】{}]+""")

    fun classify(fileName: String, parentFolderName: String? = null): VrFormatDecision? {
        val stem = fileName.substringBeforeLast('.')
        val tokens = tokenize(stem)
        val parentTokens = parentFolderName?.let(::tokenize).orEmpty()

        var projection: VideoProjection? = null
        var stereo: StereoLayout? = null
        var aspectMode = AspectMode.AUTO
        val matchedTags = mutableListOf<String>()

        fun scanTokens(list: List<String>, fromParent: Boolean) {
            for (i in list.indices) {
                val raw = list[i]
                val t = raw.lowercase(Locale.US)
                val next = list.getOrNull(i + 1)?.lowercase(Locale.US)

                // Guard against resolution tags like 360p / 1080p / 2160p
                if (t.endsWith("p") && t.dropLast(1).all { it.isDigit() }) continue

                // ---- Projection / Lens Detection ----
                if (projection == null) {
                    when {
                        t in setOf("mkx220", "vrca220", "fisheye220", "220f", "f220") -> {
                            projection = VideoProjection.FISHEYE_220
                            matchedTags += raw
                        }
                        t in setOf("mkx200", "fisheye200", "200f", "f200", "200deg") -> {
                            projection = VideoProjection.FISHEYE_200
                            matchedTags += raw
                        }
                        t in setOf("rf52", "fisheye190", "190f", "f190", "190deg", "mkx190") -> {
                            projection = VideoProjection.FISHEYE_190
                            matchedTags += raw
                        }
                        t in setOf("fisheye", "fisheye180", "180f", "f180", "df180", "dualfisheye") -> {
                            projection = VideoProjection.FISHEYE_180
                            matchedTags += raw
                        }
                        t in setOf("vr180", "180vr", "180x180", "180deg", "180dh", "180dv", "lr180", "tb180", "sbs180", "180sbs", "180tb", "180lr") -> {
                            projection = VideoProjection.EQUIRECT_180
                            matchedTags += raw
                            if (stereo == null) {
                                when {
                                    t.contains("lr") || t.contains("sbs") || t.contains("dh") -> stereo = StereoLayout.SBS_LR
                                    t.contains("tb") || t.contains("dv") -> stereo = StereoLayout.TB_LR
                                }
                            }
                        }
                        t in setOf("vr360", "360vr", "360x180", "360deg", "eac360", "360eac", "360sbs", "360tb", "360ou", "360lr", "tb360", "sbs360", "ou360") -> {
                            projection = VideoProjection.EQUIRECT_360
                            matchedTags += raw
                            if (stereo == null) {
                                when {
                                    t.contains("sbs") || t.contains("lr") -> stereo = StereoLayout.SBS_LR
                                    t.contains("tb") || t.contains("ou") -> stereo = StereoLayout.TB_LR
                                }
                            }
                        }
                        t == "180" -> {
                            // Confirm "180" is a VR tag (not e.g. year/index) if paired with stereo/vr/parent cue or near end
                            val hasVrContext = list.any { it.lowercase(Locale.US) in STEREO_OR_VR_CONTEXT_TOKENS } ||
                                fromParent || i >= list.size - 3
                            if (hasVrContext) {
                                projection = VideoProjection.EQUIRECT_180
                                matchedTags += raw
                            }
                        }
                        t == "360" -> {
                            val hasVrContext = list.any { it.lowercase(Locale.US) in STEREO_OR_VR_CONTEXT_TOKENS } ||
                                fromParent || i >= list.size - 3
                            if (hasVrContext) {
                                projection = VideoProjection.EQUIRECT_360
                                matchedTags += raw
                            }
                        }
                        t == "vr" && (next == "180" || next == "360") -> {
                            projection = if (next == "180") VideoProjection.EQUIRECT_180 else VideoProjection.EQUIRECT_360
                            matchedTags += "${raw}_$next"
                        }
                    }
                }

                // ---- Stereo Layout Detection ----
                if (stereo == null) {
                    when {
                        t in setOf("mvhevc", "mv-hevc", "spatialvideo", "空间视频", "aiv") ||
                            (t == "mv" && (next == "hevc" || next == "h265")) ||
                            (t == "spatial" && next == "video") -> {
                            stereo = StereoLayout.MV_HEVC
                            matchedTags += raw
                        }
                        t in setOf("hsbs", "halfsbs", "half-sbs", "3dh", "3dhsbs") ||
                            (t == "half" && next == "sbs") || (t == "sbs" && next == "half") -> {
                            stereo = StereoLayout.SBS_LR
                            aspectMode = AspectMode.HALF_FRAME
                            matchedTags += raw
                        }
                        t in setOf("fsbs", "fullsbs", "full-sbs") ||
                            (t == "full" && next == "sbs") -> {
                            stereo = StereoLayout.SBS_LR
                            aspectMode = AspectMode.FULL_FRAME
                            matchedTags += raw
                        }
                        t in setOf("sbs", "lr", "lrf", "3dsbs", "3dlr", "sidebyside") -> {
                            stereo = StereoLayout.SBS_LR
                            matchedTags += raw
                        }
                        t in setOf("rl", "rlf", "sbsrl", "rlsbs") -> {
                            stereo = StereoLayout.SBS_RL
                            matchedTags += raw
                        }
                        t in setOf("hou", "htb", "halfou", "halftb", "3dv") ||
                            (t == "half" && (next == "ou" || next == "tb")) -> {
                            stereo = StereoLayout.TB_LR
                            aspectMode = AspectMode.HALF_FRAME
                            matchedTags += raw
                        }
                        t in setOf("fou", "ftb", "fullou", "fulltb") ||
                            (t == "full" && (next == "ou" || next == "tb")) -> {
                            stereo = StereoLayout.TB_LR
                            aspectMode = AspectMode.FULL_FRAME
                            matchedTags += raw
                        }
                        t in setOf("tb", "ou", "ab", "3dtb", "3dou", "topbottom", "overunder") -> {
                            stereo = StereoLayout.TB_LR
                            matchedTags += raw
                        }
                        t in setOf("bt", "bottomtop", "tbrl") -> {
                            stereo = StereoLayout.TB_RL
                            matchedTags += raw
                        }
                        t in setOf("2d", "mono") && !fromParent -> {
                            stereo = StereoLayout.MONO
                            matchedTags += raw
                        }
                    }
                }
            }
        }

        scanTokens(tokens, fromParent = false)
        // Use parent folder as soft tie-breaker if filename had partial or no tags
        if (parentTokens.isNotEmpty() && (projection == null || stereo == null)) {
            scanTokens(parentTokens, fromParent = true)
        }

        if (projection == null && stereo == null) return null

        // Sensible defaults when only one dimension was explicitly tagged:
        // - Fisheye & VR180 videos without explicit 2D tag are overwhelmingly SBS_LR
        // - VR360 without stereo tag defaults to MONO
        val finalProjection = projection ?: VideoProjection.FLAT
        val finalStereo = stereo ?: when (finalProjection) {
            VideoProjection.FISHEYE_180,
            VideoProjection.FISHEYE_190,
            VideoProjection.FISHEYE_200,
            VideoProjection.FISHEYE_220,
            VideoProjection.EQUIRECT_180 -> StereoLayout.SBS_LR
            else -> StereoLayout.MONO
        }

        return VrFormatDecision(
            spec = VrFormatSpec(
                projection = finalProjection,
                stereoLayout = finalStereo,
                aspectMode = aspectMode,
            ),
            source = DetectionSource.FILENAME_HEURISTIC,
            confidence = if (projection != null && stereo != null) 0.90f else 0.78f,
            reason = "命中标签: ${matchedTags.distinct().joinToString(", ")}",
        )
    }

    private fun tokenize(input: String): List<String> {
        return SPLIT_REGEX.split(input)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    private val STEREO_OR_VR_CONTEXT_TOKENS = setOf(
        "vr", "sbs", "lr", "rl", "tb", "ou", "bt", "3d", "3dh", "3dv",
        "hsbs", "fsbs", "hou", "htb", "mono", "2d", "fisheye", "eac",
        "vr180", "vr360", "mkx200", "mkx220", "vrca220", "rf52",
        "mvhevc", "mv", "spatial", "spatialvideo", "aiv"
    )
}
