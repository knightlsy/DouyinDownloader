package com.knightlsy.douyin.navigation

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.knightlsy.douyin.data.DownloadStatus
import com.knightlsy.douyin.ui.components.BgGlassTier
import com.knightlsy.douyin.ui.components.bgGlassSurface
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.screen.AboutScreen
import com.knightlsy.douyin.ui.screen.HistoryScreen
import com.knightlsy.douyin.ui.screen.LogScreen
import com.knightlsy.douyin.ui.screen.MainScreen
import com.knightlsy.douyin.ui.screen.SettingsScreen
import com.knightlsy.douyin.ui.screen.SparkScreen
import com.knightlsy.douyin.ui.theme.BgMotion
import com.knightlsy.douyin.ui.theme.BgRadius
import com.knightlsy.douyin.ui.theme.BgSpace
import com.knightlsy.douyin.ui.theme.CjkTabLabel
import com.knightlsy.douyin.ui.theme.LocalBgColors
import com.knightlsy.douyin.ui.theme.rememberReducedMotion
import com.knightlsy.douyin.viewmodel.HistoryViewModel
import com.knightlsy.douyin.viewmodel.MainViewModel

/**
 * 一级路由：浮动胶囊底栏四格（首页 / 历史 / 设置 / 关于）。
 * 续火花（spark）与日志（logs）是三级页，不进底栏：
 * 进入时底栏保持可见并高亮「设置」（从首页模块条进续火花时高亮首页）。
 */
private val MainTabs = listOf(
    "main" to "首页",
    "history" to "历史",
    "settings" to "设置",
    "about" to "关于",
)

/** 三级页（push/pop 转场）：日志、续火花。 */
private fun isChildScreen(screen: String): Boolean =
    screen == "logs" || screen == "spark"

/**
 * 当前屏幕对应的底栏高亮：三级页归到它的父级
 * （日志→设置；续火花→来处，首页模块条或设置）。
 */
private fun tabRouteOf(screen: String, sparkFrom: String): String = when (screen) {
    "logs" -> "settings"
    "spark" -> sparkFrom
    else -> screen
}

/**
 * 页面左右顺序，决定同层切换动画方向（序号变大 = 新页从右滑入）。
 * 三级页排在最后，与父级之间走 push/pop，不走同层平移。
 */
private fun screenOrder(screen: String): Int = when (screen) {
    "main" -> 0
    "history" -> 1
    "settings" -> 2
    "about" -> 3
    "logs" -> 4
    "spark" -> 4
    else -> 0
}

/**
 * 某个页面返回到哪里 —— 返回层级的唯一事实源。
 * 系统返回键与页面内返回行共用，避免两条路径去不同地方。
 */
private fun parentOf(screen: String, sparkFrom: String): String = when (screen) {
    "logs" -> "settings"
    "spark" -> sparkFrom
    else -> "main"
}

