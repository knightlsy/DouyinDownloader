package com.knightlsy.douyin.ui.screen.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.knightlsy.douyin.data.ContentInfo
import com.knightlsy.douyin.ui.components.BgCheckBox
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.components.BgGlassTier
import com.knightlsy.douyin.ui.components.bgGlassSurface
import com.knightlsy.douyin.ui.theme.BgRadius
import com.knightlsy.douyin.ui.theme.BgSpace
import com.knightlsy.douyin.ui.theme.LocalBgColors

/**
 * 图集预览卡。
 *
 * 沿用旧版的三列网格 + 勾选交互，视觉全部换掉：
 *
 * - 网格 2dp 间隙（旧版 6dp），让缩略图连成一片，像一张联系印样
 * - 勾选圈改成方角（A 的精确语言），叠在图上时带半透明白边
 * - 覆盖角标仍然保留四个：图集类型（左上）、已选数（右上）、全选（右上二行）、
 *   「共 N 张 · 点图看大图」（底部居中）
 * - 下载按钮用青色 —— 跟首页视频卡的粉色主按钮区分开：视频是「一条」，
 *   图集是「一批」，两个不同的心智
 *
 * 网格不用 LazyVerticalGrid：这个卡片本身处在 LazyColumn 里，
 * 嵌套两个滚动容器会崩（无限高度约束）。用 Column + 手动 chunked(3) 分组。
 */
