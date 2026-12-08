package com.astra.player.subtitle

import com.astra.player.model.SubtitleCue
import java.util.Collections
import java.util.WeakHashMap

/**
 * Fault-tolerant parser & exact interval lookup for SRT, ASS/SSA, and WebVTT subtitles.
 */
object SubtitleParser {

    private val TIME_TOKEN = """(\d{1,3}:)?(\d{1,2}):(\d{1,2})\s*[.,:]\s*(\d{1,4})"""
    private val SRT_TIME_LINE = Regex(
        """^\s*$TIME_TOKEN\s*--?>\s*$TIME_TOKEN(?:\s+.*)?$"""
    )
    private val HTML_BR_REGEX = Regex("""<\s*br\s*/?\s*>""", RegexOption.IGNORE_CASE)
    private val HTML_TAG_REGEX = Regex("""<[^>]+>""")
    private val ASS_OVERRIDE_REGEX = Regex("""\{[^}]*\}""")
    private val ASS_DRAWING_TAG_REGEX = Regex("""\{[^}]*\\p[1-9][^}]*\}""")
    private val ASS_TIMESTAMP_REGEX = Regex("""^\s*\d{1,2}:\d{2}:\d{2}[.,]\d{1,3}\s*$""")

    // Cache prefix max(endMs) per parsed cue list so findActiveText stays O(log N + k)
    // without ever truncating long-running overlapping cues or intense ASS effect bursts.
    private val prefixMaxEndCache = Collections.synchronizedMap(WeakHashMap<List<SubtitleCue>, LongArray>())

    fun parse(content: String, extension: String): List<SubtitleCue> {
        val normalized = content
            .replace("\uFEFF", "")
            .replace("\u200B", "")
            .replace("\r\n", "\n")
            .replace("\r", "\n")
        val ext = extension.lowercase()
        val isAss = ext == "ass" || ext == "ssa" || normalized.contains("[Events]", ignoreCase = true)
        val isVtt = !isAss && (ext == "vtt" || normalized.trimStart().startsWith("WEBVTT", ignoreCase = true))
        val rawCues = when {
            isAss -> parseAss(normalized)
            else -> parseSrtOrVtt(normalized, isVtt = isVtt)
        }
        val sorted = rawCues
            .filter { it.text.isNotBlank() && it.endMs > it.startMs }
            .sortedWith(compareBy<SubtitleCue> { it.startMs }.thenBy { it.endMs })
        return coalesceIdenticalEffectCues(sorted)
    }

    /**
     * Merges consecutive/overlapping cues that have identical cleaned text (common in ASS
     * frame-by-frame move/fade/karaoke animations) so dense effect lines never clutter rendering
     * or stall lookups.
     */
    private fun coalesceIdenticalEffectCues(sorted: List<SubtitleCue>): List<SubtitleCue> {
        if (sorted.size <= 1) return sorted
        val merged = ArrayList<SubtitleCue>(sorted.size)
        for (cue in sorted) {
            val prevIdx = merged.lastIndex
            if (prevIdx >= 0) {
                val prev = merged[prevIdx]
                // Merge when identical text overlaps or sits within a 1-frame (45ms) animation gap
                if (prev.text == cue.text && cue.startMs <= prev.endMs + 45L) {
                    merged[prevIdx] = prev.copy(endMs = maxOf(prev.endMs, cue.endMs))
                    continue
                }
            }
            merged.add(cue)
        }
        return merged
    }

