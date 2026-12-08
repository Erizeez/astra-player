package com.astra.player.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.astra.player.R
import com.astra.player.data.CredentialStatus
import com.astra.player.model.LibraryViewMode
import com.astra.player.model.ListThumbnailStyle
import com.astra.player.model.SourceProtocol
import com.astra.player.model.VaultLockPolicy
import com.astra.player.model.formatByteSize
import com.astra.player.player.AstraUiState
import com.astra.player.player.PlayerController
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.HorizontalDivider
import com.pico.spatial.ui.design.Icon
import com.pico.spatial.ui.design.IconButton
import com.pico.spatial.ui.design.IconButtonDefaults
import com.pico.spatial.ui.design.ListItem
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.SegmentControl
import com.pico.spatial.ui.design.SegmentControlDefaults
import com.pico.spatial.ui.design.SegmentItem
import com.pico.spatial.ui.design.Slider
import com.pico.spatial.ui.design.SliderDefaults
import com.pico.spatial.ui.design.Switch
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.TitleAlignment
import com.pico.spatial.ui.design.TitleBar
import com.pico.spatial.ui.design.containerCornerRadius
import com.pico.spatial.ui.design.itemContentPadding
import com.pico.spatial.ui.design.menu.Menu
import com.pico.spatial.ui.design.menu.MenuItem
import com.pico.spatial.ui.design.menu.rememberMenuPositionProvider
import com.pico.spatial.ui.design.textStyle
import com.pico.spatial.ui.design.windows.popup.HorizontalPlacement
import com.pico.spatial.ui.design.windows.popup.VerticalPlacement
import kotlin.math.roundToInt

enum class SettingsTab(val label: String) {
    DISPLAY("视图与展示"),
    PLAYBACK("播放与空间"),
    PREVIEW_CACHE("预览与缓存"),
    SECURITY_VAULT("安全与凭证"),
}

@Composable
fun ColumnScope.SettingsView(
    state: AstraUiState,
    controller: PlayerController,
    queueRemaining: Int,
    initialTab: SettingsTab = SettingsTab.DISPLAY,
    onOpenQueueSheet: () -> Unit,
    onRequestVaultPinDialog: (VaultPinDialogMode) -> Unit,
) {
    var activeTab by remember(initialTab) { mutableStateOf(initialTab) }

    TitleBar(
        modifier = Modifier.fillMaxWidth(),
        titleAlignment = TitleAlignment.Center,
        title = { Text("设置", fontWeight = FontWeight.Bold) },
        trailingActions = {
            Button(
                onClick = { controller.openOnboardingReplay() },
                size = ButtonDefaults.Small,
                colors = AstraButtonStyles.secondaryButtonColors(),
            ) { Text("特性引导") }
            QueueTitleBarButton(remaining = queueRemaining, onClick = onOpenQueueSheet)
        },
    )

    Column(
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val segSize = SegmentControlDefaults.Small
        SegmentControl(
            modifier = Modifier.height(segSize.height),
            cornerRadius = segSize.containerCornerRadius(),
        ) {
            SettingsTab.entries.forEach { tab ->
                SegmentItem(
                    selected = activeTab == tab,
                    onClick = { activeTab = tab },
                    title = { Text(tab.label) },
                    contentPadding = segSize.itemContentPadding(),
                    textStyle = segSize.textStyle(),
                )
            }
        }

        when (activeTab) {
            SettingsTab.DISPLAY -> DisplaySettingsTab(state = state, controller = controller)
            SettingsTab.PLAYBACK -> PlaybackSettingsTab(state = state, controller = controller)
            SettingsTab.PREVIEW_CACHE -> PreviewCacheSettingsTab(state = state, controller = controller)
            SettingsTab.SECURITY_VAULT -> SecurityVaultSettingsTab(
                state = state,
                controller = controller,
                onRequestVaultPinDialog = onRequestVaultPinDialog,
            )
        }
    }
}

