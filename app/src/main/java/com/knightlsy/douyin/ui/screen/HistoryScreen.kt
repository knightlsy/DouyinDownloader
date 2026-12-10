package com.knightlsy.douyin.ui.screen

import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.animateItem
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import com.knightlsy.douyin.data.ContentType
import com.knightlsy.douyin.data.DownloadHistoryItem
import com.knightlsy.douyin.data.HistoryRepository
import com.knightlsy.douyin.ui.components.BgCheckBox
import com.knightlsy.douyin.ui.components.BgMonoLabel
import com.knightlsy.douyin.ui.components.BgSegmented
import com.knightlsy.douyin.ui.components.pressFeedbackOnly
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.screen.components.ImageViewerDialog
import com.knightlsy.douyin.ui.screen.components.VideoPlayerDialog
import com.knightlsy.douyin.ui.theme.BgMotion
import com.knightlsy.douyin.ui.theme.BgRadius
// TODO(theme): 破坏性确认钮需要 danger 语义色，BgColors 还没这个 token，
//  先用 Color.kt 里现成的 StatRed 顶上，theme 侧补 token 后三页统一替换。
import com.knightlsy.douyin.ui.theme.BgSpace
import com.knightlsy.douyin.ui.theme.LocalBgColors
import com.knightlsy.douyin.viewmodel.HistoryViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.knightlsy.douyin.data.ModuleHistoryReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 下载历史。
 *
 * 结构沿用旧版（长按进选择模式 + 清空确认），视觉全部换掉：
 *
 * - 顶栏从粉色 TopAppBar 换成「细线 + 文字操作」。粉色整条铺满太抢，
 *   而且跟首页的主按钮撞色 —— 粉是「主行动」的信号，不能用在导航上。
 * - 每条记录从 60dp 缩略图 + 卡片阴影，换成 44dp 缩略图 + 底部细线。
 *   一屏能从 4 条看到 7 条。
 * - 选择模式用方角勾选（44dp 触摸区），不再是 Material 的 Checkbox。
 * - 「重新解析」图标触摸区从 36dp 提到 44dp。
 * - 单击的首要语义是「看内容」（有本地文件就打开播放器/看图），长按才进多选；
 *   列表区分「加载中 / 空 / 有数据」三态，加载完成前不渲染空态文案。
 * - 工具条按钮热区统一 44dp（HistoryToolbarAction），确认弹窗确认钮用危险色。
 */
