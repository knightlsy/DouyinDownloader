package com.knightlsy.douyin.navigation

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.onClick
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
import com.knightlsy.douyin.ui.components.bgHazeGlass
import com.knightlsy.douyin.ui.components.rememberBgHaze
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.screen.AboutScreen
import com.knightlsy.douyin.ui.screen.HistoryScreen
import com.knightlsy.douyin.ui.screen.LogScreen
import com.knightlsy.douyin.ui.screen.MainScreen
import com.knightlsy.douyin.ui.screen.SettingsScreen
import com.knightlsy.douyin.ui.screen.SparkScreen
import com.knightlsy.douyin.ui.theme.BgMotion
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
    // Dock 是悬浮毛玻璃：内容全高铺到 Dock 背后被虚化透出，
    // 不再用底部 padding 把滚动内容硬切在 Dock 上方（截图里那圈
    // 实色底带就是 84dp 让位区）。最后一行靠各页滚动内边距滚出。
    val haze = rememberBgHaze()

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier
                .widthIn(max = 640.dp)
                .fillMaxSize()
                .hazeSource(haze)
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
                    .imePadding(),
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
                haze = haze,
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

/** 各页滚动内容底部内边距需 ≥ 此值，最后一行才能滚到 Dock 上方。 */
private const val DockClearanceDp = 96

/** 页面转场：固定 320ms 横向平移（理由见旧版注释：无手势输入，spring 尾段拖沓）。 */
private val PageSlideTween = tween<IntOffset>(320, easing = FastOutSlowInEasing)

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
 * 浮动胶囊底栏：iOS 26 Liquid Glass 质感的悬浮毛玻璃。
 *
 * - 本体用 Haze 真采样模糊（bgHazeGlass）：背后滚动内容透出并虚化，
 *   底色不透明度约 66%，比旧结构面稍实；无整宽实色底带，
 *   内容从 Dock 两侧与下方透过。
 * - 边缘光：顶部细亮边 + 底部微暗边用纵向渐变描边模拟折射高光，
 *   再叠顶部内高光短渐变。Compose 无真折射，这是模拟。
 * - 选中指示器是液态水滴：点按时弹簧流动过去并拉伸回弹；
 *   按住可左右拖动跟随手指，速度越快横向拉伸越明显、纵向微压，
 *   松手吸附最近 tab（拖出范围也吸附最近，不回弹原位），
 *   吸附带欠阻尼回弹 + 轻触感。拖动中文字颜色按水滴距离渐变。
 * - 手势在整栏统一接管（点按与拖动同一 pointerInput），
 *   横向拖动消费事件，不触发页面横滑/列表滚动。
 * - 减少动态时：无拉伸、无回弹，直接吸附切换。
 *
 * 固定高 58dp：内部 fillMaxSize 链，heightIn(min=) 会撑满父容器
 * （2026-12-23 Tab 事故），绝不能改。
 *
 * 手感参数（方便调）：吸附弹簧 stiffness=320、dampingRatio=0.58；
 * 拉伸系数 scaleX = 1 + min(|速度|/5200, 0.38)，scaleY 反向微压至 0.90。
 */
