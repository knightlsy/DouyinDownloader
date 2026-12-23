package com.knightlsy.douyin.navigation

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.unit.IntOffset
import com.knightlsy.douyin.ui.components.BgGlassTier
import com.knightlsy.douyin.ui.components.bgGlassSurface
import com.knightlsy.douyin.ui.theme.BgRadius
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import androidx.lifecycle.viewmodel.compose.viewModel
import com.knightlsy.douyin.ui.screen.AboutScreen
import com.knightlsy.douyin.ui.screen.HistoryScreen
import com.knightlsy.douyin.ui.screen.LogScreen
import com.knightlsy.douyin.ui.screen.MainScreen
import com.knightlsy.douyin.ui.screen.SettingsScreen
import com.knightlsy.douyin.ui.screen.SparkScreen
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.theme.BgMotion
import com.knightlsy.douyin.ui.theme.BgSpace
import com.knightlsy.douyin.ui.theme.rememberReducedMotion
import com.knightlsy.douyin.ui.theme.LocalBgColors
import com.knightlsy.douyin.viewmodel.HistoryViewModel
import com.knightlsy.douyin.viewmodel.MainViewModel
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Spacer
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import android.content.res.Configuration
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity

/**
 * 一级路由 Tab。续火花提升为一级入口（审查条目 28：招牌功能以前藏在
 * 设置三级深处）。关于页（about）与日志页（logs）是设置页的二级页，
 * 不进 Tab，但从设置页进去时「设置」保持选中态。
 */
private val MainTabs = listOf(
    "main" to "首页",
    "history" to "历史",
    "spark" to "续火花",
    "settings" to "设置",
)

/**
 * 当前屏幕对应的 Tab 高亮路由：settings 的两个二级页（logs / about）
 * 也归到「设置」上。
 */
private fun tabRouteOf(screen: String): String =
    if (screen == "main" || screen == "history" || screen == "spark") screen else "settings"

/**
 * 页面左右顺序，用来决定切换动画方向。
 *
 * 序号变大 = 往右走（新页从右滑入），变小 = 往左走（新页从左滑入）。
 * 一级页按 Tab 从左到右：main(0) → history(1) → settings(2)；
 * logs / about 是设置页的子页，排在同一层（3），只跟 settings 互相切换。
 */
private fun screenOrder(screen: String): Int = when (screen) {
    "main" -> 0
    "history" -> 1
    "spark" -> 2
    "settings" -> 3
    "logs" -> 4
    "about" -> 4
    else -> 0
}

/** settings 的二级页（日志 / 关于）。与 settings 之间走 push/pop 转场，不走 Tab 平移。 */
private fun isChildScreen(screen: String): Boolean =
    screen == "logs" || screen == "about"

/**
 * 某个页面返回到哪里去 —— 返回层级的唯一事实源。
 *
 * 标题栏返回键、系统返回键（以及将来可能加的侧滑返回）全部走这里。
 *
 * 之前是三处各写一份规则：screenOrder 管动画方向、BackHandler 管物理返回键、
 * goBack 管标题栏箭头。加「续火花」页时只改了 goBack 和 BackHandler 的列表，
 * BackHandler 的 when 里忘了加 spark —— 结果系统返回键回首页、标题栏返回键回设置，
 * 同一个页面两条返回路径去不同地方。这种 bug 不会编译报错，只能靠人眼发现。
 */
private fun parentOf(screen: String): String =
    if (isChildScreen(screen)) "settings" else "main"

/* 曾经的 push 视差（父页只退 25%）已废弃：页面是透明的，两页重叠的那段时间
 * 父页文字会从子页空隙透出来。现在 push/pop 走全幅对开，见 transitionSpec。 */

