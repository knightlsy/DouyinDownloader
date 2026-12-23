package com.knightlsy.douyin.ui.screen

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.knightlsy.douyin.data.LogStore
import com.knightlsy.douyin.data.SparkConfigStore
import com.knightlsy.douyin.data.SparkRepository
import com.knightlsy.douyin.ui.components.BgCheckBox
import com.knightlsy.douyin.ui.components.BgGhostButton
import com.knightlsy.douyin.ui.components.BgGlassCard
import com.knightlsy.douyin.ui.components.BgMonoLabel
import com.knightlsy.douyin.ui.components.BgPrimaryButton
import com.knightlsy.douyin.ui.components.BgSectionLabel
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.theme.BgRadius
import com.knightlsy.douyin.ui.theme.BgSpace
import com.knightlsy.douyin.ui.theme.LocalBgColors
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.delay

/**
 * 续火花页：状态看板 + 规则设置。
 *
 * ## 为什么把「真实状态」和「规则」严格分开
 *
 * 列表上的徽章**永远是抖音自己怎么说**（已燃 / 待发 / 3 天后消失 / 重燃中 / 无火花），
 * 规则只决定「谁被自动续」。这两件事混在一起，用户就没法信任倒计时 ——
 * 而倒计时恰恰是他做决策的唯一依据。
 *
 * ## 数据从哪来
 *
 * 全部来自 hook 在抖音进程里读到的快照（[SparkRepository]）。本页不自己拉数据，
 * 因为 App 进程根本拿不到会话列表 —— 那些数据只存在于抖音进程里。
 * 用户点「刷新」时，实际上是把抖音拉起来让它重新读一遍。
 */

/**
 * 把抖音拉到前台。
 *
 * hook 只在 Activity.onResume 里检查请求标记，所以光写标记不够，得真的把抖音
 * 叫起来一次 —— 否则用户点完按钮什么都没发生，还以为功能坏了。
 */
private fun launchDouyin(context: android.content.Context): Boolean = runCatching {
    context.packageManager
        .getLaunchIntentForPackage(DOUYIN_PACKAGE)
        ?.let { intent ->
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } ?: false
}.getOrDefault(false)

/** 抖音包名。拉起前台、判断是否安装都用它。 */
private const val DOUYIN_PACKAGE = "com.ss.android.ugc.aweme"

/** 某个会话的手动指定状态。 */
private enum class ForceState { AUTO, RENEW, SKIP }

/** 把配置里存的逗号分隔 ID 串解析成集合。用户可能用中英文逗号或空格分隔。 */
private fun String.splitIds(): Set<String> =
    split(",", "，", " ", "\n").map { it.trim() }.filter { it.isNotEmpty() }.toSet()

/** 某个毫秒时间戳是不是落在给定的「yyyy-MM-dd」那一天。 */
private fun isSameDay(epochMs: Long, day: String): Boolean {
    if (epochMs <= 0L) return false
    return java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA)
        .format(java.util.Date(epochMs)) == day
}

/**
 * 循环切换某会话的手动状态，返回新的配置。
 *
 * 两个名单互斥：加到「必续」就得从「不续」里摘掉，否则 hook 侧按
 * 「固定不发优先」的规则会永远跳过它，用户看到的是「点了没反应」。
 */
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


/** 今天的「yyyy-MM-dd」，和执行流水的日期口径一致。 */
private fun currentDay(): String =
    java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA)
        .format(java.util.Date())

