package com.knightlsy.douyin.ui.screen.components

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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
                        text = "已保存到 $location · ${task.downloadedFiles.size} 个文件",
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
            Spacer(Modifier.height(10.dp))
            Text(
                text = humanizeError(task.errorMessage),
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = c.ink2,
            )
        }

        // 操作行：胶囊按钮，主行动（继续/重试/打开）黑底，其余描边，删除红字
        val actions: List<@Composable () -> Unit> = when {
            task.status == DownloadStatus.DOWNLOADING -> listOf(
                { PillAction("暂停", primary = true, onClick = onPause) },
                { PillAction("取消", onClick = onCancel) },
            )
            task.status == DownloadStatus.PENDING -> listOf(
                { PillAction("取消", onClick = onCancel) },
            )
            task.status == DownloadStatus.CANCELLING -> emptyList()
            task.status == DownloadStatus.PAUSED -> listOf(
                { PillAction("继续", primary = true, onClick = onRetry) },
                { PillAction("取消", onClick = onCancel) },
            )
            task.status == DownloadStatus.FAILED ||
                task.status == DownloadStatus.CANCELLED || isPartial -> listOf(
                { PillAction("重试", primary = true, onClick = onRetry) },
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

    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            containerColor = c.surface,
            shape = RoundedCornerShape(BgRadius.r3),
            title = {
                Text(
                    "删除任务",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = c.ink,
                )
            },
            text = {
                Text(
                    "已下载的文件不会被删除。",
                    fontSize = 14.sp,
                    color = c.ink2,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteDialog = false
                    onRemove()
                }) {
                    Text("删除", color = c.danger, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }) {
                    Text("取消", color = c.ink3)
                }
            },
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
            .heightIn(min = 40.dp)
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

/**
 * 把常见错误码翻译成一句处置建议。
 *
 * 不编造原因 —— 只在能确定的情形下给建议，其余情况让原文说话。
 */
private fun humanizeError(raw: String?): String {
    if (raw == null) return "下载失败"
    return when {
        // 403/404 也可能是限流/地址过期，文案留余地；图集也走这里，说「作品」
        "403" in raw -> "下载地址可能已失效（HTTP 403），可重试一次；仍失败可能是作品已删除、设为私密或访问受限"
        "404" in raw -> "内容可能不存在（HTTP 404），也可能是地址已失效，可重试一次"
        "timeout" in raw.lowercase() || "timed out" in raw.lowercase() -> "请求超时，检查网络后重试"
        "space" in raw.lowercase() || "ENOSPC" in raw -> "存储空间不足，清理后重试"
        else -> "下载失败，可重试一次"
    }
}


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
    val first = task.downloadedFiles.firstOrNull() ?: return
    val uri = when {
        first.startsWith("content://") -> android.net.Uri.parse(first)
        first.startsWith("/") -> runCatching {
            androidx.core.content.FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", java.io.File(first)
            )
        }.getOrNull()
        else -> null
    }
    if (uri == null) {
        android.widget.Toast.makeText(context, "文件位置不可用", android.widget.Toast.LENGTH_SHORT).show()
        return
    }
    val mime = when (task.kind) {
        DownloadKind.AUDIO -> "audio/mpeg"
        DownloadKind.COVER -> "image/*"
        DownloadKind.CONTENT ->
            if (task.type == ContentType.IMAGE_COLLECTION) "image/*" else "video/mp4"
    }
    val intent = if (share) {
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
        android.widget.Toast.makeText(
            context, "没有可用的应用打开这个文件", android.widget.Toast.LENGTH_SHORT
        ).show()
    }
}
