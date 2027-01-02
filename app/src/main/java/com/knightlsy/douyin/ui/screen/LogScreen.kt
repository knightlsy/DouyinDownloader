package com.knightlsy.douyin.ui.screen

import com.knightlsy.douyin.ui.components.AppToast
import com.knightlsy.douyin.ui.components.BgConfirmSheet

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.knightlsy.douyin.data.LogStore
import com.knightlsy.douyin.ui.components.BgGlassCard
import com.knightlsy.douyin.ui.components.BgHair
import com.knightlsy.douyin.ui.components.bgGlassSurface
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.theme.BgMotion
import com.knightlsy.douyin.ui.theme.LocalBgColors
import com.knightlsy.douyin.ui.theme.BgSpace
import com.knightlsy.douyin.ui.theme.rememberReducedMotion
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 预览上限：与旧版一致，只画最近 400 条，复制/导出为全部。 */
private const val PREVIEW_LIMIT = 400

private enum class LogLevelFilter(val label: String) {
    ALL("全部"), INFO("信息"), WARN("警告"), ERROR("错误")
}

/**
 * 日志（三级页，新 UI 样机）：返回设置、大标题 + 条数、搜索胶囊、分级筛选、
 * 记录/详细开关、脱敏/原文导出、清空、条目列表（点击复制）。
 *
 * 开关接线说明：「记录日志」接 LogStore 总开关（关 = 清空已有、
 * 警告/错误仍记录）；「详细日志」接 LogStore 详细开关（审查 S1：
 * 以前只过滤列表显示、关了照样记录，是假开关；现在关 = 不记录
 * DEBUG 与抖音进程条目，警告/错误恒记，已有条目不隐藏不清）。
 *
 * @param onBack 返回设置；null = 不画返回行（导航未接线时靠外层标题栏返回）。
 */
