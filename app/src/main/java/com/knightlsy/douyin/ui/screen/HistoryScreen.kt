package com.knightlsy.douyin.ui.screen

import com.knightlsy.douyin.ui.components.AppToast
import com.knightlsy.douyin.ui.components.BgConfirmSheet

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.SubcomposeAsyncImage
import com.knightlsy.douyin.data.AuthorFilter
import com.knightlsy.douyin.data.ContentType
import com.knightlsy.douyin.data.DownloadHistoryItem
import com.knightlsy.douyin.data.HistoryFiles
import com.knightlsy.douyin.data.ModuleHistoryReader
import com.knightlsy.douyin.ui.components.BgHair
import com.knightlsy.douyin.ui.components.openAuthorHome
import com.knightlsy.douyin.ui.components.bgGlassSurface
import com.knightlsy.douyin.ui.components.pressFeedbackOnly
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.screen.components.ImageViewerDialog
import com.knightlsy.douyin.ui.screen.components.VideoPlayerDialog
import com.knightlsy.douyin.ui.theme.BgMotion
import com.knightlsy.douyin.ui.theme.LocalBgColors
import com.knightlsy.douyin.ui.theme.BgSpace
import com.knightlsy.douyin.ui.theme.rememberReducedMotion
import com.knightlsy.douyin.viewmodel.HistoryViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 语义色走 LocalBgColors token（danger/success/ink3 随明暗主题调档），其余走 colorScheme。 */

/**
 * 历史（新 UI 样机）：大标题 + 总数、液态玻璃搜索胶囊、类型 chips + 选择、
 * 细线分隔条目、详情底部面板、清空历史。
 *
 * 单击条目开详情面板（复制链接 / 重新解析下载 / 删除，文件还在时可查看内容）；
 * 长按或点「选择」进多选，选择圈与操作条平滑出现。
 * 本地文件已不存在的条目行内标红字状态，详情里走重新解析。
 */
