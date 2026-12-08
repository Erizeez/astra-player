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
    AUTO("智能空间声场", "自动识别普通/5.1/7.1 银幕定位声场与 Ambisonics 全景声"),
    OBJECT("银幕定位声场", "将声源绑定到画面实体，转头时声音保持在银幕方位"),
    AMBISONICS("全景声 (Ambisonics)", "头部追踪球谐全景声场（适用 4 声道及以上全景声片源）"),
    OFF("关闭（原生立体声）", "关闭空间音频渲染，按原始声道直出"),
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
                        runCatching {
                            extension.spatialAudioTrackExtensionConfig(
                                mode = resolved.sdkMode,
                                isAmbisonic = resolved.isAmbisonic,
                                builder = audioTrackBuilder,
                            )
                        }.onFailure { err ->
                            Log.w(TAG, "spatialAudioTrackExtensionConfig failed: ${err.message}")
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
        val topologyChanged = prev.isAmbisonic != next.isAmbisonic ||
            (next.enabled && prev.sdkMode != next.sdkMode)
        if (!topologyChanged) {
            lastAppliedConfig = next
            if (Looper.myLooper() == Looper.getMainLooper()) {
                runCatching { extension.enableSpatialAudio(next.enabled, track) }
            } else {
                mainHandler.post { runCatching { extension.enableSpatialAudio(next.enabled, track) } }
            }
            return false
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
        val entity = activeEntity ?: return
        runCatching {
            if (lastAttachedEntity !== entity || lastAttachedTrack !== track) {
                extension.attachToEntityWithAudioTrack(entity, track)
                lastAttachedEntity = entity
                lastAttachedTrack = track
            }
            val enabledOk = extension.enableSpatialAudio(resolved.enabled, track)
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
                // Keep OBJECT builder config so toggling spatial audio on/off at runtime stays seamless (0ms)
                sdkMode = SpatialAudioMode.OBJECT,
                isAmbisonic = false,
            )

            AstraSpatialAudioMode.OBJECT -> ResolvedSpatialAudioConfig(
                enabled = true,
                sdkMode = SpatialAudioMode.OBJECT,
                isAmbisonic = false,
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
                        enabled = true,
                        sdkMode = SpatialAudioMode.OBJECT,
                        isAmbisonic = false,
                        fallbackReason = "当前音轨仅 $channelCount 声道（不足 4 声道），已回退银幕定位空间声场",
                    )
                }
            }

            AstraSpatialAudioMode.AUTO -> {
                val hasAmbiHint = AMBISONICS_HINT_REGEX.containsMatchIn(titleOrUri)
                if (hasAmbiHint && channelCount >= 4) {
                    ResolvedSpatialAudioConfig(
                        enabled = true,
                        sdkMode = SpatialAudioMode.AMBIENT,
                        isAmbisonic = true,
                    )
                } else {
                    ResolvedSpatialAudioConfig(
                        enabled = true,
                        sdkMode = SpatialAudioMode.OBJECT,
                        isAmbisonic = false,
                    )
                }
            }
        }
    }
}
