package com.knightlsy.douyin.ui.screen

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.knightlsy.douyin.data.ContentInfo
import com.knightlsy.douyin.data.DownloadHistoryItem
import com.knightlsy.douyin.data.HistoryFiles
import com.knightlsy.douyin.data.HistoryRepository
import com.knightlsy.douyin.data.ContentType
import com.knightlsy.douyin.ui.components.BgMonoLabel
import com.knightlsy.douyin.ui.components.BgSectionLabel
import com.knightlsy.douyin.ui.components.bgGlassSurface
import com.knightlsy.douyin.ui.screen.components.CollectionPreviewCard
import com.knightlsy.douyin.ui.screen.components.ImageSelectionSheet
import com.knightlsy.douyin.ui.screen.components.ImageViewerDialog
import com.knightlsy.douyin.ui.screen.components.LinkInputCard
import com.knightlsy.douyin.ui.screen.components.TaskCard
import com.knightlsy.douyin.ui.screen.components.VideoPlayerDialog
import com.knightlsy.douyin.ui.screen.components.VideoPreviewCard
import com.knightlsy.douyin.ui.components.pressFeedbackOnly
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.theme.BgMotion
import com.knightlsy.douyin.ui.theme.BgRadius
import com.knightlsy.douyin.ui.theme.BgSpace
import com.knightlsy.douyin.ui.theme.REDUCED_MOTION_MS
import com.knightlsy.douyin.ui.theme.rememberReducedMotion
// TODO(theme): 破坏性确认钮需要 danger 语义色，BgColors 还没这个 token，
//  先用 Color.kt 里现成的 StatRed 顶上，theme 侧补 token 后三页统一替换。
import com.knightlsy.douyin.ui.theme.LocalBgColors
import com.knightlsy.douyin.viewmodel.DownloadStats
import com.knightlsy.douyin.ui.MainError
import com.knightlsy.douyin.ui.MainErrorKind
import com.knightlsy.douyin.viewmodel.InterruptedTask
import com.knightlsy.douyin.viewmodel.MainViewModel
import com.knightlsy.douyin.data.DownloadStatus
import coil.compose.SubcomposeAsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 主页。
 *
 * 本轮（底部导航重构）的结构变化：
 *
 *  1. 顶栏去掉「历史」「设置」两个文字按钮 —— 一级入口收进 Tab 栏
 *     （Tab 栏由 AppNavigation 渲染，位置在内容动画之外，转场时保持静止），
 *     顶栏只留身份信息：6dp 圆点 +
 *     应用名 + 副标题，并改成玻璃悬浮条（16dp 圆角 + 白 4.2% 底 + 1dp 白 13% 边）。
 *  2. 信息顺序按「打开 App 是为了粘贴链接」重排：链接解析 → 预览 →
 *     空态/最近下载 → 任务 → 统计（弱化）。统计仍保留三个读数，只是
 *     从主角降为参考：位置移到任务之后，字号降一档、颜色统一 ink3。
 *  3. Tab 栏在顶栏下方、链接解析上方，是页面的一部分；底部不再需要让位。
 *
 * 其余交互修正都在子组件里，这里只负责编排。
 */
