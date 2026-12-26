package com.zz.douyin;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.service.notification.StatusBarNotification;
import android.util.Log;

/**
 * 模块下载进度通知兜底接收器。
 *
 * <p>hook 在抖音进程里发的进度通知挂在抖音名下：抖音通知总开关关着、
 * 没授 POST_NOTIFICATIONS、或进度渠道被设为不显示时，系统静默丢弃，
 * notify() 不抛错，用户只看到「没有进度条」。hook 侧检测到宿主通知
 * 不可见时把进度经广播转到这里，由本应用发通知（权限归属本应用，
 * MainActivity 已申请 POST_NOTIFICATIONS）。
 *
 * <p>安全模型与 HookLogReceiver 一致：exported=true、不挂 signature
 * permission（抖音与本应用签名不同），发送方校验在代码里做。伪造广播
 * 最多在本机弹一条假进度通知，拿不到数据。
 *
 * <p>兜底通知不带暂停/取消按钮：hook 的取消接收器是 NOT_EXPORTED，
 * 跨 UID 的 PendingIntent 送不回抖音进程，宁缺勿假。
 */
public final class ModuleProgressReceiver extends BroadcastReceiver {

    private static final String TAG = "ModuleProgress";
    /** 与 DownloadNotificationHelper.CHANNEL_ID 一致，共用下载任务渠道。 */
    private static final String CHANNEL_ID = "download_channel_v3";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !isTrustedSender(context, intent)) {
            return;
        }
        try {
            Context app = context.getApplicationContext();
            NotificationManager nm = (NotificationManager)
                    app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            ensureChannel(nm);
            int taskId = intent.getIntExtra("taskId", -1);
            int notifyId = 0x7E1000 + (taskId & 0xFFFF);
            String state = intent.getStringExtra("state");
            if ("cancel".equals(state)) {
                nm.cancel(notifyId);
                return;
            }
            if ("done".equals(state)) {
                nm.cancel(notifyId);
                String title = intent.getStringExtra("title");
                String text = intent.getStringExtra("text");
                Notification done = new Notification.Builder(app, CHANNEL_ID)
                        .setSmallIcon(Icon.createWithResource("android",
                                android.R.drawable.stat_sys_download_done))
                        .setContentTitle(title == null ? "下载已完成" : title)
                        .setContentText(text)
                        .setStyle(new Notification.BigTextStyle().bigText(text))
                        .setAutoCancel(true)
                        .build();
                nm.notify(0x7F1000 + (taskId & 0xFFFF), done);
                return;
            }
            String label = intent.getStringExtra("label");
            String text = intent.getStringExtra("text");
            String suffix = intent.getStringExtra("titleSuffix");
            int max = intent.getIntExtra("max", 0);
            int progress = intent.getIntExtra("progress", 0);
            boolean indeterminate = intent.getBooleanExtra("indeterminate", true);
            // 图标显式 android 包、不设 CATEGORY_PROGRESS，与 hook 侧一致
            Notification notification = new Notification.Builder(app, CHANNEL_ID)
                    .setSmallIcon(Icon.createWithResource("android",
                            android.R.drawable.stat_sys_download))
                    .setContentTitle("无水印下载 · " + (label == null ? "" : label)
                            + (suffix == null ? "" : " · " + suffix))
                    .setContentText(text)
                    .setSubText(suffix)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setShowWhen(false)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setProgress(max, progress, indeterminate)
                    .build();
            nm.notify(notifyId, notification);
            // 回读确认真的挂上，日志可查（兜底路径此前无任何反馈）
            try {
                boolean active = false;
                StatusBarNotification[] actives = nm.getActiveNotifications();
                if (actives != null) {
                    for (StatusBarNotification sbn : actives) {
                        if (sbn != null && sbn.getId() == notifyId) {
                            active = true;
                            break;
                        }
                    }
                }
                Log.i(TAG, "fallback progress active=" + active
                        + " taskId=" + taskId);
            } catch (Throwable ignored) {
                // 回读失败不影响通知本身
            }
        } catch (Throwable error) {
            Log.w(TAG, "module progress notification failed", error);
        }
    }

    private static void ensureChannel(NotificationManager nm) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
) {
            // v3 HIGH+无声：DEFAULT+无声被 HyperOS 折进静默区看不到
            nm.deleteNotificationChannel("download_channel_v2");
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "下载任务", NotificationManager.IMPORTANCE_HIGH);
            channel.setShowBadge(false);
            channel.setSound(null, null);
            channel.enableVibration(false);
            nm.createNotificationChannel(channel);
        }
    }

    /** 与 HookLogReceiver 同一套发送方校验。 */
    private boolean isTrustedSender(Context context, Intent intent) {
        String sender = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            sender = getSentFromPackage();
        }
        if (sender != null) {
            return context.getPackageName().equals(sender)
                    || sender.startsWith("com.ss.android.ugc.");
        }
        return context.getPackageName().equals(intent.getPackage());
    }
}
