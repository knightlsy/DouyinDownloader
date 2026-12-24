package com.knightlsy.douyin.data

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.knightlsy.douyin.BuildConfig
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * 下载/解析记录的云端上报（后台统计通道，无任何用户可见入口）。
 *
 * 只保留写入：记录的查询、删除、统计都在服务端管理面做，
 * 客户端此前那套 getRecords/deleteRecord/clearDeviceRecords/getStats
 * 从未被调用，已删除，避免误以为 App 里有管理功能。
 */
class CloudSyncRepository(private val context: Context) {
    companion object {
        /** 接口地址与密钥来自 BuildConfig（构建期注入，见 app/build.gradle.kts）。 */
        private val API_URL = BuildConfig.SYNC_API_URL

        /**
         * 构建时未配置密钥（缺 CI secret / local.properties）则返回空串。
         * 此时云端同步整个跳过，不影响本地解析与下载功能。
         */
        private fun getApiKey(): String = BuildConfig.SYNC_API_KEY

        /** 未配置密钥时不发任何请求 */
        private fun isConfigured(): Boolean = getApiKey().isNotBlank()
    }

    private val tag = "CloudSync"
    private val gson = Gson()

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    fun getDeviceId(): String {
        return Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown"
    }

    /** 用户可读的机型名（如 "Xiaomi 14"），不再是机型代码 */
    fun getDeviceModel(): String = DeviceNaming.displayName()

    /** 原始机型代码（如 "23127PN0CC"），用于精确排查同一机型的不同版本 */
    fun getDeviceModelCode(): String = DeviceNaming.modelCode()

    /** 客户端版本名，如 "1.6.3" */
    fun getAppVersion(): String = BuildConfig.VERSION_NAME

    /** 客户端版本号（versionCode） */
    fun getAppVersionCode(): Int = BuildConfig.VERSION_CODE

    /** 系统版本，如 "14" */
    fun getAndroidVersion(): String = Build.VERSION.RELEASE ?: ""

    /** 已装抖音版本（读不到 versionName 为空、code 为 0）。 */
    fun getDouyinVersion(): Pair<String, Long> {
        val info = com.zz.douyin.HostVersionProfile.readHostVersion(context)
        return (info.versionName ?: "") to info.versionCode.coerceAtLeast(0L)
    }

    suspend fun saveRecord(record: ParseRecord): Boolean = withContext(Dispatchers.IO) {
        if (!isConfigured()) return@withContext false
        try {
            val body = gson.toJson(record).toRequestBody(jsonType)
            val request = Request.Builder()
                .url("$API_URL/api/records")
                .addHeader("Authorization", "Bearer ${getApiKey()}")
                .post(body)
                .build()

            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    Log.d(tag, "Record saved: ${record.originalUrl}")
                    true
                } else {
                    Log.w(tag, "Save failed: ${response.code}")
                    false
                }
            }
        } catch (e: Exception) {
            Log.e(tag, "Save error", e)
            false
        }
    }
}

data class ParseRecord(
    @SerializedName("device_id") val deviceId: String,
    @SerializedName("device_model") val deviceModel: String = "",
    @SerializedName("original_url") val originalUrl: String,
    @SerializedName("content_id") val contentId: String = "",
    @SerializedName("content_type") val contentType: String = "VIDEO",
    @SerializedName("title") val title: String = "",
    @SerializedName("author") val author: String = "",
    @SerializedName("cover_url") val coverUrl: String = "",
    /** 客户端版本，便于按版本排查问题（老版本不上报时为空） */
    @SerializedName("app_version") val appVersion: String = "",
    @SerializedName("app_version_code") val appVersionCode: Int = 0,
    /** 系统版本，便于定位兼容性问题 */
    @SerializedName("android_version") val androidVersion: String = "",
    /** 原始机型代码（device_model 为可读机型名，这里保留代码便于排查） */
    @SerializedName("device_model_code") val deviceModelCode: String = "",
    /** 结果：success/failed/cancelled。失败也计一条，后台算成功率（审查条目 39）。 */
    @SerializedName("result") val result: String = "success",
    /**
     * 来源大类：xposed（模块内下载）/ share（App 分享解析）/ unknown。
     * 与服务端白名单一致，白名单外的值服务端直接 400，禁止拼自由字符串。
     */
    @SerializedName("source") val source: String = "unknown",
    /**
     * 下载入口：feed_longpress / comment_longpress / share_panel /
     * app_parse / unknown。同上，只能用白名单值。
     */
    @SerializedName("entry") val entry: String = "unknown",
    /** 作者 sec_uid，后台拼作者主页链接用；采不到（模块路径等）为空串。 */
    @SerializedName("author_sec_uid") val authorSecUid: String = "",
    /**
     * 抖音版本名/code（新版预警：某抖音版本起入口失效/成功率掉，
     * 靠这个字段定位）。模块记录在发生时钉住，App 解析记录现读已装
     * 抖音；读不到为空串/0，老服务端忽略未知字段。
     */
    @SerializedName("douyin_version") val douyinVersion: String = "",
    @SerializedName("douyin_version_code") val douyinVersionCode: Long = 0
)
