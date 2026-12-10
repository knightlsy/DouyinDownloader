package com.zz.douyin.hook;

final class ImmersiveTouchPolicy {
    /** 宿主里接收「长按」的那个 View。install 用它做精确 Class.forName。 */
    static final String GESTURE_VIEW = "com.ss.android.ugc.aweme.feed.ui.LongPressLayout";

    private ImmersiveTouchPolicy() {
    }

    /**
     * 运行时识别手势视图。
     *
     * <p>不能只做全等比较：宿主把 LongPressLayout 搬到别的包、或实例是它的子类时，
     * 全等会让 GESTURE_PATHS 恒为空 —— 长按菜单抑制静默失效（不吞触摸，但功能没了）。
     * 精确名仍以 {@link #GESTURE_VIEW} 为准，这里只放宽「实例类名」的识别。
     */
    static boolean isGestureView(String className) {
        if (className == null) {
            return false;
        }
        return GESTURE_VIEW.equals(className) || className.endsWith("LongPressLayout");
    }

    static boolean shouldBlock(boolean hidden, boolean gesturePath, boolean cancel) {
        // Cancellation must reach an existing target so it can release its gesture state.
        return hidden && !gesturePath && !cancel;
    }

    static boolean isSideLongPress(float x, int width) {
        return width > 0 && x >= 0 && x <= width
                && (x <= width * 0.25f || x >= width * 0.75f);
    }
}
