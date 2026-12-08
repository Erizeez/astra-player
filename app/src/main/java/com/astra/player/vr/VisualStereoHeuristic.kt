package com.astra.player.vr

import com.astra.player.model.AspectMode
import com.astra.player.model.DetectionSource
import com.astra.player.model.StereoLayout
import com.astra.player.model.VideoProjection
import com.astra.player.model.VrFormatDecision
import com.astra.player.model.VrFormatSpec
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * L3 Resolution / Aspect-Ratio + Lightweight Visual Stereo & Fisheye Heuristic.
 *
 * Operates on tiny 64x32 grayscale luminance buffers (2 KB total!) so it adds virtually zero CPU/RAM
 * overhead while accurately distinguishing untagged SBS vs TB 3D and circular Fisheye vs Equirectangular.
 */
object VisualStereoHeuristic {

    /**
     * Resolution and aspect-ratio fallback when neither metadata nor filename tags are available.
     */
    fun classifyByDimensions(width: Int, height: Int): VrFormatDecision? {
        if (width <= 0 || height <= 0) return null
        val aspect = width.toFloat() / height.toFloat()

        // Classic Full-SBS 3D cinema (e.g. 3840x1080 = 3.55, 3840x1600 = 2.40 is 21:9 CinemaScope so threshold >= 3.1)
        if (aspect >= 3.1f) {
            return VrFormatDecision(
                spec = VrFormatSpec(
                    projection = VideoProjection.FLAT,
                    stereoLayout = StereoLayout.SBS_LR,
                    aspectMode = AspectMode.FULL_FRAME,
                ),
                source = DetectionSource.VISUAL_HEURISTIC,
                confidence = 0.72f,
                reason = "超宽比例 ${width}x${height} (${String.format("%.2f", aspect)}:1) → 全宽 3D SBS",
            )
        }

        // Classic Full-TB 3D (e.g. 1920x2160 = 0.89)
        if (aspect in 0.80f..0.95f && height >= 1440) {
            return VrFormatDecision(
                spec = VrFormatSpec(
                    projection = VideoProjection.FLAT,
                    stereoLayout = StereoLayout.TB_LR,
                    aspectMode = AspectMode.FULL_FRAME,
                ),
                source = DetectionSource.VISUAL_HEURISTIC,
                confidence = 0.70f,
                reason = "超高比例 ${width}x${height} → 全高 3D 上下",
            )
        }

        // Classic 2:1 high-res VR frame (e.g. 3840x1920, 4096x2048, 5760x2880, 7680x3840, 8192x4096)
        if (abs(aspect - 2.0f) <= 0.04f && width >= 3840) {
            return VrFormatDecision(
                spec = VrFormatSpec(
                    projection = VideoProjection.EQUIRECT_180,
                    stereoLayout = StereoLayout.SBS_LR,
                    aspectMode = AspectMode.AUTO,
                ),
                source = DetectionSource.VISUAL_HEURISTIC,
                confidence = 0.62f,
                reason = "高分辨率 2:1 画幅 (${width}x${height}) → VR 180° SBS",
            )
        }

        // Classic 1:1 high-res 360 TB frame (e.g. 3840x3840, 4096x4096)
        if (abs(aspect - 1.0f) <= 0.04f && width >= 2880) {
            return VrFormatDecision(
                spec = VrFormatSpec(
                    projection = VideoProjection.EQUIRECT_360,
                    stereoLayout = StereoLayout.TB_LR,
                    aspectMode = AspectMode.AUTO,
                ),
                source = DetectionSource.VISUAL_HEURISTIC,
                confidence = 0.65f,
                reason = "高分辨率 1:1 画幅 (${width}x${height}) → VR 360° 上下 3D",
            )
        }

        return null
    }