@Composable
fun AppNavigation(mainViewModel: MainViewModel) {
    // rememberSaveable 而非 remember：转屏、系统深浅色切换、字号缩放、切主题
    // 都会重建 Activity，用 remember 的话一律被扔回首页，正在填的输入和
    // 二级页位置全丢（用户看到的现象是「页面自己跳回首页」）。
    var currentScreen by rememberSaveable { mutableStateOf("main") }
    var pendingReparseUrl by rememberSaveable { mutableStateOf<String?>(null) }
    val historyViewModel: HistoryViewModel = viewModel()
    val themeMode by mainViewModel.themeMode.collectAsState()
    val wallpaperMood by mainViewModel.wallpaperMood.collectAsState()
    val accentFromWallpaper by mainViewModel.accentFromWallpaper.collectAsState()
    val wallpaperDiag by mainViewModel.wallpaperDiag.collectAsState()
    val wallpaperTick by mainViewModel.wallpaperTick.collectAsState()
    val hasCustomBackdrop by mainViewModel.hasCustomBackdrop.collectAsState()

    // 不在首页就拦返回键。原来是一份手写白名单，加页面时必须记得往里补 ——
    // 用「不是 main」判断，新页面自动被覆盖。
    BackHandler(enabled = currentScreen != "main") {
        currentScreen = parentOf(currentScreen)
    }

    // 历史页点「重新解析」时会把 url 放进 pendingReparseUrl。
    // 原来是在 `when(screen) { "main" -> { if (...) { downloadFromUrl(...) } } }`
    // 的 Composable 函数体里直接调用 —— 等于在 composition 期间触发副作用
    // 并修改状态。AnimatedContent 切换动画期间会反复重组，这类写法可能
    // 导致重复触发或被跳过。放到 LaunchedEffect 里，每次 url 变化只跑一次。
    LaunchedEffect(pendingReparseUrl) {
        pendingReparseUrl?.let { url ->
            mainViewModel.downloadFromUrl(url)
            pendingReparseUrl = null
        }
    }

    /*
     * 布局：Tab 栏固定在顶部，内容区在它下面单独做转场。
     *
     * 上一版把 Tab 搬进 MainScreen 内部，结果它成了 AnimatedContent 的一部分 ——
     * 点 Tab 时整个首页（连 Tab 一起）缩到 92% 滑走，观感是「进入二级菜单」。
     * 用户要的是「卡片在 Tab 下面左右线性切换」，Tab 本身必须静止。
     *
     * 状态栏内边距在这里统一处理，各页面自己的 systemBarsPadding 已移除，
     * 否则会算两次。
     */
    // 返回层级和系统返回键共用 parentOf，两条路径不可能再走岔
    val goBack: () -> Unit = {
        currentScreen = parentOf(currentScreen)
    }

    // insets 闭环（审查 34）：safeDrawing = systemBars + displayCutout，
    // 横屏/挖孔机内容不进刘海区；imePadding 让键盘顶起内容区而不是盖住
    // 输入框（edge-to-edge 下 adjustResize 不保证避键盘）。
    // 不锁竖屏（会伤视频预览），改 maxWidth 居中：横屏/平板卡片不再全宽拉伸。
    // 横屏+键盘压缩标题/Tab（布局审查 L12）：横屏高约 360dp 减键盘约 200dp，
    // 标题+Tab 固定占约 120dp 后内容只剩几十 dp，输入框与解析按钮无法同屏。
    // 压缩只在横屏且键盘弹起时发生，竖屏/无键盘布局不变；imePadding 只加内容区。
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val compactChrome = imeVisible &&
        LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
    Column(
        Modifier
            .widthIn(max = 640.dp)
            .fillMaxSize()
            .safeDrawingPadding()
    ) {
        // 标题区：所有页面共用，位置和高度恒定，Tab 栏永远贴在它正下方。
        AppHeader(screen = currentScreen, onBack = goBack, compact = compactChrome)

        TabBar(
            currentRoute = currentScreen,
            onSelect = { route -> if (route != currentScreen) currentScreen = route },
            // 标题卡自身 bottom 有 8dp，这里再加 4dp，两者合计 12dp。
            // 原来只有 8dp，标题和 Tab 粘在一起，分组关系看不出来。
            modifier = Modifier.padding(top = 4.dp),
            barHeight = if (compactChrome) 44.dp else 56.dp,
        )
        Box(Modifier.weight(1f).imePadding()) {
        // 系统要求移除动画时，页面切换瞬时完成。这里必须在 Composable 作用域
        // 取（transitionSpec 的 lambda 不是 @Composable，但能捕获这个值）。
        val reducedMotion = rememberReducedMotion()
        /* 页面状态托管。
         *
         * AnimatedContent 只负责「同时保留进出两页的 content 用于动画」，**不做状态保存**
         * （源码里没有任何 SaveableStateHolder）。页面退出组合后，页面内 rememberSaveable
         * 的值随之丢失 —— 表现就是从子页面返回时，列表和设置页总是回到顶部。
         *
         * 这里按页面名托管：离开时保存滚动位置/展开状态，回来时恢复。
         */
        val screenStates = rememberSaveableStateHolder()
        AnimatedContent(
            targetState = currentScreen,
            transitionSpec = {
                // 方向跟随点击方向：目标页序号比当前页大 = 往右走（新页从右滑入），
                // 比当前页小 = 往左走（新页从左滑入）。
                //
                // 原来是 if (targetState == "main") 两分支 —— 只区分「是不是主界面」，
                // 所以 history ↔ settings 这种同层切换永远走同一侧，从设置点回历史
                // 时画面还是从右边进来，方向是反的。
                val forward = screenOrder(targetState) >= screenOrder(initialState)

                /* 「换 Tab」和「深入一层」是两种导航动作，动效必须能区分（苹果 §16
                 * Familiarity / Wayfinding）—— Tab 切换 = 两页全幅等速平移（横向换卡）；
                 * push/pop = 子页全幅盖上来、父页以视差让位（纵向进退）。
                 *
                 * ## 为什么用视差而不是把 0.92 缩放加回去
                 *
                 * scaleIn/scaleOut(0.92) 曾被整体删掉，原因是真实踩过的坑：页面一缩，
                 * 四条边就离开容器边界，露出父容器背景，和标题栏接出一条横向分界线。
                 * 只要缩放作用在页面上这个问题就无解（缩父容器会把 Tab 栏一起缩）。
                 *
                 * 视差完全避开它：两页始终 fillMaxSize、始终不透明、边缘永远贴着
                 * 容器边界 —— 任何时刻都看不到底色，分界线无从产生。但父页只让位
                 * 1/4 宽度、子页以全速覆盖，速度差就是 iOS push 的深度语言：
                 * 进入时父页在后面退后，返回时父页从后面追上来，层级一目了然。
                 *
                 * 不加 fade：同原来的理由，纯平移永远至少有一页不透明，交叉淡入
                 * 只会透出底色。SizeTransform 继续关裁剪（两页尺寸一致，无意义）。
                 */
                val enter: EnterTransition
                val exit: ExitTransition
                /* 移除动画时：两页瞬时交换，不位移也不淡入。
                 *
                 * 不用 fade 过渡：这个容器里两页都是 fillMaxSize，
                 * 交叉淡入的中间帧会半透明地叠在一起，透出下面的底色
                 * （和下面「不加 fade」的结论同源）。瞬时切换反而干净。
                 */
                if (reducedMotion) {
                    enter = EnterTransition.None
                    exit = ExitTransition.None
                } else when {
                    initialState == "settings" && isChildScreen(targetState) -> {
                        /* push：两页全幅对开 —— 父页整页左移出、子页从右侧整页滑入。
                         *
                         * 之前这里用的是「父页只退 25%」的视差，本意是制造 iOS push
                         * 的深度感。但本 App 的页面是**透明**的（背景光斑在最外层
                         * AppNavigation，不在页面里），两页重叠的那段时间里，父页
                         * 的文字会从子页的空隙透出来 —— 真机上看到的就是两层内容叠在
                         * 一起、还有顿挫感。全幅对开时两页严格相邻、永不重叠，
                         * 透明就不再是问题。
                         */
                        enter = slideInHorizontally(PageSlideTween) { it }
                        exit = slideOutHorizontally(PageSlideTween) { -it }
                    }
                    targetState == "settings" && isChildScreen(initialState) -> {
                        // pop：上面那条的严格逆过程（§7 空间一致性）。
                        enter = slideInHorizontally(PageSlideTween) { -it }
                        exit = slideOutHorizontally(PageSlideTween) { it }
                    }
                    else -> {
                        // 同层 Tab 切换：纯水平平移，方向跟随点击方向
                        enter = slideInHorizontally(PageSlideTween) { if (forward) it else -it }
                        exit = slideOutHorizontally(PageSlideTween) { if (forward) -it else it }
                    }
                }
                (enter togetherWith exit).using(SizeTransform(clip = false))
            },
            label = "screen_transition"
        ) { screen ->
            // 见 screenStates 的说明：按页面名保存 / 恢复滚动位置与展开状态
            screenStates.SaveableStateProvider(screen) {
            when (screen) {
                "main" -> MainScreen(
                    viewModel = mainViewModel,
                    onSelectTab = { route -> if (route != currentScreen) currentScreen = route },
                )
                "settings" -> SettingsScreen(
                    themeMode = themeMode,
                    onCycleTheme = { mainViewModel.toggleDarkMode() },
                    // 分段控件直选：必须走 setThemeMode 而不是循环切换，
                    // 否则从「跟随系统」点「深色」会连切两次，揭示动画被打断
                    onSelectTheme = { mode -> mainViewModel.setThemeMode(mode) },
                    onNavigateToLogs = { currentScreen = "logs" },
                    onNavigateToAbout = { currentScreen = "about" },
                    onNavigateToSpark = { currentScreen = "spark" },
                    wallpaperMood = wallpaperMood,
                    onWallpaperMoodChange = { mainViewModel.setWallpaperMood(it) },
                    accentFromWallpaper = accentFromWallpaper,
                    onAccentFromWallpaperChange = { mainViewModel.setAccentFromWallpaper(it) },
                    wallpaperDiag = wallpaperDiag,
                    hasCustomBackdrop = hasCustomBackdrop,
                    onPickBackdrop = { uri -> mainViewModel.applyCustomBackdrop(uri) },
                    onClearBackdrop = { mainViewModel.clearCustomBackdrop() },
                )
                "logs" -> LogScreen()
                "history" -> HistoryScreen(
                    viewModel = historyViewModel,
                    onReparse = { url ->
                        pendingReparseUrl = url
                        currentScreen = "main"
                    },
                    onGoParse = { currentScreen = "main" }
                )
                "about" -> AboutScreen()
                "spark" -> SparkScreen()
            }
            }
        }
      }
    }
    }
}


