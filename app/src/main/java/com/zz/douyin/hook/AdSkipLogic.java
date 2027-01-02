package com.zz.douyin.hook;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 广告跳过的纯逻辑：形态匹配与时长估算，不依赖 Android，便于单测。
 *
 * <p>宿主混淆方法名跨版本轮换（41.6→41.7 实测），按名字硬编码必然落空；
 * 这里只按签名形态筛：void、2 参、首参类型带事件回调
 * {@code void(String, JSONObject)}、次参为抽象回调类型。
 */
final class AdSkipLogic {
    private AdSkipLogic() {
    }

    /** 首参类型上的事件回调方法；找不到返回 null。 */
    static Method eventMethodOf(Class<?> requestType) {
        if (requestType == null) {
            return null;
        }
        for (Class<?> type = requestType; type != null; type = type.getSuperclass()) {
            for (Method method : type.getDeclaredMethods()) {
                Class<?>[] params = method.getParameterTypes();
                if (method.getReturnType() == void.class
                        && params.length == 2
                        && params[0] == String.class
                        && "org.json.JSONObject".equals(params[1].getName())) {
                    return method;
                }
            }
        }
        return null;
    }

    /** 从实现类声明方法中筛广告入口（load/show/destroy 同形态，一并拦截）。 */
    static List<Method> selectAdMethods(Method[] declared) {
        List<Method> selected = new ArrayList<>();
        if (declared == null) {
            return selected;
        }
        for (Method method : declared) {
            Class<?>[] params = method.getParameterTypes();
            if (method.getReturnType() != void.class || params.length != 2) {
                continue;
            }
            if (Modifier.isStatic(method.getModifiers())) {
                continue;
            }
            if (eventMethodOf(params[0]) == null) {
                continue;
            }
            Class<?> callback = params[1];
            if (!callback.isInterface() && !Modifier.isAbstract(callback.getModifiers())) {
                continue;
            }
            selected.add(method);
        }
        return selected;
    }

    /**
     * 短剧锚点形态兜底：无参、返回 Aweme 类型的唯一方法。
     * 不唯一或没有都返回 null（探测不到不注入）。
     */
    static Method selectPlayletGetter(Method[] declared) {
        Method found = null;
        if (declared == null) {
            return null;
        }
        for (Method method : declared) {
            if (method.getParameterTypes().length == 0
                    && method.getReturnType().getName().endsWith(".Aweme")) {
                if (found != null) {
                    return null;
                }
                found = method;
            }
        }
        return found;
    }

    /** 短剧锚点形态候选个数：0 未找到、1 唯一、>1 不唯一（诊断分级用）。 */
    static int countPlayletGetters(Method[] declared) {
        int count = 0;
        if (declared == null) {
            return 0;
        }
        for (Method method : declared) {
            if (method.getParameterTypes().length == 0
                    && method.getReturnType().getName().endsWith(".Aweme")) {
                count++;
            }
        }
        return count;
    }

    /**
     * close 延迟秒数：请求对象 int 字段里 5~120 的最大值（疑似广告时长），
     * 封顶 30 秒；没有可用值时 1 秒。按真实时长判定的游戏可能不发奖，
     * 这是启发式，日志里会写明用的秒数。
     */
    static int guessCloseDelaySeconds(int[] intFieldValues) {
        int best = 0;
        if (intFieldValues != null) {
            for (int value : intFieldValues) {
                if (value >= 5 && value <= 120 && value > best) {
                    best = value;
                }
            }
        }
        if (best == 0) {
            return 1;
        }
        return Math.min(best, 30);
    }

    /** close 事件的完成标记（不同游戏读的别名不同，一并置 true）。 */
    static Map<String, Boolean> closeFields() {
        Map<String, Boolean> fields = new LinkedHashMap<>();
        fields.put("isEnded", true);
        fields.put("isRewarded", true);
        fields.put("rewarded", true);
        fields.put("ended", true);
        return fields;
    }
}
