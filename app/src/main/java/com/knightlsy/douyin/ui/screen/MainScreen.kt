package com.knightlsy.douyin.ui.screen

import com.knightlsy.douyin.data.HostVersionSupport
import com.knightlsy.douyin.ui.components.AppToast
import com.knightlsy.douyin.ui.components.BgConfirmSheet
import com.knightlsy.douyin.ui.dialog.ParseFailureReportDialog

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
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
import com.knightlsy.douyin.BuildConfig
import com.knightlsy.douyin.data.ContentInfo
import com.knightlsy.douyin.data.ContentType
import com.knightlsy.douyin.data.DownloadHistoryItem
import com.knightlsy.douyin.data.DownloadStatus
import com.knightlsy.douyin.data.HistoryFiles
import com.knightlsy.douyin.data.HistoryRepository
import com.knightlsy.douyin.data.SaveQuality
import com.knightlsy.douyin.ui.MainError
import com.knightlsy.douyin.ui.MainErrorKind
import com.knightlsy.douyin.ui.components.BgDisclosure
import com.knightlsy.douyin.ui.components.BgGlassTier
import com.knightlsy.douyin.ui.components.BgSectionLabel
import com.knightlsy.douyin.ui.components.bgGlassSurface
import com.knightlsy.douyin.ui.components.pressFeedbackOnly
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.screen.components.CollectionPreviewCard
import com.knightlsy.douyin.ui.screen.components.ImageSelectionSheet
import com.knightlsy.douyin.ui.screen.components.ImageViewerDialog
import com.knightlsy.douyin.ui.screen.components.LinkInputCard
import com.knightlsy.douyin.ui.screen.components.StatsBar
import com.knightlsy.douyin.ui.screen.components.TaskCard
import com.knightlsy.douyin.ui.screen.components.VideoPlayerDialog
import com.knightlsy.douyin.ui.screen.components.VideoPreviewCard
import com.knightlsy.douyin.ui.theme.BgMotion
import com.knightlsy.douyin.ui.theme.BgRadius
import com.knightlsy.douyin.ui.theme.BgSpace
import com.knightlsy.douyin.ui.theme.LocalBgColors
import com.knightlsy.douyin.ui.theme.REDUCED_MOTION_MS
import com.knightlsy.douyin.ui.theme.rememberReducedMotion
import com.knightlsy.douyin.viewmodel.InterruptedTask
import com.knightlsy.douyin.viewmodel.MainViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 首页（样机 scr-home）：分享链接优先。
 * 品牌行 → 大标题 → 剪贴板提示 → 液态玻璃解析卡 → 模块状态条
 * （仅模块开启时出现）→ 解析结果 → 今日/累计/保存画质细线统计
 * → 下载任务 → 最近保存。底栏由 AppNavigation 浮动渲染。
 */
