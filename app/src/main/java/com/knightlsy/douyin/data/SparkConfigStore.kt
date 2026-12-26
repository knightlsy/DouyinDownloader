package com.knightlsy.douyin.data

import android.content.SharedPreferences
import com.zz.douyin.SparkPreferences
import com.zz.douyin.XposedServiceBridge

/**
 * 续火花配置的读写（App 侧）。
 *
 * ## 必须走远程偏好
 *
 * 这里**不能**用 `context.getSharedPreferences(NAME, MODE_PRIVATE)`。
 * 那样写进的是本 APK 私有目录下的 XML，和 LSPosed 守护进程替模块维护的那份
 * 是两个存储 —— 表现就是设置页开关能拨、值也存下了，但抖音进程里的 hook
 * 永远读不到，功能完全不受控，**且没有任何报错**。
 *
 * 这个坑项目早期踩过（见 [com.zz.douyin.XposedServiceBridge] 的类注释），
 * 这里不再重犯。
 *
 * ## 未连接时怎么办
 *
 * LSPosed 没启用模块、或者管理器没起来时 `prefs("spark")` 返回 null。
 * 此时 [load] 返回 null，UI 必须**禁用**所有开关并显示原因，
 * 绝不能静默写本地 —— 那等于制造一份永远不会被读到的数据，
 * 用户会以为设置生效了。
 */
object SparkConfigStore {

    const val PREF_NAME: String = SparkPreferences.NAME

    /**
     * 配置快照。字段含义与 hook 侧 [SparkPreferences.Config] 一一对应，
     * 顺序也保持一样，方便两边对照着改。
     */
    data class Config(
        val enabled: Boolean = false,
        val autoRun: Boolean = false,
        val renewState2: Boolean = true,
        val renewState3: Boolean = true,
        val minDays: Int = 0,
        val state3MinDays: Int = 0,
        val skipGroups: Boolean = true,
        val windowStartMin: Int = 0,
        val windowEndMin: Int = 0,
        // 间隔默认值 20–60 必须与 hook 侧 SparkPreferences.Config 一致，
        // 两边不一致时用户没打开过设置页就会连发无间隔
        val gapMinSec: Int = 20,
        val gapMaxSec: Int = 60,
        val maxFailures: Int = 2,
        val sendTimeoutSec: Int = 15,
        val template: String = SparkPreferences.DEFAULT_TEMPLATE,
        val forcedRenew: String = "",
        val forcedSkip: String = "",
        val boardEnabled: Boolean = false,
        val wakeCheckEnabled: Boolean = false,
        val perSessionEnabled: Boolean = false,
        val sessionTemplates: String = "",
        val rulesEnabled: Boolean = false,
        val retryEnabled: Boolean = false,
        val retryRounds: Int = 1,
        val retryGapMin: Int = 10,
        val runLogEnabled: Boolean = false,
        val timedWakeEnabled: Boolean = false,
        val wakeMinute: Int = 540,
    ) {
        /** start == end 表示不限时段。 */
        val windowEnabled: Boolean get() = windowStartMin != windowEndMin
    }

    /** LSPosed 服务是否可用。不可用时 UI 禁用全部开关。 */
    fun isAvailable(): Boolean = XposedServiceBridge.isConnected() &&
            XposedServiceBridge.prefs(PREF_NAME) != null

