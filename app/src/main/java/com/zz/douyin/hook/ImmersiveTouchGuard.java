package com.zz.douyin.hook;

import android.annotation.SuppressLint;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * 沉浸态触摸守卫。
 *
 * <p>两条 <b>互相独立</b> 的 hook，任一条装不上只影响自己的功能，不拖垮另一条：
 * <ol>
 *   <li>{@code LongPressLayout#dispatchTouchEvent} —— 沉浸态下临时压掉宿主的
 *       「长按弹菜单」开关，UP/CANCEL 时原样恢复。</li>
 *   <li>{@code ViewGroup#dispatchTransformedTouchEvent} —— 把发给「被我们隐藏的控件」的
 *       DOWN 挡掉，让视频层直接收到。</li>
 * </ol>
 *
 * <p>曾经的问题（已修）：两个开关字段是混淆名，宿主改版让 {@code getDeclaredField}
 * 抛异常时，旧 install 会把异常往上抛，<b>连带第二条 hook 一起不装</b> —— 用户看到的
 * 是沉浸页触摸整体异常，日志里只有一行 install 失败。现在字段缺失只降级第一条。
 *
 * <p>另一处已修：拦截器里 {@code (MotionEvent) getArgs().get(0)} 原来是无条件强转，
 * 签名一变就是 CCE，被 PROTECTIVE 静默吞掉 → 触摸相关功能全体无声失效。现在先做
 * instanceof 判断，不匹配就直接透传。
 */
final class ImmersiveTouchGuard {
    private static final Map<View, SavedGesture> LONG_PRESS_FLAGS = new WeakHashMap<>();
    private static Field menuEnabled;
    private static Field longClickEnabled;
    private static long blockedGestureTime;
    private static int blockedControls;
    /** DOWN 日志节流：这是每个触摸事件都会进来的路径，不能每次打一条。 */
    private static long lastDownLogTime;

    private ImmersiveTouchGuard() {
    }

    // LSPosed grants its injected module non-SDK access. This hook is never installed
    // in our settings app; verified in the Android 16 host process with API 102.
    @SuppressLint("SoonBlockedPrivateApi")
    static void install(DouyinModule module, ClassLoader loader) {
        Class<?> gestureClass;
        try {
            gestureClass = Class.forName(ImmersiveTouchPolicy.GESTURE_VIEW, false, loader);
        } catch (Throwable absent) {
            /* 两条 hook 互相独立（审查条目 38）：手势类不存在只降级长按抑制，
             * 隐藏控件触摸过滤不依赖它，必须照装 —— 旧代码在这里直接 return，
             * 与类注释「任一条装不上只影响自己的功能」矛盾。 */
            HostMenuInjector.log("触摸守卫降级：宿主没有 " + ImmersiveTouchPolicy.GESTURE_VIEW
                    + "，只保留隐藏控件触摸过滤 ← " + absent);
            hookHiddenTouchFilter(module);
            return;
        }

        menuEnabled = findField(gestureClass, "longPressEnable");
        longClickEnabled = findField(gestureClass, "enableLongClick");
        if (menuEnabled == null || longClickEnabled == null) {
            /* 混淆字段名变了。只放弃「压掉长按菜单」这一条，隐藏控件触摸过滤照装 ——
             * 后者不依赖这两个字段，不该陪着一起消失。
             */
            HostMenuInjector.log("触摸守卫降级：长按开关字段缺失（longPressEnable="
                    + (menuEnabled != null) + ", enableLongClick=" + (longClickEnabled != null)
                    + "），只保留隐藏控件触摸过滤");
            menuEnabled = null;
            longClickEnabled = null;
        }

        Method gestureDispatch = HostMenuInjector.methodInHierarchy(gestureClass,
                "dispatchTouchEvent", new Class<?>[]{MotionEvent.class});
        if (gestureDispatch == null) {
            HostMenuInjector.log("触摸守卫：LongPressLayout 没有 dispatchTouchEvent(MotionEvent)，"
                    + "跳过长按菜单抑制");
        } else if (gestureDispatch.getDeclaringClass() == View.class
                || gestureDispatch.getDeclaringClass() == ViewGroup.class) {
            /* methodInHierarchy 会一路爬到 View.dispatchTouchEvent（审查条目 38）：
             * 宿主哪天不再覆写，长按抑制就会变成 hook 全进程所有 View 的触摸分发。
             * 声明类是框架类就放弃这一条，隐藏过滤照装。 */
            HostMenuInjector.log("触摸守卫降级：dispatchTouchEvent 声明在 "
                    + gestureDispatch.getDeclaringClass().getName()
                    + "（宿主未覆写），跳过长按菜单抑制，只保留隐藏控件触摸过滤");
        } else {
            hookGestureDispatch(module, gestureDispatch);
        }

        hookHiddenTouchFilter(module);
    }

    private static void hookGestureDispatch(DouyinModule module, Method gestureDispatch) {
        module.hook(gestureDispatch)
                .setId("douyin-immersive-native-gesture")
                .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object self = chain.getThisObject();
                    Object first = chain.getArgs().isEmpty() ? null : chain.getArgs().get(0);
                    if (!(self instanceof View view) || !(first instanceof MotionEvent event)) {
                        return chain.proceed();
                    }
                    int action = event.getActionMasked();

                    if (action == MotionEvent.ACTION_DOWN
                            && menuEnabled != null && longClickEnabled != null) {
                        /* 这一段任何异常都不许冒出去：拦截器抛异常时 chain.proceed()
                         * 不会执行，这次触摸的原生处理就断了（表现为点了没反应）。
                         */
                        try {
                            restoreLongPress(view);
                            if (ImmersiveUi.isImmersiveGestureView(view)) {
                                SavedGesture saved = new SavedGesture(
                                        menuEnabled.getBoolean(view),
                                        longClickEnabled.getBoolean(view));
                                LONG_PRESS_FLAGS.put(view, saved);
                                boolean side = ImmersiveTouchPolicy.isSideLongPress(
                                        event.getX(), view.getWidth());
                                // Douyin evaluates speed/seek listeners before its generic menu flag.
                                menuEnabled.setBoolean(view, false);
                                longClickEnabled.setBoolean(view, saved.longClickEnabled && side);
                                logDownThrottled(event, side);
                            }
                        } catch (Throwable error) {
                            HostMenuInjector.log("触摸守卫按下处理失败 ← " + error);
                            LONG_PRESS_FLAGS.remove(view);
                        }
                    }

                    try {
                        return chain.proceed();
                    } finally {
                        if (action == MotionEvent.ACTION_UP
                                || action == MotionEvent.ACTION_CANCEL) {
                            try {
                                logLongPressFinished(view, event, action);
                                restoreLongPress(view);
                            } catch (Throwable error) {
                                HostMenuInjector.log("触摸守卫恢复失败 ← " + error);
                            }
                        }
                    }
                });
    }

    /**
     * 隐藏控件触摸过滤：不依赖长按字段，字段缺失时仍然要装。
     *
     * <p>{@code dispatchTransformedTouchEvent} 是全进程每个 ViewGroup 分发每个触摸事件
     * 都要过的方法，是这里频率最高的 hook —— 参数类型断言不能省。
     */
    private static void hookHiddenTouchFilter(DouyinModule module) {
        Method dispatchChild;
        try {
            dispatchChild = ViewGroup.class.getDeclaredMethod(
                    "dispatchTransformedTouchEvent", MotionEvent.class, boolean.class,
                    View.class, int.class);
        } catch (NoSuchMethodException absent) {
            HostMenuInjector.log("触摸守卫不可用：ViewGroup 没有 dispatchTransformedTouchEvent"
                    + " ← " + absent);
            return;
        }
        module.hook(dispatchChild)
                .setId("douyin-immersive-hidden-touch")
                .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    /*
                     * 廉价判断在前（条目 37）：这是全进程每个 ViewGroup
                     * 每个触摸事件都要过的 hook。沉浸未激活（绝大多数
                     * 时间）或不是 DOWN 时立刻透传，不拆参数、不走树。
                     */
                    if (!ImmersiveUi.isHiddenTouchGuardActive()) {
                        return chain.proceed();
                    }
                    Object first = chain.getArgs().size() > 0 ? chain.getArgs().get(0) : null;
                    if (!(first instanceof MotionEvent event)) {
                        return chain.proceed();
                    }
                    int action = event.getActionMasked();
                    if (action != MotionEvent.ACTION_DOWN
                            && action != MotionEvent.ACTION_POINTER_DOWN) {
                        return chain.proceed();
                    }
                    Object second = chain.getArgs().size() > 1 ? chain.getArgs().get(1) : null;
                    Object third = chain.getArgs().size() > 2 ? chain.getArgs().get(2) : null;
                    if (!(second instanceof Boolean)
                            || !(third instanceof View child)) {
                        return chain.proceed();
                    }
                    boolean cancel = (Boolean) second
                            || action == MotionEvent.ACTION_CANCEL;
                    // Once a target accepted DOWN, keep MOVE/UP/CANCEL flowing even if the
                    // renderer changes. Dropping UP could leave native fast playback engaged.
                    if (ImmersiveUi.shouldBlockHiddenTouch(child, cancel)) {
                        if (blockedGestureTime != event.getDownTime()) {
                            blockedGestureTime = event.getDownTime();
                            blockedControls = 0;
                        }
                        blockedControls++;
                        return false;
                    }
                    return chain.proceed();
                });
    }

    private static void logLongPressFinished(View view, MotionEvent event, int action) {
        SavedGesture saved = LONG_PRESS_FLAGS.get(view);
        if (saved == null || action != MotionEvent.ACTION_UP
                || event.getEventTime() - event.getDownTime() <= 500L) {
            return;
        }
        long position = readPosition(saved.engine);
        Log.d(DouyinModule.TAG, "immersive long press finished: heldMs="
                + (SystemClock.uptimeMillis() - saved.startedAt)
                + ", playbackDeltaMs=" + (position < 0 || saved.position < 0
                ? "unknown" : position - saved.position));
    }

    private static void logDownThrottled(MotionEvent event, boolean side) {
        long now = SystemClock.uptimeMillis();
        if (now - lastDownLogTime < 1000L) {
            return;
        }
        lastDownLogTime = now;
        Log.d(DouyinModule.TAG, "immersive gesture down: side=" + side
                + ", blockedControls="
                + (blockedGestureTime == event.getDownTime() ? blockedControls : 0));
    }

    private static Field findField(Class<?> owner, String name) {
        for (Class<?> type = owner; type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException | SecurityException absent) {
                // 继续往父类找
            }
        }
        return null;
    }

    private static void restoreLongPress(View view) {
        SavedGesture saved = LONG_PRESS_FLAGS.remove(view);
        if (saved == null || menuEnabled == null || longClickEnabled == null) {
            return;
        }
        try {
            menuEnabled.setBoolean(view, saved.menuEnabled);
            longClickEnabled.setBoolean(view, saved.longClickEnabled);
        } catch (IllegalAccessException | RuntimeException error) {
            HostMenuInjector.log("触摸守卫恢复字段失败 ← " + error);
        }
    }

    private static long readPosition(Object engine) {
        if (engine == null) {
            return -1L;
        }
        try {
            return ((Number) engine.getClass().getMethod("getCurrentPlaybackTime")
                    .invoke(engine)).longValue();
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return -1L;
        }
    }

    private static final class SavedGesture {
        final boolean menuEnabled;
        final boolean longClickEnabled;
        final Object engine = PlaybackState.engine();
        final long startedAt = SystemClock.uptimeMillis();
        final long position = readPosition(engine);

        SavedGesture(boolean menuEnabled, boolean longClickEnabled) {
            this.menuEnabled = menuEnabled;
            this.longClickEnabled = longClickEnabled;
        }
    }
}