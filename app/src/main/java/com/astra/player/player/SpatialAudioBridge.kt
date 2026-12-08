package com.astra.player.player

import android.content.Context
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackProvider
import com.pico.spatial.audio.SpatialAudioTrackExtension
import com.pico.spatial.audio.SpatialAudioTrackExtension.SpatialAudioMode
import com.pico.spatial.core.ecs.Entity

enum class AstraSpatialAudioMode(val label: String, val description: String) {
    AUTO("智能声场（推荐）", "立体声/双耳VR原声道分离直出；5.1/7.1环绕与4声道+Ambisonics自动开启空间声场"),
    OBJECT("银幕单点声源", "将声音固定在正前方画面位置（SDK 会将立体声混为单声道点声源，VR视频不建议开启）"),
    AMBISONICS("全景声 (Ambisonics)", "头部追踪球谐全景声场（适用 4 声道及以上全景声片源）"),
    OFF("原生声道直出", "关闭空间音频渲染，按原始左右/多声道无损输出"),
}

data class ResolvedSpatialAudioConfig(
    val enabled: Boolean,
    val sdkMode: SpatialAudioMode,
    val isAmbisonic: Boolean,
    val fallbackReason: String? = null,
)

/**
 * Bridges Media3 [DefaultAudioSink] [AudioTrack] creation with PICO OS 6
 * [SpatialAudioTrackExtension], giving Astra Player zero-drift spatial audio and
 * head-tracked Ambisonics without replacing ExoPlayer A/V sync.
 */
