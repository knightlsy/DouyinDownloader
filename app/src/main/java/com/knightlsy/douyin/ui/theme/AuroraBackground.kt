package com.knightlsy.douyin.ui.theme

import android.content.ContextWrapper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import kotlin.math.PI
import kotlin.math.sin

/**
 * 模糊玻璃 + 流动光晕背景。
 *
 * 结构：底色（paper）之上 4 团大半径径向渐变光晕缓慢漂移，再盖一层
 * 半透明 paper「玻璃」把光晕压进雾里。模糊感靠渐变柔边 + 玻璃层实现，
 * 不用全屏 RenderEffect 模糊（API 31+ 才有且每帧全屏模糊功耗高，
 * 柔边渐变在所有版本上视觉等价、成本只有 4 次径向填充）。
 *
 * 深浅两套独立参数（颜色 / 透明度 / 漂移路径 / 周期都不同），同色相同族：
 *  - 浅色粉彩：蜜桃橙 / 雾蓝 / 薄荷（高明度低饱和），Multiply 叠加；
 *  - 深色深邃：熔橙 / 钴蓝 / 翡翠（低明度高饱和），Screen 发光。
 * 一眼是同一套光效的昼夜两面，不是换配色。
 * 切换时读主题的单一进度 mix 在两套参数间插值，单遍 Normal 绘制、
 * 颜色/透明度直接插值——双遍 Multiply/Screen 交叉淡化会画出硬边大圆，已弃用。
 *
 * 流动：位置是多频正弦组合（主频周期 7.5–9s，位移跨大半屏，
 * 肉眼明确看出实时流动；叠加慢频漂移与色相 A→B 缓变，轨迹不机械往复）。
 * 相位种子取墙钟，每次打开、不同时段光晕构图都不同。
 *
 * 功耗：帧率节流到约 24fps（光晕慢速运动足够）；时间状态只在 drawBehind
 * 里读，重绘不触发重组，列表滚动不受影响；切后台暂停；系统减少动态
 * （动画时长缩放 = 0）时静止在种子构图。
 */

/** 单团光晕在一种模式下的参数。位置/振幅为屏宽高比例，半径为短边比例。 */
private data class AuroraBlob(
    val baseX: Float,
    val baseY: Float,
    val ampX: Float,
    val ampY: Float,
    val periodX: Float, // 秒
    val periodY: Float,
    val phase: Float,
    val radius: Float,
    val breathePeriod: Float,
)

// 4 个光晕槽位（几何），颜色由用户配置（1–4 色）逐槽取用
private val Blobs = listOf(
    AuroraBlob(0.18f, 0.12f, 0.30f, 0.20f, 8f, 9f, 0.0f, 0.95f, 6f),
    AuroraBlob(0.86f, 0.36f, 0.28f, 0.26f, 8.5f, 7.5f, 2.1f, 1.05f, 6.5f),
    AuroraBlob(0.30f, 0.88f, 0.32f, 0.18f, 9f, 8f, 4.2f, 0.85f, 5.5f),
    AuroraBlob(0.82f, 0.90f, 0.26f, 0.22f, 7.5f, 8.5f, 1.2f, 0.80f, 6f),
)

// Normal 混合（非 Multiply/Screen）：透明度按直接叠加调低，避免色块感
private val LightAlphas = listOf(0.52f, 0.48f, 0.44f, 0.42f)
private val DarkAlphas = listOf(0.38f, 0.40f, 0.34f, 0.36f)

/** 玻璃层不透明度：浅色压雾更重保对比度，深色轻压保发光感。 */
private const val VEIL_ALPHA_LIGHT = 0.44f
private const val VEIL_ALPHA_DARK = 0.34f

/** 帧间隔下限（ms）：约 24fps。光晕慢速漂移，24fps 与 30fps 肉眼无差，省电优先。 */
private const val FRAME_MS = 42L

private fun lerpF(a: Float, b: Float, t: Float): Float = a + (b - a) * t

/**
 * 光晕背景层。铺满父容器，绘制在底色之上、内容之下。
 *
 * @param mixProvider 主题过渡进度（0 浅 / 1 深），只在 draw 阶段读，
 *   过渡每帧不触发重组；与全界面颜色同一 spring
 */
