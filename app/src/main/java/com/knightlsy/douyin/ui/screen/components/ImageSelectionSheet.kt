package com.knightlsy.douyin.ui.screen.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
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
import com.knightlsy.douyin.ui.theme.REDUCED_MOTION_MS
import com.knightlsy.douyin.ui.theme.LocalBgColors
import com.knightlsy.douyin.ui.theme.rememberReducedMotion
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** 下拉关闭的位移阈值：拖过这段距离松手，投影落点已经越过「关」的锚点。 */
private val DragDismissDistance = 96.dp

/** 下拉关闭的速度阈值：轻快一甩（约 800px/s）即使位移不够也直接关。 */
private val DragDismissVelocity = 800.dp

/** §6 惯性投影的衰减率 —— Apple 设计流体界面示例代码里的 decelerationRate ≈ 0.998。 */
private const val DragProjectionDecay = 0.998f

/**
 * §12 materialize 的缩放起点：0.96 → 1.0 的极小形变，让浮层读作「一层材质到达」
 * 而不是一次透明度变化。区间收在 0.94〜1.0 内，再小就是浮夸。
 */
private const val MaterializeScaleFrom = 0.96f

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
 * - 初始勾选由调用方传入（与图集卡片共用同一份状态），浮层内增减实时回写；
 *   空选择就是空选择，绝不解释成全选（卡片里取消几张，进浮层不能变回全部）
 * - 顶部显示「已选 3/12」，右侧一键全选/取消
 * - 点图看大图、点右上勾选才增减选择，与图集卡片同一语义
 * - 「取消」回滚到打开时的勾选；点遮罩/返回/下拉关闭则保留已回写
 *   的勾选（拖拽 1:1 跟手、速度交接、惯性投影吸附，见 dragY 说明）
 * - 确认后把选中的下标列表交给调用方（按下标取图/实况，不靠
 *   URL 反查，重复 URL 不串实况），浮层自己不碰下载逻辑
 */
