package com.astra.player.subtitle

import org.mozilla.universalchardet.UniversalDetector
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

data class DecodedText(
    val text: String,
    val charsetName: String,
)

/**
 * Robust subtitle byte-to-UTF-8 normalizer.
 *
 * Order:
 * 1. Explicit user charset override (if set)
 * 2. Exact BOM detection (UTF-8 / UTF-16LE / UTF-16BE / UTF-32LE / UTF-32BE)
 * 3. Strict UTF-8 validation (zero malformed sequences)
 * 4. Mozilla UniversalDetector statistical probing
 * 5. CJK / Western candidate quality scoring (GB18030 > Big5 > Shift_JIS > EUC-KR > Windows-1252)
 */
object CharsetNormalizer {

    val SUPPORTED_OVERRIDES = listOf("AUTO", "UTF-8", "GB18030", "Big5", "UTF-16LE", "UTF-16BE", "Shift_JIS", "Windows-1252")

    fun decode(bytes: ByteArray, charsetOverride: String? = null): DecodedText {
        if (bytes.isEmpty()) return DecodedText("", "UTF-8")

        if (!charsetOverride.isNullOrBlank() && !charsetOverride.equals("AUTO", ignoreCase = true)) {
            val cs = runCatching { Charset.forName(charsetOverride) }.getOrNull()
            if (cs != null) {
                return DecodedText(stripBom(String(bytes, cs)), cs.name())
            }
        }

        // 1. BOM detection
        detectBom(bytes)?.let { (charsetName, skipBytes) ->
            val cs = Charset.forName(charsetName)
            val text = String(bytes, skipBytes, bytes.size - skipBytes, cs)
            return DecodedText(stripBom(text), charsetName)
        }

        // 2. Strict UTF-8 validation
        tryStrictDecode(bytes, Charsets.UTF_8)?.let { validUtf8 ->
            return DecodedText(stripBom(validUtf8), "UTF-8")
        }

        // 3. Mozilla juniversalchardet
        val detector = UniversalDetector(null)
        detector.handleData(bytes, 0, bytes.size)
        detector.dataEnd()
        val detectedName = detector.detectedCharset
        detector.reset()

        val mappedDetected = mapLegacyCharset(detectedName)
        if (mappedDetected != null) {
            val cs = runCatching { Charset.forName(mappedDetected) }.getOrNull()
            if (cs != null) {
                val decoded = String(bytes, cs)
                // Accept detector output immediately if replacement-char ratio is negligible
                if (replacementRatio(decoded) < 0.01) {
                    return DecodedText(stripBom(decoded), cs.name())
                }
            }
        }

        // 4. Score fallback candidates (GB18030 covers GBK & GB2312 cleanly)
        val candidates = listOf("GB18030", "Big5", "Shift_JIS", "EUC-KR", "Windows-1252", "UTF-8")
        var bestText = ""
        var bestCharset = "UTF-8"
        var bestScore = Double.NEGATIVE_INFINITY

        for (name in candidates) {
            val cs = runCatching { Charset.forName(name) }.getOrNull() ?: continue
            val text = String(bytes, cs)
            val score = scoreDecodedText(text, name)
            if (score > bestScore) {
                bestScore = score
                bestText = text
                bestCharset = cs.name()
            }
        }

        return DecodedText(stripBom(bestText), bestCharset)
    }

    private fun detectBom(bytes: ByteArray): Pair<String, Int>? {
        if (bytes.size >= 4) {
            if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() &&
                bytes[2] == 0x00.toByte() && bytes[3] == 0x00.toByte()
            ) return "UTF-32LE" to 4
            if (bytes[0] == 0x00.toByte() && bytes[1] == 0x00.toByte() &&
                bytes[2] == 0xFE.toByte() && bytes[3] == 0xFF.toByte()
            ) return "UTF-32BE" to 4
        }
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
        ) {
            return "UTF-8" to 3
        }
        if (bytes.size >= 2) {
            if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) return "UTF-16LE" to 2
            if (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) return "UTF-16BE" to 2
        }
        return null
    }

    private fun tryStrictDecode(bytes: ByteArray, charset: Charset): String? {
        return try {
            val decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Throwable) {
            null
        }
    }

    private fun mapLegacyCharset(name: String?): String? {
        if (name.isNullOrBlank()) return null
        return when (name.uppercase()) {
            "GB18030", "GBK", "GB2312", "HZ-GB-2312" -> "GB18030"
            "BIG5" -> "Big5"
            "SHIFT_JIS" -> "Shift_JIS"
            "EUC-KR" -> "EUC-KR"
            "UTF-8" -> "UTF-8"
            "UTF-16LE" -> "UTF-16LE"
            "UTF-16BE" -> "UTF-16BE"
            else -> name
        }
    }

    private fun replacementRatio(text: String): Double {
        if (text.isEmpty()) return 0.0
        val sample = if (text.length > 4096) text.substring(0, 4096) else text
        val bad = sample.count { it == '\uFFFD' }
        return bad.toDouble() / sample.length.toDouble()
    }

    private fun scoreDecodedText(text: String, charsetName: String): Double {
        val sample = if (text.length > 4096) text.substring(0, 4096) else text
        if (sample.isEmpty()) return 0.0

        var badChars = 0
        var cjkCommon = 0
        var cjkPunct = 0
        var controlChars = 0

        for (ch in sample) {
            when {
                ch == '\uFFFD' -> badChars++
                ch in '\u4E00'..'\u9FFF' -> cjkCommon++
                ch in "，。！？、：；“”‘’（）【】《》—" -> cjkPunct++
                ch < ' ' && ch != '\n' && ch != '\r' && ch != '\t' -> controlChars++
            }
        }
        val len = sample.length.toDouble()
        var score = 0.0
        score -= (badChars / len) * 200.0
        score -= (controlChars / len) * 120.0
        score += (cjkCommon / len) * 25.0
        score += (cjkPunct / len) * 40.0
        // Slight prior preference for GB18030 among tied CJK encodings
        if (charsetName == "GB18030") score += 1.0
        return score
    }

    private fun stripBom(s: String): String =
        if (s.isNotEmpty() && s[0] == '\uFEFF') s.substring(1) else s
}
