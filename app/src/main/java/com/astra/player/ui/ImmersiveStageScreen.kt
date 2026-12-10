package com.astra.player.ui

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.astra.player.data.AstraDatabase
import com.astra.player.platform.AstraApp
import com.astra.player.player.EnginePlaybackState
import com.astra.player.player.PlayerController
import com.astra.player.tiled.TiledVideoEngine
import com.astra.player.vr.StageViewTransform
import com.pico.spatial.core.ecs.CollisionComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.InteractableComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.PhysicsMaterialResource
import com.pico.spatial.core.ecs.resource.ShapeResource
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.CircularProgressDefaults
import com.pico.spatial.ui.design.CircularProgressIndicator
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.content.AttachmentPanelStyle
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.gesture.TargetEntity
import com.pico.spatial.ui.foundation.gesture.detectSpatialDragGesture
import com.pico.spatial.ui.foundation.gesture.detectSpatialTapGesture
import com.pico.spatial.ui.platform.LengthUnit
import com.pico.spatial.ui.platform.LocalPhysicalLengthConverter
import com.pico.spatial.ui.platform.LocalStageUpperLimbRenderModelManager
import com.pico.spatial.ui.platform.Material
import com.pico.spatial.ui.platform.MaterialHighlight
import com.pico.spatial.ui.platform.ability.UpperLimbRenderMode
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import kotlinx.coroutines.delay

/**
 * Full Space / Mixed Stage hosting immersive VR 180°, VR 360°, Fisheye 180°–220°, or Giant Cinema
 * screens with a single compact floating control card and omnidirectional tap-on-video toggle.
 */
