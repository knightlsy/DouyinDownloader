package com.knightlsy.douyin.ui.screen.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import com.knightlsy.douyin.data.ContentInfo
import com.knightlsy.douyin.ui.components.BgCheckBox
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.theme.BgMotion
import com.knightlsy.douyin.ui.theme.BgRadius
import com.knightlsy.douyin.ui.theme.BgSpace
import com.knightlsy.douyin.ui.theme.LocalBgColors
import com.knightlsy.douyin.ui.theme.rememberReducedMotion
import kotlinx.coroutines.launch

/** 下拉关闭的位移阈值：拖过这段距离松手，投影落点已经越过「关」的锚点。 */
private val DragDismissDistance = 96.dp

/** 下拉关闭的速度阈值：轻快一甩（约 800px/s）即使位移不够也直接关。 */
private val DragDismissVelocity = 800.dp

/** §6 惯性投影的衰减率 —— Apple 设计流体界面示例代码里的 decelerationRate ≈ 0.998。 */
private const val DragProjectionDecay = 0.998f

/**
 * 图集下载前的选图浮层。
 *
 * ## 为什么要有它
 * 图集原来是「内嵌在页面卡片里勾选」—— 图多的时候要把整张卡滚到底才能看到
 * 下载按钮，翻页找图也在同一个滚动流里，选到第 20 张时已经不知道前面选了什么。
 *
 * 浮层把「选」和「确认」压到一屏内：底部弹出、网格独立滚动、
 * 选完直接点「下载 N 张」，不需要在长页面里来回滚。
 *
 * ## 交互
 * - 默认全选（图集场景大多是想全要，少点一次）
 * - 顶部显示「已选 3/12」，右侧一键全选/取消
 * - 点遮罩或返回键关闭，等于取消；拖拽条 / 标题区下拉也能关闭
 *   （1:1 跟手、速度交接、惯性投影吸附，见下方 dragY 的说明）
 * - 确认后把选中的 URL 列表交给调用方，浮层自己不碰下载逻辑
 */
