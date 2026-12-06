package com.knightlsy.douyin.ui.screen

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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


@Composable
fun SparkScreen() {
    val c = LocalBgColors.current
    val context = LocalContext.current

    var config by remember { mutableStateOf(SparkConfigStore.load()) }
    val available = remember { SparkConfigStore.isAvailable() }
    var sessions by remember { mutableStateOf<List<SparkRepository.Session>>(emptyList()) }
    var results by remember { mutableStateOf<List<SparkRepository.RunResult>>(emptyList()) }
    var refreshed by remember { mutableIntStateOf(0) }

    /* 本次勾选的会话。只存在内存里 —— 这是「这一次要续谁」的临时选择，
     * 不是持久配置。重新进页面就该重新挑，不该记住上次勾了谁。
     */
    var pickedIds by remember { mutableStateOf<Set<String>>(emptySet()) }

    // 每次刷新都重读盘：hook 可能在上次进入页面后更新过快照
    androidx.compose.runtime.LaunchedEffect(refreshed) {
        sessions = SparkRepository.loadSessions(context)
        results = SparkRepository.loadResults(context, 5)
    }

    fun persist(next: SparkConfigStore.Config) {
        config = next
        SparkConfigStore.save(next)
    }
    val cfg = config
    val pending = sessions.count { it.needsRenew }
    val lastRun = results.firstOrNull()

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = BgSpace.gutter)
            .padding(top = 18.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!available) {
            NotConnectedCard()
        }

        // ── 总览 ──
        BgGlassCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BgSectionLabel("续火花", accent = "AUTO")
                Spacer(Modifier.weight(1f))
                if (cfg != null) {
                    BgCheckBox(
                        checked = cfg.enabled,
                        onToggle = { persist(cfg.copy(enabled = !cfg.enabled)) },
                    )
                }
            }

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

            val today = remember { java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA).format(java.util.Date()) }
            // 「今天跑过没有」只能从执行流水判断：hook 侧远程偏好只读，
            // 它写不回 last_run_day，App 读那个键永远是空。
            val ranToday = results.any { isSameDay(it.at, today) }
            Spacer(Modifier.height(10.dp))
            BgMonoLabel(
                text = if (ranToday) "TODAY · 已自动执行过" else "TODAY · 尚未执行",
                color = if (ranToday) c.ink3 else c.ink2,
            )

            Spacer(Modifier.height(14.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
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
                            Toast.makeText(
                                context,
                                "LSPosed 未连接，请求没写进去",
                                Toast.LENGTH_SHORT,
                            ).show()
                        } else {
                            if (picked.isNotEmpty()) {
                                // 发完就清空：名单是一次性的，不清会一直挂着
                                pickedIds = emptySet()
                            }
                            val launched = launchDouyin(context)
                            // 「请求写进去了但抖音没拉起来」是静默失败的高发点，必须留痕
                            LogStore.i(
                                "spark",
                                if (launched) "已拉起抖音，hook 会在 onResume 里读到请求"
                                else "没能拉起抖音（getLaunchIntentForPackage 返回 null），请求会滞留到 5 分钟有效期结束",
                            )
                            Toast.makeText(
                                context,
                                when {
                                    !launched -> "没找到抖音，请手动打开一次"
                                    picked.isNotEmpty() -> "已开始续你选的 ${picked.size} 个，完成后点「刷新状态」看结果"
                                    else -> "已拉起抖音，几秒后点「刷新状态」看结果"
                                },
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                        refreshed++
                    },
                    // 勾了人就不看总开关 —— 那是一次性动作，不该被「自动续」的开关拦住
                    enabled = available && (pickedIds.isNotEmpty() || cfg?.enabled == true),
                    modifier = Modifier.weight(1f),
                )
                BgGhostButton(
                    text = "刷新状态",
                    onClick = {
                        /* 只读不发。
                         *
                         * 原来这里只做 refreshed++（重读本地盘）—— 点了等于没点，
                         * 因为盘上的快照本来就还是旧的那份。真正的刷新必须让抖音
                         * 进程里的 hook 重新去读一遍会话。
                         */
                        LogStore.i("spark", "点击「刷新状态」（只读不发消息）")
                        if (!SparkConfigStore.forceRefresh()) {
                            Toast.makeText(
                                context,
                                "LSPosed 未连接，刷新请求没写进去",
                                Toast.LENGTH_SHORT,
                            ).show()
                        } else {
                            val launched = launchDouyin(context)
                            LogStore.i(
                                "spark",
                                if (launched) "已拉起抖音重新读取会话"
                                else "没能拉起抖音，快照不会更新",
                            )
                            Toast.makeText(
                                context,
                                if (launched) "已通知抖音重新读取，几秒后再点一次看结果"
                                else "没找到抖音，请先手动打开一次再刷新",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                        refreshed++
                    },
                )
            }
        }

        // ── 会话状态 ──
        BgGlassCard {
            BgSectionLabel("会话状态", accent = "${sessions.size}")
            Spacer(Modifier.height(10.dp))

            if (sessions.isEmpty()) {
                /* 这里不再放诊断卡、不再翻译诊断 JSON。
                 *
                 * 「为什么读不到会话」的答案（未登录 / SDK 类找不到 / client 为空 /
                 * 列表为空 / 昵称查不到）现在全部在日志里，来源标 HOOK，
                 * 和 App 自己的操作日志在同一条时间线上。用户在「设置 → 日志」
                 * 一屏就能看全，不用在几个半真半假的状态卡之间来回猜。
                 */
                Text(
                    "还没有读到会话。打开一次抖音、进一次「消息」页，再回来点「刷新状态」。",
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
            } else {
                // 需要续的排前面，其余按最近消息时间倒序
                val ordered = sessions.sortedWith(
                    compareByDescending<SparkRepository.Session> { it.needsRenew }
                        .thenByDescending { it.lastMessageAt }
                )
                val renewIds = cfg?.forcedRenew.orEmpty().splitIds()
                val skipIds = cfg?.forcedSkip.orEmpty().splitIds()
                ordered.take(30).forEach { s ->
                    val state = when {
                        renewIds.contains(s.id) -> ForceState.RENEW
                        skipIds.contains(s.id) -> ForceState.SKIP
                        else -> ForceState.AUTO
                    }
                    val conf = cfg
                    SessionRow(
                        session = s,
                        checked = s.id in pickedIds,
                        onCheck = { want ->
                            pickedIds = if (want) pickedIds + s.id else pickedIds - s.id
                            // 勾选决定「这一轮给谁发私信」，属于能定位故障的动作，留痕
                            LogStore.i(
                                "spark",
                                (if (want) "勾选会话 " else "取消勾选会话 ") + s.name +
                                    "（当前共选 " + pickedIds.size + " 个）",
                            )
                        },
                        forceState = state,
                        onCycle = if (conf == null) null else {
                            {
                                val next = cycleForce(conf, s.id, renewIds, skipIds)
                                persist(next)
                                LogStore.i(
                                    "spark",
                                    "手动指定 ${s.name} → " +
                                        when {
                                            next.forcedRenew.splitIds().contains(s.id) -> "必续"
                                            next.forcedSkip.splitIds().contains(s.id) -> "不续"
                                            else -> "按规则"
                                        },
                                )
                            }
                        },
                    )
                }
                if (ordered.size > 30) {
                    Spacer(Modifier.height(6.dp))
                    BgMonoLabel(text = "还有 ${ordered.size - 30} 个未显示")
                }
            }
        }

        // ── 规则 ──
        if (cfg != null) {
            RulesCard(cfg) { persist(it) }
        }

        // ── 说明 ──
        BgGlassCard {
            BgSectionLabel("说明")
            Spacer(Modifier.height(8.dp))
            ExplainLine("· 自动续只在打开抖音且当天没跑过时触发，一次只发一条。")
            ExplainLine("· 群聊默认不续：在群里发消息的影响面比私聊大得多。")
            ExplainLine("· 连续失败会自动中止本轮，不硬撑 —— 避免把账号推进风控。")
            ExplainLine("· 状态徽章显示的是抖音真实状态，规则只决定「谁被续」。")
        }
    }
}


