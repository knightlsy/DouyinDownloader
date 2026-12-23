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
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import com.knightlsy.douyin.ui.components.AuthorNameText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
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
import coil.compose.AsyncImage
import com.knightlsy.douyin.data.ContentInfo
import com.knightlsy.douyin.ui.components.AppToast
import com.knightlsy.douyin.ui.components.BgCheckBox
import com.knightlsy.douyin.ui.components.BgDisclosure
import com.knightlsy.douyin.ui.components.BgGlassTier
import com.knightlsy.douyin.ui.components.BgPrimaryButton
import com.knightlsy.douyin.ui.components.bgGlassSurface
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.theme.BgRadius
import com.knightlsy.douyin.ui.theme.BgSpace
import com.knightlsy.douyin.ui.theme.LocalBgColors

/**
 * 图集解析结果卡：液态玻璃卡 + 三列选图网格。
 *
 * - 勾选状态由调用方持有（受控）：卡片勾选与选图浮层共用同一份。
 *   主按钮直接下载已选（[onDownloadSelected]），「选图」次级入口进浮层
 *   看到的还是这 N 张，不会被重置成全选。
 * - 默认只展示前 2 行，展开走 [BgDisclosure] 平滑撑开且不限张数
 *   （「展开全部」就该是全部，不再悄悄截到 18 张）。
 * - 列数按卡宽算：竖屏 3 列，横屏/大屏 4–6 列，格子不被拉巨大。
 * - 实况图带「实况」标记；点图看大图，点右上勾选才增减选择。
 * 网格不用 LazyVerticalGrid：本卡在 LazyColumn 里，嵌套滚动会崩，
 * 用 Column + 手动 chunked(columns)。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun CollectionPreviewCard(
    collection: ContentInfo.ImageCollection,
    /** 当前勾选（调用方持有，与选图浮层共用同一份状态）。 */
    selected: Set<Int>,
    onSelectedChange: (Set<Int>) -> Unit,
    onImageClick: (Int) -> Unit,
    /**
     * 请求弹出「选图浮层」。浮层不在这里渲染 —— 本卡是 LazyColumn 的
     * item，item 被回收时内部 Dialog 会跟着消失；提到调用方那层渲染。
     */
    onRequestPick: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * 直接下载当前勾选（调用方持有勾选状态、已有 startDownloadSelectedIndices
     * 接线）。不传时主按钮退回开选图浮层，文案改「选图下载」不冒充直下。
     */
    onDownloadSelected: (() -> Unit)? = null,
    /** 已下载过时主按钮文案改「再下载一份」。 */
    alreadyDownloaded: Boolean = false,
    /** 原分享链接（解析快照）；长按标题复制「标题 + 原链接」用，空则只复制标题。 */
    originalUrl: String = "",
) {
    val c = LocalBgColors.current
    val context = LocalContext.current
    val titleInteraction = remember { MutableInteractionSource() }
    val downloadSelected = onDownloadSelected
    val total = collection.imageUrls.size
    var expanded by rememberSaveable(collection.id) { mutableStateOf(false) }
    val liveCount = collection.animatedUrls.count { it != null }

    BoxWithConstraints(modifier.fillMaxWidth()) {
        // 列数按可用宽算（扣页边距+卡内边距）：格子约 100dp 一档，
        // 竖屏手机 3 列，横屏/折叠屏展开 5–6 列不再三列巨格。
        val gridWidth = maxWidth - BgSpace.gutter * 2 - 28.dp
        val columns = when {
            gridWidth >= 680.dp -> 6
            gridWidth >= 520.dp -> 5
            gridWidth >= 380.dp -> 4
            else -> 3
        }
        val allRows = remember(collection.id, columns) {
            collection.imageUrls.chunked(columns)
        }
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = BgSpace.gutter)
                .bgGlassSurface(BgRadius.r3, BgGlassTier.INTERACTIVE)
                .padding(14.dp),
        ) {
        // 标题 + 作者（长按标题复制「标题 + 原链接」，无可见按钮）
        Text(
            text = collection.title.ifBlank { "无标题" },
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
                            collection.title.ifBlank { "无标题" },
                            originalUrl,
                        )
                    },
                ),
        )
        Spacer(Modifier.height(5.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            AuthorNameText(
                author = collection.author,
                secUid = collection.authorSecUid,
                color = c.ink3,
            )
            Text(
                text = " · 图集 · 共 $total 张" +
                    if (liveCount > 0) " · ${liveCount}张实况" else "",
                fontSize = 12.sp,
                color = c.ink3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(Modifier.height(12.dp))

        // 工具行：已选数 + 全选
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (selected.isEmpty()) "未选择" else "已选 ${selected.size}/$total",
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (selected.isEmpty()) c.ink3 else c.ink,
                modifier = Modifier.weight(1f),
            )
            Box(
                Modifier
                    .heightIn(min = 44.dp)
                    .clip(CircleShape)
                    .background(c.ink.copy(alpha = 0.07f))
                    .pressable(
                        onClick = {
                            onSelectedChange(
                                if (selected.size == total) emptySet()
                                else collection.imageUrls.indices.toSet(),
                            )
                        },
                        pressedScale = 0.94f,
                    )
                    .padding(horizontal = 13.dp, vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (selected.size == total) "取消全选" else "全选",
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = c.ink,
                    maxLines = 1,
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        // 网格：前 2 行常显，其余平滑展开（展开不限张数）
        Column(Modifier.fillMaxWidth()) {
            allRows.take(2).forEachIndexed { rowIdx, row ->
                if (rowIdx > 0) Spacer(Modifier.height(6.dp))
                GridRow(
                    collection, row, rowIdx, columns,
                    selected, onSelectedChange, onImageClick,
                )
            }
            if (allRows.size > 2) {
                BgDisclosure(visible = expanded) {
                    Column {
                        allRows.drop(2).forEachIndexed { i, row ->
                            Spacer(Modifier.height(6.dp))
                            GridRow(
                                collection, row, i + 2, columns,
                                selected, onSelectedChange, onImageClick,
                            )
                        }
                    }
                }
            }
        }

        if (total > columns * 2) {
            Spacer(Modifier.height(10.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp)
                    .clip(CircleShape)
                    .border(1.dp, c.hair, CircleShape)
                    .pressable(onClick = { expanded = !expanded })
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (expanded) "收起 ⌃" else "共 $total 张 · 展开全部 ⌄",
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = c.ink2,
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        if (selected.isNotEmpty() && downloadSelected != null) {
            // 主按钮真下载已选；选图降为次级入口（浮层仍可改勾选）
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BgPrimaryButton(
                    text = if (alreadyDownloaded) {
                        "再下载一份 · ${selected.size} 张"
                    } else {
                        "下载 ${selected.size} 张图片"
                    },
                    onClick = downloadSelected,
                    modifier = Modifier.weight(1f),
                    height = 50.dp,
                )
                Box(
                    Modifier
                        .heightIn(min = 50.dp)
                        .clip(CircleShape)
                        .border(1.dp, c.hair, CircleShape)
                        .pressable(
                            onClick = {
                                android.util.Log.i(
                                    "ImagePicker",
                                    "点开选图：${collection.imageUrls.size} 张",
                                )
                                onRequestPick()
                            },
                            pressedScale = 0.96f,
                        )
                        .padding(horizontal = 18.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "选图",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = c.ink2,
                        maxLines = 1,
                    )
                }
            }
        } else {
            BgPrimaryButton(
                text = when {
                    selected.isEmpty() -> "选择图片"
                    alreadyDownloaded -> "选图下载 · 再下载一份"
                    else -> "选图下载 ${selected.size} 张"
                },
                onClick = {
                    android.util.Log.i(
                        "ImagePicker",
                        "点开选图：${collection.imageUrls.size} 张",
                    )
                    onRequestPick()
                },
                modifier = Modifier.fillMaxWidth(),
                height = 50.dp,
            )
        }
        }
    }
}

@Composable
private fun GridRow(
    collection: ContentInfo.ImageCollection,
    row: List<String>,
    rowIdx: Int,
    columns: Int,
    selected: Set<Int>,
    onSelectedChange: (Set<Int>) -> Unit,
    onImageClick: (Int) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        row.forEachIndexed { colIdx, url ->
            val idx = rowIdx * columns + colIdx
            GridCell(
                url = url,
                index = idx,
                isLive = collection.animatedUrls.getOrNull(idx) != null,
                selected = idx in selected,
                modifier = Modifier.weight(1f),
                onToggle = {
                    onSelectedChange(
                        if (idx in selected) selected - idx else selected + idx,
                    )
                },
                onClick = { onImageClick(idx) },
            )
        }
        repeat(columns - row.size) {
            Box(Modifier.weight(1f).aspectRatio(1f))
        }
    }
}

/** 网格单元：点图片看大图，点右上勾选增减选择。 */
@Composable
private fun GridCell(
    url: String,
    index: Int,
    isLive: Boolean,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onToggle: () -> Unit,
    onClick: () -> Unit,
) {
    val c = LocalBgColors.current
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier
            .aspectRatio(1f)
            .pressable(onClick = onClick, pressedScale = 0.97f)
            .clip(shape)
            .background(c.raise)
            .then(if (selected) Modifier.border(2.5.dp, c.accent, shape) else Modifier),
    ) {
        AsyncImage(
            model = url,
            contentDescription = "第 ${index + 1} 张",
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )

        // 左上序号
        Box(
            Modifier
                .align(Alignment.TopStart)
                .padding(5.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.45f))
                .padding(horizontal = 6.dp, vertical = 2.dp),
        ) {
            Text(
                text = "${index + 1}",
                fontFamily = FontFamily.Monospace,
                fontSize = 10.5.sp,
                color = Color.White.copy(alpha = 0.92f),
            )
        }

        // 左下实况标记：绿点 + 白字
        if (isLive) {
            Row(
                Modifier
                    .align(Alignment.BottomStart)
                    .padding(5.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.5f))
                    .padding(horizontal = 7.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(c.success),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "实况",
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                )
            }
        }

        BgCheckBox(
            checked = selected,
            overlay = true,
            touchSize = 44.dp,
            onToggle = onToggle,
            modifier = Modifier.align(Alignment.TopEnd),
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