@Composable
fun AppNavigation(mainViewModel: MainViewModel) {
    // rememberSaveable：转屏/深浅色切换重建 Activity 时不被扔回首页
    var currentScreen by rememberSaveable { mutableStateOf("main") }
    var pendingReparseUrl by rememberSaveable { mutableStateOf<String?>(null) }
    // 续火花来处：首页模块条 / 设置页，决定返回与底栏高亮
    var sparkFrom by rememberSaveable { mutableStateOf("settings") }
    val historyViewModel: HistoryViewModel = viewModel()
    val themeMode by mainViewModel.themeMode.collectAsState()
    val wallpaperMood by mainViewModel.wallpaperMood.collectAsState()
    val accentFromWallpaper by mainViewModel.accentFromWallpaper.collectAsState()
    val wallpaperDiag by mainViewModel.wallpaperDiag.collectAsState()
    val hasCustomBackdrop by mainViewModel.hasCustomBackdrop.collectAsState()

    BackHandler(enabled = currentScreen != "main") {
        currentScreen = parentOf(currentScreen, sparkFrom)
    }

    // 首页有活跃下载任务时返回键只退后台，不退出应用（任务继续跑；
    // 无活跃任务时不拦截，走系统默认退出）。活跃判定同 MainScreen。
    val downloadTasks by mainViewModel.downloadTasks.collectAsState()
    val hasActiveDownload = downloadTasks.any {
        it.status == DownloadStatus.PENDING ||
            it.status == DownloadStatus.DOWNLOADING ||
            it.status == DownloadStatus.CANCELLING
    }
    val context = LocalContext.current
    BackHandler(enabled = currentScreen == "main" && hasActiveDownload) {
        (context as? Activity)?.moveTaskToBack(true)
    }

    // 历史页「重新解析」：url 经 LaunchedEffect 触发，避免 composition 期副作用
    LaunchedEffect(pendingReparseUrl) {
        pendingReparseUrl?.let { url ->
            mainViewModel.downloadFromUrl(url)
            pendingReparseUrl = null
        }
    }

    val goBack: () -> Unit = {
        currentScreen = parentOf(currentScreen, sparkFrom)
    }

    // 键盘弹起时底栏收起，内容区 imePadding 顶起，不盖输入框
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val reducedMotion = rememberReducedMotion()
    // 底栏让位跟底栏滑出同一条 spring 平滑收放，不再 84→0 二值跳变；
    // imePadding 随键盘 insets 动画增长，两者同向过渡不打架。
    val dockClearance by animateDpAsState(
        targetValue = if (imeVisible) 0.dp else DockClearance,
        animationSpec = if (reducedMotion) snap() else DockSpring,
        label = "dock_clearance",
    )

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier
                .widthIn(max = 640.dp)
                .fillMaxSize()
                .safeDrawingPadding(),
        ) {
            // 三级页返回行：日志页自带返回行（onBack 接线），
            // 续火花页靠这里。标题由各页自己的大标题承担，导航层不再画标题栏。
            if (currentScreen == "spark") {
                ChildBackRow(
                    label = if (sparkFrom == "main") "‹ 首页" else "‹ 设置",
                    onBack = goBack,
                )
            }

            Box(
                Modifier
                    .weight(1f)
                    .imePadding()
                    // 给浮动底栏让位：内容滚到最底也不被胶囊盖住
                    .padding(bottom = dockClearance),
            ) {
                val screenStates = rememberSaveableStateHolder()
                AnimatedContent(
                    targetState = currentScreen,
                    transitionSpec = {
                        val forward = screenOrder(targetState) >= screenOrder(initialState)
                        val enter: EnterTransition
                        val exit: ExitTransition
                        if (reducedMotion) {
                            enter = EnterTransition.None
                            exit = ExitTransition.None
                        } else when {
                            // push：子页全幅滑入、父页全幅左移出（两页相邻不重叠，
                            // 透明页面不会穿字）
                            isChildScreen(targetState) && !isChildScreen(initialState) -> {
                                enter = slideInHorizontally(PageSlideTween) { it }
                                exit = slideOutHorizontally(PageSlideTween) { -it }
                            }
                            // pop：push 的严格逆过程
                            isChildScreen(initialState) && !isChildScreen(targetState) -> {
                                enter = slideInHorizontally(PageSlideTween) { -it }
                                exit = slideOutHorizontally(PageSlideTween) { it }
                            }
                            // 同层切换：方向跟随点击方向
                            else -> {
                                enter = slideInHorizontally(PageSlideTween) {
                                    if (forward) it else -it
                                }
                                exit = slideOutHorizontally(PageSlideTween) {
                                    if (forward) -it else it
                                }
                            }
                        }
                        (enter togetherWith exit).using(SizeTransform(clip = false))
                    },
                    label = "screen_transition",
                ) { screen ->
                    screenStates.SaveableStateProvider(screen) {
                        when (screen) {
                            "main" -> MainScreen(
                                viewModel = mainViewModel,
                                onSelectTab = { route ->
                                    if (route == "spark") sparkFrom = "main"
                                    if (route != currentScreen) currentScreen = route
                                },
                            )
                            "settings" -> SettingsScreen(
                                themeMode = themeMode,
                                onCycleTheme = { mainViewModel.toggleDarkMode() },
                                onSelectTheme = { mode -> mainViewModel.setThemeMode(mode) },
                                onNavigateToLogs = { currentScreen = "logs" },
                                onNavigateToSpark = {
                                    sparkFrom = "settings"
                                    currentScreen = "spark"
                                },
                                wallpaperMood = wallpaperMood,
                                onWallpaperMoodChange = { mainViewModel.setWallpaperMood(it) },
                                accentFromWallpaper = accentFromWallpaper,
                                onAccentFromWallpaperChange = {
                                    mainViewModel.setAccentFromWallpaper(it)
                                },
                                wallpaperDiag = wallpaperDiag,
                                hasCustomBackdrop = hasCustomBackdrop,
                                onPickBackdrop = { uri -> mainViewModel.applyCustomBackdrop(uri) },
                                onClearBackdrop = { mainViewModel.clearCustomBackdrop() },
                            )
                            "logs" -> LogScreen(onBack = goBack)
                            "history" -> HistoryScreen(
                                viewModel = historyViewModel,
                                onReparse = { url ->
                                    pendingReparseUrl = url
                                    currentScreen = "main"
                                },
                                onGoParse = { currentScreen = "main" },
                            )
                            "about" -> AboutScreen()
                            "spark" -> SparkScreen()
                        }
                    }
                }
            }
        }

        // 浮动胶囊底栏：在内容动画之外，转场时静止；键盘弹起时滑出
        AnimatedVisibility(
            visible = !imeVisible,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = if (reducedMotion) {
                fadeIn(tween(80))
            } else {
                slideInVertically(BgMotion.liquidSpring()) { it } +
                    fadeIn(tween(BgMotion.ENTER_MS))
            },
            exit = if (reducedMotion) {
                fadeOut(tween(80))
            } else {
                slideOutVertically(BgMotion.liquidSpring()) { it } +
                    fadeOut(tween(BgMotion.EXIT_MS))
            },
        ) {
            DockBar(
                currentRoute = tabRouteOf(currentScreen, sparkFrom),
                onSelect = { route ->
                    if (route != currentScreen) currentScreen = route
                },
                modifier = Modifier
                    .widthIn(max = 640.dp)
                    .fillMaxWidth()
                    .safeDrawingPadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 14.dp),
            )
        }
    }
}