@Composable
fun HistoryScreen(
    viewModel: HistoryViewModel = viewModel(),
    onReparse: (String) -> Unit,
    /** 空历史时「去解析下载」的跳转入口；null = 不显示。 */
    onGoParse: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val c = LocalBgColors.current
    val context = LocalContext.current
    val reduced = rememberReducedMotion()

    val items by viewModel.items.collectAsStateWithLifecycle()
    val selectedIds by viewModel.selectedIds.collectAsStateWithLifecycle()
    val isSelectMode by viewModel.isSelectMode.collectAsStateWithLifecycle()
    val totalFiltered by viewModel.totalFiltered.collectAsStateWithLifecycle()
    val totalCount by viewModel.totalCount.collectAsStateWithLifecycle()
    val allSelected by viewModel.allSelected.collectAsStateWithLifecycle()
    val isSelectingAll by viewModel.isSelectingAll.collectAsStateWithLifecycle()
    val vmQuery by viewModel.query.collectAsStateWithLifecycle()
    val vmTypeFilter by viewModel.typeFilter.collectAsStateWithLifecycle()
    val authorFilter by viewModel.authorFilter.collectAsStateWithLifecycle()
    val authorSummary by viewModel.authorSummary.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val hasAny by viewModel.hasAny.collectAsStateWithLifecycle()
    val hasMore by viewModel.hasMore.collectAsStateWithLifecycle()
    val isLoadingMore by viewModel.isLoadingMore.collectAsStateWithLifecycle()
    val loadError by viewModel.loadError.collectAsStateWithLifecycle()
    val vmError by viewModel.error.collectAsStateWithLifecycle()
    val vmMessage by viewModel.message.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current

    var showClearDialog by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    // 详情底部面板的条目（null = 没开）；面板内删除确认态
    var detailItem by remember { mutableStateOf<DownloadHistoryItem?>(null) }
    // 关闭动画期间面板内容保持最后一条，不闪换成列表首条
    var lastDetailItem by remember { mutableStateOf<DownloadHistoryItem?>(null) }
    var detailConfirmDelete by remember { mutableStateOf(false) }
    // 正在查看内容的历史记录（文件已确认存在的子集）
    var viewingItem by remember { mutableStateOf<DownloadHistoryItem?>(null) }

    // 本地文件状态（审查 H2）：id -> 缺失文件数（0 = 全在，
    // == downloadedFiles.size = 全没了，中间值 = 图集部分缺失）。
    // 以前只查没查过的 id、只往 missingIds 里加不删：文件被删后
    // 状态不刷新，重下后「文件已不存在」还挂着，部分缺失不标记。
    // 现在按条目签名（id+下载时间+文件清单）缓存：签名变了
    // （重下/换文件）重查；回前台（ON_RESUME，如从相册删完回来）
    // 强制全量重查已加载条目。resolve 查 MediaStore，只在 IO 跑。
    var missingCounts by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var checkedSignatures by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var fileCheckTick by remember { mutableStateOf(0) }
    val lifecycleOwner = remember(context) {
        generateSequence(context) { (it as? android.content.ContextWrapper)?.baseContext }
            .filterIsInstance<LifecycleOwner>()
            .firstOrNull()
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) fileCheckTick++
        }
        lifecycleOwner?.lifecycle?.addObserver(observer)
        onDispose { lifecycleOwner?.lifecycle?.removeObserver(observer) }
    }
    LaunchedEffect(items, fileCheckTick) {
        val force = fileCheckTick > 0
        val targets = items.filter { item ->
            item.downloadedFiles.isNotEmpty() &&
                (force || checkedSignatures[item.id] != fileSignature(item))
        }
        if (targets.isEmpty()) return@LaunchedEffect
        val results = withContext(Dispatchers.IO) {
            targets.associate { item ->
                item.id to item.downloadedFiles.count { entry ->
                    HistoryFiles.resolve(context, entry) == null
                }
            }
        }
        // 结果按 id 合并回当前状态：查完期间列表已换（过滤/删除）
        // 的条目不回写，避免给不存在的行留状态
        val currentIds = items.mapTo(HashSet()) { it.id }
        missingCounts = (missingCounts + results)
            .filterKeys { it in currentIds }
        checkedSignatures = (checkedSignatures +
            targets.associate { it.id to fileSignature(it) })
            .filterKeys { it in currentIds }
        if (force) fileCheckTick = 0
    }

    LaunchedEffect(vmMessage) {
        vmMessage?.let {
            AppToast.show(it)
            viewModel.clearMessage()
        }
    }

    LaunchedEffect(Unit) { viewModel.loadHistory() }

    // 多选时返回键先退多选，不直接离开历史页（本 handler 在导航层
    // BackHandler 之后注册，dispatcher 后注册先响应）
    BackHandler(enabled = isSelectMode) { viewModel.exitSelectMode() }
    // 作者聚合时返回先退聚合回全部历史，不直接离开历史页
    BackHandler(enabled = !isSelectMode && authorFilter != null) {
        viewModel.setAuthorFilter(null)
    }

    /* 搜索 + 类型过滤下推数据层（分页后 UI 只有已加载页，本地过滤会漏）。
       输入框本地文本 rememberSaveable，敲字防抖 300ms 才查。
       搜索与多选互斥：多选期间搜索框/类型 chips 禁用（过滤范围在
       操作条明示，全选只选过滤子集）；改过滤会清选中，进多选前先
       把防抖未落地的搜索词立即落地，避免进多选后被防抖清掉选中。 */
    var searchQuery by rememberSaveable { mutableStateOf(vmQuery) }
    LaunchedEffect(searchQuery, isSelectMode) {
        if (isSelectMode) return@LaunchedEffect
        if (searchQuery == viewModel.query.value) return@LaunchedEffect
        delay(300)
        viewModel.setFilter(searchQuery, viewModel.typeFilter.value)
    }
    // TextFieldValue 保光标（同链接输入框）：String 版外部回写
    // （作者名搜索、清除）会把光标甩尾，改中间字符没法改。
    var searchField by remember {
        mutableStateOf(TextFieldValue(searchQuery, TextRange(searchQuery.length)))
    }
    LaunchedEffect(searchQuery) {
        if (searchQuery != searchField.text) {
            val old = searchField
            searchField = if (searchQuery.isNotEmpty() && old.text.contains(searchQuery)) {
                TextFieldValue(
                    searchQuery,
                    TextRange(
                        old.selection.start.coerceIn(0, searchQuery.length),
                        old.selection.end.coerceIn(0, searchQuery.length),
                    ),
                )
            } else {
                TextFieldValue(searchQuery, TextRange(searchQuery.length))
            }
        }
    }
    // 进多选统一入口：先落地未防抖的搜索词，再进多选
    val enterSelectMode: () -> Unit = {
        if (searchQuery != viewModel.query.value) {
            viewModel.setFilter(searchQuery, viewModel.typeFilter.value)
        }
        focusManager.clearFocus()
        viewModel.enterSelectMode()
    }

    // 查看/分享共用：先 IO resolve 出尚存文件并校准缺失数，
    // 全缺时只提示不打开空查看器/空分享（详情 pill 与行封面直达共用）。
    val viewHistoryItem: (DownloadHistoryItem) -> Unit = { shown ->
        scope.launch {
            try {
                val existing = withContext(Dispatchers.IO) {
                    shown.downloadedFiles.mapNotNull { entry ->
                        HistoryFiles.resolve(context, entry)
                    }
                }
                missingCounts = missingCounts +
                    (shown.id to (shown.downloadedFiles.size - existing.size))
                if (existing.isEmpty()) {
                    AppToast.show("本地文件已不存在")
                } else {
                    detailItem = null
                    viewingItem = shown.copy(downloadedFiles = existing)
                }
            } catch (e: CancellationException) {
                throw e
            }
        }
    }
    val shareHistoryItem: (DownloadHistoryItem) -> Unit = { shown ->
        scope.launch {
            try {
                val existing = withContext(Dispatchers.IO) {
                    shown.downloadedFiles.mapNotNull { entry ->
                        HistoryFiles.resolve(context, entry)
                    }
                }
                missingCounts = missingCounts +
                    (shown.id to (shown.downloadedFiles.size - existing.size))
                if (existing.isEmpty()) {
                    AppToast.show("本地文件已不存在，无法分享")
                } else {
                    // 部分缺失只分享尚存的；不关详情，分享面板返回后还在
                    shareHistoryFiles(context, shown, existing)
                }
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    // 滚动接近底部（还剩 10 条）时取下一页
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

    val enterSpec = if (reduced) {
        fadeIn(tween(80))
    } else {
        expandVertically(BgMotion.liquidSpring()) + fadeIn(tween(BgMotion.ENTER_MS))
    }
    val exitSpec = if (reduced) {
        fadeOut(tween(80))
    } else {
        shrinkVertically(BgMotion.liquidSpring()) + fadeOut(tween(BgMotion.EXIT_MS))
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        // 矮屏（横屏/键盘弹起）压缩固定头：大标题收成一行、
        // 间距减半、底部清空条让位，保证列表至少露 3 行
        // （行高约 82dp，3 行约 246dp）。未真机验，见报告。
        val compact = maxHeight < 560.dp
        Column(Modifier.fillMaxSize()) {
            /* ── 大标题 + 总数 ── */
            Column(
                Modifier.padding(
                    start = BgSpace.gutter,
                    end = BgSpace.gutter,
                    top = if (compact) 4.dp else 10.dp,
                )
            ) {
                if (compact) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "历史",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = (-0.5).sp,
                            color = scheme.onSurface,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = when {
                                isSelectMode -> totalFiltered?.let {
                                    "已选 ${selectedIds.size} / $it"
                                } ?: "已选 ${selectedIds.size}"
                                totalCount != null -> "共 $totalCount 个"
                                else -> " "
                            },
                            fontSize = 12.sp,
                            color = scheme.onSurfaceVariant,
                        )
                        // compact 时底部清空条让位，入口收进标题行右侧，不丢功能
                        if (hasAny && !isSelectMode) {
                            Spacer(Modifier.weight(1f))
                            Box(
                                Modifier
                                    .heightIn(min = 44.dp)
                                    .pressable(onClick = { showClearDialog = true })
                                    .padding(horizontal = 4.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "清空历史",
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = c.danger,
                                )
                            }
                        }
                    }
                } else {
                    Text(
                        text = "历史",
                        fontSize = 32.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = (-0.8).sp,
                        color = scheme.onSurface,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = when {
                            isSelectMode -> totalFiltered?.let {
                                "已选 ${selectedIds.size} / $it"
                            } ?: "已选 ${selectedIds.size}"
                            totalCount != null -> "共 $totalCount 个"
                            else -> " "
                        },
                        fontSize = 13.sp,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }

            if (hasAny) {
                Spacer(Modifier.height(if (compact) 8.dp else 18.dp))
                /* ── 搜索胶囊 ── */
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = BgSpace.gutter)
                        .bgGlassSurface(999.dp)
                        .padding(start = 16.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SearchGlyph(color = scheme.onSurfaceVariant)
                    Spacer(Modifier.width(8.dp))
                    Box(Modifier.weight(1f)) {
                        if (searchQuery.isEmpty()) {
                            Text(
                                text = if (isSelectMode) "多选中，退出后可搜索"
                                else "搜索标题或作者",
                                fontSize = 14.sp,
                                color = c.ink3,
                            )
                        }
                        BasicTextField(
                            value = searchField,
                            onValueChange = { newValue ->
                                searchField = newValue
                                if (newValue.text != searchQuery) {
                                    searchQuery = newValue.text
                                }
                            },
                            // 多选期间禁用：改搜索会清选中，与多选打架
                            enabled = !isSelectMode,
                            singleLine = true,
                            textStyle = TextStyle(
                                fontSize = 14.sp,
                                color = if (isSelectMode) {
                                    scheme.onSurfaceVariant
                                } else {
                                    scheme.onSurface
                                },
                            ),
                            cursorBrush = SolidColor(scheme.onSurface),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(
                                onDone = { focusManager.clearFocus() }
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = if (compact) 6.dp else 10.dp)
                                .semantics { contentDescription = "搜索历史记录" },
                        )
                    }
                    // 清除键有内容才出现；槽位常驻，文本区宽度不突缩
                    Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                        if (searchQuery.isNotEmpty() && !isSelectMode) {
                            // 可点区扩满 44dp 槽位（触控下限），视觉圆仍 26dp 不变
                            Box(
                                Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .pressable(
                                        onClick = { searchQuery = "" },
                                        pressedScale = 0.94f,
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                            Box(
                                Modifier
                                    .size(26.dp)
                                    .clip(CircleShape)
                                    .background(scheme.onSurface.copy(alpha = 0.10f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Close,
                                    contentDescription = "清除搜索",
                                    tint = scheme.onSurfaceVariant,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(if (compact) 8.dp else 12.dp))
                /* ── 筛选 chips + 选择 ── */
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = BgSpace.gutter),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        Modifier
                            .weight(1f)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        // 多选期间类型 chips 禁用（同搜索框互斥）
                        HistoryChip("全部", vmTypeFilter == null, enabled = !isSelectMode) {
                            viewModel.setFilter(searchQuery, null)
                        }
                        HistoryChip(
                            "视频", vmTypeFilter == ContentType.VIDEO,
                            enabled = !isSelectMode,
                        ) {
                            viewModel.setFilter(searchQuery, ContentType.VIDEO)
                        }
                        HistoryChip(
                            "图集", vmTypeFilter == ContentType.IMAGE_COLLECTION,
                            enabled = !isSelectMode,
                        ) {
                            viewModel.setFilter(searchQuery, ContentType.IMAGE_COLLECTION)
                        }
                        HistoryChip(
                            "实况", vmTypeFilter == ContentType.LIVE,
                            enabled = !isSelectMode,
                        ) {
                            viewModel.setFilter(searchQuery, ContentType.LIVE)
                        }
                        HistoryChip(
                            "音频", vmTypeFilter == ContentType.AUDIO,
                            enabled = !isSelectMode,
                        ) {
                            viewModel.setFilter(searchQuery, ContentType.AUDIO)
                        }
                    }
                    Spacer(Modifier.width(7.dp))
                    HistoryChip(
                        text = if (isSelectMode) "完成" else "选择",
                        selected = false,
                    ) {
                        if (isSelectMode) viewModel.exitSelectMode()
                        else enterSelectMode()
                    }
                }

                /* ── 作者聚合头部：点作者后显示其全部作品摘要 ── */
                AnimatedVisibility(
                    visible = authorFilter != null,
                    enter = enterSpec,
                    exit = exitSpec,
                ) {
                    val author = authorFilter
                    if (author != null) {
                        Column {
                            Spacer(Modifier.height(12.dp))
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = BgSpace.gutter)
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(scheme.onSurface.copy(alpha = 0.05f))
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = "@${author.name.ifBlank { "未知作者" }} 的全部作品",
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = scheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = buildString {
                                            val summary = authorSummary
                                            if (summary != null) {
                                                append("共 ${summary.total} 条")
                                                val parts = listOfNotNull(
                                                    if (summary.video > 0) "视频 ${summary.video}" else null,
                                                    if (summary.image > 0) "图集 ${summary.image}" else null,
                                                    if (summary.live > 0) "实况 ${summary.live}" else null,
                                                    if (summary.audio > 0) "音频 ${summary.audio}" else null,
                                                )
                                                if (parts.isNotEmpty()) {
                                                    append(" · ")
                                                    append(parts.joinToString(" · "))
                                                }
                                            } else {
                                                append("正在统计…")
                                            }
                                            if (vmTypeFilter != null) {
                                                append(" · 当前只看${typeLabelOf(vmTypeFilter)}")
                                            }
                                        },
                                        fontSize = 11.5.sp,
                                        color = scheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (author.secUid.isNotBlank()) {
                                    HistoryPillButton(text = "作者主页") {
                                        openAuthorHome(context, author.secUid)
                                    }
                                    Spacer(Modifier.width(8.dp))
                                }
                                HistoryPillButton(text = "查看全部") {
                                    viewModel.setAuthorFilter(null)
                                }
                            }
                        }
                    }
                }

                /* ── 多选操作条（平滑展开）── */
                AnimatedVisibility(
                    visible = isSelectMode,
                    enter = enterSpec,
                    exit = exitSpec,
                ) {
                    Column {
                        Spacer(Modifier.height(12.dp))
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = BgSpace.gutter),
                            horizontalArrangement = Arrangement.spacedBy(9.dp),
                        ) {
                            HistoryPillButton(
                                text = when {
                                    isSelectingAll -> "全选中…"
                                    allSelected -> "取消全选"
                                    else -> "全选"
                                },
                                modifier = Modifier.weight(1f),
                            ) { viewModel.toggleSelectAll() }
                            HistoryPillButton(
                                text = if (selectedIds.isEmpty()) "删除"
                                else "删除 ${selectedIds.size}",
                                modifier = Modifier.weight(1f),
                                filled = true,
                                fillColor = c.danger,
                                // danger 配套字色：paper 浅色近白/深色近黑，
                                // 两档 danger 底上都保对比（白字压深色档 #FF7A6B 不够）
                                contentColor = c.paper,
                                enabled = selectedIds.isNotEmpty(),
                            ) { showDeleteDialog = true }
                        }
                        // 过滤生效时点明全选范围只是子集
                        if (vmQuery.isNotBlank() || vmTypeFilter != null ||
                            authorFilter != null) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = buildString {
                                    append("当前过滤：")
                                    authorFilter?.let { append("@${it.name} · ") }
                                    append(typeLabelOf(vmTypeFilter))
                                    if (vmQuery.isNotBlank()) append(" · 「$vmQuery」")
                                    totalFiltered?.let { append(" · 共 $it 条") }
                                },
                                fontSize = 11.5.sp,
                                color = scheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = BgSpace.gutter),
                            )
                        }
                    }
                }
            }

            if (vmError != null && !(loadError != null && items.isEmpty())) {
                Spacer(Modifier.height(10.dp))
                // 错误行带重试：文案说「点重试」就得真有重试键，
                // 重试 = 重新读历史（loadHistory 先清错误再查）
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = BgSpace.gutter),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = vmError ?: "",
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = c.danger,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Box(
                        Modifier
                            .heightIn(min = 44.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .border(1.dp, c.danger.copy(alpha = 0.45f), RoundedCornerShape(999.dp))
                            .pressable(
                                onClick = { viewModel.loadHistory() },
                                pressedScale = 0.94f,
                            )
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "重试",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = c.danger,
                            maxLines = 1,
                        )
                    }
                }
            }

            /* ── 列表三态 ── */
            when {
                isLoading -> {
                    Box(
                        Modifier.weight(1f).fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(
                            strokeWidth = 2.dp,
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
                loadError != null && items.isEmpty() -> {
                    HistoryEmptyState(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        title = loadError ?: "历史加载失败",
                        actionText = "重试",
                        onAction = { viewModel.loadHistory() },
                    )
                }
                !hasAny -> {
                    HistoryEmptyState(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        title = "暂无记录",
                        actionText = if (onGoParse != null) "去解析下载" else null,
                        onAction = onGoParse,
                    )
                }
                items.isEmpty() -> {
                    HistoryEmptyState(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        title = "没有找到",
                        actionText = "清除搜索和过滤",
                        onAction = {
                            searchQuery = ""
                            viewModel.clearFilters()
                        },
                    )
                }
                else -> {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentPadding = PaddingValues(top = 6.dp, bottom = 96.dp),
                    ) {
                        items(items, key = { it.id }) { item ->
                            HistoryItemRow(
                                item = item,
                                query = searchQuery,
                                isSelected = item.id in selectedIds,
                                isSelectMode = isSelectMode,
                                missingCount = missingCounts[item.id] ?: 0,
                                modifier = Modifier.animateItem(
                                    placementSpec = BgMotion.liquidSpring()
                                ),
                                onClick = {
                                    if (isSelectMode) {
                                        viewModel.toggleSelect(item.id)
                                    } else {
                                        detailConfirmDelete = false
                                        detailItem = item
                                        lastDetailItem = item
                                    }
                                },
                                onLongClick = {
                                    if (!isSelectMode) {
                                        enterSelectMode()
                                        viewModel.toggleSelect(item.id)
                                    } else {
                                        viewModel.toggleSelect(item.id)
                                    }
                                },
                                onAuthorClick = {
                                    if (!isSelectMode && item.author.isNotBlank()) {
                                        searchQuery = ""
                                        viewModel.setAuthorFilter(
                                            AuthorFilter(item.author, item.authorSecUid)
                                        )
                                    }
                                },
                                onCoverClick = {
                                    val missing = missingCounts[item.id] ?: 0
                                    when {
                                        // 多选时封面点击仍是勾选，不直达查看
                                        isSelectMode -> viewModel.toggleSelect(item.id)
                                        // 已知无本地文件：开详情看说明/重下，
                                        // 不直达一个必然空的查看器
                                        item.downloadedFiles.isEmpty() ||
                                            missing >= item.downloadedFiles.size -> {
                                            detailConfirmDelete = false
                                            detailItem = item
                                            lastDetailItem = item
                                        }
                                        else -> viewHistoryItem(item)
                                    }
                                },
                            )
                        }
                        // 分页尾部 loading 指示：取下一页时列表底部明示，
                        // 不让用户对着静止列表猜是不是到底了
                        if (isLoadingMore) {
                            item(key = "loading-more") {
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 14.dp),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    CircularProgressIndicator(
                                        strokeWidth = 2.dp,
                                        color = scheme.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = "加载中…",
                                        fontSize = 12.sp,
                                        color = scheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            /* ── 清空历史 ── */
            AnimatedVisibility(
                visible = hasAny && !isSelectMode && !compact,
                enter = enterSpec,
                exit = exitSpec,
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(
                            start = BgSpace.gutter,
                            end = BgSpace.gutter,
                            top = 6.dp,
                            bottom = 14.dp,
                        )
                ) {
                    HistoryPillButton(
                        text = "清空历史",
                        modifier = Modifier.fillMaxWidth(),
                        contentColor = c.danger,
                    ) { showClearDialog = true }
                }
            }
        }

        /* ── 详情底部面板 ──
           Dialog 全屏窗口（同 ForceUpdateDialog 先例）：页内浮层会被
           DockClearance 切断遮罩、底栏露在遮罩外可点且面板悬空；
           Dialog 遮罩盖满全屏含底栏，面板贴底。 */
        if (detailItem != null) {
            Dialog(
                onDismissRequest = { detailItem = null },
                properties = DialogProperties(
                    usePlatformDefaultWidth = false,
                    decorFitsSystemWindows = false,
                ),
            ) {
                // 首帧 entered=false，延迟一帧置 true 才播滑入（同 ForceUpdateDialog）
                var entered by remember { mutableStateOf(false) }
                LaunchedEffect(Unit) { entered = true }
                BoxWithConstraints(
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.38f))
                        .pressable(
                            onClick = { detailItem = null },
                            pressedScale = 1f,
                            role = null,
                        ),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    AnimatedVisibility(
                        visible = entered,
                        enter = if (reduced) fadeIn(tween(80))
                        else slideInVertically(BgMotion.liquidSpring()) { it / 3 } +
                            fadeIn(tween(BgMotion.ENTER_MS)),
                        exit = fadeOut(tween(BgMotion.EXIT_MS)),
                        modifier = Modifier.align(Alignment.BottomCenter),
                    ) {
                        val shown = detailItem ?: lastDetailItem
                        if (shown != null) {
                            HistoryDetailSheet(
                                item = shown,
                                sheetMaxHeight = maxHeight * 0.72f,
                                missingCount = missingCounts[shown.id] ?: 0,
                                confirmDelete = detailConfirmDelete,
                                onConfirmDeleteChange = { detailConfirmDelete = it },
                                onCopyLink = {
                                    copyToClipboard(context, shown.originalUrl)
                                    AppToast.show("链接已复制")
                                    detailItem = null
                                },
                                onResave = {
                                    detailItem = null
                                    viewModel.exitSelectMode()
                                    onReparse(shown.originalUrl)
                                },
                                onView = { viewHistoryItem(shown) },
                                onShare = { shareHistoryItem(shown) },
                                onAuthorClick = {
                                    // 点作者看其在历史里的全部作品（聚合视图）；
                                    // 跳抖音主页走面板里的「作者主页」按钮
                                    searchQuery = ""
                                    detailItem = null
                                    viewModel.setAuthorFilter(
                                        AuthorFilter(shown.author, shown.authorSecUid)
                                    )
                                },
                                onAuthorHomeClick = if (shown.authorSecUid.isNotBlank()) {
                                    { openAuthorHome(context, shown.authorSecUid) }
                                } else {
                                    null
                                },
                                onDelete = { deleteFiles ->
                                    detailItem = null
                                    detailConfirmDelete = false
                                    viewModel.deleteOne(shown.id, deleteFiles)
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    /* ── 清空确认（含同时删文件选项，默认不勾）── */
    if (showClearDialog) {
        var clearDeleteFiles by remember(showClearDialog) { mutableStateOf(false) }
        BgConfirmSheet(
            title = "清空历史",
            message = "共 ${totalCount ?: items.size} 条，清空后不可恢复。" +
                if (clearDeleteFiles) "本地文件会同时删除。"
                else "已下载的文件不会被删除。",
            confirmText = "清空",
            danger = true,
            onConfirm = {
                viewModel.clearAll(clearDeleteFiles)
                showClearDialog = false
            },
            onDismiss = { showClearDialog = false },
            extra = {
                DeleteFilesOption(
                    checked = clearDeleteFiles,
                    onToggle = { clearDeleteFiles = !clearDeleteFiles },
                )
            },
        )
    }

    /* ── 删除选中确认 ── */
    if (showDeleteDialog) {
        var deleteFiles by remember(showDeleteDialog) { mutableStateOf(false) }
        BgConfirmSheet(
            title = "删除 ${selectedIds.size} 条记录",
            message = buildString {
                if (allSelected) append("当前过滤下的全部记录。")
                append("删除后不可恢复。")
                append(
                    if (deleteFiles) "本地文件会同时删除。"
                    else "已下载的文件不会被删除。"
                )
            },
            confirmText = "删除",
            danger = true,
            onConfirm = {
                viewModel.deleteSelected(deleteFiles)
                showDeleteDialog = false
            },
            onDismiss = { showDeleteDialog = false },
            extra = {
                DeleteFilesOption(
                    checked = deleteFiles,
                    onToggle = { deleteFiles = !deleteFiles },
                )
            },
        )
    }

    /* ── 查看内容（复用首页播放器/看图器）── */
    viewingItem?.let { viewed ->
        when (viewed.contentType) {
            ContentType.VIDEO, ContentType.AUDIO -> {
                val file = viewed.downloadedFiles.firstOrNull().orEmpty()
                val playable = if (file.startsWith("/")) {
                    android.net.Uri.fromFile(java.io.File(file)).toString()
                } else file
                VideoPlayerDialog(
                    videoUrl = playable,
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
}

/** 文件状态缓存签名：重下（时间/文件清单变）后签名变，触发重查。 */
private fun fileSignature(item: DownloadHistoryItem): String =
    item.downloadTime.toString() + "|" + item.downloadedFiles.joinToString("\n")

private fun typeLabelOf(type: ContentType?): String = when (type) {
    ContentType.VIDEO -> "视频"
    ContentType.IMAGE_COLLECTION -> "图集"
    ContentType.AUDIO -> "音频"
    ContentType.LIVE -> "实况"
    null -> "全部"
}

private fun copyToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("douyin-link", text))
}

/**
 * 搜索高亮：标题/作者行里与 query 匹配的片段（不分大小写、全量出现）
 * 用主题 accent 色 + 淡底 + 加粗标出；无 query 原样返回。
 * accent 是黑白主色，只换字色与正文几乎无差，故叠淡底才看得见。
 */
private fun highlightedText(text: String, query: String, accent: Color): AnnotatedString {
    val q = query.trim()
    if (q.isEmpty()) return AnnotatedString(text)
    return buildAnnotatedString {
        var start = 0
        while (true) {
            val idx = text.indexOf(q, start, ignoreCase = true)
            if (idx < 0) {
                append(text.substring(start))
                break
            }
            append(text.substring(start, idx))
            withStyle(
                SpanStyle(
                    color = accent,
                    background = accent.copy(alpha = 0.14f),
                    fontWeight = FontWeight.ExtraBold,
                )
            ) {
                append(text.substring(idx, idx + q.length))
            }
            start = idx + q.length
        }
    }
}

/**
 * 分享历史文件（同 TaskCard.openTaskFile 的 Uri 逻辑）：
 * content:// 直用，旧式路径经 FileProvider；单文件 SEND、多文件
 * SEND_MULTIPLE。[files] 是已 resolve 的尚存文件（部分缺失只分享这些）。
 */
private fun shareHistoryFiles(
    context: Context,
    item: DownloadHistoryItem,
    files: List<String>,
) {
    val uris = files.mapNotNull { entry ->
        when {
            entry.startsWith("content://") -> android.net.Uri.parse(entry)
            entry.startsWith("/") -> runCatching {
                androidx.core.content.FileProvider.getUriForFile(
                    context, "${context.packageName}.fileprovider", java.io.File(entry)
                )
            }.getOrNull()
            else -> null
        }
    }
    if (uris.isEmpty()) {
        AppToast.show("文件位置不可用")
        return
    }
    val mime = when (item.contentType) {
        ContentType.VIDEO -> "video/*"
        ContentType.IMAGE_COLLECTION -> "image/*"
        ContentType.AUDIO -> "audio/*"
        // 实况可能是图+视频混合，多文件不写死 image/* 免得目标应用拒收
        ContentType.LIVE -> if (uris.size > 1) "*/*" else "image/*"
    }
    val intent = if (uris.size == 1) {
        android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = mime
            putExtra(android.content.Intent.EXTRA_STREAM, uris.first())
        }
    } else {
        android.content.Intent(android.content.Intent.ACTION_SEND_MULTIPLE).apply {
            type = mime
            putParcelableArrayListExtra(
                android.content.Intent.EXTRA_STREAM,
                ArrayList(uris),
            )
        }
    }
    intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
    // 多文件时 FLAG 只覆盖 data，EXTRA_STREAM 里的每个 Uri 靠 ClipData 授权
    intent.clipData = ClipData(
        "分享文件",
        arrayOf(mime),
        ClipData.Item(uris.first()),
    ).apply {
        uris.drop(1).forEach { addItem(ClipData.Item(it)) }
    }
    runCatching {
        context.startActivity(
            android.content.Intent.createChooser(intent, "分享")
        )
    }.onFailure {
        AppToast.show("没有可用的应用分享这个文件")
    }
}

/** 搜索放大镜（图标包只有核心集，自绘避免引 extended）。 */
@Composable
private fun SearchGlyph(color: Color) {
    Canvas(Modifier.size(16.dp)) {
        val stroke = 1.8.dp.toPx()
        drawCircle(
            color = color,
            radius = size.minDimension * 0.32f,
            center = Offset(size.width * 0.42f, size.height * 0.42f),
            style = Stroke(width = stroke),
        )
        drawLine(
            color = color,
            start = Offset(size.width * 0.66f, size.height * 0.66f),
            end = Offset(size.width * 0.92f, size.height * 0.92f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}

/** 筛选 chip：选中 = primary 实底（黑/白随主题），未选 = 细线描边。 */
@Composable
private fun HistoryChip(
    text: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier
            .heightIn(min = 44.dp)
            .alpha(if (enabled) 1f else 0.45f)
            .clip(RoundedCornerShape(999.dp))
            .then(
                if (selected) Modifier.background(scheme.primary)
                else Modifier.border(
                    1.dp,
                    scheme.outlineVariant,
                    RoundedCornerShape(999.dp),
                )
            )
            .semantics {
                role = Role.Tab
                this.selected = selected
            }
            .pressable(onClick = onClick, enabled = enabled)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Bold,
            color = if (selected) scheme.onPrimary else scheme.onSurface,
            maxLines = 1,
        )
    }
}

/** 胶囊按钮：描边款 / 实底款（删除）。 */
@Composable
private fun HistoryPillButton(
    text: String,
    modifier: Modifier = Modifier,
    filled: Boolean = false,
    fillColor: Color = Color.Unspecified,
    contentColor: Color = Color.Unspecified,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val fg = when {
        contentColor != Color.Unspecified -> contentColor
        filled -> scheme.onPrimary
        else -> scheme.onSurface
    }
    Box(
        modifier
            .heightIn(min = 46.dp)
            .alpha(if (enabled) 1f else 0.45f)
            .clip(RoundedCornerShape(999.dp))
            .then(
                if (filled) {
                    Modifier.background(
                        if (fillColor != Color.Unspecified) fillColor else scheme.primary
                    )
                } else {
                    Modifier.border(1.dp, scheme.outlineVariant, RoundedCornerShape(999.dp))
                }
            )
            .pressable(onClick = onClick, enabled = enabled)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Bold,
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun HistoryEmptyState(
    modifier: Modifier = Modifier,
    title: String,
    actionText: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    Box(modifier, contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = title,
                fontSize = 14.sp,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = BgSpace.gutter),
            )
            if (actionText != null && onAction != null) {
                Spacer(Modifier.height(16.dp))
                HistoryPillButton(text = actionText, onClick = onAction)
            }
        }
    }
}

/** 「同时删除本地文件」勾选行（清空/批量删除/单条删除共用）。 */
@Composable
private fun DeleteFilesOption(
    checked: Boolean,
    onToggle: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .pressable(onClick = onToggle),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SelectCircle(checked = checked)
        Spacer(Modifier.width(10.dp))
        Text(
            text = "同时删除本地文件",
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Bold,
            color = scheme.onSurface,
        )
    }
}

/** 选择圈：未选细线空圈，选中 primary 实底 + ✓。 */
@Composable
private fun SelectCircle(checked: Boolean) {
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier
            .size(24.dp)
            .clip(CircleShape)
            .then(
                if (checked) Modifier.background(scheme.primary)
                else Modifier.border(1.5.dp, scheme.outline, CircleShape)
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (checked) {
            Text(
                text = "✓",
                fontSize = 13.sp,
                fontWeight = FontWeight.ExtraBold,
                color = scheme.onPrimary,
            )
        }
    }
}

/**
 * 历史条目：选择圈（多选时平滑出现）+ 封面 + 标题/来源标记 + 作者·类型·时间。
 * 细线分隔，不用卡片。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HistoryItemRow(
    item: DownloadHistoryItem,
    /** 当前搜索词，标题/作者行高亮匹配片段；空 = 不高亮。 */
    query: String,
    isSelected: Boolean,
    isSelectMode: Boolean,
    /** 缺失文件数：0 全在，== 文件总数 全没了，中间值部分缺失。 */
    missingCount: Int,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    /** 封面单击：非多选直达查看内容，多选仍勾选（调用方分流）。 */
    onCoverClick: () -> Unit,
    /** 作者名单击：进作者聚合视图看其全部作品（多选时调用方忽略）。 */
    onAuthorClick: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val c = LocalBgColors.current
    val timeFormat = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }
    val rowInteraction = remember { MutableInteractionSource() }
    val coverInteraction = remember { MutableInteractionSource() }
    val typeLabel = typeLabelOf(item.contentType)

    // 选择圈宽度 0→24dp 平滑撑开（样机 .check 的 width 过渡），行内容不跳
    val checkWidth by animateDpAsState(
        targetValue = if (isSelectMode) 37.dp else 0.dp,
        animationSpec = BgMotion.liquidSpring(),
        label = "histCheckWidth",
    )
    val checkAlpha by animateFloatAsState(
        targetValue = if (isSelectMode) 1f else 0f,
        animationSpec = tween(BgMotion.EXIT_MS),
        label = "histCheckAlpha",
    )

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
                .padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (checkWidth > 0.dp) {
                Box(
                    Modifier.width(checkWidth).alpha(checkAlpha),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    SelectCircle(checked = isSelected)
                }
            }

            // 封面单独可点（46×58 触控区够大）：单击直达查看，
            // 长按仍走行长按进多选，不被封面吞掉
            Box(
                Modifier
                    .semantics {
                        contentDescription =
                            if (isSelectMode) "选择这条记录" else "查看内容"
                    }
                    .combinedClickable(
                        interactionSource = coverInteraction,
                        indication = null,
                        onClick = onCoverClick,
                        onLongClick = onLongClick,
                    )
                    .pressFeedbackOnly(coverInteraction, pressedScale = 0.96f)
            ) {
                HistoryCover(item = item, typeLabel = typeLabel)
            }

            Spacer(Modifier.width(13.dp))

            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = highlightedText(
                            item.title.ifBlank { "无标题" }, query, c.accent,
                        ),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (item.downloadedFiles.isEmpty()) {
                        Spacer(Modifier.width(6.dp))
                        SourceBadge(text = "仅记录", green = false)
                    }
                    if (item.source == ModuleHistoryReader.SOURCE_XPOSED) {
                        Spacer(Modifier.width(6.dp))
                        SourceBadge(text = "模块", green = true)
                    }
                }
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // 作者名单独可点进聚合视图；其余元信息不可点，
                    // 点击不穿透到整行开详情
                    Text(
                        text = highlightedText(
                            "@${item.author.ifBlank { "未知作者" }}", query, c.accent,
                        ),
                        fontSize = 11.5.sp,
                        fontWeight = if (item.author.isNotBlank()) {
                            FontWeight.SemiBold
                        } else {
                            FontWeight.Normal
                        },
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .clip(RoundedCornerShape(6.dp))
                            .then(
                                if (item.author.isNotBlank() && !isSelectMode) {
                                    Modifier.pressable(onClick = onAuthorClick)
                                } else {
                                    Modifier
                                }
                            )
                            .padding(horizontal = 2.dp, vertical = 4.dp),
                    )
                    Text(
                        text = " · $typeLabel · " +
                            timeFormat.format(Date(item.downloadTime)),
                        fontSize = 11.5.sp,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (missingCount > 0) {
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = if (missingCount >= item.downloadedFiles.size) {
                            "文件已不存在"
                        } else {
                            "部分文件已不存在（缺 $missingCount/${item.downloadedFiles.size}）"
                        },
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = c.danger,
                    )
                }
            }

            if (!isSelectMode) {
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "›",
                    fontSize = 18.sp,
                    color = scheme.onSurfaceVariant.copy(alpha = 0.55f),
                )
            }
        }
        BgHair(color = scheme.outlineVariant.copy(alpha = 0.55f))
    }
}

/** 来源标记：「仅记录」灰、「模块」绿。 */
@Composable
private fun SourceBadge(text: String, green: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val c = LocalBgColors.current
    Text(
        text = text,
        fontSize = 10.sp,
        fontWeight = FontWeight.ExtraBold,
        color = if (green) c.success else scheme.onSurfaceVariant,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(
                if (green) c.success.copy(alpha = 0.14f)
                else scheme.onSurface.copy(alpha = 0.08f)
            )
            .padding(horizontal = 7.dp, vertical = 2.dp),
    )
}

/** 封面 46×58 圆角 13；回退链：封面 URL → 本地首个文件 → 类型字。 */
@Composable
private fun HistoryCover(item: DownloadHistoryItem, typeLabel: String) {
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier
            .size(width = 46.dp, height = 58.dp)
            .clip(RoundedCornerShape(13.dp))
            .background(scheme.surfaceVariant)
    ) {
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
        // 音频 ♪ / 视频播放三角（样机 thumb 标记），压一层暗底保证可见
        if (item.contentType == ContentType.AUDIO) {
            Box(
                Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.18f)),
                contentAlignment = Alignment.Center,
            ) {
                Text(text = "♪", fontSize = 18.sp, color = Color.White)
            }
        } else if (item.contentType == ContentType.VIDEO) {
            Canvas(Modifier.fillMaxSize()) {
                val cx = size.width / 2f
                val cy = size.height / 2f
                val r = 7.dp.toPx()
                val path = androidx.compose.ui.graphics.Path().apply {
                    moveTo(cx - r * 0.55f, cy - r)
                    lineTo(cx + r * 0.95f, cy)
                    lineTo(cx - r * 0.55f, cy + r)
                    close()
                }
                drawPath(path, Color.White.copy(alpha = 0.92f))
            }
        }
    }
}

