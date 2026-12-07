package com.zz.douyin.hook;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.TypedArray;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;

import com.zz.douyin.HookLog;

/**
 * 把我们自己的菜单行注入到抖音自己的面板里 —— 通用工具。
 *
 * ## 为什么必须注入而不是自己弹悬浮层
 *
 * 抖音评论长按弹窗是**独立 window 的全屏遮罩**。我们的悬浮按钮挂在
 * Activity 的 decorView 上，和它不在同一个 window，层级必然更低，
 * 位置怎么调都会被盖住（v1.16.8 已经试过挪到右侧上部，治不了根）。
 * 唯一的出路是把自己的 View 塞进宿主面板自己的 ViewGroup 里，
 * 和它的菜单项并列 —— 这样层级天然正确。
 *
 * ## 三条硬规矩（照 Doula 2.2 的 ShareToolsRepair 抄）
 *
 * 1. **不 inflate 宿主布局**：把自己的 View 加到宿主容器的父里
 *    （{@code View.getParent() → ViewGroup.addView}）。
 * 2. **幂等**：用 {@code findViewById(自己的锚点 id) == null} 判断是否已注入，
 *    面板/列表复用时不会加出第二份。
 * 3. **去重**：倒序移除同 id 的旧行（面板复用会留下上一轮的残影）。
 *
 * ## 锚点 id 与资源
 *
 * 锚点 id 用 {@link View#generateViewId()}（进程内唯一、不与宿主资源 id 冲突）。
 * **行本身完全用代码构造**（TextView + GradientDrawable），不 inflate 模块自己的
 * 布局、不碰模块资源 —— libxposed 下模块与宿主的资源 id 会冲突，
 * {@code ModuleResourceAccess.ensure()} 那套我们没有，纯代码构造最稳。
 *
 * ## 字段与方法一律按形状找，不写死名字
 *
 * 抖音每个大版本都会混淆字段名/方法名。字段按「非静态 + 类型是 View/ViewGroup
 * 及其子类」匹配（{@link #findViewField}），方法按「候选名 × 参数类型 × 返回类型」
 * 校验（{@link #methodInHierarchy} + {@link #shapeProblem}）。全部对不上就记一条
 * 日志说清楚试过什么，绝不猜。
 *
 * ## 日志
 *
 * HookLog 每秒只放 20 条（I/D 12 条）。这里所有诊断都走 W 级（默认转发），
 * 并且本类自己限速到每秒 3 条 + 3 秒内同内容去重 + 超限计数汇总，
 * 面板打开是低频事件，不会把配额吃光。
 */
final class HostMenuInjector {

    /** 日志 tag：App 侧日志页按它把注入诊断聚在一起。 */
    static final String LOG_TAG = "MenuInject";

    /** 我们自己行的 tag（双重保险：id 之外再按 tag 认）。 */
    static final String ROW_TAG = "douyin-menu-row";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final int MAX_LOG_PER_SECOND = 3;
    private static final long LOG_WINDOW_MS = 1_000L;
    private static final long DEDUPE_MS = 3_000L;
    /** 兜底文字色：抖音浅色面板的正文色。 */
    private static final int DEFAULT_TEXT_COLOR = 0xFF161823;

    private static long windowStart;
    private static int sent;
    private static int suppressed;
    private static String lastMessage = "";
    private static long lastMessageAt;

    private HostMenuInjector() {
    }

    // ---------------------------------------------------------------- 日志

