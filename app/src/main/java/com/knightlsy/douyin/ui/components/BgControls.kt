package com.knightlsy.douyin.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.knightlsy.douyin.ui.theme.BgMotion
import com.knightlsy.douyin.ui.theme.BgRadius
import com.knightlsy.douyin.ui.theme.BgSpace
import com.knightlsy.douyin.ui.theme.LocalBgColors
import com.knightlsy.douyin.ui.theme.rememberReducedMotion
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.shape.CircleShape
import com.knightlsy.douyin.ui.theme.REDUCED_MOTION_MS

/* ═══════════════════════════════════════════════════════
   细线
   ═══════════════════════════════════════════════════════ */

/** 1dp 细线。整个应用的分隔只用它，不用卡片阴影与浮起。 */
@Composable
fun BgHair(
    modifier: Modifier = Modifier,
    color: Color = LocalBgColors.current.hair,
) {
    Box(modifier.fillMaxWidth().height(BgSpace.hair).background(color))
}

/* ═══════════════════════════════════════════════════════
   细线进度条
   ═══════════════════════════════════════════════════════ */

/**
 * 胶囊进度条（默认 6dp，样机 .prog）。
 *
 * 取代旧版的圆环进度：圆环直径通常 48–54dp，在任务卡里要占掉整整一行；
 * 一根细线横着走只占 2dp，同样的信息量，省一半高度，而且一眼能看出还剩多少。
 *
 * 进度用 animateFloatAsState 补间，下载中频繁更新时不会一跳一跳。
 *
 * @param progress 0f..1f
 * @param indeterminate true 时显示一条来回扫动的线（用于解析中这种无进度场景）
 */
@Composable
fun BgProgressLine(
    progress: Float,
    modifier: Modifier = Modifier,
    color: Color = LocalBgColors.current.accent,
    trackColor: Color = LocalBgColors.current.hair,
    height: Dp = 6.dp,
) {
    // spring 而不是 tween：下载进度的回调不均匀（一次几十 KB、一次几 MB），
    // 固定时长的线性补间在这种频率下会显成一跳一跳；spring 自带速度延续，
    // 密集更新时平滑接上，稀疏更新时轻微过冲再回落（超出部分被外层 clip 吃掉）
    val animated by animateFloatAsState(
        targetValue = progress.coerceIn(0f, 1f),
        animationSpec = BgMotion.progressSpring(),
        label = "bgProgress",
    )
    Box(
        modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(50))
            .background(trackColor)
    ) {
        Box(
            Modifier
                .fillMaxWidth(fraction = animated)
                .height(height)
                .background(color)
        )
    }
}

/* ═══════════════════════════════════════════════════════
   方角勾选
   ═══════════════════════════════════════════════════════ */

/**
 * 勾选框弹簧：直接用 theme 层 token [BgMotion.checkSpring]。
 *
 * 改前：调用处用 liquidSpring 裸参数覆盖 dampingRatio = 1f —— theme 层
 * checkSpring 默认还是 0.50 强弹档时的补丁。现在工厂已修正为临界阻尼
 * （apple-design §4：勾选是点击触发、没有动量，强弹过冲属于装饰性弹跳），
 * 本地覆盖换成 token，改手感只动 BgMotion 一处。
 */
private val CheckCornerSpec = BgMotion.checkSpring<Dp>()
private val CheckScaleSpec = BgMotion.checkSpring<Float>()

/**
 * 方角勾选框（选中时方→圆）。
 *
 * Material 的 Checkbox 是 18dp 圆角 + 40dp 触摸区。这里视觉 17dp 方角，
 * 但外层用 44dp 的透明触摸区包住 —— 视觉不变，可点面积达标。
 *
 * 动效（规范 ⑤）：圆角 9dp→50%（方形变圆）、背景 透明→强调绿、
 * 勾号 scale(0)→scale(1)。形变（圆角/勾号缩放）走临界阻尼 spring
 * （apple-design §4：点击无动量，过冲属于装饰性弹跳），弹簧参数取自
 * theme 层 token [BgMotion.checkSpring]；reduced-motion 时形变 snapTo
 * 终值（§14），颜色过渡保留 tween（非位移，§14 允许）。
 *
 * 按下反馈走 [Modifier.pressable]（pointer-down 即缩放，不裸 clickable）。
 *
 * @param overlay true 表示叠在图片上（需要半透明白边，否则深色图上会消失）
 */