@Composable
private fun HistoryCoverFallback(typeLabel: String) {
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier.fillMaxSize().background(scheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = typeLabel, fontSize = 10.5.sp, color = scheme.onSurfaceVariant)
    }
}

/**
 * 详情底部面板：条目摘要 + 复制链接 / 重新解析下载 / 删除。
 * 删除先切到面板内确认态（含同时删除本地文件勾选，默认不勾）。
 * 文件还在时另有「查看内容」入口（旧版单击直达查看器，保留能力）。
 */
@Composable
private fun HistoryDetailSheet(
    item: DownloadHistoryItem,
    /** 面板限高（屏高 72%，样机 .sheet max-height:72%），内部滚动。 */
    sheetMaxHeight: Dp,
    /** 缺失文件数，语义同 HistoryItemRow。 */
    missingCount: Int,
    confirmDelete: Boolean,
    onConfirmDeleteChange: (Boolean) -> Unit,
    onCopyLink: () -> Unit,
    onResave: () -> Unit,
    onView: () -> Unit,
    onShare: () -> Unit,
    /** 作者名点击：进作者聚合视图（作者为空时不触发）。 */
    onAuthorClick: () -> Unit,
    /** 作者主页跳转（有 sec_uid 才传，非空时面板多一行按钮）。 */
    onAuthorHomeClick: (() -> Unit)? = null,
    onDelete: (deleteFiles: Boolean) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val c = LocalBgColors.current
    val timeFormat = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }
    val typeLabel = typeLabelOf(item.contentType)
    val hasUrl = item.originalUrl.isNotBlank()
    val recordOnly = item.downloadedFiles.isEmpty()
    val fileMissing = !recordOnly && missingCount >= item.downloadedFiles.size
    val partiallyMissing = !recordOnly && missingCount in 1 until item.downloadedFiles.size
    var deleteFiles by remember(item.id, confirmDelete) { mutableStateOf(false) }

    Column(
        Modifier
            .widthIn(max = 640.dp)
            .fillMaxWidth()
            .padding(horizontal = 10.dp)
            // 贴底：底距 10dp + 导航栏 inset（Dialog decorFitsSystemWindows=false）
            .navigationBarsPadding()
            .padding(bottom = 10.dp)
            // 横屏/大字体限高 + 内部滚动，顶部不被裁
            .heightIn(max = sheetMaxHeight)
            .bgGlassSurface(30.dp)
            // 实色衬底（同画质面板 surface 0.92）：玻璃 alone 压在列表文字上发糊
            .background(c.surface.copy(alpha = 0.92f), RoundedCornerShape(30.dp))
            // 吞噬面板内空白点击，不穿透到遮罩关闭（同画质面板）
            .pressable(onClick = {}, pressedScale = 1f)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 12.dp)
    ) {
        // 抓手
        Box(
            Modifier
                .align(Alignment.CenterHorizontally)
                .size(width = 38.dp, height = 5.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(scheme.onSurface.copy(alpha = 0.28f))
        )
        Spacer(Modifier.height(16.dp))

        if (!confirmDelete) {
            Text(
                text = "详情",
                fontSize = 17.sp,
                fontWeight = FontWeight.ExtraBold,
                color = scheme.onSurface,
            )
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                HistoryCover(item = item, typeLabel = typeLabel)
                Spacer(Modifier.width(13.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = item.title.ifBlank { "无标题" },
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = scheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (recordOnly) {
                            Spacer(Modifier.width(6.dp))
                            SourceBadge(text = "仅记录", green = false)
                        }
                        if (item.source == ModuleHistoryReader.SOURCE_XPOSED) {
                            Spacer(Modifier.width(6.dp))
                            SourceBadge(text = "模块", green = true)
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // 作者名可点 → 进聚合视图看其全部作品
                        if (item.author.isNotBlank()) {
                            Text(
                                text = "@${item.author}",
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp,
                                fontWeight = FontWeight.Bold,
                                color = c.accent,
                                textDecoration = TextDecoration.Underline,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .weight(1f, fill = false)
                                    .clip(RoundedCornerShape(6.dp))
                                    .pressable(onClick = onAuthorClick)
                                    .padding(horizontal = 2.dp, vertical = 6.dp),
                            )
                        } else {
                            Text(
                                text = "@未知作者",
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp,
                                color = scheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                        Text(
                            text = " · $typeLabel · " +
                                timeFormat.format(Date(item.downloadTime)),
                            fontSize = 11.5.sp,
                            lineHeight = 16.sp,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                    if (fileMissing || partiallyMissing) {
                        // 缺失说明独占一行不被省略号截掉；分享 pill 也
                        // 因此不显示（全缺）/只分享尚存（部分缺）
                        Text(
                            text = if (fileMissing) {
                                "文件已不存在"
                            } else {
                                "部分文件已不存在（缺 $missingCount/${item.downloadedFiles.size}）"
                            },
                            fontSize = 11.5.sp,
                            lineHeight = 16.sp,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // 查看 + 分享并排（原查看整宽一行拆两半，不新增行高）；
            // 仅记录/文件全缺时整行不显示，元信息已说明原因
            if (!recordOnly && !fileMissing) {
                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HistoryPillButton(
                        text = "查看内容",
                        modifier = Modifier.weight(1f),
                        onClick = onView,
                    )
                    HistoryPillButton(
                        text = "分享",
                        modifier = Modifier.weight(1f),
                        onClick = onShare,
                    )
                }
            }

            if (item.author.isNotBlank()) {
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HistoryPillButton(
                        text = "该作者全部作品",
                        modifier = Modifier.weight(1f),
                        onClick = onAuthorClick,
                    )
                    if (onAuthorHomeClick != null) {
                        HistoryPillButton(
                            text = "作者主页",
                            modifier = Modifier.weight(1f),
                            onClick = onAuthorHomeClick,
                        )
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HistoryPillButton(
                    text = "复制链接",
                    modifier = Modifier.weight(1f),
                    enabled = hasUrl,
                    onClick = onCopyLink,
                )
                HistoryPillButton(
                    text = "重新解析下载",
                    modifier = Modifier.weight(1f),
                    enabled = hasUrl,
                    onClick = onResave,
                )
                HistoryPillButton(
                    text = "删除",
                    modifier = Modifier.weight(1f),
                    contentColor = c.danger,
                    onClick = { onConfirmDeleteChange(true) },
                )
            }
            if (!hasUrl) {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "这条记录没有原链接，无法复制或重新解析",
                    fontSize = 11.5.sp,
                    color = scheme.onSurfaceVariant,
                )
            }
        } else {
            Text(
                text = "删除这条记录",
                fontSize = 17.sp,
                fontWeight = FontWeight.ExtraBold,
                color = scheme.onSurface,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "删除后不可恢复。" +
                    if (deleteFiles) "本地文件会同时删除。" else "已下载的文件不会被删除。",
                fontSize = 13.sp,
                lineHeight = 19.sp,
                color = scheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            DeleteFilesOption(
                checked = deleteFiles,
                onToggle = { deleteFiles = !deleteFiles },
            )
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HistoryPillButton(
                    text = "取消",
                    modifier = Modifier.weight(1f),
                    onClick = { onConfirmDeleteChange(false) },
                )
                HistoryPillButton(
                    text = "删除",
                    modifier = Modifier.weight(1f),
                    filled = true,
                    fillColor = c.danger,
                    // danger 配套字色（同多选删除钮）：paper 随主题近白/近黑
                    contentColor = c.paper,
                    onClick = { onDelete(deleteFiles) },
                )
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}
