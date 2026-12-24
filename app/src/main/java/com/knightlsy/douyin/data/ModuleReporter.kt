package com.knightlsy.douyin.data

import android.content.Context
import android.util.Log
import com.knightlsy.douyin.BuildConfig
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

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
 *
 * 毒丸与幂等（本轮）：
 * - 每条记录落盘为信封 {eventId, attempts, nextRetryAt, payload}。
 *   失败指数退避（1 分钟起翻倍，上限 12 小时），尝试达上限进死信
 *   丢弃并记日志，不再无限重试。saveRecord 只回 Boolean、分不清
 *   服务端 400（永久毒丸）与断网（暂时失败），所以上限给得宽
 *   （12 次、退避总跨度数天），宁可毒丸多活几天也不误杀断网积压。
 * - eventId 是客户端事件 ID，只做本地去重（同 ID / 同 payload 待发
 *   时不重复入队）。ParseRecord 没有事件 ID 字段、服务端去重靠
 *   device+content，所以「发送成功但删行前进程被杀」重发时靠
 *   服务端去重兜底，本地 ID 不能替代它——这是已知边界。
 * - outbox 写入走临时文件 + fsync + rename 原子替换，进程被杀不会
 *   留下写一半的文件把整个队列变成不可解析的毒丸。
 * - 多次 flush 合并：同一时刻只跑一个 drain，期间的新 flush 只置
 *   rerun 标志，当前 drain 结束后再补跑一轮，不重复 drain。
 * - API key 未配置（构建期未注入）时不入队、已有积压直接清掉：
 *   这种构建永远发不出去，积压只会烧尝试次数最终变死信。
 */
object ModuleReporter {

    private const val TAG = "ModuleReporter"
    private const val OUTBOX_FILE = "report_outbox.jsonl"
    private const val OUTBOX_TMP = "report_outbox.jsonl.tmp"

    /** 服务端枚举白名单（与 Worker 校验一致），白名单外一律清洗。 */
    private val SOURCES = setOf("xposed", "share", "unknown")
    private val ENTRIES = setOf(
        "feed_longpress", "comment_longpress", "share_panel",
        "app_parse", "unknown"
    )
    private val RESULTS = setOf("success", "failed", "cancelled")

    /** 模块入口（与 app_parse 分开记账，见 sendOne contentId 注释）。 */
    private val MODULE_ENTRIES = setOf("feed_longpress", "share_panel")
    private val CONTENT_TYPES = setOf(
        "VIDEO", "IMAGE_COLLECTION", "AUDIO", "LIVE",
        "COMMENT_IMAGE", "COMMENT_AUDIO"
    )

    /** outbox 上限：超了丢最旧。统计数据不值得无限占盘。 */
    private const val MAX_OUTBOX_LINES = 500

    /** 尝试上限：达上限进死信丢弃。见类注释为何给得宽。 */
    private const val MAX_ATTEMPTS = 12

    /** 退避：1 分钟起翻倍，上限 12 小时。 */
    private const val BACKOFF_BASE_MS = 60_000L
    private const val BACKOFF_MAX_MS = 12L * 60 * 60 * 1000

