package com.knightlsy.douyin.data

import android.content.Context
import android.util.Log
import com.knightlsy.douyin.BuildConfig
import com.zz.douyin.HostVersionProfile
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 入口失效自动上报（后台通道，无任何用户可见入口，界面文案不提）。
 *
 * 数据来源两条，都是失败即自动触发、不等用户操作：
 * - 装载期：HookHealth 健康广播里 ok=false 的入口（模块总开关被用户
 *   关掉不算失效，不上报）；
 * - 运行期：HookFailure 经 EntryFailureEvents 广播回来的结构化事件。
 *
 * 只传技术字段：入口 / 阶段 / 分类 / 抖音版本+code / 下载器版本+code /
 * 实际方法名 / 期望方法名 / 异常类型。不带标题、作者、链接、设备标识。
 *
 * 手机端指纹去重：指纹 = 上述字段的 SHA-256。本地记已上传指纹，
 * 同指纹重复出现只计数、不再发送（抖音每次冷启动都会重报同一失效，
 * 不去重会把服务端刷爆）。下载器升级后 versionCode 进指纹，
 * 同一失效在新版会重新上报一次——修复是否生效靠这个看。
 *
 * 可靠性同 ModuleReporter：先落本地 outbox 再异步发送，失败指数
 * 退避补发（App 启动 flush + 每次新事件触发），尝试达上限丢弃。
 * 端点先按 https://douyinapi.knightlsy.cn/api/failures 预留，
 * 与后台并行开发，最终由协调者对齐字段与路径。
 */
object EntryFailureReporter {

    private const val TAG = "EntryFailureReporter"
    private const val ENDPOINT = "https://douyinapi.knightlsy.cn/api/failures"
    private const val OUTBOX_FILE = "entry_failure_outbox.jsonl"
    private const val OUTBOX_TMP = "entry_failure_outbox.jsonl.tmp"
    private const val PREFS = "entry_failure_report"
    private const val KEY_FINGERPRINTS = "fingerprints"

    /** 已上传指纹上限：超了按最近出现时间淘汰最旧。 */
    private const val MAX_FINGERPRINTS = 500
    private const val MAX_OUTBOX_LINES = 200
    private const val MAX_ATTEMPTS = 12
    private const val BACKOFF_BASE_MS = 60_000L
    private const val BACKOFF_MAX_MS = 12L * 60 * 60 * 1000

