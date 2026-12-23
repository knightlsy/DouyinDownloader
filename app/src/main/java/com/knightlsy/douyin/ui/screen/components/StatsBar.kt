package com.knightlsy.douyin.ui.screen.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.theme.BgSpace
import com.knightlsy.douyin.ui.theme.LocalBgColors
import com.knightlsy.douyin.viewmodel.DownloadStats

/**
 * 首页三栏细线统计（样机 .stats）：今日下载 / 累计保存 / 保存画质。
 * 上下细线 + 栏间竖线，没有卡片容器。保存画质整栏可点，
 * 小箭头暗示可调，不写说明文字。
 */
@Composable
fun StatsBar(
    todayCount: Int,
    totalCount: Int,
    qualityLabel: String,
    onQualityClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalBgColors.current
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = BgSpace.gutter),
    ) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.hair))
        Row(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatCell("今日下载", "$todayCount 个", Modifier.weight(1f), first = true)
            StatDivider()
            StatCell("累计保存", formatCount(totalCount), Modifier.weight(1f))
            StatDivider()
            Column(
                Modifier
                    .weight(1f)
                    .heightIn(min = 44.dp)
                    .pressable(onClick = onQualityClick, pressedScale = 0.97f)
                    .padding(start = 14.dp, top = 2.dp, bottom = 2.dp),
            ) {
                StatLabel("保存画质")
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = qualityLabel,
                        fontFamily = FontFamily.SansSerif,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = c.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = "⌄",
                        fontSize = 11.sp,
                        color = c.ink3,
                    )
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.hair))
    }
}

/** 旧签名兼容（累计/成功/失败），无调用方时保留不删。 */
@Composable
fun StatsBar(stats: DownloadStats, modifier: Modifier = Modifier) {
    val c = LocalBgColors.current
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = BgSpace.gutter),
    ) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.hair))
        Row(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatCell("累计任务", formatCount(stats.totalDownloads), Modifier.weight(1f), first = true)
            StatDivider()
            StatCell("成功", formatCount(stats.successDownloads), Modifier.weight(1f))
            StatDivider()
            StatCell("失败", formatCount(stats.failedDownloads), Modifier.weight(1f))
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.hair))
    }
}

@Composable
private fun StatCell(label: String, value: String, modifier: Modifier = Modifier, first: Boolean = false) {
    val c = LocalBgColors.current
    Column(modifier.padding(start = if (first) 0.dp else 14.dp)) {
        StatLabel(label)
        Spacer(Modifier.height(6.dp))
        Text(
            text = value,
            fontFamily = FontFamily.SansSerif,
            fontSize = 15.sp,
            fontWeight = FontWeight.ExtraBold,
            color = c.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun StatLabel(text: String) {
    val c = LocalBgColors.current
    Text(
        text = text,
        fontFamily = FontFamily.SansSerif,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.9.sp,
        color = c.ink3,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun StatDivider() {
    val c = LocalBgColors.current
    Box(
        Modifier
            .width(1.dp)
            .height(38.dp)
            .background(c.hair),
    )
}

/** 千分位（1,248），与样机一致。 */
private fun formatCount(value: Int): String =
    java.text.NumberFormat.getIntegerInstance(java.util.Locale.US).format(value)
