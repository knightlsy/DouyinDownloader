package com.knightlsy.douyin.ui.theme

import android.content.ContextWrapper
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.ui.graphics.BlendMode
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
 * 深浅两套独立参数（颜色 / 透明度 / 漂移路径 / 周期都不同）：
 *  - 浅色：暖橙 / 天蓝 / 薄荷 / 淡紫，Multiply 叠加，像光透过毛玻璃；
 *  - 深色：石墨底上橙 / 蓝 / 绿 / 紫发光，Screen 叠加。
 * 切换时用 420ms 的 mix 因子在两套参数间插值，与主题补间同步，不闪。
 *
 * 流动：位置是多频正弦组合（主频周期 10–14s，肉眼能看出实时流动；
 * 叠加慢频漂移与色相 A→B 缓变，轨迹不机械往复）。相位种子取墙钟，
 * 每次打开、不同时段光晕构图都不同。
 *
 * 功耗：帧率节流到约 30fps（光晕慢速运动足够）；时间状态只在 drawBehind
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
    val colorA: Color,
    val colorB: Color, // 色相缓变的另一端
    val alpha: Float,
)

private val LightBlobs = listOf(
    // 暖橙：左上，漂移幅度最大
    AuroraBlob(0.16f, 0.08f, 0.17f, 0.10f, 11f, 13f, 0.0f, 0.95f, 8f,
        Color(0xFFFFB37A), Color(0xFFFF9E8A), 0.62f),
    // 天蓝：右侧中部
    AuroraBlob(0.90f, 0.34f, 0.14f, 0.16f, 12.5f, 10.5f, 2.1f, 1.05f, 9f,
        Color(0xFF8EC5FF), Color(0xFF7AD0E8), 0.55f),
    // 薄荷：左下
    AuroraBlob(0.28f, 0.90f, 0.18f, 0.09f, 13.5f, 11.5f, 4.2f, 0.85f, 7.5f,
        Color(0xFF9FE8C4), Color(0xFFB8F0D0), 0.50f),
    // 淡紫：右下，最淡，补构图演化
    AuroraBlob(0.80f, 0.84f, 0.12f, 0.12f, 10f, 14f, 1.3f, 0.80f, 8.5f,
        Color(0xFFC9B8FF), Color(0xFFFFB8D9), 0.40f),
)

private val DarkBlobs = listOf(
    // 橙光：左上，比浅色更靠边、周期更短
    AuroraBlob(0.10f, 0.04f, 0.15f, 0.09f, 10f, 12f, 0.7f, 0.90f, 7f,
        Color(0xFFFF8A3D), Color(0xFFFF6B4A), 0.38f),
    // 蓝光：右侧
    AuroraBlob(0.94f, 0.28f, 0.12f, 0.15f, 11.5f, 9.5f, 2.8f, 1.00f, 8f,
        Color(0xFF3D7BFF), Color(0xFF2FB8E8), 0.40f),
    // 绿光：左下
    AuroraBlob(0.22f, 0.94f, 0.16f, 0.08f, 12.5f, 10.5f, 4.9f, 0.80f, 7f,
        Color(0xFF1FD68A), Color(0xFF22B573), 0.30f),
    // 紫光：右下
    AuroraBlob(0.86f, 0.88f, 0.11f, 0.11f, 9.5f, 13f, 1.9f, 0.78f, 8f,
        Color(0xFF7A5CFF), Color(0xFFB44AFF), 0.32f),
)

/** 玻璃层不透明度：浅色压雾更重保对比度，深色轻压保发光感。 */
private const val VEIL_ALPHA_LIGHT = 0.44f
private const val VEIL_ALPHA_DARK = 0.34f

/** 帧间隔下限（ms）：约 30fps。 */
private const val FRAME_MS = 33L

private fun lerpF(a: Float, b: Float, t: Float): Float = a + (b - a) * t

/**
 * 光晕背景层。铺满父容器，绘制在底色之上、内容之下。
 *
 * @param darkTheme 当前是否深色（驱动两套参数插值）
 * @param paper 已补间的页面底色，用作玻璃层颜色
 */
