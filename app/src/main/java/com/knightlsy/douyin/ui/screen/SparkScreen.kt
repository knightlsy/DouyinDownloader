package com.knightlsy.douyin.ui.screen

import android.content.Intent
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.knightlsy.douyin.data.LogStore
import com.knightlsy.douyin.data.SparkConfigStore
import com.knightlsy.douyin.data.SparkRepository
import com.knightlsy.douyin.ui.components.BgCheckBox
import com.knightlsy.douyin.ui.components.BgGhostButton
import com.knightlsy.douyin.ui.components.BgGlassTier
import com.knightlsy.douyin.ui.components.bgGlassSurface
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.theme.BgMotion
import com.knightlsy.douyin.ui.theme.BgSpace
import com.knightlsy.douyin.ui.theme.REDUCED_MOTION_MS
import com.knightlsy.douyin.ui.theme.rememberReducedMotion
import kotlinx.coroutines.delay

/**
 * 续火花三级页（静谧液态玻璃 + 编辑排版）。返回由导航层标题栏负责。
 *
 * 数据全部来自 hook 在抖音进程读到的快照（[SparkRepository]），
 * 规则存远程偏好（[SparkConfigStore]）。颜色只走 colorScheme
 * 语义色 + Bg* 组件，唯一彩色是绿色状态点与 error 色。
 */
private val SparkGreen = Color(0xFF22B573)
private const val DOUYIN_PACKAGE = "com.ss.android.ugc.aweme"

private fun launchDouyin(context: android.content.Context): Boolean = runCatching {
    context.packageManager
        .getLaunchIntentForPackage(DOUYIN_PACKAGE)
        ?.let { intent ->
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } ?: false
}.getOrDefault(false)

private enum class ForceState { AUTO, RENEW, SKIP }

private fun String.splitIds(): Set<String> =
    split(",", "，", " ", "\n").map { it.trim() }.filter { it.isNotEmpty() }.toSet()

private fun isSameDay(epochMs: Long, day: String): Boolean {
    if (epochMs <= 0L) return false
    return java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA)
        .format(java.util.Date(epochMs)) == day
}

private fun currentDay(): String =
    java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA)
        .format(java.util.Date())

/** 循环切换手动状态；必续/不续两名单互斥。 */
private fun cycleForce(
    cfg: SparkConfigStore.Config,
    id: String,
    renew: Set<String>,
    skip: Set<String>,
): SparkConfigStore.Config {
    val current = when {
        renew.contains(id) -> ForceState.RENEW
        skip.contains(id) -> ForceState.SKIP
        else -> ForceState.AUTO
    }
    val next = when (current) {
        ForceState.AUTO -> ForceState.RENEW
        ForceState.RENEW -> ForceState.SKIP
        ForceState.SKIP -> ForceState.AUTO
    }
    val newRenew = renew.toMutableSet().apply {
        if (next == ForceState.RENEW) add(id) else remove(id)
    }
    val newSkip = skip.toMutableSet().apply {
        if (next == ForceState.SKIP) add(id) else remove(id)
    }
    return cfg.copy(
        forcedRenew = newRenew.joinToString(","),
        forcedSkip = newSkip.joinToString(","),
    )
}

