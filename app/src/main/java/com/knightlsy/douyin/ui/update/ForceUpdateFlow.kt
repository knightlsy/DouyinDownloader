package com.knightlsy.douyin.ui.update

import com.knightlsy.douyin.ui.components.AppToast

import android.content.Context
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.knightlsy.douyin.BuildConfig
import com.knightlsy.douyin.data.ApkUpdater
import com.knightlsy.douyin.data.DailyUpdateGate
import com.knightlsy.douyin.data.ReleaseNotes
import com.knightlsy.douyin.data.UpdateChecker
import com.knightlsy.douyin.data.UpdateResult
import com.knightlsy.douyin.ui.dialog.ForceUpdateDialog
import com.knightlsy.douyin.ui.dialog.UpdateLineUi
import com.knightlsy.douyin.ui.dialog.UpdateStage
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 系统下载器多久没有任何进展就判定它在这台机器上不工作。 */
private const val STALL_LIMIT_MS = 30_000L

/** 已校验安装包的复检键：路径+期望SHA+期望size+实际length/mtime 全对才跳过复检。 */
private data class VerifiedKey(
    val path: String,
    val sha256: String,
    val size: Long,
    val length: Long,
    val lastModified: Long,
)

/**
 * 强制更新整条链路：检测 → 测速 → 下载 → 校验 → 安装 → 弹窗。
 *
 * 为什么从 MainActivity 搬出来：这段状态机只依赖 context，不依赖 Activity
 * 本身；原来直接写在 setContent 里，把 Activity 文件撑到八百多行，而更新
 * 流程并不是 Activity 的职责。
 *
 * 安装三件套（startInstall / verifyThenInstall / fail）没有拆成独立类：
 * 它们闭包捕获 compose 状态（stage / pendingInstall / verifiedKey）和
 * rememberLauncherForActivityResult 的授权回跳，拆类必须改调用方式，
 * 那是重构而不是搬家，交给 CI 之外的专门改动更稳妥。
 *
 * 必须在主题内部调用 —— 全屏更新页要读 MaterialTheme.colorScheme。
 */
