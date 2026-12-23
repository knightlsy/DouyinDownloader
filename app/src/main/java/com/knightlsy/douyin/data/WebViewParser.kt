package com.knightlsy.douyin.data

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * WebView 解析通道：HTML 静态解析拿不到数据时，用 headless WebView 加载分享页，
 * 借真实浏览器环境执行页面 JS，拦截 XHR/fetch 响应里的 aweme detail / item_list JSON。
 *
 * 注意：
 * - WebView 必须在主线程创建与销毁（Context 用 applicationContext，防 Activity 泄漏）
 * - CookieManager 是 WebView 全局单例，与 OkHttpClient 的请求头 Cookie 完全隔离，互不影响
 */
class WebViewParser(private val context: Context) {

    companion object {
        private const val TAG = "WebViewParser"
        /** 整体超时：页面加载 + JS 注入 + 接口返回的总预算 */
        private const val TIMEOUT_MS = 15_000L
        /** 解析出的 JSON 至少要这么长，太短视为空数据页 */
        private const val MIN_JSON_LENGTH = 500
        /** 拦截响应体上限：超过不构造响应（返回 null 让 WebView 自己加载），防无上限 readText OOM。 */
        private const val MAX_BODY_BYTES = 4 * 1024 * 1024

        private val mainHandler = Handler(Looper.getMainLooper())

        /**
         * 命中这些接口的 XHR 响应体就是我们要的解析数据。
         * 2026-09 逆向 m.douyin.com/iesdouyin.com 分享页 JS（6531 chunk）确认页面实际调用：
         * - /web/api/v2/aweme/iteminfo/   视频详情（旧 web API，仍被分享页使用）
         * - /web/api/v2/aweme/slidesinfo/ 图集详情（slides 分享页必走）
         * - /aweme/v1/web/aweme/detail    web 详情接口（部分场景）
         * - /aweme/v1/web/seo/entity/     SEO 数据（兜底）
         * 旧版只匹配 detail/item_list 导致 WebView 跑满 15s 超时空手而归。
         */
        private fun isAwemeJson(url: String): Boolean =
            url.contains("/web/api/v2/aweme/iteminfo/") ||
                url.contains("/web/api/v2/aweme/slidesinfo/") ||
                url.contains("/aweme/v1/web/aweme/detail") ||
                url.contains("/aweme/v1/web/seo/entity/") ||
                url.contains("aweme/v1/web/item_list")

        /**
         * 响应是否真的带可用数据（审查 D6）：旧版只看长度 >500，
         * 风控回的长错误 JSON（status_code 非 0 / item_list 被挖空）
         * 也算「命中」并立刻 finish，真正的响应再来也没机会了。
         * 现在要求：能解析为 JSON 对象/数组、顶层 status_code
         * 缺失或为 0、且树里确有带 aweme_id + video/images 的
         * item（item_list/aweme_details/aweme_detail/videoInfoRes
         * 等任意嵌套层级都算，递归找）。不命中就继续等下一路。
         */
        private fun isUsableAwemeJson(body: String): Boolean {
            if (body.length <= MIN_JSON_LENGTH) return false
            val trimmed = body.trim()
            return try {
                when {
                    trimmed.startsWith("{") -> {
                        val root = org.json.JSONObject(trimmed)
                        val status = root.opt("status_code")
                        if (status is Number && status.toInt() != 0) {
                            false
                        } else {
                            containsAwemeItem(root, 0, intArrayOf(0))
                        }
                    }
                    trimmed.startsWith("[") ->
                        containsAwemeItem(org.json.JSONArray(trimmed), 0, intArrayOf(0))
                    else -> false
                }
            } catch (_: Exception) {
                false
            }
        }

        /** 递归找 item 对象；深度与节点数双上限，防超大 JSON 把校验拖成卡顿。 */
        private fun containsAwemeItem(value: Any?, depth: Int, budget: IntArray): Boolean {
            if (depth > 12 || ++budget[0] > 10_000) return false
            return when (value) {
                is org.json.JSONObject -> {
                    if (isAwemeItemObject(value)) return true
                    val keys = value.keys()
                    while (keys.hasNext()) {
                        if (containsAwemeItem(value.opt(keys.next()), depth + 1, budget)) return true
                    }
                    false
                }
                is org.json.JSONArray -> {
                    for (i in 0 until value.length()) {
                        if (containsAwemeItem(value.opt(i), depth + 1, budget)) return true
                    }
                    false
                }
                else -> false
            }
        }

        /** item 的判据：有 aweme_id，且带 video 或非空 images（只有 id 的是被剥空的壳）。 */
        private fun isAwemeItemObject(obj: org.json.JSONObject): Boolean {
            if (obj.optString("aweme_id").isEmpty()) return false
            if (obj.optJSONObject("video") != null) return true
            val images = obj.optJSONArray("images")
            return images != null && images.length() > 0
        }
    }

