package com.knightlsy.douyin.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.knightlsy.douyin.ui.theme.BgMotion
import com.knightlsy.douyin.ui.theme.BgRadius
import com.knightlsy.douyin.ui.theme.LocalBgColors
import com.knightlsy.douyin.ui.theme.REDUCED_MOTION_MS
import com.knightlsy.douyin.ui.theme.rememberReducedMotion
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

/* ════════════════════════════════════════════════════════════════════
 * 顶部胶囊 toast（样机 .toast）+ 底部 sheet（样机 .sheet）
 *
 * 2026-12-23 Liu 定版：toast 不再用系统底部样式，确认框不再用
 * 居中 AlertDialog，全部按样机走。
 *
 * toast 边界：本实现只覆盖 App 进程。抖音进程内的 hook 提示
 * （com.zz.douyin.hook）没有 Compose 宿主、不能往宿主窗口叠
 * 自定义层，仍走系统 Toast，不硬改注入机制。
 * ════════════════════════════════════════════════════════════════════ */

/** 全 App 统一 toast 入口。后一条直接替换前一条，不排队。 */
object AppToast {

    data class Message(val id: Long, val text: String, val long: Boolean)

    private val _current = MutableStateFlow<Message?>(null)
    val current: StateFlow<Message?> = _current.asStateFlow()

    private var nextId = 0L

    fun show(text: String, long: Boolean = false) {
        if (text.isBlank()) return
        _current.value = Message(++nextId, text, long)
    }

    internal fun clear(id: Long) {
        if (_current.value?.id == id) _current.value = null
    }
}

/**
 * toast 宿主：挂在 MainActivity 根部（Theme 内）。
 * 顶部居中、状态栏下方；无 pointerInput，触摸直接穿透，
 * 不挡操作、不压底栏。
 */
