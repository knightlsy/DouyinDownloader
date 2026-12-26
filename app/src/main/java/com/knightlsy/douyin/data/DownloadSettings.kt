package com.knightlsy.douyin.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Environment
import android.net.Uri
import android.os.StatFs
import android.provider.DocumentsContract

/**
 * 下载类设置（审查条目 21 / 24 / 44）。
 *
 * 全部存本应用私有 prefs（download_settings）。其中命名模板与相册名还要
 * 同步一份到 content_filter 远程偏好，抖音进程里的 hook 才能读到
 * （见 FilterPreferences.KEY_DOWNLOAD_NAMING / KEY_ALBUM_NAME，同步在
 * SettingsScreen 做）。其余开关只影响本应用内的下载链路。
 *
 * 默认值 = 改动前的现有行为：经典命名、相册名 Douyin、并发 5、
 * 移动网络不限、自动解析/分享即下载都关。
 */
enum class NamingTemplate { CLASSIC, AUTHOR_TITLE, TITLE, AUTHOR_ID }

enum class MobilePolicy { ALLOW, WARN, WIFI_ONLY }

data class CumulativeStats(
    val total: Int = 0,
    val success: Int = 0,
    val failed: Int = 0,
)

class DownloadSettings(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    init {
        // 构造即刷新进程内保存画质快照：MainViewModel / SettingsScreen /
        // MainActivity 都会在解析发生前构造本类，ContentMapper 因此读得到
        // 用户选的档位（它没有 Context，见 companion.currentSaveQuality）。
        currentSaveQuality = SaveQuality.fromKey(prefs.getString(KEY_SAVE_QUALITY, null))
    }

    /**
     * 保存画质（应用内粘贴链接下载的档位，首页统计条与设置页共用）。
     *
     * 独立键 [KEY_SAVE_QUALITY]，**不复用**模块的 video_quality：
     * 那个键同时钉抖音内播放清晰度（QualityHooks），且档位集是
     * auto/max/1080/720/540，没有 480。复用会让首页选 480p 顺带
     * 把播放画质也改掉。值格式与 video_quality 同风格：字符串
     * "auto" / "max" / "1080" / "720" / "480"，默认 "max"
     *（= 改版前固定 1080p 阶梯）。
     */
    fun saveQuality(): SaveQuality =
        SaveQuality.fromKey(prefs.getString(KEY_SAVE_QUALITY, null)).also {
            currentSaveQuality = it
        }

    fun setSaveQuality(value: SaveQuality) {
        prefs.edit().putString(KEY_SAVE_QUALITY, value.key).apply()
        currentSaveQuality = value
    }

    fun naming(): NamingTemplate =
        runCatching { NamingTemplate.valueOf(prefs.getString(KEY_NAMING, null) ?: "") }
            .getOrDefault(NamingTemplate.CLASSIC)

    fun setNaming(value: NamingTemplate) {
        prefs.edit().putString(KEY_NAMING, value.name).apply()
    }

    /** 保存相册名（单段目录名）。视频进 Movies/<名>、图片进 Pictures/<名>、音频进 Music/<名>。 */
    fun albumName(): String = sanitizeAlbum(prefs.getString(KEY_ALBUM, null))

    fun setAlbumName(value: String) {
        prefs.edit().putString(KEY_ALBUM, sanitizeAlbum(value)).apply()
    }

    /**
     * 自定义下载目录（SAF OpenDocumentTree 选的 tree Uri）。
     * 默认空 = 存相册（Movies/Pictures/Music/<相册名>），没选过行为不变。
     * 选了之后 App 内下载经 SAF 写所选目录；模块下载在抖音进程用不了
     * App 的 SAF 授权，靠 [saveDirRelative] 同步相对路径走 MediaStore，
     * 推导不出相对路径的目录（SD 卡等）模块侧回退默认相册。
     */
    fun saveDirUri(): Uri? = prefs.getString(KEY_SAVE_DIR_URI, null)
        ?.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }

    fun saveDirLabel(): String = prefs.getString(KEY_SAVE_DIR_LABEL, null).orEmpty()

    fun saveDirRelative(): String = prefs.getString(KEY_SAVE_DIR_RELATIVE, null).orEmpty()

    fun setSaveDir(uri: Uri, label: String) {
        prefs.edit()
            .putString(KEY_SAVE_DIR_URI, uri.toString())
            .putString(KEY_SAVE_DIR_LABEL, label)
            .putString(KEY_SAVE_DIR_RELATIVE, deriveRelativePath(uri).orEmpty())
            .apply()
    }

    fun clearSaveDir() {
        prefs.edit()
            .remove(KEY_SAVE_DIR_URI)
            .remove(KEY_SAVE_DIR_LABEL)
            .remove(KEY_SAVE_DIR_RELATIVE)
            .apply()
    }

    /** 同时进行的下载任务数（三档 2 / 5 / 8，默认 5 = 原写死值）。 */
    fun concurrency(): Int = prefs.getInt(KEY_CONCURRENCY, DEFAULT_CONCURRENCY)
        .coerceIn(1, MAX_CONCURRENCY)

    fun setConcurrency(value: Int) {
        prefs.edit().putInt(KEY_CONCURRENCY, value.coerceIn(1, MAX_CONCURRENCY)).apply()
    }

    /** 图集内部并发随任务并发档位走：2→2、5→4（原写死值）、8→6。 */
    fun imageConcurrency(): Int = when {
        concurrency() <= 2 -> 2
        concurrency() <= 5 -> 4
        else -> 6
    }

    fun mobilePolicy(): MobilePolicy =
        runCatching { MobilePolicy.valueOf(prefs.getString(KEY_MOBILE_POLICY, null) ?: "") }
            .getOrDefault(MobilePolicy.ALLOW)

    fun setMobilePolicy(value: MobilePolicy) {
        prefs.edit().putString(KEY_MOBILE_POLICY, value.name).apply()
    }

    /** 回到前台识别到剪贴板新链接时直接解析（默认关 = 只填入）。 */
    fun autoParseClipboard(): Boolean = prefs.getBoolean(KEY_AUTO_PARSE, false)

    fun setAutoParseClipboard(value: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_PARSE, value).apply()
    }

    /** 分享到本应用后解析成功直接开始下载（默认关 = 只解析预览）。 */
    fun shareAutoDownload(): Boolean = prefs.getBoolean(KEY_SHARE_AUTO_DOWNLOAD, false)

    fun setShareAutoDownload(value: Boolean) {
        prefs.edit().putBoolean(KEY_SHARE_AUTO_DOWNLOAD, value).apply()
    }

    /** 通知权限是否已经申请过（只在第一次下载时申请一次，拒绝后不再反复弹）。 */
    fun notificationAsked(): Boolean = prefs.getBoolean(KEY_NOTIFICATION_ASKED, false)

    fun setNotificationAsked() {
        prefs.edit().putBoolean(KEY_NOTIFICATION_ASKED, true).apply()
    }

    /* ── 累计统计（条目 44：原来只在内存、重启清零）── */

    fun cumulativeStats(): CumulativeStats = CumulativeStats(
        total = prefs.getInt(KEY_STAT_TOTAL, 0),
        success = prefs.getInt(KEY_STAT_SUCCESS, 0),
        failed = prefs.getInt(KEY_STAT_FAILED, 0),
    )

    fun saveCumulativeStats(stats: CumulativeStats) {
        prefs.edit()
            .putInt(KEY_STAT_TOTAL, stats.total.coerceAtLeast(0))
            .putInt(KEY_STAT_SUCCESS, stats.success.coerceAtLeast(0))
            .putInt(KEY_STAT_FAILED, stats.failed.coerceAtLeast(0))
            .apply()
    }

    companion object {
        /**
         * 进程内保存画质快照，供没有 Context 的纯函数层读取
         * （ContentMapper.toContentInfo 生成候选地址时）。
         *
         * 解析链 DouyinParser / VideoRepository 不带画质参数（改它们的
         * 签名会牵动全部调用点），所以档位经这里传递：任何一处构造
         * DownloadSettings 或调 saveQuality()/setSaveQuality() 都会刷新它，
         * 解析入口 MainViewModel 在构造时就持有 DownloadSettings，
         * 保证首次解析前快照已是用户选的档位。未刷新过时为默认
         * [SaveQuality.MAX]（改版前固定阶梯），不会悄悄降画质。
         */
        @Volatile
        var currentSaveQuality: SaveQuality = SaveQuality.DEFAULT
            private set

        const val PREFS = "download_settings"

        /** 保存画质键（download_settings 内）：auto/max/1080/720/480，默认 max。 */
        const val KEY_SAVE_QUALITY = "save_quality"
        const val DEFAULT_ALBUM = "Douyin"
        const val DEFAULT_CONCURRENCY = 5
        const val MAX_CONCURRENCY = 8

        private const val KEY_NAMING = "naming_template"
        private const val KEY_ALBUM = "album_name"
        private const val KEY_SAVE_DIR_URI = "save_dir_uri"
        private const val KEY_SAVE_DIR_LABEL = "save_dir_label"
        private const val KEY_SAVE_DIR_RELATIVE = "save_dir_relative"

        private val STANDARD_TOP_DIRS = setOf("Movies", "Pictures", "Music", "DCIM", "Download")

        /**
         * tree Uri → 标准媒体相对路径。仅主存储（primary）且顶层是标准
         * 媒体目录时可推导，如 primary:Movies/Foo → Movies/Foo；
         * 其余（SD 卡、Documents、根目录）返回 null，模块侧回退相册。
         */
        fun deriveRelativePath(treeUri: Uri): String? = runCatching {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val parts = docId.split(":", limit = 2)
            if (parts.size != 2 || parts[0] != "primary") return@runCatching null
            val rel = parts[1].trim('/')
            if (rel.isEmpty()) return@runCatching null
            val top = rel.substringBefore('/')
            if (top !in STANDARD_TOP_DIRS || rel.contains("..")) null else rel
        }.getOrNull()
        private const val KEY_CONCURRENCY = "concurrency"
        private const val KEY_MOBILE_POLICY = "mobile_policy"
        private const val KEY_AUTO_PARSE = "auto_parse_clipboard"
        private const val KEY_SHARE_AUTO_DOWNLOAD = "share_auto_download"
        private const val KEY_NOTIFICATION_ASKED = "notification_asked"
        private const val KEY_STAT_TOTAL = "stat_total"
        private const val KEY_STAT_SUCCESS = "stat_success"
        private const val KEY_STAT_FAILED = "stat_failed"

        /** 相册名只允许单段目录名：去掉路径分隔符与非法字符，空了回退 Douyin。 */
        fun sanitizeAlbum(raw: String?): String {
            val cleaned = sanitizeComponent(raw.orEmpty(), maxLength = 40)
            return cleaned.ifBlank { DEFAULT_ALBUM }
        }

        /**
         * 文件名片段清洗：非法字符换下划线、折叠空白、去首尾点/空格、限长。
         * 作者名/标题直接进文件名，不清洗会写出带 / 的路径或超长名导致落盘失败。
         */
        fun sanitizeComponent(raw: String, maxLength: Int = 60): String {
            val replaced = raw.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
                .replace(Regex("\\s+"), " ")
                .trim()
                .trim('.')
                .trim()
            return if (replaced.length <= maxLength) replaced
            else replaced.take(maxLength).trim().trim('.').trim()
        }

        /**
         * 按模板拼文件基名（不含扩展名、不含时间戳——时间戳由各落盘点照旧追加，
         * 保证同名不覆盖）。CLASSIC 返回 null，调用方用各自原有的经典命名，
         * 保证默认行为与改动前逐字一致。
         */
        fun baseName(
            template: NamingTemplate,
            author: String,
            title: String,
            contentId: String,
        ): String? {
            if (template == NamingTemplate.CLASSIC) return null
            val safeAuthor = sanitizeComponent(author).ifBlank { "未知作者" }
            val safeTitle = sanitizeComponent(title).ifBlank { "无标题" }
            val safeId = sanitizeComponent(contentId, maxLength = 32).ifBlank { "douyin" }
            return when (template) {
                NamingTemplate.AUTHOR_TITLE -> "${safeAuthor}_$safeTitle"
                NamingTemplate.TITLE -> safeTitle
                NamingTemplate.AUTHOR_ID -> "${safeAuthor}_$safeId"
                NamingTemplate.CLASSIC -> null
            }
        }

        /** 当前网络是不是计费（移动流量）网络。拿不到信息时按不计费处理，不挡用户。 */
        fun isMeteredNetwork(context: Context): Boolean {
            val cm = context.applicationContext
                .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
            return !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        }

        /** 可用存储字节数。取不到返回 -1（调用方按「不知道」处理，不拦截）。 */
        fun availableBytes(): Long = try {
            StatFs(Environment.getDataDirectory().path).availableBytes
        } catch (_: Exception) {
            -1L
        }
    }
}
