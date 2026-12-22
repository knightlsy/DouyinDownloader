package com.knightlsy.douyin.ui.screen

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.knightlsy.douyin.BuildConfig
import com.knightlsy.douyin.ui.components.BgGhostButton
import com.knightlsy.douyin.ui.components.BgHair
import com.knightlsy.douyin.ui.components.BgSectionLabel
import com.knightlsy.douyin.ui.theme.BgRadius
import com.knightlsy.douyin.ui.theme.BgSpace
import com.knightlsy.douyin.ui.theme.LocalBgColors
import com.knightlsy.douyin.data.DailyUpdateGate
import com.knightlsy.douyin.data.ReleaseNotes
import com.knightlsy.douyin.data.UpdateChecker
import com.knightlsy.douyin.data.UpdateResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URL


private data class UpdateInfo(
    val hasUpdate: Boolean,
    val version: String = "",
    val downloadUrl: String = "",
    val releaseNotes: String = "",
    /** [releaseNotes] 里合并了几个版本的更新内容。>1 时界面上提示「含 N 个版本」。 */
    val notesVersionCount: Int = 1,
    /** 最后一次完成打包的日期（yyyy-MM-dd），取自 Release 的发布时间 */
    val packagedAt: String = "",
    /**
     * 检查失败的原因。null = 检查成功。
     *
     * 苹果规范 §16 反馈四分：错误必须以错误呈现。原来所有异常都被吞成
     * UpdateInfo(false)，断网/403 时弹窗标题是「已是最新版本」——
     * 把「我查不到」伪装成「你没问题」，用户会因此错过真实的更新。
     */
    val error: String? = null,
    /** 应用内下载校验用；为空表示该线路没提供，此时降级不校验。 */
    val sha256: String = "",
    val size: Long = 0L,
)

/** 把 GitHub 的 ISO 时间（2026-10-11T12:34:56Z）转成 2026-10-11 */
private fun formatPackagedAt(iso: String): String = try {
    java.time.OffsetDateTime.parse(iso).toLocalDate().toString()
} catch (_: Exception) {
    iso.take(10)
}

/**
 * 检查更新并取更新内容。
 *
 * 主路径是 GitHub 的 Release **列表**接口：它能一次拿到多个版本的 tag_name + body，
 * 跨版本升级时可以把「当前之后、最新之前（含）」的版本全部列出来。
 * 只问 /releases/latest 的话，用户从 1.15.0 升到 1.15.7 只能看到 1.15.7 改了什么，
 * 中间 1.15.1~1.15.6 全丢。
 *
 * 列表接口失败（国内匿名 API 常被限流 403、或直接不可达）时退回自有服务器那条路：
 * 它只给最新一版的 release_notes，显示单版本内容，但不整块失败。
 */
/**
 * 手动检查更新的线路。
 *
 * 自动 = GitHub 列表优先、失败退自有服务器（原行为）。
 * 线路一/二/三 = 只走这一条，失败就如实报失败，用户换一条再试。
 * 为什么要能手选：默认线路连不上时原来直接弹「检查失败」，用户没有
 * 任何自救手段，只能等。给三条独立线路，哪条通走哪条。
 */
private enum class CheckLine(val label: String, val desc: String, val probeUrl: String?) {
    AUTO("自动", "优先 GitHub，失败自动换自有服务器", null),
    LINE1("线路一", "自有服务器", UpdateChecker.SERVER_CHECK_URL),
    LINE2("线路二", "GitHub 直连", UpdateChecker.GITHUB_CHECK_URL),
    LINE3("线路三", "镜像加速", UpdateChecker.MIRROR_RELEASES_API),
}

private fun UpdateChecker.GithubReleaseInfo.toUpdateInfo(current: String) = UpdateInfo(
    hasUpdate = ReleaseNotes.compareVersions(latestVersion, current) > 0,
    version = latestVersion,
    downloadUrl = downloadUrl,
    releaseNotes = notes.text,
    notesVersionCount = notes.versionCount,
    packagedAt = publishedAt.let { if (it.isBlank()) "" else formatPackagedAt(it) },
    sha256 = sha256,
    size = size,
)