@Composable
fun MainScreen(
    viewModel: MainViewModel = viewModel(),
    /** 跳转入口：模块条进设置模块区（"settings"）、最近保存进历史（"history"）。 */
    onSelectTab: (String) -> Unit = {},
) {
    val listState = rememberLazyListState()
    val c = LocalBgColors.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val tasks by viewModel.downloadTasks.collectAsStateWithLifecycle()
    val stats by viewModel.stats.collectAsStateWithLifecycle()
    val todayCount by viewModel.todayCount.collectAsStateWithLifecycle()
    val saveQuality by viewModel.saveQuality.collectAsStateWithLifecycle()
    val moduleEnabled by viewModel.moduleEnabled.collectAsStateWithLifecycle()
    val interruptedNotice by viewModel.interruptedNotice.collectAsStateWithLifecycle()
    val interruptedTasks by viewModel.interruptedTasks.collectAsStateWithLifecycle()

    var playingUrl by remember { mutableStateOf<String?>(null) }
    // 解析失败上报弹窗：每条新失败弹一次；取消后关弹窗，
    // 错误条留「上报」入口可再打开。已上报成功不再弹。
    var reportDialogDismissedFor by remember { mutableStateOf<MainError?>(null) }
    val parseError = uiState.error?.takeIf { it.kind == MainErrorKind.PARSE_FAILED }
    if (parseError != null && !uiState.parseFailureReported &&
        reportDialogDismissedFor !== parseError
    ) {
        ParseFailureReportDialog(
            message = parseError.message,
            isReporting = uiState.isReportingParseFailure,
            onCancel = { reportDialogDismissedFor = parseError },
            onRetry = {
                reportDialogDismissedFor = parseError
                viewModel.retryError()
            },
            onReport = { viewModel.reportParseFailure() },
        )
    }
    var showClearCompletedDialog by remember { mutableStateOf(false) }
    var showQualitySheet by remember { mutableStateOf(false) }
    var viewer by remember { mutableStateOf<Pair<List<String>, Int>?>(null) }
    var recentViewing by remember { mutableStateOf<DownloadHistoryItem?>(null) }
    var pickingCollection by remember { mutableStateOf(false) }
    var collectionSelection by remember(uiState.contentInfo?.id, uiState.parsedUrl) {
        mutableStateOf<Set<Int>?>(null)
    }

    // 最近保存：分页取 3 条。重取时机：任务完成、回前台（模块下载/
    // 历史页删除等首页看不见的变化）、完成提示出现——任务先置
    // COMPLETED、历史后落盘，只盯 completedCount 会抢在落盘前读到旧
    // 列表且不再重读；successMessage 在历史落盘后才置位，作第二触发。
    // recentLoaded 区分「还没读完」和「真的没有」。
    var recentHistory by remember { mutableStateOf<List<DownloadHistoryItem>>(emptyList()) }
    var recentLoaded by remember { mutableStateOf(false) }
    var resumeTick by remember { mutableStateOf(0) }
    val lifecycleOwner = remember(context) {
        generateSequence(context) { (it as? android.content.ContextWrapper)?.baseContext }
            .filterIsInstance<LifecycleOwner>()
            .firstOrNull()
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeTick++
                // 设置页/后台期间改的保存画质回前台一并同步；
                // 今日下载数同理（后台模块下载/跨零点后不能停在旧值）
                viewModel.refreshSaveQuality()
                viewModel.refreshTodayCount()
            }
        }
        lifecycleOwner?.lifecycle?.addObserver(observer)
        onDispose { lifecycleOwner?.lifecycle?.removeObserver(observer) }
    }
    val completedCount = tasks.count { it.status == DownloadStatus.COMPLETED }
    // 清空已完成只清全下完的（部分完成是补下入口，数据层保留）：
    // 按钮显隐/计数/确认文案都按这个口径，不再按全部 COMPLETED 算
    val clearableCompletedCount = tasks.count {
        it.status == DownloadStatus.COMPLETED && it.errorMessage.isNullOrBlank()
    }
    val partialCompletedCount = completedCount - clearableCompletedCount
    LaunchedEffect(completedCount, resumeTick, uiState.successMessage) {
        try {
            recentHistory = withContext(Dispatchers.IO) {
                HistoryRepository(context).getPage("", null, 3, 0).items
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 刷新失败保留上次列表，不把已有最近保存抹成空/引导页
            if (!recentLoaded) recentHistory = emptyList()
        }
        recentLoaded = true
    }

    // 解析成功滚到预览区；新任务置顶后滚到任务区。
    // item 序号：0 头部+解析，1 预览，2 统计，3 任务标题。
    LaunchedEffect(uiState.contentInfo?.id, uiState.parsedUrl) {
        // 只在列表顶部附近才滚：用户正往下浏览任务/最近保存时不劫持位置
        if (uiState.contentInfo != null && listState.firstVisibleItemIndex <= 1) {
            try {
                listState.animateScrollToItem(1)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 列表还没量好时定位失败不影响功能
            }
        }
    }
    var lastTaskCount by remember { mutableStateOf(0) }
    val firstTaskId = tasks.firstOrNull()?.id
    LaunchedEffect(firstTaskId) {
        val grew = tasks.size > lastTaskCount
        lastTaskCount = tasks.size
        if (grew && firstTaskId != null && listState.firstVisibleItemIndex <= 2) {
            try {
                listState.animateScrollToItem(3)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 同上
            }
        }
    }

    // 第一次有下载任务时才申请通知权限（不在冷启动弹）
    val hasActiveTask = tasks.any {
        it.status == DownloadStatus.PENDING || it.status == DownloadStatus.DOWNLOADING
    }
    LaunchedEffect(hasActiveTask) {
        if (hasActiveTask) {
            (context as? com.knightlsy.douyin.MainActivity)
                ?.requestNotificationPermissionIfNeeded()
        }
    }

    // 从设置页回来时同步保存画质/模块状态/今日数
    LaunchedEffect(Unit) {
        viewModel.refreshSaveQuality()
        viewModel.refreshTodayCount()
    }

    LaunchedEffect(uiState.successMessage) {
        uiState.successMessage?.let {
            AppToast.show(it, long = uiState.successMessageLong)
            viewModel.clearSuccessMessage()
        }
    }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(top = 14.dp, bottom = 104.dp),
        ) {
            // ── 头部 + 解析 ──
            item {
                Column {
                    BrandRow()
                    Spacer(Modifier.height(26.dp))
                    Text(
                        text = buildAnnotatedString {
                            append("把喜欢的，\n")
                            withStyle(SpanStyle(color = c.ink.copy(alpha = 0.36f))) {
                                append("留下来。")
                            }
                        },
                        modifier = Modifier.padding(horizontal = BgSpace.gutter),
                        fontFamily = FontFamily.SansSerif,
                        fontSize = 40.sp,
                        lineHeight = 45.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = (-0.5).sp,
                        color = c.ink,
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = "无水印视频 · 图集 · 实况照片",
                        modifier = Modifier.padding(horizontal = BgSpace.gutter),
                        fontSize = 13.sp,
                        color = c.ink3,
                    )
                    Spacer(Modifier.height(22.dp))

                    // 剪贴板新链接：编辑中不自动覆盖，用户决定用不用
                    BgDisclosure(visible = uiState.clipboardCandidate != null) {
                        Column {
                            ClipboardCandidateBanner(
                                candidateUrl = uiState.clipboardCandidate.orEmpty(),
                                onUse = viewModel::applyClipboardCandidate,
                                onDismiss = viewModel::dismissClipboardCandidate,
                            )
                            Spacer(Modifier.height(12.dp))
                        }
                    }

                    LinkInputCard(
                        url = uiState.inputUrl,
                        isLoading = uiState.isLoading,
                        onUrlChange = viewModel::onUrlChanged,
                        onPaste = viewModel::pasteFromClipboard,
                        onParse = viewModel::parseAndPreview,
                        onCancel = viewModel::cancelParse,
                    )

                    // 批量解析进度：常驻一行（toast 会消失，逐条解析要几十秒）
                    BgDisclosure(visible = uiState.batchProgress != null) {
                        Column {
                            Spacer(Modifier.height(10.dp))
                            Text(
                                text = uiState.batchProgress.orEmpty(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = BgSpace.gutter),
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = c.ink2,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = buildAnnotatedString {
                            append("在抖音点 ")
                            withStyle(
                                SpanStyle(
                                    color = c.ink2,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                            ) { append("分享 → 复制链接") }
                            append("，回来粘贴即可")
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = BgSpace.gutter),
                        fontSize = 12.sp,
                        color = c.ink3,
                        textAlign = TextAlign.Center,
                    )

                    // 解析失败：常驻错误条 + 复制诊断。
                    // 保留最后一份 error 渲染退场动画，否则清空瞬间内容先消失、
                    // 高度再塌，收起动画只剩空白。
                    var lastError by remember { mutableStateOf<MainError?>(null) }
                    LaunchedEffect(uiState.error) {
                        if (uiState.error != null) lastError = uiState.error
                    }
                    BgDisclosure(visible = uiState.error != null) {
                        Column {
                            Spacer(Modifier.height(14.dp))
                            lastError?.let { error ->
                                ErrorBanner(
                                    error = error,
                                    onRetry = viewModel::retryError,
                                    onDismiss = viewModel::clearError,
                                    onPaste = viewModel::pasteFromClipboard,
                                    onReport = if (error.kind == MainErrorKind.PARSE_FAILED &&
                                        !uiState.parseFailureReported
                                    ) {
                                        { reportDialogDismissedFor = null }
                                    } else null,
                                )
                            }
                        }
                    }

                    // 批量解析失败：常驻入口（重试走多链接确认、放弃清掉），
                    // 保留最后一份计数渲染退场动画，同上方错误条。
                    var lastBatchFailedCount by remember { mutableStateOf(0) }
                    LaunchedEffect(uiState.batchFailedUrls.size) {
                        if (uiState.batchFailedUrls.isNotEmpty()) {
                            lastBatchFailedCount = uiState.batchFailedUrls.size
                        }
                    }
                    BgDisclosure(visible = uiState.batchFailedUrls.isNotEmpty()) {
                        Column {
                            Spacer(Modifier.height(14.dp))
                            BatchFailedBanner(
                                count = lastBatchFailedCount,
                                onRetry = viewModel::retryBatchFailed,
                                onDismiss = viewModel::dismissBatchFailed,
                            )
                        }
                    }

                    // 模块状态条：仅模块开启时平滑出现，点击进设置（模块开关/版本支持/入口状态）
                    BgDisclosure(visible = moduleEnabled) {
                        Column {
                            Spacer(Modifier.height(16.dp))
                            ModuleStrip(showVersionSupport = moduleEnabled, onClick = { onSelectTab("settings") })
                        }
                    }

                    interruptedNotice?.let { notice ->
                        Spacer(Modifier.height(14.dp))
                        InterruptedNoticeBanner(
                            message = notice,
                            tasks = interruptedTasks,
                            onReparse = { viewModel.reparseInterrupted(it) },
                            onDismiss = { viewModel.clearInterruptedNotice() },
                            onDiscard = { viewModel.discardInterruptedTasks() },
                        )
                    }
                }
            }

            // ── 解析结果 ──
            item {
                val reduced = rememberReducedMotion()
                AnimatedVisibility(
                    visible = uiState.contentInfo != null,
                    enter = if (reduced) {
                        fadeIn(tween(REDUCED_MOTION_MS))
                    } else {
                        expandVertically(BgMotion.liquidSpring()) +
                            fadeIn(tween(BgMotion.ENTER_MS))
                    },
                    exit = if (reduced) {
                        fadeOut(tween(REDUCED_MOTION_MS))
                    } else {
                        shrinkVertically(BgMotion.liquidSpring()) +
                            fadeOut(tween(BgMotion.EXIT_MS))
                    },
                ) {
                    Column {
                        Spacer(Modifier.height(20.dp))
                        uiState.alreadyDownloadedFile?.let { downloaded ->
                            DuplicateBanner(
                                // content:// 直用，旧式路径经 FileProvider
                                //（同 TaskCard.openTaskFile 先例）；两种都不是
                                // 就不给「打开已下载」按钮，点了没反应最伤信任
                                onOpen = if (
                                    downloaded.startsWith("content://") ||
                                    downloaded.startsWith("/")
                                ) {
                                    {
                                        val uri = when {
                                            downloaded.startsWith("content://") ->
                                                android.net.Uri.parse(downloaded)
                                            else -> runCatching {
                                                androidx.core.content.FileProvider
                                                    .getUriForFile(
                                                        context,
                                                        "${context.packageName}.fileprovider",
                                                        java.io.File(downloaded),
                                                    )
                                            }.getOrNull()
                                        }
                                        if (uri == null) {
                                            AppToast.show("文件位置不可用")
                                        } else {
                                            runCatching {
                                                context.startActivity(
                                                    android.content.Intent.createChooser(
                                                        android.content.Intent(
                                                            android.content.Intent.ACTION_VIEW,
                                                        ).apply {
                                                            setDataAndType(uri, "*/*")
                                                            addFlags(
                                                                android.content.Intent
                                                                    .FLAG_GRANT_READ_URI_PERMISSION,
                                                            )
                                                        },
                                                        "打开已下载文件",
                                                    ),
                                                )
                                            }.onFailure {
                                                AppToast.show("没有可用的应用打开这个文件")
                                            }
                                        }
                                    }
                                } else {
                                    null
                                },
                            )
                            Spacer(Modifier.height(12.dp))
                        }
                        when (val info = uiState.contentInfo) {
                            is ContentInfo.Video -> VideoPreviewCard(
                                video = info,
                                onPlay = {
                                    // 预览用第二档省流量（候选高→低）；
                                    // 只有一档（跟随抖音）就用它本身
                                    val url = info.candidateUrls.getOrNull(1)
                                        ?: info.videoUrl.ifBlank {
                                            info.candidateUrls.firstOrNull().orEmpty()
                                        }
                                    if (url.isNotBlank()) {
                                        playingUrl = url
                                    } else {
                                        AppToast.show("暂无可用播放地址，可直接下载后观看")
                                    }
                                },
                                onDownload = { viewModel.startDownload() },
                                qualityOptions = (info.candidateUrls.ifEmpty {
                                    listOf(info.videoUrl)
                                }).mapIndexed { index, url ->
                                    viewModel.qualityLabel(url, index) to
                                        uiState.qualitySizes[index]?.let { formatBytes(it) }
                                },
                                selectedQuality = uiState.selectedQualityIndex,
                                onQualityChange = { viewModel.selectQuality(it) },
                                onDownloadAudio = { viewModel.startDownloadAudio() },
                                onDownloadCover = { viewModel.startDownloadCover() },
                                downloadLabel = if (
                                    uiState.alreadyDownloadedFile != null
                                ) {
                                    "再下载一份"
                                } else {
                                    "下载视频"
                                },
                                onQualityClick = { showQualitySheet = true },
                                // 原链接取解析快照 parsedUrl（contentInfo 无此字段；
                                // 输入框可能已被改动），同 ViewModel 建任务的取法
                                originalUrl = uiState.parsedUrl
                                    ?: uiState.inputUrl.trim(),
                            )

                            is ContentInfo.ImageCollection -> CollectionPreviewCard(
                                collection = info,
                                selected = collectionSelection
                                    ?: info.imageUrls.indices.toSet(),
                                onSelectedChange = { collectionSelection = it },
                                onImageClick = { idx -> viewer = info.imageUrls to idx },
                                onRequestPick = { pickingCollection = true },
                                // 主按钮真下载已选：勾选状态就在这里，
                                // 按下标下（实况同下标对应），与选图浮层确认同一接线
                                onDownloadSelected = {
                                    val sel = collectionSelection
                                        ?: info.imageUrls.indices.toSet()
                                    viewModel.startDownloadSelectedIndices(sel.sorted())
                                },
                                alreadyDownloaded =
                                    uiState.alreadyDownloadedFile != null,
                                originalUrl = uiState.parsedUrl
                                    ?: uiState.inputUrl.trim(),
                            )

                            else -> Unit
                        }
                    }
                }
            }

            // ── 统计 ──
            item {
                Spacer(Modifier.height(24.dp))
                StatsBar(
                    todayCount = todayCount,
                    totalCount = stats.successDownloads,
                    qualityLabel = saveQuality.label,
                    onQualityClick = { showQualitySheet = true },
                )
            }

            // ── 下载任务 ──
            if (tasks.isNotEmpty()) {
                item {
                    Spacer(Modifier.height(24.dp))
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = BgSpace.gutter),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BgSectionLabel(
                            text = "下载任务",
                            modifier = Modifier.weight(1f),
                        )
                        // 一键重试全部失败/部分完成：逐条走同一重试守卫，
                        // 过期链接各自先重新解析，并发由下载门排队
                        val failedCount = tasks.count {
                            it.status == DownloadStatus.FAILED ||
                                (it.status == DownloadStatus.COMPLETED &&
                                    !it.errorMessage.isNullOrBlank())
                        }
                        if (failedCount > 0) {
                            Box(
                                Modifier
                                    .heightIn(min = 44.dp)
                                    .clip(CircleShape)
                                    .pressable(onClick = { viewModel.retryAllFailed() })
                                    .padding(horizontal = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "重试全部失败（$failedCount）",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = c.ink,
                                )
                            }
                        }
                        if (clearableCompletedCount > 0) {
                            Box(
                                Modifier
                                    .heightIn(min = 44.dp)
                                    .clip(CircleShape)
                                    .pressable(onClick = { showClearCompletedDialog = true })
                                    .padding(horizontal = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "清空已完成（$clearableCompletedCount）",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = c.ink3,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                }

                items(tasks, key = { it.id }) { task ->
                    Column(
                        Modifier
                            .padding(horizontal = BgSpace.gutter, vertical = 4.dp)
                            .animateItem(placementSpec = BgMotion.liquidSpring()),
                    ) {
                        TaskCard(
                            task = task,
                            onCancel = { viewModel.cancelDownload(task.id) },
                            onRetry = { viewModel.retryDownload(task.id) },
                            onRemove = { viewModel.removeTask(task.id) },
                            onPause = { viewModel.pauseDownload(task.id) },
                        )
                    }
                }
            }

            // ── 最近保存 / 首次引导 ──
            if (recentLoaded && recentHistory.isNotEmpty()) {
                item {
                    Spacer(Modifier.height(26.dp))
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = BgSpace.gutter),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BgSectionLabel(
                            text = "最近保存",
                            modifier = Modifier.weight(1f),
                        )
                        Box(
                            Modifier
                                .heightIn(min = 44.dp)
                                .clip(CircleShape)
                                .pressable(onClick = { onSelectTab("history") })
                                .padding(horizontal = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "查看全部 ›",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = c.ink3,
                            )
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    RecentList(
                        items = recentHistory,
                        onOpen = { item ->
                            scope.launch {
                                val existing = withContext(Dispatchers.IO) {
                                    item.downloadedFiles.mapNotNull { entry ->
                                        HistoryFiles.resolve(context, entry)
                                    }
                                }
                                when {
                                    existing.isEmpty() -> AppToast.show("本地文件已不存在，长按可重新解析下载")
                                    item.contentType == ContentType.IMAGE_COLLECTION ||
                                        item.contentType == ContentType.LIVE -> {
                                        recentViewing = item
                                        viewer = existing to 0
                                    }
                                    else -> {
                                        recentViewing = item
                                        val file = existing.first()
                                        playingUrl = if (file.startsWith("/")) {
                                            android.net.Uri.fromFile(
                                                java.io.File(file),
                                            ).toString()
                                        } else {
                                            file
                                        }
                                    }
                                }
                            }
                        },
                        onReparse = { item -> viewModel.downloadFromUrl(item.originalUrl) },
                    )
                }
            } else if (recentLoaded && uiState.contentInfo == null && tasks.isEmpty()) {
                item {
                    Spacer(Modifier.height(26.dp))
                    OnboardingGuide()
                }
            }
        }

        // ── 保存画质底部面板 ──
        QualitySheet(
            visible = showQualitySheet,
            selected = saveQuality,
            onSelect = { quality ->
                viewModel.setSaveQuality(quality)
                showQualitySheet = false
            },
            onDismiss = { showQualitySheet = false },
        )
    }

    /* ── 播放器 ── */
    playingUrl?.let { url ->
        VideoPlayerDialog(
            videoUrl = url,
            // 最近保存打开的播放器点下载是整条重新解析，不是下当前文件
            downloadLabel = if (recentViewing != null) "重新解析下载" else "下载此视频",
            onDownload = { downloadUrl ->
                val recent = recentViewing
                if (recent != null) {
                    playingUrl = null
                    recentViewing = null
                    if (recent.originalUrl.isNotBlank()) {
                        viewModel.downloadFromUrl(recent.originalUrl)
                    } else {
                        AppToast.show("这条记录没有原链接，无法重新下载")
                    }
                } else {
                    playingUrl = null
                    viewModel.startDownloadWithUrl(downloadUrl)
                }
            },
            onDismiss = {
                playingUrl = null
                recentViewing = null
            },
        )
    }

    /* ── 看图 ── */
    viewer?.let { (urls, idx) ->
        ImageViewerDialog(
            urls = urls,
            initialIndex = idx,
            downloadLabel = if (recentViewing != null) "重新解析下载" else "下载当前张",
            // 图集预览里下当前张不关看图器：翻到下一张还能接着下，
            // 按钮在看图器内变「已加入下载」给反馈。最近保存是整条
            // 重新解析，要回首页看解析过程，仍关闭。
            keepOpenAfterDownload = recentViewing == null,
            onDismiss = {
                viewer = null
                recentViewing = null
            },
            onDownloadCurrent = { index, _ ->
                val recent = recentViewing
                if (recent != null) {
                    viewer = null
                    recentViewing = null
                    if (recent.originalUrl.isNotBlank()) {
                        viewModel.downloadFromUrl(recent.originalUrl)
                    } else {
                        AppToast.show("这条记录没有原链接，无法重新下载")
                    }
                } else {
                    // 按当前页下标下当前张，保留解析预览逐张接着下
                    viewModel.startDownloadSelectedIndices(
                        listOf(index),
                        preservePreview = true,
                    )
                }
            },
        )
    }

    val pickingTarget = uiState.contentInfo as? ContentInfo.ImageCollection
    if (pickingCollection && pickingTarget != null) {
        ImageSelectionSheet(
            collection = pickingTarget,
            initialSelection = collectionSelection
                ?: pickingTarget.imageUrls.indices.toSet(),
            onDismiss = { pickingCollection = false },
            onConfirm = { indices ->
                pickingCollection = false
                viewModel.startDownloadSelectedIndices(indices)
            },
            onSelectionChange = { collectionSelection = it },
        )
    }

    /* ── 多链接确认 ── */
    uiState.multiLinkPrompt?.let { urls ->
        BgConfirmSheet(
            title = "检测到 ${urls.size} 条链接",
            message = "全部解析并加入下载，失败的单独标记。",
            confirmText = "全部解析",
            secondaryText = "只解析第一条",
            onSecondary = { viewModel.parseFirstLinkOnly() },
            onConfirm = { viewModel.confirmBatchDownload() },
            onDismiss = { viewModel.dismissMultiLinkPrompt() },
        )
    }

    /* ── 清空已完成确认 ── */
    if (showClearCompletedDialog) {
        BgConfirmSheet(
            title = "清空已完成任务",
            message = "清空 $clearableCompletedCount 条已完成任务，已下载的文件不受影响。" +
                if (partialCompletedCount > 0) {
                    "部分完成的 $partialCompletedCount 条会保留，可重试补齐。"
                } else {
                    ""
                },
            confirmText = "清空",
            danger = true,
            onConfirm = {
                viewModel.clearCompletedTasks()
                showClearCompletedDialog = false
            },
            onDismiss = { showClearCompletedDialog = false },
        )
    }
}

/** 品牌行：极光黑块 ↓ + 绿点 + DOWNLOADER，右侧版本胶囊。与桌面图标同形。 */
@Composable
private fun BrandRow() {
    val c = LocalBgColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = BgSpace.gutter),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(30.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(
                    Brush.linearGradient(
                        listOf(Color(0xFF33262A), Color(0xFF0D0D10)),
                    ),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "↓",
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
            )
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 5.dp, end = 5.dp)
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF22B573)),
            )
        }
        Spacer(Modifier.width(9.dp))
        Text(
            text = "DOWNLOADER",
            fontSize = 12.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 1.9.sp,
            color = c.ink,
            modifier = Modifier.weight(1f),
        )
        Box(
            Modifier
                .clip(CircleShape)
                .border(1.dp, c.hair, CircleShape)
                .padding(horizontal = 10.dp, vertical = 5.dp),
        ) {
            Text(
                text = "v${BuildConfig.VERSION_NAME}",
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = c.ink3,
            )
        }
    }
}

