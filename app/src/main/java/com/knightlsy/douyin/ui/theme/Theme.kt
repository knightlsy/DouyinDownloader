package com.knightlsy.douyin.ui.theme

import android.app.Activity
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import com.knightlsy.douyin.data.WallpaperTint

/**
 * 主题。
 *
 * 保留原有两个机制：
 *  1. 三态切换（跟随系统 / 浅色 / 深色）由 MainViewModel 的 ThemeMode 驱动。
 *  2. 切主题时不硬切，而是对每个颜色槽位跑 animateColorAsState 补间（420ms）。
 *     硬切会让整个界面在一帧内突变，感知为「生硬」；补间之后像灯光渐暗。
 *
 * 默认不动态取色：黑白主色 + 绿状态点 + 红危险是固定身份；
 * 壁纸取色只在用户于设置页主动开启时替换 accent（见下方开关）。
 */

private val DarkColorScheme = darkColorScheme(
    primary = PrimaryDark,
    onPrimary = OnPrimaryDark,
    primaryContainer = PrimaryContainerDark,
    onPrimaryContainer = OnPrimaryContainerDark,
    secondary = SecondaryDark,
    onSecondary = OnSecondaryDark,
    secondaryContainer = SecondaryContainerDark,
    onSecondaryContainer = OnSecondaryContainerDark,
    tertiary = SecondaryDark,
    onTertiary = OnSecondaryDark,
    background = BackgroundDark,
    onBackground = OnBackgroundDark,
    surface = SurfaceDark,
    onSurface = OnSurfaceDark,
    surfaceVariant = SurfaceVariantDark,
    onSurfaceVariant = OnSurfaceVariantDark,
    surfaceContainer = SurfaceDark,
    surfaceContainerLow = BackgroundDark,
    surfaceContainerLowest = BackgroundDark,
    surfaceContainerHigh = SurfaceVariantDark,
    surfaceContainerHighest = SurfaceVariantDark,
    outline = OutlineDark,
    outlineVariant = OutlineDark,
    error = StatusFailed,
    onError = Color(0xFF2A0407),
    errorContainer = Color(0xFF3A0A0E),
    onErrorContainer = Color(0xFFFFD9DC),
    inverseSurface = OnBackgroundDark,
    inverseOnSurface = BackgroundDark,
    inversePrimary = DouyinPinkDeep,
    scrim = Color(0xFF000000),
)

private val LightColorScheme = lightColorScheme(
    primary = PrimaryLight,
    onPrimary = OnPrimaryLight,
    primaryContainer = PrimaryContainerLight,
    onPrimaryContainer = OnPrimaryContainerLight,
    secondary = SecondaryLight,
    onSecondary = OnSecondaryLight,
    secondaryContainer = SecondaryContainerLight,
    onSecondaryContainer = OnSecondaryContainerLight,
    tertiary = SecondaryLight,
    onTertiary = OnSecondaryLight,
    background = BackgroundLight,
    onBackground = OnBackgroundLight,
    surface = SurfaceLight,
    onSurface = OnSurfaceLight,
    surfaceVariant = SurfaceVariantLight,
    onSurfaceVariant = OnSurfaceVariantLight,
    surfaceContainer = SurfaceLight,
    surfaceContainerLow = BackgroundLight,
    surfaceContainerLowest = SurfaceLight,
    surfaceContainerHigh = SurfaceVariantLight,
    surfaceContainerHighest = SurfaceVariantLight,
    outline = OutlineLight,
    outlineVariant = OutlineLight,
    error = StatusFailed,
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDADC),
    onErrorContainer = Color(0xFF3F0006),
    inverseSurface = OnBackgroundLight,
    inverseOnSurface = BackgroundLight,
    inversePrimary = DouyinPink,
    scrim = Color(0xFF000000),
)

/** 主题过渡时长（毫秒）。太短看不出过渡，太长显得拖沓。 */
private const val THEME_TRANSITION_MS = 420

/**
 * 在两套配色之间做逐色插值。
 */
