package com.knightlsy.douyin.ui.screen.components

import com.knightlsy.douyin.ui.components.AppToast
import com.knightlsy.douyin.ui.components.BgConfirmSheet

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.SubcomposeAsyncImage
import com.knightlsy.douyin.data.ContentType
import com.knightlsy.douyin.data.DownloadKind
import com.knightlsy.douyin.data.DownloadStatus
import com.knightlsy.douyin.data.DownloadTask
import com.knightlsy.douyin.data.HistoryFiles
import com.knightlsy.douyin.data.DownloadFailureKind
import com.knightlsy.douyin.data.classifyDownloadFailure
import com.knightlsy.douyin.ui.formatBytes
import com.knightlsy.douyin.ui.components.BgGlassTier
import com.knightlsy.douyin.ui.components.BgProgressLine
import com.knightlsy.douyin.ui.components.bgGlassSurface
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.theme.BgRadius
import com.knightlsy.douyin.ui.theme.LocalBgColors

/**
 * 下载任务卡（样机 .task）：液态玻璃卡，封面缩略图 + 标题/状态，
 * 胶囊进度条，下行胶囊操作（暂停/继续/取消/重试/打开/分享/删除）。
 * 状态机复用现有 DownloadStatus，不新造。
 * 失败原因说人话；部分完成单独提示并给重试。
 */
