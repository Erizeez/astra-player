package com.astra.player

import com.astra.player.model.SourceProtocol
import com.astra.player.model.VirtualFile
import com.astra.player.subtitle.CharsetNormalizer
import com.astra.player.subtitle.SubtitleMatcher
import com.astra.player.subtitle.SubtitleParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset

class SubtitleRobustnessTest {

    @Test
    fun charsetNormalizer_decodesGbkUtf16AndUtf8WithoutMojibake() {
        val sample = "1\n00:00:01,000 --> 00:00:04,500\n你好，欢迎来到星辰影院！\n这是第二行中文字幕。\n"

        // GB18030 / GBK (no BOM)
        val gbkBytes = sample.toByteArray(Charset.forName("GB18030"))
        val gbkDecoded = CharsetNormalizer.decode(gbkBytes)
        assertTrue("Expected GB18030/GBK decoding, got ${gbkDecoded.charsetName}", gbkDecoded.text.contains("欢迎来到星辰影院"))

        // UTF-16LE with BOM
        val utf16LeBytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + sample.toByteArray(Charsets.UTF_16LE)
        val utf16Decoded = CharsetNormalizer.decode(utf16LeBytes)
        assertEquals("UTF-16LE", utf16Decoded.charsetName)
        assertTrue(utf16Decoded.text.contains("星辰影院"))

        // UTF-8 (no BOM)
        val utf8Decoded = CharsetNormalizer.decode(sample.toByteArray(Charsets.UTF_8))
        assertEquals("UTF-8", utf8Decoded.charsetName)
        assertTrue(utf8Decoded.text.contains("星辰影院"))
    }

    @Test
    fun subtitleParser_handlesMalformedSrtAssAndVtt() {
        val messySrt = """
            1
            00:00:01.20 --> 00:00:03,500
            <i>Hello</i> <b>Astra</b>
            00:00:04,000 --> 00:00:06,000
            Missing index line still parses!
        """.trimIndent()
        val srtCues = SubtitleParser.parse(messySrt, "srt")
        assertEquals(2, srtCues.size)
        assertEquals("Hello Astra", srtCues[0].text)
        assertEquals(1200L, srtCues[0].startMs)
        assertEquals("Missing index line still parses!", srtCues[1].text)

        val ass = """
            [Script Info]
            Title: Test
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:02.00,0:00:05.50,Default,,0,0,0,,{\pos(320,240)\fs24}星际穿越\NInterstellar
            Dialogue: 0,0:00:02.00,0:00:05.50,Draw,,0,0,0,,{\p1}m 0 0 l 100 0 100 100
        """.trimIndent()
        val assCues = SubtitleParser.parse(ass, "ass")
        assertEquals(1, assCues.size)
        assertEquals("星际穿越\nInterstellar", assCues[0].text)
        assertEquals("星际穿越\nInterstellar", SubtitleParser.findActiveText(assCues, 3000L))
        // Time offset +1500ms shifts cue display later -> at 3000ms effective target = 1500ms (before 2000ms)
        assertEquals(null, SubtitleParser.findActiveText(assCues, 3000L, offsetMs = 1500L))
    }

    @Test
    fun subtitleMatcher_ranksBilingualFirstAndNeverMismatchesEpisodes() {
        val ep2Video = vf("Dune.Prophecy.S01E02.2160p.WEB-DL.HEVC.mkv")
        val siblings = listOf(
            ep2Video,
            vf("Dune.Prophecy.S01E01.2160p.WEB-DL.HEVC.mkv"),
            vf("Dune.Prophecy.S01E01.chs&eng.ass"), // MUST NOT MATCH E02!
            vf("Dune.Prophecy.S01E02.eng.srt"),
            vf("Dune.Prophecy.S01E02.chs.srt"),
            vf("Dune.Prophecy.S01E02.chs&eng.ass"), // Best bilingual match!
        )

        val matched = SubtitleMatcher.matchSubtitles(ep2Video, siblings)
        assertEquals(3, matched.size)
        assertTrue(matched.none { it.file!!.name.contains("S01E01") })
        assertEquals("Dune.Prophecy.S01E02.chs&eng.ass", matched.first().file!!.name)
        assertEquals("简中双语", matched.first().language)
    }

    @Test
    fun subtitleMatcher_singleVideoDirFallbackWorks() {
        val movie = vf("Blade.Runner.2049.2160p.REMUX.TrueHD.mkv")
        val sub = vf("银翼杀手2049.简体双语.ass")
        val matched = SubtitleMatcher.matchSubtitles(movie, listOf(movie, sub))
        assertEquals(1, matched.size)
        assertNotNull(matched.first().file)
        assertEquals("银翼杀手2049.简体双语.ass", matched.first().file!!.name)
    }