@Composable
fun ImageSelectionSheet(
    collection: ContentInfo.ImageCollection,
    initialSelection: Set<Int>,
    onDismiss: () -> Unit,
    onConfirm: (List<String>) -> Unit,
) {
    val c = LocalBgColors.current
    val total = collection.imageUrls.size
    // 以图集 id 为 key：同一张卡复用时不要沿用上一次的勾选
    var selected by remember(collection.id) {
        mutableStateOf(initialSelection.ifEmpty { collection.imageUrls.indices.toSet() })
    }

    // ── 下拉关闭 ──
    // 拖拽条原来只是 4dp 的装饰。现在它是真实的把手：手指拖多少面板跟多少
    // （1:1，苹果 §2），松手把瞬时速度交给 spring（§5）、按惯性投影预测落点
    // 决定「关」还是「弹回」（§6）。用 detectVerticalDragGestures + Animatable
    // 而不是 anchoredDraggable：这里只有「原位 / 关闭」两个锚点，拖动期间
    // snapTo 逐帧跟手已经足够，少一层实验性 API。
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val reducedMotion = rememberReducedMotion()
    val dragY = remember { Animatable(0f) }
    var panelHeightPx by remember { mutableStateOf(1f) }

    suspend fun settleDrag(velocity: Float) {
        // §6 惯性投影：project(v) = (v/1000) · d/(1-d)，取投影落点最近的锚点
        val projected = dragY.value +
            velocity / 1000f * (DragProjectionDecay / (1f - DragProjectionDecay))
        val dismissDistance = with(density) { DragDismissDistance.toPx() }
        val dismissVelocity = with(density) { DragDismissVelocity.toPx() }
        if (projected > dismissDistance || velocity > dismissVelocity) {
            if (reducedMotion) {
                dragY.snapTo(panelHeightPx)
                onDismiss()
            } else {
                // 带着松手速度滑出屏幕（速度交接，无接缝），动画结束再摘除组合
                dragY.animateTo(
                    panelHeightPx + 200f,
                    BgMotion.liquidSpring(dampingRatio = 1f, stiffness = Spring.StiffnessMedium),
                    initialVelocity = velocity,
                )
                onDismiss()
            }
        } else {
            if (reducedMotion) {
                dragY.snapTo(0f)
            } else {
                dragY.animateTo(
                    0f,
                    BgMotion.liquidSpring(dampingRatio = 1f, stiffness = Spring.StiffnessMediumLow),
                    initialVelocity = velocity,
                )
            }
        }
    }

    // 把手 + 标题区共享同一条拖拽链路；网格区不挂手势，滚动和拖拽互不抢。
    val dragModifier = Modifier.pointerInput(Unit) {
        val tracker = VelocityTracker()
        detectVerticalDragGestures(
            onVerticalDrag = { change, dragAmount ->
                tracker.addPosition(change.uptimeMillis, change.position)
                val raw = dragY.value + dragAmount
                // 向上拖只放行一半（软边界，§9）：面板顶端就是顶部，没有「更展开」可去
                scope.launch { dragY.snapTo(if (raw < 0f) raw / 2f else raw) }
            },
            onDragEnd = {
                // 至少一个位置样本才有速度；取不到就按 0 处理，弹回原位
                val velocity = try {
                    tracker.calculateVelocity().y
                } catch (_: IllegalStateException) {
                    0f
                }
                scope.launch { settleDrag(velocity) }
            },
            onDragCancel = {
                scope.launch { settleDrag(0f) }
            },
        )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            // 关掉默认的窄宽度，否则底部面板只有屏幕中间一小块
            usePlatformDefaultWidth = false,
            dismissOnClickOutside = true,
        ),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.5f))
                // 全屏遮罩不能用 pressable 的默认缩放（整屏缩放会露边），
                // pressedScale = 1f 只保留「去掉 ripple、点击在 down 时接管」的语义。
                .pressable(onClick = onDismiss, pressedScale = 1f),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.88f)
                    .onSizeChanged { panelHeightPx = it.height.toFloat().coerceAtLeast(1f) }
                    // translationY 走 graphicsLayer：拖拽全程 1:1 跟手，不触发 measure/layout
                    .graphicsLayer { translationY = dragY.value }
                    .clip(
                        RoundedCornerShape(
                            topStart = BgRadius.r4,
                            topEnd = BgRadius.r4,
                        )
                    )
                    .background(c.paper)
                    // 吃掉面板内部的点击，否则点空白处会穿透到遮罩直接关掉。
                    // 纯吞噬区同样不缩放（pressedScale = 1f）。
                    .pressable(onClick = {}, pressedScale = 1f)
                    .navigationBarsPadding()
                    .padding(horizontal = BgSpace.gutter),
            ) {
                // 顶部的拖拽条：真实的下拉把手（手势挂在它和标题区上）
                Box(
                    Modifier
                        .fillMaxWidth()
                        .then(dragModifier)
                        .padding(top = 10.dp, bottom = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .size(width = 36.dp, height = 4.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(c.hair)
                    )
                }

                // ── 标题行 ──（整行也能下拉关闭）
                Row(
                    Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 10.dp)
                        .then(dragModifier),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "选择要下载的图片",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = (-0.2).sp,
                            color = c.ink,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "已选 ${selected.size} / $total" +
                                if (collection.animatedUrls.any { it != null }) {
                                    " · 含实况"
                                } else "",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = if (selected.isEmpty()) c.ink3 else c.accent,
                        )
                    }
                    Box(
                        Modifier
                            // 小 chip 用更明显的按压幅度（0.94）才看得出反馈
                            .pressable(
                                onClick = {
                                    selected = if (selected.size == total) {
                                        emptySet()
                                    } else {
                                        collection.imageUrls.indices.toSet()
                                    }
                                },
                                pressedScale = 0.94f,
                            )
                            .minimumInteractiveComponentSize()
                            .clip(RoundedCornerShape(BgRadius.r1))
                            .background(c.raise)
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = if (selected.size == total) "取消全选" else "全选",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            letterSpacing = 0.4.sp,
                            color = c.ink,
                        )
                    }
                }

                // ── 网格 ──
                // 这里可以用 LazyVerticalGrid：浮层是独立的一屏，不在外层的 LazyColumn 里，
                // 不存在嵌套滚动崩溃的问题（卡片内嵌版之所以手写 chunked(3) 就是怕这个）。
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    // 用下标做 key：图集是静态列表，滚动时能稳定复用格子，
                    // 不加 key 的话每次数量变化都会重建整片网格
                    items(total, key = { it }) { index ->
                        SelectionCell(
                            url = collection.imageUrls[index],
                            index = index,
                            isLive = collection.animatedUrls.getOrNull(index) != null,
                            isSelected = index in selected,
                            onToggle = {
                                selected = if (index in selected) {
                                    selected - index
                                } else {
                                    selected + index
                                }
                            },
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))

                // ── 底部按钮 ──
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .height(46.dp)
                            // pressable 放在 clip/background 之前：按压缩放把底色一起带上，
                            // 否则只有文字缩、色块不缩，看着像坏了
                            .pressable(onClick = onDismiss)
                            .clip(RoundedCornerShape(BgRadius.r2))
                            .background(c.raise),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "取消",
                            fontSize = 14.sp,
                            color = c.ink2,
                        )
                    }
                    Box(
                        Modifier
                            .weight(1.6f)
                            .height(46.dp)
                            .pressable(
                                onClick = {
                                    if (selected.isNotEmpty()) {
                                        onConfirm(selected.sorted().map { collection.imageUrls[it] })
                                    }
                                },
                                enabled = selected.isNotEmpty(),
                            )
                            .clip(RoundedCornerShape(BgRadius.r2))
                            .background(if (selected.isEmpty()) c.raise else c.accent),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (selected.isEmpty()) {
                                "未选择"
                            } else {
                                "下载 ${selected.size} 张"
                            },
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (selected.isEmpty()) c.ink3 else c.accentInk,
                        )
                    }
                }
            }
        }
    }
}