/**
 * 统一页面标题栏。所有一级/二级页面共用这一份，位置在 Tab 栏上方。
 *
 * ## 为什么提到这一层
 * 原来每个页面各写一套顶栏，风格还不一样（设置/日志是小圆点 + 等宽小字，
 * 历史/关于是返回圆钮 + 大标题），首页则是大标题 + 副标题。
 * 摆在一起就是：首页标题在 Tab 上面，其他页标题在 Tab 下面 ——
 * 同一个 App 里出现两种头部层级。
 *
 * ## 为什么固定「标题 + 副标题」两行
 * 高度必须恒定，否则切页时 Tab 栏会跟着上下跳。首页本来就是两行，
 * 其他页也补一行副标题，五个页面高度一致。
 *
 * ## 无框
 * 不加背景和描边。原来的顶栏是 bgHazeGlass(reveal = barReveal)，
 * 停在顶部时完全透明，只有滚动才浮现玻璃 —— 它本来就是浮在背景上的一行字。
 */
@Composable
private fun AppHeader(screen: String, onBack: () -> Unit, compact: Boolean = false) {
    val c = LocalBgColors.current
    // 返回 0 表示没有上一级（首页）
    val hasBack = screen != "main"

    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = if (compact) 44.dp else 52.dp)
            .padding(
                start = BgSpace.gutter + if (hasBack) 2.dp else 16.dp,
                end = BgSpace.gutter + 16.dp,
                // 无框之后顶部留 18dp 才不贴着状态栏（原来是外边距 10 + 玻璃条内 12）；
                // 横屏+键盘压缩态收紧（布局审查 L12）
                top = if (compact) 6.dp else 18.dp,
                bottom = if (compact) 2.dp else 8.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (hasBack) {
            // 触摸区 44dp（原 38dp 低于触控目标底线）。
            // 向量箭头而非「←」字符（审查第三档图标混用）：字符粗细随字体走。
            // semantics 让 TalkBack 读「返回」。
            Box(
                Modifier
                    .size(44.dp)
                    .semantics { contentDescription = "返回" }
                    .clip(CircleShape)
                    .pressable(onClick = onBack),
                contentAlignment = Alignment.Center,
            ) {
                val arrowColor = c.ink2
                Canvas(Modifier.size(20.dp)) {
                    val stroke = 2.dp.toPx()
                    // 横杆 + 箭头两翼，一笔折线
                    drawLine(
                        color = arrowColor,
                        start = Offset(size.width * 0.85f, size.height * 0.5f),
                        end = Offset(size.width * 0.15f, size.height * 0.5f),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round,
                    )
                    drawLine(
                        color = arrowColor,
                        start = Offset(size.width * 0.15f, size.height * 0.5f),
                        end = Offset(size.width * 0.45f, size.height * 0.2f),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round,
                    )
                    drawLine(
                        color = arrowColor,
                        start = Offset(size.width * 0.15f, size.height * 0.5f),
                        end = Offset(size.width * 0.45f, size.height * 0.8f),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round,
                    )
                }
            }
            Spacer(Modifier.width(4.dp))
        }

        Column(Modifier.weight(1f)) {
            Text(
                text = headerTitle(screen),
                fontFamily = FontFamily.SansSerif,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = (-0.2).sp,
                color = c.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            // 压缩态隐藏副标题行（布局审查 L12），标题与返回键保留
            if (!compact) {
            Spacer(Modifier.height(1.dp))
            Text(
                text = headerSubtitle(screen),
                fontFamily = FontFamily.SansSerif,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Normal,
                letterSpacing = 0.sp,
                color = c.ink3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            }
        }
    }
}

private fun headerTitle(screen: String): String = when (screen) {
    "main" -> "抖音下载器"
    "history" -> "下载历史"
    "settings" -> "设置"
    "logs" -> "日志"
    "about" -> "关于"
    "spark" -> "续火花"
    else -> ""
}

private fun headerSubtitle(screen: String): String = when (screen) {
    "main" -> "粘贴链接即可下载"
    "history" -> "下载过的视频和图集"
    "settings" -> "外观、背景与增强模块"
    "logs" -> "运行过程中的诊断信息"
    "about" -> "版本与说明"
    "spark" -> "打开抖音时自动续火花"
    else -> ""
}

/**
 * 页面转场：固定 320ms 的横向平移动画。
 *
 * 为什么不是 spring：
 * - 页面转场没有手势输入，spring 那套「从当前速度续接」的收益拿不到
 *   （AnimatedContent 每次换 target 都会重建 enter/exit，初速度并不继承）；
 * - 临界阻尼 spring 的尾段很长（StiffnessMediumLow 沉降到静止要 400~600ms），
 *   真机上表现为「快到了还在慢慢蹭」的顿挫感；
 * - 固定时长 + 标准曲线与 iOS push 的观感一致，也可以精确对齐「两页何时
 *   恰好对开」，避免透明页面在重叠期穿字。
 *
 * spring 仍然用在指示条、展开区这些**真正可反复触发、且位移很小**的地方。
 */
private val PageSlideTween = tween<IntOffset>(320, easing = FastOutSlowInEasing)

/**
 * Tab 指示条与文字共用的动画参数。
 *
 * 原来是 tween(260) + 固定 easing —— tween 重定向时初速度归零，快速在
 * 首页↔历史↔设置之间连点时，指示条每次反向都要「刹停再起步」，中途反向
 * 出现速度断崖（苹果 §3 说的 brick wall）。
 *
 * 现在换成 [BgMotion.liquidSpring]（临界阻尼、StiffnessMediumLow）：
 * spring 重定向时从当前值与当前速度续接，反向自然弯过去，没有接缝。
 * 用临界阻尼（dampingRatio = 1f）是因为点 Tab 没有动量 —— 过冲属于装饰性弹跳。
 * 顺带解决 BgMotion.TAB_MS 死 token 的问题：时长类 token 被弹簧取代，不再需要。
 */
private val TabIndicatorSpring = BgMotion.liquidSpring<Dp>(dampingRatio = 1f, stiffness = Spring.StiffnessMediumLow)

/** 文字变色与指示条共用同一条 spring 曲线 —— 同一个动作的两个表现，节奏必须一致。 */
private val TabTextSpring = BgMotion.liquidSpring<Color>(dampingRatio = 1f, stiffness = Spring.StiffnessMediumLow)

/**
 * 一级导航 Tab 栏（首页 / 历史 / 续火花 / 设置），固定在内容区顶部。
 *
 * 位置是页面顶部而不是底部：底部悬浮时会压住设置页最后一屏文字。
 * 关键性质是**它不参与页面转场** —— 内容在它下面切换，它自己静止，
 * 这才是「卡片在 Tab 下方切换」的观感。放进 AnimatedContent 里就会变成
 * 「进入二级菜单」那种整页被替换的效果。
 *
 * 结构：半透明卡片 + 1dp 边线 + 26dp 圆角，高 56dp。选中的表达只有两处：
 * 文字提亮 + 下方 2dp 橙色指示条 —— 不整片染色（motion-spec ③）。
 *
 * 指示条与文字共用 TabIndicatorSpring / TabTextSpring，同一节奏、无过冲、
 * 中断续接（见上方 spring 的说明）；字重固定不随选中变化（否则文字排版宽度会跳）。
 * 宽度按 Tab 数等分推算，不依赖每个 Tab 的实测宽度，切换时不会跳变。
 */
@Composable
internal fun TabBar(
    currentRoute: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    barHeight: Dp = 56.dp,
) {
    val c = LocalBgColors.current
    val selectedRoute = tabRouteOf(currentRoute)

    Box(
        modifier
            // 左右留和标题卡、输入框、步骤卡一样的 gutter（20dp）。
            // 少了这一层，Tab 会横跨整屏、边距只剩几像素，和上面下面所有卡片的
            // 左边缘对不齐 —— 一眼就能看出来的栅格破坏。
            .padding(start = BgSpace.gutter, end = BgSpace.gutter)
            .fillMaxWidth()
            // 固定 56dp，不能用 heightIn(min=56)：内部 BoxWithConstraints/Row/
            // TabItem 全是 fillMaxSize，heightIn 只给下限时整栏会撑满 Column
            // 剩余高度，把 weight(1f) 内容区挤成 0（2026-12-23 真机事故：
            // 巨型空白玻璃卡 + Tab 文字浮在屏幕中部）。11sp 文字 fontScale
            // 1.3× 约 14.3sp，56dp 内放得下，大字体不裁字。
            // barHeight 仍是固定高（56，或横屏+键盘压缩态 44，布局审查 L12）：
            // 内部 fillMaxSize 链要求固定高，绝不能改 heightIn(min)（Tab 事故）
            .height(barHeight)
            // 不再采 Haze：Tab 栏现在固定在内容动画之外，背后是各页面的标题栏
            // 而不是滚动的列表，采样意义不大；半透明 + 细边就够，也省掉一层模糊开销。
            // 注意去掉 shadow：clip=false 的阴影边缘处最深，浅色底上看着就是一圈灰线
            // （用户说的「小白条」是它，不是 border）。
            // 结构面档：56dp 的 TabBar 是页面里最大的玻璃面，用 interactive 档
            // 会和小 chip 一样薄，托不住底下滚动的内容（审查 B 条目 6）。
            .bgGlassSurface(BgRadius.r4, BgGlassTier.STRUCTURAL)
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val tabWidth = maxWidth / MainTabs.size
            val selectedIndex = MainTabs
                .indexOfFirst { it.first == selectedRoute }
                .coerceAtLeast(0)
            // 指示条：26dp 宽、2dp 高，圆角取半高成胶囊。外发光需要 blur，
            // Modifier.blur 是 API 31+ 专属（minSdk 26），此处省略。
            val indicatorX by animateDpAsState(
                targetValue = tabWidth * selectedIndex + (tabWidth - 26.dp) / 2,
                // spring：中途反向从当前速度续接，不再有 tween 的「刹停再起步」断崖
                animationSpec = TabIndicatorSpring,
                label = "tab_indicator_x",
            )

            Row(Modifier.fillMaxSize()) {
                MainTabs.forEach { (route, label) ->
                    TabItem(
                        label = label,
                        selected = route == selectedRoute,
                        modifier = Modifier.weight(1f),
                        onClick = { onSelect(route) },
                    )
                }
            }

            Box(
                Modifier
                    .align(Alignment.BottomStart)
                    .offset(x = indicatorX)
                    .padding(bottom = 9.dp)
                    .size(26.dp, 2.dp)
                    .clip(CircleShape)
                    .background(c.accent)
            )
        }
    }
}

