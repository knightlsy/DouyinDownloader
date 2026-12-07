package com.zz.douyin.hook;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.zz.douyin.FilterPreferences;

/**
 * 分享面板的下载入口。
 *
 * ## 真正的入口在 {@link ShareFunctionEntry}
 *
 * <p>这一版起，入口**不再往 View 树里 addView**（那条路试了十几版：压标题、压联系人头像、
 * 跑屏幕左上角，最后一版直接闪退）。改由 {@link ShareFunctionEntry} 往宿主
 * {@code ShareFunctionAdapter} 自己的数据 List 里插一项，宿主用它自己的 ViewHolder
 * 和点击链路渲染。
 *
 * <p>本类现在只负责三件事：
 * <ol>
 *   <li>装载 {@link ShareFunctionEntry}；</li>
 *   <li>把面板的 View 树 dump 出来、扫一遍候选操作行（诊断用，为下次改结构提供依据）；</li>
 *   <li>提供 {@link #startDownload(Context)} —— 入口被点到之后走的那条下载链路。</li>
 * </ol>
 *
 * ## 面板候选类（只用于挂诊断 hook，一个 addView 都不做）
 *
 * | 候选类 | 依据 |
 * |---|---|
 * | {@code com.ss.android.ugc.aweme.sharer.panelmodel.base.DialogPanel} | Doula 2.2 的 CommentShareAppearance 就 hook 它的 {@code onCreate(Bundle)} |
 * | {@code com.ss.android.ugc.aweme.sharer.ui.SharePackage} | 任务给定的明文类名 |
 * | {@code ...im.share.aweme.only.sharepanel.ui.SharePanelDialog} | 面板本体（含两个 ShareFunctionAdapter） |
 * | {@code ...im.share.aweme.only.sharepanel.ui.WithPadSharePanelDialog} | Pad/折叠屏变体 |
 *
 * 候选方法（形状校验，逐个试）：{@code onCreate(Bundle)→void}、
 * {@code onCreateView(LayoutInflater,ViewGroup,Bundle)→View}、
 * {@code onViewCreated(View,Bundle)→void}、{@code onStart()→void}。
 *
 * ## 不往评论长按弹窗里塞分享入口
 *
 * 评论长按弹窗也是 DialogPanel 承载的。这里先判一次：面板里挂着
 * CommentLongPressDialogFragment 就跳过，评论那条路由 {@link CommentMenuInjector} 管。
 *
 * ## 当前作品从哪来
 *
 * 1. 面板自己的字段里类型是 {@code feed.model.Aweme} 的（形状匹配，不写死字段名）；
 * 2. 面板上的无参方法 getCurrentAweme / getCurAweme / getAweme 返回 Aweme 的；
 * 3. 字段值类型名里带 aweme 的；
 * 4. 都拿不到才用 {@link FeedContentTracker#current}（它认的是**当前占屏的 feed 面板**，
 *    所以必须传 Activity 的 decorView，不能传分享面板自己的 window 根）。
 *
 * ## 点完之后
 *
 * 走 {@link VideoDownloader#chooseDownload} —— 现有的下载链路（视频/音频/图片选择、
 * 图集多选、进度、落盘验字节、历史记录都在里面），不重写。
 */
final class SharePanelInjector {

    private static final String[] HOST_CLASSES = {
            "com.ss.android.ugc.aweme.sharer.panelmodel.base.DialogPanel",
            "com.ss.android.ugc.aweme.sharer.ui.SharePackage",
            "com.ss.android.ugc.aweme.im.share.aweme.only.sharepanel.ui.SharePanelDialog",
            "com.ss.android.ugc.aweme.im.share.aweme.only.sharepanel.ui.WithPadSharePanelDialog",
    };
    private static final String AWEME_CLASS = "com.ss.android.ugc.aweme.feed.model.Aweme";
    private static final String COMMENT_DIALOG_CLASS =
            "com.ss.android.ugc.aweme.comment.ui.longpress.CommentLongPressDialogFragment";

    private static final int SOURCE_ARG0 = 0;
    private static final int SOURCE_RESULT = 1;
    private static final int SOURCE_FIELD = 2;

    private static final String[] AWEME_GETTERS = {
            "getCurrentAweme", "getCurAweme", "getAweme"
    };

    /** 面板 View 还没 attach 时补一次的重试延迟。 */
    /** 面板 View 到位后的重试梯度（毫秒）。底部 RecyclerView 填充慢，得多等几轮。 */
    private static final long[] RETRY_DELAYS_MS = {300L, 900L, 1800L, 3000L};