@Composable
fun CollectionPreviewCard(
    collection: ContentInfo.ImageCollection,
    onDownloadSelected: (List<String>) -> Unit,
    onImageClick: (Int) -> Unit,
    /**
     * 请求弹出「选图浮层」。
     *
     * 浮层不在这里渲染 —— 本卡是 LazyColumn 的 item，item 被回收（滚动、数据刷新）时
     * 内部的一切都会被销毁，全屏 Dialog 寄生在这里会跟着消失。
     * 提到调用方那层渲染才稳。
     */
    onRequestPick: (ContentInfo.ImageCollection) -> Unit = { onDownloadSelected(it.imageUrls) },
    modifier: Modifier = Modifier,
) {
    val c = LocalBgColors.current
    val total = collection.imageUrls.size

    // 默认全选：图集场景下用户多半想全要，少点一次
    var selected by remember(collection.id) {
        mutableStateOf(collection.imageUrls.indices.toSet())
    }

    val liveCount = collection.animatedUrls.count { it != null }


    Column(modifier.fillMaxWidth().padding(horizontal = BgSpace.gutter)) {

        // ── 工具栏：类型 + 已选数 + 全选 ──
        // 这几个必须放在网格外面。网格是 3 列，浮层若叠在 Box 的 TopEnd 上，
        // 正好压住第 3 张图的勾选框（GridCell 的 BgCheckBox 也在 TopEnd），
        // 用户点不到；同理，左上角标会压住第 1 张图的序号。
        Row(
            Modifier.fillMaxWidth().padding(bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .clip(RoundedCornerShape(BgRadius.r1))
                    .background(c.raise)
                    .padding(horizontal = 7.dp, vertical = 3.dp)
            ) {
                Text(
                    text = if (liveCount > 0) "▦ 图集 · ${liveCount}张实况" else "▦ 图集",
                    fontFamily = FontFamily.Monospace,
                    // 8.5sp 低于可读下限，中文等宽小标签 10sp 起（审查 B 条目 10）。
                    // 字号提上来后字距要收：等宽中文本就宽，1.0 以上会散开。
                    fontSize = 10.sp,
                    letterSpacing = 0.4.sp,
                    color = c.ink3,
                )
            }
            Spacer(Modifier.weight(1f))
            Text(
                text = "已选 ${selected.size}/${total}",
                fontFamily = FontFamily.Monospace,
                fontSize = 9.sp,
                letterSpacing = 0.3.sp,
                color = if (selected.isEmpty()) c.ink3 else c.accent,
            )
            Spacer(Modifier.width(8.dp))
            Box(
                Modifier
                    // pressable 放在 clip/background 之前：按压缩放把底色一起带上。
                    // 小 chip 用 0.94 的幅度，缩太小看不出来。
                    .pressable(
                        onClick = {
                            selected = if (selected.size == total) emptySet() else collection.imageUrls.indices.toSet()
                        },
                        pressedScale = 0.94f,
                    )
                    // 触摸区扩到 48dp，视觉尺寸一点不变 —— 小 chip 靠加大 padding
                    // 会让它视觉上变胖，靠这个 API 只扩热区。
                    .minimumInteractiveComponentSize()
                    .clip(RoundedCornerShape(BgRadius.r1))
                    .background(c.raise)
                    .padding(horizontal = 9.dp, vertical = 4.dp)
            ) {
                Text(
                    text = if (selected.size == total) "取消全选" else "全选",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.sp,
                    letterSpacing = 0.6.sp,
                    color = c.ink,
                )
            }
        }

        // ── 网格 ──
        Column(
            Modifier
                .fillMaxWidth()
                // 临时面档：图集网格是「看完就走的」临时内容，不该和信息卡等重
                .bgGlassSurface(BgRadius.r2, BgGlassTier.EPHEMERAL)
        ) {
                    // 分组结果按图集 id 缓存：原来 chunked(3) 在一次重组里算两遍（遍历 + lastIndex），
                    // 图集有二十张时就是白白构造两个 List<List<String>>。
                    val rows = remember(collection.id) { collection.imageUrls.chunked(3) }
            Box {
                Column(Modifier.fillMaxWidth().padding(2.dp)) {
                    rows.forEachIndexed { rowIdx, row ->
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            row.forEachIndexed { colIdx, url ->
                                val idx = rowIdx * 3 + colIdx
                                GridCell(
                                    url = url,
                                    index = idx,
                                    isLive = collection.animatedUrls.getOrNull(idx) != null,
                                    selected = idx in selected,
                                    modifier = Modifier.weight(1f),
                                    onToggle = {
                                        selected = if (idx in selected) selected - idx else selected + idx
                                    },
                                    onClick = { onImageClick(idx) },
                                )
                            }
                            // 最后一行不足三个时补空位，否则格子会被拉宽
                            repeat(3 - row.size) {
                                Box(Modifier.weight(1f).aspectRatio(1f))
                            }
                        }
                        if (rowIdx != rows.lastIndex) {
                            Spacer(Modifier.height(2.dp))
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // ── 标题 ──
        Text(
            text = collection.title.ifBlank { "无标题" },
            style = MaterialTheme.typography.bodyLarge,
            color = c.ink,
            maxLines = 2,
        )

        Spacer(Modifier.height(6.dp))

        // ── 选择状态 ──
        Text(
            text = when {
                selected.isEmpty() -> "未选择 · 点上方全选，或逐张点选"
                selected.size == total -> "全部 $total 张已选择"
                else -> "已选 ${selected.size} / $total 张"
            },
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            letterSpacing = 0.3.sp,
            color = c.ink3,
        )

        Spacer(Modifier.height(12.dp))

        // ── 下载按钮（青色，与视频卡的粉色区分）──
        Box(
            Modifier
                .fillMaxWidth()
                .height(48.dp)
                // pressable 放在 clip/background 之前：整颗按钮（含底色）一起按压
                .pressable(
                    onClick = {
                        // 留一条日志：出问题时能一眼分清是「点击没触发」
                        // 还是「浮层没渲染」。adb logcat -s ImagePicker
                        android.util.Log.i(
                            "ImagePicker",
                            "点开选图：${collection.imageUrls.size} 张",
                        )
                        onRequestPick(collection)
                    },
                )
                .clip(RoundedCornerShape(BgRadius.r2))
                // 不再依赖「先勾再点」：按钮始终可点，点开浮层在里面选。
                .background(c.success),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (selected.isEmpty()) {
                    "↓  选择并下载图片"
                } else {
                    "↓  下载 ${selected.size} 张图片"
                },
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                letterSpacing = 1.4.sp,
                // 不能硬编码深青（#052A2A）：那个色是照深色主题的绿底（#6FD3A8）选的，
                // 浅色主题的绿是 #287A60，深青压上去只有约 2.9:1，低于 AA 的 4.5:1。
                // 用 paper 让两种主题都成立：深色主题 paper 是深色、压在浅绿上；
                // 浅色主题 paper 是白、压在深绿上。与分段控件选中态的处理一致。
                // （这个函数里没有 c，直接取 CompositionLocal）
                color = LocalBgColors.current.paper,
            )
        }
    }

}
/**
 * 网格单元。
 *
 * 点图片本体 = 看大图；点右上角勾选 = 选中/取消。
 * 两个操作分开，避免「想看图结果选中了」。
 */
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
    Box(
        modifier
            .aspectRatio(1f)
            // 大面积格子缩放轻一点（0.985），整片网格一起晃会很闹
            .pressable(onClick = onClick, pressedScale = 0.985f)
            .clip(RoundedCornerShape(BgRadius.r1))
            .background(c.raise)
            .then(if (selected) Modifier.border(2.dp, c.accent) else Modifier)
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
                .padding(3.dp)
                .clip(RoundedCornerShape(BgRadius.r1))
                .background(Color.Black.copy(alpha = 0.55f))
                .padding(horizontal = 4.dp, vertical = 1.dp)
        ) {
            Text(
                text = "${index + 1}",
                fontFamily = FontFamily.Monospace,
                fontSize = 7.5.sp,
                color = Color.White.copy(alpha = 0.9f),
            )
        }

        // 左下实况标记
        if (isLive) {
            Box(
                Modifier
                    .align(Alignment.BottomStart)
                    .padding(3.dp)
                    .clip(RoundedCornerShape(BgRadius.r1))
                    .background(Color.Black.copy(alpha = 0.6f))
                    .padding(horizontal = 4.dp, vertical = 1.dp)
            ) {
                Text(
                    text = "实况",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 7.5.sp,
                    color = c.success,
                )
            }
        }

        // 右上勾选
        BgCheckBox(
            checked = selected,
            overlay = true,
            onToggle = onToggle,
            modifier = Modifier.align(Alignment.TopEnd),
        )
    }
}