    private fun parseSrtOrVtt(text: String, isVtt: Boolean): List<SubtitleCue> {
        val lines = text.split('\n')
        val cues = ArrayList<SubtitleCue>(256)
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (isVtt && isVttMetadataBlockHeader(line)) {
                i++
                while (i < lines.size && lines[i].isNotBlank()) {
                    // Safety guard: never swallow an actual cue timestamp if blank line was missing
                    if (SRT_TIME_LINE.matches(lines[i].trim())) break
                    i++
                }
                continue
            }

            val match = SRT_TIME_LINE.matchEntire(line)
            if (match == null) {
                i++
                continue
            }

            val startMs = parseTimestampGroups(
                match.groupValues[1],
                match.groupValues[2],
                match.groupValues[3],
                match.groupValues[4],
            )
            val endMs = parseTimestampGroups(
                match.groupValues[5],
                match.groupValues[6],
                match.groupValues[7],
                match.groupValues[8],
            )

            i++
            val body = StringBuilder()
            while (i < lines.size) {
                val contentLine = lines[i]
                if (contentLine.isBlank()) break
                val trimmedLine = contentLine.trim()
                // Handle malformed SRT without blank line before next cue index + timestamp
                if (i + 1 < lines.size &&
                    trimmedLine.isNotEmpty() &&
                    trimmedLine.all { it.isDigit() } &&
                    SRT_TIME_LINE.matches(lines[i + 1].trim())
                ) {
                    break
                }
                if (SRT_TIME_LINE.matches(trimmedLine)) break

                val cleaned = cleanHtmlAndAssTags(contentLine)
                if (cleaned.isNotEmpty()) {
                    if (body.isNotEmpty()) body.append('\n')
                    body.append(cleaned)
                }
                i++
            }
            if (body.isNotEmpty()) {
                cues += SubtitleCue(startMs = startMs, endMs = endMs, text = body.toString())
            }
        }
        return cues
    }

    private fun isVttMetadataBlockHeader(trimmedLine: String): Boolean {
        if (trimmedLine.startsWith("WEBVTT", ignoreCase = true)) return true
        if (trimmedLine.equals("STYLE", ignoreCase = true) || trimmedLine.startsWith("STYLE ", ignoreCase = true)) return true
        if (trimmedLine.equals("REGION", ignoreCase = true) || trimmedLine.startsWith("REGION ", ignoreCase = true)) return true
        if (trimmedLine.equals("NOTE", ignoreCase = true) ||
            trimmedLine.startsWith("NOTE ", ignoreCase = true) ||
            trimmedLine.startsWith("NOTE\t", ignoreCase = true)
        ) return true
        return false
    }

    private fun parseAss(text: String): List<SubtitleCue> {
        val lines = text.split('\n')
        val cues = ArrayList<SubtitleCue>(256)
        val hasEventsSection = lines.any { it.trim().startsWith("[Events]", ignoreCase = true) }
        var inEvents = !hasEventsSection
        var startIdx = 1
        var endIdx = 2
        var textIdx = 9
        var formatFieldCount = 10
        var hasExplicitFormat = false

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith(";") || line.startsWith("Comment:", ignoreCase = true)) continue
            if (line.startsWith("[")) {
                inEvents = line.startsWith("[Events]", ignoreCase = true)
                continue
            }
            if (!inEvents) continue

            if (line.startsWith("Format:", ignoreCase = true)) {
                val cols = line.substringAfter(':').split(',').map { it.trim().lowercase() }
                if (cols.isNotEmpty()) {
                    hasExplicitFormat = true
                    formatFieldCount = cols.size
                    startIdx = cols.indexOf("start").takeIf { it >= 0 } ?: 1
                    endIdx = cols.indexOf("end").takeIf { it >= 0 } ?: 2
                    textIdx = cols.indexOf("text").takeIf { it >= 0 } ?: (cols.size - 1)
                }
                continue
            }

            if (!line.startsWith("Dialogue:", ignoreCase = true)) continue
            val payload = line.substringAfter(':').trimStart()
            val parts = payload.split(',', limit = formatFieldCount)

            val resolvedStartIdx: Int
            val resolvedEndIdx: Int
            val resolvedTextIdx: Int
            val resolvedParts: List<String>

            if (parts.size > maxOf(startIdx, endIdx, textIdx) &&
                ASS_TIMESTAMP_REGEX.matches(parts[startIdx]) &&
                ASS_TIMESTAMP_REGEX.matches(parts[endIdx])
            ) {
                resolvedStartIdx = startIdx
                resolvedEndIdx = endIdx
                resolvedTextIdx = textIdx
                resolvedParts = parts
            } else if (!hasExplicitFormat || parts.size <= maxOf(startIdx, endIdx, textIdx)) {
                // Fault-tolerant fallback for ASS/SSA lines missing Format or a comma:
                // Start & End are followed by 6 fixed metadata columns before Text (or fewer if truncated).
                val rawParts = payload.split(',')
                val detectedStart = rawParts.indexOfFirst { ASS_TIMESTAMP_REGEX.matches(it) }
                if (detectedStart < 0 || detectedStart + 2 >= rawParts.size) continue
                if (!ASS_TIMESTAMP_REGEX.matches(rawParts[detectedStart + 1])) continue
                resolvedStartIdx = detectedStart
                resolvedEndIdx = detectedStart + 1
                val standardTextIdx = detectedStart + 8
                val candidateTextIdx = if (rawParts.size > standardTextIdx) {
                    standardTextIdx
                } else {
                    (rawParts.size - 1).coerceAtLeast(detectedStart + 2)
                }
                resolvedTextIdx = candidateTextIdx
                resolvedParts = payload.split(',', limit = candidateTextIdx + 1)
            } else {
                continue
            }

            val startMs = parseAssTimestamp(resolvedParts[resolvedStartIdx].trim()) ?: continue
            val endMs = parseAssTimestamp(resolvedParts[resolvedEndIdx].trim()) ?: continue
            val rawText = resolvedParts[resolvedTextIdx]

            // Skip vector drawing commands (e.g. {\p1}m 0 0 l 100 100) without dropping literal paths
            if (ASS_DRAWING_TAG_REGEX.containsMatchIn(rawText)) continue

            val cleaned = cleanAssText(rawText)
            if (cleaned.isNotEmpty()) {
                cues += SubtitleCue(startMs = startMs, endMs = endMs, text = cleaned)
            }
        }
        return cues
    }

    /**
     * Cleans ASS override blocks and converts `\N`/`\n`/`\h` escapes into clean multiline text.
     * Also usable for normalizing embedded ExoPlayer ASS/SSA cue text.
     */
    fun cleanAssText(rawText: String): String {
        return rawText
            .replace("\r\n", "\n")
            .replace("\r", "\n")
            .replace("\\N", "\n")
            .replace("\\n", "\n")
            .replace("\\h", " ")
            .replace(ASS_OVERRIDE_REGEX, "")
            .replace(HTML_BR_REGEX, "\n")
            .replace(HTML_TAG_REGEX, "")
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    /**
     * Returns all active subtitle cues at [positionMs] (with user [offsetMs] applied), joined
     * cleanly for simultaneous bilingual ASS/SRT lines.
     *
     * Uses half-open intervals `[startMs, endMs)` and an exact prefix-max-end index so:
     * - Back-to-back cues (`endMs == next.startMs`) transition crisply without sticking together.
     * - Long-running cues (e.g. 60s+ titles/lyrics) are NEVER dropped when >16 cues follow them.
     */
    fun findActiveText(cues: List<SubtitleCue>, positionMs: Long, offsetMs: Long = 0L): String? {
        if (cues.isEmpty()) return null
        val target = positionMs - offsetMs
        if (target < 0L) return null

        // Binary search for last cue with startMs <= target
        var lo = 0
        var hi = cues.lastIndex
        var idx = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].startMs <= target) {
                idx = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (idx < 0) return null

        val prefixMaxEnd = getOrBuildPrefixMaxEnd(cues)
        if (prefixMaxEnd[idx] <= target) return null

        val active = ArrayList<String>(2)
        var scan = idx
        while (scan >= 0) {
            // Exact pruning: no cue at indices <= scan can possibly still be active at target
            if (prefixMaxEnd[scan] <= target) break
            val cue = cues[scan]
            if (cue.startMs <= target && target < cue.endMs) {
                if (!active.contains(cue.text)) {
                    active.add(cue.text)
                }
            }
            scan--
        }
        if (active.isEmpty()) return null
        return active.asReversed().joinToString("\n")
    }

    private fun getOrBuildPrefixMaxEnd(cues: List<SubtitleCue>): LongArray {
        prefixMaxEndCache[cues]?.let { existing ->
            if (existing.size == cues.size) return existing
        }
        val maxArr = LongArray(cues.size)
        var runningMax = Long.MIN_VALUE
        for (i in cues.indices) {
            val end = cues[i].endMs
            if (end > runningMax) runningMax = end
            maxArr[i] = runningMax
        }
        prefixMaxEndCache[cues] = maxArr
        return maxArr
    }

    private fun parseTimestampGroups(hGroup: String, mGroup: String, sGroup: String, msGroup: String): Long {
        val h = hGroup.removeSuffix(":").toLongOrNull() ?: 0L
        val m = mGroup.toLongOrNull() ?: 0L
        val s = sGroup.toLongOrNull() ?: 0L
        val ms = when (msGroup.length) {
            1 -> (msGroup.toLongOrNull() ?: 0L) * 100L
            2 -> (msGroup.toLongOrNull() ?: 0L) * 10L
            else -> msGroup.take(3).toLongOrNull() ?: 0L
        }
        return ((h * 3600L + m * 60L + s) * 1000L) + ms
    }

    private fun parseAssTimestamp(raw: String): Long? {
        // Format: H:MM:SS.cc (centiseconds) or H:MM:SS.mmm
        val parts = raw.split(':')
        if (parts.size != 3) return null
        val h = parts[0].trim().toLongOrNull() ?: return null
        val m = parts[1].trim().toLongOrNull() ?: return null
        val secParts = parts[2].trim().split('.', ',')
        val s = secParts[0].trim().toLongOrNull() ?: return null
        val frac = secParts.getOrNull(1)?.trim().orEmpty()
        val ms = when (frac.length) {
            0 -> 0L
            1 -> (frac.toLongOrNull() ?: 0L) * 100L
            2 -> (frac.toLongOrNull() ?: 0L) * 10L
            else -> frac.take(3).toLongOrNull() ?: 0L
        }
        return ((h * 3600L + m * 60L + s) * 1000L) + ms
    }

    private fun cleanHtmlAndAssTags(line: String): String {
        return line
            .replace(HTML_BR_REGEX, "\n")
            .replace(ASS_OVERRIDE_REGEX, "")
            .replace(HTML_TAG_REGEX, "")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }
}
