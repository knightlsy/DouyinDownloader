package com.knightlsy.douyin.ui.screen

import com.knightlsy.douyin.ui.components.AppToast

import android.app.AlarmManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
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
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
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
import com.knightlsy.douyin.data.SparkWakeScheduler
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

private fun sessionTemplateOf(cfg: SparkConfigStore.Config?, id: String): String {
    val raw = cfg?.sessionTemplates.orEmpty()
    if (raw.isBlank()) return ""
    return runCatching { org.json.JSONObject(raw).optString(id, "") }.getOrDefault("")
}

private fun withSessionTemplate(
    cfg: SparkConfigStore.Config, id: String, text: String,
): String {
    val obj = runCatching { org.json.JSONObject(cfg.sessionTemplates) }
        .getOrDefault(org.json.JSONObject())
    if (text.isBlank()) obj.remove(id) else obj.put(id, text)
    return obj.toString()
}

@Composable
private fun RunLogCard(results: List<SparkRepository.RunResult>) {
    val scheme = MaterialTheme.colorScheme
    SparkCard {
        Column(Modifier.padding(vertical = 12.dp)) {
            Text("运行日志", fontSize = 14.5.sp, fontWeight = FontWeight.Medium, color = scheme.onSurface)
            Spacer(Modifier.height(6.dp))
            if (results.isEmpty()) {
                Text("还没有执行记录。", fontSize = 12.5.sp, color = scheme.onSurfaceVariant)
            }
            results.take(5).forEach { r ->
                val time = java.text.SimpleDateFormat("M月d日 HH:mm", java.util.Locale.CHINA)
                    .format(java.util.Date(r.at))
                Text(
                    "$time · 扫描 ${r.scanned} · 命中 ${r.candidates} · 成功 ${r.sent} · 失败 ${r.failed}" +
                        if (r.aborted) " · 已熔断" else "",
                    fontSize = 12.5.sp, color = scheme.onSurface,
                )
                r.detail.forEach { d ->
                    Text(
                        when {
                            d.skip.isNotEmpty() -> "  跳过 ${d.name}：${d.skip}"
                            d.ok == true && d.retry > 0 -> "  补发成功 ${d.name}（第 ${d.retry} 轮）"
                            d.ok == true -> "  已发送 ${d.name}"
                            d.retry > 0 -> "  补发失败 ${d.name}（第 ${d.retry} 轮）：${d.error}"
                            else -> "  失败 ${d.name}：${d.error}"
                        },
                        fontSize = 11.5.sp, lineHeight = 16.sp,
                        color = scheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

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

/**
 * 会话快照文件修改时间（数据新鲜度）。路径与 SparkStore 落盘一致
 * （filesDir/spark/snapshot.json），正式文件缺失时看 .bak，
 * 与 SparkRepository 读快照的回退口径相同。拿不到返回 0。
 */
private fun snapshotUpdatedAt(context: android.content.Context): Long {
    val dir = java.io.File(context.filesDir, "spark")
    val main = java.io.File(dir, "snapshot.json")
    if (main.isFile) return main.lastModified()
    val bak = java.io.File(dir, "snapshot.json.bak")
    return if (bak.isFile) bak.lastModified() else 0L
}

/** 新鲜度文案：今天只给时刻，跨天带日期，免得把昨天的时刻看成今天的。 */
private fun freshnessText(updatedAt: Long, today: String): String? {
    if (updatedAt <= 0L) return null
    val pattern = if (isSameDay(updatedAt, today)) "HH:mm" else "MM-dd HH:mm"
    val time = java.text.SimpleDateFormat(pattern, java.util.Locale.CHINA)
        .format(java.util.Date(updatedAt))
    return "数据更新于 $time"
}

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
    var boardFilter by remember { mutableStateOf<SparkRepository.SparkKind?>(null) }
    var editingSessionId by remember { mutableStateOf<String?>(null) }
    var sessionTemplateDraft by remember { mutableStateOf("") }
    var pickedList by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    val pickedIds: Set<String> = pickedList.toSet()
    var snapshotAt by remember { mutableStateOf(0L) }
    // 「立即续一次」运行态：请求已拉起抖音后禁用按钮防重复点，
    // 读到本轮结果（at >= 发起时刻）或超时后恢复，见下方 LaunchedEffect。
    var renewRunning by remember { mutableStateOf(false) }
    var renewStartedAt by remember { mutableStateOf(0L) }

    fun reloadFromDisk() {
        available = SparkConfigStore.isAvailable()
        if (available) {
            SparkConfigStore.load()?.let { config = it }
        }
        sessions = SparkRepository.loadSessions(context)
        // 勾选名单跨重建保留，但已不在会话列表里的 id 要剔掉，
        // 否则按钮计数与实际能续的人对不上
        if (sessions.isNotEmpty() && pickedList.isNotEmpty()) {
            val ids = sessions.map { it.id }.toSet()
            pickedList = pickedList.filter { it in ids }
        }
        results = SparkRepository.loadResults(context, 10)
        today = currentDay()
        snapshotAt = snapshotUpdatedAt(context)
        // 本轮结果已落盘 = 跑完了，按钮恢复可用
        if (renewRunning &&
            results.firstOrNull()?.let { it.at >= renewStartedAt } == true
        ) {
            renewRunning = false
        }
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

    // 运行态超时兜底：hook 没写回结果（抖音被杀/请求过期）时按钮不能永久禁用。
    // 90 秒足够一轮续完；期间切回本页读到结果会提前恢复（reloadFromDisk）。
    LaunchedEffect(renewRunning, renewStartedAt) {
        if (renewRunning) {
            delay(90_000L)
            renewRunning = false
        }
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
            AppToast.show("保存失败，已恢复原来的设置")
        }
        return false
    }

    /* 消息模板草稿上提到页面层。
     *
     * 以前草稿只存在 RulesCard 里、失焦才保存：改完模板直接点「立即续一次」
     * （点按钮不一定让输入框失焦），hook 用的还是旧模板。现在三条保存路径：
     * 编辑后防抖 800ms 自动落盘、失焦保存、运行前强制保存 ——
     * 任何一条路径都不会让草稿只活在内存里。
     */
    var templateDraft by remember { mutableStateOf(TextFieldValue("")) }
    var templateError by remember { mutableStateOf<String?>(null) }
    // 草稿上次与已保存模板对齐的值；用来区分「外部改了模板」和「用户正在编辑」
    var templateSyncedWith by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(config?.template) {
        val saved = config?.template ?: return@LaunchedEffect
        // 草稿已等于保存值（刚防抖落盘）时绝不重置草稿，否则光标跳到末尾打断输入
        if (templateDraft.text != saved &&
            (templateDraft.text == templateSyncedWith ||
                (templateSyncedWith == null && templateDraft.text.isEmpty()))
        ) {
            templateDraft = TextFieldValue(saved, TextRange(saved.length))
        }
        templateSyncedWith = saved
    }

    /** 把模板草稿落盘。空白恢复旧值并报错；保存失败返回 false，调用方不得继续发送。 */
    fun flushTemplate(text: String = templateDraft.text): Boolean {
        val current = config ?: return true
        if (text.isBlank()) {
            templateDraft = TextFieldValue(current.template, TextRange(current.template.length))
            templateError = "模板不能为空，已恢复"
            return false
        }
        if (text == current.template) return true
        val ok = persist(current.copy(template = text))
        if (ok) templateSyncedWith = text
        return ok
    }
    // 编辑即时保存（防抖）：打字停顿 800ms 就落盘，进程被杀也不丢草稿；
    // 空白不保存也不恢复，用户可能正清空重写
    LaunchedEffect(templateDraft.text) {
        if (templateDraft.text.isBlank()) return@LaunchedEffect
        delay(800L)
        flushTemplate()
    }
    // 离开页面前把未落盘的草稿补上
    val flushOnDispose by rememberUpdatedState { flushTemplate() }
    DisposableEffect(Unit) {
        onDispose { flushOnDispose() }
    }

    val cfg = config
    val pending = sessions.count { it.needsRenew }
    val doneToday = sessions.count { it.kind == SparkRepository.SparkKind.LIT }
    // 快照不是今天的时，「已燃」不能说成「今日已续」
    val snapshotIsToday = isSameDay(snapshotAt, today)
    val longestDays = sessions.maxOfOrNull { it.days } ?: 0
    val lastRun = results.firstOrNull()
    val orderedSessions = sessions.sortedWith(
        compareByDescending<SparkRepository.Session> { it.needsRenew }
            .thenByDescending { it.lastMessageAt }
    )
    val boardSessions = if (cfg?.boardEnabled == true && boardFilter != null) {
        orderedSessions.filter { it.kind == boardFilter }
    } else {
        orderedSessions
    }
    val visibleSessions =
        if (showAllSessions) boardSessions else boardSessions.take(30)
    val renewIds = cfg?.forcedRenew.orEmpty().splitIds()
    val skipIds = cfg?.forcedSkip.orEmpty().splitIds()

    fun runRenew(selectedOnly: Boolean) {
        if (renewRunning) return
        // 运行前强制保存模板草稿：点按钮不一定让输入框失焦，
        // 不先落盘 hook 就会用旧模板发。保存失败就停下，不静默用旧模板
        if (!flushTemplate()) {
            statusMessage = "模板没保存成功，先处理模板（见下方规则），再续。"
            return
        }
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
            AppToast.show("模块未连接，请求没写进去")
        } else {
            if (selectedOnly) pickedList = emptyList()
            // 起始时刻在拉起前记：结果 at 可能早于拉起后取的时刻，
            // 那样运行态要等 90 秒超时才恢复
            renewStartedAt = System.currentTimeMillis()
            val launched = launchDouyin(context)
            if (launched) {
                renewRunning = true
            }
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
            bottom = 112.dp,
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
                        OverviewStat(
                            if (snapshotIsToday) "今日已续" else "已燃",
                            doneToday.toString(),
                            scheme.onSurface,
                        )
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
                            if (ranToday) "今天已执行" else "今天尚未执行",
                            fontSize = 12.sp,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    // 上轮结果 + 数据新鲜度：概览数字是快照口径，
                    // 不标时间用户分不清是刚续完还是昨天的旧数据
                    val freshness = freshnessText(snapshotAt, today)
                    if (lastRun != null || freshness != null) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = listOfNotNull(
                                lastRun?.let {
                                    "上次续：发送 ${it.sent} · 失败 ${it.failed}"
                                },
                                freshness,
                            ).joinToString(" · "),
                            fontSize = 12.sp,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    val runEnabled = available && cfg?.enabled == true
                    PrimaryAction(
                        text = if (renewRunning) "正在续火花…" else "立即续一次",
                        enabled = runEnabled && !renewRunning,
                        onClick = { runRenew(selectedOnly = false) },
                    )
                    Spacer(Modifier.height(10.dp))
                    // 总开关关时一切不发，手选也一样（hook 执行层同样把关）
                    BgGhostButton(
                        text = "续选中的 ${pickedIds.size} 个",
                        onClick = { runRenew(selectedOnly = true) },
                        enabled = runEnabled && !renewRunning && pickedIds.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (renewRunning) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "正在抖音里续，完成后切回本页会自动更新。",
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            color = scheme.onSurfaceVariant,
                        )
                    } else if (!runEnabled) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            when {
                                !available -> "模块未连接，先连接再续。"
                                pickedIds.isNotEmpty() ->
                                    "续火花未开启。打开下方总开关后，才能续选中的会话。"
                                else -> "续火花未开启。打开下方总开关，再续或勾选要续的会话。"
                            },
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
                            AppToast.show("模块未连接，刷新请求没写进去")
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
            if (sessions.isNotEmpty()) {
                Text(
                    text = "勾选只续本次；右侧「规则 / 必续 / 不续」是长期设置。",
                    fontSize = 11.5.sp,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp, bottom = 2.dp),
                )
            }
            if (cfg?.boardEnabled == true && sessions.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(vertical = 6.dp),
                ) {
                    BoardChip("全部 ${sessions.size}", boardFilter == null) { boardFilter = null }
                    SparkRepository.SparkKind.entries.forEach { kind ->
                        val n = sessions.count { it.kind == kind }
                        if (n > 0) {
                            BoardChip("${kind.label} $n", boardFilter == kind) {
                                boardFilter = if (boardFilter == kind) null else kind
                            }
                        }
                    }
                }
            }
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
                    // 会话增删/排序变化平滑过渡（与主页、历史页同一套 spring）
                    .animateItem(placementSpec = BgMotion.liquidSpring())
                    .fillMaxWidth()
                    .bgGlassSurface(20.dp, BgGlassTier.STRUCTURAL)
                    .padding(horizontal = 14.dp, vertical = 2.dp)
            ) {
                SessionRow(
                    session = s,
                    snapshotIsToday = snapshotIsToday,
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
                    showTemplateButton = cfg?.perSessionEnabled == true,
                    hasTemplate = sessionTemplateOf(cfg, s.id).isNotBlank(),
                    onEditTemplate = {
                        editingSessionId = s.id
                        sessionTemplateDraft = sessionTemplateOf(cfg, s.id)
                    },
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
                                AppToast.show(when (label) {
                                        "必续" -> "已设为必续：${s.name}"
                                        "不续" -> "已设为不续：${s.name}（手动勾选仍可续）"
                                        else -> "已恢复按规则：${s.name}"
                                    })
                            }
                        }
                    },
                )
            }
        }
        if (boardSessions.size > 30) {
            item {
                BgGhostButton(
                    text = if (showAllSessions) {
                        "收起，只看前 30 个"
                    } else {
                        "显示全部 ${boardSessions.size} 个"
                    },
                    onClick = { showAllSessions = !showAllSessions },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        // ── 每会话文案编辑（独立开关开启时） ──
        val editingId = editingSessionId
        if (cfg?.perSessionEnabled == true && editingId != null) {
            val target = sessions.firstOrNull { it.id == editingId }
            if (target != null) {
                item {
                    SparkCard {
                        Column(Modifier.padding(vertical = 12.dp)) {
                            Text(
                                "给「${target.name}」的文案（留空用统一模板）",
                                fontSize = 13.5.sp, fontWeight = FontWeight.Medium,
                                color = scheme.onSurface,
                            )
                            Spacer(Modifier.height(8.dp))
                            BasicTextField(
                                value = sessionTemplateDraft,
                                onValueChange = { sessionTemplateDraft = it },
                                textStyle = TextStyle(fontSize = 14.sp, color = scheme.onSurface),
                                modifier = Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(scheme.surfaceVariant.copy(alpha = 0.55f))
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                            )
                            Spacer(Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                BgGhostButton(
                                    text = "保存文案",
                                    onClick = {
                                        cfg?.let {
                                            persist(it.copy(sessionTemplates =
                                                withSessionTemplate(it, editingId, sessionTemplateDraft)))
                                        }
                                        editingSessionId = null
                                        AppToast.show("已保存「${target.name}」的文案")
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                                BgGhostButton(
                                    text = "取消",
                                    onClick = { editingSessionId = null },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }
        }

        // ── 规则 ──
        item {
            Column {
            GroupLabel("规则")
            if (cfg != null && !cfg.rulesEnabled) {
                SparkCard {
                    Text(
                        "规则分级未开启：按原有方式续（待发与待重燃都续、群聊不续）。" +
                            "在下方「附加功能」打开「规则分级」后可细调门槛、时段与间隔。",
                        fontSize = 13.sp, lineHeight = 18.sp,
                        color = scheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 14.dp),
                    )
                }
            } else if (cfg != null) {
                RulesCard(
                    cfg = cfg,
                    enabled = available,
                    templateDraft = templateDraft,
                    templateError = templateError,
                    onTemplateChange = {
                        templateDraft = it
                        templateError = null
                    },
                    onTemplateFocusLost = { flushTemplate() },
                    onInsertPlaceholder = { placeholder ->
                        // 插入光标处（有选区则替换选区），光标落到占位符之后，
                        // 并立即落盘，不等防抖
                        val selection = templateDraft.selection
                        val newText = templateDraft.text.replaceRange(
                            selection.start, selection.end, placeholder,
                        )
                        templateDraft = TextFieldValue(
                            newText,
                            TextRange(selection.start + placeholder.length),
                        )
                        templateError = null
                        flushTemplate(newText)
                    },
                ) { persist(it) }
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

        // ── 附加功能（每项独立开关，默认关，关掉不采集不调度） ──
        item {
            Column {
                GroupLabel("附加功能")
                SparkCard {
                    Column(Modifier.padding(vertical = 4.dp)) {
                        ToggleRow(
                            label = "火花状态看板",
                            description = "会话上方按已燃/待发/重燃等状态筛选计数。关掉不筛选，列表照常。",
                            checked = cfg?.boardEnabled == true,
                            enabled = cfg != null && available,
                        ) { want ->
                            cfg?.let { persist(it.copy(boardEnabled = want)) }
                            if (!want) boardFilter = null
                        }
                        RowDivider()
                        ToggleRow(
                            label = "唤醒权限自检",
                            description = "检测精确闹钟、电池与自启动状态。关掉不检测。",
                            checked = cfg?.wakeCheckEnabled == true,
                            enabled = cfg != null && available,
                        ) { want -> cfg?.let { persist(it.copy(wakeCheckEnabled = want)) } }
                        RowDivider()
                        ToggleRow(
                            label = "每会话文案",
                            description = "给单个会话单独写文案，留空用统一模板。开启后会话行出现「文案」按钮。",
                            checked = cfg?.perSessionEnabled == true,
                            enabled = cfg != null && available,
                        ) { want ->
                            cfg?.let { persist(it.copy(perSessionEnabled = want)) }
                            if (!want) editingSessionId = null
                        }
                        RowDivider()
                        ToggleRow(
                            label = "规则分级",
                            description = "待发/待重燃分开、天数门槛、时段、间隔、失败上限。关掉按原有方式续。",
                            checked = cfg?.rulesEnabled == true,
                            enabled = cfg != null && available,
                        ) { want -> cfg?.let { persist(it.copy(rulesEnabled = want)) } }
                        RowDivider()
                        ToggleRow(
                            label = "补发重试",
                            description = "发送失败的会话间隔一段时间后自动重试。",
                            checked = cfg?.retryEnabled == true,
                            enabled = cfg != null && available,
                        ) { want -> cfg?.let { persist(it.copy(retryEnabled = want)) } }
                        if (cfg?.retryEnabled == true) {
                            StepperRow(
                                label = "重试轮数", value = cfg.retryRounds, step = 1,
                                range = 1..5, suffix = "轮", enabled = available, nested = true,
                            ) { v -> persist(cfg.copy(retryRounds = v)) }
                            StepperRow(
                                label = "重试间隔", value = cfg.retryGapMin, step = 5,
                                range = 1..120, suffix = "分钟", enabled = available, nested = true,
                            ) { v -> persist(cfg.copy(retryGapMin = v)) }
                        }
                        RowDivider()
                        ToggleRow(
                            label = "运行日志",
                            description = "显示每轮发了谁、跳过谁、失败原因。",
                            checked = cfg?.runLogEnabled == true,
                            enabled = cfg != null && available,
                        ) { want -> cfg?.let { persist(it.copy(runLogEnabled = want)) } }
                        RowDivider()
                        ToggleRow(
                            label = "定时唤醒",
                            description = "每天到点拉起抖音自动续。受厂商后台限制，可靠性未真机验。",
                            checked = cfg?.timedWakeEnabled == true,
                            enabled = cfg != null && available,
                        ) { want ->
                            cfg?.let {
                                if (persist(it.copy(timedWakeEnabled = want))) {
                                    SparkWakeScheduler.apply(context, want, it.wakeMinute)
                                }
                            }
                        }
                        if (cfg?.timedWakeEnabled == true) {
                            StepperRow(
                                label = "唤醒时刻（时）", value = cfg.wakeMinute / 60, step = 1,
                                range = 0..23, suffix = "时", enabled = available, nested = true,
                            ) { v ->
                                val m = v * 60 + cfg.wakeMinute % 60
                                if (persist(cfg.copy(wakeMinute = m))) {
                                    SparkWakeScheduler.apply(context, true, m)
                                }
                            }
                            StepperRow(
                                label = "唤醒时刻（分）", value = cfg.wakeMinute % 60, step = 5,
                                range = 0..55, suffix = "分", enabled = available, nested = true,
                            ) { v ->
                                val m = cfg.wakeMinute / 60 * 60 + v
                                if (persist(cfg.copy(wakeMinute = m))) {
                                    SparkWakeScheduler.apply(context, true, m)
                                }
                            }
                        }
                    }
                }
                if (cfg?.wakeCheckEnabled == true) {
                    Spacer(Modifier.height(10.dp))
                    WakeCheckCard()
                }
                if (cfg?.runLogEnabled == true) {
                    Spacer(Modifier.height(10.dp))
                    RunLogCard(results)
                }
            }
        }
    }
}

@Composable
private fun BoardChip(text: String, selected: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(if (selected) scheme.primary else scheme.surfaceVariant.copy(alpha = 0.6f))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 7.dp)
    ) {
        Text(
            text,
            fontSize = 12.sp,
            color = if (selected) scheme.onPrimary else scheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun WakeCheckCard() {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    var refresh by remember { mutableIntStateOf(0) }
    val lifecycleOwner = remember(context) {
        generateSequence(context) { (it as? android.content.ContextWrapper)?.baseContext }
            .filterIsInstance<LifecycleOwner>().firstOrNull()
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh++
        }
        lifecycleOwner?.lifecycle?.addObserver(observer)
        onDispose { lifecycleOwner?.lifecycle?.removeObserver(observer) }
    }
    val exactAlarm = remember(refresh) {
        if (Build.VERSION.SDK_INT < 31) true
        else runCatching {
            context.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true
        }.getOrDefault(false)
    }
    val batteryFree = remember(refresh) {
        runCatching {
            context.getSystemService(PowerManager::class.java)
                ?.isIgnoringBatteryOptimizations(context.packageName) == true
        }.getOrDefault(false)
    }
    fun open(intent: Intent) {
        runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { AppToast.show("打不开这个设置页，手动去系统设置里找") }
    }
    fun appDetails(pkg: String) = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")
    )
    SparkCard {
        Column(Modifier.padding(vertical = 8.dp)) {
            WakeRow("精确闹钟", if (exactAlarm) "已允许" else "未允许", exactAlarm) {
                if (Build.VERSION.SDK_INT >= 31) {
                    open(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                        Uri.parse("package:" + context.packageName)))
                }
            }
            RowDivider()
            WakeRow("电池不限制", if (batteryFree) "已放行" else "未放行", batteryFree) {
                open(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + context.packageName)))
            }
            RowDivider()
            // 厂商自启动没有统一检测接口，状态只能标未知，点进去自己确认
            WakeRow("本应用自启动", "未知，点此确认", null) { open(appDetails(context.packageName)) }
            RowDivider()
            WakeRow("抖音自启动", "未知，点此确认", null) {
                open(appDetails("com.ss.android.ugc.aweme"))
            }
            Spacer(Modifier.height(10.dp))
            BgGhostButton(
                text = "测试唤醒（拉起抖音）",
                onClick = {
                    val ok = launchDouyin(context)
                    AppToast.show(if (ok) "已拉起抖音，唤醒通" else "没能拉起抖音，检查抖音是否安装/被冻结")
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "自启动状态系统不提供检测接口，只能跳设置页人工确认；其余两项为真实检测。",
                fontSize = 11.5.sp, lineHeight = 16.sp, color = scheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun WakeRow(label: String, value: String, ok: Boolean?, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clickable { onClick() }
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(7.dp).clip(CircleShape).background(
                when (ok) { true -> SparkGreen; false -> scheme.error; null -> scheme.outlineVariant }
            )
        )
        Spacer(Modifier.width(9.dp))
        Text(label, fontSize = 14.sp, color = scheme.onSurface, modifier = Modifier.weight(1f))
        Text(value, fontSize = 12.5.sp, color = scheme.onSurfaceVariant)
        Spacer(Modifier.width(4.dp))
        Text("›", fontSize = 15.sp, color = scheme.onSurfaceVariant)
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
    snapshotIsToday: Boolean,
    checked: Boolean,
    onCheck: (Boolean) -> Unit,
    forceState: ForceState,
    onCycle: (() -> Unit)?,
    showTemplateButton: Boolean = false,
    hasTemplate: Boolean = false,
    onEditTemplate: () -> Unit = {},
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
                        // 状态以抖音原话为准：有 stateText 就原样显示
                        // （如重燃倒计时），没有才用本地标签
                        append(
                            when {
                                session.stateText.isNotBlank() -> session.stateText
                                lit && snapshotIsToday -> "今日已续"
                                lit -> "已燃"
                                else -> session.kind.label
                            }
                        )
                        if (session.stateText.isBlank() && session.days > 0) {
                            append(" · ${session.days} 天")
                        }
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontSize = 11.5.sp,
                    color = scheme.onSurfaceVariant,
                )
            }
        }
        if (showTemplateButton) {
            Spacer(Modifier.width(6.dp))
            Box(
                Modifier
                    .heightIn(min = 44.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .background(
                        if (hasTemplate) scheme.primary.copy(alpha = 0.16f)
                        else scheme.surfaceVariant.copy(alpha = 0.55f)
                    )
                    .pressable(onClick = onEditTemplate, pressedScale = 0.94f)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (hasTemplate) "文案✓" else "文案",
                    fontSize = 12.sp,
                    color = if (hasTemplate) scheme.primary else scheme.onSurfaceVariant,
                    maxLines = 1,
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
    templateDraft: TextFieldValue,
    templateError: String?,
    onTemplateChange: (TextFieldValue) -> Unit,
    onTemplateFocusLost: () -> Unit,
    onInsertPlaceholder: (String) -> Unit,
    onChange: (SparkConfigStore.Config) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    SparkCard {
        // 总开关：关时自动与手动都不发（手选也一样），标签如实写明
        ToggleRow(
            label = "续火花",
            checked = cfg.enabled,
            enabled = enabled,
            description = "总开关。关时自动与手动都不发",
        ) {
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
                    ToggleRow(
                        label = "群聊不续",
                        checked = cfg.skipGroups,
                        enabled = enabled,
                        nested = true,
                        // 手选/必续是逐个明确指定，不受此限，文案如实标注
                        description = "自动与按规则续时不续群聊；手动勾选与必续仍会发",
                    ) {
                        onChange(cfg.copy(skipGroups = it))
                    }
                }
            }
        }
        RowDivider()
        ToggleRow(
            label = "续「待发」",
            checked = cfg.renewState2,
            enabled = enabled,
            description = "今天还没聊、等互动的火花也续",
        ) {
            onChange(cfg.copy(renewState2 = it))
        }
        RowDivider()
        ToggleRow(
            label = "续「待重燃」",
            checked = cfg.renewState3,
            enabled = enabled,
            description = "火花已断、还在重燃倒计时内的也续",
        ) {
            onChange(cfg.copy(renewState3 = it))
        }
        RowDivider()

        // 消息模板 + 占位符 chips（点按插入光标处；编辑防抖落盘，见页面层）
        Column(Modifier.padding(vertical = 14.dp)) {
            Text(
                "消息模板",
                fontSize = 14.5.sp,
                fontWeight = FontWeight.Medium,
                color = scheme.onSurface,
            )
            Spacer(Modifier.height(10.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(scheme.surfaceVariant.copy(alpha = 0.55f))
                    .padding(horizontal = 12.dp, vertical = 11.dp)
            ) {
                if (templateDraft.text.isEmpty()) {
                    Text(
                        "续火花啦",
                        fontSize = 13.5.sp,
                        color = scheme.onSurfaceVariant,
                    )
                }
                BasicTextField(
                    value = templateDraft,
                    onValueChange = onTemplateChange,
                    enabled = enabled,
                    singleLine = true,
                    textStyle = TextStyle(fontSize = 13.5.sp, color = scheme.onSurface),
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { state ->
                            if (!state.isFocused) onTemplateFocusLost()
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
                                    onClick = { onInsertPlaceholder(placeholder) },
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
            Spacer(Modifier.height(6.dp))
            Text(
                text = "{nickname} 对方昵称 · {days} 火花天数 · {date} 日期 · " +
                    "{time} 时间 · {state} 火花状态",
                fontSize = 11.sp,
                lineHeight = 16.sp,
                color = scheme.onSurfaceVariant,
            )
            Box(Modifier.animateContentSize()) {
                if (templateError != null) {
                    Column {
                        Spacer(Modifier.height(6.dp))
                        Text(templateError, fontSize = 12.sp, color = scheme.error)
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
                    suffix = ":%02d".format(cfg.windowStartMin % 60),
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
                    suffix = ":%02d".format(cfg.windowEndMin % 60),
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
        RowDivider()
        // 发送超时此前只有持久化没有控件，用户改不了也看不见，现补上
        StepperRow(
            label = "发送超时",
            description = "等一条发送结果的最长秒数，超时按失败计",
            value = cfg.sendTimeoutSec,
            step = 1,
            range = 3..120,
            suffix = " 秒",
            enabled = enabled,
        ) { onChange(cfg.copy(sendTimeoutSec = it)) }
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
    description: String? = null,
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
        val next = (pressBase + direction * step * totalSteps)
            .coerceIn(range.first, range.last)
        // 已到界还长按：不重复保存同一值
        if (next != value) onChange(next)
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
