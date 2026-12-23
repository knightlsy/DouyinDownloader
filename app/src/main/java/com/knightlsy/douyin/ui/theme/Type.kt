package com.knightlsy.douyin.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * 排版。
 *
 * 设计稿里大标题用的是 Oswald（窄体大写），但 Android 没有内置窄体字族，
 * 打包 Oswald 又会因为不含中文字形而露出 fallback 接缝 —— 中英混排时
 * 英文窄体 + 中文常规体，行高和重心都对不上。
 *
 * 所以这里用「系统无衬线 + Light 字重 + 负字距 + 调用处大写」去逼近窄体的观感：
 * 大写字母本身就让词形变方，负字距压紧字间，Light 字重削弱笔画厚度，
 * 三者叠加在标题尺寸下能拿到接近的「仪表盘」气质。
 *
 * 等宽用于所有数据：体积、时长、分辨率、百分比、文件序号。
 */

private val Sans = FontFamily.SansSerif
private val Mono = FontFamily.Monospace

val Typography = Typography(

    // ── 页面主标题 ──
    // display* 的消费场景全是中文标题（「抖音下载器」等）。负字距是拉丁
    // 显示字体的规则；CJK 是满格方块字形，字面已经顶满，再收会碰笔，归 0。
    // 1.0×/1.06× 行高在 CJK 满格字形 + 系统 fontScale 放大（1.3）时上下沿
    // 直接贴/截，提到 1.15×/1.19×（CJK 大标题的行高下限）。
    displayLarge = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Light,
        fontSize = 40.sp,
        lineHeight = 46.sp,
        letterSpacing = 0.sp,
    ),
    displayMedium = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Light,
        fontSize = 32.sp,
        lineHeight = 38.sp,
        letterSpacing = 0.sp,
    ),

    headlineLarge = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Light,
        fontSize = 28.sp,
        lineHeight = 32.sp,
        letterSpacing = (-0.7).sp,
    ),
    headlineMedium = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Normal,
        fontSize = 22.sp,
        lineHeight = 27.sp,
        letterSpacing = (-0.4).sp,
    ),
    headlineSmall = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Medium,
        fontSize = 17.sp,
        lineHeight = 23.sp,
        letterSpacing = (-0.1).sp,
    ),

    // ── 等宽小节标签（调用处配合 .uppercase()）──
    titleLarge = TextStyle(
        fontFamily = Mono,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 17.sp,
        letterSpacing = 1.8.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = (-0.1).sp,
    ),
    // 元信息下限 11sp（审查 33）：10.5sp + 等宽 + 大字距对中文是三重难读
    titleSmall = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Normal,
        fontSize = 11.sp,
        lineHeight = 15.sp,
        letterSpacing = 0.4.sp,
    ),

    // ── 正文 ──
    bodyLarge = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 21.sp,
        letterSpacing = 0.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 19.sp,
        letterSpacing = 0.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 17.sp,
        letterSpacing = 0.1.sp,
    ),

    // ── 按钮 / 标签 ──
    // 中文不用 mono（与 CjkTabLabel 同一条结论，审查 33）：主按钮/分段的
    // 中文走 Sans、字距归 0；等宽只留给 TabularMono 这类纯数字场景。
    // 字号下限 11sp，labelLarge 提到 13sp 与 BgGhostButton 的 12.5sp 拉开主次。
    labelLarge = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Medium,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Normal,
        fontSize = 11.sp,
        lineHeight = 15.sp,
        letterSpacing = 0.sp,
    ),
)

/**
 * 等宽数字：让 0–9 占同样宽度，进度百分比变化时不会左右抖动。
 */
val TabularMono = TextStyle(
    fontFamily = Mono,
    fontWeight = FontWeight.Medium,
    fontFeatureSettings = "tnum",
    fontSize = 12.sp,
)

/**
 * 中文 Tab 标签专用样式（底部导航「首页 / 历史 / 设置」）。
 *
 * 为什么不用等宽：等宽 + 正字距是给拉丁小标签的补偿手段；中文字形本身
 * 就是满格方块，等宽字体的中文字面窄、笔画密度高，再叠正字距只会
 * 「字间松、字面挤」—— BgSectionLabel 的注释早已确立这条规则，Tab 栏
 * 必须一致。字距归 0；字重保留 600，用字重做选中层次是对的。
 *
 * 颜色从 BgColors 取语义槽位：选中态 ink、未选中态 inkInactive ——
 * 不要用 ink.copy(alpha = …) 现场调，alpha 档位见 Color.kt 的
 * BgInkAlphaInactive* 注释（现场调的 0.46 在玻璃上不达 AA）。
 */
val CjkTabLabel = TextStyle(
    fontFamily = Sans,
    fontWeight = FontWeight(600),
    fontSize = 11.sp,
    lineHeight = 15.sp,
    letterSpacing = 0.sp,
)