@Composable
fun MainScreen(
    viewModel: MainViewModel = viewModel(),
    /**
     * 保留参数位：Tab 栏现在由 AppNavigation 统一渲染（在内容动画外层，转场时静止），
     * 本屏不再需要它。留空实现是为了不让外层调用点编译失败，将来若要
     * 在页面内部放跳转入口可以直接复用。
     */
    onSelectTab: (String) -> Unit = {},
) {
    // 顶栏和 Tab 栏都移到 AppNavigation 了，本屏不再有玻璃，也就不需要采样源。

    val listState = rememberLazyListState()
    val c = LocalBgColors.current
    val context = LocalContext.current


    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val tasks by viewModel.downloadTasks.collectAsStateWithLifecycle()
    val stats by viewModel.stats.collectAsStateWithLifecycle()
    // 上次进程被杀时的未完成任务提示（一次性的，null = 不显示）
    val interruptedNotice by viewModel.interruptedNotice.collectAsStateWithLifecycle()
    val interruptedTasks by viewModel.interruptedTasks.collectAsStateWithLifecycle()

    // 播放中的视频地址（null = 没在播）
    var playingUrl by remember { mutableStateOf<String?>(null) }
    // 「清空已完成」确认弹窗：清掉的是已完成的任务条目（文件不删），
    // 但列表记录一旦清了用户就没法再看到「下过什么」，统一三页破坏性操作
    // 的防护行为（历史页/日志页都是确认弹窗），所以这里也补上确认。
    var showClearCompletedDialog by remember { mutableStateOf(false) }
    // 看图：图片列表 + 起始序号（null = 没在看）
    var viewer by remember { mutableStateOf<Pair<List<String>, Int>?>(null) }
    // 最近下载打开的本地文件：播放器/看图器的「下载」不能拿本地地址建任务，
    // 要走原链接重新解析（条目 44）
    var recentViewing by remember { mutableStateOf<DownloadHistoryItem?>(null) }

    /**
     * 正在选图的图集。null = 没在选。
     *
     * 浮层放在这一层而不是 CollectionPreviewCard 内部：那张卡是 LazyColumn 的
     * item，item 被回收（滚动、数据刷新）时内部的一切都会被销毁 ——
     * 全屏 Dialog 寄生在那里会跟着消失。
     */
    var pickingCollection by remember { mutableStateOf(false) }

    /**
     * 图集勾选的唯一状态归属：卡片勾选和选图浮层共用这一份。
     * null = 还没动过，默认全选；换一个作品（id/快照链接变化）自动重置。
     * 旧版卡片和浮层各存一份、浮层固定全选，卡片取消几张点「下载 N 张」
     * 进浮层又变回全部，可能误下。
     */
    var collectionSelection by remember(uiState.contentInfo?.id, uiState.parsedUrl) {
        mutableStateOf<Set<Int>?>(null)
    }

    // 空状态填充：无解析内容时，首次显示引导、有历史则显示最近下载。
    // recentLoaded 区分「还没读完」和「真的没有历史」——原来初始空列表
    // 会先闪一帧「开始使用」引导卡再换成最近下载。
    // 只走分页取 3 条（getPage），不再 getAll() 全量读完只取 3 条；
    // 有任务完成时重新取，刚下完的作品立刻出现在最近下载里（不再过期）。
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var recentHistory by remember { mutableStateOf<List<DownloadHistoryItem>>(emptyList()) }
    var recentLoaded by remember { mutableStateOf(false) }
    val completedCount = tasks.count { it.status == DownloadStatus.COMPLETED }
    LaunchedEffect(completedCount) {
        try {
            recentHistory = withContext(Dispatchers.IO) {
                HistoryRepository(context).getPage("", null, 3, 0).items
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            recentHistory = emptyList()
        }
        recentLoaded = true
    }

    // 下载入口与新任务的滚动定位：
    // 解析成功滚到预览区（图集卡再高，下载按钮也在眼前）；
    // 新任务置顶后滚到任务区，点完下载立刻看到它开始。
    val hasInterrupted = interruptedNotice != null
    val previewIndex = (if (hasInterrupted) 1 else 0) + 1
    val tasksHeaderIndex = (if (hasInterrupted) 1 else 0) + 2
    LaunchedEffect(uiState.contentInfo?.id, uiState.parsedUrl) {
        if (uiState.contentInfo != null) {
            try {
                listState.animateScrollToItem(previewIndex)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 列表还没量好时定位失败不影响功能，用户手动滚即可
            }
        }
    }
    var lastTaskCount by remember { mutableStateOf(0) }
    val firstTaskId = tasks.firstOrNull()?.id
    LaunchedEffect(firstTaskId) {
        val grew = tasks.size > lastTaskCount
        lastTaskCount = tasks.size
        if (grew && firstTaskId != null) {
            try {
                listState.animateScrollToItem(tasksHeaderIndex)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 同上：定位失败不影响下载本身
            }
        }
    }

    // 自动填链接改由 MainActivity.onResume() 触发 —— 不能只用 LaunchedEffect(Unit)：
    // 核心路径是「抖音里复制 → 切回本应用」，此时 App 只是从后台恢复，
    // composition 不重建，LaunchedEffect(Unit) 早就跑完了，剪贴板不会被重读。
    // （放在 Activity 里而不是这里，是因为 lifecycle-runtime-compose 只有 2.6.2，
    //   androidx.lifecycle.compose.LocalLifecycleOwner 要 2.8+ 才有。）

    // 第一次有下载任务时才申请通知权限（条目 18：不在冷启动弹）
    val hasActiveTask = tasks.any {
        it.status == DownloadStatus.PENDING || it.status == DownloadStatus.DOWNLOADING
    }
    LaunchedEffect(hasActiveTask) {
        if (hasActiveTask) {
            (context as? com.knightlsy.douyin.MainActivity)
                ?.requestNotificationPermissionIfNeeded()
        }
    }

    // 成功提示
    LaunchedEffect(uiState.successMessage) {
        uiState.successMessage?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            viewModel.clearSuccessMessage()
        }
    }
    // 错误只走常驻错误条，不再同时 Toast：同一错误弹两遍，
    // Toast 几秒消失、错误条还在，用户不知道该看哪个。
    // 常驻条带类型分发的重试和「复制诊断」，由用户主动关闭。

    // 根容器改用 Box：顶栏要从「内容源」里挪出来做玻璃，
    // 玻璃不能是源的子节点，否则采样的就是它自己（会糊成灰块）。
    Box(
        Modifier
            .fillMaxSize()
            // 不铺纸色：Theme 已经铺过底，这里再铺一层会把壁纸层整个盖住
            // （这就是「背景功能开了没效果」的根因 —— 跟壁纸读不到无关）
            // 液态玻璃的「可透内容」：两团无边界柔光。
            // 没有这层，上面的玻璃卡片就是一块灰膜 —— 玻璃能不能透，
            // 取决于背后有没有东西，而不取决于模糊。
            .drawBehind {
                val r1 = size.minDimension * 0.85f
                drawCircle(
                    brush = Brush.radialGradient(
                        listOf(c.accent.copy(alpha = 0.16f), Color.Transparent),
                        center = Offset(size.width * 0.18f, size.height * 0.08f),
                        radius = r1,
                    ),
                    radius = r1,
                    center = Offset(size.width * 0.18f, size.height * 0.08f),
                )
                val r2 = size.minDimension * 0.75f
                drawCircle(
                    brush = Brush.radialGradient(
                        listOf(c.accent.copy(alpha = 0.10f), Color.Transparent),
                        center = Offset(size.width * 0.92f, size.height * 0.72f),
                        radius = r2,
                    ),
                    radius = r2,
                    center = Offset(size.width * 0.92f, size.height * 0.72f),
                )
            }
    ) {

        /* ── 内容 ── */
        LazyColumn(
            Modifier.fillMaxSize(),
            state = listState,
            // 顶栏和 Tab 栏都在 AppNavigation 里，占的是布局空间，本屏内容
            // 从它们下面开始即可 —— 只留 12dp 呼吸空间。bottom 24dp 避手势条。
            contentPadding = PaddingValues(top = 12.dp, bottom = 24.dp),
        ) {

            // 上次中断提示条：进程被杀后重启、且残留记录非空时显示一次。
            // 放在页面最顶上 —— 这是一条「关于过去」的信息，不该排在任务流后面。
            interruptedNotice?.let { notice ->
                item {
                    InterruptedNoticeBanner(
                        message = notice,
                        tasks = interruptedTasks,
                        onReparse = { viewModel.reparseInterrupted(it) },
                        onDismiss = { viewModel.clearInterruptedNotice() },
                    )
                    Spacer(Modifier.height(12.dp))
                }
            }

            // 链接输入 —— 唯一主角，紧跟顶栏
            item {
                BgSectionLabel(
                    text = "链接解析",
                    modifier = Modifier.padding(horizontal = BgSpace.gutter),
                )
                Spacer(Modifier.height(10.dp))
                LinkInputCard(
                    url = uiState.inputUrl,
                    isLoading = uiState.isLoading,
                    onUrlChange = viewModel::onUrlChanged,
                    onPaste = viewModel::pasteFromClipboard,
                    onParse = viewModel::parseAndPreview,
                    onCancel = viewModel::cancelParse,
                )
                // 常驻错误条：失败是主流程高频分支（链接失效、断网），
                // 只靠 Toast 用户根本来不及看。
                uiState.error?.let { error ->
                    Spacer(Modifier.height(10.dp))
                    ErrorBanner(
                        error = error,
                        onRetry = viewModel::retryError,
                        onDismiss = viewModel::clearError,
                    )
                }
                // 剪贴板新链接候选：用户编辑中不自动覆盖，给「使用/忽略」自己决定
                uiState.clipboardCandidate?.let {
                    Spacer(Modifier.height(10.dp))
                    ClipboardCandidateBanner(
                        onUse = viewModel::applyClipboardCandidate,
                        onDismiss = viewModel::dismissClipboardCandidate,
                    )
                }
            }

            // 预览
            item {
                // 解析预览随 contentInfo 反复出现/消失，不是一次性 Toast：
                // §3 要求可重复触发的过渡可打断 —— spring 从当前值续接，中途反向不跳变。
                val reduced = rememberReducedMotion()
                AnimatedVisibility(
                    visible = uiState.contentInfo != null,
                    enter = if (reduced) {
                        // §14：系统「移除动画」时去掉位移，只留 ≤80ms 的透明度微过渡
                        fadeIn(tween(REDUCED_MOTION_MS))
                    } else {
                        // §4：点按触发、无动量 —— 临界阻尼不过冲（liquidSpring 默认档）
                        fadeIn(tween(BgMotion.ENTER_MS)) +
                            slideInVertically(BgMotion.liquidSpring()) { it / 8 }
                    },
                    exit = if (reduced) {
                        fadeOut(tween(REDUCED_MOTION_MS))
                    } else {
                        // §7 空间一致性：从下方滑入就从下方滑出，进出同一条路径
                        fadeOut(tween(BgMotion.EXIT_MS)) +
                            slideOutVertically(BgMotion.liquidSpring()) { it / 8 }
                    },
                ) {
                    Column {
                        Spacer(Modifier.height(20.dp))
                        // 重复下载提示（审查 26）
                        uiState.alreadyDownloadedFile?.let { downloaded ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = BgSpace.gutter)
                                    .clip(RoundedCornerShape(BgRadius.r2))
                                    .background(c.accent.copy(alpha = 0.10f))
                                    .border(1.dp, c.accent.copy(alpha = 0.35f), RoundedCornerShape(BgRadius.r2))
                                    .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "这个作品已下载过，重新下载会多一份文件",
                                    fontSize = 12.sp,
                                    color = c.ink2,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = {
                                    val uri = if (downloaded.startsWith("content://")) {
                                        android.net.Uri.parse(downloaded)
                                    } else null
                                    if (uri != null) {
                                        runCatching {
                                            context.startActivity(
                                                android.content.Intent.createChooser(
                                                    android.content.Intent(
                                                        android.content.Intent.ACTION_VIEW
                                                    ).apply {
                                                        setDataAndType(uri, "*/*")
                                                        addFlags(
                                                            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                                                        )
                                                    },
                                                    "打开已下载文件",
                                                )
                                            )
                                        }
                                    }
                                }) {
                                    Text("打开已下载", fontSize = 12.sp, color = c.accent)
                                }
                            }
                            Spacer(Modifier.height(12.dp))
                        }
                        when (val info = uiState.contentInfo) {
                            is ContentInfo.Video -> VideoPreviewCard(
                                video = info,
                                onPlay = {
                                    // 预览降档（条目 45）：候选列表高→低（1080/720/540），
                                    // 预览用 720p 省流量；下载仍按候选列表从最高档试，
                                    // 不受预览档位影响。videoUrl 为空时退回候选。
                                    val url = info.candidateUrls.getOrNull(1)
                                        ?: info.videoUrl.ifBlank {
                                            info.candidateUrls.firstOrNull().orEmpty()
                                        }
                                    if (url.isNotBlank()) {
                                        playingUrl = url
                                    } else {
                                        // 原来这里静默返回，用户点「播放」毫无反应，
                                        // 以为按钮坏了。明确告知还能直接下载。
                                        Toast.makeText(
                                            context,
                                            "暂无可用播放地址，可直接下载后观看",
                                            Toast.LENGTH_SHORT
                                        ).show()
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
                            )

                            is ContentInfo.ImageCollection -> CollectionPreviewCard(
                                collection = info,
                                selected = collectionSelection
                                    ?: info.imageUrls.indices.toSet(),
                                onSelectedChange = { collectionSelection = it },
                                onImageClick = { idx -> viewer = info.imageUrls to idx },
                                onRequestPick = { pickingCollection = true },
                            )

                            else -> Unit
                        }
                    }
                }
            }

            // 空状态填充：首次引导 / 最近下载
            if (uiState.contentInfo == null && tasks.isEmpty() && recentLoaded) {
                item {
                    Spacer(Modifier.height(20.dp))
                    if (recentHistory.isEmpty()) {
                        OnboardingGuideCard()
                    } else {
                        RecentParsesCard(
                            items = recentHistory,
                            onOpen = { item ->
                                // 点击打开本地文件（条目 44）；文件不在了明确提示，
                                // 长按才是重新解析。
                                scope.launch {
                                    val existing = withContext(Dispatchers.IO) {
                                        item.downloadedFiles.mapNotNull { entry ->
                                            HistoryFiles.resolve(context, entry)
                                        }
                                    }
                                    when {
                                        existing.isEmpty() -> Toast.makeText(
                                            context,
                                            "本地文件已不存在，长按可重新解析下载",
                                            Toast.LENGTH_SHORT,
                                        ).show()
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
                                                    java.io.File(file)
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
                }
            }

            // 任务列表
            if (tasks.isNotEmpty()) {
                item {
                    Spacer(Modifier.height(26.dp))
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = BgSpace.gutter, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BgSectionLabel(
                            text = "下载任务",
                            modifier = Modifier.weight(1f),
                            accent = "· ${tasks.size}",
                        )
                        if (tasks.any { it.status == DownloadStatus.COMPLETED }) {
                            // 触控目标：原来裸 clickable 热区只有约 14dp（全 App 最小）。
                            // heightIn(min = 44.dp) 把热区补到标准 44dp；文字本身不加
                            // 粗不变色，视觉上只是行内多了上下留白，不是按钮变大。
                            // Box 居中（布局审查 L20）：原来 heightIn 直接加 Text 上，
                            // 文字顶对齐与同行标签错位、热区大半在文字下方
                            Box(
                                Modifier
                                    .heightIn(min = 44.dp)
                                    .clip(RoundedCornerShape(BgRadius.r1))
                                    .pressable(onClick = { showClearCompletedDialog = true })
                                    .padding(horizontal = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                BgMonoLabel(text = "清空已完成", color = c.ink3, maxLines = 1)
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }

                items(tasks, key = { it.id }) { task ->
                    Column(
                        Modifier
                            .padding(horizontal = BgSpace.gutter, vertical = 4.dp)
                            // §15 列表增删：任务完成 / 移除时相邻卡片平滑让位，新增时淡入。
                            // 用 spring 而不是固定 tween —— 连续下载时列表会一直变，
                            // 动画必须能从当前值续接。
                            .animateItem(placementSpec = BgMotion.liquidSpring())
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

            // 统计（弱化）：从页面最上方移到任务之后，三个读数保留，
            // 但字号降一档、颜色统一 ink3 —— 读数仍在，只是不再是开场白。
            item {
                Spacer(Modifier.height(30.dp))
                // 分隔线改为两端渐隐的 fade（报告 report_B P1#7 同款）：
                // 全宽 1dp 实线是「一刀切」的硬边，在玻璃 + 柔光背景上尤其突兀；
                // 两端透明让线自然融进背景，只承担分组提示，不抢视线。
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = BgSpace.gutter)
                        .height(1.dp)
                        .background(
                            Brush.horizontalGradient(
                                listOf(Color.Transparent, c.hair, Color.Transparent)
                            )
                        )
                )
                Spacer(Modifier.height(16.dp))
                SubduedStats(stats)
            }

        }
    }

    /* ── 播放器 ── */
    playingUrl?.let { url ->
        VideoPlayerDialog(
            videoUrl = url,
            onDownload = { downloadUrl ->
                val recent = recentViewing
                if (recent != null) {
                    // 本地文件：按原链接重新解析下载，不能拿本地地址建任务
                    playingUrl = null
                    recentViewing = null
                    if (recent.originalUrl.isNotBlank()) {
                        viewModel.downloadFromUrl(recent.originalUrl)
                    } else {
                        Toast.makeText(
                            context,
                            "这条记录没有原链接，无法重新下载",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                } else {
                    // 用正在播放的那个地址直接建任务。
                    // 注意不能调 downloadFromUrl() —— 那个是历史页「重新解析」用的，
                    // 它会把 inputUrl 覆盖成视频直链再重新解析，而直链不是分享链接，
                    // 解析必然失败，用户看到的就是「输入框被换成了一个下不了的链接」。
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
            onDismiss = {
                viewer = null
                recentViewing = null
            },
            onDownloadCurrent = { url ->
                val recent = recentViewing
                viewer = null
                recentViewing = null
                if (recent != null) {
                    if (recent.originalUrl.isNotBlank()) {
                        viewModel.downloadFromUrl(recent.originalUrl)
                    } else {
                        Toast.makeText(
                            context,
                            "这条记录没有原链接，无法重新下载",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                } else {
                    viewModel.startDownloadSelected(listOf(url))
                }
            },
        )
    }

    // 图集选图浮层。和上面的看图 Dialog 一样放在函数末尾 ——
    // 只有在这一层，列表滚动和数据刷新才不会把它连带销毁。
    val pickingTarget = uiState.contentInfo as? ContentInfo.ImageCollection
    if (pickingCollection && pickingTarget != null) {
        ImageSelectionSheet(
            collection = pickingTarget,
            // 卡片当前勾选原样传入（空选就是空选，不重置成全选）
            initialSelection = collectionSelection
                ?: pickingTarget.imageUrls.indices.toSet(),
            onDismiss = { pickingCollection = false },
            onConfirm = { urls ->
                pickingCollection = false
                viewModel.startDownloadSelected(urls)
            },
            // 浮层里增减实时回写卡片状态，关掉浮层两边一致
            onSelectionChange = { collectionSelection = it },
        )
    }

    /* ── 多链接确认（审查 22）── */
    uiState.multiLinkPrompt?.let { urls ->
        AlertDialog(
            onDismissRequest = { viewModel.dismissMultiLinkPrompt() },
            containerColor = c.paper,
            shape = RoundedCornerShape(BgRadius.r2),
            title = {
                Text("检测到 ${urls.size} 条链接", style = MaterialTheme.typography.headlineSmall, color = c.ink)
            },
            text = {
                Text(
                    "要全部解析并加入下载队列吗？解析失败的会单独标记，不影响其余。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.ink2,
                )
            },
            confirmButton = {
                TextButton(onClick = { viewModel.confirmBatchDownload() }) {
                    Text("全部下载", color = c.accent)
                }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { viewModel.parseFirstLinkOnly() }) {
                        Text("只解析第一条", color = c.ink2)
                    }
                    TextButton(onClick = { viewModel.dismissMultiLinkPrompt() }) {
                        Text("取消", color = c.ink3)
                    }
                }
            },
        )
    }

    /* ── 清空已完成确认 ──
       三页破坏性操作统一走同款确认弹窗（历史页/日志页同款式）：
       containerColor paper + r2 圆角，确认钮用危险色而不是主行动橙 ——
       橙色只留给「解析/下载」这类前进动作，删除类确认必须一眼可辨。 */
    if (showClearCompletedDialog) {
        AlertDialog(
            onDismissRequest = { showClearCompletedDialog = false },
            containerColor = c.paper,
            shape = RoundedCornerShape(BgRadius.r2),
            title = {
                Text("清空已完成任务", style = MaterialTheme.typography.headlineSmall, color = c.ink)
            },
            text = {
                Text(
                    "已完成的任务会从列表移除，之前下载的文件不受影响。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.ink2,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.clearCompletedTasks()
                    showClearCompletedDialog = false
                }) {
                    Text("清空", color = c.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearCompletedDialog = false }) {
                    Text("取消", color = c.ink3)
                }
            },
        )
    }

}

/**
 * 弱化版三格统计条。
 *
 * 与 StatsBar.kt 的区别：那个组件按「仪表盘读数」设计（displayMedium 大数字、
 * 成功绿/失败橙双编码），是旧首页的开场白。统计移到任务之后降为参考信息后，
 * 这里改用小一号的等宽数字 + 统一 ink3，避免在页面末尾又抢回注意力。
 * StatsBar.kt 组件本身不动，留给其他调用方。
 */
@Composable
private fun SubduedStats(stats: DownloadStats, modifier: Modifier = Modifier) {
    val c = LocalBgColors.current
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = BgSpace.gutter)
    ) {
        // 累计统计落盘（条目 44），重启不清零，标签写「累计任务」
        SubduedStatCell("累计任务", stats.totalDownloads.toString(), Modifier.weight(1f))
        SubduedStatCell("成功", stats.successDownloads.toString(), Modifier.weight(1f))
        SubduedStatCell("失败", stats.failedDownloads.toString(), Modifier.weight(1f))
    }
}

@Composable
private fun SubduedStatCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    val c = LocalBgColors.current
    Column(modifier) {
        Text(
            // 不做 uppercase：标签是中文，uppercase 对中文无效；
            // 一旦有人把标签写成英文，全大写反而更难读（审查 B 条目 10）。
            text = label,
            fontFamily = FontFamily.Monospace,
            // 8sp 低于无障碍可读下限（报告 C 条目 20：元信息 ≥11sp）。
            // TODO(theme): 等宽元信息字号 token 就位后替换这个字面量。
            fontSize = 11.sp,
            letterSpacing = 1.2.sp,
            color = c.ink3,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = value,
            fontFamily = FontFamily.Monospace,
            fontSize = 15.sp,
            color = c.ink3,
        )
    }
}

/**
 * 首次使用引导卡：无解析历史时填在输入框下方。
 * 三步说明让用户知道核心用法是「抖音复制 → 切回本 App 自动识别」。
 */
@Composable
private fun OnboardingGuideCard() {
    val c = LocalBgColors.current
    Column {
        BgSectionLabel(
            "开始使用",
            modifier = Modifier.padding(horizontal = BgSpace.gutter),
        )
        Spacer(Modifier.height(10.dp))
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = BgSpace.gutter)
                .bgGlassSurface(BgRadius.r2)
                .padding(horizontal = 16.dp, vertical = 16.dp)
        ) {
            GuideStep("01", "复制抖音分享链接", "在抖音里点分享 → 复制链接")
            Spacer(Modifier.height(12.dp))
            GuideStep("02", "切回本 App", "新链接会自动填入，点解析即可")
            Spacer(Modifier.height(12.dp))
            GuideStep("03", "点「解析」下载", "视频、图集、实况图都能保存")
        }
    }
}

@Composable
private fun GuideStep(index: String, title: String, desc: String) {
    val c = LocalBgColors.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = index,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            color = c.accent,
            letterSpacing = 0.5.sp,
        )
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                fontFamily = FontFamily.SansSerif,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = c.ink,
            )
            Text(
                text = desc,
                fontFamily = FontFamily.SansSerif,
                fontSize = 11.sp,
                color = c.ink3,
                lineHeight = 16.sp,
            )
        }
    }
}

/**
 * 最近下载卡（条目 44：原名「最近下载」名不副实，实为最近下载）。
 * 点击打开本地文件，长按重新解析。没有本地文件的记录标「仅记录」，
 * 点击给明确提示。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RecentParsesCard(
    items: List<DownloadHistoryItem>,
    onOpen: (DownloadHistoryItem) -> Unit,
    onReparse: (DownloadHistoryItem) -> Unit,
) {
    val c = LocalBgColors.current
    val context = LocalContext.current
    val fmt = remember { java.text.SimpleDateFormat("MM-dd", java.util.Locale.getDefault()) }
    Column {
        BgSectionLabel(
            "最近下载",
            accent = "RECENT · 点击打开 · 长按重新解析",
            modifier = Modifier.padding(horizontal = BgSpace.gutter),
        )
        Spacer(Modifier.height(10.dp))
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = BgSpace.gutter)
                .bgGlassSurface(BgRadius.r2)
        ) {
            items.forEachIndexed { i, item ->
                val hasUrl = item.originalUrl.isNotBlank()
                val rowInteraction = remember(item.id) { MutableInteractionSource() }
                Row(
                    Modifier
                        .fillMaxWidth()
                        // 点击打开本地文件、长按重新解析（条目 44）
                        .combinedClickable(
                            interactionSource = rowInteraction,
                            indication = null,
                            onClick = { onOpen(item) },
                            onLongClick = {
                                if (hasUrl) onReparse(item)
                                else Toast.makeText(
                                    context,
                                    "这条记录没有原链接，无法重新解析",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            },
                        )
                        .pressFeedbackOnly(rowInteraction, pressedScale = 0.985f)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // 行内封面（原来只有文字，认不出是哪条）；失败回退类型字
                    Box(
                        Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(BgRadius.r1))
                            .background(c.raise)
                    ) {
                        SubcomposeAsyncImage(
                            model = item.coverUrl,
                            contentDescription = null,
                            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                            error = {
                                Box(
                                    Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = when (item.contentType) {
                                            ContentType.VIDEO -> "视频"
                                            ContentType.IMAGE_COLLECTION -> "图集"
                                            ContentType.AUDIO -> "音频"
                                            ContentType.LIVE -> "实况"
                                        },
                                        fontSize = 10.5.sp,
                                        color = c.ink3,
                                    )
                                }
                            },
                        )
                    }
                    Spacer(Modifier.width(11.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = item.title.ifBlank { "无标题" },
                            fontFamily = FontFamily.SansSerif,
                            fontSize = 13.sp,
                            color = c.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = buildString {
                                append("@${item.author.ifBlank { "未知作者" }} · ")
                                append(
                                    when (item.contentType) {
                                        ContentType.VIDEO -> "视频"
                                        ContentType.IMAGE_COLLECTION -> "图集"
                                        ContentType.AUDIO -> "音频"
                                        ContentType.LIVE -> "实况"
                                    }
                                )
                                if (item.downloadedFiles.isEmpty()) append(" · 仅记录")
                            },
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.5.sp,
                            letterSpacing = 0.5.sp,
                            color = c.ink3,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = fmt.format(java.util.Date(item.downloadTime)),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.5.sp,
                        color = c.ink3,
                    )
                    if (hasUrl) {
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = "›",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp,
                            color = c.ink3,
                        )
                    }
                }
                if (i < items.lastIndex) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp)
                            .height(1.dp)
                            .background(c.hair)
                    )
                }
            }
        }
    }
}

/**
 * 上次中断提示条：进程被杀导致有下载未完成时，重启后显示一次。
 *
 * 与错误条分开配色（raise 底 + hair 边 + accent 按钮）：语义是「知会 + 恢复」，
 * 不是出错。有原链接的条目逐条给「重新解析」恢复入口，
 * 不再只有「知道了」把人晾在原地。
 */
@Composable
private fun InterruptedNoticeBanner(
    message: String,
    tasks: List<InterruptedTask>,
    onReparse: (InterruptedTask) -> Unit,
    onDismiss: () -> Unit,
) {
    val c = LocalBgColors.current
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = BgSpace.gutter)
            .clip(RoundedCornerShape(BgRadius.r2))
            .background(c.raise)
            .border(1.dp, c.hair, RoundedCornerShape(BgRadius.r2))
            .padding(start = 14.dp, end = 6.dp, top = 11.dp, bottom = 11.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = message,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = c.ink2,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onDismiss) {
                Text("知道了", fontSize = 12.sp, color = c.ink3)
            }
        }
        tasks.filter { it.originalUrl.isNotBlank() }.forEach { task ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = task.title.ifBlank { "无标题" },
                    fontSize = 12.sp,
                    color = c.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { onReparse(task) }) {
                    Text("重新解析", fontSize = 12.sp, color = c.accent)
                }
            }
        }
    }
}