@Composable
fun TaskCard(
    task: DownloadTask,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
    onPause: () -> Unit = {},
) {
    val c = LocalBgColors.current
    val context = LocalContext.current

    val isPartial = task.status == DownloadStatus.COMPLETED &&
        !task.errorMessage.isNullOrBlank()
    var showDeleteDialog by remember(task.id) { mutableStateOf(false) }
    var showCancelDialog by remember(task.id) { mutableStateOf(false) }

    val statusText = when {
        isPartial -> "部分完成"
        else -> when (task.status) {
            DownloadStatus.PENDING -> "等待中"
            DownloadStatus.DOWNLOADING -> "下载中"
            DownloadStatus.COMPLETED -> "已完成"
            DownloadStatus.FAILED -> "失败"
            DownloadStatus.PAUSED -> "已暂停"
            DownloadStatus.CANCELLED -> "已取消"
            DownloadStatus.CANCELLING -> "取消中…"
        }
    }
    // 绿只给已完成，红只给失败；进行中用主文字色，不抢色
    val statusColor = when {
        task.status == DownloadStatus.COMPLETED && !isPartial -> c.success
        task.status == DownloadStatus.FAILED -> c.danger
        task.status == DownloadStatus.DOWNLOADING -> c.ink
        else -> c.ink3
    }

    Column(
        modifier
            .fillMaxWidth()
            .animateContentSize()
            .bgGlassSurface(BgRadius.r3, BgGlassTier.INTERACTIVE)
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(width = 46.dp, height = 58.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(c.raise),
            ) {
                SubcomposeAsyncImage(
                    model = task.contentInfo.coverUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                    error = {
                        val localFirst = task.downloadedFiles.firstOrNull()
                        if (localFirst != null) {
                            SubcomposeAsyncImage(
                                model = localFirst,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                                error = { CoverFallbackLabel(task.type) },
                            )
                        } else {
                            CoverFallbackLabel(task.type)
                        }
                    },
                )
            }

            Spacer(Modifier.width(12.dp))

            Column(Modifier.weight(1f)) {
                Text(
                    text = task.displayTitle.ifBlank { "无标题" },
                    fontFamily = FontFamily.SansSerif,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = c.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(statusColor),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = buildString {
                            append(statusText)
                            if (task.status == DownloadStatus.DOWNLOADING &&
                                task.overallProgress > 0f
                            ) {
                                append(" · ")
                                append((task.overallProgress * 100).toInt())
                                append("%")
                            }
                            if (task.status == DownloadStatus.DOWNLOADING &&
                                task.speedBytesPerSec > 0
                            ) {
                                append(" · ")
                                append(formatSpeed(task.speedBytesPerSec))
                                task.etaSeconds?.takeIf { it > 0 }?.let { eta ->
                                    append(" · 约 ")
                                    append(if (eta >= 60) "${eta / 60}分${eta % 60}秒" else "${eta}秒")
                                }
                            }
                            if (task.totalFiles > 1 &&
                                task.status == DownloadStatus.DOWNLOADING
                            ) {
                                append(" · 已完成 ")
                                append(task.completedFiles.coerceAtMost(task.totalFiles))
                                append("/")
                                append(task.totalFiles)
                            }
                            // 失败/部分完成带重试次数：用户能看出已经试过几次，
                            // 不会无休止点重试（retryCount 由 retryDownload 累加）。
                            if ((task.status == DownloadStatus.FAILED || isPartial) &&
                                task.retryCount > 0
                            ) {
                                append(" · 已重试 ")
                                append(task.retryCount)
                                append(" 次")
                            }
                        },
                        fontSize = 11.5.sp,
                        color = c.ink3,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (task.status == DownloadStatus.COMPLETED && task.downloadedFiles.isNotEmpty()) {
                    val location = HistoryFiles.displayLocation(
                        context, task.downloadedFiles.first(), task.type,
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = buildString {
                            append("已保存到 $location · ${task.downloadedFiles.size} 个文件")
                            // totalBytes 来自下载进度上报，总大小未知时为 0 不显示。
                            if (task.totalBytes > 0) {
                                append(" · ")
                                append(formatBytes(task.totalBytes))
                            }
                        },
                        fontSize = 11.5.sp,
                        color = c.ink3,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (task.status == DownloadStatus.DOWNLOADING ||
            task.status == DownloadStatus.PAUSED
        ) {
            Spacer(Modifier.height(11.dp))
            BgProgressLine(
                progress = task.overallProgress,
                color = c.accent,
                trackColor = c.ink.copy(alpha = 0.14f),
            )
        }

        if (isPartial) {
            Spacer(Modifier.height(10.dp))
            Text(
                text = task.errorMessage.orEmpty(),
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = c.ink2,
            )
        }

        if (task.status == DownloadStatus.FAILED && !task.errorMessage.isNullOrBlank()) {
            // 失败原因分类标签 + 处置建议：链接过期/网络/画质不可用
            // 分开说，用户一眼知道是等网络、换档位还是重新解析。
            val failure = classifyDownloadFailure(task.errorMessage)
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.Top) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(c.danger.copy(alpha = 0.12f))
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = failure.kind.label,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = c.danger,
                        maxLines = 1,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = failure.message,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    color = c.ink2,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // 操作行：胶囊按钮，主行动（继续/重试/打开）黑底，其余描边，删除红字
        // 取消先确认（与暂停拉开层级：暂停直达、取消要过确认，
        // 误点取消代价是整条重下）；删除/清空已完成确认保持不变。
        val askCancel: () -> Unit = { showCancelDialog = true }
        val actions: List<@Composable () -> Unit> = when {
            task.status == DownloadStatus.DOWNLOADING -> listOf(
                { PillAction("暂停", primary = true, onClick = onPause) },
                { PillAction("取消", onClick = askCancel) },
            )
            task.status == DownloadStatus.PENDING -> listOf(
                { PillAction("取消", onClick = askCancel) },
            )
            // 取消中也要有出口：job 卡在不可中断段时「取消」强制落
            // 已取消、「重试」强制取消后重下（VM 已支持），不再无按钮干等。
            // 已在取消流程里，取消不走确认框。
            task.status == DownloadStatus.CANCELLING -> listOf(
                { PillAction("重试", primary = true, onClick = onRetry) },
                { PillAction("取消", onClick = onCancel) },
            )
            task.status == DownloadStatus.PAUSED -> listOf(
                { PillAction("继续", primary = true, onClick = onRetry) },
                { PillAction("取消", onClick = askCancel) },
            )
            // 部分完成：已下好的先能打开，再重试补齐（原来只有重试/删除，
            // 已保存的那几张找不到入口）
            isPartial && task.downloadedFiles.isNotEmpty() -> listOf(
                { PillAction("打开", primary = true) { openTaskFile(context, task, share = false) } },
                { PillAction("重试", onClick = onRetry) },
                { PillAction("删除", danger = true) { showDeleteDialog = true } },
            )
            task.status == DownloadStatus.FAILED ||
                task.status == DownloadStatus.CANCELLED || isPartial -> listOf(
                {
                    // 链接过期类重试会先重新解析，按钮上明说，不让用户
                    // 以为还是拿旧地址硬下
                    val retryLabel = if (
                        task.status == DownloadStatus.FAILED &&
                        classifyDownloadFailure(task.errorMessage).kind ==
                        DownloadFailureKind.LINK_EXPIRED
                    ) "重新解析重试" else "重试"
                    PillAction(retryLabel, primary = true, onClick = onRetry)
                },
                { PillAction("删除", danger = true) { showDeleteDialog = true } },
            )
            task.status == DownloadStatus.COMPLETED &&
                task.downloadedFiles.isNotEmpty() -> listOf(
                { PillAction("打开", primary = true) { openTaskFile(context, task, share = false) } },
                { PillAction("分享") { openTaskFile(context, task, share = true) } },
                { PillAction("删除", danger = true) { showDeleteDialog = true } },
            )
            else -> listOf(
                { PillAction("删除", danger = true) { showDeleteDialog = true } },
            )
        }
        if (actions.isNotEmpty()) {
            Spacer(Modifier.height(11.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                actions.forEach { action ->
                    Box(Modifier.weight(1f)) { action() }
                }
            }
        }
    }

    if (showCancelDialog) {
        BgConfirmSheet(
            title = "取消下载",
            message = "取消后需重新下载。",
            confirmText = "取消下载",
            cancelText = "继续下载",
            danger = true,
            onConfirm = {
                showCancelDialog = false
                onCancel()
            },
            onDismiss = { showCancelDialog = false },
        )
    }

    if (showDeleteDialog) {
        BgConfirmSheet(
            title = "删除任务",
            message = "已下载的文件不会被删除。",
            confirmText = "删除",
            danger = true,
            onConfirm = {
                showDeleteDialog = false
                onRemove()
            },
            onDismiss = { showDeleteDialog = false },
        )
    }
}

@Composable
private fun PillAction(
    text: String,
    primary: Boolean = false,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val c = LocalBgColors.current
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .clip(CircleShape)
            .then(
                if (primary) Modifier.background(c.accent)
                else Modifier.border(1.dp, c.hair, CircleShape)
            )
            .pressable(onClick = onClick, pressedScale = 0.96f)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Bold,
            color = when {
                primary -> c.accentInk
                danger -> c.danger
                else -> c.ink2
            },
            maxLines = 1,
        )
    }
}

/** 封面全失败时的类型字占位。 */
@Composable
private fun CoverFallbackLabel(type: ContentType) {
    val c = LocalBgColors.current
    Box(Modifier.fillMaxSize().background(c.raise), contentAlignment = Alignment.Center) {
        Text(
            text = when (type) {
                ContentType.VIDEO -> "视频"
                ContentType.IMAGE_COLLECTION -> "图集"
                ContentType.AUDIO -> "音频"
                ContentType.LIVE -> "实况"
            },
            fontSize = 11.sp,
            color = c.ink3,
        )
    }
}

// 失败分类与文案在 data 包 DownloadFailure.kt，与失败通知共用一份。

private fun formatSpeed(bytesPerSec: Long): String = when {
    bytesPerSec >= 1024 * 1024 -> String.format("%.1f MB/s", bytesPerSec / 1048576.0)
    bytesPerSec >= 1024 -> String.format("%.0f KB/s", bytesPerSec / 1024.0)
    else -> "$bytesPerSec B/s"
}

/** 打开/分享已下载文件（审查 27）。content:// 直用，旧式路径经 FileProvider。 */
private fun openTaskFile(
    context: android.content.Context,
    task: DownloadTask,
    share: Boolean,
) {
    fun fileUri(path: String): android.net.Uri? = when {
        path.startsWith("content://") -> android.net.Uri.parse(path)
        path.startsWith("/") -> runCatching {
            androidx.core.content.FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", java.io.File(path)
            )
        }.getOrNull()
        else -> null
    }
    val first = task.downloadedFiles.firstOrNull() ?: return
    val uri = fileUri(first)
    if (uri == null) {
        AppToast.show("文件位置不可用")
        return
    }
    val mime = when (task.kind) {
        DownloadKind.AUDIO -> "audio/mpeg"
        DownloadKind.COVER -> "image/*"
        DownloadKind.CONTENT ->
            if (task.type == ContentType.IMAGE_COLLECTION) "image/*" else "video/mp4"
    }
    // 图集分享带全部文件（SEND_MULTIPLE），单文件保持 SEND；
    // 打开仍只打开第一张。
    val shareUris = if (share) {
        task.downloadedFiles.mapNotNull { fileUri(it) }.ifEmpty { listOf(uri) }
    } else {
        listOf(uri)
    }
    val intent = if (share && shareUris.size > 1) {
        android.content.Intent(android.content.Intent.ACTION_SEND_MULTIPLE).apply {
            type = mime
            putParcelableArrayListExtra(
                android.content.Intent.EXTRA_STREAM, ArrayList(shareUris)
            )
            // 多 Uri 的读权限靠 ClipData 逐个授权，只挂 FLAG 只会放行第一个。
            clipData = android.content.ClipData(
                "分享", arrayOf(mime), android.content.ClipData.Item(shareUris.first()),
            ).apply {
                shareUris.drop(1).forEach {
                    addItem(android.content.ClipData.Item(it))
                }
            }
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    } else if (share) {
        android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = mime
            putExtra(android.content.Intent.EXTRA_STREAM, uri)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    } else {
        android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
    runCatching {
        context.startActivity(
            android.content.Intent.createChooser(intent, if (share) "分享" else "打开")
        )
    }.onFailure {
        AppToast.show("没有可用的应用打开这个文件")
    }
}
