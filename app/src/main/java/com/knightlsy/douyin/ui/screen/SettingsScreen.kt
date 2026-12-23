package com.knightlsy.douyin.ui.screen

import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.knightlsy.douyin.BuildConfig
import com.knightlsy.douyin.data.BackupTransfer
import com.knightlsy.douyin.data.DownloadSettings
import com.knightlsy.douyin.data.LogStore
import com.knightlsy.douyin.data.MobilePolicy
import com.knightlsy.douyin.data.NamingTemplate
import com.knightlsy.douyin.data.SaveQuality
import com.knightlsy.douyin.data.ThemeMode
import com.knightlsy.douyin.data.UpdateChecker
import com.knightlsy.douyin.ui.components.BgGlassTier
import com.knightlsy.douyin.ui.components.BgSegmented
import com.knightlsy.douyin.ui.components.bgGlassSurface
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.theme.BgMotion
import com.knightlsy.douyin.ui.theme.BgSpace
import com.knightlsy.douyin.ui.theme.LocalThemeReveal
import com.knightlsy.douyin.ui.theme.REDUCED_MOTION_MS
import com.knightlsy.douyin.ui.theme.rememberReducedMotion
import com.zz.douyin.FilterPreferences
import com.zz.douyin.SparkPreferences
import com.zz.douyin.XposedServiceBridge
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 设置页（静谧液态玻璃 + 编辑排版）。
 *
 * 分组：下载 / 外观 / 模块 / 数据 / 其他。子组一律平滑向下展开
 * （[ExpandGroup] + [StaggerItem] 依次浮现），不做死板跳变。
 * 颜色只走 MaterialTheme.colorScheme 语义色 + Bg* 组件，
 * 唯一彩色是绿色状态点 [StatusGreen] 与危险操作的 error 色。
 *
 * 两处画质是两件事，不共用键：
 * - 下载组「保存画质」= 应用内下载档位，与首页同值：
 *   DownloadSettings.saveQuality()，键 download_settings/save_quality，
 *   值 auto / max / 1080 / 720 / 480，默认 max。
 * - 模块组「指定画质」= 抖音内播放+下载：远程偏好
 *   content_filter / [FilterPreferences.KEY_VIDEO_QUALITY]，
 *   值 auto / max / 1080 / 720 / 540。
 */
private val StatusGreen = Color(0xFF22B573)

