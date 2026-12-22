package com.knightlsy.douyin.ui.screen

import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.expandVertically
import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.snap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.knightlsy.douyin.BuildConfig
import com.knightlsy.douyin.data.LogStore
import com.knightlsy.douyin.data.ThemeMode
import com.knightlsy.douyin.data.ThemePreferences
import com.knightlsy.douyin.ui.components.BgSegmented
import com.knightlsy.douyin.ui.components.BgHair
import com.knightlsy.douyin.ui.components.BgGlassTier
import com.knightlsy.douyin.ui.components.bgGlassSurface
import com.knightlsy.douyin.ui.components.BgSectionLabel
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.theme.BgMotion
import com.knightlsy.douyin.ui.theme.BgRadius
import com.knightlsy.douyin.ui.theme.BgSpace
import com.knightlsy.douyin.ui.theme.LocalBgColors
import com.knightlsy.douyin.ui.theme.LocalThemeReveal
import com.knightlsy.douyin.ui.theme.REDUCED_MOTION_MS
import com.knightlsy.douyin.ui.theme.rememberReducedMotion
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.launch
import com.zz.douyin.FilterPreferences
import com.zz.douyin.SparkPreferences
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.draw.alpha
import com.zz.douyin.XposedServiceBridge
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.content.SharedPreferences
import android.widget.Toast
import java.io.File
import kotlinx.coroutines.CancellationException
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.text.TextStyle

/**
 * 设置页：主题（三分段直选）、背景（壁纸氛围 / 强调色跟随壁纸）、日志入口、关于入口。
 *
 * ## 主题：分段控件，不再是循环点按
 * 旧实现点一下 SYSTEM→LIGHT→DARK 循环，用户看不到选项也不知道会切到哪。
 * 现在三个选项横排直接可选（[ThemeSegmented]），本页内不再有循环切换的 onClick。
 *
 * ## 背景：两个壁纸开关
 * 壁纸氛围 / 强调色跟随壁纸，只做持久化落库（写入 [ThemePreferences]），
 * 取色与渲染是下一阶段的事 —— 所以开关状态暂由本页直连 ThemePreferences
 * 读写，等渲染层接入后再上提到 ViewModel。
 *
 * ## 顶栏返回按钮
 * 设置页计划改为底部 Tab 直入，届时顶栏「← 返回」可能不再需要，
 * 但 AppNavigation 正在并行改造，先保留（入口从哪进都不崩）。
 */
