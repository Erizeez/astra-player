package com.astra.player.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.astra.player.R
import com.astra.player.data.AstraDatabase
import com.astra.player.model.AspectMode
import com.astra.player.model.DetectionSource
import com.astra.player.model.StereoLayout
import com.astra.player.model.SubtitleRenderConfig
import com.astra.player.model.VideoProjection
import com.astra.player.model.VrFormatSpec
import com.astra.player.model.formatDurationMs
import com.astra.player.player.AstraSpatialAudioMode
import com.astra.player.player.AstraUiState
import com.astra.player.player.HoldSpeedMode
import com.astra.player.player.PlayerController
import com.astra.player.subtitle.CharsetNormalizer
import com.astra.player.vr.StageViewTransform
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonChip
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.HorizontalDivider
import com.pico.spatial.ui.design.Icon
import com.pico.spatial.ui.design.IconButton
import com.pico.spatial.ui.design.IconButtonDefaults
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.SegmentControl
import com.pico.spatial.ui.design.SegmentControlDefaults
import com.pico.spatial.ui.design.SegmentItem
import com.pico.spatial.ui.design.Slider
import com.pico.spatial.ui.design.SliderDefaults
import com.pico.spatial.ui.design.Switch
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.ToggleButton
import com.pico.spatial.ui.design.ToggleIconButton
import com.pico.spatial.ui.design.ToggleIconButtonDefaults
import com.pico.spatial.ui.design.ToggleableChip
import com.pico.spatial.ui.design.containerCornerRadius
import com.pico.spatial.ui.design.itemContentPadding
import com.pico.spatial.ui.design.textStyle
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.pico.spatial.ui.foundation.material.backgroundMaterial
import com.pico.spatial.ui.graphics.SpatialHoverStyle
import com.pico.spatial.ui.platform.Material
import com.pico.spatial.ui.platform.MaterialHighlight
import kotlin.math.roundToInt

enum class ActiveDrawer {
    NONE,
    VR_FORMAT,
    ENHANCE,
    SUBTITLES,
    AUDIO,
}

