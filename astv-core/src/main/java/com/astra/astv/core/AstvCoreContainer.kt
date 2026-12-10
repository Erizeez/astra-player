package com.astra.astv.core

import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class AstvProjection {
    EQUIRECT_180,
    EQUIRECT_360,
}

enum class AstvStereoLayout {
    MONO,
    SBS_LR,
    SBS_RL,
    TB_LR,
    TB_RL,
}

data class AstvCoreFrame(
    val ptsUs: Long,
    val isKeyFrame: Boolean,
    val data: ByteArray,
)

data class AstvCoreAudioConfig(
    val present: Boolean,
    val mime: String,
    val sampleRate: Int,
    val channels: Int,
)

data class AstvCoreTileSpec(
    val id: String,
    val row: Int,
    val col: Int,
    val width: Int,
    val height: Int,
    val lonMinDeg: Float,
    val lonMaxDeg: Float,
    val latMinDeg: Float,
    val latMaxDeg: Float,
    val coreLonMinDeg: Float,
    val coreLonMaxDeg: Float,
    val coreLatMinDeg: Float,
    val coreLatMaxDeg: Float,
    val featherLeftDeg: Float = 0f,
    val featherRightDeg: Float = 0f,
    val featherTopDeg: Float = 0f,
    val featherBottomDeg: Float = 0f,
    val cubeFace: Int = -1,
) {
    val centerLonDeg: Float get() = (coreLonMinDeg + coreLonMaxDeg) * 0.5f
    val centerLatDeg: Float get() = (coreLatMinDeg + coreLatMaxDeg) * 0.5f
}

data class AstvCoreTileInfo(
    val spec: AstvCoreTileSpec,
    val trackId: Int,
    val midLonMinDeg: Float = spec.lonMinDeg,
    val midLonMaxDeg: Float = spec.lonMaxDeg,
    val midLatMinDeg: Float = spec.latMinDeg,
    val midLatMaxDeg: Float = spec.latMaxDeg,
)

