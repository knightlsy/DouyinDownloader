package com.knightlsy.douyin.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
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
        // 第一优先级：默认线路
        // 公开给 AboutScreen 复用 —— 那边原来直接问 GitHub 匿名 API，
        // 国内被限流（403）时更新日志整块变空，改为先问这里。
        const val API_URL = "https://douyinapi.knightlsy.cn"
        /** 加速线路在线路列表里的名字（界面显示用；竞速时和其它线路平等竞争）。 */
        private const val SELF_HOSTED_NAME = "加速线路"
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
         * 竞速的第三条线路。gh-proxy 实测可代理
         * api.github.com（2026-12 验证 200）；ghproxy.net 同路径 403，不用。
         */
        const val MIRROR_RELEASES_API = "https://gh-proxy.com/$GITHUB_RELEASES_API"

        /** 检查竞速三条线路的地址。 */
        const val SERVER_CHECK_URL = "$API_URL/api/check-update"
        const val GITHUB_CHECK_URL = GITHUB_RELEASES_API
        /** 检查竞速总超时（毫秒）。超时按检查失败报，不阻塞界面。 */
        private const val CHECK_TIMEOUT_MS = 12_000L
        /** 首个有效结果到达后等其余线路的收集窗口（毫秒），窗口内取最高版本。 */
        private const val COLLECT_GRACE_MS = 2_500L
        /** 下载选线竞速总预算（毫秒）。全部线路都没应答时，到点回退原始地址。 */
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

    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        // 总时限兜底：DNS 卡住/滴数据时 connect/read 超时管不住，
        // 关于页拉日志是串行两条线，没它能挂几十秒
        .callTimeout(12, TimeUnit.SECONDS)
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

    /**
     * 竞速中在途 OkHttp Call 的登记表。
     *
     * 协程取消打不断阻塞的 execute()，输掉的线路必须靠 call.cancel() 真正断开，
     * 否则它们会一直占着连接跑到超时，竞速就只剩表面。赢家产生后统一 cancelAll：
     * 赢家自己的 Call 此时已读完关闭，cancel 它没有副作用。
     */
    private class CallRegistry {
        private val calls = mutableListOf<Call>()
        fun add(call: Call) {
            synchronized(calls) { calls.add(call) }
        }
        fun cancelAll() {
            val snapshot = synchronized(calls) { calls.toList() }
            snapshot.forEach { runCatching { it.cancel() } }
        }
    }

    private fun newCall(
        httpClient: OkHttpClient,
        request: Request,
        registry: CallRegistry?,
    ): Call = httpClient.newCall(request).also { registry?.add(it) }

    // 字段全可空：JSON 显式 null 时 Gson 绕过 Kotlin 非空声明与默认值
    // 直接塞 null（审查条目 50），消费处一律 ?: 兜底而不是 NPE 整单失败。
    private data class GithubRelease(
        @SerializedName("tag_name") val tagName: String? = "",
        @SerializedName("html_url") val htmlUrl: String? = "",
        @SerializedName("published_at") val publishedAt: String? = "",
        val body: String? = "",
        val draft: Boolean = false,
        val prerelease: Boolean = false,
        val assets: List<GithubAsset?>? = emptyList()
    ) {
        fun toEntry(): ReleaseEntry {
            val apk = assets?.filterNotNull()
                ?.firstOrNull { (it.name ?: "").endsWith(".apk") }
            return ReleaseEntry(
                tagName = tagName ?: "",
                body = body ?: "",
                draft = draft,
                prerelease = prerelease,
                // 没有 apk 包的版本用户根本装不上，不该出现在更新日志里
                hasApk = apk != null,
                publishedAt = publishedAt ?: "",
                downloadUrl = apk?.browserDownloadUrl ?: ""
            )
        }
    }

    private data class GithubAsset(
        val name: String? = "",
        @SerializedName("browser_download_url") val browserDownloadUrl: String? = "",
        /** 形如 "sha256:abc..."，GitHub 从 2024 年起提供 */
        val digest: String? = "",
        val size: Long = 0L
    )

    data class ServerApiResponse(
        @SerializedName("has_update") val hasUpdate: Boolean = false,
        val version: String? = "",
        @SerializedName("download_url") val downloadUrl: String? = "",
        @SerializedName("release_notes") val releaseNotes: String? = "",
        val sha256: String? = "",
        val size: Long = 0L,
        @SerializedName("published_at") val publishedAt: String? = ""
    )

    /**
     * 服务器检查结果：[Valid] 是能成功解析的响应（有无新版都算有效，
     * 竞速时先到先采纳）；[Unreachable] 是连不上/错误/不可解析，不算赢，
     * 要等其余线路。
     */
    private sealed class CheckOutcome {
        data class Valid(val result: UpdateResult) : CheckOutcome()
        object Unreachable : CheckOutcome()
    }

    /**
     * GitHub Release 列表接口的解析结果。
     *
     * [notes] 是按版本区间合并好的更新日志：当前已是最新时只有当前这一版，
     * 跨版本时是「当前之后、最新之前（含）」的全部版本。列表接口失败时整个返回 null，
     * 调用方退回默认线路那条只给最新一版内容的路。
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
     * 检查更新：三条线路并发，收集窗口内全部有效结果取最高版本。
     *
     * 线路一默认线路、线路二 GitHub 直连、线路三镜像加速同时发起；
     * 首个有效结果到达后开 2.5 秒收集窗口等其余线路，窗口内取版本最高者
     * （默认线路数据滞后时不会把 GitHub 的真新版判没）。三条全失败或
     * 总超时才报检查失败（[UpdateResult.checkFailed]）。「已是最新」同样是
     * 有效结果。冷启动自动检查走同一套逻辑：没新版不打扰。
     */
    suspend fun checkForUpdate(currentVersion: String): UpdateResult = coroutineScope {
        val startedAt = System.nanoTime()
        val registry = CallRegistry()
        val channel = Channel<UpdateResult?>(Channel.UNLIMITED)
        val lines: List<Pair<String, suspend () -> UpdateResult?>> = listOf(
            "线路一·默认线路" to {
                when (val outcome = checkServer(currentVersion, registry)) {
                    is CheckOutcome.Valid -> outcome.result
                    CheckOutcome.Unreachable -> null
                }
            },
            "线路二·GitHub 直连" to {
                fetchGithubReleases(currentVersion, GITHUB_RELEASES_API, registry)
                    ?.let { githubResult(it, currentVersion) }
            },
            "线路三·镜像加速" to {
                fetchGithubReleases(currentVersion, MIRROR_RELEASES_API, registry)
                    ?.let { githubResult(it, currentVersion) }
            },
        )
        val jobs = lines.map { (name, block) ->
            launch(Dispatchers.IO) {
                val result = try {
                    block()?.copy(sourceLine = name)
                } catch (e: Exception) {
                    Log.w(TAG, "check line $name failed: ${e.message?.take(60)}")
                    null
                }
                channel.trySend(result)
            }
        }
        // 收集窗口取最高版本（审查条目 17）：以前第一个非空结果即 winner，
        // 默认线路数据滞后先回「无更新」时，GitHub 线路的真新版被丢弃。
        // 现在首个有效结果到达后再等一个短窗口收齐其余线路，取版本最高者；
        // 三条全到/窗口到期/总超时任一触发即定案，不无限等慢线路。
        val collected = mutableListOf<UpdateResult>()
        try {
            val deadline = System.nanoTime() + CHECK_TIMEOUT_MS * 1_000_000L
            var graceDeadline = Long.MAX_VALUE
            var received = 0
            while (received < lines.size) {
                val now = System.nanoTime()
                val waitMs = (minOf(deadline, graceDeadline) - now) / 1_000_000L
                if (waitMs <= 0L) break
                val wrapped = withTimeoutOrNull(waitMs) {
                    Result.success(channel.receive())
                } ?: break
                received++
                val result = wrapped.getOrNull()
                if (result != null) {
                    if (collected.isEmpty()) {
                        graceDeadline = System.nanoTime() + COLLECT_GRACE_MS * 1_000_000L
                    }
                    collected += result
                }
            }
        } finally {
            // 赢家已产生 / 全失败 / 超时 / 调用方取消：输掉的请求真取消，
            // 不让它们在后台跑到超时。coroutineScope 会等子任务收尾，
            // call.cancel() 让阻塞的 execute() 立刻抛错退出。
            jobs.forEach { it.cancel() }
            registry.cancelAll()
        }
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        // 胜者必须可下载：有新版但 downloadUrl 为空/非 http 的结果不能赢，
        // 否则弹窗点下去无包可下；同版本时校验元数据（sha256/size）全的优先，
        // 胜者缺元数据时从同版本其它线路的结果里补。
        val downloadable = collected.filter { it.hasUpdate && it.downloadUrl.isDownloadableUrl() }
        val winner = downloadable.maxWithOrNull { a, b ->
            val byVersion = ReleaseNotes.compareVersions(a.version, b.version)
            if (byVersion != 0) byVersion
            else a.metadataScore().compareTo(b.metadataScore())
        }?.let { best ->
            val sameVersion = collected.filter {
                ReleaseNotes.compareVersions(it.version, best.version) == 0
            }
            best.copy(
                sha256 = best.sha256.ifBlank {
                    sameVersion.firstOrNull { it.sha256.isNotBlank() }?.sha256 ?: ""
                },
                size = if (best.size > 0L) best.size
                else sameVersion.firstOrNull { it.size > 0L }?.size ?: 0L,
                releaseNotes = best.releaseNotes.ifBlank {
                    sameVersion.firstOrNull { it.releaseNotes.isNotBlank() }
                        ?.releaseNotes ?: ""
                },
            )
        }
        when {
            winner != null -> winner.copy(checkElapsedMs = elapsedMs)
                .also { Log.d(TAG, "Update check adopted: ${it.sourceLine} v${it.version} ${elapsedMs}ms") }
            // 已知有新版但所有线路都给不出可下载地址：报检查失败（可重试），
            // 绝不能误报「已是最新」把真新版判没。
            collected.any { it.undownloadable } -> UpdateResult(
                hasUpdate = false,
                version = collected.filter { it.undownloadable }
                    .maxWithOrNull { a, b ->
                        ReleaseNotes.compareVersions(a.version, b.version)
                    }?.version ?: "",
                checkFailed = true,
                undownloadable = true,
                checkElapsedMs = elapsedMs,
            ).also { Log.w(TAG, "Update v${it.version} known but no downloadable URL") }
            collected.isNotEmpty() -> collected.maxWithOrNull { a, b ->
                ReleaseNotes.compareVersions(a.version, b.version)
            }!!.copy(checkElapsedMs = elapsedMs)
            else -> UpdateResult(
                hasUpdate = false, checkFailed = true, checkElapsedMs = elapsedMs
            )
        }
    }

    /**
     * 拉 GitHub Release 列表并合并出跨版本更新日志。失败（限流 / 断网 / 解析不了）返回 null。
     *
     * 版本区间规则只有一份（ReleaseNotes），三条竞速线路共用。
     */
    private suspend fun fetchGithubReleases(
        currentVersion: String,
        apiUrl: String = GITHUB_RELEASES_API,
        registry: CallRegistry? = null,
    ): GithubReleaseInfo? =
        withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url(apiUrl)
                    .header("Accept", "application/vnd.github+json")
                    .build()

                newCall(client, request, registry).execute().use { response ->
                    if (!response.isSuccessful) {
                        Log.w(TAG, "GitHub releases API failed: ${response.code}")
                        return@withContext null
                    }

                    val json = response.body?.string() ?: return@withContext null
                    // 403 的响应体是个对象而不是数组，fromJson 会抛异常，被下面的 catch 兜住
                    val releases = gson.fromJson(json, Array<GithubRelease?>::class.java)?.filterNotNull()
                        ?: return@withContext null

                    val entries = releases.map { it.toEntry() }
                    val latest = ReleaseNotes.latestEntry(entries) ?: return@withContext null
                    val latestVersion = ReleaseNotes.normalizeVersion(latest.tagName)

                    // 取最新那一版的 apk 资源：下载地址 / SHA256 / 大小都来自它
                    val latestRaw = releases.firstOrNull {
                        ReleaseNotes.normalizeVersion(it.tagName ?: "") == latestVersion
                    }
                    val apk = latestRaw?.assets?.filterNotNull()
                        ?.firstOrNull { (it.name ?: "").endsWith(".apk") }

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

    /** 服务器检查。能解析出版本信息才算有效结果，见 CheckOutcome。 */
    private suspend fun checkServer(
        currentVersion: String,
        registry: CallRegistry? = null,
    ): CheckOutcome = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url("$API_URL/api/check-update")
                .get()
                .build()

            newCall(client, request, registry).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "Server check failed: ${response.code}")
                    return@withContext CheckOutcome.Unreachable
                }

                val json = response.body?.string()
                    ?: return@withContext CheckOutcome.Unreachable
                val apiResponse = gson.fromJson(json, ServerApiResponse::class.java)
                    ?: return@withContext CheckOutcome.Unreachable
                if (apiResponse.version.isNullOrBlank()) {
                    return@withContext CheckOutcome.Unreachable
                }

                // 数值比较，不用 !=：
                // 服务器若因缓存/回滚返回了更旧的版本号，!="" 会把它当成
                // 「有新版本」，用户点下去反而装回旧版。
                val newer = apiResponse.hasUpdate &&
                    compareVersions(apiResponse.version ?: "", currentVersion) > 0
                val url = apiResponse.downloadUrl ?: ""
                // 有新版但没给可下载地址：hasUpdate 不能为 true（弹窗无包可下），
                // 用 undownloadable 标记，竞速定案时报检查失败而非已是最新。
                val hasNewer = newer && url.isDownloadableUrl()

                CheckOutcome.Valid(
                    UpdateResult(
                        hasUpdate = hasNewer,
                        undownloadable = newer && !url.isDownloadableUrl(),
                        version = apiResponse.version ?: "",
                        // 不在检查阶段探测下载线路：点「立即更新」时再竞速选线
                        downloadUrl = url,
                        // 这条路只有最新一版的内容，过一遍 markdown 清理，
                        // 和 GitHub 那条路显示出来的格式保持同一套
                        releaseNotes = ReleaseNotes.toPlainText(apiResponse.releaseNotes ?: ""),
                        sha256 = apiResponse.sha256 ?: "",
                        size = apiResponse.size,
                        packagedAt = (apiResponse.publishedAt ?: "").take(10),
                    )
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Server check error: ${e.message?.take(60)}")
            CheckOutcome.Unreachable
        }
    }

    /** GitHub 列表结果转 UpdateResult。已是最新也返回有效结果（竞速先到先采纳）。 */
    private fun githubResult(info: GithubReleaseInfo, currentVersion: String): UpdateResult {
        val newer = ReleaseNotes.compareVersions(info.latestVersion, currentVersion) > 0
        // 最新版没有 apk 资源/地址不可下载时同样标记 undownloadable，
        // 不能因为 hasUpdate=false 就被当成「已是最新」。
        val hasNewer = newer && info.downloadUrl.isDownloadableUrl()
        return UpdateResult(
            hasUpdate = hasNewer,
            undownloadable = newer && !info.downloadUrl.isDownloadableUrl(),
            version = info.latestVersion,
            downloadUrl = info.downloadUrl,
            releaseNotes = info.notes.text,
            notesVersionCount = info.notes.versionCount,
            // GitHub asset 的 digest 形如 "sha256:abc..."，前缀已在解析时去掉
            sha256 = info.sha256,
            size = info.size,
            packagedAt = info.publishedAt.take(10),
        )
    }

    /** 更新日志一条：版本号 + 该版自己的更新内容（纯文本）。 */
    data class ChangelogVersion(val version: String, val notes: String)

    /**
     * 拉最近几个版本的更新日志（关于页用）。
     *
     * 与检查更新分开：检查只关心「有没有新版」，日志要的是历史版本列表。
     * GitHub 直连失败退镜像；都失败返回空，界面只显示当前版本行。
     * 正文切分/清理复用 [ReleaseNotes] 同一套规则。
     */
    /** 关于页更新日志只显示最近 3 个版本（含最新版）。 */
    suspend fun fetchChangelog(limit: Int = 3): List<ChangelogVersion> =
        withContext(Dispatchers.IO) {
            for (apiUrl in listOf(GITHUB_RELEASES_API, MIRROR_RELEASES_API)) {
                try {
                    val request = Request.Builder()
                        .url(apiUrl)
                        .header("Accept", "application/vnd.github+json")
                        .build()
                    val entries = newCall(client, request, null).execute().use { response ->
                        if (!response.isSuccessful) return@use null
                        val json = response.body?.string() ?: return@use null
                        gson.fromJson(json, Array<GithubRelease?>::class.java)
                            ?.filterNotNull()?.map { it.toEntry() }
                    } ?: continue
                    val versions = entries
                        .filter { ReleaseNotes.isUsable(it) }
                        .distinctBy { ReleaseNotes.normalizeVersion(it.tagName) }
                        .sortedWith(
                            Comparator { a, b ->
                                ReleaseNotes.compareVersions(
                                    ReleaseNotes.normalizeVersion(b.tagName),
                                    ReleaseNotes.normalizeVersion(a.tagName),
                                )
                            }
                        )
                        .take(limit)
                        .mapNotNull { entry ->
                            val version = ReleaseNotes.normalizeVersion(entry.tagName)
                            val notes = ReleaseNotes.toPlainText(
                                ReleaseNotes.extractOwnSection(entry.body, version)
                            )
                            if (notes.isBlank()) null
                            else ChangelogVersion(version, notes)
                        }
                    if (versions.isNotEmpty()) return@withContext versions
                } catch (e: Exception) {
                    Log.w(TAG, "fetchChangelog error: ${e.message?.take(60)}")
                }
            }
            emptyList()
        }

    /**
     * 下载端点：名字 + 地址 + 实测速度。给界面显示"从哪条线路下"用。
     */
    data class DownloadEndpoint(
        val name: String,
        val url: String,
        /** 实测下载速度（KB/s）。-1 表示没测出任何线路，退回了原始地址。 */
        val speedKbps: Long,
        /** 自建代理和公共镜像算镜像；GitHub 直连不算。仅作线路属性记录。 */
        val isMirror: Boolean,
        /** 选线竞速耗时（毫秒），界面显示用。 */
        val elapsedMs: Long = 0L,
    )

    /** 候选线路。 */
    private data class Candidate(val name: String, val url: String, val isMirror: Boolean)

    /**
     * 下载选线竞速：候选线路并发探测，最先返回有效响应的采纳，其余立即取消，
     * 然后只用采纳的那条单线下载（不在这里下完整 APK）。
     *
     * 探测用 Range 拉一小段样本（见 probeSpeed）：先把样本拉完的线路就是
     * 「响应有效且传输最快」的那条，采纳它不再等其余线路翻盘，也不再给
     * 自建代理优先权——所有候选平等竞速。某条先失败不算赢，继续等其余；
     * 全部失败/超时才回退原始地址，不阻断用户。
     */
    suspend fun resolveFastest(
        downloadUrl: String,
        exclude: Set<String> = emptySet(),
    ): DownloadEndpoint = coroutineScope {
        val startedAt = System.nanoTime()
        val ghUrl = extractGithubUrl(downloadUrl)
        val all = buildCandidates(ghUrl, downloadUrl)

        // 排除本次会话里已经失败过的线路，避免校验失败后又竞速选回同一条坏线死循环。
        val candidates = all.filterNot { it.url in exclude }
        Log.d(TAG, "Racing ${candidates.size}/${all.size} endpoints (excluded ${exclude.size})")

        if (candidates.isEmpty()) {
            Log.w(TAG, "All endpoints excluded, falling back to original URL")
            return@coroutineScope DownloadEndpoint("原始地址", downloadUrl, -1L, false)
        }
        // 单候选也走下面的竞速通道：probeSpeed 是阻塞 execute()，
        // 只有登记进 registry 才能在协程取消时靠 call.cancel() 真断开。
        val registry = CallRegistry()
        val channel = Channel<DownloadEndpoint?>(Channel.UNLIMITED)
        val jobs = candidates.map { cand ->
            launch(Dispatchers.IO) {
                val endpoint = try {
                    probeSpeed(cand.url, registry)?.let { kbps ->
                        DownloadEndpoint(cand.name, cand.url, kbps, cand.isMirror)
                    }
                } catch (e: Exception) {
                    null
                }
                channel.trySend(endpoint)
            }
        }
        var winner: DownloadEndpoint? = null
        try {
            withTimeoutOrNull(PROBE_BUDGET_MS) {
                var failures = 0
                while (winner == null && failures < candidates.size) {
                    val endpoint = channel.receive()
                    if (endpoint != null) winner = endpoint else failures++
                }
            }
        } finally {
            jobs.forEach { it.cancel() }
            registry.cancelAll()
        }

        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        winner?.copy(elapsedMs = elapsedMs)
            ?.also { Log.d(TAG, "Download line adopted: ${it.name} ${it.speedKbps}KB/s ${elapsedMs}ms") }
            // 只剩一条候选且没测通：仍用它（原始地址可能正是已被排除的坏线）；
            // 多候选全没测通才回退原始地址，不阻断用户。
            ?: if (candidates.size == 1) {
                val one = candidates.first()
                DownloadEndpoint(one.name, one.url, -1L, one.isMirror, elapsedMs)
            } else {
                DownloadEndpoint("原始地址", downloadUrl, -1L, false).also {
                    Log.w(TAG, "No endpoint answered within ${PROBE_BUDGET_MS}ms, using original URL")
                }
            }
    }

    /**
     * 一条下载线路的测速结果，给更新页「下载线路」行显示与手动选线用。
     *
     * [latencyMs] / [speedKbps] 为 null = 这条线没测通（或本会话已失败被排除）。
     * 名字是给用户看的「线路一/二/三/四」，[detail] 是它背后的实际通道。
     */
    data class LineProbe(
        val name: String,
        val detail: String,
        val url: String,
        val latencyMs: Long?,
        val speedKbps: Long?,
    ) {
        val available: Boolean get() = speedKbps != null
    }

    /**
     * 更新页展示的线路 = 自动竞速 [resolveFastest] 的全部候选，同一集合。
     * 以前展示只取三条、竞速有四条（ghproxy.net 只竞速不展示），自动选线
     * 可能选到界面上不存在的线路，用户也手动选不了它。现在四条全展示：
     * 线路一自建代理、线路二 GitHub 直连、线路三 gh-proxy.com、
     * 线路四 ghproxy.net（慢但作兜底，测速结果会如实显示）。
     */
    private fun displayCandidates(downloadUrl: String): List<Candidate> {
        val all = buildCandidates(extractGithubUrl(downloadUrl), downloadUrl)
        if (all.size <= 1) return all
        val selfHosted = all.filter { it.name == SELF_HOSTED_NAME }
        val direct = all.filter { !it.isMirror }
        val mirrors = all.filter { it.isMirror && it.name != SELF_HOSTED_NAME }
        return selfHosted + direct + mirrors
    }

    /** 线路序号名：线路一/二/三/四。界面与下载中提示共用同一套叫法。 */
    fun lineDisplayName(downloadUrl: String, endpointName: String): String {
        val idx = displayCandidates(downloadUrl).indexOfFirst { it.name == endpointName }
        return when (idx) {
            0 -> "线路一"
            1 -> "线路二"
            2 -> "线路三"
            3 -> "线路四"
            else -> endpointName
        }
    }

    /**
     * 并发测速全部展示线路（与自动竞速同一候选集），全部测完才返回，
     * 顺序与展示一致。复用选线竞速同一套 [probeSpeed] 样本探测；
     * 已失败被排除的线路不真测，直接报不可用，免得用户手动又选回坏线。
     *
     * 取消必须真断开底层 OkHttp call：probeSpeedTimed 是阻塞 execute()，
     * 协程取消打不断它。沿用竞速的 channel 收集模式——收集端被取消时
     * receive 抛 CancellationException，finally 里 registry.cancelAll()
     * 把在途 call 全部断开，子任务随即抛错退出，不挂到 callTimeout。
     */
    suspend fun probeLines(
        downloadUrl: String,
        exclude: Set<String> = emptySet(),
    ): List<LineProbe> = coroutineScope {
        val names = listOf("线路一", "线路二", "线路三", "线路四")
        val candidates = displayCandidates(downloadUrl)
        val registry = CallRegistry()
        val channel = Channel<Pair<Int, LineProbe>>(Channel.UNLIMITED)
        val jobs = candidates.mapIndexed { i, cand ->
            launch(Dispatchers.IO) {
                val name = names.getOrElse(i) { cand.name }
                val probe = if (cand.url in exclude) {
                    LineProbe(name, cand.name, cand.url, null, null)
                } else {
                    val timed = probeSpeedTimed(cand.url, registry)
                    LineProbe(name, cand.name, cand.url, timed?.second, timed?.first)
                }
                channel.trySend(i to probe)
            }
        }
        try {
            val results = arrayOfNulls<LineProbe>(candidates.size)
            repeat(candidates.size) {
                val (i, probe) = channel.receive()
                results[i] = probe
            }
            results.filterNotNull()
        } finally {
            jobs.forEach { it.cancel() }
            registry.cancelAll()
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
    private fun probeSpeed(url: String, registry: CallRegistry? = null): Long? =
        probeSpeedTimed(url, registry)?.first

    /** 同 [probeSpeed]，额外带回样本耗时（毫秒），更新页显示延迟用。 */
    private fun probeSpeedTimed(
        url: String,
        registry: CallRegistry? = null,
    ): Pair<Long, Long>? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("Range", "bytes=0-131071")
                .build()
            val t0 = System.nanoTime()
            newCall(probeClient, req, registry).execute().use { resp ->
                // 只认 200/206：OkHttp 默认跟随重定向，最终还停在 3xx
                // 说明没拿到文件本体，不能算这条线可用。
                if (resp.code != 200 && resp.code != 206) {
                    Log.d(TAG, "probe fail ${resp.code}: ${url.take(60)}")
                    return null
                }
                // 验内容不只验状态码：镜像劫持/失效最常见的形态是
                // 200 + HTML 错误页，字节数不少、速度还快，不验内容就会
                // 被选成「最快线路」，整包下完才在校验阶段被丢弃。
                val contentType = resp.header("Content-Type")?.lowercase() ?: ""
                if (contentType.startsWith("text/html") ||
                    contentType.startsWith("application/json")
                ) {
                    Log.d(TAG, "probe reject content-type $contentType: ${url.take(60)}")
                    return null
                }
                // 206 必须是从 0 开始的区间，否则样本头不是文件头，
                // 下面的魔数校验无从谈起。
                val contentRange = resp.header("Content-Range")
                if (resp.code == 206 && contentRange != null &&
                    !contentRange.startsWith("bytes 0-")
                ) {
                    Log.d(TAG, "probe reject range $contentRange: ${url.take(60)}")
                    return null
                }
                // 只读最多 128KB。有些镜像不认 Range（回 200 + 整个文件），
                // 这时候 body.bytes() 会把 10MB 全读进内存，既费流量又拖慢测速 ——
                // 所以这里手动截断，读够样本就断开。
                var headPk = false
                val bytes = resp.body?.byteStream()?.use { ins ->
                    val buf = ByteArray(131_072)
                    var total = 0
                    while (total < buf.size) {
                        val n = ins.read(buf, total, buf.size - total)
                        if (n < 0) break
                        total += n
                    }
                    // APK 是 ZIP，文件头必须是 PK\x03\x04。HTML/JSON
                    // 错误页过不了这一关（与 ApkUpdater.looksLikeApk 同口径）。
                    headPk = total >= 4 &&
                        buf[0] == 0x50.toByte() && buf[1] == 0x4B.toByte() &&
                        buf[2] == 0x03.toByte() && buf[3] == 0x04.toByte()
                    total.toLong()
                } ?: 0L
                if (!headPk) {
                    Log.d(TAG, "probe reject non-APK head: ${url.take(60)}")
                    return null
                }
                // 计时必须在样本读完之后再取：t0 到这里包含握手 + 首包 + 128KB 传输，
                // 才是注释里说的「真实传输速度」。旧版在读 body 前就取了 ms，
                // 测的其实还是首字节延迟，「握手快、限速狠」的镜像照样会被误选。
                val ms = (System.nanoTime() - t0) / 1_000_000
                if (bytes <= 0L || ms <= 0L) return null
                ((bytes / 1024L) * 1000L / ms) to ms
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

    /** 可下载地址：非空且是 http(s) 直链。相对路径/空串都下不了。 */
    private fun String.isDownloadableUrl(): Boolean =
        startsWith("https://") || startsWith("http://")

    /** 校验元数据完整度：sha256 权重最高，其次 size。竞速同版本时比这个。 */
    private fun UpdateResult.metadataScore(): Int =
        (if (sha256.isNotBlank()) 2 else 0) + (if (size > 0L) 1 else 0)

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
    val size: Long = 0L,
    /** 竞速采纳的线路名（如「线路一·默认线路」），界面显示用。 */
    val sourceLine: String = "",
    /** 最新版发布时间（yyyy-MM-dd），取不到为空。 */
    val packagedAt: String = "",
    /** 三条线路全失败/超时。区别于「已是最新」，界面不能把失败显示成最新。 */
    val checkFailed: Boolean = false,
    /**
     * 已知有新版本，但所有线路都给不出可下载地址（无 apk 资源/地址为空）。
     * 与 [checkFailed] 同时为 true：界面报「发现新版本但下载地址暂不可用，
     * 请稍后重新检查」，不误报已是最新，也不弹无包可下的强制更新页。
     */
    val undownloadable: Boolean = false,
    /** 竞速总耗时（毫秒），界面显示采纳线路时带上。 */
    val checkElapsedMs: Long = 0L,
    /**
     * 是否用户在关于页手动检查后主动点「应用内下载更新」触发的。
     *
     * 手动路径允许关闭/取消更新弹窗；冷启动自动检查（默认 false）是
     * 强制更新，不开放关闭入口。竞速逻辑不读这个字段，只由
     * AboutScreen publish 时置 true、ForceUpdateFlow 消费。
     */
    val manual: Boolean = false
)
