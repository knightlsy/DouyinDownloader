package com.knightlsy.douyin.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * 模块（Xposed）下载记录的上报。后台统计通道，无任何用户可见入口。
 *
 * 可靠性（审查条目 39）：此前上报在守护线程里发网络请求，冷启动进程随时
 * 被回收就无声丢失；失败只打日志无重试；aid=unknown 也照常上报。
 * 现在：
 * - **本地 outbox**：report() 先同步落盘（调用方是广播写盘线程），再异步
 *   drain；发送成功才删行，失败留待下次补发。App 启动（[flush]）与每次
 *   新上报都会 drain 全部积压。
 * - **unknown 不上报**：contentId 为空/"unknown" 直接丢弃，不污染统计。
 *   唯一例外是评论下载（entry=comment_longpress）：评论 id 采不到时
 *   contentId 本来就为空，服务端对这条入口放宽了校验，丢弃等于
 *   评论入口永远统计不到。
 * - **失败也计一条**：广播 JSON 带 result 字段（success/failed/cancelled），
 *   原样进上报记录的 result 字段，后台能算成功率。失败记录不进用户历史
 *   （HistoryReceiver 分流），只走这里。
 * - **来源/入口走专用字段**：广播 JSON 的 source/entry 原样进上报记录，
 *   app_version 不再拼 ` (xposed)` 后缀（旧版靠后缀区分，污染版本分布；
 *   服务端仍识别老客户端的后缀并自动归类，过渡期不断档）。
 * - **白名单清洗**：source/entry/result/contentType 只放行服务端枚举值，
 *   其余归 unknown/默认值。广播可被伪造，非法值若原样发出会被服务端
 *   400，这条记录就会在 outbox 里无限重试、堵住后面所有上报。
 */
object ModuleReporter {

    private const val TAG = "ModuleReporter"
    private const val OUTBOX_FILE = "report_outbox.jsonl"

    /** 服务端枚举白名单（与 Worker 校验一致），白名单外一律清洗。 */
    private val SOURCES = setOf("xposed", "share", "unknown")
    private val ENTRIES = setOf(
        "feed_longpress", "comment_longpress", "share_panel",
        "app_parse", "unknown"
    )
    private val RESULTS = setOf("success", "failed", "cancelled")
    private val CONTENT_TYPES = setOf(
        "VIDEO", "IMAGE_COLLECTION", "AUDIO", "LIVE",
        "COMMENT_IMAGE", "COMMENT_AUDIO"
    )

    /** outbox 上限：超了丢最旧。统计数据不值得无限占盘。 */
    private const val MAX_OUTBOX_LINES = 500