@Composable
private fun animateColorScheme(target: ColorScheme): ColorScheme {
    val spec = tween<Color>(durationMillis = THEME_TRANSITION_MS)

    @Composable
    fun anim(c: Color): Color =
        animateColorAsState(targetValue = c, animationSpec = spec, label = "themeColor").value

    return target.copy(
        primary = anim(target.primary),
        onPrimary = anim(target.onPrimary),
        primaryContainer = anim(target.primaryContainer),
        onPrimaryContainer = anim(target.onPrimaryContainer),
        secondary = anim(target.secondary),
        onSecondary = anim(target.onSecondary),
        secondaryContainer = anim(target.secondaryContainer),
        onSecondaryContainer = anim(target.onSecondaryContainer),
        // tertiary/inverse/scrim/surfaceContainerLow(Lowest) 此前漏补间：
        // 切主题时这些槽位硬跳，玻璃档位/对话框底色中途闪一下（审查第三档）
        tertiary = anim(target.tertiary),
        onTertiary = anim(target.onTertiary),
        tertiaryContainer = anim(target.tertiaryContainer),
        onTertiaryContainer = anim(target.onTertiaryContainer),
        background = anim(target.background),
        onBackground = anim(target.onBackground),
        surface = anim(target.surface),
        onSurface = anim(target.onSurface),
        surfaceVariant = anim(target.surfaceVariant),
        onSurfaceVariant = anim(target.onSurfaceVariant),
        surfaceContainer = anim(target.surfaceContainer),
        surfaceContainerLow = anim(target.surfaceContainerLow),
        surfaceContainerLowest = anim(target.surfaceContainerLowest),
        surfaceContainerHigh = anim(target.surfaceContainerHigh),
        surfaceContainerHighest = anim(target.surfaceContainerHighest),
        outline = anim(target.outline),
        outlineVariant = anim(target.outlineVariant),
        error = anim(target.error),
        onError = anim(target.onError),
        errorContainer = anim(target.errorContainer),
        onErrorContainer = anim(target.onErrorContainer),
        inverseSurface = anim(target.inverseSurface),
        inverseOnSurface = anim(target.inverseOnSurface),
        inversePrimary = anim(target.inversePrimary),
        scrim = anim(target.scrim),
    )
}

/**
 * 把 [BgColors] 也纳入和 [animateColorScheme] 完全相同的补间。
 *
 * 这是「标题和主页面换色不同步」的根因修复。
 *
 * 原来只有 Material 的 colorScheme 走了 420ms 逐色补间，而 UI 层实际读的是
 * LocalBgColors（grep MaterialTheme.colorScheme 是 0 处），它却只是
 * `baseTokens` 直接赋值 —— 瞬时切换。于是同一帧里两套颜色源以两种方式变化：
 *   · 用 LocalBgColors 的（标题、Tab 文字、各类卡片底色）→ 瞬间跳到新色
 *   · Material 组件内部吃 colorScheme 的（Surface / 对话框 / 进度圈）→ 420ms 渐变
 * 用户看到的就是「主页面先换色、标题后换色」，而两者在过渡期间颜色不一致，
 * 交界处自然显出一条色带 —— 也就是反馈里那条「分界线」。
 *
 * 现在两边同 spec、同起始帧，整屏所有颜色以一个整体在过渡。
 */
@Composable
private fun animateBgColors(target: BgColors): BgColors {
    val spec = tween<Color>(durationMillis = THEME_TRANSITION_MS)

    @Composable
    fun anim(c: Color): Color =
        animateColorAsState(targetValue = c, animationSpec = spec, label = "bgColor").value

    return target.copy(
        ink = anim(target.ink),
        ink2 = anim(target.ink2),
        ink3 = anim(target.ink3),
        ink4 = anim(target.ink4),
        inkInactive = anim(target.inkInactive),
        paper = anim(target.paper),
        surface = anim(target.surface),
        raise = anim(target.raise),
        hair = anim(target.hair),
        accent = anim(target.accent),
        accentInk = anim(target.accentInk),
        success = anim(target.success),
        danger = anim(target.danger),
        glass = anim(target.glass),
        glassStructural = anim(target.glassStructural),
        glassEphemeral = anim(target.glassEphemeral),
        glassEdge = anim(target.glassEdge),
        glassTop = anim(target.glassTop),
    )
}

/* ══════════ 设计 token 的运行时快照 ══════════ */

/**
 * Material3 的 colorScheme 没有「细线色」这种自定义槽位。
 * 新写的界面需要三级文字色、细线色时从这里取，自动跟随明暗主题，
 * 不必在每个调用点写 `if (isDark) ... else ...`。
 *
 * 旧代码仍可直接引用 [DouyinPink] 等常量 —— 两条路并存，迁移期不必一次改完。
 */
