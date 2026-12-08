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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.astra.player.R
import com.astra.player.data.VaultSecurityStore
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.Icon
import com.pico.spatial.ui.design.IconButton
import com.pico.spatial.ui.design.IconButtonDefaults
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.SegmentControl
import com.pico.spatial.ui.design.SegmentControlDefaults
import com.pico.spatial.ui.design.SegmentItem
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.containerCornerRadius
import com.pico.spatial.ui.design.itemContentPadding
import com.pico.spatial.ui.design.textStyle
import com.pico.spatial.ui.design.windows.Sheet
import com.pico.spatial.ui.foundation.material.backgroundMaterial
import com.pico.spatial.ui.platform.Material
import com.pico.spatial.ui.platform.MaterialHighlight
import kotlinx.coroutines.delay

enum class VaultPinDialogMode {
    ENABLE,
    CHANGE,
    DISABLE,
}

@Composable
fun VaultLockOverlay(
    pinLength: Int,
    initialLockoutRemainingMs: Long,
    onVerifyPin: (String) -> VaultSecurityStore.VerifyResult,
    modifier: Modifier = Modifier,
) {
    var pinInput by remember { mutableStateOf("") }
    var errorText by remember { mutableStateOf<String?>(null) }
    var lockoutRemainingMs by remember { mutableLongStateOf(initialLockoutRemainingMs) }

    LaunchedEffect(lockoutRemainingMs) {
        if (lockoutRemainingMs > 0L) {
            delay(1_000L)
            lockoutRemainingMs = (lockoutRemainingMs - 1_000L).coerceAtLeast(0L)
            if (lockoutRemainingMs == 0L) {
                errorText = null
            }
        }
    }

    val isLockedOut = lockoutRemainingMs > 0L
    val statusPrompt = when {
        isLockedOut -> "尝试次数过多，请 ${(lockoutRemainingMs + 999L) / 1000L} 秒后再试"
        errorText != null -> errorText!!
        else -> "请输入 $pinLength 位数字密码解锁 Astra Player"
    }

    // Consume all pointer/gaze events so underlying library or player UI cannot be accessed while locked
    Box(
        modifier = modifier
            .fillMaxSize()
            .backgroundMaterial(
                enable = true,
                style = Material.Regular,
                highlight = MaterialHighlight.Automatic,
            )
            .background(PicoTheme.colorScheme.fillPrimary.copy(alpha = 0.90f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {},
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .width(420.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(PicoTheme.colorScheme.fillSecondary.copy(alpha = 0.45f))
                .padding(horizontal = 28.dp, vertical = 26.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(PicoTheme.colorScheme.interaction.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_astra_lock),
                    contentDescription = "已锁定",
                    modifier = Modifier.size(26.dp),
                    tint = PicoTheme.colorScheme.interaction,
                )
            }

            Text(
                text = "应用保险箱已锁定",
                style = PicoTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )

            Text(
                text = statusPrompt,
                style = PicoTheme.typography.bodySmall,
                color = if (errorText != null || isLockedOut) {
                    PicoTheme.colorScheme.error
                } else {
                    PicoTheme.colorScheme.labelSecondary
                },
                textAlign = TextAlign.Center,
            )

            PinDotsIndicator(total = pinLength, filled = pinInput.length)

            SpatialPinPad(
                enabled = !isLockedOut,
                onDigit = { digit ->
                    if (isLockedOut || pinInput.length >= pinLength) return@SpatialPinPad
                    errorText = null
                    val next = pinInput + digit
                    if (next.length == pinLength) {
                        when (val res = onVerifyPin(next)) {
                            is VaultSecurityStore.VerifyResult.Success -> {
                                pinInput = ""
                                errorText = null
                            }
                            is VaultSecurityStore.VerifyResult.LockedOut -> {
                                pinInput = ""
                                lockoutRemainingMs = res.remainingMs
                            }
                            is VaultSecurityStore.VerifyResult.WrongPin -> {
                                pinInput = ""
                                if (res.lockoutMs > 0L) {
                                    lockoutRemainingMs = res.lockoutMs
                                } else {
                                    val remainFree = (VaultSecurityStore.MAX_FREE_ATTEMPTS - res.failedAttempts).coerceAtLeast(1)
                                    errorText = "密码错误（还可尝试 $remainFree 次）"
                                }
                            }
                            else -> {
                                pinInput = ""
                                errorText = "验证失败，请重试"
                            }
                        }
                    } else {
                        pinInput = next
                    }
                },
                onBackspace = {
                    if (pinInput.isNotEmpty()) {
                        pinInput = pinInput.dropLast(1)
                    }
                },
                onClear = {
                    pinInput = ""
                    errorText = null
                },
            )
        }
    }
}

private enum class PinSetupStage {
    VERIFY_CURRENT,
    ENTER_NEW,
    CONFIRM_NEW,
}

@Composable
fun VaultPinSetupSheet(
    mode: VaultPinDialogMode,
    currentPinLength: Int,
    initialLockoutRemainingMs: Long,
    onVerifyCurrent: (String) -> VaultSecurityStore.VerifyResult,
    onEnableNewPin: (String) -> Boolean,
    onChangePin: (String, String) -> VaultSecurityStore.VerifyResult,
    onDisableVault: (String) -> VaultSecurityStore.VerifyResult,
    onDismiss: () -> Unit,
) {
    var stage by remember(mode) {
        mutableStateOf(
            when (mode) {
                VaultPinDialogMode.ENABLE -> PinSetupStage.ENTER_NEW
                VaultPinDialogMode.CHANGE, VaultPinDialogMode.DISABLE -> PinSetupStage.VERIFY_CURRENT
            }
        )
    }
    var selectedLength by remember(mode, currentPinLength) {
        mutableIntStateOf(if (currentPinLength == 6) 6 else 4)
    }
    var verifiedCurrentPin by remember { mutableStateOf("") }
    var firstNewPin by remember { mutableStateOf("") }
    var pinInput by remember { mutableStateOf("") }
    var errorText by remember { mutableStateOf<String?>(null) }
    var lockoutRemainingMs by remember { mutableLongStateOf(initialLockoutRemainingMs) }

    LaunchedEffect(lockoutRemainingMs) {
        if (lockoutRemainingMs > 0L) {
            delay(1_000L)
            lockoutRemainingMs = (lockoutRemainingMs - 1_000L).coerceAtLeast(0L)
            if (lockoutRemainingMs == 0L) errorText = null
        }
    }

    val isLockedOut = lockoutRemainingMs > 0L
    val activePinLength = when (stage) {
        PinSetupStage.VERIFY_CURRENT -> currentPinLength
        PinSetupStage.ENTER_NEW, PinSetupStage.CONFIRM_NEW -> selectedLength
    }

    val sheetTitle = when (mode) {
        VaultPinDialogMode.ENABLE -> "开启应用保险箱密码"
        VaultPinDialogMode.CHANGE -> "修改保险箱密码"
        VaultPinDialogMode.DISABLE -> "关闭应用保险箱密码"
    }

    val stageHint = when {
        isLockedOut -> "尝试次数过多，请 ${(lockoutRemainingMs + 999L) / 1000L} 秒后再试"
        errorText != null -> errorText!!
        stage == PinSetupStage.VERIFY_CURRENT -> "请输入当前的 $currentPinLength 位密码以继续"
        stage == PinSetupStage.ENTER_NEW -> "请设置新的 $selectedLength 位数字密码"
        else -> "请再次输入 $selectedLength 位数字密码进行确认"
    }

    val submitCurrentPinInput: () -> Unit = {
        val next = pinInput
        if (!isLockedOut && next.length == activePinLength) {
            pinInput = ""
            when (stage) {
                PinSetupStage.VERIFY_CURRENT -> {
                    when (val res = if (mode == VaultPinDialogMode.DISABLE) onDisableVault(next) else onVerifyCurrent(next)) {
                        is VaultSecurityStore.VerifyResult.Success -> {
                            if (mode == VaultPinDialogMode.DISABLE) {
                                onDismiss()
                            } else {
                                verifiedCurrentPin = next
                                stage = PinSetupStage.ENTER_NEW
                            }
                        }
                        is VaultSecurityStore.VerifyResult.LockedOut -> {
                            lockoutRemainingMs = res.remainingMs
                        }
                        is VaultSecurityStore.VerifyResult.WrongPin -> {
                            if (res.lockoutMs > 0L) {
                                lockoutRemainingMs = res.lockoutMs
                            } else {
                                errorText = "原密码错误，请重试"
                            }
                        }
                        else -> errorText = "校验失败"
                    }
                }

                PinSetupStage.ENTER_NEW -> {
                    firstNewPin = next
                    stage = PinSetupStage.CONFIRM_NEW
                }

                PinSetupStage.CONFIRM_NEW -> {
                    if (next != firstNewPin) {
                        firstNewPin = ""
                        stage = PinSetupStage.ENTER_NEW
                        errorText = "两次输入不一致，请重新设置"
                    } else if (mode == VaultPinDialogMode.ENABLE) {
                        if (onEnableNewPin(next)) {
                            onDismiss()
                        } else {
                            errorText = "设置失败，请重试"
                            stage = PinSetupStage.ENTER_NEW
                        }
                    } else {
                        when (onChangePin(verifiedCurrentPin, next)) {
                            is VaultSecurityStore.VerifyResult.Success -> onDismiss()
                            else -> {
                                errorText = "修改密码失败，请重试"
                                stage = PinSetupStage.ENTER_NEW
                            }
                        }
                    }
                }
            }
        }
    }

    val confirmLabel = when {
        stage == PinSetupStage.VERIFY_CURRENT && mode == VaultPinDialogMode.DISABLE -> "确认关闭"
        stage == PinSetupStage.CONFIRM_NEW -> "确认设置"
        else -> "下一步"
    }

    Sheet(
        modifier = Modifier.width(460.dp),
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
        title = { Text(sheetTitle) },
        bottom = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = onDismiss,
                    size = ButtonDefaults.Regular,
                    colors = AstraButtonStyles.secondaryButtonColors(),
                ) { Text("取消") }
                Button(
                    onClick = submitCurrentPinInput,
                    enabled = !isLockedOut && pinInput.length == activePinLength,
                    size = ButtonDefaults.Regular,
                    colors = AstraButtonStyles.primaryButtonColors(),
                ) { Text(confirmLabel) }
            }
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 390.dp)
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (stage == PinSetupStage.ENTER_NEW) {
                val segSize = SegmentControlDefaults.Small
                SegmentControl(
                    modifier = Modifier.height(segSize.height),
                    cornerRadius = segSize.containerCornerRadius(),
                ) {
                    listOf(4, 6).forEach { len ->
                        SegmentItem(
                            selected = selectedLength == len,
                            onClick = {
                                if (selectedLength != len) {
                                    selectedLength = len
                                    pinInput = ""
                                    firstNewPin = ""
                                    errorText = null
                                }
                            },
                            title = { Text("$len 位数字") },
                            contentPadding = segSize.itemContentPadding(),
                            textStyle = segSize.textStyle(),
                        )
                    }
                }
            }

            if (mode == VaultPinDialogMode.ENABLE && stage == PinSetupStage.ENTER_NEW) {
                Text(
                    text = "密码经硬件 Keystore + PBKDF2 不可逆加密保存。如忘记密码需清除应用数据重置。",
                    style = PicoTheme.typography.labelSmall,
                    color = PicoTheme.colorScheme.labelSecondary,
                    textAlign = TextAlign.Center,
                )
            }

            Text(
                text = stageHint,
                style = PicoTheme.typography.bodySmall,
                color = if (errorText != null || isLockedOut) {
                    PicoTheme.colorScheme.error
                } else {
                    PicoTheme.colorScheme.labelPrimary
                },
                textAlign = TextAlign.Center,
            )

            PinDotsIndicator(total = activePinLength, filled = pinInput.length)

            SpatialPinPad(
                enabled = !isLockedOut,
                onDigit = { digit ->
                    if (isLockedOut || pinInput.length >= activePinLength) return@SpatialPinPad
                    errorText = null
                    pinInput += digit
                },
                onBackspace = {
                    if (pinInput.isNotEmpty()) pinInput = pinInput.dropLast(1)
                },
                onClear = {
                    pinInput = ""
                    errorText = null
                },
            )
        }
    }
}

