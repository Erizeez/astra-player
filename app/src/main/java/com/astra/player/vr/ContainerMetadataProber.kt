package com.astra.player.vr

import com.astra.player.model.AspectMode
import com.astra.player.model.DetectionSource
import com.astra.player.model.StereoLayout
import com.astra.player.model.VideoProjection
import com.astra.player.model.VrFormatDecision
import com.astra.player.model.VrFormatSpec
import com.astra.player.vfs.RandomAccessMediaStream
import kotlin.math.min

/**
 * L1 Container Metadata Prober (64-bit safe for 20GB+ MP4/MOV/MKV/WebM files).
 *
 * Never downloads whole files! Uses 64-bit random-access seeks to skip multi-gigabyte `mdat`
 * atoms in O(1) and inspect only bounded metadata blocks (`moov` / `st3d` / `sv3d` / `uuid` /
 * MKV EBML `Tracks` StereoMode & ProjectionType).
 */
class ContainerMetadataProber {

    fun probe(stream: RandomAccessMediaStream, extension: String): VrFormatDecision? {
        val ext = extension.lowercase()
        val totalSize = stream.contentLength
        if (totalSize <= 16L) return null

        return try {
            when (ext) {
                "mp4", "m4v", "mov" -> probeMp4(stream, totalSize)
                "mkv", "webm" -> probeMatroska(stream, totalSize)
                else -> {
                    // Sniff magic bytes
                    val magic = ByteArray(12)
                    val n = stream.readAt(0L, magic, 0, 12)
                    if (n >= 8 && ascii(magic, 4, 4) == "ftyp") {
                        probeMp4(stream, totalSize)
                    } else if (n >= 4 && magic[0] == 0x1A.toByte() && magic[1] == 0x45.toByte() &&
                        magic[2] == 0xDF.toByte() && magic[3] == 0xA3.toByte()
                    ) {
                        probeMatroska(stream, totalSize)
                    } else {
                        null
                    }
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun probeMp4(stream: RandomAccessMediaStream, totalSize: Long): VrFormatDecision? {
        // Walk top-level ISO BMFF boxes using 64-bit offsets; skip mdat completely!
        val header = ByteArray(16)
        var offset = 0L
        var steps = 0
        while (offset + 8L <= totalSize && steps < 64) {
            steps++
            val read = stream.readAt(offset, header, 0, 16)
            if (read < 8) break

            val size32 = readUInt32BE(header, 0)
            val type = ascii(header, 4, 4)
            val boxSize: Long
            val headerLen: Long
            when {
                size32 == 1L -> {
                    if (read < 16) break
                    boxSize = readInt64BE(header, 8)
                    headerLen = 16L
                }
                size32 == 0L -> {
                    boxSize = totalSize - offset
                    headerLen = 8L
                }
                else -> {
                    boxSize = size32
                    headerLen = 8L
                }
            }
            if (boxSize < headerLen || offset + boxSize > totalSize + 1024L) break

            if (type == "moov") {
                // Only inspect moov if within a safe memory budget (<= 8 MB)
                val toRead = min(boxSize, MAX_MOOV_BYTES).toInt()
                val moovBuf = ByteArray(toRead)
                var filled = 0
                while (filled < toRead) {
                    val n = stream.readAt(offset + filled.toLong(), moovBuf, filled, toRead - filled)
                    if (n <= 0) break
                    filled += n
                }
                return parseMp4MoovBytes(moovBuf, filled)
            }
            offset += boxSize
        }
        return null
    }

    internal fun parseMp4MoovBytes(buf: ByteArray, length: Int): VrFormatDecision? {
        var detectedStereo: StereoLayout? = null
        var detectedProjection: VideoProjection? = null
        val reasons = mutableListOf<String>()

        // 0. Scan for MV-HEVC (Apple Spatial Video / PICO Spatial Video / ISO 14496-15 L-HEVC):
        //    - `lhvC`: Layered HEVC Configuration Box (definitive multiview/layered HEVC bitstream)
        //    - `vexu`: Video Extended Usage box carrying `eyes`/`stri` stereo view metadata and
        //              optional `proj` (`hequ` = 180° Half-Equirectangular Apple Immersive Video, `equi` = 360°)
        val lhvcIdx = indexOfAscii(buf, length, "lhvC", 4)
        val vexuIdx = indexOfAscii(buf, length, "vexu", 4)
        val hasVexuStereo = if (vexuIdx >= 4) {
            val vexuEnd = min(length, vexuIdx + 4096)
            indexOfAscii(buf, vexuEnd, "stri", vexuIdx) >= 0 ||
                indexOfAscii(buf, vexuEnd, "eyes", vexuIdx) >= 0 ||
                indexOfAscii(buf, vexuEnd, "hero", vexuIdx) >= 0
        } else {
            false
        }
        if (lhvcIdx >= 4 || hasVexuStereo) {
            detectedStereo = StereoLayout.MV_HEVC
            if (lhvcIdx >= 4) reasons += "MP4 lhvC(MV-HEVC)"
            if (hasVexuStereo) reasons += "MP4 vexu/stri(Spatial)"
            if (vexuIdx >= 4) {
                val vexuEnd = min(length, vexuIdx + 4096)
                when {
                    indexOfAscii(buf, vexuEnd, "hequ", vexuIdx) >= 0 -> {
                        detectedProjection = VideoProjection.EQUIRECT_180
                        reasons += "MP4 vexu/hequ(180)"
                    }
                    indexOfAscii(buf, vexuEnd, "equi", vexuIdx) >= 0 -> {
                        detectedProjection = VideoProjection.EQUIRECT_360
                        reasons += "MP4 vexu/equi(360)"
                    }
                }
            }
        }

        // 1. Scan for `st3d` (Stereoscopic 3D Video Box: 4B size + "st3d" + 4B version/flags + 1B stereo_mode)
        if (detectedStereo == null) {
            val idx = indexOfAscii(buf, length, "st3d", 4)
            if (idx >= 4 && idx + 9 <= length) {
                val mode = buf[idx + 8].toInt() and 0xFF
                detectedStereo = when (mode) {
                    0 -> StereoLayout.MONO
                    1 -> StereoLayout.TB_LR
                    2 -> StereoLayout.SBS_LR
                    3 -> StereoLayout.SBS_LR
                    else -> null
                }
                if (detectedStereo != null) reasons += "MP4 st3d=$mode"
            }
        }

        // 2. Scan for `sv3d` / `proj` / `equi` / `cbmp` / `mshp` (Google Spatial Media V2)
        val sv3dIdx = indexOfAscii(buf, length, "sv3d", 4)
        if (sv3dIdx >= 4) {
            val windowEnd = min(length, sv3dIdx + 4096)
            when {
                indexOfAscii(buf, windowEnd, "equi", sv3dIdx) >= 0 -> {
                    // Check bounds inside equi box if present:
                    // layout: size(4) "equi"(4) ver/flags(4) top(4) bottom(4) left(4) right(4)
                    val equiIdx = indexOfAscii(buf, windowEnd, "equi", sv3dIdx)
                    val is180 = if (equiIdx + 24 <= windowEnd) {
                        val left = readUInt32BE(buf, equiIdx + 16)
                        val right = readUInt32BE(buf, equiIdx + 20)
                        // In sv3d equi, 0x40000000 (~1/4 of 2^32) left + 0x40000000 right = 180° coverage
                        left >= 0x30000000L && right >= 0x30000000L
                    } else {
                        false
                    }
                    detectedProjection = if (is180) VideoProjection.EQUIRECT_180 else VideoProjection.EQUIRECT_360
                    reasons += if (is180) "MP4 sv3d/equi(180)" else "MP4 sv3d/equi(360)"
                }
                indexOfAscii(buf, windowEnd, "mshp", sv3dIdx) >= 0 -> {
                    // VR180 cameras (Google VR180 / Vuze / Insta360 Evo) store half-sphere mesh in mshp
                    detectedProjection = VideoProjection.EQUIRECT_180
                    reasons += "MP4 sv3d/mshp(VR180)"
                }
                indexOfAscii(buf, windowEnd, "cbmp", sv3dIdx) >= 0 -> {
                    detectedProjection = VideoProjection.EQUIRECT_360
                    reasons += "MP4 sv3d/cbmp"
                }
            }
        }

        // 3. Scan for Google Spatial Media V1 RDF XML (`GSpherical:Spherical`)
        val gSphericalIdx = indexOfAscii(buf, length, "GSpherical:Spherical", 0)
        if (gSphericalIdx >= 0) {
            val snippetEnd = min(length, gSphericalIdx + 2048)
            val xml = String(buf, maxOf(0, gSphericalIdx - 128), snippetEnd - maxOf(0, gSphericalIdx - 128), Charsets.UTF_8)
            if (xml.contains("<GSpherical:Spherical>true", ignoreCase = true)) {
                if (detectedProjection == null) {
                    detectedProjection = VideoProjection.EQUIRECT_360
                    reasons += "GSpherical:Spherical"
                }
                if (detectedStereo == null) {
                    detectedStereo = when {
                        xml.contains("left-right", ignoreCase = true) -> StereoLayout.SBS_LR
                        xml.contains("top-bottom", ignoreCase = true) -> StereoLayout.TB_LR
                        else -> StereoLayout.MONO
                    }
                    reasons += "GSpherical:StereoMode"
                }
            }
        }

        if (detectedProjection == null && detectedStereo == null) return null
        return VrFormatDecision(
            spec = VrFormatSpec(
                projection = detectedProjection ?: VideoProjection.FLAT,
                stereoLayout = detectedStereo ?: StereoLayout.MONO,
                aspectMode = AspectMode.AUTO,
            ),
            source = DetectionSource.CONTAINER_METADATA,
            confidence = 0.95f,
            reason = reasons.joinToString(", "),
        )
    }

    private fun probeMatroska(stream: RandomAccessMediaStream, totalSize: Long): VrFormatDecision? {
        // Read first 512 KB of MKV (Tracks element is almost always in the first 64–256 KB)
        val toRead = min(totalSize, MAX_MKV_HEAD_BYTES).toInt()
        val buf = ByteArray(toRead)
        var filled = 0
        while (filled < toRead) {
            val n = stream.readAt(filled.toLong(), buf, filled, toRead - filled)
            if (n <= 0) break
            filled += n
        }
        return parseMkvHeaderBytes(buf, filled)
    }

    internal fun parseMkvHeaderBytes(buf: ByteArray, length: Int): VrFormatDecision? {
        // Locate EBML Video element (0xE0) inside Tracks (0x16 0x54 0xAE 0x6B)
        var tracksPos = -1
        for (i in 0 until length - 4) {
            if (buf[i] == 0x16.toByte() && buf[i + 1] == 0x54.toByte() &&
                buf[i + 2] == 0xAE.toByte() && buf[i + 3] == 0x6B.toByte()
            ) {
                tracksPos = i
                break
            }
        }
        if (tracksPos < 0) return null

        val scanEnd = min(length, tracksPos + 32 * 1024)
        var stereoLayout: StereoLayout? = null
        var projection: VideoProjection? = null
        val reasons = mutableListOf<String>()

        var i = tracksPos + 4
        while (i + 4 < scanEnd) {
            val b0 = buf[i].toInt() and 0xFF
            val b1 = buf[i + 1].toInt() and 0xFF
            // StereoMode EBML ID = 0x53 0xB8, followed by VINT size 0x81 (1 byte) and value
            if (b0 == 0x53 && b1 == 0xB8 && (buf[i + 2].toInt() and 0xFF) == 0x81) {
                val mode = buf[i + 3].toInt() and 0xFF
                stereoLayout = when (mode) {
                    0 -> StereoLayout.MONO
                    1 -> StereoLayout.SBS_LR
                    2 -> StereoLayout.TB_RL
                    3 -> StereoLayout.TB_LR
                    11 -> StereoLayout.SBS_RL
                    else -> null
                }
                if (stereoLayout != null) reasons += "MKV StereoMode=$mode"
                i += 4
                continue
            }
            // ProjectionType EBML ID = 0x76 0x71, followed by VINT size 0x81 (1 byte) and value
            // 0 = rectangular, 1 = equirectangular, 2 = cubemap, 3 = mesh
            if (b0 == 0x76 && b1 == 0x71 && (buf[i + 2].toInt() and 0xFF) == 0x81) {
                val projType = buf[i + 3].toInt() and 0xFF
                projection = when (projType) {
                    1, 2 -> VideoProjection.EQUIRECT_360
                    3 -> VideoProjection.EQUIRECT_180
                    else -> null
                }
                if (projection != null) reasons += "MKV ProjectionType=$projType"
                i += 4
                continue
            }
            i++
        }

        if (stereoLayout == null && projection == null) return null
        // Ignore pure MKV StereoMode=0 (mono) with no VR projection so L2 filename rules can still catch untagged VR files
        if (projection == null && stereoLayout == StereoLayout.MONO) return null

        return VrFormatDecision(
            spec = VrFormatSpec(
                projection = projection ?: VideoProjection.FLAT,
                stereoLayout = stereoLayout ?: StereoLayout.MONO,
                aspectMode = AspectMode.AUTO,
            ),
            source = DetectionSource.CONTAINER_METADATA,
            confidence = 0.94f,
            reason = reasons.joinToString(", "),
        )
    }

    private fun ascii(buf: ByteArray, offset: Int, len: Int): String =
        String(buf, offset, len, Charsets.US_ASCII)

    private fun indexOfAscii(buf: ByteArray, length: Int, needle: String, start: Int): Int {
        val target = needle.toByteArray(Charsets.US_ASCII)
        val limit = length - target.size
        outer@ for (i in start..limit) {
            for (j in target.indices) {
                if (buf[i + j] != target[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun readUInt32BE(buf: ByteArray, offset: Int): Long {
        return ((buf[offset].toLong() and 0xFFL) shl 24) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 8) or
            (buf[offset + 3].toLong() and 0xFFL)
    }

    private fun readInt64BE(buf: ByteArray, offset: Int): Long {
        return ((buf[offset].toLong() and 0xFFL) shl 56) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 48) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 40) or
            ((buf[offset + 3].toLong() and 0xFFL) shl 32) or
            ((buf[offset + 4].toLong() and 0xFFL) shl 24) or
            ((buf[offset + 5].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 6].toLong() and 0xFFL) shl 8) or
            (buf[offset + 7].toLong() and 0xFFL)
    }

    companion object {
        private const val MAX_MOOV_BYTES = 4L * 1024L * 1024L // 4 MB cap
        private const val MAX_MKV_HEAD_BYTES = 512L * 1024L // 512 KB cap
    }
}
