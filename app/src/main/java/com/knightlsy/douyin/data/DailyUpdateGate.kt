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
 * 原来是在 App 启动那一刻就查（ForceUpdateFlow 里的 LaunchedEffect(Unit)），
 * 每次冷启动都发一个请求。用户希望改成**每天第一次解析时**才查：
 *
 * - 检查失败 / 拿不到更新信息 → 直接继续解析，不拦人
 * - 已是最新 → 直接继续解析
 * - 有新版本 → 弹强制更新（由 ForceUpdateFlow 负责，这里只把结果递过去）
 *
 * 两边的连接点就是这个 object：MainViewModel 在解析前查完把结果 publish 出来，
 * ForceUpdateFlow 订阅 pending 决定要不要弹。用单例而不是给 ViewModel 加字段，
 * 是因为 ForceUpdateFlow 挂在 Activity 的 Compose 树里、拿不到 ViewModel 的状态流。
 */
object DailyUpdateGate {

    private const val PREFS = "daily_update"
    private const val KEY_LAST_DAY = "last_check_day"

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
