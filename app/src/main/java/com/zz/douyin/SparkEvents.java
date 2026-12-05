package com.zz.douyin;

import android.content.Context;
import android.content.Intent;
import android.util.Log;

import org.json.JSONObject;

/**
 * 续火花在「抖音进程 → 本应用」方向的广播协议。
 *
 * ## 为什么用广播
 *
 * hook 跑在抖音进程里，写不了本应用的私有目录（沙盒），而快照和结果又必须
 * 让 App 看到。项目里下载历史已经踩出了这条路：显式广播 + App 侧落盘
 * （见 {@link SharedHistoryStore} 的注释）。
 *
 * ## 两条广播
 *
 * - {@link #ACTION_SNAPSHOT}：会话快照。**覆盖写**，代表「此刻的真实状态」。
 *   字段是单字母缩写，因为广播 extra 有 16KB 上限（几十个会话会长到临界）。
 * - {@link #ACTION_RESULT}：一轮执行的结果摘要。**追加写**，是流水账。
 *
 * ## 为什么要带版本号
 *
 * App 侧可能同时收到多个进程（抖音主进程 + 可能的 push 进程）发来的广播。
 * 不带序号的话，旧快照可能后到并覆盖新快照。这里用时间戳当隐式版本。
 */
public final class SparkEvents {

    private static final String TAG = "DouyinSpark";

    public static final String ACTION_SNAPSHOT = "com.zz.douyin.SPARK_SNAPSHOT";
    public static final String ACTION_RESULT = "com.zz.douyin.SPARK_RESULT";

    /** 广播里携带数据的 key。 */
    public static final String EXTRA_JSON = "json";
    public static final String EXTRA_AT = "at";

    private SparkEvents() {
    }

    /**
     * 发快照。
     *
     * @param snapshotJson {@link SparkImBridge#buildSnapshot} 的结果
     */
    public static void publishSnapshot(Context context, String snapshotJson) {
        if (context == null || snapshotJson == null) {
            return;
        }
        try {
            Intent intent = new Intent(ACTION_SNAPSHOT);
            intent.setPackage(context.getPackageName());
            intent.putExtra(EXTRA_JSON, snapshotJson);
            intent.putExtra(EXTRA_AT, System.currentTimeMillis());
            context.sendBroadcast(intent);
        } catch (Throwable t) {
            Log.w(TAG, "快照广播失败: " + t);
        }
    }

    /**
     * 发一轮执行结果。
     *
     * @param scanned     扫到的会话数
     * @param candidates  命中规则的会话数
     * @param sent        成功发送数
     * @param failed      失败数
     * @param aborted     是否因为连续失败熔断而中止
     * @param detail      逐个会话的结果（数组，可能为空）
     */
    public static void publishResult(
            Context context,
            int scanned,
            int candidates,
            int sent,
            int failed,
            boolean aborted,
            String detail) {
        if (context == null) {
            return;
        }
        try {
            JSONObject json = new JSONObject();
            json.put("scanned", scanned);
            json.put("candidates", candidates);
            json.put("sent", sent);
            json.put("failed", failed);
            json.put("aborted", aborted);
            if (detail != null && !detail.isEmpty()) {
                json.put("detail", detail);
            }
            json.put("at", System.currentTimeMillis());

            Intent intent = new Intent(ACTION_RESULT);
            intent.setPackage(context.getPackageName());
            intent.putExtra(EXTRA_JSON, json.toString());
            intent.putExtra(EXTRA_AT, System.currentTimeMillis());
            context.sendBroadcast(intent);
        } catch (Throwable t) {
            Log.w(TAG, "结果广播失败: " + t);
        }
    }
}
