package com.knightlsy.douyin.data

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.security.MessageDigest

/**
 * 新版本 APK 的下载、完整性校验与安装。
 *
 * 为什么不再用 `ACTION_VIEW` 直接把下载链接丢给浏览器：
 *   1. 下载候选里除了 GitHub 和自建代理，还有 4 条公共镜像。任何一条都可能
 *      返回被篡改的包，或者干脆返回一个 HTML 错误页。交给浏览器下载等于
 *      完全放弃校验 —— 而这是强制更新，用户没有「不装」这个选项。
 *   2. 用户点完跳到浏览器就失去了进度感知，不知道下到哪一步、也不知道
 *      下完了要不要点别的。
 *
 * 现在的链路：DownloadManager 下到应用私有目录 → 算 SHA256 比对
 * GitHub 公布的值 → 对得上才交给系统安装器。
 */
class ApkUpdater(private val context: Context) {

    companion object {
        private const val TAG = "ApkUpdater"
    }

    /**
     * 当前这次下载用的文件名，带版本号。
     *
     * 不用固定的 update.apk：DownloadManager 发现目标文件已存在会直接
     * 报 ERROR_FILE_ALREADY_EXISTS；而「下载失败 → 立刻点重试」时上一次
     * 的任务可能还在往同一路径写，删文件会打架。带版本号就互不干扰。
     */
    private var fileName: String = "update.apk"

    /** 下载 / 校验的当前状态。 */
    sealed class State {
        object Idle : State()
        data class Running(val downloaded: Long, val total: Long) : State() {
            val percent: Int
                get() = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else 0
        }
        object Verifying : State()
        data class Ready(val file: File) : State()
        data class Failed(val reason: String) : State()
    }

    private val downloadManager =
        context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager

    private fun downloadDir(): File {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.cacheDir
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun targetFile(): File = File(downloadDir(), fileName)

    /** 清掉历史残留的安装包（所有 update-*.apk），避免校验时读到旧文件或占用空间。 */
    fun clearStale(keep: File? = null) {
        try {
            downloadDir().listFiles()
                ?.filter { it.name.startsWith("update") && it.name.endsWith(".apk") }
                // keep 用于保住「已经下载并校验通过、正等着用户去授权」的那个包。
                // 不排除它的话，用户从授权页回来再点更新会把包删掉重下。
                ?.filter { keep == null || it.absolutePath != keep.absolutePath }
                ?.forEach { it.delete() }
        } catch (e: Exception) {
            Log.w(TAG, "clearStale failed: ${e.message}")
        }
    }

    /**
     * 找已经下载好的同版本安装包。
     *
     * 「安装未知应用」的授权页会离开本 App，回来时如果一切从头再来，
     * 用户要白等几十兆 —— 包其实还在私有目录里，直接复用就行。
     */
    /** 版本号来自网络响应，进文件名先清洗，防 ../ 之类路径穿越。 */
    private fun safeVersion(version: String): String =
        version.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "latest" }

    fun findExisting(version: String): File? {
        val name = "update-" + safeVersion(version) + ".apk"
        return File(downloadDir(), name).takeIf { it.exists() && it.length() > 0L }
    }

