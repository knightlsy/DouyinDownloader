package com.knightlsy.douyin.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.knightlsy.douyin.ui.theme.BgMotion
import com.knightlsy.douyin.ui.theme.BgRadius
import com.knightlsy.douyin.ui.theme.BgSpace
import com.knightlsy.douyin.ui.theme.LocalBgColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * 带拖尾滑块的段控件（规范 ①：拖尾型液体）。
 *
 * 三段动画同时跑，形成「前缘冲出、后缘拖拽」的拉丝感：
 *  - 主体 340ms 位移 + 宽度 1→1.22×→1.07×→1 + 圆角 12→17→13→12dp
 *  - 拖尾 60ms 延迟启动、420ms 位移，宽度 1.34×，透明度 0.55→0
 *
 * 形变全部走 graphicsLayer（translationX / scaleX，draw 阶段），
 * 不用 animateContentSize —— 后者每帧触发 measure/layout 会掉帧。
 *
 * 颜色语义：选中 = 绿（[com.knightlsy.douyin.ui.theme.BgColors.success]），
 * 橙只留给主 CTA，一色一义。
 *
 * @param selectedIndex 当前选中下标（越界会被钳回合法区间）
 * @param onSelect 点击某段时回调其下标
 */
@Composable
fun BgSegmented(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalBgColors.current

    // 空选项：只留一个占位壳，避免除以 0 的段宽
    if (options.isEmpty()) {
        Box(
            modifier
                .height(BgMotion.TOUCH_HEIGHT_MIN)
                .clip(RoundedCornerShape(BgRadius.r3)),
        )
        return
    }

    val idx = selectedIndex.coerceIn(0, options.lastIndex)
    val n = options.size

    /* ── 动效状态：Animatable 而不是 animate*AsState，
     *    因为位移 / 拉伸 / 圆角 / 拖尾透明度要各自独立中断续接。 ── */
    val bodyX = remember { Animatable(idx.toFloat()) }        // 主体位置（以段宽为单位）
    val stretch = remember { Animatable(1f) }                  // 主体宽度倍数
    val radius = remember { Animatable(BgMotion.SEG_RADIUS_REST.value) } // 圆角 dp
    var started by remember { mutableStateOf(false) }          // 首帧是否已就位
    var movingRight by remember { mutableStateOf(true) }       // 拉伸的锚点方向

    LaunchedEffect(idx) {
        // 首帧直接就位：不播「凭空拉一下」的入场动画
        if (!started) {
            started = true
            return@LaunchedEffect
        }
        movingRight = idx >= bodyX.value
        // 主体：位移 + 拉伸 + 圆角三条动画同时跑（规范 ①）
        launch { bodyX.animateTo(idx.toFloat(), BgMotion.segBodySpring()) }
        launch {
            stretch.snapTo(1f)
            stretch.animateTo(1f, BgMotion.segStretchKeyframes())
        }
        launch {
            radius.snapTo(BgMotion.SEG_RADIUS_REST.value)
            radius.animateTo(BgMotion.SEG_RADIUS_REST.value, BgMotion.segRadiusKeyframes())
        }
        /* 拖尾层已移除。
         *
         * 原来滑块移动时背后会甩出一道更宽（1.34 倍）、更淡（alpha 0.55→0）
         * 的绿色影子，用来做「液态」感。实际效果是：
         *   · 影子比滑块宽出一大截，明显跨过相邻那一格（实测拖尾 476px
         *     vs 滑块 328px），看着像滑块被拖出一条尾巴
         *   · 影子靠 scaleX 拉伸，圆角在水平方向被压扁
         *   · 动画停在中点时 alpha 恰好是 0.34，静态看就是一块发脏的色块
         * 纯装饰，收益不抵观感损失，整层去掉。滑块回到干净的单层胶囊。
         */
    }

    BoxWithConstraints(
        modifier
            .height(BgMotion.TOUCH_HEIGHT_MIN)
            .clip(RoundedCornerShape(BgRadius.r3))
            // 极淡的凹槽底：不画描边（描边会把三段切成三个格子），
            // 但完全透明又会让控件失去边界 —— 三条文字像浮在卡片上。
            // 用 hair 色打 10% 透明度当「凹槽」，两种主题下都成立：
            // 深色主题 hair 偏亮 → 槽比卡片略亮；浅色主题 hair 偏深 → 槽比卡片略深。
            .background(c.hair.copy(alpha = 0.20f), RoundedCornerShape(BgRadius.r3)),
            // 不画外描边。
            //
            // 这一段之前有两版：先是 .clip(shape).border(...)（被 clip 裁成半像素脏边），
            // 后来改成 drawBehind 内描边（边清楚了，但更显眼）。两版都是错的 ——
            // 反馈要的不是「把这条边框画干净」，而是**这条边框不该存在**：
            // 三段按钮本来是一块连续的玻璃，外面再兜一圈线，视觉上就把它切成
            // 「三个被框住的格子」，滑块移动时尤其像被格子边界拦住。
            // 控件自身的层次已经够：玻璃底 + 实色滑块 + 两侧文字明暗，不需要外框。
    ) {
        val segW = maxWidth / n
        val segWpx = with(LocalDensity.current) { segW.toPx() }
        val pillH = BgMotion.TOUCH_HEIGHT_MIN - BgMotion.SEG_PILL_INSET * 2

        /* 横向内缩。
         *
         * 原来只有高度方向缩了 SEG_PILL_INSET，宽度是整格 segW、位置也贴格边。
         * 容器圆角 BgRadius.r3 = 20dp，滑块圆角只有 12dp —— 滑块落在第一格
         * （跟随系统）或第三格（浅色）时，边缘直接贴到容器边缘，被容器的
         * 20dp 圆角裁掉一个角，切出一条直边，观感就是「绿块被框线挡住」。
         * 落在中间那格不贴边，所以不会有这个问题。
         *
         * 纵向 5dp 不够：容器圆角在 x=5dp 处的边界是 y = 20 - √(20²-15²) ≈ 6.8dp，
         * 比滑块顶部 5dp 还低，仍然会被裁。这里横向用 8dp（该处边界 y≈4dp < 5dp），
         * 四周都留出余量，滑块完全不接触容器圆角。
         */
        val pillInsetH = 8.dp
        val pillW = segW - pillInsetH * 2
        val pillInsetPx = with(LocalDensity.current) { pillInsetH.toPx() }

        /* ── 主体滑块 ── */
        // transformOrigin 钉在运动方向的后缘：向右移动时以左缘为锚，
        // 拉伸全部加在前缘上 —— 才是「前缘冲出」，而不是向两边均匀变胖
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .width(pillW)
                .height(pillH)
                .graphicsLayer {
                    // 每格居中：格起点 + 内缩
                    translationX = bodyX.value * segWpx + pillInsetPx
                    scaleX = stretch.value
                    transformOrigin = TransformOrigin(if (movingRight) 0f else 1f, 0.5f)
                }
                // 同上：拉伸 1.22 倍时圆角同步放大，避免被 scaleX 压成方角
                .clip(RoundedCornerShape((radius.value * stretch.value).dp))
                .background(c.success),
        )

        /* ── 选项文字（最上层，整格可点） ── */
        Row(Modifier.matchParentSize()) {
            options.forEachIndexed { i, opt ->
                val isOn = i == idx
                // 选中变色 + 字重变化，200ms（规范 ③ 同款节奏）
                val textColor by animateColorAsState(
                    // ink3 在深色主题下压在半透明槽上几乎读不出（截图里「浅色」
                    // 那两个字接近不可见）。提到 ink2 保住可读性，选中态仍靠
                    // 滑块底色 + paper 色文字区分。
                    targetValue = if (isOn) c.paper else c.ink2,
                    animationSpec = tween(BgMotion.TEXT_MS),
                    label = "segTextColor",
                )
                val weight by animateFloatAsState(
                    targetValue = if (isOn) BgMotion.TEXT_WEIGHT_ACTIVE else BgMotion.TEXT_WEIGHT_REST,
                    animationSpec = tween(BgMotion.TEXT_MS),
                    label = "segTextWeight",
                )
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { onSelect(i) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = opt,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        letterSpacing = 0.3.sp,
                        color = textColor,
                        fontWeight = FontWeight(weight.roundToInt()),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
