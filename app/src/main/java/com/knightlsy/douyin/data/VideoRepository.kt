package com.knightlsy.douyin.data

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import java.io.IOException

/**
 * 下载进度（审查 27）：除了比例，还带已下/总字节，UI 据此算速度与 ETA。
 * totalBytes=0 表示服务端没给长度（chunked），此时 fraction 只作参考。
 */
data class DownloadProgress(
    val fraction: Float,
    val downloadedBytes: Long = 0,
    val totalBytes: Long = 0,
)

class VideoRepository {
    companion object {
        private const val TAG = "VideoRepo"
        private const val MAX_RETRY = 3
        private const val RETRY_DELAY = 1000L
        // 256KB：64KB 时一次 write 要走 4 遍系统调用，视频下载会白占 CPU 时间片；
        // 256KB 把 write() 次数压到 1/4，对 UFS/eMMC 更友好。
        private const val BUFFER_SIZE = 262_144
        /** Motion Photo 合成内存上限：超过只存静图，防低端机 OOM（审查 32）。 */
        private const val MAX_MUX_BYTES = 32L * 1024 * 1024
        // 下载大小/总时长上限（批次1 第15项，与模块侧同口径）：readTimeout
        // 只管单次读，慢速滴流能无限占任务并写满缓存；超限中止换候选/报错。
        private const val MAX_VIDEO_BYTES = 1536L * 1024 * 1024
        private const val MAX_IMAGE_BYTES = 64L * 1024 * 1024
        private const val VIDEO_DEADLINE_MS = 30 * 60_000L
        private const val IMAGE_DEADLINE_MS = 5 * 60_000L
    }

    /**
     * 图集并发上限。
     *
     * 原实现是 `imageUrls.mapIndexed { async(Dispatchers.IO) { … } }.awaitAll()` ——
     * async 不限并发，20 张图会同时开 20 条连接。三个后果：
     * 抖音 CDN 限流、每张 `body.bytes()` 全量驻留导致内存峰值、单张超时拖慢整体。
     * 但完全串行又慢。4 路是均衡点：带宽能吃满，连接数和内存也压得住。
     */
    // 图集并发上限由下载设置决定（2/4/6，默认档 4 = 原写死值），
    // 每次 downloadImages 时按当前设置建信号量，改设置立即生效。

    /** Motion Photo 合成要把整图+整段 mp4 读进内存，串行化防峰值叠加（审查 32）。 */
    private val muxSemaphore = Semaphore(1)

    /**
     * 同作品同 kind 的下载串行锁（按 contentId+kind）。
     *
     * .part/.meta 按「作品 id + 地址 hash」命名、图集状态文件按作品
     * 指纹命名、音频 mp3 按作品 id 命名 —— 同一作品两个任务并发时
     * 会共写同一批文件：.part 互相截断/错位拼接、状态文件互相覆盖。
     * 按作品串行化后第二个任务等第一个收尾再跑（断点/状态文件仍可
     * 复用），不同作品不受影响。锁表只增不删，条目是小对象，
     * 作品量级下可接受。
     */
    private val contentLocks =
        java.util.concurrent.ConcurrentHashMap<String, Mutex>()

    private fun contentLock(key: String): Mutex =
        synchronized(contentLocks) {
            val lock = contentLocks.getOrPut(key) { Mutex() }
            // 锁表有界（批次1 第15项）：超限时清掉未被持有的旧锁，
            // 正在下载/排队的锁 isLocked 为 true 不会被清，不影响串行语义。
            if (contentLocks.size > 128) {
                val it = contentLocks.entries.iterator()
                while (it.hasNext() && contentLocks.size > 128) {
                    val entry = it.next()
                    if (entry.key != key && !entry.value.isLocked) it.remove()
                }
            }
            lock
        }

    /**
     * 候选本身不合格（无视频轨/编码不可解码）：重试同一地址无意义，
     * 必须立刻换下一个候选，不进退避重试（批次1 第1项）。
     */
    private class CandidateInvalidException(message: String) : IOException(message)

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
        .retryOnConnectionFailure(true)
        .build()