/** 浮层里的单张图。勾选圈叠在右上角，序号在左上角。 */
@Composable
private fun SelectionCell(
    url: String,
    index: Int,
    isLive: Boolean,
    isSelected: Boolean,
    onToggle: () -> Unit,
) {
    val c = LocalBgColors.current
    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            // 大面积格子缩放轻一点（0.985），整片网格一起晃会很闹
            .pressable(onClick = onToggle, pressedScale = 0.985f)
            .clip(RoundedCornerShape(BgRadius.r1))
            .background(c.raise)
    ) {
        AsyncImage(
            model = url,
            contentDescription = "第 ${index + 1} 张",
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )

        // 未选中时压一层暗色，让选中/未选中的差别在缩略图本身就能读出来
        if (!isSelected) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)))
        }

        // 选中描边
        if (isSelected) {
            Box(
                Modifier
                    .fillMaxSize()
                    .border(2.dp, c.accent, RoundedCornerShape(BgRadius.r1))
            )
        }

        // 序号
        Box(
            Modifier
                .padding(4.dp)
                .align(Alignment.TopStart)
                .size(16.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(Color.Black.copy(alpha = 0.45f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "${index + 1}",
                fontFamily = FontFamily.Monospace,
                fontSize = 8.sp,
                color = Color.White,
            )
        }

        // 实况标记
        if (isLive) {
            Box(
                Modifier
                    .padding(4.dp)
                    .align(Alignment.BottomStart)
                    .clip(RoundedCornerShape(4.dp))
                    .background(Color.Black.copy(alpha = 0.45f))
                    .padding(horizontal = 3.dp, vertical = 1.dp)
            ) {
                Text(
                    text = "实况",
                    fontSize = 7.5.sp,
                    color = Color.White,
                )
            }
        }

        BgCheckBox(
            checked = isSelected,
            overlay = true,
            onToggle = onToggle,
            modifier = Modifier
                .padding(4.dp)
                .align(Alignment.TopEnd)
                // 20dp：BgCheckBox 内部自带 44dp 热区，但外层 size(20) 排在前面，
                // 把热区直接钳到 20dp —— 缩略图上的勾选框因此极难点中。
                // 视觉上框还是 17dp，热区恢复 44dp。
                .size(44.dp),
        )
    }
}
