package com.astra.player.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.astra.player.R
import com.astra.player.model.NasServerConfig
import com.astra.player.model.SourceProtocol
import com.astra.player.player.CredentialPromptRequest
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.CircularProgressDefaults
import com.pico.spatial.ui.design.CircularProgressIndicator
import com.pico.spatial.ui.design.HorizontalDivider
import com.pico.spatial.ui.design.Icon
import com.pico.spatial.ui.design.IconButton
import com.pico.spatial.ui.design.IconButtonDefaults
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.SegmentControl
import com.pico.spatial.ui.design.SegmentControlDefaults
import com.pico.spatial.ui.design.SegmentItem
import com.pico.spatial.ui.design.Switch
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.TextField
import com.pico.spatial.ui.design.containerCornerRadius
import com.pico.spatial.ui.design.itemContentPadding
import com.pico.spatial.ui.design.textStyle
import com.pico.spatial.ui.design.windows.Sheet
import com.pico.spatial.ui.foundation.material.backgroundMaterial
import com.pico.spatial.ui.platform.Material
import com.pico.spatial.ui.platform.MaterialHighlight

@Composable
fun AddServerOverlay(
    defaultRememberCredentials: Boolean = true,
    editingServer: NasServerConfig? = null,
    discoveredServers: List<NasServerConfig> = emptyList(),
    isDiscovering: Boolean = false,
    discoverError: String? = null,
    onTriggerDiscover: (SourceProtocol) -> Unit = {},
    onDelete: ((String) -> Unit)? = null,
    onDismiss: () -> Unit,
    onSave: (NasServerConfig) -> Unit,
) {
    val protocols = listOf(SourceProtocol.SMB, SourceProtocol.WEBDAV, SourceProtocol.DLNA)
    var protocol by remember(editingServer?.id) {
        mutableStateOf(editingServer?.protocol ?: SourceProtocol.SMB)
    }
    var name by remember(editingServer?.id) { mutableStateOf(editingServer?.name ?: "") }
    var host by remember(editingServer?.id) { mutableStateOf(editingServer?.host ?: "") }
    var portText by remember(editingServer?.id) {
        mutableStateOf((editingServer?.port ?: NasServerConfig.defaultPort(protocol)).toString())
    }
    var shareName by remember(editingServer?.id) { mutableStateOf(editingServer?.shareName ?: "") }
    var basePath by remember(editingServer?.id) {
        mutableStateOf(
            editingServer?.basePath ?: if (protocol == SourceProtocol.DLNA) "/rootDesc.xml" else "/"
        )
    }
    var username by remember(editingServer?.id) { mutableStateOf(editingServer?.username ?: "") }
    var password by remember(editingServer?.id) { mutableStateOf(editingServer?.password ?: "") }
    var domain by remember(editingServer?.id) { mutableStateOf(editingServer?.domain ?: "") }
    var showPassword by remember { mutableStateOf(false) }
    var isGuest by remember(editingServer?.id) { mutableStateOf(editingServer?.isGuest ?: false) }
    var useHttps by remember(editingServer?.id) { mutableStateOf(editingServer?.useHttps ?: false) }
    var rememberCredentials by remember(editingServer?.id) {
        mutableStateOf(editingServer?.rememberCredentials ?: defaultRememberCredentials)
    }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val showLanDiscoveryColumn = editingServer == null &&
        (protocol == SourceProtocol.SMB || protocol == SourceProtocol.DLNA)

    val submitForm: () -> Unit = {
        keyboardController?.hide()
        focusManager.clearFocus()
        val trimmedHost = host.trim()
        if (trimmedHost.isEmpty()) {
            errorMsg = "请输入主机地址"
        } else if (protocol == SourceProtocol.SMB && shareName.trim().isEmpty()) {
            errorMsg = "请输入共享名"
        } else {
            val parsedPort = portText.toIntOrNull() ?: NasServerConfig.defaultPort(protocol)
            onSave(
                NasServerConfig(
                    id = editingServer?.id ?: java.util.UUID.randomUUID().toString(),
                    name = name.trim().ifEmpty {
                        if (protocol == SourceProtocol.SMB) "$trimmedHost/${shareName.trim()}" else trimmedHost
                    },
                    protocol = protocol,
                    host = trimmedHost,
                    port = parsedPort,
                    shareName = shareName.trim(),
                    basePath = basePath.trim().ifEmpty { "/" },
                    username = if (isGuest) "" else username.trim(),
                    password = if (isGuest) "" else password,
                    domain = if (isGuest) "" else domain.trim(),
                    useHttps = useHttps,
                    isGuest = isGuest,
                    rememberCredentials = rememberCredentials,
                )
            )
        }
    }

    // Automatically scan LAN whenever adding a new SMB or DLNA source
    LaunchedEffect(protocol, editingServer?.id) {
        if (editingServer == null && (protocol == SourceProtocol.SMB || protocol == SourceProtocol.DLNA)) {
            onTriggerDiscover(protocol)
        }
    }

    // Custom spatial overlay instead of Sheet(...) because SheetDefaults.getMaxWidth() caps width to ~560dp
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.48f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .width(if (showLanDiscoveryColumn) 1040.dp else 580.dp)
                .heightIn(max = 640.dp)
                .clip(RoundedCornerShape(24.dp))
                .backgroundMaterial(
                    enable = true,
                    style = Material.Regular,
                    highlight = MaterialHighlight.Automatic,
                )
                .background(PicoTheme.colorScheme.fillPrimary.copy(alpha = 0.88f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                )
                .padding(horizontal = 24.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = onDismiss,
                    size = IconButtonDefaults.Small,
                    colors = AstraButtonStyles.toolbarIconColors(),
                ) {
                    Icon(painterResource(R.drawable.ic_astra_close), "关闭", Modifier.size(18.dp))
                }
                Text(
                    text = if (editingServer != null) "编辑视频源" else "添加视频源",
                    style = PicoTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.size(36.dp))
            }
            val segSize = SegmentControlDefaults.Regular
            SegmentControl(
                modifier = Modifier.fillMaxWidth().height(segSize.height),
                cornerRadius = segSize.containerCornerRadius(),
            ) {
                protocols.forEach { p ->
                    SegmentItem(
                        selected = protocol == p,
                        onClick = {
                            protocol = p
                            portText = NasServerConfig.defaultPort(p).toString()
                            if (p == SourceProtocol.DLNA && basePath == "/") basePath = "/rootDesc.xml"
                            else if (p != SourceProtocol.DLNA && basePath == "/rootDesc.xml") basePath = "/"
                            errorMsg = null
                        },
                        title = { Text(p.displayName) },
                        contentPadding = segSize.itemContentPadding(),
                        textStyle = segSize.textStyle(),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().heightIn(max = 370.dp),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalAlignment = Alignment.Top,
            ) {
                // Left pane (for SMB/DLNA creation): LAN auto-discovery results in an independent scrollable pane
                if (showLanDiscoveryColumn) {
                    Column(
                        modifier = Modifier
                            .weight(1.05f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(PicoTheme.colorScheme.fillTertiary.copy(alpha = 0.45f))
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (isDiscovering) {
                                    CircularProgressIndicator(progressSize = CircularProgressDefaults.Small)
                                }
                                Text(
                                    text = if (isDiscovering) "正在扫描局域网..." else "局域网发现",
                                    style = PicoTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            IconButton(
                                onClick = { onTriggerDiscover(protocol) },
                                enabled = !isDiscovering,
                                size = IconButtonDefaults.Small,
                                colors = AstraButtonStyles.toolbarIconColors(),
                            ) {
                                Icon(painterResource(R.drawable.ic_astra_scan), "重新扫描", Modifier.size(16.dp))
                            }
                        }

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 120.dp, max = 300.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (discoverError != null) {
                                Text(
                                    text = discoverError,
                                    style = PicoTheme.typography.bodySmall,
                                    color = PicoTheme.colorScheme.error,
                                )
                            } else if (discoveredServers.isEmpty()) {
                                Text(
                                    text = if (isDiscovering) {
                                        "正在搜索同局域网内的 ${protocol.displayName} 设备..."
                                    } else {
                                        "暂未发现设备，可直接点击右侧表单手动填写 IP 地址连接"
                                    },
                                    style = PicoTheme.typography.bodySmall,
                                    color = PicoTheme.colorScheme.labelSecondary,
                                    modifier = Modifier.padding(vertical = 8.dp),
                                )
                            } else {
                                discoveredServers.forEach { discovered ->
                                    val isApplied = host.trim() == discovered.host &&
                                        portText.toIntOrNull() == discovered.port
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(
                                                if (isApplied) {
                                                    PicoTheme.colorScheme.interaction.copy(alpha = 0.14f)
                                                } else {
                                                    PicoTheme.colorScheme.fillSecondary.copy(alpha = 0.35f)
                                                }
                                            )
                                            .clickable {
                                                if (discovered.protocol == SourceProtocol.DLNA) {
                                                    onSave(discovered)
                                                } else {
                                                    name = discovered.name
                                                    host = discovered.host
                                                    portText = discovered.port.toString()
                                                    if (discovered.shareName.isNotBlank()) shareName = discovered.shareName
                                                    if (discovered.basePath.isNotBlank()) basePath = discovered.basePath
                                                    errorMsg = null
                                                }
                                            }
                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Icon(
                                            painterResource(
                                                if (discovered.protocol == SourceProtocol.SMB) R.drawable.ic_astra_nas
                                                else R.drawable.ic_astra_cast
                                            ),
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                            tint = if (isApplied) {
                                                PicoTheme.colorScheme.interaction
                                            } else {
                                                PicoTheme.colorScheme.labelPrimary
                                            },
                                        )
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(1.dp),
                                        ) {
                                            Text(
                                                text = discovered.name,
                                                style = PicoTheme.typography.bodySmall,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = "${discovered.host}:${discovered.port}",
                                                style = PicoTheme.typography.labelSmall,
                                                color = PicoTheme.colorScheme.labelSecondary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        Text(
                                            text = when {
                                                discovered.protocol == SourceProtocol.DLNA -> "添加"
                                                isApplied -> "已填入"
                                                else -> "填入"
                                            },
                                            style = PicoTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = PicoTheme.colorScheme.interaction,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Right pane (or full width for edit / WebDAV): manual connection form always pinned at top
                Column(
                    modifier = Modifier
                        .weight(1.30f)
                        .heightIn(max = 365.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                        TextField(
                            value = host,
                            onValueChange = { host = it; errorMsg = null },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                            placeholder = {
                                Text(if (protocol == SourceProtocol.DLNA) "主机 IP 或 XML URL" else "主机 IP / 域名")
                            },
                        )
                        TextField(
                            value = portText,
                            onValueChange = { portText = it.filter(Char::isDigit) },
                            modifier = Modifier.width(108.dp),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Number,
                                imeAction = ImeAction.Next,
                            ),
                            placeholder = { Text("端口") },
                        )
                    }

                    if (protocol == SourceProtocol.SMB) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                            TextField(
                                value = shareName,
                                onValueChange = { shareName = it; errorMsg = null },
                                modifier = Modifier.weight(1f),
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                                placeholder = { Text("共享名（如 Movies）") },
                            )
                            TextField(
                                value = basePath,
                                onValueChange = { basePath = it },
                                modifier = Modifier.weight(1f),
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                                placeholder = { Text("子路径 /") },
                            )
                        }
                    } else if (protocol == SourceProtocol.WEBDAV || protocol == SourceProtocol.DLNA) {
                        TextField(
                            value = basePath,
                            onValueChange = { basePath = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                            placeholder = { Text(if (protocol == SourceProtocol.WEBDAV) "路径 /dav" else "路径 /rootDesc.xml") },
                        )
                    }

                    TextField(
                        value = name,
                        onValueChange = { name = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        placeholder = { Text("显示名称（可选，留空自动使用 IP）") },
                    )

                    if (protocol == SourceProtocol.SMB || protocol == SourceProtocol.WEBDAV) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CompactToggleRow(
                                label = "访客模式",
                                checked = isGuest,
                                onCheckedChange = { isGuest = it },
                                modifier = Modifier.weight(1f),
                            )
                            if (protocol == SourceProtocol.WEBDAV) {
                                CompactToggleRow(
                                    label = "HTTPS",
                                    checked = useHttps,
                                    onCheckedChange = {
                                        useHttps = it
                                        if (portText == "80" && it) portText = "443"
                                        if (portText == "443" && !it) portText = "80"
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                            } else if (!isGuest) {
                                CompactToggleRow(
                                    label = "记住密码",
                                    checked = rememberCredentials,
                                    onCheckedChange = { rememberCredentials = it },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }

                        if (!isGuest) {
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                                TextField(
                                    value = username,
                                    onValueChange = { username = it },
                                    modifier = Modifier.weight(1f),
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                                    placeholder = { Text("用户名") },
                                )
                                TextField(
                                    value = password,
                                    onValueChange = { password = it },
                                    modifier = Modifier.weight(1.25f),
                                    singleLine = true,
                                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Password,
                                        imeAction = ImeAction.Done,
                                    ),
                                    keyboardActions = KeyboardActions(
                                        onDone = {
                                            keyboardController?.hide()
                                            focusManager.clearFocus()
                                        }
                                    ),
                                    placeholder = { Text("密码") },
                                    trailingContent = {
                                        Button(
                                            onClick = { showPassword = !showPassword },
                                            size = ButtonDefaults.Small,
                                            colors = AstraButtonStyles.secondaryButtonColors(),
                                        ) {
                                            Text(if (showPassword) "隐藏" else "显示")
                                        }
                                    },
                                )
                            }
                            if (protocol == SourceProtocol.SMB) {
                                TextField(
                                    value = domain,
                                    onValueChange = { domain = it },
                                    modifier = Modifier.fillMaxWidth(),
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                    keyboardActions = KeyboardActions(
                                        onDone = {
                                            keyboardController?.hide()
                                            focusManager.clearFocus()
                                        }
                                    ),
                                    placeholder = { Text("工作组/域（可选）") },
                                )
                            } else {
                                CompactToggleRow(
                                    label = "自动保存凭证",
                                    checked = rememberCredentials,
                                    onCheckedChange = { rememberCredentials = it },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }

                    if (errorMsg != null) {
                        Text(errorMsg!!, style = PicoTheme.typography.bodySmall, color = PicoTheme.colorScheme.error)
                    }
                }
            }

            HorizontalDivider()

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (editingServer != null && onDelete != null) {
                    Button(
                        onClick = { onDelete(editingServer.id) },
                        size = ButtonDefaults.Regular,
                        colors = AstraButtonStyles.destructiveButtonColors(),
                    ) { Text("删除") }
                } else {
                    Spacer(Modifier.width(1.dp))
                }

                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = onDismiss,
                        size = ButtonDefaults.Regular,
                        colors = AstraButtonStyles.secondaryButtonColors(),
                    ) { Text("取消") }
                    Button(
                        onClick = submitForm,
                        size = ButtonDefaults.Regular,
                        colors = AstraButtonStyles.primaryButtonColors(),
                    ) { Text(if (editingServer != null) "确认保存" else "保存并连接") }
                }
            }
        }
    }
}

@Composable
private fun CompactToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(PicoTheme.colorScheme.fillTertiary.copy(alpha = 0.45f))
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = PicoTheme.typography.bodySmall,
            color = PicoTheme.colorScheme.labelPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
fun CredentialPromptOverlay(
    request: CredentialPromptRequest,
    defaultAutoSave: Boolean,
    onDismiss: () -> Unit,
    onSubmit: (username: String, password: String, domain: String, isGuest: Boolean, rememberCredentials: Boolean) -> Unit,
) {
    val srv = request.server
    var username by remember(srv.id) { mutableStateOf(srv.username) }
    var password by remember(srv.id) { mutableStateOf(srv.password) }
    var domain by remember(srv.id) { mutableStateOf(srv.domain) }
    var isGuest by remember(srv.id) { mutableStateOf(srv.isGuest) }
    var showPassword by remember { mutableStateOf(false) }
    var rememberCredentials by remember(srv.id) {
        mutableStateOf(
            if (request.targetUri == null) srv.rememberCredentials else (srv.rememberCredentials && defaultAutoSave)
        )
    }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    Sheet(
        modifier = Modifier.width(500.dp),
        onDismissRequest = onDismiss,
        leadingAction = {
            IconButton(
                onClick = onDismiss,
                size = IconButtonDefaults.Small,
                colors = AstraButtonStyles.toolbarIconColors(),
            ) {
                Icon(painterResource(R.drawable.ic_astra_close), "关闭", Modifier.size(18.dp))
            }
        },
        title = { Text(srv.name) },
        bottom = {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Button(
                    onClick = onDismiss,
                    size = ButtonDefaults.Regular,
                    colors = AstraButtonStyles.secondaryButtonColors(),
                ) { Text("取消") }
                Spacer(Modifier.width(12.dp))
                Button(
                    onClick = {
                        keyboardController?.hide()
                        focusManager.clearFocus()
                        onSubmit(username.trim(), password, domain.trim(), isGuest, rememberCredentials)
                    },
                    size = ButtonDefaults.Regular,
                    colors = AstraButtonStyles.primaryButtonColors(),
                ) { Text(if (request.targetUri != null) "确认连接" else "确认保存") }
            }
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 350.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (!request.reason.isNullOrBlank()) {
                Text(
                    text = request.reason,
                    style = PicoTheme.typography.bodySmall,
                    color = if (request.reason.contains("失败")) PicoTheme.colorScheme.error else PicoTheme.colorScheme.labelSecondary,
                )
            }

            CompactToggleRow(
                label = "访客模式",
                checked = isGuest,
                onCheckedChange = { isGuest = it },
                modifier = Modifier.fillMaxWidth(),
            )

            if (!isGuest) {
                TextField(
                    value = username,
                    onValueChange = { username = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    placeholder = { Text("用户名") },
                )
                TextField(
                    value = password,
                    onValueChange = { password = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            keyboardController?.hide()
                            focusManager.clearFocus()
                        }
                    ),
                    placeholder = { Text("密码") },
                    trailingContent = {
                        Button(
                            onClick = { showPassword = !showPassword },
                            size = ButtonDefaults.Small,
                            colors = AstraButtonStyles.secondaryButtonColors(),
                        ) {
                            Text(if (showPassword) "隐藏" else "显示")
                        }
                    },
                )
                if (srv.protocol == SourceProtocol.SMB) {
                    TextField(
                        value = domain,
                        onValueChange = { domain = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                keyboardController?.hide()
                                focusManager.clearFocus()
                            }
                        ),
                        placeholder = { Text("域（可选）") },
                    )
                }
                CompactToggleRow(
                    label = "自动保存凭证",
                    checked = rememberCredentials,
                    onCheckedChange = { rememberCredentials = it },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
