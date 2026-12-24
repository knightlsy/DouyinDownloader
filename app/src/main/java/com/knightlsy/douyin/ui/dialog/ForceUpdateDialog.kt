package com.knightlsy.douyin.ui.dialog

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.knightlsy.douyin.BuildConfig
import com.knightlsy.douyin.ui.components.BgGhostButton
import com.knightlsy.douyin.ui.components.BgGlassCard
import com.knightlsy.douyin.ui.components.BgHair
import com.knightlsy.douyin.ui.components.BgPrimaryButton
import com.knightlsy.douyin.ui.components.BgProgressLine
import com.knightlsy.douyin.ui.components.pressable
import java.io.File

/** 唯一彩色：状态点绿。危险操作走 colorScheme.error，其余黑白灰。 */
private val StatusGreen = Color(0xFF22B573)

/**
 * 强制更新的进度阶段。
 *
 * 应用内下载 → 完整性校验 → 系统安装器。校验不过的包直接丢弃，
 * 强制更新下用户没有「不装」的选项，校验这一步不能省。
 */
sealed interface UpdateStage {
    /** 还没开始，或上一次已重置。 */
    object Idle : UpdateStage
    /** 正在测速选线路。 */
    object Probing : UpdateStage
    data class Downloading(val percent: Int, val detail: String) : UpdateStage
    /** 完整性校验中。 */
    object Verifying : UpdateStage
    /** 校验通过，已拉起系统安装器。 */
    object Installing : UpdateStage
    /** 系统下载器不工作，已回退浏览器下载（无完整性校验，界面明说）。 */
    data class FallbackToBrowser(val reason: String) : UpdateStage
    data class Failed(val message: String) : UpdateStage

    /**
     * 包已下载并校验通过，只差「安装未知应用」授权。
     * 停在引导页：去授权 / 已授权继续，两条路都不重新下载。
     */
    data class NeedsPermission(val file: File) : UpdateStage

    /** 这个阶段能不能再点「立即更新」。 */
    val canStart: Boolean
        get() = this is Idle || this is Failed || this is FallbackToBrowser || this is NeedsPermission
}

/** 更新页一条下载线路的展示模型。延迟/速度为 null = 未测通。 */
data class UpdateLineUi(
    val name: String,
    val detail: String,
    val url: String,
    val latencyMs: Long?,
    val speedKbps: Long?,
) {
    val available: Boolean get() = speedKbps != null
}

/**
 * 全屏更新页（不是小弹窗）。
 *
 * 有更新即全屏强制提示，不可跳过：无稍后再说 / 跳过此版本 / 稍后提醒，
 * 返回键与点外部都不关闭；只留立即更新、重新检查与失败重试。
 * 下载线路默认自动选最快（测速结果直接显示），手动选线收进「高级」。
 *
 * 内容区可滚、操作区固定底部：更新日志再长，按钮始终可见。
 */
