package com.zz.douyin.hook;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.SharedPreferences;
import android.util.Log;
import android.view.MotionEvent;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.XposedModule;
import com.zz.douyin.HookLog;
import com.zz.douyin.SparkRunner;

public final class DouyinModule extends XposedModule {
    static final String TAG = "DouyinImmersive";
    static final String TARGET_PACKAGE = "com.ss.android.ugc.aweme";
    private static final Set<ClassLoader> INSTALLED_LOADERS =
            Collections.newSetFromMap(new WeakHashMap<>());
    /** 回调失败的「只报一次」存档，避免高频路径刷屏。 */
    private static final Set<String> LOGGED_FAILURES =
            Collections.newSetFromMap(new ConcurrentHashMap<>());
    /** 远程偏好成功只记一次（按组名），防启动期 I 日志刷屏吃预算。 */
    private static final Set<String> LOGGED_PREFS_OK =
            Collections.newSetFromMap(new ConcurrentHashMap<>());

    /**
     * 拦截器里的回调隔离。
     *
     * <p>这是硬要求：拦截器抛异常时 {@code chain.proceed()} 不会被调用，宿主那次
     * onResume / 触摸分发就断了 —— 表现成「抖音点了没反应」或「回到前台白屏」。
     * 所有「我们自己的」回调都必须走这里，宿主原生流程永远照跑。
     */
    private void isolate(String where, Runnable action) {
        try {
            action.run();
        } catch (Throwable error) {
            log(Log.WARN, TAG, where + " 回调失败", error);
            if (LOGGED_FAILURES.add(where)) {
                HookLog.e(TAG, where + " 回调失败（只记一次）", error);
            }
        }
    }

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        log(Log.INFO, TAG, "module " + moduleVersion() + " loaded in " + param.getProcessName()
                + ", framework=" + getFrameworkName()
                + ", api=" + getApiVersion());
        // 这一条要进统一日志：它是「模块真的被框架加载了」的唯一证据。
        // onModuleLoaded 阶段还没有 Context，HookLog 会先攒着，等第一次 onResume 补发。
        HookLog.i(TAG, "模块已加载 版本=" + moduleVersion() + " 进程=" + param.getProcessName()
                + " framework=" + getFrameworkName()
                + " api=" + getApiVersion());
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!TARGET_PACKAGE.equals(param.getPackageName()) || !param.isFirstPackage()) {
            return;
        }
        synchronized (INSTALLED_LOADERS) {
            if (!INSTALLED_LOADERS.add(param.getClassLoader())) {
                log(Log.DEBUG, TAG, "hooks already installed for this class loader");
                HookLog.d(TAG, "这个 ClassLoader 已经装过 hook，跳过");
                return;
            }
        }

        /* 心跳写在最前面，在「模块开关检查」之前。
         *
         * 这是整条链路上唯一能证明「模块真的跑到了 onPackageReady」的证据。
         * 放到后面写的话，一旦开关关着或者前面某步提前 return，外面看到的
         * 就和「模块压根没加载」完全一样，没法区分。
         */
        logBoot();

        /*
         * 用户开关。关着就一个 hook 都不装 —— 比「装上了但内部各自判断不干活」干净：
         * 后者会在抖音进程里挂一堆空壳监听，白白吃回调。
         * 注意改这个开关要重启抖音才生效（hook 是进程启动时装的）。
         */
        SharedPreferences modulePrefs = safeRemotePrefs(
                com.zz.douyin.FilterPreferences.NAME);
        // 把这份偏好交给 HookLog：日志开关（log_enabled）就存在这一组里。
        // 不交的话 forwardEnabled 恒为 false（默认关），一条日志都不会转发。
        com.zz.douyin.HookLog.setPrefs(modulePrefs);
        if (!com.zz.douyin.FilterPreferences.readModuleEnabled(modulePrefs)) {
            log(Log.INFO, TAG, "模块开关关闭，跳过全部 hook");
            HookLog.i(TAG, "模块总开关是关的，一个 hook 都没装（改了要重启抖音才生效）");
            com.zz.douyin.HookHealth.record("抖音增强总开关", false, "已关闭，入口未装载");
            com.zz.douyin.HookHealth.publish(currentContext(), hostVersion(), moduleVersion());
            return;
        }

        // 版本档案：按抖音 versionCode 选注入方法名；未命中走最近一版
        // 档案 + 签名兜底，并把 versionCode 记进日志方便补档案。
        com.zz.douyin.HostVersionProfile profile =
                com.zz.douyin.HostVersionProfile.init(currentContext());
        if (com.zz.douyin.HostVersionProfile.activeSupported()) {
            HookLog.i(TAG, "抖音版本" + com.zz.douyin.DiagLogic.tierExplain(
                    com.zz.douyin.HostVersionProfile.activeTier()) + ": "
                    + profile.versionName
                    + " (" + profile.versionCode + ")，已加载对应注入档案");
        } else if (com.zz.douyin.HostVersionProfile.activeHostCode() <= 0) {
            // 首读拿不到 Context 是预期内（Application 未创建），首个
            // Activity 恢复时会重读；这里只记 I 级，不吓人。
            HookLog.i(TAG, "抖音版本首读待重读: 原因="
                    + com.zz.douyin.HostVersionProfile.lastReadError()
                    + "，暂走最近一版档案+签名兜底");
        } else {
            HookLog.wMust(TAG, "抖音版本"
                    + com.zz.douyin.DiagLogic.tierExplain(
                            com.zz.douyin.HostVersionProfile.activeTier()) + ": "
                    + com.zz.douyin.HostVersionProfile.activeHostName()
                    + " (versionCode="
                    + com.zz.douyin.HostVersionProfile.activeHostCode()
                    + ")，原因=" + com.zz.douyin.HostVersionProfile.lastReadError()
                    + "，注入走最近一版档案+签名兜底，实测档版本 "
                    + com.zz.douyin.HostVersionProfile.supportedVersionNames());
        }

        installSubsystem("页面生命周期", "activity lifecycle", this::hookActivityLifecycle);
        installSubsystem("触摸处理", "activity touch", this::hookActivityTouch);
        installSubsystem("双击防误触", "feed double tap guard",
                () -> DoubleTapGuard.installFeedInterceptor(this, param.getClassLoader()));
        installSubsystem("双击防误触(系统)", "native double tap guard",
                () -> DoubleTapGuard.installPlatformListeners(this));
        installSubsystem("沉浸触摸守卫", "hidden control touch",
                () -> ImmersiveTouchGuard.install(this, param.getClassLoader()));
        installSubsystem("页面生命周期(2)", "instrumentation lifecycle", this::hookInstrumentationLifecycle);
        installSubsystem(
                "抖音页面跟踪", "Douyin activity lifecycle",
                () -> hookDouyinActivityLifecycle(param.getClassLoader())
        );
        installSubsystem(
                "内容识别/过滤", "feed content tracker",
                () -> {
                    SharedPreferences preferences = safeRemotePrefs(
                            com.zz.douyin.FilterPreferences.NAME
                    );
                    ImmersiveUi.configurePreferences(preferences);
                    FeedContentTracker.install(
                            this,
                            param.getClassLoader(),
                            preferences
                    );
                }
        );
        installSubsystem(
                "播放状态跟踪", "player tracker",
                () -> PlayerHooks.install(this, param.getClassLoader())
        );
        installSubsystem(
                "画质锁定", "video quality guard",
                () -> {
                    SharedPreferences preferences = safeRemotePrefs(
                            com.zz.douyin.FilterPreferences.NAME
                    );
                    QualityHooks.install(this, param.getClassLoader(), preferences);
                }
        );
        installSubsystem(
                "播放页精简组件", "flux component removal",
                () -> {
                    SharedPreferences preferences = safeRemotePrefs(
                            com.zz.douyin.FilterPreferences.NAME
                    );
                    FluxComponentHook.install(this, param.getClassLoader(), preferences);
                }
        );
        installSubsystem(
                "评论媒体下载", "comment media download",
                () -> {
                    SharedPreferences preferences = safeRemotePrefs(
                            com.zz.douyin.FilterPreferences.NAME
                    );
                    CommentHook.install(this, param.getClassLoader(), preferences);
                }
        );
        /*
         * Feed 长按面板的「下载」项。走宿主 Kiwi 模块树，跟评论面板那套完全不同，
         * 实现在 FeedLongPressPanelEntry 里。找不到宿主类时只记日志，不影响其它子系统。
         */
        installSubsystem(
                "长按下载入口", "feed long press panel",
                () -> FeedLongPressPanelEntry.install(this, param.getClassLoader())
        );
        /*
         * 续火花。独立偏好组（spark），配置项由 App 侧通过 XposedServiceBridge.prefs("spark") 写入。
         *
         * 这个子系统只在抖音主进程里装：它要 hook Activity.onResume 来判断
         * 「用户今天打开过抖音了吗」。push 等子进程里没有 Activity，装了也是空跑。
         *
         * 注意 onPackageReady 已经用 isFirstPackage() 过滤过主进程，这里不用再判一次。
         */
        installSubsystem(
                "续火花", "spark renew",
                () -> {
                    // 只传 module：远程偏好在 onPackageReady 阶段可能是 null，
                    // 交给 SparkRunner 在真正要用的时候现取
                    SparkRunner.install(this, param.getClassLoader());
                }
        );
        installSubsystem(
                "短剧广告跳过", "playlet ad skip",
                () -> AdSkipHooks.installPlaylet(
                        this, param.getClassLoader(),
                        safeRemotePrefs(com.zz.douyin.FilterPreferences.NAME))
        );
        installSubsystem(
                "小游戏广告跳过", "minigame ad skip",
                () -> AdSkipHooks.installMinigame(
                        this, param.getClassLoader(),
                        safeRemotePrefs(com.zz.douyin.FilterPreferences.NAME))
        );
        // 评论/分享入口装在 comment media download 内部，单独记健康状态，
        // 否则它们内部 catch 后 return，外层永远报成功（审查条目 9）。
        com.zz.douyin.HookHealth.record("评论长按入口",
                CommentItemEntry.isInstalled(), CommentItemEntry.installFailure(),
                CommentItemEntry.isInstalled()
                        ? com.zz.douyin.DiagLogic.Anchor.UNIQUE
                        : com.zz.douyin.DiagLogic.Anchor.NOT_FOUND);
        com.zz.douyin.HookHealth.record("分享面板下载入口",
                ShareFunctionEntry.isInstalled(), ShareFunctionEntry.installFailure(),
                ShareFunctionEntry.isInstalled()
                        ? com.zz.douyin.DiagLogic.Anchor.UNIQUE
                        : com.zz.douyin.DiagLogic.Anchor.NOT_FOUND);
        log(Log.INFO, TAG, "hook installation finished for " + param.getPackageName());
        // 安装成功汇总走 I 级（详细日志才转发）：失败子系统已逐条 wMust，
        // 健康汇总也另有一条，成功路径默认不刷屏。
        HookLog.i(TAG, "全部 hook 装载流程结束，子系统成功 " + installedSubsystems.size() + " 个: " + installedSubsystems);
        com.zz.douyin.HookHealth.publish(currentContext(), hostVersion(), moduleVersion());
    }

    /** 内部吞异常的子系统的真实失败原因；null 表示确实装上了。 */
    private static String subsystemFailure(String name) {
        switch (name) {
            case "feed long press panel":
                return FeedLongPressPanelEntry.isInstalled()
                        ? null : FeedLongPressPanelEntry.installFailure();
            case "comment media download":
                return CommentHook.isAvailable() ? null : CommentHook.unavailableReason();
            case "playlet ad skip":
                return AdSkipHooks.isPlayletInstalled()
                        ? null : AdSkipHooks.playletFailure();
            case "minigame ad skip":
                return AdSkipHooks.isMinigameInstalled()
                        ? null : AdSkipHooks.minigameFailure();
            case "video quality guard":
                return QualityHooks.isInstalled() ? null : QualityHooks.installFailure();
            default:
                return null;
        }
    }

    /** 真实模块版本（此前写死 1.7.7，反馈时定位不了版本）。 */
    static String moduleVersion() {
        return com.knightlsy.douyin.BuildConfig.VERSION_NAME
                + " (" + com.knightlsy.douyin.BuildConfig.VERSION_CODE + ")";
    }

    /** 宿主抖音版本；拿不到 Context 时返回 "?"，首个 Activity 恢复时再补发。 */
    private static String hostVersion() {
        android.content.Context context = currentContext();
        if (context == null) {
            return "?";
        }
        try {
            android.content.pm.PackageInfo info = context.getPackageManager()
                    .getPackageInfo(TARGET_PACKAGE, 0);
            long code = android.os.Build.VERSION.SDK_INT >= 28
                    ? info.getLongVersionCode() : info.versionCode;
            return info.versionName + " (" + code + ")";
        } catch (Throwable error) {
            return "?";
        }
    }

    private final java.util.List<String> installedSubsystems = new java.util.ArrayList<>();

    /** 当前子系统的 hook 事务（本类自有 hook 登记回滚动作）。 */
    private HookTransaction currentTx;

    /** 子系统锚点分级：有探测结果的如实报，其余未探测不编造。 */
    private static com.zz.douyin.DiagLogic.Anchor anchorFor(String name, boolean ok) {
        switch (name) {
            case "playlet ad skip":
                return AdSkipHooks.playletAnchor();
            case "minigame ad skip":
                return AdSkipHooks.minigameAnchor();
            case "feed long press panel":
            case "comment media download":
            case "video quality guard":
                return ok ? com.zz.douyin.DiagLogic.Anchor.UNIQUE
                        : com.zz.douyin.DiagLogic.Anchor.NOT_FOUND;
            default:
                return com.zz.douyin.DiagLogic.Anchor.NOT_PROBED;
        }
    }

    private void installSubsystem(String display, String name, HookInstaller installer) {
        HookTransaction tx = new HookTransaction(display);
        currentTx = tx;
        try {
            installer.install();
            // 内部 catch 后 return 的子系统在这里复核真实状态，不再假报成功
            String failure = subsystemFailure(name);
            if (failure != null) {
                // 多点 hook 任一子项失败：逆序回滚本类已登记的子项，防半装
                for (String line : tx.rollback()) {
                    HookLog.wMust(TAG, line);
                }
                log(Log.WARN, TAG, "hook subsystem degraded: " + name + " - " + failure);
                HookLog.wMust(TAG, "装载回执: " + display + " 未装载（"
                        + anchorFor(name, false).label + "）← " + failure);
                com.zz.douyin.HookHealth.record(display, false, failure,
                        anchorFor(name, false));
                return;
            }
            log(Log.INFO, TAG, "hook subsystem installed: " + name);
            installedSubsystems.add(display);
            com.zz.douyin.HookHealth.record(display, true, null, anchorFor(name, true));
            HookLog.i(TAG, "装载回执: " + display + " 已装载（"
                    + anchorFor(name, true).label + "）");
        } catch (Throwable error) {
            for (String line : tx.rollback()) {
                HookLog.wMust(TAG, line);
            }
            com.zz.douyin.HookHealth.record(display, false, String.valueOf(error),
                    "install", "", name, "", error.getClass().getName(),
                    anchorFor(name, false));
            log(Log.ERROR, TAG, "hook subsystem failed: " + name, error);
            /* 失败原因必须进统一日志，不能只进 logcat。
             *
             * 用户看不到 logcat（那要走 adb），而 hook 跑在抖音进程里。
             * 所以「续火花没生效」这件事以前从 App 侧看永远是空白 ——
             * 连「哪个子系统失败、失败在哪一行」都拿不到。
             */
            // wMust 保底送达（一次性关键行）；异常详情拼进消息，logcat 里有完整栈。
            HookLog.wMust(TAG, "装载回执: " + display + " 未装载（"
                    + anchorFor(name, false).label + "，已回滚半装子项）← " + error);
        } finally {
            currentTx = null;
        }
    }

    /** 登记本类 hook 的回滚动作到当前事务（多点失败逆序卸载）。 */
    private void track(String label,
                       io.github.libxposed.api.XposedInterface.HookHandle handle) {
        HookTransaction tx = currentTx;
        if (tx != null && handle != null) {
            tx.add(label, handle::unhook);
        }
    }

    /**
     * 取远程偏好，任何失败都只记录、不抛出。
     *
     * libxposed API 102 的官方契约是 @NonNull + 「框架内嵌时抛
     * UnsupportedOperationException」。以前这里直接调 getRemotePreferences，
     * 一旦框架抛异常，onPackageReady 整个中断，**一个 hook 都装不上**。
     * 现在失败就退化成 null（各子系统按默认值跑），并把状态写进日志，
     * 让「配置通道到底通不通」能被看见。
     */
    private SharedPreferences safeRemotePrefs(String name) {
        try {
            SharedPreferences prefs = getRemotePreferences(name);
            // 成功只记一次：启动期多子系统重复取同一组偏好，逐条打 I
            // 会把启动窗口的 I/D 预算吃光、触发限流丢弃汇总。
            if (prefs == null || LOGGED_PREFS_OK.add(name)) {
                HookLog.i(TAG, "远程偏好[" + name + "] = " + (prefs == null ? "null" : "ok"));
            }
            return prefs;
        } catch (Throwable error) {
            HookLog.w(TAG, "远程偏好[" + name + "] 读取抛异常: " + error);
            log(Log.WARN, TAG, "远程偏好不可用: " + name, error);
            return null;
        }
    }

    /** 启动心跳：进程、框架版本、能力位。全部进统一日志。 */
    private void logBoot() {
        // 多数情况下这一步还拿不到 Context（onPackageReady 早于 Application 创建），
        // 拿得到就立刻把日志通道接上；拿不到则由 HookLog 暂存，第一次 onResume 补发。
        HookLog.init(currentContext());
        String process = "?";
        try {
            // API 28+ 才有静态方法；抖音 minSdk 26，拿不到就算了
            process = android.app.Application.getProcessName();
        } catch (Throwable ignored) {
        }
        try {
            long props = getFrameworkProperties();
            HookLog.i(TAG, "onPackageReady pid=" + android.os.Process.myPid()
                    + " 进程=" + process
                    + " 框架=" + getFrameworkName() + " " + getFrameworkVersion()
                    + " api=" + getApiVersion()
                    + " props=" + props
                    + " capRemote=" + ((props & io.github.libxposed.api.XposedInterface.PROP_CAP_REMOTE) != 0L));
        } catch (Throwable error) {
            HookLog.w(TAG, "框架信息读取失败: " + error);
        }
    }

    /**
     * 当前进程里能拿到的 Context，拿不到返回 null。
     *
     * onPackageReady 发生在 Application 创建之前，ActivityThread.currentApplication()
     * 往往是 null；等第一次 Activity onResume 时就有了。
     */
    private static android.content.Context currentContext() {
        try {
            Class<?> thread = Class.forName("android.app.ActivityThread");
            Object app = thread.getMethod("currentApplication").invoke(null);
            return app instanceof android.content.Context ? (android.content.Context) app : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 「有 Activity 恢复过」只记一次：每次 onResume 都记会把日志刷爆。 */
    private volatile boolean resumedLogged;

    @FunctionalInterface
    private interface HookInstaller {
        void install() throws Throwable;
    }

    private void hookActivityTouch() throws NoSuchMethodException {
        Method dispatchTouchEvent = Activity.class.getDeclaredMethod(
                "dispatchTouchEvent", MotionEvent.class
        );
        track("douyin-immersive-activity-touch", hook(dispatchTouchEvent)
                .setId("douyin-immersive-activity-touch")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object self = chain.getThisObject();
                    Object first = chain.getArgs().isEmpty() ? null : chain.getArgs().get(0);
                    if (!(self instanceof Activity activity)
                            || !(first instanceof MotionEvent event)) {
                        return chain.proceed();
                    }
                    isolate("activity touch before", () -> ImmersiveUi.beforeActivityTouch(activity, event));
                    Object result = chain.proceed();
                    isolate("activity touch after", () -> ImmersiveUi.onActivityTouch(activity, event));
                    return result;
                }));
    }

    private void hookActivityLifecycle() throws NoSuchMethodException {
        Method onResume = Activity.class.getDeclaredMethod("onResume");
        track("douyin-immersive-activity-resume", hook(onResume)
                .setId("douyin-immersive-activity-resume")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    Object self = chain.getThisObject();
                    if (!(self instanceof Activity activity)) {
                        return result;
                    }
                    /* 日志通道在这里第一次拿到真正的 Context：
                     * onPackageReady 阶段攒下的启动日志全靠这次补发。
                     * 放在最前面 —— 后面任何一步失败都必须已经留下「Activity 恢复过」的证据。
                     */
                    isolate("hook log init", () -> HookLog.init(activity.getApplicationContext()));
                    if (!resumedLogged) {
                        resumedLogged = true;
                        // onPackageReady 时多半没有 Context，健康状态广播发不出去、
                        // 宿主版本也读不到；这里拿到真 Context 后补发一次。
                        // 两条启动 I 合并成一条，省启动窗口预算。
                        HookLog.i(TAG, "首个 Activity 恢复: "
                                + activity.getClass().getName()
                                + " 宿主抖音版本=" + hostVersion()
                                + " 模块版本=" + moduleVersion()
                                + "（此前暂存的启动日志已补发）");
                        // onPackageReady 时 Context 为 null，版本档案没匹配上；
                        // 这里拿到真 Context 后重读一次，注入代码读 active()
                        // 是动态的，后续长按/分享即用正确档案。
                        if (com.zz.douyin.HostVersionProfile.activeHostCode() <= 0) {
                            isolate("host version profile retry", () -> {
                                com.zz.douyin.HostVersionProfile p =
                                        com.zz.douyin.HostVersionProfile.init(
                                                activity.getApplicationContext());
                                String reread = "版本档案重读: "
                                        + com.zz.douyin.HostVersionProfile.activeHostName()
                                        + " (versionCode="
                                        + com.zz.douyin.HostVersionProfile.activeHostCode()
                                        + ") " + com.zz.douyin.DiagLogic.tierExplain(
                                                com.zz.douyin.HostVersionProfile.activeTier())
                                        + " 档案=" + p.versionName
                                        + " 原因=" + com.zz.douyin.HostVersionProfile.lastReadError();
                                // 受支持是预期内状态，I 级即可；不支持（含仍读不到
                                // 版本）才 wMust 保底，方便补档案。
                                if (com.zz.douyin.HostVersionProfile.activeSupported()) {
                                    HookLog.i(TAG, reread);
                                } else {
                                    HookLog.wMust(TAG, reread);
                                }
                            });
                        }
                        isolate("hook health publish", () -> com.zz.douyin.HookHealth.publish(
                                activity.getApplicationContext(), hostVersion(), moduleVersion()));
                    }
                    isolate("activity resumed", () -> ImmersiveUi.onActivityResumed(activity));
                    /* 续火花借这条 hook 触发，不自己再 hook 一遍 onResume ——
                     * 同一方法重复 hook 会静默失效，整个子系统等于没装。
                     * 走 isolate：续火花出问题不能连累沉浸式 UI（更不能打断宿主 onResume）。
                     */
                    isolate("spark resumed", () -> SparkRunner.onActivityResumed(activity));
                    return result;
                }));

        Method onPause = Activity.class.getDeclaredMethod("onPause");
        track("douyin-immersive-activity-pause", hook(onPause)
                .setId("douyin-immersive-activity-pause")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object self = chain.getThisObject();
                    if (self instanceof Activity activity) {
                        isolate("activity paused", () -> ImmersiveUi.onActivityPaused(activity));
                    }
                    return chain.proceed();
                }));
    }

    private void hookInstrumentationLifecycle() throws NoSuchMethodException {
        Method callResume = Instrumentation.class.getDeclaredMethod(
                "callActivityOnResume", Activity.class
        );
        track("douyin-immersive-instrumentation-resume", hook(callResume)
                .setId("douyin-immersive-instrumentation-resume")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    Object first = chain.getArgs().isEmpty() ? null : chain.getArgs().get(0);
                    if (first instanceof Activity activity) {
                        isolate("instrumentation resumed",
                                () -> ImmersiveUi.onActivityResumed(activity));
                    }
                    return result;
                }));

        Method callPause = Instrumentation.class.getDeclaredMethod(
                "callActivityOnPause", Activity.class
        );
        track("douyin-immersive-instrumentation-pause", hook(callPause)
                .setId("douyin-immersive-instrumentation-pause")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object first = chain.getArgs().isEmpty() ? null : chain.getArgs().get(0);
                    if (first instanceof Activity activity) {
                        isolate("instrumentation paused",
                                () -> ImmersiveUi.onActivityPaused(activity));
                    }
                    return chain.proceed();
                }));
    }

    private void hookDouyinActivityLifecycle(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> splashActivity = Class.forName(
                "com.ss.android.ugc.aweme.splash.SplashActivity", false, loader
        );

        Method onCreate = splashActivity.getDeclaredMethod(
                "onCreate", android.os.Bundle.class
        );
        track("douyin-immersive-splash-create", hook(onCreate)
                .setId("douyin-immersive-splash-create")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    Object self = chain.getThisObject();
                    if (self instanceof Activity activity) {
                        isolate("splash created", () -> ImmersiveUi.onActivityResumed(activity));
                    }
                    return result;
                }));

        Method onResume = splashActivity.getDeclaredMethod("onResume");
        track("douyin-immersive-splash-resume", hook(onResume)
                .setId("douyin-immersive-splash-resume")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    Object self = chain.getThisObject();
                    if (self instanceof Activity activity) {
                        isolate("splash resumed", () -> ImmersiveUi.onActivityResumed(activity));
                    }
                    return result;
                }));

        Method onStop = splashActivity.getDeclaredMethod("onStop");
        track("douyin-immersive-splash-stop", hook(onStop)
                .setId("douyin-immersive-splash-stop")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object self = chain.getThisObject();
                    if (self instanceof Activity activity) {
                        isolate("splash stopped", () -> ImmersiveUi.onActivityPaused(activity));
                    }
                    return chain.proceed();
                }));
    }
}