    /**
     * 阻塞式 OkHttp execute 的取消桥。
     *
     * execute() 阻塞在 IO 线程上读 socket，协程取消对它毫无作用 ——
     * 原来点「取消」后下载照常跑完，再把 CANCELLED 覆盖成 COMPLETED。
     * 这里把协程取消接到 Call.cancel()：socket 被关，阻塞读立刻抛
     * IOException，再由各 catch 里的 ensureActive() 还原成 CancellationException。
     */
    private suspend fun <T> executeCancellable(call: okhttp3.Call, block: suspend (okhttp3.Response) -> T): T {
        val handle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) call.cancel()
        }
        try {
            val response = call.execute()
            try {
                return block(response)
            } finally {
                response.close()
            }
        } finally {
            handle?.dispose()
        }
    }

    private val baseHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 14; Xiaomi 14 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "zh-CN,zh;q=0.9,en;q=0.8",
        "Accept-Encoding" to "identity",
        "Connection" to "keep-alive",
        "Referer" to "https://www.douyin.com/",
        "Sec-Fetch-Dest" to "document",
        "Sec-Fetch-Mode" to "navigate",
        "Sec-Fetch-Site" to "none",
        "Upgrade-Insecure-Requests" to "1"
    )

    // ttwid 是抖音分享页必需的 Cookie，缺失时服务端返回空的 item_list（伪装成视频不存在）
    @Volatile private var cachedTtwid: String? = null
    private val ttwidMutex = kotlinx.coroutines.sync.Mutex()

    private val ttwidClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    /**
     * @param staleTtwid 下载侧 403 时传入「刚被拒的那个 ttwid」（审查 D2）：
     *   并发多路同时 403 时，第一个刷新完其余路发现缓存已换新就直接用新值，
     *   不再逐路重复注册。解析侧不传，forceRefresh 仍是无条件强制刷新。
     */
    private suspend fun fetchTtwid(
        forceRefresh: Boolean = false, staleTtwid: String? = null,
    ): String? = withContext(Dispatchers.IO) {
        if (!forceRefresh) cachedTtwid?.let { return@withContext it }
        // Mutex 防止并发场景下重复注册 ttwid
        ttwidMutex.withLock {
            if (!forceRefresh) cachedTtwid?.let { return@withContext it }
            // 已有别的路把 ttwid 刷成新值（与被拒的旧值不同）：直接复用。
            // staleTtwid 传空串表示「请求时压根没带 ttwid」，缓存里有值即新值。
            if (staleTtwid != null) {
                cachedTtwid?.takeIf { it != staleTtwid }?.let { return@withContext it }
            }
            try {
            val body = """
                {"region":"cn","aid":1768,"needFid":false,"service":"www.ixigua.com",
                 "migrate_info":{"ticket":"","source":"node"},"cbUrlProtocol":"https","union":true}
            """.trimIndent().toRequestBody("application/json".toMediaType())
            val request = Request.Builder()
                .url("https://ttwid.bytedance.com/ttwid/union/register/")
                .post(body)
                .header("User-Agent", baseHeaders["User-Agent"] ?: "Mozilla/5.0")
                .build()
            // 可取消 Call（审查 12）：解析超时/用户取消能真正打断阻塞请求
            executeCancellable(ttwidClient.newCall(request)) { resp ->
                val ck = resp.headers("Set-Cookie")
                    .firstOrNull { it.startsWith("ttwid=") }
                    ?.substringBefore(";")
                    ?.takeIf { it.length > "ttwid=".length }
                if (ck != null) {
                    cachedTtwid = ck
                    Log.d(TAG, "ttwid registered: ${ck.take(24)}...")
                } else {
                    Log.w(TAG, "ttwid register: no Set-Cookie, code=${resp.code}")
                }
                ck
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "ttwid fetch failed", e)
            null
        }
        }
    }

    /** 带状态码的 HTTP 失败：下载重试靠它区分 403（刷 ttwid）与其它错误。 */
    private class HttpStatusException(val code: Int) : IOException("HTTP $code")

    /** 下载 403 后刷新 ttwid（审查 D2）：复用解析侧 forceRefresh 通道，并发去重见 fetchTtwid。 */
    private suspend fun refreshTtwidAfter403(staleTtwid: String?): String? {
        Log.w(TAG, "下载 HTTP 403，刷新 ttwid 后重试")
        LogStore.w("dl", "下载 403，刷新 ttwid 重试")
        return fetchTtwid(forceRefresh = true, staleTtwid = staleTtwid ?: "")
    }

    private val videoIdPatterns = listOf(
        Pattern.compile("/video/(\\d+)"),
        Pattern.compile("/note/(\\d+)"),
        Pattern.compile("/slides/(\\d+)"),
        Pattern.compile("modal_id=(\\d+)"),
        Pattern.compile("aweme_id=(\\d+)")
    )

    /**
     * 从分享文案中抽出干净的短链地址。
     *
     * 抖音分享文案形如「4.35 复制打开抖音，看看【xxx的作品】… https://v.douyin.com/xxxxxx/ 09/09 :2pm …」，
     * 链接周围常粘着中文文案与时间戳。若把整段文本当 URL 请求，短链解跳必然失败。
     * 所以先用正则切出链接边界（以空白、中文字符或结尾为界），只保留链接本体。
     *
     * 匹配不到时返回 null，由调用方回退到 trim() 后的原文。
     */
    private fun extractShortLink(text: String): String? {
        val m = Pattern.compile(
            "https?://(?:[a-zA-Z0-9-]+\\.)*(?:douyin\\.com|iesdouyin\\.com|tiktok\\.com)[^\\s\\u4e00-\\u9fff]*"
        ).matcher(text)
        return if (m.find()) m.group() else null
    }

    suspend fun extractVideoId(url: String): String? = withContext(Dispatchers.IO) {
        try {
            var processedUrl = url.trim()
            if (processedUrl.contains("v.douyin.com") || processedUrl.contains("vm.tiktok.com") || processedUrl.contains("vt.tiktok.com")) {
                // 优先用抽出的干净短链，抽不到才退回原文（兼容旧行为）
                extractShortLink(processedUrl)?.let {
                    Log.d(TAG, "Short link extracted from share text")
                    processedUrl = it
                }
                processedUrl = resolveShortUrl(processedUrl)
            }
            for (pattern in videoIdPatterns) {
                val matcher = pattern.matcher(processedUrl)
                if (matcher.find()) {
                    val id = matcher.group(1)
                    Log.d(TAG, "Extracted ID: $id")
                    return@withContext id
                }
            }
            Log.d(TAG, "No ID found in: $processedUrl")
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Extract video ID failed", e)
            null
        }
    }

    /**
     * 拉取 slidesinfo 接口（App 端数据源），返回原始 JSON 文本。
     *
     * 这是实况图与高分辨率图片的唯一来源 —— 分享页接口不返回
     * `images[i].video` 与 `live_photo_type`，主图也只给 1440x1920。
     *
     * 已知坑（都踩过）：
     * - `aweme_ids` 必须是 **[数字]** —— 加引号（`["123"]`）服务端会返回空
     *   （HTTP 200 但 `aweme_details` 为 null），实测 41898B vs 260B
     * - 用 `aweme_id` 单数同样返回 null
     * - 下载图片时不带 `Accept: image/jpeg` 会拿到 webp，导致 Motion Photo 合成被跳过
     */
    private suspend fun fetchSlidesInfo(contentId: String, ttwid: String?, gen: Int): String? {
        return try {
            val idsParam = java.net.URLEncoder.encode("[$contentId]", "UTF-8")
            val url = "https://www.douyin.com/web/api/v2/aweme/slidesinfo/" +
                "?aweme_ids=$idsParam&aid=6383&device_platform=webapp" +
                "&version_code=190500&version_name=19.5.0"
            val request = Request.Builder().url(url)
                .apply { baseHeaders.forEach { (k, v) -> addHeader(k, v) } }
                .apply {
                    ttwid?.let {
                        addHeader("Cookie", it)
                        addHeader("Referer", "https://www.douyin.com/")
                    }
                }
                .build()
            executeCancellable(client.newCall(request)) { resp ->
                val body = resp.body?.string()
                if (resp.code != 200 || body.isNullOrEmpty()) {
                    Log.w(TAG, "slidesinfo HTTP ${resp.code} len=${body?.length ?: 0}")
                    null
                } else if (!body.contains("aweme_details")) {
                    Log.w(TAG, "slidesinfo no aweme_details: ${body.take(80)}")
                    null
                } else {
                    body
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "slidesinfo failed: ${e.message}")
            ParseDiag.log("slidesinfo 异常: ${e.message?.take(40)}", gen)
            null
        }
    }

    suspend fun resolveShortUrl(shortUrl: String): String = withContext(Dispatchers.IO) {
        try {
            // client 已开 followRedirects，一次 GET 后 request.url 即为最终地址
            val request = Request.Builder().url(shortUrl.trim())
                .apply { baseHeaders.forEach { (k, v) -> addHeader(k, v) } }
                .build()
            executeCancellable(client.newCall(request)) { response ->
                response.request.url.toString()
            }
        } catch (e: CancellationException) {
            // 取消不能吞：吞了上层超时/取消就形同虚设（审查 12）
            throw e
        } catch (_: Exception) {
            shortUrl
        }
    }

    suspend fun getContentInfo(context: Context, contentId: String): ContentInfo? = withContext(Dispatchers.IO) {
        val gen = ParseDiag.startSession()

        // 首选：slidesinfo 接口（App 端数据源）
        //
        // 相比分享页接口，它多给两样东西，直接决定实况图能否下载与画质高低：
        //   1. images[i].video            → 实况图的动态视频（分享页完全没有）
        //   2. images[i].live_photo_type  → 是否实况(1=是)
        //   3. 主图 2160x2880（分享页只有 1440x1920，小 50%）
        // 失败则继续走下面的分享页链路，行为与之前完全一致。
        run {
            val ttwid = fetchTtwid()
            ParseDiag.log("slidesinfo ttwid=${if (ttwid != null) "ok" else "无"}", gen)
            fetchSlidesInfo(contentId, ttwid, gen)?.let { json ->
                ParseDiag.log("slidesinfo 返回 ${json.length}B", gen)
                DouyinParser.parseItemList(json, contentId)?.let {
                    Log.d(TAG, "SUCCESS from slidesinfo")
                    return@withContext it
                }
                ParseDiag.log("slidesinfo 解析失败", gen)
            }
        }

        // 其它路由（slides 等）解析不了时由末尾的 WebView 解析通道兜底
        val tryUrls = listOf(
            "https://m.douyin.com/share/video/$contentId/",
            "https://m.douyin.com/share/note/$contentId/"
        )

        // 最多两轮：第一轮用现有 ttwid，全部失败可能是 ttwid 过期，强制刷新后重试
        repeat(2) { attempt ->
            val ttwid = fetchTtwid(forceRefresh = attempt > 0)
            ParseDiag.log("HTML轮${attempt + 1} ttwid=${if (ttwid != null) "ok" else "无"}", gen)
            for (sharePageUrl in tryUrls) {
                try {
                    Log.d(TAG, "Fetching: $sharePageUrl (attempt $attempt)")
                    val request = Request.Builder().url(sharePageUrl)
                        .apply { baseHeaders.forEach { (k, v) -> addHeader(k, v) } }
                        .apply {
                            ttwid?.let {
                                addHeader("Cookie", it)
                                addHeader("Referer", "https://www.douyin.com/")
                            }
                        }
                        .build()
                    val html = executeCancellable(client.newCall(request)) { it.body?.string() }

                    if (html.isNullOrEmpty() || html.length < 10000) {
                        Log.d(TAG, "HTML too short, skip")
                        ParseDiag.log("HTML过短(${html?.length ?: 0}B)", gen)
                        continue
                    }

                    val routerData = DouyinJsonExtract.extractRouterData(html)
                    if (routerData != null) {
                        // 诊断增强: 记录 routerData 内的关键数据块位置，判断是挖空页还是解析问题
                        val hasItemList = routerData.contains("\"item_list\"")
                        val hasVideoInfo = routerData.contains("videoInfoRes")
                        val hasDetail = routerData.contains("aweme_detail")
                        val hasEmpty = routerData.contains("\"item_list\":[]") || routerData.contains("\"item_list\": []")
                        ParseDiag.log("ROUTER_DATA ${routerData.length}B item_list=$hasItemList videoInfoRes=$hasVideoInfo detail=$hasDetail 空数组=$hasEmpty", gen)
                        val result = DouyinParser.parseRouterData(routerData, contentId)
                        if (result != null) {
                            Log.d(TAG, "SUCCESS from $sharePageUrl")
                            return@withContext result
                        }
                        ParseDiag.log("parseRouterData失败(gson/字段不匹配?)", gen)
                    }

                    val itemData = DouyinJsonExtract.extractItemList(html)
                    if (itemData != null) {
                        ParseDiag.log("item_list ${itemData.length}B", gen)
                        val result = DouyinParser.parseItemList(itemData, contentId)
                        if (result != null) {
                            Log.d(TAG, "SUCCESS (itemList) from $sharePageUrl")
                            return@withContext result
                        }
                    }

                    // 数据被挖空的典型特征：Cookie 失效/缺失，直接换下一轮刷新的 ttwid
                    if (html.contains("SYSTEM_ITEM_NOT_EXIST")) {
                        Log.w(TAG, "Empty item_list (SYSTEM_ITEM_NOT_EXIST) - ttwid invalid")
                        ParseDiag.log("item_list被挖空(NOT_EXIST)", gen)
                        break
                    }

                    Log.d(TAG, "No parseable data in this page")
                    ParseDiag.log("HTML无可解析数据(${html.length}B)", gen)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Failed: $sharePageUrl - ${e.message}")
                    ParseDiag.log("HTML异常: ${e.message?.take(40)}", gen)
                }
            }
        }

        Log.w(TAG, "ALL URLS FAILED for $contentId")
        // HTML 静态解析两轮都失败（接口变更/数据被挖空），兜底走 WebView 解析通道
        ParseDiag.log("转WebView通道", gen)
        try {
            Log.d(TAG, "Falling back to WebViewParser for $contentId")
            val json = WebViewParser(context).parse(contentId)
            if (json != null) {
                ParseDiag.log("WebView返回${json.length}B", gen)
                DouyinParser.parseRouterData(json, contentId)?.let {
                    Log.d(TAG, "SUCCESS from WebView (routerData)")
                    return@withContext it
                }
                DouyinParser.parseItemList(json, contentId)?.let {
                    Log.d(TAG, "SUCCESS from WebView (itemList/detail)")
                    return@withContext it
                }
                Log.w(TAG, "WebView returned JSON but nothing parseable")
                ParseDiag.log("WebView JSON无法解析: ${json.take(60)}", gen)
            } else {
                Log.w(TAG, "WebView parse returned null")
                ParseDiag.log("WebView返回空(超时/未命中接口)", gen)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "WebView fallback failed: ${e.message}")
            ParseDiag.log("WebView异常: ${e.message?.take(40)}", gen)
        }

        Log.w(TAG, "getContentInfo ALL FAILED for $contentId")
        null
    }



    suspend fun downloadContent(
        context: Context, contentInfo: ContentInfo,
        onProgress: (DownloadProgress) -> Unit, onFileSaved: (String) -> Unit,
        kind: DownloadKind = DownloadKind.CONTENT,
    ): DownloadResult =
        // 同作品同 kind 串行（见 contentLocks）：等锁期间可取消，
        // 取消不会进临界区碰 .part/状态文件。
        contentLock("${kind.name}:${contentInfo.id}").withLock {
            downloadContentLocked(context, contentInfo, onProgress, onFileSaved, kind)
        }

    private suspend fun downloadContentLocked(
        context: Context, contentInfo: ContentInfo,
        onProgress: (DownloadProgress) -> Unit, onFileSaved: (String) -> Unit,
        kind: DownloadKind,
    ): DownloadResult = withContext(Dispatchers.IO) {
        try {
            when {
                kind == DownloadKind.AUDIO && contentInfo is ContentInfo.Video ->
                    downloadAudio(context, contentInfo, onProgress, onFileSaved)
                kind == DownloadKind.COVER ->
                    downloadCover(context, contentInfo, onProgress, onFileSaved)
                else -> when (contentInfo) {
                is ContentInfo.Video -> {
                    // 依次尝试候选清晰度（用户选的档位起步，向下依次降级），首个成功的即采用。
                    // 某个档位不可用时自动降到下一档，不再直接报「下载失败」。
                    val settings = DownloadSettings(context)
                    val videoBase = DownloadSettings.baseName(
                        settings.naming(), contentInfo.author, contentInfo.title, contentInfo.id,
                    ) ?: "Douyin_Video_${contentInfo.id}"
                    // ratio 阶梯在前，治理兜底（镜像/bit_rate/download_addr）
                    // 在后：阶梯失败或轨校验不合格时自动换候选（批次1 第1项）。
                    val candidates = (contentInfo.candidateUrls.ifEmpty { listOf(contentInfo.videoUrl) }
                        + contentInfo.fallbackUrls).distinct()
                    var saved: String? = null
                    var lastErr: String? = null
                    for ((i, u) in candidates.withIndex()) {
                        if (u.isBlank()) continue
                        // 每档重置：上一档的错误不能残留成最终报错（审查 D3）
                        lastErr = null
                        try {
                            saved = downloadVideoWithRetry(
                                context, u, videoBase, contentInfo.id, onProgress,
                                hasMoreCandidates = i < candidates.size - 1,
                            )
                            break
                        } catch (e: CancellationException) {
                            // 取消不是「这一档失败」：不能降级重试，更不能吞掉
                            throw e
                        } catch (e: Exception) { lastErr = e.message }
                        if (i < candidates.size - 1) {
                            Log.w(TAG, "清晰度降级: ${u.take(60)} 失败，尝试下一档")
                            LogStore.log("dl", "清晰度降级: 第${i + 1}档失败(${lastErr?.take(40) ?: "无错误信息"})，尝试下一档")
                        }
                    }
                    if (saved != null) { onFileSaved(saved); DownloadResult(true, listOf(saved)) }
                    else DownloadResult(false, error = lastErr ?: "下载视频失败")
                }
                is ContentInfo.ImageCollection -> {
                    val settings = DownloadSettings(context)
                    val imageBase = DownloadSettings.baseName(
                        settings.naming(), contentInfo.author, contentInfo.title, contentInfo.id,
                    ) ?: "Douyin_${contentInfo.id}"
                    val (r, failed) = downloadImages(context, contentInfo.id, contentInfo.imageUrls, imageBase, contentInfo.animatedUrls, onProgress, onFileSaved, contentInfo.imageCandidateUrls)
                    // 部分失败不能报全成功：20 张只下到 1 张时旧代码 success=true，
                    // 界面显示完成、计成功数，用户根本不知道丢了图。
                    // 全失败=失败；部分成功=success 但 error 带明丢了几张，
                    // 上层据此在任务卡上提示（DownloadStatus 无部分成功档，不新增枚举）。
                    when {
                        r.isEmpty() -> DownloadResult(false, r, "下载图片失败")
                        failed > 0 -> DownloadResult(
                            true, r,
                            "部分图片下载失败：成功 ${r.size} 张，失败 $failed 张（共 ${contentInfo.imageUrls.size} 张）"
                        )
                        else -> DownloadResult(true, r)
                    }
                }
                }
            }
        } catch (e: CancellationException) {
            // 取消必须上抛：吞掉会让上层把 CANCELLED 覆盖成 FAILED/COMPLETED
            throw e
        } catch (e: Exception) { DownloadResult(false, error = e.message) }
    }

    /**
     * 探测某个播放地址的文件大小（审查 23：选画质前先知道多大）。
     * 先 HEAD，拿不到长度再用 Range: bytes=0-0 从 Content-Range 读总长。
     * 任何失败返回 null（UI 显示「大小未知」），不阻塞选择。
     */
    suspend fun probeSize(url: String): Long? = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext null
        val ttwid = fetchTtwid()
        fun baseRequest() = Request.Builder().url(url).apply {
            baseHeaders.forEach { (k, v) -> addHeader(k, v) }
            ttwid?.let { addHeader("Cookie", it) }
        }
        try {
            val head = executeCancellable(client.newCall(baseRequest().head().build())) { resp ->
                if (resp.isSuccessful) resp.body?.contentLength()?.takeIf { it > 0 } else null
            }
            if (head != null) return@withContext head
            executeCancellable(
                client.newCall(baseRequest().header("Range", "bytes=0-0").build())
            ) { resp ->
                // Content-Range: bytes 0-0/1234567
                resp.header("Content-Range")?.substringAfter('/')?.toLongOrNull()?.takeIf { it > 0 }
                    ?: resp.body?.contentLength()?.takeIf { it > 1 }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "probeSize failed: ${e.message}")
            null
        }
    }

    /**
     * 只要音频（审查 23）：下最低档视频到 .part，复用 hook 的转码链出 MP3 入库。
     * 音频源走与视频相同的断点续传核心（downloadToPart）：中断/取消/转码失败
     * 都保留 .part，下次同地址 Range 续传，不再整首重下。
     */
    private suspend fun downloadAudio(
        context: Context, video: ContentInfo.Video,
        onProgress: (DownloadProgress) -> Unit, onFileSaved: (String) -> Unit,
    ): DownloadResult {
        // 音频不需要画质：从最低档起步省流量，失败再向上换档
        val candidates = (video.candidateUrls.ifEmpty { listOf(video.videoUrl) }.reversed()
            + video.fallbackUrls).distinct()
        val dir = File(context.cacheDir, "dd-audio").also { it.mkdirs() }
        cleanupStaleParts(dir)
        val safeId = video.id.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val mp3 = File(dir, "out_${safeId}.mp3")
        var lastErr: String? = null
        var sourcePart: File? = null
        var sourceMeta: File? = null
        try {
            var downloaded = false
            for (u in candidates) {
                if (u.isBlank()) continue
                // 每档重置错误，不让上一档的失败残留成最终报错（审查 D3）
                lastErr = null
                // 每档一个 .part（地址不同文件不同，不能混续）
                val part = File(dir, "src_${safeId}_${u.hashCode()}.part")
                val meta = File(dir, "src_${safeId}_${u.hashCode()}.meta")
                try {
                    downloadToPart(u, part, meta, requireVideoTrack = false) { p ->
                        onProgress(
                            DownloadProgress(
                                (p.fraction * 0.8f).coerceIn(0f, 1f),
                                p.downloadedBytes, p.totalBytes,
                            )
                        )
                    }
                    sourcePart = part
                    sourceMeta = meta
                    downloaded = true
                    break
                } catch (e: CancellationException) {
                    // 取消保留 .part，下次重试从断点续
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    lastErr = e.message
                }
            }
            if (!downloaded) return DownloadResult(false, error = lastErr ?: "音频下载失败")
            val source = sourcePart ?: return DownloadResult(false, error = "音频下载失败")
            currentCoroutineContext().ensureActive()
            // 转码是阻塞 CPU 活（MediaCodec+MP3 编码），跑在 IO 线程；
            // 取消在转码中途打不断，结束后 ensureActive 兜底不入库。
            // 转码/保存失败保留完整 .part，重试时 downloadToPart 直接复用不重下。
            com.zz.douyin.hook.AudioTranscoder.toMp3(source, mp3)
            currentCoroutineContext().ensureActive()
            if (!mp3.exists() || mp3.length() == 0L) {
                return DownloadResult(false, error = "音频提取失败（该视频可能没有音轨）")
            }
            onProgress(DownloadProgress(0.95f, mp3.length(), mp3.length()))
            val saved = saveAudioFile(context, mp3, "Douyin_Audio_${video.id}")
                ?: return DownloadResult(false, error = "音频保存失败")
            // 全部成功才清 .part；此前任何失败都留着供重试续传/复用
            source.delete()
            sourceMeta?.delete()
            onProgress(DownloadProgress(1f, mp3.length(), mp3.length()))
            onFileSaved(saved)
            return DownloadResult(true, listOf(saved))
        } finally {
            mp3.delete()
        }
    }

    /** 只要封面（审查 23）：走单图流式落盘链（含空文件/格式校验）。 */
    private suspend fun downloadCover(
        context: Context, info: ContentInfo,
        onProgress: (DownloadProgress) -> Unit, onFileSaved: (String) -> Unit,
    ): DownloadResult {
        if (info.coverUrl.isBlank()) return DownloadResult(false, error = "这个作品没有封面地址")
        val ttwid = fetchTtwid()
        val saved = downloadSingleImage(context, listOf(info.coverUrl), "Douyin_Cover_${info.id}", ttwid, null)
            ?: return DownloadResult(false, error = "封面下载失败")
        onProgress(DownloadProgress(1f))
        onFileSaved(saved)
        return DownloadResult(true, listOf(saved))
    }

    /** Content-Range 解析结果；total=-1 表示服务端给了 `*`（总长未知）。 */
    private data class ContentRange(val start: Long, val end: Long, val total: Long)

    /** 解析 `bytes start-end/total`（照模块侧 VideoDownloader.parseContentRange），格式不对返回 null。 */
    private fun parseContentRange(header: String?): ContentRange? {
        val value = header?.trim() ?: return null
        if (!value.startsWith("bytes ")) return null
        val rest = value.substring("bytes ".length)
        val dash = rest.indexOf('-')
        val slash = rest.indexOf('/')
        if (dash <= 0 || slash <= dash) return null
        val start = rest.substring(0, dash).trim().toLongOrNull() ?: return null
        val end = rest.substring(dash + 1, slash).trim().toLongOrNull() ?: return null
        val totalText = rest.substring(slash + 1).trim()
        val total = if (totalText == "*") -1L else totalText.toLongOrNull() ?: return null
        return ContentRange(start, end, total)
    }

    /** 解析 416 的 bytes 星号/total，拿不到返回 -1。 */
    private fun parse416Total(header: String?): Long {
        val value = header?.trim() ?: return -1L
        if (!value.startsWith("bytes */")) return -1L
        return value.substringAfter('/').trim().toLongOrNull() ?: -1L
    }

    /**
     * 续传边车 meta：第一行校验器（ETag/Last-Modified，可空），第二行总长（可空）。
     * 旧版 meta 只有一行校验器，照常兼容（总长未知）。
     */
    private fun readPartMeta(meta: File): Pair<String?, Long> = runCatching {
        if (!meta.isFile) return@runCatching null to 0L
        val lines = meta.readText().lines()
        val validator = lines.getOrNull(0)?.trim()?.takeIf { it.isNotEmpty() }
        val total = lines.getOrNull(1)?.trim()?.toLongOrNull() ?: 0L
        validator to total
    }.getOrDefault(null to 0L)

    private fun writePartMeta(meta: File, validator: String?, total: Long) {
        if (validator.isNullOrEmpty() && total <= 0) return
        // 写失败只是少一层校验，不能因此让下载失败
        runCatching {
            meta.writeText("${validator ?: ""}\n${if (total > 0) total else ""}")
        }
    }

    /**
     * 断点续传下载核心（视频/音频共用，审查 D1/D2/D3）：
     * 落 `.part` + `.meta`（校验器/总长），失败/取消保留，下次同地址
     * 带 Range + If-Range 续传。返回完整文件字节数。
     *
     * - 206 必须校验 Content-Range 起始偏移 == 本地 .part 长度
     *   （照模块侧 VideoDownloader），不符/总长变化说明 CDN 换了文件，
     *   丢弃半成品整份重下，绝不拼错位数据。
     * - 403 刷新 ttwid 后重试一次（不占用普通重试次数）。
     * - 非 2xx / 空 body / 不完整 / 非 MP4 统一抛错进退避重试，
     *   最终抛的是最后一次的错误，不残留旧错误。
     * - .part 已完整（长度 == meta 总长，上轮发布/转码失败留下的）
     *   先校验文件头直接复用，不发 Range 请求，避免 416 把整份删掉。
     * - 416 时用 bytes 星号/total 核对：本地恰好完整就复用，
     *   否则才作废重下。
     */
    private suspend fun downloadToPart(
        url: String, part: File, meta: File,
        requireVideoTrack: Boolean = true,
        onProgress: (DownloadProgress) -> Unit,
    ): Long {
        var failures = 0
        var ttwidRefreshed = false
        var ttwid = fetchTtwid()
        while (true) {
            try {
                // 并发路刚刷新的 ttwid 直接跟上，不再用旧值撞一次 403
                cachedTtwid?.let { ttwid = it }
                // 续传前先验已有文件头：上次写进垃圾数据就整份丢掉重下，
                // 不能在垃圾后面续出一个永远打不开的文件。
                if (part.exists() && part.length() > 0 && !hasMp4Header(part)) {
                    part.delete(); meta.delete()
                }
                var (validator, knownTotal) =
                    if (part.exists() && part.length() > 0) readPartMeta(meta) else null to 0L
                var resumeFrom = if (part.exists()) part.length() else 0L
                if (knownTotal > 0 && resumeFrom > knownTotal) {
                    // 本地比记录的总长还长：不是同一份文件，作废从头
                    part.delete(); meta.delete()
                    validator = null; knownTotal = 0L; resumeFrom = 0L
                }
                if (knownTotal > 0 && resumeFrom == knownTotal) {
                    // 完整 .part：上轮下载完但发布/转码失败。校验已在上面
                    // 过了文件头，再过轨道校验才复用（批次1：纯音轨文件
                    // 不许靠复用路径绕过校验发布），不发 Range 撞 416。
                    if (requireVideoTrack) {
                        try {
                            validateVideoTracks(part)
                        } catch (e: CandidateInvalidException) {
                            part.delete(); meta.delete()
                            throw e
                        }
                    }
                    LogStore.log("dl", "复用完整下载文件 ${resumeFrom}B，跳过重新下载")
                    onProgress(DownloadProgress(1f, resumeFrom, knownTotal))
                    return knownTotal
                }
                val request = Request.Builder().url(url).apply {
                    baseHeaders.forEach { (k, v) -> addHeader(k, v) }
                    ttwid?.let { addHeader("Cookie", it) }
                    if (resumeFrom > 0) {
                        header("Range", "bytes=$resumeFrom-")
                        validator?.let { header("If-Range", it) }
                    }
                }.build()
                val job = currentCoroutineContext()[Job]
                return executeCancellable(client.newCall(request)) { response ->
                    if (response.code == 416) {
                        val total416 = parse416Total(response.header("Content-Range"))
                        if (total416 > 0 && resumeFrom == total416 && hasMp4Header(part)) {
                            // 本地恰好是完整文件：过轨道校验后记总长复用；
                            // 纯音轨文件不许靠 416 路径绕过校验（批次1）。
                            if (requireVideoTrack) {
                                try {
                                    validateVideoTracks(part)
                                } catch (e: CandidateInvalidException) {
                                    part.delete(); meta.delete()
                                    throw e
                                }
                            }
                            writePartMeta(meta, validator, total416)
                            onProgress(DownloadProgress(1f, resumeFrom, total416))
                            return@executeCancellable total416
                        }
                        part.delete(); meta.delete()
                        throw IOException(
                            "断点已失效（本地 ${resumeFrom}B，服务端 ${total416}B），重新下载"
                        )
                    }
                    if (response.code == 403) throw HttpStatusException(403)
                    if (!response.isSuccessful) throw HttpStatusException(response.code)
                    val body = response.body
                        ?: throw IOException("下载内容为空（无响应体）")
                    val append = resumeFrom > 0 && response.code == 206
                    var total = body.contentLength()
                    if (response.code == 206) {
                        val range = parseContentRange(response.header("Content-Range"))
                        // 审查 D1：起始偏移必须等于本地 .part 长度，
                        // 否则拼出来的是错位文件，丢弃整份重下
                        if (range == null || range.start != resumeFrom ||
                            range.end < range.start ||
                            (range.total > 0 && range.end >= range.total)
                        ) {
                            part.delete(); meta.delete()
                            throw IOException(
                                "Content-Range 起始偏移不匹配（期望 $resumeFrom，" +
                                    "实际 ${response.header("Content-Range")}），重新下载"
                            )
                        }
                        if (knownTotal > 0 && range.total > 0 && range.total != knownTotal) {
                            part.delete(); meta.delete()
                            throw IOException(
                                "续传文件总长已变化（期望 $knownTotal，实际 ${range.total}），重新下载"
                            )
                        }
                        total = when {
                            range.total > 0 -> range.total
                            knownTotal > 0 -> knownTotal
                            body.contentLength() > 0 -> resumeFrom + body.contentLength()
                            else -> -1L
                        }
                    }
                    // 记校验器+总长给下次续传校验（ETag 优先，其次 Last-Modified）；
                    // 先记 meta 再写数据，中途断了下次也能校验是不是同一文件
                    val newValidator = response.header("ETag")
                        ?: response.header("Last-Modified") ?: validator
                    writePartMeta(meta, newValidator, total)
                    if (body.contentLength() == 0L) {
                        throw IOException("下载内容为空（0 字节）")
                    }
                    if (append) {
                        LogStore.log("dl", "断点续传: 已有 ${resumeFrom}B，继续下载")
                    }
                    FileOutputStream(part, append).use { out ->
                        writeWithProgress(
                            body.byteStream(), out,
                            totalSize = total,
                            onProgress = onProgress, job = job,
                            initialBytes = if (append) resumeFrom else 0L,
                            expectMp4 = !append,
                            maxBytes = MAX_VIDEO_BYTES,
                            deadlineMs = VIDEO_DEADLINE_MS,
                        )
                    }
                    if (!part.exists() || part.length() == 0L) {
                        part.delete(); meta.delete()
                        throw IOException("下载内容为空")
                    }
                    if (append && part.length() == resumeFrom) {
                        throw IOException("下载不完整：续传未收到新数据")
                    }
                    if (total > 0 && part.length() != total) {
                        throw IOException(
                            "下载不完整: 期望 $total 字节，实际 ${part.length()} 字节"
                        )
                    }
                    if (!hasMp4Header(part)) {
                        part.delete(); meta.delete()
                        throw IOException("下载内容不是有效的 MP4（可能被风控拦截）")
                    }
                    // 轨道校验后才算下载完成（批次1 第1项）：无视频轨
                    // （DASH 音轨地址）删半成品并换候选，不发布坏文件。
                    if (requireVideoTrack) {
                        try {
                            validateVideoTracks(part)
                        } catch (e: CandidateInvalidException) {
                            part.delete(); meta.delete()
                            throw e
                        }
                    }
                    // 流正常结束即完整：chunked 总长未知也记实际长度，
                    // 发布/转码失败时下一轮靠它走完整复用，不发 Range 撞 416
                    writePartMeta(meta, newValidator, part.length())
                    part.length()
                }
            } catch (e: CancellationException) {
                // 取消/暂停：.part 保留，下次重试/继续从断点续
                throw e
            } catch (e: Exception) {
                // Call.cancel() 让阻塞读抛的是 IOException，不是 CancellationException；
                // 已取消时 ensureActive 在这里把它还原成取消，阻止无谓重试
                currentCoroutineContext().ensureActive()
                // 候选不合格重试同址无意义：立刻上抛换候选（批次1）
                if (e is CandidateInvalidException) throw e
                // 内容本身无效（空/非 MP4）时半成品不能留着续传
                if (e.message?.contains("不是有效的 MP4") == true ||
                    e.message?.contains("内容为空") == true
                ) {
                    part.delete(); meta.delete()
                }
                // 403 多半是 ttwid 过期：刷新后重试，不占用普通重试次数（审查 D2）
                if (e is HttpStatusException && e.code == 403 && !ttwidRefreshed) {
                    ttwidRefreshed = true
                    ttwid = refreshTtwidAfter403(ttwid)
                    continue
                }
                failures++
                if (failures >= MAX_RETRY) throw e
                // 退避：非 2xx/空 body/不完整都走这里，节奏统一（审查 D3）
                delay(RETRY_DELAY * failures)
            }
        }
    }

    /**
     * 视频下载（审查 25 真续传 + 14 空文件判失败 + D1/D2/D3）：
     * 下载段走 downloadToPart 续传核心；发布段（saveVideoFile）单独重试——
     * 发布失败时完整 .part 保留，每轮先校验完整性再决定直接发布 /
     * 回下载段续传 / 清理重下，不再带着完整文件去撞 416 被删整份。
     */
    private suspend fun downloadVideoWithRetry(
        context: Context, url: String, fileName: String, contentId: String,
        onProgress: (DownloadProgress) -> Unit,
        hasMoreCandidates: Boolean = false,
    ): String {
        val dir = File(context.cacheDir, "dd-downloads").also { it.mkdirs() }
        cleanupStaleParts(dir)
        val safeId = contentId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val part = File(dir, "${safeId}_${url.hashCode()}.part")
        val meta = File(dir, "${safeId}_${url.hashCode()}.meta")
        // 下载段内部已做退避重试/403 刷 ttwid/续传校验，失败直接上抛换档
        downloadToPart(url, part, meta, onProgress = onProgress)
        var lastError: Exception? = null
        repeat(MAX_RETRY) { attempt ->
            // 每轮重置：上一轮的落盘错误不能残留成最终报错（审查 D3）
            lastError = null
            try {
                val (_, knownTotal) = readPartMeta(meta)
                val len = if (part.exists()) part.length() else 0L
                val complete = len > 0 && hasMp4Header(part) &&
                    (knownTotal <= 0 || len == knownTotal)
                if (!complete) {
                    // 超长/坏头先清理，不完整则回下载段带 Range 续传
                    if (len > 0 && (!hasMp4Header(part) ||
                            (knownTotal > 0 && len > knownTotal))
                    ) {
                        part.delete(); meta.delete()
                    }
                    downloadToPart(url, part, meta, onProgress = onProgress)
                }
                // 编码不可解码（ByteVC1 等私有编码）：还有候选就换候选，
                // 最后一个候选才降级发布并留日志（与模块侧同语义）。
                val undecodable = undecodableVideoMime(part)
                if (undecodable != null && hasMoreCandidates) {
                    throw CandidateInvalidException(
                        "候选编码不可解码（$undecodable），尝试下一个地址"
                    )
                }
                if (undecodable != null) {
                    LogStore.w("dl", "视频编码不可解码（$undecodable），无其它候选，降级保存")
                }
                // 发布进相册；发布期间不再报进度（本地拷贝很快，
                // 报了会让进度条从 100% 倒退重走一遍）
                val job = currentCoroutineContext()[Job]
                val saved = FileInputStream(part).use { input ->
                    saveVideoFile(context, input, part.length(), fileName, {}, job)
                } ?: throw IOException("保存视频失败（MediaStore 插入失败）")
                val doneBytes = part.length()
                part.delete(); meta.delete()
                onProgress(DownloadProgress(1f, doneBytes, doneBytes))
                return saved
            } catch (e: CancellationException) {
                // 取消/暂停：完整 .part 保留，下次直接发布不重下
                throw e
            } catch (e: CandidateInvalidException) {
                // 换候选：完整 .part 保留，下次同候选靠复用校验快速跳过
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                lastError = e
                // 落盘失败与下载失败同节奏退避（审查 D3）
                if (attempt < MAX_RETRY - 1) delay(RETRY_DELAY * (attempt + 1))
            }
        }
        throw lastError ?: Exception("Download failed")
    }

    /** 清理超过 7 天的续传半成品，避免 cache 只涨不消。 */
    private fun cleanupStaleParts(dir: File) {
        val cutoff = System.currentTimeMillis() - 7L * 24 * 3600 * 1000
        dir.listFiles()?.forEach { f ->
            if (f.lastModified() < cutoff) f.delete()
        }
    }

    /** 文件头是否为 MP4（第 4..7 字节 ftyp）。 */
    private fun hasMp4Header(file: File): Boolean = runCatching {
        FileInputStream(file).use { input ->
            val head = ByteArray(12)
            val n = input.read(head)
            n >= 12 && head[4] == 'f'.code.toByte() && head[5] == 't'.code.toByte() &&
                head[6] == 'y'.code.toByte() && head[7] == 'p'.code.toByte()
        }
    }.getOrDefault(false)

    /**
     * 轨道校验（批次1 第1项）：必须有视频轨才发布。无视频轨 = 拿到了
     * DASH 音轨地址，抛 CandidateInvalidException 换候选；无音轨只记
     * 日志不判死（本身无声的视频合法存在，与模块侧 inspectVideo 同语义）。
     * 提取器打不开同样判候选不合格——文件头是 ftyp 不等于能播。
     */
    private fun validateVideoTracks(file: File) {
        val extractor = android.media.MediaExtractor()
        var videoMime: String? = null
        var audioMime: String? = null
        try {
            try {
                extractor.setDataSource(file.absolutePath)
            } catch (e: Exception) {
                throw CandidateInvalidException("下载的文件不是有效的 MP4（轨道解析失败）")
            }
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i)
                    .getString(android.media.MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && videoMime == null) videoMime = mime
                if (mime.startsWith("audio/") && audioMime == null) audioMime = mime
            }
        } finally {
            extractor.release()
        }
        if (videoMime == null) {
            throw CandidateInvalidException("下载的文件没有画面（拿到的是音轨地址）")
        }
        if (audioMime == null) {
            LogStore.w("dl", "视频没有音轨（可能是无声视频或 DASH 单轨），照常保存")
        }
    }

    /**
     * 视频轨编码系统不可解码时返回其 MIME，可解码/查不出返回 null。
     * 查询失败按可解码处理，不误杀正常视频（与模块侧 canDecode 同语义）。
     */
    private fun undecodableVideoMime(file: File): String? {
        val extractor = android.media.MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(android.media.MediaFormat.KEY_MIME)
                    ?: continue
                if (!mime.startsWith("video/")) continue
                if (mime.startsWith("video/avc") || mime.startsWith("video/mp4v")) {
                    return null
                }
                if (mime.lowercase().contains("bytevc1")) return mime
                val width = if (format.containsKey(android.media.MediaFormat.KEY_WIDTH)) {
                    format.getInteger(android.media.MediaFormat.KEY_WIDTH)
                } else 0
                val height = if (format.containsKey(android.media.MediaFormat.KEY_HEIGHT)) {
                    format.getInteger(android.media.MediaFormat.KEY_HEIGHT)
                } else 0
                return try {
                    val list = android.media.MediaCodecList(
                        android.media.MediaCodecList.REGULAR_CODECS
                    )
                    val probe = android.media.MediaFormat.createVideoFormat(
                        mime, maxOf(width, 2), maxOf(height, 2)
                    )
                    if (list.findDecoderForFormat(probe) == null) mime else null
                } catch (e: Exception) {
                    null
                }
            }
            return null
        } catch (e: Exception) {
            // 轨道解析失败已由 validateVideoTracks 判死，这里不重复判
            return null
        } finally {
            extractor.release()
        }
    }

    /**
     * 自定义下载目录（SAF）：选了目录时 App 内下载写到所选目录，
     * 没选返回 null 走默认相册逻辑。写失败抛错由调用方重试/报错，
     * 不静默改落相册（用户明确选了目录，落别处更困惑）。
     */
    private fun saveToCustomDir(
        context: Context,
        input: InputStream,
        fileName: String,
        mimeType: String,
    ): String? {
        val treeUri = DownloadSettings(context).saveDirUri() ?: return null
        val docId = DocumentsContract.getTreeDocumentId(treeUri)
        val parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        val created = DocumentsContract.createDocument(
            context.contentResolver, parent, mimeType, fileName,
        ) ?: throw IOException("无法在所选目录创建文件")
        try {
            val out = context.contentResolver.openOutputStream(created, "w")
                ?: throw IOException("无法写入所选目录")
            out.use { input.copyTo(it, BUFFER_SIZE) }
            return created.toString()
        } catch (e: Exception) {
            runCatching { DocumentsContract.deleteDocument(context.contentResolver, created) }
            throw e
        }
    }

    /** MP3 入库：Music/<相册名>（API 29+ MediaStore.Audio，旧版直写公共目录）。 */
    private fun saveAudioFile(context: Context, mp3: File, fileName: String): String? {
        val album = DownloadSettings(context).albumName()
        val fullFileName = "${fileName}_${System.currentTimeMillis()}.mp3"
        FileInputStream(mp3).use { input ->
            saveToCustomDir(context, input, fullFileName, "audio/mpeg")
        }?.let { return it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val cv = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, fullFileName)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/mpeg")
                put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/" + album)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cv)
                ?: return null
            try {
                val pfd = context.contentResolver.openFileDescriptor(uri, "w")
                    ?: throw IOException("openFileDescriptor 返回 null: $uri")
                pfd.use {
                    FileOutputStream(it.fileDescriptor).use { out ->
                        FileInputStream(mp3).use { input -> input.copyTo(out, BUFFER_SIZE) }
                    }
                }
                cv.clear(); cv.put(MediaStore.Audio.Media.IS_PENDING, 0)
                context.contentResolver.update(uri, cv, null, null)
                return uri.toString()
            } catch (e: Exception) {
                context.contentResolver.delete(uri, null, null)
                throw e
            }
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), album
            ).also { it.mkdirs() }
            val file = File(dir, fullFileName)
            var written = false
            try {
                FileOutputStream(file).use { out ->
                    FileInputStream(mp3).use { input -> input.copyTo(out, BUFFER_SIZE) }
                }
                written = true
            } finally {
                if (!written) file.delete()
            }
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf("audio/mpeg"), null)
            return file.absolutePath
        }
    }

    private fun saveVideoFile(context: Context, inputStream: InputStream, contentLength: Long, fileName: String, onProgress: (DownloadProgress) -> Unit, job: Job? = null): String? {
        // 空间预检（审查条目 24）：声明了长度且明显装不下时直接报清楚，
        // 不要下到一半才 ENOSPC。留 10MB 余量给系统和其它写入。
        val available = DownloadSettings.availableBytes()
        if (contentLength > 0 && available >= 0 && available < contentLength + 10L * 1024 * 1024) {
            throw IOException(
                "存储空间不足：需要约 ${contentLength / 1048576}MB，" +
                    "可用约 ${available / 1048576}MB，清理后重试"
            )
        }
        val album = DownloadSettings(context).albumName()
        val fullFileName = "${fileName}_${System.currentTimeMillis()}.mp4"
        saveToCustomDir(context, inputStream, fullFileName, "video/mp4")
            ?.let { return it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val cv = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fullFileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/" + album)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv) ?: return null
            try {
                // openFileDescriptor 返回 null 时旧代码 ?.use 直接跳过写入，
                // 随后照样 IS_PENDING=0 报成功，相册里留一个 0 字节文件。
                // null 必须判失败，走 catch 把空条目删掉。
                val pfd = context.contentResolver.openFileDescriptor(uri, "w")
                    ?: throw IOException("openFileDescriptor 返回 null: $uri")
                pfd.use {
                    FileOutputStream(it.fileDescriptor).use { out -> writeWithProgress(inputStream, out, contentLength, onProgress, job) }
                }
                cv.clear(); cv.put(MediaStore.Video.Media.IS_PENDING, 0)
                context.contentResolver.update(uri, cv, null, null)
                return uri.toString()
            } catch (e: Exception) {
                context.contentResolver.delete(uri, null, null)
                throw e
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), album).also { it.mkdirs() }
            val file = File(dir, fullFileName)
            // legacy 路径没有 MediaStore 的 IS_PENDING 回滚：写一半失败/取消时半截文件
            // 会永久留在 Movies/Douyin（重试用新时间戳再写一个）。与 hook 侧
            // VideoDownloader.publishFile 的清理对齐：未完整写入则删除。
            var written = false
            try {
                FileOutputStream(file).use {
                    writeWithProgress(inputStream, it, contentLength, onProgress, job)
                }
                written = true
            } finally {
                if (!written) file.delete()
            }
            // legacy 直写公共目录不经 MediaStore，不扫描相册就看不到这个文件
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf("video/mp4"), null)
            return file.absolutePath
        }
    }

    private fun writeWithProgress(
        inputStream: InputStream, outputStream: OutputStream, totalSize: Long,
        onProgress: (DownloadProgress) -> Unit, job: Job? = null,
        initialBytes: Long = 0L, expectMp4: Boolean = false,
        maxBytes: Long = 0L, deadlineMs: Long = 0L,
    ) {
        val startedAt = System.currentTimeMillis()
        val buffer = ByteArray(BUFFER_SIZE)
        var totalRead = 0L
        var lastPct = -1
        var lastEmitMs = 0L
        var bytesRead: Int
        // 文件头捕获：chunked 截断/风控 HTML 页靠它判失败（审查 14）
        val head = ByteArray(12)
        var headFilled = 0
        while (inputStream.read(buffer).also { bytesRead = it } != -1) {
            // 每块查一次取消：阻塞读靠 Call.cancel() 打断，但读已返回的
            // 这一块仍会落盘；没有这行，取消后还会把剩余缓冲写完才停。
            job?.ensureActive()
            // 大小/总时长 watchdog（批次1 第15项）：慢速滴流与超大文件
            // 不许无限占任务；超限抛错由上层换候选/报错，半成品按既有
            // 续传语义保留（超限文件本身续传也救不了的由轨校验清理）。
            if (maxBytes > 0 && initialBytes + totalRead + bytesRead > maxBytes) {
                throw IOException("下载内容超过大小上限（${maxBytes / 1048576}MB）")
            }
            if (deadlineMs > 0 && System.currentTimeMillis() - startedAt > deadlineMs) {
                throw IOException("下载超时（超过 ${deadlineMs / 60000} 分钟），已中止")
            }
            if (headFilled < head.size) {
                val n = minOf(head.size - headFilled, bytesRead)
                buffer.copyInto(head, headFilled, 0, n)
                headFilled += n
            }
            outputStream.write(buffer, 0, bytesRead)
            totalRead += bytesRead
            val downloaded = initialBytes + totalRead
            if (totalSize > 0) {
                val pct = (downloaded * 100 / totalSize).toInt().coerceAtMost(100)
                val now = System.currentTimeMillis()
                // 双闸：进度至少 +1% 且距上次回调 ≥120ms，才上报一次。
                if (pct != lastPct && (now - lastEmitMs >= 120 || downloaded >= totalSize)) {
                    onProgress(DownloadProgress(pct / 100f, downloaded, totalSize))
                    lastPct = pct
                    lastEmitMs = now
                }
            } else {
                // 总大小未知（chunked）：比例给 0，但字节数照报，速度还能算
                val now = System.currentTimeMillis()
                if (now - lastEmitMs >= 250) {
                    onProgress(DownloadProgress(0f, downloaded, 0L))
                    lastEmitMs = now
                }
            }
        }
        // 空文件判失败（审查 14）：CDN 回 0 字节旧版直接报成功，
        // 相册里留一个打不开的空视频。
        if (totalRead == 0L && initialBytes == 0L) {
            throw IOException("下载内容为空（0 字节）")
        }
        if (expectMp4 && (headFilled < 12 ||
                head[4] != 'f'.code.toByte() || head[5] != 't'.code.toByte() ||
                head[6] != 'y'.code.toByte() || head[7] != 'p'.code.toByte())
        ) {
            throw IOException("下载内容不是有效的 MP4（可能被风控拦截）")
        }
        // 完整性校验：声明了长度就必须对得上（续传时 totalSize 是文件总长）。
        if (totalSize > 0 && initialBytes + totalRead != totalSize) {
            throw IOException("下载不完整: 期望 $totalSize 字节，实际 ${initialBytes + totalRead} 字节")
        }
        outputStream.flush()
        onProgress(DownloadProgress(1f, initialBytes + totalRead, totalSize.coerceAtLeast(0)))
    }

    /**
     * 批量下载图集。animatedUrls 与 imageUrls 一一对应：非 null 表示该图是实况图(Live Photo)，
     * 同时下载其动态视频版本（MP4，存 Movies/Douyin），小米等支持动态照片的相册可辨识。
     *
     * 返回 (成功落盘的路径, 失败张数)。失败必须计数并记日志 ——
     * 旧实现单张失败被 catch 吞成 null，上层只看成功列表非空就报全成功。
     *
     * 重试只补失败张：每张成功立刻把 (下标 → 落盘路径) 持久化到状态文件，
     * 部分失败/取消后重试时，已成功且文件仍在的张直接复用跳过，
     * 不重复下载、不在相册里堆重复图；全部成功后清状态文件，
     * 下一次全新下载照常全量下。
     */
    private suspend fun downloadImages(
        context: Context, contentId: String, imageUrls: List<String>, baseName: String,
        animatedUrls: List<String?> = List(imageUrls.size) { null },
        onProgress: (DownloadProgress) -> Unit, onFileSaved: (String) -> Unit,
        imageCandidateUrls: List<List<String>> = emptyList()
    ): Pair<List<String>, Int> = coroutineScope {
        // 结果按 index 回填（审查 31）：旧版按并发完成顺序收集，
        // 图集下完顺序是乱的，历史/相册里对不上原顺序。
        val results = arrayOfNulls<String>(imageUrls.size)
        val failedCount = java.util.concurrent.atomic.AtomicInteger(0)
        // 进度按「已完成张数」上报，不按下标：并发完成顺序乱序时
        // 按下标 (index+1)/size 上报会让进度条来回倒退。
        val doneCount = java.util.concurrent.atomic.AtomicInteger(0)
        // ttwid 下载前统一取一次，避免每张图重复请求
        val ttwid = fetchTtwid()
        val imageSemaphore = Semaphore(DownloadSettings(context).imageConcurrency())
        // 每张状态持久化（重试只补失败张）：状态文件按作品+图片路径指纹命名
        val stateFile = imageStateFile(context, contentId, imageUrls)
        val savedState = loadImageState(stateFile)
        val stateLock = Any()
        imageUrls.mapIndexed { index, url ->
            async(Dispatchers.IO) {
                imageSemaphore.withPermit {
                    try {
                        val previous = savedState[index]
                        if (previous != null && HistoryFiles.exists(context, previous)) {
                            // 上次已成功且文件还在：复用跳过，只补失败张
                            results[index] = previous
                            onFileSaved(previous)
                            Log.d(TAG, "图集第 ${index + 1}/${imageUrls.size} 张已下载，跳过")
                            previous
                        } else {
                            if (previous != null) {
                                // 记录在但文件已被用户删掉：清记录重新下这一张
                                synchronized(stateLock) {
                                    savedState.remove(index)
                                    persistImageState(stateFile, savedState)
                                }
                            }
                            val liveUrl = animatedUrls.getOrNull(index)
                            val mirrors = imageCandidateUrls.getOrNull(index)
                                ?.takeIf { it.isNotEmpty() } ?: listOf(url)
                            val r = downloadSingleImage(context, mirrors, "${baseName}_${index + 1}", ttwid, liveUrl)
                            if (r != null) {
                                results[index] = r
                                // 先持久化再上报：进程被杀/取消后重试也能跳过这张
                                synchronized(stateLock) {
                                    savedState[index] = r
                                    persistImageState(stateFile, savedState)
                                }
                                onFileSaved(r)
                            } else {
                                failedCount.incrementAndGet()
                                Log.w(TAG, "图集第 ${index + 1}/${imageUrls.size} 张保存失败（无路径返回）")
                                LogStore.w("dl", "图集第 ${index + 1} 张下载失败")
                            }
                            r
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failedCount.incrementAndGet()
                        Log.w(TAG, "图集第 ${index + 1}/${imageUrls.size} 张下载失败: ${e.message}")
                        LogStore.w("dl", "图集第 ${index + 1} 张下载失败: ${e.message?.take(60)}")
                        null
                    } finally {
                        if (imageUrls.isNotEmpty()) {
                            onProgress(
                                DownloadProgress(
                                    (doneCount.incrementAndGet().toFloat() /
                                        imageUrls.size).coerceIn(0f, 1f)
                                )
                            )
                        }
                    }
                }
            }
        }.awaitAll()
        // 全部成功清状态：状态只服务于「部分失败后重试补张」，
        // 留着会让日后全新下载误跳过（文件存在性校验也兜底，但不留尾巴）
        if (failedCount.get() == 0) stateFile.delete()
        results.filterNotNull() to failedCount.get()
    }

    /**
     * 图集每张状态文件：filesDir 下按指纹命名（cache 会被系统清，
     * 部分失败隔天重试就失效了）。指纹 = contentId + 每张图去 query
     * 的路径——签名参数每次解析都变，路径不变；选子集下载时路径
     * 集合不同，指纹不同，不会把别的张误跳过。
     */
    private fun imageStateFile(context: Context, contentId: String, imageUrls: List<String>): File {
        val dir = File(context.filesDir, "dd-image-state").also { it.mkdirs() }
        val fingerprint = contentId + "\n" +
            imageUrls.joinToString("\n") { it.substringBefore('?') }
        val hash = java.security.MessageDigest.getInstance("SHA-256")
            .digest(fingerprint.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val file = File(dir, "$hash.state")
        // 清理 7 天前其它图集的残留状态（当前文件除外，重试间隔再久也保留）
        val cutoff = System.currentTimeMillis() - 7L * 24 * 3600 * 1000
        dir.listFiles()?.forEach { f ->
            if (f != file && f.lastModified() < cutoff) f.delete()
        }
        return file
    }

    /** 状态文件格式：每行 `下标\t落盘路径`，坏行跳过不整单作废。 */
    private fun loadImageState(
        file: File,
    ): java.util.concurrent.ConcurrentHashMap<Int, String> {
        val map = java.util.concurrent.ConcurrentHashMap<Int, String>()
        runCatching {
            if (file.isFile) {
                file.readLines().forEach { line ->
                    val tab = line.indexOf('\t')
                    if (tab > 0) {
                        val index = line.substring(0, tab).toIntOrNull()
                        val path = line.substring(tab + 1)
                        if (index != null && path.isNotEmpty()) map[index] = path
                    }
                }
            }
        }
        return map
    }

    /** 写临时文件再 rename，避免进程被杀时状态文件写一半全坏。调用方持锁。 */
    private fun persistImageState(file: File, state: Map<Int, String>) {
        runCatching {
            file.parentFile?.mkdirs()
            val text = state.entries.sortedBy { it.key }
                .joinToString("\n") { "${it.key}\t${it.value}" }
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                file.writeText(text)
                tmp.delete()
            }
        }
    }

    /**
     * 下载单张图（审查 32 流式落盘）：响应体直接流进临时文件，不再
     * `body.bytes()` 全量驻留；实况合成确需字节时才读，且有大小上限
     * + 合成串行闸，低端机不再 4 路整图+mp4+合成结果同时驻留。
     * 空文件/非图片数据判失败走重试（审查 14），格式按文件头识别，
     * heic/gif/avif 不再误标 .jpg（审查 31）。
     *
     * 重试语义（审查 D2/D4）：403 刷新 ttwid 重试；落盘失败（save 返回
     * null 或抛错）进重试且只重试落盘——已下载的静图/已合成的实况字节
     * 跨轮保留，不重复下载；实况段单独重试，耗尽才降级静图。
     */
    private suspend fun downloadSingleImage(
        context: Context, candidates: List<String>, fileName: String, ttwid: String?, liveUrl: String? = null
    ): String? {
        // 镜像候选（批次1 第2项）：首选失败/解不开逐个换镜像（含 jpeg
        // 变体在前），403 先刷 ttwid 重试同一镜像；落盘失败只重试落盘。
        val mirrors = candidates.filter { it.isNotBlank() }.distinct()
            .ifEmpty { return null }
        var candidateIndex = 0
        var url = mirrors[0]
        var lastError: Exception? = null
        val dir = File(context.cacheDir, "dd-images").also { it.mkdirs() }
        // 临时文件跨重试轮保留：落盘失败时已下好的图不重下
        val imgTemp = File(dir, "img_${System.nanoTime()}.tmp")
        val liveTemp = File(dir, "live_${System.nanoTime()}.tmp")
        var ext: String? = null
        var motionBytes: ByteArray? = null
        var liveDegraded = false
        var currentTtwid = ttwid
        var ttwidRefreshed = false
        var failures = 0
        try {
            while (true) {
                // 每轮重置：上一轮错误不残留成最终报错
                lastError = null
                try {
                    // 并发路刚刷新的 ttwid 直接跟上
                    cachedTtwid?.let { currentTtwid = it }
                    if (ext == null) {
                        val request = Request.Builder().url(url).apply {
                            baseHeaders.forEach { (k, v) -> addHeader(k, v) }
                            currentTtwid?.let { addHeader("Cookie", it) }
                            // 关键：抖音 CDN 按 Accept 决定返回格式 —— URL 后缀写着 .jpeg，
                            // 不带这个头时服务端实际回 webp，会让 Motion Photo 合成被跳过（实况变静图）。
                            addHeader("Accept", "image/jpeg,image/*;q=0.9,*/*;q=0.8")
                        }.build()
                        ext = executeCancellable(client.newCall(request)) { response ->
                            if (response.code == 403) throw HttpStatusException(403)
                            if (!response.isSuccessful) throw HttpStatusException(response.code)
                            val body = response.body
                                ?: throw IOException("empty body: ${url.take(80)}")
                            val written = FileOutputStream(imgTemp).use { out ->
                                copyBounded(body.byteStream(), out, MAX_IMAGE_BYTES, IMAGE_DEADLINE_MS)
                            }
                            if (written == 0L) throw IOException("图片内容为空: ${url.take(80)}")
                            // 魔数/内容校验说了算（审查 D4）：声明是图片
                            // （Content-Type/后缀）也不能放行 HTML 错误页，
                            // 头不认识且内容解不出图片尺寸一律判失败重试
                            imageExtFromContent(imgTemp)
                                ?: throw IOException(
                                    "下载内容不是图片（文件头校验失败，" +
                                        "Content-Type=${response.header("Content-Type")}）: ${url.take(80)}"
                                )
                        }
                    }
                    val imageExt = ext ?: throw IOException("图片下载失败: ${url.take(80)}")
                    if (liveUrl != null && imageExt == "jpg" && !liveDegraded && motionBytes == null) {
                        motionBytes = tryDownloadLiveMotion(
                            imgTemp, liveTemp, liveUrl, currentTtwid,
                        ) { refreshed -> currentTtwid = refreshed }
                        // 实况段重试耗尽/过大/合成失败：降级静图，后续落盘
                        // 重试不再重复尝试实况段
                        if (motionBytes == null) liveDegraded = true
                    }
                    // 落盘失败（null/抛错）统一抛错进重试（审查 D4）：
                    // 旧版 return null 直接判这张失败，图集里白丢一张
                    val saved = if (motionBytes != null) {
                        saveImageBytes(context, motionBytes, "${fileName}_live", "jpg")
                    } else {
                        FileInputStream(imgTemp).use { input ->
                            saveImageFile(context, input, fileName, imageExt)
                        }
                    } ?: throw IOException("保存图片失败（MediaStore 插入失败）")
                    return saved
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    lastError = e
                    if (e is HttpStatusException && e.code == 403 && !ttwidRefreshed) {
                        ttwidRefreshed = true
                        currentTtwid = refreshTtwidAfter403(currentTtwid)
                        continue
                    }
                    // 下载/校验阶段失败：换下一个镜像（镜像本身就是重试，
                    // 不再对同一地址退避重打）；已下好只剩落盘失败时
                    // ext 非空，留在当前镜像走下面的落盘重试。
                    if (ext == null && candidateIndex < mirrors.size - 1) {
                        candidateIndex++
                        url = mirrors[candidateIndex]
                        LogStore.w("dl", "图片镜像切换: 第${candidateIndex + 1}/${mirrors.size} 个地址（${e.message?.take(40)}）")
                        continue
                    }
                    failures++
                    if (failures >= MAX_RETRY) throw lastError ?: e
                    delay(RETRY_DELAY * failures)
                }
            }
        } finally {
            imgTemp.delete()
            liveTemp.delete()
        }
    }

    /** 有界拷贝（批次1 第15项）：大小上限 + 总时长 watchdog，超限抛错。 */
    private fun copyBounded(input: InputStream, output: OutputStream, maxBytes: Long, deadlineMs: Long): Long {
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0L
        val startedAt = System.currentTimeMillis()
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw IOException("下载内容超过大小上限（${maxBytes / 1048576}MB）")
            }
            if (System.currentTimeMillis() - startedAt > deadlineMs) {
                throw IOException("下载超时（超过 ${deadlineMs / 60000} 分钟），已中止")
            }
            output.write(buffer, 0, read)
        }
        output.flush()
        return total
    }

    /**
     * 实况段下载+合成（审查 D4）：非 2xx/空/非 MP4 重试该段
     * （403 先刷 ttwid），耗尽才返回 null 由调用方降级静图；
     * 合成失败/过大直接降级，不重复下载实况段。
     */
    private suspend fun tryDownloadLiveMotion(
        imgTemp: File, liveTemp: File, liveUrl: String, initialTtwid: String?,
        onTtwidRefreshed: (String?) -> Unit,
    ): ByteArray? {
        var currentTtwid = initialTtwid
        var ttwidRefreshed = false
        var failures = 0
        while (true) {
            try {
                cachedTtwid?.let { currentTtwid = it }
                val liveReq = Request.Builder().url(liveUrl).apply {
                    baseHeaders.forEach { (k, v) -> addHeader(k, v) }
                    currentTtwid?.let { addHeader("Cookie", it) }
                }.build()
                val liveBytes = executeCancellable(client.newCall(liveReq)) { resp ->
                    if (resp.code == 403) throw HttpStatusException(403)
                    if (!resp.isSuccessful) throw HttpStatusException(resp.code)
                    val body = resp.body ?: throw IOException("实况段响应为空")
                    val written = FileOutputStream(liveTemp).use { out ->
                        copyBounded(body.byteStream(), out, MAX_IMAGE_BYTES, IMAGE_DEADLINE_MS)
                    }
                    if (written <= 1024) throw IOException("实况段内容过小（${written}B）")
                    if (!hasMp4Header(liveTemp)) throw IOException("实况段不是有效的 MP4")
                    // 轨道校验（批次1）：纯音轨实况段合成不出动态效果，
                    // 判失败走重试/降级静图，不拼坏的 Motion Photo。
                    validateVideoTracks(liveTemp)
                    written
                }
                val combined = imgTemp.length() + liveBytes
                if (combined > MAX_MUX_BYTES) {
                    Log.w(TAG, "实况图过大跳过合成(${combined}B)，只存静图")
                    return null
                }
                return try {
                    val motion = muxSemaphore.withPermit {
                        MotionPhotoMuxer.mux(imgTemp.readBytes(), liveTemp.readBytes())
                    }
                    Log.d(TAG, "Motion Photo 合成: img=${imgTemp.length()}B mp4=${liveBytes}B")
                    motion
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Motion Photo 合成失败, 退回静图: ${e.message}")
                    null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (e is HttpStatusException && e.code == 403 && !ttwidRefreshed) {
                    ttwidRefreshed = true
                    currentTtwid = refreshTtwidAfter403(currentTtwid)
                    onTtwidRefreshed(currentTtwid)
                    continue
                }
                failures++
                if (failures >= MAX_RETRY) {
                    Log.w(TAG, "实况段下载失败 ${failures} 次，退回静图: ${e.message}")
                    return null
                }
                delay(RETRY_DELAY * failures)
            }
        }
    }

    /** 按文件头识别图片格式，识别不出返回 null。 */
    private fun imageExtFromMagic(file: File): String? = runCatching {
        val head = ByteArray(16)
        val n = FileInputStream(file).use { it.read(head) }
        if (n < 4) return@runCatching null
        fun b(i: Int) = head[i].toInt() and 0xFF
        when {
            b(0) == 0xFF && b(1) == 0xD8 -> "jpg"
            b(0) == 0x89 && b(1) == 0x50 && b(2) == 0x4E && b(3) == 0x47 -> "png"
            head.decodeToString(0, 4) == "GIF8" -> "gif"
            n >= 12 && head.decodeToString(0, 4) == "RIFF" &&
                head.decodeToString(8, 12) == "WEBP" -> "webp"
            n >= 12 && head.decodeToString(4, 8) == "ftyp" -> {
                when (head.decodeToString(8, 12)) {
                    "heic", "heix", "hevc", "heim", "heis", "mif1", "mif2", "msf1" -> "heic"
                    "avif", "avis" -> "avif"
                    else -> null
                }
            }
            b(0) == 0x42 && b(1) == 0x4D -> "bmp"
            // TIFF: II*\0（小端）或 MM\0*（大端）
            (b(0) == 0x49 && b(1) == 0x49 && b(2) == 0x2A && b(3) == 0x00) ||
                (b(0) == 0x4D && b(1) == 0x4D && b(2) == 0x00 && b(3) == 0x2A) -> "tiff"
            else -> null
        }
    }.getOrNull()

    /**
     * 图片格式的内容校验（审查 D4）：魔数优先；魔数不认识时再用
     * BitmapFactory 只解 bounds 验内容（照 WallpaperTint 的用法），
     * 能解出图片尺寸+MIME 才放行。HTML 错误页两关都过不了——
     * 声明的 Content-Type/后缀是图片也不放行。
     */
    private fun imageExtFromContent(file: File): String? {
        val magic = imageExtFromMagic(file)
        if (magic != null && magic != "heic" && magic != "avif") return magic
        // heic/avif 魔数不等于能打开（批次1 第2项）：抖音 .heic 可能是
        // VVC/H.266 容器，魔数像 heic 但相册/系统解码都打不开。必须再过
        // bounds 解码验证，解不开判失败换镜像/jpeg 变体，不落盘坏图。
        // jpeg 变体已排在候选前面，走到这里说明变体也拿不到。
        if (magic != null) {
            val bounds = android.graphics.BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            android.graphics.BitmapFactory.decodeFile(file.absolutePath, bounds)
            return if (bounds.outWidth > 0 && bounds.outHeight > 0) magic else null
        }
        return runCatching {
            val bounds = android.graphics.BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            android.graphics.BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
            when (bounds.outMimeType?.lowercase()) {
                "image/jpeg" -> "jpg"
                "image/png" -> "png"
                "image/webp" -> "webp"
                "image/gif" -> "gif"
                "image/heic" -> "heic"
                "image/heif" -> "heif"
                "image/avif" -> "avif"
                "image/bmp", "image/x-ms-bmp" -> "bmp"
                else -> null
            }
        }.getOrNull()
    }

    /** 字节版落盘: 复用 saveImageFile 的 MediaStore 逻辑 */
    private fun saveImageBytes(context: Context, bytes: ByteArray, fileName: String, extension: String): String? {
        return saveImageFile(context, bytes.inputStream(), fileName, extension)
    }

    private fun saveImageFile(context: Context, inputStream: InputStream, fileName: String, extension: String): String? {
        val album = DownloadSettings(context).albumName()
        val fullFileName = "${fileName}_${System.currentTimeMillis()}.$extension"
        val mimeType = when (extension) {
            "png" -> "image/png"; "webp" -> "image/webp"; "gif" -> "image/gif"
            "heic" -> "image/heic"; "heif" -> "image/heif"; "avif" -> "image/avif"
            "bmp" -> "image/bmp"; "tiff" -> "image/tiff"
            else -> "image/jpeg"
        }
        saveToCustomDir(context, inputStream, fullFileName, mimeType)
            ?.let { return it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val cv = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fullFileName); put(MediaStore.Images.Media.MIME_TYPE, mimeType)
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/" + album); put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv) ?: return null
            try {
                // 同 saveVideoFile：pfd 为 null 必须判失败并删空条目，不能报成功
                val pfd = context.contentResolver.openFileDescriptor(uri, "w")
                    ?: throw IOException("openFileDescriptor 返回 null: $uri")
                val copied = pfd.use {
                    FileOutputStream(it.fileDescriptor).use { out -> inputStream.copyTo(out, BUFFER_SIZE) }
                }
                if (copied == 0L) throw IOException("图片内容为空")
                cv.clear(); cv.put(MediaStore.Images.Media.IS_PENDING, 0); context.contentResolver.update(uri, cv, null, null)
                return uri.toString()
            } catch (e: Exception) {
                context.contentResolver.delete(uri, null, null)
                throw e
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), album).also { it.mkdirs() }
            val file = File(dir, fullFileName)
            // 同 saveVideoFile legacy 分支：半截文件不留档，未完整写入则删除
            var written = false
            try {
                val copied = FileOutputStream(file).use { inputStream.copyTo(it, BUFFER_SIZE) }
                if (copied == 0L) throw IOException("图片内容为空")
                written = true
            } finally {
                if (!written) file.delete()
            }
            // legacy 直写公共目录不经 MediaStore，不扫描相册就看不到这个文件
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(mimeType), null)
            return file.absolutePath
        }
    }
}