@Composable
fun SettingsScreen(
    themeMode: ThemeMode,
    onCycleTheme: () -> Unit,
    onNavigateToLogs: () -> Unit,
    onNavigateToAbout: () -> Unit,
    onNavigateToSpark: () -> Unit = {},
    /** 壁纸氛围开关的当前值。由 ViewModel 驱动，Theme 读同一个源。 */
    wallpaperMood: Boolean = false,
    onWallpaperMoodChange: (Boolean) -> Unit = {},
    /** 强调色跟随壁纸开关的当前值。 */
    accentFromWallpaper: Boolean = false,
    /** 壁纸读取诊断（AppNavigation 从 ViewModel 收集后传入）。 */
    wallpaperDiag: String = "",
    /** 是否已设置自定义背景图。 */
    hasCustomBackdrop: Boolean = false,
    /** 相册选中一张图后回调（复制 + 应用由 ViewModel 负责）。 */
    onPickBackdrop: (android.net.Uri) -> Unit = {},
    onClearBackdrop: () -> Unit = {},
    onAccentFromWallpaperChange: (Boolean) -> Unit = {},
    /**
     * 分段控件直选目标主题模式。
     *
     * 现有 AppNavigation 只接了 [onCycleTheme]（循环回调），还没有直选 setter ——
     * 这里给一个兼容默认值：按 [com.knightlsy.douyin.viewmodel.MainViewModel]
     * `cycleThemeMode()` 的固定顺序（SYSTEM → LIGHT → DARK → SYSTEM）把状态
     * 推进到目标模式，至多点两次，保证旧接线下分段控件依然可用。
     * AppNavigation 改造完成后请传真正的 setMode 类回调，届时该默认值与
     * [onCycleTheme] 参数可以一起删掉。
     */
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
    val c = LocalBgColors.current

    // 壁纸两开关的状态由 ViewModel 持有 —— Theme 读同一份源。
    // 留在这里会与同名参数（wallpaperMood / accentFromWallpaper）冲突。
    fun toggleWallpaperMood(enabled: Boolean) = onWallpaperMoodChange(enabled)

    fun toggleAccentFromWallpaper(enabled: Boolean) = onAccentFromWallpaperChange(enabled)

    Column(
        Modifier
            .fillMaxSize()
            // 不铺纸色：Theme 已经铺过底，这里再铺一层会把壁纸层整个盖住
            // （这就是「背景功能开了没效果」的根因 —— 跟壁纸读不到无关）
    ) {
        // 原来这里有一条 BgHair()：通宽 1dp 实色线，紧贴 Tab 栏下方。
        // Tab 栏自己已经有玻璃底 + 1dp 边框，再叠一条横贯全屏的实线，
        // 观感就是内容区被一条硬边「封」在下面 —— 和之前修的切页分界线是同类问题。
        // 层级靠 Tab 栏本身 + 18dp 留白表达就够了。
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = BgSpace.gutter)
                .padding(top = 18.dp, bottom = 40.dp)
        ) {
            val context = LocalContext.current
            val scope = rememberCoroutineScope()

            /*
             * 这些开关写的是「远程偏好」—— 必须经 XposedService 拿，
             * 不能自己 getSharedPreferences。
             *
             * hook 侧的 getRemotePreferences 读的是 LSPosed 守护进程按
             * 「模块包名 + userId」管理的那一份，跟本 APK 的 shared_prefs
             * 目录是两个存储。直接写本地 XML 的话，开关能拨、值也存下来了，
             * 但 hook 永远读不到，而且没有任何报错。
             *
             * service 没连上（LSPosed 没启用本模块 / 管理器没起来）时
             * prefs() 返回 null，UI 上整块置灰 —— 不让用户拨一个空开关。
             */
            var bridgeConnected by remember { mutableStateOf(XposedServiceBridge.isConnected()) }
            // 总开关初值给 false，不是 true：FilterPreferences.readModuleEnabled 对
            // prefs == null 返回 true（把「读不到」当成「开」），UI 若也默认 true，
            // 就会出现「显示成开、其实读不到」的错觉。真实值只在 prefs 拿到时才写进来。
            var moduleEnabled by remember { mutableStateOf(false) }
            /* 是否真的从远程偏好读到了值。
             *
             * readModuleEnabled 对 prefs == null 返回 true（把「读不到」当「开」），
             * 而这里初值是 false。两者直接对上的话，服务没连上时页面会显示「已停用」，
             * 可 hook 那边其实是按「开」在跑 —— 用户看到的状态和实际行为相反。
             * 所以多记一个「读到没有」，让 UI 能说「未连接，状态未知」而不是瞎猜。
             */
            var moduleKnown by remember { mutableStateOf(false) }
            /** 关掉关键词过滤时暂存的词表，重新打开时优先恢复。 */
            var keywordBackup by remember { mutableStateOf("") }
            var immersiveEnabled by remember { mutableStateOf(true) }
            var skipAds by remember { mutableStateOf(FilterPreferences.DEFAULT_SKIP_ADS) }
            var skipImages by remember { mutableStateOf(FilterPreferences.DEFAULT_SKIP_IMAGES) }
            var skipLives by remember { mutableStateOf(FilterPreferences.DEFAULT_SKIP_LIVES) }
            // 防误触双击：ImmersiveUi 会读这个值，但之前设置页没暴露
            var blockDoubleTap by remember { mutableStateOf(false) }
            // 视频关键词过滤：跳过标题/描述命中关键词的视频（替代已移除的「跳过全部视频」）
            var videoKeywordText by remember { mutableStateOf("") }
            var keywordDialogOpen by remember { mutableStateOf(false) }
            var keywordDraft by remember { mutableStateOf("") }
            // 以下三个键在 hook 侧一直生效，但此前设置页没有任何入口（用户控不了的隐形行为）
            var showDanmaku by remember { mutableStateOf(FilterPreferences.DEFAULT_SHOW_DANMAKU) }
            var doubleTapComments by remember { mutableStateOf(false) }
            var hideFluxComponents by remember {
                mutableStateOf(FilterPreferences.DEFAULT_HIDE_FLUX_COMPONENTS)
            }
            // 评论区媒体保存：CommentHook 长按带图片/语音的评论时出现保存入口
            var commentDownload by remember {
                mutableStateOf(FilterPreferences.DEFAULT_COMMENT_DOWNLOAD)
            }
            var videoQuality by remember { mutableStateOf(FilterPreferences.DEFAULT_VIDEO_QUALITY) }
            var qualityDialogOpen by remember { mutableStateOf(false) }
            // 续火花：独立偏好组（spark），只读它自己的总开关键。
            // 同样不给 true 的初值 —— 读不到就是读不到，不能显示成「已开启」。
            var sparkEnabled by remember { mutableStateOf(false) }
            // 清背景图是不可撤销操作（ViewModel 直接删文件），先确认再执行
            var clearBackdropDialogOpen by remember { mutableStateOf(false) }
            var cacheDialogOpen by remember { mutableStateOf(false) }
            /** 缓存总大小（字节），null = 还没算完。遍历目录放 IO，不堵首帧。 */
            var cacheSizeBytes by remember { mutableStateOf<Long?>(null) }

            fun refreshCacheSize() {
                scope.launch(Dispatchers.IO) {
                    val size = cacheDirs(context).sumOf { dirSize(it) }
                    withContext(Dispatchers.Main) { cacheSizeBytes = size }
                }
            }

            LaunchedEffect(Unit) { refreshCacheSize() }

            // 从远程偏好重读全部开关。service 绑定是异步的，
            // 首次进入设置页时可能还没连上，所以连接状态变化也要触发重读。
            fun reloadModulePrefs() {
                // isConnected / describe / prefs 三个都是 binder 跨进程调用，
                // 原来全在主线程跑（LaunchedEffect 默认 Main dispatcher）——
                // LSPosed 守护进程响应慢时设置页首帧直接卡顿。
                // 这里全部下沉到 IO，读成一份快照再回主线程一次性写状态。
                scope.launch(Dispatchers.IO) {
                    val conn = XposedServiceBridge.isConnected()
                    val prefs = XposedServiceBridge.prefs()
                    val mEnabled = prefs?.let { FilterPreferences.readModuleEnabled(it) }
                    val iEnabled = prefs?.let { FilterPreferences.readImmersiveEnabled(it) }
                    val values = prefs?.let { FilterPreferences.read(it) }
                    val bdt = prefs?.let { FilterPreferences.readBlockDoubleTap(it) }
                    val sd = prefs?.let { FilterPreferences.readShowDanmaku(it) }
                    val dtc = prefs?.let { FilterPreferences.readDoubleTapComments(it) }
                    val hfc = prefs?.let { FilterPreferences.readHideFluxComponents(it) }
                    val cdl = prefs?.let { FilterPreferences.readCommentDownload(it) }
                    val vq = prefs?.let { FilterPreferences.readVideoQuality(it) }
                    // 续火花在另一组远程偏好里，和 content_filter 不共用
                    val sparkPrefs = XposedServiceBridge.prefs(SparkPreferences.NAME)
                    val sEnabled = sparkPrefs?.getBoolean(SparkPreferences.KEY_ENABLED, false)
                    withContext(Dispatchers.Main) {
                        bridgeConnected = conn
                        // prefs 拿不到（服务未连接）时只更新连接状态，保留上一次的值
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
                            dtc?.let { doubleTapComments = it }
                            hfc?.let { hideFluxComponents = it }
                            cdl?.let { commentDownload = it }
                            vq?.let { videoQuality = it }
                        }
                        // 独立于 moduleEnabled：spark 组读不到只影响它自己那一行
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

            /*
             * 所有远程偏好写入统一走 commit() + 失败回滚 + Toast。
             *
             * 以前只有续火花开关这么做，其余开关用 apply() 且不查 prefs 是否为 null：
             * 服务中途断开时用户拨一排开关，界面全是新状态，抖音里毫无变化，
             * 重进设置页才被打回原形 —— 典型的「设置坏了」。
             * 现在写入失败（未连接 / commit 返回 false / 抛异常）一律把本地状态
             * 回滚到拨动前的值并明确告诉用户没保存。
             */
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
                    Toast.makeText(context, "抖音增强未连接，未保存", Toast.LENGTH_SHORT).show()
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
                    Toast.makeText(
                        context,
                        "保存失败，已恢复原来的设置",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                return ok
            }

            fun writeModulePref(
                key: String,
                value: Boolean,
                onRollback: () -> Unit,
            ): Boolean = commitRemotePref(null, { it.putBoolean(key, value) }, onRollback)

            /** 三档选择一次写两个互斥布尔：同一个 commit，要么都成要么都回滚。 */
            fun writeModulePrefs(
                pairs: List<Pair<String, Boolean>>,
                onRollback: () -> Unit,
            ): Boolean = commitRemotePref(
                null,
                { editor -> pairs.fold(editor) { acc, (k, v) -> acc.putBoolean(k, v) } },
                onRollback,
            )

            fun writeModulePrefString(
                key: String,
                value: String,
                onRollback: () -> Unit,
            ): Boolean = commitRemotePref(null, { it.putString(key, value) }, onRollback)

            // 续火花写的是 spark 那组远程偏好，键名与 hook 侧 SparkPreferences.KEY_ENABLED 一致。
            // 本地状态只在 commit 成功后才更新，失败时界面保持原样（天然回滚）。
            fun writeSparkEnabled(enabled: Boolean) {
                val previous = sparkEnabled
                val ok = commitRemotePref(
                    SparkPreferences.NAME,
                    { it.putBoolean(SparkPreferences.KEY_ENABLED, enabled) },
                    onRollback = { sparkEnabled = previous },
                )
                if (ok) sparkEnabled = enabled
            }

            // 关键词分隔符归一化：中文逗号/顿号/分号都换成英文逗号。
            // 否则「词、词2」会被整个存成一个关键词，界面显示「1 个」，
            // 过滤规则静默失效 —— 用户完全察觉不到。
            fun normalizeKeywords(raw: String): String =
                raw.replace("，", ",").replace("、", ",").replace("；", ",")

            BgSectionLabel("外观与背景", accent = null)

            SettingsCard(
                contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 10.dp),
            ) {
                Text(
                    text = "主题",
                    fontFamily = FontFamily.SansSerif,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.W500,
                    color = c.ink,
                )
                Spacer(Modifier.height(11.dp))
                ThemeSegmented(
                    selected = themeMode,
                    onSelect = onSelectTheme,
                )
                Spacer(Modifier.height(14.dp))
                RowDivider()
                SettingsSwitchRow(
                    title = "强调色跟随背景图",
                    description = "从背景图取色作为强调色；关闭时用默认橙色",
                    checked = accentFromWallpaper,
                    onChange = ::toggleAccentFromWallpaper,
                )
                RowDivider()
                // 相册自选背景图 —— 不走 WallpaperManager，绕开 ROM 限制。
                // 系统壁纸读取在很多国产 ROM 上被直接拒绝，那条路走不通时只剩这条。
                val picker = rememberLauncherForActivityResult(
                    ActivityResultContracts.PickVisualMedia()
                ) { uri -> if (uri != null) onPickBackdrop(uri) }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(BgRadius.r2))
                        .clickable {
                            picker.launch(
                                androidx.activity.result.PickVisualMediaRequest(
                                    ActivityResultContracts.PickVisualMedia.ImageOnly
                                )
                            )
                        }
                        .padding(vertical = 14.dp, horizontal = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "自定义背景图",
                            fontFamily = FontFamily.SansSerif,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = c.ink,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = if (hasCustomBackdrop) "已设置 · 点击更换"
                            else "系统壁纸读不到？从相册挑一张，不依赖任何权限",
                            fontFamily = FontFamily.SansSerif,
                            fontSize = 11.5.sp,
                            lineHeight = 16.sp,
                            color = c.ink3,
                        )
                    }
                    if (hasCustomBackdrop) {
                        // 「清除」独立热区：原来 12sp + padding(10/6) 只有约 28dp，
                        // 还嵌在整行「点击打开相册」的 clickable 里面 —— 想清背景图
                        // 时极易误触选图器。现在它自己是 ≥44dp 的整条热区、自己的
                        // 点击先行消费，不会冒泡到整行；与右侧「选择」各管各的。
                        Box(
                            Modifier
                                .heightIn(min = 44.dp)
                                .clip(RoundedCornerShape(BgRadius.r1))
                                .pressable(onClick = { clearBackdropDialogOpen = true })
                                .padding(horizontal = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "清除",
                                fontFamily = FontFamily.SansSerif,
                                fontSize = 12.sp,
                                color = c.ink3,
                            )
                        }
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "选择",
                        fontFamily = FontFamily.SansSerif,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = c.accent,
                    )
                }
            }

            Spacer(Modifier.height(22.dp))
            BgSectionLabel("抖音增强", accent = null)
            /*
             * Xposed 功能已经内置在本应用里，不再需要单独装一个模块。
             * 开关写的是 FilterPreferences（content_filter 这个 prefs），
             * hook 侧通过 getRemotePreferences 读同一个文件 —— 名字必须严格一致，
             * 换成别的 prefs 名开关就形同虚设。
             *
             * ## 展示口径
             * 总开关 module_enabled 关着或未连接时，子项整块置灰预览（不隐藏）：
             * 没启用的人也要能看到启用后能获得什么、连接方法写在哪。
             * 置灰是真禁用（整行 toggleable enabled=false / 三档拦截按压），
             * 不是「点了没反应」。每个功能自己的子项（如保留弹幕、关键词入口）
             * 仍只在父功能打开时展开。
             */
            SettingsCard(
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 4.dp),
            ) {
                Column(Modifier.padding(vertical = 14.dp)) {
                    Text(
                        text = "抖音增强",
                        fontFamily = FontFamily.SansSerif,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.W500,
                        color = c.ink,
                    )
                    Spacer(Modifier.height(6.dp))
                    // 连接状态必须显式显示：没连上时开关是灰的，
                    // 不解释原因用户只会觉得「设置坏了」
                    Text(
                        // 对用户只用一个叫法「抖音增强」；LSPosed 只出现在
                        // 下面的连接方法里（那是操作指引，必须点名）。
                        text = if (bridgeConnected) {
                            "已连接 · 可以修改下面的设置"
                        } else {
                            "未连接 · 下面的设置暂时改不了"
                        },
                        fontFamily = FontFamily.SansSerif,
                        fontSize = 11.sp,
                        color = if (bridgeConnected) c.accent else c.ink3,
                    )
                    /*
                     * 连接说明在未连接 / 未启用时显示，已启用后收起。
                     * 以前恰好反过来：说明被 moduleEnabled 包住，没启用的人
                     * 只看到「未连接」+ 灰开关，不知道下一步干嘛。
                     */
                    Disclosure(visible = !bridgeConnected || !moduleEnabled) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = if (!bridgeConnected) {
                                "连接方法：在 LSPosed 里启用本应用，作用域勾选抖音，" +
                                    "然后重启抖音。连上后这里的开关才能改；" +
                                    "不启用也完全不影响本应用的下载功能。" +
                                    "下面灰色的是功能预览，开关状态以连上后读到的为准。"
                            } else {
                                "打开下面的开关后重启抖音，抖音里的增强功能才会生效。" +
                                    "下面灰色的是功能预览，启用后才能修改。"
                            },
                            fontFamily = FontFamily.SansSerif,
                            fontSize = 11.5.sp,
                            lineHeight = 17.sp,
                            color = c.ink3,
                        )
                    }
                }
                RowDivider()
                // 子项只有「已连接且总开关开着」时能改；其余时候置灰预览而不是隐藏，
                // 让没启用的人也能先看到启用后能获得什么。
                val moduleEditable = bridgeConnected && moduleEnabled
                SettingsSwitchRow(
                    title = "启用抖音增强",
                    // 两个方向的实际生效速度不同：
                    // 关 → 开：hook 压根没装（onPackageReady 直接 return），必须重启抖音
                    // 开 → 关：各 hook 内部有 OnSharedPreferenceChangeListener，近似即时
                    // 关着时不提「需重启」：那句说明在打开后的说明段里，这里只留状态。
                    description = when {
                        // 没连上就直说没连上，不要拿「已停用」冒充一个真实状态
                        !bridgeConnected -> "未连接，暂时改不了"
                        !moduleKnown -> "正在读取当前状态…"
                        // 生效时机写在这里：不同开关机制不同（有的即时生效，
                        // 有的需重启抖音），不说明用户只能反复试
                        moduleEnabled -> "已启用 · 多数改动对已打开的抖音即时生效，" +
                            "部分需重启抖音；关闭后抖音里立刻恢复原样"
                        else -> "已停用 · 打开后重启抖音生效"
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
                // 子项常驻渲染：未启用/未连接时置灰预览（moduleEditable=false）
                RowDivider()
                SettingsGroupLabel("播放页")
                /*
                 * 「播放页精简」三档：关 / 精简组件 / 沉浸式。
                 * 底层仍是原有两个布尔（immersive_enabled 默认开、
                 * hide_flux_components 默认关），档位互斥写回：
                 *   关 → 两者都关；精简组件 → 只开 hide；沉浸式 → 只开 immersive。
                 * 读现有值推导档位：沉浸式开→沉浸式档（历史双开也按沉浸式显示，
                 * 下次保存写回互斥值）；否则精简开→精简档；都关→关。
                 * 精简组件需重启抖音（FluxComponentHook install 时读一次）。
                 */
                SettingsSegmentedRow(
                    title = "播放页精简",
                    description = when {
                        immersiveEnabled -> "沉浸式：全屏播放，点赞、标题等按钮先收起"
                        hideFluxComponents -> "精简组件：播放页不再显示点赞按钮、标题和音乐封面" +
                            "（不影响点赞本身）· 需重启抖音"
                        else -> "关：播放页保持抖音原样"
                    },
                    options = listOf("关", "精简组件", "沉浸式"),
                    selectedIndex = when {
                        immersiveEnabled -> 2
                        hideFluxComponents -> 1
                        else -> 0
                    },
                    enabled = moduleEditable,
                    onSelect = { index ->
                        val previousImmersive = immersiveEnabled
                        val previousHide = hideFluxComponents
                        immersiveEnabled = index == 2
                        hideFluxComponents = index == 1
                        writeModulePrefs(
                            listOf(
                                FilterPreferences.KEY_IMMERSIVE_ENABLED to immersiveEnabled,
                                FilterPreferences.KEY_HIDE_FLUX_COMPONENTS to hideFluxComponents,
                            ),
                            onRollback = {
                                immersiveEnabled = previousImmersive
                                hideFluxComponents = previousHide
                            },
                        )
                    },
                )
                // 子项「保留弹幕」只在沉浸式档显示：hook 侧 show_danmaku
                // 只在沉浸式真的生效时才被读到。
                Disclosure(visible = immersiveEnabled) {
                    SettingsSwitchRow(
                        nested = true,
                        title = "沉浸式保留弹幕",
                        description = "全屏沉浸时不隐藏弹幕层（关闭时弹幕随其他浮层一起收起）",
                        checked = showDanmaku,
                        enabled = moduleEditable,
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
                RowDivider()
                // 评论区媒体保存：入口是我们自己的悬浮按钮 + 选择框
                // （CommentHook），不依赖抖音混淆过的「保存到相册」链路。
                // 改这个开关要重启抖音（hook 是进程启动时装的）。
                SettingsSwitchRow(
                    title = "保存评论图片/语音",
                    description = "长按带图片或语音的评论时出现保存入口（图片进相册、语音转 MP3）· 需重启抖音",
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
                RowDivider()
                /*
                 * 「双击行为」三档：默认 / 防误触 / 进评论区。
                 * 底层仍是原有两个布尔（block_double_tap、double_tap_comments，
                 * 默认都关），档位互斥写回。读现有值推导档位：历史双开时
                 * hook 侧 DoubleTapGuard 先判进评论区，实际行为就是进评论区，
                 * 所以双开按「进评论区」档显示，下次保存写回互斥值。
                 */
                SettingsSegmentedRow(
                    title = "双击行为",
                    description = when {
                        doubleTapComments -> "进评论区：双击屏幕直接打开评论区（替代点赞）"
                        blockDoubleTap -> "防误触：双击屏幕不再点赞或跳进评论"
                        else -> "默认：双击点赞（抖音原行为）"
                    },
                    options = listOf("默认", "防误触", "进评论区"),
                    selectedIndex = when {
                        doubleTapComments -> 2
                        blockDoubleTap -> 1
                        else -> 0
                    },
                    enabled = moduleEditable,
                    onSelect = { index ->
                        val previousBlock = blockDoubleTap
                        val previousComments = doubleTapComments
                        blockDoubleTap = index == 1
                        doubleTapComments = index == 2
                        writeModulePrefs(
                            listOf(
                                FilterPreferences.KEY_BLOCK_DOUBLE_TAP to blockDoubleTap,
                                FilterPreferences.KEY_DOUBLE_TAP_COMMENTS to doubleTapComments,
                            ),
                            onRollback = {
                                blockDoubleTap = previousBlock
                                doubleTapComments = previousComments
                            },
                        )
                    },
                )
                RowDivider()
                SettingsGroupLabel("内容过滤")
                SettingsSwitchRow(
                    title = "跳过广告",
                    description = "自动划走信息流广告",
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
                RowDivider()
                // 这两个默认是 true（FilterPreferences.DEFAULT_SKIP_IMAGES/LIVES），
                // 之前没有入口 —— 用户在抖音里会莫名其妙被自动划走图文和直播，
                // 却找不到任何开关能关掉。
                SettingsSwitchRow(
                    title = "跳过图文",
                    description = "自动划走纯图文作品",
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
                RowDivider()
                SettingsSwitchRow(
                    title = "跳过直播",
                    description = "自动划走直播推荐",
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
                RowDivider()
                /*
                 * 视频关键词过滤：替代已移除的「跳过全部视频」。
                 * 原开关一旦打开会把整条 feed 全部划走，而且没有 UI 能关掉。
                 * 同样只有 video_keywords 一个键：留空 = 不过滤（hook 侧 keywords 为空直接返回）。
                 */
                SettingsSwitchRow(
                    title = "视频关键词过滤",
                    description = "标题或描述命中关键词的视频会被自动划走",
                    checked = videoKeywordText.isNotBlank(),
                    enabled = moduleEditable,
                    onChange = { enabled ->
                        if (enabled) {
                            // 之前关掉时保留的词表，优先拿来当草稿，省得重新输
                            val draft = videoKeywordText.ifBlank { keywordBackup }
                            keywordDraft = draft
                            keywordDialogOpen = true
                        } else {
                            /* 只有 video_keywords 一个键，留空 = 不过滤，所以关掉必须写空串。
                             *
                             * 但直接清掉太粗暴 —— 用户重新打开还得把词一个个敲回去。
                             * 这里把词表留在内存里，下次打开开关先恢复它，只让他确认一次。
                             */
                            val previousText = videoKeywordText
                            keywordBackup = videoKeywordText
                            videoKeywordText = ""
                            val saved = writeModulePrefString(
                                FilterPreferences.KEY_VIDEO_KEYWORDS,
                                "",
                                onRollback = { videoKeywordText = previousText },
                            )
                            if (saved) {
                                Toast.makeText(
                                    context,
                                    if (keywordBackup.isBlank()) "已关闭关键词过滤"
                                    else "已关闭，关键词已保留，重新开启可恢复",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                    },
                )
                Disclosure(visible = videoKeywordText.isNotBlank()) {
                    SettingsNavRow(
                        nested = true,
                        enabled = moduleEditable,
                        title = "关键词",
                        value = "${videoKeywordText.split(",").count { it.isNotBlank() }} 个",
                        onClick = {
                            keywordDraft = videoKeywordText
                            keywordDialogOpen = true
                        },
                    )
                }
                RowDivider()
                SettingsGroupLabel("下载")
                /*
                 * 下载画质。hook 侧只有 video_quality 一个字符串键，没有独立的「开/关」键：
                 * QualityHooks.enforcing() = moduleEnabled && !"auto".equals(qualitySetting)，
                 * 也就是 auto = 不干预。所以开关状态只能从值推导（auto = 关），
                 * 不新增一个 hook 侧没人读的键。
                 * 打开时不能替用户挑档位，直接弹选择器；没选就是没开。
                 */
                SettingsSwitchRow(
                    title = "指定下载画质",
                    // 只影响抖音内 ↓ 按钮下载（QualityHooks/FeedContentTracker），
                    // 不影响本应用粘贴链接后的下载 —— 不在入口写明，
                    // 用户会以为这里管的是 App 内的下载清晰度
                    description = "仅影响抖音内 ↓ 按钮下载的清晰度；本应用粘贴链接下载不受影响",
                    checked = videoQuality != FilterPreferences.QUALITY_AUTO,
                    enabled = moduleEditable,
                    onChange = { enabled ->
                        if (enabled) {
                            qualityDialogOpen = true
                        } else {
                            val previous = videoQuality
                            videoQuality = FilterPreferences.QUALITY_AUTO
                            writeModulePrefString(
                                FilterPreferences.KEY_VIDEO_QUALITY,
                                FilterPreferences.QUALITY_AUTO,
                                onRollback = { videoQuality = previous },
                            )
                        }
                    },
                )
                Disclosure(visible = videoQuality != FilterPreferences.QUALITY_AUTO) {
                    SettingsNavRow(
                        nested = true,
                        enabled = moduleEditable,
                        title = "画质档位",
                        value = when (videoQuality) {
                            "max" -> "最高可用"
                            else -> "${videoQuality}P"
                        },
                        onClick = { qualityDialogOpen = true },
                    )
                }
                RowDivider()
                SettingsGroupLabel("续火花")
                /*
                 * 续火花。独立偏好组（spark），不是 content_filter —— 名字必须严格一致。
                 * 归在总开关下面不是排版偏好：DouyinModule.onPackageReady 在
                 * module_enabled 为 false 时直接 return，SparkRunner 压根不会装。
                 * hook 侧每次执行前重读配置，所以这个开关本身不需要重启抖音。
                 */
                SettingsSwitchRow(
                    title = "续火花",
                    description = "打开抖音时自动给快断的火花发消息",
                    checked = sparkEnabled,
                    enabled = moduleEditable,
                    onChange = { enabled -> writeSparkEnabled(enabled) },
                )
                SettingsNavRow(
                    nested = true,
                    title = "续火花设置",
                    value = if (sparkEnabled) "已开启" else "未开启",
                    description = "规则、名单和手动续都在里面",
                    onClick = onNavigateToSpark,
                )
            }

            Spacer(Modifier.height(22.dp))
            BgSectionLabel("诊断", accent = null)

            SettingsCard(
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 4.dp),
            ) {
                SettingsNavRow(
                    title = "日志",
                    value = if (LogStore.isEnabled()) "${LogStore.lineCount()} 条" else "已关闭",
                    onClick = onNavigateToLogs,
                )
                RowDivider()
                SettingsNavRow(
                    title = "清除缓存",
                    value = cacheSizeBytes?.let { formatBytes(it) } ?: "计算中…",
                    description = "图片等临时文件，不影响下载的文件和设置",
                    onClick = { cacheDialogOpen = true },
                )
            }

            Spacer(Modifier.height(22.dp))
            BgSectionLabel("关于", accent = null)

            SettingsCard(
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 4.dp),
            ) {
                SettingsNavRow(
                    title = "关于抖音下载器",
                    value = "v${BuildConfig.VERSION_NAME}",
                    onClick = onNavigateToAbout,
                )
            }

            if (clearBackdropDialogOpen) {
                AlertDialog(
                    onDismissRequest = { clearBackdropDialogOpen = false },
                    title = { Text("清除自定义背景图？", fontWeight = FontWeight.Bold) },
                    text = { Text("清除后恢复默认背景，这张图需要重新从相册选择。", fontSize = 13.sp) },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                clearBackdropDialogOpen = false
                                onClearBackdrop()
                            },
                        ) { Text("清除") }
                    },
                    dismissButton = {
                        TextButton(onClick = { clearBackdropDialogOpen = false }) { Text("取消") }
                    },
                )
            }

            if (cacheDialogOpen) {
                AlertDialog(
                    onDismissRequest = { cacheDialogOpen = false },
                    title = { Text("清除缓存？", fontWeight = FontWeight.Bold) },
                    text = {
                        Text(
                            "将清除约 ${cacheSizeBytes?.let { formatBytes(it) } ?: "—"} " +
                                "图片等临时缓存，不影响下载的文件和设置。" +
                                "下次打开图片时会重新加载。",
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
                                            if (ok) "缓存已清除"
                                            else "清除缓存失败，可到系统设置里清除",
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                }
                            },
                        ) { Text("清除") }
                    },
                    dismissButton = {
                        TextButton(onClick = { cacheDialogOpen = false }) { Text("取消") }
                    },
                )
            }

            if (keywordDialogOpen) {
                AlertDialog(
                    onDismissRequest = { keywordDialogOpen = false },
                    title = { Text("视频关键词过滤", fontWeight = FontWeight.Bold) },
                    text = {
                        Column {
                            Text(
                                "标题或描述命中任一关键词的视频会被自动划走。" +
                                    "多个关键词用英文逗号分隔（输入中文逗号、顿号、分号会自动转换为英文逗号）；" +
                                    "留空表示不过滤。",
                                fontSize = 12.sp,
                                color = c.ink3,
                            )
                            Spacer(Modifier.height(10.dp))
                            BasicTextField(
                                value = keywordDraft,
                                // 输入时实时归一化：打「词、词2」立刻看到变成「词,词2」，
                                // 归一化结果直接反映在输入框里，不用等保存后才发现
                                onValueChange = { keywordDraft = normalizeKeywords(it) },
                                textStyle = TextStyle(fontSize = 14.sp, color = c.ink),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(c.surface, RoundedCornerShape(8.dp))
                                    .padding(10.dp),
                            )
                        }
                    },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                // 保存前再归一化一次兜底（防御：即使输入路径被绕过，
                                // 例如旧版本已存入的顿号分隔文本重新编辑时）。
                                // 写失败（未连接 / commit 失败）回滚并留在弹窗里，
                                // 不静默丢弃让用户以为已生效。
                                val previousText = videoKeywordText
                                videoKeywordText = normalizeKeywords(keywordDraft).trim()
                                val saved = writeModulePrefString(
                                    FilterPreferences.KEY_VIDEO_KEYWORDS,
                                    videoKeywordText,
                                    onRollback = { videoKeywordText = previousText },
                                )
                                if (saved) keywordDialogOpen = false
                            },
                            enabled = bridgeConnected,
                        ) { Text("保存") }
                    },
                    dismissButton = {
                        TextButton(onClick = { keywordDialogOpen = false }) { Text("取消") }
                    },
                )
            }

            // 下载画质选择。这个键在 hook 侧一直生效（QualityHooks 钉档位、
            // FeedContentTracker 按档位排 play_addr），但从来没有 UI —— 属于
            // 用户完全看不见、也改不了的隐形行为。
            if (qualityDialogOpen) {
                AlertDialog(
                    onDismissRequest = { qualityDialogOpen = false },
                    title = { Text("下载画质", fontWeight = FontWeight.Bold) },
                    text = {
                        Column {
                            Text(
                                "仅决定抖音内 ↓ 下载按钮拿到的文件清晰度，" +
                                    "不影响本应用粘贴链接后的下载（应用内下载固定 1080P）。" +
                                    "「跟随抖音」即不干预当前播放档位；" +
                                    "选具体档位时会尽量取该档，取不到则降级。",
                                fontSize = 12.sp,
                                color = c.ink3,
                            )
                            Spacer(Modifier.height(12.dp))
                            listOf(
                                "auto" to "跟随抖音（默认）",
                                "max" to "最高可用（按视频实际码率）",
                                "1080" to "1080P",
                                "720" to "720P",
                                "540" to "540P",
                            ).forEach { (key, label) ->
                                val selected = videoQuality == key
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        // 原来约 40dp 高，低于自家 44dp 标准
                                        .heightIn(min = 48.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .selectable(
                                            selected = selected,
                                            enabled = bridgeConnected,
                                            role = Role.RadioButton,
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
                                        .padding(horizontal = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Box(
                                        Modifier
                                            .size(18.dp)
                                            .clip(CircleShape)
                                            .background(if (selected) c.accent else c.surface)
                                            .border(
                                                1.dp,
                                                if (selected) c.accent else c.ink3.copy(alpha = 0.45f),
                                                CircleShape,
                                            ),
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    Text(
                                        label,
                                        fontSize = 14.sp,
                                        color = if (selected) c.ink else c.ink2,
                                    )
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
}

/* ═══════════════════════════════════════════════════════
   卡片容器 / 行组件（本页私有，等视觉组件库稳定后再下沉）
   ═══════════════════════════════════════════════════════ */

/**
 * 设置卡片：暖调玻璃底 + 1dp 细边 + 20dp 圆角（design/settings.html）。
 * 深浅主题都走 [LocalBgColors] token（surface / hair），
 * 对应设计稿的 rgba(255,255,255,.042) 底与 .13 边线。
 */
@Composable
private fun SettingsCard(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(horizontal = 18.dp, vertical = 4.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = LocalBgColors.current
    Column(
        modifier
            .fillMaxWidth()
            // 设置分组卡是结构面：它框住一整组设置项，比单个输入框重
            .bgGlassSurface(BgRadius.r3, BgGlassTier.STRUCTURAL)
            .padding(contentPadding),
        content = content,
    )
}

/** 行间细分隔线。 */
@Composable
private fun RowDivider() {
    val c = LocalBgColors.current
    Box(
        Modifier
            .fillMaxWidth()
            .height(1.dp)
            // 0.5 → 0.26：卡片内 13 条通宽细线，每条都到 50% 边线色时，
            // 整张卡片看起来像被切成表格。行与行的区隔靠行高和内容层级已经足够，
            // 线只留一个极轻的暗示。
            .background(c.hair.copy(alpha = 0.26f))
    )
}

/**
 * 渐进披露：父开关打开才展开子项。
 *
 * 收起时整块从布局里摘掉（不是置灰）—— 父功能没开时子项拨了也不会生效，
 * 留在页面上只会让人以为「改了会生效」。
 */
@Composable
private fun Disclosure(
    visible: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    val reduced = rememberReducedMotion()
    AnimatedVisibility(
        visible = visible,
        enter = if (reduced) {
            // §14：系统「移除动画」时去掉位移，只留 ≤80ms 的透明度微过渡
            fadeIn(tween(REDUCED_MOTION_MS))
        } else {
            // §3：用户点开的展开区可反复开关 —— spring 从当前值续接，
            // 展开中途反向收起不跳变、不重定向速度归零
            expandVertically(BgMotion.liquidSpring()) + fadeIn(tween(BgMotion.ENTER_MS))
        },
        exit = if (reduced) {
            fadeOut(tween(REDUCED_MOTION_MS))
        } else {
            // §7 空间一致性：垂直展开进来，就垂直收起出去，进出同一条路径
            shrinkVertically(BgMotion.liquidSpring()) + fadeOut(tween(BgMotion.EXIT_MS))
        },
    ) {
        Column(content = content)
    }
}

/** 可跳转的设置行：标题 + 描述（可选）+ 单值 + ›。行高 ≥56dp。 */
@Composable
private fun SettingsNavRow(
    title: String,
    value: String,
    onClick: () -> Unit,
    /** false 时整行置灰且真禁用（无按压反馈、TalkBack 宣布不可用）。 */
    enabled: Boolean = true,
    /** 可选副标题：入口行直接写明作用范围，用户不必点开才知道 */
    description: String? = null,
    /** 子项：左缩进一档 + 标题字号/颜色弱一档，从属关系一眼可见。 */
    nested: Boolean = false,
) {
    val c = LocalBgColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .alpha(if (enabled) 1f else 0.55f)
            .pressable(onClick = onClick, enabled = enabled)
            .padding(start = if (nested) BgSpace.rowY else 0.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            if (nested) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.ink2,
                )
            } else {
                Text(
                    text = title,
                    fontFamily = FontFamily.SansSerif,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.W500,
                    color = c.ink,
                )
            }
            if (description != null) {
                Spacer(Modifier.height(3.dp))
                Text(
                    text = description,
                    fontFamily = FontFamily.SansSerif,
                    fontSize = 11.5.sp,
                    lineHeight = 17.sp,
                    color = c.ink3,
                )
            }
        }
        Text(
            text = value,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            color = c.ink3,
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = "›",
            fontFamily = FontFamily.Monospace,
            fontSize = 15.sp,
            color = c.ink3,
        )
    }
}

/** 分组小标题（卡片内）。 */
@Composable
private fun SettingsGroupLabel(text: String) {
    val c = LocalBgColors.current
    Text(
        text = text,
        fontFamily = FontFamily.Monospace,
        fontSize = 10.5.sp,
        letterSpacing = 0.6.sp,
        color = c.ink3,
        modifier = Modifier.padding(top = 14.dp, bottom = 2.dp),
    )
}

/** 三档选择行：标题 + 描述 + BgSegmented。未连接时置灰且不可选。 */
@Composable
private fun SettingsSegmentedRow(
    title: String,
    description: String,
    options: List<String>,
    selectedIndex: Int,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
) {
    val c = LocalBgColors.current
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 10.dp, bottom = 10.dp)
            .alpha(if (enabled) 1f else 0.55f),
    ) {
        Text(
            text = title,
            fontFamily = FontFamily.SansSerif,
            fontSize = 14.5.sp,
            fontWeight = FontWeight.W500,
            color = c.ink,
        )
        Spacer(Modifier.height(3.dp))
        Text(
            text = description,
            fontFamily = FontFamily.SansSerif,
            fontSize = 11.5.sp,
            lineHeight = 17.sp,
            color = c.ink3,
        )
        Spacer(Modifier.height(10.dp))
        // 置灰真禁用：BgSegmented enabled=false 时无按压反馈、语义宣布不可用，
        // 不再靠透明拦截层吞点击。
        BgSegmented(
            options = options,
            selectedIndex = selectedIndex,
            onSelect = onSelect,
            modifier = Modifier.fillMaxWidth(),
            enabled = enabled,
        )
    }
}

/** 开关行：标题 + 描述 + 自绘开关。行高 ≥56dp。 */
@Composable
private fun SettingsSwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    /**
     * false 时整行置灰、点击无效。远程偏好拿不到（LSPosed 服务未连接）时用这个 ——
     * 让用户看见「这不能用」，而不是拨一个只会写进死数据的开关。
     */
    enabled: Boolean = true,
    /** 子项：左缩进一档 + 标题字号/颜色弱一档，从属关系一眼可见。 */
    nested: Boolean = false,
) {
    val c = LocalBgColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(start = if (nested) BgSpace.rowY else 0.dp, top = 10.dp, bottom = 10.dp)
            // 不可用时整行置灰。不是「点了没反应」，而是看起来就不能点 ——
            // 远程偏好拿不到时拨开关只会写进一份没人读的数据。
            .alpha(if (enabled) 1f else 0.55f)
            // 整行可点：56dp 高的一行里原来只有右侧那个开关能点，
            // 手指落在标题上是没反应的 —— 这是移动端最常见的「看着能点其实点不到」。
            // toggleable 带 role=Switch，TalkBack 会把整行读成「开关名，已开启，双击切换」，
            // 顺带把行级语义合并掉，不用再单独加 semantics(mergeDescendants)。
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onChange,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            if (nested) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.ink2,
                )
            } else {
                Text(
                    text = title,
                    fontFamily = FontFamily.SansSerif,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.W500,
                    color = c.ink,
                )
            }
            Spacer(Modifier.height(3.dp))
            Text(
                text = description,
                fontFamily = FontFamily.SansSerif,
                fontSize = 11.5.sp,
                lineHeight = 17.sp,
                color = c.ink3,
            )
        }
        Spacer(Modifier.width(14.dp))
        // 内层开关只画视觉：整行已经是 toggleable(role=Switch, enabled)，
        // 内层再挂一个 toggleable 会让 TalkBack 在同一行聚焦两次，
        // 置灰时内层还会宣布「可用」。
        BgSettingSwitch(checked = checked)
    }
}