@Immutable
data class BgColors(
    val ink: Color,       // 主文字
    val ink2: Color,      // 次要文字
    val ink3: Color,      // 三级文字 / 标签
    val ink4: Color,      // 四级文字：禁用态 / 极弱提示
    /**
     * 未选中导航 / 低强调可点文字。与 ink4 的区别：它不是「禁用」，
     * 是「可点但未激活」，必须对玻璃最差底保持 ≥4.5:1。
     * 深色 = ink.copy(alpha = BgInkAlphaInactiveDark)（58%，光斑玻璃 4.79:1）；
     * 浅色 = ink2 实色 —— 浅色玻璃上 alpha 方案会跌破 4.5（46% 只有
     * 2.97:1），见 Color.kt 档位注释。消费方（Tab 栏等）不要再用
     * ink.copy(alpha = …) 现场调。
     */
    val inkInactive: Color,
    val paper: Color,     // 页面底色
    val surface: Color,   // 卡片底
    val raise: Color,     // 次级块（输入框、错误带）
    val hair: Color,      // 全部细线
    val accent: Color,    // 黑白主色：主操作（解析 / 下载 / 主 CTA），浅黑深白
    val accentInk: Color, // 压在主色底上的文字色
    val success: Color,   // 绿 #22B573：状态点 / 成功 / 开关，不做装饰
    val danger: Color,    // 红：破坏性操作（清空 / 删除）的警示色，只用在确认动作上
                          // 和 success 一样是「语义色」不是「装饰色」，不做大面积铺色
    val glass: Color,     // 玻璃底·交互档（半透明，alpha 必须低否则变灰膜）
    val glassStructural: Color, // 玻璃底·结构档（TabBar/分组卡，最实）
    val glassEphemeral: Color,  // 玻璃底·临时档（chip/网格容器，最轻）
    // 三档都挂在这里走 animateBgColors 补间：此前 BgGlass 靠 paper 明度
    // 现场判深浅选档，主题切换中途明度跨 0.5 时档位硬跳（BgGlass 旧 TODO）
    val glassEdge: Color, // 玻璃 1dp 边（模拟边缘反光）
    val glassTop: Color,  // 顶部内高光（光从上方来）
)

private val LightTokens = BgColors(
    ink = OnBackgroundLight,
    ink2 = OnSurfaceVariantLight,
    ink3 = Color(0xFF6E6E6A),   // 三级文字/标签，暖白底上约 5:1
    ink4 = Color(0xFF9A9A96),   // 禁用态/极弱提示
    inkInactive = OnSurfaceVariantLight, // 实色，对浅玻璃 5.11:1 —— 浅色不用 alpha 方案
    paper = BackgroundLight,
    surface = SurfaceLight,
    raise = SurfaceVariantLight,
    hair = OutlineLight,
    accent = PrimaryLight,
    accentInk = OnPrimaryLight,
    success = SecondaryLight,
    danger = StatusFailedLight, // #D92D20，暖白底上约 4.8:1
    glass = BgGlassInteractiveLight,
    glassStructural = BgGlassStructuralLight,
    glassEphemeral = BgGlassEphemeralLight,
    glassEdge = GlassEdgeLight,
    glassTop = GlassTopLight,
)

private val DarkTokens = BgColors(
    ink = OnBackgroundDark,
    ink2 = OnSurfaceVariantDark,
    ink3 = Color(0xFFA3A3A0),   // 三级文字/标签，石墨底上约 7:1
    ink4 = Color(0xFF6E6E6C),   // 禁用态
    inkInactive = OnBackgroundDark.copy(alpha = BgInkAlphaInactiveDark), // 58%，光斑玻璃 4.79:1
    paper = BackgroundDark,
    surface = SurfaceDark,
    raise = SurfaceVariantDark,
    hair = OutlineDark,
    accent = PrimaryDark,
    accentInk = OnPrimaryDark,
    success = SecondaryDark,
    // 深底上红提亮一档保文字对比度（#D92D20 在石墨上约 3.9:1，不够）
    danger = Color(0xFFFF7A6B),
    glass = BgGlassInteractiveDark,
    glassStructural = BgGlassStructuralDark,
    glassEphemeral = BgGlassEphemeralDark,
    glassEdge = GlassEdgeDark,
    glassTop = GlassTopDark,
)

val LocalBgColors = staticCompositionLocalOf { LightTokens }

/**
 * 局部抑制 DEPRECATION 的原因：
 *
 * `window.statusBarColor` / `navigationBarColor` 在 API 35 起被废弃，因为系统强制
 * edge-to-edge、状态栏一律透明。但本应用 `targetSdk = 34`，在 API 26–34 上
 * **只有显式设成 Transparent 才不会出现黑条** —— 删掉这两行不是「消除废弃」，
 * 而是「制造黑边」。
 *
 * 等 targetSdk 提到 35 时，这两行连同这个注解一起删掉即可。
 */