/** 模块状态条：绿点 + 模块已连接，整条进设置模块区。续火花从设置里的「续火花」行进。 */
@Composable
private fun ModuleStrip(showVersionSupport: Boolean, onClick: () -> Unit) {
    val c = LocalBgColors.current
    val context = LocalContext.current
    val hostVersionSupport = remember { HostVersionSupport.read(context) }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = BgSpace.gutter)
            .bgGlassSurface(BgRadius.r4, BgGlassTier.INTERACTIVE)
            .pressable(onClick = onClick, pressedScale = 0.985f)
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(c.success),
        )
        Spacer(Modifier.width(9.dp))
        Text(
            text = if (showVersionSupport) {
                "模块已连接 · ${hostVersionSupport.displayLine}"
            } else {
                "模块已连接"
            },
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = c.ink,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "›",
            fontSize = 16.sp,
            color = c.ink3,
        )
    }
}

/**
 * 剪贴板新链接提示条。带链接尾段帮用户确认是哪一条：
 * 只显主机 + 路径尾段（长段截尾 10 位），不全显链接。
 */
@Composable
private fun ClipboardCandidateBanner(
    candidateUrl: String,
    onUse: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = LocalBgColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = BgSpace.gutter)
            .bgGlassSurface(BgRadius.r3, BgGlassTier.INTERACTIVE)
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = "检测到剪贴板新链接",
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = c.ink,
                maxLines = 1,
            )
            val tail = clipboardCandidateTail(candidateUrl)
            if (tail.isNotBlank()) {
                Text(
                    text = tail,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = c.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        BannerPill("忽略", primary = false, onClick = onDismiss)
        Spacer(Modifier.width(6.dp))
        BannerPill("使用", primary = true, onClick = onUse)
    }
}

