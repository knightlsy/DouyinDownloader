package com.zz.douyin;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 查会话对方的昵称（移植自 douyinspark 的 ImUserBridge，Apache-2.0）。
 *
 * ## 为什么必须有它
 *
 * 个人会话的 `coreInfo.getName()` 是**空的** —— 那个字段只有群聊才有名字。
 * 没有这一层，聊天列表上显示的就只能是一串会话 ID 的后六位，用户根本认不出
 * 是谁，更谈不上「选择给指定的人续」。
 *
 * ## 链路（全部反射，抖音改版时只会退化成「没名字」，不会崩）
 *
 * ```
 * IMUserRepository（INSTANCE 或构造实例）
 *   → 找形如 (请求对象, 回调) 的方法（分四级匹配，见下）
 *   → 请求对象的 String 字段塞 uid（优先 LIZ）、Scene 枚举字段塞 CACHE_DB_NET
 *   → 回调用动态代理接（不认方法名，认「被调用了就取第一个非 null 参数」）
 *   → 从返回对象上依次试 getRemarkName / getNickname / getName ...
 * ```
 *
 * `CACHE_DB_NET` 这个 scene 是关键：它优先读本地缓存，没缓存才走网络。
 *
 * ## 四级匹配（v1.16.2 起）
 *
 * 真机日志已经证明：会话读取链路是好的（对方 uid 都拿到了），断点只在
 * 「IMUserRepository 上找不到方法」—— 原来只认
 * 「返回类型 == IMUser 且第二参数 == kotlin Function1」这一种组合，
 * 而宿主这一版的 53 个声明方法里**没有**满足这个组合的。
 *
 * 所以判定从「一个签名」改成「从严到宽四级」，命中哪一级写进日志：
 *
 * - **L1 严格**：返回类型 == IMUser 且第二参数 == Function1（原来的规则，保留）。
 * - **L2 放宽返回类型**：第二参数 == Function1，返回类型只要是个类。
 * - **L3 放宽回调签名**：第二参数是任意接口，该接口只有一个抽象方法且参数里带对象。
 * - **L4 兜底**：遍历所有 (X, 接口) 形式的方法逐个试，只在前三级全失败时跑，
 *   且整个进程只对前 {@link #L4_MAX_UIDS} 个会话试；试通就锁定那个方法复用，
 *   试满 5 个会话仍不通就彻底放弃。
 *
 * 每一级都 try/catch 兜住，全部失败才返回 null，并记一条「四级全失败」，
 * 附各级失败原因摘要。
 *
 * ## 这一版之前修过什么（都有实机参考实现对照，不是猜的）
 *
 * 1. **失败被永久缓存**（最要命的一条）。原来查不到就 `CACHE.put(uid, null)`，
 *    而 `resolve` 用 `containsKey` 判断命中 —— 于是「这次没查到」和「永远查不到」
 *    变成同一件事。原项目**根本不缓存失败**，所以它每次都重查。现在失败只记一个
 *    带时效的戳，到期自动重查。
 * 2. **链路构建失败永久熔断**。原来 `broken` 一旦置位，本次运行再不尝试。现在是冷却后重试。
 * 3. **仓库实例只试一个**。INSTANCE 和无参构造两个都收下。
 * 4. **回调超时 3 秒偏短**。原项目 ImUserToolBridge 用的是 5 秒，这里取 5 秒。
 *
 * ## 诊断怎么看得见
 *
 * 每一步的结果都写 {@link HookLog}（hook 侧日志经广播进 App 的日志页）。
 * L1 判定失败时会把 IMUserRepository 的**类信息**和**全部声明方法的签名**
 * 分片打到日志（W 级，后台线程发，避免撞上 HookLog 每秒 20 条的限流），
 * 这样下一轮真机日志就能直接看到宿主实际长什么样，不用再加一轮诊断。
 */
final class SparkUserBridge {

    private static final String TAG = "DouyinSpark";

    private static final String CLS_REPO = "com.ss.android.ugc.aweme.im.sdk.core.IMUserRepository";
    private static final String CLS_IM_USER = "com.ss.android.ugc.aweme.im.service.model.IMUser";
    private static final String CLS_FUNCTION1 = "kotlin.jvm.functions.Function1";

    /** 请求对象里装 uid 的字段名（混淆后的短名，跨版本可能变，所以只作为排序优先级）。 */
    private static final String UID_FIELD_PREFERRED = "LIZ";
    private static final String SCENE_CACHE_DB_NET = "CACHE_DB_NET";

    /**
     * 从查回来的对象上读名字时依次试的 getter。
     *
     * 备注排最前：用户自己起的备注比对方昵称更好认。后面几个是 L2/L3/L4 拿到
     * 「不知道是不是 IMUser」的对象时的候选 —— 不按类型判断，只看谁的返回值非空。
     */
    private static final String[] NAME_GETTERS = {
            "getRemarkName", "getNickname", "getNickName", "getName", "getDisplayName"
    };

    /** getter 被混淆时退到同名字段（Kotlin 属性的 backing field 与 getter 同根）。 */
    private static final String[] NAME_FIELDS = {
            "remarkName", "nickname", "nickName", "name", "displayName"
    };

    /** 结果是包装对象时，往里钻一层的零参方法。 */
    private static final String[] UNWRAP_METHODS = {
            "getUser", "getImUser", "getUserInfo", "getData"
    };

    private static final String[] LEVEL_NAMES = {"", "严格", "放宽返回类型", "放宽回调签名", "兜底探测"};

    /**
     * 单次回调最多等多久。
     *
     * 原项目两个实现不一致：ImBridge 用 3 秒、ImUserToolBridge 用 5 秒。这里取 5 秒 ——
     * CACHE_DB_NET 冷启动第一次查要落网络，3 秒在弱网下经常不够。**这是有意的偏离，
     * 不是照抄**，并且有 {@link #RESOLVE_BUDGET_MS} 兜底，不会让一次查询无限拖下去。
     */
    private static final long CALLBACK_TIMEOUT_SEC = 5L;

    /**
     * L1~L3 一次 resolve 的总预算。
     *
     * 每一格都可能等满一次回调超时，不设上限的话链路一断就是几十秒，
     * 会把读会话那一轮活活拖死。
     */
    private static final long RESOLVE_BUDGET_MS = 6_000L;

    /** L4 一次探测的总预算（单次 resolve）。 */
    private static final long L4_BUDGET_MS = 3_000L;

    /** L4 探测单个方法时最多等回调多久。远小于正式查询：这一级是在「试」，不是在「查」。 */
    private static final long L4_PROBE_WAIT_MS = 1_000L;

    /** L4 整个进程最多对几个会话试。 */
    private static final int L4_MAX_UIDS = 5;

    /** 查失败后的重查冷却。够短（能自愈），也够长（不会每轮都重踩一遍超时）。 */
    private static final long NEGATIVE_TTL_MS = 30_000L;

    /** 链路构建失败后的重试冷却。 */
    private static final long BROKEN_RETRY_MS = 60_000L;

    /** 签名 dump 的冷却：同一份结构不用每分钟刷一遍。 */
    private static final long DUMP_COOLDOWN_MS = 300_000L;

    /** 一条签名日志的正文上限。HookLog 会截到 500 字符，这里留出前缀余量。 */
    private static final int DUMP_CHUNK_CHARS = 420;

    /** 每发多少条签名日志歇一下，避开 HookLog 每秒 20 条的限流。 */
    private static final int DUMP_GROUP = 10;
    private static final long DUMP_GROUP_PAUSE_MS = 1_100L;

    private static final int MAX_CACHE = 128;

    private static final Object LOCK = new Object();

    /** uid → 昵称。**只放成功的结果**，失败不进这张表。 */
    private static final Map<String, String> CACHE = new LinkedHashMap<String, String>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > MAX_CACHE;
        }
    };

    /** uid → 上次查失败的时间戳。到期（{@link #NEGATIVE_TTL_MS}）就允许重查。 */
    private static final Map<String, Long> MISS_AT = new LinkedHashMap<String, Long>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > MAX_CACHE;
        }
    };

    /**
     * 上次查通的组合（计划 + 仓库序号 + uid 字段名）。
     *
     * 没有它时每个会话都要从第一个组合试起：错误组合每次都要等满回调超时，
     * 23 个会话就是 23 次重复踩坑，预算还可能在轮到正确组合前耗尽。
     * 锁定后后续会话第一发就打正确组合。
     */
    private static volatile Winner winner;

    /** 最近一次链路构建的结构信息，logChain 直接读它，不用为了诊断再构建一遍。 */
    private static volatile String buildSummary = "尚未构建";

    private static volatile Handles handles;
    /** 上次构建失败的时间戳；0 表示没失败过。 */
    private static volatile long brokenAt;

    /** L4 已经对几个会话试过。 */
    private static volatile int l4TriedUids;
    /** L4 试满 {@link #L4_MAX_UIDS} 个会话仍不通，本次运行彻底放弃。 */
    private static volatile boolean l4Abandoned;
    /** L4 试通的方法：后续会话直接复用，不再遍历。 */
    private static volatile Plan l4Winner;

    /** 上次签名 dump 的时间戳。 */
    private static volatile long lastDumpAt;

    /** Builder 构造日志只发一次，planOf 对每个方法都会走到这里。 */
    private static volatile boolean builderLogged;

    private SparkUserBridge() {
    }

    /**
     * 批量查昵称。
     *
     * @return uid → 昵称（查不到的不放进 map）。永远不返回 null
     */
    static Map<String, String> prefetch(ClassLoader loader, Collection<String> uids) {
        Map<String, String> out = new LinkedHashMap<>();
        if (uids == null || uids.isEmpty()) {
            return out;
        }
        for (String uid : new LinkedHashSet<>(uids)) {
            if (uid == null || uid.isEmpty()) {
                continue;
            }
            String name = resolve(loader, uid);
            if (name != null && !name.isEmpty()) {
                out.put(uid, name);
            }
        }
        return out;
    }

    /** 单个查询，带缓存。查不到返回 null。 */
    static String resolve(ClassLoader loader, String uid) {
        if (uid == null || uid.isEmpty()) {
            return null;
        }
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            String hit = CACHE.get(uid);
            if (hit != null && !hit.isEmpty()) {
                return hit;
            }
            Long missAt = MISS_AT.get(uid);
            if (missAt != null && now - missAt < NEGATIVE_TTL_MS) {
                HookLog.d(TAG, "昵称 " + shortId(uid) + " 命中失败缓存（"
                        + (now - missAt) + "ms 前查失败，冷却中）");
                return null;
            }
        }

        Handles h = handles(loader);
        if (h == null) {
            recordMiss(uid);
            HookLog.w(TAG, "昵称查不了 uid=" + shortId(uid)
                    + "：链路没构建成功（原因见「昵称链路构建失败」那行）");
            return null;
        }

        StringBuilder why = new StringBuilder();
        String name = null;
        int hitLevel = 0;

        Winner w = winner;
        if (w != null && w.repoIndex < h.repositories.size()) {
            Stat stat = new Stat();
            String tag = "昵称 锁定组合 " + shortId(uid) + " " + w.plan.method.getName()
                    + "/" + (w.uidFieldName == null ? "直传uid" : w.uidFieldName);
            name = attempt(w.plan, h.repositories.get(w.repoIndex), uid, w.uidField,
                    CALLBACK_TIMEOUT_SEC * 1000L, tag, stat);
            if (name != null) {
                hitLevel = Math.max(1, w.plan.level);
            } else {
                // 锁定组合这次没通（可能只是这个人没缓存），不解锁，继续走四级
                why.append("锁定组合 ").append(stat.summary()).append("；");
            }
        }

        long deadline = System.currentTimeMillis() + RESOLVE_BUDGET_MS;
        for (int level = 1; level <= 3 && name == null; level++) {
            List<Plan> plans = h.plans(level);
            if (plans.isEmpty()) {
                why.append('L').append(level).append(" 无候选（")
                        .append(h.why(level)).append("）；");
                continue;
            }
            try {
                Stat stat = new Stat();
                name = fetchPlans(h, plans, uid, deadline, stat, CALLBACK_TIMEOUT_SEC * 1000L, level);
                if (name != null) {
                    hitLevel = level;
                } else {
                    why.append('L').append(level).append(' ').append(stat.summary()).append("；");
                }
            } catch (Throwable t) {
                // 任何一级抛异常都只记一句，继续下一级
                why.append('L').append(level).append(" 抛异常 ").append(t).append("；");
            }
        }

        if (name == null) {
            try {
                name = tryLevel4(h, uid, why);
                if (name != null) {
                    hitLevel = 4;
                }
            } catch (Throwable t) {
                why.append("L4 抛异常 ").append(t).append("；");
            }
        }

        if (name != null && !name.isEmpty()) {
            synchronized (LOCK) {
                CACHE.put(uid, name);
                MISS_AT.remove(uid);
            }
            HookLog.i(TAG, "昵称 " + shortId(uid) + " 命中 L" + hitLevel
                    + "（" + LEVEL_NAMES[hitLevel] + "）");
            return name;
        }

        // 预算耗尽型失败不是「查过且没有」，不记 30 秒负缓存，刷新立刻能重查
        if (why.indexOf("预算耗尽") < 0) {
            recordMiss(uid);
        }
        HookLog.wMust(TAG, "昵称 uid=" + shortId(uid) + " 四级全失败 · " + why
                + "（" + (NEGATIVE_TTL_MS / 1000) + " 秒后重查）");
        return null;
    }

    private static void recordMiss(String uid) {
        synchronized (LOCK) {
            MISS_AT.put(uid, System.currentTimeMillis());
        }
    }

    /** 清缓存。宿主切换账号时用。 */
    static void resetCache() {
        synchronized (LOCK) {
            CACHE.clear();
            MISS_AT.clear();
        }
        handles = null;
        brokenAt = 0L;
        buildSummary = "尚未构建";
        l4TriedUids = 0;
        l4Abandoned = false;
        l4Winner = null;
        winner = null;
        lastDumpAt = 0L;
    }

    /**
     * 把链路结构写一行日志。
     *
     * 纯反射、构建一次就缓存，不等任何回调 —— 所以可以放心在 onResume 里按
     * 30 秒节流跑。它回答的是「链路长什么样」，至于「这次查没查到」看
     * {@link #resolve} 里那些日志。
     */
    static void logChain(ClassLoader loader) {
        try {
            handles(loader);
            HookLog.i(TAG, "昵称链路 · " + buildSummary);
        } catch (Throwable t) {
            HookLog.e(TAG, "昵称链路自检抛异常", t);
        }
    }

    // ── 内部：构建 ──

    private static Handles handles(ClassLoader loader) {
        Handles h = handles;
        if (h != null && !(h.instanceMissing
                && System.currentTimeMillis() - h.builtAt > BROKEN_RETRY_MS)) {
            return h;
        }
        long now = System.currentTimeMillis();
        if (brokenAt > 0 && now - brokenAt < BROKEN_RETRY_MS) {
            return null;
        }
        synchronized (LOCK) {
            if (handles != null && !(handles.instanceMissing
                    && System.currentTimeMillis() - handles.builtAt > BROKEN_RETRY_MS)) {
                return handles;
            }
            now = System.currentTimeMillis();
            if (brokenAt > 0 && now - brokenAt < BROKEN_RETRY_MS) {
                return null;
            }
            Handles built = build(loader);
            if (built == null) {
                brokenAt = System.currentTimeMillis();
                HookLog.w(TAG, "昵称链路构建失败，" + (BROKEN_RETRY_MS / 1000)
                        + " 秒后重试 · " + buildSummary);
                return null;
            }
            brokenAt = 0L;
            handles = built;
            HookLog.i(TAG, "昵称链路构建成功 · " + buildSummary);
            return built;
        }
    }

    private static Handles build(ClassLoader loader) {
        try {
            Class<?> repoClass = SparkReflect.findClass(CLS_REPO, loader);
            if (repoClass == null) {
                buildSummary = "找不到 " + CLS_REPO;
                return null;
            }

            /* 两个实例来源都收下，和原项目一致（它的 buildList 里两句各 add 一次）：
             * 有的版本 INSTANCE 还没初始化完，用它查会一直返回 null；
             * 多一个构造出来的实例就多一条能查通的路径。
             */
            List<Object> repositories = new ArrayList<>();
            // 实例来源逐项记诊断：类在不在、单例字段叫什么、构造为何失败，
            // 三种失败分开写，下一轮日志一屏分诊，不再一句「都不行」。
            StringBuilder instDiag = new StringBuilder();
            Object instance = SparkReflect.singletonOf(repoClass);
            if (instance != null) {
                repositories.add(instance);
                instDiag.append("单例=拿到");
            } else {
                instDiag.append("单例=无（INSTANCE字段")
                        .append(hasField(repoClass, "INSTANCE") ? "在但值空" : "不在")
                        .append("，自类型静态字段=").append(selfFieldNames(repoClass)).append("）");
            }
            boolean hasCtor = false;
            String ctorWhy;
            try {
                Constructor<?> ctor = repoClass.getDeclaredConstructor();
                ctor.setAccessible(true);
                Object fresh = ctor.newInstance();
                if (fresh != null) {
                    repositories.add(fresh);
                    hasCtor = true;
                }
                ctorWhy = fresh == null ? "构造返回 null" : "构造=拿到";
            } catch (Throwable t) {
                ctorWhy = "构造失败=" + t.getClass().getSimpleName();
            }
            instDiag.append("，").append(ctorWhy);
            if (repositories.isEmpty()) {
                // 拿不到实例不等于查不了：样本里 getUser 等查询方法本身是
                // static，attempt 对静态方法传 null 接收者即可。放一个 null
                // 占位继续构建，非静态计划会在 attempt 里抛异常被逐个跳过。
                boolean hasStatic = false;
                for (Method m : repoClass.getDeclaredMethods()) {
                    if (Modifier.isStatic(m.getModifiers()) && m.getParameterTypes().length == 2) {
                        hasStatic = true;
                        break;
                    }
                }
                if (!hasStatic) {
                    buildSummary = "拿不到 IMUserRepository 实例且无静态查询方法 · " + instDiag;
                    return null;
                }
                repositories.add(null);
                instDiag.append("，无实例走静态方法");
            }
            HookLog.i(TAG, "昵称实例来源 · " + instDiag);

            Class<?> imUser = SparkReflect.findClass(CLS_IM_USER, loader);
            Class<?> function1 = SparkReflect.findClass(CLS_FUNCTION1, loader);

            List<Method> all = new ArrayList<>(Arrays.asList(repoClass.getDeclaredMethods()));
            // 排序只为让日志和各级候选的顺序稳定，两次真机日志能直接对比
            all.sort(Comparator.comparing(Method::getName)
                    .thenComparing(m -> Arrays.toString(m.getParameterTypes())));

            Set<Method> taken = Collections.newSetFromMap(new IdentityHashMap<Method, Boolean>());
            StringBuilder why1 = new StringBuilder();
            StringBuilder why2 = new StringBuilder();
            StringBuilder why3 = new StringBuilder();
            StringBuilder why4 = new StringBuilder();

            /* ── L0 明文方法名：getUser ──
             *
             * 真机 dump 出来抖音这一版把 53 个方法里绝大部分混淆成了 LIZ/LIZJ/LJII 这种
             * 短名，但 getUser(UserRequestParam, Function1) → IMUser 和 deleteUserByUid
             * 这两个是**明文**。既然它大方地留了名字，就直接认名字 —— 比靠签名形状去猜
             * 稳得多，也不会因为别的类也符合形状而误命中。
             *
             * 排在所有级别前面：命中就一步到位，不用走后面那三级。
             */
            List<Plan> l0 = new ArrayList<>();
            for (Method m : all) {
                if (!"getUser".equals(m.getName())) {
                    continue;
                }
                StringBuilder l0Why = new StringBuilder();
                Plan plan = planOf(m, 0, function1, l0Why);
                if (plan != null) {
                    l0.add(plan);
                    taken.add(m);
                } else {
                    // 明文 getUser 在却建不了计划：原因必须出声。第三轮真机
                    // 就是栽在这里——UserRequestParam 没有声明构造器，
                    // planOf 静默返回 null，L0/L1 全是 0 还看不出为什么。
                    HookLog.wMust(TAG, "昵称链路 · 明文 getUser 在但计划构建失败："
                            + l0Why);
                }
            }
            if (!l0.isEmpty()) {
                // 明文 getUser 排最优先，但绝不短路后面的四级：以前真正查通的
                // 是 L3，L0 一旦命中就切断 L3、且 Handles 里塞 null 会让
                // resolve 在 level=2 时 NPE 丢会话。getUser 查不通必须有兜底。
                HookLog.i(TAG, "昵称链路 · 明文方法 getUser 命中 " + l0.size()
                        + " 个，排最优先，四级兜底照常构建");
            }

            // ── L1 严格：返回 IMUser + 第二参数 Function1（原来的规则） ──
            List<Plan> l1 = new ArrayList<>(l0);
            for (Method m : all) {
                Class<?>[] types = m.getParameterTypes();
                if (types.length == 2
                        && CLS_IM_USER.equals(m.getReturnType().getName())
                        && CLS_FUNCTION1.equals(types[1].getName())) {
                    Plan plan = planOf(m, 1, function1, why1);
                    if (plan != null) {
                        l1.add(plan);
                        taken.add(m);
                    }
                }
            }
            if (l1.isEmpty()) {
                // 判定失败的那个分支：把类信息和全部声明方法的签名打到日志，
                // 下一轮真机日志就能看到宿主实际长什么样。
                dumpSignatures(repoClass, all, repositories, imUser, function1);
            }

            // ── L2 放宽返回类型：第二参数仍是 Function1，返回类型只要是个类 ──
            List<Plan> l2 = new ArrayList<>();
            for (Method m : all) {
                if (taken.contains(m)) {
                    continue;
                }
                Class<?>[] types = m.getParameterTypes();
                if (types.length != 2 || !CLS_FUNCTION1.equals(types[1].getName())) {
                    continue;
                }
                Class<?> ret = m.getReturnType();
                if (ret.isPrimitive() || ret == void.class) {
                    why2.append(m.getName()).append(" 返回 ").append(ret.getName()).append("；");
                    continue;
                }
                Plan plan = planOf(m, 2, function1, why2);
                if (plan != null) {
                    l2.add(plan);
                    taken.add(m);
                }
            }

            // ── L3 放宽回调签名：第二参数是任意「单抽象方法且带对象参数」的接口 ──
            List<Plan> l3 = new ArrayList<>();
            for (Method m : all) {
                if (taken.contains(m)) {
                    continue;
                }
                Class<?>[] types = m.getParameterTypes();
                if (types.length != 2) {
                    continue;
                }
                Class<?> callback = types[1];
                if (!callback.isInterface()) {
                    continue;
                }
                if (CLS_FUNCTION1.equals(callback.getName())) {
                    // 已经被 L2 覆盖，不重复
                    continue;
                }
                if (!looksLikeCallback(callback)) {
                    why3.append(m.getName()).append(" 的第二参数 ")
                            .append(callback.getName()).append(" 不像回调；");
                    continue;
                }
                Plan plan = planOf(m, 3, callback, why3);
                if (plan != null) {
                    l3.add(plan);
                    taken.add(m);
                }
            }

            // ── L4 兜底候选：所有 (X, 接口) 形式、还没被前三级收走的方法 ──
            List<Method> l4 = new ArrayList<>();
            int notTwoArgs = 0;
            for (Method m : all) {
                if (taken.contains(m)) {
                    continue;
                }
                Class<?>[] types = m.getParameterTypes();
                if (types.length != 2) {
                    notTwoArgs++;
                    continue;
                }
                if (!types[1].isInterface()) {
                    why4.append(m.getName()).append(" 第二参数 ").append(types[1].getName())
                            .append(" 不是接口，没法用代理；");
                    continue;
                }
                if (Collection.class.isAssignableFrom(types[1])
                        || Map.class.isAssignableFrom(types[1])) {
                    // LJFF(String, List) 这种第二参数是集合不是回调，
                    // 直传 uid 只会抛异常，还白吃 L4 预算排在最前面。
                    continue;
                }
                if (m.getName().startsWith("delete")) {
                    continue;
                }
                l4.add(m);
            }
            if (notTwoArgs > 0) {
                why4.append("另有 ").append(notTwoArgs).append(" 个方法参数个数不是 2，")
                        .append("没法用（请求, 回调）调用；");
            }

            StringBuilder sb = new StringBuilder();
            sb.append("仓库实例 ").append(repositories.size()).append(" 个（单例=")
                    .append(instance != null).append(" 构造=").append(hasCtor)
                    .append("），声明方法 ").append(all.size())
                    .append(" 个 · L1=").append(l1.size())
                    .append(" L2=").append(l2.size())
                    .append(" L3=").append(l3.size())
                    .append(" L4候选=").append(l4.size())
                    .append("，IMUser=").append(imUser == null ? "没找到" : "找到")
                    .append(" Function1=").append(function1 == null ? "没找到" : "找到");
            Plan sample = firstNonEmpty(l1, l2, l3);
            if (sample != null) {
                sb.append("，请求对象 ").append(sample.requestClass == null
                        ? "直接吃 uid" : sample.requestClass.getName())
                        .append("（uid 字段 ").append(sample.uidFields.size()).append(" 个）");
            }
            buildSummary = sb.toString();

            buildSummary = "L0明文=" + l0.size() + " · " + sb.toString();
            return new Handles(repositories, l1, l2, l3, l4,
                    why1.toString(), why2.toString(), why3.toString(), why4.toString(),
                    instance == null);
        } catch (Throwable t) {
            buildSummary = "构建抛异常 " + t;
            HookLog.e(TAG, "构建昵称查询链路失败", t);
            return null;
        }
    }

    private static boolean hasField(Class<?> c, String name) {
        try {
            c.getDeclaredField(name);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 自类型静态字段名清单（单例字段被混淆改名时日志里能直接看到新名）。 */
    private static String selfFieldNames(Class<?> c) {
        StringBuilder sb = new StringBuilder();
        for (Field f : c.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) && f.getType() == c) {
                if (sb.length() > 0) {
                    sb.append('/');
                }
                sb.append(f.getName());
            }
        }
        return sb.length() == 0 ? "无" : sb.toString();
    }

    private static Plan firstNonEmpty(List<Plan> a, List<Plan> b, List<Plan> c) {
        if (!a.isEmpty()) {
            return a.get(0);
        }
        if (!b.isEmpty()) {
            return b.get(0);
        }
        return c.isEmpty() ? null : c.get(0);
    }

    /**
     * 把一个方法变成可调用的计划；不可用时返回 null 并把原因追加到 {@code why}。
     *
     * 第一参数有两种吃法：
     * - String / CharSequence：直接把 uid 当参数传进去（不构造请求对象）；
     * - 普通类：无参构造 + String 字段塞 uid（优先 LIZ）+ 枚举字段塞 CACHE_DB_NET。
     */
    private static Plan planOf(Method method, int level, Class<?> callbackType, StringBuilder why) {
        Class<?>[] types = method.getParameterTypes();
        if (types.length != 2) {
            why.append(method.getName()).append(" 参数个数 ").append(types.length).append("；");
            return null;
        }
        // 回调代理必须实现方法实际声明的第二参数类型：按类名找的 Function1
        // 若与宿主类加载器不一致，代理传进去直接 argument type mismatch。
        if (types[1].isInterface()) {
            callbackType = types[1];
        }
        if (callbackType == null) {
            why.append(method.getName()).append(" 的回调接口类没找到；");
            return null;
        }
        Class<?> first = types[0];
        if (first == String.class || first == CharSequence.class) {
            return new Plan(level, method, callbackType, null, Collections.<Field>emptyList(), null);
        }
        if (first.isPrimitive() || first.isArray() || first.isInterface()) {
            why.append(method.getName()).append(" 的第一参数 ").append(first.getName())
                    .append(" 不是可构造的请求对象；");
            return null;
        }
        boolean hasCtor = true;
        try {
            Constructor<?> ctor = first.getDeclaredConstructor();
            ctor.setAccessible(true);
        } catch (Throwable t) {
            hasCtor = false;
        }
        if (!hasCtor) {
            /* UserRequestParam 这一类请求对象没有声明构造器：41.7.0 样本
             * dex 核过，类里只有字段、零方法，Builder.<init> 是裸分配
             * （new-instance 后直接调 Object.<init>）再逐字段填默认值
             * （source=""、scene=CACHE_DB_NET、LJII=true、时间戳）。
             * 反射 getDeclaredConstructor 必然失败，于是所有
             * (UserRequestParam, Function1) 方法的计划全被拒，L0/L1=0。
             * 正道是走它自己的 Builder：setUid/setScene 都是明文。 */
            Plan viaBuilder = planViaBuilder(method, level, callbackType, first, why);
            if (viaBuilder != null) {
                return viaBuilder;
            }
            why.append(method.getName()).append(" 的请求对象 ").append(first.getName())
                    .append(" 没有无参构造也没有可用 Builder；");
            return null;
        }
        List<Field> uidFields = new ArrayList<>();
        Field sceneField = null;
        for (Field f : allFields(first)) {
            if (f.getType() == String.class) {
                uidFields.add(f);
            } else if (sceneField == null && f.getType().isEnum()
                    && hasEnum(f.getType(), SCENE_CACHE_DB_NET)) {
                sceneField = f;
            }
        }
        if (uidFields.isEmpty()) {
            why.append(method.getName()).append(" 的请求对象 ").append(first.getName())
                    .append(" 上没有 String 字段可装 uid；");
            return null;
        }
        // LIZ 排最前：它是原实现验证过的 uid 槽位，其他 String 字段是兜底尝试
        uidFields.sort((a, b) -> {
            boolean pa = UID_FIELD_PREFERRED.equals(a.getName());
            boolean pb = UID_FIELD_PREFERRED.equals(b.getName());
            return pa == pb ? 0 : (pa ? -1 : 1);
        });
        return new Plan(level, method, callbackType, first, uidFields, sceneField);
    }

    /**
     * 请求对象没有无参构造时，找它的 Builder 构造计划。
     *
     * 认结构不认混淆名：嵌套类里找「无参构造 + build() 返回请求类型 +
     * setUid(String)」的那个。setScene(枚举) 有就用，没有就退回字段填 scene。
     */
    private static Plan planViaBuilder(Method method, int level, Class<?> callbackType,
                                       Class<?> first, StringBuilder why) {
        List<Class<?>> candidates = new ArrayList<>();
        try {
            candidates.addAll(Arrays.asList(first.getDeclaredClasses()));
        } catch (Throwable ignored) {
        }
        try {
            candidates.add(Class.forName(first.getName() + "$Builder", false,
                    first.getClassLoader()));
        } catch (Throwable ignored) {
        }
        for (Class<?> builder : candidates) {
            try {
                Constructor<?> ctor = builder.getDeclaredConstructor();
                ctor.setAccessible(true);
                Method build = null;
                Method setUid = null;
                Method setScene = null;
                for (Method bm : builder.getDeclaredMethods()) {
                    Class<?>[] bp = bm.getParameterTypes();
                    if ("build".equals(bm.getName()) && bp.length == 0
                            && first.isAssignableFrom(bm.getReturnType())) {
                        build = bm;
                    } else if ("setUid".equals(bm.getName()) && bp.length == 1
                            && bp[0] == String.class) {
                        setUid = bm;
                    } else if ("setScene".equals(bm.getName()) && bp.length == 1
                            && bp[0].isEnum() && hasEnum(bp[0], SCENE_CACHE_DB_NET)) {
                        setScene = bm;
                    }
                }
                if (build == null || setUid == null) {
                    continue;
                }
                build.setAccessible(true);
                setUid.setAccessible(true);
                if (setScene != null) {
                    setScene.setAccessible(true);
                }
                Field sceneField = null;
                if (setScene == null) {
                    for (Field f : allFields(first)) {
                        if (f.getType().isEnum() && hasEnum(f.getType(), SCENE_CACHE_DB_NET)) {
                            sceneField = f;
                            break;
                        }
                    }
                }
                if (!builderLogged) {
                    builderLogged = true;
                    HookLog.i(TAG, "昵称链路 · 请求对象 " + first.getSimpleName()
                            + " 走 Builder 构造（setUid 明文，scene="
                            + (setScene != null ? "setScene" : "字段") + "）");
                }
                return new Plan(level, method, callbackType, first,
                        Collections.<Field>emptyList(), sceneField,
                        builder, setUid, setScene, build);
            } catch (Throwable t) {
                why.append("Builder ").append(builder.getName()).append(" 不可用：")
                        .append(rootCause(t)).append("；");
            }
        }
        return null;
    }

    /** InvocationTargetException 只记包装层没用，unwrap 到根因类名+消息。 */
    private static String rootCause(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        String msg = cur.getMessage();
        return cur.getClass().getSimpleName()
                + (msg == null || msg.isEmpty() ? "" : ": " + msg);
    }

    /** 接口是不是「只有一个抽象方法，且那个方法的参数里带对象」—— 很像回调。 */
    private static boolean looksLikeCallback(Class<?> iface) {
        int abstractCount = 0;
        for (Method m : iface.getDeclaredMethods()) {
            int mod = m.getModifiers();
            if (Modifier.isStatic(mod) || m.isSynthetic() || !Modifier.isAbstract(mod)) {
                continue;
            }
            abstractCount++;
            boolean hasObjectParam = false;
            for (Class<?> p : m.getParameterTypes()) {
                if (!p.isPrimitive()) {
                    hasObjectParam = true;
                    break;
                }
            }
            if (!hasObjectParam) {
                return false;
            }
        }
        return abstractCount == 1;
    }

    // ── 内部：查询 ──

    private static String fetchPlans(Handles h, List<Plan> plans, String uid, long deadline,
                                     Stat stat, long waitCapMs, int level) {
        // 组合总数先算出来分预算：错误组合等满一次回调超时（5 秒）就会把
        // 6 秒总预算吃光，正确组合排在后面永远轮不到 —— 这是「全员数字 ID」
        // 的一条现行路径。均分后每个组合至少有机会被试到，查通的组合会被
        // 锁定（winner），后续会话直接打它，不再均分。
        int combosLeft = 0;
        for (Plan plan : plans) {
            combosLeft += h.repositories.size() * uidFieldsOf(plan).size();
        }
        for (Plan plan : plans) {
            // field 外层、repository 内层：(INSTANCE,LIZ)、(构造,LIZ) 成为
            // 前两个 attempt，正确仓库不会被错误仓库的全部字段挡在预算外。
            for (Field uidField : uidFieldsOf(plan)) {
                for (int repoIndex = 0; repoIndex < h.repositories.size(); repoIndex++) {
                    Object repository = h.repositories.get(repoIndex);
                    long remain = deadline - System.currentTimeMillis();
                    if (remain <= 0) {
                        stat.budgetExhausted = true;
                        return null;
                    }
                    long share = combosLeft > 0 ? remain / combosLeft : remain;
                    // 探索阶段单 attempt 上限 1500ms：同步空结果也要等回调后，
                    // 错误组合不能个个等满 5 秒；锁定 winner 后恢复 5 秒。
                    long cap = level == 4 ? waitCapMs : Math.min(waitCapMs, 1_500L);
                    long wait = Math.min(cap, Math.max(700L, share));
                    wait = Math.min(wait, remain);
                    combosLeft--;
                    String tag = "昵称 L" + level + " " + shortId(uid) + " "
                            + plan.method.getName() + "/"
                            + (uidField == null ? "直传uid" : uidField.getName());
                    String name = attempt(plan, repository, uid, uidField, wait, tag, stat);
                    if (name != null) {
                        winner = new Winner(plan, repoIndex, uidField);
                        return name;
                    }
                }
            }
        }
        return null;
    }

    /** 第一参数直接吃 uid 的计划没有 uid 字段，用一个 null 占位保证循环至少跑一次。 */
    private static List<Field> uidFieldsOf(Plan plan) {
        return plan.uidFields.isEmpty()
                ? Collections.<Field>singletonList(null)
                : plan.uidFields;
    }

    private static String attempt(Plan plan, Object repository, String uid, Field uidField,
                                  long waitMs, String tag, Stat stat) {
        stat.tried++;
        Object[] args = new Object[2];

        if (plan.requestClass == null) {
            args[0] = uid;
        } else if (plan.builderClass != null) {
            try {
                Constructor<?> bctor = plan.builderClass.getDeclaredConstructor();
                bctor.setAccessible(true);
                Object builder = bctor.newInstance();
                plan.builderSetUid.invoke(builder, uid);
                if (plan.builderSetScene != null) {
                    Object scene = enumOf(plan.builderSetScene.getParameterTypes()[0],
                            SCENE_CACHE_DB_NET);
                    if (scene != null) {
                        plan.builderSetScene.invoke(builder, scene);
                    }
                }
                Object request = plan.builderBuild.invoke(builder);
                if (request == null) {
                    stat.unusable++;
                    HookLog.d(TAG, tag + " Builder.build() 返回 null");
                    return null;
                }
                if (plan.sceneField != null) {
                    try {
                        plan.sceneField.setAccessible(true);
                        Object scene = enumOf(plan.sceneField.getType(), SCENE_CACHE_DB_NET);
                        if (scene != null) {
                            plan.sceneField.set(request, scene);
                        }
                    } catch (Throwable t) {
                        HookLog.d(TAG, tag + " scene 字段填充失败 " + rootCause(t));
                    }
                }
                args[0] = request;
            } catch (Throwable t) {
                stat.unusable++;
                stat.lastCause = rootCause(t);
                HookLog.d(TAG, tag + " Builder 构造请求失败 " + rootCause(t));
                return null;
            }
        } else {
            Object request;
            try {
                Constructor<?> ctor = plan.requestClass.getDeclaredConstructor();
                ctor.setAccessible(true);
                request = ctor.newInstance();
            } catch (Throwable t) {
                stat.unusable++;
                HookLog.d(TAG, tag + " 请求对象构造失败 " + t);
                return null;
            }
            if (uidField != null) {
                try {
                    uidField.setAccessible(true);
                    uidField.set(request, uid);
                } catch (Throwable t) {
                    // 填不进去就放弃这个组合，不要拿 null uid 去吃回调超时
                    stat.unusable++;
                    HookLog.d(TAG, tag + " uid 字段填充失败 " + t);
                    return null;
                }
            }
            if (plan.sceneField != null) {
                try {
                    plan.sceneField.setAccessible(true);
                    Object scene = enumOf(plan.sceneField.getType(), SCENE_CACHE_DB_NET);
                    if (scene != null) {
                        plan.sceneField.set(request, scene);
                    }
                } catch (Throwable t) {
                    HookLog.d(TAG, tag + " scene 字段填充失败 " + t);
                }
            }
            args[0] = request;
        }

        final CountDownLatch latch = new CountDownLatch(1);
        final List<Object> candidates = Collections.synchronizedList(new ArrayList<>());
        try {
            args[1] = newCallback(plan.callbackType, latch, candidates);
        } catch (Throwable t) {
            stat.unusable++;
            HookLog.d(TAG, tag + " 回调动态代理创建失败 " + t);
            return null;
        }

        Object result;
        try {
            plan.method.setAccessible(true);
            Object target = Modifier.isStatic(plan.method.getModifiers()) ? null : repository;
            result = plan.method.invoke(target, args);
        } catch (Throwable t) {
            stat.threw++;
            stat.lastCause = rootCause(t);
            HookLog.d(TAG, tag + " 调用抛异常 " + rootCause(t));
            return null;
        }

        /* 同步返回值不能短路回调等待。
         *
         * getUser 这类（请求, 回调）方法的同步返回可能是 Unit、可能是还没填好
         * 名字的 IMUser 占位对象，真正的名字只在回调里。旧逻辑只要同步返回
         * 非 null 就不再等回调，拿到空名字就判失败 —— 表现就是所有人查不到、
         * 列表全是数字 ID。所以：同步结果先试着取名字，取不到继续等回调，
         * 回调对象再取一次。 */
        String name = extractName(result, uid, tag, stat, "同步");
        if (name != null) {
            return name;
        }
        // 回调可能先来 onStart/错误对象、真数据随后：候选逐个试，窗口内轮询，
        // 不被第一次调用的第一个参数锁死。
        long waitDeadline = System.currentTimeMillis() + waitMs;
        int scanned = 0;
        while (true) {
            List<Object> snapshot;
            synchronized (candidates) {
                snapshot = new ArrayList<>(candidates);
            }
            while (scanned < snapshot.size()) {
                name = extractName(snapshot.get(scanned++), uid, tag, stat, "回调");
                if (name != null) {
                    return name;
                }
            }
            long remainWait = waitDeadline - System.currentTimeMillis();
            if (remainWait <= 0) {
                break;
            }
            try {
                latch.await(Math.min(remainWait, 100L), TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return null;
            }
            if (latch.getCount() == 0 && scanned >= candidates.size()
                    && System.currentTimeMillis() >= waitDeadline) {
                break;
            }
        }
        if (candidates.isEmpty()) {
            stat.timeout++;
            HookLog.d(TAG, tag + " 回调超时（等了 " + waitMs + "ms，同步返回 "
                    + (result == null ? "null" : result.getClass().getName()) + "）");
        } else {
            stat.noResult++;
            HookLog.d(TAG, tag + " 回调候选 " + candidates.size() + " 个都取不出名字");
        }
        return null;
    }

    /**
     * 从一次查询结果里取名字：备注 > 昵称。
     *
     * 依次试 getter、同名字段、Map 键、包装对象内层。取不到返回 null，
     * 调用方继续等回调或试下一个组合。
     */
    private static String extractName(Object result, String uid, String tag, Stat stat,
                                      String source) {
        return extractName(result, uid, tag, stat, source, 0);
    }

    private static String extractName(Object result, String uid, String tag, Stat stat,
                                      String source, int depth) {
        if (result == null || depth > 1) {
            return null;
        }
        if (result instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) result;
            for (String key : NAME_FIELDS) {
                String value = str(map.get(key));
                if (!value.isEmpty()) {
                    HookLog.d(TAG, tag + " " + source + " Map[" + key + "] 非空（"
                            + value.length() + " 字）");
                    return value;
                }
            }
            return null;
        }
        Object user = unwrap(result);
        if (user == null) {
            return null;
        }
        // 校验查回来的 uid 和要查的一致，避免 repository 返回默认/上一个缓存对象
        Object gotUid = SparkReflect.call(user, "getUid");
        if (gotUid instanceof String && !((String) gotUid).isEmpty() && !gotUid.equals(uid)) {
            stat.mismatch++;
            HookLog.d(TAG, tag + " " + source + " 返回了别人：要 " + shortId(uid)
                    + " 得到 " + shortId(String.valueOf(gotUid)) + "，跳过");
            return null;
        }
        for (String getter : NAME_GETTERS) {
            String value = str(SparkReflect.call(user, getter));
            if (!value.isEmpty()) {
                HookLog.d(TAG, tag + " " + source + " " + getter + " 非空（" + value.length()
                        + " 字），对象类型 " + user.getClass().getName());
                return value;
            }
        }
        for (String field : NAME_FIELDS) {
            String value = str(SparkReflect.field(user, field));
            if (!value.isEmpty()) {
                HookLog.d(TAG, tag + " " + source + " 字段 " + field + " 非空（" + value.length()
                        + " 字），对象类型 " + user.getClass().getName());
                return value;
            }
        }
        for (String method : UNWRAP_METHODS) {
            Object inner = SparkReflect.call(user, method);
            if (inner != null && inner != user) {
                String value = extractName(inner, uid, tag, stat, source, depth + 1);
                if (value != null) {
                    return value;
                }
            }
        }
        stat.emptyName++;
        HookLog.d(TAG, tag + " " + source + " 拿到对象（" + user.getClass().getName()
                + "）但备注/昵称都是空的");
        return null;
    }

    /** 结果是集合时取第一个非 null 元素：有的重载返回 List&lt;IMUser&gt;。 */
    private static Object unwrap(Object result) {
        if (result instanceof Collection) {
            for (Object item : (Collection<?>) result) {
                if (item != null) {
                    return item;
                }
            }
            return null;
        }
        return result;
    }

    /**
     * 用动态代理实现回调接口。
     *
     * handler **不判断方法名** —— 不同接口的回调方法名不一样（Function1 叫 invoke，
     * 别的可能叫 onSuccess / onResult）。只要不是 Object 自带的那三个方法，
     * 一律当作回调：取第一个非 null 参数记为结果并 countDown。
     *
     * 返回值必须按返回类型给默认值：接口方法声明成 boolean/int 时返回 null 会 NPE。
     */
    private static Object newCallback(Class<?> iface, CountDownLatch latch,
                                      List<Object> candidates) {
        ClassLoader cl = iface.getClassLoader();
        if (cl == null) {
            cl = SparkUserBridge.class.getClassLoader();
        }
        return Proxy.newProxyInstance(cl, new Class<?>[]{iface}, (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) {
                // Object 自带方法不带业务参数，不能当回调；放进 HashMap / 打印时会被调，
                // 返回 null 会炸，所以按语义给值。
                String n = method.getName();
                if ("equals".equals(n)) {
                    return proxy == (args != null && args.length > 0 ? args[0] : null);
                }
                if ("hashCode".equals(n)) {
                    return System.identityHashCode(proxy);
                }
                if ("toString".equals(n)) {
                    return "spark-callback";
                }
                return defaultValue(method.getReturnType());
            }
            if (args != null) {
                for (Object arg : args) {
                    if (arg != null) {
                        candidates.add(arg);
                    }
                }
            }
            latch.countDown();
            return defaultValue(method.getReturnType());
        });
    }

    private static Object defaultValue(Class<?> type) {
        if (type == null || !type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return Boolean.FALSE;
        }
        if (type == char.class) {
            return (char) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == float.class) {
            return 0f;
        }
        if (type == double.class) {
            return 0d;
        }
        return null; // void
    }

    /**
     * L4 兜底：逐个方法试「请求对象 + 动态代理回调」。
     *
     * 只在前三级全失败时跑；整个进程最多对前 {@link #L4_MAX_UIDS} 个会话试。
     * 试通就把那个方法锁进 {@link #l4Winner}，之后直接复用（不再遍历）；
     * 试满 5 个会话仍不通就置 {@link #l4Abandoned}，之后一个会话都不再跑这一级。
     */
    private static String tryLevel4(Handles h, String uid, StringBuilder why) {
        Plan winner = l4Winner;
        if (winner != null) {
            Stat stat = new Stat();
            long deadline = System.currentTimeMillis() + L4_BUDGET_MS;
            String name = fetchPlans(h, Collections.singletonList(winner), uid, deadline,
                    stat, CALLBACK_TIMEOUT_SEC * 1000L, 4);
            if (name != null) {
                return name;
            }
            // 锁定的方法这次没查通不代表它不对（可能这个人没缓存），继续往下探测
            why.append("L4 已锁定 ").append(winner.method.getName()).append(" 这次没查通（")
                    .append(stat.summary()).append("）；");
        }

        if (l4Abandoned) {
            why.append("L4 已放弃；");
            return null;
        }
        if (l4TriedUids >= L4_MAX_UIDS) {
            l4Abandoned = true;
            why.append("L4 已试满 ").append(L4_MAX_UIDS).append(" 个会话仍不通，放弃；");
            return null;
        }
        if (h.l4Methods.isEmpty()) {
            l4Abandoned = true;
            why.append("L4 无候选（").append(h.why(4)).append("）；");
            return null;
        }

        l4TriedUids++;
        Stat stat = new Stat();
        long deadline = System.currentTimeMillis() + L4_BUDGET_MS;
        String name = null;
        Plan hit = null;
        for (Method m : h.l4Methods) {
            if (System.currentTimeMillis() >= deadline) {
                stat.budgetExhausted = true;
                break;
            }
            StringBuilder planWhy = new StringBuilder();
            Plan plan = planOf(m, 4, m.getParameterTypes()[1], planWhy);
            if (plan == null) {
                stat.unusable++;
                continue;
            }
            for (Object repository : h.repositories) {
                for (Field uidField : uidFieldsOf(plan)) {
                    long remain = deadline - System.currentTimeMillis();
                    if (remain <= 0) {
                        stat.budgetExhausted = true;
                        break;
                    }
                    String tag = "昵称 L4 " + shortId(uid) + " " + m.getName() + "/"
                            + (uidField == null ? "直传uid" : uidField.getName());
                    String got = attempt(plan, repository, uid, uidField,
                            Math.min(remain, L4_PROBE_WAIT_MS), tag, stat);
                    if (got != null) {
                        name = got;
                        hit = plan;
                        break;
                    }
                }
                if (name != null || stat.budgetExhausted) {
                    break;
                }
            }
            if (name != null || stat.budgetExhausted) {
                break;
            }
        }

        if (name != null) {
            l4Winner = hit;
            HookLog.w(TAG, "昵称 L4 兜底命中方法 " + hit.method.getName()
                    + "，后续会话直接复用它，不再遍历");
            return name;
        }
        if (l4TriedUids >= L4_MAX_UIDS) {
            l4Abandoned = true;
            HookLog.w(TAG, "昵称 L4 兜底试满 " + L4_MAX_UIDS + " 个会话仍不通，本次运行不再尝试这一级");
        }
        why.append("L4（第 ").append(l4TriedUids).append('/').append(L4_MAX_UIDS)
                .append(" 个会话）").append(stat.summary()).append("；");
        return null;
    }

    // ── 内部：诊断 dump ──

    /**
     * L1 判定失败时把类信息和全部声明方法的签名打到日志（W 级）。
     *
     * 类信息同步发（就三行）；签名分片交给一条后台守护线程发：
     * 一是 build 可能跑在主线程（onResume 的 logChain），二是 HookLog 每秒只转发
     * 20 条，一次性甩几十条会被限流丢掉 —— 丢了就等于这次诊断白做。
     */
    private static void dumpSignatures(Class<?> repoClass, List<Method> methods,
                                       List<Object> repositories, Class<?> imUser,
                                       Class<?> function1) {
        long now = System.currentTimeMillis();
        if (now - lastDumpAt < DUMP_COOLDOWN_MS) {
            HookLog.w(TAG, "昵称诊断 · 签名 dump 冷却中（上次 "
                    + ((now - lastDumpAt) / 1000) + " 秒前）");
            return;
        }
        lastDumpAt = now;

        int mod = repoClass.getModifiers();
        StringBuilder ifaces = new StringBuilder();
        for (Class<?> i : repoClass.getInterfaces()) {
            if (ifaces.length() > 0) {
                ifaces.append(',');
            }
            ifaces.append(i.getName());
        }
        HookLog.w(TAG, "昵称诊断 · 类 " + repoClass.getName()
                + "：interface=" + repoClass.isInterface()
                + " abstract=" + Modifier.isAbstract(mod)
                + " modifiers=" + Modifier.toString(mod)
                + "，父类=" + (repoClass.getSuperclass() == null
                ? "无" : repoClass.getSuperclass().getName())
                + "，实现接口=[" + ifaces + "]");

        boolean hasInstanceField = false;
        Object instanceValue = null;
        try {
            Field f = repoClass.getDeclaredField("INSTANCE");
            f.setAccessible(true);
            hasInstanceField = true;
            instanceValue = f.get(null);
        } catch (Throwable ignored) {
        }
        boolean hasNoArgCtor = false;
        boolean ctorWorked = false;
        try {
            Constructor<?> c = repoClass.getDeclaredConstructor();
            hasNoArgCtor = true;
            c.setAccessible(true);
            ctorWorked = c.newInstance() != null;
        } catch (Throwable ignored) {
        }
        HookLog.w(TAG, "昵称诊断 · 实例来源：INSTANCE 字段="
                + (hasInstanceField ? "有（值 " + (instanceValue == null ? "null" : "非 null") + "）" : "无")
                + "，无参构造=" + (hasNoArgCtor ? "有" : "无")
                + "（new 出来=" + ctorWorked + "）"
                + "，已拿到实例 " + repositories.size() + " 个");

        HookLog.w(TAG, "昵称诊断 · L1 依赖：IMUser=" + (imUser == null ? "没找到" : "找到")
                + "，Function1=" + (function1 == null ? "没找到" : "找到")
                + "；声明方法 " + methods.size() + " 个，签名分片在后台线程发出");

        // 只发和查名字相关的方法：14 条全量 dump 会把限流配额吃光，
        // 真正关键的「四级全失败」汇总行反而被丢（第三轮真机就是这样）。
        final List<String> lines = new ArrayList<>();
        int omitted = 0;
        for (int i = 0; i < methods.size(); i++) {
            Method m = methods.get(i);
            boolean relevant = "getUser".equals(m.getName())
                    || CLS_IM_USER.equals(m.getReturnType().getName());
            if (!relevant) {
                for (Class<?> pt : m.getParameterTypes()) {
                    if (pt.getName().contains("UserRequestParam")
                            || CLS_FUNCTION1.equals(pt.getName())) {
                        relevant = true;
                        break;
                    }
                }
            }
            if (relevant) {
                lines.add(signatureOf(i + 1, m));
            } else {
                omitted++;
            }
        }
        if (omitted > 0) {
            lines.add("（另 " + omitted + " 个无关方法省略）");
        }
        Thread dumper = new Thread(() -> emitSignatureChunks(lines), "douyin-spark-sigdump");
        dumper.setDaemon(true);
        dumper.start();
    }

    /** 一行一个方法：`#序号 方法名(参数类型全名,...)→返回类型全名`。 */
    private static String signatureOf(int index, Method m) {
        StringBuilder sb = new StringBuilder();
        sb.append('#').append(index).append(' ').append(m.getName()).append('(');
        Class<?>[] types = m.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(types[i].getName());
        }
        sb.append(")→").append(m.getReturnType().getName());
        if (Modifier.isStatic(m.getModifiers())) {
            sb.append(" [static]");
        }
        return sb.toString();
    }

    private static void emitSignatureChunks(List<String> lines) {
        try {
            List<String> chunks = new ArrayList<>();
            StringBuilder cur = new StringBuilder();
            for (String line : lines) {
                if (cur.length() > 0 && cur.length() + line.length() + 3 > DUMP_CHUNK_CHARS) {
                    chunks.add(cur.toString());
                    cur.setLength(0);
                }
                if (cur.length() > 0) {
                    cur.append(" | ");
                }
                cur.append(line);
            }
            if (cur.length() > 0) {
                chunks.add(cur.toString());
            }
            int emit = Math.min(chunks.size(), 3);
            for (int i = 0; i < emit; i++) {
                HookLog.w(TAG, "昵称签名 " + (i + 1) + "/" + emit + " · " + chunks.get(i));
                if ((i + 1) % DUMP_GROUP == 0) {
                    Thread.sleep(DUMP_GROUP_PAUSE_MS);
                }
            }
            HookLog.w(TAG, "昵称诊断 · 签名 dump 完成：相关 " + lines.size() + " 条 / 发 "
                    + Math.min(chunks.size(), 3) + " 条");
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            HookLog.w(TAG, "昵称诊断 · 签名 dump 抛异常 " + t);
        }
    }

    // ── 内部：小工具 ──

    private static List<Field> allFields(Class<?> clazz) {
        List<Field> out = new ArrayList<>();
        Class<?> cursor = clazz;
        while (cursor != null && cursor != Object.class) {
            for (Field f : cursor.getDeclaredFields()) {
                // 跳过 Kotlin object 的 INSTANCE 之类静态常量
                if (Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                out.add(f);
            }
            cursor = cursor.getSuperclass();
        }
        return out;
    }

    private static boolean hasEnum(Class<?> enumType, String name) {
        return enumOf(enumType, name) != null;
    }

    private static Object enumOf(Class<?> enumType, String name) {
        Object[] constants = enumType.getEnumConstants();
        if (constants == null) {
            return null;
        }
        for (Object c : constants) {
            if (c instanceof Enum && name.equals(((Enum<?>) c).name())) {
                return c;
            }
        }
        return null;
    }

    private static String str(Object o) {
        return o instanceof CharSequence ? o.toString() : "";
    }

    /** uid 只留后四位。日志里能对上就行，不需要完整 uid。 */
    private static String shortId(String uid) {
        if (uid == null) {
            return "?";
        }
        return uid.length() <= 4 ? uid : uid.substring(uid.length() - 4);
    }

    /** 查通一次的组合，后续会话优先复用。 */
    private static final class Winner {
        final Plan plan;
        final int repoIndex;
        final Field uidField;
        final String uidFieldName;

        Winner(Plan plan, int repoIndex, Field uidField) {
            this.plan = plan;
            this.repoIndex = repoIndex;
            this.uidField = uidField;
            this.uidFieldName = uidField == null ? null : uidField.getName();
        }
    }

    /** 一次构建、多次使用的方法句柄。 */
    private static final class Handles {
        final List<Object> repositories;
        final List<Plan> l1;
        final List<Plan> l2;
        final List<Plan> l3;
        /** L4 现场构造计划（build 只做筛选，不在这里构造，省主线程时间）。 */
        final List<Method> l4Methods;
        final String why1;
        final String why2;
        final String why3;
        final String why4;
        /** 构建时 INSTANCE 还没就绪：这种句柄可能冻结在 IM 未初始化时刻，允许到期重建。 */
        final boolean instanceMissing;
        final long builtAt = System.currentTimeMillis();

        Handles(List<Object> repositories, List<Plan> l1, List<Plan> l2, List<Plan> l3,
                List<Method> l4Methods, String why1, String why2, String why3, String why4,
                boolean instanceMissing) {
            this.repositories = repositories;
            this.l1 = l1;
            this.l2 = l2;
            this.l3 = l3;
            this.l4Methods = l4Methods;
            this.why1 = why1;
            this.why2 = why2;
            this.why3 = why3;
            this.why4 = why4;
            this.instanceMissing = instanceMissing;
        }

        List<Plan> plans(int level) {
            List<Plan> out;
            switch (level) {
                case 1:
                    out = l1;
                    break;
                case 2:
                    out = l2;
                    break;
                case 3:
                    out = l3;
                    break;
                default:
                    out = null;
                    break;
            }
            return out == null ? Collections.<Plan>emptyList() : out;
        }

        String why(int level) {
            String s;
            switch (level) {
                case 1:
                    s = why1;
                    break;
                case 2:
                    s = why2;
                    break;
                case 3:
                    s = why3;
                    break;
                default:
                    s = why4;
                    break;
            }
            return s.isEmpty() ? "没有符合条件的方法" : s;
        }
    }

    /** 一个可调用的（请求, 回调）方法。 */
    private static final class Plan {
        final int level;
        final Method method;
        /** 要用动态代理实现的回调接口。 */
        final Class<?> callbackType;
        /** null 表示第一参数直接吃 uid。 */
        final Class<?> requestClass;
        final List<Field> uidFields;
        final Field sceneField;
        /** 请求对象无无参构造时走 Builder；null 表示直接构造请求对象。 */
        final Class<?> builderClass;
        final Method builderSetUid;
        final Method builderSetScene;
        final Method builderBuild;

        Plan(int level, Method method, Class<?> callbackType, Class<?> requestClass,
             List<Field> uidFields, Field sceneField) {
            this(level, method, callbackType, requestClass, uidFields, sceneField,
                    null, null, null, null);
        }

        Plan(int level, Method method, Class<?> callbackType, Class<?> requestClass,
             List<Field> uidFields, Field sceneField,
             Class<?> builderClass, Method builderSetUid, Method builderSetScene,
             Method builderBuild) {
            this.level = level;
            this.method = method;
            this.callbackType = callbackType;
            this.requestClass = requestClass;
            this.uidFields = uidFields;
            this.sceneField = sceneField;
            this.builderClass = builderClass;
            this.builderSetUid = builderSetUid;
            this.builderSetScene = builderSetScene;
            this.builderBuild = builderBuild;
        }
    }

    /** 一级尝试的失败计数，最后压成一句摘要进「四级全失败」日志。 */
    private static final class Stat {
        int tried;
        int unusable;
        int threw;
        int timeout;
        int noResult;
        int mismatch;
        int emptyName;
        boolean budgetExhausted;
        String lastCause;

        String summary() {
            StringBuilder sb = new StringBuilder();
            sb.append("试 ").append(tried).append(" 次");
            if (unusable > 0) {
                sb.append("，不可用 ").append(unusable);
            }
            if (threw > 0) {
                sb.append("，抛异常 ").append(threw);
            }
            if (timeout > 0) {
                sb.append("，回调超时 ").append(timeout);
            }
            if (noResult > 0) {
                sb.append("，没拿到对象 ").append(noResult);
            }
            if (mismatch > 0) {
                sb.append("，uid 对不上 ").append(mismatch);
            }
            if (emptyName > 0) {
                sb.append("，名字为空 ").append(emptyName);
            }
            if (budgetExhausted) {
                sb.append("，预算耗尽");
            }
            if (lastCause != null) {
                sb.append("，根因 ").append(lastCause);
            }
            return sb.toString();
        }
    }
}
