package com.astra.player.astv

import com.astra.player.model.StereoLayout
import com.astra.player.model.VideoProjection
import com.astra.player.tiled.TiledProjectionMeshFactory
import com.astra.player.tiled.TiledTileSpec
import kotlin.math.abs
import kotlin.math.sqrt
import com.astra.player.vfs.RandomAccessMediaStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import kotlin.math.PI
import kotlin.math.cos
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

class AstvContainerAndSchedulerTest {

    private class CountingMemoryStream(private val bytes: ByteArray) : RandomAccessMediaStream {
        var readCalls: Int = 0
        override val contentLength: Long = bytes.size.toLong()
        override val supportsSeek: Boolean = true
        override val resolvedUri: String = "mem://test.astv"

        override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, length: Int): Int {
            readCalls++
            if (offset >= bytes.size) return -1
            val n = min(length, bytes.size - offset.toInt())
            System.arraycopy(bytes, offset.toInt(), buffer, dstOffset, n)
            return n
        }

        override fun close() {}
    }

    private fun buildSyntheticAstvBytes(tileCoding: String = AstvFileHeader.TILE_CODING_RGB, residualGainHi: Float = 0.65f, residualGainMid: Float = 0.24f): ByteArray {
        val metaJson = """
            {
              "schemaVersion": 1,
              "title": "Unit Test 16K ASTV",
              "tileCoding": "$tileCoding",
              "residualGainHi": $residualGainHi,
              "residualGainMid": $residualGainMid,
              "projection": "EQUIRECT_360",
              "stereoLayout": "SBS_LR",
              "sourceWidth": 32768,
              "sourceHeight": 8192,
              "fps": 60.0,
              "fpsNum": 60,
              "fpsDen": 1,
              "durationSec": 0.5,
              "gopFrames": 15,
              "gridCols": 4,
              "gridRows": 2,
              "activeWindowCols": 2,
              "activeWindowRows": 2,
              "maxActiveSlots": 4,
              "base": { "width": 4096, "height": 2048, "mime": "video/hevc" },
              "audio": { "present": true, "mime": "audio/mp4a-latm", "sampleRate": 48000, "channels": 2 },
              "tiles": [
                { "id": "r0_c0", "trackId": 2, "row": 0, "col": 0, "width": 3072, "height": 2304, "lonMinDeg": -180.0, "lonMaxDeg": -80.0, "latMinDeg": -5.0, "latMaxDeg": 90.0, "coreLonMinDeg": -180.0, "coreLonMaxDeg": -90.0, "coreLatMinDeg": 0.0, "coreLatMaxDeg": 90.0, "featherLeftDeg": 5.0, "featherRightDeg": 5.0, "featherTopDeg": 0.0, "featherBottomDeg": 5.0 },
                { "id": "r0_c1", "trackId": 3, "row": 0, "col": 1, "width": 3072, "height": 2304, "lonMinDeg": -95.0, "lonMaxDeg": 5.0, "latMinDeg": -5.0, "latMaxDeg": 90.0, "coreLonMinDeg": -90.0, "coreLonMaxDeg": 0.0, "coreLatMinDeg": 0.0, "coreLatMaxDeg": 90.0, "featherLeftDeg": 5.0, "featherRightDeg": 5.0, "featherTopDeg": 0.0, "featherBottomDeg": 5.0 },
                { "id": "r0_c2", "trackId": 4, "row": 0, "col": 2, "width": 3072, "height": 2304, "lonMinDeg": -5.0, "lonMaxDeg": 95.0, "latMinDeg": -5.0, "latMaxDeg": 90.0, "coreLonMinDeg": 0.0, "coreLonMaxDeg": 90.0, "coreLatMinDeg": 0.0, "coreLatMaxDeg": 90.0, "featherLeftDeg": 5.0, "featherRightDeg": 5.0, "featherTopDeg": 0.0, "featherBottomDeg": 5.0 },
                { "id": "r0_c3", "trackId": 5, "row": 0, "col": 3, "width": 3072, "height": 2304, "lonMinDeg": 80.0, "lonMaxDeg": 180.0, "latMinDeg": -5.0, "latMaxDeg": 90.0, "coreLonMinDeg": 90.0, "coreLonMaxDeg": 180.0, "coreLatMinDeg": 0.0, "coreLatMaxDeg": 90.0, "featherLeftDeg": 5.0, "featherRightDeg": 5.0, "featherTopDeg": 0.0, "featherBottomDeg": 5.0 },
                { "id": "r1_c0", "trackId": 6, "row": 1, "col": 0, "width": 3072, "height": 2304, "lonMinDeg": -180.0, "lonMaxDeg": 5.0, "latMinDeg": -90.0, "latMaxDeg": 5.0, "coreLonMinDeg": -180.0, "coreLonMaxDeg": 0.0, "coreLatMinDeg": -90.0, "coreLatMaxDeg": 0.0, "featherLeftDeg": 5.0, "featherRightDeg": 5.0, "featherTopDeg": 5.0, "featherBottomDeg": 0.0 },
                { "id": "r1_c1", "trackId": 7, "row": 1, "col": 1, "width": 3072, "height": 2304, "lonMinDeg": -5.0, "lonMaxDeg": 180.0, "latMinDeg": -90.0, "latMaxDeg": 5.0, "coreLonMinDeg": 0.0, "coreLonMaxDeg": 180.0, "coreLatMinDeg": -90.0, "coreLatMaxDeg": 0.0, "featherLeftDeg": 5.0, "featherRightDeg": 5.0, "featherTopDeg": 5.0, "featherBottomDeg": 0.0 }
              ]
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val cover = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22, 0xFF.toByte(), 0xD9.toByte())
        val trackCount = 8
        val gopCount = 2

        val cfgBuf = ByteBuffer.allocate(trackCount * 8).order(ByteOrder.LITTLE_ENDIAN)
        for (t in 0 until trackCount) {
            val csd = if (t == 0) byteArrayOf(0x11, 0x90.toByte()) else byteArrayOf(0, 0, 0, 1)
            cfgBuf.putInt(csd.size)
            cfgBuf.put(csd)
        }
        val cfgBytes = cfgBuf.array().copyOf(cfgBuf.position())

        val metaOff = 96L
        val coverOff = metaOff + metaJson.size
        val cfgOff = coverOff + cover.size
        val idxOff = ((cfgOff + cfgBytes.size + 7L) / 8L) * 8L
        val idxSize = gopCount * 8 + gopCount * trackCount * 16
        val payloadStart = ((idxOff + idxSize + 4095L) / 4096L) * 4096L

        val payloadBuf = ByteBuffer.allocate(64 * 1024).order(ByteOrder.LITTLE_ENDIAN)
        val indexOffsets = LongArray(gopCount * trackCount)
        val indexSizes = IntArray(gopCount * trackCount)
        val indexCounts = IntArray(gopCount * trackCount)

        for (g in 0 until gopCount) {
            val basePts = g * 250_000L
            for (t in 0 until trackCount) {
                val startPos = payloadBuf.position()
                indexOffsets[g * trackCount + t] = payloadStart + startPos
                // Write 2 frames per track per GOP
                for (fi in 0 until 2) {
                    val pts = basePts + fi * 16_667L
                    val data = byteArrayOf((g * 16 + t).toByte(), fi.toByte(), 0x5A, 0x7F)
                    payloadBuf.putLong(pts)
                    payloadBuf.putInt(data.size)
                    payloadBuf.putInt(if (fi == 0) 1 else 0)
                    payloadBuf.put(data)
                }
                indexSizes[g * trackCount + t] = payloadBuf.position() - startPos
                indexCounts[g * trackCount + t] = 2
            }
        }
        val payloadBytes = payloadBuf.array().copyOf(payloadBuf.position())

        val totalSize = (payloadStart + payloadBytes.size).toInt()
        val out = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        out.put("ASTV".toByteArray(Charsets.US_ASCII))
        out.putShort(1)
        out.putShort(3)
        out.putLong(metaOff)
        out.putInt(metaJson.size)
        out.putLong(coverOff)
        out.putInt(cover.size)
        out.putLong(cfgOff)
        out.putInt(cfgBytes.size)
        out.putLong(idxOff)
        out.putInt(idxSize)
        out.putInt(gopCount)
        out.putInt(trackCount)
        out.putLong(500_000L)
        out.putInt(15)
        out.putInt(60)
        out.putInt(1)
        out.put(ByteArray(12))

        out.position(metaOff.toInt())
        out.put(metaJson)
        out.position(coverOff.toInt())
        out.put(cover)
        out.position(cfgOff.toInt())
        out.put(cfgBytes)
        out.position(idxOff.toInt())
        for (g in 0 until gopCount) out.putLong(g * 250_000L)
        for (i in 0 until gopCount * trackCount) {
            out.putLong(indexOffsets[i])
            out.putInt(indexSizes[i])
            out.putInt(indexCounts[i])
        }
        out.position(payloadStart.toInt())
        out.put(payloadBytes)
        return out.array()
    }

    @Test
    fun parsesAstvHeaderCoverAndCoalescesAdjacentTracksIntoSingleRead() {
        val bytes = buildSyntheticAstvBytes()
        val stream = CountingMemoryStream(bytes)
        val header = AstvFileHeader.open(stream)

        assertEquals(1, header.version)
        assertEquals("Unit Test 16K ASTV", header.title)
        assertEquals(VideoProjection.EQUIRECT_360, header.projection)
        assertEquals(StereoLayout.SBS_LR, header.stereoLayout)
        assertEquals(32768, header.sourceWidth)
        assertEquals(6, header.tiles.size)
        assertTrue(header.hasAudio)
        assertTrue(header.hasCover)

        val cover = AstvFileHeader.readEmbeddedCover(stream)
        assertNotNull(cover)
        assertEquals(6, cover!!.size)

        // Reset read counter and fetch 6 interleaved tracks for GOP 1 -> MUST coalesce into 1 single read!
        stream.readCalls = 0
        val tracks = header.readCoalescedGopTracks(stream, gopIdx = 1, trackIds = listOf(0, 1, 2, 4, 5, 7))
        assertEquals(1, stream.readCalls)
        assertEquals(6, tracks.size)
        assertEquals(250_000L, tracks[4]!![0].ptsUs)
        assertTrue(tracks[4]!![0].isKeyFrame)
        assertArrayEquals(byteArrayOf((1 * 16 + 4).toByte(), 0, 0x5A, 0x7F), tracks[4]!![0].data)
    }

    @Test
    fun schedulerHandles360WrapAroundAndStickySlotsOnAdaptiveGrid() {
        val header = AstvFileHeader.open(CountingMemoryStream(buildSyntheticAstvBytes()))
        // Looking at +178° (right across the +-180° seam) should pick BOTH r0_c3 (+90..+180) and r0_c0 (-180..-90)!
        val plan = AstvTileScheduler.selectActiveTiles(
            header = header,
            gazeYawDeg = 178f,
            gazePitchDeg = 35f,
        )
        val ids = plan.slotTileIds.filterNotNull().toSet()
        assertTrue("Expected r0_c3 near +178°, got $ids", "r0_c3" in ids)
        assertTrue("Expected wrapped neighbor r0_c0 near -180°, got $ids", "r0_c0" in ids)

        // Small gaze shift inside hysteresis should keep 0 changed slots
        val plan2 = AstvTileScheduler.selectActiveTiles(
            header = header,
            gazeYawDeg = 175f,
            gazePitchDeg = 32f,
            previousSlotTileIds = plan.slotTileIds,
        )
        assertTrue("Expected sticky slots unchanged, changed=${plan2.changedSlots}", plan2.changedSlots.isEmpty())

        // 6-slot directional pre-warm mode should fill all 6 tiles with 0 duplicates and preserve sticky primary slots
        val plan6 = AstvTileScheduler.selectActiveTiles(
            header = header,
            gazeYawDeg = 175f,
            gazePitchDeg = 32f,
            yawVelDegPerSec = -80f,
            previousSlotTileIds = plan.slotTileIds + listOf(null, null),
            slotCountOverride = 6,
        )
        assertEquals(6, plan6.slotTileIds.filterNotNull().toSet().size)
        for (i in 0 until 4) {
            assertEquals(plan.slotTileIds[i], plan6.slotTileIds[i])
        }
    }

    @Test
    fun laplacianYuvV3FlagsAndBt709OesRoundtripHoldWithZeroClipping() {
        val v3Bytes = buildSyntheticAstvBytes(
            tileCoding = AstvFileHeader.TILE_CODING_LAPLACIAN_YUV_V3,
            residualGainHi = 0.54f,
            residualGainMid = 0.22f,
        )
        val v3Header = AstvFileHeader.open(CountingMemoryStream(v3Bytes))
        assertTrue(v3Header.isLaplacianResidual)
        assertTrue(v3Header.isLaplacianAbsoluteLuma)
        assertFalse(v3Header.isLaplacianSqrtCompanded)
        assertEquals(0.54f, v3Header.residualGainHi, 1e-5f)
        assertEquals(0.22f, v3Header.residualGainMid, 1e-5f)

        val v2Header = AstvFileHeader.open(
            CountingMemoryStream(buildSyntheticAstvBytes(AstvFileHeader.TILE_CODING_LAPLACIAN_YUV_V2)),
        )
        assertTrue(v2Header.isLaplacianResidual)
        assertTrue(v2Header.isLaplacianSqrtCompanded)
        assertFalse(v2Header.isLaplacianAbsoluteLuma)

        // Verify v3 encoding [0..1]^3 -> BT.709 OES 8-bit -> YCbCr709 decode has 0% RGB clipping and < 0.008 error
        val rng = java.util.Random(42L)
        var maxErrHi = 0.0
        var maxErrMidL = 0.0
        var maxErrMidR = 0.0
        for (i in 0 until 2000) {
            val y32 = rng.nextDouble()
            val y16L = rng.nextDouble()
            val y16R = rng.nextDouble()
            val yNorm = 0.5 + (y32 - 0.5) * 0.54
            val cbNorm = (y16L - 0.5) * 0.22
            val crNorm = (y16R - 0.5) * 0.22

            // Forward BT.709 OES conversion
            val rFloat = yNorm + 1.5748 * crNorm
            val gFloat = yNorm - 0.187324 * cbNorm - 0.468124 * crNorm
            val bFloat = yNorm + 1.8556 * cbNorm
            assertTrue("R out of [0,1]: $rFloat", rFloat > 0.01 && rFloat < 0.99)
            assertTrue("G out of [0,1]: $gFloat", gFloat > 0.01 && gFloat < 0.99)
            assertTrue("B out of [0,1]: $bFloat", bFloat > 0.01 && bFloat < 0.99)

            // 8-bit OES quantization
            val r8 = kotlin.math.round(rFloat * 255.0) / 255.0
            val g8 = kotlin.math.round(gFloat * 255.0) / 255.0
            val b8 = kotlin.math.round(bFloat * 255.0) / 255.0

            // Exact LAPLACIAN_RECONSTRUCT_FS rgbToYCbCr709 + v3 decode
            val ys = 0.212600 * r8 + 0.715200 * g8 + 0.072200 * b8
            val cbs = -0.114572 * r8 - 0.385428 * g8 + 0.500000 * b8
            val crs = 0.500000 * r8 - 0.454153 * g8 - 0.045847 * b8
            val decHi = ((ys - 0.5) / 0.54 + 0.5).coerceIn(0.0, 1.0)
            val decMidL = (cbs / 0.22 + 0.5).coerceIn(0.0, 1.0)
            val decMidR = (crs / 0.22 + 0.5).coerceIn(0.0, 1.0)

            maxErrHi = kotlin.math.max(maxErrHi, kotlin.math.abs(decHi - y32))
            maxErrMidL = kotlin.math.max(maxErrMidL, kotlin.math.abs(decMidL - y16L))
            maxErrMidR = kotlin.math.max(maxErrMidR, kotlin.math.abs(decMidR - y16R))
        }
        assertTrue("Hi luma roundtrip error too high: $maxErrHi", maxErrHi < 0.008)
        assertTrue("Mid-L roundtrip error too high: $maxErrMidL", maxErrMidL < 0.012)
        assertTrue("Mid-R roundtrip error too high: $maxErrMidR", maxErrMidR < 0.012)
    }

    @Test
    fun schedulerSuppressesMicroSaccadeJitterNearBoundaryWhileAllowingLargeTurns() {
        val header = AstvFileHeader.open(CountingMemoryStream(buildSyntheticAstvBytes()))
        val initial = AstvTileScheduler.selectActiveTiles(
            header = header,
            gazeYawDeg = 0f,
            gazePitchDeg = 0f,
        )
        // Micro-saccades up to +-40 deg/s and small angular drift near tile boundary should keep slots 100% locked
        val jitterYaws = floatArrayOf(-3.5f, 3.8f, -2.1f, 4.0f, -4.0f)
        val jitterVels = floatArrayOf(-40f, 38f, -35f, 40f, -25f)
        for (k in jitterYaws.indices) {
            val step = AstvTileScheduler.selectActiveTiles(
                header = header,
                gazeYawDeg = jitterYaws[k],
                gazePitchDeg = if (k % 2 == 0) 2.5f else -2.5f,
                yawVelDegPerSec = jitterVels[k],
                pitchVelDegPerSec = if (k % 2 == 0) 30f else -30f,
                previousSlotTileIds = initial.slotTileIds,
            )
            assertTrue(
                "Expected zero ping-pong swaps under +-40 deg/s jitter, changed=${step.changedSlots}",
                step.changedSlots.isEmpty(),
            )
        }

        // Large turn to opposite hemisphere (+135 deg, +30 deg) must still switch immediately
        val largeTurn = AstvTileScheduler.selectActiveTiles(
            header = header,
            gazeYawDeg = 135f,
            gazePitchDeg = 30f,
            previousSlotTileIds = initial.slotTileIds,
        )
        assertTrue("Expected slots to switch on large turn", largeTurn.changedSlots.isNotEmpty())
        assertTrue("Expected r0_c3 in active set at +135 deg", "r0_c3" in largeTurn.slotTileIds)
    }

    private fun buildSyntheticEac54AstvBytes(): ByteArray {
        val tilesJson = ArrayList<String>(54)
        var trackId = 2
        val coreStep = 30.0
        val pad = 1.875
        for (face in 0 until 6) {
            for (r in 0 until 3) {
                val b0 = -45.0 + r * coreStep
                val b1 = b0 + coreStep
                for (c in 0 until 3) {
                    val a0 = -45.0 + c * coreStep
                    val a1 = a0 + coreStep
                    val cAlpha = 0.5 * (a0 + a1)
                    tilesJson += """
                        {
                          "id": "f${face}_r${r}_c${c}",
                          "trackId": $trackId,
                          "cubeFace": $face,
                          "row": $r,
                          "col": $c,
                          "width": 3072,
                          "height": 1536,
                          "lonMinDeg": ${a0 - pad},
                          "lonMaxDeg": ${a1 + pad},
                          "latMinDeg": ${b0 - pad},
                          "latMaxDeg": ${b1 + pad},
                          "coreLonMinDeg": $a0,
                          "coreLonMaxDeg": $a1,
                          "coreLatMinDeg": $b0,
                          "coreLatMaxDeg": $b1,
                          "midLonMinDeg": ${cAlpha - (coreStep + pad)},
                          "midLonMaxDeg": ${cAlpha + (coreStep + pad)},
                          "midLatMinDeg": ${b0 - pad},
                          "midLatMaxDeg": ${b1 + pad},
                          "featherLeftDeg": $pad,
                          "featherRightDeg": $pad,
                          "featherTopDeg": $pad,
                          "featherBottomDeg": $pad
                        }
                    """.trimIndent()
                    trackId++
                }
            }
        }
        val metaJson = """
            {
              "schemaVersion": 1,
              "title": "Unit Test 32K EAC 6-Slot ASTV",
              "tileCoding": "laplacian_yuv_v3",
              "residualGainHi": 0.54,
              "residualGainMid": 0.22,
              "projection": "EAC_360",
              "stereoLayout": "SBS_LR",
              "sourceWidth": 32768,
              "sourceHeight": 8192,
              "fps": 60.0,
              "fpsNum": 60,
              "fpsDen": 1,
              "durationSec": 0.5,
              "gopFrames": 8,
              "gridCols": 3,
              "gridRows": 3,
              "activeWindowCols": 3,
              "activeWindowRows": 2,
              "maxActiveSlots": 6,
              "base": { "width": 5760, "height": 1440, "mime": "video/hevc" },
              "audio": { "present": false },
              "tiles": [${tilesJson.joinToString(",")}]
            }
        """.trimIndent()

        val metaBytes = metaJson.toByteArray(Charsets.UTF_8)
        val totalTracks = 2 + 54
        val headerSize = 96
        val codecCfgOffset = headerSize
        val codecCfgBytes = ByteBuffer.allocate(totalTracks * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            repeat(totalTracks) { putInt(0) }
        }.array()
        val gopIndexOffset = codecCfgOffset + codecCfgBytes.size
        val gopIndexBytes = ByteBuffer.allocate(8 + totalTracks * 16).order(ByteOrder.LITTLE_ENDIAN).apply {
            putLong(0L)
            repeat(totalTracks) {
                putLong(0L)
                putInt(0)
                putInt(0)
            }
        }.array()
        val metaOffset = gopIndexOffset + gopIndexBytes.size
        val out = ByteBuffer.allocate(metaOffset + metaBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        out.put(byteArrayOf('A'.code.toByte(), 'S'.code.toByte(), 'T'.code.toByte(), 'V'.code.toByte()))
        out.putShort(1)
        out.putShort(0)
        out.putLong(metaOffset.toLong())
        out.putInt(metaBytes.size)
        out.putLong(0L)
        out.putInt(0)
        out.putLong(codecCfgOffset.toLong())
        out.putInt(codecCfgBytes.size)
        out.putLong(gopIndexOffset.toLong())
        out.putInt(gopIndexBytes.size)
        out.putInt(1)
        out.putInt(totalTracks)
        out.putLong(500_000L)
        out.putInt(8)
        out.putInt(60)
        out.putInt(1)
        out.put(ByteArray(12))
        out.put(codecCfgBytes)
        out.put(gopIndexBytes)
        out.put(metaBytes)
        return out.array()
    }

    @Test
    fun eacCubeFaceBasesAreOrthonormalAndSharedEdgesMatch() {
        for (face in 0 until 6) {
            val b = TiledProjectionMeshFactory.eacFaceBasis(face)
            val lenU = sqrt(b.u.x * b.u.x + b.u.y * b.u.y + b.u.z * b.u.z)
            val lenV = sqrt(b.v.x * b.v.x + b.v.y * b.v.y + b.v.z * b.v.z)
            val lenN = sqrt(b.n.x * b.n.x + b.n.y * b.n.y + b.n.z * b.n.z)
            assertEquals(1f, lenU, 1e-5f)
            assertEquals(1f, lenV, 1e-5f)
            assertEquals(1f, lenN, 1e-5f)
            assertEquals(0f, b.u.x * b.v.x + b.u.y * b.v.y + b.u.z * b.v.z, 1e-5f)
            assertEquals(0f, b.u.x * b.n.x + b.u.y * b.n.y + b.u.z * b.n.z, 1e-5f)
            assertEquals(0f, b.v.x * b.n.x + b.v.y * b.n.y + b.v.z * b.n.z, 1e-5f)
            // Verify u x v == -n for inward triangle winding consistency
            val cx = b.u.y * b.v.z - b.u.z * b.v.y
            val cy = b.u.z * b.v.x - b.u.x * b.v.z
            val cz = b.u.x * b.v.y - b.u.y * b.v.x
            assertEquals(-b.n.x, cx, 1e-5f)
            assertEquals(-b.n.y, cy, 1e-5f)
            assertEquals(-b.n.z, cz, 1e-5f)
        }

        // Verify exact geometric seam continuity across Front/Right, Front/Top, Front/Bottom edges
        val dFrontRight = TiledProjectionMeshFactory.eacDirection(0, 45f, 15f)
        val dRightLeft = TiledProjectionMeshFactory.eacDirection(1, -45f, 15f)
        assertEquals(dFrontRight.x, dRightLeft.x, 1e-5f)
        assertEquals(dFrontRight.y, dRightLeft.y, 1e-5f)
        assertEquals(dFrontRight.z, dRightLeft.z, 1e-5f)

        val dFrontTop = TiledProjectionMeshFactory.eacDirection(0, -10f, 45f)
        val dTopBottom = TiledProjectionMeshFactory.eacDirection(4, -10f, -45f)
        assertEquals(dFrontTop.x, dTopBottom.x, 1e-5f)
        assertEquals(dFrontTop.y, dTopBottom.y, 1e-5f)
        assertEquals(dFrontTop.z, dTopBottom.z, 1e-5f)

        val dFrontBottom = TiledProjectionMeshFactory.eacDirection(0, 20f, -45f)
        val dBottomTop = TiledProjectionMeshFactory.eacDirection(5, 20f, 45f)
        assertEquals(dFrontBottom.x, dBottomTop.x, 1e-5f)
        assertEquals(dFrontBottom.y, dBottomTop.y, 1e-5f)
        assertEquals(dFrontBottom.z, dBottomTop.z, 1e-5f)
    }

    @Test
    fun eac12LayerRadiiPreventInterpenetration() {
        val header = AstvFileHeader.open(CountingMemoryStream(buildSyntheticEac54AstvBytes()))
        assertTrue(header.isEac)
        assertEquals(6, header.maxActiveSlots)
        assertEquals(54, header.tiles.size)

        val foveaRadii = HashSet<Int>()
        val midRadii = HashSet<Int>()
        for (info in header.tiles) {
            val fR = TiledProjectionMeshFactory.tileRadiusFor(info.spec)
            val mR = TiledProjectionMeshFactory.midTileRadiusFor(info.spec)
            foveaRadii += kotlin.math.round(fR * 1000f).toInt()
            midRadii += kotlin.math.round(mR * 1000f).toInt()
            assertTrue("Fovea $fR must stay inside all Mid-Ring layers", fR < 17.850f)
            assertTrue("Mid-Ring $mR must stay inside Base dome sagitta", mR < 17.980f)
            val midSpec = info.toMidRingSpec()
            assertEquals(info.spec.featherTopDeg, midSpec.featherTopDeg, 1e-4f)
            assertEquals(info.spec.featherBottomDeg, midSpec.featherBottomDeg, 1e-4f)
        }
        assertEquals("Expected 12 distinct Fovea layer radii", 12, foveaRadii.size)
        assertEquals("Expected 18 distinct Mid-Ring layer radii", 18, midRadii.size)

        // Adjacent same-face tiles and crossing cube-edge neighbors must never share exact radius
        fun radiusMm(id: String) = kotlin.math.round(TiledProjectionMeshFactory.tileRadiusFor(header.tileById.getValue(id).spec) * 1000f).toInt()
        fun midRadiusMm(id: String) = kotlin.math.round(TiledProjectionMeshFactory.midTileRadiusFor(header.tileById.getValue(id).spec) * 1000f).toInt()
        assertTrue(radiusMm("f0_r1_c1") != radiusMm("f0_r1_c2"))
        assertTrue(radiusMm("f0_r1_c2") != radiusMm("f1_r1_c0"))
        assertTrue(radiusMm("f0_r2_c1") != radiusMm("f4_r0_c1"))
        // Col=0 and col=2 Mid-Rings overlap by 7.5 deg across the row center and MUST use distinct radii!
        assertTrue(midRadiusMm("f0_r1_c0") != midRadiusMm("f0_r1_c2"))
        assertTrue(midRadiusMm("f0_r1_c0") != midRadiusMm("f0_r1_c1"))
        assertTrue(midRadiusMm("f0_r1_c1") != midRadiusMm("f0_r1_c2"))
    }

    @Test
    fun eac54TileSchedulerSelects6SlotsAcrossEquatorPolesAndCubeCorners() {
        val header = AstvFileHeader.open(CountingMemoryStream(buildSyntheticEac54AstvBytes()))
        val gazeCases = listOf(
            Triple(0f, 0f, "f0_r1_c1"),
            Triple(90f, 0f, "f1_r1_c1"),
            Triple(17f, 90f, "f4_r1_c1"),
            Triple(-80f, -90f, "f5_r1_c1"),
        )
        for ((yaw, pitch, expectedCenterId) in gazeCases) {
            val res = AstvTileScheduler.selectActiveTiles(
                header = header,
                gazeYawDeg = yaw,
                gazePitchDeg = pitch,
                slotCountOverride = 6,
            )
            assertEquals(6, res.slotTileIds.size)
            assertEquals(6, res.slotTileIds.filterNotNull().toSet().size)
            assertTrue(
                "Expected $expectedCenterId in active 6 slots at ($yaw, $pitch), got ${res.slotTileIds}",
                expectedCenterId in res.slotTileIds,
            )
        }

        // Cube corner (yaw=45, pitch=35.264) sits at the junction of Front(0), Right(1), Top(4)
        val corner = AstvTileScheduler.selectActiveTiles(
            header = header,
            gazeYawDeg = 45f,
            gazePitchDeg = 35.264f,
            slotCountOverride = 6,
        )
        val cornerIds = corner.slotTileIds.filterNotNull().toSet()
        assertEquals(6, cornerIds.size)
        assertTrue("Expected Front top-right corner tile", "f0_r2_c2" in cornerIds)
        assertTrue("Expected Right top-left corner tile", "f1_r2_c0" in cornerIds)
        assertTrue("Expected Top bottom-right corner tile", "f4_r0_c2" in cornerIds)
    }

    @Test
    fun eacPatchGeometryHasInwardNormalsAndValidAlpha() {
        val spec = TiledTileSpec(
            id = "f4_r1_c1", row = 1, col = 1, file = "tile.mp4", width = 3072, height = 1536,
            lonMinDeg = -16.875f, lonMaxDeg = 16.875f, latMinDeg = -16.875f, latMaxDeg = 16.875f,
            coreLonMinDeg = -15f, coreLonMaxDeg = 15f, coreLatMinDeg = -15f, coreLatMaxDeg = 15f,
            featherLeftDeg = 1.875f, featherRightDeg = 1.875f, featherTopDeg = 1.875f, featherBottomDeg = 1.875f,
            cubeFace = 4,
        )
        val geom = TiledProjectionMeshFactory.buildTilePatchGeometry(
            tile = spec,
            radius = TiledProjectionMeshFactory.tileRadiusFor(spec),
            featherEnabled = true,
            lonSegments = 8,
            latSegments = 8,
        )
        assertEquals(81, geom.positions.size)
        assertEquals(8 * 8 * 6, geom.indices.size)
        // Center vertex points straight up (+Y) with inward normal (0, -1, 0) and alpha = 1
        val midPos = geom.positions[40]
        val midNorm = geom.normals[40]
        assertEquals(0f, abs(midPos.x), 1e-4f)
        assertEquals(TiledProjectionMeshFactory.tileRadiusFor(spec), midPos.y, 1e-4f)
        assertEquals(0f, abs(midPos.z), 1e-4f)
        assertEquals(-1f, midNorm.y, 1e-5f)
        assertEquals(1f, geom.colors[40].alpha, 1e-5f)
        assertEquals(0f, geom.colors[0].alpha, 1e-5f)
    }

    @Test
    fun eac6SlotSchedulerSuppressesMicroSaccadeChatter() {
        val header = AstvFileHeader.open(CountingMemoryStream(buildSyntheticEac54AstvBytes()))
        val initial = AstvTileScheduler.selectActiveTiles(
            header = header,
            gazeYawDeg = -56f,
            gazePitchDeg = 3f,
            slotCountOverride = 6,
        )
        val jitterYaws = floatArrayOf(-57.5f, -54.2f, -58.0f, -55.1f, -57.1f)
        val jitterPitches = floatArrayOf(1.2f, 4.7f, 2.0f, 3.8f, 3.0f)
        val jitterVels = floatArrayOf(-45f, 42f, -38f, 44f, -30f)
        for (k in jitterYaws.indices) {
            val step = AstvTileScheduler.selectActiveTiles(
                header = header,
                gazeYawDeg = jitterYaws[k],
                gazePitchDeg = jitterPitches[k],
                yawVelDegPerSec = jitterVels[k],
                pitchVelDegPerSec = if (k % 2 == 0) 25f else -25f,
                previousSlotTileIds = initial.slotTileIds,
                slotCountOverride = 6,
            )
            assertTrue(
                "Expected zero 6-slot prewarm chatter under +-45 deg/s micro-saccades, changed=${step.changedSlots}",
                step.changedSlots.isEmpty(),
            )
        }

        val largeTurn = AstvTileScheduler.selectActiveTiles(
            header = header,
            gazeYawDeg = 120f,
            gazePitchDeg = 10f,
            yawVelDegPerSec = 140f,
            previousSlotTileIds = initial.slotTileIds,
            slotCountOverride = 6,
        )
        assertTrue("Expected slots to switch immediately on large turn", largeTurn.changedSlots.isNotEmpty())
        assertTrue("Expected Right/Back tiles on 120 deg turn, got ${largeTurn.slotTileIds}", largeTurn.slotTileIds.any { it?.startsWith("f1_") == true || it?.startsWith("f2_") == true })
    }

    @Test
    fun eac6SlotPrewarmFollowsSmoothHmdVelocityWithoutEyeChatter() {
        val header = AstvFileHeader.open(CountingMemoryStream(buildSyntheticEac54AstvBytes()))
        val steady = AstvTileScheduler.selectActiveTiles(
            header = header,
            gazeYawDeg = 0f,
            gazePitchDeg = 0f,
            slotCountOverride = 6,
            hasHmd = true,
            hmdYawDeg = 0f,
            hmdPitchDeg = 0f,
            hmdYawVelDegPerSec = 0f,
            hmdPitchVelDegPerSec = 0f,
        )
        // Stationary HMD + +-45 deg/s eye micro-saccade must trigger zero swaps
        val eyeJitter = AstvTileScheduler.selectActiveTiles(
            header = header,
            gazeYawDeg = 2.5f,
            gazePitchDeg = -1.5f,
            yawVelDegPerSec = 45f,
            pitchVelDegPerSec = -40f,
            previousSlotTileIds = steady.slotTileIds,
            slotCountOverride = 6,
            hasHmd = true,
            hmdYawDeg = 0f,
            hmdPitchDeg = 0f,
            hmdYawVelDegPerSec = 2f,
            hmdPitchVelDegPerSec = -1f,
        )
        assertTrue("Stationary HMD should prevent eye micro-saccade prewarm swaps", eyeJitter.changedSlots.isEmpty())

        // Smooth rightward HMD turn (90 deg/s -> 22.5 deg lookahead) at yaw=+25 must prewarm Right cube face tiles (predYaw=+47.5)
        val hmdTurn = AstvTileScheduler.selectActiveTiles(
            header = header,
            gazeYawDeg = 25f,
            gazePitchDeg = 0f,
            yawVelDegPerSec = 90f,
            previousSlotTileIds = steady.slotTileIds,
            slotCountOverride = 6,
            hasHmd = true,
            hmdYawDeg = 25f,
            hmdPitchDeg = 0f,
            hmdYawVelDegPerSec = 90f,
            hmdPitchVelDegPerSec = 0f,
        )
        assertTrue(
            "Expected HMD turn prewarm to bring Right-face tile f1_* into active 6 slots, got ${hmdTurn.slotTileIds}",
            hmdTurn.slotTileIds.any { it?.startsWith("f1_") == true },
        )
    }

    @Test
    fun audioHeadClockStep_handlesSyncResetAsyncResetAndAccumulatingHal() {
        // 1. Synchronous HAL reset on flush (flushedHead = 0 -> 960)
        val syncStep = AstvNativeEngine.stepAudioPlaybackHead(
            head = 960L,
            lastHead = 0L,
            headOrigin = 0L,
        )
        assertEquals(0L, syncStep.headOrigin)
        assertEquals(960L, syncStep.lastHead)
        assertEquals(960L, syncStep.playedFrames)
        assertTrue(syncStep.advanced)

        // 2. Asynchronous HAL reset on resume (flushedHead = 240_000 -> drops to 0 -> advances to 960)
        val asyncZero = AstvNativeEngine.stepAudioPlaybackHead(
            head = 0L,
            lastHead = 240_000L,
            headOrigin = 240_000L,
        )
        assertEquals(0L, asyncZero.headOrigin)
        assertEquals(0L, asyncZero.lastHead)
        assertEquals(0L, asyncZero.playedFrames)
        assertFalse(asyncZero.advanced)

        val asyncNext = AstvNativeEngine.stepAudioPlaybackHead(
            head = 960L,
            lastHead = asyncZero.lastHead,
            headOrigin = asyncZero.headOrigin,
        )
        assertEquals(0L, asyncNext.headOrigin)
        assertEquals(960L, asyncNext.lastHead)
        assertEquals(960L, asyncNext.playedFrames)
        assertTrue(asyncNext.advanced)

        // 3. HAL keeps accumulating across pause/flush (flushedHead = 240_000 -> 240_960)
        val accumStep = AstvNativeEngine.stepAudioPlaybackHead(
            head = 240_960L,
            lastHead = 240_000L,
            headOrigin = 240_000L,
        )
        assertEquals(240_000L, accumStep.headOrigin)
        assertEquals(240_960L, accumStep.lastHead)
        assertEquals(960L, accumStep.playedFrames)
        assertTrue(accumStep.advanced)
    }

    @Test
    fun conservativeRadialCull_neverCullsFrontOrAdjacentAndCullsOppositeFace() {
        val degToRad = (PI / 180.0).toFloat()
        val eyeOuterCos = cos(34.0 * PI / 180.0).toFloat()
        val midOuterCos = cos(56.0 * PI / 180.0).toFloat()
        // Front face center tile f0_r1_c1 [-16.875..16.875] looking straight ahead (0,0,-1) -> MUST NOT cull
        assertFalse(
            AstvEglFeatherPipeline.isTileOutsideRadialCone(
                cubeFace = 0,
                lonMinRad = -16.875f * degToRad,
                lonSpanRad = 33.75f * degToRad,
                latMinRad = -16.875f * degToRad,
                latSpanRad = 33.75f * degToRad,
                refDirX = 0f,
                refDirY = 0f,
                refDirZ = -1f,
                outerCos = eyeOuterCos,
            ),
        )
        // Front face left edge tile f0_r1_c0 [-46.875..-13.125] -> intersects 34 deg cone (min=13.125 deg), MUST NOT cull
        assertFalse(
            AstvEglFeatherPipeline.isTileOutsideRadialCone(
                cubeFace = 0,
                lonMinRad = -46.875f * degToRad,
                lonSpanRad = 33.75f * degToRad,
                latMinRad = -16.875f * degToRad,
                latSpanRad = 33.75f * degToRad,
                refDirX = 0f,
                refDirY = 0f,
                refDirZ = -1f,
                outerCos = eyeOuterCos,
            ),
        )
        // Right face edge tile f1_r1_c0 [-46.875..-13.125] (nearest=43.125 deg) overlaps 56 deg Mid-Ring -> MUST NOT cull
        assertFalse(
            AstvEglFeatherPipeline.isTileOutsideRadialCone(
                cubeFace = 1,
                lonMinRad = -46.875f * degToRad,
                lonSpanRad = 33.75f * degToRad,
                latMinRad = -16.875f * degToRad,
                latSpanRad = 33.75f * degToRad,
                refDirX = 0f,
                refDirY = 0f,
                refDirZ = -1f,
                outerCos = midOuterCos,
            ),
        )
        // Right face edge tile f1_r1_c0 [-46.875..-13.125] (nearest=43.125 deg) lies strictly outside 34 deg Fovea cone (+3.5 deg margin) -> MUST cull Pass 0
        assertTrue(
            AstvEglFeatherPipeline.isTileOutsideRadialCone(
                cubeFace = 1,
                lonMinRad = -46.875f * degToRad,
                lonSpanRad = 33.75f * degToRad,
                latMinRad = -16.875f * degToRad,
                latSpanRad = 33.75f * degToRad,
                refDirX = 0f,
                refDirY = 0f,
                refDirZ = -1f,
                outerCos = eyeOuterCos,
            ),
        )
        // Back face center tile f2_r1_c1 looking straight ahead (0,0,-1) -> completely behind viewer, MUST cull
        assertTrue(
            AstvEglFeatherPipeline.isTileOutsideRadialCone(
                cubeFace = 2,
                lonMinRad = -16.875f * degToRad,
                lonSpanRad = 33.75f * degToRad,
                latMinRad = -16.875f * degToRad,
                latSpanRad = 33.75f * degToRad,
                refDirX = 0f,
                refDirY = 0f,
                refDirZ = -1f,
                outerCos = eyeOuterCos,
            ),
        )
        // ERP back tile lon=[146.25..180] looking straight ahead (0,0,-1) -> MUST cull
        assertTrue(
            AstvEglFeatherPipeline.isTileOutsideRadialCone(
                cubeFace = -1,
                lonMinRad = 146.25f * degToRad,
                lonSpanRad = 33.75f * degToRad,
                latMinRad = -15f * degToRad,
                latSpanRad = 30f * degToRad,
                refDirX = 0f,
                refDirY = 0f,
                refDirZ = -1f,
                outerCos = eyeOuterCos,
            ),
        )
    }

    @Test
    fun radialConeScissorBounds_coversCenterCropsCornerEdgeAndSkipsOutside() {
        val degToRad = (PI / 180.0).toFloat()
        val eyeOuterCos = cos(34.0 * PI / 180.0).toFloat()

        // 1. Center tile f0_r1_c1 [-16.875..16.875]^2 covers center of cone -> near full [0,1]^2
        val center = AstvEglFeatherPipeline.computeRadialConeUvBounds(
            cubeFace = 0,
            lonMinRad = -16.875f * degToRad,
            lonSpanRad = 33.75f * degToRad,
            latMinRad = -16.875f * degToRad,
            latSpanRad = 33.75f * degToRad,
            refDirX = 0f,
            refDirY = 0f,
            refDirZ = -1f,
            outerCos = eyeOuterCos,
        )
        assertNotNull(center)
        assertEquals(0f, center!![0], 1e-4f)
        assertEquals(1f, center[1], 1e-4f)
        assertEquals(0f, center[2], 1e-4f)
        assertEquals(1f, center[3], 1e-4f)

        // 2. Corner tile f0_r0_c0 [-46.875..-13.125]^2 while looking straight ahead -> strict top-right sub-rect (< 0.75 area)
        val corner = AstvEglFeatherPipeline.computeRadialConeUvBounds(
            cubeFace = 0,
            lonMinRad = -46.875f * degToRad,
            lonSpanRad = 33.75f * degToRad,
            latMinRad = -46.875f * degToRad,
            latSpanRad = 33.75f * degToRad,
            refDirX = 0f,
            refDirY = 0f,
            refDirZ = -1f,
            outerCos = eyeOuterCos,
        )
        assertNotNull(corner)
        val area = (corner!![1] - corner[0]) * (corner[3] - corner[2])
        assertTrue("Expected corner scissor area < 0.75, was $area", area < 0.75f)
        assertEquals(1f, corner[1], 1e-4f)
        assertEquals(1f, corner[3], 1e-4f)

        // 3. Opposite face tile f2_r1_c1 -> completely outside cone -> null
        val outside = AstvEglFeatherPipeline.computeRadialConeUvBounds(
            cubeFace = 2,
            lonMinRad = -16.875f * degToRad,
            lonSpanRad = 33.75f * degToRad,
            latMinRad = -16.875f * degToRad,
            latSpanRad = 33.75f * degToRad,
            refDirX = 0f,
            refDirY = 0f,
            refDirZ = -1f,
            outerCos = eyeOuterCos,
        )
        assertTrue(outside == null)
    }

    @Test
    fun midRingRedundancy_cullsMiddleColumnCoveredByNeighborsAndKeepsOuterColumns() {
        val degToRad = (PI / 180.0).toFloat()
        val latMin = -16.875f * degToRad
        val latSpan = 33.75f * degToRad
        val midLonSpan = 67.5f * degToRad
        val c0 = floatArrayOf(0f, -67.5f * degToRad, midLonSpan, latMin, latSpan)
        val c1 = floatArrayOf(0f, -33.75f * degToRad, midLonSpan, latMin, latSpan)
        val c2 = floatArrayOf(0f, 0.0f * degToRad, midLonSpan, latMin, latSpan)

        // c1 covered by c0 + c2 on same face & row -> redundant
        assertTrue(
            AstvEglFeatherPipeline.isMidRingCoveredBySameFaceNeighbors(
                cubeFace = 0,
                midLonMinRad = c1[1],
                midLonSpanRad = c1[2],
                midLatMinRad = latMin,
                midLatSpanRad = latSpan,
                otherBounds = listOf(c0, c2),
            ),
        )
        // Outer c0 / c2 not covered -> keep
        assertFalse(
            AstvEglFeatherPipeline.isMidRingCoveredBySameFaceNeighbors(
                cubeFace = 0,
                midLonMinRad = c0[1],
                midLonSpanRad = c0[2],
                midLatMinRad = latMin,
                midLatSpanRad = latSpan,
                otherBounds = listOf(c1, c2),
            ),
        )
        assertFalse(
            AstvEglFeatherPipeline.isMidRingCoveredBySameFaceNeighbors(
                cubeFace = 0,
                midLonMinRad = c2[1],
                midLonSpanRad = c2[2],
                midLatMinRad = latMin,
                midLatSpanRad = latSpan,
                otherBounds = listOf(c0, c1),
            ),
        )
        // Missing c2 -> c1 right half not covered -> keep
        assertFalse(
            AstvEglFeatherPipeline.isMidRingCoveredBySameFaceNeighbors(
                cubeFace = 0,
                midLonMinRad = c1[1],
                midLonSpanRad = c1[2],
                midLatMinRad = latMin,
                midLatSpanRad = latSpan,
                otherBounds = listOf(c0),
            ),
        )
        // Different face neighbors -> keep
        val c2OtherFace = floatArrayOf(1f, 0.0f * degToRad, midLonSpan, latMin, latSpan)
        assertFalse(
            AstvEglFeatherPipeline.isMidRingCoveredBySameFaceNeighbors(
                cubeFace = 0,
                midLonMinRad = c1[1],
                midLonSpanRad = c1[2],
                midLatMinRad = latMin,
                midLatSpanRad = latSpan,
                otherBounds = listOf(c0, c2OtherFace),
            ),
        )
    }

    @Test
    fun pumpThrottle_neverStarvesLaggingTracksOnLoopModuloWrap() {
        val gopCount = 150
        // 3 GOPs ahead -> MUST throttle
        assertTrue(AstvNativeEngine.shouldThrottleFeedGop(feedGopIdx = 13, activeGopIdx = 10, gopCount = gopCount, shouldLoop = true))
        // 2 GOPs ahead -> MUST NOT throttle
        assertFalse(AstvNativeEngine.shouldThrottleFeedGop(feedGopIdx = 12, activeGopIdx = 10, gopCount = gopCount, shouldLoop = true))
        // Lagging 2 GOPs behind (previous bug: aheadGops = 148 triggered throttle!) -> MUST NOT throttle
        assertFalse(AstvNativeEngine.shouldThrottleFeedGop(feedGopIdx = 0, activeGopIdx = 2, gopCount = gopCount, shouldLoop = true))
        assertFalse(AstvNativeEngine.shouldThrottleFeedGop(feedGopIdx = 149, activeGopIdx = 1, gopCount = gopCount, shouldLoop = true))
        // Non-loop lagging -> MUST NOT throttle; 3 ahead -> throttle
        assertFalse(AstvNativeEngine.shouldThrottleFeedGop(feedGopIdx = 5, activeGopIdx = 10, gopCount = gopCount, shouldLoop = false))
        assertTrue(AstvNativeEngine.shouldThrottleFeedGop(feedGopIdx = 13, activeGopIdx = 10, gopCount = gopCount, shouldLoop = false))
    }

    @Test
    fun vsyncGuard_defersOnlyNearVsyncEdgeAndNeverBlocksMidPeriod() {
        val period = 11_111_111L
        val lastVsync = 1_000_000_000L

        // Mid-period (phase = 5.0 ms): safe commit zone -> 0 wait
        assertEquals(
            0L,
            AstvEglFeatherPipeline.computeVsyncGuardWaitNs(
                nowNs = lastVsync + 5_000_000L,
                lastVsyncNs = lastVsync,
                periodNs = period,
            ),
        )
        // Right before VSYNC edge (phase = 10.6 ms -> 0.51 ms before VSYNC): wait remainder + 0.6 ms post-guard (~1.11 ms)
        val beforeWait = AstvEglFeatherPipeline.computeVsyncGuardWaitNs(
            nowNs = lastVsync + 10_600_000L,
            lastVsyncNs = lastVsync,
            periodNs = period,
        )
        assertTrue(beforeWait in 1_050_000L..1_200_000L)

        // Right after VSYNC edge (phase = 0.2 ms): wait until 0.6 ms post-guard (0.4 ms)
        assertEquals(
            400_000L,
            AstvEglFeatherPipeline.computeVsyncGuardWaitNs(
                nowNs = lastVsync + 200_000L,
                lastVsyncNs = lastVsync,
                periodNs = period,
            ),
        )

        // Stale or uninitialized VSYNC timestamps -> 0 wait (never stall on stale callback)
        assertEquals(
            0L,
            AstvEglFeatherPipeline.computeVsyncGuardWaitNs(
                nowNs = lastVsync + period * 5L,
                lastVsyncNs = lastVsync,
                periodNs = period,
            ),
        )
        assertEquals(
            0L,
            AstvEglFeatherPipeline.computeVsyncGuardWaitNs(
                nowNs = lastVsync + 500_000L,
                lastVsyncNs = 0L,
                periodNs = period,
            ),
        )

        // Hard clamp <= 2 ms even with large guard margins
        val clampedWait = AstvEglFeatherPipeline.computeVsyncGuardWaitNs(
            nowNs = lastVsync + 10_000_000L,
            lastVsyncNs = lastVsync,
            periodNs = period,
            guardBeforeNs = 2_000_000L,
            guardAfterNs = 1_500_000L,
        )
        assertEquals(2_000_000L, clampedWait)

        // 90 Hz tightened guard bounds (650 us before, 350 us after)
        assertEquals(
            0L,
            AstvEglFeatherPipeline.computeVsyncGuardWaitNs(
                nowNs = lastVsync + 5_000_000L,
                lastVsyncNs = lastVsync,
                periodNs = period,
                guardBeforeNs = 650_000L,
                guardAfterNs = 350_000L,
            ),
        )
        val tightWait = AstvEglFeatherPipeline.computeVsyncGuardWaitNs(
            nowNs = lastVsync + 10_700_000L,
            lastVsyncNs = lastVsync,
            periodNs = period,
            guardBeforeNs = 650_000L,
            guardAfterNs = 350_000L,
        )
        assertTrue(tightWait in 1L..1_000_000L)
    }

    @Test
    fun hdrTransferFlags_defaultSdrAndRecognizeHlgPq() {
        val dummyAudio = AstvAudioConfig(present = false, mime = "audio/mp4a-latm", sampleRate = 48000, channels = 2)
        fun mkHeader(ct: String) = AstvFileHeader(
            version = 1,
            flags = 0,
            title = "t",
            projection = VideoProjection.EQUIRECT_360,
            stereoLayout = StereoLayout.SBS_LR,
            sourceWidth = 32768,
            sourceHeight = 8192,
            fps = 90f,
            fpsNum = 90,
            fpsDen = 1,
            durationUs = 1_000_000L,
            gopFrames = 12,
            gopCount = 1,
            trackCount = 56,
            gridCols = 3,
            gridRows = 3,
            activeWindowCols = 3,
            activeWindowRows = 2,
            maxActiveSlots = 6,
            baseWidth = 5760,
            baseHeight = 1440,
            audio = dummyAudio,
            tiles = emptyList(),
            codecConfigs = emptyList(),
            gopBasePtsUs = longArrayOf(0L),
            indexOffsets = longArrayOf(),
            indexSizes = intArrayOf(),
            indexFrameCounts = intArrayOf(),
            coverOffset = 0L,
            coverSize = 0,
            tileCoding = AstvFileHeader.TILE_CODING_LAPLACIAN_YUV_V3,
            colorTransfer = ct,
        )
        val sdr = mkHeader(AstvFileHeader.COLOR_TRANSFER_SDR_BT709)
        assertFalse(sdr.isHdr)
        assertFalse(sdr.isHlg)
        assertFalse(sdr.isPq)

        val hlg = mkHeader(AstvFileHeader.COLOR_TRANSFER_HLG_BT2020)
        assertTrue(hlg.isHdr)
        assertTrue(hlg.isHlg)
        assertFalse(hlg.isPq)

        val pq = mkHeader(AstvFileHeader.COLOR_TRANSFER_PQ_BT2020)
        assertTrue(pq.isHdr)
        assertFalse(pq.isHlg)
        assertTrue(pq.isPq)
    }

    @Test
    fun effectiveShaderHdrMode_mapsDirectAndFallbackModesCleanly() {
        assertEquals(0, AstvEglFeatherPipeline.resolveEffectiveShaderHdrMode(AstvEglFeatherPipeline.HDR_MODE_SDR, false))
        assertEquals(0, AstvEglFeatherPipeline.resolveEffectiveShaderHdrMode(AstvEglFeatherPipeline.HDR_MODE_SDR, true))
        assertEquals(1, AstvEglFeatherPipeline.resolveEffectiveShaderHdrMode(AstvEglFeatherPipeline.HDR_MODE_HLG, true))
        assertEquals(2, AstvEglFeatherPipeline.resolveEffectiveShaderHdrMode(AstvEglFeatherPipeline.HDR_MODE_PQ, true))
        assertEquals(3, AstvEglFeatherPipeline.resolveEffectiveShaderHdrMode(AstvEglFeatherPipeline.HDR_MODE_HLG, false))
        assertEquals(4, AstvEglFeatherPipeline.resolveEffectiveShaderHdrMode(AstvEglFeatherPipeline.HDR_MODE_PQ, false))
    }

    @Test
    fun hdrLutBake_mapsBlackDiffuseWhiteAndHighlightCleanly() {
        val outBlack = FloatArray(3)
        val outMid = FloatArray(3)
        val outWhite = FloatArray(3)
        val outPq = FloatArray(3)
        AstvEglFeatherPipeline.evalHdrLutRgb(0f, 0f, 0f, wantPq = false, outRgb = outBlack)
        AstvEglFeatherPipeline.evalHdrLutRgb(0.55f, 0.55f, 0.55f, wantPq = false, outRgb = outMid)
        AstvEglFeatherPipeline.evalHdrLutRgb(1f, 1f, 1f, wantPq = false, outRgb = outWhite)
        AstvEglFeatherPipeline.evalHdrLutRgb(0.75f, 0.75f, 0.75f, wantPq = true, outRgb = outPq)
        assertTrue(outBlack.all { !it.isNaN() && it == 0f })
        assertTrue(outMid.all { !it.isNaN() && it in 0.45f..0.85f })
        assertTrue(outWhite.all { !it.isNaN() && it > 0.97f })
        assertTrue(outPq.all { !it.isNaN() && it > 0.70f })
    }
}
