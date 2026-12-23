package com.knightlsy.douyin.data

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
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

    private suspend fun fetchTtwid(forceRefresh: Boolean = false): String? = withContext(Dispatchers.IO) {
        if (!forceRefresh) cachedTtwid?.let { return@withContext it }
        // Mutex 防止并发场景下重复注册 ttwid
        ttwidMutex.withLock {
            if (!forceRefresh) cachedTtwid?.let { return@withContext it }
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
                    val candidates = contentInfo.candidateUrls.ifEmpty { listOf(contentInfo.videoUrl) }
                    var saved: String? = null
                    var lastErr: String? = null
                    for ((i, u) in candidates.withIndex()) {
                        if (u.isBlank()) continue
                        try {
                            val r = downloadVideoWithRetry(context, u, videoBase, contentInfo.id, onProgress)
                            if (r != null) { saved = r; break }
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
                    val (r, failed) = downloadImages(context, contentInfo.imageUrls, imageBase, contentInfo.animatedUrls, onProgress, onFileSaved)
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

    /** 只要音频（审查 23）：下最低档视频到临时文件，复用 hook 的转码链出 MP3 入库。 */
    private suspend fun downloadAudio(
        context: Context, video: ContentInfo.Video,
        onProgress: (DownloadProgress) -> Unit, onFileSaved: (String) -> Unit,
    ): DownloadResult {
        // 音频不需要画质：从最低档起步省流量，失败再向上换档
        val candidates = video.candidateUrls.ifEmpty { listOf(video.videoUrl) }.reversed()
        val dir = File(context.cacheDir, "dd-audio").also { it.mkdirs() }
        val source = File(dir, "src_${video.id}_${System.currentTimeMillis()}.mp4")
        val mp3 = File(dir, "out_${video.id}_${System.currentTimeMillis()}.mp3")
        var lastErr: String? = null
        try {
            var downloaded = false
            for (u in candidates) {
                if (u.isBlank()) continue
                try {
                    downloadToTempFile(u, source) { p ->
                        onProgress(DownloadProgress(p.fraction * 0.8f, p.downloadedBytes, p.totalBytes))
                    }
                    downloaded = true
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastErr = e.message
                }
            }
            if (!downloaded) return DownloadResult(false, error = lastErr ?: "音频下载失败")
            currentCoroutineContext().ensureActive()
            // 转码是阻塞 CPU 活（MediaCodec+MP3 编码），跑在 IO 线程；
            // 取消在转码中途打不断，结束后 ensureActive 兜底不入库。
            com.zz.douyin.hook.AudioTranscoder.toMp3(source, mp3)
            currentCoroutineContext().ensureActive()
            if (!mp3.exists() || mp3.length() == 0L) {
                return DownloadResult(false, error = "音频提取失败（该视频可能没有音轨）")
            }
            onProgress(DownloadProgress(0.95f, mp3.length(), mp3.length()))
            val saved = saveAudioFile(context, mp3, "Douyin_Audio_${video.id}")
                ?: return DownloadResult(false, error = "音频保存失败")
            onProgress(DownloadProgress(1f, mp3.length(), mp3.length()))
            onFileSaved(saved)
            return DownloadResult(true, listOf(saved))
        } finally {
            source.delete()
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
        val saved = downloadSingleImage(context, info.coverUrl, "Douyin_Cover_${info.id}", ttwid, null)
            ?: return DownloadResult(false, error = "封面下载失败")
        onProgress(DownloadProgress(1f))
        onFileSaved(saved)
        return DownloadResult(true, listOf(saved))
    }

    /** 流式下载到临时文件（音频源用）：空文件/非 MP4 直接抛错走换档。 */
    private suspend fun downloadToTempFile(
        url: String, target: File, onProgress: (DownloadProgress) -> Unit,
    ) {
        val ttwid = fetchTtwid()
        val request = Request.Builder().url(url).apply {
            baseHeaders.forEach { (k, v) -> addHeader(k, v) }
            ttwid?.let { addHeader("Cookie", it) }
        }.build()
        val job = currentCoroutineContext()[Job]
        executeCancellable(client.newCall(request)) { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("empty body")
            FileOutputStream(target).use { out ->
                writeWithProgress(body.byteStream(), out, body.contentLength(), onProgress, job, expectMp4 = true)
            }
        }
        if (!target.exists() || target.length() == 0L) throw IOException("下载内容为空")
    }

    /**
     * 视频下载（审查 25 真续传 + 14 空文件判失败）：
     * 先落私有目录 `.part` 临时文件，失败/取消/暂停都保留，下次同地址
     * 带 Range + If-Range 续传；完整校验通过后才发布进 MediaStore。
     * 服务端不支持 Range（回 200）则从头写，不拼错位数据。
     */
    private suspend fun downloadVideoWithRetry(
        context: Context, url: String, fileName: String, contentId: String,
        onProgress: (DownloadProgress) -> Unit,
    ): String? {
        var lastError: Exception? = null
        val ttwid = fetchTtwid()
        val dir = File(context.cacheDir, "dd-downloads").also { it.mkdirs() }
        cleanupStaleParts(dir)
        val safeId = contentId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val part = File(dir, "${safeId}_${url.hashCode()}.part")
        val meta = File(dir, "${safeId}_${url.hashCode()}.meta")
        repeat(MAX_RETRY) { attempt ->
            try {
                val existing = if (part.exists()) part.length() else 0L
                // 续传前先验已有文件头：上次写进垃圾数据就整份丢掉重下，
                // 不能在垃圾后面续出一个永远打不开的文件。
                if (existing > 0 && !hasMp4Header(part)) {
                    part.delete(); meta.delete()
                }
                val resumeFrom = if (part.exists()) part.length() else 0L
                val validator = if (resumeFrom > 0 && meta.exists()) {
                    runCatching { meta.readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
                } else null
                val request = Request.Builder().url(url).apply {
                    baseHeaders.forEach { (k, v) -> addHeader(k, v) }
                    ttwid?.let { addHeader("Cookie", it) }
                    if (resumeFrom > 0) {
                        header("Range", "bytes=$resumeFrom-")
                        validator?.let { header("If-Range", it) }
                    }
                }.build()
                val job = currentCoroutineContext()[Job]
                val result = executeCancellable(client.newCall(request)) { response ->
                    when {
                        response.code == 416 -> {
                            // 已下载长度超出服务端文件：半成品作废，下一轮从头
                            part.delete(); meta.delete()
                            throw IOException("断点已失效，重新下载")
                        }
                        !response.isSuccessful -> {
                            lastError = IOException("HTTP ${response.code}")
                            return@executeCancellable null
                        }
                    }
                    val body = response.body ?: return@executeCancellable null
                    val append = resumeFrom > 0 && response.code == 206
                    val total = when {
                        response.code == 206 ->
                            response.header("Content-Range")?.substringAfter('/')?.toLongOrNull()
                                ?: (resumeFrom + body.contentLength()).takeIf { body.contentLength() > 0 }
                                ?: -1L
                        else -> body.contentLength()
                    }
                    // 记校验器给下次 If-Range：ETag 优先，其次 Last-Modified
                    val newValidator = response.header("ETag") ?: response.header("Last-Modified")
                    if (newValidator != null) runCatching { meta.writeText(newValidator) }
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
                        )
                    }
                    if (!part.exists() || part.length() == 0L) {
                        part.delete(); meta.delete()
                        throw IOException("下载内容为空")
                    }
                    if (total > 0 && part.length() != total) {
                        throw IOException("下载不完整: 期望 $total 字节，实际 ${part.length()} 字节")
                    }
                    // 发布进相册；发布期间不再报进度（本地拷贝很快，
                    // 报了会让进度条从 100% 倒退重走一遍）
                    val saved = FileInputStream(part).use { input ->
                        saveVideoFile(context, input, part.length(), fileName, {}, job)
                    }
                    if (saved != null) {
                        val doneBytes = part.length()
                        part.delete(); meta.delete()
                        onProgress(DownloadProgress(1f, doneBytes, total.coerceAtLeast(0)))
                    }
                    saved
                }
                if (result != null) return result
            } catch (e: CancellationException) {
                // 取消/暂停：.part 保留，下次重试/继续从断点续（审查 25）
                throw e
            } catch (e: Exception) {
                // Call.cancel() 让阻塞读抛的是 IOException，不是 CancellationException；
                // 已取消时 ensureActive 在这里把它还原成取消，阻止无谓重试
                currentCoroutineContext().ensureActive()
                // 内容本身无效（空/非 MP4）时半成品不能留着续传
                if (e.message?.contains("不是有效的 MP4") == true || e.message?.contains("内容为空") == true) {
                    part.delete(); meta.delete()
                }
                lastError = e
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

    /** MP3 入库：Music/<相册名>（API 29+ MediaStore.Audio，旧版直写公共目录）。 */
    private fun saveAudioFile(context: Context, mp3: File, fileName: String): String? {
        val album = DownloadSettings(context).albumName()
        val fullFileName = "${fileName}_${System.currentTimeMillis()}.mp3"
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
    ) {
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
     */
    private suspend fun downloadImages(
        context: Context, imageUrls: List<String>, baseName: String,
        animatedUrls: List<String?> = List(imageUrls.size) { null },
        onProgress: (DownloadProgress) -> Unit, onFileSaved: (String) -> Unit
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
        imageUrls.mapIndexed { index, url ->
            async(Dispatchers.IO) {
                imageSemaphore.withPermit {
                    try {
                        val liveUrl = animatedUrls.getOrNull(index)
                        val r = downloadSingleImage(context, url, "${baseName}_${index + 1}", ttwid, liveUrl)
                        if (r != null) {
                            results[index] = r; onFileSaved(r)
                        } else {
                            failedCount.incrementAndGet()
                            Log.w(TAG, "图集第 ${index + 1}/${imageUrls.size} 张保存失败（无路径返回）")
                            LogStore.w("dl", "图集第 ${index + 1} 张下载失败")
                        }
                        r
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
                                    doneCount.incrementAndGet().toFloat() / imageUrls.size
                                )
                            )
                        }
                    }
                }
            }
        }.awaitAll(); results.filterNotNull() to failedCount.get()
    }

    /**
     * 下载单张图（审查 32 流式落盘）：响应体直接流进临时文件，不再
     * `body.bytes()` 全量驻留；实况合成确需字节时才读，且有大小上限
     * + 合成串行闸，低端机不再 4 路整图+mp4+合成结果同时驻留。
     * 空文件/非图片数据判失败走重试（审查 14），格式按文件头识别，
     * heic/gif/avif 不再误标 .jpg（审查 31）。
     */
    private suspend fun downloadSingleImage(
        context: Context, url: String, fileName: String, ttwid: String?, liveUrl: String? = null
    ): String? {
        var lastError: Exception? = null
        val dir = File(context.cacheDir, "dd-images").also { it.mkdirs() }
        repeat(MAX_RETRY) { attempt ->
            val imgTemp = File(dir, "img_${System.nanoTime()}.tmp")
            val liveTemp = File(dir, "live_${System.nanoTime()}.tmp")
            try {
                val request = Request.Builder().url(url).apply {
                    baseHeaders.forEach { (k, v) -> addHeader(k, v) }
                    ttwid?.let { addHeader("Cookie", it) }
                    // 关键：抖音 CDN 按 Accept 决定返回格式 —— URL 后缀写着 .jpeg，
                    // 不带这个头时服务端实际回 webp，会让 Motion Photo 合成被跳过（实况变静图）。
                    addHeader("Accept", "image/jpeg,image/*;q=0.9,*/*;q=0.8")
                }.build()
                val ext = executeCancellable(client.newCall(request)) { response ->
                    if (!response.isSuccessful) {
                        throw IOException("HTTP ${response.code}: ${url.take(80)}")
                    }
                    val body = response.body ?: throw IOException("empty body: ${url.take(80)}")
                    val written = FileOutputStream(imgTemp).use { out ->
                        body.byteStream().copyTo(out, BUFFER_SIZE)
                    }
                    if (written == 0L) throw IOException("图片内容为空: ${url.take(80)}")
                    val magicExt = imageExtFromMagic(imgTemp)
                    val ctype = response.header("Content-Type")?.lowercase() ?: ""
                    val path = url.substringBefore('?').lowercase()
                    val declaredExt = when {
                        ctype.contains("png") || path.endsWith(".png") -> "png"
                        ctype.contains("webp") || path.endsWith(".webp") -> "webp"
                        ctype.contains("heic") || path.endsWith(".heic") -> "heic"
                        ctype.contains("heif") || path.endsWith(".heif") -> "heif"
                        ctype.contains("avif") || path.endsWith(".avif") -> "avif"
                        ctype.contains("gif") || path.endsWith(".gif") -> "gif"
                        ctype.contains("jpeg") || ctype.contains("jpg") ||
                            path.endsWith(".jpg") || path.endsWith(".jpeg") -> "jpg"
                        else -> null
                    }
                    // 文件头说了算；头不认识且声明也不是图片 = 风控 HTML 页，判失败重试
                    magicExt ?: declaredExt
                        ?: throw IOException("下载内容不是图片: ${url.take(80)}")
                }
                if (liveUrl != null && ext == "jpg") {
                    try {
                        val liveReq = Request.Builder().url(liveUrl).apply {
                            baseHeaders.forEach { (k, v) -> addHeader(k, v) }
                            ttwid?.let { addHeader("Cookie", it) }
                        }.build()
                        val liveBytes = executeCancellable(client.newCall(liveReq)) { resp ->
                            if (!resp.isSuccessful) 0L
                            else FileOutputStream(liveTemp).use { out ->
                                resp.body?.byteStream()?.copyTo(out, BUFFER_SIZE) ?: 0L
                            }
                        }
                        val combined = imgTemp.length() + liveBytes
                        if (liveBytes > 1024 && combined <= MAX_MUX_BYTES) {
                            val motionBytes = muxSemaphore.withPermit {
                                MotionPhotoMuxer.mux(imgTemp.readBytes(), liveTemp.readBytes())
                            }
                            Log.d(TAG, "Motion Photo 合成: img=${imgTemp.length()}B mp4=${liveBytes}B")
                            return saveImageBytes(context, motionBytes, "${fileName}_live", "jpg")
                        } else if (liveBytes > 1024) {
                            Log.w(TAG, "实况图过大跳过合成(${combined}B)，只存静图")
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Motion Photo 合成失败, 退回静图: ${e.message}")
                    }
                }
                return FileInputStream(imgTemp).use { input ->
                    saveImageFile(context, input, fileName, ext)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                lastError = e
                if (attempt < MAX_RETRY - 1) delay(RETRY_DELAY)
            } finally {
                imgTemp.delete()
                liveTemp.delete()
            }
        }
        throw lastError ?: Exception("Image download failed")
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
                    "heic", "heix", "hevc", "mif1", "msf1" -> "heic"
                    "avif", "avis" -> "avif"
                    else -> null
                }
            }
            else -> null
        }
    }.getOrNull()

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
            else -> "image/jpeg"
        }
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
