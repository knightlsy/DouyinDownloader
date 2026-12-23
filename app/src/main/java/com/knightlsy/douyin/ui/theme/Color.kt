package com.knightlsy.douyin.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 配色 token —— 静谧液态玻璃 + 编辑排版（2026-12-23 样机定稿）。
 *
 * ## 语义（一色一义）
 * ```
 * 黑白（accent） = 主操作。浅色 #191919 / 深色 #F4F4F2，全应用唯一主色
 * 绿 #22B573     = 状态点 / 成功 / 开关开启。不做装饰、不做主按钮
 * 红 #D92D20     = 危险操作与失败。只出现在确认动作与错误上
 * 中性灰阶       = 其余一切：文字三级、细线、玻璃填充
 * ```
 * 禁止橙色与极光渐变作主视觉（全屏更新页可保留极淡暖光晕，那页自理）。
 * 背景只允许极淡的中性柔光给玻璃「可透之物」，不抢色。
 *
 * ## 底色
 * 浅色暖白 #FAFAF8 系；深色石墨 #141517 系。玻璃是半透明白（浅）/
 * 半透明深灰（深）填充 + 1px 高光描边 + 大圆角（见 BgGlass.kt）。
 *
 * ## 旧名保留
 * [DouyinPink] / [DouyinCyan] 等别名保留原符号名、换新值，存量引用
 * 不必一次改完；新代码用 BgColors 语义槽位（Theme.kt）。
 */

/* ══════════ 主色（黑白）══════════ */

/** 主色（深色主题用）：近白。压在石墨底上即主按钮底。 */
val BgAccent = Color(0xFFF4F4F2)

/** 主色（浅色主题用）：近黑。 */
val BgAccentDeep = Color(0xFF191919)

/** 中间调（旧渐变收尾位）：中性灰，不再带色相。 */
val BgAccentMid = Color(0xFF8A8A86)

/** 柔和版（旧渐变内层位）：浅灰。 */
val BgAccentSoft = Color(0xFFD8D8D4)

/** 状态绿（深色主题用）：状态点 / 成功 / 开关。 */
val BgSuccess = Color(0xFF22B573)

/** 状态绿（浅色主题用）：压暗一档保文字对比度。 */
val BgSuccessDeep = Color(0xFF178A4C)

/** 深色底。石墨。 */
val BgInk = Color(0xFF141517)

/* ══════════ 旧名别名（迁移期兼容，新代码勿用）══════════ */

@Deprecated("改用 BgAccent", ReplaceWith("BgAccent"))
val DouyinPink = BgAccent

@Deprecated("改用 BgAccentDeep", ReplaceWith("BgAccentDeep"))
val DouyinPinkDeep = BgAccentDeep

@Deprecated("改用 BgAccentMid", ReplaceWith("BgAccentMid"))
val DouyinPinkMid = BgAccentMid

@Deprecated("改用 BgAccentSoft", ReplaceWith("BgAccentSoft"))
val DouyinPinkSoft = BgAccentSoft

@Deprecated("改用 BgSuccess", ReplaceWith("BgSuccess"))
val DouyinCyan = BgSuccess

@Deprecated("改用 BgSuccessDeep", ReplaceWith("BgSuccessDeep"))
val DouyinCyanDeep = BgSuccessDeep

@Deprecated("改用 BgInk", ReplaceWith("BgInk"))
val DouyinDark = BgInk

/* ══════════ 深色槽位（石墨）══════════ */
val BackgroundDark = Color(0xFF141517)
val SurfaceDark = Color(0xFF1C1D20)
val SurfaceVariantDark = Color(0xFF26272B)
val OnBackgroundDark = Color(0xFFF4F4F2)
val OnSurfaceDark = Color(0xFFF4F4F2)
val OnSurfaceVariantDark = Color(0xFFB8B8B4)
val OutlineDark = Color(0xFF2E2F33)

val PrimaryDark = BgAccent
val OnPrimaryDark = Color(0xFF141517)
val PrimaryContainerDark = Color(0xFF2E2F33)
val OnPrimaryContainerDark = Color(0xFFF4F4F2)

val SecondaryDark = BgSuccess
val OnSecondaryDark = Color(0xFF06251A)
val SecondaryContainerDark = Color(0xFF123B2A)
val OnSecondaryContainerDark = Color(0xFFB9EAD2)

/* ══════════ 浅色槽位（暖白）══════════ */
val BackgroundLight = Color(0xFFFAFAF8)
val SurfaceLight = Color(0xFFFFFFFF)
val SurfaceVariantLight = Color(0xFFF0F0ED)
val OnBackgroundLight = Color(0xFF191919)
val OnSurfaceLight = Color(0xFF191919)
val OnSurfaceVariantLight = Color(0xFF5C5C58)
val OutlineLight = Color(0xFFE3E3DF)

val PrimaryLight = BgAccentDeep
val OnPrimaryLight = Color(0xFFFFFFFF)
val PrimaryContainerLight = Color(0xFFEDEDEA)
val OnPrimaryContainerLight = Color(0xFF191919)

val SecondaryLight = BgSuccessDeep
val OnSecondaryLight = Color(0xFFFFFFFF)
val SecondaryContainerLight = Color(0xFFDDF2E6)
val OnSecondaryContainerLight = Color(0xFF0E5A32)

