package com.astra.player.astv

import com.astra.player.model.StereoLayout
import com.astra.player.model.VideoProjection
import com.astra.player.tiled.TiledBaseSpec
import com.astra.player.tiled.TiledManifest
import com.astra.player.tiled.TiledTileSpec
import com.astra.player.vfs.RandomAccessMediaStream
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class AstvFrame(
    val ptsUs: Long,
    val isKeyFrame: Boolean,
    val data: ByteArray,
)

data class AstvAudioConfig(
    val present: Boolean,
    val mime: String,
    val sampleRate: Int,
    val channels: Int,
)

data class AstvTileInfo(
    val spec: TiledTileSpec,
    val trackId: Int,
    val midLonMinDeg: Float = spec.lonMinDeg,
    val midLonMaxDeg: Float = spec.lonMaxDeg,
    val midLatMinDeg: Float = spec.latMinDeg,
    val midLatMaxDeg: Float = spec.latMaxDeg,
) {
    /** Builds the 2x-wider concentric Mid-Ring patch spec (22.76 PPD) carried by U+V in Laplacian mode. */
    fun toMidRingSpec(): TiledTileSpec = spec.copy(
        id = "${spec.id}_mid",
        height = (spec.height / 2).coerceAtLeast(256),
        lonMinDeg = midLonMinDeg,
        lonMaxDeg = midLonMaxDeg,
        latMinDeg = midLatMinDeg,
        latMaxDeg = midLatMaxDeg,
        featherLeftDeg = 7.5f,
        featherRightDeg = 7.5f,
        featherTopDeg = if (spec.cubeFace >= 0) spec.featherTopDeg else if (midLatMaxDeg >= 89.5f) 0f else 6.0f,
        featherBottomDeg = if (spec.cubeFace >= 0) spec.featherBottomDeg else if (midLatMinDeg <= -89.5f) 0f else 6.0f,
    )
}

/**
 * In-memory parsed ASTV v1 container header + global 64-bit GOP index table.
 * Once opened (1 small sequential read at playback start), every GOP/tile lookup is O(1) in RAM.
 */
