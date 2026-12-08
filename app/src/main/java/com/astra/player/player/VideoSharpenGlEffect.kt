package com.astra.player.player

import android.content.Context
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import com.astra.player.model.StereoLayout

enum class SharpenEyeBounds(
    val leftMinU: Float,
    val leftMaxU: Float,
    val rightMinU: Float,
    val rightMaxU: Float,
    val bottomMinV: Float,
    val bottomMaxV: Float,
    val topMinV: Float,
    val topMaxV: Float,
) {
    /** Standard full-frame 2D or mono panoramic frame. */
    FULL(0f, 1f, 0f, 1f, 0f, 1f, 0f, 1f),

    /** Side-by-side stereo: isolate left (0..0.5) and right (0.5..1) halves when sampling 3x3 neighbors. */
    SBS(0f, 0.5f, 0.5f, 1f, 0f, 1f, 0f, 1f),

    /** Top-bottom stereo: isolate bottom (0..0.5) and top (0.5..1) halves when sampling 3x3 neighbors. */
    TB(0f, 1f, 0f, 1f, 0f, 0.5f, 0.5f, 1f),
    ;

    companion object {
        fun fromStereoLayout(layout: StereoLayout): SharpenEyeBounds = when (layout) {
            StereoLayout.SBS_LR, StereoLayout.SBS_RL -> SBS
            StereoLayout.TB_LR, StereoLayout.TB_RL -> TB
            StereoLayout.MONO, StereoLayout.MV_HEVC -> FULL
        }
    }
}

data class VideoEnhanceRuntimeParams(
    val sharpenStrength: Float = DEFAULT_SHARPEN_STRENGTH,
    val contrastBoost: Float = DEFAULT_CONTRAST_BOOST,
    val saturationBoost: Float = DEFAULT_SATURATION_BOOST,
    val eyeBounds: SharpenEyeBounds = SharpenEyeBounds.FULL,
) {
    companion object {
        const val DEFAULT_SHARPEN_STRENGTH = 0.45f
        const val DEFAULT_CONTRAST_BOOST = 0.06f
        const val DEFAULT_SATURATION_BOOST = 1.04f
    }
}

/**
 * Contrast-Adaptive Sharpening (CAS-style) + subtle clarity GL effect for Media3 ExoPlayer.
 * Only attached when explicitly enabled by the user (defaults to OFF so hardware MediaCodec
 * renders zero-copy directly to SurfaceRenderTexture).
 */
@OptIn(UnstableApi::class)
class VideoSharpenGlEffect(
    private val paramsProvider: () -> VideoEnhanceRuntimeParams,
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        return VideoSharpenShaderProgram(useHdr = useHdr, paramsProvider = paramsProvider)
    }

    companion object {
        fun clampHalfFrameUv(u: Float, v: Float, bounds: SharpenEyeBounds): Pair<Float, Float> {
            val minU = if (bounds == SharpenEyeBounds.SBS && u >= 0.5f) bounds.rightMinU else bounds.leftMinU
            val maxU = if (bounds == SharpenEyeBounds.SBS && u >= 0.5f) bounds.rightMaxU else bounds.leftMaxU
            val minV = if (bounds == SharpenEyeBounds.TB && v >= 0.5f) bounds.topMinV else bounds.bottomMinV
            val maxV = if (bounds == SharpenEyeBounds.TB && v >= 0.5f) bounds.topMaxV else bounds.bottomMaxV
            return u.coerceIn(minU, maxU) to v.coerceIn(minV, maxV)
        }
    }
}

