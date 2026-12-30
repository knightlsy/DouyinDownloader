package com.zz.douyin.hook;

import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.zz.douyin.FilterPreferences;
import com.zz.douyin.HookLog;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.json.JSONObject;

/**
 * 短剧插播广告与小游戏激励广告跳过，两个独立开关，默认关。
 *
 * <p>锚点经 41.6.0/41.7.0 APK 静态核对（2026-12-30）：
 * 短剧 {@code AdInsertCacheCenter.LJ()} 两版一致；小游戏两个
 * AdApiServiceImpl 类全名两版一致但方法名轮换，走形态匹配。
 * 41.8.0 未核对（无 APK），锚点探测不到时不注入、只上报。
 *
 * <p>开关在进程启动时决定装不装，改开关要重启抖音；拦截时再现读一次，
 * 关掉后即使 hook 还在也不干预。
 */
final class AdSkipHooks {
    private static final String PLAYLET_CACHE =
            "com.ss.android.ugc.aweme.payment.insert.util.AdInsertCacheCenter";
    private static final String[] MINIGAME_IMPLS = {
            "com.tt.miniapphost.ad.api.AdApiServiceImpl",
            "com.minigame.merge.miniapp.ad.AdApiServiceImpl",
    };

    private static volatile boolean playletInstalled;
    private static volatile String playletFailure;
    private static volatile boolean minigameInstalled;
    private static volatile String minigameFailure;
    /** 回调伪造失败过的方法：本进程拉黑，后续放行原流程。 */
    private static final Set<String> BLACKLIST =
            Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private AdSkipHooks() {
    }

    static boolean isPlayletInstalled() {
        return playletInstalled;
    }

    static String playletFailure() {
        return playletFailure;
    }

    static boolean isMinigameInstalled() {
        return minigameInstalled;
    }

    static String minigameFailure() {
        return minigameFailure;
    }