@Composable
fun SubtitleOverlayPill(
    text: String?,
    config: SubtitleRenderConfig,
    modifier: Modifier = Modifier,
) {
    if (!config.enabled || text.isNullOrBlank()) return
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Color.Black.copy(alpha = config.backgroundAlpha.coerceIn(0f, 0.92f)))
            .padding(horizontal = 20.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = Color.White,
            fontSize = config.fontSizeSp.sp,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * Single unified, low-profile control card built strictly from native PICO SpatialUI components
 * (`IconButton`, `ToggleIconButton`, `Button`, `ToggleButton`, `ToggleableChip`, `ButtonChip`,
 * `HorizontalDivider`, `Slider`, `Switch`) with native spatial hover & frosted glass material.
 */
@Composable
fun UnifiedPlayerControlCard(
    state: AstraUiState,
    controller: PlayerController,
    activeDrawer: ActiveDrawer,
    onDrawerChange: (ActiveDrawer) -> Unit,
    onExitToLibrary: () -> Unit,
    onTogglePassthrough: (passthrough: Boolean) -> Unit,
    onToggleHideHands: (hidden: Boolean) -> Unit = {},
    onToggleViewOrientationLocked: (locked: Boolean) -> Unit = {},
    onUserInteraction: () -> Unit = {},
    onScrubbingChanged: (Boolean) -> Unit = {},
    applyViewGlassMaterial: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val nextSpeed = when {
        state.playbackSpeed < 0.9f -> 1.0f
        state.playbackSpeed < 1.2f -> 1.25f
        state.playbackSpeed < 1.4f -> 1.5f
        state.playbackSpeed < 1.9f -> 2.0f
        else -> 0.75f
    }

    val cardModifier = if (applyViewGlassMaterial) {
        modifier
            .width(960.dp)
            .clip(RoundedCornerShape(28.dp))
            .backgroundMaterial(
                enable = true,
                style = Material.Regular,
                highlight = MaterialHighlight.Automatic,
            )
            .padding(horizontal = 20.dp, vertical = 14.dp)
    } else {
        // Inside Stage AttachmentPanel, frosted glass blur & corner radius are provided natively
        // by AttachmentPanelStyle(backgroundMaterial = Material.Regular, cornerRadius = 28.dp).
        modifier
            .width(960.dp)
            .padding(horizontal = 20.dp, vertical = 14.dp)
    }

    Column(
        modifier = cardModifier,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (activeDrawer != ActiveDrawer.NONE) {
            InlineCompactDrawer(
                drawer = activeDrawer,
                state = state,
                controller = controller,
                onClose = {
                    onUserInteraction()
                    onDrawerChange(ActiveDrawer.NONE)
                },
                onUserInteraction = onUserInteraction,
            )
            HorizontalDivider()
        }

        // Row 1: Fixed-height scrubber with native spatialHoverEffect
        PlaybackScrubberRow(
            controller = controller,
            onUserInteraction = onUserInteraction,
            onScrubbingChanged = onScrubbingChanged,
        )

        // Row 2: Enlarged native PICO SpatialUI transport & settings buttons for effortless eye-gaze targeting
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = { onUserInteraction(); onExitToLibrary() },
                    size = IconButtonDefaults.Regular,
                    colors = AstraButtonStyles.toolbarIconColors(),
                ) {
                    Icon(painterResource(R.drawable.ic_astra_back), "返回", Modifier.size(22.dp))
                }
                IconButton(
                    onClick = { onUserInteraction(); controller.playPreviousVideo() },
                    enabled = state.hasPreviousVideo,
                    size = IconButtonDefaults.Regular,
                    colors = AstraButtonStyles.toolbarIconColors(),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_astra_prev),
                        contentDescription = "上一个视频",
                        modifier = Modifier.size(22.dp),
                        tint = if (state.hasPreviousVideo) {
                            PicoTheme.colorScheme.labelPrimary
                        } else {
                            PicoTheme.colorScheme.labelPrimary.copy(alpha = 0.28f)
                        },
                    )
                }
                HoldSpeedTransportButton(
                    iconRes = R.drawable.ic_astra_rewind,
                    contentDescription = "后退15秒（长按4倍倒退）",
                    active = state.holdSpeedMode == HoldSpeedMode.REWIND_2X,
                    onTap = { onUserInteraction(); controller.seekRelative(-SEEK_STEP_MS) },
                    onHoldStart = { onUserInteraction(); controller.startHoldRewind2x() },
                    onHoldEnd = { onUserInteraction(); controller.stopHoldSpeed() },
                )
                IconButton(
                    onClick = { onUserInteraction(); controller.togglePlayPause() },
                    size = IconButtonDefaults.Regular,
                    colors = AstraButtonStyles.primaryIconColors(),
                ) {
                    Icon(
                        painterResource(if (state.isPlaying) R.drawable.ic_astra_pause else R.drawable.ic_astra_play),
                        if (state.isPlaying) "暂停" else "播放",
                        Modifier.size(22.dp),
                    )
                }
                HoldSpeedTransportButton(
                    iconRes = R.drawable.ic_astra_forward,
                    contentDescription = "前进15秒（长按4倍快进）",
                    active = state.holdSpeedMode == HoldSpeedMode.FORWARD_2X,
                    onTap = { onUserInteraction(); controller.seekRelative(SEEK_STEP_MS) },
                    onHoldStart = { onUserInteraction(); controller.startHoldForward2x() },
                    onHoldEnd = { onUserInteraction(); controller.stopHoldSpeed() },
                )
                IconButton(
                    onClick = { onUserInteraction(); controller.playNextVideo() },
                    enabled = state.hasNextVideo,
                    size = IconButtonDefaults.Regular,
                    colors = AstraButtonStyles.toolbarIconColors(),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_astra_next),
                        contentDescription = "下一个视频",
                        modifier = Modifier.size(22.dp),
                        tint = if (state.hasNextVideo) {
                            PicoTheme.colorScheme.labelPrimary
                        } else {
                            PicoTheme.colorScheme.labelPrimary.copy(alpha = 0.28f)
                        },
                    )
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val isHoldSpeed = state.holdSpeedMode != HoldSpeedMode.NONE
                val speedText = when (state.holdSpeedMode) {
                    HoldSpeedMode.FORWARD_2X -> "4x »"
                    HoldSpeedMode.REWIND_2X -> "« 4x"
                    HoldSpeedMode.NONE -> "${state.playbackSpeed}x"
                }
                Button(
                    onClick = { onUserInteraction(); controller.setPlaybackSpeed(nextSpeed) },
                    size = ButtonDefaults.Regular,
                    colors = if (isHoldSpeed) {
                        AstraButtonStyles.primaryButtonColors()
                    } else {
                        AstraButtonStyles.ghostButtonColors()
                    },
                ) { Text(speedText) }

                ToggleButton(
                    checked = activeDrawer == ActiveDrawer.VR_FORMAT,
                    onCheckedChange = { checked ->
                        onUserInteraction()
                        onDrawerChange(if (checked) ActiveDrawer.VR_FORMAT else ActiveDrawer.NONE)
                    },
                    modifier = Modifier.widthIn(max = 128.dp),
                    size = ButtonDefaults.Regular,
                    colors = AstraButtonStyles.toggleButtonColors(),
                ) {
                    Text(
                        text = compactVrLabel(state.vrDecision.spec),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                // 4-point sparkle star: optional video sharpening (default OFF) + progressive immersion slider
                ToggleIconButton(
                    checked = state.videoSharpenEnabled || activeDrawer == ActiveDrawer.ENHANCE,
                    onCheckedChange = {
                        onUserInteraction()
                        onDrawerChange(if (activeDrawer == ActiveDrawer.ENHANCE) ActiveDrawer.NONE else ActiveDrawer.ENHANCE)
                    },
                    size = ToggleIconButtonDefaults.Regular,
                    colors = AstraButtonStyles.toggleIconColors(),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_astra_sparkle),
                        contentDescription = "画质锐化与环境沉浸度",
                        modifier = Modifier.size(22.dp),
                    )
                }

                ToggleIconButton(
                    checked = activeDrawer == ActiveDrawer.SUBTITLES,
                    onCheckedChange = {
                        onUserInteraction()
                        onDrawerChange(if (it) ActiveDrawer.SUBTITLES else ActiveDrawer.NONE)
                    },
                    size = ToggleIconButtonDefaults.Regular,
                    colors = AstraButtonStyles.toggleIconColors(),
                ) {
                    Icon(painterResource(R.drawable.ic_astra_subtitles), "字幕", Modifier.size(22.dp))
                }

                ToggleIconButton(
                    checked = activeDrawer == ActiveDrawer.AUDIO,
                    onCheckedChange = {
                        onUserInteraction()
                        onDrawerChange(if (it) ActiveDrawer.AUDIO else ActiveDrawer.NONE)
                    },
                    size = ToggleIconButtonDefaults.Regular,
                    colors = AstraButtonStyles.toggleIconColors(),
                ) {
                    Icon(painterResource(R.drawable.ic_astra_audio), "音轨", Modifier.size(22.dp))
                }

                // In-place hand/upper-limb hide toggle (zero Stage restart; preference persisted)
                ToggleIconButton(
                    checked = state.hideHandsInStage,
                    onCheckedChange = { hideHands ->
                        onUserInteraction()
                        onToggleHideHands(hideHands)
                    },
                    size = ToggleIconButtonDefaults.Regular,
                    colors = AstraButtonStyles.toggleIconColors(),
                ) {
                    Icon(
                        painter = painterResource(
                            if (state.hideHandsInStage) R.drawable.ic_astra_hand_off else R.drawable.ic_astra_hand
                        ),
                        contentDescription = if (state.hideHandsInStage) "显示手势" else "隐藏手势",
                        modifier = Modifier.size(22.dp),
                    )
                }

                // Pinch-drag view orientation lock (locked by default to prevent accidental touches)
                ToggleIconButton(
                    checked = !state.isViewOrientationLocked,
                    onCheckedChange = { unlocked ->
                        onUserInteraction()
                        onToggleViewOrientationLocked(!unlocked)
                    },
                    size = ToggleIconButtonDefaults.Regular,
                    colors = AstraButtonStyles.toggleIconColors(),
                ) {
                    Icon(
                        painter = painterResource(
                            if (state.isViewOrientationLocked) {
                                R.drawable.ic_astra_view_lock
                            } else {
                                R.drawable.ic_astra_view_unlock
                            }
                        ),
                        contentDescription = if (state.isViewOrientationLocked) {
                            "视角方向已锁定，点击解锁可捏合拖拽调整"
                        } else {
                            "视角方向已解锁，点击锁定防误触"
                        },
                        modifier = Modifier.size(22.dp),
                    )
                }

                // Seamless zero-flicker progressive passthrough toggle (eye icon)
                ToggleIconButton(
                    checked = state.usePassthroughInStage,
                    onCheckedChange = { enablePassthrough ->
                        onUserInteraction()
                        onTogglePassthrough(enablePassthrough)
                    },
                    size = ToggleIconButtonDefaults.Regular,
                    colors = AstraButtonStyles.toggleIconColors(),
                ) {
                    Icon(
                        painter = painterResource(
                            if (state.usePassthroughInStage) {
                                R.drawable.ic_astra_passthrough_on
                            } else {
                                R.drawable.ic_astra_passthrough_off
                            }
                        ),
                        contentDescription = if (state.usePassthroughInStage) {
                            "关闭透视环境"
                        } else {
                            "开启透视环境"
                        },
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
        }
    }
}

