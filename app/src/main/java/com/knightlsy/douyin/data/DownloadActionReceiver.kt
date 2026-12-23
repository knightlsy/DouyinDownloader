package com.knightlsy.douyin.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 下载通知「取消」Action 的接收器（审查 27）。
 *
 * 通知的 PendingIntent 只能发广播/启动 Activity，够不到 ViewModel；
 * 这里用一个进程内 handler 转交：MainViewModel 初始化时注册
 * [cancelHandler]，接收器把 taskId 交给它。进程被杀后 handler 为空，
 * 点取消无操作（任务本就不在了），不崩。
 * exported=false（manifest 声明），外部应用发不进来。
 */
class DownloadActionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_CANCEL = "com.knightlsy.douyin.action.CANCEL_DOWNLOAD"
        const val EXTRA_TASK_ID = "task_id"

        @Volatile
        var cancelHandler: ((String) -> Unit)? = null
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_CANCEL) return
        val taskId = intent.getStringExtra(EXTRA_TASK_ID) ?: return
        cancelHandler?.invoke(taskId)
    }
}
