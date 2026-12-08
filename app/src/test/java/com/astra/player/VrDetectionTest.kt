package com.astra.player

import com.astra.player.model.AspectMode
import com.astra.player.model.DetectionSource
import com.astra.player.model.SourceProtocol
import com.astra.player.model.StereoLayout
import com.astra.player.model.VideoProjection
import com.astra.player.model.VirtualFile
import com.astra.player.vfs.LocalVfsHttpProxy
import com.astra.player.vfs.MediaSourceProvider
import com.astra.player.vfs.RandomAccessMediaStream
import com.astra.player.vfs.SharedStreamHolder
import com.astra.player.vfs.VfsRegistry
import com.astra.player.vr.ContainerMetadataProber
import com.astra.player.vr.FilenameVrClassifier
import com.astra.player.vr.VisualStereoHeuristic
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import kotlin.math.cos
import kotlin.math.sin

class VrDetectionTest {

    @Test
    fun filenameClassifier_detectsCommonVrAnd3DTags() {
        val vr180 = FilenameVrClassifier.classify("Tokyo_Walk_8K_180_SBS.mp4")
        assertNotNull(vr180)
        assertEquals(VideoProjection.EQUIRECT_180, vr180!!.spec.projection)
        assertEquals(StereoLayout.SBS_LR, vr180.spec.stereoLayout)

        val mkx = FilenameVrClassifier.classify("Studio_Demo_MKX200_LR.mp4")
        assertNotNull(mkx)
        assertEquals(VideoProjection.FISHEYE_200, mkx!!.spec.projection)
        assertEquals(StereoLayout.SBS_LR, mkx.spec.stereoLayout)

        val vrca = FilenameVrClassifier.classify("Concert_VRCA220_SBS.mkv")
        assertNotNull(vrca)
        assertEquals(VideoProjection.FISHEYE_220, vrca!!.spec.projection)

        val vr360Tb = FilenameVrClassifier.classify("Alps_Flight_360_OU.mp4")
        assertNotNull(vr360Tb)
        assertEquals(VideoProjection.EQUIRECT_360, vr360Tb!!.spec.projection)
        assertEquals(StereoLayout.TB_LR, vr360Tb.spec.stereoLayout)

        val halfSbs = FilenameVrClassifier.classify("Avatar.2009.1080p.BluRay.HSBS.x265.mkv")
        assertNotNull(halfSbs)
        assertEquals(VideoProjection.FLAT, halfSbs!!.spec.projection)
        assertEquals(StereoLayout.SBS_LR, halfSbs.spec.stereoLayout)
        assertEquals(AspectMode.HALF_FRAME, halfSbs.spec.aspectMode)
    }

    @Test
    fun filenameClassifier_ignoresResolutionFalsePositives() {
        val normal1080 = FilenameVrClassifier.classify("Interstellar.2014.2160p.REMUX.HEVC.TrueHD.mkv")
        assertNull(normal1080)

        val normal360p = FilenameVrClassifier.classify("Old_Clip_360p_x264.mp4")
        assertNull(normal360p)
    }