@Composable
fun PlaybackScrubberRow(
    controller: PlayerController,
    modifier: Modifier = Modifier,
    onUserInteraction: () -> Unit = {},
    onScrubbingChanged: (Boolean) -> Unit = {},
) {
    val density = LocalDensity.current
    val progress by controller.progressFlow.collectAsState()
    val duration = progress.durationMs.coerceAtLeast(1L)
    val latestDuration by rememberUpdatedState(duration)
    val latestProgressPos by rememberUpdatedState(progress.positionMs)
    val latestOnUserInteraction by rememberUpdatedState(onUserInteraction)
    val latestOnScrubbingChanged by rememberUpdatedState(onScrubbingChanged)

    var dragging by remember { mutableStateOf(false) }
    var dragPosMs by remember { mutableLongStateOf(0L) }
    var postSeekHoldMs by remember { mutableLongStateOf(0L) }
    var postSeekHoldUntil by remember { mutableLongStateOf(0L) }
    var trackWidthPx by remember { mutableStateOf(1) }

    val now = android.os.SystemClock.elapsedRealtime()
    val displayPosMs = when {
        dragging -> dragPosMs
        now < postSeekHoldUntil -> postSeekHoldMs
        else -> progress.positionMs
    }.coerceIn(0L, duration)

    val progressFraction = (displayPosMs.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
    val bufferedFraction = (progress.bufferedMs.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
    // Plump thumb & full-height 54dp gaze hit target so eye-gaze acquisition is effortless
    val thumbDiameter = if (dragging) 32.dp else 26.dp
    val trackHeight = if (dragging) 11.dp else 8.dp

    // Fixed 54dp full-height hit zone — NEVER changes height during dragging so AttachmentPanel / Window
    // bounds stay rock-solid and XR ray/gaze drag gestures are never cancelled.
    Row(
        modifier = modifier.fillMaxWidth().height(54.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = formatDurationMs(displayPosMs),
            style = PicoTheme.typography.labelMedium,
            color = PicoTheme.colorScheme.labelPrimary,
        )

        // Full-height top-to-bottom interactive scrubber hit box with explicit Highlight gaze hover
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .clip(RoundedCornerShape(14.dp))
                .spatialHoverEffect(style = SpatialHoverStyle.Highlight)
                .padding(horizontal = 4.dp)
                .onSizeChanged { sz -> if (sz.width > 0) trackWidthPx = sz.width }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        val calcMs: (Float) -> Long = { x ->
                            val w = trackWidthPx.coerceAtLeast(1).toFloat()
                            val f = (x / w).coerceIn(0f, 1f)
                            (f * latestDuration.toFloat()).toLong().coerceIn(0L, latestDuration)
                        }

                        val startPos = latestProgressPos.coerceIn(0L, latestDuration)
                        var currentTarget = calcMs(down.position.x)
                        dragPosMs = currentTarget
                        dragging = true
                        latestOnScrubbingChanged(true)
                        latestOnUserInteraction()
                        controller.beginScrubbing(startPositionMs = startPos, durationMs = latestDuration)
                        controller.updateScrubPosition(currentTarget)

                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                if (event.type == PointerEventType.Enter || event.type == PointerEventType.Exit) {
                                    continue
                                }
                                val change = event.changes.firstOrNull { it.id == down.id } ?: continue
                                if (!change.pressed || event.type == PointerEventType.Release) {
                                    change.consume()
                                    break
                                }
                                change.consume()
                                val nextTarget = calcMs(change.position.x)
                                if (nextTarget != currentTarget) {
                                    currentTarget = nextTarget
                                    dragPosMs = nextTarget
                                    latestOnUserInteraction()
                                    controller.updateScrubPosition(nextTarget)
                                }
                            }
                        } finally {
                            dragging = false
                            postSeekHoldMs = currentTarget
                            postSeekHoldUntil = android.os.SystemClock.elapsedRealtime() + POST_SEEK_HOLD_MS
                            controller.endScrubbing(currentTarget)
                            latestOnScrubbingChanged(false)
                            latestOnUserInteraction()
                        }
                    }
                },
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(trackHeight)
                    .clip(RoundedCornerShape(6.dp))
                    .background(PicoTheme.colorScheme.fillTertiary)
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth(bufferedFraction)
                    .height(trackHeight)
                    .clip(RoundedCornerShape(6.dp))
                    .background(PicoTheme.colorScheme.fillSecondary)
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth(progressFraction)
                    .height(trackHeight)
                    .clip(RoundedCornerShape(6.dp))
                    .background(PicoTheme.colorScheme.interaction)
            )
            val thumbPx = with(density) { thumbDiameter.toPx() }
            val thumbOffsetX = ((trackWidthPx * progressFraction) - thumbPx / 2f)
                .coerceIn(0f, (trackWidthPx - thumbPx).coerceAtLeast(0f))
                .roundToInt()
            Box(
                modifier = Modifier
                    .offset { IntOffset(thumbOffsetX, 0) }
                    .size(thumbDiameter)
                    .clip(CircleShape)
                    .background(PicoTheme.colorScheme.interaction.copy(alpha = if (dragging) 0.32f else 0.18f)),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(thumbDiameter - 4.dp)
                        .clip(CircleShape)
                        .background(PicoTheme.colorScheme.labelPrimary)
                )
            }
        }

        Text(
            text = formatDurationMs(progress.durationMs),
            style = PicoTheme.typography.labelMedium,
            color = PicoTheme.colorScheme.labelSecondary,
        )
    }
}