/**
 * 单个 Tab。整格可点（44dp+ 触达区），无 ripple，按下有 pressable 缩放反馈；
 * 靠文字色/字重表达选中。
 */
@Composable
private fun TabItem(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val c = LocalBgColors.current
    val textColor by animateColorAsState(
        targetValue = if (selected) c.ink else c.ink2,
        // 和指示条用同一条 spring 曲线：两者是同一个动作的两个表现，
        // 节奏不一致时眼睛会看到「指示条先滑、文字后变色」的分裂感。
        animationSpec = TabTextSpring,
        label = "tab_text_color",
    )

    Box(
        modifier
            .fillMaxSize()
            // TalkBack 需要知道「这是 Tab，且当前选中」：
            // 只靠指示条和颜色表达选中态，读屏用户完全拿不到这个信息。
            .semantics {
                role = Role.Tab
                this.selected = selected
            }
            // role 已由上面声明，pressable 不再叠 Button（审查 32）
            .pressable(onClick = onClick, role = null),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            // 中文 Tab 用系统无衬线 + 0 字距。原来 Monospace + 0.8sp 字距是从
            // 西文 mono 小字的习惯照搬的：等宽字体对汉字没有意义（汉字本来就是
            // 等宽的），正字距还会把「首页」两个字撑开、破坏重心 —— 与项目
            // 自己「中文不用 mono」的结论相矛盾。
            fontFamily = FontFamily.SansSerif,
            fontSize = 11.sp,
            // 字重固定，不随选中变化。
            //
            // 原来是 selected 用 650、未选中用 Medium(500) —— 字重一变，两个字的
            // 排版宽度就跟着变，切换那一刻文字会「胀一下 / 缩一下」，和指示条
            // 的位移叠在一起就是第三种割裂感。选中状态已经由指示条 + 颜色
            // （ink 与 ink2）表达得够清楚了，不需要再动字重。
            fontWeight = FontWeight(600),
            letterSpacing = 0.sp,
            color = textColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
