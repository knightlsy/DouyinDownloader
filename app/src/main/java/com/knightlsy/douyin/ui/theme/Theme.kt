package com.knightlsy.douyin.ui.theme

import android.app.Activity
import android.graphics.drawable.ColorDrawable
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

/**
 * 主题。
 *
 * 保留原有两个机制：
 *  1. 三态切换（跟随系统 / 浅色 / 深色）由 MainViewModel 的 ThemeMode 驱动。
 *  2. 切主题时不硬切，单一进度 spring 驱动全界面颜色插值（约 500ms），
 *     打断时从中间状态带速度平滑反向，像灯光渐暗又渐亮。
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

/**
 * 主题过渡：单一进度 mix（0 浅 / 1 深）驱动全界面颜色插值。
 *
 * 此前每个颜色槽位各跑一个 420ms tween：打断（深→立刻浅）时每个动画
 * 都从当前色以全时长重跑，速度在反向瞬间归零再加速，感知为「顿一下」；
 * 状态栏图标更是点击瞬间硬翻、光晕混合模式中途硬跳。
 *
 * 现在只有一个临界阻尼 spring 驱动 mix：
 *  · 打断时从当前中间值带着当前速度平滑反向，不跳变、不排队；
 *  · colorScheme / BgColors / 光晕 / 状态栏图标明暗全部读同一 mix，
 *    同帧同步，无任何元素瞬切；
 *  · 临界阻尼无过冲，stiffness 150 全程约 500ms 落定，
 *    连点时剩余距离越短、回程越快（spring 天然按距离缩放）。
 */
private val ThemeSpring = spring<Float>(
    dampingRatio = 1f,
    stiffness = 150f,
    visibilityThreshold = 0.001f,
)

private fun lerpColorScheme(light: ColorScheme, dark: ColorScheme, t: Float): ColorScheme =
    light.copy(
        primary = lerp(light.primary, dark.primary, t),
        onPrimary = lerp(light.onPrimary, dark.onPrimary, t),
        primaryContainer = lerp(light.primaryContainer, dark.primaryContainer, t),
        onPrimaryContainer = lerp(light.onPrimaryContainer, dark.onPrimaryContainer, t),
        secondary = lerp(light.secondary, dark.secondary, t),
        onSecondary = lerp(light.onSecondary, dark.onSecondary, t),
        secondaryContainer = lerp(light.secondaryContainer, dark.secondaryContainer, t),
        onSecondaryContainer = lerp(light.onSecondaryContainer, dark.onSecondaryContainer, t),
        tertiary = lerp(light.tertiary, dark.tertiary, t),
        onTertiary = lerp(light.onTertiary, dark.onTertiary, t),
        tertiaryContainer = lerp(light.tertiaryContainer, dark.tertiaryContainer, t),
        onTertiaryContainer = lerp(light.onTertiaryContainer, dark.onTertiaryContainer, t),
        background = lerp(light.background, dark.background, t),
        onBackground = lerp(light.onBackground, dark.onBackground, t),
        surface = lerp(light.surface, dark.surface, t),
        onSurface = lerp(light.onSurface, dark.onSurface, t),
        surfaceVariant = lerp(light.surfaceVariant, dark.surfaceVariant, t),
        onSurfaceVariant = lerp(light.onSurfaceVariant, dark.onSurfaceVariant, t),
        surfaceContainer = lerp(light.surfaceContainer, dark.surfaceContainer, t),
        surfaceContainerLow = lerp(light.surfaceContainerLow, dark.surfaceContainerLow, t),
        surfaceContainerLowest = lerp(light.surfaceContainerLowest, dark.surfaceContainerLowest, t),
        surfaceContainerHigh = lerp(light.surfaceContainerHigh, dark.surfaceContainerHigh, t),
        surfaceContainerHighest = lerp(light.surfaceContainerHighest, dark.surfaceContainerHighest, t),
        outline = lerp(light.outline, dark.outline, t),
        outlineVariant = lerp(light.outlineVariant, dark.outlineVariant, t),
        error = lerp(light.error, dark.error, t),
        onError = lerp(light.onError, dark.onError, t),
        errorContainer = lerp(light.errorContainer, dark.errorContainer, t),
        onErrorContainer = lerp(light.onErrorContainer, dark.onErrorContainer, t),
        inverseSurface = lerp(light.inverseSurface, dark.inverseSurface, t),
        inverseOnSurface = lerp(light.inverseOnSurface, dark.inverseOnSurface, t),
        inversePrimary = lerp(light.inversePrimary, dark.inversePrimary, t),
        scrim = lerp(light.scrim, dark.scrim, t),
    )

