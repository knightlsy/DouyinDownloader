package com.zz.douyin.hook;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import com.zz.douyin.HookLog;

/**
 * 评论区媒体下载：评论里的图片 + 语音评论。
 *
 * ## 为什么不再按类名找
 *
 * 上一版按「包路径变体 × 类名变体」列了 8 个候选类，真机日志证明**一个都不存在**，
 * 整个 {@code com.ss.android.ugc.aweme.comment} 包在当前宿主里已经没有了。
 * 继续枚举变体没有意义 —— 类名会变，但「评论区里那个承载评论数据、并且能拿到
 * 图片/语音 URL 的对象」一定存在。
 *
 * ## 现在的抓取路径（全程不依赖任何宿主类名）
 *
 * 1. **列表控件**：hook {@code RecyclerView} 的三个框架方法
 *    （setAdapter / setLayoutManager / onAttachedToWindow）。它们是 androidx 的
 *    具体方法，宿主子类要么不覆盖，要么覆盖后调 super —— 两种情况都会经过我们。
 * 2. **触控入口**：给每个登记到的 RecyclerView 挂一个我们自己的
 *    {@code OnItemTouchListener}（用 {@link Proxy} 实现，接口从宿主 ClassLoader 加载，
 *    避免模块自带的 androidx 与宿主的类身份不一致）。自己识别长按，不碰宿主监听器。
 * 3. **面板判定**：长按发生的那一下，用几何特征判断这个列表是不是评论面板
 *    （可见、够宽、够高、但不是铺满全屏的列表）。
 * 4. **item 数据对象**：三条路依次尝试 —— ViewHolder 字段 → adapter 的 items 列表
 *    （按 adapter position 取）→ itemView 子树的 tag / 自定义 View 字段。
 * 5. **通用探测**：{@link CommentMediaProbe} 递归扫字段找 URL，靠字段名与
 *    {@code @SerializedName} 判定图片/语音，靠评论特征分判定「这是不是一条评论」。
 *
 * ## 日志
 *
 * HookLog 每秒只放 20 条（I/D 12 条）。上一版一个类打一条，几十条就把配额吃光，
 * 真机丢了 55 条。这一版所有诊断走 {@link Diag}：普通诊断合并成一条多行消息，
 * 找不到的类只汇总计数，真正重要的节点（找到列表/找到 adapter/找到 URL）单独一条，
 * 并且本类自己限速到每秒 3 条 —— 再也吃不掉 HookLog 的配额。
 */
final class CommentHook {
    private static final String TAG = DouyinModule.TAG;
    /** HookLog 的 tag：App 侧日志页按它把评论媒体的探测结果聚在一起。 */
    private static final String LOG_TAG = "CommentHook";

    /** 列表控件候选：现代 androidx 与旧 support 包。 */
    private static final String[] RECYCLER_VIEW_CLASSES = {
            "androidx.recyclerview.widget.RecyclerView",
            "android.support.v7.widget.RecyclerView",
    };

    /** 长按判定阈值。比宿主的 500ms 略早，避免和它的长按面板抢同一帧。 */
    private static final long LONG_PRESS_MS = 450L;
    /** 长按期间手指允许移动的距离（dp），超过就算拖动/滚动。 */
    private static final float TOUCH_SLOP_DP = 10f;
    /** 悬浮入口按钮的存活时间：长按面板是瞬态 UI，用户没点就走了的话按钮要自己撤。 */
    /* 20 秒。
     *
     * 长按之后抖音自己的菜单会先弹出来盖住我们的按钮，用户得先把它关掉才看得见 ——
     * 12 秒里扣掉这一段剩不了多少。20 秒够「先关菜单、再看清、再点」。
     */
    private static final long BUTTON_TTL_MS = 20_000L;
    /** 长按判定命中后再等这么久才显示按钮，让宿主自己的长按菜单先出来。 */
    private static final long MENU_SETTLE_MS = 300L;
    /** 两次抓取之间的最小间隔，防止连续长按把主线程占满。 */
    private static final long CAPTURE_MIN_INTERVAL_MS = 250L;
    /** 单次抓取最多看多少个候选对象。 */
    private static final int MAX_CANDIDATES = 24;
    /** 判定为评论所需的最低特征分。 */
    private static final int COMMENT_SCORE_MIN = 3;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    /** 防重复下载：同一评论同一类媒体只允许一个在途任务。 */
    private static final Set<String> ACTIVE =
            Collections.synchronizedSet(new HashSet<>());

    private static SharedPreferences preferences;

    /**
     * 子系统可用性。hook 不上就必须能被 App 侧看到 —— 不能在用户长按评论时静默失败。
     */
    private static volatile boolean available;
    private static volatile String unavailableReason;

    /**
     * App 侧/其它模块查询：<b>RecyclerView 悬浮按钮</b>子系统是否可用。
     *
     * <p>注意这只是两条入口里的一条（E1）：评论长按面板注入
     * （{@link CommentItemEntry}）不依赖 RecyclerView，探测/下载链路也不读
     * 这个标志 —— 它为 false 时注入入口照样能点通，不能拿它当
     * 「评论下载整体可用性」去门控面板链路。
     */
    static boolean isAvailable() {
        return available;
    }

    /** 不可用原因（可用时为 null），给日志和 App 侧展示用。 */
    static String unavailableReason() {
        return unavailableReason;
    }

    // 宿主 RecyclerView 的反射句柄，install 期一次性解析
    private static Method addOnItemTouchListener;
    private static Method findChildViewUnder;
    private static Method getChildAdapterPosition;
    private static Method getChildViewHolder;
    private static Method getAdapter;
    /** 可选：拿不到就退化成不做滚动判定。 */
    private static Method getScrollState;
    /** 我们自己的 OnItemTouchListener 代理（实现宿主的接口）。 */
    private static Object touchListener;

    /** 已经挂过监听器的列表控件：弱引用，不给宿主 View 续命。 */
    private static final Map<View, Boolean> REGISTERED =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static int registeredCount;
    private static final List<String> registeredClasses = new ArrayList<>();

    // 当前手势（单指长按，同一时刻只可能有一个）
    private static float gestureDownX;
    private static float gestureDownY;
    private static Runnable pendingLongPress;

    /** 长按时抓到的纯字符串快照：宿主对象被回收后的兜底（URL 签名短期有效）。 */
    private static volatile Media snapshot;
    /** 弱引用持有宿主 item 对象 —— 不给它续命，点按钮时还活着就重新扫一遍。 */
    private static volatile WeakReference<Object> currentItem = new WeakReference<>(null);