    @Test
    fun containerProber_skips22GbMp4MdatUsing64BitLargesize() {
        val mdatSize = 22L * 1024L * 1024L * 1024L // 22 GB!
        val ftyp = byteArrayOf(0, 0, 0, 16, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 0, 0, 0, 0, 0, 0, 0, 0)
        // 64-bit mdat header: size32=1, "mdat", 8-byte largesize
        val mdatHeader = ByteBuffer.allocate(16).apply {
            putInt(1)
            put("mdat".toByteArray(Charsets.US_ASCII))
            putLong(mdatSize)
        }.array()
        // Trailing moov box containing st3d(SBS=2) + sv3d/mshp (VR180)
        val st3dPayload = byteArrayOf(0, 0, 0, 13, 's'.code.toByte(), 't'.code.toByte(), '3'.code.toByte(), 'd'.code.toByte(), 0, 0, 0, 0, 2)
        val sv3dPayload = "xxxxsv3d____mshp____".toByteArray(Charsets.US_ASCII)
        val moovBody = st3dPayload + sv3dPayload
        val moov = ByteBuffer.allocate(8 + moovBody.size).apply {
            putInt(8 + moovBody.size)
            put("moov".toByteArray(Charsets.US_ASCII))
            put(moovBody)
        }.array()

        val moovOffset = ftyp.size.toLong() + mdatSize
        val totalSize = moovOffset + moov.size.toLong()

        val virtual22GbStream = object : RandomAccessMediaStream {
            override val contentLength: Long = totalSize
            override val supportsSeek: Boolean = true
            override val resolvedUri: String = "smb://test/share/22gb_vr180.mp4"
            override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, length: Int): Int {
                val src: ByteArray
                val localOff: Int
                when {
                    offset < ftyp.size -> { src = ftyp; localOff = offset.toInt() }
                    offset < ftyp.size + mdatHeader.size -> { src = mdatHeader; localOff = (offset - ftyp.size).toInt() }
                    offset >= moovOffset && offset < totalSize -> { src = moov; localOff = (offset - moovOffset).toInt() }
                    else -> return -1
                }
                val toCopy = minOf(length, src.size - localOff)
                System.arraycopy(src, localOff, buffer, dstOffset, toCopy)
                return toCopy
            }
            override fun close() = Unit
        }