private suspend fun checkUpdate(
    context: Context,
    line: CheckLine = CheckLine.AUTO,
): UpdateInfo = withContext(Dispatchers.IO) {
    val current = BuildConfig.VERSION_NAME
    val checker = UpdateChecker(context)

    fun failed() = UpdateInfo(
        hasUpdate = false,
        error = "「${line.label}·${line.desc}」连不上。可以换一条线路再试，或稍后重试。",
    )

    when (line) {
        CheckLine.LINE1 -> return@withContext checkFromServer() ?: failed()
        CheckLine.LINE2 -> return@withContext checker.fetchGithubReleases(current)
            ?.toUpdateInfo(current) ?: failed()
        CheckLine.LINE3 -> return@withContext checker.fetchGithubReleases(
            current, UpdateChecker.MIRROR_RELEASES_API
        )?.toUpdateInfo(current) ?: failed()
        CheckLine.AUTO -> Unit
    }

    val github = checker.fetchGithubReleases(current)
    if (github != null) return@withContext github.toUpdateInfo(current)

    android.util.Log.w("AboutScreen", "GitHub releases list unavailable, fallback to server")
    checkFromServer() ?: failed()
}

/**
 * 自有服务器的 /api/check-update。
 *
 * 返回体形如：
 * {"has_update":true,"version":"1.14.23","download_url":"...","sha256":"...",
 *  "size":11648283,"release_notes":"更新内容：...","published_at":"2026-11-29T13:54:15Z"}
 *
 * 用 org.json 解析而不是正则：body 里有大量换行和中文标点，
 * 正则处理转义容易漏（GitHub 那份就是这么丢的）。
 */
private fun checkFromServer(): UpdateInfo? = try {
    val url = URL("${UpdateChecker.API_URL}/api/check-update")
    val conn = url.openConnection() as java.net.HttpURLConnection
    conn.connectTimeout = 8_000
    conn.readTimeout = 8_000
    conn.setRequestProperty("User-Agent", "DouyinDownloader-Android")
    val json = try {
        conn.inputStream.use { it.bufferedReader().readText() }
    } finally {
        conn.disconnect()
    }

    val obj = org.json.JSONObject(json)
    val version = obj.optString("version")
    if (version.isBlank()) {
        null
    } else {
        UpdateInfo(
            // 服务器说 has_update 也未必真的更新（缓存/回滚可能返回旧版号），
            // 再比一次版本号，避免把「装回旧版」当成更新推给用户。
            hasUpdate = obj.optBoolean("has_update") &&
                ReleaseNotes.compareVersions(version, BuildConfig.VERSION_NAME) > 0,
            version = version,
            downloadUrl = obj.optString("download_url"),
            // 这条路只有最新一版的内容。仍然过一遍 markdown 清理，
            // 保证和 GitHub 那条路显示出来的格式是同一套。
            releaseNotes = ReleaseNotes.toPlainText(obj.optString("release_notes")),
            sha256 = obj.optString("sha256"),
            size = obj.optLong("size"),
            packagedAt = obj.optString("published_at").let {
                if (it.isBlank()) "" else formatPackagedAt(it)
            }
        )
    }
} catch (e: Exception) {
    android.util.Log.w("AboutScreen", "server check failed: ${e.message?.take(60)}")
    null
}

/**
 * 关于页。
 *
 * 内容一项没删：软件信息、10 项技术架构、8 项功能特性、开源信息、更新检查。
 * 但把旧版的「图标 + 卡片 + 分组标题」全部拆掉，换成
 * 「等宽小节标签 + 细线 + 左边标签右边值」的排版。
 *
 * 旧版每个技术项都配一个 Material 图标（Cloud / Storage / AccountTree…），
 * 10 个图标各有各的语义，读者反而要逐个辨认。现在只用文字对齐，
 * 扫一眼就能读完 —— 这是「关于」页，信息密度比装饰重要。
 */
