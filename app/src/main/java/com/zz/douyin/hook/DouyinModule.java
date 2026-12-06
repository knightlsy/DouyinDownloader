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

import io.github.libxposed.api.XposedModule;
import com.zz.douyin.SparkRunner;

public final class DouyinModule extends XposedModule {
    static final String TAG = "DouyinImmersive";
    static final String TARGET_PACKAGE = "com.ss.android.ugc.aweme";
    private static final Set<ClassLoader> INSTALLED_LOADERS =
            Collections.newSetFromMap(new WeakHashMap<>());

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        log(Log.INFO, TAG, "module 1.7.7 loaded in " + param.getProcessName()
                + ", framework=" + getFrameworkName()
                + ", api=" + getApiVersion());
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!TARGET_PACKAGE.equals(param.getPackageName()) || !param.isFirstPackage()) {
            return;
        }
        synchronized (INSTALLED_LOADERS) {
            if (!INSTALLED_LOADERS.add(param.getClassLoader())) {
                log(Log.DEBUG, TAG, "hooks already installed for this class loader");
                return;
            }
        }

        /* 心跳写在最前面，在「模块开关检查」之前。
         *
         * 这是整条链路上唯一能证明「模块真的跑到了 onPackageReady」的证据。
         * 放到后面写的话，一旦开关关着或者前面某步提前 return，外面看到的
         * 就和「模块压根没加载」完全一样，没法区分。
         */
        beginHookDiag();

        /*
         * 用户开关。关着就一个 hook 都不装 —— 比「装上了但内部各自判断不干活」干净：
         * 后者会在抖音进程里挂一堆空壳监听，白白吃回调。
         * 注意改这个开关要重启抖音才生效（hook 是进程启动时装的）。
         */
        SharedPreferences modulePrefs = safeRemotePrefs(
                com.zz.douyin.FilterPreferences.NAME);
        if (!com.zz.douyin.FilterPreferences.readModuleEnabled(modulePrefs)) {
            log(Log.INFO, TAG, "模块开关关闭，跳过全部 hook");
            appendHookDiag("module_enabled", "跳过了全部 hook（App 侧的总开关是关的）");
            flushHookDiag();
            return;
        }

        installSubsystem("activity lifecycle", this::hookActivityLifecycle);
        installSubsystem("activity touch", this::hookActivityTouch);
        installSubsystem("feed double tap guard",
                () -> DoubleTapGuard.installFeedInterceptor(this, param.getClassLoader()));
        installSubsystem("native double tap guard",
                () -> DoubleTapGuard.installPlatformListeners(this));
        installSubsystem("hidden control touch",
                () -> ImmersiveTouchGuard.install(this, param.getClassLoader()));
        installSubsystem("instrumentation lifecycle", this::hookInstrumentationLifecycle);
        installSubsystem(
                "Douyin activity lifecycle",
                () -> hookDouyinActivityLifecycle(param.getClassLoader())
        );
        installSubsystem(
                "feed content tracker",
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
                "player tracker",
                () -> PlayerHooks.install(this, param.getClassLoader())
        );
        installSubsystem(
                "video quality guard",
                () -> {
                    SharedPreferences preferences = safeRemotePrefs(
                            com.zz.douyin.FilterPreferences.NAME
                    );
                    QualityHooks.install(this, param.getClassLoader(), preferences);
                }
        );
        installSubsystem(
                "flux component removal",
                () -> {
                    SharedPreferences preferences = safeRemotePrefs(
                            com.zz.douyin.FilterPreferences.NAME
                    );
                    FluxComponentHook.install(this, param.getClassLoader(), preferences);
                }
        );
        installSubsystem(
                "comment media download",
                () -> {
                    SharedPreferences preferences = safeRemotePrefs(
                            com.zz.douyin.FilterPreferences.NAME
                    );
                    CommentHook.install(this, param.getClassLoader(), preferences);
                }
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
                "spark renew",
                () -> {
                    // 只传 module：远程偏好在 onPackageReady 阶段可能是 null，
                    // 交给 SparkRunner 在真正要用的时候现取
                    SparkRunner.install(this, param.getClassLoader());
                }
        );
        flushHookDiag();
        log(Log.INFO, TAG, "hook installation finished for " + param.getPackageName());
    }

    private void installSubsystem(String name, HookInstaller installer) {
        try {
            installer.install();
            log(Log.INFO, TAG, "hook subsystem installed: " + name);
            appendHookDiag(name, "ok");
        } catch (Throwable error) {
            log(Log.ERROR, TAG, "hook subsystem failed: " + name, error);
            /* 失败原因必须落到远程偏好，不能只进 logcat。
             *
             * 用户看不到 logcat（那要走 adb），而 hook 跑在抖音进程里、App 的日志页
             * 也收不到它。所以之前「续火花没生效」这件事，从 App 侧看永远是空白 ——
             * 连「哪个子系统失败、失败在哪一行」都拿不到。
             */
            appendHookDiag(name, "fail: " + error);
        }
        flushHookDiag();
    }

    /** 诊断缓冲。只在 onPackageReady 这段同步代码里用，不需要考虑并发。 */
    private final StringBuilder hookDiagBuffer = new StringBuilder();

    /** 「有 Activity 恢复过」只往诊断里记一次。 */
    private volatile boolean resumedLogged;

    /**
     * 取远程偏好，任何失败都只记录、不抛出。
     *
     * libxposed API 102 的官方契约是 @NonNull + 「框架内嵌时抛
     * UnsupportedOperationException」。以前这里直接调 getRemotePreferences，
     * 一旦框架抛异常，onPackageReady 整个中断，**一个 hook 都装不上**。
     * 现在失败就退化成 null（各子系统按默认值跑），并把状态写进诊断，
     * 让「配置通道到底通不通」能被看见。
     */
    private SharedPreferences safeRemotePrefs(String name) {
        try {
            SharedPreferences prefs = getRemotePreferences(name);
            appendHookDiag("remotePrefs[" + name + "]", prefs == null ? "null" : "ok");
            return prefs;
        } catch (Throwable error) {
            appendHookDiag("remotePrefs[" + name + "]", "throw: " + error);
            log(Log.WARN, TAG, "远程偏好不可用: " + name, error);
            return null;
        }
    }

    private void beginHookDiag() {
        hookDiagBuffer.setLength(0);
        String process = "?";
        try {
            // API 28+ 才有静态方法；抖音 minSdk 26，拿不到就算了
            process = android.app.Application.getProcessName();
        } catch (Throwable ignored) {
        }
        appendHookDiag("boot", "模块已加载 pid=" + android.os.Process.myPid()
                + " 进程=" + process);
        try {
            long props = getFrameworkProperties();
            appendHookDiag("framework", getFrameworkName() + " " + getFrameworkVersion()
                    + " api=" + getApiVersion()
                    + " props=" + props
                    + " capRemote=" + ((props & io.github.libxposed.api.XposedInterface.PROP_CAP_REMOTE) != 0L));
        } catch (Throwable error) {
            appendHookDiag("framework", "读取失败: " + error);
        }
        flushHookDiag();
    }

    private void appendHookDiag(String name, String value) {
        hookDiagBuffer.append(name).append(" = ").append(value).append('\n');
    }

    /**
     * 把诊断广播给 App。
     *
     * hook 侧的远程偏好是**只读**的（libxposed API 102 官方契约：
     * 「those are read-only in hooked apps」），诊断写不进远程偏好 ——
     * 这正是前几版「模块自检永远空白」的直接原因。改走和会话快照同一条
     * 广播通道（那条已验证可用）。
     *
     * onPackageReady 阶段可能还拿不到 Context，这时诊断留在 buffer 里，
     * 下一次 flush（每个子系统结束、以及每次 Activity onResume）再试。
     */
    private void flushHookDiag() {
        if (hookDiagBuffer.length() == 0) {
            return;
        }
        android.content.Context context = currentContext();
        if (context == null) {
            log(Log.WARN, TAG, "还没有 Context，诊断暂存 "
                    + hookDiagBuffer.length() + " 字符待补发");
            return;
        }
        try {
            com.zz.douyin.SparkEvents.publishDiag(
                    context, hookDiagBuffer.toString(), null);
        } catch (Throwable ignored) {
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

    @FunctionalInterface
    private interface HookInstaller {
        void install() throws Throwable;
    }

    private void hookActivityTouch() throws NoSuchMethodException {
        Method dispatchTouchEvent = Activity.class.getDeclaredMethod(
                "dispatchTouchEvent", MotionEvent.class
        );
        hook(dispatchTouchEvent)
                .setId("douyin-immersive-activity-touch")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Activity activity = (Activity) chain.getThisObject();
                    MotionEvent event = (MotionEvent) chain.getArgs().get(0);
                    ImmersiveUi.beforeActivityTouch(activity, event);
                    Object result = chain.proceed();
                    ImmersiveUi.onActivityTouch(activity, event);
                    return result;
                });
    }

    private void hookActivityLifecycle() throws NoSuchMethodException {
        Method onResume = Activity.class.getDeclaredMethod("onResume");
        hook(onResume)
                .setId("douyin-immersive-activity-resume")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    Activity activity = (Activity) chain.getThisObject();
                    ImmersiveUi.onActivityResumed(activity);
                    /* 续火花借这条 hook 触发，不自己再 hook 一遍 onResume ——
                     * 同一方法重复 hook 会静默失效，整个子系统等于没装。
                     * 单独 try/catch：续火花出问题不能连累沉浸式 UI。
                     */
                    try {
                        SparkRunner.onActivityResumed(activity);
                    } catch (Throwable t) {
                        log(Log.WARN, TAG, "spark onResume failed", t);
                    }
                    /* 补发诊断：onPackageReady 阶段常常还拿不到 Context，
                     * 那时候的诊断一直躺在 buffer 里。等 Activity 恢复时进程已经完全
                     * 起来，这里用 Activity 自己的 Context 再发一次就能落地。
                     *
                     * 「恢复过」这一行只记一次：每次 onResume 都往 buffer 里追加的话，
                     * 长时间使用会把诊断撑到几百行。
                     */
                    if (!resumedLogged) {
                        resumedLogged = true;
                        hookDiagBuffer.append("resumed = 至少有一个 Activity 恢复过\n");
                    }
                    try {
                        com.zz.douyin.SparkEvents.publishDiag(
                                activity.getApplicationContext(),
                                hookDiagBuffer.toString(), null);
                    } catch (Throwable ignored) {
                    }
                    return result;
                });

        Method onPause = Activity.class.getDeclaredMethod("onPause");
        hook(onPause)
                .setId("douyin-immersive-activity-pause")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    ImmersiveUi.onActivityPaused((Activity) chain.getThisObject());
                    return chain.proceed();
                });
    }

    private void hookInstrumentationLifecycle() throws NoSuchMethodException {
        Method callResume = Instrumentation.class.getDeclaredMethod(
                "callActivityOnResume", Activity.class
        );
        hook(callResume)
                .setId("douyin-immersive-instrumentation-resume")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    ImmersiveUi.onActivityResumed((Activity) chain.getArgs().get(0));
                    return result;
                });

        Method callPause = Instrumentation.class.getDeclaredMethod(
                "callActivityOnPause", Activity.class
        );
        hook(callPause)
                .setId("douyin-immersive-instrumentation-pause")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    ImmersiveUi.onActivityPaused((Activity) chain.getArgs().get(0));
                    return chain.proceed();
                });
    }

    private void hookDouyinActivityLifecycle(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> splashActivity = Class.forName(
                "com.ss.android.ugc.aweme.splash.SplashActivity", false, loader
        );

        Method onCreate = splashActivity.getDeclaredMethod(
                "onCreate", android.os.Bundle.class
        );
        hook(onCreate)
                .setId("douyin-immersive-splash-create")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    ImmersiveUi.onActivityResumed((Activity) chain.getThisObject());
                    return result;
                });

        Method onResume = splashActivity.getDeclaredMethod("onResume");
        hook(onResume)
                .setId("douyin-immersive-splash-resume")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    ImmersiveUi.onActivityResumed((Activity) chain.getThisObject());
                    return result;
                });

        Method onStop = splashActivity.getDeclaredMethod("onStop");
        hook(onStop)
                .setId("douyin-immersive-splash-stop")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    ImmersiveUi.onActivityPaused((Activity) chain.getThisObject());
                    return chain.proceed();
                });
    }
}
