package com.zz.douyin;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 入口失效事件（hook 进程 → App）：结构化技术字段，广播回 App 后
 * 由 App 侧自动上报（见 EntryFailureReporter）。无任何用户可见入口，
 * 界面文案不提这件事。
 *
 * <p>为什么单独一条通道而不是塞进 HookLog：日志是给人看的自由文本，
 * 解析它做统计必然漂移；这里每条都是定字段 JSON
 * （入口/阶段/分类/期望方法/实际方法/异常类型），App 侧只做
 * 指纹去重与发送，不猜内容。
 *
 * <p>没有 Context 时（onPackageReady 阶段）先攒在有界队列里，
 * {@link HookLog#init} 拿到 Context 时 {@link #attach} 补发；
 * 有 Context 后新事件即时广播。队列封顶防宿主大批漂移时刷爆广播，
 * App 侧另有指纹去重（同指纹只发一次、重复只计数）。
 */
public final class EntryFailureEvents {

    public static final String ACTION = "com.zz.douyin.ENTRY_FAILURE";
    public static final String EXTRA_JSON = "json";

    private static final String TAG = "EntryFailure";
    private static final int MAX_QUEUED = 100;
    private static final int MAX_FIELD_CHARS = 200;

    private static final List<JSONObject> QUEUE = new ArrayList<>();
    private static volatile Context appContext;

    private EntryFailureEvents() {
    }

    /** HookLog 拿到 Context 时调用：记住并补发攒下的事件。 */
    public static void attach(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        appContext = app != null ? app : context;
        flush();
    }

    /**
     * 记一条入口失效。任一字段可为空串（拿不到就不编），
     * entry/stage 至少要有其一，否则丢弃。
     *
     * @param entry          入口标识（子系统展示名或 hook 键）
     * @param stage          install（装载期）/ runtime（运行期）
     * @param category       失败分类（如 HookFailure 的类别）
     * @param expectedMethod 期望的方法/字段名（档案里写的那个）
     * @param actualMethod   实际找到的方法名（签名兜底命中时才有）
     * @param exceptionType  异常类名（不带 message，message 可能含用户数据）
     */
    public static void record(
            String entry,
            String stage,
            String category,
            String expectedMethod,
            String actualMethod,
            String exceptionType) {
        try {
            if ((entry == null || entry.isEmpty())
                    && (stage == null || stage.isEmpty())) {
                return;
            }
            JSONObject event = new JSONObject();
            event.put("entry", clip(entry));
            event.put("stage", clip(stage));
            event.put("category", clip(category));
            event.put("expectedMethod", clip(expectedMethod));
            event.put("actualMethod", clip(actualMethod));
            event.put("exceptionType", clip(exceptionType));
            event.put("at", System.currentTimeMillis());
            // 宿主版本在事件发生时就钉住：App 侧收到时抖音可能已升级，
            // 用收到时的版本会把失效记到新版头上。
            long hostCode = HostVersionProfile.activeHostCode();
            String hostName = HostVersionProfile.activeHostName();
            if (hostCode > 0) {
                event.put("douyinVersionCode", hostCode);
            }
            if (hostName != null && !hostName.isEmpty()) {
                event.put("douyinVersion", clip(hostName));
            }
            synchronized (QUEUE) {
                if (QUEUE.size() >= MAX_QUEUED) {
                    QUEUE.remove(0);
                }
                QUEUE.add(event);
            }
            flush();
        } catch (Throwable error) {
            Log.w(TAG, "失效事件记录失败", error);
        }
    }

    /** 把队列整批广播回 App；没 Context 就留着等 attach。 */
    private static void flush() {
        Context context = appContext;
        if (context == null) {
            return;
        }
        List<JSONObject> batch;
        synchronized (QUEUE) {
            if (QUEUE.isEmpty()) {
                return;
            }
            batch = new ArrayList<>(QUEUE);
            QUEUE.clear();
        }
        try {
            JSONArray array = new JSONArray();
            for (JSONObject event : batch) {
                array.put(event);
            }
            final String json = array.toString();
            SparkEvents.send(context, ACTION,
                    intent -> intent.putExtra(EXTRA_JSON, json));
        } catch (Throwable error) {
            Log.w(TAG, "失效事件广播失败", error);
        }
    }

    private static String clip(String value) {
        if (value == null) {
            return "";
        }
        return value.length() <= MAX_FIELD_CHARS
                ? value : value.substring(0, MAX_FIELD_CHARS);
    }
}