/** 候选链接的可辨识尾段：主机 + 最后一段路径，长段只留尾 10 位。 */
private fun clipboardCandidateTail(url: String): String {
    val noScheme = url.trim().substringAfter("://", url.trim())
        .substringBefore("?").substringBefore("#").trimEnd('/')
    if (noScheme.isBlank()) return ""
    val host = noScheme.substringBefore("/")
    val last = noScheme.substringAfterLast("/", "")
    if (last.isBlank()) return host
    return if (last.length > 14) "$host/…${last.takeLast(10)}" else "$host/…/$last"
}

@Composable
private fun BannerPill(text: String, primary: Boolean, onClick: () -> Unit) {
    val c = LocalBgColors.current
    Box(
        Modifier
            .heightIn(min = 44.dp)
            .clip(CircleShape)
            .then(
                if (primary) Modifier.background(c.accent)
                else Modifier.border(1.dp, c.hair, CircleShape)
            )
            .pressable(onClick = onClick, pressedScale = 0.94f)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Bold,
            color = if (primary) c.accentInk else c.ink2,
        )
    }
}

/** 已下载过提示。[onOpen] 为空（文件位置打不开）时不显示打开按钮。 */
@Composable
private fun DuplicateBanner(onOpen: (() -> Unit)?) {
    val c = LocalBgColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = BgSpace.gutter)
            .clip(RoundedCornerShape(BgRadius.r2))
            .background(c.raise)
            .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "已下载过，再下会多一份",
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = c.ink2,
            modifier = Modifier.weight(1f),
        )
        if (onOpen != null) {
            TextButton(onClick = onOpen) {
                Text("打开已下载", fontSize = 12.5.sp, fontWeight = FontWeight.Bold, color = c.ink)
            }
        }
    }
}

