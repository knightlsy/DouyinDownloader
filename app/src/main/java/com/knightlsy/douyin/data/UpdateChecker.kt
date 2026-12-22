package com.knightlsy.douyin.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class UpdateChecker(private val context: Context) {
    companion object {
        private const val TAG = "UpdateChecker"
        // 第一优先级：自有服务器
        // 公开给 AboutScreen 复用 —— 那边原来直接问 GitHub 匿名 API，
        // 国内被限流（403）时更新日志整块变空，改为先问这里。
        const val API_URL = "https://douyinapi.knightlsy.cn"
        /**
         * 自建代理在线路列表里的名字。
         *
         * 这个名字同时是「优先使用」的判据（见 resolveFastest）：自建 Worker 只要能用就直接用，
         * 不参与和公共镜像的速度竞争。改名要两处一起改。
         */
        private const val SELF_HOSTED_NAME = "自建代理"
        // 备选：GitHub Release 列表
        //
        // 用列表接口而不是 /releases/latest：跨版本升级时只看得到最新一版的 body，
        // 中间版本的改动全丢。列表能一次拿到多个 tag_name + body，
        // 交给 ReleaseNotes 按版本区间筛出「当前之后、最新之前（含）」的全部版本。
        private const val GITHUB_RELEASES_API =
            "https://api.github.com/repos/knightlsy/DouyinDownloader/releases?per_page=30"

        /**
         * 镜像加速的 Release 列表接口（手动检查更新的「线路三」）。
         *
         * GitHub 直连在国内经常被限流或黑洞，自建服务器也有不可达的时候，
         * 手动检查时给用户一条能自己选的第三条路。gh-proxy 实测可代理
         * api.github.com（2026-12 验证 200）；ghproxy.net 同路径 403，不用。
         */
        const val MIRROR_RELEASES_API = "https://gh-proxy.com/$GITHUB_RELEASES_API"

        /** 手动检查三条线路的探测地址（测速按钮用，和实际检查走同一地址）。 */
        const val SERVER_CHECK_URL = "$API_URL/api/check-update"
        const val GITHUB_CHECK_URL = GITHUB_RELEASES_API
        /** 整次检查的总超时（毫秒）。超过就当作「没有更新」，不阻塞界面。 */
        private const val CHECK_TIMEOUT_MS = 12_000L
        /**
         * 补更新日志的独立预算（毫秒）。
         *
         * 故意放在 CHECK_TIMEOUT_MS 之外：GitHub 列表接口在国内经常被限流或直接黑洞，
         * 如果和「有没有更新」共用一个超时，日志拉不到会把「确实有新版本」这个结论
         * 一起吞掉 —— 强制更新弹窗就不弹了。日志只是锦上添花，拿不到就退回服务器那一版。
         */
        private const val NOTES_TIMEOUT_MS = 6_000L
        /** 测速总预算（毫秒）。全部线路都没应答时，到点回退原始地址。 */
        private const val PROBE_BUDGET_MS = 5_000L
        /**
         * GitHub 下载加速镜像，按实测速度排序。
         *
         * 2026-11 实测（同一 APK，拉 1MB）：
         *   gh-proxy.com    1.34 MB/s   ← 比 GitHub 直连快一倍
         *   GitHub 直连     0.69 MB/s
         *   自建代理        0.66 MB/s
         *   ghproxy.net     0.17 MB/s
         *   gh.jesd.top / gh.horsey.top / gh.chenx264.top  已全部失效，移除
         *
         * 这份列表会腐烂（公共镜像死亡率很高），所以测速逻辑不能依赖"顺序"，
         * 必须靠实测速度选路；这里只是候选集。
         */
        private val MIRRORS = listOf(
            "https://gh-proxy.com/",
            "https://ghproxy.net/",
        )

        /**
         * 镜像优先阈值：镜像速度只要达到最快直连的这个百分比，就选镜像。
         *
         * 为什么不是"无条件优先镜像"：实测里镜像和直连互有胜负，无条件优先可能挑到慢的。
         * 为什么不是"只选最快的"：国内移动网络下直连 GitHub 容易中途断流，
         * 同一测速窗口内快一点不代表下载 10MB 的全程都稳。留 20% 余量做这个权衡。
         */
        private const val MIRROR_PREFER_RATIO = 80L

        /**
         * 拿到第一条测速结果后再多等这么久，收集其余线路。
         *
         * 只靠"先到先得"会选中响应最快的线路 —— 但响应快不等于下载快。
         * 用户要下的是 10MB，值得多等这一小会儿拿真实速度做对比。
         */
        private const val PROBE_SECOND_WAVE_MS = 1_200L
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    // 测速客户端：超时要短。并发探测时最慢的那条决定总耗时，
    // 5 秒会让"全部镜像都不通"的场景卡 5 秒，收到 4 秒。
    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        // callTimeout 才是真兜底：connect/read 超时管不住 DNS 解析卡住，
        // 也管不住服务端一点一点滴数据的场景。没有它，一条线路就能把
        // 整个测速挂死，而测速发生在强制更新弹窗里 —— 挂死 = 用户被锁住。
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    private val gson = Gson()

    private data class GithubRelease(
        @SerializedName("tag_name") val tagName: String = "",
        @SerializedName("html_url") val htmlUrl: String = "",
        @SerializedName("published_at") val publishedAt: String = "",
        val body: String = "",
        val draft: Boolean = false,
        val prerelease: Boolean = false,
        val assets: List<GithubAsset> = emptyList()
    ) {
        fun toEntry(): ReleaseEntry {
            val apk = assets.firstOrNull { it.name.endsWith(".apk") }
            return ReleaseEntry(
                tagName = tagName,
                body = body,
                draft = draft,
                prerelease = prerelease,
                // 没有 apk 包的版本用户根本装不上，不该出现在更新日志里
                hasApk = apk != null,
                publishedAt = publishedAt,
                downloadUrl = apk?.browserDownloadUrl ?: ""
            )
        }
    }

    private data class GithubAsset(
        val name: String = "",
        @SerializedName("browser_download_url") val browserDownloadUrl: String = "",
        /** 形如 "sha256:abc..."，GitHub 从 2024 年起提供 */
        val digest: String = "",
        val size: Long = 0L
    )

    data class ServerApiResponse(
        @SerializedName("has_update") val hasUpdate: Boolean = false,
        val version: String = "",
        @SerializedName("download_url") val downloadUrl: String = "",
        @SerializedName("release_notes") val releaseNotes: String = "",
        val sha256: String = "",
        val size: Long = 0L
    )

    /**
     * 一次检查的三种结果。
     *
     * 必须区分「确认没有新版本」和「服务器不可达」：
     *   旧实现两者都返回 null，于是「服务器说没更新」时还会回退去问 GitHub。
     *   国内环境问 GitHub 基本必然超时，等于每次冷启动都白挂一个几十秒的请求。
     */
    private sealed class CheckOutcome {
        data class Found(val result: UpdateResult) : CheckOutcome()
        /** 服务器明确答复：没有新版本。这是权威答案，不再回退 GitHub。 */
        object Nothing : CheckOutcome()
        /** 服务器不可达 / 返回错误，可以回退 GitHub。 */
        object Unreachable : CheckOutcome()
    }

    /**
     * GitHub Release 列表接口的解析结果。
     *
     * [notes] 是按版本区间合并好的更新日志：当前已是最新时只有当前这一版，
     * 跨版本时是「当前之后、最新之前（含）」的全部版本。列表接口失败时整个返回 null，
     * 调用方退回自有服务器那条只给最新一版内容的路。
     */
    data class GithubReleaseInfo(
        val latestVersion: String,
        val downloadUrl: String = "",
        val sha256: String = "",
        val size: Long = 0L,
        val publishedAt: String = "",
        val notes: MergedNotes,
    )

    /**
     * 检查更新：自有服务器优先，不可达时才回退 GitHub。
     *
     * 「有没有新版本 / 从哪下」始终以服务器为准；「更新内容」优先用 GitHub 列表接口
     * 合并出的跨版本日志，拿不到就退回服务器给的最新一版内容 —— 日志拉不到
     * 绝不能影响「确实有新版本」这个结论。
     */
    suspend fun checkForUpdate(currentVersion: String): UpdateResult = withContext(Dispatchers.IO) {
        // 总超时兜底：服务器段 10+15 秒，GitHub 段再来 10+15 秒，最坏 50 秒。
        // 强制更新弹窗里点「重新检查」时，用户看到的就是按钮文字卡住不动。
        var fromGithub = false
        val outcome = withTimeoutOrNull(CHECK_TIMEOUT_MS) {
            when (val server = checkServer(currentVersion)) {
                is CheckOutcome.Found -> {
                    Log.d(TAG, "Update source: server")
                    server.result
                }
                // 服务器说没更新 = 权威答案，直接结束，不再问 GitHub。
                CheckOutcome.Nothing -> {
                    Log.d(TAG, "Server says up to date")
                    null
                }
                CheckOutcome.Unreachable -> {
                    Log.d(TAG, "Server unreachable, fallback to GitHub")
                    // 这条路的日志已经是列表接口合并出来的，下面不用再补一次
                    fromGithub = true
                    checkGithub(currentVersion)?.also { Log.d(TAG, "Update source: github") }
                }
            }
        }
        val base = outcome ?: UpdateResult(hasUpdate = false)
        if (!base.hasUpdate || fromGithub) return@withContext base

        // 服务器已经确认有新版本了，这里只是把「只有最新一版」的日志换成跨版本的。
        // 独立超时：GitHub 在国内被限流时不能把整次检查拖死。
        val gh = withTimeoutOrNull(NOTES_TIMEOUT_MS) { fetchGithubReleases(currentVersion) }
        if (gh == null || gh.notes.text.isBlank()) {
            Log.d(TAG, "Cross-version notes unavailable, keep single-version notes")
            return@withContext base
        }
        base.copy(
            releaseNotes = gh.notes.text,
            notesVersionCount = gh.notes.versionCount,
        )
    }

    /**
     * 拉 GitHub Release 列表并合并出跨版本更新日志。失败（限流 / 断网 / 解析不了）返回 null。
     *
     * 公开给 AboutScreen 复用：那边原来自己用正则去抠 /releases/latest 的 body，
     * 现在统一走这里，版本区间规则只有一份。
     */
    suspend fun fetchGithubReleases(
        currentVersion: String,
        apiUrl: String = GITHUB_RELEASES_API,
    ): GithubReleaseInfo? =
        withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url(apiUrl)
                    .header("Accept", "application/vnd.github+json")
                    .build()

                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        Log.w(TAG, "GitHub releases API failed: ${response.code}")
                        return@withContext null
                    }

                    val json = response.body?.string() ?: return@withContext null
                    // 403 的响应体是个对象而不是数组，fromJson 会抛异常，被下面的 catch 兜住
                    val releases = gson.fromJson(json, Array<GithubRelease>::class.java)?.toList()
                        ?: return@withContext null

                    val entries = releases.map { it.toEntry() }
                    val latest = ReleaseNotes.latestEntry(entries) ?: return@withContext null
                    val latestVersion = ReleaseNotes.normalizeVersion(latest.tagName)

                    // 取最新那一版的 apk 资源：下载地址 / SHA256 / 大小都来自它
                    val latestRaw = releases.firstOrNull {
                        ReleaseNotes.normalizeVersion(it.tagName) == latestVersion
                    }
                    val apk = latestRaw?.assets?.firstOrNull { it.name.endsWith(".apk") }

                    GithubReleaseInfo(
                        latestVersion = latestVersion,
                        downloadUrl = apk?.browserDownloadUrl ?: latest.downloadUrl,
                        sha256 = apk?.digest?.removePrefix("sha256:")
                            ?.takeIf { it.length == 64 } ?: "",
                        size = apk?.size ?: 0L,
                        publishedAt = latest.publishedAt,
                        notes = ReleaseNotes.build(entries, currentVersion, latestVersion),
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "GitHub releases error: ${e.message?.take(60)}")
                null
            }
        }

    /** 服务器检查。返回三态，见 CheckOutcome。 */
    private suspend fun checkServer(currentVersion: String): CheckOutcome = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url("$API_URL/api/check-update")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "Server check failed: ${response.code}")
                    return@withContext CheckOutcome.Unreachable
                }

                val json = response.body?.string() ?: return@withContext CheckOutcome.Unreachable
                val apiResponse = gson.fromJson(json, ServerApiResponse::class.java)
                    ?: return@withContext CheckOutcome.Unreachable

                // 数值比较，不用 !=：
                // 服务器若因缓存/回滚返回了更旧的版本号，!="" 会把它当成
                // 「有新版本」，用户点下去反而装回旧版。
                val hasNewer = apiResponse.hasUpdate &&
                    compareVersions(apiResponse.version, currentVersion) > 0

                if (!hasNewer) return@withContext CheckOutcome.Nothing

                CheckOutcome.Found(
                    UpdateResult(
                        hasUpdate = true,
                        version = apiResponse.version,
                        // 不在检查阶段探测线路：留给点击「立即更新」时并发测速
                        downloadUrl = apiResponse.downloadUrl,
                        // 这条路只有最新一版的内容，过一遍 markdown 清理，
                        // 和 GitHub 那条路显示出来的格式保持同一套
                        releaseNotes = ReleaseNotes.toPlainText(apiResponse.releaseNotes),
                        sha256 = apiResponse.sha256,
                        size = apiResponse.size
                    )
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Server check error: ${e.message?.take(60)}")
            CheckOutcome.Unreachable
        }
    }

    /**
     * GitHub 备选检查：返回 null 表示不可用或无更新。
     *
     * 走列表接口（[fetchGithubReleases]），日志已经是跨版本合并好的；
     * 列表接口失败时这里返回 null，整条链路退回「没有更新」，不会把「拉不到日志」
     * 误报成「有更新」。
     */
    private suspend fun checkGithub(currentVersion: String): UpdateResult? =
        withContext(Dispatchers.IO) {
            val info = fetchGithubReleases(currentVersion) ?: return@withContext null
            // 过滤 pre-release 已在 ReleaseNotes.isUsable 里做完，这里只比版本号
            if (info.downloadUrl.isBlank() ||
                ReleaseNotes.compareVersions(info.latestVersion, currentVersion) <= 0
            ) {
                return@withContext null
            }

            Log.d(TAG, "Update v${info.latestVersion}, download via: ${info.downloadUrl}")
            UpdateResult(
                hasUpdate = true,
                version = info.latestVersion,
                downloadUrl = info.downloadUrl,
                // 原来这里塞的是 htmlUrl（一串网址），界面上「更新内容」
                // 显示出来就是一条链接。改用 Release 正文，现在是跨版本合并后的。
                releaseNotes = info.notes.text,
                notesVersionCount = info.notes.versionCount,
                // GitHub asset 的 digest 形如 "sha256:abc..."，前缀已在解析时去掉
                sha256 = info.sha256,
                size = info.size
            )
        }

    /**
     * 下载端点：名字 + 地址 + 实测速度。给界面显示"从哪条线路下"用。
     */
    data class DownloadEndpoint(
        val name: String,
        val url: String,
        /** 实测下载速度（KB/s）。-1 表示没测出任何线路，退回了原始地址。 */
        val speedKbps: Long,
        /** 自建代理和公共镜像算镜像；GitHub 直连不算。用于"速度接近时镜像优先"。 */
        val isMirror: Boolean,
    )

    /** 候选线路。 */
    private data class Candidate(val name: String, val url: String, val isMirror: Boolean)

    /**
     * 并发测速，挑最快的可用地址。
     *
     * 为什么不再用「串行探测第一个可用的」：
     *   旧实现是 for 循环逐个 HEAD，第一个返回 2xx/3xx 的就直接用。
     *   问题有两个 ——
     *     1. 第一个「可用」不等于「最快」，公共镜像经常是能连但只有几十 KB/s
     *     2. 串行探测在全部镜像都不通时，要等 N × 超时，用户盯着转圈
     *   现在改成并发 Range 探测，全部同时发，谁先回来用谁。
     *
     * 为什么用 `Range: bytes=0-0` 而不是 HEAD：
     *   自建 Worker 现在两种都支持，但公共镜像（ghproxy 系列）很多不支持 HEAD，
     *   或者 HEAD 返回 200 但实际下载被拦。Range 只拉 1 字节，代价可忽略，
     *   而且能同时验证「能连上」和「能取到数据」两件事。
     *
     * 全部失败时回退到原始地址 —— 不阻断用户，让浏览器自己去报错。
     */
    suspend fun resolveFastest(
        downloadUrl: String,
        exclude: Set<String> = emptySet(),
    ): DownloadEndpoint = coroutineScope {
        val ghUrl = extractGithubUrl(downloadUrl)
        val all = buildCandidates(ghUrl, downloadUrl)

        // 排除本次会话里已经失败过的线路。
        //
        // 不加这个的话会死循环：某个镜像持续返回篡改包 → 校验失败 → 重试
        // → 它测速依然最快 → 又选中它 → 再失败。用户会看到「校验失败，
        // 请重试」重试无数次都装不上。
        val candidates = all.filterNot { it.url in exclude }

        Log.d(TAG, "Probing ${candidates.size}/${all.size} endpoints (excluded ${exclude.size})")

        if (candidates.isEmpty()) {
            Log.w(TAG, "All endpoints excluded, falling back to original URL")
            return@coroutineScope DownloadEndpoint("原始地址", downloadUrl, -1L, false)
        }

        if (candidates.size == 1) {
            val one = candidates.first()
            return@coroutineScope DownloadEndpoint(
                one.name, one.url, probeSpeed(one.url) ?: -1L, one.isMirror
            )
        }

        /* 自建代理优先。
         *
         * 域名和 Worker 都是我们自己维护的：内容可控（不会被投毒）、国内线路稳、
         * 也不依赖公共镜像的存活。它只要能用就直接用，不参与「谁更快」的竞争 ——
         * 公共镜像速度波动大，为了几十 KB/s 的账面优势去赌一条随时会死的线路不值得。
         *
         * 只有自建代理不通（Worker 挂了 / 域名异常）时，才走下面的并发测速兜底。
         */
        val selfHosted = candidates.firstOrNull { it.name == SELF_HOSTED_NAME }
        if (selfHosted != null) {
            // probeSpeed 是阻塞的 OkHttp 调用，必须离开调用方线程 ——
            // resolveFastest 常在强制更新弹窗里被主线程协程调用，阻塞会直接卡界面。
            val kbps = withContext(Dispatchers.IO) { probeSpeed(selfHosted.url) }
            if (kbps != null) {
                Log.d(TAG, "Chosen: 自建代理 ${kbps}KB/s（优先，不参与测速竞争）")
                return@coroutineScope DownloadEndpoint(
                    selfHosted.name, selfHosted.url, kbps, true
                )
            }
            Log.w(TAG, "自建代理不可用，回退并发测速")
        }

        // 并发测真实速度（不再是首字节延迟）。
        val channel = Channel<DownloadEndpoint>(Channel.UNLIMITED)
        val jobs = candidates.map { cand ->
            launch(Dispatchers.IO) {
                probeSpeed(cand.url)?.let { kbps ->
                    channel.send(DownloadEndpoint(cand.name, cand.url, kbps, cand.isMirror))
                }
            }
        }

        val results = mutableListOf<DownloadEndpoint>()
        val first = withTimeoutOrNull(PROBE_BUDGET_MS) { channel.receive() }
        if (first != null) {
            results.add(first)
            // 再给其余线路一个翻盘窗口：响应最快的未必下载最快
            withTimeoutOrNull(PROBE_SECOND_WAVE_MS) {
                while (results.size < candidates.size) {
                    results.add(channel.receive())
                }
            }
        }
        jobs.forEach { it.cancel() }
        channel.close()

        if (results.isEmpty()) {
            Log.w(TAG, "No endpoint answered within ${PROBE_BUDGET_MS}ms, using original URL")
            return@coroutineScope DownloadEndpoint("原始地址", downloadUrl, -1L, false)
        }

        // 选路：镜像优先，但只在速度不吃亏的前提下。
        val bestMirror = results.filter { it.isMirror }.maxByOrNull { it.speedKbps }
        val bestDirect = results.filterNot { it.isMirror }.maxByOrNull { it.speedKbps }
        val chosen = when {
            bestMirror == null -> bestDirect ?: results.maxByOrNull { it.speedKbps }!!
            bestDirect == null -> bestMirror
            // 镜像只要达到最快直连的 MIRROR_PREFER_RATIO% 就用镜像
            bestMirror.speedKbps * 100L >= bestDirect.speedKbps * MIRROR_PREFER_RATIO -> bestMirror
            else -> bestDirect
        }
        Log.d(
            TAG,
            "Chosen: ${chosen.name} ${chosen.speedKbps}KB/s " +
                "(mirror=${bestMirror?.speedKbps ?: -1}, direct=${bestDirect?.speedKbps ?: -1}, " +
                "tested=${results.size})"
        )
        chosen
    }

    /**
     * 测一条检查线路的延迟（毫秒）：发请求到收到响应头为止。
     * 失败 / 超时返回 null。给手动检查的测速按钮用，
     * 让用户选线路前先看到哪条通、哪条快。
     */
    suspend fun probeLatencyMs(url: String): Long? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url(url)
                .header("Accept", "application/vnd.github+json")
                .build()
            val t0 = System.nanoTime()
            probeClient.newCall(req).execute().use { resp ->
                val ms = (System.nanoTime() - t0) / 1_000_000
                if (resp.isSuccessful) ms else null
            }
        } catch (e: Exception) {
            Log.d(TAG, "latency probe fail: ${e.message?.take(40)} | ${url.take(60)}")
            null
        }
    }

    /** 从代理地址里还原出 GitHub 直链；不是代理地址就原样返回。 */
    private fun extractGithubUrl(url: String): String {
        if (!url.contains("download-apk?url=")) return url
        return try {
            val raw = url.substringAfter("download-apk?url=").substringBefore("&")
            java.net.URLDecoder.decode(raw, "UTF-8")
        } catch (e: Exception) {
            url
        }
    }

    /** 构造候选：GitHub 直连 + 自建代理 + 公共镜像。 */
    private fun buildCandidates(ghUrl: String, originalUrl: String): List<Candidate> {
        if (!ghUrl.contains("github.com")) {
            // 不是 GitHub 的地址（理论上不会发生），只测它自己
            return listOf(Candidate("原始地址", originalUrl, false))
        }
        val list = mutableListOf<Candidate>()
        list.add(Candidate("GitHub 直连", ghUrl, false))
        // 自建 Worker 代理：域名自己控，国内一般比 GitHub 直连稳
        val proxy = "https://douyinapi.knightlsy.cn/api/download-apk?url=" +
            java.net.URLEncoder.encode(ghUrl, "UTF-8")
        list.add(Candidate(SELF_HOSTED_NAME, proxy, true))
        // 公共加速镜像（名字取域名，界面上好认是哪条）
        MIRRORS.forEach { mirror ->
            val shortName = mirror.trimEnd('/').substringAfter("//")
            list.add(Candidate(shortName, mirror + ghUrl, true))
        }
        return list
    }

    /**
     * 测一小段真实传输速度（KB/s）。失败返回 null。
     *
     * 旧版只拉 1 字节测首字节延迟 —— 那测的是「TLS 握手 + 首包」，不是下载速度。
     * 实测能说明问题：gh-proxy.com 首字节 0.59s / 实际 1.34MB/s，
     * ghproxy.net 首字节 1.41s / 实际 0.17MB/s。
     * 只要出现「握手快、限速狠」的镜像，按首字节选就会挑错 —— 而用户下的是 10MB。
     *
     * 拉 128KB 做样本：够区分快慢，单条线路只多花约 0.1MB 流量。
     */
    private fun probeSpeed(url: String): Long? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("Range", "bytes=0-131071")
                .build()
            val t0 = System.nanoTime()
            probeClient.newCall(req).execute().use { resp ->
                if (resp.code != 206 && resp.code !in 200..299 && resp.code !in 300..399) {
                    Log.d(TAG, "probe fail ${resp.code}: ${url.take(60)}")
                    return null
                }
                // 只读最多 128KB。有些镜像不认 Range（回 200 + 整个文件），
                // 这时候 body.bytes() 会把 10MB 全读进内存，既费流量又拖慢测速 ——
                // 所以这里手动截断，读够样本就断开。
                val bytes = resp.body?.byteStream()?.use { ins ->
                    val buf = ByteArray(131_072)
                    var total = 0
                    while (total < buf.size) {
                        val n = ins.read(buf, total, buf.size - total)
                        if (n < 0) break
                        total += n
                    }
                    total.toLong()
                } ?: 0L
                // 计时必须在样本读完之后再取：t0 到这里包含握手 + 首包 + 128KB 传输，
                // 才是注释里说的「真实传输速度」。旧版在读 body 前就取了 ms，
                // 测的其实还是首字节延迟，「握手快、限速狠」的镜像照样会被误选。
                val ms = (System.nanoTime() - t0) / 1_000_000
                if (bytes <= 0L || ms <= 0L) return null
                (bytes / 1024L) * 1000L / ms
            }
        } catch (e: Exception) {
            Log.d(TAG, "probe error: ${e.message?.take(40)} | ${url.take(60)}")
            null
        }
    }

    /**
     * 语义化版本数值比较：逐段比较主/次/修订号，缺段按 0 处理。
     *
     * 实现已收敛到 [ReleaseNotes.compareVersions] —— 版本区间的筛选和这里判断
     * 「有没有新版本」必须用同一套比较，否则会出现「弹窗说这是新版、日志区间却把它排除」。
     */
    private fun compareVersions(latest: String, current: String): Int =
        ReleaseNotes.compareVersions(latest, current)

}

data class UpdateResult(
    val hasUpdate: Boolean = false,
    val version: String = "",
    val downloadUrl: String = "",
    val releaseNotes: String = "",
    /**
     * [releaseNotes] 里包含几个版本的更新内容。
     *
     * 1 = 只有一版（当前已是最新，或退回服务器那条只给最新一版的路）；
     * >1 = 跨版本升级，界面上可以据此提示「含 N 个版本」。
     */
    val notesVersionCount: Int = 1,
    /** APK 的 SHA256（十六进制，小写，无前缀）。为空表示服务端没提供，此时不校验。 */
    val sha256: String = "",
    /** APK 字节数，仅用于进度显示的初值。 */
    val size: Long = 0L
)