/**
 * 剪贴板新链接候选条：用户正在编辑输入框时自动识别不覆盖，
 * 把新链接挂在这里由用户决定「使用」还是「忽略」。
 */
@Composable
private fun ClipboardCandidateBanner(
    onUse: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = LocalBgColors.current
    Row(
        Modifier
            .fillMaxWidth()
            // 与输入卡同 gutter（布局审查 L14）：原来贴屏边、圆角被屏边切
            .padding(horizontal = BgSpace.gutter)
            .clip(RoundedCornerShape(BgRadius.r2))
            .background(c.accent.copy(alpha = 0.10f))
            .border(1.dp, c.accent.copy(alpha = 0.35f), RoundedCornerShape(BgRadius.r2))
            .padding(start = 14.dp, end = 6.dp, top = 11.dp, bottom = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "剪贴板里有新链接",
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = c.ink2,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onUse) {
            Text("使用", fontSize = 12.sp, color = c.accent)
        }
        TextButton(onClick = onDismiss) {
            Text("忽略", fontSize = 12.sp, color = c.ink3)
        }
    }
}

/**
 * 常驻错误条：失败留在输入框下方，直到用户主动关闭或重试成功。
 * 与中断提示条分开配色（danger 淡底 + danger 边），一眼分清「出错」和「知会」。
 *
 * 「重试」按错误类型分发（见 MainViewModel.retryError），文案也随类型变：
 * 解析类「重试」、粘贴没链接「重新粘贴」、分享没链接/没权限/链接无效不给重试。
 * 有诊断原文时给「复制诊断」——原来注释承诺了这个按钮但全仓不存在，
 * 诊断段被截掉用户永远拿不到。
 */
