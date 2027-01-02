package com.knightlsy.douyin.viewmodel

import android.Manifest
import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.knightlsy.douyin.data.AppDatabase
import com.knightlsy.douyin.data.CloudSyncRepository
import com.knightlsy.douyin.data.ContentInfo
import com.knightlsy.douyin.data.ContentType
import com.knightlsy.douyin.data.DownloadHistoryItem
import com.knightlsy.douyin.data.DownloadKeepAliveService
import com.knightlsy.douyin.data.DownloadNotificationHelper
import com.knightlsy.douyin.data.DownloadStatus
import com.knightlsy.douyin.data.DownloadKind
import com.knightlsy.douyin.data.classifyDownloadFailure
import com.knightlsy.douyin.data.DownloadActionReceiver
import com.knightlsy.douyin.data.DownloadTask
import com.knightlsy.douyin.data.HistoryFiles
import com.knightlsy.douyin.data.HistoryRepository
import com.knightlsy.douyin.data.effectiveKind
import com.knightlsy.douyin.data.ParseDiag
import com.knightlsy.douyin.data.ParseFailureReporter
import com.knightlsy.douyin.data.LogStore
import com.knightlsy.douyin.data.ModuleReporter
import com.knightlsy.douyin.data.PendingTaskEntity
import com.knightlsy.douyin.data.ThemeMode
import com.knightlsy.douyin.data.ThemePreferences
import com.knightlsy.douyin.data.DownloadSettings
import com.knightlsy.douyin.data.ForceUpdateGuard
import com.knightlsy.douyin.data.MobilePolicy
import com.knightlsy.douyin.data.SaveQuality
import com.knightlsy.douyin.data.VideoQuality
import com.knightlsy.douyin.data.VideoRepository
// 纯函数已搬到 ui 包的顶层文件（UrlExtractor.kt / ErrorMessages.kt）：
// 不再以 private 方法形式困在 God ViewModel 里，单测可以零依赖地直接覆盖它们。
import com.knightlsy.douyin.ui.MainError
import com.knightlsy.douyin.ui.MainErrorKind
import com.knightlsy.douyin.ui.extractUrl
import com.knightlsy.douyin.ui.extractUrls
import com.knightlsy.douyin.ui.humanizeParseError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import com.knightlsy.douyin.data.DailyUpdateGate
import com.knightlsy.douyin.data.UpdateChecker
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import com.knightlsy.douyin.BuildConfig

