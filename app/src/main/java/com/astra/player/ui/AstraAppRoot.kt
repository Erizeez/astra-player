package com.astra.player.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.astra.player.model.NasServerConfig
import com.astra.player.platform.AstraApp
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.pico.spatial.ui.platform.containers.LocalWindowContainerParamsUpdater

@Composable
fun AstraAppRoot() {
    val controller = AstraApp.controller
    val state by controller.uiState.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    val navigator = LocalSpatialNavigator.current
    val windowUpdater = LocalWindowContainerParamsUpdater.current

    var showAddServer by remember { mutableStateOf(false) }
    var editingServer by remember { mutableStateOf<NasServerConfig?>(null) }
    var showPreviewQueue by remember { mutableStateOf(false) }
    var settingsInitialTab by remember { mutableStateOf(SettingsTab.DISPLAY) }
    var vaultPinDialogMode by remember { mutableStateOf<VaultPinDialogMode?>(null) }
    val queueSummary by controller.previewQueueSummaryFlow.collectAsState()

    DisposableEffect(navigator) {
        controller.mainWindowNavigator = navigator
        onDispose {
            if (controller.mainWindowNavigator == navigator) {
                controller.mainWindowNavigator = null
            }
        }
    }

    // Turn off the full-size window frosted-glass card during video playback so only the video
    // and the compact single control card are visible; restore it in the library view.
    LaunchedEffect(state.isPlayerOpen) {
        windowUpdater.toggleMaterialBackground(!state.isPlayerOpen)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            // Do not pause playback when the main window is intentionally minimized for Immersive Stage
            if (event == Lifecycle.Event.ON_PAUSE && !controller.uiState.value.isImmersiveStageOpen) {
                controller.onAppBackgrounded()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        if (state.isPlayerOpen && !state.isImmersiveStageOpen) {
            PlanarPlayerScreen(state = state, controller = controller)
        } else if (state.isPlayerOpen) {
            // While Immersive Stage is active directly, skip mounting PlanarPlayerScreen ECS entities
            Box(modifier = Modifier.fillMaxSize())
        } else {
            LibraryScreen(
                state = state,
                controller = controller,
                settingsInitialTab = settingsInitialTab,
                onRequestAddServer = { edit ->
                    editingServer = edit
                    showAddServer = true
                },
                onOpenQueueSheet = { showPreviewQueue = true },
                onRequestVaultPinDialog = { mode -> vaultPinDialogMode = mode },
            )
        }

        if (!state.isAppLocked && showPreviewQueue) {
            PreviewQueueOverlay(
                summary = queueSummary,
                concurrency = state.previewConcurrency,
                onJumpToDirectory = { dir ->
                    showPreviewQueue = false
                    controller.jumpToQueuedDirectory(dir.dirUri, dir.dirTitle)
                },
                onCancelDirectory = { dirUri -> controller.cancelDirectoryPreviewQueue(dirUri) },
                onCancelAll = { controller.cancelAllPreviewQueues() },
                onDismiss = { showPreviewQueue = false },
            )
        }

        if (!state.isAppLocked && showAddServer) {
            AddServerOverlay(
                defaultRememberCredentials = state.defaultAutoSaveCredentials,
                editingServer = editingServer,
                discoveredServers = state.discoveredServers,
                isDiscovering = state.isDiscovering,
                discoverError = state.discoverError,
                onTriggerDiscover = { proto -> controller.discoverServers(proto) },
                onDelete = { id ->
                    controller.deleteServer(id)
                    controller.clearDiscoveredServers()
                    showAddServer = false
                    editingServer = null
                },
                onDismiss = {
                    controller.clearDiscoveredServers()
                    showAddServer = false
                    editingServer = null
                },
                onSave = { cfg ->
                    controller.saveServer(cfg, openAfterSave = true)
                    controller.clearDiscoveredServers()
                    showAddServer = false
                    editingServer = null
                },
            )
        }

        if (!state.isAppLocked) {
            state.pendingCredentialPrompt?.let { promptReq ->
                CredentialPromptOverlay(
                    request = promptReq,
                    defaultAutoSave = state.defaultAutoSaveCredentials,
                    onDismiss = { controller.dismissCredentialPrompt() },
                    onSubmit = { user, pass, domain, isGuest, remember ->
                        controller.submitCredentials(
                            serverId = promptReq.server.id,
                            username = user,
                            password = pass,
                            domain = domain,
                            isGuest = isGuest,
                            rememberCredentials = remember,
                        )
                    },
                )
            }

            vaultPinDialogMode?.let { mode ->
                VaultPinSetupSheet(
                    mode = mode,
                    currentPinLength = state.vaultPinLength,
                    initialLockoutRemainingMs = controller.vaultStore.getRemainingLockoutMs(),
                    onVerifyCurrent = { pin -> controller.verifyVaultPin(pin) },
                    onEnableNewPin = { newPin -> controller.setupVaultPin(newPin) },
                    onChangePin = { cur, newPin -> controller.changeVaultPin(cur, newPin) },
                    onDisableVault = { cur -> controller.disableVault(cur) },
                    onDismiss = { vaultPinDialogMode = null },
                )
            }

            if (state.showListFilmstripPrompt) {
                ListFilmstripPromptSheet(
                    onEnableMultiFrame = { controller.respondToListFilmstripPrompt(enableMultiFrame = true) },
                    onKeepSingleCover = { controller.respondToListFilmstripPrompt(enableMultiFrame = false) },
                )
            }

            if (state.showOnboarding) {
                OnboardingSheet(
                    onOpenVaultSettings = {
                        controller.completeOnboarding()
                        settingsInitialTab = SettingsTab.SECURITY_VAULT
                        controller.selectSettings()
                        vaultPinDialogMode = VaultPinDialogMode.ENABLE
                    },
                    onFinish = { controller.completeOnboarding() },
                )
            }
        }

        if (state.isAppLocked) {
            VaultLockOverlay(
                pinLength = state.vaultPinLength,
                initialLockoutRemainingMs = controller.vaultStore.getRemainingLockoutMs(),
                onVerifyPin = { pin -> controller.verifyVaultPin(pin) },
            )
        }
    }
}