@Composable
fun HistoryScreen(
    viewModel: HistoryViewModel = viewModel(),
    onReparse: (String) -> Unit,
) {
    val c = LocalBgColors.current
    val context = LocalContext.current

    val items by viewModel.items.collectAsStateWithLifecycle()
    val selectedIds by viewModel.selectedIds.collectAsStateWithLifecycle()
    val isSelectMode by viewModel.isSelectMode.collectAsStateWithLifecycle()

    var showClearDialog by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }

    // 正在查看内容的历史记录（null = 没在看）
    var viewingItem by remember { mutableStateOf<DownloadHistoryItem?>(null) }

    // 加载态：HistoryViewModel 没暴露 loading（不在本次改动范围），
    // 在这层自己做三态（加载中 / 空 / 有数据）。
    // 做法：先用同一个数据源在 IO 线程热读一次 —— 热读结果为空说明
    // 「真空历史」，直接撤加载态；非空则等 ViewModel 的 items 回流后再撤，
    // 避免「首帧假空态」让用户以为历史丢了。
    var isLoading by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        val warm = withContext(Dispatchers.IO) {
            runCatching { HistoryRepository(context).getAll() }.getOrDefault(emptyList())
        }
        viewModel.loadHistory()
        if (warm.isEmpty()) isLoading = false
    }
    LaunchedEffect(items) { if (items.isNotEmpty()) isLoading = false }

    /* ── 搜索 + 类型过滤（纯 UI 层，不动仓库）──
       查询词 / 过滤下标是 State，在 derivedStateOf 里被读取后按依赖重算：
       敲一个字符只重算一次过滤，其余重组不会反复跑 contains。 */
    var searchQuery by remember { mutableStateOf("") }
    var typeFilter by remember { mutableStateOf(0) } // 0=全部 1=视频 2=图集

    val filteredItems by remember(items) {
        derivedStateOf {
            val q = searchQuery.trim()
            items.filter { item ->
                val typeOk = when (typeFilter) {
                    1 -> item.contentType == ContentType.VIDEO
                    2 -> item.contentType == ContentType.IMAGE_COLLECTION
                    else -> true
                }
                typeOk && (q.isEmpty() ||
                    item.title.contains(q, ignoreCase = true) ||
                    item.author.contains(q, ignoreCase = true))
            }
        }
    }

    LaunchedEffect(Unit) { viewModel.loadHistory() }

    Column(
        Modifier
            .fillMaxSize()
            // 不铺纸色：Theme 已经铺过底，这里再铺一层会把壁纸层整个盖住
            // （这就是「背景功能开了没效果」的根因 —— 跟壁纸读不到无关）
    ) {
        /* ── 操作工具条 ──
           返回键和「下载历史」标题都移到外层 AppHeader 了，这里只留右侧操作。
           注意：原来退出选择模式靠顶栏那个返回键（isSelectMode 时变成 ✕），
           现在它在外层，这里必须补一个「取消」，否则进了选择模式出不来。 */
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = BgSpace.gutter, end = BgSpace.gutter, top = 8.dp, bottom = 10.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isSelectMode) {
                Text(
                    text = "已选 ${selectedIds.size}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.5.sp,
                    color = c.ink2,
                )
                Spacer(Modifier.width(10.dp))
            }

            if (isSelectMode) {
                // 工具条四个入口统一走 HistoryToolbarAction：热区 44dp + 按下反馈
                HistoryToolbarAction(
                    text = "全选",
                    color = c.ink2,
                    onClick = { viewModel.toggleSelectAll() },
                )
                if (selectedIds.isNotEmpty()) {
                    Spacer(Modifier.width(8.dp))
                    HistoryToolbarAction(
                        text = "删除",
                        color = c.accent,
                        onClick = {
                            // 删除是不可撤销的批量操作，和「清空」一样先弹确认
                            showDeleteDialog = true
                        },
                    )
                }
                Spacer(Modifier.width(8.dp))
                HistoryToolbarAction(
                    text = "取消",
                    color = c.ink2,
                    onClick = { viewModel.toggleSelectMode() },
                )
            } else {
                if (items.isNotEmpty()) {
                    HistoryToolbarAction(
                        text = "清空",
                        color = c.ink3,
                        onClick = { showClearDialog = true },
                    )
                }
            }
        }

        // 顶部通宽实线已去掉：Tab 栏自带玻璃底和边框

        /* ── 搜索框 + 类型过滤 ──
           只在非选择模式且列表非空时出现：选择态下顶栏已经被「已选/全选/删除/取消」
           占满，再叠一行搜索框会和选择操作打架。样式沿用 LinkInputCard 的输入框
           （圆角 r2 + raise 底 + 等宽字 12sp + accent 光标）。 */
        if (!isSelectMode && items.isNotEmpty()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = BgSpace.gutter)
                    .heightIn(min = 44.dp)
                    .clip(RoundedCornerShape(BgRadius.r2))
                    .background(c.raise)
                    .padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f)) {
                    if (searchQuery.isEmpty()) {
                        Text(
                            text = "搜索标题或作者…",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            color = c.ink3,
                        )
                    }
                    BasicTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        singleLine = true,
                        textStyle = TextStyle(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            color = c.ink,
                        ),
                        cursorBrush = SolidColor(c.accent),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            BgSegmented(
                options = listOf("全部", "视频", "图集"),
                selectedIndex = typeFilter,
                onSelect = { typeFilter = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = BgSpace.gutter),
            )
            Spacer(Modifier.height(8.dp))
        }

        /* ── 列表 ── 三态：加载中 / 空 / 有数据。
           加载完成前绝不渲染空态文案 —— 慢设备上「暂无下载历史」
           一闪而过再冒出内容，等于告诉用户「历史丢了」。 */
        when {
            isLoading -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(
                            strokeWidth = 2.dp,
                            color = c.ink3,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = "加载中…",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = c.ink3,
                        )
                    }
                }
            }
            items.isEmpty() -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "暂无下载历史",
                            style = MaterialTheme.typography.headlineSmall,
                            color = c.ink2,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "下载过的视频和图集会出现在这里",
                            style = MaterialTheme.typography.bodySmall,
                            color = c.ink3,
                        )
                    }
                }
            }
            filteredItems.isEmpty() -> {
                // 有记录但全被搜索/过滤掉了：和「暂无历史」区分开，不然用户以为数据丢了
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "没有匹配的记录",
                            style = MaterialTheme.typography.headlineSmall,
                            color = c.ink2,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "换个关键词，或把类型过滤切回「全部」",
                            style = MaterialTheme.typography.bodySmall,
                            color = c.ink3,
                        )
                    }
                }
            }
            else -> {
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 32.dp),
            ) {
                items(filteredItems, key = { it.id }) { item ->
                    HistoryItemCard(
                        item = item,
                        isSelected = item.id in selectedIds,
                        isSelectMode = isSelectMode,
                        // §15 列表增删：新记录插到顶部时，下面的卡片平滑下移；
                        // 删除时上位补齐。key 已按 id 稳定，动画不会错位。
                        modifier = Modifier.animateItem(
                            placementSpec = BgMotion.liquidSpring()
                        ),
                        onClick = {
                            if (isSelectMode) {
                                viewModel.toggleSelect(item.id)
                            } else if (item.downloadedFiles.isNotEmpty()) {
                                // 单击的首要预期是「看内容」（wayfinding：能干什么）。
                                // 有本地文件就直接播放/看图，不再复用旧逻辑
                                // 「单击进选择模式」这种第三结果。
                                viewingItem = item
                            } else {
                                // 模块下载的老记录没有本地文件可看，退回旧行为：
                                // 单击 = 选中并进入选择模式（与长按一致）。
                                viewModel.toggleSelectMode()
                                viewModel.toggleSelect(item.id)
                            }
                        },
                        onLongClick = {
                            if (!isSelectMode) {
                                viewModel.toggleSelectMode()
                                viewModel.toggleSelect(item.id)
                            } else {
                                viewModel.toggleSelect(item.id)
                            }
                        },
                        onReparse = {
                            onReparse(item.originalUrl)
                            viewModel.toggleSelectMode()
                        },
                    )
                }
            }
            }
        }
    }

    /* ── 清空确认 ── */
    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            containerColor = c.paper,
            shape = RoundedCornerShape(BgRadius.r2),
            title = {
                Text("清空历史", style = MaterialTheme.typography.headlineSmall, color = c.ink)
            },
            text = {
                Text(
                    "确定要清空所有下载历史吗？已下载的文件不会被删除。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.ink2,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.clearAll()
                    showClearDialog = false
                }) {
                    // 破坏性确认钮用危险色，不和普通确认共用主行动橙
                    Text("清空", color = c.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) {
                    Text("取消", color = c.ink3)
                }
            },
        )
    }

    /* ── 删除选中确认 ──
       和「清空」确认同一套写法（containerColor/shape/按钮配色），只是文案带上条数。 */
    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            containerColor = c.paper,
            shape = RoundedCornerShape(BgRadius.r2),
            title = {
                Text("删除记录", style = MaterialTheme.typography.headlineSmall, color = c.ink)
            },
            text = {
                Text(
                    "确认删除这 ${selectedIds.size} 条记录？此操作无法撤销，已下载的文件不会被删除。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.ink2,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val count = selectedIds.size
                    viewModel.deleteSelected()
                    showDeleteDialog = false
                    Toast.makeText(context, "已删除 $count 条记录", Toast.LENGTH_SHORT).show()
                }) {
                    // 和「清空」弹窗统一：确认钮直接用动词 + 危险色
                    Text("删除", color = c.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }) {
                    Text("取消", color = c.ink3)
                }
            },
        )
    }

    /* ── 查看内容 ──
       复用首页的播放器/看图组件，数据用已下载到本地的文件。
       视频弹窗里的「下载」对本页语义是重新下载：跳回首页按原分享链接再解析一次。 */
    viewingItem?.let { viewed ->
        when (viewed.contentType) {
            ContentType.VIDEO -> {
                val file = viewed.downloadedFiles.firstOrNull().orEmpty()
                // 本地路径必须转成 file:// URI，ExoPlayer 才认
                val playable = if (file.startsWith("/")) {
                    android.net.Uri.fromFile(java.io.File(file)).toString()
                } else file
                VideoPlayerDialog(
                    videoUrl = playable,
                    onDownload = { onReparse(viewed.originalUrl) },
                    onDismiss = { viewingItem = null },
                )
            }
            ContentType.IMAGE_COLLECTION -> ImageViewerDialog(
                urls = viewed.downloadedFiles,
                onDismiss = { viewingItem = null },
            )
        }
    }
}

