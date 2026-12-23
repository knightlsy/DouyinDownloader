package com.knightlsy.douyin.ui.screen.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.material3.Text
import com.knightlsy.douyin.ui.components.AuthorNameText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.SubcomposeAsyncImage
import com.knightlsy.douyin.data.ContentInfo
import com.knightlsy.douyin.ui.components.AppToast
import com.knightlsy.douyin.ui.components.BgGlassTier
import com.knightlsy.douyin.ui.components.BgPrimaryButton
import com.knightlsy.douyin.ui.components.bgGlassSurface
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.formatCount
import com.knightlsy.douyin.ui.formatDuration
import com.knightlsy.douyin.ui.theme.BgRadius
import com.knightlsy.douyin.ui.theme.BgSpace
import com.knightlsy.douyin.ui.theme.LocalBgColors

/**
 * 视频解析结果卡（样机 .result）：液态玻璃卡，封面缩略图可点播放，
 * 标题/作者/元信息在右，整宽下载主按钮，下行封面/MP3 胶囊。
 * 预览只留封面点击 + 播放图标，不再设「预览播放」文字钮（重复入口）。
 *
 * 画质不再在单条结果里选档 —— 全局「保存画质」（首页统计条）决定
 * 候选序列，这里只在元信息里标当前档位与探测到的大小。
 * [qualityOptions]/[selectedQuality]/[onQualityChange] 参数保留兼容
 * 调用方，[selectedQuality] 指向的标签即当前档位展示。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun VideoPreviewCard(
    video: ContentInfo.Video,
    onPlay: () -> Unit,
    onDownload: () -> Unit,
    modifier: Modifier = Modifier,
    qualityOptions: List<Pair<String, String?>> = emptyList(),
    selectedQuality: Int = 0,
    onQualityChange: (Int) -> Unit = {},
    onDownloadAudio: () -> Unit = {},
    onDownloadCover: () -> Unit = {},
    /** 主按钮文案：已下载过时调用方传「再下载一份」。 */
    downloadLabel: String = "下载视频",
    /** 点元信息里的画质文字打开保存画质 sheet；不传则画质只是展示。 */
    onQualityClick: (() -> Unit)? = null,
    /** 原分享链接（解析快照）；长按标题复制「标题 + 原链接」用，空则只复制标题。 */
    originalUrl: String = "",
) {
    val c = LocalBgColors.current
    val context = LocalContext.current
    val titleInteraction = remember { MutableInteractionSource() }
    val qualityClick = onQualityClick
    val quality = qualityOptions.getOrNull(selectedQuality)
    val qualityLabel = quality?.first
        ?: if (video.width > 0 && video.height > 0) {
            "${minOf(video.width, video.height).coerceAtMost(1080)}p"
        } else null

    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = BgSpace.gutter)
            .bgGlassSurface(BgRadius.r3, BgGlassTier.INTERACTIVE)
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // 封面缩略图：点按播放
            Box(
                Modifier
                    .size(width = 54.dp, height = 70.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(c.raise)
                    .pressable(pressedScale = 0.96f, onClick = onPlay),
                contentAlignment = Alignment.Center,
            ) {
                SubcomposeAsyncImage(
                    model = video.coverUrl,
                    contentDescription = video.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                    error = {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                text = "视频",
                                fontSize = 11.sp,
                                color = c.ink3,
                            )
                        }
                    },
                )
                Box(
                    Modifier
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.38f))
                        .border(1.dp, Color.White.copy(alpha = 0.85f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.PlayArrow,
                        contentDescription = "播放",
                        tint = Color.White,
                        modifier = Modifier.size(15.dp),
                    )
                }
                if (video.duration > 0) {
                    Box(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 4.dp)
                            .clip(RoundedCornerShape(50))
                            .background(Color.Black.copy(alpha = 0.55f))
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    ) {
                        Text(
                            text = formatDuration(video.duration),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            color = Color.White,
                            maxLines = 1,
                        )
                    }
                }
            }

            Spacer(Modifier.width(13.dp))

            Column(Modifier.weight(1f)) {
                // 长按标题复制「标题 + 原链接」（无可见按钮，隐藏入口）
                Text(
                    text = video.title.ifBlank { "无标题" },
                    fontFamily = FontFamily.SansSerif,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    lineHeight = 20.sp,
                    color = c.ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .semantics {
                            contentDescription = "标题，长按复制标题和原链接"
                        }
                        .combinedClickable(
                            interactionSource = titleInteraction,
                            indication = null,
                            onClick = {},
                            onLongClick = {
                                copyTitleAndLink(
                                    context,
                                    video.title.ifBlank { "无标题" },
                                    originalUrl,
                                )
                            },
                        ),
                )
                Spacer(Modifier.height(5.dp))
                // 画质文字可点打开保存画质 sheet（与统计条同一入口）；
                // 其余元信息不可点，避免整行误触。画质段加粗一档示意可点。
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AuthorNameText(
                        author = video.author,
                        secUid = video.authorSecUid,
                        color = c.ink3,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Text(
                        text = " · 视频 · 无水印",
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = c.ink3,
                        maxLines = 1,
                    )
                    if (qualityLabel != null) {
                        Text(
                            text = buildString {
                                append(" · $qualityLabel")
                                quality?.second?.let { append(" · $it") }
                                if (qualityClick != null) append(" ›")
                            },
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            fontWeight = if (qualityClick != null) {
                                FontWeight.SemiBold
                            } else {
                                FontWeight.Normal
                            },
                            color = if (qualityClick != null) c.ink2 else c.ink3,
                            maxLines = 1,
                            modifier = if (qualityClick != null) {
                                Modifier
                                    .clip(CircleShape)
                                    .pressable(
                                        pressedScale = 0.96f,
                                        onClick = qualityClick,
                                    )
                                    .padding(horizontal = 4.dp, vertical = 10.dp)
                            } else {
                                Modifier
                            },
                        )
                    }
                }
                if (video.diggCount > 0 || video.commentCount > 0) {
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = buildString {
                            if (video.diggCount > 0) append("♥ ${formatCount(video.diggCount)}")
                            if (video.diggCount > 0 && video.commentCount > 0) append("  ")
                            if (video.commentCount > 0) append("评论 ${formatCount(video.commentCount)}")
                        },
                        fontSize = 12.sp,
                        color = c.ink3,
                        maxLines = 1,
                    )
                }
            }
        }

        if (video.width > 0 && video.height > 0 &&
            minOf(video.width, video.height) > 1080
        ) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = "源视频 ${video.width}×${video.height}，网页接口最高提供 1080p",
                fontSize = 11.sp,
                color = c.ink3,
            )
        }

        Spacer(Modifier.height(13.dp))

        BgPrimaryButton(
            text = downloadLabel,
            onClick = onDownload,
            modifier = Modifier.fillMaxWidth(),
            height = 50.dp,
        )

        Spacer(Modifier.height(8.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MiniAction("下载封面", Modifier.weight(1f), onDownloadCover)
            MiniAction("下载 MP3", Modifier.weight(1f), onDownloadAudio)
        }
    }
}

@Composable
private fun MiniAction(text: String, modifier: Modifier, onClick: () -> Unit) {
    val c = LocalBgColors.current
    Box(
        modifier
            .heightIn(min = 44.dp)
            .clip(CircleShape)
            .border(1.dp, c.hair, CircleShape)
            .pressable(pressedScale = 0.96f, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            fontFamily = FontFamily.SansSerif,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Bold,
            color = c.ink2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 长按标题复制「标题 + 原链接」；原链接为空只复制标题。 */
private fun copyTitleAndLink(context: Context, title: String, originalUrl: String) {
    val text = if (originalUrl.isBlank()) title else "$title\n$originalUrl"
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("douyin-title-link", text))
    AppToast.show("已复制")
}
