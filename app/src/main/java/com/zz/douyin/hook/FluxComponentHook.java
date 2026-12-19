package com.zz.douyin.hook;

import android.content.SharedPreferences;
import android.util.Log;

import com.zz.douyin.FilterPreferences;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 在组件注册层移除播放页组件，而不是事后把视图藏起来。
 *
 * <p>思路来自 DouyinEnhancer：它 hook {@code FluxComponentDataAction.getSet()}
 * 返回的组件白名单，把不要的组件从集合里摘掉，宿主自己就按「没有这个组件」渲染。
 *
 * <p>我们原来的做法（{@link ImmersiveUi} 的 hide + 每帧 reassert）是视图层：
 * 组件照常创建、照常布局、照常绘制，只是 alpha 设成 0，然后靠
 * {@code OnPreDraw} 每帧重新断言一遍防止宿主刷新把它复活。缺点很实在：
 * 白占布局和绘制、每帧还要遍历一次隐藏表。
 *
 * <p><b>这不是替换沉浸式。</b>两者语义不同：
 * <ul>
 *   <li>沉浸式 = 白名单，保留视频层，其余全部隐藏（{@code hideOutsidePreservedPaths}）</li>
 *   <li>这里 = 黑名单，只摘掉点名的那几个组件，其他一概不动</li>
 * </ul>
 * 适合「我只想去掉点赞和标题，别的地方保持原样」这种需求。
 *
 * <p><b>默认关闭。</b>因为没法预知宿主是否在别处假定某个组件必然存在 ——
 * 参考项目自己也只敢把这个功能藏起来默认关。摘错组件的后果可能是空指针，
 * 而用户不会想到是「隐藏点赞按钮」引起的。所以这里做成显式开关，
 * 且安装时把「移除了哪些、哪些没找到」都打进日志，方便排查。
 */
final class FluxComponentHook {
    /** 组件动作类：getSet() 返回当前这次渲染要用的组件集合。 */
    private static final String ACTION_CLASS =
            "com.ss.android.ugc.aweme.flux.core.data.FluxComponentDataAction";

    /** 组件 id 枚举：常量名是明文（DIGG / TITLE / MUSIC_COVER ...），值才是混淆的。 */
    private static final String ID_CLASS =
            "com.ss.android.ugc.aweme.flux.register.FluxComponentId";

    /**
     * 默认黑名单只放最独立的三个。
     *
     * 判断标准是「不参与布局计算、不被其他组件引用」：
     * · DIGG       点赞按钮，纯展示 + 点击
     * · TITLE      视频标题，纯文本
     * · MUSIC_COVER 音乐封面，纯图片
     *
     * 没放进去的（比如 COMMENT、SHARE、AVATAR）都是彼此有联动或者
     * 在宿主某处被下标引用的，摘掉风险明显更高。
     */
    private static final String[] DEFAULT_BLOCKED = {
            "DIGG",
            "TITLE",
            "MUSIC_COVER"
    };

    private FluxComponentHook() {
    }

