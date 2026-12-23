package com.knightlsy.douyin

import com.knightlsy.douyin.ui.components.AppToastHost
import com.knightlsy.douyin.ui.components.BgConfirmSheet

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.unit.IntSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.knightlsy.douyin.data.ThemeMode
import com.knightlsy.douyin.navigation.AppNavigation
import com.knightlsy.douyin.ui.theme.DouyinDownloaderTheme
import com.knightlsy.douyin.ui.theme.LocalThemeReveal
import com.knightlsy.douyin.ui.theme.ThemeRevealState
import com.knightlsy.douyin.ui.update.ForceUpdateFlow
import com.knightlsy.douyin.viewmodel.MainViewModel

class MainActivity : ComponentActivity() {

    /**
     * 与 Compose 里的 `viewModel()` 是同一个实例 —— 两者都挂在 Activity 的
     * ViewModelStore 上，且 MainViewModel 是 AndroidViewModel，默认 factory 可用。
     *
     * 在这里持有一份，是为了能在 onResume() 里触发剪贴板检查：
     * 用户从抖音复制链接后切回来，Activity 只是 resume，Compose 不会重组，
     * 放进 Activity 生命周期才能拿到这次「回到前台」的时机。
     */
    private val mainViewModel: MainViewModel by viewModels()

    /**
     * 壁纸刷新信号。
     *
     * 用户可能在别处换了壁纸再切回来，此时 Compose 没有任何状态变化、不会重组，
     * Theme 里的壁纸缓存就一直是旧的。每次 onResume 递增这个值，
     * Theme 收到新 key 后重新比对壁纸 ID，变了才真正重算。
     */
    private val wallpaperTick = mutableIntStateOf(0)

    /**
     * 通知权限的应用内说明 sheet 是否显示。第一次下载时先弹说明、
     * 用户点确认才拉系统权限框，不再 toast 与系统框同弹。
     */
    private val showNotificationRationale = mutableStateOf(false)

