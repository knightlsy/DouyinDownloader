package com.knightlsy.douyin.data

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.net.Uri
import androidx.core.app.NotificationCompat
import com.knightlsy.douyin.MainActivity
import com.knightlsy.douyin.R
import java.util.concurrent.ConcurrentHashMap

class DownloadNotificationHelper(private val context: Context) {
    companion object {
        const val CHANNEL_ID = "download_channel"
        const val CHANNEL_NAME = "下载任务"
        private const val MIN_UPDATE_INTERVAL = 800L
    }

    private val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lastUpdateTime = ConcurrentHashMap<String, Long>()

    /**
     * 点通知回到 App。
     *
     * 三条通知原来都没设 contentIntent —— 下载完成点一下什么都不会发生，
     * 而用户恰恰是在通知栏看到「下载完成」的，第一反应就是点它去看结果。
     */
    private val contentIntent: PendingIntent by lazy {
        PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "显示下载进度"
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    fun showProgress(
        taskId: String, title: String, progress: Int, total: Int,
        speedText: String? = null,
    ) {
        val now = System.currentTimeMillis()
        val last = lastUpdateTime[taskId] ?: 0
        if (now - last < MIN_UPDATE_INTERVAL && progress < 100) return
        lastUpdateTime[taskId] = now

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cloud_download)
            .setContentTitle(title)
            .setContentText(
                if (speedText.isNullOrBlank()) "下载中 $progress%"
                else "下载中 $progress% · $speedText"
            )
            .setProgress(total, progress, false)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(contentIntent)
            // 进度通知带取消（审查 27）：hook 侧早有，App 侧一直只能看不能停。
            // 经 DownloadActionReceiver 回到 ViewModel 的 cancelDownload。
            .addAction(0, "取消下载", cancelPendingIntent(taskId))
            .build()
        mainHandler.post {
            notificationManager.notify(taskId.hashCode(), notification)
        }
    }

    /** 取消 Action 的 PendingIntent：显式广播到本应用接收器，taskId 随 extra 走。 */
    private fun cancelPendingIntent(taskId: String): PendingIntent {
        val intent = Intent(context, DownloadActionReceiver::class.java).apply {
            action = DownloadActionReceiver.ACTION_CANCEL
            putExtra(DownloadActionReceiver.EXTRA_TASK_ID, taskId)
        }
        return PendingIntent.getBroadcast(
            context, taskId.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun showCompleted(
        taskId: String, title: String, count: Int,
        firstFile: String? = null, mimeType: String? = null,
    ) {
        lastUpdateTime.remove(taskId)
        // 点通知本体直接打开文件（视频进播放器、图片进相册）：
        // 经 DownloadActionReceiver 中转，无可用应用时回退本应用，
        // 不会出现点了没反应。图集打开第一张，文案带数量。
        // 拿不到文件 URI 时才回退点开 App。
        val uri = firstFile?.let { fileUri(it) }
        val openPending = if (uri != null && mimeType != null) {
            openFilePendingIntent(taskId, uri, mimeType)
        } else {
            contentIntent
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cloud_download)
            .setContentTitle("下载完成")
            .setContentText(
                if (count > 1) "$title · $count 个文件，点按打开"
                else "$title，点按打开"
            )
            .setProgress(0, 0, false)
            .setOngoing(false)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(openPending)
            .apply {
                // 完成通知带打开/分享：下完发给朋友不用去相册翻。
                if (uri != null && mimeType != null) {
                    addAction(0, "打开", openPending)
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = mimeType
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    addAction(
                        0, "分享",
                        PendingIntent.getActivity(
                            context, taskId.hashCode() + 2,
                            Intent.createChooser(share, "分享"),
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                        )
                    )
                }
            }
            .build()
        mainHandler.post {
            notificationManager.notify(taskId.hashCode(), notification)
        }
    }

    /** 打开已下载文件：广播中转到接收器再 ACTION_VIEW，失败可回退。 */
    private fun openFilePendingIntent(
        taskId: String, uri: Uri, mimeType: String,
    ): PendingIntent {
        val intent = Intent(context, DownloadActionReceiver::class.java).apply {
            action = DownloadActionReceiver.ACTION_OPEN_FILE
            putExtra(DownloadActionReceiver.EXTRA_FILE_URI, uri.toString())
            putExtra(DownloadActionReceiver.EXTRA_MIME_TYPE, mimeType)
        }
        return PendingIntent.getBroadcast(
            context, taskId.hashCode() + 1, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun showError(taskId: String, error: String) {
        lastUpdateTime.remove(taskId)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cloud_download)
            .setContentTitle("下载失败")
            .setContentText(error)
            .setProgress(0, 0, false)
            .setOngoing(false)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()
        mainHandler.post {
            notificationManager.notify(taskId.hashCode(), notification)
        }
    }

    /** downloadedFiles 里的 content:// 或旧式文件路径 → 可分享 Uri。 */
    private fun fileUri(path: String): Uri? = when {
        path.startsWith("content://") -> Uri.parse(path)
        path.startsWith("/") -> runCatching {
            androidx.core.content.FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", java.io.File(path)
            )
        }.getOrNull()
        else -> null
    }

    fun cancel(taskId: String) {
        lastUpdateTime.remove(taskId)
        mainHandler.post { notificationManager.cancel(taskId.hashCode()) }
    }
}
