package com.zz.douyin;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 抖音私信会话与「火花」状态的读取层。
 *
 * ## 数据从哪来
 *
 * 不是 hook，是**反射直调 IM SDK 单例**。这条链在抖音 38–41 各版本上结构一致
 * （类名和 getter 名都没被混淆，是真名）：
 *
 * ```
 * com.bytedance.ies.im.core.sdk.SDKManager.INSTANCE
 *   → getImSdkClient()
 *   → getIIMSdkModelService()
 *   → getConversationListModel()
 *   → getAllConversationSync()        → List<Conversation>
 *   → conv.getCoreInfo().getExt()     → Map<String,String>
 *   → ext["a:consecutive_chat_data"]  → 火花 JSON 字符串
 * ```
 *
 * ## 火花 JSON 长什么样（协议字段，相对稳定）
 *
 * ```json
 * {
 *   "expire_time": 1735689600,
 *   "flame_infos": [
 *     { "start": 1735000000, "end": 1735689600,
 *       "state": 1, "real_days": 12, "text": "连续聊天 12 天",
 *       "simplify_text": "12 天" }
 *   ],
 *   "consecutive_relation_info": { "type": "friend" },
 *   "biz_flame_infos": [ { "text": "..." } ]
 * }
 * ```
 *
 * `flame_infos` 是一个**分段数组**，要按 `start <= now < end` 选出当前生效的那段，
 * 不能直接取第 0 个 —— 这是官方自己按时间段发的记录，历史段也在里面。
 *
 * ## state 的含义（从实机样本归纳）
 *
 * ```
 * state >= 1  → 有火花（1 = 已燃）
 * state == 3  → 断了、进入重燃倒计时（到期就彻底消失）
 * state == 2  → 待互动（今天还没聊）
 * ```
 *
 * 注意：这里的判定是「抖音怎么说」，不是「我们觉得该不该续」。
 * 规则层拿到的永远是真实状态，绝不改写。
 */
public final class SparkImBridge {

    private static final String TAG = "DouyinSpark";

    private static final String CLS_SDK_MANAGER = "com.bytedance.ies.im.core.sdk.SDKManager";

    /** 火花数据的 ext key。整个功能的地基，抖音改了这里就全废。 */
    private static final String EXT_KEY_SPARK = "a:consecutive_chat_data";

    /** 名字 / 状态文本在广播里的长度上限，防止个别超长昵称把包撑爆。 */
    private static final int MAX_NAME = 24;
    private static final int MAX_STATE_TEXT = 16;

    private SparkImBridge() {
    }

    /**
     * 拿 ConversationListModel。
     *
     * @return 失败返回 null —— 调用方必须当成「这次拿不到」，不要重试到卡死
     */
    private static Object conversationListModel(ClassLoader loader) {
        Object sdk = SparkReflect.singleton(CLS_SDK_MANAGER, loader);
        if (sdk == null) {
            Log.w(TAG, "SDKManager 单例拿不到，宿主版本可能变了");
            return null;
        }
        Object client = SparkReflect.call(sdk, "getImSdkClient");
        if (client == null) {
            Log.w(TAG, "getImSdkClient 失败");
            return null;
        }
        Object service = SparkReflect.call(client, "getIIMSdkModelService");
        if (service == null) {
            Log.w(TAG, "getIIMSdkModelService 失败");
            return null;
        }
        Object model = SparkReflect.call(service, "getConversationListModel");
        if (model == null) {
            Log.w(TAG, "getConversationListModel 失败");
        }
        return model;
    }

    /**
     * 拉全量会话。
     *
     * @return 非 null 的 List；拿不到时返回空 List（不是 null，省得调用方到处判空）
     */
    @SuppressWarnings("unchecked")
    private static List<Object> allConversations(ClassLoader loader) {
        Object model = conversationListModel(loader);
        if (model == null) {
            return new ArrayList<>();
        }
        Object raw = SparkReflect.call(model, "getAllConversationSync");
        if (!(raw instanceof List)) {
            Log.w(TAG, "getAllConversationSync 返回的不是 List");
            return new ArrayList<>();
        }
        List<Object> out = new ArrayList<>();
        for (Object o : (List<Object>) raw) {
            if (o != null) {
                out.add(o);
            }
        }
        return out;
    }

    /**
     * 当前是否有可用的会话数据。用于判断「读到了空列表」还是「根本读不到」。
     */
    public static boolean isHostReachable(ClassLoader loader) {
        return conversationListModel(loader) != null;
    }

    /**
     * 构建精简快照，供跨进程广播传给 App。
     *
     * ## 为什么字段名都是缩写
     *
     * 广播 extra 有 16KB 硬上限（见 {@link SharedHistoryStore} 的说明）。会话
     * 几十个的时候，全名字段会把包撑爆，所以这里用单字母键。App 侧反序列化时
     * 一一对应，不追求可读性。
     *
     * @return JSON 数组字符串；读不到会话时返回空数组的字符串
     */
    public static String buildSnapshot(ClassLoader loader) {
        JSONArray array = new JSONArray();
        List<Object> conversations = allConversations(loader);
        long nowSec = System.currentTimeMillis() / 1000L;
        for (Object conv : conversations) {
            try {
                JSONObject item = snapshotOf(conv, nowSec);
                if (item != null) {
                    array.put(item);
                }
            } catch (Throwable t) {
                // 单个会话解析失败不能拖垮整次刷新
                Log.w(TAG, "单个会话解析失败: " + t);
            }
        }
        return array.toString();
    }

