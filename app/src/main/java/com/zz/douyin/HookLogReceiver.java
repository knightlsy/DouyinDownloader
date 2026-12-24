package com.zz.douyin;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import com.knightlsy.douyin.data.LogStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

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

    /** 有界队列：广播可被伪造，洪泛时丢弃并计数，不许把内存打爆。 */
    private static final ExecutorService WRITER = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(256));
    private static final AtomicLong DROPPED = new AtomicLong();

    /** 入库上限：正常一批 ≤10 条、单条 ≤500 字（HookLog 侧已限流截断）。 */
    private static final int MAX_BATCH_CHARS = 256 * 1024;
    private static final int MAX_BATCH_ITEMS = 200;
    private static final int MAX_MSG_CHARS = 2_000;
    private static final int MAX_TAG_CHARS = 64;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent != null && HookHealth.ACTION.equals(intent.getAction())) {
            if (isTrustedSender(context, intent)) {
                final String json = intent.getStringExtra(HookHealth.EXTRA_JSON);
                final Context app = context.getApplicationContext();
                // goAsync 延长存活窗口：落盘+失效上报入队不能随
                // onReceive 返回被进程回收吞掉
                final PendingResult pending = goAsync();
                try {
                    WRITER.execute(() -> {
                        try {
                            HookHealth.store(app, json);
                            com.knightlsy.douyin.data.EntryFailureReporter
                                    .ingestHealth(app, json);
                        } finally {
                            pending.finish();
                        }
                    });
                } catch (Throwable error) {
                    pending.finish();
                    Log.w(TAG, "健康状态处理排队失败", error);
                }
            }
            return;
        }
        if (intent != null && EntryFailureEvents.ACTION.equals(intent.getAction())) {
            if (isTrustedSender(context, intent)) {
                final String json = intent.getStringExtra(EntryFailureEvents.EXTRA_JSON);
                if (json != null && json.length() <= MAX_BATCH_CHARS) {
                    final Context app = context.getApplicationContext();
                    final PendingResult pending = goAsync();
                    try {
                        WRITER.execute(() -> {
                            try {
                                com.knightlsy.douyin.data.EntryFailureReporter
                                        .ingestEvents(app, json);
                            } finally {
                                pending.finish();
                            }
                        });
                    } catch (Throwable error) {
                        pending.finish();
                        Log.w(TAG, "失效事件处理排队失败", error);
                    }
                }
            }
            return;
        }
        if (intent == null || !HookLog.ACTION.equals(intent.getAction())) {
            return;
        }
        if (!isTrustedSender(context, intent)) {
            Log.w(TAG, "拒绝来自未知发送方的 hook 日志广播");
            return;
        }
        final String batch = intent.getStringExtra(HookLog.EXTRA_BATCH);
        if (batch == null || batch.isEmpty() || batch.length() > MAX_BATCH_CHARS) {
            return;
        }
        /* 这里不再按开关丢弃。
         *
         * 原来这里是双保险（防止开关同步延迟窗口内还往盘上写），但级别过滤必须
         * 在解析每条日志之后才能做 —— 在批次入口按总开关一刀切会把 W/E 也拦掉。
         * 现在由 HookLog.enqueue 统一按级别控制：开关关着时只放行 W/E。
         * 交给 LogStore.log(level, ...) 再判一次级别即可。
         */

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
        } catch (RejectedExecutionException full) {
            pending.finish();
            long dropped = DROPPED.incrementAndGet();
            if (dropped % 100 == 1) {
                Log.w(TAG, "hook 日志入库队列已满，累计丢弃 " + dropped + " 批");
            }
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
        int count = Math.min(array.length(), MAX_BATCH_ITEMS);
        for (int i = 0; i < count; i++) {
            JSONObject object = array.optJSONObject(i);
            if (object == null) {
                continue;
            }
            String level = object.optString("l", "I");
            char levelChar = level.isEmpty() ? 'I' : level.charAt(0);
            String tag = clip(object.optString("t", "hook"), MAX_TAG_CHARS);
            String msg = clip(object.optString("m", ""), MAX_MSG_CHARS);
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

    private static String clip(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max);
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