    private val io = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "module-report").apply { isDaemon = true }
    }

    private val outboxLock = Any()

    /**
     * 入队一条模块下载记录（history 广播的 JSON 行）。
     * 先同步 append 到 outbox 再异步发送 —— 进程被杀也不丢。
     */
    @JvmStatic
    fun report(context: Context?, jsonLine: String?) {
        if (context == null || jsonLine.isNullOrBlank()) return
        val app = context.applicationContext ?: return
        val parsed = try {
            JSONObject(jsonLine)
        } catch (error: Throwable) {
            Log.w(TAG, "上报记录解析失败，丢弃", error)
            return
        }
        val contentId = parsed.optString("contentId")
        if ((contentId.isEmpty() || contentId == "unknown")
            && parsed.optString("entry") != "comment_longpress"
        ) {
            // unknown 上报只会污染统计（contentId=unknown 一条顶一片）；
            // 评论下载采不到评论 id 时 contentId 为空是常态，单独放行
            return
        }
        synchronized(outboxLock) {
            runCatching {
                val file = File(app.filesDir, OUTBOX_FILE)
                val lines = if (file.isFile) file.readLines() else emptyList()
                val kept = (lines + jsonLine.replace("\n", " "))
                    .takeLast(MAX_OUTBOX_LINES)
                file.writeText(kept.joinToString("\n", postfix = "\n"))
            }.onFailure { Log.w(TAG, "outbox 落盘失败", it) }
        }
        flush(app)
    }

    /** 补发 outbox 全部积压。App 启动时调用一次；每次新上报也会触发。 */
    @JvmStatic
    fun flush(context: Context?) {
        if (context == null) return
        val app = context.applicationContext ?: return
        io.execute {
            val lines = synchronized(outboxLock) {
                val file = File(app.filesDir, OUTBOX_FILE)
                if (!file.isFile) return@execute
                file.readLines().filter { it.isNotBlank() }
            }
            if (lines.isEmpty()) return@execute
            val repo = CloudSyncRepository(app)
            val remaining = mutableListOf<String>()
            for (line in lines) {
                if (!sendOne(repo, line)) remaining.add(line)
            }
            synchronized(outboxLock) {
                // drain 期间新入队的行不能被覆盖：重读后只删已发送成功的那些。
                // 按行内容比对（同一作品重复下载行可能相同，删一份即可，
                // 用计数方式逐条抵扣）。
                val file = File(app.filesDir, OUTBOX_FILE)
                val current = if (file.isFile) {
                    file.readLines().filter { it.isNotBlank() }.toMutableList()
                } else {
                    mutableListOf()
                }
                val sent = lines.toMutableList()
                remaining.forEach { sent.remove(it) }
                sent.forEach { current.remove(it) }
                if (current.isEmpty()) {
                    file.delete()
                } else {
                    file.writeText(current.joinToString("\n", postfix = "\n"))
                }
            }
            if (remaining.isNotEmpty()) {
                LogStore.w("module", "模块记录上报积压 ${remaining.size} 条，待下次补发")
            }
        }
    }

    private fun sendOne(repo: CloudSyncRepository, jsonLine: String): Boolean {
        return try {
            val json = JSONObject(jsonLine)
            // 白名单清洗：非法值发出去会被服务端 400，记录会在 outbox
            // 里无限重试堵队；清洗成 unknown/默认值至少能入库统计
            val entry = json.optString("entry").takeIf { it in ENTRIES }
                ?: "unknown"
            val contentId = json.optString("contentId")
            if ((contentId.isEmpty() || contentId == "unknown")
                && entry != "comment_longpress"
            ) {
                return true // 丢弃即视为处理完，不再积压
            }
            val originalUrl = json.optString("originalUrl")
            if (originalUrl.isEmpty() && entry != "comment_longpress") {
                // 服务端只对 comment_longpress 放宽 original_url 必填，
                // 其余入口空 URL 发出去必 400，同样是 outbox 毒丸，丢弃
                return true
            }
            val record = ParseRecord(
                deviceId = repo.getDeviceId(),
                deviceModel = repo.getDeviceModel(),
                deviceModelCode = repo.getDeviceModelCode(),
                appVersion = repo.getAppVersion(),
                appVersionCode = repo.getAppVersionCode(),
                androidVersion = repo.getAndroidVersion(),
                originalUrl = originalUrl,
                // 评论 id 采不到时留空入库（服务端去重索引不覆盖空值），
                // 不能用 "unknown" 占位：一片评论会撞成同一条
                contentId = if (contentId == "unknown") "" else contentId,
                contentType = json.optString("contentType")
                    .takeIf { it in CONTENT_TYPES } ?: "VIDEO",
                title = json.optString("title"),
                author = json.optString("author"),
                coverUrl = json.optString("coverUrl"),
                result = json.optString("result")
                    .takeIf { it in RESULTS } ?: "success",
                // 本通道只收模块下载记录：source 缺失/非法时归 xposed，
                // 与旧版后缀标记的口径一致；entry 缺失（老广播）归 unknown
                source = json.optString("source").takeIf { it in SOURCES }
                    ?: "xposed",
                entry = entry,
            )
            val ok = runBlocking { repo.saveRecord(record) }
            LogStore.log("module", "模块下载记录上报${if (ok) "成功" else "失败待补发"}：$contentId")
            ok
        } catch (error: Throwable) {
            Log.w(TAG, "模块下载记录上报异常", error)
            false
        }
    }
}