class MainViewModel @JvmOverloads constructor(
    application: Application,
    private val repository: VideoRepository = VideoRepository(),
    private val historyRepository: HistoryRepository = HistoryRepository(application),
    private val themePreferences: ThemePreferences = ThemePreferences(application),
    private val notificationHelper: DownloadNotificationHelper = DownloadNotificationHelper(application),
    // 上报已改走 ModuleReporter outbox（见 reportParseSuccess），
    // 此注入保留作构造兼容，不再直连发送。
    @Suppress("unused")
    private val cloudSyncRepository: CloudSyncRepository = CloudSyncRepository(application),
) : AndroidViewModel(application) {
    private val activeJobs = ConcurrentHashMap<String, Job>()

    /** 下载类设置（命名/相册/并发/移动网络/自动解析等，审查条目 21/24）。 */
    private val downloadSettings = DownloadSettings(application)

    /*
     * 并发门：上限来自设置（三档 2/5/8，默认 5 = 原信号量写死值），
     * 每次取槽时现读，改设置对排队中的任务立即生效——固定 Semaphore 做不到。
     * 计数增减在锁内，等待用 delay 轮询（可取消，取消时还没占槽）。
     */
    private val activeDownloadCount = AtomicInteger(0)
    private val downloadGateLock = Any()

    private suspend fun acquireDownloadSlot() {
        while (true) {
            synchronized(downloadGateLock) {
                if (activeDownloadCount.get() < downloadSettings.concurrency()) {
                    activeDownloadCount.incrementAndGet()
                    return
                }
            }
            delay(200)
        }
    }

    private fun releaseDownloadSlot() {
        synchronized(downloadGateLock) {
            if (activeDownloadCount.get() > 0) activeDownloadCount.decrementAndGet()
        }
    }

    /**
     * 进行中下载任务的 Room 记录。
     *
     * 任务开始时插入、正常收尾（完成/失败/取消/移除）时删除；
     * 进程被杀时来不及删的残留，就是下次启动时的「上次有 N 个下载未完成」。
     */
    private val pendingTaskDao = AppDatabase.getDatabase(application).pendingTaskDao()

    /** taskId → 本轮 pending 的 statusName（PENDING:<token>），暂停落盘用。 */
    private val pendingStatusByTask = ConcurrentHashMap<String, String>()

    /**
     * 已暂停的任务：暂停靠取消 job 实现，job 收尾默认删 pending 记录；
     * 在此登记后收尾跳过删除并把记录改成 PAUSED，进程被杀后重启
     * 仍能提示恢复（否则暂停任务静默消失）。继续/取消/删除时清除。
     */
    private val pausedTaskIds = ConcurrentHashMap<String, Boolean>()

    /** 选子集下载的任务：写历史时与旧文件清单合并，不覆盖整条。 */
    private val mergeHistoryTaskIds = ConcurrentHashMap<String, Boolean>()

    /**
     * 分享进来切回首页的请求计数。导航状态在 AppNavigation（ui 层），
     * 这里只发信号：导航层 collect 到计数变化时把 currentScreen
     * 切到 "main"，否则用户停在历史/设置页分享进来，解析在首页
     * 跑、当前页毫无变化，像没反应。
     */
    private val _homeRequest = MutableStateFlow(0)
    val homeRequest: StateFlow<Int> = _homeRequest.asStateFlow()

    /**
     * 启动时发现上次有未完成下载的提示。null = 无提示；
     * 由 MainScreen 显示，「知道了」只收起提示不删记录（见
     * [clearInterruptedNotice]），明确放弃走 [discardInterruptedTasks]。
     */
    private val _interruptedNotice = MutableStateFlow<String?>(null)
    val interruptedNotice: StateFlow<String?> = _interruptedNotice.asStateFlow()

    /**
     * 中断任务的恢复清单（标题 + 原链接）。光提示「已清除记录」没有出口，
     * 用户只能凭记忆去抖音里重新找；有原链接的条目给「重新解析」入口。
     */
    private val _interruptedTasks = MutableStateFlow<List<InterruptedTask>>(emptyList())
    val interruptedTasks: StateFlow<List<InterruptedTask>> = _interruptedTasks.asStateFlow()

    fun clearInterruptedNotice() {
        // 「知道了」只收起本次提示，不销毁待恢复记录：用户可能只是
        // 先关掉横幅忙别的，记录删了就再也找不回原链接。下次冷启动
        // 还会提示；明确不要了走 discardInterruptedTasks。
        _interruptedNotice.value = null
    }

    /** 明确放弃全部中断任务：清提示并删待恢复记录，不再提示。 */
    fun discardInterruptedTasks() {
        val ids = _interruptedTasks.value.map { it.id }.filter { it.isNotBlank() }
        _interruptedNotice.value = null
        _interruptedTasks.value = emptyList()
        if (ids.isNotEmpty()) {
            viewModelScope.launch(Dispatchers.IO) {
                ids.forEach { runCatching { pendingTaskDao.deleteById(it) } }
            }
        }
    }

    /** 重新解析一条中断任务；解析后从清单移除，清单空了提示条一并收起。 */
    fun reparseInterrupted(task: InterruptedTask) {
        _interruptedTasks.value = _interruptedTasks.value - task
        if (_interruptedTasks.value.isEmpty()) _interruptedNotice.value = null
        if (task.id.isNotBlank()) {
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { pendingTaskDao.deleteById(task.id) }
            }
        }
        downloadFromUrl(task.originalUrl)
    }

    init {
        // 启动恢复：残留的 pending 记录 = 上次进程死亡时未完成的下载
        // （含主动暂停后被杀的 PAUSED 记录）。协程早已不存在，不能也
        // 不该恢复成「下载中」—— 只提示用户重新解析。
        // 通知栏「取消下载」/「重试」Action 回到这里（审查 27）；
        // retryDownload 自带状态守卫，非失败态任务点重试会被忽略。
        DownloadActionReceiver.cancelHandler = { taskId -> cancelDownload(taskId) }
        DownloadActionReceiver.retryHandler = { taskId -> retryDownload(taskId) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val leftover = pendingTaskDao.getAll()
                if (leftover.isNotEmpty()) {
                    // 不清表：「知道了」只收起提示，重新解析/明确放弃才删
                    // 对应记录。没处理就再被杀，下次启动还会提示。
                    _interruptedTasks.value = leftover.map {
                        InterruptedTask(
                            id = it.id, title = it.title,
                            originalUrl = it.originalUrl,
                            wasPaused = it.statusName.startsWith("PAUSED"),
                        )
                    }
                    val pausedCount = leftover.count {
                        it.statusName.startsWith("PAUSED")
                    }
                    _interruptedNotice.value =
                        "上次有 ${leftover.size} 个下载未完成" +
                            if (pausedCount > 0) "（含 $pausedCount 个已暂停）" else ""
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("MainVM", "Restore pending tasks failed: ${e.message}")
            }
        }
        checkUpdateOnStartup()
    }

    /**
     * 启动自动检查更新：每次冷启动查一次，解析时不查。
     *
     * 后台静默跑：查不到 / 超时 / 已是最新都不打扰用户；
     * 明确有新版本就 publish 给 ForceUpdateFlow 全屏强制提示，
     * 不受历史稍后/跳过记录影响（不可跳过）。
     */
    private fun checkUpdateOnStartup() {
        viewModelScope.launch {
            try {
                val app = getApplication<Application>()
                // 确认已升级后清掉旧的失败/延后/跳过记录（历史记录不再生效）
                ForceUpdateGuard.reconcileInstalledVersion(app, BuildConfig.VERSION_NAME)
                if (!DailyUpdateGate.tryAcquire()) return@launch
                try {
                    LogStore.i("update", "启动更新检查开始")
                    val check = runCatching {
                        withTimeoutOrNull(UPDATE_CHECK_TIMEOUT_MS) {
                            UpdateChecker(app).checkForUpdate(BuildConfig.VERSION_NAME)
                        }
                    }.getOrNull()
                    when {
                        check != null && check.hasUpdate -> {
                            LogStore.i("update", "发现新版本 ${check.version}")
                            DailyUpdateGate.publish(check)
                        }
                        else ->
                            LogStore.i("update", if (check == null) "更新检查没拿到结果" else "已是最新版本")
                    }
                } finally {
                    DailyUpdateGate.release()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                LogStore.w("update", "更新检查异常：${error.message}")
            }
        }
    }

    /** 解析任务的句柄。没有它就无法中断正在跑的解析 —— 网络卡住时用户只能杀 App。 */
    private var parseJob: Job? = null

    /**
     * 解析代次。连点两次解析时，旧 job 被 cancel 后它的 catch/结果仍可能
     * 后到：旧的 CancellationException 把新任务刚置的 isLoading=true 打回
     * false（界面闪退加载态），旧的成功结果覆盖新结果。
     * 每次 parseAndPreview/cancelParse 递增代次，旧代次一律不许写 UI 状态。
     */
    @Volatile private var parseGeneration = 0

    /** 批量解析任务句柄 + 代次：解析卡「取消」要能真取消批量，
     *  旧批量收尾不许把新解析的 isLoading 打回去（同 parseGeneration）。 */
    private var batchJob: Job? = null
    @Volatile private var batchGeneration = 0

    /** 被用户取消的那批代次：收尾时仍许它保留失败/未跑链接（只写清单，不碰加载态）。 */
    @Volatile private var batchRetainGeneration = -1

    private companion object {
        /** 解析超时：超过这个时间基本可判定网络或链接有问题，不该让用户干等。 */
        const val PARSE_TIMEOUT_MS = 25_000L

        /** 启动更新检查最多等这么久。超时就当没查到，不打扰用户。 */
        private const val UPDATE_CHECK_TIMEOUT_MS = 8_000L
    }

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    /**
     * 输入框内容的来源追踪（自动识别防误覆盖）：
     * - [autoFilledInput]：最近一次由自动识别填入、且用户还没动过的内容；
     *   剪贴板出现新链接时可以放心替换它。
     * - [userEditedInput]：用户手动编辑过当前内容 —— 自动识别不许覆盖，
     *   改为把新链接挂到 [MainUiState.clipboardCandidate] 让用户自己决定。
     * - [dismissedClipboardUrl]：用户点过「忽略」的那条剪贴板链接，不再反复提示。
     * - [consumedUrl]：刚下载完被清空的那条链接，剪贴板里还是它时不要回填，
     *   否则下载完切个后台回来，旧链接又自己长回输入框。
     */
    private var autoFilledInput: String? = null
    private var userEditedInput: Boolean = false
    private var dismissedClipboardUrl: String? = null
    private var consumedUrl: String? = null

    private val _downloadTasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val downloadTasks: StateFlow<List<DownloadTask>> = _downloadTasks.asStateFlow()

    // 累计统计落盘（条目 44）：重启不清零，标签相应改「累计任务」
    private val _stats = MutableStateFlow(
        downloadSettings.cumulativeStats().let {
            DownloadStats(it.total, it.success, it.failed)
        }
    )

    /** 统计变更统一入口：更新内存的同时落盘。 */
    private fun updateStats(transform: (DownloadStats) -> DownloadStats) {
        _stats.update(transform)
        val current = _stats.value
        downloadSettings.saveCumulativeStats(
            com.knightlsy.douyin.data.CumulativeStats(
                current.totalDownloads, current.successDownloads, current.failedDownloads,
            )
        )
        refreshTodayCount()
    }
    val stats: StateFlow<DownloadStats> = _stats.asStateFlow()

    /* ── 保存画质（首页统计条 / 设置页共用同一选择）──
     * 持久化在 DownloadSettings.save_quality（独立键，不碰模块的
     * video_quality 播放画质）。解析时 ContentMapper 经
     * DownloadSettings.currentSaveQuality 读到它生成候选；
     * 这里再持一份 StateFlow 给 UI 显示与切换。 */
    private val _saveQuality = MutableStateFlow(downloadSettings.saveQuality())
    val saveQuality: StateFlow<SaveQuality> = _saveQuality.asStateFlow()

    /** 设置页改过保存画质后回首页刷新显示（两处共用同一键）。 */
    fun refreshSaveQuality() {
        _saveQuality.value = downloadSettings.saveQuality()
    }

    fun setSaveQuality(quality: SaveQuality) {
        if (_saveQuality.value == quality) return
        downloadSettings.setSaveQuality(quality)
        _saveQuality.value = quality
        // 已解析的预览立刻按新档位重算候选，用户改完点下载就是新档位，
        // 不必重新解析。基底取现有首候选再 rewrite ratio：
        // 钉档之间互切精确；切回「跟随抖音」时原 ratio 已在解析时被
        // 钉档覆盖，只能保留当前 ratio 到下次解析（见报告降级项）。
        val info = _uiState.value.contentInfo as? ContentInfo.Video ?: return
        val base = info.candidateUrls.firstOrNull() ?: info.videoUrl
        if (base.isBlank()) return
        val candidates = VideoQuality.candidates(base, quality)
        if (candidates.isEmpty()) return
        _uiState.update {
            it.copy(
                contentInfo = info.copy(
                    videoUrl = candidates.first(),
                    candidateUrls = candidates,
                ),
                selectedQualityIndex = 0,
                qualitySizes = emptyMap(),
            )
        }
        probeQualitySizes(_uiState.value.contentInfo ?: info)
    }

    /* ── 今日下载数（首页统计条）──
     * 按历史记录 downloadTime 落在今天零点之后计数（含模块记录，
     * 与历史页口径一致）。启动时算一次，每次任务收尾后刷新。 */
    private val _todayCount = MutableStateFlow(0)
    val todayCount: StateFlow<Int> = _todayCount.asStateFlow()

    /** 回前台/回首页时刷新今日数（模块下载、跨零点都靠它同步）。 */
    fun refreshTodayCount() {
        viewModelScope.launch(Dispatchers.IO) {
            val startOfToday = java.util.Calendar.getInstance().apply {
                set(java.util.Calendar.HOUR_OF_DAY, 0)
                set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
            }.timeInMillis
            val count = runCatching {
                historyRepository.getAll().count { it.downloadTime >= startOfToday }
            }.getOrDefault(_todayCount.value)
            _todayCount.value = count
        }
    }

    /* ── 模块状态（首页状态条：仅开启时出现，点击进续火花）──
     * 读远程偏好 module_enabled（与设置页同一事实源）。读不到
     * （桥未连接）= false，状态条不出现，不瞎报「已连接」。 */
    private val _moduleEnabled = MutableStateFlow(false)
    val moduleEnabled: StateFlow<Boolean> = _moduleEnabled.asStateFlow()

    private val moduleBridgeListener = Runnable { refreshModuleEnabled() }

    private fun refreshModuleEnabled() {
        viewModelScope.launch(Dispatchers.IO) {
            val enabled = runCatching {
                val prefs = com.zz.douyin.XposedServiceBridge.prefs()
                prefs?.let { com.zz.douyin.FilterPreferences.readModuleEnabled(it) } ?: false
            }.getOrDefault(false)
            _moduleEnabled.value = enabled
        }
    }

    // 第二个 init 块：必须排在 _todayCount / _moduleEnabled /
    // moduleBridgeListener 声明之后（Kotlin 按出现顺序执行属性初始化
    // 与 init 块，上面那个 init 运行时这些属性还没初始化）。
    init {
        refreshTodayCount()
        refreshModuleEnabled()
        com.zz.douyin.XposedServiceBridge.addListener(moduleBridgeListener)
    }

    // 主题模式：跟随系统 / 浅色 / 深色（三态）。跟随系统时由 Composable 读取
    // isSystemInDarkTheme() 实时判定，系统切换深色模式即刻生效。
    private val _themeMode = MutableStateFlow(themePreferences.mode())
    val themeMode: StateFlow<ThemeMode> = _themeMode.asStateFlow()

    /** 在「跟随系统 → 浅色 → 深色」之间循环切换。 */
    fun cycleThemeMode() {
        val next = when (_themeMode.value) {
            ThemeMode.SYSTEM -> ThemeMode.LIGHT
            ThemeMode.LIGHT -> ThemeMode.DARK
            ThemeMode.DARK -> ThemeMode.SYSTEM
        }
        _themeMode.value = next
        themePreferences.setMode(next)
    }

    /**
     * 直接切到目标模式（设置页分段控件用）。
     *
     * 和 [cycleThemeMode] 的区别：那个是「下一档」，点一次只走一步；分段控件是
     * 「就要这一档」，如果沿用循环实现，从「跟随系统」点到「深色」会连调两次
     * 切主题 —— 圆形揭示动画会在半途被第二次变更打断，看到的是闪一下。
     * 同模式重复点直接返回，不写盘也不触发重组。
     */
    fun setThemeMode(mode: ThemeMode) {
        if (_themeMode.value == mode) return
        _themeMode.value = mode
        themePreferences.setMode(mode)
    }

    /** 兼容旧调用点：当前是否呈现深色（跟随系统时返回系统值由 UI 层决定，这里保守返回 false）。 */
    val isDarkMode: StateFlow<Boolean> = _themeMode
        .map { it == ThemeMode.DARK }
        .stateIn(viewModelScope, SharingStarted.Eagerly, themePreferences.mode() == ThemeMode.DARK)

    fun toggleDarkMode() = cycleThemeMode()

    fun onUrlChanged(url: String) {
        // 解析中输入框已禁用，这里再兜一层：解析结果必须和发起时的链接绑定，
        // 中途改输入会让预览和输入框对不上（下错对象、历史链接错配）。
        if (_uiState.value.isLoading) return
        userEditedInput = true
        // 手动清空 = 不想要这条了：记住被清掉的链接，自动识别不要把剪贴板里
        // 同一条又填回来（复制新链接后仍会正常识别）。
        if (url.isEmpty()) {
            dismissedClipboardUrl = _uiState.value.inputUrl.trim().ifBlank { dismissedClipboardUrl }
        }
        val normalized = when {
            // 多条链接保留原文，点解析时弹批量确认（审查 22），不能只留第一条
            extractUrls(url).size > 1 -> url
            url.contains("douyin.com") || url.contains("tiktok.com") ->
                extractUrl(url) ?: url
            else -> url
        }
        _uiState.update { state ->
            // 输入与已解析快照不一致 → 预览立即失效收起，逼用户重新解析，
            // 而不是留着旧预览让下载按钮下到另一个作品。
            val previewStale = state.contentInfo != null && normalized.trim() != state.parsedUrl
            state.copy(
                inputUrl = normalized,
                error = null,
                contentInfo = if (previewStale) null else state.contentInfo,
                contentType = if (previewStale) null else state.contentType,
                parsedUrl = if (previewStale) null else state.parsedUrl,
            )
        }
    }

    /**
     * 「分享到抖音下载器」的文本入口（MainActivity 转发 EXTRA_TEXT）。
     * 与剪贴板粘贴同款处理：抽链接 → 填输入框 → 直接解析。
     * 分享文案里抽不到链接时明确报错，不要静默无反应。
     */
    /** 分享进来且开了「分享即下载」时，解析成功后直接建下载任务（条目 21，默认关）。 */
    @Volatile private var pendingShareAutoDownload = false

    fun onSharedText(text: String) {
        // 分享进来先切首页（导航层 collect homeRequest 执行切换），
        // 解析/报错都发生在首页，用户停在别的页也要能看到结果
        _homeRequest.value += 1
        if (extractUrls(text).size > 1) {
            userEditedInput = false
            _uiState.update { it.copy(inputUrl = text, error = null, clipboardCandidate = null) }
            parseAndPreview()
            // 多链接与「分享即下载」开关一致（审查 S2）：开 = 不再弹
            // 批量确认，直接全部入队下载；关 = 弹确认由用户选。
            // 以前多链接分享无视开关永远弹确认，开关开了也不「即下载」。
            if (downloadSettings.shareAutoDownload() &&
                _uiState.value.multiLinkPrompt != null
            ) {
                LogStore.i("parse", "分享即下载已开启，多链接直接批量下载")
                confirmBatchDownload()
            }
            return
        }
        val url = extractUrl(text)
        if (url != null) {
            userEditedInput = false
            autoFilledInput = url
            pendingShareAutoDownload = downloadSettings.shareAutoDownload()
            _uiState.update { it.copy(inputUrl = url, error = null, clipboardCandidate = null) }
            parseAndPreview()
        } else {
            pendingShareAutoDownload = false
            _uiState.update {
                it.copy(error = MainError(MainErrorKind.SHARE_NO_LINK, "分享内容里没有识别到抖音链接"))
            }
        }
    }

    /** API 26-28 存储权限被拒时的明确提示（申请在 MainActivity）。 */
    fun onLegacyStoragePermissionDenied() {
        _uiState.update {
            it.copy(
                error = MainError(
                    MainErrorKind.PERMISSION,
                    "没有存储权限，下载的文件无法保存到相册。请在系统设置里允许「存储」权限后再试",
                )
            )
        }
    }

    /** 「粘贴并解析」：读剪贴板 → 填入 → 立即解析（按钮文案与行为一致）。 */
    fun pasteFromClipboard() {
        val clipText = clipboardText()
        if (extractUrls(clipText).size > 1) {
            userEditedInput = false
            _uiState.update { it.copy(inputUrl = clipText, error = null, clipboardCandidate = null) }
            parseAndPreview()
            return
        }
        val url = clipboardUrl()
        if (url != null) {
            userEditedInput = false
            autoFilledInput = url
            _uiState.update { it.copy(inputUrl = url, error = null, clipboardCandidate = null) }
            parseAndPreview()
        } else {
            _uiState.update {
                it.copy(error = MainError(MainErrorKind.PASTE_NO_LINK, "剪贴板里没有识别到抖音链接"))
            }
        }
    }

    private fun clipboardText(): String {
        val ctx = getApplication<Application>()
        val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        return clipboard?.primaryClip?.getItemAt(0)?.text?.toString() ?: ""
    }

    private fun clipboardUrl(): String? = extractUrl(clipboardText())

    /**
     * 回到前台时自动识别剪贴板链接。
     *
     * 旧逻辑只在输入框为空时填 —— 解析成功后输入框保留旧链接，
     * 复制新链接切回来永远识别不到，和引导文案「链接会自动识别」对不上。
     * 现在：当前内容是空的、自动填的、或已解析的旧链接（用户没在编辑），
     * 新链接直接替换并轻提示；用户手动编辑过的内容不覆盖，
     * 新链接挂为候选条，由用户点「使用」才替换。
     */
    fun autoPasteFromClipboard() {
        try {
            val state = _uiState.value
            if (state.isLoading) return
            val url = clipboardUrl() ?: return
            if (url == state.inputUrl.trim()) return
            if (url == dismissedClipboardUrl) return
            // 刚下载完清空的那条不要回填
            if (state.inputUrl.isEmpty() && url == consumedUrl) return
            // 已有解析预览时新链接一律走候选条：自动替换会清掉用户
            // 正在看的预览（还没决定下不下），必须由用户点「使用」。
            val replaceable = state.contentInfo == null && (
                state.inputUrl.isEmpty() ||
                    (!userEditedInput && state.inputUrl == autoFilledInput) ||
                    state.inputUrl.trim() == state.parsedUrl
                )
            if (replaceable) {
                autoFilledInput = url
                userEditedInput = false
                _uiState.update {
                    it.copy(
                        inputUrl = url,
                        error = null,
                        clipboardCandidate = null,
                        // 换了链接，旧预览与它无关，一并收起
                        contentInfo = null,
                        contentType = null,
                        parsedUrl = null,
                        successMessage = "已识别剪贴板中的新链接",
                    )
                }
                // 「自动解析剪贴板」开关（条目 21，默认关 = 只填入不解析）
                if (downloadSettings.autoParseClipboard()) {
                    parseAndPreview()
                }
            } else if (url != state.clipboardCandidate) {
                _uiState.update { it.copy(clipboardCandidate = url) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("MainVM", "Auto paste failed: ${e.message}")
        }
    }

    /** 用户在候选条上点「使用」：用剪贴板新链接替换手动编辑中的内容。 */
    fun applyClipboardCandidate() {
        val url = _uiState.value.clipboardCandidate ?: return
        autoFilledInput = url
        userEditedInput = false
        _uiState.update {
            it.copy(
                inputUrl = url,
                error = null,
                clipboardCandidate = null,
                contentInfo = null,
                contentType = null,
                parsedUrl = null,
            )
        }
    }

    /** 用户点「忽略」：这条剪贴板链接不再提示（换一条新的才会再出现）。 */
    fun dismissClipboardCandidate() {
        dismissedClipboardUrl = _uiState.value.clipboardCandidate
        _uiState.update { it.copy(clipboardCandidate = null) }
    }

    /**
     * 错误条「重试」按类型分发：
     * 解析类按出错时的链接快照重试；粘贴没链接重新读剪贴板；
     * 分享没链接/没权限没有应用内可重试的动作，只关闭错误条。
     */
    fun retryError() {
        val error = _uiState.value.error ?: return
        when (error.kind) {
            MainErrorKind.PARSE_FAILED, MainErrorKind.NO_NETWORK -> {
                val url = error.retryUrl?.takeIf { it.isNotBlank() }
                if (url != null) {
                    userEditedInput = false
                    autoFilledInput = url
                    _uiState.update { it.copy(inputUrl = url, error = null) }
                    parseAndPreview()
                } else {
                    clearError()
                }
            }
            MainErrorKind.PASTE_NO_LINK -> pasteFromClipboard()
            // 「重新粘贴」：清掉错链接 + 关错误条，界面同时聚焦输入框；
            // 记住这条错链接，自动识别不要把剪贴板里同一条又填回来
            //（手动点「粘贴并解析」不受影响）。
            MainErrorKind.INVALID_LINK -> {
                dismissedClipboardUrl =
                    error.retryUrl?.takeIf { it.isNotBlank() } ?: dismissedClipboardUrl
                autoFilledInput = null
                _uiState.update { it.copy(inputUrl = "", error = null) }
            }
            MainErrorKind.SHARE_NO_LINK,
            // PERMISSION 的「去设置」在界面层跳系统设置，不走这里
            MainErrorKind.PERMISSION -> clearError()
        }
    }

    /**
     * 解析失败弹窗「上报」：用户点了才发送，绝不自动上报。
     * 内容：失败原因、失败链接、应用版本、抖音版本，不含账号信息。
     * 成功后关弹窗并记住已上报，同一条失败不重复给入口。
     */
    fun reportParseFailure() {
        val error = _uiState.value.error ?: return
        if (error.kind != MainErrorKind.PARSE_FAILED) return
        if (_uiState.value.isReportingParseFailure || _uiState.value.parseFailureReported) return
        _uiState.update { it.copy(isReportingParseFailure = true) }
        viewModelScope.launch {
            val (douyinVersion, douyinCode) = cloudSyncRepository.getDouyinVersion()
            val ok = ParseFailureReporter.report(
                message = error.message,
                link = error.retryUrl.orEmpty(),
                douyinVersion = douyinVersion,
                douyinVersionCode = douyinCode,
            )
            _uiState.update {
                it.copy(
                    isReportingParseFailure = false,
                    parseFailureReported = ok,
                    successMessage = if (ok) "已上报，感谢反馈" else "上报失败，请检查网络后重试",
                )
            }
        }
    }

    /**
     * 有没有可用网络。
     *
     * 拿不到 ConnectivityManager 或能力信息时保守放行（返回 true）——
     * 宁可让请求自己失败，也不要因为系统接口异常把正常用户挡在外面。
     */
    private fun hasNetwork(): Boolean {
        val cm = getApplication<Application>()
            .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return true
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun parseAndPreview() {
        val rawInput = _uiState.value.inputUrl.trim()
        if (rawInput.isEmpty()) {
            pendingShareAutoDownload = false
            _uiState.update {
                it.copy(error = MainError(MainErrorKind.INVALID_LINK, "请先粘贴抖音链接"))
            }
            return
        }
        // 多条链接（审查 22）：不静默丢弃其余，弹确认让用户选全部下载/只解析第一条
        val allUrls = extractUrls(rawInput)
        if (allUrls.size > 1) {
            _uiState.update { it.copy(multiLinkPrompt = allUrls, error = null) }
            return
        }
        // 非抖音链接明确报错（审查 30）：旧 fallback 会误吞其他站点链接，
        // 最后报「作品可能已删除」，用户无从判断是链接贴错了。
        val url = allUrls.firstOrNull() ?: run {
            pendingShareAutoDownload = false
            _uiState.update {
                it.copy(
                    error = MainError(
                        MainErrorKind.INVALID_LINK,
                        if (rawInput.contains("http")) "这不是抖音链接，请粘贴抖音分享链接"
                        else "无法识别这条链接，换一条抖音分享链接试试",
                        retryUrl = rawInput,
                    )
                )
            }
            return
        }
        // 没网时直接说清楚，别让用户对着"解析中"干等 25 秒才发现是断网了
        if (!hasNetwork()) {
            pendingShareAutoDownload = false
            LogStore.w("parse", "解析未开始：当前没有网络连接")
            _uiState.update {
                it.copy(
                    isLoading = false,
                    error = MainError(
                        MainErrorKind.NO_NETWORK,
                        "当前没有网络连接，检查一下 WiFi 或流量再试",
                        retryUrl = url,
                    ),
                )
            }
            return
        }
        LogStore.i("parse", "开始解析: ${url.take(120)}")
        // 上一次还没结束就先掐掉：否则两次解析并行跑，state 会互相覆盖。
        // 代次同步递增：旧 job 即使后到也不许再写 UI 状态（见 parseGeneration）。
        parseJob?.cancel()
        val generation = ++parseGeneration
        parseJob = viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, error = null, parseFailureReported = false, contentInfo = null, contentType = null, parsedUrl = null)

            try {
                // 超时包住整条链（审查 12）：旧版 extractVideoId（含短链跳转 GET）
                // 在 withTimeout 之外，弱网转圈远超 25 秒。
                val (contentId, contentInfo) = withTimeout(PARSE_TIMEOUT_MS) {
                    val id = repository.extractVideoId(url)
                    val info = if (id != null) {
                        repository.getContentInfo(getApplication<Application>(), id)
                    } else null
                    id to info
                }
                if (generation != parseGeneration) return@launch
                if (contentId == null) {
                    pendingShareAutoDownload = false
                    LogStore.w("parse", "解析失败：链接里识别不出作品 ID（${url.take(80)}）")
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = MainError(
                                MainErrorKind.INVALID_LINK,
                                "无法识别这条链接，换一条抖音分享链接试试",
                                retryUrl = url,
                            ),
                        )
                    }
                    return@launch
                }
                if (contentInfo == null) {
                    pendingShareAutoDownload = false
                    // 失败时附带诊断信息（各环节耗时/结果），供「复制诊断」按需复制
                    val diag = ParseDiag.dump()
                    LogStore.e("parse", "解析失败：拿不到作品信息（$contentId），环节日志见上面 parse 各行")
                    // 主提示说人话，诊断信息单独存放
                    // 文案留余地、说「作品」不说「视频」（图集也走这条路）：
                    // 拿不到信息也可能是链接失效或被限流，不能断言已删除。
                    val head = classifyParseFailure(diag)
                    // 不再把诊断文本塞进剪贴板。
                    //
                    // 原来这里 setPrimaryClip 会**静默覆盖用户刚复制的分享链接** ——
                    // 而「抖音复制 → 切回 App 自动识别」正是本应用引导用户养成的核心流程。
                    // 一次解析失败之后，自动填充和「粘贴」按钮会同时失灵（剪贴板里
                    // 已经是诊断文本），用户完全不知道为什么。
                    // 诊断信息单独存进 MainError.diagnostic，由界面上的「复制诊断」
                    // 按钮按需触发，不再拼进主文案被截断展示。
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = MainError(
                                MainErrorKind.PARSE_FAILED,
                                head,
                                diagnostic = diag,
                                retryUrl = url,
                            ),
                        )
                    }
                    return@launch
                }
                val contentType = when (contentInfo) {
                    is ContentInfo.Video -> ContentType.VIDEO; is ContentInfo.ImageCollection -> ContentType.IMAGE_COLLECTION
                }
                // parsedUrl 是这次解析的链接快照：预览、下载、历史原链接都绑定它，
                // 事后改输入框不会让三者错配（改输入会先把预览收起，见 onUrlChanged）。
                _uiState.value = _uiState.value.copy(
                    isLoading = false, contentInfo = contentInfo, contentType = contentType,
                    parsedUrl = url, selectedQualityIndex = 0, qualitySizes = emptyMap(),
                    alreadyDownloadedFile = null,
                )
                LogStore.log("parse", "解析成功: ${contentInfo.title} (${contentType.name})")
                probeQualitySizes(contentInfo)
                checkAlreadyDownloaded(contentInfo, contentType)
                reportParseSuccess(url, contentInfo, contentType)
                if (pendingShareAutoDownload) {
                    pendingShareAutoDownload = false
                    LogStore.i("parse", "分享即下载已开启，解析成功直接开始下载")
                    startDownload()
                }
            } catch (e: TimeoutCancellationException) {
                // 必须排在 CancellationException 之前 —— 它是 CancellationException 的子类
                // 分享即下载标记随失败清掉，避免下次手动解析被误触发（条目 21）
                if (generation == parseGeneration) pendingShareAutoDownload = false
                ParseDiag.log("解析超时: ${PARSE_TIMEOUT_MS}ms")
                LogStore.log("parse", "解析超时 ${PARSE_TIMEOUT_MS}ms")
                if (generation == parseGeneration) {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = MainError(
                                MainErrorKind.PARSE_FAILED,
                                "解析超时（${PARSE_TIMEOUT_MS / 1000} 秒）。可能是网络不通，或作品已失效 —— 换个链接或稍后重试",
                                diagnostic = ParseDiag.dump(),
                                retryUrl = url,
                            ),
                        )
                    }
                }
            } catch (e: CancellationException) {
                // 用户点了取消或被新一次解析取代：静默复位。这不是失败，不该弹错误。
                // 只有当前代次才许复位 isLoading —— 旧 job 的取消不能把新任务
                // 刚置的加载态打回去。
                LogStore.log("parse", "用户取消解析")
                if (generation == parseGeneration) {
                    _uiState.value = _uiState.value.copy(isLoading = false)
                }
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation == parseGeneration) pendingShareAutoDownload = false
                // 原始异常留给日志，界面上只说人话
                ParseDiag.log("解析异常: ${e.message?.take(60)}")
                LogStore.e("parse", "解析异常: ${e.message?.take(120)}")
                if (generation == parseGeneration) {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = MainError(
                                MainErrorKind.PARSE_FAILED,
                                humanizeParseError(e.message),
                                // 诊断只取现有结构：ParseDiag 环节日志 + 异常原文
                                diagnostic = listOfNotNull(
                                    ParseDiag.dump(),
                                    e.message?.let { msg -> "异常: $msg" },
                                ).joinToString("\n").ifBlank { null },
                                retryUrl = url,
                            ),
                        )
                    }
                }
            }
        }
    }


    /**
     * 解析成功后的上报记录（单条/批量共用）。
     *
     * 入 ModuleReporter 的本地 outbox（审查 C3）：以前直连
     * cloudSyncRepository.saveRecord，失败只打日志就丢了，
     * 断网/进程被杀时这条统计无声消失。现在组装与模块广播
     * 同形态的 JSON 走 report() —— 先同步落盘 outbox 再异步
     * drain，失败留待下次补发，与模块下载同一条可靠通道。
     * source/entry 保持 share/app_parse，统计口径不变。
     */
    private fun reportParseSuccess(url: String, contentInfo: ContentInfo, contentType: ContentType) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val json = JSONObject()
                    .put("contentId", contentInfo.id)
                    .put("contentType", contentType.name)
                    .put("title", contentInfo.title)
                    .put("author", contentInfo.author)
                    .put("authorSecUid", contentInfo.authorSecUid)
                    .put("coverUrl", contentInfo.coverUrl)
                    .put("originalUrl", url)
                    .put("source", "share")
                    .put("entry", "app_parse")
                    .put("result", "success")
                ModuleReporter.report(getApplication<Application>(), json.toString())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("MainVM", "Report parse record failed: ${e.message}")
            }
        }
    }

    /**
     * 解析失败分类（审查 30）：风控/挖空与作品失效给不同建议，
     * 不再一句「可能已删除」打发所有失败。
     */
    private fun classifyParseFailure(diag: String?): String {
        val d = diag.orEmpty()
        return when {
            d.contains("挖空") || d.contains("NOT_EXIST") || d.contains("403") ||
                d.contains("风控") ->
                "访问被抖音限制了（可能触发风控），稍等一会儿或换个网络再试；也可以先在浏览器打开链接确认作品还在"
            d.contains("HTML过短") || d.contains("WebView返回空") ->
                "没能拿到作品信息，可能是链接失效或页面被拦截。先在浏览器打开链接确认作品还在，再回来重试"
            else ->
                "没能拿到这个作品的信息，可能已被删除或设为私密，也可能是链接失效，稍后重试看看"
        }
    }

    /** 多链接确认：全部逐条解析入队下载（审查 22），单条失败不影响其余。 */
    fun confirmBatchDownload() {
        pendingShareAutoDownload = false
        if (batchJob?.isActive == true) return
        val urls = _uiState.value.multiLinkPrompt ?: return
        // 批量期间置解析中状态 + 进度文案：原来确认后界面毫无反馈，
        // 逐条解析要几十秒，用户以为点了没反应。
        _uiState.update {
            it.copy(
                multiLinkPrompt = null, inputUrl = "", error = null,
                isLoading = true,
                batchProgress = "批量解析中，已加入 0/${urls.size}",
                batchFailedUrls = emptyList(),
            )
        }
        consumedUrl = urls.firstOrNull()
        val generation = ++batchGeneration
        batchJob = viewModelScope.launch {
          // 失败链接保留清单供重试（原来只报个数，链接随输入框清空
          // 一起丢了，用户得回抖音逐条重找）；取消时没跑到的也保留。
          val failedUrls = mutableListOf<String>()
          var nextIndex = 0
          var cancelled = false
          try {
            var queued = 0
            var failed = 0
            for ((index, url) in urls.withIndex()) {
                nextIndex = index + 1
                try {
                    val info = withTimeout(PARSE_TIMEOUT_MS) {
                        val id = repository.extractVideoId(url)
                        if (id != null) repository.getContentInfo(getApplication<Application>(), id)
                        else null
                    }
                    if (info == null) {
                        failed++
                        failedUrls.add(url)
                        LogStore.w("parse", "批量解析失败: ${url.take(80)}")
                        continue
                    }
                    val type = when (info) {
                        is ContentInfo.Video -> ContentType.VIDEO
                        is ContentInfo.ImageCollection -> ContentType.IMAGE_COLLECTION
                    }
                    val taskId = UUID.randomUUID().toString()
                    val totalFiles = when (info) {
                        is ContentInfo.ImageCollection -> info.imageUrls.size
                        is ContentInfo.Video -> 1
                    }
                    addTask(
                        DownloadTask(
                            id = taskId, contentInfo = info, type = type,
                            status = DownloadStatus.PENDING, totalFiles = totalFiles,
                            originalUrl = url,
                        )
                    )
                    performDownload(taskId, info, url)
                    reportParseSuccess(url, info, type)
                    queued++
                } catch (e: TimeoutCancellationException) {
                    // 单条超时只算这条失败，不能当用户取消中断整批
                    // （TimeoutCancellationException 是 CancellationException 子类）
                    failed++
                    failedUrls.add(url)
                    LogStore.w("parse", "批量解析超时: ${url.take(60)}")
                } catch (e: CancellationException) {
                    cancelled = true
                    throw e
                } catch (e: Exception) {
                    failed++
                    failedUrls.add(url)
                    LogStore.w("parse", "批量解析异常: ${url.take(60)} ${e.message?.take(60)}")
                } finally {
                    if (generation == batchGeneration) {
                        _uiState.update {
                            it.copy(
                                batchProgress = "批量解析中，已加入 $queued/${urls.size}" +
                                    if (failed > 0) "，$failed 条失败" else "",
                            )
                        }
                    }
                }
            }
            if (generation == batchGeneration) {
                _uiState.update {
                    it.copy(
                        successMessage = when {
                            failed == 0 -> "已加入下载队列 $queued 条"
                            queued == 0 -> "批量解析全部失败（$failed 条），可重试"
                            else -> "已加入下载队列 $queued 条，$failed 条解析失败，可重试"
                        },
                        successMessageLong = false,
                    )
                }
            }
          } finally {
            // 只有当前代次许复位：取消后用户立刻新解析，旧批量收尾
            // 不能把新解析的 isLoading 打回去。失败/未跑到的链接保留
            // 在 batchFailedUrls，界面给「重试失败链接」入口。
            // 取消时当前这条也没跑完，从它开始保留
            val retained = (failedUrls +
                if (cancelled) urls.drop((nextIndex - 1).coerceAtLeast(0))
                else emptyList()).distinct()
            if (generation == batchGeneration) {
                _uiState.update {
                    it.copy(
                        isLoading = false, batchProgress = null,
                        batchFailedUrls = retained,
                    )
                }
            } else if (generation == batchRetainGeneration) {
                // 用户取消后代次已递增：只保留链接清单，不碰加载态
                // （新解析可能已经开始，isLoading 归它管）
                _uiState.update { it.copy(batchFailedUrls = retained) }
            }
          }
        }
    }

    /** 多链接确认：只解析第一条，其余明确丢弃（用户自己选的，不算静默）。 */
    fun parseFirstLinkOnly() {
        val first = _uiState.value.multiLinkPrompt?.firstOrNull() ?: return
        _uiState.update { it.copy(multiLinkPrompt = null, inputUrl = first) }
        parseAndPreview()
    }

    fun dismissMultiLinkPrompt() {
        pendingShareAutoDownload = false
        _uiState.update { it.copy(multiLinkPrompt = null) }
    }

    /** 重试批量解析失败保留的链接（走同一批量入队链）。 */
    fun retryBatchFailed() {
        val urls = _uiState.value.batchFailedUrls
        if (urls.isEmpty() || batchJob?.isActive == true) return
        _uiState.update { it.copy(multiLinkPrompt = urls, batchFailedUrls = emptyList()) }
        confirmBatchDownload()
    }

    /** 放弃批量失败链接，不再保留。 */
    fun dismissBatchFailed() {
        _uiState.update { it.copy(batchFailedUrls = emptyList()) }
    }

    /** 画质档位标签：从候选 URL 的 ratio 参数读，读不到按阶梯顺序兜底。 */
    fun qualityLabel(url: String, index: Int): String {
        val ratio = Regex("""[?&]ratio=([0-9]+p)""").find(url)?.groupValues?.get(1)
        return (ratio ?: listOf("1080p", "720p", "540p").getOrElse(index) { "档位${index + 1}" })
            .uppercase()
    }

    fun selectQuality(index: Int) {
        _uiState.update { it.copy(selectedQualityIndex = index) }
    }

    /** 解析成功后探测各档大小（审查 23），失败显示未知，不阻塞下载。 */
    private fun probeQualitySizes(info: ContentInfo) {
        val video = info as? ContentInfo.Video ?: return
        val candidates = video.candidateUrls.ifEmpty { listOf(video.videoUrl) }
        if (candidates.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val sizes = candidates.mapIndexed { i, u -> i to repository.probeSize(u) }.toMap()
            // 预览已换成别的作品时不回写，避免大小串到新作品上
            if (_uiState.value.contentInfo?.id == video.id) {
                _uiState.update { it.copy(qualitySizes = sizes) }
            }
        }
    }

    /**
     * 重复下载提示（审查 26）：历史已有且文件还在，预览区提示已下载过。
     * 查合并历史（App + 模块两源）：只查 Room 的 app- 记录会漏掉在
     * 抖音里用模块下过的同一作品，提示不出现、重复下第二份。
     * 任一文件还在即算（首个被删、其余还在时旧逻辑也漏报）。
     */
    private fun checkAlreadyDownloaded(info: ContentInfo, type: ContentType) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val kind = if (type == ContentType.IMAGE_COLLECTION) "image" else "video"
                val existing = historyRepository.getAll()
                    .filter { it.contentId == info.id && effectiveKind(it) == kind }
                    .flatMap { it.downloadedFiles }
                    .firstOrNull {
                        it.isNotBlank() &&
                            HistoryFiles.exists(getApplication<Application>(), it)
                    } ?: return@launch
                if (_uiState.value.contentInfo?.id == info.id) {
                    _uiState.update { it.copy(alreadyDownloadedFile = existing) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("MainVM", "checkAlreadyDownloaded failed: ${e.message}")
            }
        }
    }

    /**
     * 取消正在进行的解析。
     *
     * 即使 job 已经不活跃也照样把 isLoading 复位 —— 这个按钮是用户在网络卡死时的
     * 唯一出口，不能因为"job 看起来已经结束"就什么都不做，那样界面会一直卡在解析中。
     */
    fun cancelParse() {
        // 分享即下载标记随取消清掉（审查 S2）：不清的话下一次手动
        // 解析成功会被误触发自动下载，用户没点下载就开始下。
        pendingShareAutoDownload = false
        val wasActive = parseJob?.isActive == true || batchJob?.isActive == true
        // 代次递增：被取消的 job 后到时不许再写 UI 状态
        parseGeneration++
        parseJob?.cancel()
        parseJob = null
        // 批量解析期间解析卡的「取消」同样要真取消批量；
        // 记下被取消的代次，收尾时保留失败/未跑链接供重试
        if (batchJob?.isActive == true) batchRetainGeneration = batchGeneration
        batchGeneration++
        batchJob?.cancel()
        batchJob = null
        _uiState.value = _uiState.value.copy(
            isLoading = false,
            batchProgress = null,
            // 只有真的打断了任务才提示，空点一下不弹 toast 烦人
            successMessage = if (wasActive) "已取消解析" else null,
        )
    }

    fun startDownload() {
        val contentInfo = _uiState.value.contentInfo ?: return
        val contentType = _uiState.value.contentType ?: return
        // 原链接用解析时快照，不用当前输入框（两者可能已不一致）
        val originalUrl = _uiState.value.parsedUrl ?: _uiState.value.inputUrl.trim()
        // 按所选画质档位起步、向下依次降级（审查 23）：
        // 候选列表裁掉比所选更高的档，选 720P 就不会又下回 1080P。
        val effective = if (contentInfo is ContentInfo.Video) {
            val candidates = contentInfo.candidateUrls.ifEmpty { listOf(contentInfo.videoUrl) }
            val idx = _uiState.value.selectedQualityIndex.coerceIn(0, (candidates.size - 1).coerceAtLeast(0))
            contentInfo.copy(
                videoUrl = candidates.getOrElse(idx) { contentInfo.videoUrl },
                candidateUrls = candidates.drop(idx),
            )
        } else contentInfo
        val taskId = UUID.randomUUID().toString()
        val totalFiles = when (contentType) {
            ContentType.IMAGE_COLLECTION -> (contentInfo as? ContentInfo.ImageCollection)?.imageUrls?.size ?: 1
            else -> 1
        }
        addTask(DownloadTask(id = taskId, contentInfo = effective, type = contentType, status = DownloadStatus.PENDING, totalFiles = totalFiles, originalUrl = originalUrl))
        clearPreviewAfterDownload(originalUrl)
        performDownload(taskId, effective, originalUrl)
    }

    /** 只要音频 MP3（审查 23）。 */
    fun startDownloadAudio() {
        val contentInfo = _uiState.value.contentInfo as? ContentInfo.Video ?: return
        val originalUrl = _uiState.value.parsedUrl ?: _uiState.value.inputUrl.trim()
        val taskId = UUID.randomUUID().toString()
        addTask(
            DownloadTask(
                id = taskId, contentInfo = contentInfo, type = ContentType.VIDEO,
                status = DownloadStatus.PENDING, totalFiles = 1, originalUrl = originalUrl,
                kind = DownloadKind.AUDIO,
            )
        )
        clearPreviewAfterDownload(originalUrl)
        performDownload(taskId, contentInfo, originalUrl, DownloadKind.AUDIO)
    }

    /** 只要封面图（审查 23）。 */
    fun startDownloadCover() {
        val contentInfo = _uiState.value.contentInfo ?: return
        val contentType = _uiState.value.contentType ?: return
        val originalUrl = _uiState.value.parsedUrl ?: _uiState.value.inputUrl.trim()
        val taskId = UUID.randomUUID().toString()
        addTask(
            DownloadTask(
                id = taskId, contentInfo = contentInfo, type = contentType,
                status = DownloadStatus.PENDING, totalFiles = 1, originalUrl = originalUrl,
                kind = DownloadKind.COVER,
            )
        )
        clearPreviewAfterDownload(originalUrl)
        performDownload(taskId, contentInfo, originalUrl, DownloadKind.COVER)
    }

    fun startDownloadWithUrl(videoUrl: String) {
        val contentInfo = _uiState.value.contentInfo ?: return
        if (contentInfo !is ContentInfo.Video) { startDownload(); return }
        val originalUrl = _uiState.value.parsedUrl ?: _uiState.value.inputUrl.trim()
        // 只换起点地址，候选列表（降级链）保持不变：若该档位不可用会自动降级。
        val replaced = contentInfo.copy(videoUrl = videoUrl)
        val taskId = UUID.randomUUID().toString()
        addTask(DownloadTask(id = taskId, contentInfo = replaced, type = ContentType.VIDEO, status = DownloadStatus.PENDING, totalFiles = 1, originalUrl = originalUrl))
        clearPreviewAfterDownload(originalUrl)
        performDownload(taskId, replaced, originalUrl)
    }

    /**
     * 按下标下载图集子集：imageUrls 与 animatedUrls 同下标取，
     * 实况对应不靠 URL 反查（图集里有重复 URL 时反查会串到
     * 第一张的实况）。越界下标丢弃、重复下标只下一次。
     *
     * [preservePreview] = 看图器逐张下：保留解析预览，翻下一张
     * 还能接着下，不走 [clearPreviewAfterDownload]。
     */
    fun startDownloadSelectedIndices(
        indices: List<Int>,
        preservePreview: Boolean = false,
    ) {
        val contentInfo = _uiState.value.contentInfo as? ContentInfo.ImageCollection ?: return
        val valid = indices.filter { it in contentInfo.imageUrls.indices }.distinct()
        if (valid.isEmpty()) return
        val originalUrl = _uiState.value.parsedUrl ?: _uiState.value.inputUrl.trim()
        val selected = contentInfo.copy(
            imageUrls = valid.map { contentInfo.imageUrls[it] },
            animatedUrls = valid.map { contentInfo.animatedUrls.getOrNull(it) },
            // 镜像候选与 imageUrls 同下标取，子集下载同样能换镜像
            imageCandidateUrls = valid.map {
                contentInfo.imageCandidateUrls.getOrNull(it) ?: listOf(contentInfo.imageUrls[it])
            },
        )
        val taskId = UUID.randomUUID().toString()
        // 子集重下：写历史时合并旧文件清单，不覆盖整条（见 HistoryRepository.add）
        mergeHistoryTaskIds[taskId] = true
        addTask(DownloadTask(id = taskId, contentInfo = selected, type = ContentType.IMAGE_COLLECTION, status = DownloadStatus.PENDING, totalFiles = valid.size, originalUrl = originalUrl))
        if (!preservePreview) clearPreviewAfterDownload(originalUrl)
        performDownload(taskId, selected, originalUrl)
    }

    /**
     * 下载建任务后清空输入与预览，并记住这条链接已消费：
     * 剪贴板里还是它时自动识别不要回填（见 autoPasteFromClipboard）。
     * 任务初始状态是 PENDING —— 还在下载信号量队列里排队时不该显示「下载中 0%」，
     * 真正拿到许可后 performDownload 会置 DOWNLOADING。
     */
    private fun clearPreviewAfterDownload(originalUrl: String) {
        consumedUrl = originalUrl.takeIf { it.isNotBlank() }
        autoFilledInput = null
        userEditedInput = false
        _uiState.update {
            it.copy(
                inputUrl = "", contentInfo = null, contentType = null, parsedUrl = null,
                selectedQualityIndex = 0, qualitySizes = emptyMap(), alreadyDownloadedFile = null,
            )
        }
    }

    fun downloadFromUrl(url: String) {
        if (url.isBlank()) {
            // 模块记录/老记录可能没有原链接：明确说清，不要拿空串去解析报「无法识别」
            _uiState.update {
                it.copy(error = MainError(MainErrorKind.INVALID_LINK, "这条记录没有原链接，无法重新解析"))
            }
            return
        }
        userEditedInput = false
        autoFilledInput = url
        _uiState.update { it.copy(inputUrl = url, error = null, clipboardCandidate = null) }
        parseAndPreview()
    }

    private fun performDownload(
        taskId: String, contentInfo: ContentInfo, originalUrl: String = "",
        kind: DownloadKind = DownloadKind.CONTENT,
    ) {
        // Android 8/9 保存到公共目录需要存储权限。启动时已申请（MainActivity），
        // 这里再兜底校验：没权限就直接把任务标失败并说清原因，不要让它
        // 在写文件时 Permission denied 重试 3 次后报一个看不懂的「下载失败」。
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(getApplication<Application>(), Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            val msg = "没有存储权限，文件无法保存到相册。请在系统设置里允许「存储」权限后重试"
            updateTaskStatus(taskId, DownloadStatus.FAILED, error = msg)
            updateStats { it.copy(totalDownloads = it.totalDownloads + 1, failedDownloads = it.failedDownloads + 1) }
            notificationHelper.showError(taskId, msg, contentInfo.title)
            // 暂停后继续却被前置条件拦下：清掉 PAUSED 待恢复记录，
            // 任务已明确失败，不该下次启动再报中断
            deletePendingTask(taskId)
            LogStore.e("dl", "未开始：API ${Build.VERSION.SDK_INT} 缺 WRITE_EXTERNAL_STORAGE 权限")
            return
        }
        // 移动网络策略（条目 24）：仅 WiFi 时直接拦下并说清；提醒档照常下但明示走流量
        if (DownloadSettings.isMeteredNetwork(getApplication<Application>())) {
            when (downloadSettings.mobilePolicy()) {
                MobilePolicy.WIFI_ONLY -> {
                    val msg = "已设为仅 WiFi 下载，当前是移动网络。连上 WiFi 后重试，或在设置里改移动网络策略"
                    updateTaskStatus(taskId, DownloadStatus.FAILED, error = msg)
                    updateStats { it.copy(totalDownloads = it.totalDownloads + 1, failedDownloads = it.failedDownloads + 1) }
                    notificationHelper.showError(taskId, msg, contentInfo.title)
                    deletePendingTask(taskId)
                    LogStore.w("dl", "未开始：仅 WiFi 策略拦截（移动网络）")
                    return
                }
                MobilePolicy.WARN ->
                    // 流量警告用 long 时长：短 toast 一闪而过用户没看清就开始走流量了
                    _uiState.update {
                        it.copy(
                            successMessage = "当前是移动网络，正在使用流量下载",
                            successMessageLong = true,
                        )
                    }
                MobilePolicy.ALLOW -> Unit
            }
        }
        // 空间预检（条目 24）：可用空间明显不足时先拦下，不要下到一半才失败
        val availableBytes = DownloadSettings.availableBytes()
        if (availableBytes in 0 until 50L * 1024 * 1024) {
            val msg = "存储空间不足（可用约 ${availableBytes / 1048576}MB），清理后重试"
            updateTaskStatus(taskId, DownloadStatus.FAILED, error = msg)
            updateStats { it.copy(totalDownloads = it.totalDownloads + 1, failedDownloads = it.failedDownloads + 1) }
            notificationHelper.showError(taskId, msg, contentInfo.title)
            deletePendingTask(taskId)
            LogStore.w("dl", "未开始：存储空间不足 available=$availableBytes")
            return
        }
        // 下载开始/失败原因是用户报「下不了」时唯一能看的线索，进统一日志
        LogStore.i(
            "dl",
            "开始下载: ${contentInfo.title}（${contentInfo.id}）任务=$taskId",
        )
        // 本轮 run token（审查 13）：pending 记录带 token，旧轮收尾删除
        // 只删自己那轮，不误删重试新一轮的记录。
        val runToken = UUID.randomUUID().toString()
        val pendingStatus = "PENDING:$runToken"
        pendingStatusByTask[taskId] = pendingStatus
        val job = viewModelScope.launch(Dispatchers.IO) {
            // 建任务即落 pending（审查 13）：在并发门排队之前就写，
            // 排队中被杀重启也能提示恢复；旧版拿到并发许可才写，排队的静默消失。
            try {
                val pendingType = when (contentInfo) {
                    is ContentInfo.Video -> ContentType.VIDEO
                    is ContentInfo.ImageCollection -> ContentType.IMAGE_COLLECTION
                }
                pendingTaskDao.insert(
                    PendingTaskEntity(
                        id = taskId,
                        title = contentInfo.title,
                        contentId = contentInfo.id,
                        contentType = pendingType.name,
                        originalUrl = originalUrl,
                        statusName = pendingStatus,
                        createdAt = System.currentTimeMillis(),
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("MainVM", "Insert pending task failed: ${e.message}")
            }
            // 并发上限现读设置（审查条目 24）；排队期间 pending 已落盘（见上）
            acquireDownloadSlot()
            try {
                try {
                    updateTaskStatus(taskId, DownloadStatus.DOWNLOADING)
                    var lastNotifiedPercent = -1
                    var lastUiPercent = -1
                    var lastUiMs = 0L
                    // 速度/ETA（审查 27）：字节增量 EMA 平滑，避免瞬时抖动
                    var lastBytes = 0L
                    var lastBytesMs = System.currentTimeMillis()
                    var speedEma = 0.0
                    val result = repository.downloadContent(getApplication(), contentInfo,
                        onProgress = { p ->
                            val percent = (p.fraction * 100).toInt().coerceIn(0, 100)
                            val now = System.currentTimeMillis()
                            if (p.downloadedBytes > 0 && now > lastBytesMs) {
                                val inst = (p.downloadedBytes - lastBytes) * 1000.0 / (now - lastBytesMs)
                                if (inst > 0) {
                                    speedEma = if (speedEma == 0.0) inst else speedEma * 0.7 + inst * 0.3
                                }
                                lastBytes = p.downloadedBytes
                                lastBytesMs = now
                            }
                            val speed = speedEma.toLong()
                            val eta = if (speed > 0 && p.totalBytes > p.downloadedBytes) {
                                (p.totalBytes - p.downloadedBytes) / speed
                            } else null
                            // UI 节流：百分比变化或每 500ms（速度文本要刷新）
                            if (percent != lastUiPercent || now - lastUiMs >= 500) {
                                lastUiPercent = percent
                                lastUiMs = now
                                updateTask(taskId) {
                                    // progress 是「当前文件」分量，
                                    // overall=(completedFiles+progress)/totalFiles。
                                    // 图集上报的 fraction 已是完成比例，直接存
                                    // 会与 completedFiles 双算超 100%；反解出
                                    // 当前文件分量并 clamp，overall 恒 ≤100%。
                                    val total = it.totalFiles.coerceAtLeast(1)
                                    val perFile = (p.fraction.coerceIn(0f, 1f) * total -
                                        it.completedFiles).coerceIn(0f, 1f)
                                    it.copy(
                                        progress = perFile,
                                        downloadedBytes = p.downloadedBytes,
                                        totalBytes = p.totalBytes,
                                        speedBytesPerSec = speed,
                                        etaSeconds = eta,
                                    )
                                }
                            }
                            if (p.fraction < 1f && percent >= lastNotifiedPercent + 5) {
                                lastNotifiedPercent = percent
                                notificationHelper.showProgress(
                                    taskId, contentInfo.title, percent, 100,
                                    speedText = formatSpeedEta(speed, eta),
                                )
                            }
                        }, onFileSaved = { addDownloadedFile(taskId, it) }, kind = kind)
                    if (result.success) {
                        // 图集部分成功时 result.error 带「成功 X 张，失败 Y 张」：
                        // 状态仍 COMPLETED（枚举无部分成功档），但 errorMessage
                        // 必须带上，任务卡和日志都能看出丢了几张，不能报全成功。
                        // var：历史落盘失败时还要往里追加说明（见下）。
                        var partialNote = result.error
                        // 文件层面的部分完成（历史落盘失败不算，见下区分文案）
                        val filePartialNote = result.error
                        updateTask(taskId) {
                            it.copy(
                                // progress 是当前文件分量，收尾归 0：
                                // overall 由 completedFiles/totalFiles 给出，
                                // 全下完=100%，部分完成如实小于 100%
                                status = DownloadStatus.COMPLETED, progress = 0f,
                                errorMessage = partialNote, speedBytesPerSec = 0, etaSeconds = null,
                            )
                        }
                        updateStats { it.copy(totalDownloads = it.totalDownloads + 1, successDownloads = it.successDownloads + 1) }
                        notificationHelper.showCompleted(
                            taskId, contentInfo.title, result.filePaths.size,
                            firstFile = result.filePaths.firstOrNull(),
                            allFiles = result.filePaths,
                            mimeType = when (kind) {
                                DownloadKind.AUDIO -> "audio/mpeg"
                                DownloadKind.COVER -> "image/*"
                                DownloadKind.CONTENT ->
                                    if (contentInfo is ContentInfo.ImageCollection) "image/*" else "video/mp4"
                            },
                            partialNote = filePartialNote,
                        )
                        if (partialNote != null) {
                            LogStore.w("dl", "部分成功: ${contentInfo.title} → $partialNote")
                        } else {
                            LogStore.i("dl", "成功: ${contentInfo.title} (${result.filePaths.size}个文件)")
                        }
                        val contentType = when (contentInfo) {
                            is ContentInfo.Video -> ContentType.VIDEO
                            is ContentInfo.ImageCollection -> ContentType.IMAGE_COLLECTION
                        }
                        try {
                            // 稳定历史键：同一作品同种类重复下载只留一条 —— HistoryEntity 的
                            // 主键就是 id 且 insert 是 REPLACE，id 稳定后 REPLACE 才真正去重。
                            // 音频/封面单独 kind，不覆盖整作品记录（审查 23/26）；
                            // 语义对齐 hook 侧 "xposed-<aid>-<kind>"（id 不带时间戳）。
                            val historyKind = when (kind) {
                                DownloadKind.AUDIO -> "audio"
                                DownloadKind.COVER -> "cover"
                                DownloadKind.CONTENT ->
                                    if (contentType == ContentType.IMAGE_COLLECTION) "image" else "video"
                            }
                            // contentType 按 kind 落：音频记 AUDIO、封面记
                            // IMAGE_COLLECTION，以前都记整作品类型，历史页
                            // 类型标签/筛选对不上（音频混在「视频」里）。
                            val historyContentType = when (kind) {
                                DownloadKind.AUDIO -> ContentType.AUDIO
                                DownloadKind.COVER -> ContentType.IMAGE_COLLECTION
                                DownloadKind.CONTENT -> contentType
                            }
                            historyRepository.add(
                                DownloadHistoryItem(
                                    id = "app-${contentInfo.id}-$historyKind", contentId = contentInfo.id, title = contentInfo.title,
                                    author = contentInfo.author, coverUrl = contentInfo.coverUrl,
                                    contentType = historyContentType, originalUrl = originalUrl.ifEmpty { contentInfo.id },
                                    downloadTime = System.currentTimeMillis(), downloadedFiles = result.filePaths,
                                    source = "app", kind = historyKind,
                                    authorSecUid = contentInfo.authorSecUid,
                                ),
                                // 选子集重下合并旧清单，保留其余文件
                                mergeExistingFiles = mergeHistoryTaskIds.containsKey(taskId),
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // 历史落盘失败不能只打日志（条目 19）：文件下好了但
                            // 历史里没有，用户会以为白下。任务卡上明示。
                            Log.e("MainVM", "Failed to save history", e)
                            LogStore.w("dl", "历史记录保存失败: ${e.message}")
                            val note = "文件已保存，但历史记录保存失败"
                            partialNote = if (partialNote.isNullOrBlank()) note
                            else "$partialNote；$note"
                        }
                        updateTaskStatus(taskId, DownloadStatus.COMPLETED, progress = 0f, error = partialNote)
                        // App 内完成提示（通知之外）：文案按类型，音频不报
                        // 「已保存到相册」；图集带张数；文件部分失败与
                        // 历史落盘失败分开明示，不混成一句「部分文件失败」。
                        val baseMessage = when {
                            kind == DownloadKind.AUDIO -> "音频已保存"
                            kind == DownloadKind.COVER -> "封面已保存到相册"
                            contentInfo is ContentInfo.ImageCollection ->
                                "已保存到相册（${result.filePaths.size} 张）"
                            else -> "视频已保存"
                        }
                        _uiState.update {
                            it.copy(
                                successMessage = baseMessage + when {
                                    filePartialNote != null &&
                                        partialNote != filePartialNote ->
                                        "，部分文件失败，历史记录保存失败"
                                    filePartialNote != null -> "，部分文件失败"
                                    partialNote != null -> "，历史记录保存失败"
                                    else -> ""
                                },
                                successMessageLong = false,
                            )
                        }
                    } else {
                        updateTaskStatus(taskId, DownloadStatus.FAILED, error = result.error)
                        updateStats { it.copy(totalDownloads = it.totalDownloads + 1, failedDownloads = it.failedDownloads + 1) }
                        notificationHelper.showError(taskId, result.error ?: "下载失败", contentInfo.title)
                        LogStore.e("dl", "失败: ${contentInfo.title} → ${result.error ?: "未知错误"}")
                    }
                } catch (e: CancellationException) {
                    // 用户取消/暂停：状态由 cancel/pause 置位，收尾回调落定；
                    // 这里只管上抛，不要覆盖成 FAILED、也不要计进失败数。
                    throw e
                } catch (e: Exception) {
                    updateTaskStatus(taskId, DownloadStatus.FAILED, error = e.message ?: "下载出错")
                    updateStats { it.copy(totalDownloads = it.totalDownloads + 1, failedDownloads = it.failedDownloads + 1) }
                    notificationHelper.showError(taskId, e.message ?: "下载出错", contentInfo.title)
                    LogStore.e("dl", "异常: ${contentInfo.title} → ${e.message ?: "未知异常"}")
                }
            } finally {
                releaseDownloadSlot()
            }
        }
        activeJobs[taskId] = job
        DownloadKeepAliveService.start(getApplication<Application>())
        job.invokeOnCompletion { cause ->
            activeJobs.remove(taskId, job)
            // 取消中 → 已取消（审查 13）：job 真正结束才落定，
            // 在此之前 retry 守卫会挡住重试，不会同任务双跑。
            // PAUSED 保持暂停态（断点文件保留，继续时续传）。
            if (cause is CancellationException) {
                updateTask(taskId) {
                    if (it.status == DownloadStatus.CANCELLING) {
                        it.copy(status = DownloadStatus.CANCELLED, speedBytesPerSec = 0, etaSeconds = null)
                    } else it
                }
            }
            // 按轮次删 pending：只删本轮记录（审查 13）。
            // 暂停例外：记录已改成 PAUSED 留作进程被杀后的恢复提示，
            // 这里删掉暂停任务就静默消失了；继续/取消/删除时再清。
            if (!pausedTaskIds.containsKey(taskId)) {
                deletePendingTask(taskId, pendingStatus)
                pendingStatusByTask.remove(taskId, pendingStatus)
            }
            // 子集合并标记：全成功后清掉；部分完成/失败/取消保留，
            // 重试补下时仍要合并旧清单
            val finished = _downloadTasks.value.firstOrNull { it.id == taskId }
            if (finished?.status == DownloadStatus.COMPLETED &&
                finished.errorMessage.isNullOrBlank()
            ) {
                mergeHistoryTaskIds.remove(taskId)
            }
            if (activeJobs.isEmpty()) {
                DownloadKeepAliveService.stop(getApplication<Application>())
            }
        }
    }

    /** 速度/ETA 文案，如「1.2 MB/s · 约 30 秒」。算不出返回 null。 */
    private fun formatSpeedEta(speed: Long, etaSeconds: Long?): String? {
        if (speed <= 0) return null
        val speedText = when {
            speed >= 1024 * 1024 -> String.format("%.1f MB/s", speed / 1048576.0)
            speed >= 1024 -> String.format("%.0f KB/s", speed / 1024.0)
            else -> "$speed B/s"
        }
        return if (etaSeconds != null && etaSeconds > 0) {
            val etaText = if (etaSeconds >= 60) "约 ${etaSeconds / 60} 分 ${etaSeconds % 60} 秒"
            else "约 $etaSeconds 秒"
            "$speedText · $etaText"
        } else speedText
    }

    /** 异步删除一条持久化任务记录（带轮次守卫；IO，不阻塞主线程）。 */
    private fun deletePendingTask(taskId: String, pendingStatus: String? = null) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (pendingStatus != null) {
                    pendingTaskDao.deleteByIdAndStatus(taskId, pendingStatus)
                } else {
                    pendingTaskDao.deleteById(taskId)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("MainVM", "Delete pending task failed: ${e.message}")
            }
        }
    }

    /** 返回是否受理（通知重试动作据此给反馈）。 */
    fun retryDownload(taskId: String): Boolean {
        // 取消中卡住时的出口：先强制落已取消（旧 job 已发取消，
        // 同作品串行锁保证新一轮不会与旧 job 共写 .part），再重试。
        if (_downloadTasks.value.firstOrNull { it.id == taskId }?.status ==
            DownloadStatus.CANCELLING
        ) {
            cancelDownload(taskId)
        }
        // 状态守卫 + 原子迁移（审查 13）：只有失败/已取消/已暂停/部分完成
        // 能重试；下载中/排队中连点重试直接忽略，防同任务双跑。
        if (activeJobs.containsKey(taskId)) return false
        var accepted: DownloadTask? = null
        var previousStatus: DownloadStatus? = null
        var previousError: String? = null
        _downloadTasks.update { tasks ->
            val task = tasks.firstOrNull { it.id == taskId }
            val retryable = task != null && (
                task.status == DownloadStatus.FAILED ||
                    task.status == DownloadStatus.CANCELLED ||
                    task.status == DownloadStatus.PAUSED ||
                    (task.status == DownloadStatus.COMPLETED && !task.errorMessage.isNullOrBlank())
                )
            if (!retryable) {
                accepted = null
                previousStatus = null
                previousError = null
                tasks
            } else {
                previousStatus = task!!.status
                previousError = task.errorMessage
                val retried = task!!.copy(
                    status = DownloadStatus.PENDING,
                    progress = 0f,
                    completedFiles = 0,
                    downloadedFiles = emptyList(),
                    retryCount = task.retryCount + 1,
                    errorMessage = null,
                    speedBytesPerSec = 0,
                    etaSeconds = null,
                )
                accepted = retried
                listOf(retried) + tasks.filter { it.id != taskId }
            }
        }
        val task = accepted ?: return false
        // 继续暂停任务：清暂停登记，新一轮 pending 会覆盖 PAUSED 记录
        pausedTaskIds.remove(taskId)
        // 重试不重复计入统计：先把上一次结果（失败/部分完成的成功）撤掉，
        // 这次跑完再按新结果计一次。totalDownloads 同理减一后由收尾重新加。
        when (previousStatus) {
            DownloadStatus.FAILED -> updateStats {
                it.copy(
                    totalDownloads = (it.totalDownloads - 1).coerceAtLeast(0),
                    failedDownloads = (it.failedDownloads - 1).coerceAtLeast(0),
                )
            }
            DownloadStatus.COMPLETED -> updateStats {
                it.copy(
                    totalDownloads = (it.totalDownloads - 1).coerceAtLeast(0),
                    successDownloads = (it.successDownloads - 1).coerceAtLeast(0),
                )
            }
            else -> Unit
        }
        // 链接过期/画质不可用：旧下载地址再下必然再失败，先按原分享
        // 链接重新解析拿新地址再下。子集下载（选了几张）不重解析——
        // 新解析是全集，会把用户选的子集换掉；无原链接/非 http 同理直下。
        val failure = classifyDownloadFailure(previousError)
        val canReparse = previousStatus == DownloadStatus.FAILED &&
            failure.shouldReparse &&
            task.originalUrl.contains("http") &&
            !mergeHistoryTaskIds.containsKey(taskId)
        if (canReparse) {
            reparseThenDownload(task)
        } else {
            performDownload(taskId, task.contentInfo, task.originalUrl, task.kind)
        }
        return true
    }

    /**
     * 重试前重新解析：任务保持 PENDING，解析拿到新 ContentInfo 后
     * 换进任务再走 performDownload；解析失败/超时/拿不到信息则回退
     * 旧地址直下（用户点了重试，总要给一次真实尝试），日志留痕。
     * job 登记进 activeJobs：重解析期间点取消/删除与下载中同语义，
     * 不会出现「已取消后解析完成又自己开始下」。
     */
    private fun reparseThenDownload(task: DownloadTask) {
        val taskId = task.id
        LogStore.i("dl", "重试前重新解析: ${task.contentInfo.title}（${task.originalUrl.take(80)}）")
        val job = viewModelScope.launch(Dispatchers.IO) {
            val fresh = try {
                withTimeout(PARSE_TIMEOUT_MS) {
                    val id = repository.extractVideoId(task.originalUrl)
                    if (id != null) {
                        repository.getContentInfo(getApplication<Application>(), id)
                    } else null
                }
            } catch (e: TimeoutCancellationException) {
                // 必须排在 CancellationException 之前（子类）：超时是
                // 解析失败回退旧地址，不是用户取消，吞成取消任务会
                // 永远停在 PENDING
                LogStore.w("dl", "重试重新解析超时，回退旧地址")
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogStore.w("dl", "重试重新解析失败，回退旧地址: ${e.message}")
                null
            }
            // 取消/删除后任务已不在 PENDING，不许再起下载
            val current = _downloadTasks.value.firstOrNull { it.id == taskId }
            if (current == null || current.status != DownloadStatus.PENDING) return@launch
            val info = fresh?.takeIf { it.id == task.contentInfo.id }
            if (info != null) {
                updateTask(taskId) {
                    it.copy(
                        contentInfo = info,
                        totalFiles = when (info) {
                            is ContentInfo.ImageCollection ->
                                if (task.kind == DownloadKind.CONTENT) {
                                    info.imageUrls.size.coerceAtLeast(1)
                                } else 1
                            is ContentInfo.Video -> 1
                        },
                    )
                }
                performDownload(taskId, info, task.originalUrl, task.kind)
            } else {
                if (fresh != null) {
                    LogStore.w("dl", "重试重新解析作品 id 不一致，回退旧地址")
                }
                performDownload(taskId, task.contentInfo, task.originalUrl, task.kind)
            }
        }
        activeJobs[taskId] = job
        job.invokeOnCompletion { cause ->
            // performDownload 已登记新 job 时句柄已被替换，只摘自己的
            activeJobs.remove(taskId, job)
            if (cause is CancellationException) {
                updateTask(taskId) {
                    if (it.status == DownloadStatus.CANCELLING) {
                        it.copy(status = DownloadStatus.CANCELLED)
                    } else it
                }
            }
        }
    }

    /**
     * 一键重试全部失败任务（含部分完成）。逐条走 [retryDownload]
     * 同一守卫与分类策略（过期先重解析），并发由下载门控制，
     * 不会一口气全挤上线。返回实际受理条数。
     */
    fun retryAllFailed(): Int {
        val ids = _downloadTasks.value
            .filter {
                it.status == DownloadStatus.FAILED ||
                    (it.status == DownloadStatus.COMPLETED &&
                        !it.errorMessage.isNullOrBlank())
            }
            .map { it.id }
        return ids.count { retryDownload(it) }
    }

    /** 返回是否受理（通知取消动作据此给反馈）。 */
    fun cancelDownload(taskId: String): Boolean {
        val current = _downloadTasks.value.firstOrNull { it.id == taskId }
            ?: return false
        // 已在取消中再点取消 = 强制出口：job 可能卡在不可中断段
        // （转码等），不能让任务永远停在 CANCELLING 无按钮可点。
        // 旧 job 已收到取消；摘除句柄后可重试，同作品串行锁保证
        // 新一轮等旧 job 真正退出临界区才碰 .part/状态文件。
        if (current.status == DownloadStatus.CANCELLING) {
            activeJobs.remove(taskId)?.cancel()
            pausedTaskIds.remove(taskId)
            updateTask(taskId) {
                it.copy(
                    status = DownloadStatus.CANCELLED,
                    speedBytesPerSec = 0, etaSeconds = null,
                )
            }
            notificationHelper.cancel(taskId)
            return true
        }
        if (current.status != DownloadStatus.PENDING &&
            current.status != DownloadStatus.DOWNLOADING &&
            current.status != DownloadStatus.PAUSED
        ) {
            return false
        }
        // 取消暂停任务：清暂停登记与待恢复记录，不再提示恢复
        val wasPaused = pausedTaskIds.remove(taskId) != null ||
            current.status == DownloadStatus.PAUSED
        val job = activeJobs[taskId]
        if (job == null) {
            // 没有活跃 job（暂停/排队记录残留等）：直接落取消态
            updateTask(taskId) { it.copy(status = DownloadStatus.CANCELLED) }
            if (wasPaused) deletePendingTask(taskId)
            notificationHelper.cancel(taskId)
            return true
        }
        // 先置「取消中」再取消（审查 13）：句柄不摘除，job 结束回调
        // 落到 CANCELLED；期间再点取消走上面的强制出口。
        updateTask(taskId) { it.copy(status = DownloadStatus.CANCELLING) }
        job.cancel()
        notificationHelper.cancel(taskId)
        return true
    }

    /**
     * 暂停（审查 25）：取消 job 但保留断点文件与 PAUSED 态，继续时续传。
     * 同时把 pending 记录改成 PAUSED 落盘：进程被杀后重启能提示恢复，
     * 不再随 job 收尾删记录而静默消失。登记必须在 cancel 之前，
     * 收尾回调靠它跳过删记录。
     */
    fun pauseDownload(taskId: String) {
        val job = activeJobs[taskId] ?: return
        val task = _downloadTasks.value.firstOrNull { it.id == taskId } ?: return
        if (task.status != DownloadStatus.DOWNLOADING &&
            task.status != DownloadStatus.PENDING
        ) {
            return
        }
        pausedTaskIds[taskId] = true
        updateTask(taskId) {
            it.copy(status = DownloadStatus.PAUSED, speedBytesPerSec = 0, etaSeconds = null)
        }
        val token = pendingStatusByTask[taskId]?.substringAfter(":", taskId)
            ?: taskId
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                pendingTaskDao.insert(
                    PendingTaskEntity(
                        id = taskId,
                        title = task.contentInfo.title,
                        contentId = task.contentInfo.id,
                        contentType = task.type.name,
                        originalUrl = task.originalUrl,
                        statusName = "PAUSED:$token",
                        createdAt = System.currentTimeMillis(),
                    )
                )
            }.onFailure {
                Log.w("MainVM", "Persist paused task failed: ${it.message}")
            }
        }
        job.cancel()
        notificationHelper.cancel(taskId)
    }

    fun removeTask(taskId: String) {
        // 先从列表摘除再取消：收尾回调 updateTask 对不存在的任务无操作，
        // 不会把已删除任务的状态又写回来。暂停登记先清，收尾才会删
        // pending；无 job（暂停态）时这里直接删待恢复记录。
        pausedTaskIds.remove(taskId)
        mergeHistoryTaskIds.remove(taskId)
        _downloadTasks.update { tasks -> tasks.filter { it.id != taskId } }
        activeJobs[taskId]?.cancel()
        notificationHelper.cancel(taskId)
        // pending 由 job 收尾按轮次删除；无 job 时这里兜底删
        if (!activeJobs.containsKey(taskId)) deletePendingTask(taskId)
    }

    fun clearCompletedTasks() {
        // 部分完成（COMPLETED 带 errorMessage）是补下入口，清空已完成
        // 时保留；只清真正全下完的，否则失败的那几张再没处重试
        var removedIds = emptyList<String>()
        _downloadTasks.update { tasks ->
            removedIds = tasks.filter {
                it.status == DownloadStatus.COMPLETED && it.errorMessage.isNullOrBlank()
            }.map { it.id }
            tasks.filter {
                it.status != DownloadStatus.COMPLETED || !it.errorMessage.isNullOrBlank()
            }
        }
        removedIds.forEach { mergeHistoryTaskIds.remove(it) }
    }


    // 任务列表的读-改-写一律走 update{} 原子更新：图集 4 线程同时回调
    // addDownloadedFile 时，旧写法 _downloadTasks.value = value.map{...}
    // 会互相覆盖，丢计数/丢文件条目。_stats 同理。
    private fun addTask(task: DownloadTask) {
        // 新任务插顶部：追加到末尾时点完下载新任务排在最下面看不见，
        // 不确定开始没有。置顶后配合 MainScreen 滚动定位，下载开始立即可见。
        _downloadTasks.update { listOf(task) + it }
    }

    private fun updateTask(taskId: String, transform: (DownloadTask) -> DownloadTask) {
        _downloadTasks.update { tasks -> tasks.map { if (it.id == taskId) transform(it) else it } }
    }

    private fun updateTaskProgress(taskId: String, progress: Float) {
        updateTask(taskId) { it.copy(progress = progress.coerceIn(0f, 1f)) }
    }

    private fun updateTaskStatus(taskId: String, status: DownloadStatus, progress: Float? = null, error: String? = null) {
        updateTask(taskId) { it.copy(status = status, progress = progress ?: it.progress, errorMessage = error) }
    }

    private fun addDownloadedFile(taskId: String, filePath: String) {
        updateTask(taskId) { it.copy(downloadedFiles = it.downloadedFiles + filePath, completedFiles = it.completedFiles + 1) }
    }

    fun clearSuccessMessage() {
        _uiState.value = _uiState.value.copy(successMessage = null, successMessageLong = false)
    }
    fun clearError() { _uiState.value = _uiState.value.copy(error = null) }

    override fun onCleared() {
        com.zz.douyin.XposedServiceBridge.removeListener(moduleBridgeListener)
        super.onCleared()
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
    }
}

