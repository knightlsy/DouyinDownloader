package com.knightlsy.douyin.ui.screen.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.SubcomposeAsyncImage
import com.knightlsy.douyin.data.ContentInfo
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.formatCount
import com.knightlsy.douyin.ui.formatDuration
import com.knightlsy.douyin.ui.theme.BgRadius
import com.knightlsy.douyin.ui.theme.BgSpace
import com.knightlsy.douyin.ui.theme.LocalBgColors

/**
 * 视频预览卡。
 *
 * 骨架来自 A（Cinema）：封面占最大视觉权重，信息压在下面，UI 不抢戏。
 *
 * 三处对旧版的修正：
 *
 * 1. **封面用固定的 236dp 高度 + 明确底色**。旧版封面偶发不渲染 —— 深色底
 *    完全消失，只剩底下的按钮。给 Box 一个确定的背景色、AsyncImage 铺满，
 *    即使图挂了也是一块可见的占位，不会整个盒子塌掉。
 *
 * 2. **播放按钮换成真正的 PlayArrow**。旧版用的是 `ic_cloud_download`
 *    （一朵云 + 下箭头），放在封面中央看着像「下载」而不是「播放」。
 *
 * 3. **播放按钮自己的点击区独立**。旧版整张封面不可点、按钮也不是独立可点元素，
 *    结果「点封面没反应」。现在封面本身可点（打开播放器），中央按钮只是视觉提示。
 */