    static void install(
            DouyinModule module,
            ClassLoader loader,
            SharedPreferences preferences
    ) throws Exception {
        if (!FilterPreferences.readHideFluxComponents(preferences)) {
            module.log(Log.INFO, DouyinModule.TAG,
                    "flux component removal off, skip");
            return;
        }

        Class<?> actionClass = Class.forName(ACTION_CLASS, false, loader);
        Method getSet = findGetSet(actionClass);
        if (getSet == null) {
            throw new NoSuchMethodException(
                    "no zero-arg Set-returning method on " + ACTION_CLASS);
        }

        Set<Object> blocked = resolveBlocked(loader, preferences);
        if (blocked.isEmpty()) {
            module.log(Log.WARN, DouyinModule.TAG,
                    "flux component removal on, but none of the configured"
                            + " component ids exist in this version, skip");
            return;
        }

        module.log(Log.INFO, DouyinModule.TAG,
                "flux component removal: hooked " + getSet.getName()
                        + " on " + actionClass.getSimpleName()
                        + ", removing " + blocked.size() + " component(s)");

        module.hook(getSet)
                .setId("douyin-remove-flux-components")
                .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    return removeComponents(result, blocked);
                });
    }

    /**
     * 定位 getSet()。
     *
     * 先按名字找（38.8.1 上它就叫 getSet，没混淆）；找不到就退化成
     * 「无参 + 返回 Set」的扫描 —— 但只有恰好一个候选时才敢用，
     * 多个候选说明这个类里有别的集合方法，猜错会把宿主的别处逻辑改坏。
     */
    private static Method findGetSet(Class<?> actionClass) {
        try {
            Method named = actionClass.getDeclaredMethod("getSet");
            if (Set.class.isAssignableFrom(named.getReturnType())
                    && named.getParameterTypes().length == 0) {
                named.setAccessible(true);
                return named;
            }
        } catch (NoSuchMethodException ignored) {
            // 落到下面的扫描
        }

        Method unique = null;
        for (Method method : actionClass.getDeclaredMethods()) {
            if (method.getParameterTypes().length != 0) {
                continue;
            }
            if (!Set.class.isAssignableFrom(method.getReturnType())) {
                continue;
            }
            if (Modifier.isStatic(method.getModifiers())) {
                continue;
            }
            if (unique != null) {
                // 不止一个，不敢猜
                return null;
            }
            unique = method;
        }
        if (unique != null) {
            unique.setAccessible(true);
        }
        return unique;
    }

    /**
     * 把配置里的组件名解析成枚举实例。
     *
     * 按<b>常量名</b>找，不按 ordinal —— 枚举常量顺序会随版本调整，
     * 用序号定位等于给自己埋雷。找不到的静默跳过：新版本删掉某个组件
     * 是正常的，不该因此让整个功能装不上。
     */
    private static Set<Object> resolveBlocked(
            ClassLoader loader,
            SharedPreferences preferences
    ) {
        Set<Object> blocked = new LinkedHashSet<>();
        Class<?> idClass;
        try {
            idClass = Class.forName(ID_CLASS, false, loader);
        } catch (Throwable error) {
            Log.w(DouyinModule.TAG, "flux component id class absent", error);
            return Collections.emptySet();
        }

        StringBuilder missing = new StringBuilder();
        for (String name : FilterPreferences.readBlockedComponents(preferences)) {
            try {
                Field field = idClass.getField(name);
                if (!Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                Object value = field.get(null);
                if (value != null) {
                    blocked.add(value);
                }
            } catch (NoSuchFieldException absent) {
                if (missing.length() > 0) {
                    missing.append(',');
                }
                missing.append(name);
            } catch (Throwable error) {
                Log.w(DouyinModule.TAG, "read flux component id failed: " + name, error);
            }
        }
        if (missing.length() > 0) {
            Log.i(DouyinModule.TAG,
                    "flux component ids not present in this version: " + missing);
        }
        return blocked;
    }

    /**
     * 从宿主返回的集合里摘掉黑名单。
     *
     * 两种情况都要应付：集合可变就直接改（宿主持有同一个实例，改完即生效）；
     * 不可变（比如 Collections.unmodifiableSet 或 singleton）就复制一份再摘。
     * 参考项目在这点上没做防护，遇到不可变集合会抛 UnsupportedOperationException。
     */
    private static Object removeComponents(Object result, Set<Object> blocked) {
        if (!(result instanceof Set<?> source)) {
            return result;
        }
        if (source.isEmpty() || Collections.disjoint(source, blocked)) {
            // 快速路径：没什么可摘的，原样还回去，不复制
            return result;
        }
        try {
            @SuppressWarnings("unchecked")
            Set<Object> mutable = (Set<Object>) source;
            mutable.removeAll(blocked);
            return mutable;
        } catch (UnsupportedOperationException immutable) {
            Set<Object> copy = new LinkedHashSet<>(source);
            copy.removeAll(blocked);
            return copy;
        }
    }
}
