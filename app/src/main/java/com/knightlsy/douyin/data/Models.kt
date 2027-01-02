package com.knightlsy.douyin.data

sealed class ContentInfo {
    abstract val id: String
    abstract val title: String
    abstract val author: String
    /** 作者 sec_uid（主页链接用）；采不到/老路径为空串。 */
    abstract val authorSecUid: String
    abstract val coverUrl: String
    abstract val createTime: Long

    data class Video(
        override val id: String, override val title: String, override val author: String,
        override val coverUrl: String, val videoUrl: String, val duration: Long = 0,
        override val createTime: Long = 0,
        val diggCount: Long = 0, val commentCount: Long = 0, val shareCount: Long = 0,
        val width: Int = 0, val height: Int = 0,
        /**
         * 候选播放地址，清晰度从高到低。
         *
         * 抖音 web 接口的清晰度由 URL 里的 ratio 参数决定，且最高只到 1080p；
         * 用户不再选择画质，下载时按此列表依次尝试，首个成功的即采用
         * （避免某个档位不可用导致下载直接失败）。
         */
        val candidateUrls: List<String> = emptyList(),
        override val authorSecUid: String = "",
        /**
         * 候选阶梯之外的兜底地址（play_addr 镜像、bit_rate 档位、去水印的
         * download_addr），已按编码兼容序排好。阶梯全部失败/校验不合格时
         * 才依次尝试，不进画质档位 UI（档位只认 candidateUrls）。
         */
        val fallbackUrls: List<String> = emptyList()
    ) : ContentInfo()

    data class ImageCollection(
        override val id: String, override val title: String, override val author: String,
        override val coverUrl: String, val imageUrls: List<String>,
        override val createTime: Long = 0,
        /** 与 imageUrls 一一对应: 实况图(Live Photo)的视频地址, null=纯静图 */
        val animatedUrls: List<String?> = List(imageUrls.size) { null },
        override val authorSecUid: String = "",
        /**
         * 与 imageUrls 一一对应的镜像候选（含 jpeg 变体），首选即 imageUrls[i]。
         * 单地址失败/解不开时逐个换镜像；老路径为空，下载时退回单地址。
         */
        val imageCandidateUrls: List<List<String>> = emptyList()
    ) : ContentInfo()
}

/**
 * 历史记录类型。VIDEO / IMAGE_COLLECTION 是 App 内下载的两种；
 * AUDIO / LIVE 只来自模块在抖音内下载（MP3 / 实况图），
 * 以前被一律误记为 VIDEO，还会和同作品的视频记录互相覆盖（审查条目 7）。
 */
enum class ContentType { VIDEO, IMAGE_COLLECTION, AUDIO, LIVE }

data class DownloadTask(
    val id: String, val contentInfo: ContentInfo, val type: ContentType,
    val status: DownloadStatus = DownloadStatus.PENDING, val progress: Float = 0f,
    val downloadedFiles: List<String> = emptyList(), val totalFiles: Int = 1,
    val completedFiles: Int = 0, val errorMessage: String? = null, val retryCount: Int = 0,
    /**
     * 建任务时的原始分享链接。
     *
     * 单独存一份是必须的：重试时要从这里还原，不能用 _uiState.inputUrl ——
     * 那个是「当前输入框」的内容，和这个任务毫无关系，而且下载一开始
     * 输入框就被清空了。旧代码 `_uiState.value.inputUrl.ifEmpty { contentInfo.id }`
     * 几乎总是落到 contentId，于是重试成功后写进历史记录的 originalUrl
     * 变成一串数字，「重新解析」按钮就废了。
     */
    val originalUrl: String = "",
    /** 下载种类：整作品 / 只要音频(MP3) / 只要封面。重试与历史 kind 靠它区分。 */
    val kind: DownloadKind = DownloadKind.CONTENT,
    /** 已下载字节 / 总字节（总字节未知为 0）。速度与 ETA 的数据源（审查 27）。 */
    val downloadedBytes: Long = 0,
    val totalBytes: Long = 0,
    /** 近期平均速度 B/s，0 = 还算不出来。 */
    val speedBytesPerSec: Long = 0,
    /** 预计剩余秒数，null = 算不出来（总大小未知/速度为 0）。 */
    val etaSeconds: Long? = null,
) {
    val overallProgress: Float
        get() = (if (totalFiles > 0) {
            (completedFiles.toFloat() + progress) / totalFiles.toFloat()
        } else {
            progress
        }).coerceIn(0f, 1f)
    val displayTitle: String
        get() = contentInfo.title
}

enum class DownloadStatus {
    PENDING, DOWNLOADING, COMPLETED, FAILED, PAUSED,
    /** 用户主动取消。与 FAILED 分开，否则取消会被计入「失败」并显示红字。 */
    CANCELLED,

    /**
     * 取消中：已发出取消、job 还没真正结束（审查 13）。
     * 此状态下不许重试 —— 旧 job 还在写文件就起新 job 会同任务双跑。
     * job 结束回调把它落到 CANCELLED。
     */
    CANCELLING
}

/** 下载种类（审查 23：App 内音频/封面入口）。 */
enum class DownloadKind { CONTENT, AUDIO, COVER }

data class ApiResponse(val aweme_detail: AwemeDetail? = null, val status_code: Int = 0)
data class AwemeDetail(
    val aweme_id: String = "", val desc: String = "", val author: Author? = null,
    val video: VideoData? = null, val images: ImageList? = null,
    val image_post_info: ImagePostInfo? = null, val statistics: Statistics? = null,
    val create_time: Long = 0, val aweme_type: Int = 0
)
data class Author(val uid: String = "", val nickname: String = "", val avatar: String = "", val sec_uid: String = "")
data class VideoData(
    val play_addr: UrlInfo? = null, val download_addr: UrlInfo? = null,
    val cover: UrlInfo? = null, val duration: Long = 0, val width: Int = 0,
    val height: Int = 0, val bit_rate: List<BitRate>? = null
)
data class BitRate(val gear_name: String = "", val bit_rate: Int = 0, val play_addr: UrlInfo? = null)
data class UrlInfo(val url_list: List<String> = emptyList(), val width: Int = 0, val height: Int = 0)
data class ImageList(val list: List<ImageItem>? = null)
data class ImagePostInfo(val images: List<ImageItem>? = null)
data class ImageItem(val url_list: List<String> = emptyList(), val width: Int = 0, val height: Int = 0)
data class Statistics(val digg_count: Long = 0, val comment_count: Long = 0, val share_count: Long = 0)
data class DownloadResult(val success: Boolean, val filePaths: List<String> = emptyList(), val error: String? = null)

data class DownloadHistoryItem(
    val id: String,
    val contentId: String,
    val title: String,
    val author: String,
    val coverUrl: String,
    val contentType: ContentType,
    val originalUrl: String,
    val downloadTime: Long,
    val downloadedFiles: List<String> = emptyList(),
    /**
     * 记录来源：`app` = 本应用解析下载，`xposed` = LSPosed 模块在抖音里下载。
     * 不进 Room（表里没这列），只在内存合并时用于显示角标。
     */
    val source: String = "app",
    /**
     * 模块记录的原始 kind（video / image / audio / live），App 记录为空。
     * 与 contentType 一一对应，单独保留是为了导出/导入时不丢契约字段。
     */
    val kind: String = "",
    val authorSecUid: String = "",
)
