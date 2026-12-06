package com.zz.douyin;

import android.content.Context;
import android.content.Intent;
import android.os.Build;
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
 * ## setPackage 必须指向模块自己的包
 *
 * 这是这条通道最容易写错、而且错了**完全静默**的一步：
 *
 * hook 拿到的 Context 是**抖音**的，`context.getPackageName()` 返回的是
 * `com.ss.android.ugc.aweme`。用它 setPackage，广播就只会被投递进抖音自己的
 * 接收者里，本应用的 {@link SparkReceiver} 一条都收不到 —— 不报错、不打日志，
 * App 那边永远是空列表。
 *
 * 正确的做法和已经验证可用的下载历史通道一致
 * （见 {@code VideoDownloader.publishHistory}）：显式写模块自己的
 * applicationId，release 变体带 `.release` 后缀也不能写死。
 *
 * ## 三条广播
 *
 * - {@link #ACTION_SNAPSHOT}：会话快照。**覆盖写**，代表「此刻的真实状态」。
 *   字段是单字母缩写，因为广播 extra 有 16KB 上限（几十个会话会长到临界）。
 * - {@link #ACTION_RESULT}：一轮执行的结果摘要。**追加写**，是流水账。
 * - {@link #ACTION_DIAG}：诊断。hook 侧的远程偏好是**只读**的（libxposed API 102
 *   官方契约：read-only in hooked apps），诊断写不进远程偏好，只能走这条广播。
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
    public static final String ACTION_DIAG = "com.zz.douyin.SPARK_DIAG";

    /** 广播里携带数据的 key。 */
    public static final String EXTRA_JSON = "json";
    public static final String EXTRA_AT = "at";
    /** 模块装载诊断（各子系统 ok/fail 的多行文本）。 */
    public static final String EXTRA_BOOT = "boot";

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
        send(context, ACTION_SNAPSHOT, intent -> {
            intent.putExtra(EXTRA_JSON, snapshotJson);
            intent.putExtra(EXTRA_AT, System.currentTimeMillis());
        });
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
     * @param forceAt     这一轮消费掉的手动请求时间戳（0 表示不是手动触发的）。
     *                    接收端靠它判断「要不要清 App 里的一次性请求标记」——
     *                    只清自己消费掉的那一个，避免把用户刚点的新请求一起清掉。
     */
    public static void publishResult(
            Context context,
            int scanned,
            int candidates,
            int sent,
            int failed,
            boolean aborted,
            String detail,
            long forceAt) {
        if (context == null) {
            return;
        }
        String json;
        try {
            JSONObject object = new JSONObject();
            object.put("scanned", scanned);
            object.put("candidates", candidates);
            object.put("sent", sent);
            object.put("failed", failed);
            object.put("aborted", aborted);
            object.put("forceAt", forceAt);
            if (detail != null && !detail.isEmpty()) {
                object.put("detail", detail);
            }
            object.put("at", System.currentTimeMillis());
            json = object.toString();
        } catch (Throwable t) {
            Log.w(TAG, "结果 JSON 构造失败: " + t);
            return;
        }
        send(context, ACTION_RESULT, intent -> {
            intent.putExtra(EXTRA_JSON, json);
            intent.putExtra(EXTRA_AT, System.currentTimeMillis());
        });
    }

    /**
     * 发「只刷新」的结果。
     *
     * 和 {@link #publishResult} 的区别是 JSON 里多了 `"refresh": true` ——
     * 接收端靠它区分「这一轮真的发过消息」和「只是读了一遍」。两者都会清掉
     * 一次性请求标记的话，用户先点「刷新状态」再点「续选中的 N 个」，
     * 刷新那条结果会把刚写进去的名单清掉，点了等于没点。
     */
    public static void publishRefreshResult(Context context, int scanned, int candidates) {
        if (context == null) {
            return;
        }
        String json;
        try {
            JSONObject object = new JSONObject();
            object.put("scanned", scanned);
            object.put("candidates", candidates);
            object.put("sent", 0);
            object.put("failed", 0);
            object.put("aborted", false);
            object.put("refresh", true);
            object.put("at", System.currentTimeMillis());
            json = object.toString();
        } catch (Throwable t) {
            Log.w(TAG, "刷新结果 JSON 构造失败: " + t);
            return;
        }
        send(context, ACTION_RESULT, intent -> {
            intent.putExtra(EXTRA_JSON, json);
            intent.putExtra(EXTRA_AT, System.currentTimeMillis());
        });
    }

    /**
     * 发诊断。
     *
     * 两段互相独立，**传 null 表示「这一段不更新」** —— 模块装载诊断和续火花
     * 读取诊断是两条不同的发送路径，谁也不该把对方刚写的文件清掉。
     *
     * @param boot 模块装载诊断（多行文本），null 表示本次不带
     * @param json 续火花读取诊断（JSON），null 表示本次不带
     */
    public static void publishDiag(Context context, String boot, String json) {
        if (context == null) {
            return;
        }
        boolean hasBoot = boot != null && !boot.isEmpty();
        boolean hasJson = json != null && !json.isEmpty();
        if (!hasBoot && !hasJson) {
            return;
        }
        send(context, ACTION_DIAG, intent -> {
            if (hasBoot) {
                intent.putExtra(EXTRA_BOOT, boot);
            }
            if (hasJson) {
                intent.putExtra(EXTRA_JSON, json);
            }
            intent.putExtra(EXTRA_AT, System.currentTimeMillis());
        });
    }

    /** 统一的发送入口：显式指向模块自己的包，API 34+ 顺带共享发送方身份。 */
    private static void send(Context context, String action, IntentFiller filler) {
        try {
            Intent intent = new Intent(action);
            // 关键：必须是模块自己的 applicationId，不能用 context.getPackageName()
            // （hook 手里的 Context 是抖音的）。写错的话广播只会进抖音自己的接收者，
            // 本应用的 SparkReceiver 一条都收不到，而且没有任何报错。
            intent.setPackage(com.knightlsy.douyin.BuildConfig.APPLICATION_ID);
            filler.fill(intent);
            if (Build.VERSION.SDK_INT >= 34 && sendWithIdentity(context, intent)) {
                return;
            }
            context.sendBroadcast(intent);
        } catch (Throwable t) {
            Log.w(TAG, "广播发送失败 " + action + ": " + t);
        }
    }

    /**
     * API 34+ 带「共享发送方身份」标记发送广播，返回是否发送成功。
     *
     * 不开这个标记，接收端 {@code getSentFromPackage()} 永远返回 null，
     * 就只能落到可伪造的 {@code intent.getPackage()} 弱校验。
     * 实现照抄 {@code VideoDownloader.sendWithIdentity}（那条通道已验证可用）。
     */
    private static boolean sendWithIdentity(Context context, Intent intent) {
        try {
            Class<?> optionsClass = Class.forName("android.app.BroadcastOptions");
            Object options = optionsClass.getMethod("makeBasic").invoke(null);
            if (options == null) {
                return false;
            }
            optionsClass
                    .getMethod("setShareIdentityEnabled", boolean.class)
                    .invoke(options, true);
            java.lang.reflect.Method send = Context.class.getMethod(
                    "sendBroadcast", Intent.class, String.class, optionsClass);
            send.invoke(context, intent, null, options);
            return true;
        } catch (Throwable error) {
            Log.w(TAG, "share broadcast identity unavailable", error);
            return false;
        }
    }

    /** 给 Intent 填 extra 的小回调。 */
    private interface IntentFiller {
        void fill(Intent intent);
    }
}
