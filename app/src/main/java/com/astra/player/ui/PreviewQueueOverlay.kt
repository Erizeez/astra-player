package com.astra.player.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.astra.player.R
import com.astra.player.preview.DirectoryQueueSnapshot
import com.astra.player.preview.PreviewQueueSummary
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.Icon
import com.pico.spatial.ui.design.IconButton
import com.pico.spatial.ui.design.IconButtonDefaults
import com.pico.spatial.ui.design.ListItem
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.windows.Sheet

/**
 * Native PICO 3D Sheet presenting visited-directory preview generation queues with per-directory
 * batch cancellation and one-tap jump back to any queued directory.
 */
@Composable
fun PreviewQueueOverlay(
    summary: PreviewQueueSummary,
    concurrency: Int,
    onJumpToDirectory: (DirectoryQueueSnapshot) -> Unit,
    onCancelDirectory: (String) -> Unit,
    onCancelAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    Sheet(
        modifier = Modifier.width(540.dp),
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
        title = { Text("处理队列") },
        bottom = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (summary.hasWork) {
                    Button(
                        onClick = onCancelAll,
                        size = ButtonDefaults.Regular,
                        colors = AstraButtonStyles.destructiveButtonColors(),
                    ) { Text("全部取消") }
                } else {
                    Spacer(Modifier.width(1.dp))
                }

                Button(
                    onClick = onDismiss,
                    size = ButtonDefaults.Regular,
                    colors = AstraButtonStyles.secondaryButtonColors(),
                ) { Text("关闭") }
            }
        },
    ) {
        if (!summary.hasWork) {
            Box(
                modifier = Modifier.fillMaxWidth().heightIn(min = 140.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("暂无处理任务", color = PicoTheme.colorScheme.labelSecondary)
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "进行中 ${summary.activeWorkers} / 并发上限 $concurrency",
                    style = PicoTheme.typography.labelMedium,
                    color = PicoTheme.colorScheme.labelSecondary,
                )
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(summary.directories, key = { it.dirUri }) { dir ->
                        val titleText = if (dir.isCurrentDir) "${dir.dirTitle} · 当前" else dir.dirTitle
                        val statusText = buildList {
                            add("${dir.completedVideos} / ${dir.totalVideos}")
                            if (dir.activeCount > 0) add("处理中 ${dir.activeCount}")
                            else if (dir.pendingCount > 0) add("排队中 ${dir.pendingCount}")
                        }.joinToString(" · ")

                        ListItem(
                            modifier = Modifier.fillMaxWidth().clickable { onJumpToDirectory(dir) },
                            leadingContent = {
                                Icon(
                                    painter = painterResource(R.drawable.ic_astra_folder),
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                    tint = if (dir.isCurrentDir) {
                                        PicoTheme.colorScheme.interaction
                                    } else {
                                        PicoTheme.colorScheme.labelPrimary
                                    },
                                )
                            },
                            headlineContent = {
                                Text(titleText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            },
                            supportingContent = {
                                Text(statusText, maxLines = 1)
                            },
                            trailingContent = {
                                Button(
                                    onClick = { onCancelDirectory(dir.dirUri) },
                                    size = ButtonDefaults.Small,
                                    colors = AstraButtonStyles.destructiveButtonColors(),
                                ) { Text("取消") }
                            },
                        )
                    }
                }
            }
        }
    }
}