    /** 一条注入诊断：W 级（默认转发）、限速、去重。 */
    static synchronized void log(String message) {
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
            if (suppressed > 0) {
                HookLog.w(LOG_TAG, "注入诊断限流：上一秒有 " + suppressed
                        + " 条被丢弃（本类每秒上限 " + MAX_LOG_PER_SECOND + " 条）");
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
        HookLog.w(LOG_TAG, message);
    }

    static void runOnMain(Runnable task) {
        MAIN.post(task);
    }

    /**
     * 延后一点再跑一遍。
     *
     * 面板的 View 在 onCreate / onViewCreated 那一刻常常还没 attach（拿不到父容器），
     * 评论区弹窗的根 View 也可能还没进 window。注入本身幂等 + 每次重新绑定，
     * 所以补一次延后重试是安全的。
     */
    static void runOnMainDelayed(Runnable task, long delayMillis) {
        MAIN.postDelayed(task, delayMillis);
    }

    // ---------------------------------------------------------------- 形状匹配

    /** 一次字段形状匹配的结果：成功带 field，失败带分类原因。 */
    static final class FieldMatch {
        final Field field;
        /** null 表示成功；否则是「没有候选 / 字段歧义」这类原因。 */
        final String failure;
        final int candidates;

        FieldMatch(Field field, String failure, int candidates) {
            this.field = field;
            this.failure = failure;
            this.candidates = candidates;
        }

        String describe() {
            if (field != null) {
                return field.getName() + ':' + field.getType().getName();
            }
            return failure == null ? "未知原因" : failure;
        }
    }

    /**
     * 按形状找「承载 View 的字段」：非静态，且类型是 View/ViewGroup 及其子类。
     *
     * 与 Doula 的 {@code HostMembers.panelField} 同一套判据（含「字段类型是接口
     * 且 View 实现了它」这一支）。**唯一一个才算命中**，多个就报歧义 ——
     * Fragment 这类基类往往同时有 mView / mContainer，歧义是常态，
     * 所以调用方必须准备好退回「生命周期给的 View」那条路。
     */
    /**
     * 给候选字段打分：越像「面板根容器」分越高。
     *
     * mDecor 直接 0 分排除 —— 那是 Dialog 的全屏 DecorView，往里塞任何东西都会
     * 跑到屏幕边缘（前面几版正是栽在这上面）。
     */
    private static int fieldScore(java.lang.reflect.Field field, Class<?> fieldType) {
        if ("mDecor".equals(field.getName())) {
            return 0;
        }
        if (fieldType.getName().contains("ConstraintLayout")) {
            return 100;
        }
        if (LinearLayout.class.isAssignableFrom(fieldType)) {
            return 90;
        }
        if (FrameLayout.class.isAssignableFrom(fieldType)) {
            return 80;
        }
        if (isListLikeType(fieldType.getName())) {
            return 5;
        }
        if (ViewGroup.class.isAssignableFrom(fieldType)) {
            return 70;
        }
        return 10;
    }

    private static boolean isListLikeType(String className) {
        return className.contains("RecyclerView")
                || className.contains("ScrollView")
                || className.contains("ViewPager")
                || className.contains("ListView");
    }

    static FieldMatch findViewField(Class<?> owner) {
        if (owner == null) {
            return new FieldMatch(null, "宿主对象为空", 0);
        }
        Field found = null;
        int matched = 0;
        StringBuilder names = new StringBuilder();
        for (Class<?> type = owner; type != null && type != Object.class;
                type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                Class<?> fieldType = field.getType();
                boolean viewLike = View.class.isAssignableFrom(fieldType)
                        || (fieldType.isInterface()
                        && fieldType.isAssignableFrom(View.class));
                if (!viewLike) {
                    continue;
                }
                matched++;
                if (names.length() < 140) {
                    if (names.length() > 0) {
                        names.append(',');
                    }
                    names.append(field.getName())
                            .append(':')
                            .append(fieldType.getSimpleName());
                }
                if (found == null) {
                    found = field;
                }
            }
        }
        if (matched == 0) {
            return new FieldMatch(null, "没有 View/ViewGroup 类型的非静态字段", 0);
        }
        if (matched > 1) {
            /* 多候选时不要直接放弃 —— 按类型挑最像「面板根容器」的那个。
             *
             * 真机日志里 DialogPanel 有 9 个 View 字段：
             *   B:View f:View g:ViewGroup h:ViewGroup i:RecyclerView
             *   j:RecyclerView k:ConstraintLayout n:View mDecor:View
             * 其中 k 才是面板根，mDecor 是 Dialog 的全屏 DecorView（必须排除），
             * 两个 RecyclerView 是联系人行之类的列表。原来一报歧义就返回 null，
             * 只能退回 Dialog decor 再靠 BFS 猜，绕了一大圈。
             */
            Field best = null;
            int bestScore = -1;
            boolean tie = false;
            for (Class<?> type = owner; type != null && type != Object.class;
                    type = type.getSuperclass()) {
                for (Field field : type.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    Class<?> fieldType = field.getType();
                    boolean viewLike = View.class.isAssignableFrom(fieldType)
                            || (fieldType.isInterface()
                            && fieldType.isAssignableFrom(View.class));
                    if (!viewLike) {
                        continue;
                    }
                    int score = fieldScore(field, fieldType);
                    if (score <= 0) {
                        continue;
                    }
                    /* 关键：把「这个 View 实际有多大一棵子树」算进分数。
                     *
                     * 只按类型选会选错 —— 真机日志里 k:ConstraintLayout 被选中了，
                     * 但它只有 1 个子 View（是外层壳），而真正的面板根有 6 个。
                     * 注入进外层壳，行就压在头像上。
                     *
                     * 读出字段值数子孙 View，子树越大概率越是面板根。
                     */
                    int subtree = 0;
                    try {
                        field.setAccessible(true);
                        Object value = field.get(owner);
                        if (value instanceof View valueView) {
                            subtree = descendantsOf(valueView, 0);
                        }
                    } catch (Throwable ignored) {
                        // 读不出来就只按类型分
                    }
                    score = score * 100 + Math.min(subtree, 99);
                    if (score > bestScore) {
                        bestScore = score;
                        best = field;
                        tie = false;
                    } else if (score == bestScore) {
                        tie = true;
                    }
                }
            }
            if (best == null) {
                return new FieldMatch(null,
                        "字段歧义且没有可用容器（" + matched + " 个候选 " + names + "）", matched);
            }
            if (tie) {
                return new FieldMatch(null,
                        "字段歧义：最高分并列（" + matched + " 个候选 " + names + "）", matched);
            }
            try {
                best.setAccessible(true);
            } catch (RuntimeException denied) {
                return new FieldMatch(null, "字段不可访问: " + best.getName(), matched);
            }
            return new FieldMatch(best, null, matched);
        }
        try {
            found.setAccessible(true);
        } catch (RuntimeException denied) {
            return new FieldMatch(null, "字段不可访问: " + found.getName(), matched);
        }
        return new FieldMatch(found, null, matched);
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

    /** View 的父容器，不是 ViewGroup 就是 null。 */
    static ViewGroup parentGroup(View view) {
        if (view == null) {
            return null;
        }
        Object parent = view.getParent();
        return parent instanceof ViewGroup group ? group : null;
    }

    /**
     * 从整个窗口的 DecorView 里往下钻，找到**面板自己的内容容器**。
     *
     * 为什么不能直接往 DecorView 里塞：DecorView 是全屏的 FrameLayout，往它里面
     * addView 的结果就是那一行出现在屏幕最边缘（真机上看到的是左上角一小条），
     * 和面板本身毫无关系。用户要的是「跟面板里的其它操作并列」，所以必须钻到
     * 真正承载面板内容的那个容器里。
     *
     * 判据（从 android.R.id.content 往下做 BFS）：
     * - 是垂直 LinearLayout（面板基本都是竖向罗列：标题 / 联系人 / 操作按钮）
     * - 至少 3 个子 View（标题、列表、按钮区之类）
     * - 高度不超过屏幕的 85%（排除全屏的根容器）
     * - 不是列表类容器
     *
     * 找不到就返回 content 本身（至少是内容层，不会跑到屏幕边缘去）。
     */
    static ViewGroup findPanelContainer(View decor) {
        if (!(decor instanceof ViewGroup)) {
            return null;
        }
        View contentView = null;
        try {
            contentView = decor.findViewById(android.R.id.content);
        } catch (Throwable ignored) {
            // 拿不到就退回 decor 自己
        }
        ViewGroup start = contentView instanceof ViewGroup group ? group : (ViewGroup) decor;

        /* 收集所有候选，最后取「子孙 View 最多」的那个，而不是第一个命中的。
         *
         * 为什么：BFS 第一个命中的往往是联系人头像行 —— 那一行有 6 个头像，
         * childCount ≥ 3 就通过了判据，结果注入的行直接压在第一个头像上
         * （v1.16.13 真机截图就是这个现象）。真正的面板根是整个面板里子孙
         * 最多的容器：它下面挂着标题、联系人行、底部图标区。
         */
        java.util.ArrayDeque<ViewGroup> queue = new java.util.ArrayDeque<>();
        java.util.Set<ViewGroup> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        queue.add(start);
        seen.add(start);
        ViewGroup best = null;
        int bestScore = -1;
        int visited = 0;
        while (!queue.isEmpty() && visited < 300) {
            ViewGroup current = queue.poll();
            visited++;
            if (current != start && isPanelLike(current)) {
                int score = descendants(current, 0);
                if (score > bestScore) {
                    bestScore = score;
                    best = current;
                }
            }
            for (int i = 0; i < current.getChildCount(); i++) {
                View child = current.getChildAt(i);
                if (child instanceof ViewGroup childGroup && !isListLike(childGroup)
                        && seen.add(childGroup)) {
                    queue.add(childGroup);
                }
            }
        }
        if (best != null) {
            log("注入：选面板容器 " + best.getClass().getSimpleName()
                    + " 子View=" + best.getChildCount() + " 子孙=" + bestScore
                    + "（候选按子孙数取最大）");
            return best;
        }
        log("注入：没找到更贴切的面板容器，退回内容层 " + start.getClass().getSimpleName());
        return start;
    }

    /** 数一个容器下面一共有多少个 View（含自己），用来判断「谁才是面板根」。 */
    private static int descendants(ViewGroup group, int depth) {
        if (depth > 8) {
            return 1;
        }
        int total = 1;
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            total += child instanceof ViewGroup childGroup
                    ? descendants(childGroup, depth + 1) : 1;
        }
        return total;
    }