/** 内容区底部给胶囊栏的让位：栏高 58 + 底边距 14 + 呼吸 12。 */
private val DockClearance = 84.dp

/** 页面转场：固定 320ms 横向平移（理由见旧版注释：无手势输入，spring 尾段拖沓）。 */
private val PageSlideTween = tween<IntOffset>(320, easing = FastOutSlowInEasing)

/** 底栏选中胶囊与文字共用的 spring（临界阻尼，可中途反向续接）。 */
private val DockSpring = BgMotion.liquidSpring<Dp>(
    dampingRatio = 1f,
    stiffness = Spring.StiffnessMediumLow,
)
private val DockTextSpring = BgMotion.liquidSpring<Color>(
    dampingRatio = 1f,
    stiffness = Spring.StiffnessMediumLow,
)

/** 三级页返回行（续火花用；日志页自带）。 */
@Composable
private fun ChildBackRow(label: String, onBack: () -> Unit) {
    val c = LocalBgColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = BgSpace.gutter - 8.dp, top = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .heightIn(min = 44.dp)
                .clip(CircleShape)
                .semantics { contentDescription = "返回" }
                .pressable(onClick = onBack)
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = c.ink2,
            )
        }
        Spacer(Modifier.width(4.dp))
    }
}

/**
 * 浮动胶囊底栏（样机 .dock）：液态玻璃结构面、整栏胶囊，
 * 选中格一块灰胶囊平滑滑动，文字提亮；不参与页面转场。
 *
 * 固定高 58dp：内部 BoxWithConstraints/Row 全是 fillMaxSize 链，
 * heightIn(min=) 会撑满父容器（2026-12-23 Tab 事故），绝不能改。
 */
@Composable
private fun DockBar(
    currentRoute: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalBgColors.current
    Box(
        modifier
            .height(58.dp)
            .bgGlassSurface(BgRadius.r4, BgGlassTier.STRUCTURAL)
            .padding(6.dp),
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val tabWidth = maxWidth / MainTabs.size
            val selectedIndex = MainTabs
                .indexOfFirst { it.first == currentRoute }
                .coerceAtLeast(0)
            val pillX by animateDpAsState(
                targetValue = tabWidth * selectedIndex,
                animationSpec = DockSpring,
                label = "dock_pill_x",
            )
            // 选中胶囊
            Box(
                Modifier
                    .offset(x = pillX)
                    .width(tabWidth)
                    .height(maxHeight)
                    .clip(CircleShape)
                    .background(c.ink.copy(alpha = 0.10f)),
            )
            Row(Modifier.fillMaxSize()) {
                MainTabs.forEach { (route, label) ->
                    DockItem(
                        label = label,
                        selected = route == currentRoute,
                        modifier = Modifier.weight(1f),
                        onClick = { onSelect(route) },
                    )
                }
            }
        }
    }
}

@Composable
private fun DockItem(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val c = LocalBgColors.current
    val textColor by animateColorAsState(
        targetValue = if (selected) c.ink else c.inkInactive,
        animationSpec = DockTextSpring,
        label = "dock_text_color",
    )
    Box(
        modifier
            .fillMaxSize()
            .semantics {
                role = Role.Tab
                this.selected = selected
            }
            .pressable(onClick = onClick, role = null),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = CjkTabLabel,
            color = textColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
