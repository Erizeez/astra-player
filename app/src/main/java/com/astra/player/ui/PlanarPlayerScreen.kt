package com.astra.player.ui

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.astra.player.data.AstraDatabase
import com.astra.player.player.AstraUiState
import com.astra.player.player.EnginePlaybackState
import com.astra.player.player.PlayerController
import com.pico.spatial.core.ecs.CollisionComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.InteractableComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.PhysicsMaterialResource
import com.pico.spatial.core.ecs.resource.ShapeResource
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.design.CircularProgressDefaults
import com.pico.spatial.ui.design.CircularProgressIndicator
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.content.AttachmentPanelStyle
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.gesture.TargetEntity
import com.pico.spatial.ui.foundation.gesture.detectSpatialTapGesture
import com.pico.spatial.ui.platform.Material
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.pico.spatial.ui.platform.containers.StageStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun PlanarPlayerScreen(
    state: AstraUiState,
    controller: PlayerController,
) {
    val context = LocalContext.current
    val navigator = LocalSpatialNavigator.current
    val coroutineScope = rememberCoroutineScope()
    var activeDrawer by remember { mutableStateOf(ActiveDrawer.NONE) }
    var controlsVisible by remember { mutableStateOf(true) }
    var isScrubbing by remember { mutableStateOf(false) }
    var interactionToken by remember { mutableIntStateOf(0) }

    val wakeAndResetTimer: () -> Unit = {
        controlsVisible = true
        interactionToken++
    }

    val toggleControlsOnVideoTap by rememberUpdatedState {
        if (controlsVisible) {
            activeDrawer = ActiveDrawer.NONE
            controlsVisible = false
        } else {
            controlsVisible = true
            interactionToken++
        }
    }

    val videoEntity = remember {
        Entity().apply {
            setName("AstraPlanarVideoEntity")
            components.set(InteractableComponent())
            components.set(
                CollisionComponent(
                    collisionShape = listOf(ShapeResource.createBox(Vector3(1.25f, 0.75f, 0.04f))),
                    physicsMaterial = PhysicsMaterialResource(),
                )
            )
        }
    }
    var lastHandledAutoToken by remember { mutableIntStateOf(0) }

    // Default to Immersive Stage on newly opened videos. ImmersiveStageScreen minimizes
    // "AstraMainWindow" once the Stage is actively ON_START so focus transfers cleanly.
    LaunchedEffect(state.autoImmersiveRequestToken) {
        val token = state.autoImmersiveRequestToken
        if (token > 0 && token != lastHandledAutoToken) {
            lastHandledAutoToken = token
            if (!state.isImmersiveStageOpen) {
                navigator.openStage(
                    PlayerController.IMMERSIVE_STAGE_ID,
                    style = StageStyle.Full,
                    upperLimbRenderMode = controller.currentUpperLimbRenderMode(),
                )
                controller.setImmersiveStageOpen(true, passthrough = false)
            }
        }
    }

    // Auto-hide the unified control card after 4s of inactivity during active playback
    LaunchedEffect(controlsVisible, interactionToken, state.isPlaying, activeDrawer, state.isImmersiveStageOpen, isScrubbing, state.holdSpeedMode) {
        if (!state.isImmersiveStageOpen && controlsVisible && state.isPlaying && activeDrawer == ActiveDrawer.NONE && !isScrubbing &&
            state.holdSpeedMode == com.astra.player.player.HoldSpeedMode.NONE
        ) {
            delay(PLANAR_AUTO_HIDE_MS)
            controlsVisible = false
        }
    }

    LaunchedEffect(state.playbackState) {
        if (state.playbackState == EnginePlaybackState.PAUSED || state.playbackState == EnginePlaybackState.ENDED) {
            controlsVisible = true
        }
    }

    DisposableEffect(videoEntity) {
        controller.planarVideoEntity = videoEntity
        controller.rebindActiveVideoEntity()
        onDispose {
            controller.engine.detachVideoFromEntity(videoEntity)
            if (controller.planarVideoEntity == videoEntity) {
                controller.planarVideoEntity = null
            }
            videoEntity.destroy()
        }
    }

    LaunchedEffect(state.meshRevision, state.isImmersiveStageOpen) {
        if (!state.isImmersiveStageOpen) {
            controller.rebindActiveVideoEntity()
        }
    }

    // While immersive stage is open, keep window content empty so nothing can cover the stage
    if (state.isImmersiveStageOpen) {
        Box(modifier = Modifier.fillMaxSize())
        return
    }

    val transparentPanelStyle = remember { AttachmentPanelStyle(backgroundMaterial = Material.None) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures { toggleControlsOnVideoTap() }
            },
    ) {
        SpatialView(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(context) {
                    detectSpatialTapGesture(
                        context = context,
                        targetedToEntity = TargetEntity.hit(videoEntity),
                    ) {
                        toggleControlsOnVideoTap()
                    }
                },
            attachments = {
                AttachmentPanel(id = PLANAR_SUBTITLE_ATTACHMENT, style = transparentPanelStyle) {
                    SubtitleOverlayPill(
                        text = state.activeSubtitleText,
                        config = state.subtitleConfig,
                    )
                }
            },
            initial = { content, attachments ->
                videoEntity.components[TransformComponent::class.java]?.setPosition(Vector3(0f, 0f, 0f))
                content.addEntity(videoEntity)
                attachments.entity(PLANAR_SUBTITLE_ATTACHMENT)?.apply {
                    components[TransformComponent::class.java]?.setPosition(Vector3(0f, -0.22f, 0.03f))
                    videoEntity.addChild(this)
                }
            },
            update = { _, attachments ->
                videoEntity.enabled = !state.isImmersiveStageOpen
                val showSub = !state.isImmersiveStageOpen &&
                    state.subtitleConfig.enabled &&
                    !state.activeSubtitleText.isNullOrBlank()
                attachments.entity(PLANAR_SUBTITLE_ATTACHMENT)?.enabled = showSub
            },
        )

        if (state.playbackError != null) {
            Text(
                text = state.playbackError,
                style = PicoTheme.typography.bodySmall,
                color = PicoTheme.colorScheme.error,
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
            )
        } else if (state.playbackState == EnginePlaybackState.PREPARING || state.playbackState == EnginePlaybackState.BUFFERING) {
            CircularProgressIndicator(
                progressSize = CircularProgressDefaults.Regular,
                modifier = Modifier.align(Alignment.Center),
            )
        }

        val scrubPreview by controller.scrubPreviewFlow.collectAsState()
        val previewStrips by controller.previewStripsFlow.collectAsState()
        val currentMediaKey = state.currentFile?.let { AstraDatabase.buildMediaKey(it.uri, it.sizeBytes) }

        // Independent floating preview strip above the control card — zero impact on control card height
        if (controlsVisible && scrubPreview.isScrubbing) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 164.dp),
                contentAlignment = Alignment.BottomCenter,
            ) {
                FloatingScrubPreviewOverlay(
                    scrubState = scrubPreview,
                    strip = currentMediaKey?.let { previewStrips[it] },
                    applyViewGlassMaterial = true,
                )
            }
        }

        // Single compact control card anchored at bottom center; completely hidden when auto-hidden.
        // Clicking anywhere on the video toggles it back on immediately.
        if (controlsVisible) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 14.dp),
                contentAlignment = Alignment.BottomCenter,
            ) {
                UnifiedPlayerControlCard(
                    state = state,
                    controller = controller,
                    activeDrawer = activeDrawer,
                    onDrawerChange = {
                        activeDrawer = it
                        wakeAndResetTimer()
                    },
                    onExitToLibrary = {
                        coroutineScope.launch(Dispatchers.Main.immediate) {
                            controller.closePlayer()
                        }
                    },
                    onTogglePassthrough = { passthrough ->
                        controller.switchImmersiveStageStyle(
                            stageNavigator = navigator,
                            passthrough = passthrough,
                        )
                    },
                    onToggleHideHands = { hidden ->
                        controller.setHideHandsInStage(hidden)
                    },
                    onToggleViewOrientationLocked = { locked ->
                        controller.setViewOrientationLocked(locked)
                    },
                    onUserInteraction = wakeAndResetTimer,
                    onScrubbingChanged = { isScrubbing = it },
                    applyViewGlassMaterial = true,
                )
            }
        }
    }
}

private const val PLANAR_AUTO_HIDE_MS = 4_000L
private const val PLANAR_SUBTITLE_ATTACHMENT = "astra_planar_subtitle"