@Composable
fun ForceUpdateDialog(
    version: String,
    releaseNotes: String,
    onUpdate: () -> Unit,
    onRetry: () -> Unit,
    isChecking: Boolean = false,
    stage: UpdateStage = UpdateStage.Idle,
    selectedLine: String? = null,
    /** 安装包字节数，0 表示服务端没给，界面就不显示大小。 */
    sizeBytes: Long = 0L,
    /** 发布日期（yyyy-MM-dd），为空就不显示。 */
    packagedAt: String = "",
    /** 更新内容合并了几个版本，>1 时标注。 */
    notesVersionCount: Int = 1,
    /** 测速/下载阶段取消：停下载回 Idle，页面不关。 */
    onCancelDownload: () -> Unit = {},
    /** 全部候选线路测速结果（与自动竞速同一集合），空 = 还没测完。 */
    lines: List<UpdateLineUi> = emptyList(),
    probingLines: Boolean = false,
    /** 手动选中的线路 url，null = 自动。 */
    selectedLineUrl: String? = null,
    onSelectLine: (String?) -> Unit = {},
    onProbeLines: () -> Unit = {},
    /** 授权引导：去系统授权页。 */
    onAuthorize: () -> Unit = {},
    /** 授权引导：已授权，继续安装。 */
    onContinueInstall: () -> Unit = {},
    /** 下载/安装反复失败时的浏览器兜底（无完整性校验，界面明说）。 */
    onOpenBrowser: () -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val busy = stage is UpdateStage.Probing ||
        stage is UpdateStage.Downloading ||
        stage is UpdateStage.Verifying ||
        stage is UpdateStage.Installing
    val cancellable = stage is UpdateStage.Probing || stage is UpdateStage.Downloading
    val needsPermission = stage is UpdateStage.NeedsPermission

    val buttonLabel = when (stage) {
        is UpdateStage.Idle -> "立即更新"
        is UpdateStage.Probing -> "测速选线路中…"
        is UpdateStage.Downloading -> "下载中 ${stage.percent}%"
        is UpdateStage.Verifying -> "完整性校验中…"
        is UpdateStage.Installing -> "正在安装…"
        is UpdateStage.Failed -> "重试下载"
        is UpdateStage.FallbackToBrowser -> "重新尝试应用内下载"
        is UpdateStage.NeedsPermission -> "去授权"
    }

    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
        ),
    ) {
        var entered by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { entered = true }
        Box(
            Modifier
                .fillMaxSize()
                .background(cs.background)
                .safeDrawingPadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            // 极淡暖光晕：全屏更新页唯一保留的一点暖色
            Canvas(Modifier.fillMaxSize()) {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            Color(0xFFFFC08A).copy(alpha = 0.14f),
                            Color.Transparent,
                        ),
                        center = Offset(size.width * 0.5f, size.height * 0.04f),
                        radius = size.minDimension * 0.9f,
                    ),
                    radius = size.minDimension * 0.9f,
                    center = Offset(size.width * 0.5f, size.height * 0.04f),
                )
            }
            AnimatedVisibility(
                visible = entered,
                enter = fadeIn(tween(280)) +
                    slideInVertically(tween(360)) { it / 8 },
            ) {
                Column(
                    Modifier
                        .widthIn(max = 640.dp)
                        .fillMaxSize()
                        .padding(horizontal = 24.dp, vertical = 20.dp),
                ) {
                    Box(Modifier.weight(1f)) {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Spacer(Modifier.height(12.dp))
                        // 大图标标记
                        Box(
                            Modifier
                                .size(64.dp)
                                .clip(RoundedCornerShape(22.dp))
                                .background(cs.onBackground),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "↓",
                                fontSize = 34.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = cs.background,
                            )
                        }
                        Spacer(Modifier.height(22.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(StatusGreen)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "发现新版本",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                letterSpacing = 1.6.sp,
                                color = cs.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = "v$version",
                            fontSize = 46.sp,
                            lineHeight = 52.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = cs.onBackground,
                        )
                        Text(
                            text = "已准备好。",
                            fontSize = 30.sp,
                            lineHeight = 38.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = cs.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(12.dp))
                        val meta = listOfNotNull(
                            "当前 v${BuildConfig.VERSION_NAME}",
                            if (sizeBytes > 0L) {
                                "安装包约 %.1f MB".format(sizeBytes / 1048576.0)
                            } else {
                                null
                            },
                            if (packagedAt.isNotBlank()) "发布于 $packagedAt" else null,
                        ).joinToString("  ·  ")
                        Text(
                            text = meta,
                            fontSize = 13.sp,
                            color = cs.onSurfaceVariant,
                        )

                        Spacer(Modifier.height(24.dp))
                        // 更新内容
                        BgGlassCard(
                            modifier = Modifier.fillMaxWidth(),
                            radius = 26.dp,
                            padding = 20.dp,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "更新内容",
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = cs.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                                if (notesVersionCount > 1) {
                                    Text(
                                        text = "含 $notesVersionCount 个版本",
                                        fontSize = 12.sp,
                                        color = cs.onSurfaceVariant,
                                    )
                                }
                            }
                            Spacer(Modifier.height(10.dp))
                            NotesContent(releaseNotes)
                        }

                        Spacer(Modifier.height(14.dp))
                        // 下载线路：自动竞速选最快为主，手动选线收进高级。
                        // 主区只留自动行 + 测速结果（哪条最快、约多快），
                        // 四条线路的逐条测速与手动选择点「高级」才展开，
                        // 不让选线细节抢更新本身的注意力。
                        BgGlassCard(
                            modifier = Modifier.fillMaxWidth(),
                            radius = 26.dp,
                            padding = 20.dp,
                        ) {
                            var advancedLines by remember { mutableStateOf(false) }
                            val fastest = lines.filter { it.available }
                                .maxByOrNull { it.speedKbps ?: 0L }
                            val manualLine = lines.firstOrNull {
                                it.url == selectedLineUrl
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "下载线路",
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = cs.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = if (advancedLines) "收起高级" else "高级",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = cs.onSurfaceVariant,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .pressable(
                                            onClick = { advancedLines = !advancedLines },
                                        )
                                        .padding(horizontal = 8.dp, vertical = 6.dp),
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            LineRow(
                                name = if (manualLine != null) {
                                    "手动 · ${manualLine.name}"
                                } else {
                                    "自动"
                                },
                                detail = when {
                                    probingLines && lines.isEmpty() -> "正在测速选最快线路…"
                                    manualLine != null ->
                                        "已手动选择，点高级可改回自动"
                                    fastest != null -> "${fastest.name}最快，已自动选用"
                                    lines.isNotEmpty() -> "暂不可用，下载时自动重试选线"
                                    else -> "自动选用最快线路"
                                },
                                speedKbps = manualLine?.speedKbps ?: fastest?.speedKbps,
                                isFastest = false,
                                selected = true,
                                enabled = !busy,
                                onClick = { advancedLines = !advancedLines },
                            )
                            AnimatedVisibility(
                                visible = advancedLines,
                                enter = expandVertically(tween(240)) + fadeIn(tween(200)),
                                exit = shrinkVertically(tween(200)),
                            ) {
                                Column {
                                    BgHair()
                                    LineRow(
                                        name = "自动",
                                        detail = when {
                                            probingLines && lines.isEmpty() -> "测速中…"
                                            fastest != null -> "${fastest.name}最快"
                                            lines.isNotEmpty() -> "暂不可用"
                                            else -> "最快线路"
                                        },
                                        speedKbps = fastest?.speedKbps,
                                        isFastest = false,
                                        selected = selectedLineUrl == null,
                                        enabled = !busy,
                                        onClick = { onSelectLine(null) },
                                    )
                                    if (lines.isEmpty()) {
                                        listOf("线路一", "线路二", "线路三", "线路四")
                                            .forEach { name ->
                                                BgHair()
                                                LineRow(
                                                    name = name,
                                                    detail = if (probingLines) {
                                                        "测速中…"
                                                    } else {
                                                        "未测速"
                                                    },
                                                    speedKbps = null,
                                                    isFastest = false,
                                                    selected = false,
                                                    enabled = false,
                                                    onClick = {},
                                                )
                                            }
                                    } else {
                                        lines.forEach { line ->
                                            BgHair()
                                            LineRow(
                                                name = line.name,
                                                detail = if (line.available) {
                                                    line.detail
                                                } else {
                                                    "${line.detail} · 不可用"
                                                },
                                                speedKbps = line.speedKbps,
                                                isFastest = fastest?.url == line.url,
                                                selected = selectedLineUrl == line.url,
                                                enabled = !busy && line.available,
                                                onClick = { onSelectLine(line.url) },
                                            )
                                        }
                                    }
                                    Spacer(Modifier.height(6.dp))
                                    Text(
                                        text = if (probingLines) "测速中…" else "重新测速",
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = if (probingLines || busy) {
                                            cs.onSurfaceVariant
                                        } else {
                                            cs.onSurface
                                        },
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(10.dp))
                                            .pressable(
                                                onClick = onProbeLines,
                                                enabled = !probingLines && !busy,
                                            )
                                            .padding(horizontal = 8.dp, vertical = 6.dp),
                                    )
                                }
                            }
                            if (!selectedLine.isNullOrBlank()) {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = selectedLine,
                                    fontSize = 12.sp,
                                    color = cs.onSurfaceVariant,
                                )
                            }
                        }

                        // 阶段步骤 + 进度
                        if (busy || needsPermission) {
                            Spacer(Modifier.height(14.dp))
                            BgGlassCard(
                                modifier = Modifier.fillMaxWidth(),
                                radius = 26.dp,
                                padding = 20.dp,
                            ) {
                                val activeStep = when (stage) {
                                    is UpdateStage.Probing,
                                    is UpdateStage.Downloading -> 0
                                    is UpdateStage.Verifying -> 1
                                    else -> 2
                                }
                                listOf("下载", "完整性校验", "安装")
                                    .forEachIndexed { i, label ->
                                        if (i > 0) Spacer(Modifier.height(12.dp))
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Box(
                                                Modifier
                                                    .size(8.dp)
                                                    .clip(CircleShape)
                                                    .background(
                                                        when {
                                                            i < activeStep -> StatusGreen
                                                            i == activeStep -> cs.onSurface
                                                            else -> cs.outlineVariant
                                                        }
                                                    )
                                            )
                                            Spacer(Modifier.width(10.dp))
                                            Text(
                                                text = label,
                                                fontSize = 13.5.sp,
                                                fontWeight = if (i == activeStep) {
                                                    FontWeight.SemiBold
                                                } else {
                                                    FontWeight.Normal
                                                },
                                                color = if (i <= activeStep) {
                                                    cs.onSurface
                                                } else {
                                                    cs.onSurfaceVariant
                                                },
                                            )
                                            if (i < activeStep) {
                                                Spacer(Modifier.width(8.dp))
                                                Text(
                                                    text = "✓",
                                                    fontSize = 12.sp,
                                                    color = StatusGreen,
                                                )
                                            }
                                        }
                                    }
                                when (stage) {
                                    is UpdateStage.Downloading -> {
                                        Spacer(Modifier.height(16.dp))
                                        BgProgressLine(
                                            progress = stage.percent / 100f,
                                            color = cs.onSurface,
                                            trackColor = cs.outlineVariant,
                                            height = 3.dp,
                                        )
                                        Spacer(Modifier.height(8.dp))
                                        Text(
                                            text = buildString {
                                                append("下载中 ${stage.percent}%")
                                                if (stage.detail.isNotBlank()) {
                                                    append(" · ${stage.detail}")
                                                }
                                            },
                                            fontSize = 12.5.sp,
                                            color = cs.onSurfaceVariant,
                                        )
                                    }
                                    is UpdateStage.Verifying -> {
                                        Spacer(Modifier.height(16.dp))
                                        BgProgressLine(
                                            progress = 1f,
                                            color = cs.onSurface,
                                            trackColor = cs.outlineVariant,
                                            height = 3.dp,
                                        )
                                        Spacer(Modifier.height(8.dp))
                                        Text(
                                            text = "完整性校验中…",
                                            fontSize = 12.5.sp,
                                            color = cs.onSurfaceVariant,
                                        )
                                    }
                                    else -> Unit
                                }
                            }
                        }

                        // 授权引导
                        if (needsPermission) {
                            Spacer(Modifier.height(14.dp))
                            BgGlassCard(
                                modifier = Modifier.fillMaxWidth(),
                                radius = 26.dp,
                                padding = 20.dp,
                            ) {
                                Text(
                                    text = "允许安装应用",
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = cs.onSurface,
                                )
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = "安装更新前，需要允许本应用安装未知应用。",
                                    fontSize = 13.sp,
                                    lineHeight = 19.sp,
                                    color = cs.onSurfaceVariant,
                                )
                            }
                        }

                        if (stage is UpdateStage.Failed) {
                            Spacer(Modifier.height(14.dp))
                            Text(
                                text = stage.message,
                                fontSize = 13.sp,
                                color = cs.error,
                            )
                        }
                        if (stage is UpdateStage.FallbackToBrowser) {
                            Spacer(Modifier.height(14.dp))
                            Text(
                                text = stage.reason,
                                fontSize = 13.sp,
                                lineHeight = 19.sp,
                                color = cs.error,
                            )
                        }
                        Spacer(Modifier.height(28.dp))
                    }
                    // 底部渐隐：内容滚到操作区上沿时淡出，
                    // 被折线切到的卡片不再像被按钮压住（真机截图错位）。
                    Box(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .height(36.dp)
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(
                                        Color.Transparent,
                                        cs.background,
                                    ),
                                )
                            )
                    )
                    }

                    // 操作区（固定底部）：不透明底衬 + 发丝线与滚动区分隔
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(cs.background)
                            .padding(top = 12.dp),
                    ) {
                    BgHair()
                    Spacer(Modifier.height(12.dp))
                    if (needsPermission) {
                        BgPrimaryButton(
                            text = "去授权",
                            onClick = onAuthorize,
                            height = 54.dp,
                        )
                        Spacer(Modifier.height(10.dp))
                        BgGhostButton(
                            text = "已授权，继续安装",
                            onClick = onContinueInstall,
                            modifier = Modifier.fillMaxWidth(),
                            height = 50.dp,
                        )
                    } else {
                        BgPrimaryButton(
                            text = buttonLabel,
                            onClick = onUpdate,
                            enabled = !busy,
                            height = 54.dp,
                            loading = busy,
                            loadingText = buttonLabel,
                        )
                    }

                    if (stage is UpdateStage.Failed) {
                        Spacer(Modifier.height(10.dp))
                        BgGhostButton(
                            text = "用浏览器下载（无完整性校验）",
                            onClick = onOpenBrowser,
                            modifier = Modifier.fillMaxWidth(),
                            height = 50.dp,
                        )
                    }

                    if (cancellable) {
                        Spacer(Modifier.height(10.dp))
                        BgGhostButton(
                            text = "取消下载",
                            onClick = onCancelDownload,
                            modifier = Modifier.fillMaxWidth(),
                            height = 50.dp,
                            color = cs.error,
                        )
                    }

                    // 重新检查：失败逃生口（不是跳过，查到更新仍停在此页；已是最新才关闭）
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .pressable(
                                onClick = onRetry,
                                enabled = !isChecking && !busy,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (isChecking) "检查中…" else "重新检查",
                            fontSize = 13.sp,
                            color = if (isChecking || busy) {
                                cs.outline
                            } else {
                                cs.onSurfaceVariant
                            },
                            textAlign = TextAlign.Center,
                        )
                    }

                    }
                }
            }
        }
    }
}

