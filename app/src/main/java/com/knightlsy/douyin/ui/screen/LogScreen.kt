package com.knightlsy.douyin.ui.screen

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.knightlsy.douyin.data.LogStore
import com.knightlsy.douyin.ui.components.BgGhostButton
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.components.bgGlassSurface
import com.knightlsy.douyin.ui.components.BgSectionLabel
import com.knightlsy.douyin.ui.theme.BgRadius
import com.knightlsy.douyin.ui.theme.BgSpace
import com.knightlsy.douyin.ui.theme.LocalBgColors

/**
 * 日志页（三级）：日志开关 + 复制日志 + 清空日志 + 完整流水预览。
 */
@Composable
fun LogScreen() {
    val c = LocalBgColors.current
    val context = LocalContext.current

    // 用本地状态驱动 UI，每次操作后刷新
    var enabled by remember { mutableStateOf(LogStore.isEnabled()) }
    var lineCount by remember { mutableIntStateOf(LogStore.lineCount()) }
    // 「清空日志」确认弹窗
    var showClearDialog by remember { mutableStateOf(false) }
    // 导出/复制前隐私确认：日志可能含标题、昵称、链接、会话 ID 片段。
    // pendingExport: "copy" / "share"，null 表示不弹。
    var pendingExport by remember { mutableStateOf<String?>(null) }

    fun doExport(action: String, redacted: Boolean) {
        val text = if (redacted) LogStore.dumpRedacted() else LogStore.dump()
        if (text.isBlank()) {
            Toast.makeText(context, "暂无日志", Toast.LENGTH_SHORT).show()
            return
        }
        if (action == "copy") {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("app-log", text))
            Toast.makeText(
                context,
                "已复制 $lineCount 条日志" + if (redacted) "（已脱敏）" else "",
                Toast.LENGTH_SHORT,
            ).show()
        } else {
            try {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "抖音下载器日志")
                    putExtra(Intent.EXTRA_TEXT, text)
                }
                context.startActivity(Intent.createChooser(send, "导出日志"))
            } catch (e: Exception) {
                Toast.makeText(
                    context, "没有可用的分享应用，请改用复制日志", Toast.LENGTH_SHORT
                ).show()
            }
        }
    }
    // 搜索词（审查第三档日志页：此前无搜索/导出，预览只画最近 400 条还不注明）
    var query by rememberSaveable { mutableStateOf("") }

    fun refresh() {
        enabled = LogStore.isEnabled()
        lineCount = LogStore.lineCount()
    }

    Column(
        Modifier
            .fillMaxSize()
            // 不铺纸色：Theme 已经铺过底，这里再铺一层会把壁纸层整个盖住
            // （这就是「背景功能开了没效果」的根因 —— 跟壁纸读不到无关）
    ) {
        // 顶部通宽实线已去掉：Tab 栏自带玻璃底和边框，不需要再压一条硬边

        // 整页可滚动（布局审查 L2）：横屏/分屏时固定堆叠约 275dp + 标题/Tab，
        // 不可滚会把搜索框与预览裁到屏外且无路可达。预览改为固定高（见下），
        // 不再用 weight——滚动 Column 里 weight 拿不到有限高。
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = BgSpace.gutter)
                .padding(top = 18.dp, bottom = 24.dp)
        ) {
            // 开关行
            Row(
                Modifier
                    .fillMaxWidth()
                    // 和其它页面统一：卡片走玻璃，日志预览框保持实心（等宽小字在玻璃上会糊）
                    .bgGlassSurface(BgRadius.r2)
                    // 整行可点（审查第三档触控边角：此前只有右侧开关可点，
                    // 与设置页整行可点不一致）；语义宣布为开关 + 开/关状态
                    .semantics(mergeDescendants = true) {
                        role = Role.Switch
                        toggleableState = ToggleableState(enabled)
                    }
                    .pressable(
                        onClick = {
                            LogStore.setEnabled(!enabled)
                            refresh()
                        },
                        role = null,
                    )
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "日志开关",
                    fontFamily = FontFamily.SansSerif,
                    fontSize = 13.sp,
                    color = c.ink,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = if (enabled) "记录中 · $lineCount 条" else "已关闭",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = if (enabled) c.success else c.ink3,
                )
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = enabled,
                    // 点击由整行接管，开关本体只做状态指示，避免双聚焦
                    onCheckedChange = null,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = c.accentInk,
                        checkedTrackColor = c.accent,
                        uncheckedThumbColor = c.ink3,
                        uncheckedTrackColor = c.raise,
                    ),
                )
            }

            Spacer(Modifier.height(6.dp))
            Text(
                text = "开关控制详细日志（App 与抖音内模块同步）；关闭时警告/错误仍会记录，方便排查。关闭会清空已有日志。",
                fontFamily = FontFamily.SansSerif,
                fontSize = 11.sp,
                lineHeight = 16.sp,
                color = c.ink3,
            )

            Spacer(Modifier.height(14.dp))

            // 操作按钮
            Row(Modifier.fillMaxWidth()) {
                BgGhostButton(
                    text = "复制日志",
                    onClick = { pendingExport = "copy" },
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(10.dp))
                // 导出 = 系统分享面板发全部日志（审查第三档：此前只有复制，
                // 日志长时粘贴到聊天软件会被截断，分享成文本更可靠）
                BgGhostButton(
                    text = "导出日志",
                    onClick = { pendingExport = "share" },
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(10.dp))
                // 清空是破坏性操作：不再用主行动橙（橙色只留给前进动作），
                // 也不直接清 —— 和首页/历史页统一，先弹确认再执行。
                BgGhostButton(
                    text = "清空日志",
                    onClick = { showClearDialog = true },
                    modifier = Modifier.weight(1f),
                )
            }

            Spacer(Modifier.height(18.dp))

            BgSectionLabel("日志内容", accent = if (lineCount > 0) "$lineCount 条" else null)

            Spacer(Modifier.height(6.dp))

            // 明示预览范围（审查第三档）：只画最近 400 条此前不注明，
            // 用户翻不到更早的会以为日志丢了
            Text(
                text = if (lineCount > 400) {
                    "预览最近 400 条（共 $lineCount 条），搜索也在此范围内；复制/导出为全部"
                } else {
                    "共 $lineCount 条"
                },
                fontFamily = FontFamily.SansSerif,
                fontSize = 11.sp,
                color = c.ink3,
            )

            Spacer(Modifier.height(10.dp))

            // 搜索框：过滤最近 400 条预览（大小写不敏感）
            Row(
                Modifier
                    .fillMaxWidth()
                    .bgGlassSurface(BgRadius.r2)
                    .padding(start = 14.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f)) {
                    if (query.isEmpty()) {
                        Text(
                            text = "搜索日志关键词",
                            fontFamily = FontFamily.SansSerif,
                            fontSize = 13.sp,
                            color = c.ink3,
                        )
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        textStyle = TextStyle(
                            fontFamily = FontFamily.SansSerif,
                            fontSize = 13.sp,
                            color = c.ink,
                        ),
                        cursorBrush = SolidColor(c.accent),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                // 「清除」44dp 槽位常驻（布局审查 L18）：原来裸 Text 热区约 36×24dp；
                // 槽位常驻使输入前后搜索框高度/宽度不跳。
                Box(
                    Modifier.size(44.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (query.isNotEmpty()) {
                        Text(
                            text = "清除",
                            fontFamily = FontFamily.SansSerif,
                            fontSize = 12.sp,
                            color = c.accent,
                            modifier = Modifier
                                .pressable(onClick = { query = "" })
                                .padding(horizontal = 6.dp, vertical = 12.dp),
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // 日志预览只画最近 400 条：内存里最多 2000 条，全量塞进一个 Text 会明显卡。
            // 「复制/导出日志」仍然是全部。
            val rawText = remember(enabled, lineCount) { LogStore.dump(400) }
            val text = remember(rawText, query) {
                if (query.isBlank()) rawText
                else rawText.lineSequence()
                    .filter { it.contains(query.trim(), ignoreCase = true) }
                    .joinToString("\n")
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    // 固定高而非 weight（布局审查 L2）：整页滚动后预览自己内部滚；
                    // 320dp 约露 20 行，横屏时靠外层滚动到达。
                    .height(320.dp)
                    .clip(RoundedCornerShape(BgRadius.r2))
                    .background(c.raise)
                    .padding(12.dp)
            ) {
                if (text.isBlank()) {
                    Text(
                        text = if (query.isNotBlank()) {
                            "最近 400 条里没有匹配「$query」的日志。"
                        } else {
                            "暂无日志。开启开关后，解析与下载的关键步骤会记录在这里，\n用于排查偶发失败。"
                        },
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 18.sp,
                        color = c.ink3,
                    )
                } else {
                    Text(
                        text = text,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        color = c.ink2,
                        modifier = Modifier
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState()),
                    )
                }
            }
        }
    }

    /* ── 清空日志确认 ──
       三页破坏性操作统一为同款确认弹窗（样式对齐历史页）。
       为什么不是「撤销」：撤销需要 LogStore 提供回灌 API（append 是私有的），
       LogStore 不在本次允许修改的文件范围里，做不到软删除 ——
       所以退而求其次用确认弹窗，至少不会一点就清。 */
    if (pendingExport != null) {
        val action = pendingExport!!
        AlertDialog(
            onDismissRequest = { pendingExport = null },
            containerColor = c.paper,
            shape = RoundedCornerShape(BgRadius.r2),
            title = {
                Text("导出日志", style = MaterialTheme.typography.headlineSmall, color = c.ink)
            },
            text = {
                Text(
                    "日志可能包含作品标题、作者昵称、链接和会话 ID 片段。" +
                        "发给他人排查时建议用脱敏版（抹掉链接与长 ID，保留事件骨架）。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.ink2,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingExport = null
                    doExport(action, redacted = true)
                }) { Text("脱敏导出", color = c.accent) }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { pendingExport = null }) {
                        Text("取消", color = c.ink2)
                    }
                    TextButton(onClick = {
                        pendingExport = null
                        doExport(action, redacted = false)
                    }) { Text("原文导出", color = c.ink2) }
                }
            },
        )
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            containerColor = c.paper,
            shape = RoundedCornerShape(BgRadius.r2),
            title = {
                Text("清空日志", style = MaterialTheme.typography.headlineSmall, color = c.ink)
            },
            text = {
                Text(
                    "确定要清空全部 $lineCount 条日志吗？此操作无法撤销。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.ink2,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    LogStore.clear()
                    refresh()
                    showClearDialog = false
                    Toast.makeText(context, "日志已清空", Toast.LENGTH_SHORT).show()
                }) {
                    Text("清空", color = c.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) {
                    Text("取消", color = c.ink3)
                }
            },
        )
    }
}
