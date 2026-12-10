package com.astra.astv.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AstvCoreContainerAndSchedulerTest {
    @Test
    fun parseV1EacLaplacianHlgContainerAndCoalescedRead() {
        val tileMeta = JSONArray().put(
            JSONObject()
                .put("id", "f0_r0_c0")
                .put("row", 0)
                .put("col", 0)
                .put("trackId", 2)
                .put("width", 1280)
                .put("height", 1280)
                .put("lonMinDeg", -45.0)
                .put("lonMaxDeg", 45.0)
                .put("latMinDeg", -45.0)
                .put("latMaxDeg", 45.0)
                .put("coreLonMinDeg", -35.0)
                .put("coreLonMaxDeg", 35.0)
                .put("coreLatMinDeg", -35.0)
                .put("coreLatMaxDeg", 35.0)
                .put("featherLeftDeg", 5.0)
                .put("featherRightDeg", 5.0)
                .put("featherTopDeg", 5.0)
                .put("featherBottomDeg", 5.0)
                .put("cubeFace", 0)
        )
        val metaJson = JSONObject()
            .put("title", "Test EAC HLG")
            .put("projection", "EQUIRECT_360")
            .put("stereoLayout", "SBS_LR")
            .put("sourceWidth", 16384)
            .put("sourceHeight", 8192)
            .put("gridCols", 6)
            .put("gridRows", 4)
            .put("activeWindowCols", 3)
            .put("activeWindowRows", 2)
            .put("maxActiveSlots", 6)
            .put("tileCoding", AstvCoreHeader.TILE_CODING_LAPLACIAN_YUV_V3)
            .put("colorTransfer", AstvCoreHeader.COLOR_TRANSFER_HLG_BT2020)
            .put("base", JSONObject().put("width", 4096).put("height", 1024))
            .put("audio", JSONObject().put("present", false))
            .put("tiles", tileMeta)
            .toString()
            .toByteArray(Charsets.UTF_8)

        val cfgBuf = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0) // audio empty
            putInt(4); put(byteArrayOf(1, 2, 3, 4))
            putInt(4); put(byteArrayOf(5, 6, 7, 8))
        }.array()

        val baseFrame = ByteBuffer.allocate(16 + 3).order(ByteOrder.LITTLE_ENDIAN).apply {
            putLong(0L); putInt(3); putInt(1); put(byteArrayOf(9, 8, 7))
        }.array()
        val tileFrame = ByteBuffer.allocate(16 + 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            putLong(0L); putInt(2); putInt(1); put(byteArrayOf(4, 3))
        }.array()

        val metaOff = 96L
        val cfgOff = metaOff + metaJson.size
        val idxSize = 8 + 3 * 16
        val idxOff = cfgOff + cfgBuf.size
        val dataOff = idxOff + idxSize

        val idxBuf = ByteBuffer.allocate(idxSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putLong(0L)
            putLong(0L); putInt(0); putInt(0)
            putLong(dataOff); putInt(baseFrame.size); putInt(1)
            putLong(dataOff + baseFrame.size); putInt(tileFrame.size); putInt(1)
        }.array()

        val preamble = ByteBuffer.allocate(96).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("ASTV".toByteArray())
            putShort(1)
            putShort(0)
            putLong(metaOff); putInt(metaJson.size)
            putLong(0L); putInt(0)
            putLong(cfgOff); putInt(cfgBuf.size)
            putLong(idxOff); putInt(idxSize)
            putInt(1)
            putInt(3)
            putLong(20_000_000L)
            putInt(12)
            putInt(90)
            putInt(1)
        }.array()

        val bytes = ByteArrayOutputStream().apply {
            write(preamble)
            write(metaJson)
            write(cfgBuf)
            write(idxBuf)
            write(baseFrame)
            write(tileFrame)
        }.toByteArray()

        val tmp = File.createTempFile("astv_core_test", ".astv")
        tmp.deleteOnExit()
        tmp.writeBytes(bytes)

        FileAstvStream(tmp).use { stream ->
            val hdr = AstvCoreHeader.open(stream)
            assertEquals("Test EAC HLG", hdr.title)
            assertEquals(AstvProjection.EQUIRECT_360, hdr.projection)
            assertTrue(hdr.isEac)
            assertTrue(hdr.isHlg)
            assertTrue(hdr.isLaplacianAbsoluteLuma)
            assertEquals(6, hdr.maxActiveSlots)
            val chunks = hdr.readCoalescedGopTracks(stream, 0, listOf(1, 2))
            assertArrayEquals(byteArrayOf(9, 8, 7), chunks[1]!!.single().data)
            assertArrayEquals(byteArrayOf(4, 3), chunks[2]!!.single().data)
        }
    }

    @Test
    fun schedulerPreservesSurvivingSlots() {
        val tiles = (0 until 6).map { i ->
            val row = i / 3
            val col = i % 3
            val cLon = (col - 1) * 30f
            val cLat = (row - 0.5f) * 30f
            AstvCoreTileInfo(
                spec = AstvCoreTileSpec(
                    id = "t_$i", row = row, col = col, width = 1280, height = 1280,
                    lonMinDeg = cLon - 20f, lonMaxDeg = cLon + 20f,
                    latMinDeg = cLat - 20f, latMaxDeg = cLat + 20f,
                    coreLonMinDeg = cLon - 15f, coreLonMaxDeg = cLon + 15f,
                    coreLatMinDeg = cLat - 15f, coreLatMaxDeg = cLat + 15f,
                    cubeFace = 0,
                ),
                trackId = i + 2,
            )
        }
        val hdr = AstvCoreHeader(
            version = 1, flags = 0, title = "Sched",
            projection = AstvProjection.EQUIRECT_360, stereoLayout = AstvStereoLayout.SBS_LR,
            sourceWidth = 16384, sourceHeight = 8192, fps = 90f, fpsNum = 90, fpsDen = 1,
            durationUs = 10_000_000L, gopFrames = 12, gopCount = 1, trackCount = 8,
            gridCols = 3, gridRows = 2, activeWindowCols = 2, activeWindowRows = 2,
            maxActiveSlots = 4, baseWidth = 4096, baseHeight = 1024,
            audio = AstvCoreAudioConfig(false, "audio/mp4a-latm", 48000, 2),
            tiles = tiles, codecConfigs = List(8) { ByteArray(0) },
            gopBasePtsUs = longArrayOf(0L), indexOffsets = LongArray(8),
            indexSizes = IntArray(8), indexFrameCounts = IntArray(8),
            coverOffset = 0L, coverSize = 0,
        )
        val first = AstvCoreTileScheduler.selectActiveTiles(hdr, 0f, 0f, 0f, 0f, List(4) { null }, 4)
        val second = AstvCoreTileScheduler.selectActiveTiles(hdr, 0.5f, 0.3f, 0f, 0f, first.slotTileIds, 4)
        assertTrue(second.changedSlots.isEmpty())
    }

    @Test
    fun schedulerResistsEyeTrackerMicroJitter() {
        val tiles = (0 until 6).map { i ->
            val row = i / 3
            val col = i % 3
            val cLon = (col - 1) * 30f
            val cLat = (row - 0.5f) * 30f
            AstvCoreTileInfo(
                spec = AstvCoreTileSpec(
                    id = "t_$i", row = row, col = col, width = 1280, height = 1280,
                    lonMinDeg = cLon - 20f, lonMaxDeg = cLon + 20f,
                    latMinDeg = cLat - 20f, latMaxDeg = cLat + 20f,
                    coreLonMinDeg = cLon - 15f, coreLonMaxDeg = cLon + 15f,
                    coreLatMinDeg = cLat - 15f, coreLatMaxDeg = cLat + 15f,
                    cubeFace = 0,
                ),
                trackId = i + 2,
            )
        }
        val hdr = AstvCoreHeader(
            version = 1, flags = 0, title = "Jitter",
            projection = AstvProjection.EQUIRECT_360, stereoLayout = AstvStereoLayout.SBS_LR,
            sourceWidth = 16384, sourceHeight = 8192, fps = 90f, fpsNum = 90, fpsDen = 1,
            durationUs = 10_000_000L, gopFrames = 12, gopCount = 1, trackCount = 8,
            gridCols = 3, gridRows = 2, activeWindowCols = 2, activeWindowRows = 2,
            maxActiveSlots = 3, baseWidth = 4096, baseHeight = 1024,
            audio = AstvCoreAudioConfig(false, "audio/mp4a-latm", 48000, 2),
            tiles = tiles, codecConfigs = List(8) { ByteArray(0) },
            gopBasePtsUs = longArrayOf(0L), indexOffsets = LongArray(8),
            indexSizes = IntArray(8), indexFrameCounts = IntArray(8),
            coverOffset = 0L, coverSize = 0,
        )
        val first = AstvCoreTileScheduler.selectActiveTiles(hdr, 0f, 0f, 0f, 0f, List(3) { null }, 3)
        // ±4 deg gaze micro-jitter with 30 deg/s velocity (below 55 deg/s deadzone) should cause zero swaps
        val jitterA = AstvCoreTileScheduler.selectActiveTiles(hdr, 4.0f, -3.5f, 30f, -20f, first.slotTileIds, 3)
        assertTrue(jitterA.changedSlots.isEmpty())
        val jitterB = AstvCoreTileScheduler.selectActiveTiles(hdr, -4.0f, 3.5f, -30f, 20f, jitterA.slotTileIds, 3)
        assertTrue(jitterB.changedSlots.isEmpty())

        // Large gaze turn (+60 deg) across tiles should smoothly swap slots
        val wideTurn = AstvCoreTileScheduler.selectActiveTiles(hdr, 60f, 0f, 200f, 0f, jitterB.slotTileIds, 3)
        assertTrue(wideTurn.changedSlots.isNotEmpty())
    }

    @Test
    fun contractIntentAndResultRoundTrip() {
        val params = AstvLaunchParams(
            sourceMode = AstvSourceMode.PFD_URI,
            sourceUri = "content://com.eriz.astraplayer.astvfileprovider/ext/demo.astv",
            originalMediaUri = "file:///sdcard/demo.astv",
            mediaKey = "k123",
            title = "Miku Full 32K",
            startPositionMs = 12_345L,
            loopEnabled = false,
            volume = 0.8f,
            playbackSpeed = 1.0f,
            debugTileGrid = true,
            colorSpacePref = "REC2020",
            autoExitSec = 25,
            showHudOnStart = true,
        )
        val result = AstvPlaybackResult(
            mediaKey = params.mediaKey,
            originalMediaUri = params.originalMediaUri,
            lastPositionMs = 55_000L,
            durationMs = 189_730L,
            exitReason = "user_exit",
            avgFps = 90.0f,
            avgGpuMs = 4.5f,
            completed = false,
        )
        val json = AstvContract.toResultJson(result)
        val parsed = AstvContract.fromResultJson(json)!!
        assertEquals(result.mediaKey, parsed.mediaKey)
        assertEquals(55_000L, parsed.lastPositionMs)
        assertEquals(189_730L, parsed.durationMs)
        assertEquals("user_exit", parsed.exitReason)
        assertEquals(90.0f, parsed.avgFps, 0.01f)
    }
}
