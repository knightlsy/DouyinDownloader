package com.knightlsy.douyin.ui.screen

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
import com.knightlsy.douyin.data.UpdateChecker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URL


private data class UpdateInfo(
    val hasUpdate: Boolean,
    val version: String = "",
    val downloadUrl: String = "",
    val releaseNotes: String = "",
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
)

/** 把 GitHub 的 ISO 时间（2026-10-11T12:34:56Z）转成 2026-10-11 */
private fun formatPackagedAt(iso: String): String = try {
    java.time.OffsetDateTime.parse(iso).toLocalDate().toString()
} catch (_: Exception) {
    iso.take(10)
}

/**
 * 检查更新并取「本版更新内容」。
 *
 * 先问自有服务器，失败才回退 GitHub。这个顺序很重要：
 * GitHub 的匿名 API 在国内会被限流（实测 60 次/小时/IP，超了直接 403），
 * 而 403 的响应体里根本没有 body 字段 —— 老实现用正则去抠 body，
 * 匹配不到就得到空串，界面上「本版更新内容」整块消失，而且看不出原因。
 * 自有服务器的 release_notes 字段稳定可用，所以让它当第一优先级。
 */
private suspend fun checkUpdate(): UpdateInfo = withContext(Dispatchers.IO) {
    checkFromServer() ?: checkFromGithub()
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
                compareVersions(version, BuildConfig.VERSION_NAME) > 0,
            version = version,
            downloadUrl = obj.optString("download_url"),
            releaseNotes = obj.optString("release_notes"),
            packagedAt = obj.optString("published_at").let {
                if (it.isBlank()) "" else formatPackagedAt(it)
            }
        )
    }
} catch (e: Exception) {
    android.util.Log.w("AboutScreen", "server check failed: ${e.message?.take(60)}")
    null
}

/** 版本号逐段数值比较（1.14.10 > 1.14.9，字符串比较会反过来）。 */
private fun compareVersions(a: String, b: String): Int {
    val left = a.split('.').mapNotNull { it.toIntOrNull() }
    val right = b.split('.').mapNotNull { it.toIntOrNull() }
    for (i in 0 until maxOf(left.size, right.size)) {
        val l = left.getOrElse(i) { 0 }
        val r = right.getOrElse(i) { 0 }
        if (l != r) return l.compareTo(r)
    }
    return 0
}

/** GitHub 兜底。匿名访问经常 403，所以只当备用。 */
private suspend fun checkFromGithub(): UpdateInfo = withContext(Dispatchers.IO) {
    try {
        val url = URL("https://api.github.com/repos/knightlsy/DouyinDownloader/releases/latest")
        val conn = url.openConnection()
        conn.setRequestProperty("Accept", "application/vnd.github.v3+json")
        conn.setRequestProperty("User-Agent", "DouyinDownloader-Android")
        val json = conn.getInputStream().use { it.bufferedReader().readText() }

        val tagMatch = Regex(""""tag_name"\s*:\s*"(v[^"]+)""""").find(json)
        val version = tagMatch?.groupValues?.get(1)?.replace("v", "")
            ?: return@withContext UpdateInfo(
                hasUpdate = false,
                error = "检查失败：更新服务返回了无法解析的数据",
            )

        val downloadMatch = Regex(""""browser_download_url"\s*:\s*"([^"]*\.apk)"""").find(json)
        val downloadUrl = downloadMatch?.groupValues?.get(1) ?: ""

        val bodyMatch = Regex(""""body"\s*:\s*"((?:[^"\\]|\\.)*)"\s*[,}]""").find(json)
        val notes = bodyMatch?.groupValues?.get(1)?.replace("\\n", "\n")?.replace("\\\"", "\"") ?: ""

        // 打包时间：Release 的发布时间即最后一次打包成功的时刻
        val publishedMatch = Regex(""""published_at"\s*:\s*"([^"]+)"""").find(json)
        val packagedAt = publishedMatch?.groupValues?.get(1)?.let { formatPackagedAt(it) } ?: ""

        val currentVersion = BuildConfig.VERSION_NAME
        UpdateInfo(
            hasUpdate = version != currentVersion,
            version = version,
            downloadUrl = downloadUrl,
            releaseNotes = notes,
            packagedAt = packagedAt
        )
    } catch (e: Exception) {
        // 不再把失败吞成「已是最新」：错误要作为错误呈现（§16 反馈四分），
        // 由弹窗给出可重试的出口。
        android.util.Log.w("AboutScreen", "github check failed: ${e.message?.take(60)}")
        UpdateInfo(
            hasUpdate = false,
            error = "检查失败：网络不可用或更新服务暂时无法访问，请稍后重试",
        )
    }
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
    var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
    var isChecking by remember { mutableStateOf(false) }

    // 检查动作抽成一个本地函数：按钮和失败弹窗里的「重试」共用同一条路径，
    // 保证重试走的就是首次检查的逻辑，不会出现两条实现漂移。
    fun runCheck() {
        scope.launch {
            isChecking = true
            val info = checkUpdate()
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
                onClick = { runCheck() },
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
                        // 错误态：只显示失败原因，不掺版本号/更新内容，
                        // 「重试」按钮在下方 confirmButton 里。
                        Text(
                            text = checkError,
                            style = MaterialTheme.typography.bodyMedium,
                            color = c.ink2,
                        )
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
                        // 这里 releaseNotes 来自 latest Release 的 body，无更新时它正是「本版内容」。
                        if (info != null && info.releaseNotes.isNotBlank()) {
                            Spacer(Modifier.height(12.dp))
                            Text(
                                text = if (info.hasUpdate) "更新内容：" else "本版更新内容：",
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
                            runCheck()
                        }) {
                            Text("重试", color = c.accent)
                        }
                    }
                    info?.hasUpdate == true && info.downloadUrl.isNotBlank() -> {
                        TextButton(onClick = {
                            showUpdateDialog = false
                            runCatching {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(info.downloadUrl))
                                )
                            }
                        }) {
                            Text("下载更新", color = c.accent)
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