@OptIn(UnstableApi::class)
private class VideoSharpenShaderProgram(
    useHdr: Boolean,
    private val paramsProvider: () -> VideoEnhanceRuntimeParams,
) : BaseGlShaderProgram(useHdr, /* texturePoolCapacity = */ 1) {

    private var widthPx: Int = 1920
    private var heightPx: Int = 1080
    private val glProgram: GlProgram = GlProgram(VERTEX_SHADER, FRAGMENT_SHADER).apply {
        setBufferAttribute(
            "aFramePosition",
            GlUtil.getNormalizedCoordinateBounds(),
            GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
        )
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        widthPx = inputWidth.coerceAtLeast(1)
        heightPx = inputHeight.coerceAtLeast(1)
        android.util.Log.i("AstraSharpenGL", "Configured sharpen GLSL program ${widthPx}x${heightPx}")
        return Size(widthPx, heightPx)
    }

    private var loggedFirstFrame = false

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        val params = paramsProvider()
        val strength = params.sharpenStrength.coerceIn(0f, 1f)
        val contrast = 1.0f + params.contrastBoost.coerceIn(0f, 0.35f) * strength
        val saturation = 1.0f + (params.saturationBoost - 1.0f).coerceIn(-0.2f, 0.4f) * strength
        val eyeSplitMode = when (params.eyeBounds) {
            SharpenEyeBounds.FULL -> 0
            SharpenEyeBounds.SBS -> 1
            SharpenEyeBounds.TB -> 2
        }

        glProgram.use()
        glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
        glProgram.setFloatsUniform("uTexelSize", floatArrayOf(1f / widthPx, 1f / heightPx))
        glProgram.setFloatUniform("uSharpness", strength * 1.15f)
        glProgram.setFloatUniform("uContrast", contrast)
        glProgram.setFloatUniform("uSaturation", saturation)
        glProgram.setIntUniform("uEyeSplitMode", eyeSplitMode)
        glProgram.bindAttributesAndUniforms()

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GlUtil.checkGlError()
        if (!loggedFirstFrame) {
            loggedFirstFrame = true
            android.util.Log.i("AstraSharpenGL", "Rendered sharpened frame (${widthPx}x${heightPx}, strength=$strength)")
        }
    }

    override fun release() {
        super.release()
        glProgram.delete()
    }

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec4 aFramePosition;
            varying vec2 vTexSamplingCoord;
            void main() {
                gl_Position = aFramePosition;
                vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
            }
        """

        // Contrast-Adaptive 4-neighbor sharpening with stereo-seam UV clamping (SBS / TB safe).
        private const val FRAGMENT_SHADER = """
            precision mediump float;
            uniform sampler2D uTexSampler;
            uniform vec2 uTexelSize;
            uniform float uSharpness;
            uniform float uContrast;
            uniform float uSaturation;
            uniform int uEyeSplitMode;
            varying vec2 vTexSamplingCoord;

            vec2 clampEyeUv(vec2 uv) {
                float minU = 0.0;
                float maxU = 1.0;
                float minV = 0.0;
                float maxV = 1.0;
                if (uEyeSplitMode == 1) {
                    if (vTexSamplingCoord.x < 0.5) {
                        maxU = 0.5 - uTexelSize.x;
                    } else {
                        minU = 0.5 + uTexelSize.x;
                    }
                } else if (uEyeSplitMode == 2) {
                    if (vTexSamplingCoord.y < 0.5) {
                        maxV = 0.5 - uTexelSize.y;
                    } else {
                        minV = 0.5 + uTexelSize.y;
                    }
                }
                return vec2(clamp(uv.x, minU, maxU), clamp(uv.y, minV, maxV));
            }

            void main() {
                vec4 center = texture2D(uTexSampler, vTexSamplingCoord);
                if (uSharpness <= 0.001) {
                    gl_FragColor = center;
                    return;
                }
                vec3 n = texture2D(uTexSampler, clampEyeUv(vTexSamplingCoord + vec2(0.0, uTexelSize.y))).rgb;
                vec3 s = texture2D(uTexSampler, clampEyeUv(vTexSamplingCoord - vec2(0.0, uTexelSize.y))).rgb;
                vec3 e = texture2D(uTexSampler, clampEyeUv(vTexSamplingCoord + vec2(uTexelSize.x, 0.0))).rgb;
                vec3 w = texture2D(uTexSampler, clampEyeUv(vTexSamplingCoord - vec2(uTexelSize.x, 0.0))).rgb;
                vec3 c = center.rgb;

                vec3 minRgb = min(c, min(min(n, s), min(e, w)));
                vec3 maxRgb = max(c, max(max(n, s), max(e, w)));
                vec3 blur = (n + s + e + w) * 0.25;
                vec3 detail = c - blur;

                // Dampen sharpening in already extreme contrast edges to prevent ringing/halos
                vec3 localRange = maxRgb - minRgb;
                vec3 damp = clamp(1.0 - localRange * 0.65, 0.25, 1.0);
                vec3 sharpened = clamp(c + detail * (uSharpness * damp), 0.0, 1.0);

                // Gentle contrast & vibrance lift
                vec3 contrasted = clamp((sharpened - 0.5) * uContrast + 0.5, 0.0, 1.0);
                float luma = dot(contrasted, vec3(0.2126, 0.7152, 0.0722));
                vec3 finalRgb = clamp(mix(vec3(luma), contrasted, uSaturation), 0.0, 1.0);

                gl_FragColor = vec4(finalRgb, center.a);
            }
        """
    }
}
