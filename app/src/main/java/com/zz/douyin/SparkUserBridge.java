package com.zz.douyin;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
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
 *   → 找形如 (请求对象, Function1 回调) → IMUser 的方法
 *   → 请求对象的 String 字段塞 uid（优先 LIZ）、Scene 枚举字段塞 CACHE_DB_NET
 *   → 回调是 Kotlin 的 Function1，用动态代理接 invoke
 *   → 从返回的 IMUser 上读 getNickname / getRemarkName
 * ```
 *
 * `CACHE_DB_NET` 这个 scene 是关键：它优先读本地缓存，没缓存才走网络。
 * 纯内存查不折腾网络，几毫秒就回来。
 *
 * ## 这一版修的是什么（都有实机参考实现对照，不是猜的）
 *
 * 1. **失败被永久缓存**（最要命的一条）。原来查不到就 `CACHE.put(uid, null)`，
 *    而 `resolve` 用 `containsKey` 判断命中 —— 于是「这次没查到」和「永远查不到」
 *    变成同一件事。原项目**根本不缓存失败**（`cache[uid]?.let { return it }`
 *    只在成功时才 put），所以它每次都重查。叠加「缓存永不清理」（resetCache
 *    全工程零调用点），冷启动第一次查失败就等于这一整次抖音进程都显示数字。
 *    现在失败只记一个带时效的戳，到期自动重查。
 *
 * 2. **链路构建失败永久熔断**。原 `broken` 一旦置位，本次运行再不尝试。抖音启动
 *    早期类可能还没加载完，那一刻构建失败就会让昵称功能整场报废。现在改成
 *    冷却后重试。
 *
 * 3. **仓库实例只试一个**。原来只有 INSTANCE 拿不到时才去构造；原项目是
 *    INSTANCE 和无参构造**两个都收下**（`buildList { ... }` 两句各 add 一次），
 *    多一条能查通的路径。
 *
 * 4. **回调超时 3 秒偏短**。原项目 ImUserToolBridge 用的是 5 秒。
 *    CACHE_DB_NET 冷启动第一次查要落网络，3 秒在弱网下经常不够。
 *
 * ## 诊断怎么看得见
 *
 * 每一步的结果都写 {@link HookLog}（hook 侧日志经广播进 App 的日志页，
 * 用户在「设置 → 日志」里看得到，不需要 adb）。链路结构另有
 * {@link #logChain}，和会话读取链路一起在 onResume 里按 30 秒节流跑一遍。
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
     * 单次回调最多等多久。
     *
     * 原项目两个实现不一致：ImBridge 用 3 秒、ImUserToolBridge 用 5 秒。这里取 5 秒 ——
     * CACHE_DB_NET 冷启动第一次查要落网络，3 秒在弱网下经常不够，表现就是
     * 「回调超时 → 没名字」。**这是有意的偏离，不是照抄**，并且有
     * {@link #RESOLVE_BUDGET_MS} 兜底，不会让一次查询无限拖下去。
     */
    private static final long CALLBACK_TIMEOUT_SEC = 5L;

    /**
     * 一次 resolve 的总预算。
     *
     * fetcher × repository × uidField 三重循环里每一格都可能等满一次回调超时，
     * 不设上限的话链路一断就是几十秒，会把读会话那一轮活活拖死。
     */
    private static final long RESOLVE_BUDGET_MS = 6_000L;

    /** 查失败后的重查冷却。够短（能自愈），也够长（不会每轮都重踩一遍超时）。 */
    private static final long NEGATIVE_TTL_MS = 30_000L;

    /** 链路构建失败后的重试冷却。 */
    private static final long BROKEN_RETRY_MS = 60_000L;

    private static final int MAX_CACHE = 128;

    private static final Object LOCK = new Object();

    /** uid → 昵称。**只放成功的结果**，失败不进这张表（见类注释第 1 条）。 */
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

    /** 最近一次链路构建的结构信息，logChain 直接读它，不用为了诊断再构建一遍。 */
    private static volatile String buildSummary = "尚未构建";

    private static volatile Handles handles;
    /** 上次构建失败的时间戳；0 表示没失败过。 */
    private static volatile long brokenAt;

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

        long deadline = System.currentTimeMillis() + RESOLVE_BUDGET_MS;
        for (Field uidField : h.uidFields) {
            String found = fetch(h, uid, uidField, deadline);
            if (found != null && !found.isEmpty()) {
                synchronized (LOCK) {
                    CACHE.put(uid, found);
                    MISS_AT.remove(uid);
                }
                return found;
            }
            if (System.currentTimeMillis() >= deadline) {
                HookLog.w(TAG, "昵称 uid=" + shortId(uid) + " 预算耗尽（"
                        + RESOLVE_BUDGET_MS + "ms），放弃剩余 uid 字段");
                break;
            }
        }
        recordMiss(uid);
        HookLog.w(TAG, "昵称查不到 uid=" + shortId(uid) + "（已试 "
                + h.uidFields.size() + " 个 uid 字段 × " + h.fetchers.size()
                + " 个方法 × " + h.repositories.size() + " 个仓库实例，"
                + NEGATIVE_TTL_MS + "ms 后重查）");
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

    // ── 内部 ──

    private static Handles handles(ClassLoader loader) {
        Handles h = handles;
        if (h != null) {
            return h;
        }
        long now = System.currentTimeMillis();
        if (brokenAt > 0 && now - brokenAt < BROKEN_RETRY_MS) {
            return null;
        }
        synchronized (LOCK) {
            if (handles != null) {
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
            Object instance = SparkReflect.singleton(CLS_REPO, loader);
            if (instance != null) {
                repositories.add(instance);
            }
            boolean hasCtor = false;
            try {
                java.lang.reflect.Constructor<?> ctor = repoClass.getDeclaredConstructor();
                ctor.setAccessible(true);
                Object fresh = ctor.newInstance();
                if (fresh != null) {
                    repositories.add(fresh);
                    hasCtor = true;
                }
            } catch (Throwable ignored) {
            }
            if (repositories.isEmpty()) {
                buildSummary = "拿不到 IMUserRepository 实例（INSTANCE 和无参构造都不行）";
                return null;
            }

            // 找 (请求, Function1) → IMUser 形式的方法
            List<Method> fetchers = new ArrayList<>();
            for (Method m : repoClass.getDeclaredMethods()) {
                Class<?>[] types = m.getParameterTypes();
                if (types.length == 2
                        && CLS_IM_USER.equals(m.getReturnType().getName())
                        && CLS_FUNCTION1.equals(types[1].getName())) {
                    fetchers.add(m);
                }
            }
            if (fetchers.isEmpty()) {
                buildSummary = "IMUserRepository 上没有 (请求, Function1) → IMUser 形式的方法"
                        + "（声明方法共 " + repoClass.getDeclaredMethods().length
                        + " 个，宿主版本可能变了）";
                return null;
            }

            Class<?> requestClass = fetchers.get(0).getParameterTypes()[0];

            // 请求对象的 String 字段（优先 LIZ）+ Scene 枚举字段
            List<Field> uidFields = new ArrayList<>();
            Field sceneField = null;
            StringBuilder fieldNames = new StringBuilder();
            for (Field f : allFields(requestClass)) {
                if (f.getType() == String.class) {
                    uidFields.add(f);
                    if (fieldNames.length() > 0) {
                        fieldNames.append(',');
                    }
                    fieldNames.append(f.getName());
                } else if (sceneField == null && f.getType().isEnum() && hasEnum(f.getType(), SCENE_CACHE_DB_NET)) {
                    sceneField = f;
                }
            }
            if (uidFields.isEmpty()) {
                buildSummary = "请求对象 " + requestClass.getName() + " 上没有 String 字段可装 uid";
                return null;
            }
            // LIZ 排最前：它是原实现验证过的 uid 槽位，其他 String 字段是兜底尝试
            uidFields.sort((a, b) -> {
                boolean pa = UID_FIELD_PREFERRED.equals(a.getName());
                boolean pb = UID_FIELD_PREFERRED.equals(b.getName());
                return pa == pb ? 0 : (pa ? -1 : 1);
            });

            // IMUser 上的 uid getter，用于校验查回来的确实是这个人
            Method getUid = SparkReflect.findMethod(
                    SparkReflect.findClass(CLS_IM_USER, loader), "getUid", 0);

            buildSummary = "仓库实例 " + repositories.size() + " 个（INSTANCE="
                    + (instance != null) + " 构造=" + hasCtor + "），方法 " + fetchers.size()
                    + " 个，请求对象 " + requestClass.getSimpleName()
                    + "，uid 字段 " + uidFields.size() + " 个[" + fieldNames + "]"
                    + "，scene=" + (sceneField == null ? "无" : sceneField.getName())
                    + "，getUid=" + (getUid != null);

            return new Handles(repositories, fetchers, requestClass, uidFields, sceneField, getUid);
        } catch (Throwable t) {
            buildSummary = "构建抛异常 " + t;
            HookLog.e(TAG, "构建昵称查询链路失败", t);
            return null;
        }
    }

    private static String fetch(Handles h, String uid, Field uidField, long deadline) {
        for (Method fetcher : h.fetchers) {
            for (Object repository : h.repositories) {
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) {
                    return null;
                }
                Object request;
                try {
                    java.lang.reflect.Constructor<?> ctor = h.requestClass.getDeclaredConstructor();
                    ctor.setAccessible(true);
                    request = ctor.newInstance();
                } catch (Throwable t) {
                    HookLog.d(TAG, "昵称查询：请求对象构造失败 " + t);
                    continue;
                }
                try {
                    uidField.setAccessible(true);
                    uidField.set(request, uid);
                } catch (Throwable ignored) {
                }
                if (h.sceneField != null) {
                    try {
                        h.sceneField.setAccessible(true);
                        Object scene = enumOf(h.sceneField.getType(), SCENE_CACHE_DB_NET);
                        if (scene != null) {
                            h.sceneField.set(request, scene);
                        }
                    } catch (Throwable ignored) {
                    }
                }

                String tag = "昵称 " + shortId(uid) + " " + fetcher.getName()
                        + "/" + uidField.getName();
                Object user = callWithCallback(fetcher, repository, request, remain, tag);
                if (user == null) {
                    continue;
                }
                // 校验查回来的 uid 和要查的一致，避免 repository 返回默认/上一个缓存对象
                if (h.getUid != null) {
                    try {
                        h.getUid.setAccessible(true);
                        Object gotUid = h.getUid.invoke(user);
                        if (gotUid instanceof String && !((String) gotUid).isEmpty()
                                && !gotUid.equals(uid)) {
                            HookLog.d(TAG, tag + " 返回了别人：要 " + shortId(uid)
                                    + " 得到 " + shortId(String.valueOf(gotUid)) + "，跳过");
                            continue;
                        }
                    } catch (Throwable ignored) {
                    }
                }

                String nickname = str(SparkReflect.call(user, "getNickname"));
                String remark = str(SparkReflect.call(user, "getRemarkName"));
                // 备注优先：用户自己起的备注比对方昵称更好认
                if (!remark.isEmpty()) {
                    HookLog.i(TAG, tag + " → 命中备注（" + remark.length() + " 字）");
                    return remark;
                }
                if (!nickname.isEmpty()) {
                    HookLog.i(TAG, tag + " → 命中昵称（" + nickname.length() + " 字）");
                    return nickname;
                }
                HookLog.d(TAG, tag + " 拿到 IMUser 但昵称和备注都是空的");
            }
        }
        return null;
    }

    /**
     * 调 (请求, 回调) 形式的方法。
     *
     * 回调是 Kotlin 的 Function1，用动态代理接：只认 invoke，拿到第一个非 null 参数
     * 就记下并放行。方法本身可能同步返回（直接给结果），也可能返回 null 之后靠回调
     * 异步给 —— 两种都要处理，只等回调会在同步返回的情况下白等几秒。
     *
     * @param budgetMs 这次最多还能等多久（外层总预算的剩余部分）
     */
    private static Object callWithCallback(Method fetcher, Object repository, Object request,
                                           long budgetMs, String tag) {
        final ClassLoader loader = request.getClass().getClassLoader();
        Class<?> function1 = SparkReflect.findClass(CLS_FUNCTION1, loader);
        if (function1 == null) {
            HookLog.w(TAG, tag + " 找不到 " + CLS_FUNCTION1 + "，接不了回调");
            return null;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final Object[] slot = new Object[1];
        Object callback;
        try {
            callback = Proxy.newProxyInstance(function1.getClassLoader(),
                    new Class<?>[]{function1},
                    (proxy, method, args) -> {
                        if ("invoke".equals(method.getName()) && args != null) {
                            for (Object arg : args) {
                                if (arg != null) {
                                    slot[0] = arg;
                                    break;
                                }
                            }
                            latch.countDown();
                        }
                        return null;
                    });
        } catch (Throwable t) {
            HookLog.w(TAG, tag + " 回调动态代理创建失败 " + t);
            return null;
        }

        try {
            fetcher.setAccessible(true);
            Object immediate = fetcher.invoke(repository, request, callback);
            if (immediate != null) {
                HookLog.d(TAG, tag + " 同步返回了结果");
                return immediate;
            }
        } catch (Throwable t) {
            HookLog.w(TAG, tag + " 调用抛异常 " + t);
            return null;
        }

        long waitMs = Math.min(budgetMs, CALLBACK_TIMEOUT_SEC * 1000L);
        try {
            if (!latch.await(waitMs, TimeUnit.MILLISECONDS)) {
                HookLog.w(TAG, tag + " 回调超时（等了 " + waitMs + "ms）");
                return null;
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return null;
        }
        if (slot[0] == null) {
            HookLog.d(TAG, tag + " 回调进来了但没带 IMUser");
        }
        return slot[0];
    }

    private static List<Field> allFields(Class<?> clazz) {
        List<Field> out = new ArrayList<>();
        Class<?> cursor = clazz;
        while (cursor != null && cursor != Object.class) {
            for (Field f : cursor.getDeclaredFields()) {
                // 跳过 Kotlin object 的 INSTANCE 之类静态常量
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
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
        return o instanceof String ? (String) o : "";
    }

    /** uid 只留后四位。日志里能对上就行，不需要完整 uid。 */
    private static String shortId(String uid) {
        if (uid == null) {
            return "?";
        }
        return uid.length() <= 4 ? uid : uid.substring(uid.length() - 4);
    }

    /** 一次构建、多次使用的方法句柄。 */
    private static final class Handles {
        final List<Object> repositories;
        final List<Method> fetchers;
        final Class<?> requestClass;
        final List<Field> uidFields;
        final Field sceneField;
        final Method getUid;

        Handles(List<Object> repositories, List<Method> fetchers, Class<?> requestClass,
                List<Field> uidFields, Field sceneField, Method getUid) {
            this.repositories = repositories;
            this.fetchers = fetchers;
            this.requestClass = requestClass;
            this.uidFields = uidFields;
            this.sceneField = sceneField;
            this.getUid = getUid;
        }
    }
}
