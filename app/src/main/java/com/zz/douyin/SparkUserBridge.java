package com.zz.douyin;

import android.util.Log;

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
 * ## 有几处是「找不到就放弃」而不是硬试
 *
 * 原实现用 `broken` 标志：构建 Handles 失败一次之后永久置位，不再重试。
 * 理由是抖音改版导致链路断裂时，每个会话都重试一遍构建会白白吃掉几百毫秒
 * 并刷满日志。这里保留同样的取舍。
 */
final class SparkUserBridge {

    private static final String TAG = "DouyinSpark";

    private static final String CLS_REPO = "com.ss.android.ugc.aweme.im.sdk.core.IMUserRepository";
    private static final String CLS_IM_USER = "com.ss.android.ugc.aweme.im.service.model.IMUser";
    private static final String CLS_FUNCTION1 = "kotlin.jvm.functions.Function1";

    /** 请求对象里装 uid 的字段名（混淆后的短名，跨版本可能变，所以只作为排序优先级）。 */
    private static final String UID_FIELD_PREFERRED = "LIZ";
    private static final String SCENE_CACHE_DB_NET = "CACHE_DB_NET";

    private static final long CALLBACK_TIMEOUT_SEC = 3L;
    private static final int MAX_CACHE = 128;

    private static final Object LOCK = new Object();

    /** uid → 昵称。null 表示查过但没查到（避免反复查同一个人）。 */
    private static final Map<String, String> CACHE = new LinkedHashMap<String, String>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > MAX_CACHE;
        }
    };

    private static volatile Handles handles;
    private static volatile boolean broken;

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
        synchronized (LOCK) {
            if (CACHE.containsKey(uid)) {
                return CACHE.get(uid);
            }
        }
        Handles h = handles(loader);
        if (h == null) {
            return null;
        }
        for (Field uidField : h.uidFields) {
            String found = fetch(h, uid, uidField);
            if (found != null && !found.isEmpty()) {
                synchronized (LOCK) {
                    CACHE.put(uid, found);
                }
                return found;
            }
        }
        // 查过但没结果也记一笔，省得下一轮再走一遍完整反射
        synchronized (LOCK) {
            CACHE.put(uid, null);
        }
        return null;
    }

    /** 清缓存。宿主切换账号时用。 */
    static void resetCache() {
        synchronized (LOCK) {
            CACHE.clear();
        }
    }

    // ── 内部 ──

    private static Handles handles(ClassLoader loader) {
        Handles h = handles;
        if (h != null) {
            return h;
        }
        if (broken) {
            return null;
        }
        synchronized (LOCK) {
            if (handles != null) {
                return handles;
            }
            if (broken) {
                return null;
            }
            Handles built = build(loader);
            if (built == null) {
                broken = true;
                Log.w(TAG, "IMUserRepository 链路构建失败，本次运行不再尝试查昵称");
                return null;
            }
            handles = built;
            return built;
        }
    }

    private static Handles build(ClassLoader loader) {
        try {
            Class<?> repoClass = SparkReflect.findClass(CLS_REPO, loader);
            if (repoClass == null) {
                return null;
            }

            List<Object> repositories = new ArrayList<>();
            Object instance = SparkReflect.singleton(CLS_REPO, loader);
            if (instance != null) {
                repositories.add(instance);
            }
            if (repositories.isEmpty()) {
                try {
                    java.lang.reflect.Constructor<?> ctor = repoClass.getDeclaredConstructor();
                    ctor.setAccessible(true);
                    Object fresh = ctor.newInstance();
                    if (fresh != null) {
                        repositories.add(fresh);
                    }
                } catch (Throwable ignored) {
                }
            }
            if (repositories.isEmpty()) {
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
                return null;
            }

            Class<?> requestClass = fetchers.get(0).getParameterTypes()[0];

            // 请求对象的 String 字段（优先 LIZ）+ Scene 枚举字段
            List<Field> uidFields = new ArrayList<>();
            Field sceneField = null;
            for (Field f : allFields(requestClass)) {
                if (f.getType() == String.class) {
                    uidFields.add(f);
                } else if (sceneField == null && f.getType().isEnum() && hasEnum(f.getType(), SCENE_CACHE_DB_NET)) {
                    sceneField = f;
                }
            }
            if (uidFields.isEmpty()) {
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

            return new Handles(repositories, fetchers, requestClass, uidFields, sceneField, getUid);
        } catch (Throwable t) {
            Log.w(TAG, "构建昵称查询链路失败: " + t);
            return null;
        }
    }

    private static String fetch(Handles h, String uid, Field uidField) {
        for (Method fetcher : h.fetchers) {
            for (Object repository : h.repositories) {
                Object request;
                try {
                    java.lang.reflect.Constructor<?> ctor = h.requestClass.getDeclaredConstructor();
                    ctor.setAccessible(true);
                    request = ctor.newInstance();
                } catch (Throwable t) {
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

                Object user = callWithCallback(fetcher, repository, request);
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
                            continue;
                        }
                    } catch (Throwable ignored) {
                    }
                }

                String nickname = str(SparkReflect.call(user, "getNickname"));
                String remark = str(SparkReflect.call(user, "getRemarkName"));
                // 备注优先：用户自己起的备注比对方昵称更好认
                if (!remark.isEmpty()) {
                    return remark;
                }
                if (!nickname.isEmpty()) {
                    return nickname;
                }
            }
        }
        return null;
    }

    /**
     * 调 (请求, 回调) 形式的方法。
     *
     * 回调是 Kotlin 的 Function1，用动态代理接：只认 invoke，拿到第一个非 null 参数
     * 就记下并放行。方法本身可能同步返回（直接给结果），也可能返回 null 之后靠回调
     * 异步给 —— 两种都要处理，只等回调会在同步返回的情况下白等 3 秒。
     */
    private static Object callWithCallback(Method fetcher, Object repository, Object request) {
        final ClassLoader loader = request.getClass().getClassLoader();
        Class<?> function1 = SparkReflect.findClass(CLS_FUNCTION1, loader);
        if (function1 == null) {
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
            return null;
        }

        try {
            fetcher.setAccessible(true);
            Object immediate = fetcher.invoke(repository, request, callback);
            if (immediate != null) {
                return immediate;
            }
        } catch (Throwable t) {
            Log.w(TAG, "调用昵称查询方法失败: " + t);
            return null;
        }

        try {
            if (!latch.await(CALLBACK_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                return null;
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return null;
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