        val decision = ContainerMetadataProber().probe(virtual22GbStream, "mp4")
        assertNotNull(decision)
        assertEquals(DetectionSource.CONTAINER_METADATA, decision!!.source)
        assertEquals(VideoProjection.EQUIRECT_180, decision.spec.projection)
        assertEquals(StereoLayout.SBS_LR, decision.spec.stereoLayout)
    }

    @Test
    fun visualHeuristic_detectsSbsFisheyeFromSyntheticFrame() {
        val w = 64
        val h = 32
        val luma = FloatArray(w * h)
        val halfW = w / 2
        // Draw identical circular bright scenes in left eye (0..31) and right eye (32..63) with black corners
        for (y in 0 until h) {
            for (x in 0 until halfW) {
                val dx = (x + 0.5f - halfW * 0.5f) / (halfW * 0.5f)
                val dy = (y + 0.5f - h * 0.5f) / (h * 0.5f)
                val r2 = dx * dx + dy * dy
                val v = if (r2 <= 0.95f) {
                    (120f + 70f * sin(dx * 4f) * cos(dy * 4f)).coerceIn(20f, 240f)
                } else {
                    0f
                }
                luma[y * w + x] = v
                luma[y * w + (x + halfW)] = v
            }
        }

        val decision = VisualStereoHeuristic.analyzeGrayscaleFrame(luma, w, h, 4096, 2048)
        assertNotNull(decision)
        assertEquals(StereoLayout.SBS_LR, decision!!.spec.stereoLayout)
        assertEquals(VideoProjection.FISHEYE_180, decision.spec.projection)
    }

    @Test
    fun mvHevc_detectedByContainerBoxesAndFilename() {
        // 1. Apple Spatial Video MP4/MOV with lhvC + vexu/stri
        val spatialMoov = "xxxxlhvC____vexu____eyes____stri____".toByteArray(Charsets.US_ASCII)
        val spatialDecision = ContainerMetadataProber().parseMp4MoovBytes(spatialMoov, spatialMoov.size)
        assertNotNull(spatialDecision)
        assertEquals(StereoLayout.MV_HEVC, spatialDecision!!.spec.stereoLayout)
        assertEquals(VideoProjection.FLAT, spatialDecision.spec.projection)

        // 2. Apple 180° Immersive Video with lhvC + vexu/stri + hequ
        val aivMoov = "xxxxlhvC____vexu____stri____proj____hequ____".toByteArray(Charsets.US_ASCII)
        val aivDecision = ContainerMetadataProber().parseMp4MoovBytes(aivMoov, aivMoov.size)
        assertNotNull(aivDecision)
        assertEquals(StereoLayout.MV_HEVC, aivDecision!!.spec.stereoLayout)
        assertEquals(VideoProjection.EQUIRECT_180, aivDecision.spec.projection)

        // 3. Filename classifier detects MV-HEVC & Spatial Video tags
        val fname1 = FilenameVrClassifier.classify("Family_Trip_MV-HEVC.mov")
        assertNotNull(fname1)
        assertEquals(StereoLayout.MV_HEVC, fname1!!.spec.stereoLayout)

        val fname2 = FilenameVrClassifier.classify("Concert_180_MVHEVC.mp4")
        assertNotNull(fname2)
        assertEquals(VideoProjection.EQUIRECT_180, fname2!!.spec.projection)
        assertEquals(StereoLayout.MV_HEVC, fname2.spec.stereoLayout)
    }

    @Test
    fun localVfsHttpProxy_serves64BitRangeAndRejectsInvalidToken() {
        // Verify 64-bit byte-range parsing beyond 20 GB
        val size30Gb = 30L * 1024L * 1024L * 1024L
        val start20Gb = 20L * 1024L * 1024L * 1024L
        val range = LocalVfsHttpProxy.parseByteRange("$start20Gb-${start20Gb + 511L}", size30Gb)
        assertEquals(start20Gb to (start20Gb + 511L), range)

        // End-to-end loopback HTTP 206 Partial Content test
        val payload = ByteArray(1024) { (it % 251).toByte() }
        val fakeProvider = object : MediaSourceProvider {
            override val protocol = SourceProtocol.SMB
            override suspend fun listDirectory(uri: String) = emptyList<VirtualFile>()
            override suspend fun getFileInfo(uri: String): VirtualFile? = null
            override suspend fun readSmallFile(uri: String, maxBytes: Long) = ByteArray(0)
            override fun openRandomAccess(uri: String) = object : RandomAccessMediaStream {
                override val contentLength = payload.size.toLong()
                override val supportsSeek = true
                override val resolvedUri = uri
                override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, length: Int): Int {
                    if (offset >= payload.size) return -1
                    val n = minOf(length, payload.size - offset.toInt())
                    System.arraycopy(payload, offset.toInt(), buffer, dstOffset, n)
                    return n
                }
                override fun close() = Unit
            }
        }
        val proxy = LocalVfsHttpProxy(VfsRegistry(listOf(fakeProvider)), SharedStreamHolder())
        try {
            val urlStr = proxy.registerUri("smb://nas/movies/spatial.mov")
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                setRequestProperty("Range", "bytes=100-199")
            }
            assertEquals(206, conn.responseCode)
            assertEquals("bytes 100-199/1024", conn.getHeaderField("Content-Range"))
            val body = conn.inputStream.readBytes()
            assertArrayEquals(payload.copyOfRange(100, 200), body)
            conn.disconnect()

            // Invalid token must return 403 Forbidden
            val badUrl = urlStr.replace(Regex("http://127\\.0\\.0\\.1:\\d+/[^/]+/"), "http://127.0.0.1:${URL(urlStr).port}/wrongtoken/")
            val badConn = URL(badUrl).openConnection() as HttpURLConnection
            assertEquals(403, badConn.responseCode)
            badConn.disconnect()
        } finally {
            proxy.close()
        }
    }

    @Test
    fun memoryKeyAndDirectoryNormalizationAreStable() {
        assertEquals("smb://nas/vr/clip.mp4#1024", com.astra.player.data.AstraDatabase.buildMediaKey("smb://nas/vr/clip.mp4", 1024L))
        assertEquals("smb://nas/vr/clip.mp4", com.astra.player.data.AstraDatabase.buildMediaKey("smb://nas/vr/clip.mp4", -1L))
        assertEquals("smb://nas/vr", com.astra.player.data.AstraDatabase.normalizeDirUri("smb://nas/vr/"))
        assertEquals("smb://nas/vr", com.astra.player.data.AstraDatabase.normalizeDirUri("smb://nas/vr"))
        assertEquals("已记忆", com.astra.player.model.DetectionSource.USER_MEMORY.label)
        assertEquals("目录记忆", com.astra.player.model.DetectionSource.DIRECTORY_MEMORY.label)
    }
}