/**
 * 常驻错误条：失败留在解析卡下方，带重试与复制诊断，
 * 由用户主动关闭。诊断只在点「复制诊断」时进剪贴板，
 * 不静默覆盖用户刚复制的分享链接。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ErrorBanner(
    error: MainError,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    /** 「重新粘贴」真读剪贴板（粘贴并解析），不是只清框聚焦。 */
    onPaste: () -> Unit = {},
    /** 解析失败手动上报入口（打开上报弹窗），null = 不显示。 */
    onReport: (() -> Unit)? = null,
) {
    val c = LocalBgColors.current
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    // 标题按错误类型变：一律「解析失败」用户分不清是链接贴错、
    // 没权限还是断网，处置完全不同。INVALID_LINK / PARSE_FAILED
    // 是大类，再按文案细分（空输入不是「不是抖音链接」，
    // 超时/断网不该只写「解析失败」）。
    val title = when (error.kind) {
        MainErrorKind.INVALID_LINK -> when {
            error.message.contains("没有原链接") -> "没有原链接"
            error.message.contains("请先粘贴") -> "还没粘贴链接"
            error.message.contains("无法识别") -> "链接无法识别"
            else -> "不是抖音链接"
        }
        MainErrorKind.PERMISSION -> "没有存储权限"
        MainErrorKind.NO_NETWORK -> "网络不可用"
        MainErrorKind.PASTE_NO_LINK -> "剪贴板里没有链接"
        MainErrorKind.SHARE_NO_LINK -> "分享内容里没有链接"
        MainErrorKind.PARSE_FAILED -> when {
            error.message.contains("超时") -> "解析超时"
            error.message.contains("网络") -> "网络连接失败"
            else -> "解析失败"
        }
    }
    val retryLabel = when (error.kind) {
        MainErrorKind.PARSE_FAILED, MainErrorKind.NO_NETWORK -> "重试"
        MainErrorKind.PASTE_NO_LINK, MainErrorKind.INVALID_LINK -> "重新粘贴"
        MainErrorKind.PERMISSION -> "去设置"
        MainErrorKind.SHARE_NO_LINK -> null
    }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = BgSpace.gutter)
            .clip(RoundedCornerShape(BgRadius.r3))
            .background(c.danger.copy(alpha = 0.07f))
            .border(1.dp, c.danger.copy(alpha = 0.28f), RoundedCornerShape(BgRadius.r3))
            .padding(start = 16.dp, end = 8.dp, top = 13.dp, bottom = 6.dp),
    ) {
        Text(
            text = title,
            fontSize = 14.sp,
            fontWeight = FontWeight.ExtraBold,
            color = c.danger,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = error.message,
            fontSize = 12.5.sp,
            lineHeight = 18.sp,
            color = c.ink2,
        )
        // 窄屏/大字体下 4 个按钮一行放不下会溢出裁切，FlowRow 自动折行右对齐
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            if (!error.diagnostic.isNullOrBlank()) {
                TextButton(onClick = {
                    clipboard.setText(
                        AnnotatedString("${error.message}\n\n${error.diagnostic}"),
                    )
                    AppToast.show("诊断信息已复制")
                }) {
                    // 复制诊断降为次级：小一号弱色，主行动是重试/重新粘贴/去设置
                    Text("复制诊断", fontSize = 11.5.sp, color = c.ink3)
                }
            }
            if (error.kind == MainErrorKind.PARSE_FAILED && !error.retryUrl.isNullOrBlank()) {
                TextButton(onClick = {
                    runCatching {
                        context.startActivity(
                            android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse(error.retryUrl),
                            ),
                        )
                    }.onFailure {
                        AppToast.show("没有可用的浏览器")
                    }
                }) {
                    Text("浏览器打开", fontSize = 12.5.sp, color = c.ink3)
                }
            }
            if (onReport != null) {
                TextButton(onClick = onReport) {
                    Text("上报", fontSize = 12.5.sp, color = c.ink3)
                }
            }
            if (retryLabel != null) {
                TextButton(onClick = {
                    when (error.kind) {
                        // 去系统设置开存储权限，回来再试
                        MainErrorKind.PERMISSION -> {
                            runCatching {
                                context.startActivity(
                                    android.content.Intent(
                                        android.provider.Settings
                                            .ACTION_APPLICATION_DETAILS_SETTINGS,
                                        android.net.Uri.fromParts(
                                            "package", context.packageName, null,
                                        ),
                                    ),
                                )
                            }.onFailure {
                                AppToast.show("打不开系统设置，请手动到设置里允许存储权限")
                            }
                            onDismiss()
                        }
                        // 「重新粘贴」真读剪贴板并解析：用户刚去抖音
                        // 复制了新链接，点它就该直接用新链接；
                        // 剪贴板仍无链接时错误条换成 PASTE_NO_LINK 说明。
                        // （VM retryError 对 INVALID_LINK 只清框，故走 onPaste）
                        MainErrorKind.INVALID_LINK,
                        MainErrorKind.PASTE_NO_LINK -> onPaste()
                        else -> onRetry()
                    }
                }) {
                    Text(
                        retryLabel,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = c.ink,
                    )
                }
            }
            TextButton(onClick = onDismiss) {
                Text("关闭", fontSize = 12.5.sp, color = c.ink3)
            }
        }
    }
}

