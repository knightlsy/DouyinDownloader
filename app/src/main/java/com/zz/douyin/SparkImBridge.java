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
     * 逐步诊断：把读取链路每一环的结果都记下来。
     *
     * ## 为什么需要它
     *
     * 这条链路有五层反射（SDKManager → ImSdkClient → IIMSDkModelService →
     * ConversationListModel → 会话 List），任何一层断了都只表现为「读不到会话」，
     * 加上 hook 跑在抖音进程里、日志进的是 logcat 而不是 App 的日志页，
     * 用户那边看到的是一片空白 —— 完全没法定位。
     *
     * 所以把每一环的成败写进远程偏好（App 能直接读），用户在设置页就能看到
     * 「卡在第几层」，不用 root、不用抓 logcat。
     *
     * @return JSON：ok 表示整条链路通；step 是断掉的那一环；其余字段是明细
     */
    public static String diagnose(ClassLoader loader) {
        JSONObject out = new JSONObject();
        try {
            // 第 0 环：登录状态。未登录时 IM 必然是空的，这不是 bug
            String uid = currentUserId(loader);
            out.put("uid", uid == null ? "" : uid);
            if (uid == null || uid.isEmpty()) {
                out.put("ok", false);
                out.put("step", "login");
                return out.toString();
            }

            Class<?> sdkClass = SparkReflect.findClass(CLS_SDK_MANAGER, loader);
            out.put("sdkClass", sdkClass != null);
            if (sdkClass == null) {
                out.put("ok", false);
                out.put("step", "sdk_class");
                return out.toString();
            }

            Object sdk = SparkReflect.singleton(CLS_SDK_MANAGER, loader);
            out.put("sdkInstance", sdk != null);
            if (sdk == null) {
                out.put("ok", false);
                out.put("step", "sdk_instance");
                return out.toString();
            }

            Object client = SparkReflect.call(sdk, "getImSdkClient");
            out.put("client", client != null);
            if (client == null) {
                out.put("ok", false);
                out.put("step", "im_client");
                return out.toString();
            }

            Object service = SparkReflect.call(client, "getIIMSdkModelService");
            out.put("service", service != null);
            if (service == null) {
                out.put("ok", false);
                out.put("step", "model_service");
                return out.toString();
            }

            Object model = SparkReflect.call(service, "getConversationListModel");
            out.put("model", model != null);
            if (model == null) {
                out.put("ok", false);
                out.put("step", "conversation_model");
                return out.toString();
            }

            Object raw = SparkReflect.call(model, "getAllConversationSync");
            out.put("listIsList", raw instanceof List);
            out.put("listSize", raw instanceof List ? ((List<?>) raw).size() : -1);
            if (!(raw instanceof List)) {
                out.put("ok", false);
                out.put("step", "conversation_list");
                return out.toString();
            }

            out.put("ok", true);
            out.put("step", "done");
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("step", "exception");
                out.put("error", t.getClass().getSimpleName() + ": " + t.getMessage());
            } catch (Throwable ignored) {
            }
        }
        return out.toString();
    }

    /**
     * 当前登录用户 ID。空串表示未登录。
     *
     * 抖音的 IM SDK 在未登录时所有读取都会返回 null —— 这种情况下不是链路坏了，
     * 而是「还没有人可聊」，UI 应该提示用户先登录而不是报错。
     */
    public static String currentUserId(ClassLoader loader) {
        try {
            Class<?> proxy = SparkReflect.findClass(
                    "com.ss.android.ugc.aweme.account.AccountProxyService", loader);
            if (proxy == null) {
                return "";
            }
            Object service = SparkReflect.callStatic(proxy, "userService", 0);
            if (service == null) {
                return "";
            }
            Object uid = SparkReflect.call(service, "getCurUserId");
            return uid instanceof String ? (String) uid : "";
        } catch (Throwable t) {
            return "";
        }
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
        // 自己的 uid：用来从 memberIds 里排除自己，找到「对方」是谁
        String ownerUid = currentUserId(loader);
        for (Object conv : conversations) {
            try {
                JSONObject item = snapshotOf(conv, nowSec, loader, ownerUid);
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

    /**
     * 从会话成员里挑出对方的 uid（个人会话就是「不是我的那个」）。
     *
     * 过滤掉空串和 "0"：抖音的 memberIds 里会出现占位值，直接拿去查昵称
     * 会查到一个空用户或者报错。
     */
    private static String peerUidOf(Object conv, String ownerUid) {
        Object raw = SparkReflect.call(conv, "getMemberIds");
        if (!(raw instanceof List)) {
            return "";
        }
        for (Object item : (List<?>) raw) {
            String uid = item == null ? "" : item.toString();
            if (!uid.isEmpty() && !"0".equals(uid)
                    && (ownerUid == null || !uid.equals(ownerUid))) {
                return uid;
            }
        }
        return "";
    }

    private static JSONObject snapshotOf(Object conv, long nowSec, ClassLoader loader, String ownerUid) {
        String conversationId = str(SparkReflect.call(conv, "getConversationId"));
        if (conversationId.isEmpty()) {
            return null;
        }

        Object coreInfo = SparkReflect.call(conv, "getCoreInfo");

        /* 群聊判定和原项目（已在抖音 41.x 实机验证）保持一致：
         * 优先 isGroupChat()，拿不到就退到 conversationType == 2。
         * 只认 isGroupChat() 的话，一旦这个 getter 在某版被混淆掉，
         * 所有群聊都会被当成个人会话 —— 群聊默认不续的规则就形同虚设，
         * 会在群里给所有人发私信。
         */
        Object typeRaw = SparkReflect.call(conv, "getConversationType");
        int conversationType = typeRaw instanceof Number ? ((Number) typeRaw).intValue() : 0;
        Object groupRaw = SparkReflect.call(conv, "isGroupChat");
        boolean isGroup = groupRaw instanceof Boolean
                ? (Boolean) groupRaw
                : conversationType == 2;

        String name = "";
        if (coreInfo != null) {
            Object n = SparkReflect.call(coreInfo, "getName");
            if (n instanceof String) {
                name = (String) n;
            }
        }
        if (name.isEmpty() && !isGroup) {
            /* 个人会话的昵称不在 coreInfo 里 —— 那个字段只有群聊才有名字。
             *
             * 所以要从 memberIds 里挑出「不是自己的那个」uid，再走 IMUserRepository
             * 查昵称（带缓存，同一个人的第二次查是内存读）。
             *
             * 没有这一层的话，列表上只能显示会话 ID 的后六位，用户根本认不出是谁 ——
             * 「选择给指定的人续」这个功能就无从谈起。
             */
            String peerUid = peerUidOf(conv, ownerUid);
            if (!peerUid.isEmpty()) {
                String nickname = SparkUserBridge.resolve(loader, peerUid);
                if (nickname != null && !nickname.isEmpty()) {
                    name = nickname;
                }
            }
        }
        if (name.isEmpty()) {
            // 昵称确实查不到（未缓存/对方注销/链路变了）时的兜底：
            // 给个短 ID 让用户至少能把两个会话区分开，而不是一整列空白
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
     * 规则和原项目（已在抖音 41.x 实机验证）严格一致：
     * 只认 `start <= now < end` 的那一段，一段都不命中就返回 null（= 当前没有生效的火花）。
     *
     * 这里**不能**退化成「取最后一段」：`flame_infos` 是按时间段发的历史记录，
     * 上一段的 state 往往还是「已燃」。取错了就会把一个已经断掉的火花显示成
     * 正在燃烧 —— 列表上的徽章是用户做决策的唯一依据，绝不能编。
     */
    private static JSONObject pickSegment(JSONArray flames, long nowSec) {
        if (flames == null || flames.length() == 0) {
            return null;
        }
        for (int i = 0; i < flames.length(); i++) {
            JSONObject seg = flames.optJSONObject(i);
            if (seg == null) {
                continue;
            }
            long start = seg.optLong("start", 0L);
            long end = seg.optLong("end", 0L);
            if (start <= nowSec && nowSec < end) {
                return seg;
            }
        }
        return null;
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