@Composable
private fun ColumnScope.DisplaySettingsTab(
    state: AstraUiState,
    controller: PlayerController,
) {
    var resetTipNotice by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.weight(1f).fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            ListItem(
                headlineContent = { Text("默认片库浏览视图") },
                supportingContent = {
                    Text(
                        "网格视图以单张非黑封面展示，列表视图支持单图或多帧时间轴条",
                        color = PicoTheme.colorScheme.labelSecondary,
                    )
                },
                trailingContent = {
                    val segSize = SegmentControlDefaults.Small
                    SegmentControl(
                        modifier = Modifier.height(segSize.height),
                        cornerRadius = segSize.containerCornerRadius(),
                    ) {
                        LibraryViewMode.entries.forEach { mode ->
                            SegmentItem(
                                selected = state.libraryViewMode == mode,
                                onClick = { controller.setLibraryViewMode(mode, triggerContextualPrompt = true) },
                                title = { Text(mode.label) },
                                contentPadding = segSize.itemContentPadding(),
                                textStyle = segSize.textStyle(),
                            )
                        }
                    }
                },
            )
        }

        item {
            ListItem(
                headlineContent = { Text("列表视图缩略图方式") },
                supportingContent = {
                    Text(
                        if (state.listThumbnailStyle == ListThumbnailStyle.MULTI_STRIP) {
                            "多张缩略图条：已开启后台多帧抽取（消耗更多 CPU 与带宽）"
                        } else {
                            "单张缩略图：轻量单封面，与网格视图共用首帧缓存"
                        },
                        color = PicoTheme.colorScheme.labelSecondary,
                    )
                },
                trailingContent = {
                    val segSize = SegmentControlDefaults.Small
                    SegmentControl(
                        modifier = Modifier.height(segSize.height),
                        cornerRadius = segSize.containerCornerRadius(),
                    ) {
                        ListThumbnailStyle.entries.forEach { style ->
                            SegmentItem(
                                selected = state.listThumbnailStyle == style,
                                onClick = { controller.setListThumbnailStyle(style) },
                                title = { Text(style.label) },
                                contentPadding = segSize.itemContentPadding(),
                                textStyle = segSize.textStyle(),
                            )
                        }
                    }
                },
            )
        }

        item {
            ListItem(
                headlineContent = { Text("自动跳过大面积黑屏封面") },
                supportingContent = {
                    Text(
                        "若视频第 1 张缩略图检测到黑屏片头，自动向后顺延选取第一张有效画面",
                        color = PicoTheme.colorScheme.labelSecondary,
                    )
                },
                trailingContent = {
                    Switch(
                        checked = state.skipBlackCoverFrames,
                        onCheckedChange = { controller.setSkipBlackCoverFrames(it) },
                    )
                },
            )
        }

        item {
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
        }

        item {
            ListItem(
                headlineContent = { Text("帮助与引导") },
                supportingContent = {
                    Text(
                        if (resetTipNotice) "已重置上下文功能提示，下次使用相关功能时将重新提示"
                        else "Astra Player 0.1.0 · 支持本地/SMB/WebDAV/DLNA 与 4K/8K VR 播放",
                        color = PicoTheme.colorScheme.labelSecondary,
                    )
                },
                trailingContent = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                controller.resetContextualFeaturePrompts()
                                resetTipNotice = true
                            },
                            size = ButtonDefaults.Small,
                            colors = AstraButtonStyles.secondaryButtonColors(),
                        ) { Text("重置功能提示") }
                        Button(
                            onClick = { controller.openOnboardingReplay() },
                            size = ButtonDefaults.Small,
                            colors = AstraButtonStyles.primaryButtonColors(),
                        ) { Text("重看引导") }
                    }
                },
            )
        }
    }
}

@Composable
private fun ColumnScope.PlaybackSettingsTab(
    state: AstraUiState,
    controller: PlayerController,
) {
    LazyColumn(
        modifier = Modifier.weight(1f).fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            ListItem(
                headlineContent = { Text("沉浸影院默认隐藏双手") },
                supportingContent = {
                    Text(
                        "在全空间 VR Stage 中隐藏手部渲染模型，减少观影遮挡",
                        color = PicoTheme.colorScheme.labelSecondary,
                    )
                },
                trailingContent = {
                    Switch(
                        checked = state.hideHandsInStage,
                        onCheckedChange = { controller.setHideHandsInStage(it) },
                    )
                },
            )
        }

        item {
            ListItem(
                headlineContent = { Text("播放时提取进度条悬浮多帧预览") },
                supportingContent = {
                    Text(
                        "仅针对当前正在播放的视频按需生成 20 帧用于拖动条预览，不影响片库目录资源",
                        color = PicoTheme.colorScheme.labelSecondary,
                    )
                },
                trailingContent = {
                    Switch(
                        checked = state.playbackScrubPreviewEnabled,
                        onCheckedChange = { controller.setPlaybackScrubPreviewEnabled(it) },
                    )
                },
            )
        }
    }
}