@Composable
fun AboutScreen() {
    val c = LocalBgColors.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val githubUrl = "https://github.com/knightlsy/DouyinDownloader"

    var showUpdateDialog by remember { mutableStateOf(false) }
    var showLinePicker by remember { mutableStateOf(false) }
    var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
    var isChecking by remember { mutableStateOf(false) }
    var lastLine by remember { mutableStateOf(CheckLine.AUTO) }
    // 线路延迟：null=没测过，-1=不通，>=0 为毫秒
    var latencies by remember { mutableStateOf<Map<CheckLine, Long?>>(emptyMap()) }
    var isProbing by remember { mutableStateOf(false) }

    fun runProbe() {
        scope.launch {
            isProbing = true
            val checker = UpdateChecker(context)
            latencies = coroutineScope {
                CheckLine.values().filter { it.probeUrl != null }.map { line ->
                    async { line to checker.probeLatencyMs(line.probeUrl!!) }
                }.awaitAll().toMap()
            }
            isProbing = false
        }
    }

    // 检查动作抽成一个本地函数：线路选择和失败弹窗里的「换线路」共用同一条路径，
    // 保证重试走的就是首次检查的逻辑，不会出现两条实现漂移。
    fun runCheck(line: CheckLine) {
        lastLine = line
        scope.launch {
            isChecking = true
            val info = checkUpdate(context, line)
            isChecking = false
            updateInfo = info
            showUpdateDialog = true
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            // 不铺纸色：Theme 已经铺过底，这里再铺一层会把壁纸层整个盖住
            // （这就是「背景功能开了没效果」的根因 —— 跟壁纸读不到无关）
    ) {
        // 顶部通宽实线已去掉：Tab 栏自带玻璃底和边框，不需要再压一条硬边

        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = BgSpace.gutter)
        ) {
            Spacer(Modifier.height(22.dp))

            // 应用标记
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(c.accent)
                )
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(
                        text = "抖音下载器",
                        style = MaterialTheme.typography.headlineMedium,
                        color = c.ink,
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = "无水印 · 图集下载",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        letterSpacing = 1.4.sp,
                        color = c.ink3,
                    )
                }
            }

            Spacer(Modifier.height(26.dp))
            BgSectionLabel("软件信息")
            Spacer(Modifier.height(6.dp))
            BgHair()

            KVRow("软件名称", "抖音视频无水印下载器")
            KVRow("作者", "Knightlsy")
            KVRow("版本", "v${BuildConfig.VERSION_NAME}")
            KVRow("开源协议", "MIT License")

            Spacer(Modifier.height(6.dp))
            BgGhostButton(
                text = if (isChecking) "正在检查…" else "检查更新",
                enabled = !isChecking,
                onClick = { showLinePicker = true },
            )

            Spacer(Modifier.height(26.dp))
            BgSectionLabel("技术架构")
            Spacer(Modifier.height(6.dp))
            BgHair()

            KVRow("开发语言", "Kotlin")
            KVRow("UI 框架", "Jetpack Compose")
            KVRow("设计规范", "Material Design 3")
            KVRow("网络库", "OkHttp3")
            KVRow("JSON 解析", "Gson")
            KVRow("图片加载", "Coil")
            KVRow("视频播放", "Media3 ExoPlayer")
            KVRow("异步处理", "Kotlin Coroutines")
            KVRow("状态管理", "StateFlow")
            KVRow("本地数据库", "Room")

            Spacer(Modifier.height(26.dp))
            BgSectionLabel("功能特性", accent = "· 8 项")
            Spacer(Modifier.height(6.dp))
            BgHair()

            listOf(
                "无水印下载抖音视频",
                "支持图集批量下载",
                "自动解析短链接",
                "多线程并发下载",
                "断点续传与自动重试",
                "实时下载进度通知",
                "下载历史记录管理",
                "深色模式支持",
            ).forEachIndexed { i, t ->
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = (i + 1).toString().padStart(2, '0'),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.5.sp,
                        letterSpacing = 0.6.sp,
                        color = c.ink3,
                        modifier = Modifier.width(26.dp),
                    )
                    Text(t, fontSize = 13.sp, color = c.ink2)
                }
                if (i != 7) BgHair()
            }

            Spacer(Modifier.height(26.dp))
            BgSectionLabel("开源信息")
            Spacer(Modifier.height(6.dp))
            BgHair()

            KVRow("仓库地址", "github.com/knightlsy/DouyinDownloader")
            Spacer(Modifier.height(4.dp))
            BgGhostButton(
                text = "访问 GitHub 仓库",
                onClick = {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(githubUrl)))
                    }
                },
            )

            Spacer(Modifier.height(48.dp))
        }
    }

    /* ── 线路选择弹窗 ── */
    if (showLinePicker) {
        AlertDialog(
            onDismissRequest = { showLinePicker = false },
            containerColor = c.paper,
            shape = RoundedCornerShape(BgRadius.r2),
            title = {
                Text(
                    text = "选择检查线路",
                    style = MaterialTheme.typography.headlineSmall,
                    color = c.ink,
                )
            },
            text = {
                Column {
                    CheckLine.values().forEach { line ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showLinePicker = false
                                    runCheck(line)
                                }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = line.label,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = c.ink,
                                modifier = Modifier.width(64.dp),
                            )
                            Text(
                                text = line.desc,
                                fontSize = 12.5.sp,
                                color = c.ink2,
                                modifier = Modifier.weight(1f),
                            )
                            val ms = latencies[line]
                            if (line.probeUrl != null && latencies.containsKey(line)) {
                                Text(
                                    text = if (ms == null) "不通" else "${ms} ms",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    color = if (ms == null) c.ink3 else c.accent,
                                )
                            }
                        }
                        if (line != CheckLine.values().last()) BgHair()
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { runProbe() }, enabled = !isProbing) {
                    Text(if (isProbing) "测速中…" else "测速", color = c.accent)
                }
            },
            dismissButton = {
                TextButton(onClick = { showLinePicker = false }) {
                    Text("取消", color = c.ink3)
                }
            },
        )
    }

    /* ── 更新弹窗 ── */
    if (showUpdateDialog) {
        val info = updateInfo
        AlertDialog(
            onDismissRequest = { showUpdateDialog = false },
            containerColor = c.paper,
            shape = RoundedCornerShape(BgRadius.r2),
            title = {
                // 三态标题：有更新 / 已是最新 / 检查失败。
                // 检查失败绝不能显示「已是最新」——那是把错误伪装成正常结果。
                Text(
                    text = when {
                        info?.error != null -> "检查失败"
                        info?.hasUpdate == true -> "发现新版本"
                        else -> "已是最新版本"
                    },
                    style = MaterialTheme.typography.headlineSmall,
                    color = c.ink,
                )
            },
            text = {
                // 发布说明可能很长，这里必须可滚：AlertDialog 的 text 区
                // 超出屏幕时会被裁掉，用户看不到后面也不用想翻到下一页。
                Column(
                    Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    // 拿局部 val 再判空：`info?.error != null` 不会传播 smart cast，
                    // 直接 info.error 编译器未必认账。
                    val checkError = info?.error
                    if (checkError != null) {
                        // 错误态：显示失败原因，并给出换线路入口 ——
                        // 默认线路连不上时用户能自己换一条，不用干等。
                        Text(
                            text = checkError,
                            style = MaterialTheme.typography.bodyMedium,
                            color = c.ink2,
                        )
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = "换一条线路：",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = c.ink,
                        )
                        CheckLine.values().filter { it != lastLine }.forEach { line ->
                            TextButton(onClick = {
                                showUpdateDialog = false
                                runCheck(line)
                            }) {
                                Text("${line.label} · ${line.desc}", color = c.accent)
                            }
                        }
                    } else {
                        Text(
                            text = "当前版本: v${BuildConfig.VERSION_NAME}",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.5.sp,
                            color = c.ink3,
                        )
                        if (info != null && info.version.isNotBlank() && info.hasUpdate) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "最新版本: v${info.version}",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.5.sp,
                                color = c.ink3,
                            )
                        }
                        if (info != null && info.packagedAt.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "最后更新: ${info.packagedAt}",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.5.sp,
                                color = c.ink3,
                            )
                        }
                        // 已是最新版本时也要显示内容：用户点「检查更新」往往就是想确认
                        // 自己装的这版改了什么，或者核对是不是最新。
                        // 有更新时内容是「当前之后、最新之前（含）」的全部版本，
                        // 所以标题后面带上版本数，免得用户以为只有一版的改动。
                        if (info != null && info.releaseNotes.isNotBlank()) {
                            Spacer(Modifier.height(12.dp))
                            Text(
                                text = buildString {
                                    append(if (info.hasUpdate) "更新内容" else "本版更新内容")
                                    if (info.notesVersionCount > 1) {
                                        append("（含 ${info.notesVersionCount} 个版本）")
                                    }
                                    append("：")
                                },
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = c.ink
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                // 不再 take(600)：硬截断会让用户永远看不到后半段，
                                // 而且看不出是被截断的（没有省略提示）。靠上面的滚动区兜住。
                                text = info.releaseNotes,
                                fontSize = 11.5.sp,
                                lineHeight = 17.sp,
                                color = c.ink2,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                when {
                    // 失败态：主按钮是「重试」，走和首次检查同一条 runCheck 路径
                    info?.error != null -> {
                        TextButton(onClick = {
                            showUpdateDialog = false
                            runCheck(lastLine)
                        }) {
                            Text("重试本线路", color = c.accent)
                        }
                    }
                    info?.hasUpdate == true && info.downloadUrl.isNotBlank() -> {
                        // 应用内下载：把结果递给 ForceUpdateFlow，
                        // 复用它那条测速选线 → 下载 → 校验 → 安装的完整链路，
                        // 不再跳浏览器让用户自己找下载文件。
                        TextButton(onClick = {
                            showUpdateDialog = false
                            DailyUpdateGate.publish(
                                UpdateResult(
                                    hasUpdate = true,
                                    version = info.version,
                                    downloadUrl = info.downloadUrl,
                                    releaseNotes = info.releaseNotes,
                                    notesVersionCount = info.notesVersionCount,
                                    sha256 = info.sha256,
                                    size = info.size,
                                )
                            )
                        }) {
                            Text("应用内下载更新", color = c.accent)
                        }
                    }
                    else -> {
                        TextButton(onClick = { showUpdateDialog = false }) {
                            Text("确定", color = c.ink2)
                        }
                    }
                }
            },
            dismissButton = when {
                info?.error != null -> {
                    {
                        TextButton(onClick = { showUpdateDialog = false }) {
                            Text("关闭", color = c.ink3)
                        }
                    }
                }
                info?.hasUpdate == true -> {
                    {
                        TextButton(onClick = { showUpdateDialog = false }) {
                            Text("稍后", color = c.ink3)
                        }
                    }
                }
                else -> null
            },
        )
    }
}

/** 左边等宽标签、右边值的对齐行。 */
@Composable
private fun KVRow(label: String, value: String) {
    val c = LocalBgColors.current
    Row(
        Modifier.fillMaxWidth().padding(vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            letterSpacing = 0.6.sp,
            color = c.ink3,
        )
        Text(
            text = value,
            fontSize = 12.5.sp,
            color = c.ink,
            modifier = Modifier.padding(start = 16.dp),
        )
    }
    BgHair()
}