@Composable
fun BgCheckBox(
    checked: Boolean,
    modifier: Modifier = Modifier,
    overlay: Boolean = false,
    enabled: Boolean = true,
    // 图集格子右上角叠加时传 40dp：320dp 屏格子约 86dp，44dp 热区占近半宽，
    // 点图看大图落在右上半区会误触勾选（布局审查 L16）。列表行内仍用 44dp 标准。
    touchSize: Dp = 44.dp,
    onToggle: () -> Unit,
) {
    val c = LocalBgColors.current
    val reduced = rememberReducedMotion()
    // 圆角：规范写「9dp → 50%」。17dp 的框上 9dp 圆角正好被钳到一半尺寸
    // （即 50% 圆），所以选中目标取 9dp、非选中保持现行方角 r1，视觉即「方形变圆」
    //
    // reduced-motion（apple-design §14）：改前无论系统设置如何圆角都走 spring
    // 过渡 —— 方→圆是形变（位移类），reduced 时必须直达终值，不能只缩短时长。
    // 这里改用 snap()：一步到位；底色/描边的颜色过渡保留（非位移，§14 允许）。
    val corner by animateDpAsState(
        targetValue = if (checked) BgMotion.CHECK_CORNER_ROUND else BgRadius.r1,
        animationSpec = if (reduced) snap<Dp>() else CheckCornerSpec,
        label = "bgCheckCorner",
    )
    // 勾号 scale(0)→scale(1)。remember 捕获初值：首帧已选中的不播「弹出」
    //
    // reduced-motion（apple-design §14）：改前勾号缩放没有适配 —— scale 是
    // 形变，系统「移除动画」开启时必须 snapTo 终值，不能 animateTo。
    val checkScale = remember { Animatable(if (checked) 1f else 0f) }
    LaunchedEffect(checked, reduced) {
        val target = if (checked) 1f else 0f
        if (reduced) {
            checkScale.snapTo(target)
        } else {
            checkScale.animateTo(target, CheckScaleSpec)
        }
    }
    // 颜色补间走 CHECK_MS，和形变同步起落，避免「形状到了颜色还没到」的生硬切换。
    // 选中底色用黑白主色（样机 .ck.sel）；绿只表示状态，不表示选中
    val fillColor by animateColorAsState(
        targetValue = when {
            checked -> c.accent
            overlay -> Color.Black.copy(alpha = 0.35f)
            else -> Color.Transparent
        },
        animationSpec = tween(BgMotion.CHECK_MS),
        label = "bgCheckFill",
    )
    val edgeColor by animateColorAsState(
        targetValue = when {
            checked -> c.accent
            overlay -> Color.White.copy(alpha = 0.85f)
            else -> c.hair
        },
        animationSpec = tween(BgMotion.CHECK_MS),
        label = "bgCheckEdge",
    )
    val shape = RoundedCornerShape(corner)
    Box(
        modifier
            .size(touchSize)
            // 无障碍（审查 32）：宣布为复选框 + 已勾选/未勾选 + 禁用态；
            // role 交给这里，pressable 传 null 避免 Button role 覆盖
            .semantics(mergeDescendants = true) {
                role = Role.Checkbox
                toggleableState = ToggleableState(checked)
                if (!enabled) disabled()
            }
            // 按下反馈（apple-design §1）：pointer-down 即缩放，走共享实现；
            // disabled 由 pressable 的 enabled 直接关掉点击与按下反馈
            .pressable(onClick = onToggle, enabled = enabled, role = null)
            .alpha(if (enabled) 1f else 0.55f),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(17.dp)
                .clip(shape)
                .background(fillColor)
                .border(BorderStroke(1.2.dp, edgeColor), shape),
            contentAlignment = Alignment.Center,
        ) {
            // 勾号常驻组合树（scale 0 即不可见），否则取消选中时没有「缩回去」的过程。
            // 向量绘制而非「✓」字符（审查第三档图标混用）：字符勾的粗细/基线
            // 随字体走，和 Material 图标并排不一致；Canvas 路径粗细可控。
            val checkColor = c.accentInk
            Canvas(
                Modifier
                    .size(11.dp)
                    .graphicsLayer {
                        // 形变走 graphicsLayer（draw 阶段），不触发 measure/layout
                        scaleX = checkScale.value
                        scaleY = checkScale.value
                    }
            ) {
                val path = Path().apply {
                    moveTo(size.width * 0.08f, size.height * 0.55f)
                    lineTo(size.width * 0.38f, size.height * 0.85f)
                    lineTo(size.width * 0.92f, size.height * 0.15f)
                }
                drawPath(
                    path = path,
                    color = checkColor,
                    style = Stroke(
                        width = 1.8.dp.toPx(),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    ),
                )
            }
        }
    }
}