@Composable
private fun ColumnScope.PreviewCacheSettingsTab(
    state: AstraUiState,
    controller: PlayerController,
) {
    val previewCacheBytes by controller.previewCacheBytesFlow.collectAsState()

    LazyColumn(
        modifier = Modifier.weight(1f).fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            ListItem(
                headlineContent = { Text("自动提取列表多帧预览条（20 帧）") },
                supportingContent = {
                    Text(
                        "默认关闭以节省资源。开启后浏览目录将自动提取多张缩略图，会增加 CPU、局域网流量与缓存占用",
                        color = PicoTheme.colorScheme.labelSecondary,
                    )
                },
                trailingContent = {
                    Switch(
                        checked = state.multiFrameLibraryPreviewEnabled,
                        onCheckedChange = { controller.setMultiFrameLibraryPreviewEnabled(it) },
                    )
                },
            )
        }

        item {
            ListItem(
                headlineContent = { Text("加密缓存视频缩略图") },
                supportingContent = {
                    Text(
                        "AES-256-GCM 私密缓存 · 当前占用 ${formatByteSize(previewCacheBytes)}",
                        color = PicoTheme.colorScheme.labelSecondary,
                    )
                },
                trailingContent = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (previewCacheBytes > 0L) {
                            Button(
                                onClick = { controller.clearPreviewCache() },
                                size = ButtonDefaults.Small,
                                colors = AstraButtonStyles.secondaryButtonColors(),
                            ) { Text("清空") }
                        }
                        Switch(
                            checked = state.previewDiskCacheEnabled,
                            onCheckedChange = { controller.setPreviewDiskCacheEnabled(it) },
                        )
                    }
                },
            )
        }

        item {
            ListItem(
                headlineContent = { Text("后台缩略图提取并发数  ${state.previewConcurrency}") },
                supportingContent = {
                    Text(
                        "并发越高加载越快，但对低功耗设备或机械硬盘 NAS 压力越大",
                        color = PicoTheme.colorScheme.labelSecondary,
                    )
                },
                trailingContent = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            onClick = { controller.setPreviewConcurrency(state.previewConcurrency - 1) },
                            enabled = state.previewConcurrency > 1,
                            size = ButtonDefaults.Small,
                            colors = AstraButtonStyles.secondaryButtonColors(),
                        ) { Text("-") }
                        Slider(
                            value = state.previewConcurrency.toFloat(),
                            onValueChange = { controller.setPreviewConcurrency(it.roundToInt()) },
                            valueRange = 1f..20f,
                            sliderSpec = SliderDefaults.Small,
                            modifier = Modifier.width(180.dp),
                        )
                        Button(
                            onClick = { controller.setPreviewConcurrency(state.previewConcurrency + 1) },
                            enabled = state.previewConcurrency < 20,
                            size = ButtonDefaults.Small,
                            colors = AstraButtonStyles.secondaryButtonColors(),
                        ) { Text("+") }
                    }
                },
            )
        }
    }
}