@OptIn(UnstableApi::class)
class SpatialAudioBridge(
    private val appContext: Context,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val extension = SpatialAudioTrackExtension()

    @Volatile
    private var desiredMode: AstraSpatialAudioMode = AstraSpatialAudioMode.AUTO

    @Volatile
    private var detectedChannelCount: Int = 2

    @Volatile
    private var currentTitleOrUri: String = ""

    @Volatile
    private var activeEntity: Entity? = null

    @Volatile
    private var activeAudioTrack: AudioTrack? = null

    @Volatile
    private var lastAttachedTrack: AudioTrack? = null

    @Volatile
    private var lastAttachedEntity: Entity? = null

    @Volatile
    private var lastAppliedConfig: ResolvedSpatialAudioConfig? = null

    fun createAudioTrackProvider(): DefaultAudioSink.AudioTrackProvider {
        return object : DefaultAudioSink.AudioTrackProvider {
            override fun getAudioTrack(
                audioTrackConfig: AudioSink.AudioTrackConfig,
                audioAttributes: AudioAttributes,
                audioSessionId: Int,
            ): AudioTrack {
                detectedChannelCount = Integer.bitCount(audioTrackConfig.channelConfig).coerceAtLeast(1)
                val resolved = currentResolvedConfig()
                val delegate = object : DefaultAudioTrackProvider() {
                    override fun customizeAudioTrackBuilder(
                        audioTrackBuilder: AudioTrack.Builder,
                    ): AudioTrack.Builder {
                        // Only attach SpatialAudioTrackExtension when spatial rendering (AMBIENT/OBJECT)
                        // is actually requested; CHANNEL / OFF stays pure native Android AudioTrack so
                        // stereo & binaural VR L/R channel separation is never collapsed into mono.
                        if (resolved.enabled && resolved.sdkMode != SpatialAudioMode.CHANNEL) {
                            runCatching {
                                extension.spatialAudioTrackExtensionConfig(
                                    mode = resolved.sdkMode,
                                    isAmbisonic = resolved.isAmbisonic,
                                    builder = audioTrackBuilder,
                                )
                            }.onFailure { err ->
                                Log.w(TAG, "spatialAudioTrackExtensionConfig failed: ${err.message}")
                            }
                        }
                        return audioTrackBuilder
                    }
                }
                val track = delegate.getAudioTrack(audioTrackConfig, audioAttributes, audioSessionId)
                activeAudioTrack = track
                lastAppliedConfig = resolved
                mainHandler.post { attachTrackToCurrentTarget(track, resolved) }
                return track
            }
        }
    }

    fun updateMediaContext(channelCount: Int, titleOrUri: String) {
        if (channelCount > 0) detectedChannelCount = channelCount
        currentTitleOrUri = titleOrUri
    }

    fun setActiveEntity(entity: Entity?) {
        activeEntity = entity
        val track = activeAudioTrack ?: return
        if (track.state != AudioTrack.STATE_INITIALIZED) return
        val resolved = lastAppliedConfig ?: currentResolvedConfig()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            attachTrackToCurrentTarget(track, resolved)
        } else {
            mainHandler.post { attachTrackToCurrentTarget(track, resolved) }
        }
    }

    /**
     * Updates user mode. Returns true if an existing AudioTrack builder topology changed
     * (e.g., switching between OBJECT and AMBISONICS) and caller should re-prepare player audio.
     */
    fun setMode(mode: AstraSpatialAudioMode): Boolean {
        desiredMode = mode
        val next = currentResolvedConfig()
        val prev = lastAppliedConfig
        val track = activeAudioTrack
        if (track == null || track.state != AudioTrack.STATE_INITIALIZED || prev == null) {
            lastAppliedConfig = next
            return false
        }
        val topologyChanged = prev.enabled != next.enabled ||
            prev.sdkMode != next.sdkMode ||
            prev.isAmbisonic != next.isAmbisonic
        if (!topologyChanged) {
            lastAppliedConfig = next
            return false
        }
        if (!next.enabled || next.sdkMode == SpatialAudioMode.CHANNEL) {
            lastAttachedTrack = null
            lastAttachedEntity = null
            if (Looper.myLooper() == Looper.getMainLooper()) {
                runCatching { extension.release() }
            } else {
                mainHandler.post { runCatching { extension.release() } }
            }
        }
        lastAppliedConfig = next
        return true
    }

    fun currentResolvedConfig(): ResolvedSpatialAudioConfig = resolveSdkConfig(
        mode = desiredMode,
        channelCount = detectedChannelCount,
        titleOrUri = currentTitleOrUri,
    )

    fun release() {
        activeAudioTrack = null
        lastAttachedTrack = null
        lastAttachedEntity = null
        lastAppliedConfig = null
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching { extension.release() }
        } else {
            mainHandler.post { runCatching { extension.release() } }
        }
    }

    private fun attachTrackToCurrentTarget(track: AudioTrack, resolved: ResolvedSpatialAudioConfig) {
        if (track.state != AudioTrack.STATE_INITIALIZED) return
        if (!resolved.enabled || resolved.sdkMode == SpatialAudioMode.CHANNEL) {
            if (lastAttachedTrack != null || lastAttachedEntity != null) {
                runCatching { extension.release() }
                lastAttachedEntity = null
                lastAttachedTrack = null
            }
            Log.i(TAG, "Using native channel-based AudioTrack (channels=$detectedChannelCount, full L/R separation)")
            return
        }
        val entity = activeEntity ?: return
        runCatching {
            if (lastAttachedEntity !== entity || lastAttachedTrack !== track) {
                extension.attachToEntityWithAudioTrack(entity, track)
                lastAttachedEntity = entity
                lastAttachedTrack = track
            }
            val enabledOk = extension.enableSpatialAudio(true, track)
            Log.i(
                TAG,
                "Attached spatial AudioTrack entity=${entity.getName()} " +
                    "mode=${resolved.sdkMode} ambisonic=${resolved.isAmbisonic} enabled=${resolved.enabled} ok=$enabledOk",
            )
        }.onFailure { err ->
            Log.w(TAG, "attachTrackToCurrentTarget failed: ${err.message}")
        }
    }

    companion object {
        private const val TAG = "AstraSpatialAudio"

        private val AMBISONICS_HINT_REGEX = Regex(
            "(^|[^a-z0-9])(ambix|ambi|ambisonic|ambisonics|foa|soa|bformat|sn3d|acn|tbe)([^a-z0-9]|$)",
            RegexOption.IGNORE_CASE,
        )

        fun resolveSdkConfig(
            mode: AstraSpatialAudioMode,
            channelCount: Int,
            titleOrUri: String,
        ): ResolvedSpatialAudioConfig = when (mode) {
            AstraSpatialAudioMode.OFF -> ResolvedSpatialAudioConfig(
                enabled = false,
                sdkMode = SpatialAudioMode.CHANNEL,
                isAmbisonic = false,
            )

            AstraSpatialAudioMode.OBJECT -> ResolvedSpatialAudioConfig(
                enabled = true,
                sdkMode = SpatialAudioMode.OBJECT,
                isAmbisonic = false,
                fallbackReason = if (channelCount >= 2) {
                    "提示：银幕单点声源会将 ${channelCount} 声道混为单点（VR 立体声/双耳建议用「智能声场」或「原生声道直出」）"
                } else {
                    null
                },
            )

            AstraSpatialAudioMode.AMBISONICS -> {
                if (channelCount >= 4) {
                    ResolvedSpatialAudioConfig(
                        enabled = true,
                        sdkMode = SpatialAudioMode.AMBIENT,
                        isAmbisonic = true,
                    )
                } else {
                    ResolvedSpatialAudioConfig(
                        enabled = false,
                        sdkMode = SpatialAudioMode.CHANNEL,
                        isAmbisonic = false,
                        fallbackReason = "当前音轨仅 $channelCount 声道（不足 4 声道），已回退原生声道输出",
                    )
                }
            }

            AstraSpatialAudioMode.AUTO -> {
                val hasAmbiHint = AMBISONICS_HINT_REGEX.containsMatchIn(titleOrUri)
                when {
                    // 4ch+ Ambisonics (FOA/SOA): head-tracked spherical audio
                    hasAmbiHint && channelCount >= 4 -> ResolvedSpatialAudioConfig(
                        enabled = true,
                        sdkMode = SpatialAudioMode.AMBIENT,
                        isAmbisonic = true,
                    )
                    // 5.1 / 7.1 multichannel surround: orientation-aware ambient mixing (never mono point downmix)
                    channelCount >= 6 -> ResolvedSpatialAudioConfig(
                        enabled = true,
                        sdkMode = SpatialAudioMode.AMBIENT,
                        isAmbisonic = false,
                    )
                    // Stereo / Binaural VR / 1–4ch standard tracks: native CHANNEL output to preserve full L/R separation
                    // (PICO SDK OBJECT mode downmixes stereo/multichannel into a mono point source)
                    else -> ResolvedSpatialAudioConfig(
                        enabled = false,
                        sdkMode = SpatialAudioMode.CHANNEL,
                        isAmbisonic = false,
                    )
                }
            }
        }
    }
}
