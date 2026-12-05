package com.zz.douyin;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 抖音进程 → 本应用的续火花数据通道。
 *
 * ## 两条 action
 *
 * - {@link SparkEvents#ACTION_SNAPSHOT} → 覆盖写快照
 * - {@link SparkEvents#ACTION_RESULT}   → 追加写执行流水
 *
 * ## 安全模型与 HistoryReceiver 相同
 *
 * 广播必须 exported（hook 从抖音进程发，跨应用），且**不能**挂 signature
 * permission —— 抖音与本应用签名不同，带不上本应用的签名权限，加了会把合法
 * 流量一起拒掉。所以校验放在代码里：只放行本应用自己与 com.ss.android.ugc.*
 * 宿主包名。
 *
 * 内容敏感性：快照里有会话 ID 和昵称，属于用户隐私数据。但接收方只有一个
 * （本应用），且落盘在本应用私有目录，不对外暴露；伪造这个广播最多污染本机
 * 界面，拿不到任何数据出去。风险可接受。
 *
 * ## 为什么用 goAsync
 *
 * onReceive 一 return，系统就认为接收完成，进程随时可能被回收 —— 写盘就丢了，
 * 而且**没有任何报错**（静默丢数据）。goAsync 把存活窗口延长到 finish() 为止，
 * 写盘放单线程池，不阻塞广播主线程，顺带保证写入顺序。
 */
public final class SparkReceiver extends BroadcastReceiver {

    private static final String TAG = "DouyinSpark";

    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor();

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        boolean isSnapshot = SparkEvents.ACTION_SNAPSHOT.equals(action);
        boolean isResult = SparkEvents.ACTION_RESULT.equals(action);
        if (!isSnapshot && !isResult) {
            return;
        }
        if (!isTrustedSender(context, intent)) {
            Log.w(TAG, "拒绝来自未知发送方的续火花广播: " + action);
            return;
        }
        String json = intent.getStringExtra(SparkEvents.EXTRA_JSON);
        if (json == null || json.trim().isEmpty()) {
            return;
        }

        final PendingResult pending = goAsync();
        final Context appContext = context.getApplicationContext();
        try {
            WRITER.execute(() -> {
                try {
                    if (isSnapshot) {
                        if (SparkStore.writeSnapshot(appContext, json)) {
                            Log.i(TAG, "收到会话快照");
                        }
                    } else {
                        SparkStore.appendResult(appContext, json);
                        Log.i(TAG, "收到执行结果");
                    }
                } catch (Throwable error) {
                    Log.w(TAG, "续火花数据落盘失败", error);
                } finally {
                    pending.finish();
                }
            });
        } catch (Throwable error) {
            pending.finish();
            Log.w(TAG, "无法排入续火花写入队列", error);
        }
    }

    /**
     * 发送方校验。
     *
     * 分层，可靠性不同（与 HistoryReceiver 保持同一套判断，避免两处口径漂移）：
     * - API 34+：{@code getSentFromPackage()}，只有发送方共享身份时才有值
     * - 兜底：{@code Intent.getPackage()}，能被伪造，但能挡住不带 setPackage 的扫描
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