@Composable
private fun InlineCompactDrawer(
    drawer: ActiveDrawer,
    state: AstraUiState,
    controller: PlayerController,
    onClose: () -> Unit,
    onUserInteraction: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 210.dp)
            .verticalScroll(rememberScrollState())
            .padding(bottom = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = when (drawer) {
                    ActiveDrawer.VR_FORMAT -> "${state.vrDecision.spec.displayLabel} · ${state.vrDecision.source.label}"
                    ActiveDrawer.ENHANCE -> "画质锐化与渐进沉浸度"
                    ActiveDrawer.SUBTITLES -> "字幕"
                    ActiveDrawer.AUDIO -> "空间音频与音量"
                    ActiveDrawer.NONE -> ""
                },
                style = PicoTheme.typography.labelMedium,
                color = PicoTheme.colorScheme.labelSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (drawer == ActiveDrawer.VR_FORMAT) {
                    val parentDirKey = state.currentFile?.parentUri?.let { AstraDatabase.normalizeDirUri(it) }
                    val isDirRemembered = parentDirKey != null &&
                        state.savedDirVrOverrides[parentDirKey] == state.vrDecision.spec
                    if (parentDirKey != null) {
                        ToggleableChip(
                            label = { Text(if (isDirRemembered) "已记目录" else "记住目录") },
                            isToggleOn = isDirRemembered,
                            onClick = {
                                onUserInteraction()
                                controller.toggleDirectoryFormatMemory()
                            },
                        )
                    }
                    if (
                        state.vrDecision.source == DetectionSource.USER_MEMORY ||
                        state.vrDecision.source == DetectionSource.DIRECTORY_MEMORY
                    ) {
                        Button(
                            onClick = {
                                onUserInteraction()
                                controller.resetCurrentVideoFormatMemory()
                            },
                            size = ButtonDefaults.Small,
                            colors = AstraButtonStyles.ghostButtonColors(),
                        ) { Text("恢复自动") }
                    }
                    Button(
                        onClick = {
                            onUserInteraction()
                            controller.resetViewOrientation()
                        },
                        size = ButtonDefaults.Small,
                        colors = AstraButtonStyles.ghostButtonColors(),
                    ) { Text("重置视角") }
                }
                IconButton(
                    onClick = onClose,
                    size = IconButtonDefaults.Small,
                    colors = AstraButtonStyles.toolbarIconColors(),
                ) {
                    Icon(painterResource(R.drawable.ic_astra_close), "关闭", Modifier.size(14.dp))
                }
            }
        }

        when (drawer) {
            ActiveDrawer.VR_FORMAT -> {
                HierarchicalVrFormatPicker(
                    spec = state.vrDecision.spec,
                    onSelect = { next ->
                        onUserInteraction()
                        controller.applyManualVrFormat(next)
                    },
                )
                if (state.vrDecision.spec.stereoLayout.isStereo && !state.vrDecision.spec.force2D) {
                    Row(
                        modifier = Modifier.fillMaxWidth().height(32.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "3D 视差 ${"%.1f".format(state.stereoDisparity)}",
                            style = PicoTheme.typography.labelSmall,
                            color = PicoTheme.colorScheme.labelSecondary,
                        )
                        Slider(
                            value = state.stereoDisparity,
                            onValueChange = { onUserInteraction(); controller.setStereoDisparity(it) },
                            valueRange = StageViewTransform.MIN_STEREO_DISPARITY..StageViewTransform.MAX_STEREO_DISPARITY,
                            sliderSpec = SliderDefaults.Small,
                            modifier = Modifier.weight(1f),
                        )
                        if (kotlin.math.abs(state.stereoDisparity) > 0.1f) {
                            Button(
                                onClick = { onUserInteraction(); controller.setStereoDisparity(0f) },
                                size = ButtonDefaults.Small,
                                colors = AstraButtonStyles.ghostButtonColors(),
                            ) { Text("归零") }
                        }
                    }
                }
            }

            ActiveDrawer.ENHANCE -> {
                val isMvHevcActive = state.vrDecision.spec.stereoLayout == StereoLayout.MV_HEVC
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Switch(
                        checked = state.videoSharpenEnabled && !isMvHevcActive,
                        onCheckedChange = { enabled ->
                            onUserInteraction()
                            controller.setVideoEnhance(enabled = enabled)
                        },
                        enabled = !isMvHevcActive,
                    )
                    Text(
                        text = if (isMvHevcActive) {
                            "MV-HEVC 双目原生通道暂不叠加锐化"
                        } else if (state.videoSharpenEnabled) {
                            "自适应锐化已开启"
                        } else {
                            "自适应锐化（默认关闭）"
                        },
                        style = PicoTheme.typography.labelSmall,
                        color = PicoTheme.colorScheme.labelPrimary,
                    )
                    if (state.videoSharpenEnabled && !isMvHevcActive) {
                        Text(
                            text = "强度 ${(state.videoSharpenStrength * 100).toInt()}%",
                            style = PicoTheme.typography.labelSmall,
                            color = PicoTheme.colorScheme.labelSecondary,
                        )
                        Slider(
                            value = state.videoSharpenStrength,
                            onValueChange = {
                                onUserInteraction()
                                controller.setVideoEnhance(enabled = true, strength = it)
                            },
                            valueRange = 0f..1f,
                            sliderSpec = SliderDefaults.Small,
                            modifier = Modifier.width(180.dp),
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().height(34.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "沉浸度 ${(state.stageImmersionRatio * 100).toInt()}%",
                        style = PicoTheme.typography.labelSmall,
                        color = PicoTheme.colorScheme.labelSecondary,
                    )
                    Slider(
                        value = state.stageImmersionRatio,
                        onValueChange = {
                            onUserInteraction()
                            controller.setStageImmersionRatio(it)
                        },
                        valueRange = 0f..1f,
                        sliderSpec = SliderDefaults.Small,
                        modifier = Modifier.weight(1f),
                    )
                    ToggleableChip(
                        label = { Text("全透视") },
                        isToggleOn = state.stageImmersionRatio <= 0.05f,
                        onClick = { onUserInteraction(); controller.setStageImmersionRatio(0f) },
                    )
                    ToggleableChip(
                        label = { Text("影院微光") },
                        isToggleOn = state.stageImmersionRatio in 0.20f..0.45f,
                        onClick = { onUserInteraction(); controller.setStageImmersionRatio(0.30f) },
                    )
                    ToggleableChip(
                        label = { Text("纯黑沉浸") },
                        isToggleOn = state.stageImmersionRatio >= 0.995f,
                        onClick = { onUserInteraction(); controller.setStageImmersionRatio(1.0f) },
                    )
                }
                if (state.vrDecision.spec.projection.isImmersive) {
                    Text(
                        text = if (state.vrDecision.spec.projection == VideoProjection.EQUIRECT_360) {
                            "当前为 360° 全景画面，会遮挡四周环境；若需在房间中观看，请切至「巨幕」模式再开启透视"
                        } else {
                            "当前为 180°/鱼眼画面：前方为视频穹顶，开启「透视」后仅背后区域会透出真实房间"
                        },
                        style = PicoTheme.typography.labelSmall,
                        color = PicoTheme.colorScheme.labelSecondary,
                    )
                }
            }

            ActiveDrawer.SUBTITLES -> {
                val cfg = state.subtitleConfig
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Switch(
                        checked = cfg.enabled,
                        onCheckedChange = { enabled ->
                            onUserInteraction()
                            controller.updateSubtitleConfig { it.copy(enabled = enabled) }
                        },
                    )
                    ToggleableChip(
                        label = { Text("关闭") },
                        isToggleOn = state.activeSubtitle == null,
                        onClick = { onUserInteraction(); controller.selectSubtitle(null) },
                    )
                    state.allSubtitles.forEach { track ->
                        ToggleableChip(
                            label = { Text(track.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            isToggleOn = state.activeSubtitle?.id == track.id,
                            onClick = { onUserInteraction(); controller.selectSubtitle(track) },
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ButtonChip(
                        label = { Text("-0.25s") },
                        onClick = {
                            onUserInteraction()
                            controller.updateSubtitleConfig { it.copy(timeOffsetMs = it.timeOffsetMs - 250L) }
                        },
                    )
                    ButtonChip(
                        label = { Text(String.format("%+.2fs", cfg.timeOffsetMs / 1000.0)) },
                        onClick = {
                            onUserInteraction()
                            controller.updateSubtitleConfig { it.copy(timeOffsetMs = 0L) }
                        },
                    )
                    ButtonChip(
                        label = { Text("+0.25s") },
                        onClick = {
                            onUserInteraction()
                            controller.updateSubtitleConfig { it.copy(timeOffsetMs = it.timeOffsetMs + 250L) }
                        },
                    )

                    Spacer(Modifier.width(4.dp))
                    ButtonChip(
                        label = { Text("A-") },
                        onClick = {
                            onUserInteraction()
                            controller.updateSubtitleConfig { it.copy(fontSizeSp = (it.fontSizeSp - 2f).coerceAtLeast(18f)) }
                        },
                    )
                    ButtonChip(
                        label = { Text("A+") },
                        onClick = {
                            onUserInteraction()
                            controller.updateSubtitleConfig { it.copy(fontSizeSp = (it.fontSizeSp + 2f).coerceAtMost(42f)) }
                        },
                    )

                    Spacer(Modifier.width(4.dp))
                    CharsetNormalizer.SUPPORTED_OVERRIDES.forEach { cs ->
                        val active = (cfg.charsetOverride == null && cs == "AUTO") || cfg.charsetOverride == cs
                        ToggleableChip(
                            label = { Text(cs) },
                            isToggleOn = active,
                            onClick = {
                                onUserInteraction()
                                controller.updateSubtitleConfig { it.copy(charsetOverride = if (cs == "AUTO") null else cs) }
                            },
                        )
                    }
                }
            }

            ActiveDrawer.AUDIO -> {
                Row(
                    modifier = Modifier.fillMaxWidth().height(32.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${(state.volume * 100).toInt()}%",
                        style = PicoTheme.typography.labelSmall,
                        color = PicoTheme.colorScheme.labelSecondary,
                    )
                    Slider(
                        value = state.volume,
                        onValueChange = { onUserInteraction(); controller.setVolume(it) },
                        valueRange = 0f..1f,
                        sliderSpec = SliderDefaults.Small,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (state.audioTracks.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        state.audioTracks.forEach { track ->
                            ToggleableChip(
                                label = { Text(track.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                isToggleOn = track.selected,
                                onClick = { onUserInteraction(); controller.selectAudioTrack(track) },
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_astra_spatial_audio),
                        contentDescription = "空间音频",
                        modifier = Modifier.size(16.dp),
                        tint = PicoTheme.colorScheme.labelSecondary,
                    )
                    AstraSpatialAudioMode.entries.forEach { mode ->
                        ToggleableChip(
                            label = { Text(mode.label, maxLines = 1) },
                            isToggleOn = state.spatialAudioMode == mode,
                            onClick = {
                                onUserInteraction()
                                controller.setSpatialAudioMode(mode)
                            },
                        )
                    }
                }
                state.spatialAudioFallbackHint?.let { hint ->
                    Text(
                        text = hint,
                        style = PicoTheme.typography.labelSmall,
                        color = PicoTheme.colorScheme.labelSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            ActiveDrawer.NONE -> Unit
        }
    }
}

/**
 * Orthogonal 2-tier playback format matrix (Plan B):
 * - Tier 1 (`画面` — full-width native [SegmentControl], bounded width so items never collapse):
 *   `巨幕` | `180°` | `360°` | `鱼眼`
 * - Tier 2 (`立体` — full-width native [SegmentControl], aligned with Tier 1):
 *   `2D` | `左右` | `上下` | `MV-HEVC`
 * - Optional compact tweaks row (`微调`): shows only context-relevant refinements
 *   (Flat/Curved screen, Fisheye FOV 180°–220°, Aspect Full/Half, Eye-Swap, 3D→2D).
 */
private enum class GeometryGroup(val label: String) {
    CINEMA("巨幕"),
    VR_180("180°"),
    VR_360("360°"),
    FISHEYE("鱼眼"),
}

private enum class StereoGroup(val label: String) {
    MONO("2D"),
    SBS("左右"),
    TB("上下"),
    MV_HEVC("MV-HEVC"),
}

@Composable
private fun HierarchicalVrFormatPicker(
    spec: VrFormatSpec,
    onSelect: (VrFormatSpec) -> Unit,
) {
    val activeGeometry = when (spec.projection) {
        VideoProjection.FLAT, VideoProjection.CURVED -> GeometryGroup.CINEMA
        VideoProjection.EQUIRECT_180 -> GeometryGroup.VR_180
        VideoProjection.EQUIRECT_360 -> GeometryGroup.VR_360
        VideoProjection.FISHEYE_180,
        VideoProjection.FISHEYE_190,
        VideoProjection.FISHEYE_200,
        VideoProjection.FISHEYE_220 -> GeometryGroup.FISHEYE
    }

    val activeStereo = when (spec.stereoLayout) {
        StereoLayout.MONO -> StereoGroup.MONO
        StereoLayout.SBS_LR, StereoLayout.SBS_RL -> StereoGroup.SBS
        StereoLayout.TB_LR, StereoLayout.TB_RL -> StereoGroup.TB
        StereoLayout.MV_HEVC -> StereoGroup.MV_HEVC
    }

    val isSbsOrTb = activeStereo == StereoGroup.SBS || activeStereo == StereoGroup.TB
    val isEyeSwapped = spec.stereoLayout == StereoLayout.SBS_RL || spec.stereoLayout == StereoLayout.TB_RL
    val segSize = SegmentControlDefaults.Small

    // Tier 1: Geometry (`巨幕` | `180°` | `360°` | `鱼眼`) — bounded width (NO horizontalScroll!)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "画面",
            style = PicoTheme.typography.labelMedium,
            color = PicoTheme.colorScheme.labelSecondary,
            modifier = Modifier.width(38.dp),
            maxLines = 1,
        )
        SegmentControl(
            modifier = Modifier
                .weight(1f)
                .height(segSize.height),
            cornerRadius = segSize.containerCornerRadius(),
        ) {
            GeometryGroup.entries.forEach { group ->
                SegmentItem(
                    selected = activeGeometry == group,
                    onClick = {
                        val nextProj = when (group) {
                            GeometryGroup.CINEMA ->
                                if (spec.projection == VideoProjection.CURVED) VideoProjection.CURVED else VideoProjection.FLAT
                            GeometryGroup.VR_180 -> VideoProjection.EQUIRECT_180
                            GeometryGroup.VR_360 -> VideoProjection.EQUIRECT_360
                            GeometryGroup.FISHEYE ->
                                if (activeGeometry == GeometryGroup.FISHEYE) spec.projection else VideoProjection.FISHEYE_180
                        }
                        onSelect(spec.copy(projection = nextProj))
                    },
                    title = { Text(group.label) },
                    contentPadding = segSize.itemContentPadding(),
                    textStyle = segSize.textStyle(),
                )
            }
        }
    }

    // Tier 2: Stereo (`2D` | `左右` | `上下` | `MV-HEVC`) — bounded width, aligned with Tier 1
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "立体",
            style = PicoTheme.typography.labelMedium,
            color = PicoTheme.colorScheme.labelSecondary,
            modifier = Modifier.width(38.dp),
            maxLines = 1,
        )
        SegmentControl(
            modifier = Modifier
                .weight(1f)
                .height(segSize.height),
            cornerRadius = segSize.containerCornerRadius(),
        ) {
            StereoGroup.entries.forEach { group ->
                SegmentItem(
                    selected = activeStereo == group,
                    onClick = {
                        val nextStereo = when (group) {
                            StereoGroup.MONO -> StereoLayout.MONO
                            StereoGroup.SBS -> if (isEyeSwapped && activeStereo == StereoGroup.SBS) StereoLayout.SBS_RL else StereoLayout.SBS_LR
                            StereoGroup.TB -> if (isEyeSwapped && activeStereo == StereoGroup.TB) StereoLayout.TB_RL else StereoLayout.TB_LR
                            StereoGroup.MV_HEVC -> StereoLayout.MV_HEVC
                        }
                        onSelect(spec.copy(stereoLayout = nextStereo, force2D = false))
                    },
                    title = { Text(group.label) },
                    contentPadding = segSize.itemContentPadding(),
                    textStyle = segSize.textStyle(),
                )
            }
        }
    }

    // Contextual refinements row (only items relevant to current geometry + stereo)
    val hasRefinements = activeGeometry == GeometryGroup.CINEMA ||
        activeGeometry == GeometryGroup.FISHEYE ||
        spec.stereoLayout.isStereo
    if (hasRefinements) {
        val refinementLabel = when {
            activeGeometry == GeometryGroup.FISHEYE -> "角度"
            activeGeometry == GeometryGroup.CINEMA -> "屏幕"
            else -> "微调"
        }
        FormatTierRow(label = refinementLabel) {
            if (activeGeometry == GeometryGroup.CINEMA) {
                ToggleableChip(
                    label = { Text("平面") },
                    isToggleOn = spec.projection == VideoProjection.FLAT,
                    onClick = { onSelect(spec.copy(projection = VideoProjection.FLAT)) },
                )
                ToggleableChip(
                    label = { Text("曲面") },
                    isToggleOn = spec.projection == VideoProjection.CURVED,
                    onClick = { onSelect(spec.copy(projection = VideoProjection.CURVED)) },
                )
                if (isSbsOrTb) {
                    Spacer(Modifier.width(2.dp))
                    val aspectOptions = listOf(
                        AspectMode.AUTO to "自动比例",
                        AspectMode.FULL_FRAME to "全宽",
                        AspectMode.HALF_FRAME to "半宽",
                    )
                    aspectOptions.forEach { (mode, text) ->
                        ToggleableChip(
                            label = { Text(text) },
                            isToggleOn = spec.aspectMode == mode,
                            onClick = { onSelect(spec.copy(aspectMode = mode)) },
                        )
                    }
                }
            }

            if (activeGeometry == GeometryGroup.FISHEYE) {
                val fisheyeFovs = listOf(
                    VideoProjection.FISHEYE_180 to "180°",
                    VideoProjection.FISHEYE_190 to "190°",
                    VideoProjection.FISHEYE_200 to "200°",
                    VideoProjection.FISHEYE_220 to "220°",
                )
                fisheyeFovs.forEach { (proj, text) ->
                    ToggleableChip(
                        label = { Text(text) },
                        isToggleOn = spec.projection == proj,
                        onClick = { onSelect(spec.copy(projection = proj)) },
                    )
                }
            }

            if (isSbsOrTb) {
                if (activeGeometry == GeometryGroup.CINEMA || activeGeometry == GeometryGroup.FISHEYE) {
                    Spacer(Modifier.width(2.dp))
                }
                ToggleableChip(
                    label = { Text("互换左右眼") },
                    isToggleOn = isEyeSwapped,
                    onClick = {
                        val swapped = when (spec.stereoLayout) {
                            StereoLayout.SBS_LR -> StereoLayout.SBS_RL
                            StereoLayout.SBS_RL -> StereoLayout.SBS_LR
                            StereoLayout.TB_LR -> StereoLayout.TB_RL
                            StereoLayout.TB_RL -> StereoLayout.TB_LR
                            else -> spec.stereoLayout
                        }
                        onSelect(spec.copy(stereoLayout = swapped))
                    },
                )
            }

            if (spec.stereoLayout.isStereo) {
                ToggleableChip(
                    label = { Text("3D→2D") },
                    isToggleOn = spec.force2D,
                    onClick = { onSelect(spec.copy(force2D = !spec.force2D)) },
                )
            }
        }
    }
}

@Composable
private fun FormatTierRow(
    label: String,
    content: @Composable () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = label,
            style = PicoTheme.typography.labelMedium,
            color = PicoTheme.colorScheme.labelSecondary,
            modifier = Modifier.width(38.dp),
            maxLines = 1,
        )
        Row(
            modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            content()
        }
    }
}

/**
 * Circular transport button matching native PICO `IconButton(Small)` visuals & spatial hover:
 * - Short tap (< 260 ms): seeks ±10s via [onTap].
 * - Long press & hold (>= 260 ms): activates 2x fast-forward / 2x smooth rewind via [onHoldStart]
 *   and reliably restores normal speed on release, cancel, or unmount via [onHoldEnd].
 */
@Composable
private fun HoldSpeedTransportButton(
    iconRes: Int,
    contentDescription: String,
    active: Boolean,
    tapEnabled: Boolean = true,
    onTap: () -> Unit,
    onHoldStart: () -> Unit,
    onHoldEnd: () -> Unit,
) {
    val coroutineScope = rememberCoroutineScope()
    val latestTapEnabled by rememberUpdatedState(tapEnabled)
    val latestOnTap by rememberUpdatedState(onTap)
    val latestOnHoldStart by rememberUpdatedState(onHoldStart)
    val latestOnHoldEnd by rememberUpdatedState(onHoldEnd)
    var isHoldingLocal by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose {
            if (isHoldingLocal) {
                isHoldingLocal = false
                latestOnHoldEnd()
            }
        }
    }

    val containerColor = if (active || isHoldingLocal) {
        PicoTheme.colorScheme.interaction
    } else {
        Color.Transparent
    }
    val contentColor = when {
        active || isHoldingLocal -> PicoTheme.colorScheme.labelPrimaryLight
        !tapEnabled -> PicoTheme.colorScheme.labelPrimary.copy(alpha = 0.30f)
        else -> PicoTheme.colorScheme.labelPrimary
    }

    // Exact PICO SpatialUI ButtonKt modifier chain: clip -> spatialHoverEffect(Highlight) -> background -> pointerInput
    // Enlarged to 52dp (matching IconButtonDefaults.Regular) for comfortable eye-gaze targeting.
    Box(
        modifier = Modifier
            .size(52.dp)
            .clip(CircleShape)
            .spatialHoverEffect(style = SpatialHoverStyle.Highlight)
            .background(containerColor)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    var triggeredHold = false
                    val holdTimerJob: Job = coroutineScope.launch {
                        delay(HOLD_THRESHOLD_MS)
                        triggeredHold = true
                        isHoldingLocal = true
                        latestOnHoldStart()
                    }
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.type == PointerEventType.Enter || event.type == PointerEventType.Exit) {
                                continue
                            }
                            val change = event.changes.firstOrNull { it.id == down.id } ?: continue
                            if (!change.pressed || event.type == PointerEventType.Release) {
                                change.consume()
                                break
                            }
                            change.consume()
                        }
                    } finally {
                        holdTimerJob.cancel()
                        if (triggeredHold || isHoldingLocal) {
                            isHoldingLocal = false
                            latestOnHoldEnd()
                        } else if (latestTapEnabled) {
                            latestOnTap()
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = contentDescription,
            modifier = Modifier.size(22.dp),
            tint = contentColor,
        )
    }
}

private fun compactVrLabel(spec: VrFormatSpec): String = when {
    spec.stereoLayout == StereoLayout.MV_HEVC -> if (spec.force2D) "MV→2D" else "MV-HEVC"
    spec.projection == VideoProjection.FLAT && spec.stereoLayout == StereoLayout.MONO -> "2D"
    spec.projection == VideoProjection.CURVED && spec.stereoLayout == StereoLayout.MONO -> "曲面"
    spec.projection == VideoProjection.FLAT && spec.stereoLayout.isStereo -> if (spec.force2D) "3D→2D" else "3D"
    else -> spec.projection.label
}

private const val HOLD_THRESHOLD_MS = 260L
private const val POST_SEEK_HOLD_MS = 450L
private const val SEEK_STEP_MS = 15_000L
