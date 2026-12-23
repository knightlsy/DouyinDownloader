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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.SubcomposeAsyncImage
import com.knightlsy.douyin.data.ContentType
import com.knightlsy.douyin.data.DownloadHistoryItem
import com.knightlsy.douyin.data.HistoryFiles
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.knightlsy.douyin.data.ModuleHistoryReader
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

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
    /**
     * 空历史时「去解析下载」的跳转入口。默认 null = 不显示按钮：
     * 导航接线在 AppNavigation（本文件域外），接上后传入切到主页的动作即可。
     */
    onGoParse: (() -> Unit)? = null,
) {
    val c = LocalBgColors.current
    val context = LocalContext.current

    val items by viewModel.items.collectAsStateWithLifecycle()
    val selectedIds by viewModel.selectedIds.collectAsStateWithLifecycle()
    val isSelectMode by viewModel.isSelectMode.collectAsStateWithLifecycle()
    val totalFiltered by viewModel.totalFiltered.collectAsStateWithLifecycle()
    val allSelected by viewModel.allSelected.collectAsStateWithLifecycle()
    val isSelectingAll by viewModel.isSelectingAll.collectAsStateWithLifecycle()
    val vmQuery by viewModel.query.collectAsStateWithLifecycle()
    val vmTypeFilter by viewModel.typeFilter.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current

    var showClearDialog by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }

    // 正在查看内容的历史记录（null = 没在看）；文件已确认存在的子集
    var viewingItem by remember { mutableStateOf<DownloadHistoryItem?>(null) }
    // 本地文件失效/仅记录的提示弹窗（null = 不显示）
    var fileNoticeItem by remember { mutableStateOf<DownloadHistoryItem?>(null) }
    var fileNoticeText by remember { mutableStateOf("") }

    // 加载态/分页/是否有历史都由 ViewModel 暴露。
    // 原来这层自己热读一遍全量数据判空、再调两次 loadHistory，
    // 进页面等于 Room 全表 + JSONL 全量解析读三遍；现在只加载一次第一页。
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val hasAny by viewModel.hasAny.collectAsStateWithLifecycle()
    val hasMore by viewModel.hasMore.collectAsStateWithLifecycle()
    val loadError by viewModel.loadError.collectAsStateWithLifecycle()
    val vmError by viewModel.error.collectAsStateWithLifecycle()
    val vmMessage by viewModel.message.collectAsStateWithLifecycle()

    // 删除/清空等操作的结果提示：IO 真完成才发（条目 19，不再先报成功）
    LaunchedEffect(vmMessage) {
        vmMessage?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            viewModel.clearMessage()
        }
    }

    LaunchedEffect(Unit) { viewModel.loadHistory() }

    /* ── 搜索 + 类型过滤（下推到数据层）──
       分页后 UI 手里只有已加载的页，在这层过滤会漏掉没翻到的记录；
       条件变化时通知 ViewModel 从第一页按新条件查，仍覆盖全部历史。
       状态归 ViewModel（切 Tab 不重置、不整页重载）；输入框本地文本
       rememberSaveable，敲字防抖 300ms 才查，不再每敲一字查一次。 */
    var searchQuery by rememberSaveable { mutableStateOf(vmQuery) }
    val typeFilter = when (vmTypeFilter) {
        ContentType.VIDEO -> 1
        ContentType.IMAGE_COLLECTION -> 2
        // 音频/实况只在「全部」里出现，过滤器不单独设档
        else -> 0
    }

    LaunchedEffect(searchQuery) {
        // 读 ViewModel 实时值而非组合捕获值：点「清除搜索和过滤」后，
        // 旧捕获的类型过滤不能在防抖到期时把已清掉的过滤复活。
        if (searchQuery == viewModel.query.value) return@LaunchedEffect
        delay(300)
        viewModel.setFilter(searchQuery, viewModel.typeFilter.value)
    }

    // 滚动接近底部（还剩 10 条）时取下一页。
    // 触发条件读 layoutInfo.totalItemsCount（实时总数），不捕获 items.size：
    // 旧写法闭包里的 size 不随新页更新，滚过初始 size-10 后每次滚动都连环 loadMore。
    val listState = rememberLazyListState()
    val hasMoreNow by rememberUpdatedState(hasMore)
    LaunchedEffect(listState) {
        snapshotFlow {
            val info = listState.layoutInfo
            (info.visibleItemsInfo.lastOrNull()?.index ?: 0) to info.totalItemsCount
        }.collect { (lastVisible, total) ->
            if (hasMoreNow && total > 0 && lastVisible >= total - 10) viewModel.loadMore()
        }
    }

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
                    // 计数格式统一「已选 N/M」；总数还不知道时只报已选数。
                    // weight+单行省略（布局审查 L1）：总数三位数/大字体时计数先让位，
                    // 「取消」不能被挤出屏。总数只在这里报，全选键不再重复带总数。
                    text = totalFiltered?.let { "已选 ${selectedIds.size}/$it" }
                        ?: "已选 ${selectedIds.size}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.5.sp,
                    color = c.ink2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(4.dp))
            }

            if (isSelectMode) {
                // 工具条四个入口统一走 HistoryToolbarAction：热区 44dp + 按下反馈
                HistoryToolbarAction(
                    // 全选覆盖当前过滤下的全部记录（数据层收集），不是只选已加载页
                    text = when {
                        isSelectingAll -> "全选中…"
                        allSelected -> "取消全选"
                        else -> "全选"
                    },
                    color = c.ink2,
                    onClick = { viewModel.toggleSelectAll() },
                )
                if (selectedIds.isNotEmpty()) {
                    Spacer(Modifier.width(2.dp))
                    HistoryToolbarAction(
                        text = "删除",
                        // 删除统一 danger，与确认弹窗一致（原来工具条是 accent）
                        color = c.danger,
                        onClick = {
                            // 删除是不可撤销的批量操作，和「清空」一样先弹确认
                            showDeleteDialog = true
                        },
                    )
                }
                Spacer(Modifier.width(2.dp))
                HistoryToolbarAction(
                    text = "取消",
                    color = c.ink2,
                    onClick = { viewModel.exitSelectMode() },
                )
            } else {
                if (hasAny) {
                    HistoryToolbarAction(
                        text = "清空",
                        color = c.ink3,
                        onClick = { showClearDialog = true },
                    )
                }
            }
        }

        // 选择模式下搜索/过滤行隐藏，但过滤仍生效 —— 保留一行提示，
        // 否则「视频」过滤下全选删的只是子集，界面却不告诉用户。
        if (isSelectMode && (vmQuery.isNotBlank() || vmTypeFilter != null)) {
            Text(
                text = buildString {
                    append("当前过滤：")
                    append(
                        when (vmTypeFilter) {
                            ContentType.VIDEO -> "视频"
                            ContentType.IMAGE_COLLECTION -> "图集"
                            ContentType.AUDIO -> "音频"
                            ContentType.LIVE -> "实况"
                            null -> "全部类型"
                        }
                    )
                    if (vmQuery.isNotBlank()) append(" · 关键词「$vmQuery」")
                    totalFiltered?.let { append(" · 共 $it 条") }
                    append("（全选覆盖全部匹配记录）")
                },
                fontFamily = FontFamily.Monospace,
                fontSize = 10.5.sp,
                color = c.ink3,
                modifier = Modifier.padding(horizontal = BgSpace.gutter, vertical = 2.dp),
            )
        }

        // 顶部通宽实线已去掉：Tab 栏自带玻璃底和边框

        /* ── 搜索框 + 类型过滤 ──
           只在非选择模式且列表非空时出现：选择态下顶栏已经被「已选/全选/删除/取消」
           占满，再叠一行搜索框会和选择操作打架。样式沿用 LinkInputCard 的输入框
           （圆角 r2 + raise 底 + 等宽字 12sp + accent 光标）。 */
        if (!isSelectMode && hasAny) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = BgSpace.gutter)
                    .heightIn(min = 44.dp)
                    .clip(RoundedCornerShape(BgRadius.r2))
                    .background(c.raise)
                    .padding(start = 12.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f)) {
                    if (searchQuery.isEmpty()) {
                        Text(
                            text = "搜索标题、作者、链接或作品 ID…",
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
                        // IME 完成键收键盘（原来无 IME 动作，只能点空白处）
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(
                            onDone = { focusManager.clearFocus() }
                        ),
                        modifier = Modifier.fillMaxWidth()
                            .semantics {
                                contentDescription = "搜索历史记录"
                            },
                    )
                }
                // 清除键：槽位常驻占位只切换图标，文本区宽度不突缩
                Box(
                    Modifier
                        .size(44.dp)
                        .then(
                            if (searchQuery.isNotEmpty()) {
                                Modifier.pressable(
                                    onClick = { searchQuery = "" },
                                    pressedScale = 0.94f,
                                )
                            } else Modifier
                        )
                        .clip(RoundedCornerShape(BgRadius.r2)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (searchQuery.isNotEmpty()) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "清除搜索",
                            tint = c.ink3,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            BgSegmented(
                options = listOf("全部", "视频", "图集"),
                selectedIndex = typeFilter,
                onSelect = { index ->
                    viewModel.setFilter(
                        searchQuery,
                        when (index) {
                            1 -> ContentType.VIDEO
                            2 -> ContentType.IMAGE_COLLECTION
                            else -> null
                        },
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = BgSpace.gutter),
            )
            Spacer(Modifier.height(8.dp))
        }

        // 操作失败一行提示（health 组 error StateFlow 集成）：首屏加载失败已有
        // 下方整页错误态+重试，那种情况不重复显示这一行。
        if (vmError != null && !(loadError != null && items.isEmpty())) {
            Text(
                text = vmError ?: "",
                fontSize = 12.sp,
                color = c.accent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(
                    start = BgSpace.gutter,
                    end = BgSpace.gutter,
                    bottom = 8.dp,
                ),
            )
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
            loadError != null && items.isEmpty() -> {
                // 加载失败错误态（条目 19）：说明 + 重试，不假装空历史
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = loadError ?: "历史加载失败",
                            style = MaterialTheme.typography.headlineSmall,
                            color = c.ink2,
                        )
                        Spacer(Modifier.height(16.dp))
                        Box(
                            Modifier
                                .heightIn(min = 44.dp)
                                .clip(RoundedCornerShape(BgRadius.r2))
                                .background(c.accent)
                                .pressable(onClick = { viewModel.loadHistory() })
                                .padding(horizontal = 20.dp, vertical = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(text = "重试", fontSize = 13.sp, color = c.accentInk)
                        }
                    }
                }
            }
            !hasAny -> {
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
                        // 行动入口：导航接线（onGoParse）就绪后显示，不留死按钮
                        onGoParse?.let { goParse ->
                            Spacer(Modifier.height(16.dp))
                            Box(
                                Modifier
                                    .heightIn(min = 44.dp)
                                    .clip(RoundedCornerShape(BgRadius.r2))
                                    .background(c.accent)
                                    .pressable(onClick = goParse)
                                    .padding(horizontal = 20.dp, vertical = 12.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "去解析下载",
                                    fontSize = 13.sp,
                                    color = c.accentInk,
                                )
                            }
                        }
                    }
                }
            }
            items.isEmpty() -> {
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
                        Spacer(Modifier.height(16.dp))
                        Box(
                            Modifier
                                .heightIn(min = 44.dp)
                                .clip(RoundedCornerShape(BgRadius.r2))
                                .background(c.raise)
                                .pressable(onClick = {
                                    searchQuery = ""
                                    viewModel.setFilter("", null)
                                })
                                .padding(horizontal = 20.dp, vertical = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "清除搜索和过滤",
                                fontSize = 13.sp,
                                color = c.ink,
                            )
                        }
                    }
                }
            }
            else -> {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 32.dp),
            ) {
                items(items, key = { it.id }) { item ->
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
                            when {
                                isSelectMode -> viewModel.toggleSelect(item.id)
                                item.downloadedFiles.isEmpty() -> {
                                    // 仅记录（无本地文件）：行内已有「仅记录」标记，
                                    // 单击说明情况并给重新解析入口，不再悄悄进选择模式。
                                    fileNoticeText =
                                        "这条只有下载记录，没有本地文件可看。可以重新解析下载。"
                                    fileNoticeItem = item
                                }
                                else -> {
                                    // 单击的首要预期是「看内容」。打开前先查文件还在不在：
                                    // 相册里删了文件回历史点开原来是黑屏无解释。
                                    scope.launch {
                                        try {
                                            // 存在性真查（条目 8）：content Uri 查 MediaStore、
                                            // 裸文件名按名兼容查找（条目 7），解析成可打开地址
                                            val existing = withContext(Dispatchers.IO) {
                                                item.downloadedFiles.mapNotNull { entry ->
                                                    HistoryFiles.resolve(context, entry)
                                                }
                                            }
                                            if (existing.isEmpty()) {
                                                fileNoticeText =
                                                    "本地文件已不存在，可能已在相册中删除。可以重新解析下载。"
                                                fileNoticeItem = item
                                            } else {
                                                viewingItem =
                                                    item.copy(downloadedFiles = existing)
                                            }
                                        } catch (e: CancellationException) {
                                            throw e
                                        }
                                    }
                                }
                            }
                        },
                        onLongClick = {
                            if (!isSelectMode) {
                                viewModel.enterSelectMode()
                                viewModel.toggleSelect(item.id)
                            } else {
                                viewModel.toggleSelect(item.id)
                            }
                        },
                        onReparse = {
                            // 显式 exit（原来 toggle 会把选择模式打开，条目 5）
                            viewModel.exitSelectMode()
                            onReparse(item.originalUrl)
                        },
                    )
                }
            }
            }
        }
    }

    /* ── 清空确认 ── */
    if (showClearDialog) {
        // 同时删文件默认不勾（条目 29）：删记录不该顺手删文件
        var clearDeleteFiles by remember(showClearDialog) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            containerColor = c.paper,
            shape = RoundedCornerShape(BgRadius.r2),
            title = {
                Text("清空历史", style = MaterialTheme.typography.headlineSmall, color = c.ink)
            },
            text = {
                Column {
                    Text(
                        if (clearDeleteFiles) {
                            "确定要清空所有下载历史，并同时删除本地文件吗？此操作无法撤销。"
                        } else {
                            "确定要清空所有下载历史吗？已下载的文件不会被删除。"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = c.ink2,
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .pressable(onClick = { clearDeleteFiles = !clearDeleteFiles }),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BgCheckBox(
                            checked = clearDeleteFiles,
                            onToggle = { clearDeleteFiles = !clearDeleteFiles },
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("同时删除本地文件", fontSize = 13.sp, color = c.ink2)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.clearAll(clearDeleteFiles)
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
        var deleteFiles by remember(showDeleteDialog) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            containerColor = c.paper,
            shape = RoundedCornerShape(BgRadius.r2),
            title = {
                Text("删除记录", style = MaterialTheme.typography.headlineSmall, color = c.ink)
            },
            text = {
                Column {
                    Text(
                        // selectedIds 是真实选中数（全选已按过滤收集全部），
                        // 确认文案带确切条数；全选时点明是当前过滤下的全部。
                        when {
                            deleteFiles && allSelected ->
                                "确认删除当前过滤下的全部 ${selectedIds.size} 条记录，并同时删除本地文件？此操作无法撤销。"
                            deleteFiles ->
                                "确认删除这 ${selectedIds.size} 条记录，并同时删除本地文件？此操作无法撤销。"
                            allSelected ->
                                "确认删除当前过滤下的全部 ${selectedIds.size} 条记录？此操作无法撤销，已下载的文件不会被删除。"
                            else ->
                                "确认删除这 ${selectedIds.size} 条记录？此操作无法撤销，已下载的文件不会被删除。"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = c.ink2,
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .pressable(onClick = { deleteFiles = !deleteFiles }),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BgCheckBox(
                            checked = deleteFiles,
                            onToggle = { deleteFiles = !deleteFiles },
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("同时删除本地文件", fontSize = 13.sp, color = c.ink2)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    // 结果提示由 ViewModel 在 IO 完成后发，这里不再先报成功
                    viewModel.deleteSelected(deleteFiles)
                    showDeleteDialog = false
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
            // 音频用播放器播（ExoPlayer 支持 MP3），实况图用看图器看静帧
            ContentType.VIDEO, ContentType.AUDIO -> {
                val file = viewed.downloadedFiles.firstOrNull().orEmpty()
                // 本地路径必须转成 file:// URI，ExoPlayer 才认
                val playable = if (file.startsWith("/")) {
                    android.net.Uri.fromFile(java.io.File(file)).toString()
                } else file
                VideoPlayerDialog(
                    videoUrl = playable,
                    // 历史页这里是跳回主页重新解析，不是直接下载，文案要分开
                    downloadLabel = "重新解析下载",
                    onDownload = {
                        viewingItem = null
                        onReparse(viewed.originalUrl)
                    },
                    onDismiss = { viewingItem = null },
                )
            }
            ContentType.IMAGE_COLLECTION, ContentType.LIVE -> ImageViewerDialog(
                urls = viewed.downloadedFiles,
                onDismiss = { viewingItem = null },
            )
        }
    }

    /* ── 本地文件失效 / 仅记录提示 ──
       给重新解析恢复入口（有原链接时），而不是黑屏或静默进选择模式。 */
    fileNoticeItem?.let { noticed ->
        AlertDialog(
            onDismissRequest = { fileNoticeItem = null },
            containerColor = c.paper,
            shape = RoundedCornerShape(BgRadius.r2),
            title = {
                Text("无法打开", style = MaterialTheme.typography.headlineSmall, color = c.ink)
            },
            text = {
                Text(
                    fileNoticeText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.ink2,
                )
            },
            confirmButton = {
                if (noticed.originalUrl.isNotBlank()) {
                    TextButton(onClick = {
                        fileNoticeItem = null
                        viewModel.exitSelectMode()
                        onReparse(noticed.originalUrl)
                    }) {
                        Text("重新解析", color = c.accent)
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { fileNoticeItem = null }) {
                    Text("关闭", color = c.ink3)
                }
            },
        )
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
        ContentType.AUDIO -> "音频"
        ContentType.LIVE -> "实况"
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
                // 封面回退链：封面 URL（CDN 可能过期）→ 本地首个文件 → 类型字。
                // 本地文件还在却不拿它当封面、只剩空白方块，是旧版的浪费。
                SubcomposeAsyncImage(
                    model = item.coverUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                    error = {
                        val localFirst = item.downloadedFiles.firstOrNull()
                        if (localFirst != null) {
                            SubcomposeAsyncImage(
                                model = localFirst,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                                error = { HistoryCoverFallback(typeLabel) },
                            )
                        } else {
                            HistoryCoverFallback(typeLabel)
                        }
                    },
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
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    // 无本地文件的记录标「仅记录」：单击语义与有文件条目不同，
                    // 必须有视觉区分，不能点开才发现没东西看。
                    if (item.downloadedFiles.isEmpty()) {
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "仅记录",
                            fontSize = 10.5.sp,
                            color = c.ink3,
                            modifier = Modifier
                                .clip(RoundedCornerShape(BgRadius.r1))
                                .background(c.raise)
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                    // 模块下载的记录标一下来源：用户得知道这条不是在本应用里下载的，
                    // 「重新解析」对它们不适用（原链接模块没存）
                    if (item.source == ModuleHistoryReader.SOURCE_XPOSED) {
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "模块",
                            fontSize = 10.5.sp,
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
                    text = "@${item.author.ifBlank { "未知作者" }} · $typeLabel · ${timeFormat.format(Date(item.downloadTime))}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                    letterSpacing = 0.2.sp,
                    color = c.ink3,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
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

/** 封面全失败时的类型字占位（视频/图集），不留空白方块。 */
@Composable
private fun HistoryCoverFallback(typeLabel: String) {
    val c = LocalBgColors.current
    Box(Modifier.fillMaxSize().background(c.raise), contentAlignment = Alignment.Center) {
        Text(text = typeLabel, fontSize = 10.5.sp, color = c.ink3)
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
            // 横向 padding 12->8 + 单行省略（布局审查 L1）：四入口一行时先保「取消」在屏内
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        BgMonoLabel(text = text, color = color, maxLines = 1)
    }
}
