package com.knightlsy.douyin.ui.theme

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.provider.Settings
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.hypot

/**
 * 主题切换的圆形揭示（circular reveal）。
 *
 * 为什么要它：浅色切深色时，如果只是改 `darkTheme` 这个布尔值，Compose 会在下一帧
 * 把整棵树重新着色 —— 屏幕是「啪」地一下全变，没有任何空间线索告诉眼睛
 * 变化是从哪来的。Android 12 起系统级的深浅色切换用的是圆形揭示：从触发点
 * 扩散一个圆，把旧界面「擦」掉、露出新界面。
 *
 * 做法：
 *  1. 点按钮的瞬间，把 decorView 画进一张 Bitmap（这时还是旧主题）；
 *  2. 立刻切换主题，新界面在下层渲染；
 *  3. 旧 Bitmap 作为上层覆盖，用一个「圆内挖空」的裁剪路径绘制 ——
 *     圆内透出下面的新界面，圆外还是旧画面的像素；
 *  4. 半径从 0 涨到能盖住整个屏幕对角线的长度，动画结束丢弃 Bitmap。
 *
 * 截图用 `decorView.draw(Canvas)` 而不是 GraphicsLayer.record：
 * 后者要求整棵树常驻一层离屏渲染，滚动时会持续多付一遍合成开销，
 * 只为了偶尔一次的截图不值得。decorView 同步绘制一次即可。
 */
class ThemeRevealState(
    private val activity: Activity,
    private val scope: CoroutineScope,
) {
    /** 旧主题的整屏截图；非 null 表示揭示动画正在进行。 */
    var snapshot by mutableStateOf<ImageBitmap?>(null)
        private set

    /** 圆形中心（decorView 坐标系，与 boundsInWindow 一致）。 */
    var center by mutableStateOf(Offset.Zero)
        private set

    /** 当前半径（像素）。 */
    var radius by mutableStateOf(0f)
        private set

    /** 当前揭示动画的 job。连点时它会被取消，换成新一轮。 */
    private var job: Job? = null

    /**
     * 代数计数器。
     *
     * 被取消的旧 job 的 finally 仍然会执行，而那时新一轮可能已经设好了
     * snapshot / radius —— 旧 job 若无条件清 state，会把新一轮的截图抹掉，
     * 屏幕闪一下旧画面。带上代数就能让旧 job 认出「我已经不是当前那轮了」，
     * 什么都不做。
     */
    private var generation = 0

    /**
     * 从 [from] 开始做一次圆形揭示，[switchTheme] 负责真正修改主题状态。
     *
     * 必须同步截图：一旦 [switchTheme] 执行，Compose 会在下一帧改用新配色，
     * 那时候再截就是新画面了。所以顺序是「先截 → 再切 → 再扩散」。
     */
    fun reveal(from: Offset, switchTheme: () -> Unit) {
        /* 系统要求移除动画时不做圆形揭示，直接切。
         *
         * 这不是「动得快一点」的降级 —— reduced motion 的语义就是「没有位移」。
         * 一个从点击点扩散到全屏的圆，对动效敏感的人正是最难受的那种动效。
         * 颜色变化本身保留（主题必须变），只是没有空间运动。
         */
        if (reducedMotion()) {
            switchTheme()
            return
        }

        /* 动画进行中再次触发（连点）时，取消上一轮、从新落点重开。
         *
         * 原来这里是 `if (running) return` —— 第二次点击被静默吞掉。
         * 用户看到的是「点了没反应」，而屏幕上还在按旧落点播上一轮，
         * 落点和手指位置对不上。静默忽略输入是交互里最差的一种反馈。
         */
        job?.cancel()
        val myGeneration = ++generation

        val bmp = captureWindow()
        if (bmp == null) {
            // 截图失败（窗口尺寸为 0、HardwareBitmap 不可读等）就退化成直接切换，
            // 宁可没有动画也不要把界面卡住
            switchTheme()
            return
        }

        center = from
        radius = 0f
        snapshot = bmp.asImageBitmap()

        switchTheme()

        // 覆盖整屏对角线：以 from 为中心能到达的最远角
        val target = maxRadiusFor(from)
        job = scope.launch {
            try {
                /* 曲线上必须让「起点」有一小段独占时间，否则看不出圆是从哪长出来的。
                 *
                 * 原来用 tween(520, emphasized-decelerate (0.2,0,0,1))：这条曲线前段极猛，
                 * 从按钮到最远角约 1700px 的行程里，t=100ms 时半径已经 1000px 以上 ——
                 * 起点只存在几十毫秒，眼睛抓不住，看上去就像整屏从中心均匀散开。
                 *
                 * 现在用 keyframes：前 110ms 只长到 12%，起点在按钮位置清晰可见一小会儿，
                 * 之后再加速铺满。总时长也放到 620ms。
                 */
                animate(
                    initialValue = 0f,
                    targetValue = target,
                    animationSpec = keyframes {
                        durationMillis = 620
                        (target * 0.12f) at 110
                        (target * 0.55f) at 300
                    },
                ) { value, _ ->
                    // 只有当前这一轮才允许改半径
                    if (generation == myGeneration) radius = value
                }
            } finally {
                // 被新一轮顶掉的旧 job 不许清理 state —— 那是新一轮的
                if (generation == myGeneration) {
                    snapshot = null
                    radius = 0f
                }
            }
        }
    }

    /**
     * 系统是否要求移除动画。
     *
     * 这里直接读 Settings.Global 而不是复用 rememberReducedMotion()：
     * 后者是 @Composable，而这个类不是 Composable（它被 CompositionLocal 持有，
     * 只是在 Composable 里被读取）。数据源是同一个 ANIMATOR_DURATION_SCALE。
     */
    private fun reducedMotion(): Boolean = runCatching {
        Settings.Global.getFloat(
            activity.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
    }.getOrDefault(false)

    /** 以 [from] 为圆心，覆盖整个窗口所需的最大半径。 */
    private fun maxRadiusFor(from: Offset): Float {
        val decor = activity.window?.decorView ?: return 0f
        val w = decor.width.toFloat()
        val h = decor.height.toFloat()
        // 四个角里最远的那个
        val corners = floatArrayOf(
            hypot(from.x, from.y),
            hypot(w - from.x, from.y),
            hypot(from.x, h - from.y),
            hypot(w - from.x, h - from.y),
        )
        return corners.maxOrNull() ?: 0f
    }

    /**
     * 把当前窗口画进 Bitmap。
     *
     * 用 decorView 而不是 contentView：decorView 包含状态栏、导航栏这些
     * 系统装饰区，覆盖层如果只截内容区，揭示过程中屏幕上下会露出色块断层。
     */
    private fun captureWindow(): Bitmap? {
        val decor = activity.window?.decorView ?: return null
        val w = decor.width
        val h = decor.height
        if (w <= 0 || h <= 0) return null
        return try {
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            decor.draw(Canvas(bitmap))
            bitmap
        } catch (error: Throwable) {
            // OOM 或窗口正在销毁：放弃这次动画
            null
        }
    }
}

/**
 * 供设置页拿到当前的主题揭示协调器。为 null 时（预览、测试环境）调用方应退化成
 * 直接切换主题。
 */
val LocalThemeReveal = compositionLocalOf<ThemeRevealState?> { null }

/** 便捷取值：拿不到协调器就返回 null，调用方自己决定退化路径。 */
@Composable
fun rememberThemeRevealOrNull(): ThemeRevealState? = LocalThemeReveal.current
