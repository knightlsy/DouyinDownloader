package com.zz.douyin.hook;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.ImageView;
import android.widget.RelativeLayout;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

final class ImmersiveUi {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Runnable SCAN_TASK = ImmersiveUi::scan;
    private static final long FALLBACK_CONTENT_CHECK_INTERVAL_MS = 900L;
    private static final long UI_TRANSITION_HOLD_MS = 3_000L;
    /**
     * 稳态看门狗间隔。
     *
     * 原来 scan() 的 finally 里无条件重排 100ms，等于常驻 10Hz 轮询。现在只在真正
     * 依赖时间的变化上排短定时（见 nextScanDelay）：触摸 / 翻页 / 播放状态变化等
     * 事件直接 scheduleScan(0) 叫醒；这个 2 秒看门狗只兜「宿主自己弹出来、没有任何
     * 事件」的 UI。
     */
    private static final long IDLE_SCAN_INTERVAL_MS = 2_000L;
    /** 评论区面板打开期间的复查间隔：面板是宿主 UI，关闭没有事件可挂。 */
    private static final long COMMENT_POLL_INTERVAL_MS = 500L;
    /** 内容过滤 armed 窗口内的复查间隔，对齐 checkCurrentFeedContent 的 220ms 最小间隔。 */
    private static final long CONTENT_CHECK_ACTIVE_INTERVAL_MS = 230L;
    private static final Map<View, SavedView> HIDDEN =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Set<View> GESTURE_PATHS =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Map<View, Integer> ROOT_SYSTEM_UI =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<View, ViewGroup.LayoutParams> EXPANDED_VIEWPORTS =
            Collections.synchronizedMap(new WeakHashMap<>());
    /** 上一次内容检查是否处于「拿不到 model」状态；只用于状态翻转时打日志。 */
    private static volatile boolean contentUnavailableLogged;

    /*
     * 翻页诊断与兜底用的状态。
     *
     * 背景：抖音短剧集间广告在倒计时结束前不让滑。拦截很可能发生在 RTViewPager
     * （com.ss.android.ugc.aweme.common.widget.RTViewPager，一个自定义 ViewPager 子类）
     * 内部的私有开关上 —— 那个字段混淆后会改名，静态读代码根本不知道叫什么。
     * 所以这里做两件事：
     *   1. 翻页收尾时把 pager 的实际状态打出来（含所有 boolean 字段名），
     *      一次日志就能看出「手势到没到 pager」「哪个开关是 false」。
     *   2. 如果手势翻页没生效，改用 setCurrentItem 直接跳 —— 这个方法不经过
     *      触摸链路，天生不受任何「禁止触摸」开关影响。
     */
    private static WeakReference<View> swipeTarget = new WeakReference<>(null);
    private static volatile int swipeOriginItem = -1;
    /** 按 class 缓存反射到的 pager 方法，避免每次翻页重新找。 */
    private static final java.util.Map<String, java.lang.reflect.Method> PAGER_METHODS =
            java.util.Collections.synchronizedMap(new java.util.HashMap<>());

    private static final ViewTreeObserver.OnPreDrawListener HIDDEN_VIEW_GUARD =
            () -> {
                reassertHiddenViews();
                return true;
            };
    private static WeakReference<View> hiddenGuardRoot = new WeakReference<>(null);
    private static volatile boolean showDanmaku;
    private static volatile boolean openCommentsOnDoubleTap;
    private static volatile boolean moduleEnabled = true;
    private static volatile boolean blockDoubleTap;
    /*
     * 初值 fail-closed（条目 10）：偏好读到之前沉浸/自动翻页都不生效。
     * configurePreferences 会在子系统装载时立刻按真实配置刷新
     * （从未设置时默认开，保持既有行为；读不到时保持上次值/关）。
     */
    private static volatile boolean immersiveEnabled;
    private static volatile boolean autoNextOnComplete;
    private static volatile boolean autoSkipOnError;
    /** HIDDEN 非空的快速标志：触摸/每帧路径先看它，不拿锁查 WeakHashMap。 */
    private static volatile boolean hiddenViewsActive;
    /** 上次因宿主浮层暂停沉浸的浮层类名，只用于日志去重。 */
    private static String lastOverlayClass;
    // 首次使用引导：只允许弹一次 Toast，避免每次暂停都骚扰用户。
    // 持久化（审查条目 7）：此前只有进程内标志，抖音每重启一次就再弹一遍。
    // 远程偏好在 hook 侧只读（libxposed 契约，写了静默失效），所以「已展示」
    // 落宿主私有目录的标记文件 —— 与 SparkRunner 续火花账本同一套做法。
    // 同时读远程偏好键 pause_hint_shown：App 侧将来若写这个键，这里直接认。
    private static volatile boolean pauseHintShown;
    private static final String PAUSE_HINT_MARKER = "douxianren_pause_hint_shown";
    private static final String KEY_PAUSE_HINT_SHOWN = "pause_hint_shown";
    private static SharedPreferences immersivePreferences;
    private static final SharedPreferences.OnSharedPreferenceChangeListener
            PREFERENCE_LISTENER = (preferences, key) -> {
                refreshPreferences(preferences);
            };

    private static WeakReference<Activity> active = new WeakReference<>(null);
    private static WeakReference<View> activeRoot = new WeakReference<>(null);
    /**
     * 当前 Activity 是否处于 resumed。扫描链只在 resumed 期间自续：
     * pause / 模块关闭后停链，resume 时重启。原来 scan() 的 finally 无条件
     * 重排，退到后台、横屏页、decor 为 null 时扫描链以 250~500ms 永久空转，
     * 还带着全树遍历和反射，白吃 perf 提交省下的电。
     */
    private static volatile boolean activityResumed;
    /** decor 连续拿不到的扫描次数；封顶后退到看门狗间隔，不再 250ms 空转。 */
    private static int decorMissingScans;
    private static boolean scanScheduled;
    /** 已排扫描的到期时刻（uptimeMillis）；配合 scanScheduled 支持「事件提前抢占」。 */
    private static long scanDueAt;
    private static boolean swipeRunning;
    private static long swipeToken;
    private static boolean videoMissingLogged;
    private static boolean activityResolveErrorLogged;
    private static long lastScanFailureAt;
    private static long transitionBoostUntil;
    private static float touchDownX;
    private static float touchDownY;
    private static long touchDownAt;
    private static long touchGestureToken;
    private static boolean touchInProgress;
    private static boolean touchDownImmersive;
    private static String touchDownAid;
    private static String touchDownObservedAid;
    private static Object touchDownEngine;
    private static int touchDownEngineState;
    private static long lastHandledTouchDownTime;
    private static long contentCheckNotBefore;
    private static long contentCheckUntil;
    private static long lastContentCheckAt;
    private static long lastFilteredSwipeAt;
    private static long lastSwipeAt;
    private static String filterCandidateAid;
    private static String filterCandidateReason;
    private static int filterCandidateCount;
    private static long filterCandidateAt;
    private static String lastAcceptedAid;
    private static int lastDanmakuCount = -1;
    private static long lastCommentOpenAt;
    private static long commentsOpenedAt;
    private static volatile long syntheticTapUntil;
    private static long filterBurstStart;
    private static int filterBurstCount;
    private static long filterSuspendedUntil;

    private ImmersiveUi() {
    }

    static synchronized void configurePreferences(SharedPreferences preferences) {
        if (immersivePreferences != null && immersivePreferences != preferences) {
            try {
                immersivePreferences.unregisterOnSharedPreferenceChangeListener(
                        PREFERENCE_LISTENER
                );
            } catch (RuntimeException ignored) {
                // A dead remote preference bridge will be replaced below.
            }
        }
        immersivePreferences = preferences;
        refreshPreferences(preferences);
        if (preferences != null) {
            preferences.registerOnSharedPreferenceChangeListener(PREFERENCE_LISTENER);
        }
    }

    static boolean isModuleEnabled() {
        return moduleEnabled;
    }

    /**
     * The landscape long-video page (LandscapeFeedActivity) has its own controls, a
     * double-tap pause toggle and no right-hand action bar. The portrait feed logic (hiding
     * every control, swallowing double taps, auto swiping) breaks it, so the module stays out.
     */
    static boolean isLandscapeFeed(Activity activity) {
        return activity != null
                && activity.getClass().getName().contains(".longervideo.landscape.");
    }

    static boolean isLandscapeFeedActive() {
        return isLandscapeFeed(active.get());
    }

    /*
     * 双击只在 Feed 占屏时拦截（条目 5）：图片查看缩放、直播、个人页等
     * 场景的双击一律放行宿主。Feed 占屏判据见
     * FeedContentTracker.isFeedPanelVisible（panel pager 可见盖中心），
     * 不构造快照，双击回调里调用也便宜。
     */
    private static boolean isFeedPageActive() {
        Activity activity = activeActivity();
        if (activity == null || isLandscapeFeed(activity)) {
            return false;
        }
        View decor = activeDecor(activity);
        return decor != null && FeedContentTracker.isFeedPanelVisible(decor);
    }

    static boolean shouldBlockDoubleTap() {
        return moduleEnabled && blockDoubleTap && isFeedPageActive();
    }

    static boolean shouldOpenCommentsOnDoubleTap() {
        return moduleEnabled && openCommentsOnDoubleTap && isFeedPageActive();
    }

    /**
     * Double tap opens the native comment panel. The panel itself is host UI, so the tap is
     * forwarded to the real comment button instead of synthesizing a second single tap; the
     * gesture is still consumed so the like/heart animation never runs.
     */
    static void onDoubleTapForComments() {
        if (!moduleEnabled || !openCommentsOnDoubleTap || !isFeedPageActive()) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (now - lastCommentOpenAt < 800L) {
            // Three hooked callbacks (interceptDoubleClick + onDoubleTap + onDoubleTapEvent)
            // report the same gesture; clicking three times toggled the panel back shut.
            return;
        }
        lastCommentOpenAt = now;
        attemptOpenComments(0);
    }

    private static void attemptOpenComments(int attempt) {
        MAIN.postDelayed(() -> {
            Activity activity = activeActivity();
            View decor = activeDecor(activity);
            if (decor == null) {
                return;
            }
            if (attempt > 0 && isCommentPanelVisible(decor)) {
                scheduleScan(0L);
                return;
            }
            List<View> candidates = new ArrayList<>();
            collectCommentCandidates(decor, decor, candidates);
            if (candidates.isEmpty()) {
                // The first video after a cold start has no right action bar yet; searching
                // again a moment later is what makes the very first double tap work.
                if (attempt < 2) {
                    attemptOpenComments(attempt + 1);
                } else {
                    Log.w(DouyinModule.TAG, "double tap: comment entry not found");
                }
                return;
            }
            clickCommentCandidate(decor, candidates, 0);
        }, attempt == 0 ? 0L : 350L);
    }

    /**
     * Click the container that owns the click listener. Digging into the smallest clickable
     * child landed on the comment counter (TextSwitcher), which only animates the number.
     */
    private static View clickableTarget(View node) {
        View current = node;
        for (int level = 0; level < 4 && current != null; level++) {
            if (current.isClickable() && current.hasOnClickListeners()) {
                return current;
            }
            current = current.getParent() instanceof View parent ? parent : null;
        }
        return node;
    }