/* ═══════════════════════════════════════════════════════
   分段控件（主题模式三分选，本页私有实现）
   视觉参照 design/settings.html：
     - 选中：rgba(255,255,255,.13) 底 + 白字 + 字重 650
     - 未选：透明底 + 三级文字色
     - 整行 44dp 触控，内项 ≥38dp 高
   ═══════════════════════════════════════════════════════ */

@Composable
private fun ThemeSegmented(
    selected: ThemeMode,
    onSelect: (ThemeMode) -> Unit,
) {
    // 用 BgSegmented 而不是内联实现：滑块主体走 spring、移动时短暂拉伸、
    // 圆角跟着从 12dp 变 17dp 再收回，后面还跟一层延迟 60ms 的拖尾。
    // 内联版是「选中色块直接跳过去」，一个过渡都没有 —— 那是标签页，不是液态玻璃。
    val modes = remember { listOf(ThemeMode.SYSTEM, ThemeMode.DARK, ThemeMode.LIGHT) }
    val labels = remember { listOf("跟随系统", "深色", "浅色") }

    // 圆形揭示的圆心 = 被点的那个按钮的中心。
    // 拿整条分段控件的窗口坐标，再按三等分算出被点段的中心：
    // 用户点「深色」，圆就从「深色」两个字那里开始扩散，而不是屏幕中心 ——
    // 变化的空间来源和手指落点是同一个东西，眼睛才不会觉得颜色是凭空变的。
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
                // 拿不到协调器（预览 / 无 Activity）就走原来的瞬时切换
                onSelect(mode)
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .onGloballyPositioned { segBounds = it.boundsInWindow() },
    )
}