@Composable
private fun ErrorBanner(
    error: MainError,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = LocalBgColors.current
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val retryLabel = when (error.kind) {
        MainErrorKind.PARSE_FAILED, MainErrorKind.NO_NETWORK -> "重试"
        MainErrorKind.PASTE_NO_LINK -> "重新粘贴"
        MainErrorKind.INVALID_LINK,
        MainErrorKind.SHARE_NO_LINK,
        MainErrorKind.PERMISSION -> null
    }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = BgSpace.gutter)
            .clip(RoundedCornerShape(BgRadius.r2))
            .background(c.danger.copy(alpha = 0.08f))
            .border(1.dp, c.danger.copy(alpha = 0.35f), RoundedCornerShape(BgRadius.r2))
            .padding(start = 14.dp, end = 6.dp, top = 11.dp, bottom = 11.dp),
    ) {
        Text(
            text = error.message,
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = c.ink2,
        )
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!error.diagnostic.isNullOrBlank()) {
                TextButton(onClick = {
                    clipboard.setText(
                        AnnotatedString("${error.message}\n\n${error.diagnostic}")
                    )
                    Toast.makeText(context, "诊断信息已复制", Toast.LENGTH_SHORT).show()
                }) {
                    Text("复制诊断", fontSize = 12.sp, color = c.ink3)
                }
            }
            // 解析失败自救（审查 30）：在浏览器打开原链接确认作品还在
            if (error.kind == MainErrorKind.PARSE_FAILED && !error.retryUrl.isNullOrBlank()) {
                TextButton(onClick = {
                    runCatching {
                        context.startActivity(
                            android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse(error.retryUrl),
                            )
                        )
                    }.onFailure {
                        Toast.makeText(context, "没有可用的浏览器", Toast.LENGTH_SHORT).show()
                    }
                }) {
                    Text("浏览器打开", fontSize = 12.sp, color = c.ink3)
                }
            }
            if (retryLabel != null) {
                TextButton(onClick = onRetry) {
                    Text(retryLabel, fontSize = 12.sp, color = c.accent)
                }
            }
            TextButton(onClick = onDismiss) {
                Text("关闭", fontSize = 12.sp, color = c.ink3)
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
