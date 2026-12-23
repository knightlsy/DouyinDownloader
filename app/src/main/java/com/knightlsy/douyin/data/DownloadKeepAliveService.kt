package com.knightlsy.douyin.data

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.knightlsy.douyin.MainActivity
import com.knightlsy.douyin.R

/**
 * 下载期间让进程保持存活的前台服务。
 *
 * 解决的问题：下载任务原来全部跑在 viewModelScope 里，没有前台服务。
 * 用户切到别的 App 后系统回收进程（或被手动划掉）时，onCleared 会把所有
 * 下载 job 取消 —— 而下载期间通知栏一直挂着「下载中 x%」，给人的预期恰恰是
 * 「可以后台」。结果切走几分钟回来，任务列表、统计、输入框全空，
 * 没有任何「刚才有下载中断了」的痕迹，用户只会认为 App 坏了。
 *
 * 分工：
 *  · 本服务只负责「保活」—— 让进程在被回收时优先级足够高，不被随手杀掉。
 *  · 进度通知仍由 DownloadNotificationHelper 维护（同一个 CHANNEL_ID），
 *    本服务启动时先占一条「正在下载」的通知作为前台凭据，之后由 helper
 *    按任务 id 各自 notify，两者互不干扰。
 *
 * 为什么用 dataSync 类型：下载属于数据传输。Android 14 起前台服务必须声明
 * 类型，且类型要与实际行为一致，否则 startForeground 会抛异常。
 */
class DownloadKeepAliveService : Service() {

    companion object {
        /**
         * 前台通知 id。刻意用一个大而独立的常量：
         * 任务通知用的是 taskId.hashCode()，两者不该撞。
         */
        private const val FOREGROUND_NOTIFICATION_ID = 0x4B0  // 1200

        /**
         * 启动保活。已经在跑时重复调用是安全的（startService 幂等）。
         *
         * 用 startForegroundService 而不是 startService：API 26+ 后台启动
         * 普通服务会抛 IllegalStateException。
         */
        fun start(context: Context) {
            runCatching {
                val intent = Intent(context, DownloadKeepAliveService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure {
                // 启动失败不是致命问题：最坏退化成「和以前一样没有保活」，
                // 不能因为保活失败把下载本身拦下来。但必须进日志（审查 42：
                // 旧版 runCatching 全吞，个别 ROM 保活失效无从排查）。
                LogStore.w("dl", "保活服务启动失败，切后台可能被回收: ${it.message}")
            }
        }

        /** 没有活跃任务时撤掉保活。 */
        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, DownloadKeepAliveService::class.java))
            }.onFailure {
                LogStore.w("dl", "保活服务停止失败: ${it.message}")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        // startForeground 必须在服务启动后 5 秒内调用，否则系统会抛
        // RemoteServiceException。这里放在 onCreate 是唯一安全的位置。
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    FOREGROUND_NOTIFICATION_ID,
                    buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
            } else {
                startForeground(FOREGROUND_NOTIFICATION_ID, buildNotification())
            }
        }.onFailure {
            // startForeground 失败还赖着不走会被系统以超时杀进程（审查 42）：
            // 记日志并立即自停，下载本身继续（只是没保活）。
            LogStore.e("dl", "保活 startForeground 失败，服务自停: ${it.message}")
            stopSelf()
        }
    }

    /**
     * START_NOT_STICKY：进程被杀后不要被系统重新拉起。
     *
     * 原来是 START_STICKY 且 onStartCommand 不校验活跃任务：下载中进程被杀
     * → 服务被重新拉起 → 通知栏永久挂着「正在下载」，而 stop 只在 job 完成
     * 回调里调，进程已死回调不存在，没有任何代码会停它（诈尸常驻）。
     * 下载跑在 ViewModel 协程里，服务重启也续不了传，保活的意义只在
     * 「下载进行中别被回收」，任务没了服务就该消失。
     * intent==null 是系统重启服务的标志（旧版本残留），同样直接自停撤通知。
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(): Notification {
        val open = android.app.PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                this.flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, DownloadNotificationHelper.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cloud_download)
            .setContentTitle("正在下载")
            .setContentText("保持应用在后台，下载不会中断")
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(open)
            .build()
    }
}