    /**
     * 读配置。
     *
     * @return null 表示 LSPosed 未连接，UI 应禁用而不是显示默认值
     */
    fun load(): Config? {
        val prefs = XposedServiceBridge.prefs(PREF_NAME)
        if (prefs == null) {
            // 「设置页一片空白」和「设置存不进去」是同一个原因，这里必须留痕
            LogStore.w("spark", "读取续火花配置失败：LSPosed 服务未连接或远程偏好拿不到")
            return null
        }
        return try {
            Config(
                enabled = prefs.getBoolean(SparkPreferences.KEY_ENABLED, false),
                autoRun = prefs.getBoolean(SparkPreferences.KEY_AUTO_RUN, false),
                renewState2 = prefs.getBoolean(SparkPreferences.KEY_RENEW_STATE2, true),
                renewState3 = prefs.getBoolean(SparkPreferences.KEY_RENEW_STATE3, true),
                minDays = prefs.getInt(SparkPreferences.KEY_MIN_DAYS, 0),
                state3MinDays = prefs.getInt(SparkPreferences.KEY_STATE3_MIN_DAYS, 0),
                skipGroups = prefs.getBoolean(SparkPreferences.KEY_SKIP_GROUPS, true),
                windowStartMin = prefs.getInt(SparkPreferences.KEY_WINDOW_START_MIN, 0),
                windowEndMin = prefs.getInt(SparkPreferences.KEY_WINDOW_END_MIN, 0),
                gapMinSec = prefs.getInt(SparkPreferences.KEY_GAP_MIN_SEC, 20),
                gapMaxSec = prefs.getInt(SparkPreferences.KEY_GAP_MAX_SEC, 60),
                maxFailures = prefs.getInt(SparkPreferences.KEY_MAX_FAILURES, 2),
                sendTimeoutSec = prefs.getInt(SparkPreferences.KEY_SEND_TIMEOUT_SEC, 15),
                template = prefs.getString(
                    SparkPreferences.KEY_TEMPLATE,
                    SparkPreferences.DEFAULT_TEMPLATE,
                ) ?: SparkPreferences.DEFAULT_TEMPLATE,
                forcedRenew = prefs.getString(SparkPreferences.KEY_FORCED_RENEW, "") ?: "",
                forcedSkip = prefs.getString(SparkPreferences.KEY_FORCED_SKIP, "") ?: "",
                boardEnabled = prefs.getBoolean(SparkPreferences.KEY_BOARD_ENABLED, false),
                wakeCheckEnabled = prefs.getBoolean(SparkPreferences.KEY_WAKE_CHECK_ENABLED, false),
                perSessionEnabled = prefs.getBoolean(SparkPreferences.KEY_PER_SESSION_ENABLED, false),
                sessionTemplates = prefs.getString(SparkPreferences.KEY_SESSION_TEMPLATES, "") ?: "",
                rulesEnabled = prefs.getBoolean(SparkPreferences.KEY_RULES_ENABLED, false),
                retryEnabled = prefs.getBoolean(SparkPreferences.KEY_RETRY_ENABLED, false),
                retryRounds = prefs.getInt(SparkPreferences.KEY_RETRY_ROUNDS, 1),
                retryGapMin = prefs.getInt(SparkPreferences.KEY_RETRY_GAP_MIN, 10),
                runLogEnabled = prefs.getBoolean(SparkPreferences.KEY_RUN_LOG_ENABLED, false),
                timedWakeEnabled = prefs.getBoolean(SparkPreferences.KEY_TIMED_WAKE_ENABLED, false),
                wakeMinute = prefs.getInt(SparkPreferences.KEY_WAKE_MINUTE, 540),
            )
        } catch (e: Throwable) {
            LogStore.e("spark", "读取续火花配置抛异常: ${e.message}")
            null
        }
    }

    /**
     * 写配置。
     *
     * @return false 表示 LSPosed 未连接，什么都没写。调用方要提示用户，
     *         不能当成保存成功
     */
    fun save(config: Config): Boolean {
        val prefs: SharedPreferences = XposedServiceBridge.prefs(PREF_NAME)
        if (prefs == null) {
            LogStore.w("spark", "保存续火花设置失败：LSPosed 未连接，一个字都没写进去")
            return false
        }
        return try {
            val ok = prefs.edit()
                .putBoolean(SparkPreferences.KEY_ENABLED, config.enabled)
                .putBoolean(SparkPreferences.KEY_AUTO_RUN, config.autoRun)
                .putBoolean(SparkPreferences.KEY_RENEW_STATE2, config.renewState2)
                .putBoolean(SparkPreferences.KEY_RENEW_STATE3, config.renewState3)
                .putInt(SparkPreferences.KEY_MIN_DAYS, config.minDays)
                .putInt(SparkPreferences.KEY_STATE3_MIN_DAYS, config.state3MinDays)
                .putBoolean(SparkPreferences.KEY_SKIP_GROUPS, config.skipGroups)
                .putInt(SparkPreferences.KEY_WINDOW_START_MIN, config.windowStartMin)
                .putInt(SparkPreferences.KEY_WINDOW_END_MIN, config.windowEndMin)
                .putInt(SparkPreferences.KEY_GAP_MIN_SEC, config.gapMinSec)
                .putInt(SparkPreferences.KEY_GAP_MAX_SEC, config.gapMaxSec)
                .putInt(SparkPreferences.KEY_MAX_FAILURES, config.maxFailures)
                .putInt(SparkPreferences.KEY_SEND_TIMEOUT_SEC, config.sendTimeoutSec)
                .putString(SparkPreferences.KEY_TEMPLATE, config.template)
                .putString(SparkPreferences.KEY_FORCED_RENEW, config.forcedRenew)
                .putString(SparkPreferences.KEY_FORCED_SKIP, config.forcedSkip)
                .putBoolean(SparkPreferences.KEY_BOARD_ENABLED, config.boardEnabled)
                .putBoolean(SparkPreferences.KEY_WAKE_CHECK_ENABLED, config.wakeCheckEnabled)
                .putBoolean(SparkPreferences.KEY_PER_SESSION_ENABLED, config.perSessionEnabled)
                .putString(SparkPreferences.KEY_SESSION_TEMPLATES, config.sessionTemplates)
                .putBoolean(SparkPreferences.KEY_RULES_ENABLED, config.rulesEnabled)
                .putBoolean(SparkPreferences.KEY_RETRY_ENABLED, config.retryEnabled)
                .putInt(SparkPreferences.KEY_RETRY_ROUNDS, config.retryRounds)
                .putInt(SparkPreferences.KEY_RETRY_GAP_MIN, config.retryGapMin)
                .putBoolean(SparkPreferences.KEY_RUN_LOG_ENABLED, config.runLogEnabled)
                .putBoolean(SparkPreferences.KEY_TIMED_WAKE_ENABLED, config.timedWakeEnabled)
                .putInt(SparkPreferences.KEY_WAKE_MINUTE, config.wakeMinute)
                .commit()
            // 这里是「用户拨了开关但功能没反应」最常见的静默失败点：
            // commit() 返回 false 时界面上一点异常都看不出来。
            if (ok) {
                LogStore.i(
                    "spark",
                    "设置已保存：总开关=${config.enabled} 自动续=${config.autoRun} " +
                        "必续=${config.forcedRenew.ifEmpty { "无" }} 不续=${config.forcedSkip.ifEmpty { "无" }}",
                )
            } else {
                LogStore.e("spark", "设置写入远程偏好失败（commit 返回 false），hook 侧读到的还是旧值")
            }
            ok
        } catch (e: Throwable) {
            LogStore.e("spark", "保存续火花设置抛异常: ${e.message}")
            false
        }
    }

