package com.zz.douyin;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 续火花专用的反射工具。
 *
 * ## 为什么不复用现成的
 *
 * 项目里已有反射用法，但都是零散的 `getDeclaredMethod` + try/catch。
 * 续火花要连续穿过六七层抖音内部对象（SDKManager → ImSdkClient → ModelService
 * → ConversationListModel → Conversation → CoreInfo → ext），每一层都要
 * 容错，零散写法会变成一大坨嵌套 try。
 *
 * ## 三条硬规则
 *
 * 1. **任何失败都返回 null，绝不抛异常**。抖音每升一版都可能改名，
 *    模块不能因为找不到某个 getter 就让宿主崩溃 —— 那是上一代模块的教训
 *    （v1.0.1 挂 ClassLoader.loadClass 导致抖音完全打不开）。
 * 2. **按「方法名 + 参数个数」匹配，不按参数类型**。混淆过的类参数类型
 *    本身也在变，写类型反而更容易失配。调用方拿到结果后自己校验。
 * 3. **结果缓存，但缓存的是 Method 对象不是调用结果**。Method 在同一个
 *    ClassLoader 生命周期内是稳定的，能省掉大量 getMethods() 遍历。
 */
public final class SparkReflect {

    private static final String TAG = "DouyinSpark";

    /** key = 类名 + "#" + 方法名 + "/" + 参数个数。ClassLoader 换了要清（抖音热重启）。 */
    private static final Map<String, Method> METHOD_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, Field> FIELD_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, Class<?>> CLASS_CACHE = new ConcurrentHashMap<>();

    private SparkReflect() {
    }

    /** 清缓存。宿主 ClassLoader 变化时必须调，否则会握着一批失效的 Method。 */
    public static void resetCache() {
        METHOD_CACHE.clear();
        FIELD_CACHE.clear();
        CLASS_CACHE.clear();
    }