@Composable
private fun ColumnScope.SecurityVaultSettingsTab(
    state: AstraUiState,
    controller: PlayerController,
    onRequestVaultPinDialog: (VaultPinDialogMode) -> Unit,
) {
    val authServers = state.savedServers.filter {
        it.protocol == SourceProtocol.SMB || it.protocol == SourceProtocol.WEBDAV
    }
    var showPolicyMenu by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.weight(1f).fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            ListItem(
                leadingContent = {
                    Icon(
                        painter = painterResource(R.drawable.ic_astra_lock),
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = if (state.isVaultEnabled) PicoTheme.colorScheme.interaction else PicoTheme.colorScheme.labelSecondary,
                    )
                },
                headlineContent = { Text("全局应用保险箱密码锁") },
                supportingContent = {
                    Text(
                        if (state.isVaultEnabled) {
                            "已开启 ${state.vaultPinLength} 位数字密码 · ${state.vaultAutoLockPolicy.label}"
                        } else {
                            "支持设置 4 位或 6 位数字密码，冷启动或切后台返回时需验证密码"
                        },
                        color = PicoTheme.colorScheme.labelSecondary,
                    )
                },
                trailingContent = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (state.isVaultEnabled) {
                            Button(
                                onClick = { controller.lockAppNow() },
                                size = ButtonDefaults.Small,
                                colors = AstraButtonStyles.secondaryButtonColors(),
                            ) { Text("立即锁定") }
                            Button(
                                onClick = { onRequestVaultPinDialog(VaultPinDialogMode.CHANGE) },
                                size = ButtonDefaults.Small,
                                colors = AstraButtonStyles.secondaryButtonColors(),
                            ) { Text("改密码") }
                        }
                        Switch(
                            checked = state.isVaultEnabled,
                            onCheckedChange = { wantEnable ->
                                onRequestVaultPinDialog(
                                    if (wantEnable) VaultPinDialogMode.ENABLE else VaultPinDialogMode.DISABLE
                                )
                            },
                        )
                    }
                },
            )
        }

        if (state.isVaultEnabled) {
            item {
                ListItem(
                    headlineContent = { Text("自动锁定策略") },
                    supportingContent = {
                        Text(
                            "切换至全空间沉浸播放不会触发后台锁定",
                            color = PicoTheme.colorScheme.labelSecondary,
                        )
                    },
                    trailingContent = {
                        Box {
                            Button(
                                onClick = { showPolicyMenu = true },
                                size = ButtonDefaults.Small,
                                colors = AstraButtonStyles.secondaryButtonColors(),
                            ) { Text(state.vaultAutoLockPolicy.label) }
                            if (showPolicyMenu) {
                                Menu(
                                    onDismissRequest = { showPolicyMenu = false },
                                    positionProvider = rememberMenuPositionProvider(
                                        horizontalPlacement = HorizontalPlacement.alignEnd(),
                                        verticalPlacement = VerticalPlacement.below(8.dp),
                                    ),
                                ) {
                                    VaultLockPolicy.entries.forEach { policy ->
                                        val selected = state.vaultAutoLockPolicy == policy
                                        MenuItem(
                                            title = { Text(policy.label) },
                                            onClick = {
                                                controller.setVaultAutoLockPolicy(policy)
                                                showPolicyMenu = false
                                            },
                                            trailingIcon = if (selected) {
                                                {
                                                    Icon(
                                                        painter = painterResource(R.drawable.ic_astra_check),
                                                        contentDescription = "已选中",
                                                        modifier = Modifier.size(16.dp),
                                                        tint = PicoTheme.colorScheme.interaction,
                                                    )
                                                }
                                            } else null,
                                        )
                                    }
                                }
                            }
                        }
                    },
                )
            }
        }

        item {
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
        }

        item {
            ListItem(
                headlineContent = { Text("默认自动保存 NAS 连接凭证") },
                supportingContent = {
                    Text(
                        "使用 Android Keystore AES-256 加密存储账号密码",
                        color = PicoTheme.colorScheme.labelSecondary,
                    )
                },
                trailingContent = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (authServers.isNotEmpty()) {
                            Button(
                                onClick = { controller.clearAllCredentials() },
                                size = ButtonDefaults.Small,
                                colors = AstraButtonStyles.destructiveButtonColors(),
                            ) { Text("清除全部凭证") }
                        }
                        Switch(
                            checked = state.defaultAutoSaveCredentials,
                            onCheckedChange = { controller.setDefaultAutoSaveCredentials(it) },
                        )
                    }
                },
            )
        }

        if (authServers.isEmpty()) {
            item {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("暂无需要认证的 NAS 凭证记录", color = PicoTheme.colorScheme.labelSecondary)
                }
            }
        } else {
            items(authServers, key = { it.id }) { srv ->
                val status = state.credentialStatuses[srv.id] ?: CredentialStatus.NOT_STORED
                val subtitle = buildList {
                    add("${srv.host}:${srv.port}")
                    if (!srv.isGuest && srv.username.isNotBlank()) add(srv.username)
                    add(compactCredentialStatus(status))
                }.joinToString(" · ")

                ListItem(
                    leadingContent = { Icon(painterResource(R.drawable.ic_astra_key), null, Modifier.size(20.dp)) },
                    headlineContent = { Text(srv.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    supportingContent = { Text(subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    trailingContent = {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (!srv.isGuest) {
                                Switch(
                                    checked = srv.rememberCredentials,
                                    onCheckedChange = { controller.setServerRememberCredentials(srv.id, it) },
                                )
                            }
                            IconButton(
                                onClick = { controller.promptEditCredentials(srv) },
                                size = IconButtonDefaults.Small,
                                colors = AstraButtonStyles.toolbarIconColors(),
                            ) {
                                Icon(painterResource(R.drawable.ic_astra_edit), "修改", Modifier.size(16.dp))
                            }
                            IconButton(
                                onClick = { controller.clearServerCredentials(srv.id) },
                                size = IconButtonDefaults.Small,
                                colors = AstraButtonStyles.toolbarIconColors(),
                            ) {
                                Icon(painterResource(R.drawable.ic_astra_trash), "清除", Modifier.size(16.dp))
                            }
                        }
                    },
                )
            }
        }
    }
}

private fun compactCredentialStatus(status: CredentialStatus): String = when (status) {
    CredentialStatus.PERSISTED_ENCRYPTED -> "已保存"
    CredentialStatus.SESSION_ONLY -> "仅本次会话"
    CredentialStatus.NOT_STORED -> "未保存"
    CredentialStatus.GUEST -> "访客"
    CredentialStatus.NOT_REQUIRED -> ""
}