    /**
     * 长得像面板内容容器：有若干子 View、不是列表、不是全屏。
     *
     * 不限定 LinearLayout —— 分享面板的内容层可能是 ConstraintLayout/CustomLayout，
     * 只认 LinearLayout 会一路找不到、最后退回全屏根容器（就回到「注入到左上角」了）。
     * 横向 LinearLayout 排除掉（那是图标一排，塞竖向的行走不通）。
     */
    /** 直接子 View 里有没有 TextView（面板的标题/操作名都在直接一层）。 */
    private static boolean hasDirectText(ViewGroup group) {
        for (int i = 0; i < group.getChildCount(); i++) {
            if (group.getChildAt(i) instanceof TextView) {
                return true;
            }
        }
        // 层层包裹的情况放宽一次：子容器里有文字也算
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child instanceof ViewGroup childGroup && hasDirectText(childGroup)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPanelLike(ViewGroup group) {
        if (isListLike(group)) {
            return false;
        }
        if (group.getChildCount() < 3) {
            return false;
        }
        // 面板里一定有文字（标题/联系人名/操作名）。纯头像行没有直接 TextView
        // 子 View，靠这条再滤掉一层。
        if (!hasDirectText(group)) {
            return false;
        }
        if (group instanceof LinearLayout
                && ((LinearLayout) group).getOrientation() == LinearLayout.HORIZONTAL) {
            return false;
        }
        int height = group.getHeight();
        // 高度未知（还没 layout）时按「可能是」处理，宁可选一层下来也别退回全屏根
        return height <= 0 || height < screenHeight(group) * 0.85f;
    }

    private static int screenHeight(View view) {
        try {
            return view.getResources().getDisplayMetrics().heightPixels;
        } catch (Throwable ignored) {
            return 2400;
        }
    }

    /**
     * 从某个 View 往上爬，找到**第一个能塞子 View 的容器**。
     *
     * 为什么需要它：分享面板里「分享给」那一排头像是 RecyclerView，承载 View 的
     * 父容器往往就是它。直接往里 addView 是无效的 —— RecyclerView 的子 View 由
     * LayoutManager 和 Adapter 管理，每次 layout 会把非 adapter 的子 View 重排掉，
     * 表现就是注入的行「加进去了但看不见 / 被原来的内容挡住」。
     *
     * 所以要跳过所有列表类容器，一直在祖先链上找到第一个普通的 ViewGroup
     * （通常是面板的垂直 LinearLayout），往那里塞才真的显示得出来。
     *
     * @return 可注入的容器；爬到顶都没有就返回 null（调用方应放弃并记日志）
     */
    static ViewGroup climbToInjectable(View start) {
        View current = start;
        for (int depth = 0; current != null && depth < 12; depth++) {
            Object parent = current.getParent();
            if (!(parent instanceof ViewGroup group)) {
                return null;
            }
            if (!isListLike(group)) {
                return group;
            }
            log("注入：跳过列表容器 " + group.getClass().getSimpleName() + "（第 "
                    + (depth + 1) + " 层），继续往上找");
            current = group;
        }
        return null;
    }

    /** 列表/滚动类容器不能直接塞子 View（会破坏它们的布局语义）。 */
    static boolean isListLike(View view) {
        String name = view.getClass().getName();
        return name.contains("RecyclerView")
                || name.contains("ScrollView")
                || name.contains("ViewPager")
                || name.contains("ListView");
    }

    /**
     * 幂等注入一行，返回**容器里真正生效的那一行**。
     *
     * 已有同 id 的行就不重复 addView（面板/列表复用时不会加出第二份），
     * 并倒序清掉同 id 的多余旧行。调用方拿到返回值后必须再
     * {@link #bind} 一次 —— 复用出来的旧行里装的还是上一条数据的点击监听。
     *
     * @return 容器里的那一行（已有的或刚加的）
     */
    /**
     * 每个容器上一次注入的时间戳。
     *
     * 为什么需要：分享面板/长按弹窗的生命周期方法（onCreate / onCreateView /
     * onViewCreated / onStart）都 hook 了，每个都会走到注入。宿主在动画/复用时
     * 会反复回调，如果每次都 addView 再被移除，屏幕上就是那一行在闪。
     *
     * 同一个容器在 THROTTLE_MS 内只注入一次；WeakHashMap 保证不把面板 View 泄漏住。
     */
    private static final java.util.Map<ViewGroup, Long> LAST_INJECT =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private static final long THROTTLE_MS = 800L;

    static View attach(ViewGroup container, View row, int anchorId) {
        View target = container.findViewById(anchorId);
        if (target == null) {
            if (isListLike(container)) {
                // 走到这里说明容器选错了（climbToInjectable 本该拦住）
                log("注入放弃：最终容器仍是列表类 " + container.getClass().getName());
                return null;
            }
            // 已经在容器里的行（按 tag 找，防止 id 被宿主重置）也算注入过了
            for (int i = 0; i < container.getChildCount(); i++) {
                View child = container.getChildAt(i);
                if (child != null && ROW_TAG.equals(child.getTag())) {
                    return child;
                }
            }
            Long last = LAST_INJECT.get(container);
            long now = System.currentTimeMillis();
            if (last != null && now - last < THROTTLE_MS) {
                return null;   // 刚注入过，这一轮跳过，避免反复增删造成闪烁
            }
            LAST_INJECT.put(container, now);
            ViewGroup.LayoutParams params = layoutParamsFor(container);
            /* 插到**内容末尾**，不是最前面。
             *
             * 之前插 index 0，真机上的结果是把「分享给」标题和第一个联系人整个盖住。
             * 面板的第一位是标题区，任何内容都不该往那儿放。追加到最后则紧跟在
             * 抖音自己的分享渠道后面，既不挡东西，也不会像注进 RecyclerView 那样被裁。
             */
            if (params == null) {
                container.addView(row, container.getChildCount());
            } else {
                container.addView(row, container.getChildCount(), params);
            }
            // 后加的子 View 在某些自定义容器里会被已有内容盖住，抬到最前并重排
            row.bringToFront();
            container.requestLayout();
            container.invalidate();
            log("注入完成：容器=" + container.getClass().getSimpleName()
                    + " 原有子View=" + (container.getChildCount() - 1));
            target = row;
        }
        // 倒序清掉同 id 的旧行（面板复用会留下上一轮的残影）
        for (int index = container.getChildCount() - 1; index >= 0; index--) {
            View child = container.getChildAt(index);
            if (child != target && child.getId() == anchorId) {
                container.removeViewAt(index);
            }
        }
        return target;
    }

    /**
     * 把文案和点击监听重新绑到行上（每次注入都要调一遍）。
     *
     * 只认 TextView 子项（第一个子项是分隔线，跳过）；多出来的旧子项置为 GONE，
     * 免得上一次有 2 个入口、这一次只有 1 个时留下一个点了没反应的僵尸项。
     */
    static void bind(
            View row,
            List<CharSequence> labels,
            List<View.OnClickListener> listeners
    ) {
        if (!(row instanceof ViewGroup group)) {
            return;
        }
        int index = 0;
        for (int child = 0; child < group.getChildCount(); child++) {
            View view = group.getChildAt(child);
            if (!(view instanceof TextView item)) {
                continue;
            }
            if (index < labels.size() && index < listeners.size()) {
                item.setText(labels.get(index));
                item.setOnClickListener(listeners.get(index));
                item.setVisibility(View.VISIBLE);
            } else {
                item.setVisibility(View.GONE);
            }
            index++;
        }
    }

    /**
     * 抄一个兄弟节点的布局参数。
     *
     * 比「自己造一个」可靠得多：容器可能是 ConstraintLayout / 自定义 ViewGroup，
     * 它们只认自己的 LayoutParams 子类，硬塞 MarginLayoutParams 会被当成非法参数，
     * 宽度约束全部失效 —— 真机上的表现就是这一行只占左边一小块。
     * 拿宿主的子 View 当模板，至少保证布局类型是对的。
     */
    private static ViewGroup.LayoutParams copySiblingLayoutParams(ViewGroup container) {
        for (int i = 0; i < container.getChildCount(); i++) {
            View child = container.getChildAt(i);
            if (child == null || ROW_TAG.equals(child.getTag())) {
                continue;
            }
            ViewGroup.LayoutParams source = child.getLayoutParams();
            if (source == null) {
                continue;
            }
            try {
                // LayoutParams 的 copy 构造器在各子类里都有
                return source.getClass()
                        .getConstructor(ViewGroup.LayoutParams.class)
                        .newInstance(source);
            } catch (Throwable ignored) {
                // 没有 copy 构造器就退回默认参数
            }
            // 注意：ViewGroup 没有 generateLayoutParams(LayoutParams) 这个方法
            // （只有 generateLayoutParams(AttributeSet) 和 generateDefaultLayoutParams），
            // 所以这里不能靠它兜底，直接继续下一轮循环/最后兜底。
        }
        return null;
    }

    /**
     * 给 ConstraintLayout 造一套带约束的 LayoutParams。
     *
     * 这是最后一块拼图：ConstraintLayout 的子 View **必须有约束**，一个约束都没有
     * 的话它会被摆到 (0,0)，也就是左上角 —— 真机日志证实容器就是 ConstraintLayout
     * （子View=6），而注入的行一直出现在左上角/压着头像，正是这个原因。
     *
     * 用反射而不是编译期依赖 androidx.constraintlayout：hook 层是纯 Java，
     * 不希望为一个 LayoutParams 引入整个库。
     *
     * 约束方案：左右贴父容器 + 贴底。贴底是为了不压住「分享给」标题和联系人行。
     */
    private static ViewGroup.LayoutParams constraintLayoutParams(ViewGroup container, int width) {
        try {
            /* 关键：不要 Class.forName("androidx.constraintlayout...LayoutParams")。
             *
             * 真机日志：ClassNotFoundException: androidx.constraintlayout.widget.
             * ConstraintLayout$LayoutParams —— 因为这里是模块自己的 ClassLoader，
             * 而 ConstraintLayout 是打进抖音 APK 里的，模块的 ClassLoader 看不到它。
             *
             * 正解：让容器自己生成默认 LayoutParams —— ConstraintLayout 会返回
             * ConstraintLayout.LayoutParams，类型天然正确，不需要加载任何类。
             */
            /* generateDefaultLayoutParams() 在 ViewGroup 里是 protected，
             * 外部类不能直接调，只能反射。它会按容器自己的类型生成参数
             * （ConstraintLayout 就返回 ConstraintLayout.LayoutParams）。
             */
            ViewGroup.LayoutParams params = null;
            for (Class<?> type = container.getClass();
                    type != null && type != Object.class; type = type.getSuperclass()) {
                try {
                    java.lang.reflect.Method creator =
                            type.getDeclaredMethod("generateDefaultLayoutParams");
                    creator.setAccessible(true);
                    Object created = creator.invoke(container);
                    if (created instanceof ViewGroup.LayoutParams createdParams) {
                        params = createdParams;
                        break;
                    }
                } catch (Throwable ignored) {
                    // 继续往父类找
                }
            }
            if (params == null) {
                log("注入：容器没有默认 LayoutParams，放弃约束方案");
                return null;
            }
            params.width = width;
            params.height = ViewGroup.LayoutParams.WRAP_CONTENT;

            /* 约束：左右贴父容器 + 贴底并留出底部图标行的高度。
             *
             * 一个约束都没有的话 ConstraintLayout 会把子 View 摆在 (0,0) ——
             * 左上角、压住「分享给」标题和联系人。这就是前几版一直贴在左上角的原因。
             *
             * 用实际拿到的 params.getClass() 反射设字段（就是 ConstraintLayout$LayoutParams），
             * 沿继承链找，各版本约束名不一定齐全，能设几条设几条，最后读回条数校验。
             */
            Class<?> paramsClass = params.getClass();
            int applied = 0;
            applied += setIntField(paramsClass, params, "leftToLeft", -1);
            applied += setIntField(paramsClass, params, "leftToStart", -1);
            applied += setIntField(paramsClass, params, "rightToRight", -1);
            applied += setIntField(paramsClass, params, "rightToEnd", -1);
            applied += setIntField(paramsClass, params, "bottomToBottom", -1);
            try {
                java.lang.reflect.Field margin = findField(paramsClass, "bottomMargin");
                if (margin != null) {
                    margin.setAccessible(true);
                    margin.setInt(params, dp(container.getContext(), 130));
                }
            } catch (Throwable ignored) {
                // 边距设不上只是位置紧一点，不影响显示
            }
            if (applied == 0) {
                log("注入：约束字段一个都没设上（" + paramsClass.getSimpleName()
                        + "），行会留在左上角");
            } else {
                log("注入：约束已设 " + applied + " 条，参数类型="
                        + paramsClass.getSimpleName() + "，宽度=" + width);
            }
            return params;
        } catch (Throwable error) {
            log("注入：ConstraintLayout 参数构造失败 ← " + error);
            return null;
        }
    }

    /**
     * 找面板最下方那排「图标 + 文字」的横向操作行。
     *
     * 用户要的是：下载按钮跟「转发到日常 / 推荐 / 私信」这些并排，长得像原生。
     * 所以不能往面板里加一整行文字，要往那个横向行里插一个同样式的小项。
     *
     * 判据：横向 LinearLayout（或 horizontal 的 ViewGroup），子 View ≥ 3，
     * 且子 View 里能找到文字（每个图标下面都有个短标签）。
     */
    static ViewGroup findActionRow(ViewGroup root) {
        java.util.ArrayDeque<ViewGroup> queue = new java.util.ArrayDeque<>();
        java.util.Set<ViewGroup> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        queue.add(root);
        seen.add(root);
        ViewGroup best = null;
        int visited = 0;
        // 把每个横向行都记下来（最多 8 条），一次看清面板结构，
        // 不用每次靠猜
        StringBuilder candidates = new StringBuilder();
        int candidateCount = 0;
        while (!queue.isEmpty() && visited < 200) {
            ViewGroup current = queue.poll();
            visited++;
            if (current != root && isHorizontalRow(current)) {
                boolean text = hasDirectText(current);
                int rowScore = actionRowScore(current, text);
                candidateCount++;
                if (candidates.length() < 300) {
                    candidates.append(candidates.length() > 0 ? " | " : "")
                            .append(current.getClass().getSimpleName())
                            .append("#").append(current.getChildCount())
                            .append(text ? "/有字" : "/无字")
                            .append("@y").append(current.getTop())
                            .append("/分").append(rowScore);
                }
                if (rowScore > 0) {
                    int bestScore = best == null ? -1 : actionRowScore(best, hasDirectText(best));
                    if (rowScore > bestScore) {
                        best = current;
                    } else if (rowScore == bestScore && current.getTop() > best.getTop()) {
                        best = current;
                    }
                }
            }
            for (int i = 0; i < current.getChildCount(); i++) {
                View child = current.getChildAt(i);
                if (child instanceof ViewGroup childGroup && !isListLike(childGroup)
                        && seen.add(childGroup)) {
                    queue.add(childGroup);
                }
            }
        }
        log("注入：横向行候选 " + candidateCount + " 个 → " + candidates
                + (best == null ? " ；没有可用的操作行"
                : " ；选中 " + best.getClass().getSimpleName()
                + "#" + best.getChildCount()));
        return best;
    }

    /** 横向排列、子 View 至少 3 个。 */
    /**
     * 给横向行打分：分辨「底部操作行」和「顶部联系人行」。
     *
     * 真机日志：注入挑中了 IMShareTopAreaView —— 名字带 Top，就是面板顶部那块
     * （「分享给」标题 + 联系人头像），所以一直压在头像上。带 Top / Contact /
     * Recent / Avatar / Header 的一律排除；带 Bottom / Action / Channel / Icon
     * 的才是底部那排操作按钮。返回 0 表示不可用。
     */
    private static int actionRowScore(ViewGroup row, boolean hasText) {
        if (!hasText) {
            return 0;
        }
        String name = row.getClass().getSimpleName().toLowerCase(java.util.Locale.US);
        if (name.contains("top") || name.contains("contact") || name.contains("recent")
                || name.contains("avatar") || name.contains("header")) {
            return 0;
        }
        int score = 50;
        if (name.contains("bottom")) {
            score += 50;
        }
        if (name.contains("action") || name.contains("channel")
                || name.contains("icon") || name.contains("tool")) {
            score += 40;
        }
        if (row.getChildCount() >= 4) {
            score += 5;
        }
        if (row.getTop() > 0) {
            score += Math.min(row.getTop() / 100, 20);
        }
        return score;
    }

    private static boolean isHorizontalRow(ViewGroup group) {
        // 注意：这里**不再**直接排除列表类。抖音的底部操作行很可能就是
        // RecyclerView —— 上一版因为 isListLike 把它挡掉，结果只好退回顶部的
        // 联系人行（IMShareTopAreaView），压在头像上。
        if (group.getChildCount() < 2) {
            return false;
        }
        if (group.getChildCount() < 3) {
            return false;
        }
        if (group instanceof LinearLayout) {
            return ((LinearLayout) group).getOrientation() == LinearLayout.HORIZONTAL;
        }
        // 非 LinearLayout 的横向行：子 View 高度相近、横向铺开
        View first = group.getChildAt(0);
        View second = group.getChildAt(1);
        if (first == null || second == null) {
            return false;
        }
        return second.getLeft() >= first.getRight() - dp(first.getContext(), 8);
    }

    /**
     * 造一个和宿主底部图标同样式的项：上面图标、下面文字，竖排居中。
     *
     * 图标不用图片资源（模块没有对应 drawable，也避免 R.id 冲突），
     * 直接用文本箭头当图标，字号放大 —— 在深色面板上和原生图标观感接近。
     */
    static View buildActionItem(
            Context context,
            String glyph,
            String label,
            int anchorId,
            View.OnClickListener listener
    ) {
        LinearLayout item = new LinearLayout(context);
        item.setId(anchorId);
        item.setTag(ROW_TAG);
        item.setOrientation(LinearLayout.VERTICAL);
        item.setGravity(Gravity.CENTER_HORIZONTAL);
        item.setPadding(dp(context, 4), dp(context, 6), dp(context, 4), dp(context, 6));
        item.setClickable(true);
        item.setFocusable(true);

        TextView icon = new TextView(context);
        icon.setText(glyph);
        icon.setTextColor(0xFFFFFFFF);
        icon.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f);
        icon.setGravity(Gravity.CENTER);
        icon.setIncludeFontPadding(false);
        item.addView(icon, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        TextView text = new TextView(context);
        text.setText(label);
        text.setTextColor(0xFFEFEFEF);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        text.setGravity(Gravity.CENTER);
        text.setIncludeFontPadding(false);
        text.setMaxLines(1);
        LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        textParams.topMargin = dp(context, 4);
        item.addView(text, textParams);

        item.setOnClickListener(listener);
        return item;
    }

    /**
     * 沿「唯一子 View」往下钻，直到某一层有多个子 View。
     *
     * 真机日志：k:ConstraintLayout 被选中，但 childCount=1 —— 它是外壳，
     * 里面那唯一一个子才是面板本体（标题 / 联系人 / 图标行都在那一层）。
     * 往外壳里 addView，行只能铺满整个外层，于是压在顶部头那块。
     *
     * 逐层往下，遇到有多个子 View 的容器就停 —— 那才是该注入的地方。
     */
    static ViewGroup descendToContent(ViewGroup start) {
        ViewGroup current = start;
        for (int depth = 0; depth < 8; depth++) {
            if (current.getChildCount() != 1) {
                return current;
            }
            View only = current.getChildAt(0);
            if (!(only instanceof ViewGroup group) || isListLike(group)) {
                return current;
            }
            current = group;
        }
        return current;
    }

    /** 数一个 View 下面的节点数，用来判断谁是面板根。 */
    private static int descendantsOf(View view, int depth) {
        if (depth > 8 || !(view instanceof ViewGroup group)) {
            return 1;
        }
        int total = 1;
        for (int i = 0; i < group.getChildCount(); i++) {
            total += descendantsOf(group.getChildAt(i), depth + 1);
        }
        return total;
    }

    /** 沿继承链找字段。 */
    private static java.lang.reflect.Field findField(Class<?> owner, String name) {
        for (Class<?> type = owner; type != null && type != Object.class; type = type.getSuperclass()) {
            try {
                return type.getDeclaredField(name);
            } catch (Throwable ignored) {
                // 继续往父类找
            }
        }
        return null;
    }

    /** 沿继承链找 int 字段并赋值，成功返回 1，失败返回 0。 */
    private static int setIntField(Class<?> owner, Object target, String name, int value) {
        for (Class<?> type = owner; type != null && type != Object.class; type = type.getSuperclass()) {
            try {
                java.lang.reflect.Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                field.setInt(target, value);
                return 1;
            } catch (Throwable ignored) {
                // 继续往父类找
            }
        }
        return 0;
    }

    private static ViewGroup.LayoutParams layoutParamsFor(ViewGroup container) {
        // ConstraintLayout 必须先走约束方案：抄兄弟节点拿到的参数虽然类型对，
        // 但如果是靠宿主自己的约束定位置的，复制过来的参数没有对应约束，
        // 子 View 仍然会跑到左上角。
        if (container.getClass().getName().contains("ConstraintLayout")) {
            ViewGroup.LayoutParams constrained =
                    constraintLayoutParams(container, ViewGroup.LayoutParams.MATCH_PARENT);
            if (constrained != null) {
                return constrained;
            }
        }
        // 其次抄兄弟节点，保证布局类型和宿主一致。
        //
        // 注意**不要**硬改 width：ConstraintLayout 的 LayoutParams 只有配上约束才有
        // 宽度，把它改成 MATCH_PARENT 但没有 left/right 约束，结果是宽度变 0（整行消失）。
        // 保留兄弟节点原本的宽度语义，行内部用 gravity 居中，视觉上就不会挤在左边。
        ViewGroup.LayoutParams sibling = copySiblingLayoutParams(container);
        if (sibling != null) {
            if (sibling.height <= 0 && sibling.height != ViewGroup.LayoutParams.MATCH_PARENT) {
                sibling.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            }
            return sibling;
        }
        if (container instanceof LinearLayout) {
            return new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
        }
        if (container instanceof FrameLayout) {
            /* 贴顶，不是贴底。
             *
             * 原来给的是 Gravity.BOTTOM —— FrameLayout 里会把行压到容器最底下，
             * 而分享面板/长按面板底部本来就是它自己的按钮区，行直接叠在那上面，
             * 真机上看起来就是「注入的东西被原来的挡住了」。
             *
             * 改贴顶，并留一点上边距避免顶到状态栏/标题。宁可稍微盖住面板顶部，
             * 也不能让用户根本看不见这一行。
             */
            // FrameLayout 只是理论兜底（真正的面板内容层一般不是 FrameLayout）。
            // 这里贴底而不是贴顶：FrameLayout 后加的子 View 会盖在已有内容上面，
            // 贴顶就会压住「分享给」标题和第一个联系人。
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM
            );
            params.bottomMargin = 8;
            return params;
        }
        /* 兜底：认不出的容器也要给 MATCH_PARENT 宽。
         *
         * 原来这里 return null，调用方退化成 addView(row, 0)，用的是容器的
         * generateDefaultLayoutParams()（通常 WRAP_CONTENT × WRAP_CONTENT）——
         * 真机上的表现就是这一行缩成窄条贴在屏幕左边，只露出一部分还看不全。
         */
        return new ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
    }