class AstvCoreHeader(
    val version: Int,
    val flags: Int,
    val title: String,
    val projection: AstvProjection,
    val stereoLayout: AstvStereoLayout,
    val sourceWidth: Int,
    val sourceHeight: Int,
    val fps: Float,
    val fpsNum: Int,
    val fpsDen: Int,
    val durationUs: Long,
    val gopFrames: Int,
    val gopCount: Int,
    val trackCount: Int,
    val gridCols: Int,
    val gridRows: Int,
    val activeWindowCols: Int,
    val activeWindowRows: Int,
    val maxActiveSlots: Int,
    val baseWidth: Int,
    val baseHeight: Int,
    val audio: AstvCoreAudioConfig,
    val tiles: List<AstvCoreTileInfo>,
    val codecConfigs: List<ByteArray>,
    val gopBasePtsUs: LongArray,
    private val indexOffsets: LongArray,
    private val indexSizes: IntArray,
    private val indexFrameCounts: IntArray,
    val coverOffset: Long,
    val coverSize: Int,
    val tileCoding: String = TILE_CODING_RGB,
    val residualGainHi: Float = 0.65f,
    val residualGainMid: Float = 0.24f,
    val colorTransfer: String = COLOR_TRANSFER_SDR_BT709,
    val hdrPeakNits: Float = 600f,
    val colorRange: String = COLOR_RANGE_LIMITED,
    val baseProjection: String = BASE_PROJ_EQUIRECT,
) {
    val hasCover: Boolean get() = coverOffset > 0L && coverSize > 0
    val hasAudio: Boolean get() = audio.present && codecConfigs.getOrNull(TRACK_AUDIO)?.isNotEmpty() == true
    val isLaplacianResidual: Boolean
        get() = tileCoding == TILE_CODING_LAPLACIAN_YUV_V1 ||
            tileCoding == TILE_CODING_LAPLACIAN_YUV_V2 ||
            tileCoding == TILE_CODING_LAPLACIAN_YUV_V3
    val isLaplacianSqrtCompanded: Boolean
        get() = tileCoding == TILE_CODING_LAPLACIAN_YUV_V2
    val isLaplacianAbsoluteLuma: Boolean
        get() = tileCoding == TILE_CODING_LAPLACIAN_YUV_V3
    val isEac: Boolean get() = tiles.any { it.spec.cubeFace >= 0 }
    val isHlg: Boolean get() = colorTransfer.equals(COLOR_TRANSFER_HLG_BT2020, ignoreCase = true)
    val isPq: Boolean get() = colorTransfer.equals(COLOR_TRANSFER_PQ_BT2020, ignoreCase = true)
    val isHdr: Boolean get() = isHlg || isPq
    val isFullColorRange: Boolean get() = colorRange.equals(COLOR_RANGE_FULL, ignoreCase = true)
    val isBaseEac: Boolean get() = baseProjection.equals(BASE_PROJ_EAC_3X2, ignoreCase = true)
    val tileById: Map<String, AstvCoreTileInfo> = tiles.associateBy { it.spec.id }

    fun chunkOffset(gopIdx: Int, trackId: Int): Long = indexOffsets[gopIdx * trackCount + trackId]
    fun chunkSize(gopIdx: Int, trackId: Int): Int = indexSizes[gopIdx * trackCount + trackId]
    fun chunkFrameCount(gopIdx: Int, trackId: Int): Int = indexFrameCounts[gopIdx * trackCount + trackId]

    fun findGopForPts(ptsUs: Long): Int {
        if (gopCount <= 1) return 0
        val clamped = ptsUs.coerceAtLeast(0L)
        var lo = 0
        var hi = gopCount - 1
        var best = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (gopBasePtsUs[mid] <= clamped) {
                best = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return best
    }

    @Throws(IOException::class)
    fun readCoalescedGopTracks(
        stream: AstvRandomAccessStream,
        gopIdx: Int,
        trackIds: Collection<Int>,
    ): Map<Int, List<AstvCoreFrame>> {
        if (gopIdx !in 0 until gopCount) return emptyMap()

        data class Req(val trackId: Int, val offset: Long, val size: Int, val frameCount: Int)
        val reqs = trackIds
            .distinct()
            .filter { it in 0 until trackCount }
            .mapNotNull { tid ->
                val sz = chunkSize(gopIdx, tid)
                val fc = chunkFrameCount(gopIdx, tid)
                if (sz <= 0 || fc <= 0) null
                else Req(tid, chunkOffset(gopIdx, tid), sz, fc)
            }
            .sortedBy { it.offset }

        if (reqs.isEmpty()) return emptyMap()

        val result = HashMap<Int, List<AstvCoreFrame>>(reqs.size)
        var i = 0
        while (i < reqs.size) {
            val startOff = reqs[i].offset
            var endOff = startOff + reqs[i].size.toLong()
            var j = i + 1
            while (j < reqs.size) {
                val nextOff = reqs[j].offset
                val nextEnd = nextOff + reqs[j].size.toLong()
                val gap = nextOff - endOff
                if (gap <= COALESCE_GAP_BYTES && (nextEnd - startOff) <= MAX_COALESCED_READ_BYTES.toLong()) {
                    endOff = maxOf(endOff, nextEnd)
                    j++
                } else {
                    break
                }
            }

            val totalLen = (endOff - startOff).toInt()
            val spanBuf = ByteArray(totalLen)
            readExact(stream, startOff, spanBuf, 0, totalLen)

            for (k in i until j) {
                val r = reqs[k]
                val relStart = (r.offset - startOff).toInt()
                result[r.trackId] = parseTrackFrames(spanBuf, relStart, r.size, r.frameCount)
            }
            i = j
        }
        return result
    }

    private fun parseTrackFrames(
        buf: ByteArray,
        startPos: Int,
        byteSize: Int,
        expectedCount: Int,
    ): List<AstvCoreFrame> {
        val frames = ArrayList<AstvCoreFrame>(expectedCount)
        val bb = ByteBuffer.wrap(buf, startPos, byteSize).order(ByteOrder.LITTLE_ENDIAN)
        val limit = startPos + byteSize
        while (frames.size < expectedCount && bb.position() + FRAME_HEADER_BYTES <= limit) {
            val ptsUs = bb.long
            val frameLen = bb.int
            val frameFlags = bb.int
            if (frameLen < 0 || bb.position() + frameLen > limit) break
            val payload = ByteArray(frameLen)
            bb.get(payload)
            frames += AstvCoreFrame(
                ptsUs = ptsUs,
                isKeyFrame = (frameFlags and 1) != 0,
                data = payload,
            )
        }
        return frames
    }

    companion object {
        const val MAX_TILE_SLOTS = 6
        const val TILE_CODING_RGB = "rgb"
        const val TILE_CODING_LAPLACIAN_YUV_V1 = "laplacian_yuv_v1"
        const val TILE_CODING_LAPLACIAN_YUV_V2 = "laplacian_yuv_v2"
        const val TILE_CODING_LAPLACIAN_YUV_V3 = "laplacian_yuv_v3"
        const val COLOR_TRANSFER_SDR_BT709 = "sdr_bt709"
        const val COLOR_TRANSFER_HLG_BT2020 = "hlg_bt2020"
        const val COLOR_TRANSFER_PQ_BT2020 = "pq_bt2020"
        const val COLOR_RANGE_LIMITED = "limited"
        const val COLOR_RANGE_FULL = "full"
        const val BASE_PROJ_EQUIRECT = "EQUIRECT"
        const val BASE_PROJ_EAC_3X2 = "EAC_3X2"
        const val TRACK_AUDIO = 0
        const val TRACK_BASE_VIDEO = 1
        const val HEADER_BYTES = 96
        const val FRAME_HEADER_BYTES = 16
        const val COALESCE_GAP_BYTES = 256 * 1024L
        const val MAX_COALESCED_READ_BYTES = 8 * 1024 * 1024

        @Throws(IOException::class)
        fun readExact(stream: AstvRandomAccessStream, offset: Long, dst: ByteArray, dstOffset: Int, length: Int) {
            var pos = 0
            while (pos < length) {
                val n = stream.readAt(offset + pos.toLong(), dst, dstOffset + pos, length - pos)
                if (n <= 0) {
                    throw IOException("Unexpected EOF reading ASTV at offset=${offset + pos}, remaining=${length - pos}")
                }
                pos += n
            }
        }

        @Throws(IOException::class)
        fun open(stream: AstvRandomAccessStream): AstvCoreHeader {
            val preamble = ByteArray(HEADER_BYTES)
            readExact(stream, 0L, preamble, 0, HEADER_BYTES)
            val bb = ByteBuffer.wrap(preamble).order(ByteOrder.LITTLE_ENDIAN)

            val m0 = bb.get().toInt().toChar()
            val m1 = bb.get().toInt().toChar()
            val m2 = bb.get().toInt().toChar()
            val m3 = bb.get().toInt().toChar()
            if ("$m0$m1$m2$m3" != "ASTV") {
                throw IOException("Not a valid ASTV file (magic=$m0$m1$m2$m3)")
            }

            val version = bb.short.toInt() and 0xFFFF
            val flags = bb.short.toInt() and 0xFFFF
            val metaOffset = bb.long
            val metaSize = bb.int
            val coverOffset = bb.long
            val coverSize = bb.int
            val cfgOffset = bb.long
            val cfgSize = bb.int
            val idxOffset = bb.long
            val idxSize = bb.int
            val gopCount = bb.int
            val trackCount = bb.int
            val durationUs = bb.long
            val gopFrames = bb.int
            val fpsNum = bb.int.coerceAtLeast(1)
            val fpsDen = bb.int.coerceAtLeast(1)

            if (version != 1) throw IOException("Unsupported ASTV version: $version")
            if (metaSize <= 0 || metaSize > 16 * 1024 * 1024) throw IOException("Invalid ASTV metadata size: $metaSize")
            if (gopCount <= 0 || trackCount < 2) throw IOException("Invalid ASTV table dimensions: gops=$gopCount tracks=$trackCount")

            val metaBytes = ByteArray(metaSize)
            readExact(stream, metaOffset, metaBytes, 0, metaSize)
            val root = JSONObject(String(metaBytes, Charsets.UTF_8))

            val cfgBytes = ByteArray(cfgSize)
            readExact(stream, cfgOffset, cfgBytes, 0, cfgSize)
            val cfgBb = ByteBuffer.wrap(cfgBytes).order(ByteOrder.LITTLE_ENDIAN)
            val codecConfigs = ArrayList<ByteArray>(trackCount)
            for (t in 0 until trackCount) {
                val len = cfgBb.int
                val arr = ByteArray(len)
                if (len > 0) cfgBb.get(arr)
                codecConfigs += arr
            }

            val idxBytes = ByteArray(idxSize)
            readExact(stream, idxOffset, idxBytes, 0, idxSize)
            val idxBb = ByteBuffer.wrap(idxBytes).order(ByteOrder.LITTLE_ENDIAN)
            val gopBasePts = LongArray(gopCount) { idxBb.long }
            val totalEntries = gopCount * trackCount
            val offsets = LongArray(totalEntries)
            val sizes = IntArray(totalEntries)
            val frameCounts = IntArray(totalEntries)
            for (i in 0 until totalEntries) {
                offsets[i] = idxBb.long
                sizes[i] = idxBb.int
                frameCounts[i] = idxBb.int
            }

            val projection = when (root.optString("projection", "EQUIRECT_180").uppercase()) {
                "EQUIRECT_360", "EAC_360" -> AstvProjection.EQUIRECT_360
                else -> AstvProjection.EQUIRECT_180
            }
            val stereoLayout = when (root.optString("stereoLayout", "SBS_LR").uppercase()) {
                "SBS_LR" -> AstvStereoLayout.SBS_LR
                "SBS_RL" -> AstvStereoLayout.SBS_RL
                "TB_LR" -> AstvStereoLayout.TB_LR
                "TB_RL" -> AstvStereoLayout.TB_RL
                "MONO" -> AstvStereoLayout.MONO
                else -> AstvStereoLayout.SBS_LR
            }

            val baseObj = root.getJSONObject("base")
            val audioObj = root.optJSONObject("audio")
            val audioCfg = AstvCoreAudioConfig(
                present = audioObj?.optBoolean("present", false) == true,
                mime = audioObj?.optString("mime", "audio/mp4a-latm") ?: "audio/mp4a-latm",
                sampleRate = audioObj?.optInt("sampleRate", 48000) ?: 48000,
                channels = audioObj?.optInt("channels", 2) ?: 2,
            )

            val tilesArr = root.getJSONArray("tiles")
            val tiles = ArrayList<AstvCoreTileInfo>(tilesArr.length())
            for (i in 0 until tilesArr.length()) {
                val t = tilesArr.getJSONObject(i)
                val trackId = t.optInt("trackId", i + 2)
                val spec = AstvCoreTileSpec(
                    id = t.getString("id"),
                    row = t.getInt("row"),
                    col = t.getInt("col"),
                    width = t.getInt("width"),
                    height = t.getInt("height"),
                    lonMinDeg = t.getDouble("lonMinDeg").toFloat(),
                    lonMaxDeg = t.getDouble("lonMaxDeg").toFloat(),
                    latMinDeg = t.getDouble("latMinDeg").toFloat(),
                    latMaxDeg = t.getDouble("latMaxDeg").toFloat(),
                    coreLonMinDeg = t.getDouble("coreLonMinDeg").toFloat(),
                    coreLonMaxDeg = t.getDouble("coreLonMaxDeg").toFloat(),
                    coreLatMinDeg = t.getDouble("coreLatMinDeg").toFloat(),
                    coreLatMaxDeg = t.getDouble("coreLatMaxDeg").toFloat(),
                    featherLeftDeg = t.optDouble("featherLeftDeg", 0.0).toFloat(),
                    featherRightDeg = t.optDouble("featherRightDeg", 0.0).toFloat(),
                    featherTopDeg = t.optDouble("featherTopDeg", 0.0).toFloat(),
                    featherBottomDeg = t.optDouble("featherBottomDeg", 0.0).toFloat(),
                    cubeFace = t.optInt("cubeFace", -1),
                )
                tiles += AstvCoreTileInfo(
                    spec = spec,
                    trackId = trackId,
                    midLonMinDeg = t.optDouble("midLonMinDeg", spec.lonMinDeg.toDouble()).toFloat(),
                    midLonMaxDeg = t.optDouble("midLonMaxDeg", spec.lonMaxDeg.toDouble()).toFloat(),
                    midLatMinDeg = t.optDouble("midLatMinDeg", spec.latMinDeg.toDouble()).toFloat(),
                    midLatMaxDeg = t.optDouble("midLatMaxDeg", spec.latMaxDeg.toDouble()).toFloat(),
                )
            }

            val activeCols = root.optInt("activeWindowCols", 2)
            val activeRows = root.optInt("activeWindowRows", 2)
            val maxSlots = root.optInt("maxActiveSlots", activeCols * activeRows).coerceIn(1, MAX_TILE_SLOTS)

            return AstvCoreHeader(
                version = version,
                flags = flags,
                title = root.optString("title", "ASTV Spatial Video"),
                projection = projection,
                stereoLayout = stereoLayout,
                sourceWidth = root.optInt("sourceWidth", 12288),
                sourceHeight = root.optInt("sourceHeight", 6144),
                fps = fpsNum.toFloat() / fpsDen.toFloat(),
                fpsNum = fpsNum,
                fpsDen = fpsDen,
                durationUs = durationUs,
                gopFrames = gopFrames.coerceAtLeast(1),
                gopCount = gopCount,
                trackCount = trackCount,
                gridCols = root.optInt("gridCols", 4),
                gridRows = root.optInt("gridRows", 3),
                activeWindowCols = activeCols,
                activeWindowRows = activeRows,
                maxActiveSlots = maxSlots,
                baseWidth = baseObj.getInt("width"),
                baseHeight = baseObj.getInt("height"),
                audio = audioCfg,
                tiles = tiles,
                codecConfigs = codecConfigs,
                gopBasePtsUs = gopBasePts,
                indexOffsets = offsets,
                indexSizes = sizes,
                indexFrameCounts = frameCounts,
                coverOffset = coverOffset,
                coverSize = coverSize,
                tileCoding = root.optString("tileCoding", TILE_CODING_RGB),
                residualGainHi = root.optDouble("residualGainHi", 0.65).toFloat(),
                residualGainMid = root.optDouble("residualGainMid", 0.24).toFloat(),
                colorTransfer = root.optString("colorTransfer", COLOR_TRANSFER_SDR_BT709),
                hdrPeakNits = root.optDouble("hdrPeakNits", 600.0).toFloat(),
                colorRange = root.optString("colorRange", COLOR_RANGE_LIMITED),
                baseProjection = baseObj.optString("projection", BASE_PROJ_EQUIRECT),
            )
        }
    }
}