@Composable
private fun DockBar(
    haze: HazeState,
    currentRoute: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalBgColors.current
    val reducedMotion = rememberReducedMotion()
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val selectedIndex = MainTabs
        .indexOfFirst { it.first == currentRoute }
        .coerceAtLeast(0)

    Box(
        modifier
            .height(58.dp)
            .shadow(
                elevation = 18.dp,
                shape = CircleShape,
                ambientColor = Color.Black.copy(alpha = 0.10f),
                spotColor = Color.Black.copy(alpha = 0.14f),
            )
            .bgHazeGlass(
                haze = haze,
                radius = 29.dp,
                blurRadius = 28.dp,
                backgroundAlpha = 0.66f,
            )
            // 折射边缘光模拟：上亮下暗的渐变发丝描边
            .border(
                width = 0.8.dp,
                brush = androidx.compose.ui.graphics.Brush.verticalGradient(
                    colors = listOf(
                        c.glassEdge.copy(alpha = 0.95f),
                        c.glassEdge.copy(alpha = 0.25f),
                        c.ink.copy(alpha = 0.10f),
                    ),
                ),
                shape = CircleShape,
            )
            .padding(6.dp),
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val tabWidthPx = with(LocalDensity.current) { (maxWidth / MainTabs.size).toPx() }
            val tabWidth = maxWidth / MainTabs.size
            // 水滴左缘位置（px）。Animatable 自带速度，拉伸量由速度导出，
            // 点按流动、拖动跟随、吸附回弹共用同一物理量。
            val pillX = remember { Animatable(0f) }
            var dragging by remember { mutableStateOf(false) }
            var placed by remember { mutableStateOf(false) }

            // 点按/外部切换：水滴弹簧流向目标格（欠阻尼，回弹感）
            LaunchedEffect(selectedIndex, tabWidthPx) {
                if (dragging || tabWidthPx <= 0f) return@LaunchedEffect
                val target = tabWidthPx * selectedIndex
                if (!placed || reducedMotion) {
                    pillX.snapTo(target)
                    placed = true
                } else {
                    pillX.animateTo(
                        target,
                        spring(dampingRatio = 0.58f, stiffness = 320f),
                    )
                }
            }

            // 液态水滴指示器：半透明填充透出底下文字轮廓，
            // 边缘渐变描边 + 顶部内高光模拟液态玻璃折射；
            // 拉伸随速度，形变锚点在水滴中心。
            Box(
                Modifier
                    .offset(x = with(LocalDensity.current) { pillX.value.toDp() })
                    .width(tabWidth)
                    .height(maxHeight)
                    .graphicsLayer {
                        val v = if (reducedMotion) 0f else abs(pillX.velocity)
                        val stretch = (v / 5200f).coerceAtMost(0.38f)
                        scaleX = 1f + stretch
                        scaleY = 1f - stretch * 0.26f
                        transformOrigin = TransformOrigin(0.5f, 0.5f)
                    }
                    .clip(CircleShape)
                    .background(c.ink.copy(alpha = 0.10f))
                    .border(
                        width = 0.8.dp,
                        brush = androidx.compose.ui.graphics.Brush.verticalGradient(
                            colors = listOf(
                                c.glassEdge.copy(alpha = 0.9f),
                                c.glassEdge.copy(alpha = 0.15f),
                                c.ink.copy(alpha = 0.08f),
                            ),
                        ),
                        shape = CircleShape,
                    ),
            )

            // 文字层：颜色按水滴中心与本格中心的距离渐变，
            // 拖动经过时逐格提亮，不跳变。
            Row(Modifier.fillMaxSize()) {
                MainTabs.forEachIndexed { index, (route, label) ->
                    val center = tabWidthPx * (index + 0.5f)
                    val pillCenter = pillX.value + tabWidthPx / 2f
                    val proximity = if (tabWidthPx > 0f) {
                        (1f - abs(pillCenter - center) / tabWidthPx).coerceIn(0f, 1f)
                    } else if (index == selectedIndex) 1f else 0f
                    DockItem(
                        label = label,
                        selected = index == selectedIndex,
                        textColor = lerp(c.inkInactive, c.ink, proximity),
                        modifier = Modifier.weight(1f),
                        onClick = { onSelect(route) },
                    )
                }
            }

            // 手势层：整栏统一接管点按与横向拖动。
            // 按下先不消费位移判定；超过触摸阈值进入拖动并消费，
            // 水滴中心跟随手指（夹在首尾格中心之间）；
            // 松手吸附最近格并切换。未拖动则按落点格点按切换。
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(tabWidthPx, reducedMotion) {
                        if (tabWidthPx <= 0f) return@pointerInput
                        val slop = viewConfiguration.touchSlop
                        awaitPointerEventScope {
                            while (true) {
                                val down = awaitPointerEvent().changes
                                    .firstOrNull { it.changedToDown() } ?: continue
                                val downX = down.position.x
                                var dragged = false
                                var upX = downX
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes
                                        .firstOrNull { it.id == down.id } ?: break
                                    upX = change.position.x
                                    if (!change.pressed) break
                                    if (!dragged && abs(change.position.x - downX) > slop) {
                                        dragged = true
                                        dragging = true
                                        scope.launch { pillX.stop() }
                                    }
                                    if (dragged) {
                                        change.consume()
                                        val target = (change.position.x - tabWidthPx / 2f)
                                            .coerceIn(0f, tabWidthPx * (MainTabs.size - 1))
                                        scope.launch { pillX.snapTo(target) }
                                    }
                                }
                                if (dragged) {
                                    dragging = false
                                    val nearest = (pillX.value / tabWidthPx)
                                        .roundToInt()
                                        .coerceIn(0, MainTabs.size - 1)
                                    if (nearest != selectedIndex) {
                                        haptic.performHapticFeedback(
                                            HapticFeedbackType.TextHandleMove
                                        )
                                        onSelect(MainTabs[nearest].first)
                                    } else {
                                        // 吸附回原格也要有回弹
                                        scope.launch {
                                            if (reducedMotion) {
                                                pillX.snapTo(tabWidthPx * nearest)
                                            } else {
                                                pillX.animateTo(
                                                    tabWidthPx * nearest,
                                                    spring(
                                                        dampingRatio = 0.58f,
                                                        stiffness = 320f,
                                                    ),
                                                )
                                            }
                                        }
                                    }
                                } else {
                                    val tapped = (upX / tabWidthPx).toInt()
                                        .coerceIn(0, MainTabs.size - 1)
                                    if (tapped != selectedIndex) {
                                        onSelect(MainTabs[tapped].first)
                                    }
                                }
                            }
                        }
                    },
            )
        }
    }
}

@Composable
private fun DockItem(
    label: String,
    selected: Boolean,
    textColor: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .fillMaxSize()
            .semantics {
                role = Role.Tab
                this.selected = selected
                onClick { onClick(); true }
            },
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
