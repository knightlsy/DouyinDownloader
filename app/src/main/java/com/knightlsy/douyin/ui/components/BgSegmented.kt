package com.knightlsy.douyin.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.knightlsy.douyin.ui.theme.BgMotion
import com.knightlsy.douyin.ui.theme.BgRadius
import com.knightlsy.douyin.ui.theme.BgSpace
import com.knightlsy.douyin.ui.theme.LocalBgColors
import com.knightlsy.douyin.ui.theme.rememberReducedMotion
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * 分段滑块主体弹簧：直接用 theme 层 token [BgMotion.segBodySpring]。
 *
 * 改前：调用处用 liquidSpring 裸参数覆盖 dampingRatio = 1f —— 那是因为 theme
 * 层工厂默认还是 0.72 过冲档时的补丁。现在 segBodySpring 已修正为临界阻尼
 * （apple-design §4：点选无动量，默认不过冲），本地覆盖就是重复 token 的工作，
 * 换回 token，改手感只动 BgMotion 一处。
 *
 * 可打断性（apple-design §3）：滑块位移走 Animatable.animateTo —— 它恒从
 * 当前「展示值」起算并保留当前速度，快速连点重定向时不会刹停归零，无需额外处理。
 */
private val SegMoveSpec = BgMotion.segBodySpring<Float>()

/**
 * 带拖尾滑块的段控件（规范 ①：拖尾型液体）。
 *
 * 三条动画同时跑，形成「前缘冲出、后缘收拢」的拉丝感：
 *  - 主体位移（spring 从当前值续接）
 *  - 宽度 1 → 1.22× → 1（两段 spring：先冲到峰值再回落）
 *  - 圆角 12 → 17 → 12dp（同上两段，与宽度同步膨胀再收）
 *
 * 形变全部走 graphicsLayer（translationX / scaleX，draw 阶段），
 * 不用 animateContentSize —— 后者每帧触发 measure/layout 会掉帧。
 *
 * 颜色语义：选中 = 绿（[com.knightlsy.douyin.ui.theme.BgColors.success]），
 * 橙只留给主 CTA，一色一义。
 *
 * @param selectedIndex 当前选中下标（越界会被钳回合法区间）
 * @param onSelect 点击某段时回调其下标
 * @param enabled false 时整组真禁用：不响应点击、无按下反馈、语义宣布
 *   已禁用（审查 32）。调用处不要再靠「吞掉回调」装禁用 —— 那样点灰色
 *   段仍有按压动画，用户以为卡了。
 */
@Composable
fun BgSegmented(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val c = LocalBgColors.current

    // 空选项：只留一个占位壳，避免除以 0 的段宽
    if (options.isEmpty()) {
        Box(
            modifier
                .heightIn(min = BgMotion.TOUCH_HEIGHT_MIN)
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
    val reduced = rememberReducedMotion()

    LaunchedEffect(idx) {
        // 首帧直接就位：不播「凭空拉一下」的入场动画
        if (!started) {
            started = true
            return@LaunchedEffect
        }
        movingRight = idx >= bodyX.value
        if (reduced) {
            // 系统要求移除动画：三个值直接就位，不播过渡
            bodyX.snapTo(idx.toFloat())
            stretch.snapTo(1f)
            radius.snapTo(BgMotion.SEG_RADIUS_REST.value)
            return@LaunchedEffect
        }
        // 主体：位移 + 拉伸 + 圆角三条动画同时跑（规范 ①）
        launch { bodyX.animateTo(idx.toFloat(), SegMoveSpec) }
        /* 拉伸 / 圆角：两段 spring（冲到峰值 → 回落），替代原来的
         * snapTo + keyframes，原因有三：
         *  1. 原来的 snapTo(1f)/snapTo(rest) 把上一轮中断中的动画硬复位到
         *     逻辑起点 —— 快速连点时若 stretch 正在 1.15× 附近，新一帧内
         *     宽度瞬间塌回 1.0，肉眼可见的一帧硬跳（apple-design §3：
         *     必须从当前「展示值」续接，禁止跳到逻辑值）。
         *  2. keyframes 是固定时长脚本，被新一轮打断时从头重播、速度归零，
         *     无法抓取反向；spring 的 animateTo 天然从当前值续接，中断无跳变，
         *     且与主体位移共用 SegMoveSpec，节奏完全同步。
         *  3. 两段式保留「前缘冲出后收拢」的节奏；原 keyframes 的 1.07 中继
         *     本就是回落段的中间形态，并入回落段即可，不需要单独表达。
         */
        launch {
            stretch.animateTo(BgMotion.SEG_STRETCH, SegMoveSpec)
            stretch.animateTo(1f, SegMoveSpec)
        }
        launch {
            radius.animateTo(BgMotion.SEG_RADIUS_PEAK.value, SegMoveSpec)
            radius.animateTo(BgMotion.SEG_RADIUS_REST.value, SegMoveSpec)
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

    // 容器高由字号推导（布局审查 L19）：原来 heightIn(min) + 内部 matchParentSize/
    // fillMaxHeight 链，文字不驱动长高，大字体下 pill 固定高与文字脱节。
    // 这里算出确定高度再固定（不是 heightIn）：内部 fill 链被固定高框住，
    // 不会撑满父容器（Tab 事故同类排查）；fontScale 越大容器与 pill 同步长高。
    val containerHeight = maxOf(
        BgMotion.TOUCH_HEIGHT_MIN,
        with(LocalDensity.current) { 12.sp.toDp() } * 1.45f + 12.dp,
    )
    BoxWithConstraints(
        modifier
            .height(containerHeight)
            .alpha(if (enabled) 1f else 0.55f)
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
        val pillH = containerHeight - BgMotion.SEG_PILL_INSET * 2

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
                        // 无障碍（审查 32）：单选组语义 + 选中态 + 禁用态，
                        // TalkBack 能读出「深色，已选中」而不是只读文字
                        .semantics(mergeDescendants = true) {
                            role = Role.RadioButton
                            selected = isOn
                            if (!enabled) disabled()
                        }
                        // 按下反馈（apple-design §1）：pointer-down 即缩放，
                        // 走共享实现（BgInteraction.pressable），不再 indication = null 裸 clickable；
                        // enabled=false 时点击与按下反馈一起关掉
                        .pressable(
                            onClick = { onSelect(i) },
                            enabled = enabled,
                            role = null,
                        )
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = opt,
                        // 中文不用 mono（审查 33，与 CjkTabLabel 同结论）；
                        // 10sp 提到 12sp，元信息下限之上
                        fontFamily = FontFamily.SansSerif,
                        fontSize = 12.sp,
                        letterSpacing = 0.sp,
                        color = textColor,
                        fontWeight = FontWeight(weight.roundToInt()),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