@Composable
fun VideoPreviewCard(
    video: ContentInfo.Video,
    onPlay: () -> Unit,
    onDownload: () -> Unit,
    modifier: Modifier = Modifier,
    // 画质档位（审查 23）：标签+大小文本，选中下标与回调
    qualityOptions: List<Pair<String, String?>> = emptyList(),
    selectedQuality: Int = 0,
    onQualityChange: (Int) -> Unit = {},
    onDownloadAudio: () -> Unit = {},
    onDownloadCover: () -> Unit = {},
) {
    val c = LocalBgColors.current

    Column(modifier.fillMaxWidth().padding(horizontal = BgSpace.gutter)) {
        // ── 封面 ──
        Box(
            Modifier
                .fillMaxWidth()
                .height(236.dp)
                .clip(RoundedCornerShape(BgRadius.r2))
                .background(c.raise)
                .pressable(pressedScale = 0.985f, onClick = onPlay)
        ) {
            // 封面加载失败给占位说明，不留一块无解释的深色底
            SubcomposeAsyncImage(
                model = video.coverUrl,
                contentDescription = video.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
                error = {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            text = "封面加载失败",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.5.sp,
                            color = c.ink3,
                        )
                    }
                },
            )

            // 左上角：实际将下载的档位（审查 23：旧版标源分辨率，
            // 4K 源标 2160p 实际只下 1080P，误导）。源分辨率放档位行说明。
            val badgeLabel = qualityOptions.getOrNull(selectedQuality)?.first
                ?: if (video.width > 0 && video.height > 0) {
                    "${minOf(video.width, video.height).coerceAtMost(1080)}p"
                } else null
            if (badgeLabel != null) {
                Box(
                    Modifier
                        .align(Alignment.TopStart)
                        .padding(9.dp)
                        .clip(RoundedCornerShape(BgRadius.r1))
                        .background(c.accent)
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = badgeLabel,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.5.sp,
                        letterSpacing = 0.5.sp,
                        color = c.accentInk,
                    )
                }
            }

            // 左下角：时长
            if (video.duration > 0) {
                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .padding(9.dp)
                        .clip(RoundedCornerShape(BgRadius.r1))
                        .background(Color.Black.copy(alpha = 0.55f))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = formatDuration(video.duration),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.5.sp,
                        color = Color.White,
                    )
                }
            }

            // 中央播放键：视觉提示，点击由外层 Box 接管
            Box(
                Modifier
                    .align(Alignment.Center)
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.38f))
                    .border(1.5.dp, Color.White.copy(alpha = 0.88f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.PlayArrow,
                    contentDescription = "播放",
                    tint = Color.White,
                    modifier = Modifier.size(26.dp),
                )
            }
        }

        Spacer(Modifier.height(11.dp))

        // ── 标题 ──
        Text(
            text = video.title.ifBlank { "无标题" },
            style = MaterialTheme.typography.bodyLarge,
            color = c.ink,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )

        Spacer(Modifier.height(7.dp))

        // ── 元信息一行 ──
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // 作者名 weight(fill=false)（布局审查 L8）：长作者名先省略，
            // 点赞/评论数保底不被挤到 0 宽
            MonoMeta(
                "@${video.author.ifBlank { "未知作者" }}",
                modifier = Modifier.weight(1f, fill = false),
            )
            if (video.diggCount > 0) MonoMeta("♥ ${formatCount(video.diggCount)}")
            if (video.commentCount > 0) MonoMeta("💬 ${formatCount(video.commentCount)}")
        }

        // ── 画质档位（审查 23）──
        if (qualityOptions.size > 1) {
            Spacer(Modifier.height(13.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                qualityOptions.forEachIndexed { index, (label, sizeText) ->
                    val selected = index == selectedQuality
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(BgRadius.r2))
                            .background(if (selected) c.accent else c.raise)
                            .border(
                                1.dp,
                                if (selected) c.accent else c.hair,
                                RoundedCornerShape(BgRadius.r2),
                            )
                            .pressable(pressedScale = 0.96f, onClick = { onQualityChange(index) })
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (sizeText != null) "$label · $sizeText" else label,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.5.sp,
                            color = if (selected) c.accentInk else c.ink2,
                            maxLines = 1,
                        )
                    }
                }
            }
            if (video.width > 0 && video.height > 0 &&
                minOf(video.width, video.height) > 1080
            ) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "源视频 ${video.width}×${video.height}，网页接口最高提供 1080P",
                    fontSize = 10.5.sp,
                    color = c.ink3,
                )
            }
        }

        Spacer(Modifier.height(13.dp))

        // ── 下载 ──
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                Modifier
                    .weight(1f)
                    // heightIn(min)（布局审查 L19）：内部只有 Text、无 fill 链，安全
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(BgRadius.r2))
                    .background(c.accent)
                    .pressable(pressedScale = 0.972f, onClick = onDownload)
                    .padding(horizontal = 10.dp, vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "↓  下载视频",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.5.sp,
                    letterSpacing = 1.4.sp,
                    color = c.accentInk,
                )
            }
            Box(
                Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(BgRadius.r2))
                    .border(1.dp, c.hair, RoundedCornerShape(BgRadius.r2))
                    .pressable(pressedScale = 0.94f, onClick = onPlay),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.PlayArrow,
                    contentDescription = "预览",
                    tint = c.ink2,
                    modifier = Modifier.size(20.dp),
                )
            }
        }

        // ── 音频 / 封面（审查 23）──
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SecondaryAction("↓ 音频 MP3", Modifier.weight(1f), onDownloadAudio)
            SecondaryAction("↓ 封面图", Modifier.weight(1f), onDownloadCover)
        }
    }
}

@Composable
private fun SecondaryAction(text: String, modifier: Modifier, onClick: () -> Unit) {
    val c = LocalBgColors.current
    Box(
        modifier
            .height(40.dp)
            .clip(RoundedCornerShape(BgRadius.r2))
            .border(1.dp, c.hair, RoundedCornerShape(BgRadius.r2))
            .pressable(pressedScale = 0.972f, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            letterSpacing = 1.sp,
            color = c.ink2,
        )
    }
}

@Composable
private fun MonoMeta(text: String, modifier: Modifier = Modifier) {
    val c = LocalBgColors.current
    Text(
        text = text,
        modifier = modifier,
        fontFamily = FontFamily.Monospace,
        fontSize = 10.5.sp,
        letterSpacing = 0.2.sp,
        color = c.ink3,
        maxLines = 1,
        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
    )
}