    private static JSONObject snapshotOf(Object conv, long nowSec) {
        String conversationId = str(SparkReflect.call(conv, "getConversationId"));
        if (conversationId.isEmpty()) {
            return null;
        }

        Object coreInfo = SparkReflect.call(conv, "getCoreInfo");

        Boolean groupFlag = SparkReflect.call(conv, "isGroupChat") instanceof Boolean
                ? (Boolean) SparkReflect.call(conv, "isGroupChat")
                : null;
        boolean isGroup = groupFlag != null && groupFlag;

        String name = "";
        if (coreInfo != null) {
            Object n = SparkReflect.call(coreInfo, "getName");
            if (n instanceof String) {
                name = (String) n;
            }
        }
        if (name.isEmpty()) {
            // 个人会话的昵称不在 coreInfo 里，需要再走 IMUserRepository；
            // 这里先给一个稳定可读的兜底，避免 UI 上出现一整列空白
            name = conversationId.length() > 6
                    ? conversationId.substring(conversationId.length() - 6)
                    : conversationId;
        }

        JSONObject out = new JSONObject();
        try {
            out.put("id", conversationId);
            out.put("n", clip(name, MAX_NAME));
            out.put("g", isGroup ? 1 : 0);

            long lastMs = 0L;
            Object t = SparkReflect.call(conv, "getLastMessageCreateTime");
            if (t instanceof Number) {
                lastMs = ((Number) t).longValue();
            }
            out.put("lm", lastMs);

            JSONObject spark = sparkOf(coreInfo, nowSec);
            if (spark != null) {
                out.put("s", spark.optInt("state", -1));
                out.put("d", spark.optInt("days", 0));
                out.put("t", clip(spark.optString("stateText"), MAX_STATE_TEXT));
                out.put("e", spark.optLong("expireTime", 0L));
                out.put("has", spark.optBoolean("hasSpark", false) ? 1 : 0);
            } else {
                out.put("s", -1);
                out.put("d", 0);
                out.put("t", "");
                out.put("e", 0L);
                out.put("has", 0);
            }
        } catch (Throwable ignored) {
            return null;
        }
        return out;
    }

    /**
     * 解析某个会话的火花状态。
     *
     * @return 没有火花数据时返回 null；有数据时返回含 state/days/stateText/expireTime/hasSpark 的对象
     */
    public static JSONObject sparkOf(Object coreInfo, long nowSec) {
        if (coreInfo == null) {
            return null;
        }
        Object extRaw = SparkReflect.call(coreInfo, "getExt");
        if (!(extRaw instanceof Map)) {
            return null;
        }
        Map<?, ?> ext = (Map<?, ?>) extRaw;
        Object sparkRaw = ext.get(EXT_KEY_SPARK);
        if (sparkRaw == null) {
            return null;
        }
        String raw = sparkRaw.toString();
        if (raw.isEmpty() || "null".equals(raw)) {
            return null;
        }

        JSONObject root;
        try {
            root = new JSONObject(raw);
        } catch (Throwable t) {
            Log.w(TAG, "火花 JSON 解析失败，协议可能变了");
            return null;
        }

        JSONObject out = new JSONObject();
        try {
            long expireTime = root.optLong("expire_time", 0L);
            out.put("expireTime", expireTime);

            JSONArray flames = root.optJSONArray("flame_infos");
            JSONObject segment = pickSegment(flames, nowSec);

            if (segment == null) {
                // 有 ext 但选不出当前段：说明火花已断或还没建立
                out.put("hasSpark", false);
                out.put("state", -1);
                out.put("days", 0);
                out.put("stateText", "");
                JSONArray biz = root.optJSONArray("biz_flame_infos");
                if (biz != null) {
                    JSONObject first = biz.optJSONObject(0);
                    if (first != null) {
                        out.put("stateText", first.optString("text", ""));
                    }
                }
                return out;
            }

            int state = segment.optInt("state", -1);
            out.put("state", state);
            out.put("hasSpark", state >= 1);
            int days = segment.optInt("real_days", 0);
            if (days <= 0) {
                days = segment.optInt("days", 0);
            }
            out.put("days", days);
            String text = segment.optString("text", "");
            if (text.isEmpty()) {
                text = segment.optString("simplify_text", "");
            }
            out.put("stateText", text);
            out.put("start", segment.optLong("start", 0L));
            out.put("end", segment.optLong("end", 0L));
            out.put("recoverDays", segment.optInt("recover_days", 0));
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 从分段数组里选当前生效的一段。
     *
     * 规则：`start <= now < end` 的第一段。都不命中的话退化为「最后一段」——
     * 抖音有时会把 end 写成 0 表示长期有效，那种情况按最后一段算。
     */
    private static JSONObject pickSegment(JSONArray flames, long nowSec) {
        if (flames == null || flames.length() == 0) {
            return null;
        }
        JSONObject last = null;
        for (int i = 0; i < flames.length(); i++) {
            JSONObject seg = flames.optJSONObject(i);
            if (seg == null) {
                continue;
            }
            last = seg;
            long start = seg.optLong("start", 0L);
            long end = seg.optLong("end", 0L);
            if (start > 0 && nowSec < start) {
                continue;
            }
            if (end > 0 && nowSec >= end) {
                continue;
            }
            return seg;
        }
        return last;
    }

    /**
     * 该会话当前是否需要续。
     *
     * 「需要续」= 有火花痕迹但今天还没聊。具体是 state 2（待互动）或 3（待重燃）。
     * 规则层还有额外门槛（最少火花天数、群聊开关等），这里只回答最基础的问题。
     */
    public static boolean needsRenewal(JSONObject spark) {
        if (spark == null) {
            return false;
        }
        int state = spark.optInt("state", -1);
        return state == 2 || state == 3;
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString();
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max);
    }
}