    private static void clickCommentCandidate(
            View decor,
            List<View> candidates,
            int index
    ) {
        if (index >= candidates.size() || index >= 3) {
            Log.w(DouyinModule.TAG, "double tap: no candidate opened the comment panel");
            return;
        }
        View target = clickableTarget(candidates.get(index));
        Log.i(DouyinModule.TAG, "double tap opens comments: "
                + target.getClass().getName()
                + " id=" + target.getId()
                + " desc=" + target.getContentDescription()
                + " listeners=" + target.hasOnClickListeners()
                + " candidate=" + index);
        if (!tapView(decor, target)) {
            target.performClick();
        }
        commentsOpenedAt = SystemClock.uptimeMillis();
        scheduleScan(0L);
        MAIN.postDelayed(() -> {
            if (isCommentPanelVisible(decor)) {
                scheduleScan(0L);
                return;
            }
            Log.i(DouyinModule.TAG, "candidate " + index + " did not open comments, trying next");
            clickCommentCandidate(decor, candidates, index + 1);
        }, 500L);
    }


    private static void collectCommentCandidates(
            View node,
            View decor,
            List<View> out
    ) {
        if (node == null || !node.isAttachedToWindow() || !node.isShown()) {
            return;
        }
        CharSequence description = node.getContentDescription();
        String label = description == null ? "" : description.toString();
        boolean mentionsComment = label.contains("评论")
                || label.toLowerCase(java.util.Locale.ROOT).contains("comment");
        String className = node.getClass().getName().toLowerCase(java.util.Locale.ROOT);
        if (className.startsWith("com.ss.android.ugc.aweme.comment.")
                || className.contains("commenttopaction")
                || className.contains("commentlist")
                || className.contains("commentinput")) {
            // Inside the opened comment panel: never click panel internals.
            return;
        }
        boolean looksLikeCommentView = className.contains("comment");
        Rect visible = new Rect();
        boolean rightSide = node.getGlobalVisibleRect(visible)
                && visible.centerX() > decor.getWidth() * 0.6f
                && visible.width() > 0
                && visible.width() <= decor.getWidth() * 0.35f
                && visible.height() > 0
                && visible.height() <= decor.getHeight() * 0.25f;
        if ((mentionsComment || (looksLikeCommentView && rightSide))
                && node.isClickable()
                && rightSide) {
            out.add(node);
        }
        if (node instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) {
                collectCommentCandidates(group.getChildAt(index), decor, out);
            }
        }
    }

    private static void refreshPreferences(SharedPreferences preferences) {
        boolean enabled = com.zz.douyin.FilterPreferences.readModuleEnabled(preferences);
        boolean changed = moduleEnabled != enabled;
        moduleEnabled = enabled;
        blockDoubleTap = com.zz.douyin.FilterPreferences.readBlockDoubleTap(preferences);
        immersiveEnabled = com.zz.douyin.FilterPreferences.readImmersiveEnabled(preferences);
        showDanmaku = com.zz.douyin.FilterPreferences.readShowDanmaku(preferences);
        openCommentsOnDoubleTap =
                com.zz.douyin.FilterPreferences.readDoubleTapComments(preferences);
        autoNextOnComplete =
                com.zz.douyin.FilterPreferences.readAutoNextOnComplete(preferences);
        autoSkipOnError =
                com.zz.douyin.FilterPreferences.readAutoSkipOnError(preferences);
        MAIN.post(() -> {
            if (changed) {
                touchGestureToken++;
                touchInProgress = false;
                transitionBoostUntil = 0L;
                resetFilterCandidate();
                PlaybackState.clearModuleIntents();
                Log.i(DouyinModule.TAG, "module enabled=" + moduleEnabled);
            }
            if (!moduleEnabled) {
                VideoDownloader.dismissChooser();
                // 选图 Dialog 之前没人收：它持有 Activity，用户选图时按返回/切后台
                // 就留下一个 leaked window 和一份吊住的 Activity 引用
                ImagePickerDialog.dismissActive();
                Activity activity = activeActivity();
                restoreAll(activity, activeDecor(activity));
            } else {
                if (!immersiveEnabled) {
                    Activity activity = activeActivity();
                    restoreAll(activity, activeDecor(activity));
                }
                armContentFilter(1_000L);
            }
            scheduleScan(0L);
        });
    }

    static void onActivityResumed(Activity activity) {
        if (activity == null) {
            return;
        }
        MAIN.post(() -> {
            active = new WeakReference<>(activity);
            activityResumed = true;
            decorMissingScans = 0;
            View decor = activity.getWindow().getDecorView();
            activeRoot = new WeakReference<>(decor);
            attachHiddenViewGuard(decor);
            Log.i(DouyinModule.TAG, "activity resumed: " + activity.getClass().getName());
            armContentFilter(1_000L);
            scheduleScan(120L);
        });
    }

    static void onActivityPaused(Activity activity) {
        MAIN.post(() -> {
            Activity current = active.get();
            if (current == activity) {
                // 停扫描链：后台/被遮挡时没有任何 UI 需要沉浸处理，
                // resume 时 onActivityResumed 会重新排。已排的那一拍直接撤掉，
                // 免得它在 pause 后又把链续上。
                activityResumed = false;
                MAIN.removeCallbacks(SCAN_TASK);
                scanScheduled = false;
                scanDueAt = 0L;
                VideoDownloader.dismissChooser();
                restoreAll(current);
                active.clear();
                activeRoot.clear();
                touchInProgress = false;
            }
        });
    }

    static void onFeedPageSelected() {
        if (!moduleEnabled) return;
        PlaybackState.beginAutoSwitch();
        MAIN.post(() -> {
            boostTransitionWindow();
            armContentFilter(120L);
            scheduleScan(0L);
        });
    }

    static void beforeActivityTouch(Activity activity, MotionEvent event) {
        if (!moduleEnabled || isLandscapeFeed(activity)) return;
        if (swipeRunning
                || !touchInProgress
                || event.getActionMasked() != MotionEvent.ACTION_UP
                || !PlaybackState.isUserPaused()) {
            return;
        }
        View decor = activeDecor(activity);
        float density = decor == null
                ? 1f
                : decor.getResources().getDisplayMetrics().density;
        float dx = event.getRawX() - touchDownX;
        float dy = event.getRawY() - touchDownY;
        if (decor != null
                && Math.abs(dy) > 72f * density
                && Math.abs(dy) > Math.abs(dx)) {
            PlaybackState.beginAutoSwitch();
            boostTransitionWindow();
        }
    }

    static void onActivityTouch(Activity activity, MotionEvent event) {
        if (!moduleEnabled || isLandscapeFeed(activity)) return;
        int action = event.getActionMasked();
        if (swipeRunning) {
            if (touchInProgress
                    && (action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_CANCEL)) {
                touchInProgress = false;
            }
            return;
        }
        if (action == MotionEvent.ACTION_DOWN) {
            touchInProgress = true;
            touchDownImmersive = hasHiddenViews() && !PlaybackState.isUserPaused();
            touchGestureToken++;
            touchDownX = event.getRawX();
            touchDownY = event.getRawY();
            touchDownAt = event.getEventTime();
            View decor = activeDecor(activity);
            // DOWN 只读 aid（条目 37），不构造完整快照压触摸热路径。
            touchDownObservedAid = FeedContentTracker.currentAid(decor);
            touchDownAid = touchDownObservedAid == null
                    ? lastAcceptedAid
                    : touchDownObservedAid;
            touchDownEngine = PlaybackState.engine();
            touchDownEngineState = PlaybackState.engineState(touchDownEngine);
            // 触摸会改变宿主的控件状态（抬手后控件才真正显示/隐藏），事件到达即扫。
            scheduleScan(0L);
            return;
        }
        if (action == MotionEvent.ACTION_CANCEL) {
            touchInProgress = false;
            return;
        }
        if (action != MotionEvent.ACTION_UP) {
            return;
        }
        touchInProgress = false;
        long gestureId = event.getDownTime();
        if (gestureId == lastHandledTouchDownTime) {
            return;
        }
        lastHandledTouchDownTime = gestureId;

        // 抬手后宿主会显示控件，或手势已经改变了内容状态 —— 立刻扫一次，
        // 不再等固定轮询。下面各分支仍可自行 scheduleScan(0)。
        scheduleScan(0L);

        float dx = event.getRawX() - touchDownX;
        float dy = event.getRawY() - touchDownY;
        long elapsed = event.getEventTime() - touchDownAt;
        View decor = activeDecor(activity);
        float density = decor == null
                ? 1f
                : decor.getResources().getDisplayMetrics().density;
        if (decor != null
                && Math.abs(dy) > 72f * density
                && Math.abs(dy) > Math.abs(dx)) {
            boostTransitionWindow();
            armContentFilter(700L);
            confirmUserFeedSwitch(
                    touchGestureToken,
                    touchDownAid,
                    decor,
                    8
            );
            return;
        }
        if (decor == null
                || dx * dx + dy * dy > 1_600f
                || elapsed > 500L
                || (!touchDownImmersive && (event.getRawX() < decor.getWidth() * 0.18f
                || event.getRawX() > decor.getWidth() * 0.82f
                || event.getRawY() < decor.getHeight() * 0.12f
                || event.getRawY() > decor.getHeight() * 0.86f))) {
            return;
        }

        boolean resumeRequested = PlaybackState.isUserPaused();
        long gestureToken = touchGestureToken;
        long pauseIntentAt = touchDownAt;
        Object pauseIntentEngine = touchDownEngine;
        int pauseIntentInitialState = touchDownEngineState;
        String pauseIntentAid = touchDownObservedAid;
        touchDownEngine = null;
        if (resumeRequested) {
            confirmUserResume(
                    gestureToken,
                    pauseIntentEngine,
                    4
            );
        } else {
            confirmUserPause(
                    gestureToken,
                    pauseIntentAt,
                    pauseIntentEngine,
                    pauseIntentInitialState,
                    pauseIntentAid,
                    activity,
                    decor,
                    4
            );
        }
    }

    private static void confirmUserResume(
            long gestureToken,
            Object resumeIntentEngine,
            int attemptsLeft
    ) {
        MAIN.postDelayed(() -> {
            if (gestureToken != touchGestureToken
                    || !PlaybackState.isUserPaused()) {
                return;
            }
            if (PlaybackState.confirmUserPlaying(
                    resumeIntentEngine != null
                            ? resumeIntentEngine
                            : PlaybackState.engine())) {
                scheduleScan(0L);
                return;
            }
            if (attemptsLeft > 1) {
                confirmUserResume(
                        gestureToken,
                        resumeIntentEngine,
                        attemptsLeft - 1
                );
            } else {
                Log.d(DouyinModule.TAG,
                        "ignored center tap because playback stayed paused");
                scheduleScan(0L);
            }
        }, 120L);
    }

    private static void confirmUserPause(
            long gestureToken,
            long pauseIntentAt,
            Object pauseIntentEngine,
            int pauseIntentInitialState,
            String pauseIntentAid,
            Activity activity,
            View decor,
            int attemptsLeft
    ) {
        MAIN.postDelayed(() -> {
            if (gestureToken != touchGestureToken
                    || PlaybackState.isUserPaused()) {
                return;
            }
            FeedContentTracker.Snapshot currentModel =
                    FeedContentTracker.current(decor);
            String confirmedPauseAid = currentModel == null
                    ? pauseIntentAid
                    : currentModel.aid;
            /*
             * 按下瞬间 engine() 可能为 null（引擎还没被任何回调登记），
             * 原来把这个 null 一路传到 confirmUserPaused，它直接 return
             * false，重试几次都一样 —— 用户明明暂停了，界面却永久隐藏、
             * 控件点不到。确认时重新解析当前引擎：pause 回调大概率已经
             * 把引擎登记上了，matchingCallback 路径能对上。
             */
            Object confirmEngine = pauseIntentEngine != null
                    ? pauseIntentEngine
                    : PlaybackState.engine();
            boolean confirmedPause =
                    PlaybackState.confirmUserPaused(
                            confirmEngine,
                            pauseIntentAt,
                            pauseIntentInitialState,
                            confirmedPauseAid
                    );
            if (confirmedPause) {
                restoreAll(activity, decor);
                maybeShowPauseHint(activity);
                // 立刻重排下一次扫描：nextScanDelay 会把暂停宽限期（600ms）到点复查排上。
                scheduleScan(0L);
                return;
            }
            if (attemptsLeft > 1) {
                confirmUserPause(
                        gestureToken,
                        pauseIntentAt,
                        pauseIntentEngine,
                        pauseIntentInitialState,
                        pauseIntentAid,
                        activity,
                        decor,
                        attemptsLeft - 1
                );
            } else {
                Log.d(DouyinModule.TAG,
                        "ignored center tap because playback stayed active");
                /*
                 * 兜底：确认链全失败但播放确实停了（引擎始终解析不到等），
                 * 把界面恢复出来。宁可沉浸失效一次，也不能让控件永久
                 * 藏着点不到；下一次播放事件会重新进入沉浸。
                 */
                if (!PlaybackState.isPlaying()) {
                    restoreAll(activity, decor);
                }
                scheduleScan(0L);
            }
        }, 180L);
    }

    private static void confirmUserFeedSwitch(long token,
                                              String previousAid,
                                              View decor,
                                              int attemptsLeft) {
        MAIN.postDelayed(() -> {
            if (token != touchGestureToken || previousAid == null) {
                return;
            }
            FeedContentTracker.Snapshot model = FeedContentTracker.current(decor);
            if (model != null && !previousAid.equals(model.aid)) {
                if (PlaybackState.isUserPaused()) {
                    PlaybackState.userPlaying();
                } else {
                    PlaybackState.confirmVideoSwitch();
                }
                scheduleScan(0L);
                return;
            }
            if (attemptsLeft > 1) {
                confirmUserFeedSwitch(token, previousAid, decor, attemptsLeft - 1);
            }
        }, 160L);
    }

    static void onPlaybackChanged(boolean playing) {
        MAIN.post(() -> {
            if (!moduleEnabled) return;
            if (playing) {
                boostTransitionWindow();
            }
            Activity activity = activeActivity();
            View decor = activeDecor(activity);
            if (decor == null) {
                scheduleScan(250L);
                return;
            }
            if (playing) {
                scheduleScan(0L);
            } else {
                long token = PlaybackState.generation();
                MAIN.postDelayed(() -> {
                    if (moduleEnabled && token == PlaybackState.generation()
                            && !PlaybackState.shouldKeepUiHidden()) {
                        Activity currentActivity = activeActivity();
                        View currentDecor = activeDecor(currentActivity);
                        restoreAll(currentActivity, currentDecor);
                        maybeShowPauseHint(currentActivity);
                    }
                }, 720L);
            }
        });
    }

    /** 播放错误回调：原来靠 100ms 轮询才发现 errorAt，现在由事件叫醒，900ms 后确认。 */
    static void onPlaybackError() {
        MAIN.post(() -> {
            if (!moduleEnabled) return;
            scheduleScan(0L);
        });
    }

    static void onPlaybackCompleted(String reason) {
        onPlaybackCompleted(reason, false);
    }

    /**
     * 播完/出错自动翻页总门（条目 4）：两个独立开关，默认开保持既有
     * 行为；关掉后播完循环/停在片尾、出错停在错误帧并恢复界面，
     * 不再无处可关。重试时也会复查开关，中途关掉立即停。
     */
    static void onPlaybackCompleted(String reason, boolean playbackError) {
        MAIN.post(() -> advanceToNext(reason, playbackError, 0, lastAcceptedAid));
    }

    private static boolean autoAdvanceAllowed(boolean playbackError) {
        return moduleEnabled
                && (playbackError ? autoSkipOnError : autoNextOnComplete);
    }

    /**
     * 播完/出错后自动翻页，失败有限次重试。
     *
     * 原来 swipeToNext 返回 false（翻页冷却、swipeRunning、decor 未 attach）
     * 就没人再管：错误/片尾状态在 consume 时已经清掉，界面卡在结束帧/
     * 黑屏沉浸态。重试间隔递增（600ms、1200ms，跨过 1.5s 翻页冷却），
     * 仍失败就恢复界面可见，至少让用户能自己滑。
     * 重试前若内容 aid 已经变了（用户自己滑走了），放弃重试，避免多翻一页。
     * 不能用 isPlaying 判断：片尾绕回时同一视频还在播，那正是要重试的场景。
     */
    private static void advanceToNext(
            String reason,
            boolean playbackError,
            int attempt,
            String originAid
    ) {
        if (!autoAdvanceAllowed(playbackError)) {
            if (playbackError && attempt == 0) {
                // 出错又不自动跳：把界面恢复出来，用户能自己处理/滑动。
                Activity activity = activeActivity();
                restoreAll(activity, activeDecor(activity));
                scheduleScan(0L);
            }
            return;
        }
        Activity activity = activeActivity();
        if (isLandscapeFeed(activity)) return;
        View decor = activeDecor(activity);
        if (decor != null && !FeedContentTracker.isFeedPanelVisible(decor)) {
            // 不在 Feed 占屏页面不自动翻（条目 6 同口径）。
            Log.i(DouyinModule.TAG,
                    "auto advance skipped: feed panel not visible (" + reason + ")");
            return;
        }
        if (decor != null && swipeToNext(decor, reason)) {
            return;
        }
        if (attempt >= 2) {
            Log.w(DouyinModule.TAG,
                    "auto advance gave up after retries: " + reason);
            restoreAll(activity, decor);
            scheduleScan(0L);
            return;
        }
        MAIN.postDelayed(() -> {
            if (!moduleEnabled || PlaybackState.isUserPaused()) {
                return;
            }
            if (originAid != null && !originAid.equals(lastAcceptedAid)) {
                // 内容已经换了：用户或宿主已经翻过去了，不再补翻。
                return;
            }
            advanceToNext(reason, playbackError, attempt + 1, originAid);
        }, 600L * (attempt + 1));
    }

    private static void scheduleScan(long delayMs) {
        long delay = Math.max(0L, delayMs);
        long dueAt = SystemClock.uptimeMillis() + delay;
        if (scanScheduled && scanDueAt <= dueAt) {
            // 已经排了一个更早（或同一时刻）的扫描，这次不用抢。
            return;
        }
        MAIN.removeCallbacks(SCAN_TASK);
        scanScheduled = true;
        scanDueAt = dueAt;
        MAIN.postDelayed(SCAN_TASK, delay);
    }

    private static void scan() {
        scanScheduled = false;
        scanDueAt = 0L;
        try {
            scanOnce();
        } catch (Throwable error) {
            long now = SystemClock.uptimeMillis();
            if (now - lastScanFailureAt >= 2_000L) {
                lastScanFailureAt = now;
                Log.e(DouyinModule.TAG,
                        "immersive UI scan failed; watchdog will retry", error);
            }
        } finally {
            // 扫描链只在 Activity resumed 且模块开启时自续；pause / 关闭后
            // 停链，靠 onActivityResumed / 偏好变化事件重新叫醒。
            // scanOnce 内部显式 scheduleScan 的（如关闭时 restore 后那一拍）
            // 不受影响，只是不再无限续下去。
            if (!scanScheduled && activityResumed && moduleEnabled) {
                scheduleScan(nextScanDelay());
            }
        }
    }

    private static void scanOnce() {
        Activity activity = activeActivity();
        View decor = activeDecor(activity);
        if (!moduleEnabled) {
            // 关闭时恢复一次就停链（finally 不再续排）；重新开启由偏好
            // 变化事件 scheduleScan 叫醒。原来这里 500ms 永久自续。
            restoreAll(activity, decor);
            return;
        }
        if (decor == null) {
            // 转场瞬间 decor 可能短暂拿不到，先短间隔重试；连续多次仍没有
            // 说明页面已经不在了，退到看门狗间隔，不再 250ms 空转。
            decorMissingScans++;
            scheduleScan(decorMissingScans <= 8 ? 250L : IDLE_SCAN_INTERVAL_MS);
            return;
        }
        decorMissingScans = 0;
        if (activity != null && (activity.isFinishing() || activity.isDestroyed())) {
            return;
        }
        if (isLandscapeFeed(activity)) {
            // Leave the landscape long-video page completely native.
            // 离开横屏页走 Activity resume 事件，这里只需看门狗兜底，
            // 不必 300ms 轮询。
            restoreAll(activity, decor);
            scheduleScan(IDLE_SCAN_INTERVAL_MS);
            return;
        }

        if (PlaybackState.consumePlaybackError()) {
            // 先消费再按开关决定：关掉自动跳时不能把错误状态留着，
            // 否则重新打开开关会把旧错误当新事件补翻一页。
            onPlaybackCompleted("playback error", true);
            scheduleNextScan();
            return;
        }

        if (PlaybackState.consumeLoopBoundary()) {
            onPlaybackCompleted("completed loop boundary", false);
            scheduleNextScan();
            return;
        }

        if (checkCurrentFeedContent(decor)) {
            scheduleNextScan();
            return;
        }

        /*
         * 沉浸只限 Feed 占屏页面（条目 6）：搜索/详情/个人页等有居中
         * 视频但 Feed panel 不占屏的页面一律不隐藏宿主 UI。
         */
        boolean keepUiHidden = immersiveEnabled
                && PlaybackState.shouldKeepUiHidden()
                && FeedContentTracker.isFeedPanelVisible(decor);
        ScanViews scanViews = keepUiHidden ? findScanViews(decor) : null;

        if (!keepUiHidden) {
            restoreAll(activity, decor);
            scheduleScan(nextScanDelay());
            return;
        }

        /*
         * 评论区打开期间永不隐藏。
         *
         * 原来 commentsOpenedAt 超过 30s 就清零并继续走隐藏：读评论超过
         * 30 秒，面板被 alpha=0 且触摸被挡，凭空消失，看门狗也不恢复
         * （commentsOpenedAt 已清零，后续扫描不再进这个分支）。
         * 现在以「面板实际可见」为准，不设时长上限；commentsOpenedAt
         * 只保留两个用途：双击打开的 1.2s 动画宽限（面板还没长到判定
         * 高度时先别隐藏），以及 nextScanDelay 的 500ms 关闭复查排期。
         * 用户暂停时用原生按钮打开的评论区（commentsOpenedAt 为 0）
         * 同样认领，避免恢复播放后把面板藏掉。
         */
        boolean commentPanelVisible = scanViews.commentPanelVisible;
        boolean commentOpening = commentsOpenedAt > 0L
                && SystemClock.uptimeMillis() - commentsOpenedAt < 1_200L;
        if (commentPanelVisible || commentOpening) {
            if (commentsOpenedAt == 0L) {
                commentsOpenedAt = SystemClock.uptimeMillis();
            }
            // The sheet is host UI: hiding it left a black half screen, so keep the real
            // UI until it is closed.
            restoreAll(activity, decor);
            scheduleNextScan();
            return;
        }
        if (commentsOpenedAt > 0L) {
            commentsOpenedAt = 0L;
            Log.i(DouyinModule.TAG, "comment panel closed, immersive resumes");
        }
        List<View> videos = findVisibleVideoViews(
                decor,
                scanViews.visibleVideos
        );
        // videos 为空（过渡期）不判浮层：主容器此时不包含已确认的
        // 视频层，结构判据会把主容器误认成浮层。过渡期走原有 hold 逻辑。
        if (!videos.isEmpty()
                && isHostOverlayVisible(decor, videos, scanViews.overlayCandidates)) {
            // 宿主浮层（分享/倍速/画质/作者卡等）打开期间暂停隐藏，
            // 浮层关掉后扫描自动恢复沉浸（条目 6）。浮层关闭无事件
            // 可挂，500ms 低频复查（同评论面板口径），不占过渡期高频扫描。
            restoreAll(activity, decor);
            scheduleScan(COMMENT_POLL_INTERVAL_MS);
            return;
        }
        if (!videos.isEmpty()) {
            videoMissingLogged = false;
            expandVideoViewport(decor, videos);
            List<View> preservedViews = new ArrayList<>(videos);
            if (showDanmaku) {
                int before = preservedViews.size();
                collectVisibleDanmakuViews(decor, videos, preservedViews);
                int found = preservedViews.size() - before;
                if (found != lastDanmakuCount) {
                    lastDanmakuCount = found;
                    Log.i(DouyinModule.TAG, "preserved danmaku layers=" + found
                            + (found > 0
                            ? " " + preservedViews.get(preservedViews.size() - 1)
                            .getClass().getSimpleName()
                            : ""));
                }
            }
            restorePreservedPaths(preservedViews);
            hideOutsidePreservedPaths(decor, preservedViews);
            updateGesturePaths(decor, videos, scanViews.gestureCandidates);
            hideSystemBars(activity, decor);
        } else {
            long now = SystemClock.uptimeMillis();
            if (ImmersiveTransitionPolicy.shouldHoldHiddenUi(
                    hasHiddenViews(),
                    now,
                    transitionBoostUntil
            )) {
                reassertHiddenViews();
                // The Surface may be momentarily invalid during a fullscreen transition.
                // Rebuild gesture paths from the LongPressLayout even when no video surface
                // is confirmed, so single-tap / double-tap / swipe remain functional as
                // soon as the surface re-attaches. Without this, GESTURE_PATHS keeps stale
                // references and shouldBlockHiddenTouch blocks every touch event.
                List<View> gestureCandidates = new ArrayList<>();
                collectFallbackGestureViews(decor, gestureCandidates);
                if (!gestureCandidates.isEmpty()) {
                    updateGesturePaths(decor, gestureCandidates);
                }
                hideSystemBars(activity, decor);
            } else {
                restoreAll(activity, decor);
            }
            if (!videoMissingLogged) {
                videoMissingLogged = true;
                Log.w(DouyinModule.TAG,
                        "no centered visible video SurfaceView/TextureView found");
            }
        }
        scheduleNextScan();
    }

    private static void scheduleNextScan() {
        scheduleScan(nextScanDelay());
    }

    /**
     * 事件驱动调度：把下一次扫描排到「下一次可能有变化」的时刻。
     *
     * 只有真正依赖时间判断的几处才排短定时（过渡窗口 16ms、内容过滤 armed 窗口、
     * 评论区面板打开、播放中片尾采样、播放错误确认、用户暂停宽限），其余时间退到
     * {@link #IDLE_SCAN_INTERVAL_MS} 看门狗 —— 平时由触摸 / 翻页 / 播放状态变化 /
     * 生命周期等事件直接 {@code scheduleScan(0)} 叫醒。
     */
    private static long nextScanDelay() {
        long now = SystemClock.uptimeMillis();
        long delay = IDLE_SCAN_INTERVAL_MS;

        if (now < transitionBoostUntil) {
            /*
             * 过渡窗口原来 16ms 一扫（62Hz），每扫都是多趟全树遍历，
             * 翻页/起播后 3 秒主线程被扫描占满，反而拖慢宿主动画。
             * 已隐藏视图的 alpha 由 OnPreDraw guard 每帧兜底重申，
             * 扫描频率只影响「新出现的宿主控件多久被隐藏」——100ms
             * 的延迟肉眼无感，扫描量降到原来的 1/6。
             */
            delay = Math.min(delay, 100L);
        }
        if (commentsOpenedAt > 0L) {
            // 评论区面板是宿主 UI，关闭没有回调可挂，打开期间只能低频复查。
            delay = Math.min(delay, COMMENT_POLL_INTERVAL_MS);
        }
        long contentDelay = contentPollDelay(now);
        if (contentDelay >= 0L) {
            delay = Math.min(delay, contentDelay);
        }
        long loopDelay = PlaybackState.nextLoopBoundaryProbeDelay();
        if (loopDelay >= 0L) {
            delay = Math.min(delay, loopDelay);
        }
        long errorDelay = PlaybackState.nextPlaybackErrorCheckDelay(now);
        if (errorDelay >= 0L) {
            delay = Math.min(delay, errorDelay);
        }
        long pauseGraceDelay = PlaybackState.nextUserPauseRecheckDelay(now);
        if (pauseGraceDelay >= 0L) {
            delay = Math.min(delay, pauseGraceDelay);
        }
        return delay;
    }

    /** 内容过滤还需要多久复查一次；-1 = 不在窗口内，交给看门狗与事件。 */
    private static long contentPollDelay(long now) {
        boolean candidatePending =
                filterCandidateCount > 0 && now - filterCandidateAt <= 900L;
        if (candidatePending) {
            // confirmFilterCandidate 要求在 750ms 内凑够 3 次确认。
            return CONTENT_CHECK_ACTIVE_INTERVAL_MS;
        }
        if (now < contentCheckNotBefore) {
            return contentCheckNotBefore - now;
        }
        if (now <= contentCheckUntil) {
            return CONTENT_CHECK_ACTIVE_INTERVAL_MS;
        }
        return -1L;
    }

    private static void boostTransitionWindow() {
        transitionBoostUntil = Math.max(
                transitionBoostUntil,
                SystemClock.uptimeMillis() + UI_TRANSITION_HOLD_MS
        );
    }

    private static Activity activeActivity() {
        Activity current = active.get();
        if (current != null && !current.isFinishing() && !current.isDestroyed()) {
            return current;
        }
        Activity resolved = resolveTopActivity();
        if (resolved != null) {
            active = new WeakReference<>(resolved);
            Log.i(DouyinModule.TAG, "resolved activity: " + resolved.getClass().getName());
        }
        return resolved;
    }

    /**
     * 评论区媒体下载（CommentHook）复用的当前 Activity 入口。
     * activeActivity 是私有的 —— 给同包的 CommentHook 开一个包内只读入口，
     * 免得它为了拿 Activity 再去 hook 一遍 Activity 生命周期（重复 hook 无谓）。
     */
    static Activity currentActivity() {
        return activeActivity();
    }

    private static View activeDecor(Activity activity) {
        if (activity != null) {
            View decor = activity.getWindow().getDecorView();
            activeRoot = new WeakReference<>(decor);
            return decor;
        }
        View current = activeRoot.get();
        if (current != null && current.isAttachedToWindow()) {
            return current;
        }
        View resolved = resolveLargestWindowRoot();
        if (resolved != null) {
            activeRoot = new WeakReference<>(resolved);
            Log.i(DouyinModule.TAG, "resolved window root: "
                    + resolved.getClass().getName() + " "
                    + resolved.getWidth() + "x" + resolved.getHeight());
        }
        return resolved;
    }

    /**
     * 首次使用引导：第一次确认用户暂停时，提示下载入口在哪。
     *
     * <p>只弹一次且跨进程持久化（标记文件 + 远程偏好键双读），没有开关。
     * 文案同时给出两个入口，长按与分享面板都叫「无水印下载」
     * （此前只提长按，分享入口用户无从知道；入口名与面板实际
     * 标题保持一致，不写简化的「下载」）。
     */
    private static void maybeShowPauseHint(Activity activity) {
        if (pauseHintShown || activity == null) {
            return;
        }
        pauseHintShown = true;
        if (isPauseHintPersisted(activity)) {
            return;
        }
        persistPauseHintShown(activity);
        postHintToast(activity,
                "抖音下载器：长按作品点「无水印下载」，或分享面板点「无水印下载」");
    }

    /** 已展示过？远程偏好键（App 侧可写）或宿主私有目录标记文件任一命中即算。 */
    private static boolean isPauseHintPersisted(Activity activity) {
        try {
            SharedPreferences prefs = immersivePreferences;
            if (prefs != null && prefs.getBoolean(KEY_PAUSE_HINT_SHOWN, false)) {
                return true;
            }
        } catch (Throwable ignored) {
            // 远程偏好桥死了就只看标记文件
        }
        try {
            return new java.io.File(
                    activity.getApplicationContext().getFilesDir(),
                    PAUSE_HINT_MARKER).isFile();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 落标记文件。失败只意味着下个进程可能再弹一次，绝不抛给宿主。 */
    private static void persistPauseHintShown(Activity activity) {
        try {
            java.io.File marker = new java.io.File(
                    activity.getApplicationContext().getFilesDir(),
                    PAUSE_HINT_MARKER);
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(marker)) {
                out.write('1');
            }
        } catch (Throwable error) {
            Log.w(DouyinModule.TAG, "pause hint marker persist failed", error);
        }
    }

    /**
     * 统一的引导 Toast：post 到已有 MAIN handler，用 applicationContext 避免
     * 吊住一个可能正在 finish 的 Activity；双层 try/catch，异常绝不外抛。
     */
    private static void postHintToast(Activity activity, String message) {
        try {
            android.content.Context appContext = activity.getApplicationContext();
            MAIN.post(() -> {
                try {
                    // SHORT（审查条目 7）：引导提示不需要占屏 3.5 秒
                    Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show();
                } catch (Throwable error) {
                    Log.w(DouyinModule.TAG, "hint toast failed", error);
                }
            });
        } catch (Throwable error) {
            Log.w(DouyinModule.TAG, "hint toast post failed", error);
        }
    }

    private static View resolveLargestWindowRoot() {
        try {
            Class<?> globalClass = Class.forName("android.view.WindowManagerGlobal");
            Method getInstance = globalClass.getDeclaredMethod("getInstance");
            getInstance.setAccessible(true);
            Object global = getInstance.invoke(null);
            Field viewsField = globalClass.getDeclaredField("mViews");
            viewsField.setAccessible(true);
            Object value = viewsField.get(global);
            if (!(value instanceof List<?> roots)) {
                return null;
            }

            View best = null;
            long bestArea = 0L;
            for (Object item : roots) {
                if (!(item instanceof View root) || !root.isAttachedToWindow()) {
                    continue;
                }
                long area = (long) root.getWidth() * root.getHeight();
                if (area > bestArea) {
                    best = root;
                    bestArea = area;
                }
            }
            return best;
        } catch (ReflectiveOperationException | RuntimeException error) {
            if (!activityResolveErrorLogged) {
                activityResolveErrorLogged = true;
                Log.e(DouyinModule.TAG, "failed to resolve current window root", error);
            }
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Activity resolveTopActivity() {
        try {
            Class<?> activityThreadClass = Class.forName("android.app.ActivityThread");
            Method currentThreadMethod =
                    activityThreadClass.getDeclaredMethod("currentActivityThread");
            currentThreadMethod.setAccessible(true);
            Object activityThread = currentThreadMethod.invoke(null);
            if (activityThread == null) {
                return null;
            }

            Field activitiesField = activityThreadClass.getDeclaredField("mActivities");
            activitiesField.setAccessible(true);
            Object records = activitiesField.get(activityThread);
            if (!(records instanceof Map<?, ?> activities)) {
                return null;
            }

            Activity fallback = null;
            for (Object record : activities.values()) {
                if (record == null) {
                    continue;
                }
                Field activityField = record.getClass().getDeclaredField("activity");
                activityField.setAccessible(true);
                Object value = activityField.get(record);
                if (!(value instanceof Activity candidate)
                        || candidate.isFinishing()
                        || candidate.isDestroyed()) {
                    continue;
                }
                fallback = candidate;
                try {
                    Field pausedField = record.getClass().getDeclaredField("paused");
                    pausedField.setAccessible(true);
                    if (!pausedField.getBoolean(record)) {
                        return candidate;
                    }
                } catch (NoSuchFieldException ignored) {
                    return candidate;
                }
            }
            return fallback;
        } catch (ReflectiveOperationException | RuntimeException error) {
            if (!activityResolveErrorLogged) {
                activityResolveErrorLogged = true;
                Log.e(DouyinModule.TAG, "failed to resolve current Activity", error);
            }
            return null;
        }
    }

    /*
     * 一趟全树遍历同时收集：视频/图文渲染层、评论面板是否可见、
     * 手势候选、宿主浮层候选（条目 37）。原来评论面板、渲染层、
     * 手势路径各扫一遍全树，过渡期 100ms 一拍就是多趟叠加。
     * 弹幕层只在 showDanmaku 打开时单独扫（默认关，不进热路径）。
     */
    private static ScanViews findScanViews(View root) {
        List<View> surfaces = new ArrayList<>();
        List<View> photos = new ArrayList<>();
        List<View> gestureCandidates = new ArrayList<>();
        List<View> overlayCandidates = new ArrayList<>();
        boolean[] commentVisible = {false};
        collectScanViews(
                root, root, surfaces, photos,
                gestureCandidates, overlayCandidates, commentVisible
        );
        List<View> visible = centeredVisibleVideoViews(root, surfaces);
        visible.removeIf(ImmersiveUi::isRenderSurfaceUnavailable);
        List<View> preserved = new ArrayList<>(visible);
        // 图文/图集 posts draw the photo in a large image or Skity view while the "video"
        // surface stays black. Merging those layers unconditionally (instead of waiting for
        // the content model) removes the black frame when a video turns into a 图文 post.
        for (View photo : centeredVisibleVideoViews(root, photos)) {
            if (!preserved.contains(photo)) {
                preserved.add(photo);
            }
        }
        return new ScanViews(
                preserved,
                commentVisible[0],
                gestureCandidates,
                overlayCandidates
        );
    }

    private static void collectScanViews(
            View node,
            View root,
            List<View> surfaces,
            List<View> photos,
            List<View> gestureCandidates,
            List<View> overlayCandidates,
            boolean[] commentVisible
    ) {
        String className = node.getClass().getName();
        String lowerName = className.toLowerCase(java.util.Locale.ROOT);
        if (node instanceof SurfaceView || node instanceof TextureView) {
            surfaces.add(node);
        } else if (node instanceof ImageView) {
            if (lowerName.endsWith("imageview")
                    || lowerName.contains("drawee")
                    || lowerName.contains("photoview")
                    || lowerName.contains("slides")) {
                photos.add(node);
            }
        } else if (lowerName.contains("functorview")
                || lowerName.contains("horizon")
                || lowerName.contains("slidesview")
                || lowerName.contains("slideview")
                || lowerName.contains("slidepager")) {
            photos.add(node);
        }

        if (!commentVisible[0]
                && (lowerName.contains(".comment.")
                || lowerName.contains("commentlist")
                || lowerName.contains("commentpanel")
                || lowerName.contains("commentinput"))
                && node.isShown()) {
            Rect rect = new Rect();
            int minHeight = Math.max(1, root.getHeight() / 4);
            if (node.getGlobalVisibleRect(rect) && rect.height() >= minHeight) {
                commentVisible[0] = true;
            }
        }

        if (node.isAttachedToWindow()
                && node.getVisibility() == View.VISIBLE) {
            if (ImmersiveTouchPolicy.isGestureView(className)
                    && node.getWidth() >= root.getWidth() * 0.8f
                    && node.getHeight() >= root.getHeight() * 0.5f) {
                gestureCandidates.add(node);
            }
            // 宿主浮层候选先按几何粗筛，精确判定在 isHostOverlayVisible
            //（需要先知道视频层在哪、pager 在哪）。
            if (node != root
                    && node instanceof ViewGroup
                    && node.getWidth() >= root.getWidth() * 0.7f
                    && node.getHeight() >= root.getHeight() * 0.15f) {
                overlayCandidates.add(node);
            }
        }

        if (node instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                collectScanViews(
                        group.getChildAt(i), root, surfaces, photos,
                        gestureCandidates, overlayCandidates, commentVisible
                );
            }
        }
    }

    /*
     * 宿主浮层判定（条目 6）：分享/倍速/画质/作者卡等面板打开时暂停
     * 沉浸隐藏。两条判据任一命中：
     *   a) 类名带浮层特征（sheet/dialog/popup/share/speed/quality 等）
     *      且实际可见面积够大；
     *   b) 结构判据：不在 Feed pager 内、不包含/不属于视频层、宽高
     *      占屏足够（>=80% 宽、>=35% 高）且内部有实际可见的可点控件。
     * 预加载的相邻 Feed 页在 pager 内，(b) 天然排除；右侧操作栏宽度
     * 不够、底部标题区高度不够，都不会误触发。被我们 alpha=0 的浮层
     * isShown 仍为真、可见矩形仍在，所以隐藏后也能检出并恢复。
     */
    private static boolean isHostOverlayVisible(
            View decor,
            List<View> videos,
            List<View> candidates
    ) {
        View pager = FeedContentTracker.currentPager(decor);
        Rect rect = new Rect();
        for (View candidate : candidates) {
            if (!candidate.isShown()
                    || !candidate.getGlobalVisibleRect(rect)
                    || rect.width() < decor.getWidth() * 0.7f
                    || rect.height() < decor.getHeight() * 0.15f
                    || containsAny(candidate, videos)
                    || isDescendantOfAnyVideo(candidate, videos)
                    || DanmakuViewClassifier.isContainer(candidate.getClass().getName())
                    || ImmersiveTouchPolicy.isGestureView(candidate.getClass().getName())) {
                continue;
            }
            String lowerName = candidate.getClass().getName()
                    .toLowerCase(java.util.Locale.ROOT);
            // 命名判据额外要求高度不满屏且内部有可见可点控件：常驻的
            // 全屏 BottomSheet 宿主容器类名也带 sheet，不能误判为浮层打开。
            boolean namedOverlay = rect.height() < decor.getHeight() * 0.92f
                    && hasShownClickableDescendant(candidate, 0)
                    && (lowerName.contains("bottomsheet")
                    || lowerName.contains("sheet")
                    || lowerName.contains("dialog")
                    || lowerName.contains("popup")
                    || lowerName.contains("sharepanel")
                    || lowerName.contains("speed")
                    || lowerName.contains("quality")
                    || lowerName.contains("definition")
                    || lowerName.contains("authorcard")
                    || lowerName.contains("floatpanel")
                    || lowerName.contains("bottompanel"));
            boolean structuralOverlay = rect.width() >= decor.getWidth() * 0.8f
                    && rect.height() >= decor.getHeight() * 0.35f
                    && (pager == null || !isDescendantOf(candidate, pager))
                    && hasShownClickableDescendant(candidate, 0);
            if (namedOverlay || structuralOverlay) {
                String overlayClass = candidate.getClass().getName();
                if (!overlayClass.equals(lastOverlayClass)) {
                    lastOverlayClass = overlayClass;
                    Log.i(DouyinModule.TAG,
                            "host overlay visible, immersive paused: " + overlayClass);
                }
                return true;
            }
        }
        lastOverlayClass = null;
        return false;
    }

    private static boolean isDescendantOf(View node, View ancestor) {
        View current = node;
        while (current != null) {
            if (current == ancestor) {
                return true;
            }
            current = current.getParent() instanceof View parent ? parent : null;
        }
        return false;
    }

    private static boolean isDescendantOfAnyVideo(View node, List<View> videos) {
        for (View video : videos) {
            if (isDescendantOf(node, video)) {
                return true;
            }
        }
        return false;
    }

    /** 浮层内部要有实际可见的可点控件，空的浮层宿主容器不算浮层打开。 */
    private static boolean hasShownClickableDescendant(View node, int depth) {
        if (depth > 6) {
            return false;
        }
        if (node.isShown() && node.isClickable() && node.hasOnClickListeners()
                && node.getWidth() > 0 && node.getHeight() > 0) {
            return true;
        }
        if (node instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                if (hasShownClickableDescendant(group.getChildAt(i), depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** True while a comment sheet covers the lower part of the feed. */
    private static boolean isCommentPanelVisible(View decor) {
        int minHeight = Math.max(1, decor.getHeight() / 4);
        return containsVisibleCommentPanel(decor, decor, minHeight);
    }

    private static boolean containsVisibleCommentPanel(
            View node,
            View decor,
            int minHeight
    ) {
        String name = node.getClass().getName().toLowerCase(java.util.Locale.ROOT);
        boolean commentType = name.contains(".comment.")
                || name.contains("commentlist")
                || name.contains("commentpanel")
                || name.contains("commentinput");
        if (commentType && node.isShown()) {
            Rect rect = new Rect();
            if (node.getGlobalVisibleRect(rect) && rect.height() >= minHeight) {
                return true;
            }
        }
        if (node instanceof ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) {
                if (containsVisibleCommentPanel(group.getChildAt(index), decor, minHeight)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isRenderSurfaceUnavailable(View view) {
        return (view instanceof SurfaceView || view instanceof TextureView)
                && !hasValidRenderSurface(view);
    }


    private static List<View> findVisibleVideoViews(
            View root,
            List<View> visibleRealVideos
    ) {
        if (!visibleRealVideos.isEmpty()) {
            return visibleRealVideos;
        }
        List<View> candidates = new ArrayList<>();
        collectFallbackVideoViews(root, candidates);
        List<View> visible = centeredVisibleVideoViews(root, candidates);
        // A preserved renderer without a valid Surface would show a black picture with all
        // host UI hidden; restoring the UI is always better than a black screen.
        visible.removeIf(ImmersiveUi::isRenderSurfaceUnavailable);
        return visible;
    }

    private static boolean hasValidRenderSurface(View view) {
        try {
            if (view instanceof SurfaceView surfaceView) {
                return surfaceView.getHolder().getSurface() != null
                        && surfaceView.getHolder().getSurface().isValid();
            }
            return view instanceof TextureView textureView
                    && textureView.isAvailable();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static boolean isStrictlyVisibleToRoot(View candidate, View root) {
        View current = candidate;
        while (current != null) {
            if (current.getVisibility() != View.VISIBLE
                    || current.getAlpha() <= 0.05f) {
                return false;
            }
            if (current == root) {
                return true;
            }
            if (!(current.getParent() instanceof View parent)) {
                return false;
            }
            current = parent;
        }
        return false;
    }

    private static List<View> centeredVisibleVideoViews(
            View root,
            List<View> candidates
    ) {
        Rect rootVisible = new Rect();
        if (!root.getGlobalVisibleRect(rootVisible)) {
            return Collections.emptyList();
        }
        int centerX = rootVisible.centerX();
        int centerY = rootVisible.centerY();
        long screenArea =
                (long) Math.max(1, rootVisible.width())
                        * Math.max(1, rootVisible.height());
        List<View> videoPaths = new ArrayList<>();
        Rect visible = new Rect();
        for (View candidate : candidates) {
            boolean alphaVisible =
                    candidate.getAlpha() > 0.05f || HIDDEN.containsKey(candidate);
            if (!candidate.isAttachedToWindow()
                    || candidate.getVisibility() != View.VISIBLE
                    || !candidate.isShown()
                    || !alphaVisible
                    || !candidate.getGlobalVisibleRect(visible)
                    || !visible.contains(centerX, centerY)) {
                continue;
            }
            long area = (long) visible.width() * visible.height();
            if (area >= screenArea / 5L
                    && !videoPaths.contains(candidate)) {
                videoPaths.add(candidate);
            }
        }
        return videoPaths.isEmpty()
                ? Collections.emptyList()
                : videoPaths;
    }

    private static void collectRealVideoViews(View view, List<View> out) {
        if (view instanceof SurfaceView || view instanceof TextureView) {
            out.add(view);
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                collectRealVideoViews(group.getChildAt(i), out);
            }
        }
    }

    private static void expandVideoViewport(View decor, List<View> videos) {
        for (View video : videos) {
            if (expandVideoViewportFrom(decor, video)) {
                return;
            }
        }
    }

    private static boolean expandVideoViewportFrom(View decor, View video) {
        View viewport = video;
        while (viewport.getParent() instanceof View parent && parent != decor) {
            boolean targetViewport = "com.ss.android.ugc.aweme.common.widget.RTViewPager"
                    .equals(viewport.getClass().getName());
            int missingHeight = parent.getHeight() - viewport.getHeight();
            boolean parentFillsWindow =
                    parent.getWidth() >= decor.getWidth() * 0.9f
                            && parent.getHeight() >= decor.getHeight() * 0.95f;
            boolean viewportLeavesBottomSlot =
                    viewport.getWidth() >= decor.getWidth() * 0.9f
                            && missingHeight > 32
                            && missingHeight < decor.getHeight() / 3;
            if (targetViewport && parentFillsWindow && viewportLeavesBottomSlot) {
                applyExpandedViewport(viewport);
                return true;
            }
            viewport = parent;
        }
        return false;
    }

    private static void applyExpandedViewport(View viewport) {
        if (EXPANDED_VIEWPORTS.containsKey(viewport)) {
            return;
        }
        ViewGroup.LayoutParams original = viewport.getLayoutParams();
        if (original == null) {
            return;
        }

        if (!(original instanceof RelativeLayout.LayoutParams relative)) {
            Log.w(DouyinModule.TAG,
                    "RTViewPager layout not RelativeLayout.LayoutParams: "
                            + original.getClass().getName());
            return;
        }
        RelativeLayout.LayoutParams expanded = new RelativeLayout.LayoutParams(relative);
        expanded.height = ViewGroup.LayoutParams.MATCH_PARENT;
        expanded.topMargin = 0;
        expanded.bottomMargin = 0;
        expanded.removeRule(RelativeLayout.ABOVE);
        expanded.addRule(RelativeLayout.ALIGN_PARENT_TOP);
        expanded.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM);
        EXPANDED_VIEWPORTS.put(viewport, original);
        viewport.setLayoutParams(expanded);
        viewport.requestLayout();
        Log.d(DouyinModule.TAG,
                "expanded video viewport: " + viewport.getClass().getName());
    }

    private static void collectFallbackVideoViews(View view, List<View> out) {
        if (!(view instanceof SurfaceView)
                && !(view instanceof TextureView)
                && looksLikeVideoSurface(view)) {
            out.add(view);
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                collectFallbackVideoViews(group.getChildAt(i), out);
            }
        }
    }

    private static boolean looksLikeVideoSurface(View view) {
        String name = view.getClass().getName().toLowerCase();
        return name.contains("videosurface")
                || name.contains("playerview")
                || name.endsWith("surfaceview")
                || name.endsWith("textureview");
    }

    private static void collectVisibleDanmakuViews(
            View node,
            List<View> videos,
            List<View> out
    ) {
        String className = node.getClass().getName();
        if (DanmakuViewClassifier.isContainer(className)
                && node.isAttachedToWindow()
                && node.getVisibility() == View.VISIBLE) {
            // 40.8 swaps renderer children (compose/functor/canvas) inside this layer while
            // playing, so the whole subtree has to stay preserved; whitelisting single
            // renderers hid every comment drawn by the others.
            if (!out.contains(node)) {
                out.add(node);
            }
            return;
        }
        if (DanmakuViewClassifier.isRenderView(className)
                && node.isAttachedToWindow()
                && node.getVisibility() == View.VISIBLE
                && overlapsAnyVideo(node, videos)
                && !out.contains(node)) {
            out.add(node);
        }
        if (node instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                collectVisibleDanmakuViews(group.getChildAt(i), videos, out);
            }
        }
    }

    private static boolean overlapsAnyVideo(View candidate, List<View> videos) {
        Rect candidateRect = new Rect();
        if (!candidate.getGlobalVisibleRect(candidateRect) || candidateRect.isEmpty()) {
            return false;
        }
        Rect videoRect = new Rect();
        for (View video : videos) {
            if (video.getGlobalVisibleRect(videoRect)
                    && Rect.intersects(candidateRect, videoRect)) {
                return true;
            }
        }
        return false;
    }

    private static void hideOutsidePreservedPaths(View node, List<View> preservedViews) {
        if (preservedViews.contains(node)) {
            return;
        }
        if (!(node instanceof ViewGroup group)
                || !containsAny(group, preservedViews)) {
            hide(node);
            return;
        }
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (preservedViews.contains(child)
                    || containsAny(child, preservedViews)) {
                hideOutsidePreservedPaths(child, preservedViews);
            } else {
                hide(child);
            }
        }
    }

    /**
     * node 是否是任一 target 本身或其祖先。
     *
     * 原来对每个 target 做一次全子树递归查找，hideOutsidePreservedPaths
     * 逐层调用后整体近 O(n²)。反过来沿 target 的父链向上走：
     * 深度有限（几十层），复杂度 O(targets × depth)。
     */
    private static boolean containsAny(View node, List<View> targets) {
        for (View target : targets) {
            View current = target;
            while (current != null) {
                if (current == node) {
                    return true;
                }
                current = current.getParent() instanceof View parent
                        ? parent : null;
            }
        }
        return false;
    }

    private static void restorePreservedPaths(List<View> preservedViews) {
        synchronized (HIDDEN) {
            for (Map.Entry<View, SavedView> entry :
                    new ArrayList<>(HIDDEN.entrySet())) {
                View view = entry.getKey();
                SavedView saved = entry.getValue();
                if (view == null || saved == null
                        || (!preservedViews.contains(view)
                        && !containsAny(view, preservedViews))) {
                    continue;
                }
                restoreSavedView(view, saved);
                HIDDEN.remove(view);
            }
            hiddenViewsActive = !HIDDEN.isEmpty();
        }
    }

    private static void hide(View view) {
        if (!HIDDEN.containsKey(view)) {
            HIDDEN.put(view, new SavedView(
                    view.getAlpha(),
                    view.getImportantForAccessibility()
            ));
        }
        view.setAlpha(0f);
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        hiddenViewsActive = true;
    }

    /**
     * 恢复一个被隐藏的视图：只写回我们改过的 alpha/无障碍标记，且仅当
     * 当前值仍是我们设的值（alpha=0 / NO_HIDE_DESCENDANTS）时才写 ——
     * 宿主在隐藏期间自己改过的值保留宿主的。visibility 从不写回。
     */
    private static void restoreSavedView(View view, SavedView saved) {
        if (view.getAlpha() == 0f) {
            view.setAlpha(saved.alpha);
        }
        if (view.getImportantForAccessibility()
                == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) {
            view.setImportantForAccessibility(saved.accessibility);
        }
    }

    private static boolean hasHiddenViews() {
        return hiddenViewsActive;
    }

    /** 触摸守卫的廉价前置判断（条目 37）：全是 volatile 读，不拿锁不走树。 */
    static boolean isHiddenTouchGuardActive() {
        return moduleEnabled && immersiveEnabled && hiddenViewsActive;
    }

    private static void updateGesturePaths(View root, List<View> videos) {
        GESTURE_PATHS.clear();
        collectGesturePaths(root, root, videos);
    }

    /** 用合并扫描已收集的手势候选更新路径，不再单独扫一遍全树（条目 37）。 */
    private static void updateGesturePaths(
            View root,
            List<View> videos,
            List<View> gestureCandidates
    ) {
        GESTURE_PATHS.clear();
        for (View candidate : gestureCandidates) {
            if (!overlapsAnyVideo(candidate, videos)) {
                continue;
            }
            View path = candidate;
            while (path != null) {
                GESTURE_PATHS.add(path);
                path = path.getParent() instanceof View parent ? parent : null;
            }
        }
    }

    private static void collectGesturePaths(View node, View root, List<View> videos) {
        if (ImmersiveTouchPolicy.isGestureView(node.getClass().getName())
                && node.isAttachedToWindow()
                && node.getVisibility() == View.VISIBLE
                && node.getWidth() >= root.getWidth() * 0.8f
                && node.getHeight() >= root.getHeight() * 0.5f
                && overlapsAnyVideo(node, videos)) {
            // Keep only the gesture receiver and its ancestors touchable. A sibling button
            // inside the same transparent container must still fail the hidden-ancestor check.
            View path = node;
            while (path != null) {
                GESTURE_PATHS.add(path);
                path = path.getParent() instanceof View parent ? parent : null;
            }
        }
        if (node instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                collectGesturePaths(group.getChildAt(i), root, videos);
            }
        }
    }

    /**
     * Collect LongPressLayout views by name and size alone, without requiring a live video
     * surface. Used during fullscreen transitions when the Surface is momentarily detached,
     * so GESTURE_PATHS stays current and touch events are not blocked.
     */
    private static void collectFallbackGestureViews(View node, List<View> out) {
        if (ImmersiveTouchPolicy.isGestureView(node.getClass().getName())
                && node.isAttachedToWindow()
                && node.getVisibility() == View.VISIBLE
                && node.getWidth() > 0
                && node.getHeight() > 0) {
            out.add(node);
        }
        if (node instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                collectFallbackGestureViews(group.getChildAt(i), out);
            }
        }
    }

    static boolean isImmersiveGestureView(View view) {
        return moduleEnabled && immersiveEnabled && hasHiddenViews() && GESTURE_PATHS.contains(view)
                && ImmersiveTouchPolicy.isGestureView(view.getClass().getName());
    }

    static boolean shouldBlockHiddenTouch(View view, boolean cancel) {
        // 廉价判断在前（条目 37）：cancel/开关/快速标志都是字段读，
        // 横屏判定要拿 Activity 类名，合成点击要读时钟，都排后面。
        if (cancel || !isHiddenTouchGuardActive()) {
            return false;
        }
        if (isLandscapeFeedActive()) {
            return false;
        }
        if (isSyntheticTapActive()) {
            // Our own comment tap has to reach the hidden right bar.
            return false;
        }
        boolean hidden = false;
        View path = view;
        while (path != null) {
            if (HIDDEN.containsKey(path)) {
                hidden = true;
                break;
            }
            path = path.getParent() instanceof View parent ? parent : null;
        }
        return ImmersiveTouchPolicy.shouldBlock(hidden, GESTURE_PATHS.contains(view), cancel);
    }

    private static void reassertHiddenViews() {
        if (!moduleEnabled || !immersiveEnabled) return;
        // 这是挂在 OnPreDraw 上的监听，60/120Hz 每帧都会进来。
        // HIDDEN 为空时（绝大多数字段、以及模块关闭后）必须立刻返回：
        // 原来无论有没有要隐藏的视图，都要拿一次锁 + new 一个 ArrayList
        // 拷全表 + 逐项 isAttachedToWindow/getAlpha，纯属每帧白烧。
        if (!hiddenViewsActive) return;
        synchronized (HIDDEN) {
            // 循环内不改表，不必每帧拷贝全表（条目 37）。
            for (Map.Entry<View, SavedView> entry : HIDDEN.entrySet()) {
                View view = entry.getKey();
                if (view != null && view.isAttachedToWindow()
                        && view.getAlpha() != 0f) {
                    view.setAlpha(0f);
                }
            }
        }
    }

    private static void attachHiddenViewGuard(View root) {
        View previous = hiddenGuardRoot.get();
        if (previous == root) {
            return;
        }
        detachHiddenViewGuard();
        if (root == null) {
            return;
        }
        ViewTreeObserver observer = root.getViewTreeObserver();
        if (observer.isAlive()) {
            observer.addOnPreDrawListener(HIDDEN_VIEW_GUARD);
            hiddenGuardRoot = new WeakReference<>(root);
        }
    }

    private static void detachHiddenViewGuard() {
        View root = hiddenGuardRoot.get();
        hiddenGuardRoot.clear();
        if (root == null) {
            return;
        }
        ViewTreeObserver observer = root.getViewTreeObserver();
        if (observer.isAlive()) {
            observer.removeOnPreDrawListener(HIDDEN_VIEW_GUARD);
        }
    }

    private static void restoreAll(Activity activity) {
        restoreAll(activity, activeDecor(activity), true);
    }

    private static void restoreAll(Activity activity, View decor) {
        restoreAll(activity, decor, false);
    }

    private static void restoreAll(
            Activity activity,
            View decor,
            boolean leavingActivity
    ) {
        // 原来只有「离开 Activity」（leavingActivity=true）才摘 guard。
        // 但模块在页面内被关掉（refreshPreferences → 两参 restoreAll，
        // leavingActivity=false）时不会摘 —— 那个每帧的 OnPreDrawListener
        // 就一直挂在 decor 上空转下去，直到用户退出播放页。
        if (leavingActivity || !moduleEnabled || !immersiveEnabled) {
            detachHiddenViewGuard();
        }
        // The feed description is bottom-aligned inside the expanded pager.
        // Restore its original bounds before showing the bottom navigation,
        // including when playback pauses without leaving the activity.
        restoreExpandedViewports();
        int restored = 0;
        StringBuilder samples = new StringBuilder();
        synchronized (HIDDEN) {
            for (Map.Entry<View, SavedView> entry : new ArrayList<>(HIDDEN.entrySet())) {
                View view = entry.getKey();
                SavedView saved = entry.getValue();
                if (view != null && saved != null) {
                    restoreSavedView(view, saved);
                    if (restored < 5) {
                        if (samples.length() > 0) {
                            samples.append(',');
                        }
                        samples.append(view.getClass().getSimpleName())
                                .append('@')
                                .append(saved.alpha);
                    }
                    restored++;
                }
            }
            HIDDEN.clear();
            GESTURE_PATHS.clear();
            hiddenViewsActive = false;
        }
        if (restored > 0) {
            Log.d(DouyinModule.TAG,
                    "restored hidden views=" + restored + " samples=" + samples);
        }
        if (decor != null) {
            Integer systemUi = ROOT_SYSTEM_UI.remove(decor);
            if (systemUi != null) {
                decor.setSystemUiVisibility(systemUi);
            }
        }
        restoreSystemBars(activity);
    }

    private static void restoreExpandedViewports() {
        synchronized (EXPANDED_VIEWPORTS) {
            for (Map.Entry<View, ViewGroup.LayoutParams> entry :
                    new ArrayList<>(EXPANDED_VIEWPORTS.entrySet())) {
                View view = entry.getKey();
                ViewGroup.LayoutParams original = entry.getValue();
                if (view != null && original != null) {
                    view.setLayoutParams(original);
                    view.requestLayout();
                }
            }
            EXPANDED_VIEWPORTS.clear();
        }
    }

    private static void hideSystemBars(Activity activity, View decor) {
        if (!ROOT_SYSTEM_UI.containsKey(decor)) {
            ROOT_SYSTEM_UI.put(decor, decor.getSystemUiVisibility());
        }
        decor.setSystemUiVisibility(
                decor.getSystemUiVisibility()
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        );
    }

    private static void restoreSystemBars(Activity activity) {
        // Window flags are deliberately left untouched; see hideSystemBars.
    }

    private static boolean swipeToNext(View decor, String reason) {
        if (!moduleEnabled) return false;
        long now = SystemClock.uptimeMillis();
        if (swipeRunning
                || !decor.isAttachedToWindow()
                || now - lastSwipeAt < 1_500L) {
            return false;
        }
        // Ad pages (WebView, 小程序, 互动广告) swallow a gesture aimed at the decor view.
        // Dispatching straight into the feed's own pager bypasses those overlays.
        View gestureTarget = FeedContentTracker.currentPager(decor);
        if (gestureTarget == null || !gestureTarget.isAttachedToWindow()) {
            gestureTarget = decor;
        }
        final View target = gestureTarget;
        swipeTarget = new WeakReference<>(target);
        swipeOriginItem = pagerCurrentItem(target);
        int width = target.getWidth();
        int height = target.getHeight();
        if (width <= 0 || height <= 0) {
            return false;
        }
        swipeRunning = true;
        long currentSwipeToken = ++swipeToken;
        lastSwipeAt = now;
        PlaybackState.beginAutoSwitch();
        PlaybackState.resetProgressAfterSwipe();
        armContentFilter(700L);
        Log.i(DouyinModule.TAG, "swipe to next feed item: " + reason
                + " target=" + target.getClass().getSimpleName()
                + " " + width + "x" + height);

        final float x = width * 0.5f;
        final float startY = height * 0.72f;
        final float endY = height * 0.24f;
        final long downTime = SystemClock.uptimeMillis();
        try {
            dispatch(target, downTime, downTime, MotionEvent.ACTION_DOWN, x, startY);
        } catch (Throwable error) {
            finishSwipe(currentSwipeToken, "initial dispatch failed", error);
            return false;
        }
        MAIN.postDelayed(
                () -> finishSwipe(currentSwipeToken, "watchdog timeout", null),
                1_200L
        );

        int steps = 8;
        for (int i = 1; i <= steps; i++) {
            final int step = i;
            MAIN.postDelayed(() -> {
                if (!swipeRunning || currentSwipeToken != swipeToken) {
                    return;
                }
                if (!moduleEnabled) {
                    dispatch(target, downTime, SystemClock.uptimeMillis(),
                            MotionEvent.ACTION_CANCEL, x, startY);
                    finishSwipe(currentSwipeToken, "module disabled", null);
                    return;
                }
                float fraction = step / (float) steps;
                float y = startY + (endY - startY) * fraction;
                int action = step == steps ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE;
                try {
                    dispatch(
                            target,
                            downTime,
                            SystemClock.uptimeMillis(),
                            action,
                            x,
                            y
                    );
                } catch (Throwable error) {
                    finishSwipe(currentSwipeToken, "gesture dispatch failed", error);
                    return;
                }
                if (step == steps) {
                    MAIN.postDelayed(
                            () -> finishSwipe(currentSwipeToken, null, null),
                            500L
                    );
                }
            }, i * 22L);
        }
        return true;
    }

    private static void finishSwipe(long token, String reason, Throwable error) {
        if (token != swipeToken || !swipeRunning) {
            return;
        }
        swipeRunning = false;
        // 只在手势正常走完时做兜底与诊断（watchdog/失败路径不碰，那时手势还没结束）
        if (reason == null) {
            verifySwipeResult();
        }
        if (reason != null) {
            if (error == null) {
                Log.i(DouyinModule.TAG,
                        "synthetic swipe recovered: " + reason);
            } else {
                Log.i(DouyinModule.TAG,
                        "synthetic swipe recovered: " + reason, error);
            }
        }
        scheduleScan(0L);
    }

    /**
     * 翻页收尾时核对结果：手势有没有真的翻过去？没翻就改用 setCurrentItem 直接跳。
     *
     * 两条日志/行为合并在这里，因为它们是同一个观测点：
     *  · 日志：itemBefore / itemAfter / enabled / adapterCount / 所有 boolean 字段值
     *    —— 一次就能看出抖音是靠哪个开关禁止滑动的（字段名混淆过，只能 dump 出来）
     *  · 兜底：itemAfter == itemBefore 时调 setCurrentItem(before + 1, true)。
     *    这个方法不经过 onTouchEvent/onInterceptTouchEvent，所以「禁止触摸」类
     *    的限制对它无效。失败即 no-op，等于现状。
     */
    private static void verifySwipeResult() {
        View target = swipeTarget.get();
        int origin = swipeOriginItem;
        swipeTarget.clear();
        swipeOriginItem = -1;
        if (target == null || !target.isAttachedToWindow() || origin < 0) {
            return;
        }
        try {
            int after = pagerCurrentItem(target);
            logPagerDiagnostics(target, origin, after);
            if (after == origin) {
                // 手势被吞了（最可能是 RTViewPager 内部的滚动开关为 false）
                int next = origin + 1;
                int count = pagerAdapterCount(target);
                if (count > 0 && next >= count) {
                    return;
                }
                boolean jumped = pagerSetCurrentItem(target, next);
                Log.i(DouyinModule.TAG,
                        "setCurrentItem fallback: from=" + origin + " to=" + next
                                + " count=" + count + " result=" + jumped);
            }
        } catch (Throwable error) {
            Log.w(DouyinModule.TAG, "verify swipe failed", error);
        }
    }

    /**
     * 打出 pager 的翻页相关状态。
     *
     * 重点是把**所有 boolean 字段的名字和值**都列出来 —— 抖音禁止滑动用的私有开关
     * 混淆成了短名字（mScrollEnabled / canScroll 之类会被改掉），只有真机 dump
     * 才知道当前版本叫什么。这一步不做任何修改，纯观测。
     */
    private static void logPagerDiagnostics(View pager, int before, int after) {
        try {
            StringBuilder flags = new StringBuilder();
            java.lang.reflect.Field[] fields = pager.getClass().getDeclaredFields();
            int dumped = 0;
            for (java.lang.reflect.Field field : fields) {
                if (field.getType() != boolean.class && field.getType() != Boolean.class) {
                    continue;
                }
                if (dumped >= 12) {
                    break;
                }
                try {
                    field.setAccessible(true);
                    Object value = field.get(pager);
                    if (flags.length() > 0) {
                        flags.append(", ");
                    }
                    flags.append(field.getName()).append('=').append(value);
                    dumped++;
                } catch (Throwable ignored) {
                    // 单个字段读不到不影响其余
                }
            }
            Log.i(DouyinModule.TAG,
                    "pager diag: cls=" + pager.getClass().getSimpleName()
                            + " itemBefore=" + before
                            + " itemAfter=" + after
                            + " enabled=" + pager.isEnabled()
                            + " adapterCount=" + pagerAdapterCount(pager)
                            + " boolFlags={" + flags + "}");
        } catch (Throwable error) {
            Log.w(DouyinModule.TAG, "pager diag failed", error);
        }
    }

    /** 反射取 pager 的当前页；拿不到返回 -1（不继承标准 ViewPager 时就是这样）。 */
    private static int pagerCurrentItem(View pager) {
        Object value = invokePagerMethod(pager, "getCurrentItem", new Class<?>[0]);
        return value instanceof Integer ? (Integer) value : -1;
    }

    /** 反射调 setCurrentItem(index, smooth)。不经过触摸链路，绕开「禁止滑动」。 */
    private static boolean pagerSetCurrentItem(View pager, int index) {
        java.lang.reflect.Method method =
                findPagerMethod(pager, "setCurrentItem", int.class, boolean.class);
        if (method == null) {
            return false;
        }
        try {
            method.invoke(pager, index, true);
            return true;
        } catch (Throwable error) {
            Log.w(DouyinModule.TAG, "setCurrentItem invoke failed", error);
            return false;
        }
    }

    /** 反射取 adapter 的 item 总数；拿不到返回 -1。 */
    private static int pagerAdapterCount(View pager) {
        try {
            Object adapter = invokePagerMethod(pager, "getAdapter", new Class<?>[0]);
            if (adapter == null) {
                return -1;
            }
            java.lang.reflect.Method count = adapter.getClass().getMethod("getCount");
            Object value = count.invoke(adapter);
            return value instanceof Integer ? (Integer) value : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static Object invokePagerMethod(View pager, String name, Class<?>[] types) {
        java.lang.reflect.Method method = findPagerMethod(pager, name, types);
        if (method == null) {
            return null;
        }
        try {
            return method.invoke(pager);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 按「类名 + 方法名 + 形参」缓存反射结果；找不到时缓存 null，避免反复抛异常。 */
    private static java.lang.reflect.Method findPagerMethod(
            View pager,
            String name,
            Class<?>... types
    ) {
        Class<?> type = pager.getClass();
        String key = type.getName() + "#" + name + "/" + types.length;
        if (PAGER_METHODS.containsKey(key)) {
            return PAGER_METHODS.get(key);
        }
        java.lang.reflect.Method found = null;
        try {
            found = type.getMethod(name, types);
        } catch (NoSuchMethodException missing) {
            found = null;
        }
        PAGER_METHODS.put(key, found);
        return found;
    }

    /** Real touch injection; some feed buttons only react to touch, not performClick(). */
    private static boolean tapView(View decor, View target) {
        Rect rect = new Rect();
        if (!target.getGlobalVisibleRect(rect) || rect.isEmpty()) {
            return false;
        }
        long now = SystemClock.uptimeMillis();
        syntheticTapUntil = now + 400L;
        float x = rect.centerX();
        float y = rect.centerY();
        try {
            dispatch(decor, now, now, MotionEvent.ACTION_DOWN, x, y);
            dispatch(decor, now, now + 45L, MotionEvent.ACTION_UP, x, y);
            return true;
        } catch (Throwable error) {
            Log.w(DouyinModule.TAG, "comment tap dispatch failed", error);
            return false;
        }
    }

    private static boolean isSyntheticTapActive() {
        return SystemClock.uptimeMillis() < syntheticTapUntil;
    }

    private static void dispatch(View view, long downTime, long eventTime,
                                 int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(downTime, eventTime, action, x, y, 0);
        try {
            event.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
            view.dispatchTouchEvent(event);
        } finally {
            event.recycle();
        }
    }

    private static void armContentFilter(long delayMs) {
        long now = SystemClock.uptimeMillis();
        contentCheckNotBefore = now + delayMs;
        contentCheckUntil = now + Math.max(delayMs + 2_500L, 3_000L);
        lastContentCheckAt = 0L;
        resetFilterCandidate();
    }

    private static boolean checkCurrentFeedContent(View decor) {
        long now = SystemClock.uptimeMillis();
        boolean candidatePending =
                filterCandidateCount > 0 && now - filterCandidateAt <= 900L;
        if (now < contentCheckNotBefore) {
            return candidatePending;
        }
        boolean activelyArmed = now <= contentCheckUntil || candidatePending;
        long minimumInterval = activelyArmed
                ? 220L
                : FALLBACK_CONTENT_CHECK_INTERVAL_MS;
        if (now - lastContentCheckAt < minimumInterval
                || now - lastFilteredSwipeAt < 1_500L) {
            return candidatePending;
        }
        lastContentCheckAt = now;

        FeedContentTracker.Snapshot model = FeedContentTracker.current(decor);
        PlaybackState.setContentAvailable(model != null);
        if (model == null) {
            // 离开信息流（搜索页、个人页等）后不要留下上次的图文标记。
            PlaybackState.setPhotoContent(false);
            /* 拿不到 model 时原来完全静默 —— 而这是排查「某个页面功能全失效」的
             * 关键信号：FeedContentTracker 只 hook BaseListFragmentPanel，
             * 如果某个页面（比如短剧剧场页）用的不是这个容器，current() 会一直
             * 返回 null，整条识别+跳过链路在该页面静默失效，连"识别不出来"都看不到。
             * 只在状态翻转时打一次，避免 scan 每 100ms 刷屏。 */
            if (!contentUnavailableLogged) {
                contentUnavailableLogged = true;
                Log.i(DouyinModule.TAG,
                        "feed content unavailable: FeedContentTracker returned null"
                                + " (page container may not be BaseListFragmentPanel)");
            }
        } else {
            if (contentUnavailableLogged) {
                contentUnavailableLogged = false;
                Log.i(DouyinModule.TAG, "feed content available again");
            }
        }
        if (model != null) {
            PlaybackState.setPhotoContent(model.photoContent);
            if (PlaybackState.clearUserPauseForContentChange(model.aid)) {
                transitionBoostUntil = Math.max(
                        transitionBoostUntil,
                        now + 1_200L
                );
            }
            String reason = model.shouldFilter()
                    ? model.filterReason
                    : null;
            if (reason != null) {
                if (!activelyArmed) {
                    contentCheckNotBefore = 0L;
                    contentCheckUntil = now + 2_500L;
                }
                if (!confirmFilterCandidate(model.aid, reason, now)) {
                    return true;
                }
                filterCurrentItem(
                        decor,
                        reason + " " + model.classificationDetails()
                );
                return true;
            }
            resetFilterCandidate();
            if (!model.aid.equals(lastAcceptedAid)) {
                lastAcceptedAid = model.aid;
                // 用 Log.i 而不是 Log.d：这行是排查「某个内容为什么没被识别成广告」
                // 的唯一入口（含 aid/type/isAd/rawAd/adMarkers）。降到 d 级的话
                // 一旦将来有人给 proguard 加 assumenosideeffects 剥 v/d，用户就再也抓不到。
                Log.i(DouyinModule.TAG,
                        "feed item accepted as video: "
                                + model.classificationDetails());
            }
            return false;
        }

        if (!candidatePending) {
            resetFilterCandidate();
        }
        return candidatePending;
    }

    private static boolean confirmFilterCandidate(
            String aid,
            String reason,
            long now
    ) {
        boolean sameCandidate =
                aid != null
                        && aid.equals(filterCandidateAid)
                        && reason.equals(filterCandidateReason)
                        && now - filterCandidateAt <= 750L;
        if (sameCandidate) {
            filterCandidateCount++;
        } else {
            filterCandidateAid = aid;
            filterCandidateReason = reason;
            filterCandidateCount = 1;
        }
        filterCandidateAt = now;
        Log.d(DouyinModule.TAG,
                "filter candidate " + filterCandidateCount + "/3: "
                        + reason + " aid=" + aid);
        return filterCandidateCount >= 3;
    }

    private static void resetFilterCandidate() {
        filterCandidateAid = null;
        filterCandidateReason = null;
        filterCandidateCount = 0;
        filterCandidateAt = 0L;
    }

    private static boolean filterCurrentItem(View decor, String reason) {
        long now = SystemClock.uptimeMillis();
        if (now < filterSuspendedUntil) {
            return false;
        }
        if (swipeRunning || now - lastFilteredSwipeAt < 1_500L) {
            return false;
        }
        // Safety valve: a mis-classified batch must never turn the whole feed into a
        // slideshow. Six skips inside 20s suspends filtering for a minute.
        if (now - filterBurstStart > 20_000L) {
            filterBurstStart = now;
            filterBurstCount = 0;
        }
        // Only count a burst entry when the swipe actually executes; a throttled or
        // rejected swipeToNext (e.g. 1 500 ms cooldown after the previous ad skip) must
        // not advance the counter, otherwise the safety valve fires prematurely and
        // leaves a white/black ad screen on screen for 60 s without scrolling away.
        if (filterBurstCount >= 6) {
            filterSuspendedUntil = now + 60_000L;
            Log.w(DouyinModule.TAG,
                    "filter suspended for 60s after " + filterBurstCount
                            + " consecutive skips");
            filterBurstCount = 0;
            // 熔断必须让用户知道（条目 33）：原来只打 logcat，广告停在
            // 屏上 60 秒用户只会以为过滤坏了。只在熔断触发这一刻弹一次。
            try {
                Toast.makeText(
                        decor.getContext(),
                        "内容过滤已暂停 1 分钟（连续跳过过多）",
                        Toast.LENGTH_SHORT
                ).show();
            } catch (Throwable error) {
                Log.w(DouyinModule.TAG, "filter suspension toast failed", error);
            }
            return false;
        }
        if (!swipeToNext(decor, reason)) {
            return false;
        }
        filterBurstCount++;
        lastFilteredSwipeAt = now;
        Log.i(DouyinModule.TAG, "filtering feed item: " + reason);
        return true;
    }

    /*
     * 只保存我们改过的 alpha 与无障碍标记（条目 6）：visibility 我们
     * 从未改过，恢复时绝不写回 —— 宿主在隐藏期间自己 GONE 掉的控件
     * 不能被我们复活，自己改过的 alpha 也不能被旧值覆盖（恢复时只在
     * 当前值仍是我们设的值时才写回，见 restoreSavedView）。
     */
    private static final class SavedView {
        final float alpha;
        final int accessibility;

        SavedView(float alpha, int accessibility) {
            this.alpha = alpha;
            this.accessibility = accessibility;
        }
    }

    private static final class ScanViews {
        final List<View> visibleVideos;
        final boolean commentPanelVisible;
        final List<View> gestureCandidates;
        final List<View> overlayCandidates;

        ScanViews(
                List<View> visibleVideos,
                boolean commentPanelVisible,
                List<View> gestureCandidates,
                List<View> overlayCandidates
        ) {
            this.visibleVideos = visibleVideos;
            this.commentPanelVisible = commentPanelVisible;
            this.gestureCandidates = gestureCandidates;
            this.overlayCandidates = overlayCandidates;
        }
    }

}