@Composable
fun ImageSelectionSheet(
    collection: ContentInfo.ImageCollection,
    initialSelection: Set<Int>,
    onDismiss: () -> Unit,
    onConfirm: (List<Int>) -> Unit,
    /** 勾选变化回写调用方：关掉浮层后卡片上的勾选与浮层里一致。 */
    onSelectionChange: (Set<Int>) -> Unit = {},
) {
    val c = LocalBgColors.current
    val total = collection.imageUrls.size
    // 以图集 id 为 key：同一张卡复用时不要沿用上一次的勾选。
    // 空选择不自动全选 —— 用户在卡片里明确取消了全部，进浮层应看到空选。
    // 打开时的勾选快照：「取消」回滚到这一份
    val initial = remember(collection.id) {
        initialSelection.filter { it in collection.imageUrls.indices }.toSet()
    }
    var selected by remember(collection.id) { mutableStateOf(initial) }
    // 点图看大图的当前下标（null = 没开看图器）
    var viewingIndex by remember(collection.id) { mutableStateOf<Int?>(null) }
    // 实时回写（含初始值，幂等）：状态归属在调用方，浮层只是编辑器
    LaunchedEffect(selected) { onSelectionChange(selected) }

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

    // ── 浮层进出场（apple-design §12 materialize + §7 空间一致性 + §14 reduced-motion）──
    // 原来浮层没有任何进出场动画：Dialog 一弹出来面板就硬切在屏上，关掉又是硬切消失。
    // 现在补一对「materialize」：scale 0.96→1.0（spring，§3 可打断）+ 透明度
    // tween(BgMotion.ENTER_MS)，transformOrigin 锚在底边（§7：面板从底部弹出，
    // 就从底边长出来；退出反向缩回底边，弹出从哪来就回哪去）。
    // 两个值都走 graphicsLayer 在 draw 阶段读（见下方 modifier），动画期间不重组。
    // §14 reduced-motion：去掉 scale，只留 ≤80ms 的透明度。
    val sheetAlpha = remember { Animatable(0f) }
    val sheetScale = remember { Animatable(MaterializeScaleFrom) }
    var closing by remember { mutableStateOf(false) }

    LaunchedEffect(reducedMotion) {
        if (reducedMotion) {
            sheetScale.snapTo(1f)
            sheetAlpha.animateTo(1f, tween(REDUCED_MOTION_MS))
        } else {
            launch { sheetScale.animateTo(1f, BgMotion.liquidSpring()) }
            sheetAlpha.animateTo(1f, tween(BgMotion.ENTER_MS))
        }
    }

    // 关闭走与进场同一条路（§7）：反向 materialize，播完再摘除组合。
    // closing 防重入 —— 退场进行中再点遮罩/取消不允许重启动画。
    fun dismissAnimated(after: () -> Unit = onDismiss) {
        if (closing) return
        closing = true
        scope.launch {
            if (reducedMotion) {
                sheetAlpha.animateTo(0f, tween(REDUCED_MOTION_MS))
            } else {
                launch { sheetScale.animateTo(MaterializeScaleFrom, BgMotion.liquidSpring()) }
                sheetAlpha.animateTo(0f, tween(BgMotion.EXIT_MS))
            }
            after()
        }
    }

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
                // §7：拖拽关闭走它自己的路径 —— 面板带着松手速度滑出屏幕（§5 速度交接，
                // 无接缝），遮罩与面板同步淡出（sheetAlpha 喂给外层 graphicsLayer），
                // 两组动画并发跑完再摘除组合，避免遮罩「啪」地消失。
                coroutineScope {
                    launch { sheetAlpha.animateTo(0f, tween(BgMotion.EXIT_MS)) }
                    dragY.animateTo(
                        panelHeightPx + 200f,
                        BgMotion.liquidSpring(dampingRatio = 1f, stiffness = Spring.StiffnessMedium),
                        initialVelocity = velocity,
                    )
                }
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
        // 返回键也走 dismissAnimated 退场（以前直调 onDismiss 硬切消失，
        // 与遮罩/取消的反向 materialize 不一致）。点外关闭由全屏遮罩
        // pressable 接管，故 dismissOnClickOutside 关掉防双路关闭。
        onDismissRequest = { dismissAnimated() },
        properties = DialogProperties(
            // 关掉默认的窄宽度，否则底部面板只有屏幕中间一小块
            usePlatformDefaultWidth = false,
            // 全屏到边，面板内部 navigationBarsPadding/displayCutoutPadding 自行避让
            decorFitsSystemWindows = false,
            dismissOnClickOutside = false,
        ),
    ) {
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                // 遮罩和面板一起淡入淡出（§12）：alpha 挂在最外层、draw 阶段读值，
                // 动画期间不重组；scale 不能放这里 —— 整屏缩放会露边，只缩面板。
                .graphicsLayer { alpha = sheetAlpha.value }
                .background(Color.Black.copy(alpha = 0.5f))
                // 全屏遮罩不能用 pressable 的默认缩放（整屏缩放会露边），
                // pressedScale = 1f 只保留「去掉 ripple、点击在 down 时接管」的语义。
                // 关闭走 dismissAnimated：反向 materialize（§7 同路径退场）。
                .pressable(onClick = { dismissAnimated() }, pressedScale = 1f),
            contentAlignment = Alignment.BottomCenter,
        ) {
            // Column 的 lambda 不带 BoxWithConstraints 接收者，先在这里取面板宽
            val panelWidth = minOf(maxWidth, 640.dp)
            Column(
                Modifier
                    // Dialog 不继承主界面 maxWidth（布局审查 L11）：折叠屏/平板
                    // 面板限宽 640dp 居中，格子不再巨大；挖孔侧靠 displayCutoutPadding
                    .widthIn(max = 640.dp)
                    .fillMaxWidth()
                    // 高度按张数收：3 张图固定占 88% 屏高大半屏是空的。
                    // 横屏/矮屏（布局审查 L13）：55% 只剩一截网格，比例下限抬到 92%
                    .fillMaxHeight(
                        if (maxHeight < 480.dp) 0.92f
                        else when {
                            total <= 6 -> 0.55f
                            total <= 12 -> 0.75f
                            else -> 0.88f
                        }
                    )
                    .onSizeChanged { panelHeightPx = it.height.toFloat().coerceAtLeast(1f) }
                    // 形变全走 graphicsLayer（draw 阶段读值，动画期间不重组）：
                    // translationY —— 拖拽全程 1:1 跟手，不触发 measure/layout；
                    // scaleX/scaleY —— §12 materialize 的 0.96→1.0，transformOrigin
                    // 锚在底边（§7：面板从底部弹出，就从底边长出来、退场缩回底边）；
                    // alpha 不在这里 —— 它挂在外层 Box，遮罩和面板一起淡，避免双重透明。
                    .graphicsLayer {
                        translationY = dragY.value
                        scaleX = sheetScale.value
                        scaleY = sheetScale.value
                        transformOrigin = TransformOrigin(0.5f, 1f)
                    }
                    .clip(
                        RoundedCornerShape(
                            topStart = BgRadius.r4,
                            topEnd = BgRadius.r4,
                        )
                    )
                    .background(c.surface)
                    // 吃掉面板内部的点击，否则点空白处会穿透到遮罩直接关掉。
                    // 纯吞噬区同样不缩放（pressedScale = 1f）。
                    .pressable(onClick = {}, pressedScale = 1f)
                    .navigationBarsPadding()
                    .displayCutoutPadding()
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
                            text = "选择图片",
                            fontSize = 17.sp,
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = (-0.2).sp,
                            color = c.ink,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "已选 ${selected.size}/$total" +
                                if (collection.animatedUrls.any { it != null }) {
                                    " · 含实况"
                                } else "",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = if (selected.isEmpty()) c.ink3 else c.ink,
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
                            .clip(RoundedCornerShape(50))
                            .background(c.ink.copy(alpha = 0.07f))
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = if (selected.size == total) "取消全选" else "全选",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.5.sp,
                            letterSpacing = 0.4.sp,
                            color = c.ink,
                        )
                    }
                }

                // ── 网格 ──
                // 这里可以用 LazyVerticalGrid：浮层是独立的一屏，不在外层的 LazyColumn 里，
                // 不存在嵌套滚动崩溃的问题（卡片内嵌版之所以手写 chunked(3) 就是怕这个）。
                // 列数按面板宽算（面板限宽 640dp）：横屏/大屏 4–5 列，
                // 竖屏手机仍 3 列，格子不被拉巨大
                val gridColumns = when {
                    panelWidth >= 560.dp -> 5
                    panelWidth >= 430.dp -> 4
                    else -> 3
                }
                LazyVerticalGrid(
                    columns = GridCells.Fixed(gridColumns),
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    // 用下标做 key：图集是静态列表，滚动时能稳定复用格子，
                    // 不加 key 的话每次数量变化都会重建整片网格
                    items(total, key = { it }) { index ->
                        SelectionCell(
                            url = collection.imageUrls[index],
                            index = index,
                            isLive = collection.animatedUrls.getOrNull(index) != null,
                            isSelected = index in selected,
                            onClick = { viewingIndex = index },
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
                            .heightIn(min = 46.dp)
                            // pressable 放在 clip/background 之前：按压缩放把底色一起带上，
                            // 否则只有文字缩、色块不缩，看着像坏了。
                            // 「取消」回滚：先把勾选恢复成打开时快照（实时回写
                            // effect 与退场回调双路都写 initial，不被旧值覆盖）
                            .pressable(onClick = {
                                selected = initial
                                dismissAnimated {
                                    onSelectionChange(initial)
                                    onDismiss()
                                }
                            })
                            .clip(RoundedCornerShape(50))
                            .background(c.ink.copy(alpha = 0.07f))
                            .padding(horizontal = 10.dp, vertical = 10.dp),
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
                            .heightIn(min = 46.dp)
                            .pressable(
                                onClick = {
                                    if (selected.isNotEmpty()) {
                                        // §7：先播退场（反向 materialize）再交回调用方，
                                        // 让确认的关闭也沿进来的同一条路退出
                                        dismissAnimated {
                                            onConfirm(selected.sorted())
                                        }
                                    }
                                },
                                enabled = selected.isNotEmpty(),
                            )
                            .clip(RoundedCornerShape(50))
                            .background(if (selected.isEmpty()) c.ink.copy(alpha = 0.07f) else c.accent)
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (selected.isEmpty()) {
                                "未选择"
                            } else {
                                "下载 ${selected.size} 张"
                            },
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (selected.isEmpty()) c.ink3 else c.accentInk,
                        )
                    }
                }
            }
        }
    }

    // 点图看大图（与图集卡片同一语义）：看图器叠在浮层之上，
    // 关闭回浮层继续选，不带下载键（下载走浮层确认）。
    viewingIndex?.let { index ->
        ImageViewerDialog(
            urls = collection.imageUrls,
            initialIndex = index,
            onDismiss = { viewingIndex = null },
        )
    }
}

