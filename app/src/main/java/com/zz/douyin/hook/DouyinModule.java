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
        SharedPreferences modulePrefs = getRemotePreferences(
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
                    SharedPreferences preferences = getRemotePreferences(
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
                    SharedPreferences preferences = getRemotePreferences(
                            com.zz.douyin.FilterPreferences.NAME
                    );
                    QualityHooks.install(this, param.getClassLoader(), preferences);
                }
        );
        installSubsystem(
                "flux component removal",
                () -> {
                    SharedPreferences preferences = getRemotePreferences(
                            com.zz.douyin.FilterPreferences.NAME
                    );
                    FluxComponentHook.install(this, param.getClassLoader(), preferences);
                }
        );
        installSubsystem(
                "comment media download",
                () -> {
                    SharedPreferences preferences = getRemotePreferences(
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
        flushHookDiag();
    }

    private void appendHookDiag(String name, String value) {
        hookDiagBuffer.append(name).append(" = ").append(value).append('\n');
    }

    private void flushHookDiag() {
        if (hookDiagBuffer.length() == 0) {
            return;
        }
        try {
            SharedPreferences prefs = getRemotePreferences(
                    com.zz.douyin.FilterPreferences.NAME);
            if (prefs == null) {
                /* onPackageReady 阶段这个很可能返回 null —— 守护进程还没为这个进程
                 * 建好偏好存储。以前这里是 `return` 直接丢掉，于是整份诊断永久
                 * 消失，外面看到的永远是空白。
                 *
                 * 现在保留 buffer，下一次 flush 再试（每个子系统结束时都会 flush，
                 * 而且 onResume 时还会补一次）。
                 */
                log(Log.WARN, TAG, "远程偏好此刻不可用，诊断暂存 "
                        + hookDiagBuffer.length() + " 字符待补写");
                return;
            }
            prefs.edit()
                    .putString(com.zz.douyin.FilterPreferences.KEY_HOOK_DIAG,
                            hookDiagBuffer.toString())
                    .apply();
        } catch (Throwable ignored) {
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
                    /* 补写诊断：onPackageReady 阶段 remote prefs 常常还不可用，
                     * 那时候的诊断写不进去。等 Activity 恢复时进程已经完全起来，
                     * 这里再试一次就能落地。
                     */
                    hookDiagBuffer.append("resumed = 至少有一个 Activity 恢复过\n");
                    flushHookDiag();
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
