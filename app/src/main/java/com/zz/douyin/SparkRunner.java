package com.zz.douyin;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.HashSet;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;


/**
 * 续火花的规则执行层。
 *
 * ## 一轮都做了什么
 *
 * ```
 * 1. 读配置（一份快照，整轮共用，避免中途规则变了）
 * 2. 拉会话 → 解析火花状态 → 发快照广播（让 App 先看到真实状态）
 * 3. 按规则选人（固定不发 > 固定发 > 规则命中）
 * 4. 逐个渲染文案、发送、间隔等待
 * 5. 连续失败达上限就熔断中止（不硬撑，免得把号搞进风控）
 * 6. 发结果广播
 * ```
 *
 * ## 触发方式
 *
 * **自动**：hook `Activity.onResume`，满足「开关开 + 今天没跑过 + 在允许时段」就后台跑一轮。
 * 抖音一打开就顺带续完，用户不需要任何额外操作 —— 这是这个功能最合理的形态，
 * 因为续火花本质上要求「今天打开过抖音」。
 *
 * **手动**：App 侧点「立即执行」时，通过 {@link #runNow} 直接触发（不受时段限制）。
 *
 * ## 并发与安全
 *
 * - {@link #RUNNING} 保证同一时刻只有一轮在跑。执行中再次触发直接返回，不排队。
 * - 整轮在独立线程执行，绝不占用 Activity 生命周期回调的线程。
 * - 每个会话的失败都单独吞掉并计数，不会因为一个会话异常中断整轮。
 * - 连续失败达 maxFailures 立即中止 —— 宁可少续几个，不要在被限流的情况下
 *   继续猛发（那是把账号往风控里推）。
 */
public final class SparkRunner {