    private static Class<?> awemeClass;
    private static Class<?> commentDialogClass;
    private static volatile boolean installed;
    /** 集合探测只做一次，避免每次注入都刷一遍日志。 */
    private static volatile boolean probedCollections;
    private static SharedPreferences preferences;
    private static final Set<String> LOGGED_ONCE =
            Collections.synchronizedSet(new HashSet<>());

    private SharePanelInjector() {
    }

    /** 装载：任何一个候选类挂上入口就算成功；全挂不上只记日志，绝不抛。 */
    static void install(DouyinModule module, ClassLoader loader, SharedPreferences prefs) {
        preferences = prefs;
        if (installed) {
            return;
        }

        /* 主路径：往宿主 ShareFunctionAdapter 自己的数据 List 里插一项，
         * 让宿主用它自己的 ViewHolder 和点击链路把「下载」画出来。
         * 下面那些 View 树扫描从这一版起只留诊断，一个 addView 都不做。
         */
        ShareFunctionEntry.install(module, loader);

        try {
            awemeClass = Class.forName(AWEME_CLASS, false, loader);
        } catch (Throwable absent) {
            awemeClass = null;
        }
        try {
            commentDialogClass = Class.forName(COMMENT_DIALOG_CLASS, false, loader);
        } catch (Throwable absent) {
            commentDialogClass = null;
        }

        StringBuilder report = new StringBuilder();
        int totalHooked = 0;
        for (String name : HOST_CLASSES) {
            Class<?> host;
            try {
                host = Class.forName(name, false, loader);
            } catch (Throwable absent) {
                report.append(' ').append(shortName(name)).append("=类不存在");
                continue;
            }
            int hooked = 0;
            hooked += hook(module, host, "onCreate",
                    new Class<?>[]{Bundle.class}, void.class, SOURCE_FIELD);
            hooked += hook(module, host, "onCreateView",
                    new Class<?>[]{LayoutInflater.class, ViewGroup.class, Bundle.class},
                    View.class, SOURCE_RESULT);
            hooked += hook(module, host, "onViewCreated",
                    new Class<?>[]{View.class, Bundle.class}, void.class, SOURCE_ARG0);
            hooked += hook(module, host, "onStart",
                    new Class<?>[0], void.class, SOURCE_FIELD);
            totalHooked += hooked;
            report.append(' ').append(shortName(name)).append('=')
                    .append(hooked > 0 ? hooked + "个入口" : "形状都不符");
        }

        if (totalHooked == 0) {
            HostMenuInjector.log("分享面板注入不可用：四个候选类都不存在或方法形状都不符"
                    + report);
            return;
        }
        installed = true;
        HostMenuInjector.log("分享面板注入已装载：" + report
                + "；作品类=" + (awemeClass == null ? "宿主无 Aweme 类，走名字匹配" : AWEME_CLASS));
    }

