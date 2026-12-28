package com.knightlsy.douyin.data

import com.knightlsy.douyin.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 解析失败手动上报：只在用户点弹窗「上报」时发送，绝不自动上报。
 *
 * 复用入口失效通道（POST /api/failures，failure_logs 表）：
 * entry=app_parse、stage=parse 与自动上报同结构；
 * exception_type 带 manual_ 前缀区分手动上报。
 * 上报内容：失败原因分类、失败链接、应用版本、抖音版本。
 * 不含账号信息。
 *
 * 服务端 failure_logs.link 列已部署（2026-12-28），链接落库。
 */
object ParseFailureReporter {

    /** 失败原因分类（纯函数，单测覆盖）：只出白名单短码，不拼自由文本。 */
    internal fun reasonCode(message: String): String = when {
        message.contains("超时") -> "timeout"
        message.contains("网络") -> "network"
        else -> "parse_failed"
    }

    /** 组装上报载荷（纯函数，单测覆盖）。 */
    internal fun buildPayload(
        message: String,
        link: String,
        appVersion: String,
        appVersionCode: Int,
        douyinVersion: String,
        douyinVersionCode: Long,
    ): Map<String, Any?> = linkedMapOf(
        "entry" to "app_parse",
        "stage" to "parse",
        // manual_ 前缀 = 用户手动上报，与自动失效上报区分
        "exception_type" to "manual_" + reasonCode(message),
        "link" to link.take(500),
        "app_version" to appVersion,
        "app_version_code" to appVersionCode,
        "douyin_version" to douyinVersion,
        "douyin_version_code" to douyinVersionCode.takeIf { it > 0 },
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    /** 发送一次手动上报，成功返回 true。密钥未配置直接失败，不假装成功。 */
    suspend fun report(
        message: String,
        link: String,
        douyinVersion: String,
        douyinVersionCode: Long,
    ): Boolean = withContext(Dispatchers.IO) {
        if (BuildConfig.SYNC_API_KEY.isBlank()) {
            LogStore.w("parse", "手动上报失败：上报密钥未配置")
            return@withContext false
        }
        try {
            val payload = buildPayload(
                message = message,
                link = link,
                appVersion = BuildConfig.VERSION_NAME,
                appVersionCode = BuildConfig.VERSION_CODE,
                douyinVersion = douyinVersion,
                douyinVersionCode = douyinVersionCode,
            )
            val body = JSONObject(payload).toString()
                .toRequestBody("application/json; charset=utf-8".toMediaType())
            val request = Request.Builder()
                .url("${BuildConfig.SYNC_API_URL}/api/failures")
                .addHeader("Authorization", "Bearer ${BuildConfig.SYNC_API_KEY}")
                .post(body)
                .build()
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    LogStore.i("parse", "解析失败已手动上报")
                    true
                } else {
                    LogStore.w("parse", "手动上报失败：HTTP ${response.code}")
                    false
                }
            }
        } catch (e: Exception) {
            LogStore.w("parse", "手动上报异常：${e.message?.take(80)}")
            false
        }
    }
}