@Composable
fun ImmersiveStageScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val controller = AstraApp.controller
    val state by controller.uiState.collectAsState()
    val tiledDiag by controller.tiledDiagnosticsFlow.collectAsState()
    val viewOrientation by controller.viewOrientationFlow.collectAsState()
    val scrubPreview by controller.scrubPreviewFlow.collectAsState()
    val previewStrips by controller.previewStripsFlow.collectAsState()
    val currentMediaKey = state.currentFile?.let { AstraDatabase.buildMediaKey(it.uri, it.sizeBytes) }
    val stageNavigator = LocalSpatialNavigator.current
    val upperLimbManager = LocalStageUpperLimbRenderModelManager.current
    val density = LocalDensity.current
    val physicalLengthConverter = LocalPhysicalLengthConverter.current

    LaunchedEffect(Unit) {
        controller.maybeTriggerStageFeatureTip()
    }
    LaunchedEffect(state.showStageFeatureTip) {
        if (state.showStageFeatureTip) {
            delay(6_000L)
            controller.dismissStageFeatureTip()
        }
    }
    var activeDrawer by remember { mutableStateOf(ActiveDrawer.NONE) }
    var controlsVisible by remember { mutableStateOf(true) }
    var isScrubbing by remember { mutableStateOf(false) }
    var interactionToken by remember { mutableIntStateOf(0) }
    var mainWindowMinimized by remember(stageNavigator) { mutableStateOf(false) }

    // Minimize "AstraMainWindow" from inside the active Stage (following PICO SDK SkeletonPose pattern)
    // with short retry until the Stage transition finishes so focus always lands cleanly on the video.
    LaunchedEffect(stageNavigator) {
        var attempt = 0
        while (!mainWindowMinimized && attempt < 10) {
            val ok = runCatching {
                stageNavigator.minimizeWindowContainer(PlayerController.MAIN_WINDOW_ID)
            }.getOrDefault(false) || runCatching {
                controller.mainWindowNavigator?.minimizeWindowContainer(PlayerController.MAIN_WINDOW_ID) ?: false
            }.getOrDefault(false) || runCatching {
                controller.mainWindowNavigator?.minimizeWindowContainer() ?: false
            }.getOrDefault(false)
            Log.i("AstraStage", "minimizeMainWindow attempt=$attempt ok=$ok")
            if (ok) {
                mainWindowMinimized = true
                break
            }
            attempt++
            delay(50L)
        }
    }

    DisposableEffect(stageNavigator, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    if (!mainWindowMinimized) {
                        val ok = runCatching {
                            stageNavigator.minimizeWindowContainer(PlayerController.MAIN_WINDOW_ID)
                        }.getOrDefault(false)
                        if (ok) mainWindowMinimized = true
                    }
                }
                Lifecycle.Event.ON_STOP -> {
                    if (mainWindowMinimized && !controller.isSwitchingStageStyle() && !controller.isExitingStage()) {
                        if (runCatching { stageNavigator.restoreWindowContainer(PlayerController.MAIN_WINDOW_ID) }.getOrDefault(false)) {
                            mainWindowMinimized = false
                        }
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (mainWindowMinimized && !controller.isSwitchingStageStyle() && !controller.isExitingStage()) {
                runCatching { stageNavigator.restoreWindowContainer(PlayerController.MAIN_WINDOW_ID) }
                mainWindowMinimized = false
            }
        }
    }

    val wakeAndResetTimer: () -> Unit = {
        controlsVisible = true
        interactionToken++
    }

    var lastDragAtMs by remember { mutableStateOf(0L) }
    val toggleControlsOnVideoTap by rememberUpdatedState {
        // Suppress accidental tap-toggle right as a view-orientation drag finishes
        if (android.os.SystemClock.uptimeMillis() - lastDragAtMs < 180L) {
            return@rememberUpdatedState
        }
        if (controlsVisible) {
            activeDrawer = ActiveDrawer.NONE
            controlsVisible = false
        } else {
            controlsVisible = true
            interactionToken++
        }
    }

    val domeEntity = remember { Entity().apply { setName("AstraImmersiveVideoEntity") } }
    val tileEntities = remember {
        List(TiledVideoEngine.MAX_TILE_SLOTS) { idx ->
            Entity().apply {
                setName("AstraTiledOverlay_$idx")
                enabled = false
            }
        }
    }

    // Complementary solid black rear shells for 180° / Fisheye 180°–220° domes + zero-flicker
    // 360° progressive dimming shells (Mixed VST 0% <-> pure black cinema/VR 100%).
    val backdropEntities = remember { StageViewTransform.createBlackBackdropEntities() }
    val dimmingShells = remember { StageViewTransform.createEnvironmentDimmingShells() }

    // 6 invisible omnidirectional tap-catcher planes surrounding eye position (radius 2.4m, behind the 1.45m control card)
    // so tapping/trigger-clicking anywhere on the video reliably reveals or hides the control card.
    val tapWalls = remember { createOmnidirectionalTapWalls() }

    DisposableEffect(domeEntity) {
        controller.onImmersiveStageMounted(domeEntity, tileEntities)
        onDispose {
            controller.onImmersiveStageDisposed(domeEntity)
            domeEntity.destroy()
            tileEntities.forEach { runCatching { it.destroy() } }
            backdropEntities.values.forEach { runCatching { it.destroy() } }
            runCatching { dimmingShells.opaqueShell.destroy() }
            runCatching { dimmingShells.transparentShell.destroy() }
            tapWalls.forEach { runCatching { it.destroy() } }
        }
    }

    LaunchedEffect(state.meshRevision, state.vrDecision) {
        controller.rebindActiveVideoEntity()
    }

    // Apply hand/upper-limb visibility in-place with zero Stage restart
    LaunchedEffect(state.hideHandsInStage, upperLimbManager) {
        val mode = if (state.hideHandsInStage) UpperLimbRenderMode.Hidden else UpperLimbRenderMode.Default
        val res = runCatching { upperLimbManager.setUpperLimbRenderMode(mode) }.getOrNull()
        Log.i("AstraStage", "setUpperLimbRenderMode mode=$mode result=$res")
    }

    // Auto-hide controls after 4 seconds of inactivity during active playback
    LaunchedEffect(controlsVisible, interactionToken, state.isPlaying, activeDrawer, isScrubbing, state.holdSpeedMode) {
        if (controlsVisible && state.isPlaying && activeDrawer == ActiveDrawer.NONE && !isScrubbing &&
            state.holdSpeedMode == com.astra.player.player.HoldSpeedMode.NONE
        ) {
            delay(CONTROLS_AUTO_HIDE_MS)
            controlsVisible = false
        }
    }

    // Reveal controls automatically when paused or ended
    LaunchedEffect(state.playbackState) {
        if (state.playbackState == EnginePlaybackState.PAUSED || state.playbackState == EnginePlaybackState.ENDED) {
            controlsVisible = true
        }
    }

    val isImmersiveDome = state.vrDecision.spec.projection.isImmersive
    val transparentPanelStyle = remember { AttachmentPanelStyle(backgroundMaterial = Material.None) }
    // Native PICO OS 6 Regular frosted-glass material (matches official Toolbar & AttachmentPanel specs)
    val glassCardStyle = remember {
        AttachmentPanelStyle(
            backgroundMaterial = Material.Regular,
            cornerRadius = 28.dp,
            highlight = MaterialHighlight.Automatic,
        )
    }

    val latestControlsVisible by rememberUpdatedState(controlsVisible)

    SpatialView(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(context) {
                detectSpatialTapGesture(
                    context = context,
                    targetedToEntity = TargetEntity.any { it.getName().startsWith(TAP_WALL_PREFIX) },
                ) {
                    toggleControlsOnVideoTap()
                }
            }
            .pointerInput(context, state.isViewOrientationLocked, density, physicalLengthConverter) {
                if (!state.isViewOrientationLocked) {
                    detectSpatialDragGesture(
                        context = context,
                        targetedToEntity = TargetEntity.any { it.getName().startsWith(TAP_WALL_PREFIX) },
                        onDragStart = { _, _ ->
                            lastDragAtMs = android.os.SystemClock.uptimeMillis()
                        },
                        onDragEnd = {
                            lastDragAtMs = android.os.SystemClock.uptimeMillis()
                        },
                        onDragCancel = {
                            lastDragAtMs = android.os.SystemClock.uptimeMillis()
                        },
                    ) { dragValue ->
                        lastDragAtMs = android.os.SystemClock.uptimeMillis()
                        val dxMeters = with(density) {
                            physicalLengthConverter.dpToLength(dragValue.dragAmount.x.toDp(), LengthUnit.Meters)
                        }
                        val dyMeters = with(density) {
                            physicalLengthConverter.dpToLength(dragValue.dragAmount.y.toDp(), LengthUnit.Meters)
                        }
                        controller.nudgeViewOrientation(deltaMetersX = dxMeters, deltaMetersY = dyMeters)
                        if (latestControlsVisible) {
                            interactionToken++
                        }
                    }
                }
            },
        attachments = {
            AttachmentPanel(id = STAGE_SUBTITLE_ID, style = transparentPanelStyle) {
                SubtitleOverlayPill(
                    text = state.activeSubtitleText,
                    config = state.subtitleConfig,
                )
            }
            // Instant loading/error indicator in Stage center while video prepares its first frame
            AttachmentPanel(id = STAGE_LOADING_ID, style = transparentPanelStyle) {
                val err = state.playbackError
                if (err != null) {
                    Text(
                        text = err,
                        style = PicoTheme.typography.bodySmall,
                        color = PicoTheme.colorScheme.error,
                    )
                } else if (state.playbackState == EnginePlaybackState.PREPARING || state.playbackState == EnginePlaybackState.BUFFERING) {
                    CircularProgressIndicator(progressSize = CircularProgressDefaults.Regular)
                }
            }
            // Independent floating scrub filmstrip above the control card so dragging NEVER resizes
            // or shifts the control card's AttachmentPanel.
            AttachmentPanel(id = STAGE_PREVIEW_ID, style = glassCardStyle) {
                PicoTheme {
                    FloatingScrubPreviewOverlay(
                        scrubState = scrubPreview,
                        strip = currentMediaKey?.let { previewStrips[it] },
                        applyViewGlassMaterial = false,
                    )
                }
            }
            AttachmentPanel(id = STAGE_CONTROLS_ID, style = glassCardStyle) {
                PicoTheme {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (tiledDiag.active) {
                            val activeSummary = tiledDiag.slots.joinToString(" ") { s ->
                                val tag = s.tileId ?: "--"
                                val mark = if (s.ready) "✓" else "…"
                                "$tag$mark"
                            }
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(PicoTheme.colorScheme.fillSecondary.copy(alpha = 0.80f))
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                val swapSummary = if (tiledDiag.lastSwapTotalMs > 0L) {
                                    " | 首帧${tiledDiag.lastSwapTotalMs}ms(IO:${tiledDiag.lastSwapIoMs}+解:${tiledDiag.lastSwapDecodeMs}+淡:${tiledDiag.lastSwapFadeMs})"
                                } else {
                                    ""
                                }
                                Text(
                                    text = "${tiledDiag.trackingSource.label} (${tiledDiag.gazeYawDeg.toInt()}°,${tiledDiag.gazePitchDeg.toInt()}°) | $activeSummary | 误差≤${tiledDiag.maxDriftMs}ms$swapSummary | 切${tiledDiag.totalSwitches}次",
                                    style = PicoTheme.typography.labelSmall,
                                    color = PicoTheme.colorScheme.labelPrimary,
                                )
                                Button(
                                    onClick = {
                                        controller.toggleTiledOverlayVisible()
                                        wakeAndResetTimer()
                                    },
                                    size = ButtonDefaults.Small,
                                    colors = AstraButtonStyles.ghostButtonColors(),
                                ) { Text(if (tiledDiag.tilesVisible) "高清层:开" else "高清层:关(底球)") }
                                Button(
                                    onClick = {
                                        controller.toggleTiledFrozen()
                                        wakeAndResetTimer()
                                    },
                                    size = ButtonDefaults.Small,
                                    colors = AstraButtonStyles.ghostButtonColors(),
                                ) { Text(if (tiledDiag.tilesFrozen) "已冻结切片" else "冻结看边界") }
                                Button(
                                    onClick = {
                                        controller.toggleTiledFeather()
                                        wakeAndResetTimer()
                                    },
                                    size = ButtonDefaults.Small,
                                    colors = AstraButtonStyles.ghostButtonColors(),
                                ) { Text(if (tiledDiag.featherEnabled) "羽化:开" else "羽化:关") }
                                Button(
                                    onClick = {
                                        controller.toggleTiledDebugOverlay()
                                        wakeAndResetTimer()
                                    },
                                    size = ButtonDefaults.Small,
                                    colors = AstraButtonStyles.ghostButtonColors(),
                                ) { Text(if (tiledDiag.debugOverlayEnabled) "调试线:开" else "调试线:关") }
                            }
                        }
                        if (state.showStageFeatureTip) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(PicoTheme.colorScheme.fillSecondary.copy(alpha = 0.72f))
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    text = "提示：支持透视/手势显示切换、短按±15秒与长按快进/倒退，VR 模式切换可自动记忆",
                                    style = PicoTheme.typography.labelSmall,
                                    color = PicoTheme.colorScheme.labelPrimary,
                                )
                                Button(
                                    onClick = { controller.dismissStageFeatureTip() },
                                    size = ButtonDefaults.Small,
                                    colors = AstraButtonStyles.ghostButtonColors(),
                                ) { Text("知道了") }
                            }
                        }
                        UnifiedPlayerControlCard(
                            state = state,
                            controller = controller,
                            activeDrawer = activeDrawer,
                            onDrawerChange = {
                                activeDrawer = it
                                wakeAndResetTimer()
                            },
                            onExitToLibrary = {
                                controller.exitImmersiveStage(stageNavigator = stageNavigator, closePlayer = true)
                            },
                            onTogglePassthrough = { passthrough ->
                                controller.togglePassthroughMode(passthrough)
                            },
                            onToggleHideHands = { hidden ->
                                controller.setHideHandsInStage(hidden)
                            },
                            onToggleViewOrientationLocked = { locked ->
                                controller.setViewOrientationLocked(locked)
                            },
                            onUserInteraction = wakeAndResetTimer,
                            onScrubbingChanged = { isScrubbing = it },
                            applyViewGlassMaterial = false,
                        )
                    }
                }
            }
        },
        initial = { content, attachments ->
            content.addEntity(domeEntity)
            tileEntities.forEach { content.addEntity(it) }
            backdropEntities.values.forEach { content.addEntity(it) }
            content.addEntity(dimmingShells.opaqueShell)
            content.addEntity(dimmingShells.transparentShell)
            tapWalls.forEach { content.addEntity(it) }

            attachments.entity(STAGE_SUBTITLE_ID)?.apply {
                content.addEntity(this)
            }
            attachments.entity(STAGE_LOADING_ID)?.apply {
                components[TransformComponent::class.java]?.setPosition(Vector3(0f, 1.45f, -2.0f))
                enabled = false
                content.addEntity(this)
            }
            attachments.entity(STAGE_PREVIEW_ID)?.apply {
                components[TransformComponent::class.java]?.apply {
                    setPosition(Vector3(0f, 1.30f, -1.28f))
                    setEulerAngles(EulerAngles(-8f, 0f, 0f))
                }
                enabled = false
                content.addEntity(this)
            }
            attachments.entity(STAGE_CONTROLS_ID)?.apply {
                components[TransformComponent::class.java]?.apply {
                    setPosition(Vector3(0f, 0.90f, -1.30f))
                    setEulerAngles(EulerAngles(-12f, 0f, 0f))
                }
                content.addEntity(this)
            }
        },
        update = { _, attachments ->
            val currentProjection = state.vrDecision.spec.projection
            domeEntity.components[TransformComponent::class.java]?.apply {
                if (isImmersiveDome) {
                    setPosition(Vector3(0f, StageViewTransform.EYE_HEIGHT_METERS, 0f))
                    setEulerAngles(EulerAngles(viewOrientation.pitchDeg, viewOrientation.yawDeg, 0f))
                } else {
                    val placement = StageViewTransform.computeCinemaPlacement(viewOrientation)
                    setPosition(Vector3(placement.x, placement.y, placement.z))
                    setEulerAngles(EulerAngles(placement.pitchDeg, placement.yawDeg, 0f))
                }
            }
            controller.updateTiledStageTransform(viewOrientation)

            StageViewTransform.applyEnvironmentImmersion(
                shells = dimmingShells,
                immersionRatio = state.stageImmersionRatio,
            )

            val showBackdrop = StageViewTransform.shouldShowOpaqueBlackBackdrop(
                projection = currentProjection,
                usePassthroughInStage = state.usePassthroughInStage,
                stageImmersionRatio = state.stageImmersionRatio,
            )
            val activeBackdropFov = if (showBackdrop) {
                StageViewTransform.backdropFovDegrees(currentProjection)
            } else {
                null
            }
            backdropEntities.forEach { (fovDeg, backdropEntity) ->
                val isActive = fovDeg == activeBackdropFov
                backdropEntity.enabled = isActive
                if (isActive) {
                    backdropEntity.components[TransformComponent::class.java]?.apply {
                        setPosition(Vector3(0f, StageViewTransform.EYE_HEIGHT_METERS, 0f))
                        setEulerAngles(EulerAngles(viewOrientation.pitchDeg, viewOrientation.yawDeg, 0f))
                    }
                }
            }

            // Completely hide/show the floating single control card without leaving any large panel behind
            attachments.entity(STAGE_CONTROLS_ID)?.enabled = controlsVisible
            // Independent scrub preview strip above controls — only visible while dragging
            attachments.entity(STAGE_PREVIEW_ID)?.enabled = controlsVisible && scrubPreview.isScrubbing
            // Instant center loading/error indicator while preparing/buffering
            attachments.entity(STAGE_LOADING_ID)?.enabled = state.playbackError != null ||
                state.playbackState == EnginePlaybackState.PREPARING ||
                state.playbackState == EnginePlaybackState.BUFFERING

            attachments.entity(STAGE_SUBTITLE_ID)?.apply {
                val showSub = state.subtitleConfig.enabled && !state.activeSubtitleText.isNullOrBlank()
                enabled = showSub
                if (showSub) {
                    val subPlacement = StageViewTransform.computeSubtitlePlacement(
                        orientation = viewOrientation,
                        distanceMeters = state.subtitleConfig.distanceMeters,
                        verticalOffsetDegrees = state.subtitleConfig.verticalOffsetDegrees,
                    )
                    components[TransformComponent::class.java]?.apply {
                        setPosition(Vector3(subPlacement.x, subPlacement.y, subPlacement.z))
                        setEulerAngles(EulerAngles(subPlacement.pitchDeg, subPlacement.yawDeg, 0f))
                    }
                }
            }
        },
    )
}