/**
 * 历史记录单条。
 *
 * 单击看内容（有本地文件时，由外层 [HistoryScreen] 决定打开哪个查看器），
 * 长按/选择模式下单击进入或切换多选。「重新解析」只在非选择模式出现，触摸区 44dp。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HistoryItemCard(
    item: DownloadHistoryItem,
    isSelected: Boolean,
    isSelectMode: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onReparse: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalBgColors.current
    val timeFormat = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }
    // 整行的按下反馈：combinedClickable 关掉涟漪后自己接 pressFeedbackOnly，
    // 保证手指按下那一刻就有反馈（苹果 §1 Response），列表整卡用轻缩放。
    val rowInteraction = remember { MutableInteractionSource() }

    val typeLabel = when (item.contentType) {
        ContentType.VIDEO -> "视频"
        ContentType.IMAGE_COLLECTION -> "图集"
    }

    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = BgSpace.gutter)
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .combinedClickable(
                    interactionSource = rowInteraction,
                    indication = null,
                    onClick = onClick,
                    onLongClick = onLongClick,
                )
                .pressFeedbackOnly(rowInteraction, pressedScale = 0.985f)
                .padding(vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 缩略图
            Box(
                Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(BgRadius.r2))
                    .background(c.raise)
            ) {
                AsyncImage(
                    model = item.coverUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            Spacer(Modifier.width(11.dp))

            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = item.title.ifBlank { "无标题" },
                        style = MaterialTheme.typography.bodyMedium,
                        color = c.ink,
                        maxLines = 1,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    // 模块下载的记录标一下来源：用户得知道这条不是在本应用里下载的，
                    // 「重新解析」对它们不适用（原链接模块没存）
                    if (item.source == ModuleHistoryReader.SOURCE_XPOSED) {
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "模块",
                            fontSize = 9.sp,
                            color = c.accent,
                            modifier = Modifier
                                .clip(RoundedCornerShape(BgRadius.r1))
                                .background(c.accent.copy(alpha = 0.14f))
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "@${item.author.ifBlank { "未知" }} · $typeLabel · ${timeFormat.format(Date(item.downloadTime))}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.sp,
                    letterSpacing = 0.2.sp,
                    color = c.ink3,
                    maxLines = 1,
                )
            }

            if (isSelectMode) {
                BgCheckBox(
                    checked = isSelected,
                    onToggle = onClick,
                )
            } else if (item.originalUrl.isBlank()) {
                // 没有原链接就没法重新解析（老版本模块写下的记录是空串）。
                // 留等宽占位保持右侧对齐。
                Spacer(Modifier.size(44.dp))
            } else {
                Box(
                    Modifier
                        .size(44.dp)
                        // 小图标按下缩放更明显（0.94）才看得出反馈
                        .pressable(onClick = onReparse, pressedScale = 0.94f),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = "重新解析",
                        tint = c.ink3,
                        modifier = Modifier.size(19.dp),
                    )
                }
            }
        }
        // 底部通宽实线已去掉：列表最后一行到 Tab 栏靠留白区分
    }
}

/**
 * 历史工具条的文字按钮（全选/删除/取消/清空共用）。
 *
 * 原来 BgMonoLabel 只带 padding(8/6)，热区高约 27dp，且相邻间距只有 4dp，
 * 误触率极高（苹果 §10：目标 ≥44dp 且相邻留足间距）。这里统一：
 * - heightIn(min = 44.dp) 把热区补到标准高度，文字视觉不变；
 * - pressable 提供按下即时的缩放反馈（§1 Response）。
 */
@Composable
private fun HistoryToolbarAction(
    text: String,
    color: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(BgRadius.r1))
            .pressable(onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        BgMonoLabel(text = text, color = color)
    }
}
