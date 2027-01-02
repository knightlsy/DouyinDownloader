package com.zz.douyin;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 子系统装载健康状态：hook 侧汇总 → 广播回 App → 落盘 → 设置页展示。
 *
 * <p>此前「子系统装载成功」只看 installer 有没有抛异常，而长按/分享/评论
 * 入口内部失败都 catch 后 return，日志永远显示成功 —— 抖音更新混淆名后
 * 入口消失，用户无感知、反馈时连宿主版本都定位不了（审查条目 9）。
 *
 * <p>现在每个子系统装载后都要在这里记一条真实结果（成功/失败+原因），
 * 全部装完后 {@link #publish} 一次性广播回 App（与 HookLog 同一条已验证
 * 通道 {@link SparkEvents#send}），App 侧 {@link HookLogReceiver} 收到后
 * {@link #store} 落盘，设置页 {@link #summaryLines} 直接渲染。
 * 失败条目同时以 W 级进统一日志（W 级默认转发，不依赖日志开关）。
 */
public final class HookHealth {

    public static final String ACTION = "com.zz.douyin.HOOK_HEALTH";
    public static final String EXTRA_JSON = "json";

    private static final String TAG = "HookHealth";
    private static final String PREFS = "hook_health";
    private static final String KEY_JSON = "health_json";
    private static final int MAX_REASON_CHARS = 200;

    /**
     * name(展示名) -> [ok, reason, stage, category, expected, actual, exception, anchor]。
     * 中五项是入口失效上报的结构化字段（可为空串），anchor 是锚点分级
     * （DiagLogic.Anchor 名），LinkedHashMap 保持装载顺序。
     */
    private static final Map<String, String[]> ENTRIES = new LinkedHashMap<>();

    /** 上次已打出的汇总签名（条目状态+宿主/模块版本），同签名不重复打。 */
    private static String lastLoggedSignature;

    private HookHealth() {
    }

    /** 记一个子系统的装载结果。同名覆盖（重装时以最新为准）。 */
    public static synchronized void record(String displayName, boolean ok, String reason) {
        record(displayName, ok, reason, DiagLogic.Anchor.NOT_PROBED);
    }

    /** 带锚点分级的装载回执：唯一/未找到/不唯一/未探测。 */
    public static synchronized void record(String displayName, boolean ok, String reason,
                                           DiagLogic.Anchor anchor) {
        record(displayName, ok, reason, "install", "", "", "", "",
                anchor == null ? DiagLogic.Anchor.NOT_PROBED : anchor);
    }

    /**
     * 带结构化失效字段的装载结果：stage/category/期望方法/实际方法/
     * 异常类型随健康广播回 App，供入口失效自动上报（只传技术字段）。
     */
    public static synchronized void record(
            String displayName, boolean ok, String reason,
            String stage, String category,
            String expectedMethod, String actualMethod, String exceptionType) {
        record(displayName, ok, reason, stage, category, expectedMethod,
                actualMethod, exceptionType, DiagLogic.Anchor.NOT_PROBED);
    }

    public static synchronized void record(
            String displayName, boolean ok, String reason,
            String stage, String category,
            String expectedMethod, String actualMethod, String exceptionType,
            DiagLogic.Anchor anchor) {
        ENTRIES.put(displayName, new String[]{
                ok ? "1" : "0", reason == null ? "" : clip(reason),
                stage == null ? "" : clip(stage),
                category == null ? "" : clip(category),
                expectedMethod == null ? "" : clip(expectedMethod),
                actualMethod == null ? "" : clip(actualMethod),
                exceptionType == null ? "" : clip(exceptionType),
                (anchor == null ? DiagLogic.Anchor.NOT_PROBED : anchor).name()});
        if (!ok) {
            // W 级默认转发到 App 日志页：入口失效必须用户可见，不能等他开详细日志
            HookLog.w(TAG, "装载回执: " + displayName + " 未装载"
                    + "（" + DiagLogic.anchorOf(ENTRIES.get(displayName)[7]).label + "）"
                    + (reason == null || reason.isEmpty() ? "" : " ← " + clip(reason)));
        }
    }

    /** 全部装载结束后调用：汇总一行日志 + 广播回 App。context 可为 null（只记日志）。 */
    public static void publish(Context context, String hostVersion, String moduleVersion) {
        final String json;
        final int total;
        final int failed;
        final String signature;
        synchronized (HookHealth.class) {
            total = ENTRIES.size();
            int f = 0;
            StringBuilder sig = new StringBuilder();
            try {
                JSONObject root = new JSONObject();
                root.put("at", System.currentTimeMillis());
                root.put("host", hostVersion == null ? "" : hostVersion);
                root.put("module", moduleVersion == null ? "" : moduleVersion);
                // 结构化宿主版本（失效上报用）：展示串 host 保留兼容旧 App
                String hostName = HostVersionProfile.activeHostName();
                root.put("hostName", hostName == null ? "" : hostName);
                root.put("hostCode", HostVersionProfile.activeHostCode());
                root.put("tier", HostVersionProfile.activeTier().name());
                JSONArray array = new JSONArray();
                for (Map.Entry<String, String[]> e : ENTRIES.entrySet()) {
                    boolean ok = "1".equals(e.getValue()[0]);
                    if (!ok) f++;
                    sig.append(e.getKey()).append('=').append(ok ? '1' : '0')
                            .append(':').append(e.getValue()[1]).append(';');
                    JSONObject item = new JSONObject();
                    item.put("name", e.getKey());
                    item.put("ok", ok);
                    item.put("reason", e.getValue()[1]);
                    String[] v = e.getValue();
                    if (v.length > 6) {
                        item.put("stage", v[2]);
                        item.put("category", v[3]);
                        item.put("expectedMethod", v[4]);
                        item.put("actualMethod", v[5]);
                        item.put("exceptionType", v[6]);
                    }
                    item.put("anchor", v.length > 7 ? v[7]
                            : DiagLogic.Anchor.NOT_PROBED.name());
                    array.put(item);
                }
                root.put("entries", array);
                json = root.toString();
            } catch (Throwable error) {
                Log.w(TAG, "健康状态序列化失败", error);
                return;
            }
            failed = f;
            signature = sig.append('|').append(hostVersion)
                    .append('|').append(moduleVersion).toString();
        }
        String summary = "适配诊断: " + (total - failed) + "/" + total + " 个功能已装载"
                + (failed > 0 ? "，" + failed + " 个未装载（见设置页适配诊断）" : "")
                + " 抖音=" + hostVersion
                + " " + DiagLogic.tierExplain(HostVersionProfile.activeTier())
                + " 模块=" + moduleVersion;
        /* 汇总只打一遍：publish 在装载结束和首个 Activity 后各调一次，
         * 前一次多半拿不到 Context、宿主版本是 "?"，后一次才是带宿主
         * 版本的那条。宿主版本未知时先不打（失效条目 record 时已逐条
         * W 过，不丢信息）；状态签名没变也不重复打。广播照常每次都发，
         * App 侧落盘靠后一次带 Context 的那份。 */
        boolean hostKnown = hostVersion != null && !hostVersion.isEmpty()
                && !"?".equals(hostVersion);
        boolean shouldLog;
        synchronized (HookHealth.class) {
            shouldLog = hostKnown && !signature.equals(lastLoggedSignature);
            if (shouldLog) {
                lastLoggedSignature = signature;
            }
        }
        if (shouldLog) {
            if (failed > 0) {
                HookLog.w(TAG, summary);
            } else {
                HookLog.i(TAG, summary);
            }
        }
        if (context != null) {
            SparkEvents.send(context, ACTION, intent -> intent.putExtra(EXTRA_JSON, json));
        }
    }

    /** App 侧落盘（HookLogReceiver 调用）。只接受能解析且带 entries 的 JSON。 */
    public static void store(Context context, String json) {
        if (context == null || json == null || json.isEmpty() || json.length() > 64 * 1024) {
            return;
        }
        try {
            JSONObject root = new JSONObject(json);
            if (root.optJSONArray("entries") == null) {
                return;
            }
            // 未来时间戳不能落盘，否则之后所有正常状态都被当旧的丢弃
            if (root.optLong("at", 0L) > System.currentTimeMillis() + 5 * 60_000L) {
                return;
            }
            // 旧广播后到不能盖新状态
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            long prevAt = 0L;
            String prev = prefs.getString(KEY_JSON, null);
            if (prev != null) {
                prevAt = new JSONObject(prev).optLong("at", 0L);
            }
            if (root.optLong("at", 0L) < prevAt) {
                return;
            }
            prefs.edit().putString(KEY_JSON, json).apply();
        } catch (Throwable error) {
            Log.w(TAG, "健康状态落盘失败", error);
        }
    }

    /**
     * 设置页展示行：首行是宿主/模块版本与更新时间，其后每入口一行。
     * 从未收到过（没在抖音里跑过/旧版本）返回空列表，设置页据此显示「暂无数据」。
     */
    public static List<String> summaryLines(Context context) {
        List<String> lines = new ArrayList<>();
        if (context == null) {
            return lines;
        }
        try {
            String json = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_JSON, null);
            if (json == null) {
                return lines;
            }
            JSONObject root = new JSONObject(json);
            long at = root.optLong("at", 0L);
            String when = at > 0L
                    ? new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(at))
                    : "未知时间";
            lines.add("抖音 " + root.optString("host", "?")
                    + " · " + DiagLogic.tierExplain(
                            DiagLogic.tierOf(root.optString("tier", "")))
                    + " · 模块 " + root.optString("module", "?")
                    + " · " + when + " 检测");
            JSONArray array = root.optJSONArray("entries");
            if (array != null) {
                for (int i = 0; i < array.length(); i++) {
                    JSONObject item = array.optJSONObject(i);
                    if (item == null) continue;
                    boolean ok = item.optBoolean("ok", false);
                    String reason = item.optString("reason", "");
                    String anchorLabel = DiagLogic.anchorOf(
                            item.optString("anchor", "")).label;
                    lines.add((ok ? "✓ " : "✗ ") + item.optString("name", "?")
                            + " · " + anchorLabel
                            + (ok ? " · 已装载" : " · 未装载")
                            + (ok || reason.isEmpty() ? "" : "：" + reason));
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "健康状态读取失败", error);
        }
        return lines;
    }

    /**
     * 脱敏诊断导出文本：版本、档位、每功能锚点与装载回执。
     * 不含账号/昵称/会话/链接，原因串再过一遍 DiagLogic.redact。
     * 从未收到健康数据时也返回可读文本（说明暂无数据）。
     */
    public static String diagnosticExport(Context context) {
        String host = "";
        String module = "";
        String when = "";
        DiagLogic.Tier tier = DiagLogic.Tier.UNKNOWN;
        List<String> entryLines = new ArrayList<>();
        if (context != null) {
            try {
                String json = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .getString(KEY_JSON, null);
                if (json != null) {
                    JSONObject root = new JSONObject(json);
                    host = root.optString("host", "");
                    module = root.optString("module", "");
                    tier = DiagLogic.tierOf(root.optString("tier", ""));
                    long at = root.optLong("at", 0L);
                    when = at > 0L ? new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                            .format(new Date(at)) : "";
                    JSONArray array = root.optJSONArray("entries");
                    if (array != null) {
                        for (int i = 0; i < array.length(); i++) {
                            JSONObject item = array.optJSONObject(i);
                            if (item == null) continue;
                            boolean ok = item.optBoolean("ok", false);
                            String reason = item.optString("reason", "");
                            entryLines.add((ok ? "✓ " : "✗ ")
                                    + item.optString("name", "?")
                                    + " · " + DiagLogic.anchorOf(
                                            item.optString("anchor", "")).label
                                    + (ok ? " · 已装载" : " · 未装载")
                                    + (ok || reason.isEmpty() ? "" : "：" + reason));
                        }
                    }
                }
            } catch (Throwable error) {
                Log.w(TAG, "诊断导出读取失败", error);
            }
        }
        // 健康数据还没回来时，用 App 侧现读的抖音版本兜底档位
        if (host.isEmpty() && context != null) {
            HostVersionProfile.HostVersionInfo info =
                    HostVersionProfile.readHostVersion(context);
            if (info.known()) {
                host = (info.versionName == null ? "" : info.versionName)
                        + " (" + info.versionCode + ")";
                tier = info.tier();
            }
        }
        return DiagLogic.buildExport(host, module, tier, when, entryLines);
    }

    private static String clip(String value) {
        return value.length() <= MAX_REASON_CHARS
                ? value : value.substring(0, MAX_REASON_CHARS);
    }
}