/** 浮层里的单张图。点图看大图，勾选圈叠在右上角，序号在左上角。 */
@Composable
private fun SelectionCell(
    url: String,
    index: Int,
    isLive: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    onToggle: () -> Unit,
) {
    val c = LocalBgColors.current
    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            // 点图看大图（同图集卡片）；增减选择只走右上勾选圈。
            // 大面积格子缩放轻一点（0.985），整片网格一起晃会很闹
            .pressable(onClick = onClick, pressedScale = 0.985f)
            .clip(RoundedCornerShape(14.dp))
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
                    .border(2.5.dp, c.accent, RoundedCornerShape(14.dp))
            )
        }

        // 序号
        Box(
            Modifier
                .padding(4.dp)
                .align(Alignment.TopStart)
                // sizeIn(min)+padding（布局审查 L9）：三位数/大字体序号不再裁字，
                // 与图集卡内 wrap-content 角标口径一致
                .sizeIn(minWidth = 16.dp, minHeight = 16.dp)
                .clip(RoundedCornerShape(50))
                .background(Color.Black.copy(alpha = 0.45f))
                .padding(horizontal = 4.dp, vertical = 1.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "${index + 1}",
                fontFamily = FontFamily.Monospace,
                fontSize = 10.5.sp,
                color = Color.White,
            )
        }

        // 实况标记
        if (isLive) {
            Box(
                Modifier
                    .padding(4.dp)
                    .align(Alignment.BottomStart)
                    .clip(RoundedCornerShape(50))
                    .background(Color.Black.copy(alpha = 0.45f))
                    .padding(horizontal = 3.dp, vertical = 1.dp)
            ) {
                Text(
                    text = "实况",
                    fontSize = 10.5.sp,
                    color = Color.White,
                )
            }
        }

        BgCheckBox(
            checked = isSelected,
            overlay = true,
            // 44dp 触控目标（视觉框仍 17dp）。外层 size 与内部 touchSize
            // 必须一致，否则外层钳住热区。
            touchSize = 44.dp,
            onToggle = onToggle,
            modifier = Modifier
                .padding(4.dp)
                .align(Alignment.TopEnd)
                .size(44.dp),
        )
    }
}
