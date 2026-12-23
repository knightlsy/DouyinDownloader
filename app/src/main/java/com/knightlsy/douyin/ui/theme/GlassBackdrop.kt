package com.knightlsy.douyin.ui.theme

import androidx.compose.runtime.staticCompositionLocalOf
import com.kyant.backdrop.backdrops.LayerBackdrop

/**
 * 光晕/壁纸背景层的采样源，由 Theme 建立并 layerBackdrop 记录，
 * Dock 与内容层采样合并后做真折射（光晕 + 滚动内容一起扭曲）。
 */
val LocalAuroraBackdrop = staticCompositionLocalOf<LayerBackdrop?> { null }
