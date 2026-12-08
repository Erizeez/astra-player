package com.astra.player.subtitle

import com.astra.player.model.SubtitleSourceType
import com.astra.player.model.SubtitleTrackInfo
import com.astra.player.model.VirtualFile
import java.util.Locale

/**
 * Robust 4-tier same-directory subtitle matcher with episode-number safety guard and language ranking.
 */
object SubtitleMatcher {

    val SUBTITLE_SUBDIRS = setOf("subs", "subtitles", "sub", "字幕", "subtitle")

    private val EPISODE_REGEXES = listOf(
        Regex("""[sS](\d{1,2})\s*[eE](\d{1,3})"""),
        Regex("""(?i)\bEP?(\d{1,3})\b"""),
        Regex("""第\s*(\d{1,3})\s*[集话話]"""),
        Regex("""[\[\s\-_](\d{2,3})[\]\s\-_.]"""),
    )

    private val NOISE_TOKENS = setOf(
        "1080p", "2160p", "4k", "8k", "720p", "480p", "uhd", "hdr", "hdr10", "dv", "dolby",
        "x264", "x265", "h264", "h265", "hevc", "av1", "vp9", "10bit", "8bit",
        "bluray", "bdrip", "webrip", "web-dl", "webdl", "remux", "hdtv", "dvdrip",
        "aac", "ac3", "eac3", "ddp", "ddp5", "dts", "dtshd", "truehd", "atmos", "flac",
        "vr", "vr180", "vr360", "180", "360", "sbs", "hsbs", "fsbs", "tb", "ou", "lr", "3d", "fisheye",
        "mkv", "mp4", "srt", "ass", "ssa", "vtt", "sub",
        "chs", "cht", "zh", "zh-hans", "zh-hant", "sc", "tc", "gb", "big5",
        "cn", "eng", "en", "jp", "jpn", "ja", "kor", "kr",
        "简体", "繁体", "简中", "繁中", "中文", "双语", "中英", "特效", "简体中文", "繁体中文"
    )

    private val SPLIT_REGEX = Regex("""[\s._\-\[\]()【】{}&+]+""")

    data class EpisodeId(val season: Int?, val episode: Int)

    fun matchSubtitles(
        videoFile: VirtualFile,
        directoryEntries: List<VirtualFile>,
        extraSubdirEntries: List<VirtualFile> = emptyList(),
    ): List<SubtitleTrackInfo> {
        val allCandidates = (directoryEntries + extraSubdirEntries).filter { it.isSubtitle }
        if (allCandidates.isEmpty()) return emptyList()

        val videoCountInDir = directoryEntries.count { it.isVideo }
        val videoStem = videoFile.name.substringBeforeLast('.')
        val videoStemLower = videoStem.lowercase(Locale.US)
        val videoEp = extractEpisode(videoStem)
        val videoCoreTokens = extractCoreTokens(videoStem)

        val scored = allCandidates.mapNotNull { subFile ->
            val subStem = subFile.name.substringBeforeLast('.')
            val subStemLower = subStem.lowercase(Locale.US)
            val subEp = extractEpisode(subStem)

            // Episode safety guard: if both video and subtitle declare an episode number,
            // they MUST match strictly to prevent loading wrong-episode subtitles in TV series folders.
            if (videoEp != null && subEp != null) {
                if (videoEp.episode != subEp.episode) return@mapNotNull null
                if (videoEp.season != null && subEp.season != null && videoEp.season != subEp.season) {
                    return@mapNotNull null
                }
            }

            val langInfo = detectLanguagePreference(subStemLower)
            val baseScore = computeMatchScore(
                videoStemLower = videoStemLower,
                subStemLower = subStemLower,
                videoCoreTokens = videoCoreTokens,
                subCoreTokens = extractCoreTokens(subStem),
                videoEp = videoEp,
                subEp = subEp,
                isSingleVideoDir = videoCountInDir == 1,
                totalSubCount = allCandidates.size,
            )

            if (baseScore <= 0) return@mapNotNull null

            val formatBonus = when (subFile.extension) {
                "ass", "ssa" -> 2
                "srt" -> 1
                else -> 0
            }
            val finalScore = baseScore + langInfo.priorityBonus + formatBonus

            SubtitleTrackInfo(
                id = "ext:${subFile.uri}",
                title = buildDisplayTitle(subFile.name, langInfo.label),
                language = langInfo.label,
                format = subFile.extension.uppercase(Locale.US),
                sourceType = SubtitleSourceType.EXTERNAL_SIDECAR,
                file = subFile,
                matchScore = finalScore,
            )
        }

        return scored.sortedByDescending { it.matchScore }
    }