/* ═══════════════════════════════════════════════════════
   自绘开关（视觉 48x28，热区 44dp）
     - 关：raise 底 + hair 边，knob 跟随主题（深色主题下近白）
     - 开：accent（#FF7A3A）底 + 同色边，knob 压橙底色 accentInk
   不依赖 BgControls 里尚未完工的开关组件。
   ═══════════════════════════════════════════════════════ */

@Composable
private fun BgSettingSwitch(
    checked: Boolean,
) {
    val c = LocalBgColors.current
    val reduced = rememberReducedMotion()
    // 拨杆是用户点触发的位移：spring 从当前值续接（§3 可打断）、临界阻尼不过冲
    //（§4 默认档，与原默认 spring 参数一致）。§14：系统「移除动画」时 snap()
    // 直接到位，位移不参与动画；开关本身无透明度过渡。
    val knobSpec: AnimationSpec<Dp> = if (reduced) snap<Dp>() else BgMotion.liquidSpring<Dp>()
    val knobStart by animateDpAsState(
        targetValue = if (checked) 23.dp else 3.dp,
        animationSpec = knobSpec,
        label = "knobStart",
    )
    Box(
        Modifier.size(width = 56.dp, height = 44.dp),
        contentAlignment = Alignment.Center,
    ) {
        val trackShape = RoundedCornerShape(14.dp)
        Box(
            Modifier
                .size(width = 48.dp, height = 28.dp)
                .clip(trackShape)
                .background(if (checked) c.accent else c.raise)
                .border(1.dp, if (checked) c.accent else c.hair, trackShape)
        ) {
            Box(
                Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = knobStart)
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(if (checked) c.accentInk else c.ink)
            )
        }
    }
}


/* ═══════════════════════════════════════════════════════
   清缓存（诊断节入口）：只清 cacheDir / externalCacheDir 内容，
   不碰下载文件（外部 files 目录）与设置。
   ═══════════════════════════════════════════════════════ */

private fun cacheDirs(context: android.content.Context): List<File> =
    listOfNotNull(context.cacheDir, context.externalCacheDir)

/** 递归算目录大小；读不到的文件按 0 计，不抛异常。 */
private fun dirSize(file: File): Long {
    if (!file.exists()) return 0L
    if (file.isFile) return file.length()
    return file.listFiles()?.sumOf { dirSize(it) } ?: 0L
}

/** 删掉目录里的全部内容（保留目录本身，系统与图片库还要往里写）。 */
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
