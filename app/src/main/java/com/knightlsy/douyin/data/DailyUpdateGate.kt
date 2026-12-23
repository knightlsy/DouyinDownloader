package com.knightlsy.douyin.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 更新检查的时机控制 + 结果传递。
 *
 * 2026-12-22 起：每次启动自动查（MainViewModel.init），解析时不再查；
 * 手动检查（AboutScreen）点应用内下载也经这里递结果。
 *
 * - 检查失败 / 拿不到更新信息 → 不打扰用户
 * - 已是最新 → 不打扰用户
 * - 有新版本 → 弹强制更新（由 ForceUpdateFlow 负责，这里只把结果递过去）
 *
 * 两边的连接点就是这个 object：MainViewModel 启动查完把结果 publish 出来，
 * ForceUpdateFlow 订阅 pending 决定要不要弹。用单例而不是给 ViewModel 加字段，
 * 是因为 ForceUpdateFlow 挂在 Activity 的 Compose 树里、拿不到 ViewModel 的状态流。
 */
object DailyUpdateGate {

    private const val PREFS = "daily_update"
    private const val KEY_LAST_DAY = "last_check_day"
    private const val KEY_CACHED = "cached_result"

    /** 同一天内即使并发触发也只查一次（比如用户连点解析）。 */
    @Volatile
    private var checking = false

    private val _pending = MutableStateFlow<UpdateResult?>(null)

    /** 待弹的更新结果。非 null 表示有新版本要挡。 */
    val pending: StateFlow<UpdateResult?> = _pending.asStateFlow()

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 用日期字符串而不是时间戳：跨零点就算新的一天，语义更直白。 */
    private fun today(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    /** 今天还没查过就该查。 */
    fun shouldCheckToday(context: Context): Boolean =
        prefs(context).getString(KEY_LAST_DAY, "") != today()

    /**
     * 抢占本次检查。
     *
     * 解析可以在多个地方触发（粘贴自动、手动点、分享进来），短时间内重复调用
     * 会并发发好几个请求。这里用内存标志挡一下，跨进程不必要 —— 只有 App 自己
     * 一个进程会解析。
     */
    fun tryAcquire(): Boolean {
        if (checking) return false
        checking = true
        return true
    }

    fun release() {
        checking = false
    }

    /** 记「今天查过了」。无论查到什么、查没查成功，都算查过，避免一天内反复请求。 */
    fun markChecked(context: Context) {
        prefs(context).edit().putString(KEY_LAST_DAY, today()).apply()
    }

    /**
     * 缓存最近一次检查结果（JSON）。每日闸门生效时，同日冷启动直接用缓存：
     * 已是最新/已延后就不打扰；已知有未延后的新版本则照常弹窗——
     * 闸门省的是三线竞速的流量，不能把强制更新一起省掉。
     */
    fun cacheResult(context: Context, result: UpdateResult) {
        val json = org.json.JSONObject()
            .put("hasUpdate", result.hasUpdate)
            .put("version", result.version)
            .put("downloadUrl", result.downloadUrl)
            .put("releaseNotes", result.releaseNotes)
            .put("notesVersionCount", result.notesVersionCount)
            .put("sha256", result.sha256)
            .put("size", result.size)
            .put("packagedAt", result.packagedAt)
        prefs(context).edit().putString(KEY_CACHED, json.toString()).apply()
    }

    fun cachedResult(context: Context): UpdateResult? {
        val raw = prefs(context).getString(KEY_CACHED, null) ?: return null
        return runCatching {
            val json = org.json.JSONObject(raw)
            UpdateResult(
                hasUpdate = json.optBoolean("hasUpdate"),
                version = json.optString("version"),
                downloadUrl = json.optString("downloadUrl"),
                releaseNotes = json.optString("releaseNotes"),
                notesVersionCount = json.optInt("notesVersionCount", 1),
                sha256 = json.optString("sha256"),
                size = json.optLong("size"),
                packagedAt = json.optString("packagedAt"),
                sourceLine = "今日已检查",
            )
        }.getOrNull()
    }

    /** 有新版本：推给 ForceUpdateFlow 弹窗。 */
    fun publish(result: UpdateResult) {
        _pending.value = result
    }

    /** 弹窗已经消费掉这个结果，清空避免重组时重复弹。 */
    fun consume() {
        _pending.value = null
    }

    /** 供 AboutScreen 手动检查更新时复用，避免和每日检查抢状态。 */
    fun clearPending() {
        _pending.value = null
        checking = false
    }
}
