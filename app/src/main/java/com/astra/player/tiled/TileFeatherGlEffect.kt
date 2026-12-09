package com.astra.player.tiled

import android.content.Context
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
import android.opengl.GLES20
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import androidx.annotation.OptIn
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import com.astra.player.model.StereoLayout
import java.util.concurrent.CopyOnWriteArrayList

data class TileFeatherParams(
    val featherLeftUv: Float = 0f,
    val featherRightUv: Float = 0f,
    val featherBottomUv: Float = 0f,
    val featherTopUv: Float = 0f,
    val eyeSplitMode: Int = EYE_SPLIT_SBS,
    val enabled: Boolean = true,
) {
    companion object {
        const val EYE_SPLIT_FULL = 0
        const val EYE_SPLIT_SBS = 1
        const val EYE_SPLIT_TB = 2

        val DISABLED = TileFeatherParams(enabled = false)

        fun fromTile(
            tile: TiledTileSpec,
            stereoLayout: StereoLayout,
            enabled: Boolean,
        ): TileFeatherParams {
            val lonSpan = (tile.lonMaxDeg - tile.lonMinDeg).coerceAtLeast(1f)
            val latSpan = (tile.latMaxDeg - tile.latMinDeg).coerceAtLeast(1f)
            val splitMode = when (stereoLayout) {
                StereoLayout.SBS_LR, StereoLayout.SBS_RL -> EYE_SPLIT_SBS
                StereoLayout.TB_LR, StereoLayout.TB_RL -> EYE_SPLIT_TB
                StereoLayout.MONO, StereoLayout.MV_HEVC -> EYE_SPLIT_FULL
            }
            return TileFeatherParams(
                featherLeftUv = (tile.featherLeftDeg / lonSpan).coerceIn(0f, 0.45f),
                featherRightUv = (tile.featherRightDeg / lonSpan).coerceIn(0f, 0.45f),
                featherBottomUv = (tile.featherBottomDeg / latSpan).coerceIn(0f, 0.45f),
                featherTopUv = (tile.featherTopDeg / latSpan).coerceIn(0f, 0.45f),
                eyeSplitMode = splitMode,
                enabled = enabled,
            )
        }
    }
}

/**
 * Lightweight GPU fragment-shader effect for 12K/16K tiled VR180 patches:
 * 1. Clamps per-eye UV sampling coordinates 1.5 texels inward from eye boundaries so GPU
 *    bilinear filtering never bleeds across the SBS `u = 0.5` mid-seam (eliminating 1px
 *    colored border lines).
 * 2. Writes smoothstep per-border feathering directly into the output RGBA texture alpha channel
 *    so PICO Spatial SDK's `VideoMaterial(BlendingMode.TRANSPARENT)` blends adjacent tiles and
 *    the outer 4K base dome seamlessly without needing a pre-compiled ShaderGraph `.bundle`.
 */
@OptIn(UnstableApi::class)
class TileFeatherGlEffect(
    private val paramsProvider: () -> TileFeatherParams,
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        return TileFeatherShaderProgram(useHdr = useHdr, paramsProvider = paramsProvider)
    }
}