@Composable
fun LogScreen(
    onBack: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()

    var enabled by remember { mutableStateOf(LogStore.isEnabled()) }
    var entries by remember { mutableStateOf(LogStore.entries()) }
    var lineCount by remember { mutableIntStateOf(LogStore.lineCount()) }
    var showClearDialog by remember { mutableStateOf(false) }
    var showDisableDialog by remember { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var levelFilterName by rememberSaveable { mutableStateOf(LogLevelFilter.ALL.name) }
    val levelFilter = LogLevelFilter.values().firstOrNull { it.name == levelFilterName }
        ?: LogLevelFilter.ALL
    // 详细日志真开关（见类注释）：状态以 LogStore 为准
    var showDetail by remember { mutableStateOf(LogStore.isDetailEnabled()) }

    fun refresh() {
        enabled = LogStore.isEnabled()
        showDetail = LogStore.isDetailEnabled()
        entries = LogStore.entries()
        lineCount = LogStore.lineCount()
    }

    LaunchedEffect(Unit) { refresh() }

    // 回前台刷新（同 SparkScreen/HistoryScreen 先例）：在抖音里触发的
    // 模块日志切回来要能直接看到，不用退出重进
    val lifecycleOwner = remember(context) {
        generateSequence(context) { (it as? android.content.ContextWrapper)?.baseContext }
            .filterIsInstance<LifecycleOwner>()
            .firstOrNull()
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh()
        }
        lifecycleOwner?.lifecycle?.addObserver(observer)
        onDispose { lifecycleOwner?.lifecycle?.removeObserver(observer) }
    }

    fun copyText(text: String, toast: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("app-log", text))
        AppToast.show(toast)
    }

    fun export(redacted: Boolean) {
        // dump 读盘 + 脱敏正则在 IO 线程做，不卡主线程
        scope.launch {
            val raw = withContext(Dispatchers.IO) {
                if (redacted) {
                    // 脱敏导出附适配诊断头：版本档 + 每功能锚点/装载回执
                    com.zz.douyin.HookHealth.diagnosticExport(context) +
                        "\n\n" + LogStore.dumpRedacted()
                } else {
                    LogStore.dump()
                }
            }
            if (raw.isBlank()) {
                AppToast.show("暂无日志")
                return@launch
            }
            // 分享文本走 Binder，整包可达 1MB 会 TransactionTooLarge：
            // 只分享最近约 400KB 并注明截断，全量走复制。
            val text = if (raw.length > 400_000) {
                "（日志较长，仅分享最近部分）\n" + raw.takeLast(400_000)
                    .substringAfter('\n')
            } else {
                raw
            }
            try {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "抖音下载器日志")
                    putExtra(Intent.EXTRA_TEXT, text)
                }
                context.startActivity(Intent.createChooser(send, "导出日志"))
            } catch (e: Exception) {
                AppToast.show("没有可用的分享应用，请改用复制日志")
            }
        }
    }

    // 先分级/搜索过滤再取最近 400 条：先截断会把 400 条之外的
    // 匹配项藏掉，搜旧错误只会看到「没有匹配」。
    val visible = remember(entries, levelFilter, query) {
        val q = query.trim()
        entries.asReversed().filter { entry ->
            val levelOk = when (levelFilter) {
                LogLevelFilter.ALL -> true
                LogLevelFilter.INFO ->
                    entry.level == LogStore.Level.INFO ||
                        entry.level == LogStore.Level.DEBUG
                LogLevelFilter.WARN -> entry.level == LogStore.Level.WARN
                LogLevelFilter.ERROR -> entry.level == LogStore.Level.ERROR
            }
            val queryOk = q.isEmpty() ||
                entry.msg.contains(q, ignoreCase = true) ||
                entry.tag.contains(q, ignoreCase = true)
            levelOk && queryOk
        }.take(PREVIEW_LIMIT)
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 96.dp),
    ) {
        item {
            Column(
                Modifier.padding(horizontal = BgSpace.gutter, vertical = 10.dp)
            ) {
                if (onBack != null) {
                    Box(
                        Modifier
                            .heightIn(min = 44.dp)
                            .pressable(onClick = onBack)
                            .padding(vertical = 6.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Text(
                            text = "‹ 设置",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
                Text(
                    text = "日志",
                    fontSize = 32.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = (-0.8).sp,
                    color = scheme.onSurface,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = when {
                        lineCount == 0 -> "暂无日志"
                        lineCount > PREVIEW_LIMIT ->
                            "最近 $PREVIEW_LIMIT 条 · 共 $lineCount 条"
                        else -> "共 $lineCount 条"
                    },
                    fontSize = 13.sp,
                    color = scheme.onSurfaceVariant,
                )

                Spacer(Modifier.height(18.dp))
                /* ── 搜索胶囊（清除键有内容才出现）── */
                Row(
                    Modifier
                        .fillMaxWidth()
                        .bgGlassSurface(999.dp)
                        .padding(start = 16.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LogSearchGlyph(color = scheme.onSurfaceVariant)
                    Spacer(Modifier.width(8.dp))
                    Box(Modifier.weight(1f)) {
                        if (query.isEmpty()) {
                            Text(
                                text = "搜索日志",
                                fontSize = 14.sp,
                                color = scheme.onSurfaceVariant.copy(alpha = 0.7f),
                            )
                        }
                        BasicTextField(
                            value = query,
                            onValueChange = { query = it },
                            singleLine = true,
                            textStyle = TextStyle(
                                fontSize = 14.sp,
                                color = scheme.onSurface,
                            ),
                            cursorBrush = SolidColor(scheme.onSurface),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(
                                onDone = { focusManager.clearFocus() }
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 10.dp)
                                .semantics { contentDescription = "搜索日志" },
                        )
                    }
                    Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                        if (query.isNotEmpty()) {
                            // 可点区扩满 44dp 槽位（触控下限），视觉圆仍 26dp
                            Box(
                                Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .pressable(
                                        onClick = { query = "" },
                                        pressedScale = 0.94f,
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(
                                    Modifier
                                        .size(26.dp)
                                        .clip(CircleShape)
                                        .background(
                                            scheme.onSurface.copy(alpha = 0.10f)
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Close,
                                        contentDescription = "清除搜索",
                                        tint = scheme.onSurfaceVariant,
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                /* ── 分级筛选 ── */
                Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    LogLevelFilter.values().forEach { filter ->
                        LogChip(
                            text = filter.label,
                            selected = levelFilter == filter,
                        ) { levelFilterName = filter.name }
                    }
                }

                Spacer(Modifier.height(14.dp))
                /* ── 开关组 ── */
                BgGlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    radius = 24.dp,
                    padding = 0.dp,
                    contentPadding = false,
                ) {
                    Column(Modifier.padding(horizontal = 16.dp)) {
                        LogSwitchRow(
                            title = "记录日志",
                            subtitle = "关闭后清空已有，警告和错误仍记录",
                            checked = enabled,
                            onToggle = {
                                if (enabled) {
                                    // 关 = 清空已有，先确认（同清空确认 sheet）
                                    showDisableDialog = true
                                } else {
                                    LogStore.setEnabled(true)
                                    refresh()
                                }
                            },
                        )
                        BgHair(color = scheme.outlineVariant.copy(alpha = 0.55f))
                        LogSwitchRow(
                            title = "详细日志",
                            subtitle = "关闭后不记录调试与抖音进程日志，警告和错误仍记录",
                            checked = showDetail,
                            onToggle = {
                                LogStore.setDetailEnabled(!showDetail)
                                refresh()
                            },
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))
                /* ── 导出 / 复制 / 清空 ── */
                Row(
                    horizontalArrangement =
                        Arrangement.spacedBy(8.dp)
                ) {
                    LogPillButton("脱敏导出", Modifier.weight(1f)) { export(true) }
                    LogPillButton("原文导出", Modifier.weight(1f)) { export(false) }
                    // 复制默认脱敏（审查 L1）：复制多半是为了发给别人
                    // 排查，与「脱敏导出」同口径；要原文走「原文导出」
                    // 这个显式入口，不让标题/昵称/路径随手就贴出去。
                    LogPillButton("复制日志", Modifier.weight(1f)) {
                        scope.launch {
                            val text = withContext(Dispatchers.IO) {
                                LogStore.dumpRedacted()
                            }
                            if (text.isBlank()) {
                                AppToast.show("暂无日志")
                            } else {
                                val count = text.count { it == '\n' } + 1
                                copyText(text, "已复制 $count 条日志（已脱敏）")
                            }
                        }
                    }
                }
                Spacer(Modifier.height(9.dp))
                LogPillButton(
                    text = "清空日志",
                    modifier = Modifier.fillMaxWidth(),
                    contentColor = scheme.error,
                ) {
                    if (lineCount == 0) {
                        AppToast.show("暂无日志")
                    } else {
                        showClearDialog = true
                    }
                }
                Spacer(Modifier.height(14.dp))
            }
        }

        if (visible.isEmpty()) {
            item {
                // 空状态分因：真无日志 vs 有日志但被搜索/筛选挡住，
                // 后者给清除筛选入口，不让用户对着「没有日志」猜。
                val filteredOut = entries.isNotEmpty()
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = BgSpace.gutter)
                        .bgGlassSurface(24.dp)
                        .padding(vertical = 40.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = if (filteredOut) "没有匹配的日志" else "没有日志",
                            fontSize = 13.sp,
                            color = scheme.onSurfaceVariant,
                        )
                        if (filteredOut) {
                            Spacer(Modifier.height(14.dp))
                            LogPillButton(text = "清除筛选") {
                                query = ""
                                levelFilterName = LogLevelFilter.ALL.name
                            }
                        }
                    }
                }
            }
        } else {
            // 条目逐行懒加载（最近 400 条全塞进一张卡的 Column 会整页卡顿），
            // 细线分隔；玻璃卡只用在开关组与空态。
            itemsIndexed(visible) { index, entry ->
                Box(Modifier.padding(horizontal = BgSpace.gutter)) {
                    LogEntryRow(
                        entry = entry,
                        showDivider = index != visible.lastIndex,
                        onClick = { copyText(LogStore.redact(entry.format()), "已复制这一条（已脱敏）") },
                    )
                }
            }
        }
    }

    /* ── 关闭记录确认（关会清空已有，先说清再关）── */
    if (showDisableDialog) {
        BgConfirmSheet(
            title = "关闭记录日志",
            message = "关闭后会清空已有的 $lineCount 条日志，清空后不可恢复。" +
                "警告和错误仍会记录。",
            confirmText = "关闭并清空",
            danger = true,
            onConfirm = {
                LogStore.setEnabled(false)
                refresh()
                showDisableDialog = false
                AppToast.show("已有日志已清空")
            },
            onDismiss = { showDisableDialog = false },
        )
    }

    /* ── 清空确认（带条数与不可恢复）── */
    if (showClearDialog) {
        BgConfirmSheet(
            title = "清空日志",
            message = "共 $lineCount 条，清空后不可恢复。",
            confirmText = "清空",
            danger = true,
            onConfirm = {
                LogStore.clear()
                refresh()
                showClearDialog = false
                AppToast.show("日志已清空")
            },
            onDismiss = { showClearDialog = false },
        )
    }
}

/** 搜索放大镜（图标包只有核心集，自绘避免引 extended）。 */
@Composable
private fun LogSearchGlyph(color: Color) {
    Canvas(Modifier.size(16.dp)) {
        val stroke = 1.8.dp.toPx()
        drawCircle(
            color = color,
            radius = size.minDimension * 0.32f,
            center = Offset(size.width * 0.42f, size.height * 0.42f),
            style = Stroke(width = stroke),
        )
        drawLine(
            color = color,
            start = Offset(size.width * 0.66f, size.height * 0.66f),
            end = Offset(size.width * 0.92f, size.height * 0.92f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}

/** 分级 chip：选中 = primary 实底，未选 = 细线描边。 */
@Composable
private fun LogChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(999.dp))
            .then(
                if (selected) Modifier.background(scheme.primary)
                else Modifier.border(1.dp, scheme.outlineVariant, RoundedCornerShape(999.dp))
            )
            .semantics {
                role = Role.Tab
                this.selected = selected
            }
            .pressable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Bold,
            color = if (selected) scheme.onPrimary else scheme.onSurface,
            maxLines = 1,
        )
    }
}

/** 胶囊描边按钮（导出/复制/清空）。 */
@Composable
private fun LogPillButton(
    text: String,
    modifier: Modifier = Modifier,
    contentColor: Color = Color.Unspecified,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier
            .heightIn(min = 46.dp)
            .clip(RoundedCornerShape(999.dp))
            .border(1.dp, scheme.outlineVariant, RoundedCornerShape(999.dp))
            .pressable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            color = if (contentColor != Color.Unspecified) contentColor
            else scheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 开关行：标题 + 短标签 + 自绘开关（开 = 绿，样机 switch）。整行可点。 */
@Composable
private fun LogSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onToggle: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val c = LocalBgColors.current
    val reduced = rememberReducedMotion()
    val knobStart by animateDpAsState(
        targetValue = if (checked) 23.dp else 3.dp,
        animationSpec = if (reduced) {
            snap()
        } else {
            BgMotion.liquidSpring()
        },
        label = "logSwitchKnob",
    )
    Row(
        Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {
                role = Role.Switch
                toggleableState = ToggleableState(checked)
            }
            .pressable(onClick = onToggle, role = null)
            .padding(vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.Bold,
                color = scheme.onSurface,
            )
            Spacer(Modifier.height(3.dp))
            Text(
                text = subtitle,
                fontSize = 11.5.sp,
                color = scheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(10.dp))
        Box(
            Modifier
                .size(width = 50.dp, height = 30.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(
                    if (checked) c.success
                    else scheme.onSurface.copy(alpha = 0.22f)
                )
        ) {
            Box(
                Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = knobStart)
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(Color.White)
            )
        }
    }
}

/** 日志条目：级别胶囊 + 消息 + 时间/标签；点击复制整条。 */
@Composable
private fun LogEntryRow(
    entry: LogStore.Entry,
    showDivider: Boolean,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val timeFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .pressable(onClick = onClick, pressedScale = 0.99f)
                .padding(vertical = 12.dp),
        ) {
            LevelCapsule(level = entry.level)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = entry.msg,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    lineHeight = 18.sp,
                    color = scheme.onSurface,
                    // 长堆栈截断预览，不成巨型 item；点按复制仍是全文
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    text = buildString {
                        append(
                            if (entry.at > 0L) timeFormat.format(Date(entry.at)) else "--"
                        )
                        append(" · ")
                        append(entry.tag)
                        if (entry.source == LogStore.Source.HOOK) append(" · 模块")
                    },
                    fontSize = 11.sp,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (showDivider) {
            BgHair(color = scheme.outlineVariant.copy(alpha = 0.55f))
        }
    }
}

/**
 * 级别胶囊。配色守共享规格（黑白灰 + 绿状态 + 红危险）：
 * 信息绿、警告中性灰（不用样机的琥珀）、错误红。DEBUG 并入「信息」。
 */
@Composable
private fun LevelCapsule(level: LogStore.Level) {
    val scheme = MaterialTheme.colorScheme
    // 走主题 token 按深浅取色：success 浅色压暗绿（硬编码 #22B573 浅底仅约
    // 2.5:1）、danger 深色提亮红（scheme.error 两主题同值，深底不够）。
    val c = LocalBgColors.current
    val (label, fg, bg) = when (level) {
        LogStore.Level.DEBUG, LogStore.Level.INFO ->
            Triple("信息", c.success, c.success.copy(alpha = 0.14f))
        LogStore.Level.WARN ->
            Triple(
                "警告",
                scheme.onSurface,
                scheme.onSurface.copy(alpha = 0.10f),
            )
        LogStore.Level.ERROR ->
            Triple("错误", c.danger, c.danger.copy(alpha = 0.12f))
    }
    Text(
        text = label,
        fontSize = 10.5.sp,
        fontWeight = FontWeight.ExtraBold,
        color = fg,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}
