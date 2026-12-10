package com.astra.player.ui

import android.content.Context
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.astra.player.R
import com.astra.player.data.AstraDatabase
import com.astra.player.model.FileSortField
import com.astra.player.model.LibraryViewMode
import com.astra.player.model.ListThumbnailStyle
import com.astra.player.model.NasServerConfig
import com.astra.player.model.SortDirection
import com.astra.player.model.SourceProtocol
import com.astra.player.model.formatByteSize
import com.astra.player.model.formatDurationMs
import com.astra.player.platform.StoragePermissions
import com.astra.player.player.AstraUiState
import com.astra.player.player.LibraryScrollMemory
import com.astra.player.player.PlayerController
import com.astra.player.player.ServerReachability
import com.astra.player.player.SidebarDestination
import com.astra.player.vr.FilenameVrClassifier
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.CircularProgressDefaults
import com.pico.spatial.ui.design.CircularProgressIndicator
import com.pico.spatial.ui.design.HorizontalDivider
import com.pico.spatial.ui.design.Icon
import com.pico.spatial.ui.design.IconButton
import com.pico.spatial.ui.design.IconButtonDefaults
import com.pico.spatial.ui.design.ListItem
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.SideNavigation
import com.pico.spatial.ui.design.SideNavigationItem
import com.pico.spatial.ui.design.SideNavigationSection
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.TitleAlignment
import com.pico.spatial.ui.design.TitleBar
import com.pico.spatial.ui.design.ToggleIconButton
import com.pico.spatial.ui.design.ToggleIconButtonDefaults
import com.pico.spatial.ui.design.menu.Menu
import com.pico.spatial.ui.design.menu.MenuItem
import com.pico.spatial.ui.design.menu.rememberMenuPositionProvider
import com.pico.spatial.ui.design.windows.popup.HorizontalPlacement
import com.pico.spatial.ui.design.windows.popup.VerticalPlacement
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.pico.spatial.ui.graphics.SpatialHoverStyle
import kotlinx.coroutines.flow.distinctUntilChanged

