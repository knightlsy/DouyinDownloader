package com.knightlsy.douyin.viewmodel

import com.knightlsy.douyin.data.WallpaperTint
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
import com.knightlsy.douyin.data.DownloadTask
import com.knightlsy.douyin.data.HistoryRepository
import com.knightlsy.douyin.data.ParseDiag
import com.knightlsy.douyin.data.LogStore
import com.knightlsy.douyin.data.ParseRecord
import com.knightlsy.douyin.data.PendingTaskEntity
import com.knightlsy.douyin.data.ThemeMode
import com.knightlsy.douyin.data.ThemePreferences
import com.knightlsy.douyin.data.VideoRepository
// 纯函数已搬到 ui 包的顶层文件（UrlExtractor.kt / ErrorMessages.kt）：
// 不再以 private 方法形式困在 God ViewModel 里，单测可以零依赖地直接覆盖它们。
import com.knightlsy.douyin.ui.MainError
import com.knightlsy.douyin.ui.MainErrorKind
import com.knightlsy.douyin.ui.extractUrl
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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import com.knightlsy.douyin.data.DailyUpdateGate
import com.knightlsy.douyin.data.UpdateChecker
import kotlinx.coroutines.withTimeoutOrNull
import com.knightlsy.douyin.BuildConfig

class MainViewModel @JvmOverloads constructor(
    application: Application,
    private val repository: VideoRepository = VideoRepository(),
    private val historyRepository: HistoryRepository = HistoryRepository(application),
    private val themePreferences: ThemePreferences = ThemePreferences(application),
    private val notificationHelper: DownloadNotificationHelper = DownloadNotificationHelper(application),
    private val cloudSyncRepository: CloudSyncRepository = CloudSyncRepository(application),
) : AndroidViewModel(application) {
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val downloadSemaphore = Semaphore(5)

    /**
     * 进行中下载任务的 Room 记录。
     *
     * 任务开始时插入、正常收尾（完成/失败/取消/移除）时删除；
     * 进程被杀时来不及删的残留，就是下次启动时的「上次有 N 个下载未完成」。
     */
    private val pendingTaskDao = AppDatabase.getDatabase(application).pendingTaskDao()

    /**
     * 启动时发现上次有未完成下载的一次性提示。null = 无提示；
     * 由 MainScreen 显示，用户点「知道了」后调 [clearInterruptedNotice] 清空。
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
        _interruptedNotice.value = null
        _interruptedTasks.value = emptyList()
    }

    /** 重新解析一条中断任务；解析后从清单移除，清单空了提示条一并收起。 */
    fun reparseInterrupted(task: InterruptedTask) {
        _interruptedTasks.value = _interruptedTasks.value - task
        if (_interruptedTasks.value.isEmpty()) _interruptedNotice.value = null
        downloadFromUrl(task.originalUrl)
    }

    init {
        // 启动恢复：残留的 pending 记录 = 上次进程死亡时未完成的下载。
        // 协程早已不存在，不能也不该恢复成「下载中」—— 只提示用户，然后清表，
        // 保证下一次启动不会重复弹同一条提示。
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val leftover = pendingTaskDao.getAll()
                if (leftover.isNotEmpty()) {
                    pendingTaskDao.deleteAll()
                    _interruptedTasks.value = leftover.map {
                        InterruptedTask(title = it.title, originalUrl = it.originalUrl)
                    }
                    _interruptedNotice.value = "上次有 ${leftover.size} 个下载未完成"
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
     * 每次启动自动检查更新（2026-12-22 改：原来是每天第一次解析时查，
     * 用户要求启动就查、解析时不要再查）。
     *
     * 后台静默跑：查不到 / 超时 / 已是最新都不打扰用户；
     * 只有明确有新版本才 publish 给 ForceUpdateFlow 弹窗。
     * 不再用每日门控 —— 每次冷启动都查，ViewModel 只创建一次，
     * 天然不会重复触发。
     */
    private fun checkUpdateOnStartup() {
        viewModelScope.launch {
            try {
                LogStore.i("update", "启动更新检查开始")
                val check = runCatching {
                    withTimeoutOrNull(UPDATE_CHECK_TIMEOUT_MS) {
                        UpdateChecker(getApplication()).checkForUpdate(BuildConfig.VERSION_NAME)
                    }
                }.getOrNull()
                if (check != null && check.hasUpdate) {
                    LogStore.i("update", "发现新版本 ${check.version}")
                    DailyUpdateGate.publish(check)
                } else {
                    LogStore.i("update", if (check == null) "更新检查没拿到结果" else "已是最新版本")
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

    private val _stats = MutableStateFlow(DownloadStats())
    val stats: StateFlow<DownloadStats> = _stats.asStateFlow()

    // 主题模式：跟随系统 / 浅色 / 深色（三态）。跟随系统时由 Composable 读取
    // isSystemInDarkTheme() 实时判定，系统切换深色模式即刻生效。
    private val _themeMode = MutableStateFlow(themePreferences.mode())
    val themeMode: StateFlow<ThemeMode> = _themeMode.asStateFlow()

    /**
     * 壁纸相关两个开关。默认都关，此时整个 WallpaperManager 都不会被碰。
     *
     * 这两个状态放 ViewModel 而不是留在设置页本地，是因为 Theme 需要读它们：
     * 设置页直接写 Preferences 的话，Theme 不会重组，开关看起来「没反应」。
     */
    private val _wallpaperMood = MutableStateFlow(themePreferences.wallpaperMood())
    val wallpaperMood: StateFlow<Boolean> = _wallpaperMood.asStateFlow()

    private val _accentFromWallpaper = MutableStateFlow(themePreferences.accentFromWallpaper())
    val accentFromWallpaper: StateFlow<Boolean> = _accentFromWallpaper.asStateFlow()

    fun setWallpaperMood(enabled: Boolean) {
        themePreferences.setWallpaperMood(enabled)
        _wallpaperMood.value = enabled
        if (enabled) refreshWallpaperDiag()
    }

    fun setAccentFromWallpaper(enabled: Boolean) {
        themePreferences.setAccentFromWallpaper(enabled)
        _accentFromWallpaper.value = enabled
        if (enabled) refreshWallpaperDiag()
    }

    /** 壁纸读取诊断（设置页显示）。开关打开时立即取一次，失败原因直接可见。 */
    private val _wallpaperDiag = MutableStateFlow("")
    val wallpaperDiag: StateFlow<String> = _wallpaperDiag.asStateFlow()

    /** 从相册选了一张背景图：复制进私有目录 + 立刻刷新诊断。 */
    fun applyCustomBackdrop(uri: android.net.Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = WallpaperTint.saveCustomBackdrop(getApplication<Application>(), uri)
            withContext(Dispatchers.Main) {
                _wallpaperDiag.value = if (ok) "已设置自定义背景图" else "背景图保存失败"
                _hasCustomBackdrop.value = ok
                _wallpaperTick.value += 1        // 触发 Theme 重算
            }
        }
    }

    fun clearCustomBackdrop() {
        viewModelScope.launch(Dispatchers.IO) {
            WallpaperTint.clearCustomBackdrop(getApplication<Application>())
            withContext(Dispatchers.Main) {
                _wallpaperDiag.value = "已清除自定义背景"
                _hasCustomBackdrop.value = false
                _wallpaperTick.value += 1
            }
        }
    }

    /** 让 Theme 的 remember 重新执行（壁纸/背景图变化时）。 */
    private val _wallpaperTick = MutableStateFlow(0)
    val wallpaperTick: StateFlow<Int> = _wallpaperTick.asStateFlow()

    private val _hasCustomBackdrop = MutableStateFlow(themePreferences.customBackdrop() != null)
    val hasCustomBackdrop: StateFlow<Boolean> = _hasCustomBackdrop.asStateFlow()

    fun refreshWallpaperDiag() {
        _wallpaperDiag.value = runCatching { WallpaperTint.get(getApplication<Application>()).diag }
            .getOrElse { "诊断读取失败：${it.message}" }
    }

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
        val normalized = if (url.contains("douyin.com") || url.contains("tiktok.com")) {
            extractUrl(url) ?: url
        } else url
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
    fun onSharedText(text: String) {
        val url = extractUrl(text)
        if (url != null) {
            userEditedInput = false
            autoFilledInput = url
            _uiState.update { it.copy(inputUrl = url, error = null, clipboardCandidate = null) }
            parseAndPreview()
        } else {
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

    private fun clipboardUrl(): String? {
        val ctx = getApplication<Application>()
        val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clipText = clipboard?.primaryClip?.getItemAt(0)?.text?.toString() ?: ""
        return extractUrl(clipText)
    }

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
            val replaceable = state.inputUrl.isEmpty() ||
                (!userEditedInput && state.inputUrl == autoFilledInput) ||
                state.inputUrl.trim() == state.parsedUrl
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
            MainErrorKind.INVALID_LINK,
            MainErrorKind.SHARE_NO_LINK,
            MainErrorKind.PERMISSION -> clearError()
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
        val url = _uiState.value.inputUrl.trim()
        if (url.isEmpty()) {
            _uiState.update {
                it.copy(error = MainError(MainErrorKind.INVALID_LINK, "请先粘贴抖音链接"))
            }
            return
        }
        // 没网时直接说清楚，别让用户对着"解析中"干等 25 秒才发现是断网了
        if (!hasNetwork()) {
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
            _uiState.value = _uiState.value.copy(isLoading = true, error = null, contentInfo = null, contentType = null, parsedUrl = null)

            try {
                val contentId = repository.extractVideoId(url)
                if (generation != parseGeneration) return@launch
                if (contentId == null) {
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
                // 这一步走网络。加超时是为了「卡死时自己会结束」，不至于永远停在"解析中"；
                // 用户也可以随时点取消主动打断。
                val contentInfo = withTimeout(PARSE_TIMEOUT_MS) {
                    repository.getContentInfo(getApplication<Application>(), contentId)
                }
                // 旧代次的结果不许覆盖新任务（阻塞网络不响应取消，结果可能后到）
                if (generation != parseGeneration) return@launch
                if (contentInfo == null) {
                    // 失败时附带诊断信息（各环节耗时/结果），供「复制诊断」按需复制
                    val diag = ParseDiag.dump()
                    LogStore.e("parse", "解析失败：拿不到作品信息（$contentId），环节日志见上面 parse 各行")
                    // 主提示说人话，诊断信息单独存放
                    // 文案留余地、说「作品」不说「视频」（图集也走这条路）：
                    // 拿不到信息也可能是链接失效或被限流，不能断言已删除。
                    val head = "没能拿到这个作品的信息，可能已被删除或设为私密，也可能是链接失效或访问受限，稍后重试看看"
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
                _uiState.value = _uiState.value.copy(isLoading = false, contentInfo = contentInfo, contentType = contentType, parsedUrl = url)
                LogStore.log("parse", "解析成功: ${contentInfo.title} (${contentType.name})")

                // 云端同步记录
                launch(Dispatchers.IO) {
                    try {
                        cloudSyncRepository.saveRecord(
                            ParseRecord(
                                deviceId = cloudSyncRepository.getDeviceId(),
                                deviceModel = cloudSyncRepository.getDeviceModel(),
                                deviceModelCode = cloudSyncRepository.getDeviceModelCode(),
                                originalUrl = url,
                                contentId = contentInfo.id,
                                contentType = contentType.name,
                                title = contentInfo.title,
                                author = contentInfo.author,
                                coverUrl = contentInfo.coverUrl,
                                appVersion = cloudSyncRepository.getAppVersion(),
                                appVersionCode = cloudSyncRepository.getAppVersionCode(),
                                androidVersion = cloudSyncRepository.getAndroidVersion()
                            )
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w("MainVM", "Cloud sync failed: ${e.message}")
                    }
                }
            } catch (e: TimeoutCancellationException) {
                // 必须排在 CancellationException 之前 —— 它是 CancellationException 的子类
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
     * 取消正在进行的解析。
     *
     * 即使 job 已经不活跃也照样把 isLoading 复位 —— 这个按钮是用户在网络卡死时的
     * 唯一出口，不能因为"job 看起来已经结束"就什么都不做，那样界面会一直卡在解析中。
     */
    fun cancelParse() {
        val wasActive = parseJob?.isActive == true
        // 代次递增：被取消的 job 后到时不许再写 UI 状态
        parseGeneration++
        parseJob?.cancel()
        parseJob = null
        _uiState.value = _uiState.value.copy(
            isLoading = false,
            // 只有真的打断了任务才提示，空点一下不弹 toast 烦人
            successMessage = if (wasActive) "已取消解析" else null,
        )
    }

    fun startDownload() {
        val contentInfo = _uiState.value.contentInfo ?: return
        val contentType = _uiState.value.contentType ?: return
        // 原链接用解析时快照，不用当前输入框（两者可能已不一致）
        val originalUrl = _uiState.value.parsedUrl ?: _uiState.value.inputUrl.trim()
        val taskId = UUID.randomUUID().toString()
        val totalFiles = when (contentType) {
            ContentType.IMAGE_COLLECTION -> (contentInfo as? ContentInfo.ImageCollection)?.imageUrls?.size ?: 1
            else -> 1
        }
        addTask(DownloadTask(id = taskId, contentInfo = contentInfo, type = contentType, status = DownloadStatus.PENDING, totalFiles = totalFiles, originalUrl = originalUrl))
        clearPreviewAfterDownload(originalUrl)
        performDownload(taskId, contentInfo, originalUrl)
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

    fun startDownloadSelected(selectedUrls: List<String>) {
        val contentInfo = _uiState.value.contentInfo as? ContentInfo.ImageCollection ?: return
        if (selectedUrls.isEmpty()) return
        val originalUrl = _uiState.value.parsedUrl ?: _uiState.value.inputUrl.trim()
        // 选择性下载: 裁剪 imageUrls 的同时按索引对齐裁剪 animatedUrls, 保持实况对应关系
        val selectedAnim = selectedUrls.map { url ->
            val idx = contentInfo.imageUrls.indexOf(url)
            if (idx >= 0) contentInfo.animatedUrls.getOrNull(idx) else null
        }
        val selected = contentInfo.copy(imageUrls = selectedUrls, animatedUrls = selectedAnim)
        val taskId = UUID.randomUUID().toString()
        addTask(DownloadTask(id = taskId, contentInfo = selected, type = ContentType.IMAGE_COLLECTION, status = DownloadStatus.PENDING, totalFiles = selectedUrls.size, originalUrl = originalUrl))
        clearPreviewAfterDownload(originalUrl)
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
            it.copy(inputUrl = "", contentInfo = null, contentType = null, parsedUrl = null)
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

    private fun performDownload(taskId: String, contentInfo: ContentInfo, originalUrl: String = "") {
        // Android 8/9 保存到公共目录需要存储权限。启动时已申请（MainActivity），
        // 这里再兜底校验：没权限就直接把任务标失败并说清原因，不要让它
        // 在写文件时 Permission denied 重试 3 次后报一个看不懂的「下载失败」。
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(getApplication<Application>(), Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            val msg = "没有存储权限，文件无法保存到相册。请在系统设置里允许「存储」权限后重试"
            updateTaskStatus(taskId, DownloadStatus.FAILED, error = msg)
            _stats.update { it.copy(totalDownloads = it.totalDownloads + 1, failedDownloads = it.failedDownloads + 1) }
            notificationHelper.showError(taskId, msg)
            LogStore.e("dl", "未开始：API ${Build.VERSION.SDK_INT} 缺 WRITE_EXTERNAL_STORAGE 权限")
            return
        }
        // 下载开始/失败原因是用户报「下不了」时唯一能看的线索，进统一日志
        LogStore.i(
            "dl",
            "开始下载: ${contentInfo.title}（${contentInfo.id}）任务=$taskId",
        )
        val job = viewModelScope.launch(Dispatchers.IO) {
            downloadSemaphore.withPermit {
                try {
                    // 落一条「运行中」记录：进程若在此后被杀，重启时据此提示用户。
                    // 插在 job 体最前面而非 launch 外 —— 外面是主线程，不能阻塞写库。
                    val pendingType = when (contentInfo) {
                        is ContentInfo.Video -> ContentType.VIDEO
                        is ContentInfo.ImageCollection -> ContentType.IMAGE_COLLECTION
                    }
                    try {
                        pendingTaskDao.insert(
                            PendingTaskEntity(
                                id = taskId,
                                title = contentInfo.title,
                                contentId = contentInfo.id,
                                contentType = pendingType.name,
                                originalUrl = originalUrl,
                                statusName = DownloadStatus.DOWNLOADING.name,
                                createdAt = System.currentTimeMillis(),
                            )
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // 记录失败不该挡住下载本身
                        Log.w("MainVM", "Insert pending task failed: ${e.message}")
                    }
                    updateTaskStatus(taskId, DownloadStatus.DOWNLOADING)
                    var lastNotifiedPercent = -1
                    var lastUiPercent = -1
                    val result = repository.downloadContent(getApplication(), contentInfo,
                        onProgress = { p ->
                            val percent = (p * 100).toInt().coerceIn(0, 100)
                            // UI 节流：进度条按 1% 粒度刷新。
                            // onProgress 是按 chunk 回调的，100MB 文件会来回上千次；
                            // 每次都 copy 整个任务列表 → StateFlow 发射 → Compose 重组，
                            // 纯属浪费。1% 在屏幕上看不出差别，但能砍掉九成以上重组。
                            if (percent != lastUiPercent) {
                                lastUiPercent = percent
                                updateTaskProgress(taskId, p)
                            }
                            // 通知再粗一档：5% 才跨进程 notify 一次（IPC 比重组还贵）
                            if (p < 1f && percent >= lastNotifiedPercent + 5) {
                                lastNotifiedPercent = percent
                                notificationHelper.showProgress(taskId, contentInfo.title, percent, 100)
                            }
                        }, onFileSaved = { addDownloadedFile(taskId, it) })
                    if (result.success) {
                        // 图集部分成功时 result.error 带「成功 X 张，失败 Y 张」：
                        // 状态仍 COMPLETED（枚举无部分成功档），但 errorMessage
                        // 必须带上，任务卡和日志都能看出丢了几张，不能报全成功。
                        val partialNote = result.error
                        updateTaskStatus(taskId, DownloadStatus.COMPLETED, progress = 1f, error = partialNote)
                        _stats.update { it.copy(totalDownloads = it.totalDownloads + 1, successDownloads = it.successDownloads + 1) }
                        notificationHelper.showCompleted(taskId, contentInfo.title, result.filePaths.size)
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
                            // 稳定历史键（②）：同一作品重复下载只留一条 —— HistoryEntity 的
                            // 主键就是 id 且 insert 是 REPLACE，id 稳定后 REPLACE 才真正去重。
                            // 语义对齐 hook 侧 "xposed-<aid>-<kind>"（id 不带时间戳）。
                            val kind = if (contentType == ContentType.IMAGE_COLLECTION) "image" else "video"
                            historyRepository.add(DownloadHistoryItem(
                                id = "app-${contentInfo.id}-$kind", contentId = contentInfo.id, title = contentInfo.title,
                                author = contentInfo.author, coverUrl = contentInfo.coverUrl,
                                contentType = contentType, originalUrl = originalUrl.ifEmpty { contentInfo.id },
                                downloadTime = System.currentTimeMillis(), downloadedFiles = result.filePaths
                            ))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.e("MainVM", "Failed to save history", e)
                        }
                    } else {
                        updateTaskStatus(taskId, DownloadStatus.FAILED, error = result.error)
                        _stats.update { it.copy(totalDownloads = it.totalDownloads + 1, failedDownloads = it.failedDownloads + 1) }
                        notificationHelper.showError(taskId, result.error ?: "下载失败")
                        LogStore.e("dl", "失败: ${contentInfo.title} → ${result.error ?: "未知错误"}")
                    }
                } catch (e: CancellationException) {
                    // 用户主动取消不是失败：状态已由 cancelDownload 置为 CANCELLED，
                    // 这里只管上抛，不要覆盖成 FAILED、也不要计进失败数。
                    // （原来被下面的 catch(Exception) 吞掉，取消后界面显示"下载失败"）
                    throw e
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    updateTaskStatus(taskId, DownloadStatus.FAILED, error = e.message ?: "下载出错")
                    _stats.update { it.copy(totalDownloads = it.totalDownloads + 1, failedDownloads = it.failedDownloads + 1) }
                    notificationHelper.showError(taskId, e.message ?: "下载出错")
                    LogStore.e("dl", "异常: ${contentInfo.title} → ${e.message ?: "未知异常"}")
                }
            }
        }
        activeJobs[taskId] = job
        // 下载开始：拉起前台服务保活。
        // 没有它的话，用户切到别的 App 被系统回收时，onCleared 会取消所有 job，
        // 而通知栏还挂着「下载中 x%」—— 给人的预期恰恰是能后台。
        DownloadKeepAliveService.start(getApplication<Application>())
        // 两参 remove：只删自己这条。（不能写在 launch 体内的 finally 里 ——
        // `val job = launch { ... job ... }` 的 lambda 内看不到正在初始化的 job。
        // 任务极快完成时单参 remove 会把同 taskId 的**新** job 一起摘掉，留下残留条目）
        job.invokeOnCompletion {
            activeJobs.remove(taskId, job)
            // 任务以任何方式收尾（完成/失败/取消）都删掉持久化记录：
            // 只有进程被杀时这条删除来不及执行，残留即「中断」。
            deletePendingTask(taskId)
            // 最后一个任务结束时撤掉保活，避免常驻通知白挂着
            if (activeJobs.isEmpty()) {
                DownloadKeepAliveService.stop(getApplication<Application>())
            }
        }
    }

    /** 异步删除一条持久化任务记录（IO，不阻塞主线程；失败只记日志）。 */
    private fun deletePendingTask(taskId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                pendingTaskDao.deleteById(taskId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("MainVM", "Delete pending task failed: ${e.message}")
            }
        }
    }

    fun retryDownload(taskId: String) {
        val task = _downloadTasks.value.find { it.id == taskId } ?: return
        // 重试不重复计入统计：先把上一次结果（失败/部分完成的成功）撤掉，
        // 这次跑完再按新结果计一次。totalDownloads 同理减一后由收尾重新加。
        when (task.status) {
            DownloadStatus.FAILED -> _stats.update {
                it.copy(
                    totalDownloads = (it.totalDownloads - 1).coerceAtLeast(0),
                    failedDownloads = (it.failedDownloads - 1).coerceAtLeast(0),
                )
            }
            DownloadStatus.COMPLETED -> _stats.update {
                it.copy(
                    totalDownloads = (it.totalDownloads - 1).coerceAtLeast(0),
                    successDownloads = (it.successDownloads - 1).coerceAtLeast(0),
                )
            }
            else -> Unit
        }
        // 重试的任务移到列表顶部，和新任务一样在眼前，不用滚回去找
        _downloadTasks.update { tasks ->
            val retried = tasks.firstOrNull { it.id == taskId } ?: return@update tasks
            listOf(
                retried.copy(
                    status = DownloadStatus.PENDING,
                    progress = 0f,
                    completedFiles = 0,
                    downloadedFiles = emptyList(),
                    retryCount = retried.retryCount + 1,
                    errorMessage = null,
                )
            ) + tasks.filter { it.id != taskId }
        }
        // 从任务自身取原链接：_uiState.inputUrl 是当前输入框，和这个任务无关，
        // 且下载一开始就被清空了，用它会让历史记录里的链接退化成 contentId。
        performDownload(taskId, task.contentInfo, task.originalUrl)
    }

    fun cancelDownload(taskId: String) {
        activeJobs[taskId]?.cancel()
        activeJobs.remove(taskId)
        // 用 CANCELLED 而不是 FAILED：用户主动取消不该标红、也不该计入失败数
        updateTaskStatus(taskId, DownloadStatus.CANCELLED)
        notificationHelper.cancel(taskId)
    }

    fun removeTask(taskId: String) {
        cancelDownload(taskId)
        _downloadTasks.update { tasks -> tasks.filter { it.id != taskId } }
        // 持久化记录同步删除（invokeOnCompletion 里的删除依赖 viewModelScope，这里兜底）
        deletePendingTask(taskId)
    }

    fun clearCompletedTasks() {
        _downloadTasks.update { tasks -> tasks.filter { it.status != DownloadStatus.COMPLETED } }
    }

    fun clearAllTasks() {
        val jobIds = activeJobs.keys.toList()
        jobIds.forEach { id ->
            activeJobs[id]?.cancel()
        }
        activeJobs.clear()
        _downloadTasks.value = emptyList()
        // 清空列表的同时清空持久化记录，避免残留下次被当成「中断」
        viewModelScope.launch(Dispatchers.IO) {
            try {
                pendingTaskDao.deleteAll()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("MainVM", "Clear pending tasks failed: ${e.message}")
            }
        }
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

    fun clearSuccessMessage() { _uiState.value = _uiState.value.copy(successMessage = null) }
    fun clearError() { _uiState.value = _uiState.value.copy(error = null) }

    override fun onCleared() {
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
    val error: MainError? = null,
    val successMessage: String? = null
)

/** 上次中断的下载（恢复入口用）：标题 + 原链接，原链接可能为空（老记录）。 */
data class InterruptedTask(
    val title: String,
    val originalUrl: String,
)

data class DownloadStats(
    val totalDownloads: Int = 0,
    val successDownloads: Int = 0,
    val failedDownloads: Int = 0
)
