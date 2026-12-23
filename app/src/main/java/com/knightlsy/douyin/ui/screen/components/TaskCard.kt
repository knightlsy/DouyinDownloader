package com.knightlsy.douyin.ui.screen.components

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.SubcomposeAsyncImage
import androidx.compose.ui.platform.LocalContext
import com.knightlsy.douyin.data.HistoryFiles
import com.knightlsy.douyin.data.ContentType
import com.knightlsy.douyin.data.DownloadKind
import com.knightlsy.douyin.data.DownloadStatus
import com.knightlsy.douyin.data.DownloadTask
import com.knightlsy.douyin.ui.components.BgProgressLine
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.theme.BgRadius
import com.knightlsy.douyin.ui.theme.LocalBgColors

/**
 * 下载任务卡。
 *
 * 四处对旧版的修正：
 *
 * 1. **进度从圆环换成 2dp 细线**。圆环通常 48–54dp，在卡片里要占满一行；
 *    细线只要 2dp，同样的信息量，省一半高度，而且一眼看出还剩多少。
 *
 * 2. **卡片本身不可点**。旧版整卡可点（真机 dump 出 3 个 clickable），
 *    手指落在图标边缘会先触发整卡而不是图标。现在只有图标可点，
 *    卡片上的 clickable 数量是 0。
 *
 * 3. **图标触摸区 44dp**。旧版是 `Modifier.size(32.dp)`，可点区域就 32dp，
 *    低于 Material 的 48dp 建议值。现在视觉仍是 20dp 图标，外层 44dp 透明区。
 *
 * 4. **失败原因写人话**。旧版直接甩 HTTP 码，用户不知道要不要重试。
 *    这里在错误原文前补一句处置建议。
 *
 * 另外给卡片加了 animateContentSize —— 失败时会多出一行错误说明，
 * 高度突变很跳，现在平滑撑开。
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
    val context = androidx.compose.ui.platform.LocalContext.current

    // 图集部分成功：状态是 COMPLETED 但 errorMessage 带「成功 X 张，失败 Y 张」。
    // 旧版完成态不显示错误区，20 张只下到 13 张界面也报「已完成」，缺图无从发现。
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
    // 失败用 danger，不再和「下载中」同为 accent；部分完成用 accent 警示，
    // 不冒充全成功的 success 绿。
    val statusColor = when {
        isPartial -> c.accent
        task.status == DownloadStatus.DOWNLOADING -> c.accent
        task.status == DownloadStatus.COMPLETED -> c.success
        task.status == DownloadStatus.FAILED -> c.danger
        else -> c.ink3
    }

    Column(
        modifier
            .fillMaxWidth()
            .animateContentSize()
            .clip(RoundedCornerShape(BgRadius.r2))
            // 描边压淡到 0.6：整卡实边 1dp 会把卡片切成「表格行」，
            // 而卡片应该是浮起来的，边界靠阴影和底色差表达（审查 B 条目 13）。
            .border(1.dp, c.hair.copy(alpha = 0.6f), RoundedCornerShape(BgRadius.r2))
            .padding(12.dp)
    ) {
        Row {
            // 缩略图
            Box(
                Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(BgRadius.r2))
                    .background(c.raise)
            ) {
                // 封面失败回退链：封面 URL（CDN 可能过期）→ 已下载的本地首个文件
                // → 类型字占位。不再留一块空白方块让人以为卡片坏了。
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

            Spacer(Modifier.width(11.dp))

            Column(Modifier.weight(1f)) {
                Text(
                    text = task.displayTitle.ifBlank { "无标题" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.ink,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(5.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(5.dp)
                            .clip(RoundedCornerShape(50))
                            .background(statusColor)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = buildString {
                            append(statusText)
                            // 排队（PENDING）只说「等待中」；下载中但进度还是 0
                            // 也不拼「0%」——那是排队口径，不是真实进度。
                            if (task.status == DownloadStatus.DOWNLOADING &&
                                task.overallProgress > 0f
                            ) {
                                append(" · ")
                                append((task.overallProgress * 100).toInt())
                                append("%")
                            }
                            // 速度/ETA（审查 27）：卡住和慢能分清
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
                        },
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.5.sp,
                        letterSpacing = 0.3.sp,
                        color = statusColor,
                    )
                }
                // 下载完告诉用户文件在哪。
                // 原来完成态只有「已完成」三个字 + 一个删除图标，
                // downloadedFiles 里明明存着完整路径却从不展示 ——
                // 用户最关心的「下到哪去了」没有任何答案，只能自己翻相册碰运气。
                if (task.status == DownloadStatus.COMPLETED && task.downloadedFiles.isNotEmpty()) {
                    // 显示人话位置（条目 8）：以前把 content:// Uri 切一段，
                    // 显示成「已保存到 content://media/external/video/media」。
                    val context = LocalContext.current
                    val location = HistoryFiles.displayLocation(
                        context, task.downloadedFiles.first(), task.type,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "已保存到 $location · ${task.downloadedFiles.size} 个文件",
                        fontSize = 10.5.sp,
                        color = c.ink3,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
            }

            // 操作：只有图标可点，触摸区 44dp
            Row(verticalAlignment = Alignment.CenterVertically) {
                when {
                    task.status == DownloadStatus.DOWNLOADING -> {
                        // 暂停（断点保留）+ 取消（审查 25/27）
                        TextAction("暂停", onPause)
                        TouchIcon(Icons.Filled.Close, "取消", onCancel)
                    }
                    task.status == DownloadStatus.PENDING -> {
                        TouchIcon(Icons.Filled.Close, "取消", onCancel)
                    }
                    task.status == DownloadStatus.CANCELLING -> {
                        // 取消中不给任何操作，防双跑（审查 13）
                        Text(
                            text = "取消中…",
                            fontSize = 11.sp,
                            color = c.ink3,
                        )
                    }
                    task.status == DownloadStatus.PAUSED -> {
                        TextAction("继续", onRetry)
                        TouchIcon(Icons.Filled.Close, "取消", onCancel)
                    }
                    // 失败/已取消/部分完成都保留重试
                    task.status == DownloadStatus.FAILED ||
                        task.status == DownloadStatus.CANCELLED || isPartial -> {
                        TouchIcon(Icons.Filled.Refresh, "重试", onRetry)
                        Spacer(Modifier.width(8.dp))
                        TouchIcon(Icons.Filled.Delete, "删除") { showDeleteDialog = true }
                    }
                    task.status == DownloadStatus.COMPLETED &&
                        task.downloadedFiles.isNotEmpty() -> {
                        // 完成打开/分享（审查 27）
                        TextAction("打开") { openTaskFile(context, task, share = false) }
                        TextAction("分享") { openTaskFile(context, task, share = true) }
                        TouchIcon(Icons.Filled.Delete, "删除") { showDeleteDialog = true }
                    }
                    else -> {
                        TouchIcon(Icons.Filled.Delete, "删除") { showDeleteDialog = true }
                    }
                }
            }
        }

        // 进度：只在下载中有意义
        if (task.status == DownloadStatus.DOWNLOADING) {
            Spacer(Modifier.height(9.dp))
            BgProgressLine(progress = task.overallProgress, color = c.accent, trackColor = c.hair)
            if (task.totalFiles > 1) {
                Spacer(Modifier.height(5.dp))
                Text(
                    // 并发下载下「第 x/y 个」不成立、还可能闪「第 N+1/N」；
                    // 改报已完成数并钳制到总数。
                    text = "已完成 ${task.completedFiles.coerceAtMost(task.totalFiles)}/${task.totalFiles} 个文件",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                    letterSpacing = 0.3.sp,
                    color = c.ink3,
                )
            }
        }

        // 部分完成警示行：文案现成（「成功 X 张，失败 Y 张」），
        // 补上重试入口（整任务重下，文件同名覆盖，不重复占空间）。
        if (isPartial) {
            Spacer(Modifier.height(9.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    // 竖线随内容长高（布局审查 L23）
                    .height(IntrinsicSize.Min)
                    .clip(RoundedCornerShape(BgRadius.r2))
                    .background(c.raise)
                    .padding(9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.width(2.dp).fillMaxHeight().background(c.accent))
                Spacer(Modifier.width(9.dp))
                Text(
                    text = task.errorMessage.orEmpty(),
                    fontSize = 10.5.sp,
                    lineHeight = 15.sp,
                    color = c.ink2,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onRetry) {
                    Text("重试", fontSize = 12.sp, color = c.accent)
                }
            }
        }

        // 失败原因：人话 + 原文
        if (task.status == DownloadStatus.FAILED && !task.errorMessage.isNullOrBlank()) {
            Spacer(Modifier.height(9.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min)
                    .clip(RoundedCornerShape(BgRadius.r2))
                    .background(c.raise)
                    .padding(9.dp)
            ) {
                Box(Modifier.width(2.dp).fillMaxHeight().background(c.danger))
                Spacer(Modifier.width(9.dp))
                // 只显示人话。原来拼了 "\n" + 原始异常，用户会看到
                // 「下载失败，可重试一次」下面紧跟一行 HTTP 403 —— 等于白改。
                // 原始错误仍在 task.errorMessage 里，需要排查时从日志取。
                Text(
                    text = humanizeError(task.errorMessage),
                    fontSize = 10.5.sp,
                    lineHeight = 15.sp,
                    color = c.ink2,
                )
            }
        }
    }

    // 删除确认：历史页删除有确认、任务页原来没有，误点重试旁的删除
    // 入口就没了。两页防护统一，确认钮用 danger。
    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            containerColor = c.paper,
            shape = RoundedCornerShape(BgRadius.r2),
            title = {
                Text("删除任务", style = MaterialTheme.typography.headlineSmall, color = c.ink)
            },
            text = {
                Text(
                    "确定要删除这个任务记录吗？已下载的文件不会被删除。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.ink2,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteDialog = false
                    onRemove()
                }) {
                    Text("删除", color = c.danger)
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

/** 封面全失败时的类型字占位（视频/图集），不留空白方块。 */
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
            fontSize = 10.5.sp,
            color = c.ink3,
        )
    }
}

/** 图标按钮：视觉 20dp，触摸区 44dp，按下即缩放反馈（小图标 0.94 才看得出）。 */
@Composable
private fun TouchIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    desc: String,
    onClick: () -> Unit,
) {
    val c = LocalBgColors.current
    Box(
        Modifier
            .size(44.dp)
            .pressable(onClick = onClick, pressedScale = 0.94f),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = desc,
            tint = c.ink3,
            modifier = Modifier.size(20.dp),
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


/** 文字操作钮（暂停/继续/打开/分享），44dp 热区。 */
@Composable
private fun TextAction(text: String, onClick: () -> Unit) {
    val c = LocalBgColors.current
    Box(
        Modifier
            .height(44.dp)
            .pressable(onClick = onClick, pressedScale = 0.94f)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = text, fontSize = 12.sp, color = c.accent, maxLines = 1)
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