@Composable
fun SparkScreen() {
    val c = LocalBgColors.current
    val context = LocalContext.current

    var config by remember { mutableStateOf(SparkConfigStore.load()) }
    // available 必须是可变状态：去 LSPosed 启用完切回来要能重判，
    // 一次性求值的话页面永远停在「未连接」。
    var available by remember { mutableStateOf(SparkConfigStore.isAvailable()) }
    var sessions by remember { mutableStateOf<List<SparkRepository.Session>>(emptyList()) }
    var results by remember { mutableStateOf<List<SparkRepository.RunResult>>(emptyList()) }
    var today by remember { mutableStateOf(currentDay()) }
    /** 常驻状态条文案：需要记住的操作指令放这里，不用几秒就消失的 Toast。 */
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var showAllSessions by remember { mutableStateOf(false) }

    /* 本次勾选的会话。只存在内存里 —— 这是「这一次要续谁」的临时选择，
     * 不是持久配置。重新进页面就该重新挑，不该记住上次勾了谁。
     */
    // 勾选状态切页不丢（条目 28）：rememberSaveable 存 List，Set 本身不可保存
    var pickedList by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    val pickedIds: Set<String> = pickedList.toSet()

    /*
     * 只重读本机数据（快照 / 流水 / 配置 / 可用性），不通知抖音、不跳应用。
     * hook 在抖音进程里更新过快照后，切回本页靠这个拿到新结果。
     */
    fun reloadFromDisk() {
        available = SparkConfigStore.isAvailable()
        // 连不上时保留上一次读到的配置做置灰预览，不把规则卡整个抽掉；
        // 从没读到过（config == null）时保持 null，界面显示连接说明。
        if (available) {
            SparkConfigStore.load()?.let { config = it }
        }
        sessions = SparkRepository.loadSessions(context)
        results = SparkRepository.loadResults(context, 5)
        today = currentDay()
    }

    androidx.compose.runtime.LaunchedEffect(Unit) { reloadFromDisk() }

    /*
     * 回到前台就重读：按提示去抖音等它发完、或去 LSPosed 启用完，
     * 切回来看到的应该是新状态，而不是进入页面那一刻的旧快照。
     *
     * 不用 LocalLifecycleOwner：项目 lifecycle 是 2.6.2，
     * androidx.lifecycle.compose.LocalLifecycleOwner 要 2.8+ 才有
     * （MainScreen 里有同样的注释）。从 Context 链上找 Activity 的
     * LifecycleOwner，ON_RESUME 正是「从抖音/LSPosed 切回来」的时机。
     */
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

    /*
     * 保存失败必须回滚 + 提示：以前 persist() 丢弃 save() 返回值，
     * 服务断开时开关拨了、界面是新值，抖音里还是旧规则。
     * 文案模板逐字输入也会走到这里，失败 Toast 做节流，避免连环弹。
     */
    var lastPersistFailToastAt by remember { mutableStateOf(0L) }
    fun persist(next: SparkConfigStore.Config): Boolean {
        val previous = config
        config = next
        if (SparkConfigStore.save(next)) return true
        config = previous
        statusMessage = "保存失败，已恢复原来的设置。先确认抖音增强已连接，再重试。"
        val now = System.currentTimeMillis()
        if (now - lastPersistFailToastAt > 3000L) {
            lastPersistFailToastAt = now
            Toast.makeText(context, "保存失败，已恢复原来的设置", Toast.LENGTH_SHORT).show()
        }
        return false
    }
    val cfg = config
    val pending = sessions.count { it.needsRenew }
    val lastRun = results.firstOrNull()
    // 需要续的排前面，其余按最近消息时间倒序
    val orderedSessions = sessions.sortedWith(
        compareByDescending<SparkRepository.Session> { it.needsRenew }
            .thenByDescending { it.lastMessageAt }
    )
    val visibleSessions =
        if (showAllSessions) orderedSessions else orderedSessions.take(30)
    val renewIds = cfg?.forcedRenew.orEmpty().splitIds()
    val skipIds = cfg?.forcedSkip.orEmpty().splitIds()

    // LazyColumn（条目 28）：会话几百个时只 compose 可见行，
    // 以前整页 Column 全量 compose，展开全部就卡。
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = BgSpace.gutter,
            end = BgSpace.gutter,
            top = 18.dp,
            bottom = 24.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!available) {
            item { NotConnectedCard() }
        }

        // ── 总览 ──
        item {
        BgGlassCard {
            BgSectionLabel("续火花")
            Spacer(Modifier.height(6.dp))
            // 总开关带文字标签整行可点；读不到配置时也保留这一行（置灰），
            // 不让它凭空消失、用户不知道自动续在哪开。
            ToggleRow(
                label = "续火花总开关",
                checked = cfg?.enabled == true,
                enabled = available && cfg != null,
            ) { want ->
                if (cfg != null) persist(cfg.copy(enabled = want))
            }
            // 两个开关的层级说清（条目 28）：总开关管「能不能续」，
            // 规则卡里的「打开抖音时自动续」管「要不要自动触发」。
            Text(
                text = when {
                    cfg?.enabled != true ->
                        "总开关关着：不会自动续；手动勾选的人仍可续。"
                    cfg.autoRun ->
                        "已开启：打开抖音时会自动续（每天一次）。"
                    else ->
                        "总开关已开，但「打开抖音时自动续」没开（在下方规则里），" +
                            "不会自动触发；可手动按规则续全部。"
                },
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = c.ink3,
            )

            Spacer(Modifier.height(12.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                StatCell("会话", sessions.size.toString(), c.ink)
                StatCell("待续", pending.toString(), if (pending > 0) c.accent else c.ink2)
                StatCell(
                    "上次发出",
                    lastRun?.sent?.toString() ?: "—",
                    if ((lastRun?.failed ?: 0) > 0) c.accent else c.success,
                )
            }

            if (lastRun != null && lastRun.aborted) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "上轮因连续失败已中止 · 检查抖音是否能正常发消息",
                    fontSize = 12.sp,
                    color = c.accent,
                )
            }

            // 「今天跑过没有」只能从执行流水判断：hook 侧远程偏好只读，
            // 它写不回 last_run_day，App 读那个键永远是空。
            val ranToday = results.any { isSameDay(it.at, today) }
            Spacer(Modifier.height(10.dp))
            Text(
                text = if (ranToday) "今天：已自动执行过" else "今天：尚未执行",
                fontSize = 12.sp,
                color = if (ranToday) c.ink3 else c.ink2,
            )

            Spacer(Modifier.height(14.dp))

            val mainEnabled = available && (pickedIds.isNotEmpty() || cfg?.enabled == true)
            BgPrimaryButton(
                // 勾了人就只发这些人；没勾才回落到规则
                text = if (pickedIds.isEmpty()) "按规则续全部"
                else "续选中的 ${pickedIds.size} 个",
                onClick = {
                    /* 两条路：
                     *   勾了人 → 只续勾选的（一次性名单，发完即清）
                     *   没勾   → 按规则续全部（回到原来的自动逻辑）
                     *
                     * 勾选路径优先，因为「挑了人」是更明确的意图。
                     */
                    val picked = pickedIds
                    LogStore.i(
                        "spark",
                        if (picked.isEmpty()) "点击「按规则续全部」"
                        else "点击「续选中的 ${picked.size} 个」",
                    )
                    val accepted = if (picked.isNotEmpty()) {
                        SparkConfigStore.requestRenewSelected(picked)
                    } else {
                        SparkConfigStore.forceRun()
                    }
                    if (!accepted) {
                        statusMessage = "请求没写进去：抖音增强未连接。先按上方说明连接，再重试。"
                        Toast.makeText(
                            context,
                            "抖音增强未连接，请求没写进去",
                            Toast.LENGTH_SHORT,
                        ).show()
                    } else {
                        if (picked.isNotEmpty()) {
                            // 发完就清空：名单是一次性的，不清会一直挂着
                            pickedList = emptyList()
                        }
                        val launched = launchDouyin(context)
                        // 「请求写进去了但抖音没拉起来」是静默失败的高发点，必须留痕
                        LogStore.i(
                            "spark",
                            if (launched) "已拉起抖音，hook 会在 onResume 里读到请求"
                            else "没能拉起抖音（getLaunchIntentForPackage 返回 null），请求会滞留到 5 分钟有效期结束",
                        )
                        // 长指令改常驻状态条：Toast 在跳抖音的瞬间弹出，
                        // 几秒就消失，用户切回来根本看不到「接下来干嘛」。
                        statusMessage = when {
                            !launched ->
                                "请求已写好，但没找到抖音。请手动打开一次抖音，它会开始续；" +
                                    "完成后切回本页会自动更新结果。"
                            picked.isNotEmpty() ->
                                "已拉起抖音，正在续你选的 ${picked.size} 个。" +
                                    "等几秒切回本页会自动更新结果；没更新就点「只刷新本页」。"
                            else ->
                                "已拉起抖音，正在按规则续火花。" +
                                    "等几秒切回本页会自动更新结果；没更新就点「只刷新本页」。"
                        }
                    }
                    reloadFromDisk()
                },
                // 勾了人就不看总开关 —— 那是一次性动作，不该被「自动续」的开关拦住
                enabled = mainEnabled,
                modifier = Modifier.fillMaxWidth(),
            )
            if (!mainEnabled) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = if (!available) {
                        "按钮不可用：抖音增强未连接，先按上方说明连接。"
                    } else {
                        "按钮不可用：自动续火花没开。打开上方开关，" +
                            "或先在下面勾选要续的人。"
                    },
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    color = c.ink3,
                )
            }

            Spacer(Modifier.height(10.dp))
            /*
             * 刷新拆成两个动作：
             * 「只刷新本页」只重读本机快照，不跳应用 —— 看结果用这个；
             * 「让抖音重新读取」才通知抖音进程重读会话并把抖音拉起来。
             * 以前只有一个「刷新状态」且必然跳抖音，看结果要来回跑两三趟。
             */
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                BgGhostButton(
                    text = "只刷新本页",
                    onClick = {
                        reloadFromDisk()
                        statusMessage = "已重新读取本机记录。" +
                            "如果结果还是旧的，点「让抖音重新读取」。"
                    },
                    modifier = Modifier.weight(1f),
                )
                BgGhostButton(
                    text = "让抖音重新读取",
                    onClick = {
                        LogStore.i("spark", "点击「让抖音重新读取」（只读不发消息）")
                        if (!SparkConfigStore.forceRefresh()) {
                            statusMessage = "刷新请求没写进去：抖音增强未连接。先按上方说明连接。"
                            Toast.makeText(
                                context,
                                "抖音增强未连接，刷新请求没写进去",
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
                                "已通知抖音重新读取会话。等几秒切回本页会自动更新；" +
                                    "没更新就点「只刷新本页」。"
                            } else {
                                "没找到抖音。请手动打开一次抖音、进一次「消息」页，" +
                                    "再切回本页看结果。"
                            }
                        }
                        reloadFromDisk()
                    },
                    modifier = Modifier.weight(1f),
                )
            }

            // 常驻状态条：指令留在这里，直到下一次操作覆盖它
            val status = statusMessage
            if (status != null) {
                Spacer(Modifier.height(10.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(BgRadius.r2))
                        .background(c.raise)
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Text(
                        text = status,
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp,
                        color = c.ink2,
                    )
                }
            }
        }

        }
        // ── 会话状态 ──
        item {
            BgGlassCard {
                BgSectionLabel("会话状态", accent = "${sessions.size}")
                Spacer(Modifier.height(6.dp))
                Text(
                    "左侧勾选是这一次要续谁；右侧按钮点按循环：" +
                        "规则（按下方规则决定）→ 必续 → 不续 → 规则。",
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    color = c.ink3,
                )
                if (sessions.isEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "还没有读到会话。打开一次抖音、进一次「消息」页，再回来点「让抖音重新读取」。",
                        fontSize = 13.sp,
                        color = c.ink3,
                        lineHeight = 18.sp,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "还是空的？去「设置 → 日志」看来源为 HOOK 的那几行，" +
                            "它们会写明卡在哪一环（未登录 / IM 未就绪 / 昵称查不到）。",
                        fontSize = 12.sp,
                        color = c.ink4,
                        lineHeight = 17.sp,
                    )
                }
            }
        }
        // 会话行逐条进 LazyColumn（条目 28），几百个会话也只 compose 可见行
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
                    .clip(RoundedCornerShape(BgRadius.r2))
                    .background(c.raise)
                    .padding(horizontal = 12.dp, vertical = 2.dp)
            ) {
                SessionRow(
                    session = s,
                    checked = s.id in pickedIds,
                    onCheck = { want ->
                        pickedList = (if (want) pickedIds + s.id else pickedIds - s.id).toList()
                        // 勾选决定「这一轮给谁发私信」，属于能定位故障的动作，留痕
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
                            // 保存成功才明示新状态：误触变成「不续」时
                            // 用户必须当场知道这个人会被自动续跳过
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
                                        "必续" -> "已设为必续：${s.name}（自动续时优先续）"
                                        "不续" -> "已设为不续：${s.name}（自动续时跳过，手动勾选仍可续）"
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
                    // 长文案改短（布局审查 L7）：全宽按钮大字体下也会单行截断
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
        if (cfg != null) {
            RulesCard(cfg, enabled = available) { persist(it) }
        } else {
            BgGlassCard {
                BgSectionLabel("规则")
                Spacer(Modifier.height(8.dp))
                Text(
                    "连接抖音增强后，这里会显示续火花规则。",
                    fontSize = 13.sp,
                    color = c.ink3,
                )
            }
        }

        }
        // ── 说明 ──
        item {
        BgGlassCard {
            BgSectionLabel("说明")
            Spacer(Modifier.height(8.dp))
            ExplainLine("· 自动续只在打开抖音且当天没跑过时触发，一次只发一条。")
            ExplainLine("· 群聊默认不续：在群里发消息的影响面比私聊大得多。")
            ExplainLine("· 连续失败会自动中止本轮，不硬撑 —— 避免把账号推进风控。")
            ExplainLine("· 状态徽章显示的是抖音真实状态，规则只决定「谁被续」。")
            ExplainLine("· 会话右侧按钮点按循环：规则 → 必续 → 不续 → 规则；设为「不续」的人自动续时会被跳过。")
        }
        }
    }
}