@Composable
private fun NotConnectedCard() {
    val c = LocalBgColors.current
    BgGlassCard {
        BgSectionLabel("LSPosed 未连接", accent = "!")
        Spacer(Modifier.height(8.dp))
        Text(
            "设置改不了也存不下 —— 在 LSPosed 里启用本模块、勾选抖音作用域，然后重启抖音。",
            fontSize = 13.sp,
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
        Text(
            session.name,
            fontSize = 13.sp,
            color = if (session.needsRenew) c.ink else c.ink2,
            maxLines = 1,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (session.isGroup) {
            Spacer(Modifier.width(5.dp))
            BgMonoLabel(text = "群", color = c.ink4)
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
        Spacer(Modifier.weight(1f))
        /* 手动指定「这个会话一定要续 / 一定不续」。
         *
         * 为什么做成三态循环按钮而不是让用户填会话 ID：用户根本不知道自己的
         * 会话 ID 是什么，让他在设置页手打一串数字等于这个功能不存在。
         * 点一下循环：按规则 → 必续 → 不续 → 按规则。
         */
        if (onCycle != null) {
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
                    .width(48.dp)
                    .height(32.dp)
                    .clip(RoundedCornerShape(BgRadius.r1))
                    .background(c.raise)
                    .pressable(onClick = onCycle, pressedScale = 0.94f),
                contentAlignment = Alignment.Center,
            ) {
                Text(chipText, fontSize = 10.sp, color = chipColor)
            }
        }
    }
}

@Composable
private fun RulesCard(
    cfg: SparkConfigStore.Config,
    onChange: (SparkConfigStore.Config) -> Unit,
) {
    val c = LocalBgColors.current
    BgGlassCard {
        BgSectionLabel("规则", accent = "RULES")
        Spacer(Modifier.height(10.dp))

        ToggleRow("打开抖音时自动续", cfg.autoRun) {
            onChange(cfg.copy(autoRun = it))
        }
        ToggleRow("续「待发」（今天还没聊）", cfg.renewState2) {
            onChange(cfg.copy(renewState2 = it))
        }
        ToggleRow("续「待重燃」（火花断了在倒计时）", cfg.renewState3) {
            onChange(cfg.copy(renewState3 = it))
        }
        ToggleRow("群聊不续", cfg.skipGroups) {
            onChange(cfg.copy(skipGroups = it))
        }

        Spacer(Modifier.height(10.dp))

        StepperRow(
            label = "火花至少要这么多天才续",
            value = cfg.minDays,
            step = 1,
            range = 0..365,
            suffix = "天",
        ) { onChange(cfg.copy(minDays = it)) }

        StepperRow(
            label = "待重燃门槛",
            value = cfg.state3MinDays,
            step = 1,
            range = 0..365,
            suffix = "天",
        ) { onChange(cfg.copy(state3MinDays = it)) }

        Spacer(Modifier.height(10.dp))

        StepperRow(
            label = "两条之间至少间隔",
            value = cfg.gapMinSec,
            step = 5,
            range = 0..300,
            suffix = "秒",
        ) { onChange(cfg.copy(gapMinSec = it, gapMaxSec = maxOf(it, cfg.gapMaxSec))) }

        StepperRow(
            label = "最多间隔",
            value = cfg.gapMaxSec,
            step = 5,
            range = 0..300,
            suffix = "秒",
        ) { onChange(cfg.copy(gapMaxSec = maxOf(it, cfg.gapMinSec))) }

        StepperRow(
            label = "连续失败这么多条就停",
            value = cfg.maxFailures,
            step = 1,
            range = 1..10,
            suffix = "条",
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
        SimpleTextInput(
            value = cfg.template,
            placeholder = "早呀～",
            onValueChange = { onChange(cfg.copy(template = it)) },
        )
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    val c = LocalBgColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .height(44.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, fontSize = 13.sp, color = c.ink, modifier = Modifier.weight(1f))
        BgCheckBox(checked = checked, onToggle = { onCheckedChange(!checked) })
    }
}

@Composable
private fun StepperRow(
    label: String,
    value: Int,
    step: Int,
    range: IntRange,
    suffix: String,
    onChange: (Int) -> Unit,
) {
    val c = LocalBgColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .height(44.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, fontSize = 13.sp, color = c.ink, modifier = Modifier.weight(1f))
        StepperButton("−") { onChange((value - step).coerceIn(range.first, range.last)) }
        Text(
            "$value$suffix",
            fontSize = 13.sp,
            color = c.ink2,
            modifier = Modifier.width(58.dp),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
        StepperButton("+") { onChange((value + step).coerceIn(range.first, range.last)) }
    }
}

@Composable
private fun StepperButton(symbol: String, onClick: () -> Unit) {
    val c = LocalBgColors.current
    Box(
        Modifier
            .size(36.dp)
            .clip(RoundedCornerShape(BgRadius.r1))
            .background(c.raise)
            .pressable(onClick = onClick, pressedScale = 0.9f),
        contentAlignment = Alignment.Center,
    ) {
        Text(symbol, fontSize = 16.sp, color = c.ink2)
    }
}

@Composable
private fun SimpleTextInput(value: String, placeholder: String, onValueChange: (String) -> Unit) {
    val c = LocalBgColors.current
    androidx.compose.material3.OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        placeholder = { Text(placeholder, fontSize = 13.sp, color = c.ink4) },
        singleLine = true,
        textStyle = androidx.compose.ui.text.TextStyle(fontSize = 13.sp, color = c.ink),
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(BgRadius.r1),
    )
}

@Composable
private fun ExplainLine(text: String) {
    val c = LocalBgColors.current
    Text(text, fontSize = 12.sp, color = c.ink3, lineHeight = 18.sp)
    Spacer(Modifier.height(3.dp))
}