@Composable
fun AuroraBackground(
    mixProvider: () -> Float,
    modifier: Modifier = Modifier,
    config: AuroraConfig = AuroraConfig(),
) {
    val reducedMotion = rememberReducedMotion()
    val context = LocalContext.current

    // 相位种子取墙钟：不同时段打开，构图不同（随时间变动）
    val seed = remember { (System.currentTimeMillis() / 1000L % 3600L).toFloat() }
    val timeSec = remember { mutableFloatStateOf(seed) }

    // 切后台暂停：帧循环只在 RESUMED 时跑
    var resumed by remember { mutableStateOf(true) }
    val lifecycleOwner = remember(context) {
        generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<LifecycleOwner>()
            .firstOrNull()
    }
    DisposableEffect(lifecycleOwner) {
        val owner = lifecycleOwner
        if (owner == null) {
            onDispose { }
        } else {
            resumed = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> resumed = true
                    Lifecycle.Event.ON_PAUSE -> resumed = false
                    else -> Unit
                }
            }
            owner.lifecycle.addObserver(observer)
            onDispose { owner.lifecycle.removeObserver(observer) }
        }
    }

    LaunchedEffect(resumed, reducedMotion, config.speed) {
        if (!resumed || reducedMotion || config.speed <= 0f) return@LaunchedEffect
        var last = -1L
        while (true) {
            withFrameMillis { frameMs ->
                if (last >= 0L && frameMs - last >= FRAME_MS) {
                    // dt 钳制：卡顿/回前台后不跳变
                    val dt = ((frameMs - last).coerceAtMost(100L)) / 1000f
                    // 主题过渡期间暂停漂移：少一层每帧变化，防卡顿
                    val m = mixProvider()
                    if (m <= 0.001f || m >= 0.999f) {
                        timeSec.floatValue += dt * config.speed
                    }
                    last = frameMs
                } else if (last < 0L) {
                    last = frameMs
                }
            }
        }
    }

    Box(
        modifier
            .fillMaxSize()
            .drawBehind {
                // 只在 draw 阶段读时间与 mix：重绘不重组，滚动不卡
                val t = timeSec.floatValue
                val mix = mixProvider().coerceIn(0f, 1f)
                if (config.lightColors.isEmpty() || config.darkColors.isEmpty()) {
                    return@drawBehind
                }
                val count = maxOf(config.lightColors.size, config.darkColors.size)
                    .coerceIn(1, 4)
                // 单遍 Normal 绘制：颜色/透明度随 mix 直接插值。
                // 禁止 Multiply/Screen 双遍交叉淡化——会画出硬边大圆。
                for (i in 0 until count) {
                    val b = Blobs[i]
                    val wx = (2.0 * PI / b.periodX).toFloat()
                    val wy = (2.0 * PI / b.periodY).toFloat()
                    val x = b.baseX + b.ampX * (
                        0.65f * sin(wx * t + b.phase) +
                            0.35f * sin(wx * 0.37f * t + b.phase * 1.7f)
                        )
                    val y = b.baseY + b.ampY * (
                        0.65f * sin(wy * t + b.phase * 1.3f) +
                            0.35f * sin(wy * 0.41f * t + b.phase)
                        )
                    val breathe = 1f + 0.12f *
                        sin((2.0 * PI / b.breathePeriod).toFloat() * t + b.phase * 2.0f)
                    val radius = size.minDimension * b.radius * breathe
                    val center = Offset(size.width * x, size.height * y)
                    val light = config.lightColors[i % config.lightColors.size]
                    val dark = config.darkColors[i % config.darkColors.size]
                    val color = lerp(light, dark, mix)
                    val alpha = lerpF(LightAlphas[i], DarkAlphas[i], mix) *
                        (0.88f + 0.12f * sin(t * 0.45f + b.phase * 3.0f))
                    drawCircle(
                        brush = Brush.radialGradient(
                            // 多段柔边：85% 处已近乎透明，几何边缘无硬边
                            colorStops = arrayOf(
                                0f to color.copy(alpha = alpha),
                                0.35f to color.copy(alpha = alpha * 0.55f),
                                0.65f to color.copy(alpha = alpha * 0.18f),
                                0.85f to color.copy(alpha = alpha * 0.04f),
                                1f to Color.Transparent,
                            ),
                            center = center,
                            radius = radius,
                        ),
                        radius = radius,
                        center = center,
                    )
                }
                // 玻璃层：半透明 paper 把光晕压进雾里，保文字对比度
                drawRect(
                    color = lerp(BackgroundLight, BackgroundDark, mix).copy(
                        alpha = lerpF(VEIL_ALPHA_LIGHT, VEIL_ALPHA_DARK, mix)
                    )
                )
            }
    )
}
