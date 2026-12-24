package com.knightlsy.douyin.ui.screen.components

import android.content.Context
import android.view.inputmethod.InputMethodManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.knightlsy.douyin.ui.components.BgGhostButton
import com.knightlsy.douyin.ui.components.BgGlassTier
import com.knightlsy.douyin.ui.components.BgPrimaryButton
import com.knightlsy.douyin.ui.components.bgGlassSurface
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.theme.BgMotion
import com.knightlsy.douyin.ui.theme.BgRadius
import com.knightlsy.douyin.ui.theme.BgSpace
import com.knightlsy.douyin.ui.theme.LocalBgColors
import kotlinx.coroutines.delay

/**
 * 链接解析卡（样机 .liquid.parse）：一张液态玻璃卡，
 * 上行输入（链接字形 + 输入框 + 清除 + 粘贴胶囊），下行整宽主按钮。
 *
 * - 粘贴常驻：解析成功后原文保留在框里，换一条直接点粘贴覆盖，
 *   不必先手动清空（粘贴即解析，行为与旧版一致）。
 * - 清除按钮有内容才平滑出现（expandHorizontally + fade），
 *   不占位、不让文本区宽度突变跳行。
 * - 解析中输入禁用（结果绑定发起时链接快照），粘贴让位给取消，
 *   超过 3 秒按钮带秒数，证明还在跑不是死了。
 */
@Composable
fun LinkInputCard(
    url: String,
    isLoading: Boolean,
    onUrlChange: (String) -> Unit,
    onPaste: () -> Unit,
    onParse: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    /** 错误条「重新粘贴」聚焦输入框用；不传则不绑定。 */
    focusRequester: FocusRequester? = null,
) {
    val c = LocalBgColors.current
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val view = LocalView.current

    fun dismissKeyboard() {
        focusManager.clearFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    fun submit() {
        if (url.isBlank() || isLoading) return
        dismissKeyboard()
        onParse()
    }

    // TextFieldValue 保光标：String 版 value 每次外部回写（VM 归一化
    // 抽链接、粘贴替换）都会把光标甩到尾部，改中间字符没法改。
    // 本地持有 selection，外部文本变化时按来源决定光标落点：
    // 归一化（旧文包含新文，如分享文案抽出链接）保原位置钳制；
    // 外部替换（粘贴/自动识别/清空）落到尾部。
    var fieldValue by remember {
        mutableStateOf(TextFieldValue(url, TextRange(url.length)))
    }
    LaunchedEffect(url) {
        if (url != fieldValue.text) {
            val old = fieldValue
            fieldValue = if (url.isNotEmpty() && old.text.contains(url)) {
                TextFieldValue(
                    url,
                    TextRange(
                        old.selection.start.coerceIn(0, url.length),
                        old.selection.end.coerceIn(0, url.length),
                    ),
                )
            } else {
                TextFieldValue(url, TextRange(url.length))
            }
        }
    }

    var elapsedSec by remember { mutableStateOf(0) }
    LaunchedEffect(isLoading) {
        elapsedSec = 0
        if (!isLoading) return@LaunchedEffect
        while (true) {
            delay(1_000)
            elapsedSec++
        }
    }

    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = BgSpace.gutter)
            .bgGlassSurface(BgRadius.r3, BgGlassTier.INTERACTIVE)
            .padding(8.dp),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(start = 12.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 链接图标（无 Link 图标依赖，Canvas 画两环一线；灰色不抢输入）
            val linkColor = c.ink3
            Canvas(Modifier.padding(end = 9.dp).size(16.dp)) {
                val stroke = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round)
                drawCircle(linkColor, radius = size.minDimension * 0.26f,
                    center = Offset(size.width * 0.68f, size.height * 0.32f), style = stroke)
                drawCircle(linkColor, radius = size.minDimension * 0.26f,
                    center = Offset(size.width * 0.32f, size.height * 0.68f), style = stroke)
                drawLine(linkColor,
                    start = Offset(size.width * 0.42f, size.height * 0.58f),
                    end = Offset(size.width * 0.58f, size.height * 0.42f),
                    strokeWidth = 1.6.dp.toPx(), cap = StrokeCap.Round)
            }
            Box(Modifier.weight(1f)) {
                if (url.isEmpty()) {
                    Text(
                        text = "粘贴抖音分享链接",
                        fontFamily = FontFamily.SansSerif,
                        fontSize = 14.sp,
                        color = c.ink3,
                        lineHeight = 19.sp,
                    )
                }
                BasicTextField(
                    value = fieldValue,
                    onValueChange = { newValue ->
                        fieldValue = newValue
                        if (newValue.text != url) onUrlChange(newValue.text)
                    },
                    enabled = !isLoading,
                    textStyle = TextStyle(
                        fontFamily = FontFamily.SansSerif,
                        fontSize = 14.sp,
                        color = if (isLoading) c.ink3 else c.ink,
                        lineHeight = 19.sp,
                    ),
                    // 两行：抖音分享文案长，单行会横向滚走
                    maxLines = 2,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Go,
                    ),
                    keyboardActions = KeyboardActions(onGo = { submit() }),
                    cursorBrush = SolidColor(c.ink),
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (focusRequester != null) {
                                Modifier.focusRequester(focusRequester)
                            } else {
                                Modifier
                            },
                        )
                        .semantics { contentDescription = "抖音分享链接输入框" },
                )
            }

            // 清除：有内容才出现，平滑展开不跳行
            AnimatedVisibility(
                visible = url.isNotEmpty() && !isLoading,
                enter = expandHorizontally(BgMotion.liquidSpring()) +
                    fadeIn(tween(BgMotion.ENTER_MS)),
                exit = shrinkHorizontally(BgMotion.liquidSpring()) +
                    fadeOut(tween(BgMotion.EXIT_MS)),
            ) {
                // 触控区 44dp，视觉圆仍 36dp（内层画圆，外层接点击）
                Box(
                    Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .pressable(onClick = { onUrlChange("") }, pressedScale = 0.92f),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(c.ink.copy(alpha = 0.08f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "清空",
                            tint = c.ink2,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                }
            }

            Spacer(Modifier.size(6.dp))

            // 粘贴胶囊常驻（解析中禁用，取消在下行）
            Box(
                Modifier
                    .heightIn(min = 44.dp)
                    .clip(CircleShape)
                    .background(c.ink.copy(alpha = 0.08f))
                    .pressable(
                        onClick = {
                            dismissKeyboard()
                            onPaste()
                        },
                        enabled = !isLoading,
                        pressedScale = 0.94f,
                    )
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "粘贴并解析",
                    fontFamily = FontFamily.SansSerif,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (isLoading) c.ink3 else c.ink,
                    maxLines = 1,
                )
            }
        }

        Spacer(Modifier.height(4.dp))

        if (isLoading) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BgGhostButton(
                    text = "取消",
                    modifier = Modifier.weight(0.45f),
                    height = 52.dp,
                    color = c.ink,
                    onClick = {
                        dismissKeyboard()
                        onCancel()
                    },
                )
                BgPrimaryButton(
                    text = "解析",
                    onClick = { submit() },
                    modifier = Modifier.weight(1f),
                    enabled = false,
                    height = 52.dp,
                    loading = true,
                    loadingText = if (elapsedSec >= 3) "解析中 ${elapsedSec}s" else "解析中",
                )
            }
        } else {
            BgPrimaryButton(
                text = "解析",
                onClick = { submit() },
                modifier = Modifier.fillMaxWidth(),
                enabled = url.isNotBlank(),
                height = 52.dp,
            )
        }
    }
}