    private static long lastCaptureAt;
    /** 字段清单每个类只打一次：它是诊断，不该每次长按都刷。 */
    private static final Set<String> INVENTORY_LOGGED =
            Collections.synchronizedSet(new HashSet<>());

    private static WeakReference<TextView> saveButton = new WeakReference<>(null);
    private static Runnable hideButton;
    private static Dialog chooser;

    private CommentHook() {
    }

    /**
     * 装载入口。**绝不抛异常**：任何一个环节失败都只影响本子系统自己，
     * 其余子系统照常装载。
     */
    static void install(
            DouyinModule module,
            ClassLoader loader,
            SharedPreferences prefs
    ) {
        preferences = prefs;
        available = false;
        unavailableReason = null;
        try {
            installInternal(module, loader);
        } catch (Throwable error) {
            markUnavailable(module, "装载过程抛异常: " + error);
        }
        /* 注入到抖音自己的菜单（评论长按弹窗）。
         *
         * 与上面的悬浮按钮是**两条独立通路**：悬浮按钮保留不动，注入链路万一在
         * 某个宿主版本上挂不上，用户至少还有原来的入口；反过来悬浮按钮被抖音的
         * 全屏遮罩盖住时，注入这条路是唯一能用的。
         *
         * 放在 installInternal 之后单独 try：RecyclerView 那条路失败（available=false）
         * 不应该连累注入 —— 注入器自己会重新探测评论对象，不依赖 RecyclerView。
         *
         * SharePanelInjector 还留在这里只是因为长按面板的下载链路要用它记的
         * preferences（分享面板注入本身已经下线，见 SharePanelInjector 注释）。
         */
        try {
            CommentMenuInjector.install(module, loader, prefs);
        } catch (Throwable error) {
            HookLog.w(LOG_TAG, "评论弹窗注入装载失败: " + error);
        }
        try {
            SharePanelInjector.install(module, loader, prefs);
        } catch (Throwable error) {
            HookLog.w(LOG_TAG, "长按面板下载链路装载失败: " + error);
        }
    }

    private static void installInternal(DouyinModule module, ClassLoader loader) {
        Class<?> recyclerView = null;
        List<String> missing = new ArrayList<>();
        for (String name : RECYCLER_VIEW_CLASSES) {
            try {
                recyclerView = Class.forName(name, false, loader);
            } catch (Throwable absent) {
                missing.add(name);
            }
            if (recyclerView != null) {
                break;
            }
        }
        if (recyclerView == null) {
            // 只汇总，不逐条打：两个名字一行就够
            markUnavailable(module, "宿主里没有 RecyclerView（试过 "
                    + String.join(" / ", missing) + "）");
            return;
        }

        Class<?> adapterClass = innerClass(recyclerView, "Adapter", loader);
        Class<?> layoutManagerClass = innerClass(recyclerView, "LayoutManager", loader);
        Class<?> listenerClass = innerClass(recyclerView, "OnItemTouchListener", loader);
        if (adapterClass == null || layoutManagerClass == null || listenerClass == null) {
            markUnavailable(module, "RecyclerView 在，但它的内部类缺失（Adapter="
                    + (adapterClass != null) + " LayoutManager=" + (layoutManagerClass != null)
                    + " OnItemTouchListener=" + (listenerClass != null) + "）");
            return;
        }

        try {
            addOnItemTouchListener = recyclerView.getDeclaredMethod(
                    "addOnItemTouchListener", listenerClass);
            findChildViewUnder = recyclerView.getDeclaredMethod(
                    "findChildViewUnder", float.class, float.class);
            getChildAdapterPosition = recyclerView.getDeclaredMethod(
                    "getChildAdapterPosition", View.class);
            getChildViewHolder = recyclerView.getDeclaredMethod(
                    "getChildViewHolder", View.class);
            getAdapter = recyclerView.getDeclaredMethod("getAdapter");
            addOnItemTouchListener.setAccessible(true);
            findChildViewUnder.setAccessible(true);
            getChildAdapterPosition.setAccessible(true);
            getChildViewHolder.setAccessible(true);
            getAdapter.setAccessible(true);
        } catch (Throwable error) {
            markUnavailable(module, "RecyclerView 的方法签名和预期不一致: " + error);
            return;
        }
        // 滚动状态是可选能力：拿不到只是少一层保护，不影响装载
        getScrollState = declaredMethod(recyclerView, "getScrollState");
        if (getScrollState != null) {
            getScrollState.setAccessible(true);
        }

        touchListener = Proxy.newProxyInstance(
                loader,
                new Class<?>[]{listenerClass},
                new TouchHandler()
        );

        Diag.begin();
        int hooked = 0;
        hooked += hookEntry(module,
                declaredMethod(recyclerView, "setAdapter", adapterClass),
                "douyin-comment-rv-adapter");
        hooked += hookEntry(module,
                declaredMethod(recyclerView, "setLayoutManager", layoutManagerClass),
                "douyin-comment-rv-layout");
        hooked += hookEntry(module,
                declaredMethod(recyclerView, "onAttachedToWindow"),
                "douyin-comment-rv-attach");
        if (hooked == 0) {
            Diag.flush();
            markUnavailable(module, "RecyclerView 一个可挂钩的入口都没有"
                    + "（三个方法都挂失败，详见前面的日志）");
            return;
        }

        available = true;
        unavailableReason = null;
        // 装载成功走 I 级（详细日志才转发），不走 Diag 的 W 通道；
        // Diag 留给长按诊断/失败，默认可见。
        HookLog.i(LOG_TAG, "评论媒体下载已装载：列表控件=" + recyclerView.getName()
                + " 挂钩入口=" + hooked + " 个；长按评论即可出现下载入口");
        Diag.flush();
        module.log(Log.INFO, TAG, "comment media hook installed on " + recyclerView.getName());
    }

    private static Class<?> innerClass(Class<?> outer, String simple, ClassLoader loader) {
        try {
            return Class.forName(outer.getName() + '$' + simple, false, loader);
        } catch (Throwable absent) {
            return null;
        }
    }

    /** 取声明的方法，取不到返回 null（由调用方记一行诊断，不让装载整体失败）。 */
    private static Method declaredMethod(Class<?> owner, String name, Class<?>... parameters) {
        try {
            return owner.getDeclaredMethod(name, parameters);
        } catch (Throwable absent) {
            return null;
        }
    }