    // ---------------------------------------------------------------- 行的构造

    /**
     * 纯代码构造一行菜单项（不碰模块资源）。
     *
     * @param labels      每个菜单项的文案
     * @param listeners   与 labels 一一对应的点击处理
     * @param textColor   文字色（优先抄宿主面板里已有的 TextView，见 {@link #hostTextColor}）
     * @param textSizePx  文字大小（像素；<=0 表示用 15sp）
     */
    static LinearLayout buildRow(
            Context context,
            int anchorId,
            List<CharSequence> labels,
            List<View.OnClickListener> listeners,
            int textColor,
            float textSizePx
    ) {
        LinearLayout row = new LinearLayout(context);
        row.setId(anchorId);
        row.setTag(ROW_TAG);
        row.setOrientation(LinearLayout.VERTICAL);
        // 内容水平居中：注入的宽度由宿主的布局参数决定，可能是 wrap_content，
        // 不居中的话两项文字会贴在容器左边
        row.setGravity(Gravity.CENTER_HORIZONTAL);

        /* 自己带一层底色。
         *
         * 原来完全没有背景，文字直接叠在宿主内容上 —— 真机上落在联系人头像那块，
         * 浅色头像托着半透明浅色文字，根本看不清（用户截图里就是这个）。
         * 不指望宿主的配色，这里固定用半透明深底 + 白字，深浅面板上都清晰。
         */
        GradientDrawable rowBackground = new GradientDrawable();
        rowBackground.setColor(0xE61A1A1A);
        rowBackground.setCornerRadius(dp(context, 12));
        row.setBackground(rowBackground);
        row.setPadding(dp(context, 4), dp(context, 4), dp(context, 4), dp(context, 4));
        // 背景是我们自己的深色，文字就用白色，不再抄宿主
        textColor = 0xFFFFFFFF;

        View divider = new View(context);
        divider.setBackgroundColor(withAlpha(textColor, 0.12f));
        row.addView(divider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(context, 1)
        ));