private fun lerpBgColors(light: BgColors, dark: BgColors, t: Float): BgColors =
    light.copy(
        ink = lerp(light.ink, dark.ink, t),
        ink2 = lerp(light.ink2, dark.ink2, t),
        ink3 = lerp(light.ink3, dark.ink3, t),
        ink4 = lerp(light.ink4, dark.ink4, t),
        inkInactive = lerp(light.inkInactive, dark.inkInactive, t),
        paper = lerp(light.paper, dark.paper, t),
        surface = lerp(light.surface, dark.surface, t),
        raise = lerp(light.raise, dark.raise, t),
        hair = lerp(light.hair, dark.hair, t),
        accent = lerp(light.accent, dark.accent, t),
        accentInk = lerp(light.accentInk, dark.accentInk, t),
        success = lerp(light.success, dark.success, t),
        danger = lerp(light.danger, dark.danger, t),
        glass = lerp(light.glass, dark.glass, t),
        glassStructural = lerp(light.glassStructural, dark.glassStructural, t),
        glassEphemeral = lerp(light.glassEphemeral, dark.glassEphemeral, t),
        glassEdge = lerp(light.glassEdge, dark.glassEdge, t),
        glassTop = lerp(light.glassTop, dark.glassTop, t),
    )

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
    content: @Composable () -> Unit
) {

    val context = LocalContext.current
    remember { AuroraStore.init(context); true }

    // 单一进度驱动全部颜色源；初值取当前主题，冷启动不播动画。
    // 打断时 animateTo 从当前值+当前速度反向，连点不排队不跳变。
    val mixAnim = remember { Animatable(if (darkTheme) 1f else 0f) }
    LaunchedEffect(darkTheme) {
        mixAnim.animateTo(if (darkTheme) 1f else 0f, ThemeSpring)
    }
    // 组合阶段只读量化后的 mix（24 步）：过渡约 500ms 内整树重组从
    // 每帧降到约 24 次，防卡顿；光晕在 draw 阶段读原始值保持顺滑。
    val mixState = remember {
        derivedStateOf { (mixAnim.value.coerceIn(0f, 1f) * 24f).let { kotlin.math.round(it) / 24f } }
    }
    val mix = mixState.value
    val colorScheme = lerpColorScheme(LightColorScheme, DarkColorScheme, mix)
    val tokens = lerpBgColors(LightTokens, DarkTokens, mix)

    val view = LocalView.current
    // window 背景跟随当前 paper：res 的 windowBackground 只按系统
    // 明暗选（跟随系统时与首帧对齐），用户强制浅/深与系统相反时，
    // Compose 首帧后把 window 底色换成实际主题色，过渡/过滚/切后台
    // 回来不再露出系统档的底色。只在色值变化时换 drawable。
    var lastWindowBg by remember { mutableStateOf<Int?>(null) }
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            val paperArgb = tokens.paper.toArgb()
            if (lastWindowBg != paperArgb) {
                lastWindowBg = paperArgb
                window.setBackgroundDrawable(ColorDrawable(paperArgb))
            }
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.statusBarColor = Color.Transparent.toArgb()
            window.navigationBarColor = Color.Transparent.toArgb()
            val insetsController = WindowCompat.getInsetsController(window, view)
            // 图标明暗跟随过渡中点翻转，不在点击瞬间硬翻
            val lightBars = mix < 0.5f
            insetsController.isAppearanceLightStatusBars = lightBars
            insetsController.isAppearanceLightNavigationBars = lightBars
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
            ) {
                // 背景层：流动光晕 + 玻璃层，颜色/速度读 AuroraStore（设置页实时预览）
                val aurora by AuroraStore.config.collectAsState()
                AuroraBackground(mixProvider = { mixAnim.value }, config = aurora)
                content()
            }
        }
    }
}