@Composable
fun AppToastHost() {
    val c = LocalBgColors.current
    val reduced = rememberReducedMotion()
    val message by AppToast.current.collectAsState()
    // 退出动画期间 message 已置空，保留最后一帧文本防闪空
    var lastText by remember { mutableStateOf("") }
    LaunchedEffect(message?.id) {
        val shown = message ?: return@LaunchedEffect
        lastText = shown.text
        delay(if (shown.long) 3200L else 1900L)
        AppToast.clear(shown.id)
    }

    Box(
        Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(top = 14.dp, start = 16.dp, end = 16.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        AnimatedVisibility(
            visible = message != null,
            enter = if (reduced) {
                fadeIn(tween(REDUCED_MOTION_MS))
            } else {
                fadeIn(tween(220)) + slideInVertically(tween(280)) { -it / 2 }
            },
            exit = if (reduced) {
                fadeOut(tween(REDUCED_MOTION_MS))
            } else {
                fadeOut(tween(BgMotion.EXIT_MS)) +
                    slideOutVertically(tween(BgMotion.EXIT_MS)) { -it / 2 }
            },
        ) {
            Box(
                Modifier
                    .widthIn(max = 420.dp)
                    .clip(CircleShape)
                    // 浅色黑胶囊白字；深色反转浅底深字（accent/accentInk 天然反转）
                    .background(c.accent.copy(alpha = 0.92f), CircleShape)
                    .padding(horizontal = 18.dp, vertical = 11.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = lastText,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = c.accentInk,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * 底部 sheet 骨架（样机 .sheet）：Dialog 全屏窗口，遮罩盖满含底栏；
 * 面板贴底（10dp 边距 + 导航栏 inset）、大圆角、抓手条；
 * 点遮罩 / 下滑抓手区 / 返回均取消；限高 72% 屏高、内容可滚动；
 * 键盘弹起 imePadding 跟随，不错位。
 */
@Composable
fun BgBottomSheet(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = LocalBgColors.current
    val reduced = rememberReducedMotion()
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.38f))
                .pressable(onClick = onDismiss, pressedScale = 1f, role = null),
            contentAlignment = Alignment.BottomCenter,
        ) {
            AnimatedVisibility(
                visible = entered,
                enter = if (reduced) {
                    fadeIn(tween(REDUCED_MOTION_MS))
                } else {
                    slideInVertically(BgMotion.liquidSpring()) { it / 3 } +
                        fadeIn(tween(BgMotion.ENTER_MS))
                },
                exit = fadeOut(tween(BgMotion.EXIT_MS)),
                modifier = Modifier.align(Alignment.BottomCenter),
            ) {
                var dragOffset by remember { mutableFloatStateOf(0f) }
                val dismissThreshold = with(LocalDensity.current) { 90.dp.toPx() }
                Column(
                    Modifier
                        .widthIn(max = 640.dp)
                        .fillMaxWidth()
                        .offset { IntOffset(0, dragOffset.roundToInt().coerceAtLeast(0)) }
                        .padding(horizontal = 10.dp)
                        .navigationBarsPadding()
                        .imePadding()
                        .padding(bottom = 10.dp)
                        .heightIn(max = maxHeight * 0.72f)
                        .bgGlassSurface(BgRadius.r4, BgGlassTier.STRUCTURAL)
                        .background(c.surface.copy(alpha = 0.94f), RoundedCornerShape(BgRadius.r4))
                        .pressable(onClick = {}, pressedScale = 1f, role = null)
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                ) {
                    // 抓手 + 标题区可下滑取消（内容区滚动不抢手势）
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .pointerInput(Unit) {
                                detectVerticalDragGestures(
                                    onDragEnd = {
                                        if (dragOffset > dismissThreshold) onDismiss()
                                        dragOffset = 0f
                                    },
                                    onDragCancel = { dragOffset = 0f },
                                ) { change, dragAmount ->
                                    change.consume()
                                    dragOffset = (dragOffset + dragAmount).coerceAtLeast(0f)
                                }
                            },
                    ) {
                        Box(
                            Modifier
                                .align(Alignment.CenterHorizontally)
                                .size(width = 38.dp, height = 5.dp)
                                .clip(CircleShape)
                                .background(c.ink.copy(alpha = 0.28f)),
                        )
                        Spacer(Modifier.height(14.dp))
                        Text(
                            text = title,
                            modifier = Modifier.padding(horizontal = 10.dp),
                            fontSize = 17.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = c.ink,
                        )
                        Spacer(Modifier.height(10.dp))
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        content = content,
                    )
                }
            }
        }
    }
}

/** sheet 操作按钮（样机 .acts2）：等宽、圆角 16、取消描边、确认实色。 */
@Composable
fun BgSheetButton(
    text: String,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val c = LocalBgColors.current
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier
            .heightIn(min = 48.dp)
            .clip(shape)
            .then(
                when {
                    danger -> Modifier.background(c.danger, shape)
                    primary -> Modifier.background(c.accent, shape)
                    else -> Modifier.border(1.dp, c.hair, shape)
                },
            )
            .pressable(onClick = onClick, pressedScale = 0.97f)
            .padding(horizontal = 10.dp, vertical = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            color = when {
                // danger 深色档 #FF7A6B 压白字对比不足：paper 随主题
                // 浅色近白/深色近黑，两档都保对比（同 HistoryScreen 做法）
                danger -> c.paper
                primary -> c.accentInk
                else -> c.ink
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 确认 sheet：标题 + 说明 + 可选附加内容（如同时删文件勾选）+
 * 取消 / 确认双按钮。危险确认红色实底。
 * [secondaryText] 给三选一场景（多链接：取消 / 只解析第一条 / 全部解析）。
 */
@Composable
fun BgConfirmSheet(
    title: String,
    message: String?,
    confirmText: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    danger: Boolean = false,
    cancelText: String = "取消",
    secondaryText: String? = null,
    onSecondary: (() -> Unit)? = null,
    extra: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val c = LocalBgColors.current
    BgBottomSheet(title = title, onDismiss = onDismiss) {
        if (!message.isNullOrBlank()) {
            Text(
                text = message,
                modifier = Modifier.padding(horizontal = 10.dp),
                fontSize = 13.sp,
                lineHeight = 20.sp,
                color = c.ink2,
            )
            Spacer(Modifier.height(8.dp))
        }
        extra?.invoke(this)
        Spacer(Modifier.height(10.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BgSheetButton(cancelText, Modifier.weight(1f), onClick = onDismiss)
            if (secondaryText != null && onSecondary != null) {
                BgSheetButton(secondaryText, Modifier.weight(1f), onClick = onSecondary)
            }
            BgSheetButton(
                confirmText,
                Modifier.weight(1f),
                primary = !danger,
                danger = danger,
                onClick = onConfirm,
            )
        }
    }
}