    /**
     * Analyzes a downsampled grayscale frame ([frameW] x [frameH], luminance values in 0..255)
     * to detect stereo packing (SBS vs TB) via Normalized Cross-Correlation (NCC) and circular
     * Fisheye lens masking via corner-vs-center brightness ratio.
     */
    fun analyzeGrayscaleFrame(
        luma: FloatArray,
        frameW: Int,
        frameH: Int,
        originalWidth: Int,
        originalHeight: Int,
    ): VrFormatDecision? {
        if (luma.size < frameW * frameH || frameW < 16 || frameH < 16) return null

        // Skip near-black intro frames
        var meanLuma = 0.0
        for (i in 0 until frameW * frameH) meanLuma += luma[i]
        meanLuma /= (frameW * frameH)
        if (meanLuma < 12.0) return null

        val halfW = frameW / 2
        val halfH = frameH / 2

        val sbsNcc = computeHalfNcc(
            luma, frameW,
            x1 = 0, y1 = 0,
            x2 = halfW, y2 = 0,
            w = halfW, h = frameH,
        )
        val tbNcc = computeHalfNcc(
            luma, frameW,
            x1 = 0, y1 = 0,
            x2 = 0, y2 = halfH,
            w = frameW, h = halfH,
        )

        val aspect = if (originalHeight > 0) originalWidth.toFloat() / originalHeight.toFloat() else 1.77f

        if (sbsNcc >= 0.72f && sbsNcc - tbNcc >= 0.18f) {
            val isFisheye = detectCircularFisheye(luma, frameW, x0 = 0, y0 = 0, w = halfW, h = frameH)
            val projection = when {
                isFisheye -> VideoProjection.FISHEYE_180
                abs(aspect - 2.0f) <= 0.08f && originalWidth >= 2560 -> VideoProjection.EQUIRECT_180
                else -> VideoProjection.FLAT
            }
            return VrFormatDecision(
                spec = VrFormatSpec(
                    projection = projection,
                    stereoLayout = StereoLayout.SBS_LR,
                    aspectMode = if (aspect >= 3.1f) AspectMode.FULL_FRAME else AspectMode.AUTO,
                ),
                source = DetectionSource.VISUAL_HEURISTIC,
                confidence = 0.80f,
                reason = "首帧左右相似度 NCC=${String.format("%.2f", sbsNcc)}${if (isFisheye) " + 圆形鱼眼暗角" else ""}",
            )
        }

        if (tbNcc >= 0.72f && tbNcc - sbsNcc >= 0.18f) {
            val projection = if (abs(aspect - 1.0f) <= 0.08f && originalWidth >= 2560) {
                VideoProjection.EQUIRECT_360
            } else {
                VideoProjection.FLAT
            }
            return VrFormatDecision(
                spec = VrFormatSpec(
                    projection = projection,
                    stereoLayout = StereoLayout.TB_LR,
                    aspectMode = if (aspect <= 1.0f && projection == VideoProjection.FLAT) AspectMode.FULL_FRAME else AspectMode.AUTO,
                ),
                source = DetectionSource.VISUAL_HEURISTIC,
                confidence = 0.80f,
                reason = "首帧上下相似度 NCC=${String.format("%.2f", tbNcc)}",
            )
        }

        return null
    }

    private fun computeHalfNcc(
        luma: FloatArray,
        stride: Int,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        w: Int,
        h: Int,
    ): Float {
        var sum1 = 0.0
        var sum2 = 0.0
        val count = (w * h).toDouble()
        for (y in 0 until h) {
            val r1 = (y1 + y) * stride + x1
            val r2 = (y2 + y) * stride + x2
            for (x in 0 until w) {
                sum1 += luma[r1 + x]
                sum2 += luma[r2 + x]
            }
        }
        val m1 = sum1 / count
        val m2 = sum2 / count

        var num = 0.0
        var den1 = 0.0
        var den2 = 0.0
        for (y in 0 until h) {
            val r1 = (y1 + y) * stride + x1
            val r2 = (y2 + y) * stride + x2
            for (x in 0 until w) {
                val d1 = luma[r1 + x] - m1
                val d2 = luma[r2 + x] - m2
                num += d1 * d2
                den1 += d1 * d1
                den2 += d2 * d2
            }
        }
        val denom = sqrt(den1 * den2)
        return if (denom < 1e-6) 0f else (num / denom).toFloat()
    }

    private fun detectCircularFisheye(
        luma: FloatArray,
        stride: Int,
        x0: Int,
        y0: Int,
        w: Int,
        h: Int,
    ): Boolean {
        val cx = w * 0.5f
        val cy = h * 0.5f
        val rRef = minOf(cx, cy)
        if (rRef < 4f) return false

        var cornerSum = 0.0
        var cornerCnt = 0
        var centerSum = 0.0
        var centerCnt = 0

        for (y in 0 until h) {
            val row = (y0 + y) * stride + x0
            val dy = (y + 0.5f - cy) / rRef
            for (x in 0 until w) {
                val dx = (x + 0.5f - cx) / rRef
                val dist2 = dx * dx + dy * dy
                val v = luma[row + x]
                if (dist2 >= 1.15f) {
                    cornerSum += v
                    cornerCnt++
                } else if (dist2 <= 0.45f) {
                    centerSum += v
                    centerCnt++
                }
            }
        }
        if (cornerCnt == 0 || centerCnt == 0) return false
        val cornerMean = cornerSum / cornerCnt
        val centerMean = centerSum / centerCnt
        return cornerMean < 8.5 && centerMean > 32.0
    }
}