    static void installPlaylet(DouyinModule module, ClassLoader loader,
                               SharedPreferences prefs) {
        if (!FilterPreferences.readAdSkipPlaylet(prefs)) {
            playletInstalled = true;
            module.log(Log.INFO, DouyinModule.TAG, "playlet ad skip off, skip");
            return;
        }
        try {
            Class<?> cache = Class.forName(PLAYLET_CACHE, false, loader);
            Method getter = null;
            try {
                Method lj = cache.getDeclaredMethod("LJ");
                if (lj.getReturnType().getName().endsWith(".Aweme")) {
                    getter = lj;
                }
            } catch (NoSuchMethodException ignored) {
                // 名字轮换时走形态兜底
            }
            if (getter == null) {
                getter = AdSkipLogic.selectPlayletGetter(cache.getDeclaredMethods());
            }
            if (getter == null) {
                playletFailure = "短剧广告锚点未探测到: " + PLAYLET_CACHE;
                HookFailure.record(HookFailure.METHOD_ABSENT,
                        "短剧广告跳过.AdInsertCacheCenter.LJ");
                return;
            }
            final Method target = getter;
            module.hook(target)
                    .setId("douyin-ad-skip-playlet")
                    .setExceptionMode(
                            DouyinModule.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        if (FilterPreferences.readAdSkipPlaylet(prefs)) {
                            return null;
                        }
                        return chain.proceed();
                    });
            playletInstalled = true;
            HookLog.i(DouyinModule.TAG, "短剧广告跳过已装载 锚点=" + target.getName());
        } catch (Throwable error) {
            playletFailure = "短剧广告跳过装载失败: " + error;
            HookFailure.record(HookFailure.TARGET_ABSENT,
                    "短剧广告跳过.AdInsertCacheCenter", error);
        }
    }

    static void installMinigame(DouyinModule module, ClassLoader loader,
                                SharedPreferences prefs) {
        if (!FilterPreferences.readAdSkipMinigame(prefs)) {
            minigameInstalled = true;
            module.log(Log.INFO, DouyinModule.TAG, "minigame ad skip off, skip");
            return;
        }
        List<String> failures = new ArrayList<>();
        int hooked = 0;
        for (String implName : MINIGAME_IMPLS) {
            try {
                Class<?> impl = Class.forName(implName, false, loader);
                List<Method> methods =
                        AdSkipLogic.selectAdMethods(impl.getDeclaredMethods());
                if (methods.isEmpty()) {
                    failures.add(implName + " 无形态匹配方法");
                    HookFailure.record(HookFailure.EMPTY_RESULT,
                            "小游戏广告跳过." + implName);
                    continue;
                }
                for (Method method : methods) {
                    hookMinigameMethod(module, method, prefs);
                    hooked++;
                }
            } catch (Throwable error) {
                failures.add(implName + ": " + error);
                HookFailure.record(HookFailure.TARGET_ABSENT,
                        "小游戏广告跳过." + implName, error);
            }
        }
        if (hooked == 0) {
            minigameFailure = "小游戏广告锚点未探测到: " + failures;
            return;
        }
        minigameInstalled = true;
        HookLog.i(DouyinModule.TAG, "小游戏广告跳过已装载 方法数=" + hooked
                + (failures.isEmpty() ? "" : " 部分失败=" + failures));
    }

    private static void hookMinigameMethod(DouyinModule module, Method method,
                                           SharedPreferences prefs) {
        String key = method.getDeclaringClass().getName() + "." + method.getName();
        module.hook(method)
                .setId("douyin-ad-skip-minigame-" + method.getName())
                .setExceptionMode(
                        DouyinModule.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    if (!FilterPreferences.readAdSkipMinigame(prefs)
                            || BLACKLIST.contains(key)) {
                        return chain.proceed();
                    }
                    Object request = chain.getArgs().isEmpty()
                            ? null : chain.getArgs().get(0);
                    try {
                        fabricate(request);
                        return null;
                    } catch (Throwable error) {
                        // 伪造失败就放行原流程并拉黑，避免广告不跳也不发奖
                        BLACKLIST.add(key);
                        HookFailure.record(HookFailure.ACCESS_DENIED,
                                "小游戏广告跳过." + key, error);
                        return chain.proceed();
                    }
                });
    }

    /** 回 loaded，延迟回 close（完成标记全置 true）。 */
    private static void fabricate(Object request) throws Exception {
        if (request == null) {
            throw new IllegalStateException("request null");
        }
        Method event = AdSkipLogic.eventMethodOf(request.getClass());
        if (event == null) {
            throw new NoSuchMethodException("event method absent");
        }
        event.setAccessible(true);
        event.invoke(request, "loaded", new JSONObject());
        int delaySeconds = AdSkipLogic.guessCloseDelaySeconds(intFields(request));
        HookLog.i(DouyinModule.TAG, "小游戏广告已拦截 close延迟=" + delaySeconds + "s");
        MAIN.postDelayed(() -> {
            try {
                JSONObject close = new JSONObject();
                for (Map.Entry<String, Boolean> field
                        : AdSkipLogic.closeFields().entrySet()) {
                    close.put(field.getKey(), field.getValue());
                }
                event.invoke(request, "close", close);
            } catch (Throwable error) {
                HookFailure.record(HookFailure.ACCESS_DENIED,
                        "小游戏广告跳过.close回调", error);
            }
        }, delaySeconds * 1000L);
    }

    private static int[] intFields(Object request) {
        List<Integer> values = new ArrayList<>();
        for (Class<?> type = request.getClass(); type != null;
             type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (field.getType() == int.class) {
                    try {
                        field.setAccessible(true);
                        values.add(field.getInt(request));
                    } catch (Throwable ignored) {
                        // 读不到的字段不影响其余估算
                    }
                }
            }
        }
        int[] result = new int[values.size()];
        for (int i = 0; i < values.size(); i++) {
            result[i] = values.get(i);
        }
        return result;
    }
}