    @Test
    fun subtitleParser_handlesTrickySrtNoteLinesBrTagsAndBom() {
        val trickySrt = "\uFEFF" +
            "1\r\n" +
            "00:00:01,500 --> 00:00:04,000 align:start position:0%\r\n" +
            "Note: Do not swallow this line!<br/>Second line via BR<BR>Third line\r\n" +
            "\u200B2\r\n" +
            "00:00:04,000 --> 00:00:06,2500\r\n" +
            "Style is important here.\r\n" +
            "Region 42 ready."

        val cues = SubtitleParser.parse(trickySrt, "srt")
        assertEquals(2, cues.size)
        assertEquals(
            "Note: Do not swallow this line!\nSecond line via BR\nThird line",
            cues[0].text,
        )
        assertEquals("Style is important here.\nRegion 42 ready.", cues[1].text)
        assertEquals(6250L, cues[1].endMs)

        // Half-open boundary at 4000ms must cleanly switch from cue 0 to cue 1 without sticking cue 0
        assertEquals(cues[0].text, SubtitleParser.findActiveText(cues, 3999L))
        assertEquals(cues[1].text, SubtitleParser.findActiveText(cues, 4000L))
        assertNull(SubtitleParser.findActiveText(cues, 6250L))
    }

    @Test
    fun subtitleParser_handlesLongOverlappingCuesOver60SecondsAnd25DenseLines() {
        val sb = StringBuilder()
        sb.appendLine("[Script Info]")
        sb.appendLine("[Events]")
        sb.appendLine("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text")
        // Long persistent top banner lasting 125 seconds (5s -> 130s)
        sb.appendLine("Dialogue: 0,0:00:05.00,0:02:10.00,Banner,,0,0,0,,[插曲：星际航行]")
        // 25 dialogue lines distributed across 10s .. 110s
        for (idx in 0 until 25) {
            val startSec = 10 + idx * 4
            val endSec = startSec + 2
            val sH = startSec / 3600
            val sM = (startSec % 3600) / 60
            val sS = startSec % 60
            val eH = endSec / 3600
            val eM = (endSec % 3600) / 60
            val eS = endSec % 60
            sb.appendLine(
                "Dialogue: 0,$sH:${"%02d".format(sM)}:${"%02d".format(sS)}.00," +
                    "$eH:${"%02d".format(eM)}:${"%02d".format(eS)}.00,Default,,0,0,0,,Line $idx"
            )
        }

        val cues = SubtitleParser.parse(sb.toString(), "ass")
        assertEquals(26, cues.size)

        // At 106.5s (idx=24, >60s & >16 cues past banner start), both banner and Line 24 must be active
        val at106 = SubtitleParser.findActiveText(cues, 106_500L)
        assertEquals("[插曲：星际航行]\nLine 24", at106)

        // After 130s, banner must cleanly disappear and never stick on screen
        assertNull(SubtitleParser.findActiveText(cues, 130_000L))
    }

    @Test
    fun subtitleParser_handlesMissingFormatAssFrameAnimationsAndLiteralPaths() {
        val sb = StringBuilder()
        sb.appendLine("[Events]")
        // Missing Format: line + Comment line + commas in Text + literal \p1 path in text + vector drawing
        sb.appendLine("Comment: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Should be ignored")
        sb.appendLine("Dialogue: 0,0:00:01.00,0:00:04.00,Default,,0,0,0,,Path C:\\p1\\test, part1\\Npart2\\hhere")
        sb.appendLine("Dialogue: 0,0:00:02.00,0:00:05.00,Draw,,0,0,0,,{\\p1}m 0 0 l 100 0 100 100{\\p0}")
        // 80 frame-by-frame ASS effect lines for the exact same text
        for (frame in 0 until 80) {
            val startMs = 5_000L + frame * 30L
            val endMs = startMs + 30L
            fun fmt(ms: Long): String {
                val totalS = ms / 1000L
                val cs = (ms % 1000L) / 10L
                return "0:${"%02d".format(totalS / 60)}:${"%02d".format(totalS % 60)}.${"%02d".format(cs)}"
            }
            sb.appendLine("Dialogue: 0,${fmt(startMs)},${fmt(endMs)},FX,,0,0,0,,{\\pos(${100 + frame},200)}Animated Title")
        }

        val cues = SubtitleParser.parse(sb.toString(), "ass")
        // Vector drawing dropped; 80 animation frames coalesced cleanly into 1 cue!
        assertEquals(2, cues.size)
        assertEquals("Path C:\\p1\\test, part1\npart2 here", cues[0].text)
        assertEquals("Animated Title", cues[1].text)
        assertEquals(5_000L, cues[1].startMs)
        assertEquals(5_000L + 80 * 30L, cues[1].endMs)
        assertEquals("Animated Title", SubtitleParser.findActiveText(cues, 6_200L))
        assertNull(SubtitleParser.findActiveText(cues, 7_400L))
    }

    private fun vf(name: String): VirtualFile = VirtualFile(
        uri = "smb://nas/Movies/$name",
        name = name,
        parentUri = "smb://nas/Movies",
        protocol = SourceProtocol.SMB,
        isDirectory = false,
        sizeBytes = 1024L,
    )
}