@Composable
fun ForceUpdateFlow(context: Context) {
    var showDialog by remember { mutableStateOf(false) }
    var updateResult by remember { mutableStateOf<UpdateResult?>(null) }
    var isRechecking by remember { mutableStateOf(false) }
    var stage by remember { mutableStateOf<UpdateStage>(UpdateStage.Idle) }
    var selectedLine by remember { mutableStateOf<String?>(null) }
    var selectedUrl by remember { mutableStateOf<String?>(null) }
    var downloadId by remember { mutableStateOf<Long?>(null) }
    // 本次会话里已经失败的线路，重试时排除，避免死循环选中同一条坏线
    var failedEndpoints by remember { mutableStateOf<Set<String>>(emptySet()) }
    // 测速选线 / 现成包校验的协程句柄，取消下载时要能停掉它。
    var updateJob by remember { mutableStateOf<Job?>(null) }
    // 更新页下载线路行：全部候选线路测速结果（与自动竞速同一集合）+ 手动选中（null = 自动）。
    var lineProbes by remember { mutableStateOf<List<UpdateChecker.LineProbe>>(emptyList()) }
    var probingLines by remember { mutableStateOf(false) }
    var selectedLineUrl by remember { mutableStateOf<String?>(null) }
    var lineProbeJob by remember { mutableStateOf<Job?>(null) }
    // 测速代次：旧测速被取消后 finally 不许清掉新一轮的 probingLines
    var lineProbeGen by remember { mutableStateOf(0) }
    val updateChecker = remember { UpdateChecker(context) }
    val apkUpdater = remember { ApkUpdater(context) }
    val scope = rememberCoroutineScope()

    // 等着用户去系统里授权「安装未知应用」的那个包。
    // 授权页会离开 App，回来必须能接着装 —— 不能重新下载几十兆。
    var pendingInstall by remember { mutableStateOf<File?>(null) }

    val installPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        // 不管用户点是、点否还是直接按返回键，这个回调都会来，
        // 所以不用管 resultCode，直接以 canInstall() 的实际结果为准。
        val f = pendingInstall
        pendingInstall = null
        if (f != null && f.exists()) {
            if (apkUpdater.canInstall()) {
                stage = UpdateStage.Installing
                val r = apkUpdater.performInstall(f)
                if (r.isFailure) {
                    stage = UpdateStage.Failed(
                        r.exceptionOrNull()?.message ?: "无法打开安装器"
                    )
                }
                // 拉起安装器 ≠ 装成功：用户可能在安装器里取消。
                // 失败计数/放行窗口等确认升级后（下次启动对账）再清。
            } else {
                // 用户没给权限：停在 NeedsPermission，再点按钮还能再跳一次授权
                stage = UpdateStage.NeedsPermission(f)
            }
        } else if (f != null) {
            stage = UpdateStage.Failed("安装包已被清理，请重新下载")
        }
    }

    // 已经校验通过的包。从授权页回来会再走一遍安装流程，
    // SHA256 要读几十兆，没必要重算。但跳过复检的键必须是
    // 路径 + 期望 SHA + 期望 size + 文件实际 length/mtime 全对：
    // 只认路径时，重新检查换了版本/元数据、或同路径文件被新下载
    // 覆盖，都会拿旧校验结论去装新文件。
    var verifiedKey by remember { mutableStateOf<VerifiedKey?>(null) }

    fun verifiedKeyOf(file: File, sha: String, size: Long) = VerifiedKey(
        path = file.absolutePath,
        sha256 = sha.lowercase(),
        size = size,
        length = file.length(),
        lastModified = file.lastModified(),
    )

    /** 线路失败：记入排除集、线路行标不可用、手动选中失效时回自动。 */
    fun markLineFailed(url: String?) {
        if (url.isNullOrBlank()) return
        failedEndpoints = failedEndpoints + url
        lineProbes = lineProbes.map {
            if (it.url == url) it.copy(latencyMs = null, speedKbps = null) else it
        }
        if (selectedLineUrl == url) selectedLineUrl = null
    }

    /** 打开更新页即测速全部线路，延迟直接显示在线路行上。 */
    fun startLineProbe(result: UpdateResult) {
        lineProbeJob?.cancel()
        lineProbeGen += 1
        val gen = lineProbeGen
        probingLines = true
        lineProbeJob = scope.launch {
            try {
                val probes = updateChecker.probeLines(result.downloadUrl, failedEndpoints)
                if (gen == lineProbeGen) lineProbes = probes
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (gen == lineProbeGen) lineProbes = emptyList()
            } finally {
                if (gen == lineProbeGen) probingLines = false
            }
        }
    }

    /** 选定线路后入队下载。 */
    fun beginDownload(url: String, label: String, version: String) {
        selectedUrl = url
        selectedLine = label
        val id = apkUpdater.startDownload(url, version)
        if (id == null) {
            markLineFailed(url)
            stage = UpdateStage.Failed("无法创建下载任务")
        } else {
            downloadId = id
            stage = UpdateStage.Downloading(0, "")
        }
    }

    /** 关闭更新页时停掉测速，避免关掉后还在后台探线路。 */
    fun closeUpdatePage() {
        lineProbeGen += 1
        lineProbeJob?.cancel()
        lineProbeJob = null
        probingLines = false
        showDialog = false
    }

    /**
     * 取消进行中的测速/下载并回 Idle。顺序不能换：
     * 先清 downloadId（轮询 LaunchedEffect 随 key 变化被取消，循环里的
     * 守卫也会拦下已在途的那一轮 query），再 remove 系统任务 ——
     * 否则轮询查到任务没了会报「下载任务丢失」，把主动取消误记成失败。
     */
    fun cancelActiveDownload() {
        val id = downloadId
        // 只在真下载阶段 remove：校验中/等授权时包已下完，remove 会把
        // 完整安装包一并删掉，用户下次还得重下几十兆。留着可复用。
        val activeDownload = stage is UpdateStage.Downloading ||
            stage is UpdateStage.Probing
        downloadId = null
        updateJob?.cancel()
        updateJob = null
        if (id != null && activeDownload) apkUpdater.cancelDownload(id)
        stage = UpdateStage.Idle
        selectedLine = null
    }

    // 安装器没有结果回调：拉起后 stage 停在 Installing。用户在系统安装器
    // 点取消回到 App 时靠 ON_RESUME 回落到 Idle，按钮可再点（包还在，
    // onUpdate 会走 findExisting 复用，不重新下载）。
    // 本项目 lifecycle 只有 2.6.2，没有 androidx.lifecycle.compose 的
    // LocalLifecycleOwner；context 是 MainActivity 本身（ComponentActivity
    // 即 LifecycleOwner），直接挂它的 lifecycle。DisposableEffect 只以
    // context 为 key，stage 经 rememberUpdatedState 读最新值 —— 若以
    // stage 为 key，Installing 时重挂观察者会立刻收到同步的 ON_RESUME，
    // 安装器还没打开就误回落。
    val currentStage by rememberUpdatedState(stage)
    // 门闩：只有「Installing 期间真的离开过前台（安装器盖上来）」后
    // 的 ON_RESUME 才回落。授权页返回那条路里，launcher 回调先于
    // ON_RESUME 把 stage 置成 Installing 并拉起安装器，紧接着的这次
    // ON_RESUME 不是用户取消安装，不能误回落+误弹 Toast。
    var pausedWhileInstalling by remember { mutableStateOf(false) }
    DisposableEffect(context) {
        val owner = context as? LifecycleOwner
        if (owner == null) {
            onDispose { }
        } else {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_PAUSE ->
                        if (currentStage is UpdateStage.Installing) {
                            pausedWhileInstalling = true
                        }
                    Lifecycle.Event.ON_RESUME -> {
                        if (currentStage is UpdateStage.Installing &&
                            pausedWhileInstalling
                        ) {
                            stage = UpdateStage.Idle
                            AppToast.show("安装未完成，可再次点击更新")
                        }
                        pausedWhileInstalling = false
                    }
                    else -> Unit
                }
            }
            owner.lifecycle.addObserver(observer)
            onDispose { owner.lifecycle.removeObserver(observer) }
        }
    }

    /**
     * 统一的安装入口。
     *
     * 有「安装未知应用」权限 → 直接拉起系统安装器。
     * 没有 → 停在授权引导页（NeedsPermission），由用户点「去授权」
     * 才跳系统授权页，不自动跳走；回来由 installPermLauncher 回调
     * 自动续上，或点「已授权，继续安装」（包还在，不重下）。
     */
    fun startInstall(file: File) {
        stage = UpdateStage.Installing
        val r = apkUpdater.install(file)
        val err = r.exceptionOrNull()
        when {
            err is ApkUpdater.NeedsInstallPermission -> {
                pendingInstall = file
                stage = UpdateStage.NeedsPermission(file)
            }
            r.isFailure -> stage = UpdateStage.Failed(
                err?.message ?: "无法打开安装器"
            )
            // 同上：安装器拉起成功不清计数，确认升级后对账清零
            else -> Unit
        }
    }

    /** 授权引导「去授权」：拉起系统授权页，回来自动续装。 */
    fun authorizeInstall() {
        val file = (stage as? UpdateStage.NeedsPermission)?.file ?: return
        pendingInstall = file
        val intent = apkUpdater.installPermissionIntent()
        val launched = intent != null && runCatching {
            installPermLauncher.launch(intent)
        }.isSuccess
        if (!launched) {
            // 这台机器没有授权页，只能让用户自己去系统设置里开
            apkUpdater.openInstallPermissionSettings()
            AppToast.show("请允许安装未知应用，回来后继续安装", long = true)
        }
    }

    /** 授权引导「已授权，继续安装」：以 canInstall() 实际结果为准。 */
    fun continueInstall() {
        val file = (stage as? UpdateStage.NeedsPermission)?.file ?: return
        if (apkUpdater.canInstall()) {
            pendingInstall = null
            startInstall(file)
        } else {
            AppToast.show("尚未授权")
        }
    }

    /**
     * 无 SHA 降级校验的收紧：解析安装包清单，包名必须与本应用一致，
     * 且版本不得降级（versionCode 必须大于当前），版本名与目标版本
     * 一致或 versionCode 已超过当前才放行。SHA 与 size 都缺失时
     * ApkUpdater.verify 只剩 PK 魔数一道关，镜像给错包/旧包也能过，
     * 这里补上身份与版本核对。解析失败一律拒绝。
     */
    fun archiveIdentityOk(file: File, targetVersion: String): Boolean {
        @Suppress("DEPRECATION")
        val info = runCatching {
            context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
        }.getOrNull() ?: return false
        if (info.packageName != context.packageName) return false
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            info.versionCode.toLong()
        }
        if (code <= BuildConfig.VERSION_CODE.toLong()) return false
        val name = ReleaseNotes.normalizeVersion(info.versionName ?: "")
        val target = ReleaseNotes.normalizeVersion(targetVersion)
        // 版本名不得低于目标版本（数值比较，缺段按 0）；高于目标
        // 说明服务端数据滞后、包更新，同样可装。
        return target.isBlank() ||
            (name.isNotBlank() && ReleaseNotes.compareVersions(name, target) >= 0)
    }

    /**
     * 校验 + 安装。返回 true 表示已进入安装流程（含"等用户授权"）。
     * 同一文件同一组期望元数据只校验一次（键见 verifiedKey），
     * 避免授权返回后重算 SHA256（要读几十兆）。
     */
    suspend fun verifyThenInstall(
        file: File,
        sha: String,
        size: Long,
        targetVersion: String,
    ): Boolean {
        if (verifiedKey == verifiedKeyOf(file, sha, size)) {
            startInstall(file)
            return true
        }
        stage = UpdateStage.Verifying
        return when (val v = withContext(Dispatchers.IO) { apkUpdater.verify(file, sha, size) }) {
            is ApkUpdater.VerifyResult.Verified -> {
                verifiedKey = verifiedKeyOf(file, sha, size)
                startInstall(file)
                true
            }
            is ApkUpdater.VerifyResult.Degraded -> {
                // 服务端没给 SHA：再核包名/版本，核不过按校验失败丢弃，
                // 不把身份不明的包交给安装器。SHA 与 size 双缺时这是
                // PK 魔数之外唯一的一道关。
                val identityOk = withContext(Dispatchers.IO) {
                    archiveIdentityOk(file, targetVersion)
                }
                if (!identityOk) {
                    withContext(Dispatchers.IO) { file.delete() }
                    verifiedKey = null
                    stage = UpdateStage.Failed("安装包校验未通过，已丢弃")
                    false
                } else {
                    AppToast.show(v.reason, long = true)
                    verifiedKey = verifiedKeyOf(file, sha, size)
                    startInstall(file)
                    true
                }
            }
            is ApkUpdater.VerifyResult.Rejected -> {
                withContext(Dispatchers.IO) { file.delete() }
                verifiedKey = null
                stage = UpdateStage.Failed(v.reason)
                false
            }
        }
    }


    /* 启动检查在 MainViewModel 里跑（每次冷启动查一次，解析时不再查），
     * 查完把结果 publish 到 DailyUpdateGate，这边只负责接住并弹窗。
     * AboutScreen 手动检查到新版本点「应用内下载更新」也走同一条 publish，
     * 复用这里的下载选线竞速 → 下载 → 校验 → 安装链路。
     *
     * 查不到、超时、已是最新 —— 那边都不会 publish，所以这里不弹。
     */
    LaunchedEffect(Unit) {
        DailyUpdateGate.pending.collect { result ->
            if (result == null) return@collect
            updateResult = result
            // 新一轮更新从干净状态开始，避免上一轮的失败态/线路残留串进来。
            stage = UpdateStage.Idle
            downloadId = null
            selectedLine = null
            isRechecking = false
            failedEndpoints = emptySet()
            lineProbes = emptyList()
            selectedLineUrl = null
            // 有更新即全屏强制提示，不可跳过：启动/手动一致，
            // 历史稍后/跳过/放行记录一律不生效。
            showDialog = true
            if (showDialog) startLineProbe(result)
            DailyUpdateGate.consume()
        }
    }

    // 下载进度轮询 → 校验 → 安装。
    //
    // 这里有三条退出路径，缺一条都可能导致用户被锁死：
    //   1. 正常下完 → 校验 → 安装
    //   2. 下载器完全不动（部分 ROM 不让写 Android/data）→ 30 秒后回退浏览器
    //   3. 校验不通过 → 排除这条线路 → 重试时换一条
    LaunchedEffect(downloadId) {
        val id = downloadId ?: return@LaunchedEffect
        val expectedSha = updateResult?.sha256.orEmpty()
        val expectedSize = updateResult?.size ?: 0L
        val version = updateResult?.version.orEmpty()
        val fallbackUrl = selectedUrl ?: updateResult?.downloadUrl.orEmpty()

        var lastBytes = -1L
        var stalledMs = 0L

        fun fail(message: String) {
            stage = UpdateStage.Failed(message)
        }

        while (true) {
            delay(500)
            // 取消竞态守卫：用户点了取消下载（downloadId 已清）后，
            // 这一轮不许再写 stage / 记失败 —— 取消不是失败。
            if (downloadId != id) break
            val st = apkUpdater.query(id)
            if (downloadId != id) break
            when (st) {
                is ApkUpdater.State.Running -> {
                    if (st.downloaded == lastBytes) {
                        stalledMs += 500L
                    } else {
                        stalledMs = 0L
                        lastBytes = st.downloaded
                    }
                    stage = UpdateStage.Downloading(
                        st.percent,
                        if (st.total > 0) {
                            "%.1f / %.1f MB".format(
                                st.downloaded / 1048576.0,
                                st.total / 1048576.0
                            )
                        } else {
                            "%.1f MB".format(st.downloaded / 1048576.0)
                        }
                    )
                    if (stalledMs >= STALL_LIMIT_MS) {
                        // 先停系统任务再走浏览器：不停的话它可能在后台
                        // 继续下完，与浏览器重复下载、文件互相覆盖
                        downloadId = null
                        apkUpdater.cancelDownload(id)
                        val opened = fallbackUrl.isNotBlank() &&
                            apkUpdater.openInBrowser(fallbackUrl)
                        stage = UpdateStage.FallbackToBrowser(
                            if (opened) {
                                "下载无进展，已用浏览器打开。本次未做完整性校验。"
                            } else {
                                "下载无进展，浏览器也打不开。可换线路重试应用内下载。"
                            }
                        )
                        break
                    }
                }

                is ApkUpdater.State.Ready -> {
                    val ok = verifyThenInstall(st.file, expectedSha, expectedSize, version)
                    if (!ok) {
                        // 这条线路给的包校验不过：排除它，下次换一条
                        markLineFailed(selectedUrl)
                                }
                    break
                }

                is ApkUpdater.State.Failed -> {
                    markLineFailed(selectedUrl)
                    fail(st.reason)
                    break
                }

                else -> Unit
            }
        }
    }

    if (showDialog && updateResult != null) {
        val result = updateResult!!
        ForceUpdateDialog(
            version = result.version,
            releaseNotes = result.releaseNotes,
            onUpdate = {
                if (stage.canStart) {
                    // ① 已经有这一版的安装包了？
                    //    —— 刚从授权页回来（NeedsPermission 里记着文件），
                    //    或上次下完没装成（findExisting 扫私有目录）。
                    //    直接校验 + 安装，不重新下载。
                    val existing = (stage as? UpdateStage.NeedsPermission)?.file
                        ?: apkUpdater.findExisting(result.version)
                    if (existing != null && existing.exists()) {
                        updateJob = scope.launch {
                            val ok = verifyThenInstall(
                                existing, result.sha256, result.size, result.version,
                            )
                            // 现成包校验不过同样排除来源线路，避免重试选回坏线
                            if (!ok) markLineFailed(selectedUrl)
                        }
                    } else {
                        // ② 没有现成的包 → 选线下载。
                        // 手动选了线路就用那条；自动且已测速就用最快的
                        // （展示与竞速是同一候选集，含 ghproxy.net 兜底线）；
                        // 没测通/还没测完才走原线路竞速。
                        val chosen = lineProbes.firstOrNull {
                            it.available && it.url == selectedLineUrl
                        } ?: if (selectedLineUrl == null) {
                            lineProbes.filter { it.available }
                                .maxByOrNull { it.speedKbps ?: 0L }
                        } else {
                            null
                        }
                        if (chosen != null) {
                            beginDownload(
                                url = chosen.url,
                                label = "${chosen.name} · 约 %.1f MB/s"
                                    .format((chosen.speedKbps ?: 0L) / 1024.0),
                                version = result.version,
                            )
                        } else {
                            stage = UpdateStage.Probing
                            selectedLine = null
                            downloadId = null
                            updateJob = scope.launch {
                                val ep = updateChecker.resolveFastest(
                                    result.downloadUrl,
                                    failedEndpoints,
                                )
                                // 测速期间用户取消了：stage 已回 Idle，
                                // 不许再把下载任务建起来。
                                if (stage !is UpdateStage.Probing) return@launch
                                val label = if (ep.speedKbps >= 0) {
                                    "%s · 约 %.1f MB/s".format(
                                        updateChecker.lineDisplayName(
                                            result.downloadUrl, ep.name,
                                        ),
                                        ep.speedKbps / 1024.0,
                                    )
                                } else {
                                    "线路暂不可用，已改用原始地址"
                                }
                                beginDownload(ep.url, label, result.version)
                            }
                        }
                    }
                }
            },
            stage = stage,
            selectedLine = selectedLine,
            isChecking = isRechecking,
            sizeBytes = result.size,
            packagedAt = result.packagedAt,
            notesVersionCount = result.notesVersionCount,
            onCancelDownload = { cancelActiveDownload() },
            lines = lineProbes.map {
                UpdateLineUi(it.name, it.detail, it.url, it.latencyMs, it.speedKbps)
            },
            probingLines = probingLines,
            selectedLineUrl = selectedLineUrl,
            onSelectLine = { selectedLineUrl = it },
            onProbeLines = { startLineProbe(result) },
            onAuthorize = { authorizeInstall() },
            onOpenBrowser = {
                // 反复失败的浏览器兜底：用原始下载地址（不用已失败的镜像线），
                // 明说无完整性校验；页面不关，回来还能继续应用内下载/重新检查。
                if (result.downloadUrl.isNotBlank()) {
                    if (apkUpdater.openInBrowser(result.downloadUrl)) {
                        AppToast.show("已用浏览器打开下载，本次未做完整性校验", long = true)
                    } else {
                        AppToast.show("打不开浏览器，可换线路重试", long = true)
                    }
                }
            },
            onContinueInstall = { continueInstall() },
            onRetry = {
                if (isRechecking) return@ForceUpdateDialog
                // 只重新检查，不跳过：检查到更新仍然停在这个界面。
                // 但查到「已是最新」（比如服务端撤下了坏版本）必须有反馈
                // 并关弹窗 —— 原来这种结果什么都不发生，用户以为按钮坏了，
                // 继续被锁在弹窗里。
                isRechecking = true
                scope.launch {
                    try {
                        val again = updateChecker.checkForUpdate(BuildConfig.VERSION_NAME)
                        when {
                            // 已知有新版但下载地址暂不可用：留在本页重试，
                            // 不能误报已是最新关弹窗，也不能换成无包可下的结果。
                            again.undownloadable -> AppToast.show(
                                "发现新版本 v${again.version}，但下载地址暂不可用，请稍后重新检查",
                                long = true,
                            )
                            again.checkFailed -> AppToast.show("检查失败，请检查网络后重试")
                            again.hasUpdate -> {
                                val refreshed = again
                                updateResult = refreshed
                                stage = UpdateStage.Idle
                                downloadId = null
                                selectedLine = null
                                // 新一轮结果：旧失败线路排除集作废，重新测速选线
                                failedEndpoints = emptySet()
                                verifiedKey = null
                                lineProbes = emptyList()
                                selectedLineUrl = null
                                startLineProbe(refreshed)
                            }
                            else -> {
                                AppToast.show("已是最新版本")
                                stage = UpdateStage.Idle
                                downloadId = null
                                closeUpdatePage()
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppToast.show("检查失败，请检查网络后重试")
                    } finally {
                        isRechecking = false
                    }
                }
            },
        )
    }
}