@OptIn(UnstableApi::class)
private class TileFeatherShaderProgram(
    useHdr: Boolean,
    private val paramsProvider: () -> TileFeatherParams,
) : BaseGlShaderProgram(useHdr, /* texturePoolCapacity = */ 1) {

    private var widthPx: Int = 3584
    private var heightPx: Int = 2304
    private var loggedFirstFrame = false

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
        return Size(widthPx, heightPx)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        val params = paramsProvider()

        GLES20.glDisable(GLES20.GL_BLEND)
        glProgram.use()
        glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
        glProgram.setFloatsUniform("uTexelSize", floatArrayOf(1f / widthPx, 1f / heightPx))
        glProgram.setFloatsUniform(
            "uFeather",
            floatArrayOf(
                params.featherLeftUv,
                params.featherRightUv,
                params.featherBottomUv,
                params.featherTopUv,
            ),
        )
        glProgram.setIntUniform("uEyeSplitMode", params.eyeSplitMode)
        glProgram.setFloatUniform("uFeatherEnabled", if (params.enabled) 1f else 0f)
        glProgram.bindAttributesAndUniforms()

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GlUtil.checkGlError()

        if (!loggedFirstFrame) {
            loggedFirstFrame = true
            Log.i(
                TAG,
                "Rendered feathered tile frame ${widthPx}x${heightPx} enabled=${params.enabled} " +
                    "feather=(${params.featherLeftUv},${params.featherRightUv},${params.featherBottomUv},${params.featherTopUv})",
            )
        }
    }

    override fun release() {
        super.release()
        glProgram.delete()
    }

    companion object {
        private const val TAG = "TileFeatherGL"

        private const val VERTEX_SHADER = """
            precision highp float;
            attribute vec4 aFramePosition;
            varying highp vec2 vTexSamplingCoord;
            void main() {
                gl_Position = aFramePosition;
                vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
            }
        """

        private const val FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uTexSampler;
            uniform vec2 uTexelSize;
            uniform vec4 uFeather;
            uniform int uEyeSplitMode;
            uniform float uFeatherEnabled;
            varying highp vec2 vTexSamplingCoord;

            void main() {
                float minU = 0.0;
                float maxU = 1.0;
                float minV = 0.0;
                float maxV = 1.0;
                float uEye = vTexSamplingCoord.x;
                float vEye = vTexSamplingCoord.y;
                float eyeTexelX = uTexelSize.x;
                float eyeTexelY = uTexelSize.y;

                if (uEyeSplitMode == 1) {
                    if (vTexSamplingCoord.x < 0.5) {
                        minU = 0.0;
                        maxU = 0.5;
                        uEye = vTexSamplingCoord.x * 2.0;
                    } else {
                        minU = 0.5;
                        maxU = 1.0;
                        uEye = (vTexSamplingCoord.x - 0.5) * 2.0;
                    }
                    eyeTexelX = uTexelSize.x * 2.0;
                } else if (uEyeSplitMode == 2) {
                    if (vTexSamplingCoord.y < 0.5) {
                        minV = 0.0;
                        maxV = 0.5;
                        vEye = vTexSamplingCoord.y * 2.0;
                    } else {
                        minV = 0.5;
                        maxV = 1.0;
                        vEye = (vTexSamplingCoord.y - 0.5) * 2.0;
                    }
                    eyeTexelY = uTexelSize.y * 2.0;
                }

                // Pull sampling 1.5 texels inward from eye boundaries to eliminate 1px SBS
                // mid-seam bleed and YUV 4:2:0 border chroma artifacts.
                float insetX = uTexelSize.x * 1.5;
                float insetY = uTexelSize.y * 1.5;
                vec2 safeUv = vec2(
                    clamp(vTexSamplingCoord.x, minU + insetX, maxU - insetX),
                    clamp(vTexSamplingCoord.y, minV + insetY, maxV - insetY)
                );
                vec3 rgb = texture2D(uTexSampler, safeUv).rgb;

                float alpha = 1.0;
                if (uFeatherEnabled > 0.5) {
                    float deadX = eyeTexelX * 2.0;
                    float deadY = eyeTexelY * 2.0;
                    if (uFeather.x > 0.001) {
                        alpha *= smoothstep(deadX, max(deadX + 0.001, uFeather.x), uEye);
                    }
                    if (uFeather.y > 0.001) {
                        alpha *= smoothstep(deadX, max(deadX + 0.001, uFeather.y), 1.0 - uEye);
                    }
                    if (uFeather.z > 0.001) {
                        alpha *= smoothstep(deadY, max(deadY + 0.001, uFeather.z), vEye);
                    }
                    if (uFeather.w > 0.001) {
                        alpha *= smoothstep(deadY, max(deadY + 0.001, uFeather.w), 1.0 - vEye);
                    }
                }

                gl_FragColor = vec4(rgb, clamp(alpha, 0.0, 1.0));
            }
        """
    }
}

/**
 * Lightweight [SurfaceHolder] wrapper for PICO [com.pico.spatial.core.ecs.resource.SurfaceRenderTexture]
 * so Media3's [androidx.media3.effect.FinalShaderProgramWrapper] receives positive output dimensions
 * when [TileFeatherGlEffect] is attached (instead of `Size.UNKNOWN (-1, -1)` from `setVideoSurface`).
 */
internal class TileSurfaceHolder(
    private val surface: Surface,
    initialWidth: Int,
    initialHeight: Int,
) : SurfaceHolder {
    private val callbacks = CopyOnWriteArrayList<SurfaceHolder.Callback>()
    private val frame = Rect(0, 0, initialWidth.coerceAtLeast(1), initialHeight.coerceAtLeast(1))

    fun updateFrameSize(width: Int, height: Int) {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        synchronized(frame) {
            if (frame.width() == w && frame.height() == h) return
            frame.set(0, 0, w, h)
        }
        for (cb in callbacks) {
            cb.surfaceChanged(this, PixelFormat.RGBA_8888, w, h)
        }
    }

    override fun addCallback(callback: SurfaceHolder.Callback) {
        callbacks.addIfAbsent(callback)
    }

    override fun removeCallback(callback: SurfaceHolder.Callback) {
        callbacks.remove(callback)
    }

    override fun isCreating(): Boolean = false

    @Deprecated("Deprecated in Java")
    override fun setType(type: Int) {}

    override fun setFixedSize(width: Int, height: Int) {
        updateFrameSize(width, height)
    }

    override fun setSizeFromLayout() {}

    override fun setFormat(format: Int) {}

    override fun setKeepScreenOn(screenOn: Boolean) {}

    override fun lockCanvas(): Canvas? = null

    override fun lockCanvas(dirty: Rect?): Canvas? = null

    override fun unlockCanvasAndPost(canvas: Canvas?) {}

    override fun getSurfaceFrame(): Rect = synchronized(frame) { Rect(frame) }

    override fun getSurface(): Surface = surface
}