@Composable
fun AuroraBackground(darkTheme: Boolean, paper: Color, modifier: Modifier = Modifier) {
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

    LaunchedEffect(resumed, reducedMotion) {
        if (!resumed || reducedMotion) return@LaunchedEffect
        var last = -1L
        while (true) {
            withFrameMillis { frameMs ->
                if (last >= 0L && frameMs - last >= FRAME_MS) {
                    // dt 钳制：卡顿/回前台后不跳变
                    val dt = ((frameMs - last).coerceAtMost(100L)) / 1000f
                    timeSec.floatValue += dt
                    last = frameMs
                } else if (last < 0L) {
                    last = frameMs
                }
            }
        }
    }

    // 深浅参数插值因子，与主题 420ms 补间同步
    val mix by animateFloatAsState(
        targetValue = if (darkTheme) 1f else 0f,
        animationSpec = tween(durationMillis = 420),
        label = "auroraMix",
    )

    Box(
        modifier
            .fillMaxSize()
            .drawBehind {
                // 只在 draw 阶段读时间：重绘不重组，滚动不卡
                val t = timeSec.floatValue
                val blend = if (mix < 0.5f) BlendMode.Multiply else BlendMode.Screen
                for (i in LightBlobs.indices) {
                    val l = LightBlobs[i]
                    val d = DarkBlobs[i]
                    val baseX = lerpF(l.baseX, d.baseX, mix)
                    val baseY = lerpF(l.baseY, d.baseY, mix)
                    val ampX = lerpF(l.ampX, d.ampX, mix)
                    val ampY = lerpF(l.ampY, d.ampY, mix)
                    val periodX = lerpF(l.periodX, d.periodX, mix)
                    val periodY = lerpF(l.periodY, d.periodY, mix)
                    val phase = lerpF(l.phase, d.phase, mix)
                    // 多频正弦：主频看得出流动，慢频让轨迹长期演化不往复
                    val wx = (2.0 * PI / periodX).toFloat()
                    val wy = (2.0 * PI / periodY).toFloat()
                    val x = baseX + ampX * (
                        0.65f * sin(wx * t + phase) +
                            0.35f * sin(wx * 0.37f * t + phase * 1.7f)
                        )
                    val y = baseY + ampY * (
                        0.65f * sin(wy * t + phase * 1.3f) +
                            0.35f * sin(wy * 0.41f * t + phase)
                        )
                    val breathePeriod = lerpF(l.breathePeriod, d.breathePeriod, mix)
                    val breathe = 1f + 0.12f *
                        sin((2.0 * PI / breathePeriod).toFloat() * t + phase * 2.0f)
                    val radius = size.minDimension *
                        lerpF(l.radius, d.radius, mix) * breathe
                    val center = Offset(size.width * x, size.height * y)
                    // 色相在 A/B 间约 46s 周期缓变
                    val hueT = (sin(t * 0.136f + phase) + 1f) / 2f
                    val color = lerp(
                        lerp(l.colorA, l.colorB, hueT),
                        lerp(d.colorA, d.colorB, hueT),
                        mix,
                    )
                    val alpha = lerpF(l.alpha, d.alpha, mix) *
                        (0.88f + 0.12f * sin(t * 0.45f + phase * 3.0f))
                    drawCircle(
                        brush = Brush.radialGradient(
                            colorStops = arrayOf(
                                0f to color.copy(alpha = alpha),
                                0.55f to color.copy(alpha = alpha * 0.45f),
                                1f to Color.Transparent,
                            ),
                            center = center,
                            radius = radius,
                        ),
                        radius = radius,
                        center = center,
                        blendMode = blend,
                    )
                }
                // 玻璃层：半透明 paper 把光晕压进雾里，保文字对比度
                drawRect(
                    color = paper.copy(
                        alpha = lerpF(VEIL_ALPHA_LIGHT, VEIL_ALPHA_DARK, mix)
                    )
                )
            }
    )
}