    /** 挂一个「登记列表控件」的入口。任何失败只记一行诊断，不影响别的子系统。 */
    private static int hookEntry(DouyinModule module, Method method, String id) {
        if (method == null) {
            Diag.note("入口方法不存在: " + id);
            return 0;
        }
        int modifiers = method.getModifiers();
        if (Modifier.isAbstract(modifiers) || Modifier.isNative(modifiers)) {
            Diag.note("入口不可挂钩（抽象/原生）: " + method.getName());
            return 0;
        }
        try {
            module.hook(method)
                    .setId(id)
                    .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            register(chain.getThisObject());
                        } catch (Throwable error) {
                            // 登记失败绝不外抛：这是宿主正常的装载流程
                            Log.w(TAG, "comment list register failed", error);
                        }
                        return result;
                    });
            return 1;
        } catch (Throwable error) {
            Diag.note("挂钩失败 " + method.getName() + " ← " + error);
            return 0;
        }
    }

    private static void markUnavailable(DouyinModule module, String reason) {
        available = false;
        unavailableReason = reason;
        HookLog.w(LOG_TAG, "评论媒体下载不可用：" + reason);
        try {
            module.log(Log.WARN, TAG, "comment media download unavailable: " + reason);
        } catch (Throwable ignored) {
            // 日志本身失败不影响其它子系统
        }
    }

    /** 给一个列表控件挂上我们自己的触控监听（每个控件只挂一次）。 */
    private static void register(Object host) {
        if (!(host instanceof View view) || touchListener == null
                || addOnItemTouchListener == null) {
            return;
        }
        synchronized (REGISTERED) {
            if (REGISTERED.containsKey(view)) {
                return;
            }
            REGISTERED.put(view, Boolean.TRUE);
        }
        try {
            addOnItemTouchListener.invoke(host, touchListener);
        } catch (Throwable error) {
            Diag.note("挂触控监听失败 " + view.getClass().getName() + " ← " + error);
            return;
        }
        synchronized (REGISTERED) {
            registeredCount++;
            // 只留前 3 个类名：诊断要的是「有没有」，不是完整清单
            String name = view.getClass().getName();
            if (registeredClasses.size() < 3 && !registeredClasses.contains(name)) {
                registeredClasses.add(name);
            }
        }
    }

    // ---------------------------------------------------------------- 触控

    /** 宿主 OnItemTouchListener 的动态实现：只旁听，不拦截。 */
    private static final class TouchHandler implements InvocationHandler {
        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            String name = method.getName();
            try {
                if ("onInterceptTouchEvent".equals(name) && args != null && args.length == 2
                        && args[1] instanceof MotionEvent event) {
                    onIntercept(args[0], event);
                    // 一律 false：不抢宿主的手势，只旁听
                    return Boolean.FALSE;
                }
                if ("onTouchEvent".equals(name)
                        || "onRequestDisallowInterceptTouchEvent".equals(name)) {
                    return null;
                }
            } catch (Throwable error) {
                Log.w(TAG, "comment touch listener failed", error);
            }
            return defaultValue(method.getReturnType());
        }
    }

    private static Object defaultValue(Class<?> type) {
        if (type == null || type == void.class) {
            return null;
        }
        if (type == boolean.class) {
            return Boolean.FALSE;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == float.class) {
            return 0f;
        }
        if (type == double.class) {
            return 0d;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == char.class) {
            return (char) 0;
        }
        return null;
    }

    private static void onIntercept(Object list, MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            cancelPending();
            gestureDownX = event.getX();
            gestureDownY = event.getY();
            final Object target = list;
            final float x = gestureDownX;
            final float y = gestureDownY;
            pendingLongPress = () -> {
                pendingLongPress = null;
                onLongPress(target, x, y);
            };
            MAIN.postDelayed(pendingLongPress, LONG_PRESS_MS);
            return;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            if (pendingLongPress != null && movedTooFar(list, event)) {
                cancelPending();
            }
            return;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            cancelPending();
        }
    }

    private static boolean movedTooFar(Object list, MotionEvent event) {
        float slop = TOUCH_SLOP_DP;
        if (list instanceof View view && view.getResources() != null) {
            slop = TOUCH_SLOP_DP * view.getResources().getDisplayMetrics().density;
        }
        return Math.abs(event.getX() - gestureDownX) > slop
                || Math.abs(event.getY() - gestureDownY) > slop;
    }

    private static void cancelPending() {
        if (pendingLongPress != null) {
            MAIN.removeCallbacks(pendingLongPress);
            pendingLongPress = null;
        }
    }

    // ---------------------------------------------------------------- 抓取

    /** 长按落在列表里：判断是不是评论面板 → 拿 item 对象 → 扫媒体。 */
    private static void onLongPress(Object list, float x, float y) {
        if (!available || list == null) {
            return;
        }
        if (!ImmersiveUi.isModuleEnabled() || !enabled()) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (now - lastCaptureAt < CAPTURE_MIN_INTERVAL_MS) {
            return;
        }
        lastCaptureAt = now;

        Activity activity = ImmersiveUi.currentActivity();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        View decor = activity.getWindow().getDecorView();
        if (!(list instanceof View listView)) {
            return;
        }
        if (isScrolling(list)) {
            // 列表正在滚动：这时手指按住不是「长按一条评论」，是拖动
            return;
        }

        Diag.begin();
        String registeredSample;
        int registeredNow;
        synchronized (REGISTERED) {
            registeredNow = registeredCount;
            registeredSample = registeredClasses.isEmpty()
                    ? "" : " 例:" + String.join(",", registeredClasses);
        }
        Diag.note("长按: 已登记列表=" + registeredNow + " 个" + registeredSample);

        String geometry = describeGeometry(listView, decor);
        boolean sheet = looksLikeCommentSheet(listView, decor);
        Diag.note("列表=" + listView.getClass().getName()
                + " 在 view 树第 " + depthOf(listView, decor) + " 层 " + geometry
                + " 评论面板特征=" + (sheet ? "是" : "否"));
        if (!sheet) {
            // 刷视频的列表、搜索结果列表都会走到这里：不是评论面板，一律不打扰
            Diag.flush();
            return;
        }

        View itemView = null;
        try {
            itemView = (View) findChildViewUnder.invoke(list, x, y);
        } catch (Throwable error) {
            Diag.note("findChildViewUnder 失败 ← " + error);
        }
        if (itemView == null) {
            // 无媒体不弹 Toast（审查条目 36）：纯文字评论长按是高频正常操作，
            // 每分钟弹一次「没识别到媒体」纯属打扰；诊断只进日志
            Diag.note("长按位置下没有 itemView（点在列表空白处）");
            Diag.flush();
            return;
        }

        Object item = findItemObject(list, itemView);
        Media found = null;
        if (item != null) {
            CommentMediaProbe.Result result = CommentMediaProbe.scan(item);
            found = toMedia(result);
            Diag.key("命中 item=" + item.getClass().getName()
                    + " 评论特征分=" + CommentMediaProbe.commentScore(item)
                    + " 图片组=" + result.imageGroups.size()
                    + " 语音=" + result.audioUrls.size()
                    + " URL数=" + result.urlCount
                    + " 扫描节点=" + result.nodes
                    + (result.sample.isEmpty() ? "" : " 样例=" + result.sample));
            logInventoryOnce(item);
        } else {
            Diag.note("没拿到 item 数据对象（ViewHolder / adapter items / tag 三条路都没命中）");
        }
        Diag.flush();

        if (found == null || found.isEmpty()) {
            // 同上：没识别到媒体只记日志，不弹 Toast（审查条目 36）
            return;
        }
        final Media media = found;
        final long captureAt = now;
        currentItem = new WeakReference<>(item);
        snapshot = media;
        /* 新一次长按 = 新的显示对象：先撤掉上一次的悬浮按钮（审计 P0）。
         * 否则旧按钮在 TTL 内还挂着，点击却读已被本次覆盖的全局
         * currentItem/snapshot，下到的是这条新评论而非按钮出现时那条。 */
        removeSaveButton();
        // 抓取已在主线程（触控回调），但保险起见仍走 post：避免在宿主手势栈里弹 UI
        /* 延迟一点再显示，让抖音自己的长按菜单先弹完。
         *
         * 原来 450ms 就弹，比宿主的长按阈值（500ms）还早 —— 结果是我们的按钮先出现、
         * 抖音菜单随后盖上来，看起来像按钮被吃掉。现在晚 300ms 出场，顺序反过来：
         * 用户先看到抖音菜单，再看清右侧出现的下载按钮。
         */
        MAIN.postDelayed(() -> {
            /* 双入口去重（审查条目 36）：本次长按的面板里注入项已成功出现时
             * 不再显示悬浮圆按钮；注入没挂上/失败时悬浮按钮照常兜底。 */
            if (CommentItemEntry.injectedFor(media.commentId, captureAt)) {
                Log.i(TAG, "comment entry injected; floating button suppressed");
                return;
            }
            showSaveButton(activity, item, media);
        }, MENU_SETTLE_MS);
    }

    /**
     * 三条路找 item 的业务对象，按「评论特征分」挑最像评论的那个；
     * 分数都够不上就返回 null（宁可不给入口，也不下错文件）。
     */
    private static Object findItemObject(Object list, View itemView) {
        List<Object> candidates = new ArrayList<>();

        try {
            Object holder = getChildViewHolder.invoke(list, itemView);
            if (holder != null) {
                Diag.note("ViewHolder=" + holder.getClass().getName());
                candidates.addAll(CommentMediaProbe.collectCandidates(holder, 2, MAX_CANDIDATES));
            } else {
                Diag.note("ViewHolder=null");
            }
        } catch (Throwable error) {
            Diag.note("取 ViewHolder 失败 ← " + error);
        }

        try {
            Object adapter = getAdapter.invoke(list);
            if (adapter == null) {
                Diag.note("adapter=null");
            } else {
                List<?> items = CommentMediaProbe.findItemList(adapter);
                int position = -1;
                try {
                    Object raw = getChildAdapterPosition.invoke(list, itemView);
                    if (raw instanceof Integer value) {
                        position = value;
                    }
                } catch (Throwable ignored) {
                    // 位置拿不到就退化成「整个列表当候选」
                }
                Diag.note("adapter=" + adapter.getClass().getName()
                        + " items=" + (items == null ? "未找到" : items.size() + " 条")
                        + " position=" + position);
                if (items != null) {
                    if (position >= 0 && position < items.size()) {
                        candidates.add(items.get(position));
                    } else {
                        for (int index = 0;
                                index < items.size() && candidates.size() < MAX_CANDIDATES;
                                index++) {
                            candidates.add(items.get(index));
                        }
                    }
                }
            }
        } catch (Throwable error) {
            Diag.note("取 adapter/items 失败 ← " + error);
        }

        candidates.addAll(CommentMediaProbe.collectFromView(itemView, 40));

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
        Diag.note("候选对象=" + candidates.size() + " 个，最高评论特征分=" + bestScore);
        if (best == null || bestScore < COMMENT_SCORE_MIN) {
            return null;
        }
        return best;
    }

    /**
     * 列表是否正在滚动。
     *
     * 我们只在 onInterceptTouchEvent 里旁听手势：子 View 吃掉 DOWN 时能收到 MOVE/UP，
     * 但列表自己开始拖动后就不一定再回调过来。所以长按定时器到点时必须再查一次
     * 滚动状态，否则「按住拖动」会被误判成长按。
     */
    private static boolean isScrolling(Object list) {
        if (getScrollState == null) {
            return false;
        }
        try {
            Object state = getScrollState.invoke(list);
            // RecyclerView.SCROLL_STATE_IDLE == 0
            return state instanceof Integer value && value != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Media toMedia(CommentMediaProbe.Result result) {
        Media media = new Media();
        if (result == null) {
            return media;
        }
        media.imageCandidates.addAll(result.imageGroups);
        media.audioCandidates.addAll(result.audioUrls);
        media.commentId = result.commentId;
        media.awemeId = result.awemeId;
        media.text = result.text;
        media.author = result.author;
        return media;
    }

    /**
     * 从一条评论对象里提取媒体 URL。
     *
     * 保留这个入口：外部按旧约定调用仍然有效，内部走通用探测。
     */
    static Media extractMedia(Object comment) {
        return toMedia(CommentMediaProbe.scan(comment));
    }

    // ---------------------------------------------------------------- 给注入器用
    //
    // 评论长按弹窗里的注入行（CommentMenuInjector）复用这里的探测结果和下载链路，
    // 不重写任何一段逻辑。

    /** 注入点用：最近一次长按抓到的媒体快照（没抓过就是 null）。 */
    static Media latestSnapshot() {
        return snapshot;
    }

    /** 注入点用：最近一次长按抓到的宿主评论对象（弱引用，可能已被回收）。 */
    static Object latestItem() {
        return currentItem.get();
    }

    /** 注入点用：最近一次长按抓取的时刻（uptimeMillis），没抓过就是 0。 */
    static long latestCaptureAt() {
        return lastCaptureAt;
    }

    /** 注入点用：对任意评论对象跑一遍现有探测。 */
    static Media mediaOf(Object comment) {
        return extractMedia(comment);
    }

    /** 注入点用：评论下载开关 —— 与悬浮按钮共用同一个门控。 */
    static boolean commentDownloadEnabled() {
        return enabled();
    }

    /**
     * 注入点用：走现有下载链路（去重键、Toast、CommentMediaDownloader 都在里面）。
     *
     * 拿不到 Activity 就只记日志：宁可什么都不做，也不要在注入入口上静默失败。
     */
    static void requestDownload(Activity activity, Media media, boolean images) {
        if (activity == null) {
            HookLog.w(LOG_TAG, "注入入口点击：拿不到 Activity，下载已取消");
            return;
        }
        startDownload(activity, media, images);
    }

    /** 字段类型清单：每个类只打一次，这是下次写死反射路径唯一需要的输入。 */
    private static void logInventoryOnce(Object item) {
        String className = item.getClass().getName();
        if (!INVENTORY_LOGGED.add(className)) {
            return;
        }
        for (String line : CommentMediaProbe.inventory(item, 120)) {
            Diag.key(line);
        }
    }

    private static boolean enabled() {
        try {
            return com.zz.douyin.FilterPreferences.readCommentDownload(preferences);
        } catch (RuntimeException error) {
            return false;
        }
    }

    /**
     * 总开关的<b>现读</b>值（S3 运行时急停）。
     *
     * <p>{@link ImmersiveUi#isModuleEnabled()} 是监听器刷新的缓存标志，
     * 跨进程偏好变更通知偶尔会丢；点击是低频动作，每次现读偏好没有成本，
     * 保证「在 App 里关了总开关，抖音里已注入的入口立刻停」。
     * 偏好桥读不到时退回缓存标志，不因读失败误杀。
     */
    static boolean masterEnabledNow() {
        try {
            SharedPreferences prefs = preferences != null
                    ? preferences : com.zz.douyin.HookLog.prefs();
            if (prefs != null) {
                return com.zz.douyin.FilterPreferences.readModuleEnabled(prefs);
            }
        } catch (RuntimeException ignored) {
            // 往下退回缓存标志
        }
        return ImmersiveUi.isModuleEnabled();
    }

    /**
     * 已注入入口的点击急停检查（S3）：总开关关着就拦下并提示，返回 true。
     *
     * <p>取舍：入口已经注入宿主自己的数据结构（面板项/Module），运行时
     * 撤不回来，只能点击时拦截。选「提示」而不是「静默不响应」——
     * 静默会让用户以为入口坏了；提示里说明入口残留的原因和消失条件
     * （重启抖音），重新打开开关则立刻恢复可用、无需重启。
     */
    static boolean masterSwitchBlocks(Context context) {
        if (masterEnabledNow()) {
            return false;
        }
        toast(context, "无水印下载已关闭（总开关）：重新打开开关即可使用；"
                + "已注入的入口将在重启抖音后消失");
        return true;
    }

    // ---------------------------------------------------------------- 面板判定

    /**
     * 这个列表像不像评论面板。
     *
     * 判据全是几何特征：评论面板是底部弹起的半屏列表 —— 够宽、够高，
     * 但**不铺满全屏**（铺满的是刷视频的列表和搜索结果）。类名带 comment
     * 只作为额外加分，不作为唯一依据（类名已经证明不可信）。
     */
    private static boolean looksLikeCommentSheet(View list, View decor) {
        if (!list.isAttachedToWindow() || !list.isShown()) {
            return false;
        }
        Rect rect = new Rect();
        if (!list.getGlobalVisibleRect(rect)) {
            return false;
        }
        int decorWidth = decor.getWidth();
        int decorHeight = decor.getHeight();
        if (decorWidth <= 0 || decorHeight <= 0) {
            return false;
        }
        String name = list.getClass().getName().toLowerCase(Locale.ROOT);
        if (name.contains("comment")) {
            return true;
        }
        return rect.width() >= decorWidth * 0.55f
                && rect.height() >= decorHeight * 0.22f
                && rect.height() <= decorHeight * 0.92f
                && rect.top >= decorHeight * 0.06f;
    }

    private static String describeGeometry(View list, View decor) {
        Rect rect = new Rect();
        if (!list.getGlobalVisibleRect(rect)) {
            return "不可见";
        }
        int decorWidth = Math.max(1, decor.getWidth());
        int decorHeight = Math.max(1, decor.getHeight());
        return String.format(Locale.ROOT, "占屏 宽%d%% 高%d%% 顶%d%%",
                Math.round(rect.width() * 100f / decorWidth),
                Math.round(rect.height() * 100f / decorHeight),
                Math.round(rect.top * 100f / decorHeight));
    }

    /** 这个 View 离 decorView 有几层。 */
    private static int depthOf(View view, View decor) {
        int depth = 0;
        View current = view;
        while (current != null && current != decor && depth < 60) {
            current = current.getParent() instanceof View parent ? parent : null;
            depth++;
        }
        return depth;
    }

    /**
     * 点按钮时优先从缓存的 item 对象重新扫一遍（URL 带签名，重新拿更稳）；
     * 对象已被 GC 就退回长按时的快照 —— 快照里的 URL 几秒内仍然有效。
     */
    /**
     * 只刷新按钮显示时绑定的那条评论（审计 P0）：绝不读全局
     * currentItem/snapshot——按钮显示后用户再长按别的评论，全局已被
     * 覆盖，读全局就会下错评论。绑定对象被 GC 或重扫为空时退回
     * 显示时的快照 media（同一条评论，URL 短期有效）。
     */
    private static Media refreshMedia(Object boundItem, Media boundMedia) {
        if (boundItem != null) {
            try {
                Media fresh = extractMedia(boundItem);
                if (fresh != null && !fresh.isEmpty()
                        && sameComment(fresh, boundMedia)) {
                    return fresh;
                }
                if (fresh != null && !fresh.isEmpty()) {
                    // 绑定对象内容已变（宿主复用/改写）：宁可用显示时
                    // 快照，也不能下到另一条评论。
                    HookLog.w(LOG_TAG, "悬浮按钮绑定对象重扫与显示快照不一致，"
                            + "退回显示时快照");
                }
            } catch (Throwable error) {
                Log.w(TAG, "refresh comment media failed", error);
            }
        }
        return boundMedia;
    }

    /** 两份媒体是不是同一条评论：commentId 都有就比 id，否则比首个 URL。 */
    private static boolean sameComment(Media a, Media b) {
        if (a == null || b == null) {
            return false;
        }
        if (!a.commentId.isEmpty() && !b.commentId.isEmpty()) {
            return a.commentId.equals(b.commentId);
        }
        String urlA = firstUrl(a);
        String urlB = firstUrl(b);
        return !urlA.isEmpty() && urlA.equals(urlB);
    }

    private static String firstUrl(Media media) {
        if (!media.imageCandidates.isEmpty()
                && !media.imageCandidates.get(0).isEmpty()) {
            return media.imageCandidates.get(0).get(0);
        }
        return media.audioCandidates.isEmpty() ? "" : media.audioCandidates.get(0);
    }

    // ---------------------------------------------------------------- UI

    /** 悬浮入口按钮：非模态，不挡抖音自己的长按面板（视觉复用暂停下载按钮的模式）。 */
    private static void showSaveButton(Activity activity, Object boundItem, Media media) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            HookLog.w(LOG_TAG, "按钮没显示：Activity 已结束或为空");
            return;
        }
        View decor = activity.getWindow().getDecorView();
        /* 这里原本写的是 instanceof FrameLayout，不是就静默 return。
         *
         * 那等于把「探测成功但按钮不出现」做成了无声失败：真机上看到的就是
         * 数据全抓到了、按钮没有、日志里也一个字都没有，完全无从下手。
         *
         * 实际上往里加一个悬浮 View 只需要 ViewGroup，FrameLayout 的 LayoutParams
         * 可以退化成 ViewGroup.MarginLayoutParams。这里放宽到 ViewGroup，并且
         * 无论成败都留一条日志。
         */
        if (!(decor instanceof ViewGroup)) {
            HookLog.w(LOG_TAG, "按钮没显示：DecorView 不是 ViewGroup（实际 "
                    + decor.getClass().getName() + "）");
            return;
        }
        ViewGroup container = (ViewGroup) decor;

        removeSaveButton();
        TextView button = new TextView(activity);
        // 入口文案统一叫法（审查 31）：与分享面板一致叫「无水印下载」，
        // 不再是只有内部才懂的「↓评论」
        button.setText("无水印\n下载");
        button.setTextColor(Color.WHITE);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        button.setGravity(Gravity.CENTER);
        button.setIncludeFontPadding(false);
        button.setContentDescription("无水印下载该评论的图片或语音");
        button.setClickable(true);
        button.setFocusable(true);
        button.setElevation(dp(decor, 6));
        GradientDrawable background = new GradientDrawable();
        background.setShape(GradientDrawable.OVAL);
        background.setColor(0x73000000);
        background.setStroke(dp(decor, 1), 0x66FFFFFF);
        button.setBackground(background);
        // 点击闭包钉死显示时的 item+media（审计 P0）：下载对象必须
        // 与按钮出现时那条评论一致，不读之后可能被覆盖的全局状态。
        final Object itemForButton = boundItem;
        final Media mediaForButton = media;
        button.setOnClickListener(ignored -> {
            removeSaveButton();
            showChooser(activity, itemForButton, mediaForButton);
        });

        /* 位置：右侧中部，不用底部。
         *
         * 原来放 bottomMargin=150dp（底部、输入框上方），但抖音长按评论弹出的菜单
         * 本身就是从底部上来的，直接把按钮盖住 —— 用户看到的现象就是「长按了，
         * 抖音菜单出来了，下载按钮没了」。
         *
         * 改成竖直居中贴右边：抖音菜单占下半屏，按钮在中部偏侧，互不遮挡，
         * 而且拇指够得着。52dp 的圆离右边缘 10dp，不压住评论区的操作按钮。
         */
        int buttonSize = dp(decor, 52);
        ViewGroup.LayoutParams params;
        if (container instanceof FrameLayout) {
            // DecorView 正常就是 FrameLayout，gravity 必须用它的 LayoutParams 才有
            FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(
                    buttonSize,
                    buttonSize,
                    Gravity.END | Gravity.TOP
            );
            flp.rightMargin = dp(decor, 10);
            // 距顶 180dp ≈ 屏幕上部四分之一处。抖音的长按菜单是全屏遮罩 + 底部
            // 面板，遮罩期间我们的按钮必然在最底层（同一 window 内改不了层级），
            // 所以位置的意义是「菜单关掉之后能立刻看见」而不是「盖在菜单上面」。
            // 放这里：底部面板够不着，评论列表也没被大面积挡住。
            flp.topMargin = dp(decor, 180);
            params = flp;
        } else {
            // 兜底：非 FrameLayout 的容器没有 gravity 概念，只能靠 margin 推，
            // 这时贴在右侧靠上位置，至少不会被底部菜单压住
            ViewGroup.MarginLayoutParams mlp =
                    new ViewGroup.MarginLayoutParams(buttonSize, buttonSize);
            mlp.rightMargin = dp(decor, 10);
            mlp.topMargin = dp(decor, 180);
            params = mlp;
        }
        container.addView(button, params);
        button.bringToFront();
        saveButton = new WeakReference<>(button);
        hideButton = CommentHook::removeSaveButton;
        MAIN.postDelayed(hideButton, BUTTON_TTL_MS);
        HookLog.i(LOG_TAG, "下载按钮已显示：图片 " + media.imageCandidates.size()
                + " 张、语音 " + media.audioCandidates.size() + " 条"
                + "；" + (BUTTON_TTL_MS / 1000) + " 秒后自动收起（找不到就是没显示出来）");
    }

    private static void removeSaveButton() {
        if (hideButton != null) {
            MAIN.removeCallbacks(hideButton);
            hideButton = null;
        }
        TextView button = saveButton.get();
        if (button != null) {
            View parent = (View) button.getParent();
            if (parent instanceof ViewGroup group) {
                group.removeView(button);
            }
        }
        saveButton = new WeakReference<>(null);
    }

    private static void showChooser(Activity activity, Object boundItem, Media boundMedia) {
        // 不查 RecyclerView 子系统的 available（E1）：能走到这里说明媒体
        // 已经抓到，探测/下载链路不依赖那个子系统；拿它门控只会把
        // 「注入了却点不通」做成静默失败。总开关倒是要现查（S3）。
        if (masterSwitchBlocks(activity)) {
            return;
        }
        Media media = refreshMedia(boundItem, boundMedia);
        if (media == null || media.isEmpty()) {
            toast(activity, "该评论没有可下载的图片或语音");
            return;
        }
        List<String> labels = new ArrayList<>();
        List<Boolean> imageKind = new ArrayList<>();
        if (media.hasImages()) {
            labels.add("评论图片（" + media.imageCandidates.size() + " 张）");
            imageKind.add(Boolean.TRUE);
        }
        if (media.hasAudio()) {
            labels.add("评论语音（MP3）");
            imageKind.add(Boolean.FALSE);
        }

        // Activity 已 finish/destroy 时 Builder.create()/show() 抛
        // BadTokenException，直接崩宿主；入口先查，show 再包一层兜底。
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        dismissChooser();
        // 评论 chooser 复用玻璃弹窗（审查 31：此前是系统 AlertDialog，
        // 与作品下载的玻璃弹窗是两套语言）；失败退回 AlertDialog 降级。
        // 标题与分享面板入口统一叫「无水印下载」。
        try {
            Dialog glass = GlassChooser.show(activity, "无水印下载", labels, which -> {
                try {
                    startDownload(activity, media, imageKind.get(which));
                } catch (Throwable error) {
                    Log.w(TAG, "comment chooser pick failed", error);
                }
            });
            if (glass != null) {
                chooser = glass;
                chooser.setOnDismissListener(dialog -> {
                    if (chooser == dialog) {
                        chooser = null;
                    }
                });
                return;
            }
        } catch (Throwable error) {
            Log.i(TAG, "comment glass chooser unavailable, fallback", error);
        }
        try {
            chooser = new AlertDialog.Builder(activity)
                    .setTitle("无水印下载")
                    .setItems(labels.toArray(new String[0]), (dialog, which) -> {
                        // 回调跑在宿主点击分发里，抛异常就是崩宿主，必须隔离。
                        try {
                            startDownload(activity, media, imageKind.get(which));
                        } catch (Throwable error) {
                            Log.w(TAG, "comment chooser pick failed", error);
                        }
                    })
                    .setNegativeButton("取消", null)
                    .create();
            chooser.setOnDismissListener(dialog -> {
                if (chooser == dialog) {
                    chooser = null;
                }
            });
            chooser.show();
        } catch (Throwable error) {
            Log.w(TAG, "comment chooser show failed", error);
            chooser = null;
        }
    }

    private static void dismissChooser() {
        Dialog current = chooser;
        chooser = null;
        if (current != null) {
            try {
                if (current.isShowing()) {
                    current.dismiss();
                }
            } catch (Throwable ignored) {
                // window 可能随 Activity 一起没了
            }
        }
    }

    private static void startDownload(Activity activity, Media media, boolean images) {
        // E1：面板注入链路与悬浮按钮在这里汇合，但只有悬浮按钮依赖
        // RecyclerView 子系统（available）。媒体已由调用方探测好、
        // CommentMediaDownloader 也不碰 RecyclerView，所以这里绝不能
        // 用 available 门控 —— 否则宿主没有 RecyclerView 时面板里
        // 注入了入口、点了却只弹「不可用」。
        // S3：总开关点击时现读，关了就拦下提示（入口撤不回来）。
        if (masterSwitchBlocks(activity)) {
            return;
        }
        Context context = activity.getApplicationContext();
        String key = media.cacheKey() + ':' + (images ? "images" : "audio");
        if (!ACTIVE.add(key)) {
            toast(context, "该评论媒体正在保存");
            return;
        }
        /* 进度/排队/取消/终态都走通知（审查条目 36），这里不再叠 Toast；
         * 通知发不出去时 VideoDownloader.finishProgress 会退回 Toast。 */
        CommentMediaDownloader.downloadAsync(context, media, images,
                (message, success, result, files) -> {
                    ACTIVE.remove(key);
                    // 两条子路径（注入菜单行/悬浮按钮）都汇到 startDownload，
                    // 入口统一标 comment_longpress，终态（含失败/取消）都记一条
                    publishCommentHistory(context, media, images, result, files);
                });
    }

    /**
     * 把这次评论下载记进共享历史并上报后台，与作品下载同一条广播通道
     * （VideoDownloader.sendHistoryBroadcast → HistoryReceiver 落盘/上报）。
     *
     * 此前评论下载完全不上报、也不进历史，后台一直看不见这条入口。
     * 字段降级（采不到就留空，不猜）：
     * - contentId 用评论 id。不能拿作品 id 顶：服务端按
     *   (device_id, content_id) 去重，作品 id 会和同一作品的视频下载
     *   记录撞键，评论记录会被当重复直接丢掉。作品 id 改拼进
     *   originalUrl（标准链接，App 里能重新解析）；两者都采不到时
     *   contentId/originalUrl 留空 —— 服务端对 comment_longpress
     *   放宽了 original_url 必填，本地历史则因缺 contentId 自动不落盘，
     *   只剩上报一条，不会在历史页留一条打不开的空记录。
     * - title 用评论文字截断，author 用评论作者昵称。
     * - 失败/取消记录由 HistoryReceiver 分流，只上报不进用户历史，
     *   与作品下载一致。
     */
    private static void publishCommentHistory(
            Context context,
            Media media,
            boolean images,
            String result,
            List<String> files
    ) {
        try {
            org.json.JSONObject record = new org.json.JSONObject();
            String commentId = media == null ? "" : media.commentId;
            String awemeId = media == null ? "" : media.awemeId;
            // id 带评论 id：同一条评论重复下载不堆记录；采不到 id 时用时间戳，
            // 这种记录缺 contentId 本来就不进历史，只供上报区分
            record.put("id", "xposed-comment-"
                    + (commentId.isEmpty()
                            ? Long.toString(System.currentTimeMillis()) : commentId)
                    + (images ? "-img" : "-aud"));
            record.put("contentId", commentId);
            String text = media == null ? "" : media.text;
            record.put("title", text.length() <= 200 ? text : text.substring(0, 200));
            record.put("author", media == null ? "" : media.author);
            record.put("coverUrl", "");
            // kind 供本地历史页分类（image/audio 两档）；contentType 是
            // 服务端枚举，评论图片/语音与作品图集/音频分开统计
            record.put("kind", images ? "image" : "audio");
            record.put("contentType", images ? "COMMENT_IMAGE" : "COMMENT_AUDIO");
            record.put("originalUrl", awemeId.isEmpty()
                    ? "" : "https://www.douyin.com/video/" + awemeId);
            record.put("downloadTime", System.currentTimeMillis());
            org.json.JSONArray downloaded = new org.json.JSONArray();
            if (files != null) {
                for (String name : files) {
                    if (name != null && !name.isEmpty()) {
                        downloaded.put(name);
                    }
                }
            }
            record.put("downloadedFiles", downloaded);
            record.put("source", "xposed");
            record.put("entry", VideoDownloader.ENTRY_COMMENT_LONGPRESS);
            record.put("result", result == null || result.isEmpty()
                    ? "failed" : result);
            VideoDownloader.sendHistoryBroadcast(context, record);
        } catch (Throwable error) {
            Log.w(TAG, "publishCommentHistory failed", error);
        }
    }

    private static void toast(Context context, String message) {
        if (context == null) {
            return;
        }
        try {
            Toast.makeText(context, message, Toast.LENGTH_LONG).show();
        } catch (RuntimeException ignored) {
            // 个别 ROM 在后台弹 Toast 会抛 SecurityException，忽略
        }
    }

    private static int dp(View view, int value) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value,
                view.getResources().getDisplayMetrics()
        );
    }

    // ---------------------------------------------------------------- 诊断

    /**
     * 评论诊断的日志闸门。
     *
     * HookLog 每秒只放 20 条（其中 I/D 12 条），上一版「一个类一条」把配额吃光，
     * 真机直接丢了 55 条。这里做三件事：
     *
     * - **合并**：普通诊断（{@link #note}）攒进缓冲，flush 时拼成一条多行消息，
     *   单条不超过 460 字符（HookLog 上限 500），超了就自动分条。
     * - **单独**：真正重要的节点（{@link #key}）立刻单独一条。
     * - **限速**：本类每秒最多 3 条，超出的延后并计数，下个窗口补一条汇总。
     *
     * 这样评论诊断永远吃不掉 HookLog 的配额。
     */
    private static final class Diag {
        private static final int MAX_CHARS = 460;
        private static final int BUDGET_PER_WINDOW = 3;
        private static final long WINDOW_MS = 1_000L;
        private static final int MAX_LINES = 40;
        private static final int MAX_DEFERRED = 12;

        private static final List<String> LINES = new ArrayList<>();
        private static final Deque<String> DEFERRED = new ArrayDeque<>();
        private static long windowStart;
        private static int sent;
        private static int suppressed;

        private Diag() {
        }

        static synchronized void begin() {
            LINES.clear();
        }

        /** 普通诊断：进缓冲，等 flush 时合并。 */
        static synchronized void note(String line) {
            if (line == null || line.isEmpty()) {
                return;
            }
            if (LINES.size() >= MAX_LINES) {
                suppressed++;
                return;
            }
            LINES.add(line);
        }

        /** 关键节点：立刻单独一条（仍受本类限速约束）。 */
        static synchronized void key(String line) {
            emit(line);
        }

        /** 把缓冲里的诊断合并发出。 */
        static synchronized void flush() {
            if (LINES.isEmpty()) {
                return;
            }
            StringBuilder chunk = new StringBuilder();
            for (String line : LINES) {
                String clipped = line.length() <= MAX_CHARS
                        ? line : line.substring(0, MAX_CHARS);
                if (chunk.length() > 0 && chunk.length() + clipped.length() + 1 > MAX_CHARS) {
                    emit(chunk.toString());
                    chunk.setLength(0);
                }
                if (chunk.length() > 0) {
                    chunk.append('\n');
                }
                chunk.append(clipped);
            }
            if (chunk.length() > 0) {
                emit(chunk.toString());
            }
            LINES.clear();
        }

        private static void emit(String message) {
            if (message == null || message.isEmpty()) {
                return;
            }
            long now = System.currentTimeMillis();
            if (now - windowStart >= WINDOW_MS) {
                windowStart = now;
                sent = 0;
                if (suppressed > 0) {
                    // 汇总走 W 级：HookLog 给 W/E 留了独立名额，不会被 I 级挤掉
                    HookLog.w(LOG_TAG, "评论诊断限流：上一秒有 " + suppressed
                            + " 行被延后或丢弃（本类每秒上限 " + BUDGET_PER_WINDOW + " 条）");
                    suppressed = 0;
                }
            }
            if (sent >= BUDGET_PER_WINDOW) {
                suppressed++;
                if (DEFERRED.size() < MAX_DEFERRED) {
                    DEFERRED.add(message);
                } else {
                    suppressed++;
                }
                return;
            }
            sent++;
            /* 用 W 级而不是 I 级。
             *
             * 日志默认关闭时 I/D 不转发，只有 W/E 始终转发（见 HookLog.enqueue）。
             * 评论诊断恰恰是「出问题才需要看」的东西 —— 走 I 级的话，用户不去
             * 设置里开日志就永远看不到，等于白做。它本来也不是正常流水，
             * 只在长按评论时产生，且这里每秒最多 3 条、有缓冲合并，量可控。
             */
            HookLog.w(LOG_TAG, message);
            while (sent < BUDGET_PER_WINDOW && !DEFERRED.isEmpty()) {
                sent++;
                HookLog.w(LOG_TAG, DEFERRED.poll());
            }
        }
    }

    /** 触发时提取的纯字符串快照：之后不再持有任何宿主对象。 */
    static final class Media {
        /** 每张评论图片的候选 URL：同一张图的多个镜像在一组里。 */
        final List<List<String>> imageCandidates = new ArrayList<>();
        /** 语音候选：main_url 解码版在前，原串 / backup_url 兜底。 */
        final List<String> audioCandidates = new ArrayList<>();
        /*
         * 评论元数据（下载记录上报用）：与媒体 URL 同一趟探测采集，
         * 采不到为空字符串。见 CommentMediaProbe.extractMeta。
         */
        String commentId = "";
        String awemeId = "";
        String text = "";
        String author = "";

        boolean hasImages() {
            return !imageCandidates.isEmpty();
        }

        boolean hasAudio() {
            return !audioCandidates.isEmpty();
        }

        boolean isEmpty() {
            return !hasImages() && !hasAudio();
        }

        /** 防重复下载的去重键：首个图片/语音候选足够区分。 */
        String cacheKey() {
            String image = imageCandidates.isEmpty()
                    ? "" : imageCandidates.get(0).get(0);
            String audio = audioCandidates.isEmpty()
                    ? "" : audioCandidates.get(0);
            return image + '|' + audio;
        }
    }
}
