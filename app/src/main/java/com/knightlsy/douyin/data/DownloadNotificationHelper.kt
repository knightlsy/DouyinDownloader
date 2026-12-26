package com.knightlsy.douyin.data

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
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
        // v3：v2 DEFAULT+无声+setSilent 真机回读已挂上但被 HyperOS
        // 折进静默区下拉看不到；升 HIGH 进正常区，渠道无声无震 +
        // onlyAlertOnce 不吵。同 ID 重要性建后不可升故换新 ID。
        const val CHANNEL_ID = "download_channel_v3"
        const val CHANNEL_NAME = "下载任务"
        private const val MIN_UPDATE_INTERVAL = 800L
    }

    private val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lastUpdateTime = ConcurrentHashMap<String, Long>()
    private val diagLogged = ConcurrentHashMap.newKeySet<String>()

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
            notificationManager.deleteNotificationChannel("download_channel")
            notificationManager.deleteNotificationChannel("download_channel_v2")
            val channel = NotificationChannel(
                CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "显示下载进度"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    fun showProgress(
        taskId: String, title: String, progress: Int, total: Int,
        speedText: String? = null,
    ) {
        // 进度一律 clamp 到 0..100：上层比例算错也不能在通知栏报 105%
        val percent = progress.coerceIn(0, 100)
        val now = System.currentTimeMillis()
        val last = lastUpdateTime[taskId] ?: 0
        if (now - last < MIN_UPDATE_INTERVAL && percent < 100) return
        lastUpdateTime[taskId] = now
        if (diagLogged.add(taskId)) {
            val importance = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                notificationManager.getNotificationChannel(CHANNEL_ID)?.importance ?: -2
            } else -1
            LogStore.w("notify", "进度通知诊断(App内下载) task=" + taskId +
                " 渠道=" + CHANNEL_ID + " 重要性=" + importance +
                " 通知开关=" + notificationManager.areNotificationsEnabled())
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cloud_download)
            .setContentTitle(title)
            .setContentText(
                if (speedText.isNullOrBlank()) "下载中 $percent%"
                else "下载中 $percent% · $speedText"
            )
            .setProgress(100, percent, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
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
        allFiles: List<String> = emptyList(),
        // 部分完成说明（如「成功 8 张，失败 2 张」）：非空时标题与文案
        // 明示部分完成，不报「下载完成」误导用户以为全下好了
        partialNote: String? = null,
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
        val partial = !partialNote.isNullOrBlank()
        val contentText = when {
            partial -> "$title · 已保存 $count 个文件，$partialNote，点按打开"
            count > 1 -> "$title · $count 个文件，点按打开"
            else -> "$title，点按打开"
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cloud_download)
            .setContentTitle(if (partial) "部分完成" else "下载完成")
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setProgress(0, 0, false)
            .setOngoing(false)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(openPending)
            .apply {
                // 完成通知带打开/分享：下完发给朋友不用去相册翻。
                // 图集分享带全部文件（SEND_MULTIPLE），单文件保持 SEND；
                // allFiles 为空（旧调用点）回退只分享第一张。
                if (uri != null && mimeType != null) {
                    addAction(0, "打开", openPending)
                    val shareUris = allFiles.mapNotNull { fileUri(it) }
                        .ifEmpty { listOf(uri) }
                    val share = if (shareUris.size > 1) {
                        Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                            type = mimeType
                            putParcelableArrayListExtra(
                                Intent.EXTRA_STREAM, ArrayList(shareUris)
                            )
                            // 多 Uri 的读权限靠 ClipData 逐个授权，
                            // 只挂 FLAG 只会放行第一个。
                            clipData = ClipData(
                                "分享", arrayOf(mimeType),
                                ClipData.Item(shareUris.first()),
                            ).apply {
                                shareUris.drop(1).forEach { addItem(ClipData.Item(it)) }
                            }
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                    } else {
                        Intent(Intent.ACTION_SEND).apply {
                            type = mimeType
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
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

    fun showError(taskId: String, error: String, title: String? = null) {
        lastUpdateTime.remove(taskId)
        // 失败文案与任务卡同一套人话分类（humanizeError），
        // 不再把 HTTP 码/英文异常原文直接甩到通知栏；长文案用
        // BigText 展开看全。带「重试」Action，经接收器回 ViewModel，
        // 进程被杀时接收器回退打开 App。标题带作品名，多条失败
        // 通知并存时能分清是哪条。
        val failure = classifyDownloadFailure(error)
        val message = failure.message
        val workTitle = title?.takeIf { it.isNotBlank() }
        val contentText = if (workTitle != null) "$workTitle\n$message" else message
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cloud_download)
            .setContentTitle(
                if (workTitle != null) "下载失败 · ${failure.kind.label} · $workTitle"
                else "下载失败 · ${failure.kind.label}"
            )
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setProgress(0, 0, false)
            .setOngoing(false)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .addAction(0, "重试", retryPendingIntent(taskId))
            .build()
        mainHandler.post {
            notificationManager.notify(taskId.hashCode(), notification)
        }
    }

    /** 重试 Action 的 PendingIntent：显式广播到本应用接收器，taskId 随 extra 走。 */
    private fun retryPendingIntent(taskId: String): PendingIntent {
        val intent = Intent(context, DownloadActionReceiver::class.java).apply {
            action = DownloadActionReceiver.ACTION_RETRY
            putExtra(DownloadActionReceiver.EXTRA_TASK_ID, taskId)
        }
        return PendingIntent.getBroadcast(
            context, taskId.hashCode() + 3, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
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

/**
 * 失败文案入口：分类与处置建议统一走 [classifyDownloadFailure]，
 * 任务卡与失败通知共用，避免两处文案漂移。
 */
internal fun humanizeError(raw: String?): String =
    classifyDownloadFailure(raw).message