@Composable
fun SettingsScreen(
    themeMode: ThemeMode,
    onCycleTheme: () -> Unit,
    onNavigateToLogs: () -> Unit,
    onNavigateToAbout: () -> Unit,
    onNavigateToSpark: () -> Unit = {},
    wallpaperMood: Boolean = false,
    onWallpaperMoodChange: (Boolean) -> Unit = {},
    accentFromWallpaper: Boolean = false,
    wallpaperDiag: String = "",
    hasCustomBackdrop: Boolean = false,
    onPickBackdrop: (Uri) -> Unit = {},
    onClearBackdrop: () -> Unit = {},
    onAccentFromWallpaperChange: (Boolean) -> Unit = {},
    onSelectTheme: (ThemeMode) -> Unit = { target ->
        var cursor = themeMode
        while (cursor != target) {
            cursor = when (cursor) {
                ThemeMode.SYSTEM -> ThemeMode.LIGHT
                ThemeMode.LIGHT -> ThemeMode.DARK
                ThemeMode.DARK -> ThemeMode.SYSTEM
            }
            onCycleTheme()
        }
    },
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    /* 远程偏好（content_filter / spark）必须经 XposedService 拿，
     * 不能自己 getSharedPreferences —— hook 读的是 LSPosed 管理的
     * 那一份，写本地 XML 开关能拨但 hook 永远读不到且不报错。
     * 未连接时 prefs() 为 null，相关行置灰，不让用户拨空开关。 */
    var bridgeConnected by remember { mutableStateOf(XposedServiceBridge.isConnected()) }
    var moduleEnabled by remember { mutableStateOf(false) }
    var moduleKnown by remember { mutableStateOf(false) }
    var immersiveEnabled by remember { mutableStateOf(true) }
    var skipAds by remember { mutableStateOf(FilterPreferences.DEFAULT_SKIP_ADS) }
    var skipImages by remember { mutableStateOf(FilterPreferences.DEFAULT_SKIP_IMAGES) }
    var skipLives by remember { mutableStateOf(FilterPreferences.DEFAULT_SKIP_LIVES) }
    var blockDoubleTap by remember { mutableStateOf(false) }
    var videoKeywordText by remember { mutableStateOf("") }
    var keywordDraft by remember { mutableStateOf("") }
    var showDanmaku by remember { mutableStateOf(FilterPreferences.DEFAULT_SHOW_DANMAKU) }
    var autoNextOnComplete by remember {
        mutableStateOf(FilterPreferences.DEFAULT_AUTO_NEXT_ON_COMPLETE)
    }
    var autoSkipOnError by remember {
        mutableStateOf(FilterPreferences.DEFAULT_AUTO_SKIP_ON_ERROR)
    }
    var doubleTapComments by remember { mutableStateOf(false) }
    var hideFluxComponents by remember {
        mutableStateOf(FilterPreferences.DEFAULT_HIDE_FLUX_COMPONENTS)
    }
    var commentDownload by remember {
        mutableStateOf(FilterPreferences.DEFAULT_COMMENT_DOWNLOAD)
    }
    var videoQuality by remember { mutableStateOf(FilterPreferences.DEFAULT_VIDEO_QUALITY) }
    var qualityDialogOpen by remember { mutableStateOf(false) }
    var sparkEnabled by remember { mutableStateOf(false) }
    var clearBackdropDialogOpen by remember { mutableStateOf(false) }
    var cacheDialogOpen by remember { mutableStateOf(false) }
    var cacheSizeBytes by remember { mutableStateOf<Long?>(null) }

    var downloadMoreOpen by remember { mutableStateOf(false) }
    var playbackOpen by remember { mutableStateOf(false) }
    var filterOpen by remember { mutableStateOf(false) }

    var checkingUpdate by remember { mutableStateOf(false) }
    var updateStatus by remember { mutableStateOf<String?>(null) }
    var updateAvailable by remember { mutableStateOf(false) }

    fun refreshCacheSize() {
        scope.launch(Dispatchers.IO) {
            val size = cacheDirs(context).sumOf { dirSize(it) }
            withContext(Dispatchers.Main) { cacheSizeBytes = size }
        }
    }
    LaunchedEffect(Unit) { refreshCacheSize() }

    val downloadSettings = remember { DownloadSettings(context) }

    fun syncDownloadRemote(showToast: Boolean) {
        val prefs = XposedServiceBridge.prefs()
        if (prefs == null) {
            if (showToast) {
                Toast.makeText(
                    context,
                    "已保存；模块未连接，抖音内下载暂未同步",
                    Toast.LENGTH_LONG,
                ).show()
            }
            return
        }
        val ok = try {
            prefs.edit()
                .putString(FilterPreferences.KEY_DOWNLOAD_NAMING, downloadSettings.naming().name)
                .putString(FilterPreferences.KEY_ALBUM_NAME, downloadSettings.albumName())
                .commit()
        } catch (_: Throwable) {
            false
        }
        if (showToast && !ok) {
            Toast.makeText(context, "已保存；同步到抖音内下载失败", Toast.LENGTH_LONG).show()
        }
    }

    fun reloadModulePrefs() {
        scope.launch(Dispatchers.IO) {
            val conn = XposedServiceBridge.isConnected()
            val prefs = XposedServiceBridge.prefs()
            val mEnabled = prefs?.let { FilterPreferences.readModuleEnabled(it) }
            val iEnabled = prefs?.let { FilterPreferences.readImmersiveEnabled(it) }
            val values = prefs?.let { FilterPreferences.read(it) }
            val bdt = prefs?.let { FilterPreferences.readBlockDoubleTap(it) }
            val sd = prefs?.let { FilterPreferences.readShowDanmaku(it) }
            val anc = prefs?.let { FilterPreferences.readAutoNextOnComplete(it) }
            val ase = prefs?.let { FilterPreferences.readAutoSkipOnError(it) }
            val dtc = prefs?.let { FilterPreferences.readDoubleTapComments(it) }
            val hfc = prefs?.let { FilterPreferences.readHideFluxComponents(it) }
            val cdl = prefs?.let { FilterPreferences.readCommentDownload(it) }
            val vq = prefs?.let { FilterPreferences.readVideoQuality(it) }
            val sparkPrefs = XposedServiceBridge.prefs(SparkPreferences.NAME)
            val sEnabled = sparkPrefs?.getBoolean(SparkPreferences.KEY_ENABLED, false)
            withContext(Dispatchers.Main) {
                bridgeConnected = conn
                if (mEnabled != null) {
                    moduleEnabled = mEnabled
                    moduleKnown = true
                    iEnabled?.let { immersiveEnabled = it }
                    values?.let {
                        skipAds = it.skipAds
                        skipImages = it.skipImages
                        skipLives = it.skipLives
                        videoKeywordText = it.keywordText
                    }
                    bdt?.let { blockDoubleTap = it }
                    sd?.let { showDanmaku = it }
                    anc?.let { autoNextOnComplete = it }
                    ase?.let { autoSkipOnError = it }
                    dtc?.let { doubleTapComments = it }
                    hfc?.let { hideFluxComponents = it }
                    cdl?.let { commentDownload = it }
                    vq?.let { videoQuality = it }
                    syncDownloadRemote(showToast = false)
                }
                sEnabled?.let { sparkEnabled = it }
            }
        }
    }
    LaunchedEffect(Unit) { reloadModulePrefs() }
    DisposableEffect(Unit) {
        val listener = Runnable { reloadModulePrefs() }
        XposedServiceBridge.addListener(listener)
        onDispose { XposedServiceBridge.removeListener(listener) }
    }

    /* 远程偏好写入统一 commit + 失败回滚 + Toast。 */
    fun commitRemotePref(
        prefsName: String?,
        edit: (SharedPreferences.Editor) -> SharedPreferences.Editor,
        onRollback: () -> Unit,
    ): Boolean {
        val prefs = if (prefsName == null) {
            XposedServiceBridge.prefs()
        } else {
            XposedServiceBridge.prefs(prefsName)
        }
        if (prefs == null) {
            onRollback()
            Toast.makeText(context, "模块未连接，未保存", Toast.LENGTH_SHORT).show()
            return false
        }
        val ok = try {
            edit(prefs.edit()).commit()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
        if (!ok) {
            onRollback()
            Toast.makeText(context, "保存失败，已恢复原来的设置", Toast.LENGTH_SHORT).show()
        }
        return ok
    }

    fun writeModulePref(key: String, value: Boolean, onRollback: () -> Unit): Boolean =
        commitRemotePref(null, { it.putBoolean(key, value) }, onRollback)

    fun writeModulePrefs(pairs: List<Pair<String, Boolean>>, onRollback: () -> Unit): Boolean =
        commitRemotePref(
            null,
            { editor -> pairs.fold(editor) { acc, (k, v) -> acc.putBoolean(k, v) } },
            onRollback,
        )

    fun writeModulePrefString(key: String, value: String, onRollback: () -> Unit): Boolean =
        commitRemotePref(null, { it.putString(key, value) }, onRollback)

    fun writeSparkEnabled(enabled: Boolean) {
        val previous = sparkEnabled
        val ok = commitRemotePref(
            SparkPreferences.NAME,
            { it.putBoolean(SparkPreferences.KEY_ENABLED, enabled) },
            onRollback = { sparkEnabled = previous },
        )
        if (ok) sparkEnabled = enabled
    }

    var namingTemplate by remember { mutableStateOf(downloadSettings.naming()) }
    var albumName by remember { mutableStateOf(downloadSettings.albumName()) }
    var concurrency by remember { mutableStateOf(downloadSettings.concurrency()) }
    var mobilePolicy by remember { mutableStateOf(downloadSettings.mobilePolicy()) }
    var autoParseClipboard by remember { mutableStateOf(downloadSettings.autoParseClipboard()) }
    var shareAutoDownload by remember { mutableStateOf(downloadSettings.shareAutoDownload()) }
    var saveQuality by remember { mutableStateOf(downloadSettings.saveQuality()) }
    var saveQualityDialogOpen by remember { mutableStateOf(false) }
    var namingDialogOpen by remember { mutableStateOf(false) }
    var albumDialogOpen by remember { mutableStateOf(false) }
    var albumDraft by remember { mutableStateOf("") }

    fun refreshDownloadStates() {
        namingTemplate = downloadSettings.naming()
        albumName = downloadSettings.albumName()
        concurrency = downloadSettings.concurrency()
        mobilePolicy = downloadSettings.mobilePolicy()
        autoParseClipboard = downloadSettings.autoParseClipboard()
        shareAutoDownload = downloadSettings.shareAutoDownload()
        saveQuality = downloadSettings.saveQuality()
    }

    var pendingExportKind by remember { mutableStateOf("history") }
    var pendingImportKind by remember { mutableStateOf("history") }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val kind = pendingExportKind
        scope.launch(Dispatchers.IO) {
            val result = runCatching {
                val json = if (kind == "history") {
                    BackupTransfer.exportHistory(context)
                } else {
                    BackupTransfer.exportSettings(context)
                }
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(json.toByteArray(Charsets.UTF_8))
                } ?: error("打不开目标文件")
            }
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    context,
                    if (result.isSuccess) {
                        if (kind == "history") "历史记录已导出" else "设置已导出"
                    } else {
                        "导出失败：${result.exceptionOrNull()?.message ?: "未知错误"}"
                    },
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val kind = pendingImportKind
        scope.launch(Dispatchers.IO) {
            val result = runCatching {
                val json = context.contentResolver.openInputStream(uri)?.use { input ->
                    input.readBytes().toString(Charsets.UTF_8)
                } ?: error("打不开所选文件")
                if (kind == "history") {
                    BackupTransfer.importHistory(context, json)
                } else {
                    BackupTransfer.importSettings(context, json)
                }
            }
            withContext(Dispatchers.Main) {
                result.fold(
                    onSuccess = { r ->
                        if (kind == "settings") {
                            r.themeMode?.let { onSelectTheme(it) }
                            refreshDownloadStates()
                            reloadModulePrefs()
                        }
                        val base = if (kind == "history") {
                            "已导入 ${r.imported} 条历史" +
                                if (r.skipped > 0) "，跳过 ${r.skipped} 条无效记录" else ""
                        } else {
                            "设置已导入" +
                                if (r.remoteApplied) "" else "（模块未连接，抖音内设置未应用）"
                        }
                        Toast.makeText(context, base, Toast.LENGTH_LONG).show()
                    },
                    onFailure = { e ->
                        Toast.makeText(
                            context,
                            "导入失败：${e.message ?: "文件格式不对"}",
                            Toast.LENGTH_LONG,
                        ).show()
                    },
                )
            }
        }
    }

    fun normalizeKeywords(raw: String): String =
        raw.replace("，", ",").replace("、", ",").replace("；", ",")

    fun qualityLabel(value: String): String = when (value) {
        FilterPreferences.QUALITY_AUTO -> "跟随抖音"
        FilterPreferences.QUALITY_MAX -> "最高可用"
        else -> "${value}P"
    }

    val moduleEditable = bridgeConnected && moduleEnabled
    // 未连接时子项置灰预览；已连接未启用时收起，打开开关平滑展开
    val moduleExpanded = moduleEnabled || !bridgeConnected

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = BgSpace.gutter)
            .padding(top = 10.dp, bottom = 40.dp)
    ) {
        // ── 大标题 + 副标题（样机 scr-settings）──
        Text(
            text = "设置",
            fontSize = 32.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = (-0.8).sp,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = "下载、外观与模块功能",
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // ── 下载 ──
        GroupLabel("下载")
        SettingsCard {
            NavRow(
                title = "保存画质",
                value = saveQuality.label,
                onClick = { saveQualityDialogOpen = true },
            )
            RowDivider()
            SwitchRow(
                title = "自动粘贴链接",
                description = "打开应用发现剪贴板有抖音链接时直接解析",
                checked = autoParseClipboard,
                onChange = { want ->
                    autoParseClipboard = want
                    downloadSettings.setAutoParseClipboard(want)
                },
            )
            RowDivider()
            // 无后端开关：下载始终落相册目录，这里只如实显示状态，不做假开关
            NavRow(
                title = "保存到相册",
                value = albumName,
                description = "始终保存",
                onClick = {
                    albumDraft = albumName
                    albumDialogOpen = true
                },
            )
            RowDivider()
            SwitchRow(
                title = "分享即下载",
                description = "从抖音分享到本应用后，解析成功直接下载",
                checked = shareAutoDownload,
                onChange = { want ->
                    shareAutoDownload = want
                    downloadSettings.setShareAutoDownload(want)
                },
            )
            RowDivider()
            ExpandHeaderRow(
                title = "更多下载设置",
                description = "并发、网络、命名、相册名",
                expanded = downloadMoreOpen,
                onToggle = { downloadMoreOpen = !downloadMoreOpen },
            )
            ExpandGroup(visible = downloadMoreOpen) {
                StaggerItem(0, downloadMoreOpen) {
                    SegmentedRow(
                        title = "同时下载",
                        options = listOf("2", "5", "8"),
                        selectedIndex = when (concurrency) {
                            2 -> 0
                            8 -> 2
                            else -> 1
                        },
                        enabled = true,
                        onSelect = { index ->
                            val value = listOf(2, 5, 8)[index]
                            concurrency = value
                            downloadSettings.setConcurrency(value)
                        },
                    )
                }
                StaggerItem(1, downloadMoreOpen) {
                    SegmentedRow(
                        title = "移动网络下载",
                        options = listOf("允许", "询问", "仅 WiFi"),
                        selectedIndex = when (mobilePolicy) {
                            MobilePolicy.ALLOW -> 0
                            MobilePolicy.WARN -> 1
                            MobilePolicy.WIFI_ONLY -> 2
                        },
                        enabled = true,
                        onSelect = { index ->
                            val policy = listOf(
                                MobilePolicy.ALLOW,
                                MobilePolicy.WARN,
                                MobilePolicy.WIFI_ONLY,
                            )[index]
                            mobilePolicy = policy
                            downloadSettings.setMobilePolicy(policy)
                        },
                    )
                }
                StaggerItem(2, downloadMoreOpen) {
                    NavRow(
                        title = "文件命名",
                        value = when (namingTemplate) {
                            NamingTemplate.CLASSIC -> "经典"
                            NamingTemplate.AUTHOR_TITLE -> "作者+标题"
                            NamingTemplate.TITLE -> "标题"
                            NamingTemplate.AUTHOR_ID -> "作者+ID"
                        },
                        onClick = { namingDialogOpen = true },
                    )
                }
                StaggerItem(3, downloadMoreOpen) {
                    NavRow(
                        title = "相册名",
                        value = albumName,
                        onClick = {
                            albumDraft = albumName
                            albumDialogOpen = true
                        },
                    )
                }
            }
        }

        // ── 外观 ──
        GroupLabel("外观")
        SettingsCard {
            Column(Modifier.padding(vertical = 14.dp)) {
                RowTitle("主题")
                Spacer(Modifier.height(11.dp))
                ThemeSegmented(selected = themeMode, onSelect = onSelectTheme)
            }
            RowDivider()
            val picker = rememberLauncherForActivityResult(
                ActivityResultContracts.PickVisualMedia()
            ) { uri -> if (uri != null) onPickBackdrop(uri) }
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .pressable(onClick = {
                        picker.launch(
                            androidx.activity.result.PickVisualMediaRequest(
                                ActivityResultContracts.PickVisualMedia.ImageOnly
                            )
                        )
                    })
                    .padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    RowTitle("自定义背景")
                    Spacer(Modifier.height(3.dp))
                    RowSub(if (hasCustomBackdrop) "已设置" else "从相册选择")
                }
                if (hasCustomBackdrop) {
                    Box(
                        Modifier
                            .heightIn(min = 44.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .pressable(onClick = { clearBackdropDialogOpen = true })
                            .padding(horizontal = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "清除",
                            fontSize = 12.5.sp,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                Text(
                    "选择",
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(2.dp))
                Chevron()
            }
            // 诊断行：成功不显示，失败只给人话（原始异常不进 UI）；
            // 容器常驻，出现/消失走 animateContentSize 不跳变。
            Box(Modifier.animateContentSize()) {
                wallpaperDiagDisplay(wallpaperDiag)?.let { diagText ->
                    Text(
                        diagText,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(bottom = 10.dp),
                    )
                }
            }
            RowDivider()
            SwitchRow(
                title = "壁纸氛围",
                description = null,
                checked = wallpaperMood,
                onChange = onWallpaperMoodChange,
            )
            RowDivider()
            SwitchRow(
                title = "强调色跟随背景",
                description = null,
                checked = accentFromWallpaper,
                onChange = onAccentFromWallpaperChange,
            )
        }

        // ── 模块 ──
        GroupLabel("模块")
        SettingsCard {
            Row(
                Modifier.padding(top = 14.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(
                            if (bridgeConnected) StatusGreen
                            else MaterialTheme.colorScheme.outlineVariant
                        )
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (bridgeConnected) "模块已连接" else "模块未连接",
                    fontSize = 12.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            ExpandGroup(visible = !bridgeConnected || !moduleEnabled) {
                Text(
                    if (!bridgeConnected) {
                        "在 LSPosed 里启用本应用，作用域勾选抖音，重启抖音后连接。"
                    } else {
                        "打开后重启抖音生效。"
                    },
                    fontSize = 11.5.sp,
                    lineHeight = 17.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp, bottom = 6.dp),
                )
            }
            SwitchRow(
                title = "启用模块功能",
                description = when {
                    !bridgeConnected -> "长按、分享面板、评论入口"
                    !moduleKnown -> "正在读取…"
                    moduleEnabled -> "已启用"
                    else -> "已停用"
                },
                checked = moduleEnabled,
                enabled = bridgeConnected,
                onChange = { enabled ->
                    val previous = moduleEnabled
                    moduleEnabled = enabled
                    writeModulePref(
                        FilterPreferences.KEY_MODULE_ENABLED,
                        enabled,
                        onRollback = { moduleEnabled = previous },
                    )
                },
            )
            ExpandGroup(visible = moduleExpanded) {
                StaggerItem(0, moduleExpanded) {
                    Column {
                        RowDivider()
                        NavRow(
                            title = "续火花",
                            value = if (sparkEnabled) "已开启" else "未开启",
                            description = null,
                            onClick = onNavigateToSpark,
                        )
                        SwitchRow(
                            title = "续火花总开关",
                            description = null,
                            nested = true,
                            checked = sparkEnabled,
                            enabled = moduleEditable,
                            onChange = { enabled -> writeSparkEnabled(enabled) },
                        )
                    }
                }
                StaggerItem(1, moduleExpanded) {
                    Column {
                        RowDivider()
                        ExpandHeaderRow(
                            enabled = moduleEditable,
                            title = "播放页精简",
                            description = when {
                                immersiveEnabled -> "沉浸式"
                                hideFluxComponents -> "精简组件"
                                else -> "关"
                            },
                            expanded = playbackOpen,
                            onToggle = { playbackOpen = !playbackOpen },
                        )
                        ExpandGroup(visible = playbackOpen) {
                            StaggerItem(0, playbackOpen) {
                                SegmentedRow(
                                    title = "模式",
                                    options = listOf("关", "精简组件", "沉浸式"),
                                    selectedIndex = when {
                                        immersiveEnabled -> 2
                                        hideFluxComponents -> 1
                                        else -> 0
                                    },
                                    enabled = moduleEditable,
                                    onSelect = { index ->
                                        val prevImmersive = immersiveEnabled
                                        val prevHide = hideFluxComponents
                                        immersiveEnabled = index == 2
                                        hideFluxComponents = index == 1
                                        writeModulePrefs(
                                            listOf(
                                                FilterPreferences.KEY_IMMERSIVE_ENABLED to
                                                    immersiveEnabled,
                                                FilterPreferences.KEY_HIDE_FLUX_COMPONENTS to
                                                    hideFluxComponents,
                                            ),
                                            onRollback = {
                                                immersiveEnabled = prevImmersive
                                                hideFluxComponents = prevHide
                                            },
                                        )
                                    },
                                )
                            }
                            StaggerItem(1, playbackOpen) {
                                SwitchRow(
                                    title = "沉浸式保留弹幕",
                                    description = null,
                                    nested = true,
                                    checked = showDanmaku,
                                    enabled = moduleEditable && immersiveEnabled,
                                    onChange = { enabled ->
                                        val previous = showDanmaku
                                        showDanmaku = enabled
                                        writeModulePref(
                                            FilterPreferences.KEY_SHOW_DANMAKU,
                                            enabled,
                                            onRollback = { showDanmaku = previous },
                                        )
                                    },
                                )
                            }
                            StaggerItem(2, playbackOpen) {
                                SwitchRow(
                                    title = "精简组件",
                                    description = "隐藏点赞、标题、音乐封面 · 需重启抖音",
                                    nested = true,
                                    checked = hideFluxComponents,
                                    enabled = moduleEditable,
                                    onChange = { enabled ->
                                        val prevImmersive = immersiveEnabled
                                        val prevHide = hideFluxComponents
                                        hideFluxComponents = enabled
                                        if (enabled) immersiveEnabled = false
                                        writeModulePrefs(
                                            listOf(
                                                FilterPreferences.KEY_IMMERSIVE_ENABLED to
                                                    immersiveEnabled,
                                                FilterPreferences.KEY_HIDE_FLUX_COMPONENTS to
                                                    hideFluxComponents,
                                            ),
                                            onRollback = {
                                                immersiveEnabled = prevImmersive
                                                hideFluxComponents = prevHide
                                            },
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
                StaggerItem(2, moduleExpanded) {
                    Column {
                        RowDivider()
                        SegmentedRow(
                            title = "双击行为",
                            options = listOf("默认", "防误触", "进评论"),
                            selectedIndex = when {
                                doubleTapComments -> 2
                                blockDoubleTap -> 1
                                else -> 0
                            },
                            enabled = moduleEditable,
                            onSelect = { index ->
                                val prevBlock = blockDoubleTap
                                val prevComments = doubleTapComments
                                blockDoubleTap = index == 1
                                doubleTapComments = index == 2
                                writeModulePrefs(
                                    listOf(
                                        FilterPreferences.KEY_BLOCK_DOUBLE_TAP to blockDoubleTap,
                                        FilterPreferences.KEY_DOUBLE_TAP_COMMENTS to
                                            doubleTapComments,
                                    ),
                                    onRollback = {
                                        blockDoubleTap = prevBlock
                                        doubleTapComments = prevComments
                                    },
                                )
                            },
                        )
                    }
                }
                StaggerItem(3, moduleExpanded) {
                    Column {
                        RowDivider()
                        SwitchRow(
                            title = "播完自动下一条",
                            description = null,
                            checked = autoNextOnComplete,
                            enabled = moduleEditable,
                            onChange = { enabled ->
                                val previous = autoNextOnComplete
                                autoNextOnComplete = enabled
                                writeModulePref(
                                    FilterPreferences.KEY_AUTO_NEXT_ON_COMPLETE,
                                    enabled,
                                    onRollback = { autoNextOnComplete = previous },
                                )
                            },
                        )
                        RowDivider()
                        SwitchRow(
                            title = "播放出错自动跳过",
                            description = null,
                            checked = autoSkipOnError,
                            enabled = moduleEditable,
                            onChange = { enabled ->
                                val previous = autoSkipOnError
                                autoSkipOnError = enabled
                                writeModulePref(
                                    FilterPreferences.KEY_AUTO_SKIP_ON_ERROR,
                                    enabled,
                                    onRollback = { autoSkipOnError = previous },
                                )
                            },
                        )
                        RowDivider()
                        SwitchRow(
                            title = "保存评论图片/语音",
                            description = "长按带图片或语音的评论时出现保存入口",
                            checked = commentDownload,
                            enabled = moduleEditable,
                            onChange = { enabled ->
                                val previous = commentDownload
                                commentDownload = enabled
                                writeModulePref(
                                    FilterPreferences.KEY_COMMENT_DOWNLOAD,
                                    enabled,
                                    onRollback = { commentDownload = previous },
                                )
                            },
                        )
                    }
                }
                StaggerItem(4, moduleExpanded) {
                    Column {
                        RowDivider()
                        ExpandHeaderRow(
                            enabled = moduleEditable,
                            title = "内容过滤",
                            description = "广告、图文、直播、关键词",
                            expanded = filterOpen,
                            onToggle = { filterOpen = !filterOpen },
                        )
                        ExpandGroup(visible = filterOpen) {
                            StaggerItem(0, filterOpen) {
                                SwitchRow(
                                    title = "跳过广告",
                                    description = null,
                                    nested = true,
                                    checked = skipAds,
                                    enabled = moduleEditable,
                                    onChange = { enabled ->
                                        val previous = skipAds
                                        skipAds = enabled
                                        writeModulePref(
                                            FilterPreferences.KEY_SKIP_ADS,
                                            enabled,
                                            onRollback = { skipAds = previous },
                                        )
                                    },
                                )
                            }
                            StaggerItem(1, filterOpen) {
                                SwitchRow(
                                    title = "跳过图文",
                                    description = null,
                                    nested = true,
                                    checked = skipImages,
                                    enabled = moduleEditable,
                                    onChange = { enabled ->
                                        val previous = skipImages
                                        skipImages = enabled
                                        writeModulePref(
                                            FilterPreferences.KEY_SKIP_IMAGES,
                                            enabled,
                                            onRollback = { skipImages = previous },
                                        )
                                    },
                                )
                            }
                            StaggerItem(2, filterOpen) {
                                SwitchRow(
                                    title = "跳过直播",
                                    description = null,
                                    nested = true,
                                    checked = skipLives,
                                    enabled = moduleEditable,
                                    onChange = { enabled ->
                                        val previous = skipLives
                                        skipLives = enabled
                                        writeModulePref(
                                            FilterPreferences.KEY_SKIP_LIVES,
                                            enabled,
                                            onRollback = { skipLives = previous },
                                        )
                                    },
                                )
                            }
                            StaggerItem(3, filterOpen) {
                                Column(
                                        Modifier
                                            .padding(start = 13.dp, bottom = 12.dp)
                                            .animateContentSize()
                                    ) {
                                    RowTitle("关键词", nested = true)
                                    Spacer(Modifier.height(8.dp))
                                    val keywords = videoKeywordText
                                        .split(",")
                                        .map { it.trim() }
                                        .filter { it.isNotEmpty() }
                                    keywords.forEach { word ->
                                        Row(
                                            Modifier
                                                .fillMaxWidth()
                                                .heightIn(min = 44.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                word,
                                                fontSize = 13.5.sp,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                modifier = Modifier.weight(1f),
                                            )
                                            Box(
                                                Modifier
                                                    .heightIn(min = 44.dp)
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .pressable(
                                                        enabled = moduleEditable,
                                                        onClick = {
                                                            val previousText = videoKeywordText
                                                            val next = keywords
                                                                .filter { it != word }
                                                                .joinToString(",")
                                                            videoKeywordText = next
                                                            writeModulePrefString(
                                                                FilterPreferences
                                                                    .KEY_VIDEO_KEYWORDS,
                                                                next,
                                                                onRollback = {
                                                                    videoKeywordText =
                                                                        previousText
                                                                },
                                                            )
                                                        },
                                                    )
                                                    .padding(horizontal = 10.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text(
                                                    "删除",
                                                    fontSize = 12.5.sp,
                                                    color = MaterialTheme.colorScheme.error,
                                                )
                                            }
                                        }
                                        RowDivider()
                                    }
                                    Spacer(Modifier.height(8.dp))
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Box(
                                            Modifier
                                                .weight(1f)
                                                .heightIn(min = 44.dp)
                                                .clip(RoundedCornerShape(12.dp))
                                                .background(
                                                    MaterialTheme.colorScheme
                                                        .surfaceVariant.copy(alpha = 0.55f)
                                                )
                                                .padding(horizontal = 12.dp, vertical = 11.dp),
                                            contentAlignment = Alignment.CenterStart,
                                        ) {
                                            if (keywordDraft.isEmpty()) {
                                                Text(
                                                    "输入关键词",
                                                    fontSize = 13.5.sp,
                                                    color = MaterialTheme.colorScheme
                                                        .onSurfaceVariant,
                                                )
                                            }
                                            BasicTextField(
                                                value = keywordDraft,
                                                onValueChange = {
                                                    keywordDraft = normalizeKeywords(it)
                                                },
                                                singleLine = true,
                                                enabled = moduleEditable,
                                                cursorBrush = SolidColor(
                                                    MaterialTheme.colorScheme.onSurface
                                                ),
                                                textStyle = TextStyle(
                                                    fontSize = 13.5.sp,
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                ),
                                                modifier = Modifier.fillMaxWidth(),
                                            )
                                        }
                                        Spacer(Modifier.width(8.dp))
                                        Box(
                                            Modifier
                                                .heightIn(min = 44.dp)
                                                .clip(RoundedCornerShape(12.dp))
                                                .pressable(
                                                    enabled = moduleEditable &&
                                                        keywordDraft.isNotBlank(),
                                                    onClick = {
                                                        val word = keywordDraft.trim()
                                                            .trim(',')
                                                        if (word.isEmpty()) return@pressable
                                                        val previousText = videoKeywordText
                                                        val next = (keywords + word)
                                                            .distinct()
                                                            .joinToString(",")
                                                        videoKeywordText = next
                                                        val saved = writeModulePrefString(
                                                            FilterPreferences.KEY_VIDEO_KEYWORDS,
                                                            next,
                                                            onRollback = {
                                                                videoKeywordText = previousText
                                                            },
                                                        )
                                                        if (saved) keywordDraft = ""
                                                    },
                                                )
                                                .padding(horizontal = 12.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                "添加",
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = MaterialTheme.colorScheme.onSurface,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                StaggerItem(5, moduleExpanded) {
                    Column {
                        RowDivider()
                        NavRow(
                            title = "指定画质",
                            value = qualityLabel(videoQuality),
                            description = "播放 + 抖音内下载",
                            enabled = moduleEditable,
                            onClick = { qualityDialogOpen = true },
                        )
                    }
                }
                StaggerItem(6, moduleExpanded) {
                    Column {
                        RowDivider()
                        val healthLines = remember(bridgeConnected) {
                            com.zz.douyin.HookHealth.summaryLines(context)
                        }
                        Column(
                            Modifier
                                .padding(vertical = 12.dp)
                                .animateContentSize()
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RowTitle("入口状态")
                                Spacer(Modifier.width(8.dp))
                                Box(
                                    Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (healthLines.isNotEmpty() &&
                                                healthLines.none { it.startsWith("✗") }
                                            ) {
                                                StatusGreen
                                            } else {
                                                MaterialTheme.colorScheme.outlineVariant
                                            }
                                        )
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            if (healthLines.isEmpty()) {
                                RowSub("打开一次抖音后显示")
                            } else {
                                healthLines.forEach { rawLine ->
                                    val line = humanHealthLine(rawLine)
                                    Text(
                                        line,
                                        fontSize = 11.5.sp,
                                        lineHeight = 17.sp,
                                        color = if (line.startsWith("✗")) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // ── 数据 ──
        GroupLabel("数据")
        SettingsCard {
            NavRow(
                title = "导出历史记录",
                value = "JSON",
                onClick = {
                    pendingExportKind = "history"
                    exportLauncher.launch("douyin-history.json")
                },
            )
            RowDivider()
            NavRow(
                title = "导入历史记录",
                value = "",
                onClick = {
                    pendingImportKind = "history"
                    importLauncher.launch(arrayOf("application/json", "*/*"))
                },
            )
            RowDivider()
            NavRow(
                title = "导出设置",
                value = "JSON",
                onClick = {
                    pendingExportKind = "settings"
                    exportLauncher.launch("douyin-settings.json")
                },
            )
            RowDivider()
            NavRow(
                title = "导入设置",
                value = "",
                onClick = {
                    pendingImportKind = "settings"
                    importLauncher.launch(arrayOf("application/json", "*/*"))
                },
            )
            RowDivider()
            NavRow(
                title = "清除缓存",
                value = cacheSizeBytes?.let { formatBytes(it) } ?: "计算中…",
                onClick = { cacheDialogOpen = true },
            )
        }

        // ── 其他 ──
        GroupLabel("其他")
        SettingsCard {
            NavRow(
                title = "日志",
                value = if (LogStore.isEnabled()) "${LogStore.lineCount()} 条" else "已关闭",
                onClick = onNavigateToLogs,
            )
            RowDivider()
            NavRow(
                title = "权限管理",
                value = "",
                description = "相册、通知",
                onClick = {
                    runCatching {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:${context.packageName}"),
                            )
                        )
                    }.onFailure {
                        Toast.makeText(context, "打不开系统设置", Toast.LENGTH_SHORT).show()
                    }
                },
            )
            RowDivider()
            NavRow(
                title = "检查更新",
                value = when {
                    checkingUpdate -> "检查中…"
                    updateAvailable -> "有新版本"
                    else -> "v${BuildConfig.VERSION_NAME}"
                },
                description = updateStatus,
                onClick = {
                    if (updateAvailable) {
                        onNavigateToAbout()
                    } else if (!checkingUpdate) {
                        checkingUpdate = true
                        updateStatus = null
                        scope.launch {
                            val result = runCatching {
                                UpdateChecker(context)
                                    .checkForUpdate(BuildConfig.VERSION_NAME)
                            }.getOrNull()
                            checkingUpdate = false
                            when {
                                result == null || result.checkFailed -> {
                                    updateAvailable = false
                                    updateStatus = "检查失败，点按重试"
                                }
                                result.hasUpdate -> {
                                    updateAvailable = true
                                    updateStatus = "v${result.version} · 点按去更新"
                                }
                                else -> {
                                    updateAvailable = false
                                    updateStatus = "已是最新版本"
                                }
                            }
                        }
                    }
                },
            )
            RowDivider()
            NavRow(
                title = "关于抖音下载器",
                value = "v${BuildConfig.VERSION_NAME}",
                onClick = onNavigateToAbout,
            )
        }

        // ── 弹窗 ──
        if (clearBackdropDialogOpen) {
            AlertDialog(
                onDismissRequest = { clearBackdropDialogOpen = false },
                containerColor = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(28.dp),
                title = { Text("清除自定义背景？", fontWeight = FontWeight.Bold) },
                text = { Text("清除后恢复默认背景。", fontSize = 13.sp) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            clearBackdropDialogOpen = false
                            onClearBackdrop()
                        },
                    ) { Text("清除", color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = {
                    TextButton(onClick = { clearBackdropDialogOpen = false }) { Text("取消") }
                },
            )
        }

        if (cacheDialogOpen) {
            AlertDialog(
                onDismissRequest = { cacheDialogOpen = false },
                containerColor = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(28.dp),
                title = { Text("清除缓存？", fontWeight = FontWeight.Bold) },
                text = {
                    Text(
                        "将清除约 ${cacheSizeBytes?.let { formatBytes(it) } ?: "—"} " +
                            "临时缓存，不影响下载的文件和设置。",
                        fontSize = 13.sp,
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            cacheDialogOpen = false
                            scope.launch(Dispatchers.IO) {
                                val ok = try {
                                    cacheDirs(context).forEach { clearDirContents(it) }
                                    true
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Throwable) {
                                    false
                                }
                                val size = cacheDirs(context).sumOf { dirSize(it) }
                                withContext(Dispatchers.Main) {
                                    cacheSizeBytes = size
                                    Toast.makeText(
                                        context,
                                        if (ok) "缓存已清除" else "清除失败，可到系统设置里清除",
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            }
                        },
                    ) { Text("清除", color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = {
                    TextButton(onClick = { cacheDialogOpen = false }) { Text("取消") }
                },
            )
        }

        if (namingDialogOpen) {
            AlertDialog(
                onDismissRequest = { namingDialogOpen = false },
                containerColor = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(28.dp),
                title = { Text("文件命名", fontWeight = FontWeight.Bold) },
                text = {
                    Column(
                        Modifier
                            .heightIn(max = 360.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        listOf(
                            NamingTemplate.CLASSIC to "经典",
                            NamingTemplate.AUTHOR_TITLE to "作者+标题",
                            NamingTemplate.TITLE to "标题",
                            NamingTemplate.AUTHOR_ID to "作者+ID",
                        ).forEach { (template, label) ->
                            OptionRow(label, selected = template == namingTemplate) {
                                namingTemplate = template
                                downloadSettings.setNaming(template)
                                namingDialogOpen = false
                                syncDownloadRemote(showToast = true)
                            }
                        }
                    }
                },
                confirmButton = {},
                dismissButton = {
                    TextButton(onClick = { namingDialogOpen = false }) { Text("取消") }
                },
            )
        }

        if (albumDialogOpen) {
            AlertDialog(
                onDismissRequest = { albumDialogOpen = false },
                containerColor = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(28.dp),
                title = { Text("相册名", fontWeight = FontWeight.Bold) },
                text = {
                    BasicTextField(
                        value = albumDraft,
                        onValueChange = { albumDraft = it },
                        singleLine = true,
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.onSurface),
                        textStyle = TextStyle(
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                            )
                            .padding(12.dp),
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        downloadSettings.setAlbumName(albumDraft)
                        albumName = downloadSettings.albumName()
                        albumDialogOpen = false
                        Toast.makeText(
                            context,
                            "相册名已设为 $albumName",
                            Toast.LENGTH_SHORT,
                        ).show()
                        syncDownloadRemote(showToast = true)
                    }) { Text("保存") }
                },
                dismissButton = {
                    TextButton(onClick = { albumDialogOpen = false }) { Text("取消") }
                },
            )
        }

        if (saveQualityDialogOpen) {
            AlertDialog(
                onDismissRequest = { saveQualityDialogOpen = false },
                containerColor = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(28.dp),
                title = { Text("保存画质", fontWeight = FontWeight.Bold) },
                text = {
                    Column(
                        Modifier
                            .heightIn(max = 360.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        listOf(
                            SaveQuality.AUTO,
                            SaveQuality.MAX,
                            SaveQuality.P1080,
                            SaveQuality.P720,
                            SaveQuality.P480,
                        ).forEach { quality ->
                            OptionRow(
                                quality.label,
                                selected = quality == saveQuality,
                            ) {
                                saveQuality = quality
                                downloadSettings.setSaveQuality(quality)
                                saveQualityDialogOpen = false
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { saveQualityDialogOpen = false }) { Text("关闭") }
                },
            )
        }

        if (qualityDialogOpen) {
            AlertDialog(
                onDismissRequest = { qualityDialogOpen = false },
                containerColor = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(28.dp),
                title = { Text("指定画质", fontWeight = FontWeight.Bold) },
                text = {
                    Column(
                        Modifier
                            .heightIn(max = 360.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        Text(
                            "同时影响抖音内播放与下载；取不到所选档位时自动降级。",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(10.dp))
                        listOf(
                            FilterPreferences.QUALITY_AUTO to "跟随抖音",
                            FilterPreferences.QUALITY_MAX to "最高可用",
                            "1080" to "1080P",
                            "720" to "720P",
                            "540" to "540P",
                        ).forEach { (key, label) ->
                            OptionRow(
                                label,
                                selected = videoQuality == key,
                                enabled = bridgeConnected,
                            ) {
                                val previous = videoQuality
                                videoQuality = key
                                val saved = writeModulePrefString(
                                    FilterPreferences.KEY_VIDEO_QUALITY,
                                    key,
                                    onRollback = { videoQuality = previous },
                                )
                                if (saved) qualityDialogOpen = false
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { qualityDialogOpen = false }) { Text("关闭") }
                },
            )
        }
    }
}

/* ═══════════════════════════════════════════════════════
   本页组件：玻璃卡 / 行 / 平滑展开
   ═══════════════════════════════════════════════════════ */

@Composable
private fun GroupLabel(text: String) {
    Text(
        text,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 26.dp, bottom = 10.dp, start = 4.dp),
    )
}

@Composable
private fun SettingsCard(content: @Composable ColumnScope.() -> Unit) {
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
private fun RowTitle(text: String, nested: Boolean = false) {
    Text(
        text,
        fontSize = if (nested) 13.5.sp else 14.5.sp,
        fontWeight = FontWeight.Medium,
        color = if (nested) {
            MaterialTheme.colorScheme.onSurfaceVariant
        } else {
            MaterialTheme.colorScheme.onSurface
        },
    )
}

@Composable
private fun RowSub(text: String) {
    Text(
        text,
        fontSize = 11.5.sp,
        lineHeight = 16.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun Chevron() {
    Text(
        "›",
        fontSize = 16.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/**
 * 平滑向下展开：expandVertically + fadeIn，收起走同一路径反向。
 * 子项再用 [StaggerItem] 依次浮现。
 */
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

/** 展开子项依次浮现：按下标延迟淡入 + 轻微上移。 */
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
        animationSpec = if (reduced) {
            tween(REDUCED_MOTION_MS)
        } else {
            tween(260)
        },
        label = "stagger$index",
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
private fun ExpandHeaderRow(
    title: String,
    description: String?,
    expanded: Boolean,
    onToggle: () -> Unit,
    enabled: Boolean = true,
) {
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = tween(240),
        label = "expandChevron",
    )
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            // 未连接时只置灰、仍可展开预览子项（保留原 rationale）
            .alpha(if (enabled) 1f else 0.5f)
            .pressable(onClick = onToggle)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            RowTitle(title)
            if (description != null) {
                Spacer(Modifier.height(3.dp))
                RowSub(description)
            }
        }
        Text(
            "›",
            fontSize = 16.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.graphicsLayer { rotationZ = rotation },
        )
    }
}

@Composable
private fun NavRow(
    title: String,
    value: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    description: String? = null,
    nested: Boolean = false,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // 右侧值最多占行宽 45%：长相册名省略号截断，不挤爆标题
        val valueMaxWidth = maxWidth * 0.45f
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .alpha(if (enabled) 1f else 0.5f)
                .pressable(onClick = onClick, enabled = enabled)
                .padding(start = if (nested) 13.dp else 0.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                RowTitle(title, nested)
                if (description != null) {
                    Spacer(Modifier.height(3.dp))
                    RowSub(description)
                }
            }
            if (value.isNotEmpty()) {
                Text(
                    value,
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = valueMaxWidth),
                )
                Spacer(Modifier.width(6.dp))
            }
            Chevron()
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    description: String?,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    nested: Boolean = false,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .alpha(if (enabled) 1f else 0.5f)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onChange,
            )
            .padding(start = if (nested) 13.dp else 0.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            RowTitle(title, nested)
            if (description != null) {
                Spacer(Modifier.height(3.dp))
                RowSub(description)
            }
        }
        Spacer(Modifier.width(14.dp))
        SettingSwitch(checked = checked)
    }
}

/**
 * 开关视觉与 BgSwitch 一致（样机 .switch：50×30 胶囊，开 = 绿，
 * 关 = 中性灰实底深色下也可见）。点击与 Switch 语义由整行
 * toggleable 承担，这里只画不点，避免嵌套 pressable 抢点击。
 */
@Composable
private fun SettingSwitch(checked: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val reduced = rememberReducedMotion()
    val knobSpec: AnimationSpec<Dp> = if (reduced) snap() else BgMotion.liquidSpring()
    val knobStart by animateDpAsState(
        targetValue = if (checked) 23.dp else 3.dp,
        animationSpec = knobSpec,
        label = "knobStart",
    )
    val trackColor by animateColorAsState(
        targetValue = if (checked) {
            StatusGreen
        } else {
            scheme.onSurface.copy(alpha = 0.22f)
        },
        animationSpec = tween(BgMotion.SWITCH_TRACK_MS),
        label = "settingSwitchTrack",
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
private fun SegmentedRow(
    title: String,
    options: List<String>,
    selectedIndex: Int,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp)
    ) {
        // 只降一层：标题在这里降，BgSegmented 自带禁用 alpha，
        // 整列再降会叠成 ≈0.28 读不出。
        Box(Modifier.alpha(if (enabled) 1f else 0.5f)) {
            RowTitle(title)
        }
        Spacer(Modifier.height(10.dp))
        BgSegmented(
            options = options,
            selectedIndex = selectedIndex,
            onSelect = onSelect,
            modifier = Modifier.fillMaxWidth(),
            enabled = enabled,
        )
    }
}

@Composable
private fun OptionRow(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .alpha(if (enabled) 1f else 0.5f)
            .clip(RoundedCornerShape(12.dp))
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(18.dp)
                .clip(CircleShape)
                .background(if (selected) scheme.onSurface else Color.Transparent)
                .border(
                    1.dp,
                    if (selected) scheme.onSurface else scheme.outlineVariant,
                    CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Box(
                    Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(scheme.surface)
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Text(
            label,
            fontSize = 14.sp,
            color = if (selected) scheme.onSurface else scheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ThemeSegmented(
    selected: ThemeMode,
    onSelect: (ThemeMode) -> Unit,
) {
    val modes = remember { listOf(ThemeMode.SYSTEM, ThemeMode.LIGHT, ThemeMode.DARK) }
    val labels = remember { listOf("跟随系统", "浅色", "深色") }
    val reveal = LocalThemeReveal.current
    var segBounds by remember { mutableStateOf(Rect.Zero) }
    BgSegmented(
        options = labels,
        selectedIndex = modes.indexOf(selected).coerceAtLeast(0),
        onSelect = { index ->
            val mode = modes[index]
            if (reveal != null && segBounds.width > 0f) {
                val segWidth = segBounds.width / modes.size
                val origin = Offset(
                    x = segBounds.left + segWidth * (index + 0.5f),
                    y = segBounds.center.y,
                )
                reveal.reveal(origin) { onSelect(mode) }
            } else {
                onSelect(mode)
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .onGloballyPositioned { segBounds = it.boundsInWindow() },
    )
}

/**
 * 入口状态显示行：失败行只留入口名 + 人话一句，原始异常原因
 * （类名/堆栈片段）不进 UI，详情在日志里（HookHealth 失败时已记 W 级）。
 */
private fun humanHealthLine(line: String): String {
    if (!line.startsWith("✗")) return line
    val name = line.removePrefix("✗").trim()
        .substringBefore("：").substringBefore(":").trim()
    return if (name.isEmpty()) {
        "✗ 入口未生效 · 详情见日志"
    } else {
        "✗ $name 未生效 · 详情见日志"
    }
}

/**
 * 壁纸诊断显示文案：成功/中性状态不显示（null），失败只给人话一句，
 * 不把诊断字符串里的原始异常（类名/消息）带进 UI。
 */
private fun wallpaperDiagDisplay(diag: String): String? {
    val text = diag.trim()
    if (text.isEmpty()) return null
    return when {
        text.startsWith("已设置") || text.startsWith("已清除") ||
            text.startsWith("自定义背景") || text == "未选择背景图" -> null
        text.contains("保存失败") -> "背景图保存失败，请换一张图片重试"
        text.contains("已丢失") -> "背景图文件已丢失，请重新选择"
        text.contains("无法解码") || text.contains("解码失败") ->
            "图片无法解码，请换一张图片"
        text.contains("失败") -> "背景图读取失败，请重新选择"
        else -> "背景图状态异常，请重新选择"
    }
}

private fun cacheDirs(context: android.content.Context): List<File> =
    listOfNotNull(context.cacheDir, context.externalCacheDir)

private fun dirSize(file: File): Long {
    if (!file.exists()) return 0L
    if (file.isFile) return file.length()
    return file.listFiles()?.sumOf { dirSize(it) } ?: 0L
}

private fun clearDirContents(dir: File) {
    dir.listFiles()?.forEach { child ->
        if (child.isDirectory) clearDirContents(child)
        child.delete()
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024 -> "%.1f KB".format(bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
    else -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
}
