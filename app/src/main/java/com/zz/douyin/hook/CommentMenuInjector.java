package com.zz.douyin.hook;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 评论区：把「下载图片 / 下载语音」注入到抖音自己的**评论长按弹窗**里。
 *
 * ## 为什么 hook 这个类、这几个方法
 *
 * 宿主类 {@code com.ss.android.ugc.aweme.comment.ui.longpress.CommentLongPressDialogFragment}
 * 是评论长按弹窗的 Fragment（Doula 2.2 的 CommentShareAppearance 就是按这个类名
 * 去识别「这个面板是不是评论长按弹窗」的，真机 dex 里是明文）。
 *
 * 挂三个候选入口，谁先给到 View 用谁（注入本身幂等，重复触发不会加出第二行）：
 *
 * | 方法 | 参数 / 返回 | View 从哪来 |
 * |---|---|---|
 * | {@code onViewCreated(View, Bundle)} | void | 参数 0 直接就是根 View |
 * | {@code onCreateView(LayoutInflater, ViewGroup, Bundle)} | View | 返回值就是根 View |
 * | {@code onStart()} | void | 只能按形状找字段（Fragment 基类字段多，常歧义） |
 *
 * 这三个都是 androidx Fragment 的框架方法名，混淆不会改它们（改了就不是覆写了），
 * 但仍然按「参数类型 + 返回类型 + 非静态/非抽象」做形状校验，对不上就记日志放弃。
 *
 * ## 评论数据从哪来
 *
 * 顺序（越靠前越可信）：
 *
 * 1. Fragment 自己的字段里类型是 {@code comment.model.Comment} 的；
 * 2. Fragment 字段的对象里再嵌一层 Comment（Doula 的 commentActionField 就是这个形状）；
 * 3. Fragment 可达对象里「评论特征分」够高的（复用 {@link CommentMediaProbe}）；
 * 4. Fragment 的 arguments Bundle 里翻出来的。
 *
 * 上面四条都拿不到才退回 {@link CommentHook} 长按时已经扫好的缓存。
 * **故意不把缓存放第一位**：用户长按一条没有媒体的评论时，缓存里可能还是上一条
 * 评论的数据，先用它就会下错文件 —— 宁可少一个入口，不能下错。
 *
 * ## 点完之后
 *
 * 走 {@link CommentHook#requestDownload} —— 也就是现有的
 * {@code CommentMediaDownloader} 下载链路（去重键、Toast、相册写入都在里面），不重写。
 */
final class CommentMenuInjector {

    private static final String HOST_CLASS =
            "com.ss.android.ugc.aweme.comment.ui.longpress.CommentLongPressDialogFragment";
    private static final String COMMENT_CLASS =
            "com.ss.android.ugc.aweme.comment.model.Comment";

    /** 行的锚点 id：进程内唯一，不与宿主资源 id 冲突。 */
    private static final int ROW_ID = View.generateViewId();

    private static final int SOURCE_ARG0 = 0;
    private static final int SOURCE_RESULT = 1;
    private static final int SOURCE_FIELD = 2;

    private static final int MAX_CANDIDATES = 24;
    private static final int COMMENT_SCORE_MIN = 3;
    /** 长按缓存最多算这么新：超过就不用了，宁可不给入口也不下错评论。 */
    private static final long CACHE_MAX_AGE_MS = 10_000L;
    /** 面板 View 还没 attach 时补一次的重试延迟。 */
    private static final long RETRY_DELAY_MS = 300L;

    private static Class<?> commentClass;
    private static volatile boolean installed;
    private static SharedPreferences preferences;
    /** 每个失败原因只打一次：面板每次打开都重试，日志不能刷屏。 */
    private static final Set<String> LOGGED_ONCE =
            Collections.synchronizedSet(new HashSet<>());

    private CommentMenuInjector() {
    }

    /** 装载：类不存在 / 三个入口形状都不符，就只记一条日志，绝不抛。 */
    static void install(DouyinModule module, ClassLoader loader, SharedPreferences prefs) {
        preferences = prefs;
        if (installed) {
            return;
        }
        Class<?> host;
        try {
            host = Class.forName(HOST_CLASS, false, loader);
        } catch (Throwable absent) {
            HostMenuInjector.log("评论弹窗注入不可用：类不存在 " + HOST_CLASS);
            return;
        }
        try {
            commentClass = Class.forName(COMMENT_CLASS, false, loader);
        } catch (Throwable absent) {
            commentClass = null;
        }

        int hooked = 0;
        hooked += hook(module, host, "onViewCreated",
                new Class<?>[]{View.class, Bundle.class}, void.class, SOURCE_ARG0);
        hooked += hook(module, host, "onCreateView",
                new Class<?>[]{LayoutInflater.class, ViewGroup.class, Bundle.class},
                View.class, SOURCE_RESULT);
        hooked += hook(module, host, "onStart",
                new Class<?>[0], void.class, SOURCE_FIELD);

        if (hooked == 0) {
            HostMenuInjector.log("评论弹窗注入不可用：三个候选入口形状都不符"
                    + "（onViewCreated(View,Bundle)→void /"
                    + " onCreateView(LayoutInflater,ViewGroup,Bundle)→View /"
                    + " onStart()→void）");
            return;
        }
        installed = true;
        HostMenuInjector.log("评论弹窗注入已装载：" + host.getName()
                + " 挂上 " + hooked + " 个入口；评论对象="
                + (commentClass == null ? "宿主无 Comment 类，走特征分" : COMMENT_CLASS));
    }

    private static int hook(
            DouyinModule module,
            Class<?> host,
            String name,
            Class<?>[] parameters,
            Class<?> returnType,
            int source
    ) {
        Method method = HostMenuInjector.methodInHierarchy(host, name, parameters);
        String problem = HostMenuInjector.shapeProblem(method, returnType);
        if (problem != null) {
            HostMenuInjector.log("评论弹窗入口 " + name + " 放弃：" + problem);
            return 0;
        }
        try {
            module.hook(method)
                    .setId("douyin-menu-comment-" + name)
                    .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            Object self = chain.getThisObject();
                            List<Object> args = chain.getArgs();
                            View root = null;
                            if (source == SOURCE_ARG0 && !args.isEmpty()
                                    && args.get(0) instanceof View view) {
                                root = view;
                            } else if (source == SOURCE_RESULT && result instanceof View view) {
                                root = view;
                            }
                            final View captured = root;
                            HostMenuInjector.runOnMain(() -> inject(self, captured));
                            // 面板的 View 这时可能还没 attach：补一次延后重试（幂等）
                            HostMenuInjector.runOnMainDelayed(
                                    () -> inject(self, captured), RETRY_DELAY_MS);
                        } catch (Throwable error) {
                            HostMenuInjector.log("评论弹窗注入回调异常：" + error);
                        }
                        return result;
                    });
            HostMenuInjector.log("评论弹窗入口已挂钩：" + host.getName() + "#" + name
                    + " 形状校验通过（返回 " + method.getReturnType().getName() + "）");
            return 1;
        } catch (Throwable error) {
            HostMenuInjector.log("评论弹窗入口挂钩失败 " + name + " ← " + error);
            return 0;
        }
    }

    // ---------------------------------------------------------------- 注入

    private static void inject(Object host, View root) {
        if (host == null || !installed) {
            return;
        }
        if (!ImmersiveUi.isModuleEnabled()) {
            return;
        }
        if (!CommentHook.commentDownloadEnabled()) {
            logOnce("评论弹窗注入跳过：评论下载开关是关的");
            return;
        }

        ViewGroup container = resolveContainer(host, root);
        if (container == null) {
            return;
        }

        Object comment = resolveComment(host);
        String source;
        long cacheAge = -1L;
        CommentHook.Media media;
        if (comment != null) {
            media = CommentHook.mediaOf(comment);
            source = "弹窗字段";
        } else {
            // 弹窗里翻不到评论对象，才退回长按时已经扫好的缓存。
            // 缓存必须够新：它没有「是哪条评论」的身份信息，太旧就可能下错文件。
            cacheAge = SystemClock.uptimeMillis() - CommentHook.latestCaptureAt();
            Object cached = cacheAge <= CACHE_MAX_AGE_MS ? CommentHook.latestItem() : null;
            media = cached != null ? CommentHook.mediaOf(cached) : null;
            if (media == null || media.isEmpty()) {
                media = cacheAge <= CACHE_MAX_AGE_MS ? CommentHook.latestSnapshot() : null;
            }
            comment = cached;
            source = "长按缓存";
        }

        if (media == null || media.isEmpty()) {
            logOnce("评论弹窗未注入：没扫到图片或语音（来源=" + source + "）");
            return;
        }

        final WeakReference<Object> commentRef = new WeakReference<>(comment);
        final CommentHook.Media captured = media;
        List<CharSequence> labels = new ArrayList<>();
        List<View.OnClickListener> listeners = new ArrayList<>();
        if (media.hasImages()) {
            labels.add("下载评论图片（" + media.imageCandidates.size() + " 张）");
            listeners.add(view -> onClick(view, commentRef, captured, true));
        }
        if (media.hasAudio()) {
            labels.add("下载评论语音");
            listeners.add(view -> onClick(view, commentRef, captured, false));
        }

        LinearLayout row = HostMenuInjector.buildRow(
                container.getContext(),
                ROW_ID,
                labels,
                listeners,
                HostMenuInjector.hostTextColor(container),
                HostMenuInjector.hostTextSize(container)
        );
        View target = HostMenuInjector.attach(container, row, ROW_ID);
        if (target == null) {
            logOnce("评论长按菜单注入失败：容器不可注入（详见前面的注入日志）");
            return;
        }
        // 面板复用时容器里已经有行：必须重新绑定，否则点下去下的是上一条评论
        HostMenuInjector.bind(target, labels, listeners);
        int childCount = target instanceof ViewGroup group ? group.getChildCount() : -1;
        HostMenuInjector.log("评论弹窗注入" + (target == row ? "成功" : "已存在（重新绑定）")
                + "：容器=" + container.getClass().getName()
                + " 行子项=" + childCount
                + " 评论对象=" + (comment == null ? "无" : comment.getClass().getName())
                + "（来源=" + source
                + (cacheAge < 0 ? "" : "，缓存年龄=" + cacheAge + "ms") + "）"
                + " 图片=" + media.imageCandidates.size()
                + " 语音=" + media.audioCandidates.size());
    }

    private static void onClick(
            View view,
            WeakReference<Object> commentRef,
            CommentHook.Media captured,
            boolean images
    ) {
        Context context = view.getContext();
        CommentHook.Media media = refresh(commentRef, captured);
        if (media == null || (images ? !media.hasImages() : !media.hasAudio())) {
            toast(context, images ? "这条评论没有可下载的图片" : "这条评论没有可下载的语音");
            return;
        }
        Activity activity = HostMenuInjector.activityOf(context);
        if (activity == null) {
            activity = ImmersiveUi.currentActivity();
        }
        CommentHook.requestDownload(activity, media, images);
    }

    /** 点的时候再扫一遍：URL 带签名，重新拿比用注入时的快照稳。 */
    private static CommentHook.Media refresh(
            WeakReference<Object> commentRef,
            CommentHook.Media captured
    ) {
        Object comment = commentRef.get();
        if (comment != null) {
            try {
                CommentHook.Media fresh = CommentHook.mediaOf(comment);
                if (fresh != null && !fresh.isEmpty()) {
                    return fresh;
                }
            } catch (Throwable error) {
                HostMenuInjector.log("评论弹窗点击时重扫失败：" + error);
            }
        }
        return captured;
    }

    // ---------------------------------------------------------------- 容器

    /**
     * 找往里塞行的容器。
     *
     * 1. 按形状找承载 View 的字段 → 它的父容器（Doula attach 的原样做法）；
     * 2. 拿不到/歧义/还没 attach → 用生命周期给的根 View：优先它的父容器，
     *    父容器不是 ViewGroup 再看根本身（列表/滚动类容器除外）。
     */
    private static ViewGroup resolveContainer(Object host, View root) {
        HostMenuInjector.FieldMatch match =
                HostMenuInjector.findViewField(host.getClass());
        if (match.field != null) {
            Object value = null;
            try {
                value = match.field.get(host);
            } catch (Throwable error) {
                HostMenuInjector.log("评论弹窗承载字段读取失败 "
                        + match.describe() + " ← " + error);
            }
            if (value instanceof View fieldView) {
                ViewGroup parent = HostMenuInjector.climbToInjectable(fieldView);
                if (parent != null) {
                    ViewGroup content = HostMenuInjector.descendToContent(parent);
                    HostMenuInjector.log("评论弹窗承载字段=" + match.describe()
                            + " → 容器=" + content.getClass().getName()
                            + " 子View=" + content.getChildCount());
                    return content;
                }
                logOnce("评论弹窗承载字段 " + match.describe()
                        + " 还没有父容器（View 未 attach），改用生命周期给的 View");
            }
        } else {
            logOnce("评论弹窗承载字段没找到：" + match.describe());
        }

        if (root == null) {
            logOnce("评论弹窗拿不到 View：onViewCreated/onCreateView 都没给到，"
                    + "字段路径也不通");
            return null;
        }
        ViewGroup parent = HostMenuInjector.climbToInjectable(root);
        if (parent != null) {
            return parent;
        }
        if (root instanceof ViewGroup group && !HostMenuInjector.isListLike(group)) {
            // root 可能是个大容器（甚至接近全屏），先往下钻一层找面板内容区，
            // 否则行会贴到容器边缘而不是和面板里的操作并列
            ViewGroup panel = HostMenuInjector.findPanelContainer(group);
            if (panel != null && panel != group) {
                return panel;
            }
            return group;
        }
        logOnce("评论弹窗容器不是 ViewGroup：root=" + root.getClass().getName());
        return null;
    }

    // ---------------------------------------------------------------- 评论对象

    private static Object resolveComment(Object host) {
        if (commentClass != null) {
            Object direct = fieldOfType(host, commentClass);
            if (direct != null) {
                return direct;
            }
            Object nested = nestedFieldOfType(host, commentClass, 2);
            if (nested != null) {
                return nested;
            }
        }
        Object scored = bestScored(CommentMediaProbe.collectCandidates(
                host, 2, MAX_CANDIDATES));
        if (scored != null) {
            return scored;
        }
        return commentFromArguments(host);
    }

    /** 字段声明类型就是 wanted（或其父类型），且值是 wanted 的实例。 */
    private static Object fieldOfType(Object host, Class<?> wanted) {
        for (Class<?> type = host.getClass(); type != null && type != Object.class;
                type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())
                        || !wanted.isAssignableFrom(field.getType())) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    Object value = field.get(host);
                    if (wanted.isInstance(value)) {
                        return value;
                    }
                } catch (Throwable ignored) {
                    // 单个字段读不到不影响其它候选
                }
            }
        }
        return null;
    }

    /** 字段值里再嵌一层 wanted（Doula 的 commentActionField 就是这个形状）。 */
    private static Object nestedFieldOfType(Object host, Class<?> wanted, int depth) {
        if (depth <= 0) {
            return null;
        }
        for (Class<?> type = host.getClass(); type != null && type != Object.class;
                type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                Object value;
                try {
                    field.setAccessible(true);
                    value = field.get(host);
                } catch (Throwable ignored) {
                    continue;
                }
                if (value == null || value instanceof View
                        || value.getClass().getName().startsWith("java.")) {
                    continue;
                }
                Object inner = fieldOfType(value, wanted);
                if (inner != null) {
                    return inner;
                }
                Object deeper = nestedFieldOfType(value, wanted, depth - 1);
                if (deeper != null) {
                    return deeper;
                }
            }
        }
        return null;
    }

    private static Object bestScored(List<Object> candidates) {
        Object best = null;
        int bestScore = 0;
        for (Object candidate : candidates) {
            if (candidate == null) {
                continue;
            }
            int score = CommentMediaProbe.commentScore(candidate);
            if (score > bestScore) {
                bestScore = score;
                best = candidate;
            }
        }
        return best != null && bestScore >= COMMENT_SCORE_MIN ? best : null;
    }

    private static Object commentFromArguments(Object host) {
        Method getter = HostMenuInjector.methodInHierarchy(
                host.getClass(), "getArguments", new Class<?>[0]);
        if (getter == null) {
            return null;
        }
        try {
            getter.setAccessible(true);
            Object value = getter.invoke(host);
            if (!(value instanceof Bundle bundle)) {
                return null;
            }
            for (String key : bundle.keySet()) {
                Object item = bundle.get(key);
                if (item == null) {
                    continue;
                }
                if (commentClass != null && commentClass.isInstance(item)) {
                    return item;
                }
                if (CommentMediaProbe.commentScore(item) >= COMMENT_SCORE_MIN) {
                    return item;
                }
            }
        } catch (Throwable error) {
            HostMenuInjector.log("评论弹窗 arguments 读取失败：" + error);
        }
        return null;
    }

    // ---------------------------------------------------------------- 小工具

    private static void logOnce(String message) {
        if (LOGGED_ONCE.add(message)) {
            HostMenuInjector.log(message);
        }
    }

    private static void toast(Context context, String message) {
        if (context == null) {
            return;
        }
        try {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show();
        } catch (RuntimeException ignored) {
            // 个别 ROM 后台弹 Toast 会抛 SecurityException
        }
    }
}
