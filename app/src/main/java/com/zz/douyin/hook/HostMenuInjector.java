package com.zz.douyin.hook;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import com.zz.douyin.HookLog;

/**
 * 注入诊断日志 + 反射形状工具。
 *
 * <p>本类原是「往宿主面板 ViewGroup 里塞自造菜单行」的通用注入器（1726 行），
 * 后来评论/分享/长按入口全部改走宿主自己的数据链路（克隆宿主项），
 * View 树注入那套约 1300 行再无调用方，审查条目 41 删除。
 * 只保留外部仍在用的四个方法：{@link #log}、{@link #methodInHierarchy}、
 * {@link #shapeProblem}、{@link #activityOf}。
 *
 * <p>日志走 W 级（默认转发到 App 日志页），本类自己限速每秒 3 条 +
 * 3 秒同内容去重 + 超限计数汇总，不吃光 HookLog 配额。
 */
final class HostMenuInjector {

    static final String LOG_TAG = "MenuInject";

    private static final int MAX_LOG_PER_SECOND = 3;
    private static final long LOG_WINDOW_MS = 1_000L;
    private static final long DEDUPE_MS = 3_000L;

    private static long windowStart;
    private static int sent;
    private static int suppressed;
    private static String lastMessage = "";
    private static long lastMessageAt;

    private HostMenuInjector() {
    }


    /** 一条注入诊断：W 级（默认转发）、限速、去重。只用于失败/异常。 */
    static void log(String message) {
        emit(message, true);
    }

    /** 成功路径诊断：I 级，只在详细日志开关开时转发，不刷屏。 */
    static void info(String message) {
        emit(message, false);
    }

    private static synchronized void emit(String message, boolean warn) {
        if (message == null || message.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (message.equals(lastMessage) && now - lastMessageAt < DEDUPE_MS) {
            return;
        }
        if (now - windowStart >= LOG_WINDOW_MS) {
            windowStart = now;
            sent = 0;
            // 被限流的诊断条数不再单独刷一行（2026-12-25 收敛）：
            // 关键节点（注入成功/失败）各自有日志，丢弃计数只进 logcat。
            if (suppressed > 0) {
                android.util.Log.i(LOG_TAG, "注入诊断限流丢弃 " + suppressed + " 条");
                suppressed = 0;
            }
        }
        if (sent >= MAX_LOG_PER_SECOND) {
            suppressed++;
            return;
        }
        sent++;
        lastMessage = message;
        lastMessageAt = now;
        if (warn) {
            HookLog.w(LOG_TAG, message);
        } else {
            HookLog.i(LOG_TAG, message);
        }
    }

    /** 在类继承链上找声明的方法（子类没有就往父类找）。找不到返回 null。 */
    static Method methodInHierarchy(Class<?> owner, String name, Class<?>[] parameters) {
        for (Class<?> type = owner; type != null; type = type.getSuperclass()) {
            try {
                return type.getDeclaredMethod(name, parameters);
            } catch (NoSuchMethodException | SecurityException absent) {
                // 继续往父类找
            }
        }
        return null;
    }


    /**
     * 方法形状校验：非静态、非抽象、非原生，且返回类型符合预期。
     *
     * @return null 表示形状正确；否则是「方法不存在 / 是静态 / 返回类型不符」这类原因
     */
    static String shapeProblem(Method method, Class<?> expectedReturn) {
        if (method == null) {
            return "方法不存在";
        }
        int modifiers = method.getModifiers();
        if (Modifier.isStatic(modifiers)) {
            return "是静态方法";
        }
        if (Modifier.isAbstract(modifiers)) {
            return "是抽象方法";
        }
        if (Modifier.isNative(modifiers)) {
            return "是原生方法";
        }
        if (expectedReturn != null && method.getReturnType() != expectedReturn) {
            return "返回类型是 " + method.getReturnType().getName()
                    + "，期望 " + expectedReturn.getName();
        }
        return null;
    }

    // ---------------------------------------------------------------- 容器与注入


    /** 从 Context 链里剥出 Activity（hook 拿到的常是 ContextWrapper）。 */
    static Activity activityOf(Context context) {
        for (Context base = context; base instanceof ContextWrapper;
                base = ((ContextWrapper) base).getBaseContext()) {
            if (base instanceof Activity activity) {
                return activity;
            }
        }
        return context instanceof Activity activity ? activity : null;
    }
}