        int count = Math.min(labels.size(), listeners.size());
        for (int index = 0; index < count; index++) {
            TextView item = new TextView(context);
            item.setText(labels.get(index));
            item.setTextColor(textColor);
            if (textSizePx > 0f) {
                item.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx);
            } else {
                item.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
            }
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setMinHeight(dp(context, 48));
            item.setPadding(dp(context, 16), dp(context, 10), dp(context, 16), dp(context, 10));
            item.setClickable(true);
            item.setFocusable(true);
            Drawable press = pressBackground(context);
            if (press != null) {
                item.setBackground(press);
            }
            item.setOnClickListener(listeners.get(index));
            row.addView(item, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            ));
        }
        return row;
    }

    /** 借用宿主主题的按压反馈（纯框架 API，拿不到就留透明）。 */
    private static Drawable pressBackground(Context context) {
        try {
            TypedArray array = context.obtainStyledAttributes(
                    new int[]{android.R.attr.selectableItemBackground}
            );
            Drawable drawable = array.getDrawable(0);
            array.recycle();
            return drawable;
        } catch (Throwable unavailable) {
            return null;
        }
    }

    /**
     * 文字色优先抄宿主面板里已有的 TextView —— 它的颜色在当前面板上必然可读，
     * 比我们猜深色/浅色靠谱。找不到再看容器背景亮度，最后才用兜底色。
     */
    static int hostTextColor(ViewGroup container) {
        int fromSibling = findTextColor(container, 3);
        if (fromSibling != 0) {
            return fromSibling;
        }
        int background = backgroundColor(container);
        if (background != 0 && Color.alpha(background) > 0
                && luminance(background) < 0.4f) {
            return Color.WHITE;
        }
        return DEFAULT_TEXT_COLOR;
    }

    /** 文字大小抄宿主（像素），找不到返回 0（调用方退化成 15sp）。 */
    static float hostTextSize(ViewGroup container) {
        TextView found = findTextView(container, 3);
        if (found == null) {
            return 0f;
        }
        try {
            float size = found.getTextSize();
            return size > 0f ? size : 0f;
        } catch (Throwable ignored) {
            return 0f;
        }
    }

    private static TextView findTextView(View view, int depth) {
        if (view instanceof TextView textView) {
            return textView;
        }
        if (!(view instanceof ViewGroup group) || depth <= 0) {
            return null;
        }
        for (int index = 0; index < group.getChildCount(); index++) {
            TextView found = findTextView(group.getChildAt(index), depth - 1);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static int findTextColor(View view, int depth) {
        TextView found = findTextView(view, depth);
        if (found == null) {
            return 0;
        }
        try {
            return found.getCurrentTextColor();
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static int backgroundColor(View view) {
        try {
            Drawable background = view.getBackground();
            if (background instanceof ColorDrawable colorDrawable) {
                return colorDrawable.getColor();
            }
            if (background instanceof GradientDrawable gradientDrawable) {
                // GradientDrawable.getColor() 返回的是 ColorStateList，不是 int。
                // 取默认色即可 —— 这里只是拿它判断底色深浅来决定文字用黑还是用白。
                android.content.res.ColorStateList stateList = gradientDrawable.getColor();
                return stateList == null ? 0 : stateList.getDefaultColor();
            }
        } catch (Throwable ignored) {
            // 拿不到背景色就当没有
        }
        return 0;
    }

    private static float luminance(int color) {
        return (0.299f * Color.red(color)
                + 0.587f * Color.green(color)
                + 0.114f * Color.blue(color)) / 255f;
    }

    private static int withAlpha(int color, float alpha) {
        int a = Math.round(Color.alpha(color) * alpha);
        return (color & 0x00FFFFFF) | (a << 24);
    }

    // ---------------------------------------------------------------- 小工具

    static int dp(Context context, int value) {
        try {
            return (int) TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP,
                    value,
                    context.getResources().getDisplayMetrics()
            );
        } catch (Throwable unavailable) {
            return value;
        }
    }

    /** 从任意 Context 里剥出 Activity（面板的 Context 常常是 ContextThemeWrapper）。 */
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
