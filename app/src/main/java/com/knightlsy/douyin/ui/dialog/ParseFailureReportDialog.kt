package com.knightlsy.douyin.ui.dialog

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.knightlsy.douyin.ui.theme.LocalBgColors

/**
 * 解析失败手动上报弹窗（Bento 极光玻璃明显版，用户已确认样式）。
 *
 * 只在解析失败时出现；点「上报」才发送，不自动上报。
 * 上报范围在弹窗内写明：失败原因、失败链接、应用版本、抖音版本，
 * 不含账号信息。
 */
@Composable
fun ParseFailureReportDialog(
    message: String,
    isReporting: Boolean,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onReport: () -> Unit,
) {
    val c = LocalBgColors.current
    Dialog(
        onDismissRequest = onCancel,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 28.dp)
                .clip(RoundedCornerShape(30.dp))
                .background(
                    Brush.linearGradient(
                        listOf(
                            Color.White.copy(alpha = 0.88f),
                            Color.White.copy(alpha = 0.55f),
                        ),
                    ),
                )
                .border(1.5.dp, Color.White.copy(alpha = 0.95f), RoundedCornerShape(30.dp)),
        ) {
            // 极光渐变光晕：暖橙 / 薄荷 / 雾蓝三团，明显版
            Canvas(Modifier.matchParentSize()) {
                drawCircle(
                    brush = Brush.radialGradient(
                        listOf(Color(0xFFFFD9C2).copy(alpha = 0.85f), Color.Transparent),
                        center = Offset(size.width * 0.08f, 0f),
                        radius = size.width * 0.75f,
                    ),
                    radius = size.width * 0.75f,
                    center = Offset(size.width * 0.08f, 0f),
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        listOf(Color(0xFFB9F2DD).copy(alpha = 0.8f), Color.Transparent),
                        center = Offset(size.width * 0.95f, size.height * 0.25f),
                        radius = size.width * 0.7f,
                    ),
                    radius = size.width * 0.7f,
                    center = Offset(size.width * 0.95f, size.height * 0.25f),
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        listOf(Color(0xFFC3D9FF).copy(alpha = 0.75f), Color.Transparent),
                        center = Offset(size.width * 0.5f, size.height * 1.05f),
                        radius = size.width * 0.8f,
                    ),
                    radius = size.width * 0.8f,
                    center = Offset(size.width * 0.5f, size.height * 1.05f),
                )
            }
            Column(Modifier.padding(24.dp)) {
                Box(
                    Modifier
                        .size(50.dp)
                        .clip(RoundedCornerShape(17.dp))
                        .background(
                            Brush.linearGradient(
                                listOf(Color(0xFFFFC4A3), Color(0xFFFF7D6B)),
                            ),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("!", fontSize = 26.sp, fontWeight = FontWeight.ExtraBold, color = Color.White)
                }
                Spacer(Modifier.height(16.dp))
                Text("解析失败", fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, color = c.ink)
                Spacer(Modifier.height(7.dp))
                Text(
                    message.ifBlank { "链接可能已失效，或平台暂时限制。可以重试，或上报这次失败帮助定位。" },
                    fontSize = 14.sp,
                    lineHeight = 22.sp,
                    color = c.ink2,
                )
                Spacer(Modifier.height(16.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(19.dp))
                        .background(Color.White.copy(alpha = 0.55f))
                        .border(1.dp, Color.White.copy(alpha = 0.95f), RoundedCornerShape(19.dp))
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    Text(
                        "上报内容：失败原因、失败链接、应用版本、抖音版本\n不包含账号信息",
                        fontSize = 12.5.sp,
                        lineHeight = 20.sp,
                        color = c.ink2,
                    )
                }
                Spacer(Modifier.height(20.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                ) {
                    CapsuleButton("取消", Modifier.weight(1f), filled = false, enabled = !isReporting, onClick = onCancel)
                    CapsuleButton("重试", Modifier.weight(1f), filled = false, enabled = !isReporting, onClick = onRetry)
                    CapsuleButton(
                        if (isReporting) "上报中…" else "上报",
                        Modifier.weight(1.25f),
                        filled = true,
                        enabled = !isReporting,
                        onClick = onReport,
                    )
                }
            }
        }
    }
}

@Composable
private fun CapsuleButton(
    label: String,
    modifier: Modifier = Modifier,
    filled: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val c = LocalBgColors.current
    Box(
        modifier
            .clip(CircleShape)
            .then(
                if (filled) {
                    Modifier.background(
                        Brush.linearGradient(listOf(Color(0xFF34D3A5), Color(0xFF149A72))),
                    )
                } else {
                    Modifier
                        .background(Color.White.copy(alpha = 0.55f))
                        .border(1.dp, Color.White.copy(alpha = 0.9f), CircleShape)
                },
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 13.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            fontSize = 15.sp,
            fontWeight = if (filled) FontWeight.ExtraBold else FontWeight.SemiBold,
            color = if (filled) Color.White else c.ink,
        )
    }
}
