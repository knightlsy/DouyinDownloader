package com.knightlsy.douyin.ui.update

import android.content.Context
import android.widget.Toast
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
import com.knightlsy.douyin.data.ForceUpdateGuard
import com.knightlsy.douyin.data.UpdateChecker
import com.knightlsy.douyin.data.UpdateResult
import com.knightlsy.douyin.ui.dialog.ForceUpdateDialog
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

/**
 * 强制更新整条链路：检测 → 测速 → 下载 → 校验 → 安装 → 弹窗。
 *
 * 为什么从 MainActivity 搬出来：这段状态机只依赖 context，不依赖 Activity
 * 本身；原来直接写在 setContent 里，把 Activity 文件撑到八百多行，而更新
 * 流程并不是 Activity 的职责。
 *
 * 安装三件套（startInstall / verifyThenInstall / fail）没有拆成独立类：
 * 它们闭包捕获 compose 状态（stage / pendingInstall / verifiedFile）和
 * rememberLauncherForActivityResult 的授权回跳，拆类必须改调用方式，
 * 那是重构而不是搬家，交给 CI 之外的专门改动更稳妥。
 *
 * 必须在 DouyinDownloaderTheme 内部调用 —— 弹窗要读 LocalBgColors。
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
    var passRemaining by remember { mutableStateOf(0L) }
    // 本次弹窗是否用户在关于页手动触发：手动可关闭/取消，且失败不计入
    // 逃生口次数（否则手动路径反复失败能刷出放行，给强制路径开后门）。
    var manualUpdate by remember { mutableStateOf(false) }
    // 测速选线 / 现成包校验的协程句柄，取消下载时要能停掉它。
    var updateJob by remember { mutableStateOf<Job?>(null) }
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
    // SHA256 要读几十兆，没必要重算。
    var verifiedFile by remember { mutableStateOf<File?>(null) }

    /**
     * 记录一次更新失败，并立刻回读逃生口状态。
     *
     * 原来各失败路径只调 recordFailure 就不管了，passRemaining 只在收到
     * 更新结果时赋值一次 —— 连失败 3 次放行窗口已经开了，弹窗里
     * 「暂时继续使用」却永远不出现，只能杀进程重进。每次记录后回读：
     * 第 1、2 次 isPassed 仍为 false，按钮不露；第 3 次窗口打开，
     * passRemaining 变正数，按钮当场出现。
     *
     * 手动路径不计数：用户本来就能关闭弹窗，失败不该攒放行次数。
     */
    fun recordFailure(version: String) {
        if (manualUpdate) return
        ForceUpdateGuard.recordFailure(context, version)
        passRemaining = if (ForceUpdateGuard.isPassed(context, version)) {
            ForceUpdateGuard.remainingMinutes(context)
        } else {
            0L
        }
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
                            Toast.makeText(
                                context,
                                "安装未完成，可再次点击更新继续安装",
                                Toast.LENGTH_SHORT,
                            ).show()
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
     * 没有 → 记下待装包 + 用 launcher 拉起授权页，
     * 用户回来由 installPermLauncher 回调自动续上（包还在，不重下）。
     */
    fun startInstall(file: File) {
        stage = UpdateStage.Installing
        val r = apkUpdater.install(file)
        val err = r.exceptionOrNull()
        when {
            err is ApkUpdater.NeedsInstallPermission -> {
                pendingInstall = file
                stage = UpdateStage.NeedsPermission(file)
                val intent = apkUpdater.installPermissionIntent()
                if (intent != null) {
                    installPermLauncher.launch(intent)
                } else {
                    // 这台机器没有授权页，只能让用户自己去系统设置里开
                    apkUpdater.openInstallPermissionSettings()
                    stage = UpdateStage.Failed(
                        "请到系统设置里允许本应用安装未知来源应用，然后点重试"
                    )
                }
            }
            r.isFailure -> stage = UpdateStage.Failed(
                err?.message ?: "无法打开安装器"
            )
            // 同上：安装器拉起成功不清计数，确认升级后对账清零
            else -> Unit
        }
    }

    /**
     * 校验 + 安装。返回 true 表示已进入安装流程（含"等用户授权"）。
     * 同一个文件只校验一次，避免授权返回后重算 SHA256（要读几十兆）。
     */
    suspend fun verifyThenInstall(file: File, sha: String, size: Long): Boolean {
        if (verifiedFile?.absolutePath == file.absolutePath) {
            startInstall(file)
            return true
        }
        stage = UpdateStage.Verifying
        return when (val v = withContext(Dispatchers.IO) { apkUpdater.verify(file, sha, size) }) {
            is ApkUpdater.VerifyResult.Verified -> {
                verifiedFile = file
                startInstall(file)
                true
            }
            is ApkUpdater.VerifyResult.Degraded -> {
                Toast.makeText(context, v.reason, Toast.LENGTH_LONG).show()
                verifiedFile = file
                startInstall(file)
                true
            }
            is ApkUpdater.VerifyResult.Rejected -> {
                withContext(Dispatchers.IO) { file.delete() }
                verifiedFile = null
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
            manualUpdate = result.manual
            // 新一轮更新从干净状态开始，避免上一轮的失败态/线路残留串进来。
            stage = UpdateStage.Idle
            downloadId = null
            selectedLine = null
            isRechecking = false
            failedEndpoints = emptySet()
            if (result.manual) {
                // 关于页手动触发：用户自己点进来的，弹窗可关闭/取消，
                // 也不受逃生口放行窗口影响（他明确想装就让他装）。
                passRemaining = 0L
                showDialog = true
            } else {
                // 更新弹窗：重大版本强制挡住；非重大版本给稍后/跳过（条目 17）。
                //
                // 例外是逃生口：连续 3 次更新失败后放行 24 小时。
                // 否则更新链路本身坏掉（服务端异常 / 镜像全被劫持 /
                // DownloadManager 在这台机器上不工作）时，用户会被永久锁住 ——
                // 旧版进不去，新版装不上，没有任何退出路径。
                val passed = ForceUpdateGuard.isPassed(context, result.version)
                passRemaining = if (passed) ForceUpdateGuard.remainingMinutes(context) else 0L
                showDialog = !passed
                if (passed) {
                    Toast.makeText(
                        context,
                        "更新多次失败，已暂时放行 ${passRemaining / 60} 小时。请尽快手动更新。",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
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

        // countAsFailure=false 用于「装不上不是系统的错」的场景
        // （比如用户没授「未知来源」权限），那种不该消耗逃生口的次数。
        fun fail(message: String, countAsFailure: Boolean = true) {
            if (countAsFailure) recordFailure(version)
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
                        recordFailure(version)
                        if (fallbackUrl.isNotBlank()) apkUpdater.openInBrowser(fallbackUrl)
                        stage = UpdateStage.FallbackToBrowser(
                            "系统下载器 30 秒无进展（可能是这台机器不允许写应用私有目录），" +
                                "已切到浏览器下载。本次没有完整性校验。"
                        )
                        break
                    }
                }

                is ApkUpdater.State.Ready -> {
                    val ok = verifyThenInstall(st.file, expectedSha, expectedSize)
                    if (!ok) {
                        // 这条线路给的包不是我们发的：删掉并排除它，下次换一条
                        selectedUrl?.let { failedEndpoints = failedEndpoints + it }
                        recordFailure(version)
                    }
                    break
                }

                is ApkUpdater.State.Failed -> {
                    selectedUrl?.let { failedEndpoints = failedEndpoints + it }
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
                            verifyThenInstall(existing, result.sha256, result.size)
                        }
                    } else {
                        // ② 没有现成的包 → 线路竞速选线，交给 DownloadManager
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
                            selectedUrl = ep.url
                            selectedLine = if (ep.speedKbps >= 0) {
                                // 人话版：从哪下、大概多快，不报选线耗时这种黑话
                                "正在通过${ep.name}下载（测速约 %.1f MB/s）"
                                    .format(ep.speedKbps / 1024.0)
                            } else {
                                "下载线路暂时都连不上，已改用原始地址"
                            }
                            val id = apkUpdater.startDownload(ep.url, result.version)
                            if (id == null) {
                                // 「无法创建下载任务」也必须计入失败次数。
                                // 原来这里绕过了 recordFailure —— 而这条路径在
                                // ROM 禁用系统下载服务 / 存储受限的机型上会稳定复现，
                                // 于是那个「3 次失败后放行」的逃生口永远不触发，
                                // 用户被永久锁死在更新弹窗里，连重试都救不了。
                                recordFailure(result.version)
                                stage = UpdateStage.Failed("无法创建下载任务")
                            } else {
                                downloadId = id
                                stage = UpdateStage.Downloading(0, "")
                            }
                        }
                    }
                }
            },
            stage = stage,
            selectedLine = selectedLine,
            isChecking = isRechecking,
            passAllowed = passRemaining > 0L,
            passRemainingMinutes = passRemaining,
            onPass = { showDialog = false },
            sizeBytes = result.size,
            packagedAt = result.packagedAt,
            manual = manualUpdate,
            canDefer = !manualUpdate && !ForceUpdateGuard.isMajorUpdate(
                BuildConfig.VERSION_NAME, result.version,
            ),
            onLater = {
                ForceUpdateGuard.defer(context, result.version)
                showDialog = false
                Toast.makeText(context, "已延后，明天再提醒更新", Toast.LENGTH_SHORT).show()
            },
            onSkipVersion = {
                ForceUpdateGuard.skipVersion(context, result.version)
                showDialog = false
                Toast.makeText(
                    context,
                    "已跳过 v${result.version}，下个版本发布时会再提醒",
                    Toast.LENGTH_SHORT,
                ).show()
            },
            onCancelDownload = { cancelActiveDownload() },
            onDismiss = {
                // 只有手动路径会走到这里（强制路径弹窗不开放关闭）。
                // 关闭时一并取消进行中的下载/校验，避免关掉后安装器
                // 突然自己弹出来；已下载的包留着，下次手动更新可复用。
                if (manualUpdate) {
                    pendingInstall = null
                    cancelActiveDownload()
                    showDialog = false
                }
            },
            onRetry = {
                // 只重新检查，不跳过：检查到更新仍然停在这个界面。
                // 但查到「已是最新」（比如服务端撤下了坏版本）必须有反馈
                // 并关弹窗 —— 原来这种结果什么都不发生，用户以为按钮坏了，
                // 继续被锁在弹窗里。
                isRechecking = true
                scope.launch {
                    try {
                        val again = updateChecker.checkForUpdate(BuildConfig.VERSION_NAME)
                        when {
                            again.checkFailed -> Toast.makeText(
                                context,
                                "检查失败，请检查网络后重试",
                                Toast.LENGTH_SHORT,
                            ).show()
                            again.hasUpdate -> {
                                // 保留 manual 标记：手动进来的重查后仍可关闭
                                updateResult = again.copy(manual = manualUpdate)
                                stage = UpdateStage.Idle
                                downloadId = null
                                selectedLine = null
                            }
                            else -> {
                                Toast.makeText(
                                    context,
                                    "已是最新版本",
                                    Toast.LENGTH_SHORT,
                                ).show()
                                stage = UpdateStage.Idle
                                downloadId = null
                                showDialog = false
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Toast.makeText(
                            context,
                            "检查失败，请检查网络后重试",
                            Toast.LENGTH_SHORT,
                        ).show()
                    } finally {
                        isRechecking = false
                    }
                }
            },
        )
    }
}
