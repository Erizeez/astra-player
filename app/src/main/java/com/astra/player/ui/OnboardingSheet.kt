package com.astra.player.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.astra.player.R
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.HorizontalDivider
import com.pico.spatial.ui.design.Icon
import com.pico.spatial.ui.design.IconButton
import com.pico.spatial.ui.design.IconButtonDefaults
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.windows.Sheet

private data class OnboardingPageSpec(
    val title: String,
    val subtitle: String,
    val iconRes: Int,
    val highlights: List<Pair<String, String>>,
)

@Composable
fun OnboardingSheet(
    onOpenVaultSettings: () -> Unit,
    onFinish: () -> Unit,
) {
    val pages = remember {
        listOf(
            OnboardingPageSpec(
                title = "欢迎使用 Astra Player",
                subtitle = "专为 PICO OS 6 打造的双空间 VR & 高清影院播放器",
                iconRes = R.drawable.ic_astra_vr,
                highlights = listOf(
                    "平面片库 + 全空间沉浸舞台" to "在平面窗口快速选片，点击即进入沉浸巨幕 / 全景影院；支持混合透视与隐藏双手。",
                    "4 层智能 VR 格式识别" to "自动识别平面、曲面、VR 180°/360°、鱼眼 180°–220° 及 SBS/TB/MV-HEVC 立体画面并记住偏好。",
                ),
            ),
            OnboardingPageSpec(
                title = "全协议局域网片源与智能字幕",
                subtitle = "无需拷入本地，直接流畅播放 NAS 高码率 4K / 8K 视频",
                iconRes = R.drawable.ic_astra_nas,
                highlights = listOf(
                    "SMB2/3 · WebDAV · DLNA · 本机" to "支持局域网自动发现与 16 MB 有界环形预读，20GB+ 原盘大文件也可流畅拖动。",
                    "字幕与多音轨自动匹配" to "自动扫描同目录及 Subs/ 子目录字幕，支持 UTF-8/GB18030/Big5/Shift_JIS 编码与多音轨扩展解码。",
                ),
            ),
            OnboardingPageSpec(
                title = "轻巧视图与全局安全保险箱",
                subtitle = "按需分配设备资源，并全方位守护个人隐私",
                iconRes = R.drawable.ic_astra_grid,
                highlights = listOf(
                    "默认网格封面 · 自动跳过黑屏" to "仅抽取单张有效非黑封面帧，显著节省 CPU 与局域网带宽；右上角可随时切换列表视图。",
                    "全局 4/6 位数字密码保险箱" to "可在「设置 → 安全与凭证」开启应用密码锁；NAS 凭证与缩略图缓存均采用硬件 Keystore 加密。",
                ),
            ),
        )
    }
    var pageIndex by remember { mutableIntStateOf(0) }
    val page = pages[pageIndex]
    val isLast = pageIndex == pages.lastIndex

    Sheet(
        modifier = Modifier.width(640.dp),
        onDismissRequest = onFinish,
        leadingAction = {
            IconButton(
                onClick = onFinish,
                size = IconButtonDefaults.Small,
                colors = AstraButtonStyles.toolbarIconColors(),
            ) {
                Icon(painterResource(R.drawable.ic_astra_close), "跳过", Modifier.size(18.dp))
            }
        },
        title = { Text("探索 Astra Player") },
        bottom = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = onFinish,
                    size = ButtonDefaults.Regular,
                    colors = AstraButtonStyles.ghostButtonColors(),
                ) { Text("跳过引导") }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    pages.indices.forEach { idx ->
                        Box(
                            modifier = Modifier
                                .size(if (idx == pageIndex) 10.dp else 7.dp)
                                .clip(CircleShape)
                                .background(
                                    if (idx == pageIndex) {
                                        PicoTheme.colorScheme.interaction
                                    } else {
                                        PicoTheme.colorScheme.fillTertiary
                                    }
                                ),
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (pageIndex > 0) {
                        Button(
                            onClick = { pageIndex-- },
                            size = ButtonDefaults.Regular,
                            colors = AstraButtonStyles.secondaryButtonColors(),
                        ) { Text("上一步") }
                    }
                    if (!isLast) {
                        Button(
                            onClick = { pageIndex++ },
                            size = ButtonDefaults.Regular,
                            colors = AstraButtonStyles.primaryButtonColors(),
                        ) { Text("下一步") }
                    } else {
                        Button(
                            onClick = onOpenVaultSettings,
                            size = ButtonDefaults.Regular,
                            colors = AstraButtonStyles.secondaryButtonColors(),
                        ) { Text("去设密码") }
                        Button(
                            onClick = onFinish,
                            size = ButtonDefaults.Regular,
                            colors = AstraButtonStyles.primaryButtonColors(),
                        ) { Text("开始使用") }
                    }
                }
            }
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painter = painterResource(page.iconRes),
                    contentDescription = null,
                    modifier = Modifier.size(28.dp),
                    tint = PicoTheme.colorScheme.interaction,
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = page.title,
                        style = PicoTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = page.subtitle,
                        style = PicoTheme.typography.bodySmall,
                        color = PicoTheme.colorScheme.labelSecondary,
                    )
                }
            }

            HorizontalDivider()

            Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                page.highlights.forEach { (itemTitle, itemDesc) ->
                    StaticGuideBullet(title = itemTitle, description = itemDesc)
                }
            }
        }
    }
}

/**
 * Contextual first-time prompt shown when the user switches from Grid view to List view for the
 * first time, informing them about the resource trade-offs of 20-frame filmstrips vs. single covers.
 */
@Composable
fun ListFilmstripPromptSheet(
    onEnableMultiFrame: () -> Unit,
    onKeepSingleCover: () -> Unit,
) {
    Sheet(
        modifier = Modifier.width(560.dp),
        onDismissRequest = onKeepSingleCover,
        leadingAction = {
            IconButton(
                onClick = onKeepSingleCover,
                size = IconButtonDefaults.Small,
                colors = AstraButtonStyles.toolbarIconColors(),
            ) {
                Icon(painterResource(R.drawable.ic_astra_close), "关闭", Modifier.size(18.dp))
            }
        },
        title = { Text("选择列表封面展示方式") },
        bottom = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = onKeepSingleCover,
                    size = ButtonDefaults.Regular,
                    colors = AstraButtonStyles.secondaryButtonColors(),
                ) { Text("保持单张封面") }
                Spacer(Modifier.width(12.dp))
                Button(
                    onClick = onEnableMultiFrame,
                    size = ButtonDefaults.Regular,
                    colors = AstraButtonStyles.primaryButtonColors(),
                ) { Text("开启多帧预览条") }
            }
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            StaticGuideBullet(
                title = "当前默认使用「单张缩略图」",
                description = "仅抽取第一张有效非黑画面，几乎不占用额外 CPU 与局域网带宽。",
            )
            HorizontalDivider()
            StaticGuideBullet(
                title = "开启「多张连续缩略图条」会消耗额外后台资源",
                description = "启用后将自动为浏览过目录中的视频逐个抽取最多 20 张关键帧，会占用更多处理器性能、NAS 读取带宽与本地加密缓存空间。您随时可在「设置 → 预览与缓存」关闭或调整并发数。",
            )
        }
    }
}

@Composable
private fun StaticGuideBullet(
    title: String,
    description: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .padding(top = 7.dp)
                .size(6.dp)
                .clip(CircleShape)
                .background(PicoTheme.colorScheme.interaction),
        )
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = title,
                style = PicoTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = description,
                style = PicoTheme.typography.bodySmall,
                color = PicoTheme.colorScheme.labelSecondary,
            )
        }
    }
}
