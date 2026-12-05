package com.knightlsy.douyin.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalMotionDurationScale

/**
 * 系统「移除动画」开关的适配。
 *
 * ## 为什么必须做
 *
 * Android 设置 → 无障碍 → 移除动画（开发者选项里的「动画时长缩放」设为 0），
 * 对应 Compose 的 [LocalMotionDurationScale.scaleFactor]。苹果规范里这条叫
 * `prefers-reduced-motion`，属于硬性要求：有人对动效敏感，这不是偏好是需求。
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
 */
@Composable
fun rememberReducedMotion(): Boolean =
    LocalMotionDurationScale.current.scaleFactor == 0f

/** 减弱动效时仍然保留的过渡时长上限。 */
const val REDUCED_MOTION_MS = 80