@Composable
fun LibraryScreen(
    state: AstraUiState,
    controller: PlayerController,
    settingsInitialTab: SettingsTab = SettingsTab.DISPLAY,
    onRequestAddServer: (NasServerConfig?) -> Unit,
    onOpenQueueSheet: () -> Unit,
    onRequestVaultPinDialog: (VaultPinDialogMode) -> Unit,
) {
    val queueSummary by controller.previewQueueSummaryFlow.collectAsState()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var autoRequestedLocalPerm by remember { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                controller.refreshLocalPermissionState(refreshIfChanged = true)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(
        state.activeDestination,
        state.hasLocalMediaPermission,
        state.hasAllFilesPermission,
        state.showOnboarding,
        state.isAppLocked,
    ) {
        if (!state.showOnboarding &&
            !state.isAppLocked &&
            state.activeDestination == SidebarDestination.LOCAL
        ) {
            if (!state.hasLocalMediaPermission && !autoRequestedLocalPerm) {
                autoRequestedLocalPerm = true
                StoragePermissions.requestMediaPermission(context, allowSettingsFallback = false)
            } else if (state.hasLocalMediaPermission &&
                !state.hasAllFilesPermission &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
            ) {
                val permPrefs = context.getSharedPreferences("astra_perm_prefs", Context.MODE_PRIVATE)
                if (!permPrefs.getBoolean("auto_prompted_all_files_v1", false)) {
                    permPrefs.edit().putBoolean("auto_prompted_all_files_v1", true).apply()
                    StoragePermissions.openAllFilesPermissionSettings(context)
                }
            }
        }
    }

    Row(modifier = Modifier.fillMaxSize()) {
        // Native PICO SideNavigation following official restoration baseline
        SideNavigation(
            modifier = Modifier.width(292.dp).fillMaxHeight(),
            header = {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(88.dp)
                        .padding(start = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Astra Player",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (state.isVaultEnabled) {
                            IconButton(
                                onClick = { controller.lockAppNow() },
                                size = IconButtonDefaults.Small,
                                colors = AstraButtonStyles.toolbarIconColors(),
                            ) {
                                Icon(painterResource(R.drawable.ic_astra_lock), "立即锁定", Modifier.size(18.dp))
                            }
                        }
                        ToggleIconButton(
                            checked = state.activeDestination == SidebarDestination.SETTINGS,
                            onCheckedChange = { controller.selectSettings() },
                            size = ToggleIconButtonDefaults.Small,
                            colors = AstraButtonStyles.toggleIconColors(),
                        ) {
                            Icon(painterResource(R.drawable.ic_astra_settings), "设置", Modifier.size(18.dp))
                        }
                    }
                }
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SidebarNavRow(
                    label = "最近播放",
                    iconRes = R.drawable.ic_astra_history,
                    selected = state.activeDestination == SidebarDestination.RECENT,
                    onClick = { controller.selectRecent() },
                )
                SidebarNavRow(
                    label = "收藏",
                    iconRes = R.drawable.ic_astra_star,
                    selected = state.activeDestination == SidebarDestination.FAVORITES,
                    onClick = { controller.selectFavorites() },
                )
            }

            val localRoots = remember { controller.localProvider.defaultRootPaths() }
            val matchedLocalRootUri = remember(state.activeDestination, state.currentDirUri, localRoots) {
                if (state.activeDestination != SidebarDestination.LOCAL) null
                else {
                    val cur = state.currentDirUri ?: return@remember null
                    localRoots
                        .filter { (_, uri) -> cur == uri || cur.startsWith("$uri/") }
                        .maxByOrNull { (_, uri) -> uri.length }
                        ?.second
                }
            }

            SideNavigationSection(title = { Text("本机存储") }) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    localRoots.forEach { (label, uri) ->
                        val shortLabel = label.removePrefix("本机").trim()
                        SidebarNavRow(
                            label = shortLabel,
                            iconRes = R.drawable.ic_astra_folder,
                            selected = matchedLocalRootUri == uri,
                            onClick = { controller.selectLocalRoot(uri, label) },
                        )
                    }
                }
            }

            SideNavigationSection(title = { Text("网络视频源") }) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    state.savedServers.forEach { srv ->
                        val reachability = state.serverReachability[srv.id] ?: ServerReachability.UNKNOWN
                        val isOffline = reachability == ServerReachability.OFFLINE
                        val iconRes = when (srv.protocol) {
                            SourceProtocol.SMB -> R.drawable.ic_astra_nas
                            SourceProtocol.WEBDAV -> R.drawable.ic_astra_cloud
                            SourceProtocol.DLNA -> R.drawable.ic_astra_cast
                            SourceProtocol.LOCAL -> R.drawable.ic_astra_folder
                        }
                        SidebarNavRow(
                            label = srv.name,
                            iconRes = iconRes,
                            selected = state.activeDestination == SidebarDestination.SERVER && state.selectedServerId == srv.id,
                            onClick = { controller.selectServerSource(srv.id) },
                            trailing = if (isOffline) {
                                {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_astra_disconnected),
                                        contentDescription = "未连接",
                                        modifier = Modifier.size(18.dp),
                                        tint = PicoTheme.colorScheme.error,
                                    )
                                }
                            } else null,
                        )
                    }

                    // Bottom entry: Add new video source using native SideNavigationItem hover & semantics
                    SidebarNavRow(
                        label = "添加网络源",
                        iconRes = R.drawable.ic_astra_plus,
                        selected = false,
                        onClick = { onRequestAddServer(null) },
                    )
                }
            }

            SideNavigationSection(title = { Text("最近浏览") }) {
                if (state.frequentDirs.isEmpty()) {
                    Text(
                        text = "点播视频后自动记录",
                        style = PicoTheme.typography.labelSmall,
                        color = PicoTheme.colorScheme.labelSecondary,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                } else {
                    // Fixed 3-row viewport (~3 * 48dp + gaps) with internal vertical scrolling for more
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 154.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        state.frequentDirs.forEach { freq ->
                            val iconRes = when (freq.protocol) {
                                SourceProtocol.SMB -> R.drawable.ic_astra_nas
                                SourceProtocol.WEBDAV -> R.drawable.ic_astra_cloud
                                SourceProtocol.DLNA -> R.drawable.ic_astra_cast
                                SourceProtocol.LOCAL -> R.drawable.ic_astra_folder
                            }
                            SidebarNavRow(
                                label = freq.name,
                                iconRes = iconRes,
                                selected = state.currentDirUri?.trimEnd('/') == freq.uri,
                                onClick = { controller.openFrequentDirectory(freq) },
                            )
                        }
                    }
                }
            }
        }

        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            when (state.activeDestination) {
                SidebarDestination.RECENT -> RecentHistoryView(
                    state = state,
                    controller = controller,
                    queueRemaining = queueSummary.totalRemaining,
                    onOpenQueueSheet = onOpenQueueSheet,
                )
                SidebarDestination.FAVORITES -> FavoritesView(
                    state = state,
                    controller = controller,
                    queueRemaining = queueSummary.totalRemaining,
                    onOpenQueueSheet = onOpenQueueSheet,
                )
                SidebarDestination.SETTINGS -> SettingsView(
                    state = state,
                    controller = controller,
                    queueRemaining = queueSummary.totalRemaining,
                    initialTab = settingsInitialTab,
                    onOpenQueueSheet = onOpenQueueSheet,
                    onRequestVaultPinDialog = onRequestVaultPinDialog,
                )
                SidebarDestination.LOCAL -> DirectoryBrowserView(
                    state = state,
                    controller = controller,
                    onEditServer = null,
                    queueRemaining = queueSummary.totalRemaining,
                    onOpenQueueSheet = onOpenQueueSheet,
                )
                SidebarDestination.SERVER -> DirectoryBrowserView(
                    state = state,
                    controller = controller,
                    onEditServer = state.selectedServer?.let { srv -> { onRequestAddServer(srv) } },
                    queueRemaining = queueSummary.totalRemaining,
                    onOpenQueueSheet = onOpenQueueSheet,
                )
            }
        }
    }
}