/** 批量解析失败条：样式同常驻错误条，重试/放弃二选一。 */
@Composable
private fun BatchFailedBanner(
    count: Int,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = LocalBgColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = BgSpace.gutter)
            .clip(RoundedCornerShape(BgRadius.r3))
            .background(c.danger.copy(alpha = 0.07f))
            .border(1.dp, c.danger.copy(alpha = 0.28f), RoundedCornerShape(BgRadius.r3))
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "$count 条解析失败",
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            color = c.danger,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onRetry) {
            Text(
                "重试",
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Bold,
                color = c.ink,
            )
        }
        TextButton(onClick = onDismiss) {
            Text("放弃", fontSize = 12.5.sp, color = c.ink3)
        }
    }
}

/**
 * 上次中断提示条。「知道了」只收起本次提示、记录保留下次再提示；
 * 「清除记录」明确放弃、删待恢复记录不再提示。
 */
@Composable
private fun InterruptedNoticeBanner(
    message: String,
    tasks: List<InterruptedTask>,
    onReparse: (InterruptedTask) -> Unit,
    onDismiss: () -> Unit,
    onDiscard: () -> Unit,
) {
    val c = LocalBgColors.current
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = BgSpace.gutter)
            .clip(RoundedCornerShape(BgRadius.r3))
            .background(c.raise)
            .padding(start = 16.dp, end = 8.dp, top = 11.dp, bottom = 11.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = message,
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
                color = c.ink2,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onDismiss) {
                Text("知道了", fontSize = 12.5.sp, color = c.ink3)
            }
        }
        tasks.filter { it.originalUrl.isNotBlank() }.forEach { task ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = task.title.ifBlank { "无标题" },
                    fontSize = 12.5.sp,
                    color = c.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { onReparse(task) }) {
                    Text(
                        "重新解析",
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = c.ink,
                    )
                }
            }
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(onClick = onDiscard) {
                Text("清除记录", fontSize = 12.5.sp, color = c.danger)
            }
        }
    }
}

