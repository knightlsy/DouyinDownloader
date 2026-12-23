package com.knightlsy.douyin.ui.screen

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.knightlsy.douyin.BuildConfig
import com.knightlsy.douyin.data.DailyUpdateGate
import com.knightlsy.douyin.data.UpdateChecker
import com.knightlsy.douyin.ui.components.BgGhostButton
import com.knightlsy.douyin.ui.components.BgGlassCard
import com.knightlsy.douyin.ui.components.BgHair
import com.knightlsy.douyin.ui.components.BgPrimaryButton
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.dialog.NotesContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private const val GITHUB_URL = "https://github.com/knightlsy/DouyinDownloader"
private const val FEEDBACK_URL = "$GITHUB_URL/issues"

/** 更新日志一条：一个版本一行，点开看全文。 */
private data class ChangelogEntry(
    val version: String,
    val summary: String,
    val body: String,
)

/**
 * 把 ReleaseNotes 合并好的多版本文本（【vX.Y.Z】分段）拆回逐版本条目。
 * 没有分段标记时整段算一版（服务器线路只给最新一版内容时就是这种）。
 */
private fun parseChangelog(notes: String, fallbackVersion: String): List<ChangelogEntry> {
    if (notes.isBlank()) return emptyList()
    val heading = Regex("""【v([^】]+)】""")
    val matches = heading.findAll(notes).toList()
    fun entry(version: String, body: String): ChangelogEntry {
        val clean = body.trim()
        // 摘要取第一条条目：跳过版本行与 ▍/▎/■/### 分组行，
        // 条目行剥掉 ▎▍· 等原始排版字形再展示。
        val lines = clean.lineSequence()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .toList()
        fun isHeading(line: String): Boolean =
            line.startsWith("▍") || line.startsWith("▎") ||
                line.startsWith("■") || line.startsWith("###") ||
                line.startsWith("【v") || line.startsWith("## v") ||
                line == "更新内容" || line == "更新内容："
        val summary = (lines.firstOrNull { !isHeading(it) } ?: lines.firstOrNull())
            ?.trimStart('▎', '▍', '■', '·', '-', '•', '#', ' ')
            ?.trim()
            .orEmpty()
        return ChangelogEntry(version, summary, clean)
    }
    if (matches.isEmpty()) return listOf(entry(fallbackVersion, notes))
    return matches.mapIndexed { i, match ->
        val from = match.range.last + 1
        val to = matches.getOrNull(i + 1)?.range?.first ?: notes.length
        entry(match.groupValues[1], notes.substring(from, to))
    }
}

/** 点开的内容面板（功能特性 / 技术架构 / 开源协议 / 某版更新日志）。 */
private data class AboutPanel(
    val title: String,
    val body: String,
    /** 更新日志走 NotesContent 逐行渲染（剥 ▍/▎/· 原始排版），其余纯文本。 */
    val isChangelog: Boolean = false,
)

/**
 * 关于页。
 *
 * 居中大图标 + 应用名 + 版本 + 检查更新；更新日志逐版本一行；
 * 功能特性 / 技术架构 / 开源协议点开是内容面板；日志 / GitHub / 意见反馈。
 *
 * 检查更新：有更新直接进全屏更新页（经 DailyUpdateGate 交给
 * ForceUpdateFlow，manual=true 可选形态）；无更新 toast「已是最新版本」；
 * 检查失败单独报失败，不伪装成已是最新。
 *
 * [onOpenLogs] 由导航层接管日志页时传入；不传则页内打开日志页，
 * 入口不依赖导航接线也能用。
 */