    private fun computeMatchScore(
        videoStemLower: String,
        subStemLower: String,
        videoCoreTokens: Set<String>,
        subCoreTokens: Set<String>,
        videoEp: EpisodeId?,
        subEp: EpisodeId?,
        isSingleVideoDir: Boolean,
        totalSubCount: Int,
    ): Int {
        // Tier 1: Exact same stem
        if (subStemLower == videoStemLower) return 1000

        // Tier 2: Exact prefix + separator + language/tag suffix (e.g. Movie.chs.ass, Movie [zh].srt)
        if (subStemLower.startsWith(videoStemLower)) {
            val nextChar = subStemLower.getOrNull(videoStemLower.length)
            if (nextChar != null && nextChar in setOf('.', '_', '-', ' ', '[', '(', '【')) {
                return 900
            }
        }
        // Reverse prefix (video has extra release tag, sub has clean movie stem)
        if (videoStemLower.startsWith(subStemLower) && subStemLower.length >= 6) {
            val nextChar = videoStemLower.getOrNull(subStemLower.length)
            if (nextChar != null && nextChar in setOf('.', '_', '-', ' ', '[', '(', '【')) {
                return 840
            }
        }

        // Tier 3: Normalized token similarity + episode match
        if (videoCoreTokens.isNotEmpty() && subCoreTokens.isNotEmpty()) {
            val intersection = videoCoreTokens.intersect(subCoreTokens).size
            val union = videoCoreTokens.union(subCoreTokens).size
            val jaccard = if (union > 0) intersection.toFloat() / union.toFloat() else 0f
            val overlapMin = intersection.toFloat() / minOf(videoCoreTokens.size, subCoreTokens.size).toFloat()

            if (videoEp != null && subEp != null && videoEp.episode == subEp.episode && overlapMin >= 0.5f) {
                return 760 + (jaccard * 60f).toInt()
            }
            if (jaccard >= 0.55f || (intersection >= 2 && overlapMin >= 0.75f)) {
                return 680 + (jaccard * 100f).toInt()
            }
        }

        // Tier 3.5: Episode exact match inside a series folder where sub is named like "S01E02.zh.srt"
        if (videoEp != null && subEp != null && videoEp.episode == subEp.episode && subCoreTokens.size <= 1) {
            return 640
        }

        // Tier 4: Single-video directory fallback (movie folder with 1 video & 1-3 sidecar subs)
        if (isSingleVideoDir && totalSubCount <= 4) {
            return 500
        }

        return 0
    }

    internal fun extractEpisode(stem: String): EpisodeId? {
        // S01E02
        EPISODE_REGEXES[0].find(stem)?.let { m ->
            val s = m.groupValues[1].toIntOrNull()
            val e = m.groupValues[2].toIntOrNull()
            if (e != null) return EpisodeId(s, e)
        }
        // EP02 / E02
        EPISODE_REGEXES[1].find(stem)?.let { m ->
            val e = m.groupValues[1].toIntOrNull()
            if (e != null) return EpisodeId(null, e)
        }
        // 第02集
        EPISODE_REGEXES[2].find(stem)?.let { m ->
            val e = m.groupValues[1].toIntOrNull()
            if (e != null) return EpisodeId(null, e)
        }
        return null
    }

    private fun extractCoreTokens(stem: String): Set<String> {
        return SPLIT_REGEX.split(stem.lowercase(Locale.US))
            .map { it.trim() }
            .filter { token ->
                token.length >= 2 &&
                    token !in NOISE_TOKENS &&
                    !(token.length == 4 && token.all { it.isDigit() } && token.toIntOrNull() in 1920..2099)
            }
            .toSet()
    }

    private data class LanguageTag(val label: String, val priorityBonus: Int)

    private fun detectLanguagePreference(lowerStem: String): LanguageTag {
        val hasChs = listOf("chs", "zh-hans", "hans", "sc", "简体", "简中", "gb").any { containsWordOrCjk(lowerStem, it) }
        val hasCht = listOf("cht", "zh-hant", "hant", "tc", "繁体", "繁中", "big5").any { containsWordOrCjk(lowerStem, it) }
        val hasZhGeneric = listOf("zh", "chi", "zho", "cn", "中文", "中字").any { containsWordOrCjk(lowerStem, it) }
        val hasEng = listOf("eng", "en", "英文", "英字").any { containsWordOrCjk(lowerStem, it) }
        val hasDual = listOf("双语", "中英", "chs&eng", "sc&en", "chs.eng", "zh&en").any { lowerStem.contains(it) }
        val hasJpn = listOf("jpn", "jp", "ja", "日文", "日字").any { containsWordOrCjk(lowerStem, it) }

        return when {
            hasDual || (hasChs && hasEng) -> LanguageTag("简中双语", 50)
            hasCht && hasEng -> LanguageTag("繁中双语", 42)
            hasChs -> LanguageTag("简体中文", 45)
            hasZhGeneric -> LanguageTag("中文", 40)
            hasCht -> LanguageTag("繁体中文", 35)
            hasEng -> LanguageTag("English", 20)
            hasJpn -> LanguageTag("日本語", 15)
            else -> LanguageTag("外挂字幕", 10)
        }
    }

    private fun containsWordOrCjk(haystack: String, needle: String): Boolean {
        if (needle.any { it.code > 127 }) return haystack.contains(needle)
        val regex = Regex("""(^|[^a-z0-9])${Regex.escape(needle)}([^a-z0-9]|$)""")
        return regex.containsMatchIn(haystack)
    }

    private fun buildDisplayTitle(fileName: String, langLabel: String): String {
        val ext = fileName.substringAfterLast('.', "").uppercase(Locale.US)
        val shortName = if (fileName.length > 36) fileName.take(33) + "..." else fileName
        return "[$langLabel · $ext] $shortName"
    }
}