    /**
     * 入队下载。返回 DownloadManager 的 id，用 [query] 轮询状态。
     * 下载目标固定文件名，重复点击只会覆盖同一个文件。
     */
    fun startDownload(url: String, version: String): Long? {
        return try {
            fileName = "update-" + safeVersion(version) + ".apk"
            clearStale()
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle("正在下载新版本")
                .setDescription("抖音下载器更新包")
                .setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE
                )
                .setDestinationInExternalFilesDir(
                    context, Environment.DIRECTORY_DOWNLOADS, fileName
                )
                .setAllowedOverMetered(true)
                .setAllowedOverRoaming(false)
                .addRequestHeader("User-Agent", "DouyinDownloader-Updater")

            downloadManager.enqueue(request).also {
                Log.d(TAG, "enqueued downloadId=$it")
            }
        } catch (e: Exception) {
            Log.e(TAG, "startDownload failed", e)
            null
        }
    }

    /**
     * 取消下载任务。
     *
     * [DownloadManager.remove] 是公开 API（API 9 起）：停掉正在跑的任务，
     * 并删掉已下载的部分文件。取消后 [query] 再查这个 id 会查不到行，
     * 返回「下载任务丢失」——调用方必须先把自己记的 downloadId 清掉、
     * 停掉轮询，再调这里，否则轮询会把用户主动取消误报成下载失败，
     * 还会白白消耗强制更新逃生口的失败次数。
     *
     * @return 系统实际移除的任务数；异常时返回 0（任务可能已经结束）。
     */
    fun cancelDownload(downloadId: Long): Int {
        return try {
            downloadManager.remove(downloadId).also {
                Log.d(TAG, "cancelled downloadId=$downloadId removed=$it")
            }
        } catch (e: Exception) {
            Log.w(TAG, "cancelDownload failed: ${e.message}")
            0
        }
    }

    /** 查询下载进度。 */
    fun query(downloadId: Long): State {
        return try {
            downloadManager.query(DownloadManager.Query().setFilterById(downloadId)).use { c ->
                if (c == null || !c.moveToFirst()) return State.Failed("下载任务丢失")
                val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                val downloaded =
                    c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))

                when (status) {
                    DownloadManager.STATUS_SUCCESSFUL -> {
                        val file = targetFile()
                        if (file.exists() && file.length() > 0L) {
                            State.Ready(file)
                        } else {
                            State.Failed("下载完成但文件为空")
                        }
                    }
                    DownloadManager.STATUS_FAILED -> {
                        val reason = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                        State.Failed(describeFailure(reason))
                    }
                    DownloadManager.STATUS_RUNNING,
                    DownloadManager.STATUS_PENDING,
                    DownloadManager.STATUS_PAUSED -> State.Running(downloaded, total)
                    else -> State.Idle
                }
            }
        } catch (e: Exception) {
            State.Failed("查询下载状态失败：${e.message?.take(40)}")
        }
    }

    private fun describeFailure(reason: Int): String = when (reason) {
        DownloadManager.ERROR_CANNOT_RESUME -> "无法续传"
        DownloadManager.ERROR_DEVICE_NOT_FOUND -> "存储不可用"
        DownloadManager.ERROR_FILE_ALREADY_EXISTS -> "文件已存在"
        DownloadManager.ERROR_FILE_ERROR -> "写入文件失败"
        DownloadManager.ERROR_HTTP_DATA_ERROR -> "网络数据传输中断"
        DownloadManager.ERROR_INSUFFICIENT_SPACE -> "存储空间不足"
        DownloadManager.ERROR_TOO_MANY_REDIRECTS -> "重定向过多"
        DownloadManager.ERROR_UNHANDLED_HTTP_CODE -> "服务器返回异常状态码"
        DownloadManager.ERROR_UNKNOWN -> "未知错误"
        else -> "下载失败（$reason）"
    }

    /**
     * 校验结果。三态而不是 Boolean —— 因为「验过了」和「没验成但能用」
     * 是两种完全不同的情况，界面上必须能区分。
     */
    sealed interface VerifyResult {
        /** SHA256 匹配。 */
        object Verified : VerifyResult
        /** 服务端没给哈希，只校验了大小和文件类型。 */
        data class Degraded(val reason: String) : VerifyResult
        /** 校验不通过，必须丢弃。 */
        data class Rejected(val reason: String) : VerifyResult
    }

    /**
     * 校验下载到的安装包。
     *
     * 三档防线，从便宜到贵依次做：
     *   1. 文件非空
     *   2. 文件头是 ZIP 魔数 "PK" —— 挡住镜像返回 HTML 错误页的情况
     *      （这是最常见的劫持形态：200 OK + 一段 HTML，长度几百字节）
     *   3. 大小与 GitHub 报的一致
     *   4. SHA256 匹配（只有服务端给了哈希时才做）
     *
     * 服务端没给哈希时不放行也不拒绝，而是降级为「已校大小」
     * —— 静默跳过校验等于安全机制失效；一律拒绝又可能把自己锁死。
     */
    fun verify(file: File, expectedSha256: String, expectedSize: Long): VerifyResult {
        if (!file.exists() || file.length() == 0L) {
            return VerifyResult.Rejected("安装包为空，请重试")
        }

        if (!looksLikeApk(file)) {
            return VerifyResult.Rejected(
                "安装包校验未通过，已丢弃"
            )
        }

        if (expectedSize > 0L && file.length() != expectedSize) {
            return VerifyResult.Rejected(
                "安装包校验未通过，已丢弃"
            )
        }

        // 归一化期望哈希：带 sha256: 前缀或格式不对时不能当成
        // 「校验不通过」把好包丢弃、每条线路都循环失败
        val expected = expectedSha256.trim()
            .removePrefix("sha256:").removePrefix("SHA256:")
        if (expected.isBlank() || expected.length != 64 ||
            expected.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }
        ) {
            Log.w(TAG, "verify: no usable sha256, degraded check")
            return VerifyResult.Degraded(
                if (expectedSize > 0L) {
                    "完整性校验：已核对安装包大小"
                } else {
                    "完整性校验：已核对安装包类型"
                }
            )
        }

        return try {
            val actual = sha256Of(file)
            if (actual.equals(expected, ignoreCase = true)) {
                VerifyResult.Verified
            } else {
                Log.e(TAG, "SHA256 mismatch: expected=$expectedSha256 actual=$actual")
                VerifyResult.Rejected(
                    "安装包校验未通过，已丢弃"
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "verify failed", e)
            VerifyResult.Rejected("完整性校验失败，请重试")
        }
    }

    /** APK 本质是 ZIP，文件头必须是 "PK"（0x50 0x4B）。 */
    private fun looksLikeApk(file: File): Boolean {
        return try {
            file.inputStream().use { input ->
                val head = ByteArray(4)
                if (input.read(head) != 4) return false
                head[0] == 0x50.toByte() && head[1] == 0x4B.toByte()
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun sha256Of(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * 回退到浏览器下载。
     *
     * 当 DownloadManager 在这台机器上不工作（部分 ROM 对 Android/data
     * 有额外限制，或下载一直卡在 0%）时用这条路。此时没有完整性校验，
     * 调用方必须在界面上明确告知用户。
     */
    /** 返回是否真的打开了浏览器，调用方据此提示，不能假报已打开。 */
    fun openInBrowser(url: String): Boolean {
        return try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "openInBrowser failed", e)
            false
        }
    }

    /** 是否已授权「安装未知来源应用」。 */
    fun canInstall(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()

    /** 跳转到「安装未知来源应用」授权页。 */
    fun openInstallPermissionSettings() {
        try {
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Log.w(TAG, "cannot open install settings: ${e.message}")
        }
    }

    /**
     * 交给系统安装器。
     *
     * 注意这里**不再自己跳授权页** —— 因为用 startActivity 跳出去，App 拿不到「用户回来了」的回调，
     * 只能停在失败态让用户重新点一次，而重新点通常意味着重新下载。
     * 现在改为抛 [NeedsInstallPermission]，由 UI 用 ActivityResultLauncher 启动授权页，
     * 返回后自动继续安装。
     */
    fun install(file: File): Result<Unit> {
        if (!canInstall()) {
            return Result.failure(NeedsInstallPermission())
        }
        return performInstall(file)
    }

    /** 未授予「安装未知应用」时返回这个，UI 据此拉起授权页。 */
    class NeedsInstallPermission : Exception("请先允许本应用安装未知来源的应用")

    /** 授权页 Intent。返回 null 表示这台机器没有这个设置页，只能让用户手动去系统设置里开。 */
    fun installPermissionIntent(): Intent? = try {
        Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    } catch (e: Exception) {
        Log.w(TAG, "build install-permission intent failed: ${e.message}")
        null
    }

    /**
     * 真正拉起系统安装器。调用方必须先确认 [canInstall]（或刚拿到授权返回）。
     */
    fun performInstall(file: File): Result<Unit> {
        return try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "install failed", e)
            Result.failure(e)
        }
    }
}
