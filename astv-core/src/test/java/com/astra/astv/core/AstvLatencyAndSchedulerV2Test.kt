package com.astra.astv.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AstvLatencyAndSchedulerV2Test {

    @Test
    fun parseHeaderPreservesBaseProjectionAndColorRange() {
        val metaJson = JSONObject()
            .put("title", "BaseEAC FullRange Test")
            .put("projection", "EAC_360")
            .put("stereoLayout", "SBS_LR")
            .put("sourceWidth", 32768)
            .put("sourceHeight", 8192)
            .put("gridCols", 3)
            .put("gridRows", 3)
            .put("activeWindowCols", 3)
            .put("activeWindowRows", 2)
            .put("maxActiveSlots", 6)
            .put("tileCoding", AstvCoreHeader.TILE_CODING_RGB)
            .put("colorTransfer", AstvCoreHeader.COLOR_TRANSFER_HLG_BT2020)
            .put("colorRange", AstvCoreHeader.COLOR_RANGE_FULL)
            .put(
                "base",
                JSONObject()
                    .put("width", 5760)
                    .put("height", 1440)
                    .put("projection", AstvCoreHeader.BASE_PROJ_EAC_3X2),
            )
            .put("audio", JSONObject().put("present", false))
            .put(
                "tiles",
                JSONArray().put(
                    JSONObject()
                        .put("id", "f0_r1_c1")
                        .put("row", 1)
                        .put("col", 1)
                        .put("trackId", 2)
                        .put("width", 3072)
                        .put("height", 1536)
                        .put("lonMinDeg", -15.55)
                        .put("lonMaxDeg", 15.55)
                        .put("latMinDeg", -15.55)
                        .put("latMaxDeg", 15.55)
                        .put("coreLonMinDeg", -15.0)
                        .put("coreLonMaxDeg", 15.0)
                        .put("coreLatMinDeg", -15.0)
                        .put("coreLatMaxDeg", 15.0)
                        .put("cubeFace", 0),
                ),
            )
            .toString()
            .toByteArray(Charsets.UTF_8)

        val cfgBuf = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0)
            putInt(2); put(byteArrayOf(1, 2))
            putInt(2); put(byteArrayOf(3, 4))
        }.array()

        val idxBuf = ByteBuffer.allocate(8 + 3 * 16).order(ByteOrder.LITTLE_ENDIAN).apply {
            putLong(0L)
            for (t in 0 until 3) {
                putLong(512L)
                putInt(0)
                putInt(0)
            }
        }.array()

        val preamble = ByteBuffer.allocate(AstvCoreHeader.HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("ASTV".toByteArray(Charsets.US_ASCII))
            putShort(1)
            putShort(0)
            val mOff = AstvCoreHeader.HEADER_BYTES.toLong()
            val cOff = mOff + metaJson.size
            val iOff = cOff + cfgBuf.size
            putLong(mOff); putInt(metaJson.size)
            putLong(0L); putInt(0)
            putLong(cOff); putInt(cfgBuf.size)
            putLong(iOff); putInt(idxBuf.size)
            putInt(1)
            putInt(3)
            putLong(1_000_000L)
            putInt(12)
            putInt(90)
            putInt(1)
        }.array()

        val tmp = File.createTempFile("astv_base_eac_test", ".astv")
        try {
            ByteArrayOutputStream().apply {
                write(preamble)
                write(metaJson)
                write(cfgBuf)
                write(idxBuf)
            }.toByteArray().let { tmp.writeBytes(it) }

            val hdr = FileAstvStream(tmp).use { stream -> AstvCoreHeader.open(stream) }
            assertTrue(hdr.isBaseEac)
            assertTrue(hdr.isFullColorRange)
            assertEquals(AstvCoreHeader.BASE_PROJ_EAC_3X2, hdr.baseProjection)
            assertEquals(AstvCoreHeader.COLOR_RANGE_FULL, hdr.colorRange)
            assertEquals(AstvCoreHeader.TILE_CODING_RGB, hdr.tileCoding)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun headTurnSchedulerAllocatesForwardPrefetchAndPrefersUnblockedSlots() {
        val header = buildEacFrontAndRightHeader()

        // Suppose slots currently hold front-left / front tiles, and user turns head right at 70 deg/s.
        val prevSlots = listOf("f0_r1_c0", "f0_r1_c1", "f0_r0_c0", "f0_r0_c1", "f0_r2_c0", "f0_r2_c1")
        // Mark trailing slots 0 and 2 as blocked to verify unblocked slot routing.
        val blocked = booleanArrayOf(true, false, true, false, false, false)

        val res = AstvCoreTileScheduler.selectActiveTiles(
            header = header,
            gazeYawDeg = 8f,
            gazePitchDeg = 0f,
            yawVelDegPerSec = 70f,
            pitchVelDegPerSec = 0f,
            previousSlotTileIds = prevSlots,
            slotCount = 6,
            headYawDeg = 8f,
            headPitchDeg = 0f,
            headYawVelDegPerSec = 70f,
            headPitchVelDegPerSec = 0f,
            slotCooldownBlocked = blocked,
        )

        // With headYawVel = +70 deg/s -> lookahead reaches into RIGHT face (f1_*)
        assertTrue(
            "Expected look-ahead prefetch tile on RIGHT face (f1_*), got ${res.slotTileIds}",
            res.slotTileIds.any { it != null && it.startsWith("f1_") },
        )
        // Primary gaze tile f0_r1_c1 must survive in slot 1
        assertEquals("f0_r1_c1", res.slotTileIds[1])
        // Trailing front-left tiles f0_r0_c0 / f0_r2_c0 lose hysteresis and should be replaced via unblocked slots
        assertTrue(
            "Unblocked slot 4 should be preferred over blocked slot 0/2 when assigning entering tiles",
            res.slotTileIds[4] != null && res.slotTileIds[4] != prevSlots[4],
        )
    }

    @Test
    fun wrapLon180AndCrossSeamDistanceAreContinuous() {
        assertEquals(-175f, AstvCoreTileScheduler.wrapLon180(185f), 1e-4f)
        assertEquals(170f, AstvCoreTileScheduler.wrapLon180(-190f), 1e-4f)
        val d = AstvCoreTileScheduler.sphericalDistanceDeg(178f, 0f, -178f, 0f, wrap360 = true)
        assertEquals(4.0f, d, 1e-3f)
    }

    @Test
    fun latencyTrackerRecordsFourClassesFiveStagesAndPercentiles() {
        val logs = ArrayList<String>()
        val tracker = AstvLatencyTracker(capacityPerCategory = 32) { logs += it }
        val ms = 1_000_000L

        // 1. Warm hit
        tracker.onGazeCoreTile("f0_r1_c1", isReadyNow = true, headSpeedDegPerSec = 10f, gazeSpeedDegPerSec = 40f, nowNs = 100 * ms)
        assertEquals(1L, tracker.getWarmHitTotalCount())

        // 2. Eye-cold swap: 100ms enter -> 108ms dispatch -> 114ms flush -> 164ms dec -> 170ms visible -> 215ms sharp
        tracker.onGazeCoreTile("f0_r1_c2", isReadyNow = false, headSpeedDegPerSec = 12f, gazeSpeedDegPerSec = 260f, nowNs = 200 * ms)
        tracker.onSwapDispatched(slotIndex = 0, tileId = "f0_r1_c2", swapGen = 1L, headSpeedDegPerSec = 12f, gazeSpeedDegPerSec = 260f, nowNs = 208 * ms)
        tracker.onFlushDone(slotIndex = 0, swapGen = 1L, nowNs = 214 * ms)
        tracker.onDecodeFirstRelease(slotIndex = 0, swapGen = 1L, nowNs = 264 * ms)
        tracker.onRenderFirstVisible(slotIndex = 0, swapGen = 1L, nowNs = 270 * ms)
        tracker.onRenderFullSharp(slotIndex = 0, swapGen = 1L, nowNs = 315 * ms)

        val eyeStats = tracker.getCategoryStats(AstvLatencyTracker.LatencyCategory.EYE_COLD)
        assertNotNull(eyeStats)
        assertEquals(1, eyeStats!!.count)
        assertEquals(70f, eyeStats.firstP50Ms, 0.1f)
        assertEquals(115f, eyeStats.sharpP50Ms, 0.1f)
        assertEquals(8f, eyeStats.avgSchedMs, 0.1f)
        assertEquals(6f, eyeStats.avgFlushMs, 0.1f)
        assertEquals(50f, eyeStats.avgDecMs, 0.1f)
        assertEquals(6f, eyeStats.avgSyncMs, 0.1f)
        assertEquals(45f, eyeStats.avgFadeMs, 0.1f)

        // 3. Fast spin with post-settle timestamp
        tracker.onGazeCoreTile("f1_r1_c1", isReadyNow = false, headSpeedDegPerSec = 240f, gazeSpeedDegPerSec = 250f, nowNs = 400 * ms)
        tracker.onSwapDispatched(slotIndex = 1, tileId = "f1_r1_c1", swapGen = 2L, headSpeedDegPerSec = 240f, gazeSpeedDegPerSec = 250f, nowNs = 420 * ms)
        // Head settles < 60 deg/s at 480ms
        tracker.onGazeCoreTile("f1_r1_c1", isReadyNow = false, headSpeedDegPerSec = 35f, gazeSpeedDegPerSec = 35f, nowNs = 480 * ms)
        tracker.onFlushDone(slotIndex = 1, swapGen = 2L, nowNs = 428 * ms)
        tracker.onDecodeFirstRelease(slotIndex = 1, swapGen = 2L, nowNs = 510 * ms)
        tracker.onRenderFirstVisible(slotIndex = 1, swapGen = 2L, nowNs = 520 * ms)
        tracker.onRenderFullSharp(slotIndex = 1, swapGen = 2L, nowNs = 565 * ms)

        val spinStats = tracker.getCategoryStats(AstvLatencyTracker.LatencyCategory.FAST_SPIN)
        assertNotNull(spinStats)
        assertEquals(1, spinStats!!.count)
        assertEquals(120f, spinStats.firstP50Ms, 0.1f)
        assertEquals(1, spinStats.settleCount)
        assertEquals(40f, spinStats.settleP50Ms, 0.1f)

        // 4. Multiple HEAD_TURN samples to verify percentile interpolation + summary lines
        for (i in 0 until 5) {
            val baseNs = (1000L + i * 300L) * ms
            val tid = "f0_r0_c${i % 3}"
            tracker.onGazeCoreTile(tid, isReadyNow = false, headSpeedDegPerSec = 85f, gazeSpeedDegPerSec = 90f, nowNs = baseNs)
            tracker.onSwapDispatched(2, tid, 10L + i, 85f, 90f, baseNs + 5 * ms)
            tracker.onFlushDone(2, 10L + i, baseNs + 10 * ms)
            tracker.onDecodeFirstRelease(2, 10L + i, baseNs + (40L + i * 20L) * ms)
            tracker.onRenderFirstVisible(2, 10L + i, baseNs + (45L + i * 20L) * ms)
            tracker.onRenderFullSharp(2, 10L + i, baseNs + (90L + i * 20L) * ms)
        }
        val headStats = tracker.getCategoryStats(AstvLatencyTracker.LatencyCategory.HEAD_TURN)
        assertNotNull(headStats)
        assertEquals(5, headStats!!.count)
        assertEquals(85f, headStats.firstP50Ms, 0.1f) // [45, 65, 85, 105, 125] -> p50=85
        assertEquals(125f, headStats.firstMaxMs, 0.1f)

        val summary = tracker.formatFinalSummaryLines()
        assertTrue(summary.any { it.startsWith("ASTV_LAT_WARM_SUMMARY") && it.contains("warm_hits=1") })
        assertTrue(summary.any { it.contains("cat=HEAD_TURN") && it.contains("n=5") })
        assertTrue(logs.any { it.startsWith("ASTV_LAT_EVENT cat=HEAD_TURN") })
    }

    @Test
    fun peripheralFadePromotesImmediatelyToCenterDurationWhenLookedAt() {
        val unpromoted33 = AstvDecoderEngine.computeTileFadeAlpha(
            elapsedMs = 33L,
            baseFadeDurMs = AstvDecoderEngine.PERIPHERAL_FADE_IN_MS,
            instantOnFirst = false,
            promotedToCenter = false,
        )
        assertTrue("Unpromoted peripheral tile should still be fading at 33ms ($unpromoted33)", unpromoted33 < 0.30f)

        val promoted16 = AstvDecoderEngine.computeTileFadeAlpha(
            elapsedMs = 16L,
            baseFadeDurMs = AstvDecoderEngine.PERIPHERAL_FADE_IN_MS,
            instantOnFirst = false,
            promotedToCenter = true,
        )
        val unpromoted16 = AstvDecoderEngine.computeTileFadeAlpha(
            elapsedMs = 16L,
            baseFadeDurMs = AstvDecoderEngine.PERIPHERAL_FADE_IN_MS,
            instantOnFirst = false,
            promotedToCenter = false,
        )
        assertTrue("Promoted tile at 16ms ($promoted16) should lead unpromoted ($unpromoted16)", promoted16 > unpromoted16)

        val promoted33 = AstvDecoderEngine.computeTileFadeAlpha(
            elapsedMs = 33L,
            baseFadeDurMs = AstvDecoderEngine.PERIPHERAL_FADE_IN_MS,
            instantOnFirst = false,
            promotedToCenter = true,
        )
        assertTrue("Promoted tile should reach full sharpness by 33ms ($promoted33)", promoted33 >= 0.99f)

        val instantZero = AstvDecoderEngine.computeTileFadeAlpha(
            elapsedMs = 0L,
            baseFadeDurMs = AstvDecoderEngine.PERIPHERAL_FADE_IN_MS,
            instantOnFirst = true,
            promotedToCenter = false,
        )
        assertEquals(1.0f, instantZero, 1e-4f)
    }

    private fun buildEacFrontAndRightHeader(): AstvCoreHeader {
        val tiles = ArrayList<AstvCoreTileInfo>()
        var trackId = 2
        for (face in listOf(0, 1)) {
            for (r in 0 until 3) {
                for (c in 0 until 3) {
                    val lonMin = -45f + c * 30f
                    val lonMax = lonMin + 30f
                    val latMin = -45f + r * 30f
                    val latMax = latMin + 30f
                    tiles += AstvCoreTileInfo(
                        spec = AstvCoreTileSpec(
                            id = "f${face}_r${r}_c${c}",
                            row = r,
                            col = c,
                            width = 1024,
                            height = 1024,
                            lonMinDeg = lonMin - 0.55f,
                            lonMaxDeg = lonMax + 0.55f,
                            latMinDeg = latMin - 0.55f,
                            latMaxDeg = latMax + 0.55f,
                            coreLonMinDeg = lonMin,
                            coreLonMaxDeg = lonMax,
                            coreLatMinDeg = latMin,
                            coreLatMaxDeg = latMax,
                            featherLeftDeg = 0.55f,
                            featherRightDeg = 0.55f,
                            featherTopDeg = 0.55f,
                            featherBottomDeg = 0.55f,
                            cubeFace = face,
                        ),
                        trackId = trackId++,
                        midLonMinDeg = lonMin,
                        midLonMaxDeg = lonMax,
                        midLatMinDeg = latMin,
                        midLatMaxDeg = latMax,
                    )
                }
            }
        }
        return AstvCoreHeader(
            version = 1,
            flags = 0,
            title = "EAC Test",
            projection = AstvProjection.EQUIRECT_360,
            stereoLayout = AstvStereoLayout.SBS_LR,
            sourceWidth = 32768,
            sourceHeight = 8192,
            fps = 90f,
            fpsNum = 90,
            fpsDen = 1,
            durationUs = 20_000_000L,
            gopFrames = 12,
            gopCount = 1,
            trackCount = trackId,
            gridCols = 3,
            gridRows = 3,
            activeWindowCols = 3,
            activeWindowRows = 2,
            maxActiveSlots = 6,
            baseWidth = 5760,
            baseHeight = 1440,
            audio = AstvCoreAudioConfig(present = false, mime = "audio/mp4a-latm", sampleRate = 48000, channels = 2),
            tiles = tiles,
            codecConfigs = emptyList(),
            gopBasePtsUs = LongArray(1),
            indexOffsets = LongArray(trackId),
            indexSizes = IntArray(trackId),
            indexFrameCounts = IntArray(trackId),
            coverOffset = 0L,
            coverSize = 0,
            baseProjection = AstvCoreHeader.BASE_PROJ_EAC_3X2,
            colorRange = AstvCoreHeader.COLOR_RANGE_FULL,
        )
    }
}