@Composable
fun AboutScreen(onOpenLogs: (() -> Unit)? = null) {
    val cs = MaterialTheme.colorScheme
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var isChecking by remember { mutableStateOf(false) }
    var changelog by remember { mutableStateOf<List<ChangelogEntry>>(emptyList()) }
    var panel by remember { mutableStateOf<AboutPanel?>(null) }
    var showLogs by remember { mutableStateOf(false) }

    fun openUrl(url: String, fallback: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            Toast.makeText(context, fallback, Toast.LENGTH_LONG).show()
        }
    }

    // 进关于页静默拉一次更新日志（最近多版本），不弹更新页、不 toast。
    LaunchedEffect(Unit) {
        try {
            val versions = UpdateChecker(context).fetchChangelog()
            if (versions.isNotEmpty()) {
                changelog = versions.map { v ->
                    parseChangelog(v.notes, v.version).firstOrNull()
                        ?: ChangelogEntry(v.version, "", v.notes)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 拉不到日志就只显示当前版本行，不打扰
        }
    }

    fun runCheck() {
        if (isChecking) return
        scope.launch {
            isChecking = true
            try {
                val result = UpdateChecker(context)
                    .checkForUpdate(BuildConfig.VERSION_NAME)
                when {
                    result.checkFailed -> Toast.makeText(
                        context,
                        "检查失败，请检查网络后重试",
                        Toast.LENGTH_SHORT,
                    ).show()
                    result.hasUpdate && result.downloadUrl.isNotBlank() -> {
                        if (changelog.isEmpty() && result.releaseNotes.isNotBlank()) {
                            changelog = parseChangelog(result.releaseNotes, result.version)
                        }
                        DailyUpdateGate.publish(result.copy(manual = true))
                    }
                    else -> {
                        if (changelog.isEmpty() && result.releaseNotes.isNotBlank()) {
                            changelog = parseChangelog(
                                result.releaseNotes,
                                result.version.ifBlank { BuildConfig.VERSION_NAME },
                            )
                        }
                        Toast.makeText(
                            context,
                            "已是最新版本",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(
                    context,
                    "检查失败，请检查网络后重试",
                    Toast.LENGTH_SHORT,
                ).show()
            } finally {
                isChecking = false
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(top = 28.dp, bottom = 40.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // 居中大图标 + 应用名 + 版本
            Box(
                Modifier
                    .size(84.dp)
                    .clip(RoundedCornerShape(26.dp))
                    .background(
                        Brush.linearGradient(
                            listOf(Color(0xFF222024), Color(0xFF0D0D10)),
                        ),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(
                            Brush.radialGradient(
                                colors = listOf(Color(0x59FF9646), Color.Transparent),
                                center = androidx.compose.ui.geometry.Offset(210f, 30f),
                                radius = 240f,
                            ),
                        ),
                )
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(
                            Brush.radialGradient(
                                colors = listOf(Color(0x4D5A82DC), Color.Transparent),
                                center = androidx.compose.ui.geometry.Offset(24f, 228f),
                                radius = 210f,
                            ),
                        ),
                )
                Text(
                    text = "↓",
                    fontSize = 40.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color.White,
                )
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 14.dp, end = 14.dp)
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF22B573)),
                )
            }
            Spacer(Modifier.height(18.dp))
            Text(
                text = "抖音下载器",
                fontSize = 28.sp,
                fontWeight = FontWeight.ExtraBold,
                color = cs.onBackground,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "版本 v${BuildConfig.VERSION_NAME}",
                fontSize = 13.5.sp,
                color = cs.onSurfaceVariant,
            )
            Spacer(Modifier.height(22.dp))
            BgPrimaryButton(
                text = "检查更新",
                onClick = { runCheck() },
                modifier = Modifier.widthIn(max = 240.dp).fillMaxWidth(),
                height = 52.dp,
                loading = isChecking,
                loadingText = "检查中…",
            )

            Spacer(Modifier.height(36.dp))
            SectionLabel("更新日志")
            Spacer(Modifier.height(10.dp))
            BgGlassCard(
                modifier = Modifier.fillMaxWidth(),
                radius = 26.dp,
                padding = 12.dp,
            ) {
                val entries = changelog.ifEmpty {
                    listOf(
                        ChangelogEntry(
                            version = BuildConfig.VERSION_NAME,
                            summary = "本版更新内容",
                            body = "",
                        )
                    )
                }
                entries.forEachIndexed { i, entry ->
                    if (i > 0) BgHair()
                    AboutRow(
                        title = "v${entry.version}",
                        subtitle = entry.summary,
                        onClick = {
                            panel = AboutPanel(
                                title = "v${entry.version}",
                                body = entry.body,
                                isChangelog = true,
                            )
                        },
                    )
                }
            }

            Spacer(Modifier.height(28.dp))
            SectionLabel("更多")
            Spacer(Modifier.height(10.dp))
            BgGlassCard(
                modifier = Modifier.fillMaxWidth(),
                radius = 26.dp,
                padding = 12.dp,
            ) {
                AboutRow("功能特性", null) {
                    panel = AboutPanel(
                        "功能特性",
                        listOf(
                            "无水印视频、图集、实况、音频保存",
                            "分享链接解析与模块三入口下载",
                            "续火花、内容过滤、播放页精简",
                            "历史、日志、画质选档、断点续传",
                        ).joinToString("\n") { "· $it" },
                    )
                }
                BgHair()
                AboutRow("技术架构", null) {
                    panel = AboutPanel(
                        "技术架构",
                        listOf(
                            "App 本体：Kotlin + Compose",
                            "模块层：Xposed Hook 抖音进程",
                            "服务端：Cloudflare Workers + D1",
                            "更新：多线路测速、完整性校验",
                        ).joinToString("\n") { "· $it" },
                    )
                }
                BgHair()
                AboutRow("开源协议", "MIT License") {
                    panel = AboutPanel(
                        "开源协议",
                        "本项目以 MIT License 开源发布。\n" +
                            "使用、分发与修改请遵循仓库内 LICENSE。\n" +
                            "第三方组件版权归各自作者所有。",
                    )
                }
                BgHair()
                AboutRow("日志", null) {
                    if (onOpenLogs != null) onOpenLogs() else showLogs = true
                }
                BgHair()
                AboutRow("GitHub", "knightlsy/DouyinDownloader") {
                    openUrl(GITHUB_URL, "无法打开浏览器，请手动访问 github.com/knightlsy/DouyinDownloader")
                }
                BgHair()
                AboutRow("意见反馈", null) {
                    openUrl(FEEDBACK_URL, "无法打开浏览器，请到 GitHub 提交反馈")
                }
            }
        }

        // 页内日志页（导航未接管时）
        if (showLogs) {
            BackHandler { showLogs = false }
            Column(
                Modifier
                    .fillMaxSize()
                    .background(cs.background)
                    .safeDrawingPadding(),
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "‹ 关于",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = cs.onBackground,
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .pressable(onClick = { showLogs = false })
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "日志",
                        fontSize = 17.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = cs.onBackground,
                    )
                }
                Box(Modifier.weight(1f)) {
                    LogScreen()
                }
            }
        }
    }

    panel?.let { current ->
        AboutPanelDialog(panel = current, onClose = { panel = null })
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(start = 6.dp),
    )
}