@Composable
fun PinDotsIndicator(
    total: Int,
    filled: Int,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (i in 0 until total) {
            val isFilled = i < filled
            Box(
                modifier = Modifier
                    .size(14.dp)
                    .clip(CircleShape)
                    .background(
                        if (isFilled) {
                            PicoTheme.colorScheme.interaction
                        } else {
                            PicoTheme.colorScheme.fillTertiary
                        }
                    ),
            )
        }
    }
}

@Composable
fun SpatialPinPad(
    enabled: Boolean,
    onDigit: (Char) -> Unit,
    onBackspace: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val rows = listOf(
        listOf("1", "2", "3"),
        listOf("4", "5", "6"),
        listOf("7", "8", "9"),
        listOf("清空", "0", "退格"),
    )
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        rows.forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                row.forEach { key ->
                    val isAction = key == "清空" || key == "退格"
                    Button(
                        onClick = {
                            when (key) {
                                "清空" -> onClear()
                                "退格" -> onBackspace()
                                else -> onDigit(key[0])
                            }
                        },
                        enabled = enabled,
                        size = ButtonDefaults.Regular,
                        colors = if (isAction) {
                            AstraButtonStyles.ghostButtonColors()
                        } else {
                            AstraButtonStyles.secondaryButtonColors()
                        },
                        modifier = Modifier
                            .width(94.dp)
                            .height(50.dp),
                    ) {
                        Text(
                            text = key,
                            style = if (isAction) PicoTheme.typography.labelMedium else PicoTheme.typography.titleSmall,
                            fontWeight = if (isAction) FontWeight.Medium else FontWeight.SemiBold,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}
