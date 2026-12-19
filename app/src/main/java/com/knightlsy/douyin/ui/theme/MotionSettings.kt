package com.knightlsy.douyin.ui.theme

import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

/**
 * 系统「移除动画」开关的适配。
 *
 * ## 为什么必须做
 *
 * 设置 → 无障碍 → 移除动画（或开发者选项里的「动画时长缩放」设为 0）。
 * 苹果规范里这条叫 `prefers-reduced-motion`，属于硬性要求：有人对动效敏感，
 * 这不是偏好是需求。
 *
 * ## 为什么读 Settings.Global 而不是 Compose 的 LocalMotionDurationScale
 *
 * Compose 确实有 `LocalMotionDurationScale`，但它对使用方是半内部 API，
 * 且不同版本包路径不同（写错一次就是整个构建失败）。`Settings.Global`
 * 是 Android 标准 API，全版本可用，读到的和系统动画缩放是同一个来源。
 *
 * ## 怎么用
 *
 * 返回 true 时，所有位移动画应该直接 snapTo 到终值，不要 animateTo。
 * 不是「动得快一点」，是**根本不动** —— 快速动画对敏感人群同样难受。
 *
 * ```kotlin
 * val reduced = rememberReducedMotion()
 * LaunchedEffect(pressed) {
 *     if (reduced) scale.snapTo(target) else scale.animateTo(target, spec)
 * }
 * ```
 *
 * 透明度 / 颜色渐隐这类「非位移」的微过渡可以保留（它们不引起空间感知错乱），
 * 但时长也应该压到 [REDUCED_MOTION_MS] 以内。
 *
 * ## 局限
 *
 * 只在进入 composition 时读一次。用户中途改系统设置要重进页面才生效 ——
 * 这个取舍是有意的：为它注册 ContentObserver 不值得。
 */
@Composable
fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    var reduced by remember { mutableStateOf(false) }
    LaunchedEffect(context) {
        reduced = runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            ) == 0f
        }.getOrDefault(false)
    }
    return reduced
}

/** 减弱动效时仍然保留的过渡时长上限。 */
const val REDUCED_MOTION_MS = 80