@Composable
private fun NotConnectedCard() {
    val c = LocalBgColors.current
    BgGlassCard {
        BgSectionLabel("抖音增强未连接", accent = "!")
        Spacer(Modifier.height(8.dp))
        Text(
            "设置改不了也存不下。连接方法：在 LSPosed 里启用本应用，" +
                "作用域勾选抖音，然后重启抖音。连上后切回本页会自动刷新。",
            fontSize = 13.sp,
            lineHeight = 19.sp,
            color = c.ink2,
        )
    }
}

@Composable
private fun StatCell(label: String, value: String, color: androidx.compose.ui.graphics.Color) {
    Column {
        BgMonoLabel(text = label)
        Spacer(Modifier.height(2.dp))
        Text(
            value,
            fontSize = 22.sp,
            fontWeight = FontWeight.Light,
            color = color,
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
    val c = LocalBgColors.current
    val badgeColor = when (session.kind) {
        SparkRepository.SparkKind.LIT -> c.success
        SparkRepository.SparkKind.WAITING -> c.accent
        SparkRepository.SparkKind.RELIGHT,
        SparkRepository.SparkKind.RELIGHT_VANISH -> c.ink2
        SparkRepository.SparkKind.NONE -> c.ink4
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        /* 勾选框放行首：这才是这个页面的主交互 —— 用户要的是「挑人」，
         * 而不是「配一批规则然后让它自己发」。
         */
        BgCheckBox(checked = checked, onToggle = { onCheck(!checked) })
        Spacer(Modifier.width(4.dp))
        // 昵称+群标包进 weight 行（布局审查 L15）：原来昵称 weight(fill=false)
        // 后还有 Spacer(weight)，剩余宽对半分，昵称只拿到一半就省略
        Row(
            Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                session.name,
                fontSize = 13.sp,
                color = if (session.needsRenew) c.ink else c.ink2,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (session.isGroup) {
                Spacer(Modifier.width(5.dp))
                BgMonoLabel(text = "群", color = c.ink4)
            }
        }
        Spacer(Modifier.width(8.dp))
        Box(
            Modifier
                .size(5.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(badgeColor)
        )
        Spacer(Modifier.width(5.dp))
        BgMonoLabel(
            text = if (session.days > 0) "${session.kind.label} ${session.days}天" else session.kind.label,
            color = badgeColor,
        )
        Spacer(Modifier.width(8.dp))
        /* 手动指定「这个会话一定要续 / 一定不续」。
         *
         * 为什么做成三态循环按钮而不是让用户填会话 ID：用户根本不知道自己的
         * 会话 ID 是什么，让他在设置页手打一串数字等于这个功能不存在。
         * 点一下循环：按规则 → 必续 → 不续 → 按规则。
         */
        run {
            val chipText = when (forceState) {
                ForceState.AUTO -> "规则"
                ForceState.RENEW -> "必续"
                ForceState.SKIP -> "不续"
            }
            val chipColor = when (forceState) {
                ForceState.AUTO -> c.ink4
                ForceState.RENEW -> c.accent
                ForceState.SKIP -> c.ink2
            }
            Box(
                Modifier
                    .widthIn(min = 56.dp)
                    .heightIn(min = 44.dp)
                    .clip(RoundedCornerShape(BgRadius.r1))
                    .background(c.raise)
                    .alpha(if (onCycle != null) 1f else 0.55f)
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
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(chipText, fontSize = 11.5.sp, color = chipColor, maxLines = 1)
            }
        }
    }
}

@Composable
private fun RulesCard(
    cfg: SparkConfigStore.Config,
    enabled: Boolean,
    onChange: (SparkConfigStore.Config) -> Unit,
) {
    val c = LocalBgColors.current
    BgGlassCard {
        BgSectionLabel("规则")
        Spacer(Modifier.height(10.dp))

        // 与总开关的层级：总开关关着时这一项不生效，置灰并说明（条目 28）
        ToggleRow("打开抖音时自动续（自动触发）", cfg.autoRun, enabled && cfg.enabled) {
            onChange(cfg.copy(autoRun = it))
        }
        if (!cfg.enabled) {
            Text(
                "总开关没开，这一项暂时不生效。先打开上方「续火花总开关」。",
                fontSize = 12.sp,
                color = c.ink3,
            )
        }
        ToggleRow("续「待发」（今天还没聊）", cfg.renewState2, enabled) {
            onChange(cfg.copy(renewState2 = it))
        }
        ToggleRow("续「待重燃」（火花断了在倒计时）", cfg.renewState3, enabled) {
            onChange(cfg.copy(renewState3 = it))
        }
        ToggleRow("群聊不续", cfg.skipGroups, enabled) {
            onChange(cfg.copy(skipGroups = it))
        }

        // 发送时段（条目 28）：字段 hook 早有逻辑（start==end 不限、支持跨零点），
        // 以前没 UI，用户只能在半夜被自动发消息。
        val windowOn = cfg.windowStartMin != cfg.windowEndMin
        ToggleRow("只在指定时段自动续", windowOn, enabled) { want ->
            onChange(
                if (want) cfg.copy(windowStartMin = 8 * 60, windowEndMin = 22 * 60)
                else cfg.copy(windowStartMin = 0, windowEndMin = 0)
            )
        }
        if (windowOn) {
            StepperRow(
                label = "开始时间",
                description = "时段外打开抖音不会自动续（手动续不受影响）",
                value = cfg.windowStartMin / 60,
                step = 1,
                range = 0..23,
                suffix = "点",
                enabled = enabled,
            ) { onChange(cfg.copy(windowStartMin = it * 60 + cfg.windowStartMin % 60)) }
            StepperRow(
                label = "结束时间",
                description = "结束早于开始表示跨零点，如 22 点到 2 点",
                value = cfg.windowEndMin / 60,
                step = 1,
                range = 0..23,
                suffix = "点",
                enabled = enabled,
            ) { onChange(cfg.copy(windowEndMin = it * 60 + cfg.windowEndMin % 60)) }
        }

        Spacer(Modifier.height(10.dp))

        /*
         * 两个天数门槛的区别（hook 侧 SparkRunner.pick 的实际判定）：
         * 都是拿会话的「连续聊天天数」和门槛比，达到才续；
         * minDays 只管「待发」（今天还没聊、火花还在），
         * state3MinDays 只管「待重燃」（火花已断、重燃倒计时中）。
         * 设为 0 表示该状态下不看天数、都续。
         */
        StepperRow(
            label = "「待发」至少连续天数",
            description = "今天还没聊、火花还在时，连续聊天天数达到这个数才自动续；0 = 都续",
            value = cfg.minDays,
            step = 1,
            range = 0..365,
            suffix = "天",
            enabled = enabled,
        ) { onChange(cfg.copy(minDays = it)) }

        StepperRow(
            label = "「待重燃」至少连续天数",
            description = "火花已断、进入重燃倒计时时，连续聊天天数达到这个数才自动续；0 = 都续",
            value = cfg.state3MinDays,
            step = 1,
            range = 0..365,
            suffix = "天",
            enabled = enabled,
        ) { onChange(cfg.copy(state3MinDays = it)) }

        Spacer(Modifier.height(10.dp))

        StepperRow(
            label = "两条之间至少间隔",
            value = cfg.gapMinSec,
            step = 5,
            range = 0..300,
            suffix = "秒",
            enabled = enabled,
        ) { onChange(cfg.copy(gapMinSec = it, gapMaxSec = maxOf(it, cfg.gapMaxSec))) }

        StepperRow(
            label = "最多间隔",
            value = cfg.gapMaxSec,
            step = 5,
            range = 0..300,
            suffix = "秒",
            enabled = enabled,
        ) { onChange(cfg.copy(gapMaxSec = maxOf(it, cfg.gapMinSec))) }

        StepperRow(
            label = "连续失败这么多条就停",
            value = cfg.maxFailures,
            step = 1,
            range = 1..10,
            suffix = "条",
            enabled = enabled,
        ) { onChange(cfg.copy(maxFailures = it)) }

        Spacer(Modifier.height(10.dp))

        BgMonoLabel(text = "文案模板")
        Spacer(Modifier.height(4.dp))
        Text(
            "可用占位符：{nickname} {days} {date} {time} {state}",
            fontSize = 12.sp,
            color = c.ink3,
        )
        Spacer(Modifier.height(6.dp))
        // 模板失焦才写（条目 28）：以前每敲一字就整包写远程偏好；
        // 空模板拦截，不保存并恢复原模板。
        var templateDraft by remember(cfg.template) { mutableStateOf(cfg.template) }
        var templateError by remember { mutableStateOf<String?>(null) }
        SimpleTextInput(
            value = templateDraft,
            placeholder = "早呀～",
            enabled = enabled,
            onValueChange = {
                templateDraft = it
                templateError = null
            },
            onFocusLost = {
                when {
                    templateDraft.isBlank() -> {
                        templateDraft = cfg.template
                        templateError = "模板不能为空，已恢复原模板"
                    }
                    templateDraft != cfg.template ->
                        onChange(cfg.copy(template = templateDraft))
                }
            },
        )
        Text(
            text = templateError ?: "改完点别处即保存",
            fontSize = 12.sp,
            color = if (templateError != null) c.accent else c.ink4,
        )
    }
}

/**
 * 规则开关行：整行可点（toggleable 带 Switch 语义），右侧勾选框只画视觉。
 * 以前只有右侧 44dp 勾选框能点，和设置页整行可点不一致；
 * 内层再挂点击会让 TalkBack 在同一行聚焦两次，所以勾选框做成纯视觉。
 */
@Composable
private fun ToggleRow(
    label: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    val c = LocalBgColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .alpha(if (enabled) 1f else 0.55f)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, fontSize = 13.sp, color = c.ink, modifier = Modifier.weight(1f))
        Box(
            Modifier.size(44.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(17.dp)
                    .clip(RoundedCornerShape(BgRadius.r1))
                    .background(if (checked) c.success else androidx.compose.ui.graphics.Color.Transparent)
                    .border(
                        1.2.dp,
                        if (checked) c.success else c.hair,
                        RoundedCornerShape(BgRadius.r1),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (checked) {
                    Text("✓", fontSize = 10.5.sp, lineHeight = 9.sp, color = c.paper)
                }
            }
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
    onChange: (Int) -> Unit,
) {
    val c = LocalBgColors.current
    /*
     * 长按连发时以按下那一刻的值为基准累加：
     * 每一步都走 onChange -> persist(commit)，value 会被新值顶掉，
     * 若拿当前 value 再加步数会越加越快甚至跳过头。
     * count == 1（刚按下）时刷新基准，之后按总步数算目标值。
     */
    var pressBase by remember { mutableIntStateOf(value) }
    fun applySteps(direction: Int, totalSteps: Int) {
        if (totalSteps == 1) pressBase = value
        onChange((pressBase + direction * step * totalSteps).coerceIn(range.first, range.last))
    }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .alpha(if (enabled) 1f else 0.55f)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, fontSize = 13.sp, color = c.ink)
            if (description != null) {
                Spacer(Modifier.height(2.dp))
                Text(
                    description,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    color = c.ink3,
                )
            }
        }
        StepperButton("−", "减少$label", enabled) { total -> applySteps(-1, total) }
        Text(
            "$value$suffix",
            fontSize = 13.sp,
            color = c.ink2,
            modifier = Modifier.width(58.dp),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
        StepperButton("+", "增加$label", enabled) { total -> applySteps(1, total) }
    }
}

/**
 * 步进按钮：44dp 热区，点按一步、长按连发（越按越快）。
 * 0..365 步长 1 时纯点按要按几百下，长按连发是必需的；
 * 连发把「从按下起的总步数」报给调用方，由它按基准值算目标。
 */
@Composable
private fun StepperButton(
    symbol: String,
    description: String,
    enabled: Boolean,
    onStep: (totalSteps: Int) -> Unit,
) {
    val c = LocalBgColors.current
    val currentOnStep by rememberUpdatedState(onStep)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    /*
     * 按下即走一步、按住连发，由按压状态驱动（不手写手势）。
     * clickable 的 onClick 只做兜底：TalkBack 双击不产生按压状态，
     * 靠它补一步；真手指点按时按下已经走过一步，onClick 不能再走。
     */
    var steppedThisPress by remember { mutableStateOf(false) }
    LaunchedEffect(pressed, enabled) {
        if (pressed && enabled) {
            steppedThisPress = true
            currentOnStep(1)
            // 先等一会儿：短按只走一步；按住不放才开始连发
            delay(400L)
            var total = 1
            while (true) {
                // 按得越久步子越大，0..365 不用等半分钟
                total += when {
                    total < 10 -> 1
                    total < 40 -> 2
                    else -> 5
                }
                currentOnStep(total)
                delay(if (total < 10) 110L else 60L)
            }
        } else if (!pressed) {
            // 等松手后的 onClick 先处理完，再清标记
            delay(60L)
            steppedThisPress = false
        }
    }
    Box(
        Modifier
            .size(44.dp)
            .clip(RoundedCornerShape(BgRadius.r1))
            .background(if (pressed && enabled) c.hair else c.raise)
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
        Text(symbol, fontSize = 16.sp, color = c.ink2)
    }
}

@Composable
private fun SimpleTextInput(
    value: String,
    placeholder: String,
    enabled: Boolean = true,
    onValueChange: (String) -> Unit,
    onFocusLost: (() -> Unit)? = null,
) {
    val c = LocalBgColors.current
    androidx.compose.material3.OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        placeholder = { Text(placeholder, fontSize = 13.sp, color = c.ink4) },
        singleLine = true,
        textStyle = androidx.compose.ui.text.TextStyle(fontSize = 13.sp, color = c.ink),
        modifier = Modifier
            .fillMaxWidth()
            .onFocusChanged { state ->
                if (!state.isFocused) onFocusLost?.invoke()
            },
        shape = RoundedCornerShape(BgRadius.r1),
    )
}

@Composable
private fun ExplainLine(text: String) {
    val c = LocalBgColors.current
    Text(text, fontSize = 12.sp, color = c.ink3, lineHeight = 18.sp)
    Spacer(Modifier.height(3.dp))
}
