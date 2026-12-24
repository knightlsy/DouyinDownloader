package com.knightlsy.douyin.ui.screen.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.SubcomposeAsyncImage
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.theme.BgMotion
import kotlinx.coroutines.launch
import androidx.compose.ui.layout.onSizeChanged

/**
 * 全屏看图。
 *
 * 纯黑底，任何 UI 都不与照片争注意力。左右滑动翻页，顶部显示 当前/总数。
 *
 * 旧版的 FullscreenImageViewer 和 ImageViewerDialog 是两个组件（一个能翻页、
 * 一个只能看单张），用起来容易调错。这里合成一个：永远带翻页能力，
 * 单张时页码显示 1/1，行为一致。
 *
 * ## 直接操控（苹果 §2）
 * 照片是典型的直接操控对象。双击在 1x ↔ 2.5x 之间切换；捏合缩放 1x 时
 * 也能直接起手（审查条目 45：以前必须先双击放大才激活捏合）。
 * 手势分区：transform 手势常驻，但 1x 时只响应双指捏合（gestureZoom != 1），
 * 单指横滑不消费、仍归 HorizontalPager 翻页；放大后单指拖动平移归图片。
 */
@Composable
fun ImageViewerDialog(
    urls: List<String>,
    initialIndex: Int = 0,
    onDismiss: () -> Unit,
    /**
     * 下载当前张（远程图集用；本地历史文件已在本地，不传则不显示按钮）。
     * 回调带当前页下标：调用方按下标取图/实况，不靠 URL 反查。
     */
    onDownloadCurrent: ((index: Int, url: String) -> Unit)? = null,
    /**
     * 下载键文案。远程图集是直接下当前张（「下载当前张」）；
     * 最近保存是整条重新解析，调用方传「重新解析下载」，同名不同义要分开。
     */
    downloadLabel: String = "下载当前张",
    /**
     * 下载后不关看图器（图集预览里逐张下）：按钮变「已加入下载」
     * 并禁用本张，翻页可继续下下一张。false = 调用方在回调里关闭。
     */
    keepOpenAfterDownload: Boolean = false,
) {
    if (urls.isEmpty()) return

    val pagerState = rememberPagerState(
        initialPage = initialIndex.coerceIn(0, urls.lastIndex),
        pageCount = { urls.size },
    )
    // 本次看图已加入下载的页（keepOpen 时给按钮反馈、防连点重复建任务）
    var downloadedPages by remember(urls) { mutableStateOf<Set<Int>>(emptySet()) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            // 全屏到边，内部 safeDrawingPadding 自行避开状态栏/挖孔/导航栏
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                // safeDrawing 含挖孔（布局审查 L11）；照片全屏不限宽 640
                .safeDrawingPadding()
        ) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
            ) { page ->
                // 每页独立的缩放/平移状态：翻页即复位，不把放大状态带去下一张
                val zoom = remember(page) { Animatable(1f) }
                var pan by remember(page) { mutableStateOf(Offset.Zero) }
                var boxSize by remember(page) { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
                // 平移钳制：放大后最多拖出 (zoom-1)/2 个屏宽/高，图片不飞出屏幕找不回
                fun clampPan(offset: Offset, scale: Float): Offset {
                    if (scale <= 1f || boxSize.width == 0) return Offset.Zero
                    val maxX = boxSize.width * (scale - 1f) / 2f
                    val maxY = boxSize.height * (scale - 1f) / 2f
                    return Offset(offset.x.coerceIn(-maxX, maxX), offset.y.coerceIn(-maxY, maxY))
                }
                val scope = rememberCoroutineScope()

                Box(
                    Modifier.fillMaxSize()
                        .onSizeChanged { boxSize = it },
                    contentAlignment = Alignment.Center,
                ) {
                    SubcomposeAsyncImage(
                        model = urls[page],
                        contentDescription = "第 ${page + 1} 张",
                        contentScale = ContentScale.Fit,
                        // 加载/错误态（条目 8）：文件被删或地址失效时不再黑屏无解释
                        loading = {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text(
                                    text = "加载中…",
                                    fontSize = 13.sp,
                                    color = Color.White.copy(alpha = 0.7f),
                                )
                            }
                        },
                        error = {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text(
                                    text = "图片打不开，文件可能已不存在",
                                    fontSize = 13.sp,
                                    color = Color.White.copy(alpha = 0.85f),
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxSize()
                            // 双击切换放大。detectTapGestures 不消费拖动事件，
                            // 未放大时翻页手势完全不受它影响。
                            .pointerInput(page) {
                                detectTapGestures(
                                    onDoubleTap = {
                                        scope.launch {
                                            if (zoom.value > 1f) {
                                                zoom.animateTo(
                                                    1f,
                                                    BgMotion.liquidSpring(dampingRatio = 1f),
                                                )
                                                pan = Offset.Zero
                                            } else {
                                                zoom.animateTo(
                                                    2.5f,
                                                    BgMotion.liquidSpring(dampingRatio = 1f),
                                                )
                                            }
                                        }
                                    },
                                )
                            }
                            // 捏合直达（条目 45）：手写手势分区——
                            // 双指捏合在 1x 也能直接放大；1x 单指横滑不消费，
                            // 仍归 HorizontalPager 翻页（detectTransformGestures
                            // 会把单指拖动也吃掉，所以不能直接用它常驻）；
                            // 放大后单指拖动平移归图片。
                            .pointerInput(page) {
                                awaitPointerEventScope {
                                    var prevDistance = 0f
                                    var prevCentroid = Offset.Zero
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val pressed = event.changes.filter { it.pressed }
                                        when {
                                            pressed.size >= 2 -> {
                                                val centroid = pressed
                                                    .map { it.position }
                                                    .reduce { acc, pos -> acc + pos } /
                                                    pressed.size.toFloat()
                                                val distance = pressed
                                                    .map { (it.position - centroid).getDistance() }
                                                    .average().toFloat()
                                                if (prevDistance > 0f && distance > 0f) {
                                                    val gestureZoom = distance / prevDistance
                                                    val drag = centroid - prevCentroid
                                                    scope.launch {
                                                        zoom.snapTo(
                                                            (zoom.value * gestureZoom)
                                                                .coerceIn(1f, 5f)
                                                        )
                                                        pan = clampPan(pan + drag, zoom.value)
                                                    }
                                                }
                                                prevDistance = distance
                                                prevCentroid = centroid
                                                pressed.forEach { it.consume() }
                                            }
                                            pressed.size == 1 && zoom.value > 1f -> {
                                                val change = pressed[0]
                                                val drag = change.positionChange()
                                                if (drag != Offset.Zero) {
                                                    pan = clampPan(pan + drag, zoom.value)
                                                    change.consume()
                                                }
                                                prevDistance = 0f
                                            }
                                            else -> prevDistance = 0f
                                        }
                                    }
                                }
                            }
                            .graphicsLayer {
                                scaleX = zoom.value
                                scaleY = zoom.value
                                translationX = pan.x
                                translationY = pan.y
                            }
                    )
                }
            }

            // 顶部：关闭 + 页码
            Row(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        // 44dp：手写尺寸时容易停在 40dp，但 40 在单手操作时明显偏小
                        .size(44.dp)
                        // 黑 45% 圆底：白图标压亮图时不消失（同顶部页码胶囊）
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.45f))
                        .pressable(onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = "关闭",
                        tint = Color.White,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }

            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(12.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Color.Black.copy(alpha = 0.45f))
                    .padding(horizontal = 9.dp, vertical = 5.dp)
            ) {
                Text(
                    text = "${pagerState.currentPage + 1} / ${urls.size}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                    letterSpacing = 0.8.sp,
                    color = Color.White.copy(alpha = 0.88f),
                )
            }

            // 下载键（仅传入回调时显示；文案由调用方按语义传）
            if (onDownloadCurrent != null) {
                val currentDownloaded = keepOpenAfterDownload &&
                    pagerState.currentPage in downloadedPages
                Box(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 16.dp, bottom = 52.dp)
                        .heightIn(min = 44.dp)
                        .clip(RoundedCornerShape(50))
                        .background(
                            if (currentDownloaded) {
                                Color.White.copy(alpha = 0.55f)
                            } else {
                                Color.White
                            }
                        )
                        .pressable(
                            onClick = {
                                if (keepOpenAfterDownload) {
                                    downloadedPages =
                                        downloadedPages + pagerState.currentPage
                                }
                                onDownloadCurrent(
                                    pagerState.currentPage,
                                    urls[pagerState.currentPage],
                                )
                            },
                            enabled = !currentDownloaded,
                        )
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (currentDownloaded) "已加入下载" else downloadLabel,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.Black,
                    )
                }
            }

            // 底部：页码点（超过 1 张才显示）
            if (urls.size > 1) {
                Row(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 26.dp)
                        // 黑 45% 衬底胶囊：白点压亮图底部时不消失
                        .clip(RoundedCornerShape(50))
                        .background(Color.Black.copy(alpha = 0.45f))
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    // 页码点上限 9 个：多图时以当前页为中心开窗，不挤满整行
                    val dotWindow = 9
                    val dotStart = (pagerState.currentPage - dotWindow / 2)
                        .coerceIn(0, maxOf(0, urls.size - dotWindow))
                    repeat(minOf(dotWindow, urls.size)) { offset ->
                        val i = dotStart + offset
                        val on = i == pagerState.currentPage
                        // 宽度用 spring 从当前值续接，不再 5dp↔16dp 瞬间跳变
                        val dotWidth by animateDpAsState(
                            targetValue = if (on) 16.dp else 5.dp,
                            animationSpec = BgMotion.liquidSpring<Dp>(
                                dampingRatio = 1f,
                                stiffness = Spring.StiffnessMediumLow,
                            ),
                            label = "page_dot_width",
                        )
                        Box(
                            Modifier
                                .size(width = dotWidth, height = 5.dp)
                                .clip(CircleShape)
                                .background(if (on) Color.White else Color.White.copy(alpha = 0.3f))
                        )
                    }
                }
            }
        }
    }
}
