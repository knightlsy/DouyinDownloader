package com.zz.douyin;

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
    private static final java.util.concurrent.atomic.AtomicBoolean loginHintLogged =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private static final String TAG = "DouyinSpark";

    private static final String CLS_SDK_MANAGER = "com.bytedance.ies.im.core.sdk.SDKManager";

    /** 火花数据的 ext key。整个功能的地基，抖音改了这里就全废。 */
    private static final String EXT_KEY_SPARK = "a:consecutive_chat_data";

    /** 名字 / 状态文本在广播里的长度上限，防止个别超长昵称把包撑爆。 */
    private static final int MAX_NAME = 24;
    private static final int MAX_STATE_TEXT = 16;

    /**
     * 快照 JSON 的字节上限。
     *
     * 广播走 Binder 事务（共享约 1MB 池），App 侧 SparkStore 又有 128KB
     * 落盘上限 —— 超了要么广播静默丢失、要么落盘被拒，App 列表永远不更新。
     * 会话数百个时必须截断：优先保留待续（state 2/3）和有火花的会话，
     * 无火花的普通会话先丢。截断总比整包丢失强。
     */
    private static final int MAX_SNAPSHOT_BYTES = 100 * 1024;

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
            HookLog.w(TAG, "读取链路断在 SDKManager 单例（" + CLS_SDK_MANAGER + "），宿主版本可能变了");
            return null;
        }
        Object client = SparkReflect.call(sdk, "getImSdkClient");
        if (client == null) {
            HookLog.w(TAG, "读取链路断在 getImSdkClient");
            return null;
        }
        Object service = SparkReflect.call(client, "getIIMSdkModelService");
        if (service == null) {
            HookLog.w(TAG, "读取链路断在 getIIMSdkModelService");
            return null;
        }
        Object model = SparkReflect.call(service, "getConversationListModel");
        if (model == null) {
            HookLog.w(TAG, "读取链路断在 getConversationListModel");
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
            HookLog.w(TAG, "getAllConversationSync 返回的不是 List（实际 "
                    + (raw == null ? "null" : raw.getClass().getName()) + "）");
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
     * 把读取链路每一环的成败写一遍日志。
     *
     * ## 为什么是日志而不是返回一个大 JSON
     *
     * 这条链路有五层反射（SDKManager → ImSdkClient → IIMSDkModelService →
     * ConversationListModel → 会话 List），任何一层断了都只表现为「读不到会话」。
     * 以前是拼一个诊断 JSON 再想办法运回 App（远程偏好写不进去 → 只能走广播），
     * 于是 App 侧多了一套诊断文件、多了一张自检卡，和日志页那套并列存在，
     * 用户看到的是好几处半真半假的状态。
     *
     * 现在一律写日志：断在哪一环就是日志里的哪一行，和其它日志同一条时间线，
     * 排查时不用在几个地方来回对。
     *
     * 调用方：{@link SparkRunner} 在安装时、以及每轮每次读取前各走一遍。
     */
    public static void logChain(ClassLoader loader) {
        try {
            // 第 0 环：登录状态。未登录时 IM 必然是空的，这不是 bug
            String uid = currentUserId(loader);
            if (uid == null || uid.isEmpty()) {
                // 未登录是用户状态不是 bug：进程内只提示一次，I 级。
                if (loginHintLogged.compareAndSet(false, true)) {
                    HookLog.i(TAG, "续火花链路：抖音当前未登录，登录后自动恢复");
                }
                return;
            }
            HookLog.i(TAG, "链路自检 · 已登录 uid=" + uid);

            Class<?> sdkClass = SparkReflect.findClass(CLS_SDK_MANAGER, loader);
            if (sdkClass == null) {
                HookLog.w(TAG, "链路自检断在 sdk_class：找不到 " + CLS_SDK_MANAGER);
                return;
            }

            Object sdk = SparkReflect.singleton(CLS_SDK_MANAGER, loader);
            if (sdk == null) {
                HookLog.w(TAG, "链路自检断在 sdk_instance：INSTANCE 字段为空");
                return;
            }

            Object client = SparkReflect.call(sdk, "getImSdkClient");
            if (client == null) {
                HookLog.w(TAG, "链路自检断在 im_client：getImSdkClient 返回 null");
                return;
            }

            Object service = SparkReflect.call(client, "getIIMSdkModelService");
            if (service == null) {
                HookLog.w(TAG, "链路自检断在 model_service：getIIMSdkModelService 返回 null");
                return;
            }

            Object model = SparkReflect.call(service, "getConversationListModel");
            if (model == null) {
                HookLog.w(TAG, "链路自检断在 conversation_model：getConversationListModel 返回 null");
                return;
            }

            Object raw = SparkReflect.call(model, "getAllConversationSync");
            if (!(raw instanceof List)) {
                HookLog.w(TAG, "链路自检断在 conversation_list：getAllConversationSync 返回 "
                        + (raw == null ? "null" : raw.getClass().getName()));
                return;
            }

            HookLog.i(TAG, "链路自检全通，会话列表 " + ((List<?>) raw).size() + " 个");
        } catch (Throwable t) {
            HookLog.e(TAG, "链路自检本身抛异常", t);
        }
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
        List<JSONObject> items = new ArrayList<>();
        List<Object> conversations = allConversations(loader);
        long nowSec = System.currentTimeMillis() / 1000L;
        // 自己的 uid：用来从 memberIds 里排除自己，找到「对方」是谁
        String ownerUid = currentUserId(loader);
        int failed = 0;
        for (Object conv : conversations) {
            try {
                JSONObject item = snapshotOf(conv, nowSec, loader, ownerUid);
                if (item != null) {
                    items.add(item);
                } else {
                    failed++;
                }
            } catch (Throwable t) {
                // 单个会话解析失败不能拖垮整次刷新
                failed++;
                HookLog.w(TAG, "单个会话解析失败: " + t);
            }
        }
        JSONArray array = fitSnapshot(items);
        HookLog.i(TAG, "快照构建完成：会话 " + conversations.size() + " 个，成功 "
                + array.length() + " 个，丢弃 " + failed + " 个"
                + (array.length() < items.size()
                ? "，超限截断 " + (items.size() - array.length()) + " 个" : ""));
        return array.toString();
    }

    /**
     * 把快照压进 {@link #MAX_SNAPSHOT_BYTES}。
     *
     * 按重要性排序后逐个装入：待续（state 2/3）最先，有火花的其次，
     * 其余最后；同级保持原顺序（稳定排序）。装不下的直接丢弃并计数 ——
     * 整包超限被广播/落盘拒掉时，用户看到的是永远不更新的旧列表，
     * 那比少几个无火花会话糟得多。
     */
    private static JSONArray fitSnapshot(List<JSONObject> items) {
        List<JSONObject> sorted = new ArrayList<>(items);
        sorted.sort((a, b) -> Integer.compare(snapshotPriority(a), snapshotPriority(b)));
        JSONArray array = new JSONArray();
        int bytes = 2; // "[]"
        for (JSONObject item : sorted) {
            int itemBytes = item.toString()
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 1;
            if (bytes + itemBytes > MAX_SNAPSHOT_BYTES) {
                continue;
            }
            bytes += itemBytes;
            array.put(item);
        }
        return array;
    }

    private static int snapshotPriority(JSONObject item) {
        int state = item.optInt("s", -1);
        if (state == 2 || state == 3) {
            return 0;
        }
        return item.optInt("has", 0) == 1 ? 1 : 2;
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
            // 「memberIds 拿不到或返回空」是排查方向里的第一种，必须能一眼看出来：
            // 是 getter 根本不存在（返回 null），还是返回了别的东西。
            HookLog.w(TAG, "getMemberIds 拿不到：返回 "
                    + (raw == null ? "null（getter 可能被混淆/改名）"
                    : raw.getClass().getName() + "（不是 List）"));
            return "";
        }
        List<?> members = (List<?>) raw;
        if (members.isEmpty()) {
            HookLog.w(TAG, "getMemberIds 返回空列表，对方 uid 无从取起");
            return "";
        }
        for (Object item : members) {
            String uid = item == null ? "" : item.toString();
            if (!uid.isEmpty() && !"0".equals(uid)
                    && (ownerUid == null || !uid.equals(ownerUid))) {
                return uid;
            }
        }
        // 走到这里说明成员里只有自己和占位值。把自己 uid 一起打出来，
        // 才能区分「自己 uid 拿错了」和「真的只有自己」。
        HookLog.w(TAG, "memberIds " + members.size() + " 个里没有对方（自己 uid="
                + (ownerUid == null || ownerUid.isEmpty() ? "空！" : shortId(ownerUid))
                + "），成员=" + members);
        return "";
    }

    private static boolean isAllDigits(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isDigit(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /** uid 只留后四位，日志里能对上就行。 */
    private static String shortId(String uid) {
        if (uid == null) {
            return "?";
        }
        return uid.length() <= 4 ? uid : uid.substring(uid.length() - 4);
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
        /* 一对一会话 coreInfo 里若塞的是纯数字（uid/会话号），那不是名字，
         * 不能因为非空就跳过备注/昵称查询 —— 显示优先级是备注 > 昵称 > ID。 */
        if (!isGroup && isAllDigits(name)) {
            name = "";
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
            if (peerUid.isEmpty()) {
                HookLog.w(TAG, "会话 " + conversationId + " 取不到对方 uid"
                        + "（memberIds 为空或只有自己），昵称无从查起");
            } else {
                String nickname = SparkUserBridge.resolve(loader, peerUid);
                if (nickname != null && !nickname.isEmpty()) {
                    name = nickname;
                } else {
                    // 用户正在报「会话显示数字不是昵称」—— 这一行就是答案所在。
                    HookLog.w(TAG, "会话 " + conversationId + " 对方 uid=" + peerUid
                            + " 昵称查不到（链路断/未缓存/对方注销），退回显示会话 ID 后六位");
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
            HookLog.w(TAG, "火花 JSON 解析失败，协议可能变了: " + t);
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