    // 权限 launcher 必须在 STARTED 之前注册，所以放字段初始化；
    // 第一次下载时（已 RESUMED）再 registerForActivityResult 会抛异常。
    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    private val legacyStoragePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) mainViewModel.onLegacyStoragePermissionDenied()
        }

    override fun onResume() {
        super.onResume()
        // 每次回到前台都看一眼剪贴板。autoPasteFromClipboard 内部只在
        // 输入框为空时才填，不会覆盖用户正在编辑的内容。
        mainViewModel.autoPasteFromClipboard()
        // 壁纸可能变了，让 Theme 重算一次（内部比对 ID，没变就直接命中缓存）
        wallpaperTick.intValue++
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // configChanges 已声明、launchMode 默认 standard 时分享可能走新实例，
        // 但 singleTop/任务复用时走这里；两种路径都要处理分享文本。
        setIntent(intent)
        handleShareIntent(intent)
    }

    /**
     * 处理「分享到抖音下载器」。
     *
     * Manifest 声明了 ACTION_SEND text/plain，但原来 onCreate/onNewIntent
     * 都不读 EXTRA_TEXT —— 在抖音点分享选本 App，打开后链接没进来，
     * 只能靠剪贴板自动填充兜底（剪贴板里还不一定是这条）。
     * 提取与解析复用 ViewModel 的剪贴板同款逻辑（extractUrl + parseAndPreview）。
     */
    private fun handleShareIntent(intent: Intent?) {
        // 三个入口同一条处理链（审查条目 21）：
        //  SEND         分享到本应用，文本在 EXTRA_TEXT
        //  VIEW         点开 v.douyin.com 等链接，链接在 data
        //  PROCESS_TEXT 长按选中文本「用下载器解析」，文本在 EXTRA_PROCESS_TEXT
        // launchMode=singleTop：App 已打开时走 onNewIntent，不再叠新 Activity。
        val text = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            Intent.ACTION_PROCESS_TEXT ->
                intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
            else -> null
        }?.takeIf { it.isNotBlank() } ?: return
        mainViewModel.onSharedText(text)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 通知权限不在冷启动申请（审查条目 18）：新用户还没看到价值先被要权限，
        // 拒绝后完成通知永久静默。改到第一次下载时由 MainScreen 触发
        // requestNotificationPermissionIfNeeded，并先说明用途。
        requestLegacyStoragePermission()
        // 只在冷启动处理分享：重建（savedInstanceState != null）时 intent 还是
        // 旧的那条，重复处理会把用户正在看的解析结果冲掉再解析一遍。
        if (savedInstanceState == null) handleShareIntent(intent)
        setContent {
            val mainViewModel: MainViewModel = viewModel()
            val themeMode by mainViewModel.themeMode.collectAsState()
            // 跟随系统：直接读系统的深色状态，系统切换时 Compose 会重组，
            // 无需重建 Activity（Manifest 已声明 configChanges="uiMode"）。
            val systemDark = isSystemInDarkTheme()
            val isDarkMode = when (themeMode) {
                ThemeMode.SYSTEM -> systemDark
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            val context = this@MainActivity

            // 背景只有一个来源：用户手动选的图。有图就画，没有就是纯纸色底。
            val hasCustomBackdrop by mainViewModel.hasCustomBackdrop.collectAsState()
            val accentFromWallpaper by mainViewModel.accentFromWallpaper.collectAsState()
            // 选/清除自定义背景图时由 ViewModel 递增；与 onResume 的 tick 相加，
            // 两者任一变化都会让 Theme 里的 remember 重算。
            val vmWallpaperTick by mainViewModel.wallpaperTick.collectAsState()

            // 主题切换的圆形揭示协调器。浅色↔深色时不再整屏「啪」地换色，
            // 而是从触发它的那个按钮位置扩散一个圆，把旧画面擦掉。
            val revealScope = rememberCoroutineScope()
            val themeReveal = remember(this@MainActivity) {
                ThemeRevealState(this@MainActivity, revealScope)
            }

            CompositionLocalProvider(LocalThemeReveal provides themeReveal) {
                Box(Modifier.fillMaxSize()) {
                    DouyinDownloaderTheme(
                        darkTheme = isDarkMode,
                        wallpaperMood = hasCustomBackdrop,
                        accentFromWallpaper = accentFromWallpaper,
                        wallpaperRefreshKey = wallpaperTick.intValue + vmWallpaperTick,
                    ) {
                        // color 必须透明：Theme 在 content() 之前已经画好了纸色底 + 壁纸层，
                        // Surface 再铺一层不透明 background 就会把壁纸整个盖掉。
                        // 这是「背景功能无效」的第二层遮挡（第一层是各 Screen 的 background(c.paper)）。
                        Surface(
                            modifier = Modifier.fillMaxSize(),
                            color = Color.Transparent,
                        ) {
                            AppNavigation(mainViewModel)
                        }

                        // 强制更新链路只依赖 context，不依赖 Activity，整体在 ui/update。
                        // 必须放在 Theme 内部调用 —— 弹窗要读 LocalBgColors。
                        ForceUpdateFlow(context)

                        // 顶部胶囊 toast 宿主（样机 .toast）：Theme 内读
                        // LocalBgColors，压在页面与更新页之上、不挡触摸。
                        AppToastHost()

                        // 通知权限说明（第一次下载时）：先说清用途，
                        // 点「开启通知」才拉系统框；点暂不/划掉都算问过，
                        // 不再反复弹（拒绝后保持静默，下载不受影响）。
                        if (showNotificationRationale.value) {
                            BgConfirmSheet(
                                title = "开启通知提醒",
                                message = "下载进度和完成提醒会通过通知告诉你，" +
                                    "切到后台也能看到。不开启也能正常下载，" +
                                    "只是没有通知栏提醒。",
                                confirmText = "开启通知",
                                cancelText = "暂不开启",
                                onConfirm = {
                                    showNotificationRationale.value = false
                                    markNotificationAsked()
                                    notificationPermissionLauncher.launch(
                                        Manifest.permission.POST_NOTIFICATIONS
                                    )
                                },
                                onDismiss = {
                                    showNotificationRationale.value = false
                                    markNotificationAsked()
                                },
                            )
                        }
                    }

                    // 旧主题快照覆盖层：圆内挖空，让下面的新主题透出来。
                    // 半径涨到盖住整屏对角线时，旧画面已经全部被擦掉，回调里把
                    // snapshot 置空，这一层随之移除。
                    themeReveal.snapshot?.let { snap ->
                        Box(
                            Modifier
                                .fillMaxSize()
                                .drawWithContent {
                                    val hole = Path().apply {
                                        addOval(
                                            Rect(
                                                center = themeReveal.center,
                                                radius = themeReveal.radius,
                                            )
                                        )
                                    }
                                    // Difference = 从整块矩形里减去这个圆
                                    clipPath(hole, ClipOp.Difference) {
                                        drawImage(
                                            image = snap,
                                            dstSize = IntSize(
                                                size.width.toInt(),
                                                size.height.toInt(),
                                            ),
                                        )
                                    }
                                }
                        )
                    }
                }
            }
        }
    }

    /**
     * 第一次下载时申请通知权限（只申请一次）。
     *
     * 先弹应用内说明 sheet，用户点确认才拉系统权限框（此前 toast 与
     * 系统框同弹，说明一闪就被系统框盖住）。说明里点暂不、划掉或在
     * 系统框拒绝，都记为已问过、不再反复弹；下载本身不受影响
     * （任务卡仍有进度），只是没有通知栏提醒。
     */
    fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        ) return
        val settings = com.knightlsy.douyin.data.DownloadSettings(this)
        if (settings.notificationAsked()) return
        showNotificationRationale.value = true
    }

    /** 记为已问过通知权限（说明确认/暂不都算），之后不再弹。 */
    private fun markNotificationAsked() {
        com.knightlsy.douyin.data.DownloadSettings(this).setNotificationAsked()
    }

    /**
     * Android 8/9（API 26-28）保存到公共 Movies/Pictures 目录需要
     * WRITE_EXTERNAL_STORAGE 运行时权限。Manifest 里声明了（maxSdk 28），
     * 但原来从未申请 —— 老设备下载写文件直接 Permission denied，
     * 重试 3 次后报「下载失败」，用户完全不知道是权限问题。
     * API 29+ 走 MediaStore 不需要这个权限，不要多申请。
     */
    private fun requestLegacyStoragePermission() {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                legacyStoragePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
    }
}