    /**
     * JS hook 回传通道：页面里 fetch/XHR 的原始请求（带 POST body）
     * 照常执行，响应文本经这里回传。只收字符串、只做校验与 finish，
     * 不暴露任何可被页面利用的能力；destroy 时移除。
     */
    private inner class ParseBridge(private val onJson: (String) -> Unit) {
        @JavascriptInterface
        fun onAwemeJson(json: String?) {
            if (json.isNullOrEmpty() || json.length > MAX_BODY_BYTES) return
            if (isUsableAwemeJson(json)) {
                Log.d(TAG, "JS hook captured aweme JSON len=${json.length}")
                onJson(json)
            } else {
                Log.d(TAG, "JS hook JSON not usable (风控/挖空?), len=${json.length}")
            }
        }
    }

    /** 超时/协程取消后置位，避免迟到的回调再次 resume */
    private val cancelled = AtomicBoolean(false)

    /**
     * 加载分享页并抓取解析 JSON，返回原始 JSON 文本（item_list 数组 / aweme_detail 对象 /
     * _ROUTER_DATA 对象），交给上层 VideoRepository 复用 parseRouterData/parseItemList 解析。
     * 任何失败都返回 null，由上层决定是否报错。
     */
    suspend fun parse(contentId: String): String? = withContext(Dispatchers.Main) {
        cancelled.set(false)
        var webView: WebView? = null
        try {
            try {
                // 整个流程挂在主线程：创建 WebView、等回调、超时兜底都在这里
                suspendCancellableCoroutine { cont ->
                    webView = createAndLoad(contentId) { json ->
                        if (cont.isActive) cont.resume(json)
                    }
                    // 协程被取消时置位，超时定时器就不会再触发无意义的 finish
                    cont.invokeOnCancellation { cancelled.set(true) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "WebView parse failed: ${e.message}")
                null
            }
        } finally {
            // 无论成功/失败/取消都要销毁 WebView，防内存泄漏（此处必在主线程）
            cancelled.set(true)
            webView?.let { destroyQuietly(it) }
        }
    }

    /** 在主线程创建 headless WebView 并加载分享页，结果（JSON 或 null）通过回调回传 */
    @SuppressLint("SetJavaScriptEnabled")
    private fun createAndLoad(contentId: String, onResult: (String?) -> Unit): WebView {
        check(Looper.myLooper() == Looper.getMainLooper()) { "WebView 必须在主线程创建" }
        val webView = WebView(context.applicationContext)
        // captured 保证结果只回传一次（XHR 命中 / JS 注入命中 / 超时 三路竞争）
        val captured = AtomicBoolean(false)
        fun finish(json: String?) {
            if (captured.compareAndSet(false, true)) onResult(json)
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            loadWithOverviewMode = true
            useWideViewPort = true
            // headless 解析不需要加载图片，省流量也降低被页面脚本干扰的概率
            blockNetworkImage = true
            allowFileAccess = false
            allowContentAccess = false
            // UA 与 VideoRepository 的 baseHeaders 保持一致，提高接口命中率
            userAgentString = "Mozilla/5.0 (Linux; Android 14; Xiaomi 14 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        }

        // Cookie 隔离说明：CookieManager 是 WebView 全局单例，与 OkHttpClient（无 CookieJar）互不干扰。
        // 第三方 Cookie 只为本次解析打开，destroyQuietly 里恢复关闭（审查 42：
        // 旧版全局常开不恢复，等于给所有 WebView 场景开了第三方 Cookie）。
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        // JS hook 回传桥（审查 D6）：shouldInterceptRequest 拿不到 POST body，
        // 空 body 重放 POST 只会换回错误响应。改法是让页面原始请求带 body
        // 照常执行，hook 住 fetch/XHR 把响应文本回传到这里。
        webView.addJavascriptInterface(ParseBridge { json -> finish(json) }, "DouyinParseBridge")

        webView.webViewClient = object : WebViewClient() {
            // shouldInterceptRequest 在 WebView 的 IO 线程回调，这里抓 XHR 响应体
            override fun shouldInterceptRequest(
                view: WebView, request: WebResourceRequest
            ): WebResourceResponse? {
                val url = request.url.toString()
                if (!isAwemeJson(url)) return null
                // POST 等带 body 的请求不重放（审查 D6）：WebResourceRequest
                // 不暴露 body，旧版用空 body 重发只会拿到风控错误 JSON，
                // 还可能被长度判定误报命中。返回 null 让 WebView 执行
                // 原始请求（body 完整），响应由 JS hook 捕获回传。
                if (!request.method.equals("GET", true) &&
                    !request.method.equals("HEAD", true)
                ) {
                    Log.d(TAG, "Skip replay ${request.method} ${url.take(80)}, JS hook captures")
                    return null
                }
                try {
                    // 用裸 HttpURLConnection 读响应体，不复用业务 OkHttpClient，避免 Cookie/连接串扰
                    val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                    conn.connectTimeout = 10_000
                    conn.readTimeout = 10_000
                    conn.requestMethod = request.method
                    // 透传页面原始请求头（Agw-Js-Conv 等）+ Cookie（ttwid/odin_tt 等风控字段）
                    // 旧版只带 Cookie+UA 重发，丢了页面原生头，风控容易判异常
                    for ((k, v) in request.requestHeaders ?: emptyMap()) {
                        if (k.equals("Cookie", true) || k.equals("User-Agent", true)) continue
                        conn.setRequestProperty(k, v)
                    }
                    val cookie = CookieManager.getInstance().getCookie(url)
                    if (!cookie.isNullOrEmpty()) conn.setRequestProperty("Cookie", cookie)
                    conn.setRequestProperty("User-Agent", view.settings.userAgentString)
                    if (conn.responseCode in 200..299) {
                        // 限量读响应体（审查 42）：旧版 readText 无上限。
                        val bytes = conn.inputStream?.use { input ->
                            val out = java.io.ByteArrayOutputStream()
                            val buf = ByteArray(8192)
                            var total = 0
                            while (true) {
                                val n = input.read(buf)
                                if (n == -1) break
                                total += n
                                if (total > MAX_BODY_BYTES) break
                                out.write(buf, 0, n)
                            }
                            if (total > MAX_BODY_BYTES) null else out.toByteArray()
                        }
                        if (bytes == null) {
                            Log.w(TAG, "Intercept body too large, let WebView load: ${url.take(80)}")
                            return null
                        }
                        val body = bytes.toString(Charsets.UTF_8)
                        Log.d(TAG, "Intercepted ${url.take(120)} len=${body.length}")
                        // 命中判定校验 JSON 结构（审查 D6）：风控错误 JSON
                        // 长度够也不算命中，继续等 JS hook / 其它接口响应
                        if (isUsableAwemeJson(body)) {
                            finish(body)
                        } else {
                            Log.d(TAG, "Intercepted JSON not usable, keep waiting")
                        }
                        // 直接把已读到的响应还给 WebView（审查 42）：
                        // 旧版返回 null 让 WebView 把同一接口再请求一遍，
                        // 双倍请求更慢且更易触发风控。
                        val headers = conn.headerFields.entries
                            .mapNotNull { (k, v) -> k?.let { it to v.joinToString(",") } }
                            .toMap()
                        val mime = conn.contentType?.substringBefore(';')?.trim()
                            ?.takeIf { it.isNotEmpty() } ?: "application/json"
                        val encoding = conn.contentEncoding
                            ?: conn.contentType?.substringAfter("charset=", "")
                                ?.trim()?.takeIf { it.isNotEmpty() } ?: "utf-8"
                        return WebResourceResponse(
                            mime, encoding, conn.responseCode,
                            conn.responseMessage ?: "OK", headers,
                            java.io.ByteArrayInputStream(bytes),
                        )
                    } else {
                        Log.w(TAG, "Intercept ${url.take(120)} code=${conn.responseCode}")
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Intercept failed: ${e.message}")
                }
                // 非 2xx / 异常 / 超上限：返回 null 让 WebView 自己继续加载
                return null
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                // 尽早装 hook：分享页的详情接口常在 onPageFinished 前就发出，
                // 等页面加载完再装会错过那次（可能带 POST body 的）请求
                injectHook(view)
            }

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                injectJs(view)
            }

            /**
             * 装 fetch/XHR hook（审查 D6）：原始请求（含 POST body）由页面
             * 自己执行，hook 只克隆响应文本回传桥接层，不改请求、不吞响应。
             * __ddHooked 防重复包装；任何异常都静默，绝不弄坏页面本身。
             */
            private fun injectHook(view: WebView) {
                val js = """
                    (function() {
                        if (window.__ddHooked) return;
                        window.__ddHooked = true;
                        function isAweme(u) {
                            return !!u && (u.indexOf('/web/api/v2/aweme/iteminfo/') >= 0 ||
                                u.indexOf('/web/api/v2/aweme/slidesinfo/') >= 0 ||
                                u.indexOf('/aweme/v1/web/aweme/detail') >= 0 ||
                                u.indexOf('/aweme/v1/web/seo/entity/') >= 0 ||
                                u.indexOf('aweme/v1/web/item_list') >= 0);
                        }
                        function report(t) {
                            try {
                                if (t && t.length > 500 && window.DouyinParseBridge) {
                                    DouyinParseBridge.onAwemeJson(t);
                                }
                            } catch (e) {}
                        }
                        var origFetch = window.fetch;
                        if (origFetch) {
                            window.fetch = function(input, init) {
                                var url = '';
                                try { url = (typeof input === 'string') ? input : ((input && input.url) || ''); } catch (e) {}
                                var p = origFetch.apply(this, arguments);
                                if (isAweme(url)) {
                                    p.then(function(resp) {
                                        try { resp.clone().text().then(report).catch(function() {}); } catch (e) {}
                                    }).catch(function() {});
                                }
                                return p;
                            };
                        }
                        var XHR = window.XMLHttpRequest;
                        if (XHR && XHR.prototype) {
                            var origOpen = XHR.prototype.open;
                            var origSend = XHR.prototype.send;
                            XHR.prototype.open = function(method, url) {
                                this.__ddUrl = url;
                                this.__ddMethod = method;
                                return origOpen.apply(this, arguments);
                            };
                            XHR.prototype.send = function(body) {
                                this.__ddBody = body;
                                if (isAweme(this.__ddUrl)) {
                                    var self = this;
                                    this.addEventListener('load', function() {
                                        try { report(self.responseText); } catch (e) {}
                                    });
                                }
                                return origSend.apply(this, arguments);
                            };
                        }
                    })();
                """.trimIndent()
                view.evaluateJavascript(js, null)
            }

            /** 页面加载完后兜底读一次全局静态数据，弱网下可能比 XHR 更早可用 */
            private fun injectJs(view: WebView) {
                injectHook(view)
                val js = """
                    (function() {
                        try {
                            if (window._ROUTER_DATA) { return JSON.stringify(window._ROUTER_DATA); }
                            var el = document.querySelector('script#__NEXT_DATA__');
                            if (el && el.textContent) { return el.textContent; }
                        } catch (e) {}
                        return '';
                    })();
                """.trimIndent()
                view.evaluateJavascript(js) { value ->
                    // evaluateJavascript 返回的是 JSON 编码后的字符串字面量，先解码再判断
                    val text = decodeJsValue(value)
                    Log.d(TAG, "JS injected data len=${text.length}")
                    // 同样校验结构：_ROUTER_DATA 里 item_list 被挖空时不算命中，
                    // 留给 XHR/hook 通道继续等（审查 D6）
                    if (isUsableAwemeJson(text)) finish(text)
                }
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                // 分享页会 302 跳转（m.douyin.com → www.iesdouyin.com/share/slides|video），
                // 每次 URL 变化都补一次 JS 注入，避免只注入在跳转前的骨架页上
                if (!url.isNullOrEmpty() && url.startsWith("http")) injectJs(view)
            }
        }

        // 2026-09 实测分享链接会 302 到 www.iesdouyin.com/share/slides|video|note，
        // 直接加载 m.douyin.com 会多一次跳转耗时；但视频/图集路径不同，
        // 保守起见仍从 m.douyin.com 进，让服务端决定落点。
        val shareUrl = "https://m.douyin.com/share/video/$contentId/"
        Log.d(TAG, "WebView load $shareUrl")
        webView.loadUrl(shareUrl)

        // 整体超时：不管走到哪一步，15 秒内必须给结论（finish 只生效一次）
        mainHandler.postDelayed({
            if (!cancelled.get()) {
                Log.w(TAG, "WebView parse timeout after ${TIMEOUT_MS / 1000}s")
                finish(null)
            }
        }, TIMEOUT_MS)

        return webView
    }

    /** 把 evaluateJavascript 的返回值（JSON 字符串字面量）解码成原始文本 */
    private fun decodeJsValue(value: String?): String {
        if (value.isNullOrEmpty() || value == "null") return ""
        return try {
            if (value.startsWith("\"")) {
                org.json.JSONTokener(value).nextValue().toString()
            } else value
        } catch (_: Exception) {
            value
        }
    }

    private fun destroyQuietly(webView: WebView) {
        try {
            // 恢复第三方 Cookie 策略（本次解析临时打开的，审查 42）
            runCatching {
                CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false)
            }
            runCatching { webView.removeJavascriptInterface("DouyinParseBridge") }
            webView.stopLoading()
            webView.loadUrl("about:blank")
            webView.clearHistory()
            webView.removeAllViews()
            webView.destroy()
        } catch (e: Exception) {
            Log.w(TAG, "WebView destroy failed: ${e.message}")
        }
    }
}