    private static final String TAG = "DouyinSpark";

    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);

    private static volatile Context appContext;
    private static volatile ClassLoader hostLoader;
    /** 模块实例。用来随时重新取远程偏好 —— 不能只在 install 那一刻取一次。 */
    private static volatile io.github.libxposed.api.XposedModule xposedModule;

    private static volatile SharedPreferences modulePrefs;

    /**
     * 远程偏好当前能不能拿到。
     *
     * 每次状态变化都写一条日志 —— 「hook 侧到底有没有拿到远程偏好」这件事必须能被看见，
     * 否则一旦拿不到就只剩一片空白，谁也说不清是链路断了还是没跑到。
     */
    private static volatile String prefsStatus = "unknown";

    /**
     * 已处理过的请求时间戳（内存）。
     *
     * hook 侧远程偏好是**只读**的（libxposed API 102 官方契约），App 写的请求
     * 标记消费不掉（remove 是空操作），所以「同一个请求只执行一次」只能靠
     * 进程内存去重。抖音进程重启后，5 分钟有效期内的旧请求可能再执行一次 ——
     * 这个代价远小于「每次 onResume 都把同一批人重发一遍」。
     */
    private static volatile long handledForceRunAt = 0L;
    private static volatile long handledRefreshAt = 0L;

    /** 今天自动跑过了没有（内存账本，原因同上）。 */
    private static volatile String lastAutoRunDay = "";

    /**
     * 这一轮消费掉的手动请求时间戳（0 = 不是手动触发）。
     *
     * 随结果广播回 App：App 侧只清「自己消费掉的那一个」请求标记，
     * 不会把用户在这一轮执行期间新点的请求一起清掉。
     * 同一时刻只有一轮在跑（RUNNING 守卫），所以一个静态字段够用。
     */
    private static volatile long lastConsumedForceAt = 0L;

    /** 读不到会话时的最大重试次数。 */
    private static final int MAX_READ_ATTEMPTS = 3;

    /**
     * 每次重试前等多久（毫秒）。
     *
     * 递增而不是固定间隔：IM 模块的初始化往往要几秒到几十秒（取决于用户
     * 多快点到消息页），等太短等于白试，等太久用户以为功能卡死。
     */
    private static final long[] READ_RETRY_DELAYS_MS = {5_000L, 15_000L, 45_000L};

    /** 距上次自动检查的最小间隔（毫秒）。避免用户频繁切页时反复拉会话列表。 */
    private static final long AUTO_CHECK_INTERVAL_MS = 60_000L;

    private static volatile long lastAutoCheckAt = 0L;

    /** 读取链路自检的节流时间。它要跑五层反射 + 拷一次会话列表，不宜每次切页都做。 */
    private static final long CHAIN_LOG_INTERVAL_MS = 30_000L;

    private static volatile long lastChainLogAt = 0L;

    /** 带节流地把读取链路每一环写一遍日志。 */
    private static void maybeLogChain() {
        long now = System.currentTimeMillis();
        if (now - lastChainLogAt < CHAIN_LOG_INTERVAL_MS) {
            return;
        }
        lastChainLogAt = now;
        ClassLoader loader = hostLoader;
        if (loader == null) {
            HookLog.w(TAG, "读取链路自检跳过：ClassLoader 为空");
            return;
        }
        SparkImBridge.logChain(loader);
        // 昵称链路单独一条：它和会话读取是两回事，断了只表现为「名字变成数字」
        SparkUserBridge.logChain(loader);
    }

    private SparkRunner() {
    }

    /**
     * 装子系统。由 DouyinModule 在 onPackageReady 里调用。
     *
     * 只做「记住 ClassLoader 和偏好 + 写一次初始日志」，不 hook 任何方法 ——
     * 触发点由模块主体的 onResume hook 回调（见 onActivityResumed 的说明）。
     *
     * @param loader 宿主 ClassLoader
     */
    public static void install(io.github.libxposed.api.XposedModule module,
                               ClassLoader loader) {
        if (!INSTALLED.compareAndSet(false, true)) {
            return;
        }
        hostLoader = loader;
        xposedModule = module;
        // 真正读之前一律走 sparkPrefs() 现取；这里只探一次，把状态记进日志
        sparkPrefs();

        /* 装完立刻把读取链路走一遍。
         *
         * 这是「hook 确实活过」的唯一证据。之前只在真正跑一轮时才做，而那一轮
         * 要同时满足总开关 + 「打开抖音时自动续」+ 允许时段 —— 条件不满足时
         * App 那边只能看到一片空白，完全分不清「模块没生效」和「生效了但读不到数据」。
         *
         * 注意 onPackageReady 阶段还没有 Context，日志由 HookLog 暂存，
         * 等第一次 onResume 时补发。
         */
        SparkImBridge.logChain(loader);
        lastChainLogAt = System.currentTimeMillis();

        HookLog.i(TAG, "续火花子系统已就绪");

    /*
     * 触发点故意**不**在这里 hook Activity.onResume。
     *
     * DouyinModule 的 hookActivityLifecycle 已经 hook 了同一个方法
     * （setId "douyin-immersive-activity-resume"）。libxposed 对同一方法重复 hook
     * 会静默失效 —— 不抛异常、不报错，那个子系统看起来装上了，interceptor 却
     * 永远不会被调用。表现就是「设置页什么都没有、日志一片空白」，因为
     * 连 install 之后的日志都跑不到。
     *
     * 所以改成由主体那条 onResume hook 回调进来：一条 hook、两处消费。
     */
    }

    /**
     * 续火花自己那组偏好。每次现取，不缓存 null。
     *
     * 官方 API 102 的契约是 @NonNull + 「框架内嵌时抛 UnsupportedOperationException」，
     * 但实现未必守约：拿不到就是拿不到，而且**不会报任何错**（各处的读取都带默认值）。
     * 所以这里把结果记进 {@link #prefsStatus} 并写日志，让「到底拿到没有」能被看见。
     */
    private static SharedPreferences sparkPrefs() {
        SharedPreferences cached = modulePrefs;
        if (cached != null) {
            return cached;
        }
        io.github.libxposed.api.XposedModule m = xposedModule;
        if (m == null) {
            setPrefsStatus("no-module");
            return null;
        }
        try {
            SharedPreferences fresh = m.getRemotePreferences(SparkPreferences.NAME);
            setPrefsStatus(fresh == null ? "null" : "ok");
            if (fresh != null) {
                modulePrefs = fresh;
            }
            return fresh;
        } catch (Throwable t) {
            setPrefsStatus("throw: " + t);
            return null;
        }
    }

    /** 状态变化才写日志，否则每次 onResume 都会刷一条没信息量的重复行。 */
    private static void setPrefsStatus(String status) {
        String previous = prefsStatus;
        prefsStatus = status;
        if (!status.equals(previous)) {
            HookLog.i(TAG, "远程偏好[" + SparkPreferences.NAME + "] 状态: "
                    + previous + " → " + status);
        }
    }

    /**
     * 由 DouyinModule 的 onResume hook 回调进来。
     *
     * 每次 Activity 恢复都走这里：先接上日志通道并刷新读取链路（节流 30 秒），
     * 再看要不要执行。链路日志放在前面是刻意的 —— 即使开关全关、一次都不执行，
     * 用户在日志页也能看到「此刻能不能读到会话」，而不是只剩一片空白。
     */
    public static void onActivityResumed(Activity activity) {
        if (activity == null) {
            return;
        }
        try {
            appContext = activity.getApplicationContext();
            HookLog.init(appContext);
            maybeLogChain();
            maybeAutoRun();
        } catch (Throwable t) {
            HookLog.e(TAG, "onResume 检查失败", t);
        }
    }

    /**
     * 自动触发检查。
     *
     * 三条同时满足才跑：开关开、今天没跑过、在允许时段。
     * 另外加一条 60 秒节流 —— 用户在一次使用里会切很多次页面。
     */
    private static void maybeAutoRun() {
        long now = System.currentTimeMillis();
        SharedPreferences prefs = sparkPrefs();

        /* 手动触发优先于一切自动条件。
         *
         * 用户在 App 里点「立即续一次」，写入的是一个带时效的请求标记；
         * 拉到前台后 hook 看到它就跑一轮。这条路绕过了「今天跑过」和
         * 「允许时段」—— 用户已经明确表达「就是现在」，不该再被规则挡回去。
         *
         * 也不受下面的 60 秒节流限制：手动触发是显式动作，每一次点击都该有回应。
         *
         * 去重靠内存：远程偏好只读，App 写的标记 hook 消费不掉（remove 是空操作），
         * 所以同一个时间戳只认一次。
         */
        long forceAt = SparkPreferences.readForceRunAt(prefs);
        boolean forced = SparkPreferences.isFreshRequest(forceAt)
                && forceAt > handledForceRunAt;

        long refreshAt = SparkPreferences.readRefreshAt(prefs);
        boolean refreshOnly = SparkPreferences.isFreshRequest(refreshAt)
                && refreshAt > handledRefreshAt;

        /* 「只刷新」不受开关限制，也不节流。
         *
         * 它不发任何消息，只是让 hook 去读一遍会话再把快照交回来 —— 用户点
         * 「刷新状态」就是想知道「现在能不能读到、读到什么」，如果这时候因为
         * 某个开关没开就什么都不做，点了等于没点。
         */
        if (refreshOnly) {
            handledRefreshAt = refreshAt;
            lastConsumedForceAt = 0L;
            HookLog.i(TAG, "收到「只刷新」请求 at=" + refreshAt + "，开始读取会话（不发消息）");
            dispatchRefresh();
            return;
        }

        /* 用户手选的名单优先级最高。
         *
         * 手选不受开关、时段、节流限制 —— 用户在列表上一个个勾完再点按钮，
         * 那一刻的意思就是「现在，就这些人」。
         *
         * 名单本身消费不掉（只读），所以和手动触发共用同一个时间戳去重：
         * App 写名单时同时写了 force_run_at。
         */
        List<String> selected = SparkPreferences.readSelectedIds(prefs);
        if (!selected.isEmpty() && forced) {
            handledForceRunAt = forceAt;
            lastConsumedForceAt = forceAt;
            HookLog.i(TAG, "收到手选名单请求 at=" + forceAt + "，共 " + selected.size() + " 个会话");
            dispatchSelected(SparkPreferences.read(prefs), selected);
            return;
        }

        if (!forced && now - lastAutoCheckAt < AUTO_CHECK_INTERVAL_MS) {
            return;
        }
        lastAutoCheckAt = now;

        SparkPreferences.Config config = SparkPreferences.read(prefs);
        if (!config.enabled) {
            // 开关关着时把手动请求标记为已处理，否则它会一直滞留到过期
            if (forced) {
                handledForceRunAt = forceAt;
                HookLog.w(TAG, "收到手动请求但续火花总开关是关的，本次不执行（请求已作废）");
            }
            return;
        }

        if (forced) {
            handledForceRunAt = forceAt;
            lastConsumedForceAt = forceAt;
            HookLog.i(TAG, "收到「立即续一次」请求 at=" + forceAt);
            // auto=false：手动补一次之后，当天的自动触发仍然应该发生
            dispatch(config, false);
            return;
        }

        // 以下都是自动触发的条件。每一条不满足都写日志：
        // 「为什么今天没自动续」是用户最常问、而以前完全看不到答案的问题。
        if (!config.autoRun) {
            HookLog.i(TAG, "自动续未开启，本次不执行");
            return;
        }
        String today = todayKey();
        if (today.equals(lastAutoRunDay)) {
            HookLog.i(TAG, "今天（" + today + "）已经自动跑过，本次不执行");
            return;
        }
        Calendar cal = Calendar.getInstance();
        int minuteOfDay = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
        if (!config.inSendWindow(minuteOfDay)) {
            HookLog.i(TAG, "当前 " + (minuteOfDay / 60) + ":" + (minuteOfDay % 60)
                    + " 不在允许时段 " + (config.windowStartMin / 60) + ":" + (config.windowStartMin % 60)
                    + "-" + (config.windowEndMin / 60) + ":" + (config.windowEndMin % 60) + "，本次不执行");
            return;
        }
        lastConsumedForceAt = 0L;
        HookLog.i(TAG, "满足自动触发条件（开关开 + 今天未跑 + 时段内），开始一轮");
        dispatch(config, true);
    }

    /**
     * 手动立即执行。供 App 侧「立即续一次」按钮使用。
     *
     * @return 是否成功启动（正在跑或条件不满足时返回 false）
     */
    public static boolean runNow() {
        SparkPreferences.Config config = SparkPreferences.read(sparkPrefs());
        if (!config.enabled) {
            HookLog.w(TAG, "runNow 被调用但总开关是关的");
            return false;
        }
        lastConsumedForceAt = 0L;
        return dispatch(config, false);
    }

    /**
     * 起一个后台线程跑一轮。
     *
     * @param auto true 表示自动触发（成功后要记「今天跑过了」）；false 是手动，
     *             不写账本，否则用户手动跑一次之后当天的自动触发就被跳过了
     */
    private static boolean dispatch(final SparkPreferences.Config config, final boolean auto) {
        final Context ctx = appContext;
        final ClassLoader loader = hostLoader;
        if (ctx == null || loader == null) {
            HookLog.w(TAG, "起不了这一轮：上下文或 ClassLoader 还没就绪"
                    + "（ctx=" + (ctx != null) + " loader=" + (loader != null) + "）");
            return false;
        }
        if (!RUNNING.compareAndSet(false, true)) {
            HookLog.i(TAG, "已有一轮在执行，本次跳过");
            return false;
        }
        HookLog.i(TAG, "开始一轮（" + (auto ? "自动" : "手动") + "）");
        Thread worker = new Thread(() -> {
            try {
                execute(ctx, loader, config, auto, false, null);
            } catch (Throwable t) {
                HookLog.e(TAG, "执行失败", t);
            } finally {
                RUNNING.set(false);
            }
        }, "douyin-spark-runner");
        worker.setDaemon(true);
        worker.start();
        return true;
    }

    /**
     * 只刷新：读一遍会话、发快照、回报命中数，不发任何消息。
     *
     * 和「立即续一次」走同一条读取链路（含重试与诊断），区别只在发送前返回。
     * 这样「刷新状态」看到的会话列表和真正续的时候完全一致 —— 如果两条链路
     * 各自读一遍，用户会遇到「刷新看到 5 个待续，点续却发了 3 条」这种差异。
     */
    private static void dispatchRefresh() {
        final Context ctx = appContext;
        final ClassLoader loader = hostLoader;
        if (ctx == null || loader == null) {
            HookLog.w(TAG, "刷新起不来：上下文或 ClassLoader 还没就绪"
                    + "（ctx=" + (ctx != null) + " loader=" + (loader != null) + "）");
            return;
        }
        if (!RUNNING.compareAndSet(false, true)) {
            HookLog.i(TAG, "已有一轮在执行，本次刷新跳过");
            return;
        }
        Thread worker = new Thread(() -> {
            try {
                execute(ctx, loader, SparkPreferences.read(sparkPrefs()), false, true, null);
            } catch (Throwable t) {
                HookLog.e(TAG, "刷新失败", t);
            } finally {
                RUNNING.set(false);
            }
        }, "douyin-spark-refresh");
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * 按用户手选的名单执行一轮。
     *
     * 和自动轮的区别：不写「今日已跑」账本（用户手点的一次不该顶掉当天的自动续），
     * 也不受开关和时段限制。
     */
    private static void dispatchSelected(final SparkPreferences.Config config,
                                         final List<String> selected) {
        final Context ctx = appContext;
        final ClassLoader loader = hostLoader;
        if (ctx == null || loader == null) {
            HookLog.w(TAG, "手选起不来：上下文或 ClassLoader 还没就绪"
                    + "（ctx=" + (ctx != null) + " loader=" + (loader != null) + "）");
            return;
        }
        if (!RUNNING.compareAndSet(false, true)) {
            HookLog.i(TAG, "已有一轮在执行，本次手选跳过");
            return;
        }
        Thread worker = new Thread(() -> {
            try {
                execute(ctx, loader, config, false, false, selected);
            } catch (Throwable t) {
                HookLog.e(TAG, "手选执行失败", t);
            } finally {
                RUNNING.set(false);
            }
        }, "douyin-spark-selected");
        worker.setDaemon(true);
        worker.start();
    }

    /** 真正的一轮执行。 */
    private static void execute(
            Context ctx,
            ClassLoader loader,
            SparkPreferences.Config config,
            boolean auto,
            boolean refreshOnly,
            List<String> selected) {

        // 这一轮消费掉的手动请求时间戳，随结果广播回 App（见 lastConsumedForceAt）
        final long consumedForceAt = lastConsumedForceAt;

        /* ── 1. 快照（带重试）──
         *
         * 抖音的 IM 模块不是一打开 App 就就绪的：要等它拉起会话列表（用户进「消息」页
         * 是最典型的触发）。而我在 onResume 就检查，那时候读到的往往是空。
         *
         * 所以读不到就等一会儿再读，而不是当场判定「没数据」。三次重试总计约 65 秒，
         * 覆盖用户「打开抖音 → 划两下 → 点开消息」这段最常见的动作。
         *
         * 每次尝试前都把读取链路每一环写一遍日志：万一三次都失败，用户在日志页能看到
         * 卡在第几环（未登录 / SDK 类找不到 / client 为空 / model 为空 / 列表为空），
         * 而不是只看到一片空白。
         */
        String snapshotJson = "";
        List<Session> sessions = new ArrayList<>();
        for (int attempt = 0; attempt <= MAX_READ_ATTEMPTS; attempt++) {
            HookLog.i(TAG, "第 " + (attempt + 1) + "/" + (MAX_READ_ATTEMPTS + 1) + " 次读取会话");
            SparkImBridge.logChain(loader);
            snapshotJson = SparkImBridge.buildSnapshot(loader);
            sessions = parseSnapshot(snapshotJson);
            HookLog.i(TAG, "本次读到会话 " + sessions.size() + " 个");
            if (!sessions.isEmpty()) {
                break;
            }
            if (attempt < MAX_READ_ATTEMPTS) {
                HookLog.i(TAG, "读取为空，等 " + (READ_RETRY_DELAYS_MS[attempt] / 1000) + " 秒后重试");
                try {
                    Thread.sleep(READ_RETRY_DELAYS_MS[attempt]);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    HookLog.w(TAG, "重试等待被中断，本轮终止");
                    break;
                }
            }
        }

        SparkEvents.publishSnapshot(ctx, snapshotJson);

        if (sessions.isEmpty()) {
            // 三次都读不到：不发结果广播 —— App 上显示「扫描 0 个」会让用户以为
            // 规则没生效，实际是没读到数据。原因看上面每一条链路日志。
            HookLog.w(TAG, "重试 " + (MAX_READ_ATTEMPTS + 1) + " 次后仍无会话，本轮不执行（原因见上面的读取链路日志）");
            return;
        }

        // ── 2. 选人 ──
        // 用户手选过就只发他勾的；没选过才按规则挑
        boolean handPicked = selected != null && !selected.isEmpty();
        List<Session> candidates = handPicked
                ? pickSelected(sessions, selected)
                : pick(sessions, config);
        HookLog.i(TAG, "扫描 " + sessions.size() + "，命中 " + candidates.size()
                + (handPicked ? "（手选）" : "（规则）"));

        if (refreshOnly) {
            /* 只读不发。
             *
             * 快照已经发回去了，这里再回一个「扫到多少、命中多少」，让 App 上
             * 能显示「读到 N 个会话、其中 M 个待续」。用户点「刷新状态」要的就是
             * 这个信息 —— 顺便还验证了规则有没有按预期命中，而一条消息都不发。
             *
             * 用专门的 publishRefreshResult：结果里带 refresh 标记，
             * App 收到后不会清掉用户刚写进去的一次性请求。
             */
            SparkEvents.publishRefreshResult(ctx, sessions.size(), candidates.size());
            HookLog.i(TAG, "刷新完成：会话 " + sessions.size() + "，命中 " + candidates.size() + "（未发送）");
            return;
        }

        if (candidates.isEmpty()) {
            HookLog.i(TAG, "没有命中任何会话，本轮不发消息");
            SparkEvents.publishResult(
                    ctx, sessions.size(), 0, 0, 0, false, "", consumedForceAt);
            if (auto) {
                lastAutoRunDay = todayKey();
            }
            return;
        }

        // ── 3. 逐个发送 ──
        int sent = 0;
        int failed = 0;
        int consecutiveFailures = 0;
        boolean aborted = false;
        JSONArray detail = new JSONArray();

        for (int i = 0; i < candidates.size(); i++) {
            Session session = candidates.get(i);
            String text = render(config.template, session);
            HookLog.i(TAG, "发送 " + (i + 1) + "/" + candidates.size() + " → " + session.name
                    + "（会话 " + session.id + "，文案 " + text.length() + " 字）");

            SparkSender.Result result = SparkSender.sendText(
                    loader, session.id, text, config.sendTimeoutSec);

            JSONObject row = new JSONObject();
            try {
                row.put("id", session.id);
                row.put("n", session.name);
                row.put("ok", result.ok);
                if (!result.ok) {
                    row.put("e", result.error);
                }
            } catch (Throwable ignored) {
            }
            detail.put(row);

            if (result.ok) {
                sent++;
                consecutiveFailures = 0;
                HookLog.i(TAG, "发送成功 → " + session.name);
            } else {
                failed++;
                consecutiveFailures++;
                HookLog.w(TAG, "发送失败 " + session.name + ": " + result.error);
                if (consecutiveFailures >= config.maxFailures) {
                    aborted = true;
                    HookLog.w(TAG, "连续失败 " + consecutiveFailures + " 次，熔断中止本轮");
                    break;
                }
            }

            // 最后一条不需要等间隔
            if (i < candidates.size() - 1) {
                sleepRandom(config.gapMinSec, config.gapMaxSec);
            }
        }

        // ── 4. 回报 ──
        SparkEvents.publishResult(
                ctx, sessions.size(), candidates.size(), sent, failed, aborted,
                detail.toString(), consumedForceAt);

        if (auto) {
            // 只有自动轮才记「今天跑过」。手动跑不记账：用户手动补一次之后
            // 当天的自动触发仍然应该发生。
            // 账本只能记在进程内存里 —— 远程偏好在 hook 侧只读，写不进去。
            lastAutoRunDay = todayKey();
        }

        HookLog.i(TAG, "本轮完成：成功 " + sent + "，失败 " + failed + (aborted ? "，已熔断" : ""));
    }

    /**
     * 选人。
     *
     * 优先级：固定不发 > 固定发 > 规则命中。
     *
     * 「固定发」是用户点名要续的，**无视状态和天数门槛** —— 用户既然点名了，
     * 说明他知道自己在做什么（比如某个会话火花已经断了但想重燃）。
     */
    /**
     * 按用户手选的名单挑人。
     *
     * 完全无视规则：不看状态门槛、不看群聊开关、也不看 forced_skip。
     * 用户在列表上明确点了这个人，就是他要发 —— 再被规则拦回去等于点了没反应。
     *
     * 顺带解决了一个体验问题：跨天后会话的 state 会变（比如从「待发」变成
     * 「无火花」），如果还按状态过滤，用户昨晚勾的人第二天可能一个都发不出去。
     */
    private static List<Session> pickSelected(List<Session> all, List<String> selected) {
        Set<String> wanted = new HashSet<>(selected);
        List<Session> out = new ArrayList<>();
        for (Session s : all) {
            if (wanted.contains(s.id)) {
                out.add(s);
            }
        }
        return out;
    }

    private static List<Session> pick(List<Session> all, SparkPreferences.Config config) {
        List<Session> out = new ArrayList<>();
        for (Session s : all) {
            if (config.forcedSkip.contains(s.id)) {
                continue;
            }
            if (config.forcedRenew.contains(s.id)) {
                out.add(s);
                continue;
            }
            if (s.isGroup && config.skipGroups) {
                continue;
            }
            int state = s.state;
            int days = s.days;
            if (state == 2 && config.renewState2 && days >= config.minDays) {
                out.add(s);
            } else if (state == 3 && config.renewState3 && days >= config.state3MinDays) {
                out.add(s);
            }
        }
        return out;
    }

    /**
     * 渲染文案。
     *
     * 只支持固定占位符，不跑脚本引擎（原项目用 Rhino，为这一个能力多背 1.2MB
     * 和一套沙箱不值得）。
     *
     * 支持的占位符：{nickname} {days} {date} {time} {state}
     * 不认识的占位符原样保留 —— 静默吞掉会让用户以为自己写错了还被忽略。
     */
    static String render(String template, Session session) {
        if (template == null) {
            return "";
        }
        Date now = new Date();
        String date = new SimpleDateFormat("M月d日", Locale.CHINA).format(now);
        String time = new SimpleDateFormat("HH:mm", Locale.CHINA).format(now);
        return template
                .replace("{nickname}", session.name == null ? "" : session.name)
                .replace("{days}", String.valueOf(session.days))
                .replace("{date}", date)
                .replace("{time}", time)
                .replace("{state}", session.stateText == null ? "" : session.stateText);
    }

    private static void sleepRandom(int minSec, int maxSec) {
        if (maxSec <= 0 && minSec <= 0) {
            return;
        }
        int lo = Math.max(0, Math.min(minSec, maxSec));
        int hi = Math.max(lo, maxSec);
        int span = hi - lo;
        long ms = (lo + (span > 0 ? (long) (Math.random() * (span + 1)) : 0)) * 1000L;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private static List<Session> parseSnapshot(String json) {
        List<Session> out = new ArrayList<>();
        if (json == null || json.isEmpty()) {
            return out;
        }
        try {
            JSONArray array = new JSONArray(json);
            for (int i = 0; i < array.length(); i++) {
                JSONObject o = array.optJSONObject(i);
                if (o == null) {
                    continue;
                }
                Session s = new Session();
                s.id = o.optString("id", "");
                s.name = o.optString("n", "");
                s.isGroup = o.optInt("g", 0) == 1;
                s.state = o.optInt("s", -1);
                s.days = o.optInt("d", 0);
                s.stateText = o.optString("t", "");
                s.lastMessageAt = o.optLong("lm", 0L);
                if (!s.id.isEmpty()) {
                    out.add(s);
                }
            }
        } catch (Throwable t) {
            HookLog.w(TAG, "快照 JSON 解析失败: " + t);
        }
        return out;
    }

    private static String todayKey() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(new Date());
    }

    /** 一轮执行用的会话模型（内部用，字段名可读性优先，不走广播缩写）。 */
    static final class Session {
        String id;
        String name;
        boolean isGroup;
        int state;
        int days;
        String stateText;
        long lastMessageAt;
    }
}
