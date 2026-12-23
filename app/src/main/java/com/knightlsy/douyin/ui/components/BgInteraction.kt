package com.knightlsy.douyin.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import com.knightlsy.douyin.ui.theme.BgMotion
import com.knightlsy.douyin.ui.theme.rememberReducedMotion

/**
 * 按下反馈的统一实现 —— 全 App 唯一一处。
 *
 * ## 为什么要有这个文件
 *
 * 苹果规范 §1 Response 的第一条：**反馈必须发生在手指按下时，不是抬起时**。
 * 之前全仓库有 36 处 `clickable(indication = null)`，意思是「不要涟漪」，
 * 结果连按下缩放也没有了 —— 点任何东西都是零反馈，像在点一张截图。
 *
 * 涟漪确实不该要（玻璃质感里一圈水波纹很出戏），但不能什么都不给。
 * 这里提供的做法是：按下 160ms 压到 0.972，松手 spring 回弹带轻微过冲。
 *
 * ## 两个入口
 *
 * - [Modifier.pressable] —— 一步到位：点击 + 按下缩放。替换 `clickable(indication = null)` 用。
 * - [rememberPressScale] —— 需要自定义时（比如同时要改颜色、画阴影）自己拿 Animatable。
 *
 * ## 为什么返回 Animatable 而不是 Float
 *
 * 缩放值留给 `graphicsLayer` 在 draw 阶段读，压按全程不触发重组。
 * 如果返回 Float，每帧重组一次整个 Composable，列表里会掉帧。
 */

/** 按下缩放的可复用实现。返回的 Animatable 只应该喂给 graphicsLayer。 */
@Composable
fun rememberPressScale(
    interactionSource: InteractionSource,
    pressedScale: Float = BgMotion.BUTTON_PRESS_SCALE,
): Animatable<Float, AnimationVector1D> {
    val pressed by interactionSource.collectIsPressedAsState()
    val reduced = rememberReducedMotion()
    val scale = remember { Animatable(1f) }
    LaunchedEffect(pressed, reduced) {
        val target = if (pressed) pressedScale else 1f
        if (reduced) {
            // 系统要求移除动画：直接到终值，不做过渡
            scale.snapTo(target)
        } else if (pressed) {
            // 按下快（tween），松手慢（spring 回过冲）—— 「按进软胶」的手感
            scale.animateTo(target, BgMotion.pressInSpec())
        } else {
            scale.animateTo(target, BgMotion.pressOutSpec())
        }
    }
    return scale
}

/**
 * 可点击 + 按下缩放，一步到位。
 *
 * 替换原来的 `Modifier.clickable(interactionSource = remember { ... }, indication = null, onClick = ...)`：
 * ```kotlin
 * // 旧
 * .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onTap)
 * // 新
 * .pressable(onClick = onTap)
 * ```
 *
 * [pressedScale] 可以调：列表整卡用 0.985（大面积别缩太狠，会晃），
 * 小图标用 0.94（面积小要缩得明显才看得出）。
 *
 * 无障碍（审查 32）：默认带 [Role.Button]，TalkBack 才能宣布「按钮」；
 * 调用处若已自带更具体的语义（Tab / Checkbox / RadioButton + selected/
 * checked），传 role = null 避免两个 role 在同一节点打架。
 * [enabled] = false 时 clickable 真禁用：不响应点击、不发 pressed
 * （按下缩放不会触发），且语义上宣布为已禁用 —— 不再是「有动画没反应」。
 */
fun Modifier.pressable(
    onClick: () -> Unit,
    enabled: Boolean = true,
    pressedScale: Float = BgMotion.BUTTON_PRESS_SCALE,
    interactionSource: MutableInteractionSource? = null,
    role: Role? = Role.Button,
): Modifier = composed {
    val source = interactionSource ?: remember { MutableInteractionSource() }
    val scale = rememberPressScale(source, pressedScale)
    this
        .graphicsLayer {
            scaleX = scale.value
            scaleY = scale.value
        }
        .clickable(
            interactionSource = source,
            indication = null,
            enabled = enabled,
            role = role,
            onClick = onClick,
        )
}

/**
 * 只响应按下、不绑点击的版本。
 *
 * 用在「父容器已经有 clickable」或者「按压态由手势自己算」的地方
 * （比如 Tab、拖拽把手），避免嵌套两个 clickable 抢事件。
 */
fun Modifier.pressFeedbackOnly(
    interactionSource: MutableInteractionSource,
    pressedScale: Float = BgMotion.BUTTON_PRESS_SCALE,
): Modifier = composed {
    val scale = rememberPressScale(interactionSource, pressedScale)
    this.graphicsLayer {
        scaleX = scale.value
        scaleY = scale.value
    }
}

/**
 * 长按才出现的额外反馈用的最小位移。列表里长按不要给缩放，给一点下沉更稳。
 * （保留给后续用，当前没有调用方，删掉不影响功能）
 */
internal fun Modifier.pressSink(depth: Float): Modifier =
    graphicsLayer { translationY = depth }
