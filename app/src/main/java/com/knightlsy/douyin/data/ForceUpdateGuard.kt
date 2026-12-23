package com.knightlsy.douyin.data

import android.content.Context
import android.util.Log

/**
 * 强制更新的旧「逃生口」已删除（Liu 已定：有更新不可跳过）。
 *
 * 原来的连续失败放行 / 稍后延后 / 跳过此版本判定在生产代码里已零调用
 * （grep 确认：只剩 MainViewModel 启动时调 [reconcileInstalledVersion]），
 * 相关方法已全部移除，不再有任何放行窗口。下载/安装反复失败时的退路
 * 在更新页本身：重新检查、换线路、浏览器兜底（见 ForceUpdateFlow），
 * 不是跳过更新。
 *
 * 本文件只保留两样东西：
 * 1. [reconcileInstalledVersion]：清理旧版本写下的放行/延后/跳过记录，
 *    免得历史数据残留（MainViewModel 启动时调用，签名不变）。
 * 2. [shouldPass] / [reachesThreshold] 两个纯函数桩：生产代码已无调用，
 *    仅因 PureFunctionsTest 仍引用而保留，删测试时一并删除本文件。
 *    （snapshot 推送不能删文件，故留无害桩而不是整文件删除。）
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

    /** 旧放行阈值，仅供下方纯函数桩与单测使用，生产路径不再读它。 */
    private const val FAIL_THRESHOLD = 3

    /**
     * 启动时清理旧逃生口记录。放行/延后/跳过已全部失效，
     * 无条件清掉，[currentVersion] 仅为兼容既有调用签名保留。
     */
    fun reconcileInstalledVersion(context: Context, currentVersion: String) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (p.all.isEmpty()) return
        p.edit()
            .remove(KEY_FAILS)
            .remove(KEY_PASS_UNTIL)
            .remove(KEY_PASS_VERSION)
            .remove(KEY_DEFER_UNTIL)
            .remove(KEY_DEFER_VERSION)
            .remove(KEY_SKIPPED_VERSION)
            .apply()
        Log.i(TAG, "legacy update-escape records cleared (current=$currentVersion)")
    }

    /** 旧放行判定纯函数桩（单测引用保留，生产零调用）。 */
    internal fun shouldPass(until: Long, passVersion: String, version: String, now: Long): Boolean {
        if (until <= 0L) return false
        if (passVersion.isNotEmpty() && passVersion != version) return false
        return now < until
    }

    /** 旧失败阈值纯函数桩（单测引用保留，生产零调用）。 */
    internal fun reachesThreshold(fails: Int): Boolean = fails >= FAIL_THRESHOLD
}