@Composable
fun SparkScreen() {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme

    var config by remember { mutableStateOf(SparkConfigStore.load()) }
    var available by remember { mutableStateOf(SparkConfigStore.isAvailable()) }
    var sessions by remember { mutableStateOf<List<SparkRepository.Session>>(emptyList()) }
    var results by remember { mutableStateOf<List<SparkRepository.RunResult>>(emptyList()) }
    var today by remember { mutableStateOf(currentDay()) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var showAllSessions by remember { mutableStateOf(false) }
    var pickedList by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    val pickedIds: Set<String> = pickedList.toSet()

    fun reloadFromDisk() {
        available = SparkConfigStore.isAvailable()
        if (available) {
            SparkConfigStore.load()?.let { config = it }
        }
        sessions = SparkRepository.loadSessions(context)
        results = SparkRepository.loadResults(context, 5)
        today = currentDay()
    }
    LaunchedEffect(Unit) { reloadFromDisk() }

    val lifecycleOwner = remember(context) {
        generateSequence(context) { (it as? android.content.ContextWrapper)?.baseContext }
            .filterIsInstance<LifecycleOwner>()
            .firstOrNull()
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) reloadFromDisk()
        }
        lifecycleOwner?.lifecycle?.addObserver(observer)
        onDispose { lifecycleOwner?.lifecycle?.removeObserver(observer) }
    }

    var lastPersistFailToastAt by remember { mutableStateOf(0L) }
    fun persist(next: SparkConfigStore.Config): Boolean {
        val previous = config
        config = next
        if (SparkConfigStore.save(next)) return true
        config = previous
        statusMessage = "保存失败，已恢复原来的设置。先确认模块已连接，再重试。"
        val now = System.currentTimeMillis()
        if (now - lastPersistFailToastAt > 3000L) {
            lastPersistFailToastAt = now
            Toast.makeText(context, "保存失败，已恢复原来的设置", Toast.LENGTH_SHORT).show()
        }
        return false
    }

    val cfg = config
    val pending = sessions.count { it.needsRenew }
    val doneToday = sessions.count { it.kind == SparkRepository.SparkKind.LIT }
    val longestDays = sessions.maxOfOrNull { it.days } ?: 0
    val lastRun = results.firstOrNull()
    val orderedSessions = sessions.sortedWith(
        compareByDescending<SparkRepository.Session> { it.needsRenew }
            .thenByDescending { it.lastMessageAt }
    )
    val visibleSessions =
        if (showAllSessions) orderedSessions else orderedSessions.take(30)
    val renewIds = cfg?.forcedRenew.orEmpty().splitIds()
    val skipIds = cfg?.forcedSkip.orEmpty().splitIds()

    fun runRenew(selectedOnly: Boolean) {
        val picked = pickedIds
        LogStore.i(
            "spark",
            if (selectedOnly) "点击「续选中的 ${picked.size} 个」" else "点击「立即续一次」",
        )
        val accepted = if (selectedOnly) {
            SparkConfigStore.requestRenewSelected(picked)
        } else {
            SparkConfigStore.forceRun()
        }
        if (!accepted) {
            statusMessage = "请求没写进去：模块未连接。先连接，再重试。"
            Toast.makeText(context, "模块未连接，请求没写进去", Toast.LENGTH_SHORT).show()
        } else {
            if (selectedOnly) pickedList = emptyList()
            val launched = launchDouyin(context)
            LogStore.i(
                "spark",
                if (launched) "已拉起抖音，hook 会在 onResume 里读到请求"
                else "没能拉起抖音，请求会滞留到 5 分钟有效期结束",
            )
            statusMessage = when {
                !launched ->
                    "请求已写好，但没找到抖音。手动打开一次抖音即可开始；" +
                        "完成后切回本页会自动更新。"
                selectedOnly ->
                    "已拉起抖音，正在续选中的 ${picked.size} 个。" +
                        "等几秒切回本页会自动更新；没更新就点「刷新状态」。"
                else ->
                    "已拉起抖音，正在按规则续火花。" +
                        "等几秒切回本页会自动更新；没更新就点「刷新状态」。"
            }
        }
        reloadFromDisk()
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = BgSpace.gutter,
            end = BgSpace.gutter,
            top = 10.dp,
            bottom = 40.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Column {
                Text(
                    text = "续火花",
                    fontSize = 32.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = (-0.8).sp,
                    color = scheme.onSurface,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "今日已续 $doneToday / ${sessions.size}",
                    fontSize = 13.sp,
                    color = scheme.onSurfaceVariant,
                )
            }
        }

        if (!available) {
            item {
                SparkCard {
                    Column(Modifier.padding(vertical = 14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(scheme.outlineVariant)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "模块未连接",
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = scheme.onSurface,
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "在 LSPosed 里启用本应用，作用域勾选抖音，重启抖音后连接。" +
                                "连上后切回本页会自动刷新。",
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        // ── 概览 ──
        item {
            SparkCard {
                Column(Modifier.padding(vertical = 16.dp)) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        OverviewStat("今日已续", doneToday.toString(), scheme.onSurface)
                        Spacer(Modifier.width(28.dp))
                        OverviewStat("待续", pending.toString(), scheme.onSurface)
                        Spacer(Modifier.weight(1f))
                        Column(horizontalAlignment = Alignment.End) {
                            Text(
                                "最长火花",
                                fontSize = 11.sp,
                                color = scheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                if (longestDays > 0) "$longestDays 天" else "—",
                                fontSize = 20.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = scheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Box(Modifier.animateContentSize()) {
                        if (lastRun != null && lastRun.aborted) {
                            Column {
                                Spacer(Modifier.height(10.dp))
                                Text(
                                    "上轮因连续失败已中止 · 检查抖音是否能正常发消息",
                                    fontSize = 12.sp,
                                    color = scheme.error,
                                )
                            }
                        }
                    }
                    val ranToday = results.any { isSameDay(it.at, today) }
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(
                                    if (ranToday) SparkGreen else scheme.outlineVariant
                                )
                        )
                        Spacer(Modifier.width(7.dp))
                        Text(
                            if (ranToday) "今天已自动执行" else "今天尚未执行",
                            fontSize = 12.sp,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    val runEnabled = available && cfg?.enabled == true
                    PrimaryAction(
                        text = "立即续一次",
                        enabled = runEnabled,
                        onClick = { runRenew(selectedOnly = false) },
                    )
                    Spacer(Modifier.height(10.dp))
                    BgGhostButton(
                        text = "续选中的 ${pickedIds.size} 个",
                        onClick = { runRenew(selectedOnly = true) },
                        enabled = available && pickedIds.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (!runEnabled && pickedIds.isEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            if (!available) "模块未连接，先连接再续。"
                            else "自动续火花未开启。打开下方规则，或勾选要续的会话。",
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                BgGhostButton(
                    text = "刷新状态",
                    onClick = {
                        reloadFromDisk()
                        statusMessage = "已重新读取本机记录。" +
                            "结果还是旧的，就点「让抖音重新读取」。"
                    },
                    modifier = Modifier.weight(1f),
                )
                BgGhostButton(
                    text = "让抖音重新读取",
                    onClick = {
                        LogStore.i("spark", "点击「让抖音重新读取」（只读不发消息）")
                        if (!SparkConfigStore.forceRefresh()) {
                            statusMessage = "刷新请求没写进去：模块未连接。"
                            Toast.makeText(
                                context,
                                "模块未连接，刷新请求没写进去",
                                Toast.LENGTH_SHORT,
                            ).show()
                        } else {
                            val launched = launchDouyin(context)
                            LogStore.i(
                                "spark",
                                if (launched) "已拉起抖音重新读取会话"
                                else "没能拉起抖音，快照不会更新",
                            )
                            statusMessage = if (launched) {
                                "已通知抖音重新读取。等几秒切回本页会自动更新；" +
                                    "没更新就点「刷新状态」。"
                            } else {
                                "没找到抖音。手动打开一次抖音、进一次「消息」页，" +
                                    "再切回本页看结果。"
                            }
                        }
                        reloadFromDisk()
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }

        val status = statusMessage
        if (status != null) {
            item {
                Box(
                    Modifier
                        .animateItem()
                        .animateContentSize()
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(scheme.surfaceVariant.copy(alpha = 0.55f))
                        .padding(horizontal = 14.dp, vertical = 11.dp)
                ) {
                    Text(
                        status,
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }
        }

        // ── 会话 ──
        item {
            Column {
            GroupLabel("会话", accent = sessions.size.toString())
            if (sessions.isEmpty()) {
                SparkCard {
                    Column(Modifier.padding(vertical = 14.dp)) {
                        Text(
                            "还没有读到会话。打开抖音、进一次「消息」页，" +
                                "再回来点「让抖音重新读取」。",
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                            color = scheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "还是空的？去「设置 → 日志」看带「模块」标记的行。",
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
            }
            }
        }
        // 会话行逐条进 LazyColumn，几百个会话也只 compose 可见行
        items(visibleSessions, key = { it.id }) { s ->
            val state = when {
                renewIds.contains(s.id) -> ForceState.RENEW
                skipIds.contains(s.id) -> ForceState.SKIP
                else -> ForceState.AUTO
            }
            val conf = cfg
            Box(
                Modifier
                    .fillMaxWidth()
                    .bgGlassSurface(20.dp, BgGlassTier.STRUCTURAL)
                    .padding(horizontal = 14.dp, vertical = 2.dp)
            ) {
                SessionRow(
                    session = s,
                    checked = s.id in pickedIds,
                    onCheck = { want ->
                        pickedList =
                            (if (want) pickedIds + s.id else pickedIds - s.id).toList()
                        LogStore.i(
                            "spark",
                            (if (want) "勾选会话 " else "取消勾选会话 ") + s.name +
                                "（当前共选 " + pickedList.size + " 个）",
                        )
                    },
                    forceState = state,
                    onCycle = if (conf == null || !available) null else {
                        {
                            val next = cycleForce(conf, s.id, renewIds, skipIds)
                            if (persist(next)) {
                                val label = when {
                                    next.forcedRenew.splitIds().contains(s.id) -> "必续"
                                    next.forcedSkip.splitIds().contains(s.id) -> "不续"
                                    else -> "按规则"
                                }
                                LogStore.i("spark", "手动指定 ${s.name} → $label")
                                Toast.makeText(
                                    context,
                                    when (label) {
                                        "必续" -> "已设为必续：${s.name}"
                                        "不续" -> "已设为不续：${s.name}（手动勾选仍可续）"
                                        else -> "已恢复按规则：${s.name}"
                                    },
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                    },
                )
            }
        }
        if (orderedSessions.size > 30) {
            item {
                BgGhostButton(
                    text = if (showAllSessions) {
                        "收起，只看前 30 个"
                    } else {
                        "显示全部 ${orderedSessions.size} 个"
                    },
                    onClick = { showAllSessions = !showAllSessions },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        // ── 规则 ──
        item {
            Column {
            GroupLabel("规则")
            if (cfg != null) {
                RulesCard(cfg, enabled = available) { persist(it) }
            } else {
                SparkCard {
                    Text(
                        "连接模块后显示规则。",
                        fontSize = 13.sp,
                        color = scheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 14.dp),
                    )
                }
            }
            }
        }
    }
}

@Composable
private fun OverviewStat(label: String, value: String, color: Color) {
    Column {
        Text(
            label,
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            value,
            fontSize = 34.sp,
            fontWeight = FontWeight.ExtraBold,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 主行动：黑白实底胶囊，全页只出现一次。 */
@Composable
private fun PrimaryAction(text: String, enabled: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 50.dp)
            .alpha(if (enabled) 1f else 0.45f)
            .clip(RoundedCornerShape(25.dp))
            .background(scheme.onSurface)
            .pressable(onClick = onClick, enabled = enabled)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = scheme.surface,
        )
    }
}

@Composable
private fun SessionRow(
    session: SparkRepository.Session,
    checked: Boolean,
    onCheck: (Boolean) -> Unit,
    forceState: ForceState,
    onCycle: (() -> Unit)?,
) {
    val scheme = MaterialTheme.colorScheme
    val lit = session.kind == SparkRepository.SparkKind.LIT
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BgCheckBox(checked = checked, onToggle = { onCheck(!checked) })
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    session.name,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (session.isGroup) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "群聊",
                        fontSize = 10.5.sp,
                        color = scheme.onSurfaceVariant,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(scheme.surfaceVariant.copy(alpha = 0.6f))
                            .padding(horizontal = 5.dp, vertical = 2.dp),
                    )
                }
            }
            Spacer(Modifier.height(3.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(if (lit) SparkGreen else scheme.outlineVariant)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    buildString {
                        append(if (lit) "今日已续" else "待续")
                        if (session.days > 0) append(" · ${session.days} 天")
                        if (!lit && session.kind != SparkRepository.SparkKind.NONE) {
                            append(" · ${session.kind.label}")
                        }
                    },
                    fontSize = 11.5.sp,
                    color = scheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        val chipText = when (forceState) {
            ForceState.AUTO -> "规则"
            ForceState.RENEW -> "必续"
            ForceState.SKIP -> "不续"
        }
        Box(
            Modifier
                .widthIn(min = 56.dp)
                .heightIn(min = 44.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(
                    if (forceState == ForceState.RENEW) scheme.onSurface
                    else scheme.surfaceVariant.copy(alpha = 0.55f)
                )
                .alpha(if (onCycle != null) 1f else 0.5f)
                .semantics {
                    contentDescription =
                        "手动指定：$chipText" +
                            if (onCycle != null) "，点按切换" else "，未连接不可改"
                    if (onCycle == null) disabled()
                }
                .then(
                    if (onCycle != null) {
                        Modifier.pressable(onClick = onCycle, pressedScale = 0.94f)
                    } else {
                        Modifier
                    }
                )
                .padding(horizontal = 12.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                chipText,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = when (forceState) {
                    ForceState.RENEW -> scheme.surface
                    ForceState.SKIP -> scheme.error
                    ForceState.AUTO -> scheme.onSurfaceVariant
                },
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun RulesCard(
    cfg: SparkConfigStore.Config,
    enabled: Boolean,
    onChange: (SparkConfigStore.Config) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    SparkCard {
        ToggleRow("自动续火花", cfg.enabled, enabled) {
            onChange(cfg.copy(enabled = it))
        }
        ExpandGroup(visible = cfg.enabled) {
            StaggerItem(0, cfg.enabled) {
                Column {
                    RowDivider()
                    ToggleRow("打开抖音时自动续", cfg.autoRun, enabled, nested = true) {
                        onChange(cfg.copy(autoRun = it))
                    }
                    RowDivider()
                    ToggleRow("群聊不续", cfg.skipGroups, enabled, nested = true) {
                        onChange(cfg.copy(skipGroups = it))
                    }
                }
            }
        }
        RowDivider()
        ToggleRow("续「待发」", cfg.renewState2, enabled) {
            onChange(cfg.copy(renewState2 = it))
        }
        RowDivider()
        ToggleRow("续「待重燃」", cfg.renewState3, enabled) {
            onChange(cfg.copy(renewState3 = it))
        }
        RowDivider()

        // 消息模板 + 占位符 chips（点按插入到末尾）
        Column(Modifier.padding(vertical = 14.dp)) {
            Text(
                "消息模板",
                fontSize = 14.5.sp,
                fontWeight = FontWeight.Medium,
                color = scheme.onSurface,
            )
            Spacer(Modifier.height(10.dp))
            var templateDraft by remember(cfg.template) { mutableStateOf(cfg.template) }
            var templateError by remember { mutableStateOf<String?>(null) }
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(scheme.surfaceVariant.copy(alpha = 0.55f))
                    .padding(horizontal = 12.dp, vertical = 11.dp)
            ) {
                if (templateDraft.isEmpty()) {
                    Text(
                        "续火花啦",
                        fontSize = 13.5.sp,
                        color = scheme.onSurfaceVariant,
                    )
                }
                BasicTextField(
                    value = templateDraft,
                    onValueChange = {
                        templateDraft = it
                        templateError = null
                    },
                    enabled = enabled,
                    singleLine = true,
                    textStyle = TextStyle(fontSize = 13.5.sp, color = scheme.onSurface),
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { state ->
                            if (!state.isFocused) {
                                when {
                                    templateDraft.isBlank() -> {
                                        templateDraft = cfg.template
                                        templateError = "模板不能为空，已恢复"
                                    }
                                    templateDraft != cfg.template ->
                                        onChange(cfg.copy(template = templateDraft))
                                }
                            }
                        },
                )
            }
            Spacer(Modifier.height(8.dp))
            // FlowRow 换行排（样机 flex-wrap）：普通 Row 排不下会把 chip 挤竖排
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf("{nickname}", "{days}", "{date}", "{time}", "{state}")
                    .forEach { placeholder ->
                        Box(
                            Modifier
                                .heightIn(min = 44.dp)
                                .clip(RoundedCornerShape(22.dp))
                                .background(scheme.surfaceVariant.copy(alpha = 0.55f))
                                .alpha(if (enabled) 1f else 0.5f)
                                .pressable(
                                    enabled = enabled,
                                    onClick = {
                                        templateDraft += placeholder
                                        templateError = null
                                    },
                                )
                                .padding(horizontal = 12.dp, vertical = 7.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                placeholder,
                                fontSize = 11.5.sp,
                                color = scheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                    }
            }
            Box(Modifier.animateContentSize()) {
                if (templateError != null) {
                    Column {
                        Spacer(Modifier.height(6.dp))
                        Text(templateError!!, fontSize = 12.sp, color = scheme.error)
                    }
                }
            }
        }
        RowDivider()

        // 自动续时段（支持跨零点，如 22:00–02:00）
        val windowOn = cfg.windowStartMin != cfg.windowEndMin
        ToggleRow(
            label = "自动续时段",
            checked = windowOn,
            enabled = enabled,
            valueText = if (windowOn) {
                "%02d:%02d–%02d:%02d".format(
                    cfg.windowStartMin / 60, cfg.windowStartMin % 60,
                    cfg.windowEndMin / 60, cfg.windowEndMin % 60,
                )
            } else {
                "不限"
            },
        ) { want ->
            onChange(
                if (want) cfg.copy(windowStartMin = 8 * 60, windowEndMin = 23 * 60)
                else cfg.copy(windowStartMin = 0, windowEndMin = 0)
            )
        }
        ExpandGroup(visible = windowOn) {
            StaggerItem(0, windowOn) {
                StepperRow(
                    label = "开始",
                    value = cfg.windowStartMin / 60,
                    step = 1,
                    range = 0..23,
                    suffix = ":00",
                    enabled = enabled,
                    nested = true,
                ) { onChange(cfg.copy(windowStartMin = it * 60 + cfg.windowStartMin % 60)) }
            }
            StaggerItem(1, windowOn) {
                StepperRow(
                    label = "结束",
                    description = "结束早于开始即跨零点",
                    value = cfg.windowEndMin / 60,
                    step = 1,
                    range = 0..23,
                    suffix = ":00",
                    enabled = enabled,
                    nested = true,
                ) { onChange(cfg.copy(windowEndMin = it * 60 + cfg.windowEndMin % 60)) }
            }
        }
        RowDivider()
        StepperRow(
            label = "待发门槛",
            description = "连续天数达到后发送，0 = 都续",
            value = cfg.minDays,
            step = 1,
            range = 0..365,
            suffix = " 天",
            enabled = enabled,
        ) { onChange(cfg.copy(minDays = it)) }
        RowDivider()
        StepperRow(
            label = "待重燃门槛",
            description = "熄灭后重新点燃，0 = 都续",
            value = cfg.state3MinDays,
            step = 1,
            range = 0..365,
            suffix = " 天",
            enabled = enabled,
        ) { onChange(cfg.copy(state3MinDays = it)) }
        RowDivider()
        StepperRow(
            label = "两条间隔",
            description = "至少间隔；实际在该值与最大值之间随机",
            value = cfg.gapMinSec,
            step = 5,
            range = 0..300,
            suffix = " 秒",
            enabled = enabled,
        ) { onChange(cfg.copy(gapMinSec = it, gapMaxSec = maxOf(it, cfg.gapMaxSec))) }
        RowDivider()
        StepperRow(
            label = "间隔上限",
            value = cfg.gapMaxSec,
            step = 5,
            range = 0..300,
            suffix = " 秒",
            enabled = enabled,
        ) { onChange(cfg.copy(gapMaxSec = maxOf(it, cfg.gapMinSec))) }
        RowDivider()
        StepperRow(
            label = "连续失败中止",
            value = cfg.maxFailures,
            step = 1,
            range = 1..10,
            suffix = " 次",
            enabled = enabled,
        ) { onChange(cfg.copy(maxFailures = it)) }
    }
}

/* ═══════════════════════════════════════════════════════
   本页组件
   ═══════════════════════════════════════════════════════ */

@Composable
private fun GroupLabel(text: String, accent: String? = null) {
    Row(
        Modifier.padding(top = 14.dp, bottom = 2.dp, start = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (accent != null) {
            Spacer(Modifier.width(7.dp))
            Text(
                accent,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SparkCard(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .bgGlassSurface(24.dp, BgGlassTier.STRUCTURAL)
            .padding(horizontal = 18.dp, vertical = 4.dp),
        content = content,
    )
}

@Composable
private fun RowDivider() {
    Box(
        Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
    )
}

@Composable
private fun ExpandGroup(
    visible: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    val reduced = rememberReducedMotion()
    AnimatedVisibility(
        visible = visible,
        enter = if (reduced) {
            fadeIn(tween(REDUCED_MOTION_MS))
        } else {
            expandVertically(BgMotion.liquidSpring()) + fadeIn(tween(BgMotion.ENTER_MS))
        },
        exit = if (reduced) {
            fadeOut(tween(REDUCED_MOTION_MS))
        } else {
            shrinkVertically(BgMotion.liquidSpring()) + fadeOut(tween(BgMotion.EXIT_MS))
        },
    ) {
        Column(content = content)
    }
}

@Composable
private fun StaggerItem(
    index: Int,
    parentVisible: Boolean,
    content: @Composable () -> Unit,
) {
    val reduced = rememberReducedMotion()
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(parentVisible) {
        if (parentVisible) {
            if (!reduced) delay(index * 45L)
            shown = true
        } else {
            shown = false
        }
    }
    val progress by animateFloatAsState(
        targetValue = if (shown) 1f else 0f,
        animationSpec = if (reduced) tween(REDUCED_MOTION_MS) else tween(260),
        label = "sparkStagger$index",
    )
    Box(
        Modifier
            .fillMaxWidth()
            .graphicsLayer {
                alpha = progress
                translationY = (1f - progress) * 10f
            }
    ) {
        content()
    }
}

@Composable
private fun ToggleRow(
    label: String,
    checked: Boolean,
    enabled: Boolean = true,
    nested: Boolean = false,
    valueText: String? = null,
    onCheckedChange: (Boolean) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .alpha(if (enabled) 1f else 0.5f)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(start = if (nested) 13.dp else 0.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            fontSize = if (nested) 13.5.sp else 14.5.sp,
            fontWeight = FontWeight.Medium,
            color = if (nested) scheme.onSurfaceVariant else scheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        if (valueText != null) {
            Text(valueText, fontSize = 13.sp, color = scheme.onSurfaceVariant)
            Spacer(Modifier.width(12.dp))
        }
        SparkSwitch(checked = checked)
    }
}

/**
 * 开关视觉与 BgSwitch 一致（样机 .switch：50×30 胶囊，开 = 绿，
 * 关 = 中性灰实底深色下也可见）。点击与 Switch 语义由整行
 * toggleable 承担，这里只画不点，避免嵌套 pressable 抢点击。
 */
@Composable
private fun SparkSwitch(checked: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val reduced = rememberReducedMotion()
    val knobSpec: AnimationSpec<Dp> = if (reduced) snap() else BgMotion.liquidSpring()
    val knobStart by animateDpAsState(
        targetValue = if (checked) 23.dp else 3.dp,
        animationSpec = knobSpec,
        label = "sparkKnob",
    )
    val trackColor by animateColorAsState(
        targetValue = if (checked) {
            SparkGreen
        } else {
            scheme.onSurface.copy(alpha = 0.22f)
        },
        animationSpec = tween(BgMotion.SWITCH_TRACK_MS),
        label = "sparkSwitchTrack",
    )
    Box(
        Modifier.size(width = 56.dp, height = 44.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(width = 50.dp, height = 30.dp)
                .clip(CircleShape)
                .background(trackColor)
        ) {
            Box(
                Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = knobStart)
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(Color.White)
                    .border(1.dp, Color.Black.copy(alpha = 0.06f), CircleShape)
            )
        }
    }
}

@Composable
private fun StepperRow(
    label: String,
    value: Int,
    step: Int,
    range: IntRange,
    suffix: String,
    enabled: Boolean = true,
    description: String? = null,
    nested: Boolean = false,
    onChange: (Int) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    var pressBase by remember { mutableIntStateOf(value) }
    fun applySteps(direction: Int, totalSteps: Int) {
        if (totalSteps == 1) pressBase = value
        onChange((pressBase + direction * step * totalSteps).coerceIn(range.first, range.last))
    }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .alpha(if (enabled) 1f else 0.5f)
            .padding(start = if (nested) 13.dp else 0.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                label,
                fontSize = if (nested) 13.5.sp else 14.5.sp,
                fontWeight = FontWeight.Medium,
                color = if (nested) scheme.onSurfaceVariant else scheme.onSurface,
            )
            if (description != null) {
                Spacer(Modifier.height(3.dp))
                Text(
                    description,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    color = scheme.onSurfaceVariant,
                )
            }
        }
        StepperButton("−", "减少$label", enabled) { total -> applySteps(-1, total) }
        Text(
            "$value$suffix",
            fontSize = 13.5.sp,
            color = scheme.onSurface,
            modifier = Modifier.widthIn(min = 62.dp),
            textAlign = TextAlign.Center,
        )
        StepperButton("+", "增加$label", enabled) { total -> applySteps(1, total) }
    }
}

@Composable
private fun StepperButton(
    symbol: String,
    description: String,
    enabled: Boolean,
    onStep: (totalSteps: Int) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val currentOnStep by rememberUpdatedState(onStep)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    var steppedThisPress by remember { mutableStateOf(false) }
    LaunchedEffect(pressed, enabled) {
        if (pressed && enabled) {
            steppedThisPress = true
            currentOnStep(1)
            delay(400L)
            var total = 1
            while (true) {
                total += when {
                    total < 10 -> 1
                    total < 40 -> 2
                    else -> 5
                }
                currentOnStep(total)
                delay(if (total < 10) 110L else 60L)
            }
        } else if (!pressed) {
            delay(60L)
            steppedThisPress = false
        }
    }
    Box(
        Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(
                if (pressed && enabled) {
                    scheme.surfaceVariant
                } else {
                    scheme.surfaceVariant.copy(alpha = 0.55f)
                }
            )
            .semantics {
                contentDescription = description
                if (!enabled) disabled()
            }
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClickLabel = description,
            ) {
                if (!steppedThisPress) currentOnStep(1)
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(symbol, fontSize = 16.sp, color = scheme.onSurfaceVariant)
    }
}