    private static String shortName(String className) {
        int dot = className.lastIndexOf('.');
        return dot < 0 ? className : className.substring(dot + 1);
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
            HostMenuInjector.log("分享面板入口 " + shortName(host.getName()) + "#" + name
                    + " 放弃：" + problem);
            return 0;
        }
        try {
            module.hook(method)
                    .setId("douyin-menu-share-" + host.getName() + "-" + name)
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
                            /* 底部那排操作按钮是 RecyclerView，回调这一刻往往还没
                             * 填充完（childCount=0），扫不到它就只能退回顶部联系人区。
                             * 这里按梯度多试几次，每次都幂等：能插就插，已存在就跳过。
                             */
                            for (long delay : RETRY_DELAYS_MS) {
                                HostMenuInjector.runOnMainDelayed(
                                        () -> inject(self, captured), delay);
                            }
                        } catch (Throwable error) {
                            HostMenuInjector.log("分享面板注入回调异常：" + error);
                        }
                        return result;
                    });
            HostMenuInjector.log("分享面板入口已挂钩：" + host.getName() + "#" + name
                    + " 形状校验通过（返回 " + method.getReturnType().getName() + "）");
            return 1;
        } catch (Throwable error) {
            HostMenuInjector.log("分享面板入口挂钩失败 "
                    + shortName(host.getName()) + "#" + name + " ← " + error);
            return 0;
        }
    }

    // ---------------------------------------------------------------- 注入

    private static void inject(Object host, View root) {
        inject(host, root, false);
    }

    /** {@code rescan} 为 true 时多记一条「布局完成后重扫」的诊断。 */
    private static void inject(Object host, View root, boolean rescan) {
        if (host == null || !installed) {
            return;
        }
        if (!ImmersiveUi.isModuleEnabled()) {
            return;
        }
        if (isCommentDialog(host)) {
            logOnce("分享面板注入跳过：这是评论长按弹窗（归评论注入器管）");
            return;
        }

        ViewGroup container = resolveContainer(host, root);
        if (container == null) {
            return;
        }

        Object aweme = resolveAweme(host);
        if (aweme == null && !looksLikeSharePanel(host)) {
            logOnce("分享面板注入跳过：面板里没有作品对象，类名也不带 share（"
                    + host.getClass().getName() + "）");
            return;
        }

        Activity activity = ImmersiveUi.currentActivity();
        View decor = activity == null ? null : activity.getWindow().getDecorView();
        FeedContentTracker.Snapshot snapshot = snapshotOf(aweme, decor);
        if (snapshot == null && aweme == null) {
            logOnce("分享面板未注入：没抓到当前作品（面板字段和 FeedContentTracker 都没给到）");
            return;
        }

        /* 从这一版起，这里**一个 addView 都不做**。
         *
         * 往 View 树里插自造控件这条路已经试了十几版，真机结果是压标题、压联系人头像、
         * 跑到屏幕左上角，最后一版直接让分享面板闪退（往 ConstraintLayout 里插一个
         * 没有完整约束的自造行）。真正的入口改由 {@link ShareFunctionEntry} 走
         * ShareFunctionAdapter 的数据注入；这里只保留候选行扫描和视图树 dump，
         * 它们对判断宿主结构还有用。
         */
        HostMenuInjector.ActionRowMatch match = HostMenuInjector.findActionRow(container);
        if (rescan) {
            HostMenuInjector.log("分享面板：布局完成后重扫，候选 " + match.candidates + " 个"
                    + (match.row == null ? "（仍未找到底部操作行）" : "（已找到）"));
        } else {
            logOnce("分享面板视图树诊断：候选行=" + match.candidates
                    + " 找到底部操作行=" + (match.row != null)
                    + " 未布局=" + match.unlaidOut
                    + " 作品=" + describe(snapshot));
        }
        if (match.row == null) {
            // 把容器整棵树报出来，下次照真实结构写，不再猜
            HostMenuInjector.dumpTree(container, "分享面板");
        }
        if (match.unlaidOut > 0) {
            // 面板还没 layout：真实坐标全是 0，只能等布局完成再扫一遍
            scheduleRescan(host, root, container);
        }
    }

    /** 每个容器已经重扫过几次（面板生命周期方法会反复回调，不能无限挂监听）。 */
    private static final java.util.Map<ViewGroup, Integer> RESCAN_ATTEMPTS =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private static final int MAX_RESCANS = 6;

    /**
     * 面板还没 layout 时挂一个布局完成监听，布局好了再扫一遍。
     *
     * 真机日志里候选行的 y 坐标全是 0 —— 注入发生在 onCreate 附近，底部那排图标
     * 这时既可能没填充（childCount=0）也可能没 layout。延时重试是盲等，这里是
     * 「布局真的完成时」再扫，命中率高得多。监听是一次性的：触发即摘，
     * 还没找到就由 {@link #inject} 里的 {@code unlaidOut} 再挂一次。
     */
    private static void scheduleRescan(Object host, View root, ViewGroup container) {
        Integer done = RESCAN_ATTEMPTS.get(container);
        int attempts = done == null ? 0 : done;
        if (attempts >= MAX_RESCANS) {
            logOnce("分享面板：布局重扫已达上限 " + MAX_RESCANS + " 次，放弃找底部操作行");
            return;
        }
        RESCAN_ATTEMPTS.put(container, attempts + 1);
        try {
            ViewTreeObserver observer = container.getViewTreeObserver();
            if (observer == null || !observer.isAlive()) {
                HostMenuInjector.log("分享面板：容器布局监听不可用，只能靠延时重试");
                return;
            }
            observer.addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
                @Override
                public void onGlobalLayout() {
                    try {
                        ViewTreeObserver own = container.getViewTreeObserver();
                        if (own != null && own.isAlive()) {
                            own.removeOnGlobalLayoutListener(this);
                        }
                    } catch (Throwable ignored) {
                        // 监听器已随窗口销毁
                    }
                    inject(host, root, true);
                }
            });
            HostMenuInjector.log("分享面板：底部操作行还没布局，已挂布局完成监听（第 "
                    + (attempts + 1) + "/" + MAX_RESCANS + " 次）");
        } catch (Throwable error) {
            HostMenuInjector.log("分享面板：挂布局监听失败 ← " + error);
        }
    }

    private static String describe(FeedContentTracker.Snapshot snapshot) {
        if (snapshot == null) {
            return "null";
        }
        return "图文=" + snapshot.photoContent
                + " 可下载视频=" + snapshot.hasDownloadUrl()
                + " 图片=" + snapshot.imageUrls().size();
    }

    /**
     * 分享面板「下载」入口统一点这里：拿当前占屏的作品，交给现有下载链路。
     *
     * <p>视频 / 音频 / 图集的选择、图集多选、进度、落盘验字节、历史记录全在
     * {@link VideoDownloader#chooseDownload} 里，这里不重写。
     *
     * <p>调用方是 {@link ShareFunctionEntry}：宿主点击监听会调
     * {@code IShareFunction.LJIILJJIL()}，那个方法被我们拦下来转到这里。
     * {@code context} 允许为 null —— 拿不到就从 {@link ImmersiveUi#currentActivity()} 兜底。
     */
    static void startDownload(Context context) {
        try {
            Activity activity = context == null ? null : HostMenuInjector.activityOf(context);
            if (activity == null) {
                activity = ImmersiveUi.currentActivity();
            }
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
                toast(context, "拿不到当前页面，下载已取消");
                return;
            }
            final View decor = activity.getWindow().getDecorView();
            FeedContentTracker.Snapshot snapshot = FeedContentTracker.current(decor);
            // 播放地址会过期：点的时候重新取一次，取不到再交给 chooseDownload 自己提示
            VideoDownloader.chooseDownload(
                    activity, snapshot, () -> FeedContentTracker.current(decor));
        } catch (Throwable error) {
            HostMenuInjector.log("分享面板下载入口失败：" + error);
        }
    }

    /** 优先用面板里抓到的作品对象现算快照；没有就退回 FeedContentTracker 的当前作品。 */
    private static FeedContentTracker.Snapshot snapshotOf(Object aweme, View decor) {
        if (aweme != null) {
            try {
                FeedContentTracker.Snapshot snapshot = FeedContentTracker.snapshot(
                        aweme, FilterPreferences.read(preferences));
                if (snapshot != null) {
                    return snapshot;
                }
            } catch (Throwable error) {
                HostMenuInjector.log("分享面板作品快照失败：" + error);
            }
        }
        if (decor == null) {
            return null;
        }
        try {
            return FeedContentTracker.current(decor);
        } catch (Throwable error) {
            HostMenuInjector.log("分享面板读取当前作品失败：" + error);
            return null;
        }
    }

    // ---------------------------------------------------------------- 容器

    private static ViewGroup resolveContainer(Object host, View root) {
        // 顺手问一下宿主暴露了哪些集合（找 getShareFunction(): Set 那类方法）
        if (!probedCollections) {
            probedCollections = true;
            try {
                HostMenuInjector.probeCollectionGetters(host);
            } catch (Throwable error) {
                HostMenuInjector.log("集合探测失败：" + error);
            }
        }
        HostMenuInjector.FieldMatch match =
                HostMenuInjector.findViewField(host.getClass());
        if (match.field != null) {
            Object value = null;
            try {
                value = match.field.get(host);
            } catch (Throwable error) {
                HostMenuInjector.log("分享面板承载字段读取失败 "
                        + match.describe() + " ← " + error);
            }
            if (value instanceof View fieldView) {
                // 用 climbToInjectable 而不是 parentGroup：承载 View 的父容器经常是
                // RecyclerView（"分享给"那一排头像），往里 addView 会被 LayoutManager
                // 重排掉，表现就是注入的行看不见、被原来的内容挡住。
                ViewGroup parent = HostMenuInjector.climbToInjectable(fieldView);
                if (parent != null) {
                    // 再往下钻穿「唯一子」的壳层。真机日志里 k:ConstraintLayout 的
                    // childCount=1，它是外壳，面板本体在它唯一的子里面。
                    ViewGroup content = HostMenuInjector.descendToContent(parent);
                    HostMenuInjector.log("分享面板承载字段=" + match.describe()
                            + " → 容器=" + content.getClass().getName()
                            + " 子View=" + content.getChildCount()
                            + (content == parent ? "" : "（钻穿 " + parent.getClass().getSimpleName() + "）"));
                    return content;
                }
                logOnce("分享面板承载字段 " + match.describe()
                        + " 还没有父容器（View 未 attach），改用生命周期给的 View");
            }
        } else {
            logOnce("分享面板承载字段没找到：" + match.describe());
        }

        if (root == null) {
            /* DialogPanel 是 Dialog 而不是 Fragment：onCreate 时它的 View 还没建。
             *
             * 这里**不能**把 Dialog 的 DecorView 当作容器直接注入 —— DecorView 是全屏
             * 的 FrameLayout，往里 addView 的结果就是那一行跑到屏幕左上角，和分享面板
             * 本身毫无关系（v1.16.11 真机就是这个现象）。必须从 DecorView 往下钻，
             * 找到面板自己的内容容器。
             */
            View decor = dialogDecor(host);
            if (decor == null) {
                logOnce("分享面板拿不到 View：生命周期入口没给到，字段路径和 Dialog decor 都不通");
                return null;
            }
            ViewGroup panel = HostMenuInjector.findPanelContainer(decor);
            if (panel != null) {
                return panel;
            }
            root = decor;
        }
        ViewGroup parent = HostMenuInjector.climbToInjectable(root);
        if (parent != null) {
            return parent;
        }
        if (root instanceof ViewGroup group && !HostMenuInjector.isListLike(group)) {
            // 走到这里说明 root 本身就是可注入容器；但要排除它是全屏根容器的情况
            ViewGroup panel = HostMenuInjector.findPanelContainer(group);
            if (panel != null && panel != group) {
                return panel;
            }
            return group;
        }
        logOnce("分享面板容器不是 ViewGroup：root=" + root.getClass().getName());
        return null;
    }

    // ---------------------------------------------------------------- 作品对象

    /** 宿主是 Dialog 时拿它自己 window 的 decorView；不是 Dialog 就返回 null。 */
    private static View dialogDecor(Object host) {
        if (!(host instanceof android.app.Dialog dialog)) {
            return null;
        }
        try {
            android.view.Window window = dialog.getWindow();
            return window == null ? null : window.getDecorView();
        } catch (Throwable error) {
            HostMenuInjector.log("分享面板 Dialog decor 读取失败：" + error);
            return null;
        }
    }

    private static Object resolveAweme(Object host) {
        Object byType = fieldOfType(host, awemeClass);
        if (byType != null) {
            return byType;
        }
        Object byGetter = awemeFromGetter(host);
        if (byGetter != null) {
            return byGetter;
        }
        return awemeByName(host);
    }

    private static Object fieldOfType(Object host, Class<?> wanted) {
        if (wanted == null) {
            return null;
        }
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

    private static Object awemeFromGetter(Object host) {
        for (String name : AWEME_GETTERS) {
            Method method = HostMenuInjector.methodInHierarchy(
                    host.getClass(), name, new Class<?>[0]);
            if (method == null || method.getReturnType().isPrimitive()) {
                continue;
            }
            try {
                method.setAccessible(true);
                Object value = method.invoke(host);
                if (value != null && isAwemeLike(value)) {
                    return value;
                }
            } catch (Throwable ignored) {
                // 换下一个候选方法
            }
        }
        return null;
    }

    /** 字段值（或它的父类）类型名里带 aweme —— 兜底，Aweme 类名被改时用。 */
    private static Object awemeByName(Object host) {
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
                if (value != null && !(value instanceof View) && isAwemeLike(value)) {
                    return value;
                }
            }
        }
        return null;
    }

    private static boolean isAwemeLike(Object value) {
        if (awemeClass != null && awemeClass.isInstance(value)) {
            return true;
        }
        for (Class<?> type = value.getClass(); type != null && type != Object.class;
                type = type.getSuperclass()) {
            if (type.getName().toLowerCase(Locale.ROOT).contains("aweme")) {
                return true;
            }
        }
        return false;
    }

    private static boolean looksLikeSharePanel(Object host) {
        String name = host.getClass().getName().toLowerCase(Locale.ROOT);
        return name.contains("share");
    }

    /** 这个面板是不是评论长按弹窗（它的 Fragment 字段里挂着那个类）。 */
    private static boolean isCommentDialog(Object host) {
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
                if (value == null) {
                    continue;
                }
                if (commentDialogClass != null && commentDialogClass.isInstance(value)) {
                    return true;
                }
                for (Class<?> valueType = value.getClass();
                        valueType != null && valueType != Object.class;
                        valueType = valueType.getSuperclass()) {
                    if (COMMENT_DIALOG_CLASS.equals(valueType.getName())) {
                        return true;
                    }
                }
            }
        }
        return false;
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