data class MainUiState(
    val inputUrl: String = "",
    val isLoading: Boolean = false,
    val contentInfo: ContentInfo? = null,
    val contentType: ContentType? = null,
    /** [contentInfo] 解析时绑定的链接快照；输入改动与它不一致时预览失效。 */
    val parsedUrl: String? = null,
    /** 剪贴板里的新链接（用户编辑中未自动覆盖，等待用户决定是否使用）。 */
    val clipboardCandidate: String? = null,
    /** 检测到多条链接待确认（审查 22）：非空时弹批量下载确认。 */
    val multiLinkPrompt: List<String>? = null,
    /** 所选画质档位下标（审查 23），对应 candidateUrls。 */
    val selectedQualityIndex: Int = 0,
    /** 各档探测到的大小（字节），null/缺失 = 未知。 */
    val qualitySizes: Map<Int, Long?> = emptyMap(),
    /** 已下载过且文件还在的首个文件（审查 26），非空时预览区提示。 */
    val alreadyDownloadedFile: String? = null,
    val error: MainError? = null,
    /** 解析失败手动上报进行中（弹窗按钮置灰防连点）。 */
    val isReportingParseFailure: Boolean = false,
    /** 当前这条解析失败已手动上报成功（弹窗关闭、错误条不再给上报入口）。 */
    val parseFailureReported: Boolean = false,
    val successMessage: String? = null,
    /** successMessage 是否用 long 时长 toast（移动网络警告等要看清的）。 */
    val successMessageLong: Boolean = false,
    /** 批量解析进度文案（如「批量解析中，已加入 2/5」），非空时解析卡下常驻显示。 */
    val batchProgress: String? = null,
    /** 批量解析失败保留的链接：非空时界面给「重试失败链接/放弃」入口。 */
    val batchFailedUrls: List<String> = emptyList()
)

/** 上次中断的下载（恢复入口用）：标题 + 原链接，原链接可能为空（老记录）。 */
data class InterruptedTask(
    val id: String = "",
    val title: String,
    val originalUrl: String,
    /** 上次是用户主动暂停后进程被杀（界面可标注「已暂停」）。 */
    val wasPaused: Boolean = false,
)

data class DownloadStats(
    val totalDownloads: Int = 0,
    val successDownloads: Int = 0,
    val failedDownloads: Int = 0
)