    /**
     * 按名字加载类。
     *
     * @param initialize false 表示不触发静态初始化块 —— 抖音不少内部类在
     *                   clinit 里做重活，光是想反射查个方法名不该惊动它们
     */
    public static Class<?> findClass(String name, ClassLoader loader) {
        if (name == null || loader == null) {
            return null;
        }
        Class<?> cached = CLASS_CACHE.get(name);
        if (cached != null) {
            return cached;
        }
        try {
            Class<?> c = Class.forName(name, false, loader);
            CLASS_CACHE.put(name, c);
            return c;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 找无参方法并调用，返回结果。
     *
     * 抖音的 getter 绝大多数是无参的（Kotlin 属性的 Java 形态），
     * 所以单独抽一个入口，避免每次调用方都要写参数个数。
     */
    public static Object call(Object target, String methodName) {
        return call(target, methodName, 0, new Object[0]);
    }

    /**
     * 找方法并调用。
     *
     * @param argCount 参数个数。按个数匹配而不是类型：混淆类的参数类型
     *                 每版都在变，写死类型反而更容易失配。
     */
    public static Object call(Object target, String methodName, int argCount, Object... args) {
        if (target == null || methodName == null) {
            return null;
        }
        Method m = findMethod(target.getClass(), methodName, argCount);
        if (m == null) {
            return null;
        }
        try {
            return m.invoke(target, args);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static Method findMethod(Class<?> clazz, String methodName, int argCount) {
        if (clazz == null || methodName == null) {
            return null;
        }
        String key = clazz.getName() + "#" + methodName + "/" + argCount;
        Method cached = METHOD_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        Method found = null;
        try {
            // 先在当前类找，再逐级父类找（抖音很多实现类被无意义地包了一层）
            Class<?> cursor = clazz;
            while (cursor != null && found == null) {
                for (Method m : cursor.getDeclaredMethods()) {
                    if (!m.getName().equals(methodName)) {
                        continue;
                    }
                    if (m.getParameterTypes().length != argCount) {
                        continue;
                    }
                    if (Modifier.isStatic(m.getModifiers())) {
                        continue;
                    }
                    m.setAccessible(true);
                    found = m;
                    break;
                }
                cursor = cursor.getSuperclass();
            }
        } catch (Throwable ignored) {
            return null;
        }
        if (found != null) {
            METHOD_CACHE.put(key, found);
        }
        return found;
    }

    /** 读字段。字段名也是混淆的，调用方传的是「已知的混淆名」。 */
    public static Object field(Object target, String fieldName) {
        if (target == null || fieldName == null) {
            return null;
        }
        Class<?> clazz = target.getClass();
        String key = clazz.getName() + "#" + fieldName;
        Field f = FIELD_CACHE.get(key);
        if (f == null) {
            try {
                Class<?> cursor = clazz;
                while (cursor != null && f == null) {
                    try {
                        f = cursor.getDeclaredField(fieldName);
                    } catch (NoSuchFieldException ignored) {
                        cursor = cursor.getSuperclass();
                    }
                }
                if (f == null) {
                    return null;
                }
                f.setAccessible(true);
                FIELD_CACHE.put(key, f);
            } catch (Throwable ignored) {
                return null;
            }
        }
        try {
            return f.get(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 读 Kotlin 单例的 INSTANCE。
     *
     * 抖音的 SDK 入口大多是 Kotlin object，Java 侧表现为一个 public static
     * final 的 INSTANCE 字段。没有 INSTANCE 时再试静态方法形态兜底。
     */
    public static Object singleton(String className, ClassLoader loader) {
        Class<?> c = findClass(className, loader);
        if (c == null) {
            return null;
        }
        return singletonOf(c);
    }

    /**
     * 按结构找单例，不认字段名。
     *
     * 真机已证实：抖音新版把 IMUserRepository 的 INSTANCE 字段混淆成了短名
     * （样本 41.6.0 里叫 LIZ，类型是它自己），只认 "INSTANCE" 三个字就全线
     * 拿不到实例，下游修得再好也轮不到执行。顺序：INSTANCE 字段 →
     * 任意「静态且类型是本类」的字段 → 任意「静态无参且返回本类」的方法。
     * 结构特征不随混淆改名失效。
     */
    public static Object singletonOf(Class<?> c) {
        if (c == null) {
            return null;
        }
        try {
            Field f = c.getDeclaredField("INSTANCE");
            f.setAccessible(true);
            Object v = f.get(null);
            if (v != null) {
                return v;
            }
        } catch (Throwable ignored) {
        }
        Class<?> cursor = c;
        while (cursor != null && cursor != Object.class) {
            for (Field f : cursor.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) || f.getType() != c) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object v = f.get(null);
                    if (v != null) {
                        return v;
                    }
                } catch (Throwable ignored) {
                }
            }
            cursor = cursor.getSuperclass();
        }
        cursor = c;
        while (cursor != null && cursor != Object.class) {
            for (Method m : cursor.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers())
                        || m.getParameterTypes().length != 0
                        || m.getReturnType() != c) {
                    continue;
                }
                try {
                    m.setAccessible(true);
                    Object v = m.invoke(null);
                    if (v != null) {
                        return v;
                    }
                } catch (Throwable ignored) {
                }
            }
            cursor = cursor.getSuperclass();
        }
        return null;
    }

    /** 调静态方法。 */
    public static Object callStatic(Class<?> clazz, String methodName, int argCount, Object... args) {
        if (clazz == null || methodName == null) {
            return null;
        }
        try {
            Class<?> cursor = clazz;
            while (cursor != null) {
                for (Method m : cursor.getDeclaredMethods()) {
                    if (!m.getName().equals(methodName) || m.getParameterTypes().length != argCount) {
                        continue;
                    }
                    m.setAccessible(true);
                    return m.invoke(null, args);
                }
                cursor = cursor.getSuperclass();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
