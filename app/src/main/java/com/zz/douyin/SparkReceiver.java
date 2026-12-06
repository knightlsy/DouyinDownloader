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
 * - {@link SparkEvents#ACTION_DIAG}     → 覆盖写诊断（两段独立，缺哪段不写哪段）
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
        boolean isDiag = SparkEvents.ACTION_DIAG.equals(action);
        if (!isSnapshot && !isResult && !isDiag) {
            return;
        }
        if (!isTrustedSender(context, intent)) {
            Log.w(TAG, "拒绝来自未知发送方的续火花广播: " + action);
            return;
        }
        final String json = intent.getStringExtra(SparkEvents.EXTRA_JSON);
        final String boot = intent.getStringExtra(SparkEvents.EXTRA_BOOT);
        if (isDiag) {
            // 诊断两段独立，缺哪段就不写哪段（保留盘上已有内容）
            if (json == null && boot == null) {
                return;
            }
        } else if (json == null || json.trim().isEmpty()) {
            return;
        }

        final PendingResult pending = goAsync();
        final Context appContext = context.getApplicationContext();
        try {
            WRITER.execute(() -> {
                try {
                    if (isDiag) {
                        if (SparkStore.writeDiag(appContext, boot, json)) {
                            Log.i(TAG, "收到诊断");
                        }
                    } else if (isSnapshot) {
                        if (SparkStore.writeSnapshot(appContext, json)) {
                            Log.i(TAG, "收到会话快照");
                        }
                    } else {
                        SparkStore.appendResult(appContext, json);
                        if (!isRefreshResult(json)) {
                            clearOneShotRequests(json);
                        }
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
     * 这条结果是不是「只刷新」那一轮发的。
     *
     * 解析不出来就当不是（宁可多清一次，也别让旧请求滞留成重复发送）。
     */
    private boolean isRefreshResult(String json) {
        try {
            return new org.json.JSONObject(json).optBoolean("refresh", false);
        } catch (Throwable error) {
            return false;
        }
    }

    /**
     * 一轮跑完后清掉一次性请求标记。
     *
     * hook 侧的远程偏好是**只读**的，它消费不掉 App 写的
     * {@code force_run_at} / {@code selected_ids}，只能靠进程内存去重。
     * 内存在抖音进程重启时就没了 —— 5 分钟有效期内的旧请求会被再执行一次，
     * 也就是**给同一批人发两条私信**。这是这个功能最不能出的错。
     *
     * App 侧对远程偏好是有写权限的，所以由这里在收到执行结果后清掉。
     * 只清「这一轮消费掉的那个时间戳」：如果用户在这一轮执行期间又点了一次，
     * 偏好里已经是更新的时间戳，那就不动它。
     */
    private void clearOneShotRequests(String json) {
        long consumed;
        try {
            consumed = new org.json.JSONObject(json).optLong("forceAt", 0L);
        } catch (Throwable error) {
            return;
        }
        if (consumed <= 0L) {
            return;
        }
        try {
            android.content.SharedPreferences prefs =
                    XposedServiceBridge.prefs(SparkPreferences.NAME);
            if (prefs == null) {
                return;
            }
            if (prefs.getLong(SparkPreferences.KEY_FORCE_RUN_AT, 0L) != consumed) {
                // 偏好里是更新的请求，别动
                return;
            }
            prefs.edit()
                    .remove(SparkPreferences.KEY_FORCE_RUN_AT)
                    .remove(SparkPreferences.KEY_SELECTED_IDS)
                    .commit();
        } catch (Throwable error) {
            Log.w(TAG, "清理一次性请求标记失败", error);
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