@Suppress("DEPRECATION")
@Composable
fun DouyinDownloaderTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    /** 背景跟随桌面壁纸（压到很淡，只影响色温）。默认关。 */
    wallpaperMood: Boolean = false,
    /** 强调色跟随壁纸取色。默认关，关时用固定黑白主色。 */
    accentFromWallpaper: Boolean = false,
    /**
     * 壁纸刷新信号。壁纸变更时由宿主递增，Theme 据此重算。
     *
     * 为什么不用 lifecycle 监听：`androidx.lifecycle.compose.LocalLifecycleOwner`
     * 需要 lifecycle-runtime-compose 2.8+，本项目只引了 lifecycle-runtime-ktx 2.6.2。
     * 用 Activity 的 onResume 递增一个 Int 更简单，也不引入新依赖。
     */
    wallpaperRefreshKey: Int = 0,
    content: @Composable () -> Unit
) {
    val target = if (darkTheme) DarkColorScheme else LightColorScheme

    // 关键：不在两套方案之间硬切，而是对颜色做补间，消除切换时的生硬感。
    val colorScheme = animateColorScheme(target)

    // 壁纸提取：两个开关都关时完全不碰 WallpaperManager
    val context = LocalContext.current
    val wallpaper = remember(wallpaperMood, accentFromWallpaper, wallpaperRefreshKey) {
        if (wallpaperMood || accentFromWallpaper) {
            WallpaperTint.get(context)
        } else {
            WallpaperTint.Result(null, null)
        }
    }

    val baseTokens = if (darkTheme) DarkTokens else LightTokens
    // 壁纸强调色由 WallpaperTint 约束明度/饱和度后替换 accent；
    // accentInk 不跟着换（用户主动开启的取色，压字对比度按其约束走）。
    val rawTokens = if (accentFromWallpaper && wallpaper.accent != null) {
        baseTokens.copy(accent = wallpaper.accent)
    } else {
        baseTokens
    }
    // 壁纸开启 = busy 背景：玻璃整体升到 Mood 档（§12 heavier materials over
    // busy content），否则壁纸纹理与光斑透过玻璃吃掉其上文字的对比度。
    val moodTokens = if (wallpaperMood && wallpaper.backdrop != null) {
        // mood 下交互档升结构档、临时档升交互档，结构档本身已最实不升
        rawTokens.copy(
            glass = if (darkTheme) BgGlassMoodDark else BgGlassMoodLight,
            glassEphemeral = rawTokens.glass,
        )
    } else {
        rawTokens
    }
    // 和 colorScheme 同一个 420ms spec，保证两套颜色源同步过渡
    val tokens = animateBgColors(moodTokens)

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.statusBarColor = Color.Transparent.toArgb()
            window.navigationBarColor = Color.Transparent.toArgb()
            val insetsController = WindowCompat.getInsetsController(window, view)
            insetsController.isAppearanceLightStatusBars = !darkTheme
            insetsController.isAppearanceLightNavigationBars = !darkTheme
        }
    }

    CompositionLocalProvider(LocalBgColors provides tokens) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = Typography,
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(tokens.paper)
                    // 极淡中性柔光：只给液态玻璃「可透之物」，不是主视觉。
                    // 两团无边界径向光（右上偏冷、左下偏暖，alpha ≤12%），
                    // 禁止橙色/极光渐变作主视觉的纪律下这是上限。
                    .drawBehind {
                        val glowA = if (darkTheme) GlowWarmDark else GlowWarmLight
                        val glowB = if (darkTheme) GlowAmberDark else GlowAmberLight
                        val r1 = size.minDimension * 0.9f
                        drawCircle(
                            brush = Brush.radialGradient(
                                listOf(glowA, Color.Transparent),
                                center = Offset(size.width * 0.92f, size.height * 0.02f),
                                radius = r1,
                            ),
                            radius = r1,
                            center = Offset(size.width * 0.92f, size.height * 0.02f),
                        )
                        val r2 = size.minDimension * 0.8f
                        drawCircle(
                            brush = Brush.radialGradient(
                                listOf(glowB, Color.Transparent),
                                center = Offset(size.width * 0.02f, size.height * 0.42f),
                                radius = r2,
                            ),
                            radius = r2,
                            center = Offset(size.width * 0.02f, size.height * 0.42f),
                        )
                    }
            ) {
                // 壁纸层：48×48 拉伸铺满，等效重度模糊。
                //
                // 遮罩比例决定「看不看得出」：
                //   0.88 → 壁纸只贡献 12%，在浅色壁纸上等于零，用户会以为功能坏了
                //   0.70 → 贡献 30%，能明显看出色温与构图，同时文字对比度仍然够
                // 原来写 0.88 过于保守，叠上各 Screen 的不透明底，效果彻底归零。
                val art = wallpaper.backdrop
                if (wallpaperMood && art != null) {
                    Image(
                        bitmap = art,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                    )
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(tokens.paper.copy(alpha = 0.70f))
                    )
                }
                content()
            }
        }
    }
}