    /**
     * 请求 hook 立刻跑一轮（按规则，不是手选名单）。
     *
     * 写的是一个带时效的标记（hook 侧 5 分钟内有效），不直接发广播 ——
     * 见 [SparkPreferences.KEY_FORCE_RUN_AT] 的注释，广播方案会把
     * 「能触发发私信」的能力暴露给所有应用。
     *
     * 同时**清掉上一次的手选名单**：hook 侧远程偏好只读，它消费不掉名单，
     * 名单会一直留在里面。不清的话用户这次点「按规则续全部」，
     * hook 看到「有名单 + 有新请求」会按上一次勾的人发 —— 用户会以为功能乱发。
     *
     * @return false 表示 LSPosed 未连接，请求没写进去
     */
    fun forceRun(): Boolean {
        val prefs = XposedServiceBridge.prefs(PREF_NAME)
        if (prefs == null) {
            LogStore.w("spark", "「按规则续全部」没写进去：LSPosed 未连接")
            return false
        }
        return try {
            val ok = prefs.edit()
                .remove(SparkPreferences.KEY_SELECTED_IDS)
                .putLong(SparkPreferences.KEY_FORCE_RUN_AT, System.currentTimeMillis())
                .commit()
            if (ok) {
                LogStore.i("spark", "已写入「按规则续全部」请求，等待抖音被拉起后执行")
            } else {
                LogStore.e("spark", "「按规则续全部」写入远程偏好失败（commit 返回 false）")
            }
            ok
        } catch (e: Throwable) {
            LogStore.e("spark", "「按规则续全部」抛异常: ${e.message}")
            false
        }
    }

    /**
     * 请求 hook 只读一遍、不发消息。
     *
     * 和 [forceRun] 是两件事：那个会真的发私信，这个只看。分两个标记是为了
     * 避免「想刷新一下」变成「意外把消息发了」。
     */
    fun forceRefresh(): Boolean {
        val prefs = XposedServiceBridge.prefs(PREF_NAME)
        if (prefs == null) {
            LogStore.w("spark", "「刷新状态」没写进去：LSPosed 未连接")
            return false
        }
        return try {
            val ok = prefs.edit()
                .putLong(SparkPreferences.KEY_FORCE_REFRESH_AT, System.currentTimeMillis())
                .commit()
            if (ok) {
                LogStore.i("spark", "已写入「刷新状态」请求（只读不发消息）")
            } else {
                LogStore.e("spark", "「刷新状态」写入远程偏好失败（commit 返回 false）")
            }
            ok
        } catch (e: Throwable) {
            LogStore.e("spark", "「刷新状态」抛异常: ${e.message}")
            false
        }
    }

    /**
     * 只续用户勾选的这些人。
     *
     * 写两个东西：手选名单 + 立即执行标记（同一个时间戳，hook 靠它去重 ——
     * hook 侧远程偏好只读，名单它清不掉，只能按请求时间戳认一次）。
     *
     * 总开关关时 hook 不执行手选（一切不发），UI 侧按钮也随之禁用；
     * 群聊不续/不续名单对手选不生效，UI 文案与 hook 日志如实标注。
     *
     * @return false 表示 LSPosed 未连接
     */
    fun requestRenewSelected(ids: Collection<String>): Boolean {
        if (ids.isEmpty()) {
            LogStore.w("spark", "「续选中的」没有选中任何人，忽略")
            return false
        }
        val prefs = XposedServiceBridge.prefs(PREF_NAME)
        if (prefs == null) {
            LogStore.w("spark", "「续选中的 ${ids.size} 个」没写进去：LSPosed 未连接")
            return false
        }
        return try {
            val ok = prefs.edit()
                .putString(SparkPreferences.KEY_SELECTED_IDS, ids.joinToString(","))
                .putLong(SparkPreferences.KEY_FORCE_RUN_AT, System.currentTimeMillis())
                .commit()
            if (ok) {
                LogStore.i("spark", "已写入「续选中的 ${ids.size} 个」请求，等待抖音被拉起后执行")
            } else {
                LogStore.e("spark", "「续选中的」写入远程偏好失败（commit 返回 false）")
            }
            ok
        } catch (e: Throwable) {
            LogStore.e("spark", "「续选中的」抛异常: ${e.message}")
            false
        }
    }
}