/* ═══════════════════════════════════════════════════════
   分段控件
   ═══════════════════════════════════════════════════════ */

// 旧版泛型 BgSegmented（一格反色的「印刷表格」）已删除：全仓库零调用者，
// 且功能不全（无滑块、无动效）。带拖尾滑块的正式版见 BgSegmented.kt
// —— API 改为 (options: List<String>, selectedIndex: Int, onSelect: (Int) -> Unit)。

/* ═══════════════════════════════════════════════════════
   按钮
   ═══════════════════════════════════════════════════════ */

// 按压缩放走共享实现 BgInteraction.rememberPressScale（本文件原来的私有副本已删）：
// 同一曲线、同一交互源消费方式，且自带 reduced-motion 直达终值的适配。
// 按下 160ms tween 直压到 0.972（快、无迟滞），松手 spring 回弹
// ——「按下快、松手慢」才有按进软胶的手感。
//
// 注意：返回 Animatable 而不是 Float —— 缩放值留给 graphicsLayer 在 draw
// 阶段读，压按全程不触发每帧重组。

/**
 * 内阴影：沿圆角边框向内描一圈半透明黑。
 *
 * 液态玻璃受压时边缘先暗下去，和缩放一起形成「按进软胶」的深度感。
 * 用 drawBehind 而不是 elevation —— elevation 是外投影，玻璃要的是内暗边。
 * [shadowAlpha] 由调用处用 BgMotion.BUTTON_SHADOW_REST/PRESSED 补间。
 */
private fun Modifier.bgInnerShadow(shadowAlpha: Float): Modifier = drawBehind {
    val stroke = BgMotion.BUTTON_SHADOW_STROKE.toPx()
    drawRoundRect(
        color = Color.Black.copy(alpha = shadowAlpha),
        topLeft = Offset(stroke / 2f, stroke / 2f),
        size = Size(size.width - stroke, size.height - stroke),
        cornerRadius = CornerRadius(BgRadius.r2.toPx()),
        style = Stroke(width = stroke),
    )
}

/**
 * 主按钮。黑底白字（深色反之），大圆角。
 * 全屏里最多出现一次 —— 黑白主色是「主行动」的信号，出现两次就失效。
 *
 * 液态玻璃动效（规范 ④）：按下 scale .972 + 内阴影加深，松手 spring 回弹；
 * 另有一条 420ms 的斜向高光每次按下从左扫到右（一次性，不循环）。
 */