private fun createOmnidirectionalTapWalls(): List<Entity> {
    val eyeY = 1.45f
    val r = 2.4f
    val wallSpan = 5.4f
    val thickness = 0.06f
    val specs = listOf(
        Triple("${TAP_WALL_PREFIX}front", Vector3(0f, eyeY, -r), Vector3(wallSpan, wallSpan, thickness)),
        Triple("${TAP_WALL_PREFIX}back", Vector3(0f, eyeY, r), Vector3(wallSpan, wallSpan, thickness)),
        Triple("${TAP_WALL_PREFIX}left", Vector3(-r, eyeY, 0f), Vector3(thickness, wallSpan, wallSpan)),
        Triple("${TAP_WALL_PREFIX}right", Vector3(r, eyeY, 0f), Vector3(thickness, wallSpan, wallSpan)),
        Triple("${TAP_WALL_PREFIX}top", Vector3(0f, eyeY + r, 0f), Vector3(wallSpan, thickness, wallSpan)),
        Triple("${TAP_WALL_PREFIX}bottom", Vector3(0f, eyeY - r, 0f), Vector3(wallSpan, thickness, wallSpan)),
    )
    return specs.map { (name, pos, size) ->
        Entity().apply {
            setName(name)
            components[TransformComponent::class.java]?.setPosition(pos)
            components.set(InteractableComponent())
            components.set(
                CollisionComponent(
                    collisionShape = listOf(ShapeResource.createBox(size)),
                    physicsMaterial = PhysicsMaterialResource(),
                )
            )
        }
    }
}

private const val CONTROLS_AUTO_HIDE_MS = 4_000L
private const val TAP_WALL_PREFIX = "astra_tap_wall_"
private const val STAGE_SUBTITLE_ID = "astra_stage_subtitle"
private const val STAGE_LOADING_ID = "astra_stage_loading"
private const val STAGE_PREVIEW_ID = "astra_stage_preview"
private const val STAGE_CONTROLS_ID = "astra_stage_controls"
