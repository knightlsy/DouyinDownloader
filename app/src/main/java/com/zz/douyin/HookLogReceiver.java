package com.zz.douyin;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import com.knightlsy.douyin.data.LogStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 接收 hook 在抖音进程里发的日志批次，写进统一的日志仓库（来源 HOOK）。
 *
 * ## 安全模型
 *
 * 和 {@link SparkReceiver} / {@link HistoryReceiver} 完全一致：广播必须 exported
 * （hook 从抖音进程跨应用发），不挂 signature permission（抖音与本应用签名不同，
 * 带不上本应用的签名权限，加了会把合法流量一起拒掉），发送方校验在代码里做。
 *
 * ## 内容敏感性
 *
 * 日志里可能带会话昵称、会话 ID 片段（排查「显示数字不是昵称」必须看到它们）。
 * 接收方只有本应用，落盘在本应用私有目录，不对外暴露；伪造这个广播最多往本机
 * 日志里灌垃圾，拿不到任何数据出去。风险可接受。
 *
 * ## 为什么用 goAsync
 *
 * onReceive 一 return，系统就认为接收完成，进程随时可能被回收 —— 解析和入库
 * 就丢了，而且**没有任何报错**。goAsync 把存活窗口延长到 finish() 为止，
 * 解析放单线程池，不阻塞广播主线程，顺带保证入库顺序。
 */
public final class HookLogReceiver extends BroadcastReceiver {

    private static final String TAG = "HookLog";

    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor();

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !HookLog.ACTION.equals(intent.getAction())) {
            return;
        }
        if (!isTrustedSender(context, intent)) {
            Log.w(TAG, "拒绝来自未知发送方的 hook 日志广播");
            return;
        }
        final String batch = intent.getStringExtra(HookLog.EXTRA_BATCH);
        if (batch == null || batch.isEmpty()) {
            return;
        }
        /* 双保险：App 侧日志已关就直接丢。
         *
         * hook 侧正常会在开关关闭时停发（HookLog.enqueue 拦掉了），但那个开关是
         * 从远程偏好读的、有 30 秒刷新延迟。这里再判一次，避免关掉日志后还有
         * 一小段时间的广播被写进盘 —— 用户关了就是不想再产生数据。
         */
        if (!LogStore.INSTANCE.isEnabled()) {
            return;
        }

        final PendingResult pending = goAsync();
        try {
            WRITER.execute(() -> {
                try {
                    ingest(batch);
                } catch (Throwable error) {
                    Log.w(TAG, "hook 日志入库失败", error);
                } finally {
                    pending.finish();
                }
            });
        } catch (Throwable error) {
            pending.finish();
            Log.w(TAG, "无法排入 hook 日志入库队列", error);
        }
    }

    private static void ingest(String batch) {
        JSONArray array;
        try {
            array = new JSONArray(batch);
        } catch (Throwable error) {
            // 批次格式不对（被截断、编码问题）就整批丢弃。
            // 这是 hook 送来的数据，不能因为它坏了把 App 拖下水。
            Log.w(TAG, "hook 日志批次解析失败: " + error);
            return;
        }
        for (int i = 0; i < array.length(); i++) {
            JSONObject object = array.optJSONObject(i);
            if (object == null) {
                continue;
            }
            String level = object.optString("l", "I");
            char levelChar = level.isEmpty() ? 'I' : level.charAt(0);
            String tag = object.optString("t", "hook");
            String msg = object.optString("m", "");
            if (tag.isEmpty()) {
                tag = "hook";
            }
            /* 用 hook 侧的发生时刻，不是 App 收到的时间。
             *
             * onPackageReady 阶段的启动日志在抖音进程里先攒着，等第一个 Activity
             * 恢复才发出来 —— 到达时刻比发生时刻晚几秒到几分钟。全部按到达时刻排的话，
             * 「模块装载」会排在「读会话」后面，顺序就反了。
             */
            long at = object.optLong("at", 0L);
            if (at > 0L) {
                LogStore.logFromHook(at, levelChar, tag, msg);
            } else {
                LogStore.logFromHook(levelChar, tag, msg);
            }
        }
    }

    /**
     * 发送方校验，与 {@link SparkReceiver#isTrustedSender} 同一套判断：
     * API 34+ 用 {@code getSentFromPackage()}（只有发送方共享身份时才有值），
     * 兜底用可伪造但能挡住裸扫描的 {@code Intent.getPackage()}。
     */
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