@Composable
private fun SidebarNavRow(
    label: String,
    iconRes: Int,
    selected: Boolean,
    onClick: () -> Unit,
    trailing: (@Composable BoxScope.() -> Unit)? = null,
) {
    // SDK 6.3.4 SideNavigationItem does not apply spatialHoverEffect internally;
    // wrap with clip -> spatialHoverEffect(Highlight) matching native ButtonKt RenderNode order.
    val itemShape = RoundedCornerShape(12.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(itemShape)
            .spatialHoverEffect(style = SpatialHoverStyle.Highlight),
    ) {
        SideNavigationItem(
            selected = selected,
            shape = itemShape,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            contentPadding = PaddingValues(8.dp),
            modifier = Modifier
                .heightIn(min = 48.dp)
                .clickable(onClick = onClick),
            leading = {
                Icon(painterResource(iconRes), null, Modifier.size(20.dp))
            },
            trailing = trailing,
        ) {
            Text(
                text = label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun QueueTitleBarButton(
    remaining: Int,
    onClick: () -> Unit,
) {
    if (remaining > 0) {
        Button(
            onClick = onClick,
            size = ButtonDefaults.Small,
            leadingIcon = { Icon(painterResource(R.drawable.ic_astra_queue), "处理队列", Modifier.size(16.dp)) },
            colors = AstraButtonStyles.primaryButtonColors(),
        ) {
            Text(remaining.toString(), maxLines = 1)
        }
    } else {
        IconButton(
            onClick = onClick,
            size = IconButtonDefaults.Small,
            colors = AstraButtonStyles.toolbarIconColors(),
        ) {
            Icon(painterResource(R.drawable.ic_astra_queue), "处理队列", Modifier.size(18.dp))
        }
    }
}

@Composable
private fun ColumnScope.DirectoryBrowserView(
    state: AstraUiState,
    controller: PlayerController,
    onEditServer: (() -> Unit)?,
    queueRemaining: Int,
    onOpenQueueSheet: () -> Unit,
) {
    val isFavorited = state.currentDirUri != null && state.favoriteDirs.any { it.uri == state.currentDirUri }
    val selectedServer = state.selectedServer
    val isServerOffline = selectedServer != null &&
        state.serverReachability[selectedServer.id] == ServerReachability.OFFLINE
    var showSortMenu by remember { mutableStateOf(false) }
    var showViewMenu by remember { mutableStateOf(false) }

    TitleBar(
        modifier = Modifier.fillMaxWidth(),
        titleAlignment = TitleAlignment.Center,
        leadingActions = {
            IconButton(
                onClick = { controller.navigateBack() },
                enabled = state.canGoBack,
                size = IconButtonDefaults.Small,
                colors = AstraButtonStyles.toolbarIconColors(),
            ) {
                Icon(painterResource(R.drawable.ic_astra_back), "返回", Modifier.size(18.dp))
            }
            IconButton(
                onClick = { controller.navigateForward() },
                enabled = state.canGoForward,
                size = IconButtonDefaults.Small,
                colors = AstraButtonStyles.toolbarIconColors(),
            ) {
                Icon(painterResource(R.drawable.ic_astra_forward_nav), "前进", Modifier.size(18.dp))
            }
        },
        title = {
            Text(
                text = state.currentDirTitle,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        trailingActions = {
            if (onEditServer != null) {
                IconButton(
                    onClick = onEditServer,
                    size = IconButtonDefaults.Small,
                    colors = AstraButtonStyles.toolbarIconColors(),
                ) {
                    Icon(painterResource(R.drawable.ic_astra_settings), "编辑视频源", Modifier.size(18.dp))
                }
            }
            ToggleIconButton(
                checked = isFavorited,
                onCheckedChange = { controller.toggleFavoriteCurrentDir() },
                size = ToggleIconButtonDefaults.Small,
                colors = AstraButtonStyles.toggleIconColors(),
            ) {
                Icon(painterResource(R.drawable.ic_astra_star), if (isFavorited) "取消收藏" else "收藏", Modifier.size(18.dp))
            }
            Box {
                val viewIconRes = if (state.libraryViewMode == LibraryViewMode.GRID) {
                    R.drawable.ic_astra_grid
                } else {
                    R.drawable.ic_astra_list
                }
                ToggleIconButton(
                    checked = showViewMenu,
                    onCheckedChange = { showViewMenu = it },
                    size = ToggleIconButtonDefaults.Small,
                    colors = AstraButtonStyles.toggleIconColors(),
                ) {
                    Icon(painterResource(viewIconRes), "视图模式", Modifier.size(18.dp))
                }
                if (showViewMenu) {
                    Menu(
                        onDismissRequest = { showViewMenu = false },
                        positionProvider = rememberMenuPositionProvider(
                            horizontalPlacement = HorizontalPlacement.alignEnd(),
                            verticalPlacement = VerticalPlacement.below(8.dp),
                        ),
                    ) {
                        Text(
                            text = "显示视图",
                            style = PicoTheme.typography.labelSmall,
                            color = PicoTheme.colorScheme.labelSecondary,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        )
                        LibraryViewMode.entries.forEach { mode ->
                            val selected = state.libraryViewMode == mode
                            MenuItem(
                                title = { Text(mode.label) },
                                onClick = {
                                    showViewMenu = false
                                    controller.setLibraryViewMode(mode, triggerContextualPrompt = true)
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

                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                        Text(
                            text = "列表缩略图样式",
                            style = PicoTheme.typography.labelSmall,
                            color = PicoTheme.colorScheme.labelSecondary,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        )
                        ListThumbnailStyle.entries.forEach { style ->
                            val selected = state.listThumbnailStyle == style
                            MenuItem(
                                title = { Text(style.label) },
                                onClick = {
                                    showViewMenu = false
                                    controller.setListThumbnailStyle(style)
                                    if (state.libraryViewMode != LibraryViewMode.LIST) {
                                        controller.setLibraryViewMode(LibraryViewMode.LIST, triggerContextualPrompt = false)
                                    }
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
            Box {
                ToggleIconButton(
                    checked = showSortMenu,
                    onCheckedChange = { showSortMenu = it },
                    size = ToggleIconButtonDefaults.Small,
                    colors = AstraButtonStyles.toggleIconColors(),
                ) {
                    Icon(painterResource(R.drawable.ic_astra_sort), "排序", Modifier.size(18.dp))
                }
                if (showSortMenu) {
                    Menu(
                        onDismissRequest = { showSortMenu = false },
                        positionProvider = rememberMenuPositionProvider(
                            horizontalPlacement = HorizontalPlacement.alignEnd(),
                            verticalPlacement = VerticalPlacement.below(8.dp),
                        ),
                    ) {
                        // Group 1: Sort field (名称 / 创建时间 / 修改时间 / 文件大小)
                        Text(
                            text = "排序方式",
                            style = PicoTheme.typography.labelSmall,
                            color = PicoTheme.colorScheme.labelSecondary,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        )
                        FileSortField.entries.forEach { field ->
                            val selected = state.sortSpec.field == field
                            MenuItem(
                                title = { Text(field.label) },
                                onClick = { controller.setSortField(field) },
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

                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                        // Group 2: Sort direction (升序 / 降序)
                        Text(
                            text = "排序顺序",
                            style = PicoTheme.typography.labelSmall,
                            color = PicoTheme.colorScheme.labelSecondary,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        )
                        SortDirection.entries.forEach { dir ->
                            val selected = state.sortSpec.direction == dir
                            MenuItem(
                                title = { Text(dir.label) },
                                onClick = { controller.setSortDirection(dir) },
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
            IconButton(
                onClick = { controller.refreshCurrentDirectory() },
                size = IconButtonDefaults.Small,
                colors = AstraButtonStyles.toolbarIconColors(),
            ) {
                Icon(painterResource(R.drawable.ic_astra_refresh), "刷新", Modifier.size(18.dp))
            }
            QueueTitleBarButton(remaining = queueRemaining, onClick = onOpenQueueSheet)
        },
    )

    Column(
        modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (state.isLoadingDir) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(progressSize = CircularProgressDefaults.Regular)
            }
            return
        }

        val visibleEntries = state.entries.filter { it.isDirectory || it.isVideo }
        val hasAnySubInDir = state.entries.any { it.isSubtitle }
        val previewStrips by controller.previewStripsFlow.collectAsState()
        val hdCovers by controller.hdCoversFlow.collectAsState()

        if (state.activeDestination == SidebarDestination.LOCAL &&
            !state.hasAllFilesPermission &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        ) {
            val context = LocalContext.current
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0x1F5BA4FF))
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_astra_folder),
                    contentDescription = "所有文件访问权限",
                    modifier = Modifier.size(20.dp),
                    tint = PicoTheme.colorScheme.interaction,
                )
                Text(
                    text = "当前仅开启基础视频权限，Android 会隐藏 Movies 等共享目录中的 .astv 与字幕文件",
                    style = PicoTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = { StoragePermissions.openAllFilesPermissionSettings(context) },
                    size = ButtonDefaults.Small,
                    colors = AstraButtonStyles.primaryButtonColors(),
                ) {
                    Text("开启所有文件访问权限")
                }
            }
        }

        if (visibleEntries.isEmpty() && (state.browserError != null || isServerOffline)) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_astra_disconnected),
                        contentDescription = "未连接",
                        modifier = Modifier.size(40.dp),
                        tint = PicoTheme.colorScheme.error,
                    )
                    Text(
                        text = state.browserError ?: "无法连接",
                        color = PicoTheme.colorScheme.labelSecondary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = { controller.refreshCurrentDirectory() },
                            size = ButtonDefaults.Small,
                            colors = AstraButtonStyles.primaryButtonColors(),
                        ) { Text("重试") }

                        if (onEditServer != null) {
                            Button(
                                onClick = onEditServer,
                                size = ButtonDefaults.Small,
                                colors = AstraButtonStyles.secondaryButtonColors(),
                            ) {
                                Text("编辑")
                            }
                        }
                        if (selectedServer != null &&
                            (selectedServer.protocol == SourceProtocol.SMB || selectedServer.protocol == SourceProtocol.WEBDAV)
                        ) {
                            Button(
                                onClick = { controller.promptEditCredentials(selectedServer) },
                                size = ButtonDefaults.Small,
                                colors = AstraButtonStyles.secondaryButtonColors(),
                            ) { Text("凭证") }
                        }
                    }
                }
            }
            return
        }

        if (visibleEntries.isEmpty()) {
            val context = LocalContext.current
            if (state.activeDestination == SidebarDestination.LOCAL && !state.hasLocalMediaPermission) {
                Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.padding(horizontal = 32.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_astra_folder),
                            contentDescription = "本机存储权限",
                            modifier = Modifier.size(44.dp),
                            tint = PicoTheme.colorScheme.interaction,
                        )
                        Text(
                            text = "需要本机视频读取权限",
                            style = PicoTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "请先授予读取本机视频的权限，方可显示头显 Movies / Download 中的测试与本地视频（如需自动发现同目录 .srt/.ass 外挂字幕，可一并开启全部文件权限）",
                            style = PicoTheme.typography.bodySmall,
                            color = PicoTheme.colorScheme.labelSecondary,
                            textAlign = TextAlign.Center,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = {
                                    StoragePermissions.requestMediaPermission(context, allowSettingsFallback = true)
                                },
                                size = ButtonDefaults.Small,
                                colors = AstraButtonStyles.primaryButtonColors(),
                            ) { Text("授予视频读取权限") }

                            Button(
                                onClick = { StoragePermissions.openAllFilesPermissionSettings(context) },
                                size = ButtonDefaults.Small,
                                colors = AstraButtonStyles.secondaryButtonColors(),
                            ) { Text("开启全部文件权限") }

                            Button(
                                onClick = { controller.refreshLocalPermissionState(refreshIfChanged = true) },
                                size = ButtonDefaults.Small,
                                colors = AstraButtonStyles.secondaryButtonColors(),
                            ) { Text("刷新") }
                        }
                    }
                }
            } else {
                Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text("空目录", color = PicoTheme.colorScheme.labelSecondary)
                }
            }
            return
        }

        val historyByKey = remember(state.recentHistory) {
            state.recentHistory.associateBy { it.mediaKey }
        }
        val dirScrollKey = LibraryScrollMemory.directoryScopeKey(state.currentDirUri)

        key(dirScrollKey) {
            if (state.libraryViewMode == LibraryViewMode.GRID) {
                val initialScroll = remember(dirScrollKey) {
                    controller.getSavedScrollPosition(dirScrollKey, visibleEntries.size)
                }
                val gridState = rememberLazyGridState(
                    initialFirstVisibleItemIndex = initialScroll.firstVisibleItemIndex,
                    initialFirstVisibleItemScrollOffset = initialScroll.firstVisibleItemScrollOffset,
                )
                BindScrollMemoryEffect(
                    scopeKey = dirScrollKey,
                    controller = controller,
                    sortResetToken = state.sortResetToken,
                    hasItems = visibleEntries.isNotEmpty(),
                    readPosition = { gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset },
                    onResetToTop = { gridState.scrollToItem(0) },
                )
                LaunchedEffect(gridState, visibleEntries, state.currentDirUri) {
                    snapshotFlow {
                        gridState.layoutInfo.visibleItemsInfo.mapNotNull { info ->
                            visibleEntries.getOrNull(info.index)?.takeIf { it.isVideo }
                        }
                    }
                        .distinctUntilChanged { a, b -> a.map { it.uri } == b.map { it.uri } }
                        .collect { visibleVideos ->
                            if (visibleVideos.isNotEmpty()) {
                                controller.prioritizeVisibleVideos(state.currentDirUri, visibleVideos)
                            }
                        }
                }

                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 196.dp),
                    state = gridState,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    contentPadding = PaddingValues(top = 4.dp, bottom = 14.dp),
                ) {
                gridItems(visibleEntries, key = { it.uri }) { entry ->
                    val cardShape = RoundedCornerShape(14.dp)
                    if (entry.isDirectory) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(cardShape)
                                .spatialHoverEffect(style = SpatialHoverStyle.Highlight)
                                .clickable { controller.browseDirectory(entry.uri, entry.name) }
                                .padding(8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(16f / 9f),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_astra_folder),
                                    contentDescription = entry.name,
                                    modifier = Modifier.size(68.dp),
                                    tint = PicoTheme.colorScheme.interaction,
                                )
                            }
                            Text(
                                text = entry.name,
                                style = PicoTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                minLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                            )
                        }
                    } else {
                        val rememberedSpec = controller.resolveRememberedSpecForEntry(
                            file = entry,
                            fileOverrides = state.savedFileVrOverrides,
                            dirOverrides = state.savedDirVrOverrides,
                        )
                        val vrHint = rememberedSpec?.displayLabel
                            ?: FilenameVrClassifier.classify(entry.name)?.spec?.displayLabel
                        val mediaKey = AstraDatabase.buildMediaKey(entry.uri, entry.sizeBytes)
                        val strip = previewStrips[mediaKey]
                        val hdCover = hdCovers[mediaKey]
                        val hist = historyByKey[mediaKey]
                        val progressFrac = if (hist != null && hist.durationMs > 0L) {
                            (hist.positionMs.toFloat() / hist.durationMs.toFloat()).coerceIn(0f, 1f)
                        } else null

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(cardShape)
                                .spatialHoverEffect(style = SpatialHoverStyle.Highlight)
                                .clickable { controller.openVideo(entry, cachedSiblings = state.entries) }
                                .padding(8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SingleCoverThumbnail(
                                strip = strip,
                                hdCover = hdCover,
                                skipBlackFrames = state.skipBlackCoverFrames,
                                badgeText = vrHint,
                                durationLabel = hist?.durationMs?.takeIf { it > 0L }?.let { formatDurationMs(it) },
                                progressFraction = progressFrac,
                                cornerRadius = 10.dp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(16f / 9f),
                            )
                            Text(
                                text = entry.name,
                                style = PicoTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                minLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                            )
                        }
                    }
                }
            }
            } else {
                val initialScroll = remember(dirScrollKey) {
                    controller.getSavedScrollPosition(dirScrollKey, visibleEntries.size)
                }
                val listState = rememberLazyListState(
                    initialFirstVisibleItemIndex = initialScroll.firstVisibleItemIndex,
                    initialFirstVisibleItemScrollOffset = initialScroll.firstVisibleItemScrollOffset,
                )
                BindScrollMemoryEffect(
                    scopeKey = dirScrollKey,
                    controller = controller,
                    sortResetToken = state.sortResetToken,
                    hasItems = visibleEntries.isNotEmpty(),
                    readPosition = { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset },
                    onResetToTop = { listState.scrollToItem(0) },
                )
                LaunchedEffect(listState, visibleEntries, state.currentDirUri) {
                    snapshotFlow {
                        listState.layoutInfo.visibleItemsInfo.mapNotNull { info ->
                            visibleEntries.getOrNull(info.index)?.takeIf { it.isVideo }
                        }
                    }
                        .distinctUntilChanged { a, b -> a.map { it.uri } == b.map { it.uri } }
                        .collect { visibleVideos ->
                            if (visibleVideos.isNotEmpty()) {
                                controller.prioritizeVisibleVideos(state.currentDirUri, visibleVideos)
                            }
                        }
                }

                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                items(visibleEntries, key = { it.uri }) { entry ->
                    if (entry.isDirectory) {
                        ListItem(
                            modifier = Modifier.fillMaxWidth().clickable {
                                controller.browseDirectory(entry.uri, entry.name)
                            },
                            padding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            leadingContent = {
                                Icon(painterResource(R.drawable.ic_astra_folder), null, Modifier.size(18.dp))
                            },
                            headlineContent = {
                                Text(
                                    text = entry.name,
                                    style = PicoTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                        )
                    } else {
                        val rememberedSpec = controller.resolveRememberedSpecForEntry(
                            file = entry,
                            fileOverrides = state.savedFileVrOverrides,
                            dirOverrides = state.savedDirVrOverrides,
                        )
                        val vrHint = rememberedSpec?.displayLabel
                            ?: FilenameVrClassifier.classify(entry.name)?.spec?.displayLabel
                        val meta = buildList {
                            if (entry.sizeBytes >= 0L) add(formatByteSize(entry.sizeBytes))
                            if (vrHint != null) add(vrHint)
                            if (hasAnySubInDir) add("CC")
                        }.joinToString(" · ")
                        val mediaKey = AstraDatabase.buildMediaKey(entry.uri, entry.sizeBytes)
                        val strip = previewStrips[mediaKey]
                        val hdCover = hdCovers[mediaKey]
                        val hist = historyByKey[mediaKey]
                        val progressFrac = if (hist != null && hist.durationMs > 0L) {
                            (hist.positionMs.toFloat() / hist.durationMs.toFloat()).coerceIn(0f, 1f)
                        } else null

                        if (state.listThumbnailStyle == ListThumbnailStyle.SINGLE_COVER) {
                            ListItem(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    controller.openVideo(entry, cachedSiblings = state.entries)
                                },
                                padding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                leadingContent = {
                                    SingleCoverThumbnail(
                                        strip = strip,
                                        hdCover = hdCover,
                                        skipBlackFrames = state.skipBlackCoverFrames,
                                        durationLabel = hist?.durationMs?.takeIf { it > 0L }?.let { formatDurationMs(it) },
                                        progressFraction = progressFrac,
                                        cornerRadius = 8.dp,
                                        modifier = Modifier.width(128.dp).height(72.dp),
                                    )
                                },
                                headlineContent = {
                                    Text(
                                        text = entry.name,
                                        style = PicoTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                supportingContent = if (meta.isNotEmpty()) {
                                    {
                                        Text(
                                            text = meta,
                                            style = PicoTheme.typography.labelSmall,
                                            color = PicoTheme.colorScheme.labelSecondary,
                                            maxLines = 1,
                                        )
                                    }
                                } else null,
                            )
                        } else {
                            // Native PICO ListItem with compact padding & inline video icon so the 34dp
                            // filmstrip spans 100% of the card width and fits ~15 frames per row.
                            ListItem(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    controller.openVideo(entry, cachedSiblings = state.entries)
                                },
                                padding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                headlineContent = {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_astra_video),
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                            tint = PicoTheme.colorScheme.labelSecondary,
                                        )
                                        Text(
                                            text = entry.name,
                                            style = PicoTheme.typography.bodyMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        if (meta.isNotEmpty()) {
                                            Text(
                                                text = meta,
                                                style = PicoTheme.typography.labelSmall,
                                                color = PicoTheme.colorScheme.labelSecondary,
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                },
                                supportingContent = {
                                    Box(modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
                                        AdaptivePreviewFilmstrip(
                                            strip = strip,
                                            height = 34.dp,
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
            }
            }
        }
    }
}

@Composable
private fun BindScrollMemoryEffect(
    scopeKey: String,
    controller: PlayerController,
    sortResetToken: Int,
    hasItems: Boolean,
    readPosition: () -> Pair<Int, Int>,
    onResetToTop: suspend () -> Unit,
) {
    var handledSortResetToken by remember(scopeKey) { mutableIntStateOf(sortResetToken) }
    LaunchedEffect(sortResetToken) {
        if (sortResetToken != handledSortResetToken) {
            handledSortResetToken = sortResetToken
            if (hasItems) {
                onResetToTop()
            }
        }
    }
    LaunchedEffect(scopeKey) {
        snapshotFlow(readPosition)
            .distinctUntilChanged()
            .collect { (index, offset) ->
                controller.saveScrollPosition(scopeKey, index, offset)
            }
    }
    DisposableEffect(scopeKey) {
        onDispose {
            val (index, offset) = readPosition()
            controller.saveScrollPosition(scopeKey, index, offset)
        }
    }
}

@Composable
private fun ColumnScope.RecentHistoryView(
    state: AstraUiState,
    controller: PlayerController,
    queueRemaining: Int,
    onOpenQueueSheet: () -> Unit,
) {
    TitleBar(
        modifier = Modifier.fillMaxWidth(),
        titleAlignment = TitleAlignment.Center,
        title = { Text("最近播放", fontWeight = FontWeight.Bold) },
        trailingActions = { QueueTitleBarButton(remaining = queueRemaining, onClick = onOpenQueueSheet) },
    )
    if (state.recentHistory.isEmpty()) {
        Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            Text("暂无记录", color = PicoTheme.colorScheme.labelSecondary)
        }
        return
    }
    val initialScroll = remember {
        controller.getSavedScrollPosition(LibraryScrollMemory.RECENT_SCOPE_KEY, state.recentHistory.size)
    }
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = initialScroll.firstVisibleItemIndex,
        initialFirstVisibleItemScrollOffset = initialScroll.firstVisibleItemScrollOffset,
    )
    BindScrollMemoryEffect(
        scopeKey = LibraryScrollMemory.RECENT_SCOPE_KEY,
        controller = controller,
        sortResetToken = 0,
        hasItems = state.recentHistory.isNotEmpty(),
        readPosition = { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset },
        onResetToTop = {},
    )
    LazyColumn(
        state = listState,
        modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        items(state.recentHistory, key = { it.mediaKey }) { item ->
            val info = buildList {
                add(item.protocol.displayName)
                if (item.sizeBytes > 0L) add(formatByteSize(item.sizeBytes))
                if (item.durationMs > 0L) add("${formatDurationMs(item.positionMs)} / ${formatDurationMs(item.durationMs)}")
            }.joinToString(" · ")
            ListItem(
                modifier = Modifier.fillMaxWidth().clickable { controller.openFromHistory(item) },
                padding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                leadingContent = { Icon(painterResource(R.drawable.ic_astra_video), null, Modifier.size(18.dp)) },
                headlineContent = { Text(item.title, style = PicoTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                supportingContent = { Text(info, style = PicoTheme.typography.labelSmall, maxLines = 1) },
            )
        }
    }
}

@Composable
private fun ColumnScope.FavoritesView(
    state: AstraUiState,
    controller: PlayerController,
    queueRemaining: Int,
    onOpenQueueSheet: () -> Unit,
) {
    TitleBar(
        modifier = Modifier.fillMaxWidth(),
        titleAlignment = TitleAlignment.Center,
        title = { Text("收藏", fontWeight = FontWeight.Bold) },
        trailingActions = { QueueTitleBarButton(remaining = queueRemaining, onClick = onOpenQueueSheet) },
    )
    if (state.favoriteDirs.isEmpty()) {
        Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            Text("暂无收藏", color = PicoTheme.colorScheme.labelSecondary)
        }
        return
    }
    val initialScroll = remember {
        controller.getSavedScrollPosition(LibraryScrollMemory.FAVORITES_SCOPE_KEY, state.favoriteDirs.size)
    }
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = initialScroll.firstVisibleItemIndex,
        initialFirstVisibleItemScrollOffset = initialScroll.firstVisibleItemScrollOffset,
    )
    BindScrollMemoryEffect(
        scopeKey = LibraryScrollMemory.FAVORITES_SCOPE_KEY,
        controller = controller,
        sortResetToken = 0,
        hasItems = state.favoriteDirs.isNotEmpty(),
        readPosition = { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset },
        onResetToTop = {},
    )
    LazyColumn(
        state = listState,
        modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        items(state.favoriteDirs, key = { it.uri }) { fav ->
            ListItem(
                modifier = Modifier.fillMaxWidth().clickable { controller.openFavoriteDirectory(fav) },
                padding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                leadingContent = { Icon(painterResource(R.drawable.ic_astra_star), null, Modifier.size(18.dp)) },
                headlineContent = { Text(fav.name, style = PicoTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                supportingContent = { Text(fav.protocol.displayName, style = PicoTheme.typography.labelSmall) },
            )
        }
    }
}