@Composable
private fun AboutRow(
    title: String,
    subtitle: String?,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(16.dp))
            .pressable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                color = cs.onSurface,
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    fontSize = 12.5.sp,
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            text = "›",
            fontSize = 18.sp,
            color = cs.onSurfaceVariant,
        )
    }
}

/** 底部内容面板：液态玻璃卡，滑入 + 淡入。点面板外关闭，面板本体吞噬点击。 */
@Composable
private fun AboutPanelDialog(panel: AboutPanel, onClose: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    // 卡片上限随屏高走：横屏矮屏不再把标题顶出屏外（原固定 420dp 正文 + 无限高卡）。
    val maxCardHeight = (LocalConfiguration.current.screenHeightDp * 0.84f).dp
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        var entered by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { entered = true }
        Box(
            Modifier
                .fillMaxSize()
                .pressable(onClick = onClose, pressedScale = 1f, role = null)
                .safeDrawingPadding()
                .padding(16.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            AnimatedVisibility(
                visible = entered,
                enter = fadeIn(tween(240)) +
                    slideInVertically(tween(320)) { it / 4 },
            ) {
                BgGlassCard(
                    modifier = Modifier
                        .widthIn(max = 640.dp)
                        .fillMaxWidth()
                        .heightIn(max = maxCardHeight)
                        // 实色衬底压住玻璃透字（同 MainScreen 画质面板 0.92 先例）
                        .background(
                            cs.surface.copy(alpha = 0.92f),
                            RoundedCornerShape(28.dp),
                        )
                        // 面板本体吞噬点击，不触发外层点外关闭
                        .pressable(onClick = {}, pressedScale = 1f, role = null),
                    radius = 28.dp,
                    padding = 22.dp,
                ) {
                    Text(
                        text = panel.title,
                        fontSize = 19.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = cs.onSurface,
                    )
                    Spacer(Modifier.height(12.dp))
                    val bodyScroll = rememberScrollState()
                    Box(Modifier.weight(1f, fill = false)) {
                        Column(
                            Modifier.verticalScroll(bodyScroll),
                        ) {
                            if (panel.isChangelog && panel.body.isNotBlank()) {
                                // 与更新页同一套逐行渲染：分组小标题 + 条目，
                                // 不再原样露出 ▍/▎/· 原始排版。
                                NotesContent(panel.body)
                            } else {
                                Text(
                                    text = panel.body.ifBlank { "暂无更新内容。" },
                                    fontSize = 13.5.sp,
                                    lineHeight = 21.sp,
                                    color = cs.onSurfaceVariant,
                                )
                            }
                            // 末行能滚出底部渐隐区，不被渐隐压住读不清
                            Spacer(Modifier.height(24.dp))
                        }
                        // 底部渐隐：还有内容可滚时正文下沿淡出，不再硬切字
                        //（同 ForceUpdateDialog 滚动区渐隐写法，底色换面板衬底；
                        // 滚到底/短内容不画，免留一条色带）。
                        if (bodyScroll.canScrollForward) Box(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(28.dp)
                                .background(
                                    Brush.verticalGradient(
                                        colors = listOf(
                                            Color.Transparent,
                                            cs.surface.copy(alpha = 0.92f),
                                        ),
                                    )
                                )
                        )
                    }
                    Spacer(Modifier.height(18.dp))
                    BgGhostButton(
                        text = "关闭",
                        onClick = onClose,
                        modifier = Modifier.fillMaxWidth(),
                        height = 50.dp,
                    )
                }
            }
        }
    }
}
