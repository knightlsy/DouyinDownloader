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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.graphics.luminance
import androidx.lifecycle.viewmodel.compose.viewModel
import com.knightlsy.douyin.data.DownloadStatus
import com.knightlsy.douyin.ui.components.rememberBgHaze
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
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
import com.knightlsy.douyin.ui.theme.LocalAuroraBackdrop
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
    // Dock 采样源 = 光晕层（Theme）+ 内容层（此处）合并，
    // 折射时两者一起扭曲；内容层与 Dock 是兄弟节点，不采到自己。
    val contentBackdrop = rememberLayerBackdrop()
    val auroraBackdrop = LocalAuroraBackdrop.current
    val dockBackdrop: Backdrop = if (auroraBackdrop != null) {
        rememberCombinedBackdrop(auroraBackdrop, contentBackdrop)
    } else {
        contentBackdrop
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier
                .widthIn(max = 640.dp)
                .fillMaxSize()
                .hazeSource(haze)
                .layerBackdrop(contentBackdrop)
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
                backdrop = dockBackdrop,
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
 * 浮动 Dock + 液态玻璃水滴（Liu 2026-12-23 渲染确认版）。
 *
 * 材质分工：
 * - Dock 本体：Kyant0 Backdrop 采样「光晕层 + 内容层」合并源，
 *   vibrancy + blur 毛玻璃，滚动内容与光晕真实透出。
 * - 指示器静止：圆角矩形（圆角 19dp，宽 cell-16dp、高 Dock-16dp），
 *   同 Dock 毛玻璃但深两档（浅灰蓝 alpha .27 / 深白 .26），透光晕、
 *   显现按钮感；完全静止，零动画开销。
 * - 按住（>110ms 或拖动）：胀大超出 Dock（宽 cell*1.18、高 Dock+8dp），
 *   圆角随之变大，变透明并启用真 AGSL lens 折射（depthEffect +
 *   色散），底下光晕与滚动文字真实扭曲放大；1:1 跟手，松手吸附。
 * - 点按：不浮起，拉长变扁像一滴水流动过去（速度驱动形变，
 *   前端圆角隆起、后端收细），停稳恢复饱满。
 * - Dock 激活：按下微亮一档 + 外框单线胀大（同一条框线外移，
 *   旧位置不留双线），不抖动。
 * - 文字只画一层，颜色/缩放按水滴距离平滑过渡，近者放大变绿。
 *
 * 降级：lens 需 API 33+、blur 需 API 31+（库内自动跳过），
 * 更低版本只剩半透明深两档面；省电模式关色散并减弱折射；
 * 减少动态时无流动形变直接吸附。采样区域限 Dock 与指示器，
 * 静止无帧循环，退后台系统停绘。
 *
 * 固定高 58dp：内部 fillMaxSize 链，heightIn(min=) 会撑满父容器
 * （2026-12-23 Tab 事故），绝不能改。指示器溢出靠 offset 负值，
 * 父容器不 clip。
 */
@Composable
private fun DockBar(
    backdrop: Backdrop,
    currentRoute: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalBgColors.current
    val dark = c.paper.luminance() < 0.5f
    val reducedMotion = rememberReducedMotion()
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val powerSave = remember(context) {
        val pm = context.getSystemService(android.content.Context.POWER_SERVICE)
            as? android.os.PowerManager
        pm?.isPowerSaveMode == true
    }
    val selectedIndex = MainTabs
        .indexOfFirst { it.first == currentRoute }
        .coerceAtLeast(0)
    // 手势闭包必须读最新选中格：旧版 pointerInput key 缺 selectedIndex，
    // 拖走后再点首页被误判「已选中」跳过（首页点不动根因）。
    val selectedNow by rememberUpdatedState(selectedIndex)
    val onSelectNow by rememberUpdatedState(onSelect)

    Box(modifier.height(58.dp)) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val density = LocalDensity.current
            val tabWidthPx = with(density) { (maxWidth / MainTabs.size).toPx() }
            val dockHeightPx = with(density) { maxHeight.toPx() }
            // 水滴中心 x（px）。点按流动、拖动跟随、吸附回弹共用。
            val pillCenter = remember { Animatable(0f) }
            val lift = remember { Animatable(0f) }       // 0 静止 / 1 按住浮起
            val active = remember { Animatable(0f) }     // Dock 激活微亮胀框
            val stretch = remember { Animatable(0f) }    // -1..1 流动形变方向/量
            var dragging by remember { mutableStateOf(false) }
            var placed by remember { mutableStateOf(false) }

            fun centerOf(index: Int) = tabWidthPx * (index + 0.5f)

            // 点按/外部切换：水滴弹簧流向目标格（欠阻尼，回弹感），不浮起
            LaunchedEffect(selectedIndex, tabWidthPx) {
                if (dragging || tabWidthPx <= 0f) return@LaunchedEffect
                val target = centerOf(selectedIndex)
                if (!placed || reducedMotion) {
                    pillCenter.snapTo(target)
                    placed = true
                } else if (abs(pillCenter.value - target) > 1f) {
                    val dir = if (target > pillCenter.value) 1f else -1f
                    launch {
                        stretch.animateTo(dir * 0.85f, tween(140))
                        stretch.animateTo(0f, spring(dampingRatio = 0.55f, stiffness = 300f))
                    }
                    pillCenter.animateTo(
                        target,
                        spring(dampingRatio = 0.58f, stiffness = 320f),
                    )
                }
            }

            val liftV = lift.value.coerceIn(0f, 1.12f)
            val activeV = active.value.coerceIn(0f, 1.05f)
            val stretchV = if (reducedMotion) 0f else stretch.value.coerceIn(-1f, 1f)

            // ── Dock 本体：毛玻璃采样 + 激活单线胀框 ──
            Box(
                Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        // 外框胀大 1-2px：整面微缩放，框线随之外移，单线
                        val grow = 1f + 0.006f * activeV
                        scaleX = grow
                        scaleY = 1f + 0.03f * activeV
                        shadowElevation = with(density) { 18.dp.toPx() }
                        shape = RoundedCornerShape(29.dp)
                        clip = false
                    }
                    .drawBackdrop(
                        backdrop = backdrop,
                        shape = { RoundedCornerShape(29.dp) },
                        effects = {
                            vibrancy()
                            blur(20.dp.toPx())
                        },
                        highlight = {
                            Highlight(
                                width = 1.dp,
                                blurRadius = 0.5.dp,
                                alpha = 0.55f + 0.45f * activeV,
                            )
                        },
                        shadow = {
                            Shadow(
                                radius = 24.dp,
                                offset = DpOffset(0.dp, 8.dp),
                                color = Color.Black.copy(alpha = 0.12f),
                            )
                        },
                        onDrawSurface = {
                            val base = if (dark) {
                                Color.White.copy(alpha = 0.09f + 0.05f * activeV)
                            } else {
                                Color.White.copy(alpha = 0.42f + 0.14f * activeV)
                            }
                            drawRect(base)
                        },
                    )
                    .border(
                        width = (0.8f + 0.7f * activeV).dp,
                        color = if (dark) {
                            Color.White.copy(alpha = 0.22f + 0.30f * activeV)
                        } else {
                            Color.White.copy(alpha = 0.85f + 0.15f * activeV)
                        },
                        shape = RoundedCornerShape(29.dp),
                    ),
            )

            // ── 液态玻璃水滴指示器 ──
            val restW = tabWidthPx - with(density) { 16.dp.toPx() }
            val restH = dockHeightPx - with(density) { 16.dp.toPx() }
            val pressW = tabWidthPx * 1.18f
            val pressH = dockHeightPx + with(density) { 8.dp.toPx() }
            val pillW = (restW + (pressW - restW) * liftV) *
                (1f + 0.22f * abs(stretchV))
            val pillH = (restH + (pressH - restH) * liftV) *
                (1f - 0.10f * abs(stretchV))
            val corner = 19f + 8f * liftV
            // 前端隆起后端收细：流动方向侧圆角更大、尾侧更小
            val lead = (corner + 6f * abs(stretchV)).dp
            val trail = (corner - 5f * abs(stretchV)).coerceAtLeast(8f).dp
            val pillShape = if (stretchV >= 0f) {
                RoundedCornerShape(
                    topStart = trail, bottomStart = trail,
                    topEnd = lead, bottomEnd = lead,
                )
            } else {
                RoundedCornerShape(
                    topStart = lead, bottomStart = lead,
                    topEnd = trail, bottomEnd = trail,
                )
            }
            Box(
                Modifier
                    .offset {
                        IntOffset(
                            x = (pillCenter.value - pillW / 2f).roundToInt(),
                            y = ((dockHeightPx - pillH) / 2f -
                                with(density) { 2.dp.toPx() } * liftV).roundToInt(),
                        )
                    }
                    .width(with(density) { pillW.toDp() })
                    .height(with(density) { pillH.toDp() })
                    .drawBackdrop(
                        backdrop = backdrop,
                        shape = { pillShape },
                        effects = {
                            vibrancy()
                            blur((2f + 1f * liftV).dp.toPx())
                            // 真折射：静止弱、按住强；省电减半关色散。
                            // 透的效果逼真靠这里：折射高度/量按液态玻璃调，
                            // depthEffect 让边缘弯曲带纵深，色散给玻璃色边。
                            val strength = if (powerSave) 0.5f else 1f
                            lens(
                                refractionHeight = (10f + 8f * liftV).dp.toPx(),
                                refractionAmount = (14f + 22f * liftV).dp.toPx() * strength,
                                depthEffect = true,
                                chromaticAberration = !powerSave && liftV > 0.05f,
                            )
                        },
                        highlight = {
                            Highlight(
                                width = 1.2.dp,
                                blurRadius = 0.6.dp,
                                alpha = 0.35f + 0.65f * liftV,
                            )
                        },
                        shadow = {
                            Shadow(
                                radius = (6f + 16f * liftV).dp,
                                offset = DpOffset(0.dp, (2f + 6f * liftV).dp),
                                color = Color.Black.copy(alpha = 0.05f + 0.10f * liftV),
                            )
                        },
                        innerShadow = {
                            InnerShadow(
                                radius = (10f + 14f * liftV).dp,
                                offset = DpOffset(0.dp, (6f + 10f * liftV).dp),
                                color = Color.White.copy(alpha = 0.18f + 0.30f * liftV),
                            )
                        },
                        onDrawSurface = {
                            // 静止深两档、按住变透明：渲染确认 alpha
                            val tint = if (dark) {
                                Color.White.copy(alpha = 0.26f - 0.04f * liftV)
                            } else {
                                Color(0xFF697687).copy(alpha = 0.27f - 0.13f * liftV)
                            }
                            drawRect(tint)
                        },
                    ),
            )

            // ── 文字层（只画一层）：距离渐变放大变绿 ──
            Row(Modifier.fillMaxSize()) {
                MainTabs.forEachIndexed { index, (route, label) ->
                    val proximity = if (tabWidthPx > 0f) {
                        (1f - abs(pillCenter.value - centerOf(index)) / tabWidthPx)
                            .coerceIn(0f, 1f)
                    } else if (index == selectedIndex) 1f else 0f
                    DockItem(
                        label = label,
                        selected = index == selectedIndex,
                        textColor = lerp(c.inkInactive, c.success, proximity),
                        scale = 1f + 0.16f * proximity * (0.35f + 0.65f * liftV),
                        modifier = Modifier.weight(1f),
                        onClick = { onSelectNow(route) },
                    )
                }
            }

            // ── 手势层：点按流动 / 按住浮起跟手 / 松手吸附 ──
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(tabWidthPx, reducedMotion) {
                        if (tabWidthPx <= 0f) return@pointerInput
                        val slop = viewConfiguration.touchSlop
                        fun clampCenter(x: Float) = x.coerceIn(
                            centerOf(0), centerOf(MainTabs.size - 1),
                        )
                        awaitPointerEventScope {
                            while (true) {
                                val down = awaitPointerEvent().changes
                                    .firstOrNull { it.changedToDown() } ?: continue
                                val downX = down.position.x
                                val downTime = down.uptimeMillis
                                var dragged = false
                                var upX = downX
                                var lastX = downX
                                var lastTime = downTime
                                // 激活 Dock（微亮胀框）立即；浮起延迟 110ms，
                                // 快速点按不浮起，只流动。
                                scope.launch {
                                    active.animateTo(1f, spring(dampingRatio = 0.7f, stiffness = 500f))
                                }
                                val liftJob = scope.launch {
                                    kotlinx.coroutines.delay(110)
                                    if (!reducedMotion) {
                                        launch {
                                            lift.animateTo(
                                                1f,
                                                spring(dampingRatio = 0.62f, stiffness = 380f),
                                            )
                                        }
                                        pillCenter.animateTo(
                                            clampCenter(downX),
                                            spring(dampingRatio = 0.7f, stiffness = 420f),
                                        )
                                    }
                                }
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes
                                        .firstOrNull { it.id == down.id } ?: break
                                    upX = change.position.x
                                    if (!change.pressed) break
                                    if (!dragged && abs(change.position.x - downX) > slop) {
                                        dragged = true
                                        dragging = true
                                        liftJob.cancel()
                                        scope.launch {
                                            pillCenter.stop()
                                            if (!reducedMotion) {
                                                lift.animateTo(
                                                    1f,
                                                    spring(dampingRatio = 0.62f, stiffness = 380f),
                                                )
                                            }
                                        }
                                    }
                                    if (dragged) {
                                        change.consume()
                                        val dt = (change.uptimeMillis - lastTime)
                                            .coerceAtLeast(1L)
                                        val velocity = (change.position.x - lastX) / dt * 16f
                                        lastX = change.position.x
                                        lastTime = change.uptimeMillis
                                        val target = clampCenter(change.position.x)
                                        scope.launch {
                                            pillCenter.snapTo(target)
                                            stretch.snapTo(
                                                (velocity / 26f).coerceIn(-1f, 1f),
                                            )
                                        }
                                    }
                                }
                                liftJob.cancel()
                                scope.launch {
                                    active.animateTo(0f, spring(dampingRatio = 0.8f, stiffness = 420f))
                                    lift.animateTo(0f, spring(dampingRatio = 0.66f, stiffness = 360f))
                                    stretch.animateTo(0f, spring(dampingRatio = 0.55f, stiffness = 300f))
                                }
                                if (dragged) {
                                    dragging = false
                                    val nearest = ((pillCenter.value / tabWidthPx) - 0.5f)
                                        .roundToInt()
                                        .coerceIn(0, MainTabs.size - 1)
                                    haptic.performHapticFeedback(
                                        HapticFeedbackType.TextHandleMove
                                    )
                                    if (nearest != selectedNow) {
                                        onSelectNow(MainTabs[nearest].first)
                                    } else {
                                        scope.launch {
                                            if (reducedMotion) {
                                                pillCenter.snapTo(centerOf(nearest))
                                            } else {
                                                pillCenter.animateTo(
                                                    centerOf(nearest),
                                                    spring(dampingRatio = 0.58f, stiffness = 320f),
                                                )
                                            }
                                        }
                                    }
                                } else {
                                    val tapped = (upX / tabWidthPx).toInt()
                                        .coerceIn(0, MainTabs.size - 1)
                                    // 四按钮逐个可靠：读最新 selectedNow，
                                    // 点首页（0）与点其它格同一路径。
                                    if (tapped != selectedNow) {
                                        onSelectNow(MainTabs[tapped].first)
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
    scale: Float,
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
            modifier = Modifier.graphicsLayer {
                scaleX = scale
                scaleY = scale
            },
        )
    }
}
