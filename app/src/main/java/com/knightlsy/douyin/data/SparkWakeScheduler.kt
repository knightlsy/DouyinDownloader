package com.knightlsy.douyin.data

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.Calendar

/**
 * 定时唤醒（独立开关，默认关）：到点写 forceRun 请求并拉起抖音，
 * hook 在抖音进程读到请求后按规则续。可靠性受厂商后台限制，未真机验。
 * 本地偏好镜像开关与时间，开机后靠 BootReceiver 重排（远程偏好开机未必可用）。
 */
object SparkWakeScheduler {
    private const val PREFS = "spark_wake"
    private const val KEY_ON = "on"
    private const val KEY_MINUTE = "minute"
    const val ACTION = "com.knightlsy.douyin.SparkWake"

    fun apply(context: Context, enabled: Boolean, minuteOfDay: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ON, enabled).putInt(KEY_MINUTE, minuteOfDay).apply()
        if (enabled) schedule(context, minuteOfDay) else cancel(context)
    }

    fun rescheduleIfEnabled(context: Context) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (p.getBoolean(KEY_ON, false)) schedule(context, p.getInt(KEY_MINUTE, 540))
    }

    private fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, SparkWakeReceiver::class.java).setAction(ACTION)
        return PendingIntent.getBroadcast(
            context, 7301, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun schedule(context: Context, minuteOfDay: Int) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, minuteOfDay / 60)
            set(Calendar.MINUTE, minuteOfDay % 60)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
        }
        val pi = pendingIntent(context)
        val exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
        runCatching {
            if (exact) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.timeInMillis, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.timeInMillis, pi)
            }
        }.onFailure { LogStore.w("spark", "定时唤醒排程失败: ${it.message}") }
        LogStore.i("spark", "定时唤醒已排程 ${minuteOfDay / 60}:${"%02d".format(minuteOfDay % 60)} exact=$exact")
    }

    private fun cancel(context: Context) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        runCatching { am.cancel(pendingIntent(context)) }
        LogStore.i("spark", "定时唤醒已取消")
    }
}

class SparkWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            SparkWakeScheduler.rescheduleIfEnabled(context)
            return
        }
        LogStore.i("spark", "定时唤醒到点，写续火花请求并拉起抖音")
        SparkConfigStore.forceRun()
        runCatching {
            context.packageManager.getLaunchIntentForPackage("com.ss.android.ugc.aweme")
                ?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
        // 排明天同一时刻
        SparkWakeScheduler.rescheduleIfEnabled(context)
    }
}