    private val io = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "module-report").apply { isDaemon = true }
    }

    private val outboxLock = Any()

    /** drain 合并：正在跑时新 flush 只置 rerun，不再排队重复 drain。 */
    private val draining = AtomicBoolean(false)
    private val rerunRequested = AtomicBoolean(false)

    /** key 未配置只记一次日志，避免每次上报刷屏。 */
    private val unconfiguredLogged = AtomicBoolean(false)

    /** 一条待发记录的信封。旧版 outbox 是裸 payload，读时自动包装。 */
    private data class Envelope(
        val eventId: String,
        val attempts: Int,
        val nextRetryAt: Long,
        val payload: JSONObject,
    ) {
        fun toLine(): String = JSONObject()
            .put("eventId", eventId)
            .put("attempts", attempts)
            .put("nextRetryAt", nextRetryAt)
            .put("payload", payload)
            .toString()
    }

    private fun isConfigured(): Boolean = BuildConfig.SYNC_API_KEY.isNotBlank()

    /**
     * 入队一条模块下载记录（history 广播的 JSON 行）。
     * 先同步落盘再异步发送 —— 进程被杀也不丢。
     */
    @JvmStatic
    fun report(context: Context?, jsonLine: String?) {
        if (context == null || jsonLine.isNullOrBlank()) return
        val app = context.applicationContext ?: return
        if (!isConfigured()) {
            if (unconfiguredLogged.compareAndSet(false, true)) {
                LogStore.w("module", "上报密钥未配置，模块记录不入队")
            }
            return
        }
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
                val existing = readEnvelopes(file)
                // 本地幂等：同一 payload 已在待发队列（广播重复投递）不重复入队。
                // 服务端按 device+content 去重，重复入队也只会多发一次。
                if (existing.any { it.payload.toString() == parsed.toString() }) {
                    return@runCatching
                }
                val envelope = Envelope(
                    eventId = UUID.randomUUID().toString(),
                    attempts = 0,
                    nextRetryAt = 0L,
                    payload = parsed,
                )
                writeEnvelopes(file, capOutbox(existing + envelope))
            }.onFailure { Log.w(TAG, "outbox 落盘失败", it) }
        }
        flush(app)
    }

    /** 补发 outbox 积压。App 启动时调用一次；每次新上报也会触发（自动合并）。 */
    @JvmStatic
    fun flush(context: Context?) {
        if (context == null) return
        val app = context.applicationContext ?: return
        if (!draining.compareAndSet(false, true)) {
            rerunRequested.set(true)
            return
        }
        io.execute {
            try {
                do {
                    rerunRequested.set(false)
                    drainOnce(app)
                } while (rerunRequested.get())
            } finally {
                draining.set(false)
                // 收尾竞态：置 false 前后到达的 rerun 不能丢
                if (rerunRequested.get()) flush(app)
            }
        }
    }

    private fun drainOnce(app: Context) {
        val file = File(app.filesDir, OUTBOX_FILE)
        if (!isConfigured()) {
            synchronized(outboxLock) {
                if (file.isFile) {
                    val count = readEnvelopes(file).size
                    file.delete()
                    LogStore.w("module", "上报密钥未配置，清除积压 $count 条")
                }
            }
            return
        }
        val snapshot = synchronized(outboxLock) {
            if (!file.isFile) return
            // 立即回写规范化：旧格式裸 payload 在读时现生成 eventId，
            // 不落盘的话 drain 结束按 eventId 合并时对不上号，
            // 旧记录永远删不掉、尝试次数也存不下来。
            readEnvelopes(file).also { writeEnvelopes(file, it) }
        }
        if (snapshot.isEmpty()) return

        val now = System.currentTimeMillis()
        val repo = CloudSyncRepository(app)
        // eventId -> 处理结果：null = 已发送/丢弃（删行），非 null = 更新后的信封
        val outcomes = HashMap<String, Envelope?>()
        var deadLetters = 0
        for (envelope in snapshot) {
            if (envelope.nextRetryAt > now) continue // 退避未到期，本轮跳过
            if (sendOne(repo, envelope.payload)) {
                outcomes[envelope.eventId] = null
            } else {
                val attempts = envelope.attempts + 1
                if (attempts >= MAX_ATTEMPTS) {
                    outcomes[envelope.eventId] = null
                    deadLetters++
                    LogStore.w(
                        "module",
                        "模块记录上报达尝试上限进死信丢弃：" +
                            "event=${envelope.eventId} attempts=$attempts " +
                            "contentId=${envelope.payload.optString("contentId")}",
                    )
                } else {
                    outcomes[envelope.eventId] = envelope.copy(
                        attempts = attempts,
                        nextRetryAt = now + backoffMs(attempts),
                    )
                }
            }
        }
        if (outcomes.isEmpty()) return

        synchronized(outboxLock) {
            // drain 期间新入队的记录不能被覆盖：重读后按 eventId 应用结果，
            // 新记录原样保留；已不在文件里的（被 cap 丢弃）不复活。
            val current = readEnvelopes(file)
            val merged = current.mapNotNull { envelope ->
                if (envelope.eventId in outcomes) outcomes[envelope.eventId]
                else envelope
            }
            writeEnvelopes(file, capOutbox(merged))
        }
        val remaining = snapshot.count {
            outcomes[it.eventId] != null || it.nextRetryAt > now
        }
        if (remaining > 0) {
            LogStore.w("module", "模块记录上报积压 $remaining 条，待退避后补发")
        }
        if (deadLetters > 0) {
            Log.w(TAG, "outbox dead-lettered $deadLetters record(s)")
        }
    }

    private fun backoffMs(attempts: Int): Long {
        // attempts 从 1 起：1m, 2m, 4m, ... 上限 12h
        val shift = (attempts - 1).coerceIn(0, 20)
        return (BACKOFF_BASE_MS shl shift).coerceAtMost(BACKOFF_MAX_MS)
    }

    /** 超上限丢最旧并记日志。调用方须持有 outboxLock。 */
    private fun capOutbox(envelopes: List<Envelope>): List<Envelope> {
        if (envelopes.size <= MAX_OUTBOX_LINES) return envelopes
        val dropped = envelopes.size - MAX_OUTBOX_LINES
        LogStore.w("module", "outbox 超上限，丢弃最旧 $dropped 条")
        return envelopes.takeLast(MAX_OUTBOX_LINES)
    }

    /**
     * 读 outbox。不可解析的行直接丢弃并计数（旧版非原子写留下的
     * 半行就是毒丸，留着会每轮重试）；裸 payload 行（旧格式）
     * 自动包装成信封；同 eventId 只留第一条。
     * 调用方须持有 outboxLock。
     */
    private fun readEnvelopes(file: File): List<Envelope> {
        if (!file.isFile) return emptyList()
        val seen = HashSet<String>()
        val result = mutableListOf<Envelope>()
        var dropped = 0
        for (line in file.readLines()) {
            if (line.isBlank()) continue
            val envelope = try {
                val json = JSONObject(line)
                val payload = json.optJSONObject("payload")
                if (payload != null) {
                    Envelope(
                        eventId = json.optString("eventId")
                            .ifBlank { UUID.randomUUID().toString() },
                        attempts = json.optInt("attempts", 0),
                        nextRetryAt = json.optLong("nextRetryAt", 0L),
                        payload = payload,
                    )
                } else {
                    Envelope(UUID.randomUUID().toString(), 0, 0L, json)
                }
            } catch (error: Throwable) {
                dropped++
                null
            }
            if (envelope == null) continue
            if (!seen.add(envelope.eventId)) continue
            result.add(envelope)
        }
        if (dropped > 0) {
            LogStore.w("module", "outbox 丢弃不可解析记录 $dropped 条")
        }
        return result
    }

    /**
     * 原子写 outbox：临时文件写满 + fsync 后 rename 替换。
     * 空队列直接删文件。调用方须持有 outboxLock。
     */
    private fun writeEnvelopes(file: File, envelopes: List<Envelope>) {
        if (envelopes.isEmpty()) {
            file.delete()
            File(file.parentFile, OUTBOX_TMP).delete()
            return
        }
        val tmp = File(file.parentFile, OUTBOX_TMP)
        FileOutputStream(tmp).use { out ->
            val text = envelopes.joinToString("\n", postfix = "\n") { it.toLine() }
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        if (!tmp.renameTo(file)) {
            // 个别文件系统 rename 不覆盖已存在目标：删目标再 rename。
            // 窗口极短且只丢统计记录，可接受；不能退回直接 writeText。
            file.delete()
            if (!tmp.renameTo(file)) {
                Log.w(TAG, "outbox rename failed, keeping tmp for next read")
            }
        }
    }

    /** @return true = 已处理完（发送成功或按规则丢弃），false = 待退避重试。 */
    private fun sendOne(repo: CloudSyncRepository, json: JSONObject): Boolean {
        return try {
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
            val originalUrl = json.optString("originalUrl").take(2000)
            if (originalUrl.isEmpty() && entry != "comment_longpress") {
                // 服务端只对 comment_longpress 放宽 original_url 必填，
                // 其余入口空 URL 发出去必 400，同样是 outbox 毒丸，丢弃
                return true
            }
            // 抖音版本：模块记录自带（发生时钉住）优先，缺失现读已装抖音
            val (installedDouyinVersion, installedDouyinCode) = repo.getDouyinVersion()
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
                // 服务端按 (device_id, content_id) 去重 DO NOTHING：同一作品
                // 先被 App 解析上报（share/app_parse）后，模块下载记录会撞
                // 去重被吞，后台来源永远停在「分享」。模块入口的 content_id
                // 带入口后缀与 app_parse 分开记账，各入口来源准确；评论 id
                // 本就与作品 id 不同命名空间，不加后缀。
                contentId = when {
                    contentId == "unknown" -> ""
                    entry in MODULE_ENTRIES -> (contentId + "#" + entry).take(200)
                    else -> contentId.take(200)
                },
                contentType = json.optString("contentType")
                    .takeIf { it in CONTENT_TYPES } ?: "VIDEO",
                // 长度截断：超长字段被服务端拒收同样是毒丸，截断后至少能入库
                title = json.optString("title").take(500),
                author = json.optString("author").take(200),
                // 分享解析路径带 authorSecUid；模块广播采不到则缺省为空串
                authorSecUid = json.optString("authorSecUid").take(200),
                coverUrl = json.optString("coverUrl").take(1000),
                result = json.optString("result")
                    .takeIf { it in RESULTS } ?: "success",
                // 本通道只收模块下载记录：source 缺失/非法时归 xposed，
                // 与旧版后缀标记的口径一致；entry 缺失（老广播）归 unknown
                source = json.optString("source").takeIf { it in SOURCES }
                    ?: "xposed",
                entry = entry,
                douyinVersion = json.optString("douyinVersion").take(50)
                    .ifBlank { installedDouyinVersion },
                douyinVersionCode = json.optLong("douyinVersionCode", 0L)
                    .takeIf { it > 0 } ?: installedDouyinCode,
            )
            val ok = runBlocking { repo.saveRecord(record) }
            LogStore.log("module", "模块下载记录上报${if (ok) "成功" else "失败待补发"}：" +
                "$contentId source=${record.source} entry=${record.entry}")
            ok
        } catch (error: Throwable) {
            Log.w(TAG, "模块下载记录上报异常", error)
            false
        }
    }
}
