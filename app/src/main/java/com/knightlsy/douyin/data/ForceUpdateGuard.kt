package com.knightlsy.douyin.data

import android.content.Context
import android.util.Log

/**
 * 强制更新的「逃生口」。
 *
 * 强制更新有一个绕不过去的结构性风险：一旦更新链路本身坏了
 * （服务端异常、所有镜像被劫持、DownloadManager 在这台机器上不工作），
 * 用户就被永久锁在更新界面里 —— 旧版进不去，新版装不上。
 *
 * 这里给一条受限的退路：连续失败 3 次后，放行 24 小时。
 * 放行期间照常提醒用户还有新版本，只是不再挡住整个应用。
 * 24 小时后重新开始强制。
 *
 * 2026-12-23 起（审查条目 17，用户拍板）：非重大版本给「稍后 / 跳过此版本」，
 * 重大版本（主版本号提升）仍强制。计数式放行保留，只在「真的装不上」时触发。
 */
object ForceUpdateGuard {

    private const val TAG = "ForceUpdateGuard"
    private const val PREFS = "force_update_guard"

    private const val KEY_FAILS = "consecutive_failures"
    private const val KEY_PASS_UNTIL = "pass_until"
    private const val KEY_PASS_VERSION = "pass_version"
    private const val KEY_DEFER_UNTIL = "defer_until"
    private const val KEY_DEFER_VERSION = "defer_version"
    private const val KEY_SKIPPED_VERSION = "skipped_version"

    /** 「稍后」延后的时长。 */
    const val DEFER_DURATION_MS = 24L * 60 * 60 * 1000

    /** 连续失败多少次后放行。 */
    private const val FAIL_THRESHOLD = 3

    /** 放行时长。 */
    private const val PASS_DURATION_MS = 24L * 60 * 60 * 1000

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * 记录一次失败。达到阈值时开启放行窗口。
     * @return 是否刚刚触发了放行（调用方可以据此提示用户）
     */
    fun recordFailure(context: Context, version: String): Boolean {
        val p = prefs(context)
        val fails = p.getInt(KEY_FAILS, 0) + 1
        p.edit().putInt(KEY_FAILS, fails).apply()
        Log.w(TAG, "update failure #$fails (version=$version)")

        if (reachesThreshold(fails)) {
            val until = System.currentTimeMillis() + PASS_DURATION_MS
            p.edit()
                .putLong(KEY_PASS_UNTIL, until)
                .putString(KEY_PASS_VERSION, version)
                .apply()
            Log.w(TAG, "entering 24h pass window until $until")
            return true
        }
        return false
    }

    /**
     * 确认已升级后清零，下次强制更新重新从 0 开始计数。
     *
     * 注意时机：拉起系统安装器 ≠ 装成功（用户可能在安装器里取消）。
     * 以前安装前就 recordSuccess，取消后失败计数和放行窗口已被清，
     * 下次冷启动重新被锁。现在只在 [reconcileInstalledVersion] 确认
     * 当前版本已经追上目标版本时才清。
     */
    fun recordSuccess(context: Context) {
        prefs(context).edit()
            .remove(KEY_FAILS)
            .remove(KEY_PASS_UNTIL)
            .remove(KEY_PASS_VERSION)
            .remove(KEY_DEFER_UNTIL)
            .remove(KEY_DEFER_VERSION)
            .remove(KEY_SKIPPED_VERSION)
            .apply()
    }

    /**
     * 启动时对账：当前版本已追上/超过之前记的目标版本（放行/延后/跳过的那个），
     * 说明真的装上了，清掉全部计数与延后记录。
     */
    fun reconcileInstalledVersion(context: Context, currentVersion: String) {
        val p = prefs(context)
        val targets = listOf(
            p.getString(KEY_PASS_VERSION, "") ?: "",
            p.getString(KEY_DEFER_VERSION, "") ?: "",
            p.getString(KEY_SKIPPED_VERSION, "") ?: "",
        ).filter { it.isNotBlank() }
        if (targets.isEmpty()) return
        if (targets.all { ReleaseNotes.compareVersions(currentVersion, it) >= 0 }) {
            recordSuccess(context)
            Log.i(TAG, "confirmed upgraded to $currentVersion, update guard cleared")
        }
    }

    /** 重大版本 = 主版本号提升（如 1.x → 2.0）。重大版本不给稍后/跳过。 */
    fun isMajorUpdate(currentVersion: String, targetVersion: String): Boolean {
        fun major(v: String): Int =
            v.trim().removePrefix("v").substringBefore(".").toIntOrNull() ?: 0
        return major(targetVersion) > major(currentVersion)
    }

    /** 「稍后」：这个版本 24 小时内不再弹（到期后冷启动检查会再提醒）。 */
    fun defer(context: Context, version: String) {
        prefs(context).edit()
            .putLong(KEY_DEFER_UNTIL, System.currentTimeMillis() + DEFER_DURATION_MS)
            .putString(KEY_DEFER_VERSION, version)
            .apply()
    }

    /** 「跳过此版本」：这个版本不再弹；有更新的版本时照常提醒。 */
    fun skipVersion(context: Context, version: String) {
        prefs(context).edit().putString(KEY_SKIPPED_VERSION, version).apply()
    }

    /** 这个版本是否处于延后窗口内或已被跳过。 */
    fun isDeferred(context: Context, version: String): Boolean {
        val p = prefs(context)
        if ((p.getString(KEY_SKIPPED_VERSION, "") ?: "") == version) return true
        val deferVersion = p.getString(KEY_DEFER_VERSION, "") ?: ""
        if (deferVersion != version) return false
        return System.currentTimeMillis() < p.getLong(KEY_DEFER_UNTIL, 0L)
    }

    /** 放行判定纯函数（单测覆盖）：窗口未开/版本变了/已过期都不放行。 */
    internal fun shouldPass(until: Long, passVersion: String, version: String, now: Long): Boolean {
        if (until <= 0L) return false
        // 版本变了就作废：新版本可能已经修好了更新链路
        if (passVersion.isNotEmpty() && passVersion != version) return false
        return now < until
    }

    /** 连续失败是否达到放行阈值（纯函数，单测覆盖）。 */
    internal fun reachesThreshold(fails: Int): Boolean = fails >= FAIL_THRESHOLD

    /** 当前是否处于放行窗口内。 */
    fun isPassed(context: Context, version: String): Boolean {
        val p = prefs(context)
        val until = p.getLong(KEY_PASS_UNTIL, 0L)
        val passVersion = p.getString(KEY_PASS_VERSION, "") ?: ""
        val now = System.currentTimeMillis()
        if (shouldPass(until, passVersion, version, now)) return true
        if (until > 0L && now >= until) {
            // 窗口过期，顺手清掉计数，重新开始强制
            p.edit().remove(KEY_PASS_UNTIL).remove(KEY_FAILS).apply()
        }
        return false
    }

    /** 放行窗口还剩多少分钟。 */
    fun remainingMinutes(context: Context): Long {
        val until = prefs(context).getLong(KEY_PASS_UNTIL, 0L)
        if (until <= 0L) return 0L
        val left = until - System.currentTimeMillis()
        return if (left <= 0L) 0L else left / 60000L
    }
}