@Composable
fun BgPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    height: Dp = 48.dp,
    /** 加载中：转圈 + [loadingText]，期间不可点击，底色降为 hair。 */
    loading: Boolean = false,
    loadingText: String = "处理中",
) {
    val c = LocalBgColors.current
    // interactionSource 提出来共享：clickable 消费按下事件，动画层读同一个源
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale = rememberPressScale(interactionSource)
    // 内阴影透明度补间：160ms 加深，短动画走组合阶段即可
    val shadowAlpha by animateFloatAsState(
        targetValue = if (pressed) BgMotion.BUTTON_SHADOW_PRESSED else BgMotion.BUTTON_SHADOW_REST,
        animationSpec = BgMotion.pressInSpec(),
        label = "primaryShadow",
    )
    // 高光扫过：每次按下从 0 跑到 1，一次性动画（省电，也不干扰阅读）
    //
    // reduced-motion（apple-design §14）：改前系统「移除动画」开启时扫过照播
    // —— 它是纯装饰的空间位移，reduced 时应直接跳过而不是缩短时长。
    // snapTo(1f) 即终值：draw 阶段只在 0 < f < 1 时画高光，等于整个不画。
    val sweep = remember { Animatable(0f) }
    val reduced = rememberReducedMotion()
    LaunchedEffect(pressed, reduced) {
        if (!pressed) return@LaunchedEffect
        if (reduced) {
            sweep.snapTo(1f)
        } else {
            sweep.snapTo(0f)
            sweep.animateTo(1f, BgMotion.highlightSweepSpec())
        }
    }
    Box(
        modifier
            .fillMaxWidth()
            // heightIn 而非固定 height（审查 33）：fontScale 1.3× 时文字
            // 能把按钮撑高，不贴边裁切；常态仍是 height
            .heightIn(min = height)
            .graphicsLayer {
                // 形变走 graphicsLayer（draw 阶段），不触发 measure/layout
                scaleX = scale.value
                scaleY = scale.value
            }
            .clip(RoundedCornerShape(BgRadius.r2))
            // 禁用态用「淡化的主色」而不是 hair 灰：
            // 灰块看起来像「这个按钮本来就是灰的」，用户不知道它是主操作。
            .background(
                when {
                    loading -> c.hair
                    enabled -> c.accent
                    else -> c.accent.copy(alpha = 0.30f)
                }
            )
            // 禁用/加载中不画内阴影：底是 hair 时内阴影会变成一圈深边，看起来像脏边
            .bgInnerShadow(if (enabled && !loading) shadowAlpha else 0f)
            .drawWithContent {
                drawContent()
                // 斜向白渐变带从左到右扫过；读 sweep.value 在 draw 阶段，不触发重组
                val f = sweep.value
                if (f > 0f && f < 1f) {
                    val band = size.width * BgMotion.BUTTON_HIGHLIGHT_WIDTH
                    val x = -band + (size.width + band) * f
                    drawRoundRect(
                        brush = Brush.linearGradient(
                            colors = listOf(
                                Color.Transparent,
                                Color.White.copy(alpha = BgMotion.BUTTON_HIGHLIGHT_ALPHA),
                                Color.Transparent,
                            ),
                            start = Offset(x, 0f),
                            end = Offset(x + band, size.height),
                        ),
                        cornerRadius = CornerRadius(BgRadius.r2.toPx()),
                    )
                }
            }
            // 禁用/加载也保留 clickable 节点（enabled=false）：TalkBack 能
            // 找到这个按钮并宣布已禁用，而不是它从无障碍树里消失（审查 32）；
            // disabled 时不发 pressed，按下缩放/高光都不会触发
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled && !loading,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (loading) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 1.5.dp,
                    color = c.ink3,
                )
                Spacer(Modifier.width(9.dp))
                Text(
                    text = loadingText,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = c.ink2,
                )
            }
        } else {
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge,
                // 禁用态底是 30% 淡主色，主色字在上面看不清，改用次级文字色
                color = if (enabled) c.accentInk else c.ink2,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * 次级按钮。只有一圈细线，无边无影。
 *
 * 按压反馈与主按钮共享同一组曲线（规范 ④），但不加高光扫过
 * —— 高光是主 CTA 的专属信号，次级按钮也发光会稀释它。
 */
@Composable
fun BgGhostButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    // 触控目标下限（apple-design §10 / BgMotion.TOUCH_HEIGHT_MIN）：42dp 差 2dp 不达标
    height: Dp = BgMotion.TOUCH_HEIGHT_MIN,
    color: Color = LocalBgColors.current.ink2,
) {
    val c = LocalBgColors.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    // 共享按压缩放实现（BgInteraction），自带 reduced-motion 适配
    val scale = rememberPressScale(interactionSource, BgMotion.BUTTON_PRESS_SCALE)
    val shadowAlpha by animateFloatAsState(
        targetValue = if (pressed) BgMotion.BUTTON_SHADOW_PRESSED else BgMotion.BUTTON_SHADOW_REST,
        animationSpec = BgMotion.pressInSpec(),
        label = "ghostShadow",
    )
    Box(
        modifier
            .heightIn(min = height)
            .graphicsLayer {
                // 形变走 graphicsLayer（draw 阶段），不触发 measure/layout
                scaleX = scale.value
                scaleY = scale.value
            }
            .clip(RoundedCornerShape(50))
            .border(BorderStroke(1.dp, c.hair), RoundedCornerShape(50))
            .alpha(if (enabled) 1f else 0.55f)
            // 同主按钮：禁用保留节点 + Role.Button + 真禁用反馈（审查 32）；
            // 内阴影在禁用时关掉，避免灰底上一圈深边像脏边
            .bgInnerShadow(if (enabled) shadowAlpha else 0f)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            // 横向 padding 15->10 + 允许折 2 行（布局审查 L7）：320dp/fontScale 1.3
            // 下「粘贴并解析」等长文案单行省略会截掉关键动词；heightIn(min) 已在，
            // 折行只把按钮撑高，内部只有 Text、无 fill 链，不会撑爆父容器。
            .padding(horizontal = 10.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            fontFamily = FontFamily.SansSerif,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = color,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/* ═══════════════════════════════════════════════════════
   警告 / 说明条
   ═══════════════════════════════════════════════════════ */

/**
 * 左侧竖线式的提示条。
 *
 * 取代旧版的 Card + 图标 + 两行文字 —— 那种要占固定高度。
 * 这里缺几项就列几条，高度随内容走。
 *
 * @param critical true 用红色竖线（真问题），false 用细线色（提示性质）
 */
@Composable
fun BgWarn(
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    critical: Boolean = true,
    actionText: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val c = LocalBgColors.current
    Row(
        modifier
            .fillMaxWidth()
            // 竖线随内容长高（布局审查 L23）：IntrinsicSize.Min 让 Row 高度由
            // 右侧文字决定，竖线 fillMaxHeight 填满，不再固定 18/32/44dp 短一截。
            .height(IntrinsicSize.Min)
            .clip(RoundedCornerShape(BgRadius.r2))
            .background(if (critical) c.danger.copy(alpha = 0.07f) else c.raise)
            .then(
                if (onAction != null) {
                    // 按下反馈（apple-design §1）：pointer-down 即缩放，走共享实现
                    Modifier.pressable(onClick = onAction)
                } else Modifier
            )
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        Box(
            Modifier
                .width(2.dp)
                .fillMaxHeight()
                .background(if (critical) c.danger else c.hair)
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = c.ink,
            )
            if (body.isNotBlank()) {
                Spacer(Modifier.height(3.dp))
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodySmall,
                    color = c.ink2,
                )
            }
            if (actionText != null) {
                Spacer(Modifier.height(5.dp))
                Text(
                    text = actionText,
                    fontFamily = FontFamily.SansSerif,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = c.ink,
                )
            }
        }
    }
}

/* ═══════════════════════════⚠═══════════════════════════
   等宽标签
   ═══════════════════════════════════════════════════════ */

/**
 * 一切小标签的统一样式入口。调用方负责 .uppercase()。
 *
 * [size] 是 Float（sp），不做 Int 截断 —— 之前 `size: Int = 9.5f.toInt()`
 * 把设计值 9.5sp 在编译期静默砍成 9sp，参数与实际渲染对不上（apple-design §16 Craft：
 * 每个值都应是能自我辩护的刻意选择）。
 */
@Composable
fun BgMonoLabel(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = LocalBgColors.current.ink3,
    size: Float = 10.5f,
    tracking: Float = 1.6f,
    maxLines: Int = Int.MAX_VALUE,
) {
    Text(
        text = text,
        modifier = modifier,
        fontFamily = FontFamily.Monospace,
        // 元信息字号下限 10.5sp（审查 33）：调用处传更小也钳到下限
        fontSize = size.coerceAtLeast(10.5f).sp,
        letterSpacing = tracking.sp,
        color = color,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

/* ═══════════════════════════════════════════════════════
   分组小标题
   ═══════════════════════════════════════════════════════ */

/** 小节标题（17sp / 800）+ 可选灰后缀。用于各页分组。 */
@Composable
fun BgSectionLabel(
    text: String,
    modifier: Modifier = Modifier,
    accent: String? = null,
) {
    val c = LocalBgColors.current
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        // 中文用小节标题的字重和字号 —— 它是这一段的标题，要能一眼抓到。
        // 之前是 9.5sp 等宽 + 字距 1.6，比正文小还撑散了，读起来像水印。
        // 等宽字体只留给英文标签和数字：中文笔画密度高，等宽字面窄，纯粹是自找难读。
        Text(
            text = text,
            fontFamily = FontFamily.SansSerif,
            fontSize = 17.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = (-0.2).sp,
            color = c.ink,
        )
        if (accent != null) {
            Spacer(Modifier.width(7.dp))
            Text(
                text = accent,
                fontFamily = FontFamily.SansSerif,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.sp,
                color = c.ink3,
            )
        }
    }
}

/* ═══════════════════════════════════════════════════════
   状态点
   ═══════════════════════════════════════════════════════ */


/* ═══════════════════════════════════════════════════════
   开关（样机 .switch：50×30 胶囊，开 = 绿）
   ═══════════════════════════════════════════════════════ */

/**
 * 开关。开启绿 #22B573（绿在此是「状态」语义），关闭中性灰；
 * 滑钮白圆，位移走临界阻尼 spring，可中途反向续接。
 */
@Composable
fun BgSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val c = LocalBgColors.current
    val reduced = rememberReducedMotion()
    val trackColor by animateColorAsState(
        targetValue = if (checked) c.success else c.ink.copy(alpha = 0.22f),
        animationSpec = tween(BgMotion.SWITCH_TRACK_MS),
        label = "bgSwitchTrack",
    )
    val knobX by animateDpAsState(
        targetValue = if (checked) 23.dp else 3.dp,
        animationSpec = if (reduced) snap<Dp>() else BgMotion.liquidSpring(),
        label = "bgSwitchKnob",
    )
    Box(
        modifier
            .size(width = 50.dp, height = 30.dp)
            .alpha(if (enabled) 1f else 0.45f)
            .semantics(mergeDescendants = true) {
                role = Role.Switch
                toggleableState = ToggleableState(checked)
                if (!enabled) disabled()
            }
            .pressable(
                onClick = { onCheckedChange(!checked) },
                enabled = enabled,
                pressedScale = 0.96f,
                role = null,
            )
            .clip(CircleShape)
            .background(trackColor),
    ) {
        Box(
            Modifier
                .offset(x = knobX, y = 3.dp)
                .size(24.dp)
                .clip(CircleShape)
                .background(Color.White)
                .border(1.dp, Color.Black.copy(alpha = 0.06f), CircleShape),
        )
    }
}

/* ═══════════════════════════════════════════════════════
   平滑展开 / 收起
   ═══════════════════════════════════════════════════════ */

/**
 * 展开/收起的统一实现：expandVertically（临界阻尼 spring）+ fadeIn，
 * 收起 shrinkVertically + fadeOut，进出同一条路径。
 * 子项依次浮现由调用方在内容里加 staggered delay 的 AnimatedVisibility
 * 或 animateItem 实现；这里只管容器高度与透明度。
 * reduced-motion 时去掉高度位移，只留 ≤80ms 透明度。
 */
@Composable
fun BgDisclosure(
    visible: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val reduced = rememberReducedMotion()
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = if (reduced) {
            fadeIn(tween(REDUCED_MOTION_MS))
        } else {
            expandVertically(BgMotion.liquidSpring()) + fadeIn(tween(BgMotion.ENTER_MS))
        },
        exit = if (reduced) {
            fadeOut(tween(REDUCED_MOTION_MS))
        } else {
            shrinkVertically(BgMotion.liquidSpring()) + fadeOut(tween(BgMotion.EXIT_MS))
        },
    ) {
        content()
    }
}