/**
 * 更新内容渲染：服务端原文带【v1.24.0】版本标题与 ▎分组标记，
 * 标题与大版本号重复、竖条粗糙，客户端过滤后按分组排版。
 * 兼容原文形态：【vX.Y.Z】/ ## vX.Y.Z 版本行、▎/### 分组、·/- 条目。
 */
@Composable
internal fun NotesContent(notes: String) {
    val cs = MaterialTheme.colorScheme
    val lines = notes.lines().map { it.trim() }.filter { it.isNotEmpty() }
    if (lines.isEmpty()) {
        Text(
            text = "新版本已发布。",
            fontSize = 13.5.sp,
            lineHeight = 21.sp,
            color = cs.onSurfaceVariant,
        )
        return
    }
    var firstGroup = true
    var seenVersion = 0
    lines.forEach { raw ->
        val versionTitle = raw.startsWith("【v") || raw.startsWith("## v")
        when {
            raw == "更新内容" || raw == "更新内容：" -> Unit
            versionTitle -> {
                // 首个版本标题与大版本号重复，去掉；合并多版本时
                // 后续版本标题保留为小标题分隔。
                seenVersion++
                if (seenVersion > 1) {
                    Spacer(Modifier.height(16.dp))
                    Text(
                        text = raw.trim('【', '】', '#', ' '),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.onSurface,
                    )
                    Spacer(Modifier.height(6.dp))
                    firstGroup = true
                }
            }
            raw.startsWith("▎") || raw.startsWith("▍") ||
                raw.startsWith("■") || raw.startsWith("###") -> {
                if (!firstGroup) Spacer(Modifier.height(14.dp))
                firstGroup = false
                Text(
                    text = raw.trimStart('▎', '▍', '■', '#', ' '),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.2.sp,
                    color = cs.onSurface,
                )
                Spacer(Modifier.height(6.dp))
            }
            else -> {
                Row {
                    Text(
                        text = "·",
                        fontSize = 13.5.sp,
                        lineHeight = 21.sp,
                        color = cs.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = raw.trimStart('·', '-', '•', ' '),
                        fontSize = 13.5.sp,
                        lineHeight = 21.sp,
                        color = cs.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(4.dp))
            }
        }
    }
}

@Composable
private fun LineRow(
    name: String,
    detail: String,
    // 显示实测速度：原 latencyMs 是拉完 128KB 样本的总耗时，
    // 标成 ms 会被当成延迟，和速度快慢对不上
    speedKbps: Long?,
    isFastest: Boolean,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clip(RoundedCornerShape(14.dp))
            .pressable(onClick = onClick, enabled = enabled)
            .padding(horizontal = 4.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = name,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (enabled || selected) cs.onSurface else cs.onSurfaceVariant,
                )
                if (isFastest) {
                    Spacer(Modifier.width(8.dp))
                    Box(
                        Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(StatusGreen)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "最快",
                        fontSize = 11.5.sp,
                        color = cs.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(2.dp))
            Text(
                text = detail,
                fontSize = 12.sp,
                color = cs.onSurfaceVariant,
            )
        }
        if (speedKbps != null) {
            Text(
                text = "约 %.1f MB/s".format(speedKbps / 1024.0),
                fontSize = 12.5.sp,
                color = cs.onSurfaceVariant,
            )
            Spacer(Modifier.width(10.dp))
        }
        Text(
            text = if (selected) "✓" else "",
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = cs.onSurface,
            modifier = Modifier.width(20.dp),
            textAlign = TextAlign.Center,
        )
    }
}