/**
 * 保存画质底部面板（样机 sheet）：遮罩 + 底部玻璃面板，
 * 选项依次浮现（staggered delay），选中行灰底 + 黑勾圈。
 *
 * 走 Dialog 全屏窗口（同 ForceUpdateDialog 先例，LocalBgColors 在
 * Dialog 内可用）：页内浮层会被 DockClearance 切断遮罩、底栏露在
 * 遮罩外可点且面板悬空；Dialog 遮罩盖满全屏含底栏，面板贴底。
 */
@Composable
private fun QualitySheet(
    visible: Boolean,
    selected: SaveQuality,
    onSelect: (SaveQuality) -> Unit,
    onDismiss: () -> Unit,
) {
    val c = LocalBgColors.current
    val reduced = rememberReducedMotion()
    // 子项入场开关：Dialog 首帧 itemsShown=false，LaunchedEffect 延迟
    // 一帧置 true，选项才有依次浮现而不是整块硬切。
    var itemsShown by remember { mutableStateOf(false) }
    LaunchedEffect(visible) {
        itemsShown = visible
    }
    if (!visible) return
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.38f))
                .pressable(onClick = onDismiss, pressedScale = 1f),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                Modifier
                    .widthIn(max = 640.dp)
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp)
                    // 贴底：底距 10dp + 导航栏 inset（decorFitsSystemWindows=false
                    // 后 Dialog 画到导航栏下，不补 inset 面板会压住手势条）
                    .navigationBarsPadding()
                    .padding(bottom = 10.dp)
                    // 横屏/大字体限高 72% 屏高 + 内部滚动，顶部不被裁（样机 .sheet max-height:72%）
                    .heightIn(max = maxHeight * 0.72f)
                    .bgGlassSurface(BgRadius.r4, BgGlassTier.STRUCTURAL)
                    .background(c.surface.copy(alpha = 0.92f), RoundedCornerShape(BgRadius.r4))
                    .pressable(onClick = {}, pressedScale = 1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 12.dp),
            ) {
                Box(
                    Modifier
                        .align(Alignment.CenterHorizontally)
                        .size(width = 38.dp, height = 5.dp)
                        .clip(CircleShape)
                        .background(c.ink.copy(alpha = 0.28f)),
                )
                Spacer(Modifier.height(14.dp))
                Text(
                    text = "保存画质",
                    modifier = Modifier.padding(horizontal = 10.dp),
                    fontSize = 17.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = c.ink,
                )
                Spacer(Modifier.height(8.dp))
                SaveQuality.entries.forEachIndexed { index, quality ->
                    val isSelected = quality == selected
                    AnimatedVisibility(
                        visible = itemsShown,
                        enter = if (reduced) {
                            fadeIn(tween(REDUCED_MOTION_MS))
                        } else {
                            fadeIn(tween(220, delayMillis = 45 * index)) +
                                slideInVertically(
                                    tween(280, delayMillis = 45 * index),
                                ) { it / 3 }
                        },
                        exit = fadeOut(tween(BgMotion.EXIT_MS)),
                    ) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(BgRadius.r2))
                                .background(
                                    if (isSelected) c.ink.copy(alpha = 0.08f)
                                    else androidx.compose.ui.graphics.Color.Transparent,
                                )
                                .semantics {
                                    role = Role.RadioButton
                                    this.selected = isSelected
                                }
                                .pressable(
                                    onClick = { onSelect(quality) },
                                    pressedScale = 0.985f,
                                    role = null,
                                )
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = quality.label,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = c.ink,
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = quality.description,
                                    fontSize = 11.5.sp,
                                    color = c.ink3,
                                )
                            }
                            Box(
                                Modifier
                                    .size(24.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (isSelected) c.accent
                                        else androidx.compose.ui.graphics.Color.Transparent,
                                    )
                                    .border(
                                        1.5.dp,
                                        if (isSelected) c.accent
                                        else c.ink.copy(alpha = 0.3f),
                                        CircleShape,
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (isSelected) {
                                    Text(
                                        text = "✓",
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = c.accentInk,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 首次使用引导：三步细线行。 */
@Composable
private fun OnboardingGuide() {
    val c = LocalBgColors.current
    Column(Modifier.padding(horizontal = BgSpace.gutter)) {
        BgSectionLabel(text = "开始使用")
        Spacer(Modifier.height(8.dp))
        GuideStep("01", "复制抖音分享链接", "在抖音里点分享 → 复制链接")
        GuideStep("02", "切回本 App", "新链接会自动填入")
        GuideStep("03", "点「解析」", "视频、图集、实况照片都能保存")
    }
}

@Composable
private fun GuideStep(index: String, title: String, desc: String) {
    val c = LocalBgColors.current
    Column {
        Row(
            Modifier.padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = index,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = c.ink3,
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = c.ink,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = desc,
                    fontSize = 12.sp,
                    color = c.ink3,
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.hair))
    }
}

/**
 * 最近保存细线行：点击打开本地文件，长按重新解析。
 * 没有本地文件的记录标「仅记录」。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RecentList(
    items: List<DownloadHistoryItem>,
    onOpen: (DownloadHistoryItem) -> Unit,
    onReparse: (DownloadHistoryItem) -> Unit,
) {
    val c = LocalBgColors.current
    val context = LocalContext.current
    val fmt = remember { java.text.SimpleDateFormat("MM-dd", java.util.Locale.getDefault()) }
    Column(Modifier.padding(horizontal = BgSpace.gutter)) {
        items.forEachIndexed { i, item ->
            val hasUrl = item.originalUrl.isNotBlank()
            val rowInteraction = remember(item.id) { MutableInteractionSource() }
            Row(
                Modifier
                    .fillMaxWidth()
                    .combinedClickable(
                        interactionSource = rowInteraction,
                        indication = null,
                        onClick = { onOpen(item) },
                        onLongClick = {
                            if (hasUrl) onReparse(item)
                            else AppToast.show("这条记录没有原链接，无法重新解析")
                        },
                    )
                    .pressFeedbackOnly(rowInteraction, pressedScale = 0.985f)
                    .padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(width = 46.dp, height = 58.dp)
                        .clip(RoundedCornerShape(13.dp))
                        .background(c.raise),
                ) {
                    SubcomposeAsyncImage(
                        model = item.coverUrl,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                        error = {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text(
                                    text = when (item.contentType) {
                                        ContentType.VIDEO -> "视频"
                                        ContentType.IMAGE_COLLECTION -> "图集"
                                        ContentType.AUDIO -> "音频"
                                        ContentType.LIVE -> "实况"
                                    },
                                    fontSize = 11.sp,
                                    color = c.ink3,
                                )
                            }
                        },
                    )
                }
                Spacer(Modifier.width(13.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = item.title.ifBlank { "无标题" },
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = c.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = buildString {
                            append("@${item.author.ifBlank { "未知作者" }} · ")
                            append(
                                when (item.contentType) {
                                    ContentType.VIDEO -> "视频"
                                    ContentType.IMAGE_COLLECTION -> "图集"
                                    ContentType.AUDIO -> "音频"
                                    ContentType.LIVE -> "实况"
                                },
                            )
                            if (item.downloadedFiles.isEmpty()) append(" · 仅记录")
                            append(" · ")
                            append(fmt.format(java.util.Date(item.downloadTime)))
                        },
                        fontSize = 11.5.sp,
                        color = c.ink3,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = "›",
                    fontSize = 18.sp,
                    color = c.ink3,
                )
            }
            if (i < items.lastIndex) {
                Box(Modifier.fillMaxWidth().height(1.dp).background(c.hair))
            }
        }
    }
}

/** 画质大小文案，如「12.3 MB」。 */
private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024 -> String.format("%.1f MB", bytes / 1048576.0)
    bytes >= 1024 -> String.format("%.0f KB", bytes / 1024.0)
    else -> "$bytes B"
}