class AstvFileHeader(
    val version: Int,
    val flags: Int,
    val title: String,
    val projection: VideoProjection,
    val stereoLayout: StereoLayout,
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
    val audio: AstvAudioConfig,
    val tiles: List<AstvTileInfo>,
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
    val isEac: Boolean
        get() = tiles.any { it.spec.cubeFace >= 0 }
    val isHlg: Boolean
        get() = colorTransfer.equals(COLOR_TRANSFER_HLG_BT2020, ignoreCase = true)
    val isPq: Boolean
        get() = colorTransfer.equals(COLOR_TRANSFER_PQ_BT2020, ignoreCase = true)
    val isHdr: Boolean
        get() = isHlg || isPq
    val tileById: Map<String, AstvTileInfo> = tiles.associateBy { it.spec.id }

    fun chunkOffset(gopIdx: Int, trackId: Int): Long = indexOffsets[gopIdx * trackCount + trackId]
    fun chunkSize(gopIdx: Int, trackId: Int): Int = indexSizes[gopIdx * trackCount + trackId]
    fun chunkFrameCount(gopIdx: Int, trackId: Int): Int = indexFrameCounts[gopIdx * trackCount + trackId]

    fun findGopForPts(ptsUs: Long): Int {
        if (gopCount <= 1) return 0
        val clamped = ptsUs.coerceAtLeast(0L)
        var lo = 0
        var hi = gopCount - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (gopBasePtsUs[mid] <= clamped) lo = mid else hi = mid - 1
        }
        return lo
    }

    fun toTiledManifest(): TiledManifest = TiledManifest(
        schemaVersion = version,
        format = "astv-v$version",
        title = title,
        projection = projection,
        stereoLayout = stereoLayout,
        sourceWidth = sourceWidth,
        sourceHeight = sourceHeight,
        fps = fps,
        durationSec = durationUs / 1_000_000f,
        gopFrames = gopFrames,
        gridCols = gridCols,
        gridRows = gridRows,
        activeWindowCols = activeWindowCols,
        activeWindowRows = activeWindowRows,
        base = TiledBaseSpec(file = "astv://base", width = baseWidth, height = baseHeight),
        tiles = tiles.map { it.spec },
    )

    companion object {
        const val ASTV_EXTENSION = "astv"
        const val TILE_CODING_RGB = "rgb"
        const val TILE_CODING_LAPLACIAN_YUV_V1 = "laplacian_yuv_v1"
        const val TILE_CODING_LAPLACIAN_YUV_V2 = "laplacian_yuv_v2"
        const val TILE_CODING_LAPLACIAN_YUV_V3 = "laplacian_yuv_v3"
        const val COLOR_TRANSFER_SDR_BT709 = "sdr_bt709"
        const val COLOR_TRANSFER_HLG_BT2020 = "hlg_bt2020"
        const val COLOR_TRANSFER_PQ_BT2020 = "pq_bt2020"
        const val TRACK_AUDIO = 0
        const val TRACK_BASE_VIDEO = 1
        const val HEADER_BYTES = 96
        const val FRAME_HEADER_BYTES = 16
        const val INDEX_ENTRY_BYTES = 16
        const val COALESCE_GAP_BYTES = 256 * 1024L // Merge SMB/VFS reads when gap <= 256 KB
        const val MAX_COALESCED_READ_BYTES = 8 * 1024 * 1024 // 8 MB cap per single read

        fun isAstvName(name: String): Boolean = name.lowercase().endsWith(".astv")

        @Throws(IOException::class)
        fun readExact(stream: RandomAccessMediaStream, offset: Long, dst: ByteArray, dstOffset: Int, length: Int) {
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
        fun readEmbeddedCover(stream: RandomAccessMediaStream): ByteArray? {
            val preamble = ByteArray(HEADER_BYTES)
            readExact(stream, 0L, preamble, 0, HEADER_BYTES)
            val bb = ByteBuffer.wrap(preamble).order(ByteOrder.LITTLE_ENDIAN)
            if (bb.get() != 'A'.code.toByte() || bb.get() != 'S'.code.toByte() ||
                bb.get() != 'T'.code.toByte() || bb.get() != 'V'.code.toByte()
            ) {
                return null
            }
            bb.position(20)
            val coverOff = bb.long
            val coverSz = bb.int
            if (coverOff <= 0L || coverSz <= 0 || coverSz > 4 * 1024 * 1024) return null
            val jpg = ByteArray(coverSz)
            readExact(stream, coverOff, jpg, 0, coverSz)
            return jpg
        }

        @Throws(IOException::class)
        fun open(stream: RandomAccessMediaStream): AstvFileHeader {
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

            // Single sequential read covering metadata + cover? Skip cover bytes to stay fast!
            val metaBytes = ByteArray(metaSize)
            readExact(stream, metaOffset, metaBytes, 0, metaSize)
            val root = JSONObject(String(metaBytes, Charsets.UTF_8))

            // Read codec configs (VPS/SPS/PPS + AAC ASC)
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

            // Read full global GOP index in 1 single sequential read!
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
                "EQUIRECT_360", "EAC_360" -> VideoProjection.EQUIRECT_360
                else -> VideoProjection.EQUIRECT_180
            }
            val stereoLayout = when (root.optString("stereoLayout", "SBS_LR").uppercase()) {
                "SBS_LR" -> StereoLayout.SBS_LR
                "SBS_RL" -> StereoLayout.SBS_RL
                "TB_LR" -> StereoLayout.TB_LR
                "TB_RL" -> StereoLayout.TB_RL
                "MONO" -> StereoLayout.MONO
                else -> StereoLayout.SBS_LR
            }

            val baseObj = root.getJSONObject("base")
            val audioObj = root.optJSONObject("audio")
            val audioCfg = AstvAudioConfig(
                present = audioObj?.optBoolean("present", false) == true,
                mime = audioObj?.optString("mime", "audio/mp4a-latm") ?: "audio/mp4a-latm",
                sampleRate = audioObj?.optInt("sampleRate", 48000) ?: 48000,
                channels = audioObj?.optInt("channels", 2) ?: 2,
            )

            val tilesArr = root.getJSONArray("tiles")
            val tiles = ArrayList<AstvTileInfo>(tilesArr.length())
            for (i in 0 until tilesArr.length()) {
                val t = tilesArr.getJSONObject(i)
                val trackId = t.optInt("trackId", i + 2)
                val spec = TiledTileSpec(
                    id = t.getString("id"),
                    row = t.getInt("row"),
                    col = t.getInt("col"),
                    file = "astv://track/$trackId",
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
                tiles += AstvTileInfo(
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
            val maxSlots = root.optInt("maxActiveSlots", activeCols * activeRows).coerceIn(1, AstvNativeEngine.MAX_TILE_SLOTS)

            return AstvFileHeader(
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
            )
        }
    }

    /**
     * Reads all requested tracks for [gopIdx] using offset-sorted coalesced sequential reads:
     * adjacent track chunks separated by <= 256 KB are merged into 1 single SMB/VFS `readAt()` call!
     */
    @Throws(IOException::class)
    fun readCoalescedGopTracks(
        stream: RandomAccessMediaStream,
        gopIdx: Int,
        trackIds: Collection<Int>,
    ): Map<Int, List<AstvFrame>> {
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

        val result = HashMap<Int, List<AstvFrame>>(reqs.size)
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
                val frames = parseTrackFrames(spanBuf, relStart, r.size, r.frameCount)
                result[r.trackId] = frames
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
    ): List<AstvFrame> {
        val frames = ArrayList<AstvFrame>(expectedCount)
        val bb = ByteBuffer.wrap(buf, startPos, byteSize).order(ByteOrder.LITTLE_ENDIAN)
        val limit = startPos + byteSize
        while (frames.size < expectedCount && bb.position() + FRAME_HEADER_BYTES <= limit) {
            val ptsUs = bb.long
            val frameLen = bb.int
            val frameFlags = bb.int
            if (frameLen < 0 || bb.position() + frameLen > limit) break
            val payload = ByteArray(frameLen)
            bb.get(payload)
            frames += AstvFrame(
                ptsUs = ptsUs,
                isKeyFrame = (frameFlags and 1) != 0,
                data = payload,
            )
        }
        return frames
    }
}
