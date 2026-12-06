package com.knightlsy.douyin.data

import android.content.SharedPreferences
import com.zz.douyin.FilterPreferences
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
        val gapMinSec: Int = 20,
        val gapMaxSec: Int = 60,
        val maxFailures: Int = 2,
        val sendTimeoutSec: Int = 15,
        val template: String = SparkPreferences.DEFAULT_TEMPLATE,
        val forcedRenew: String = "",
        val forcedSkip: String = "",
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
        val prefs = XposedServiceBridge.prefs(PREF_NAME) ?: return null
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
            )
        } catch (_: Throwable) {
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
        val prefs: SharedPreferences = XposedServiceBridge.prefs(PREF_NAME) ?: return false
        return try {
            prefs.edit()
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
                .commit()
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 请求 hook 立刻跑一轮。
     *
     * 写的是一个带时效的标记（hook 侧 5 分钟内有效），不直接发广播 ——
     * 见 [SparkPreferences.KEY_FORCE_RUN_AT] 的注释，广播方案会把
     * 「能触发发私信」的能力暴露给所有应用。
     *
     * @return false 表示 LSPosed 未连接，请求没写进去
     */
    fun forceRun(): Boolean {
        val prefs = XposedServiceBridge.prefs(PREF_NAME) ?: return false
        return try {
            prefs.edit()
                .putLong(SparkPreferences.KEY_FORCE_RUN_AT, System.currentTimeMillis())
                .commit()
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 最近一次读取诊断（hook 侧写的 JSON）。
     *
     * hook 跑在抖音进程，它的日志进 logcat，本应用的日志页看不到 ——
     * 所以「为什么读不到会话」必须由它主动写到这里，UI 才能告诉用户卡在哪。
     */
    fun readDiag(): String {
        val prefs = XposedServiceBridge.prefs(PREF_NAME) ?: return ""
        return try {
            prefs.getString(SparkPreferences.KEY_DIAG, "") ?: ""
        } catch (_: Throwable) {
            ""
        }
    }

    /**
     * 请求 hook 只读一遍、不发消息。
     *
     * 和 [forceRun] 是两件事：那个会真的发私信，这个只看。分两个标记是为了
     * 避免「想刷新一下」变成「意外把消息发了」。
     */
    fun forceRefresh(): Boolean {
        val prefs = XposedServiceBridge.prefs(PREF_NAME) ?: return false
        return try {
            prefs.edit()
                .putLong(SparkPreferences.KEY_FORCE_REFRESH_AT, System.currentTimeMillis())
                .commit()
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 只续用户勾选的这些人。
     *
     * 写两个东西：一次性名单 + 立即执行标记。名单是一次性的（hook 取走即清空），
     * 不会影响以后的自动执行。
     *
     * @return false 表示 LSPosed 未连接
     */
    fun requestRenewSelected(ids: Collection<String>): Boolean {
        if (ids.isEmpty()) return false
        val prefs = XposedServiceBridge.prefs(PREF_NAME) ?: return false
        return try {
            prefs.edit()
                .putString(SparkPreferences.KEY_SELECTED_IDS, ids.joinToString(","))
                .putLong(SparkPreferences.KEY_FORCE_RUN_AT, System.currentTimeMillis())
                .commit()
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 模块侧的可视诊断（来自 content_filter 组，那一组已验证可用）。
     *
     * 返回两段：模块启动心跳 + 各子系统装载结果；以及续火花自己的读取诊断。
     * 这两段能回答「模块跑到没有」「哪个子系统失败」「续火花卡在哪」。
     */
    fun readHookDiag(): Pair<String, String> {
        val prefs = XposedServiceBridge.prefs(FilterPreferences.NAME)
            ?: return "" to ""
        return try {
            val boot = prefs.getString(FilterPreferences.KEY_HOOK_DIAG, "") ?: ""
            val spark = prefs.getString(FilterPreferences.KEY_HOOK_DIAG + "_spark", "") ?: ""
            boot to spark
        } catch (_: Throwable) {
            "" to ""
        }
    }

    /** 最近一次自动执行日期。由 hook 侧写，UI 只读来显示「今天已跑过」。 */
    fun lastRunDay(): String {
        val prefs = XposedServiceBridge.prefs(PREF_NAME) ?: return ""
        return try {
            prefs.getString(SparkPreferences.KEY_LAST_RUN_DAY, "") ?: ""
        } catch (_: Throwable) {
            ""
        }
    }
}