/* ══════════ 顶栏渐变（已弃用，保留占位防旧引用；值改中性）══════════ */
val AppBarDarkStart = BackgroundDark
val AppBarDarkMid = SurfaceDark
val AppBarDarkEnd = BackgroundDark
val AppBarLightStart = BackgroundLight
val AppBarLightMid = SurfaceLight
val AppBarLightTint = SurfaceVariantLight
val AppBarLightEnd = BackgroundLight

/* ══════════ 状态色 ══════════ */
val StatPink = BgAccentDeep
val StatGreen = BgSuccess
val StatRed = Color(0xFFD92D20)
val StatAmber = Color(0xFF8A8A86) // 进行中改中性灰，不再用琥珀

val StatusSuccess = BgSuccess
val StatusFailed = Color(0xFFD92D20)
val StatusRunning = Color(0xFF8A8A86)

/** 浅色主题下的状态色。 */
val StatusSuccessLight = BgSuccessDeep
val StatusFailedLight = Color(0xFFD92D20)
val StatusRunningLight = Color(0xFF6E6E6A)

/* ══════════ 液态玻璃 ══════════
 * 玻璃配方 = 半透明填充（对角渐变，见 BgGlass）+ 1px 高光描边 +
 * 顶部内高光短渐变。材质按面大小分三档（结构 > 交互 > 临时）：
 *   structural  结构面 —— 浮动底栏、分组卡：浅 72% 白 / 深 13% 白
 *   interactive 交互面 —— 解析卡、输入框：浅 55% 白 / 深 9% 白
 *   ephemeral   临时面 —— 网格容器、chip：浅 38% 白 / 深 6% 白
 * 消费方按语义取档；旧引用走 GlassTint* 别名（= 交互面）。
 */
val BgGlassStructuralDark = Color(0x21FFFFFF)
val BgGlassStructuralLight = Color(0xB8FFFFFF)
val BgGlassInteractiveDark = Color(0x17FFFFFF)
val BgGlassInteractiveLight = Color(0x8CFFFFFF)
val BgGlassEphemeralDark = Color(0x0FFFFFFF)
val BgGlassEphemeralLight = Color(0x61FFFFFF)

/** 壁纸 Mood 模式的玻璃底：busy 背景上整体升一档（Theme 替换槽位）。 */
val BgGlassMoodDark = BgGlassStructuralDark
val BgGlassMoodLight = BgGlassStructuralLight

val GlassEdgeDark = Color(0x29FFFFFF)        // 16% 白：深色玻璃高光描边
val GlassTopDark = Color(0x38FFFFFF)         // 22% 白：顶部内高光

/**
 * 浅色玻璃描边用极淡暗边把玻璃从暖白底里分离（白边在浅底上只剩一条
 * 白线）；顶部内高光仍是白，负责「光从上方来」。
 */
val GlassEdgeLight = Color(0x14000000)       // 8% 黑
val GlassTopLight = Color(0xA6FFFFFF)        // 65% 白（短渐变，只亮上沿）

/* 旧名别名（迁移期兼容；新代码请按 结构 / 交互 / 临时 三档取用）。 */
@Deprecated("改用 BgGlassInteractiveDark", ReplaceWith("BgGlassInteractiveDark"))
val GlassTintDark = BgGlassInteractiveDark

@Deprecated("改用 BgGlassInteractiveLight", ReplaceWith("BgGlassInteractiveLight"))
val GlassTintLight = BgGlassInteractiveLight

/* ══════════ 玻璃叠层上的中性文字 alpha 档位 ══════════
 * 未选中导航这类「低强调但必须可读」的文字不允许现场抄 alpha；
 * 优先消费 Theme.kt 的 BgColors.inkInactive，这里给必须直接操作
 * alpha 的场景兜底。档位沿用旧实测值（底色变浅后只会更达标）。
 */
const val BgInkAlphaInactiveDark = 0.58f
const val BgInkAlphaInactiveLight = 0.63f

/** 页面背景柔光（深色）：极淡中性，只给玻璃可透之物，不作主视觉。 */
val GlowWarmDark = Color(0x14B8BCC4)
val GlowAmberDark = Color(0x0FA8A29A)

/** 页面背景柔光（浅色）。 */
val GlowWarmLight = Color(0x1FD8DCE2)
val GlowAmberLight = Color(0x17E2DCD2)

/* ══════════ 几何 ══════════
 * 大圆角是液态玻璃的硬前提：卡片 26dp、按钮/输入 20dp、小元素 12dp、
 * 浮动条 32dp（接近胶囊）。r1 用在缩略图/角标上，12dp 在 20dp 见方
 * 元素上会被 Compose 自动收敛成半圆，不会过圆。
 */
object BgRadius {
    val r1: Dp = 12.dp   // 小元素：缩略图、角标、标签
    val r2: Dp = 20.dp   // 中元素：按钮、输入框、任务卡
    val r3: Dp = 26.dp   // 玻璃卡片
    val r4: Dp = 32.dp   // 悬浮条 / 底部胶囊栏
}

/** 间距骨架。大留白：页边距 22dp，分组间隔 24dp。 */
object BgSpace {
    val gutter: Dp = 22.dp
    val groupGap: Dp = 24.dp
    val rowY: Dp = 14.dp
    val hair: Dp = 1.dp
}
