package com.knightlsy.douyin.data

import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.knightlsy.douyin.MainActivity

/**
 * 下载通知的接收器（审查 27 + 完成通知点开文件）。
 *
 * 通知的 PendingIntent 只能发广播/启动 Activity，够不到 ViewModel；
 * 取消/重试动作经进程内 handler 转交：MainViewModel 初始化时注册
 * [cancelHandler] / [retryHandler]，接收器把 taskId 交给它。进程被杀后
 * handler 为空：点取消无操作（任务本就不在了）；点重试回退打开 App，
 * 让用户在任务列表里手动重试，不崩也不点了没反应。
 *
 * 打开文件走广播中转而不是 PendingIntent 直达 ACTION_VIEW：
 * 设备上没有能打开该类型的应用时，直达会静默失败（点了没反应），
 * 中转可以在这里捕获 ActivityNotFoundException，回退打开本应用。
 * exported=false（manifest 声明），外部应用发不进来。
 */
class DownloadActionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_CANCEL = "com.knightlsy.douyin.action.CANCEL_DOWNLOAD"
        const val ACTION_RETRY = "com.knightlsy.douyin.action.RETRY_DOWNLOAD"
        const val ACTION_OPEN_FILE = "com.knightlsy.douyin.action.OPEN_DOWNLOADED_FILE"
        const val EXTRA_TASK_ID = "task_id"
        const val EXTRA_FILE_URI = "file_uri"
        const val EXTRA_MIME_TYPE = "mime_type"

        /** 返回是否受理（任务存在且状态允许），接收器据此给反馈。 */
        @Volatile
        var cancelHandler: ((String) -> Boolean)? = null

        @Volatile
        var retryHandler: ((String) -> Boolean)? = null
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_CANCEL -> {
                val taskId = intent.getStringExtra(EXTRA_TASK_ID) ?: return
                val handler = cancelHandler
                // 动作必须有反馈：受理了明说已取消；进程被杀/任务已
                // 结束时清掉这条通知并明说，不点了没反应。
                if (handler != null && handler.invoke(taskId)) {
                    toast(context, "已取消下载")
                } else {
                    cancelNotification(context, taskId)
                    toast(context, "任务已结束")
                }
            }
            ACTION_RETRY -> {
                val taskId = intent.getStringExtra(EXTRA_TASK_ID)
                val handler = retryHandler
                // 进程被杀后 handler 为空、任务也不在内存里：回退打开 App，
                // 不静默吞掉这次点击。
                when {
                    taskId == null || handler == null -> {
                        toast(context, "打开应用后可重新下载")
                        openApp(context)
                    }
                    handler.invoke(taskId) -> toast(context, "已开始重试")
                    else -> {
                        toast(context, "当前状态不能重试，打开应用查看")
                        openApp(context)
                    }
                }
            }
            ACTION_OPEN_FILE -> openFile(context, intent)
        }
    }

    private fun toast(context: Context, text: String) {
        runCatching {
            Toast.makeText(context.applicationContext, text, Toast.LENGTH_SHORT).show()
        }
    }

    private fun cancelNotification(context: Context, taskId: String) {
        runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
            manager.cancel(taskId.hashCode())
        }
    }

    /** 视频进系统播放器、图片进相册/看图、音频进播放器；无可用应用回退本应用。 */
    private fun openFile(context: Context, intent: Intent) {
        val uri = intent.getStringExtra(EXTRA_FILE_URI)?.let { Uri.parse(it) }
        val mime = intent.getStringExtra(EXTRA_MIME_TYPE)
        if (uri == null || mime == null) {
            openApp(context)
            return
        }
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_ACTIVITY_NEW_TASK
            )
        }
        try {
            context.startActivity(view)
        } catch (_: ActivityNotFoundException) {
            toast(context, "没有可打开此文件的应用")
            openApp(context)
        } catch (_: SecurityException) {
            toast(context, "文件无法打开")
            openApp(context)
        }
    }

    private fun openApp(context: Context) {
        runCatching {
            context.startActivity(
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_NEW_TASK
                }
            )
        }
    }
}