    private val io = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "entry-failure-report").apply { isDaemon = true }
    }
    private val lock = Any()
    private val draining = AtomicBoolean(false)
    private val rerunRequested = AtomicBoolean(false)
    private val unconfiguredLogged = AtomicBoolean(false)

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private fun isConfigured(): Boolean = BuildConfig.SYNC_API_KEY.isNotBlank()

    /**
     * HookHealth 健康广播入口：失败条目逐条上报。
     * 调用方是广播写盘线程，这里只做解析+入队（落盘在 io 线程串行），
     * 不阻塞广播。用户主动关模块（总开关）不是失效，跳过。
     */
    @JvmStatic
    fun ingestHealth(context: Context?, healthJson: String?) {
        if (context == null || healthJson.isNullOrBlank()) return
        val app = context.applicationContext ?: return
        val events = try {
            val root = JSONObject(healthJson)
            val entries = root.optJSONArray("entries") ?: JSONArray()
            val hostName = root.optString("hostName")
            val hostCode = root.optLong("hostCode", -1L)
            buildList<JSONObject> {
                for (i in 0 until entries.length()) {
                    val item = entries.optJSONObject(i) ?: continue
                    if (item.optBoolean("ok", false)) continue
                    val name = item.optString("name")
                    val reason = item.optString("reason")
                    // 用户关了总开关：入口没装是预期行为，不是失效
                    if (name.contains("总开关") || reason.contains("已关闭")) continue
                    add(
                        JSONObject()
                            .put("entry", name)
                            .put("stage", item.optString("stage").ifBlank { "install" })
                            .put("category", item.optString("category"))
                            .put("expectedMethod", item.optString("expectedMethod"))
                            .put("actualMethod", item.optString("actualMethod"))
                            .put(
                                "exceptionType",
                                item.optString("exceptionType")
                                    .ifBlank { exceptionTypeOf(reason) },
                            )
                            .put("douyinVersion", hostName)
                            .put("douyinVersionCode", hostCode)
                            .put("at", root.optLong("at", System.currentTimeMillis())),
                    )
                }
            }
        } catch (error: Throwable) {
            Log.w(TAG, "健康状态解析失败", error)
            return
        }
        if (events.isNotEmpty()) enqueue(app, events)
    }

    /** 运行期失效事件广播入口（EntryFailureEvents 的 JSON 数组）。 */
    @JvmStatic
    fun ingestEvents(context: Context?, eventsJson: String?) {
        if (context == null || eventsJson.isNullOrBlank()) return
        val app = context.applicationContext ?: return
        val events = try {
            val array = JSONArray(eventsJson)
            buildList<JSONObject> {
                for (i in 0 until array.length()) {
                    array.optJSONObject(i)?.let { add(it) }
                }
            }
        } catch (error: Throwable) {
            Log.w(TAG, "失效事件解析失败", error)
            return
        }
        if (events.isNotEmpty()) enqueue(app, events)
    }

    /** App 启动时补发 outbox 积压。 */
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
                if (rerunRequested.get()) flush(app)
            }
        }
    }

    /**
     * 入队：补齐版本字段 → 算指纹 → 已上传的只计数不发 →
     * 未上传的落 outbox（同指纹已在队列也不重复入队）→ 触发发送。
     */
    private fun enqueue(app: Context, rawEvents: List<JSONObject>) {
        if (!isConfigured()) {
            if (unconfiguredLogged.compareAndSet(false, true)) {
                LogStore.w("module", "上报密钥未配置，入口失效不入队")
            }
            return
        }
        // 入队同步落盘（调用方是广播写盘线程）：进程随广播结束被回收
        // 也不能丢；发送走 flush 的 io 线程异步 drain
        run {
            synchronized(lock) {
                runCatching {
                    val fingerprints = readFingerprints(app)
                    val file = File(app.filesDir, OUTBOX_FILE)
                    val envelopes = readEnvelopes(file).toMutableList()
                    val queued = envelopes.mapTo(HashSet()) { it.fingerprint }
                    var changed = false
                    for (raw in rawEvents) {
                        val payload = normalize(app, raw) ?: continue
                        val fingerprint = payload.getString("fingerprint")
                        val known = fingerprints.optJSONObject(fingerprint)
                        if (known != null && known.optBoolean("uploaded", false)) {
                            // 已上传：只计数，不再发送
                            known.put("count", known.optInt("count", 1) + 1)
                            known.put("lastAt", System.currentTimeMillis())
                            changed = true
                            continue
                        }
                        if (fingerprint in queued) {
                            // 已在待发队列：同样只计数
                            val record = known ?: JSONObject()
                                .put("uploaded", false).put("count", 0)
                            record.put("count", record.optInt("count", 0) + 1)
                            record.put("lastAt", System.currentTimeMillis())
                            fingerprints.put(fingerprint, record)
                            changed = true
                            continue
                        }
                        val record = known ?: JSONObject()
                            .put("uploaded", false).put("count", 0)
                        record.put("count", record.optInt("count", 0) + 1)
                        record.put("lastAt", System.currentTimeMillis())
                        fingerprints.put(fingerprint, record)
                        payload.put("count", record.optInt("count", 1))
                        envelopes.add(Envelope(fingerprint, 0, 0L, payload))
                        queued.add(fingerprint)
                        changed = true
                    }
                    if (changed) {
                        writeFingerprints(app, fingerprints)
                        writeEnvelopes(file, envelopes.takeLast(MAX_OUTBOX_LINES))
                    }
                }.onFailure { Log.w(TAG, "入口失效入队失败", it) }
            }
            flush(app)
        }
    }

    /**
     * 原始事件 → 上报 payload（snake_case，与 records 接口同风格）。
     * 抖音版本事件自带优先（发生时钉住的），缺失时 App 侧现读已装抖音；
     * 下载器版本恒为当前构建。字段全部截断，防伪造广播灌超长串。
     */
    private fun normalize(app: Context, raw: JSONObject): JSONObject? {
        val entry = raw.optString("entry").take(200)
        val stage = raw.optString("stage").take(50)
        if (entry.isBlank() && stage.isBlank()) return null
        var douyinVersion = raw.optString("douyinVersion").take(50)
        var douyinCode = raw.optLong("douyinVersionCode", -1L)
        if (douyinCode <= 0 || douyinVersion.isBlank()) {
            val host = HostVersionProfile.readHostVersion(app)
            if (douyinCode <= 0) douyinCode = host.versionCode
            if (douyinVersion.isBlank()) douyinVersion = host.versionName.orEmpty()
        }
        val category = raw.optString("category").take(100)
        val expected = raw.optString("expectedMethod").take(200)
        val actual = raw.optString("actualMethod").take(200)
        val exceptionType = raw.optString("exceptionType").take(200)
        val fingerprint = fingerprint(
            entry, stage, category, douyinVersion, douyinCode,
            BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE,
            actual, expected, exceptionType,
        )
        val serverEntry = when {
            entry.contains("评论") -> "comment_longpress"
            entry.contains("分享") -> "share_panel"
            entry.contains("长按") -> "feed_longpress"
            entry.contains("短剧") -> "playlet_ad_skip"
            entry.contains("小游戏") -> "minigame_ad_skip"
            else -> "unknown"
        }
        val serverStage = when (stage) {
            "install" -> "inject"
            "inject", "click", "title", "download", "parse", "version_check" -> stage
            else -> "unknown"
        }
        return JSONObject()
            .put("entry", serverEntry)
            .put("stage", serverStage)
            .put("category", category)
            .put("douyin_version", douyinVersion)
            .put("douyin_version_code", douyinCode)
            .put("app_version", BuildConfig.VERSION_NAME)
            .put("app_version_code", BuildConfig.VERSION_CODE)
            .put("actual_method", actual)
            .put("expected_method", expected)
            .put("exception_type", exceptionType)
            .put("fingerprint", fingerprint)
            .put("occurred_at", raw.optLong("at", System.currentTimeMillis()))
    }

    /** 指纹：全部技术字段拼接后 SHA-256（纯函数，单测覆盖稳定性）。 */
    internal fun fingerprint(
        entry: String,
        stage: String,
        category: String,
        douyinVersion: String,
        douyinVersionCode: Long,
        downloaderVersion: String,
        downloaderVersionCode: Int,
        actualMethod: String,
        expectedMethod: String,
        exceptionType: String,
    ): String {
        val joined = listOf(
            entry, stage, category, douyinVersion, douyinVersionCode.toString(),
            downloaderVersion, downloaderVersionCode.toString(),
            actualMethod, expectedMethod, exceptionType,
        ).joinToString("\u0000")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(joined.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** reason 里形如「java.lang.NoSuchMethodError: ...」时取异常类名。 */
    private fun exceptionTypeOf(reason: String): String {
        val head = reason.substringBefore(":").trim()
        return if (head.contains(".") && head.none { it.isWhitespace() } &&
            head.substringAfterLast(".").firstOrNull()?.isUpperCase() == true
        ) {
            head.take(200)
        } else {
            ""
        }
    }

    private data class Envelope(
        val fingerprint: String,
        val attempts: Int,
        val nextRetryAt: Long,
        val payload: JSONObject,
    ) {
        fun toLine(): String = JSONObject()
            .put("fingerprint", fingerprint)
            .put("attempts", attempts)
            .put("nextRetryAt", nextRetryAt)
            .put("payload", payload)
            .toString()
    }

    private fun drainOnce(app: Context) {
        val file = File(app.filesDir, OUTBOX_FILE)
        if (!isConfigured()) return
        val snapshot = synchronized(lock) {
            if (!file.isFile) return
            readEnvelopes(file)
        }
        if (snapshot.isEmpty()) return
        val now = System.currentTimeMillis()
        val outcomes = HashMap<String, Envelope?>()
        for (envelope in snapshot) {
            if (envelope.nextRetryAt > now) continue
            if (sendOne(envelope.payload)) {
                outcomes[envelope.fingerprint] = null
            } else {
                val attempts = envelope.attempts + 1
                outcomes[envelope.fingerprint] = if (attempts >= MAX_ATTEMPTS) {
                    LogStore.w(
                        "module",
                        "入口失效上报达尝试上限丢弃：${envelope.payload.optString("entry")}",
                    )
                    null
                } else {
                    envelope.copy(
                        attempts = attempts,
                        nextRetryAt = now + backoffMs(attempts),
                    )
                }
            }
        }
        if (outcomes.isEmpty()) return
        synchronized(lock) {
            val current = readEnvelopes(file)
            val merged = current.mapNotNull { envelope ->
                if (envelope.fingerprint in outcomes) outcomes[envelope.fingerprint]
                else envelope
            }
            writeEnvelopes(file, merged.takeLast(MAX_OUTBOX_LINES))
            // 发送成功（或达上限丢弃）的指纹标已上传，后续重复只计数。
            // 达上限也标：同版本内再发也是同样结果，升级后指纹自然变化。
            val fingerprints = readFingerprints(app)
            var changed = false
            for ((fingerprint, outcome) in outcomes) {
                if (outcome == null) {
                    val record = fingerprints.optJSONObject(fingerprint)
                        ?: JSONObject().put("count", 1)
                    record.put("uploaded", true)
                    record.put("lastAt", System.currentTimeMillis())
                    fingerprints.put(fingerprint, record)
                    changed = true
                }
            }
            if (changed) writeFingerprints(app, fingerprints)
        }
    }

    private fun sendOne(payload: JSONObject): Boolean = try {
        val request = Request.Builder()
            .url(ENDPOINT)
            .addHeader("Authorization", "Bearer ${BuildConfig.SYNC_API_KEY}")
            .post(payload.toString().toRequestBody(jsonType))
            .build()
        client.newCall(request).execute().use { response ->
            if (response.isSuccessful) {
                LogStore.log(
                    "module",
                    "入口失效已上报：${payload.optString("entry")} " +
                        "抖音 ${payload.optString("douyin_version")}",
                )
                true
            } else {
                Log.w(TAG, "入口失效上报失败: HTTP ${response.code}")
                false
            }
        }
    } catch (error: Throwable) {
        Log.w(TAG, "入口失效上报异常", error)
        false
    }

    private fun backoffMs(attempts: Int): Long {
        val shift = (attempts - 1).coerceIn(0, 20)
        return (BACKOFF_BASE_MS shl shift).coerceAtMost(BACKOFF_MAX_MS)
    }

    /** 已上传指纹表：fingerprint -> {uploaded, count, lastAt}。调用方持 lock。 */
    private fun readFingerprints(app: Context): JSONObject {
        val raw = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_FINGERPRINTS, null)
        return try {
            if (raw.isNullOrBlank()) JSONObject() else JSONObject(raw)
        } catch (error: Throwable) {
            JSONObject()
        }
    }

    private fun writeFingerprints(app: Context, fingerprints: JSONObject) {
        // 超上限按 lastAt 淘汰最旧，避免 prefs 无限长
        if (fingerprints.length() > MAX_FINGERPRINTS) {
            val keys = fingerprints.keys().asSequence().toList()
                .sortedBy { fingerprints.optJSONObject(it)?.optLong("lastAt", 0L) ?: 0L }
            keys.take(fingerprints.length() - MAX_FINGERPRINTS)
                .forEach { fingerprints.remove(it) }
        }
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_FINGERPRINTS, fingerprints.toString()).apply()
    }

    private fun readEnvelopes(file: File): List<Envelope> {
        if (!file.isFile) return emptyList()
        val seen = HashSet<String>()
        val result = mutableListOf<Envelope>()
        for (line in file.readLines()) {
            if (line.isBlank()) continue
            val envelope = try {
                val json = JSONObject(line)
                val payload = json.optJSONObject("payload") ?: continue
                Envelope(
                    fingerprint = json.optString("fingerprint")
                        .ifBlank { payload.optString("fingerprint") },
                    attempts = json.optInt("attempts", 0),
                    nextRetryAt = json.optLong("nextRetryAt", 0L),
                    payload = payload,
                )
            } catch (error: Throwable) {
                null
            }
            if (envelope == null || envelope.fingerprint.isBlank()) continue
            if (!seen.add(envelope.fingerprint)) continue
            result.add(envelope)
        }
        return result
    }

    /** 原子写 outbox（同 ModuleReporter：tmp + fsync + rename）。调用方持 lock。 */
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
            file.delete()
            if (!tmp.renameTo(file)) {
                Log.w(TAG, "entry failure outbox rename failed")
            }
        }
    }
}
