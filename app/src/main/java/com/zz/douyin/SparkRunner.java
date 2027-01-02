package com.zz.douyin;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Properties;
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
 * **手动**：App 侧点「立即执行」时，通过手动请求标记触发（不受时段限制）。
 *
 * ## 并发与安全
 *
 * - {@link #RUNNING} 保证同一时刻只有一轮在跑。执行中自动触发直接跳过，手动/手选/刷新进持久化队列等当前轮结束，绝不静默丢弃、绝不互相覆盖（合并策略见 {@link #enqueueLocked}）。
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
     * 已处理过的请求时间戳。
     *
     * hook 侧远程偏好是**只读**的（libxposed API 102 官方契约），App 写的请求
     * 标记消费不掉（remove 是空操作），所以「同一个请求只执行一次」靠这份账本去重。
     *
     * 账本必须落盘（宿主私有目录，见 {@link #persistLedger}）：只放进程内存的话，
     * 抖音进程在 5 分钟有效期内被杀重启，同一个请求会被再执行一次 ——
     * 也就是给同一批人发两条私信。内存字段只是落盘账本的缓存。
     */
    private static volatile long handledForceRunAt = 0L;
    private static volatile long handledRefreshAt = 0L;

    /** 今天自动跑过了没有（与上面同一份落盘账本）。 */
    private static volatile String lastAutoRunDay = "";

    /** 账本是否已从磁盘恢复过。恢复前不许做任何去重判断。 */
    private static volatile boolean ledgerLoaded = false;

    private static final String LEDGER_FILE = "douxianren-spark-ledger.properties";

    /**
     * 逐会话发送账本（与请求账本同一文件、send. 前缀）：发送前 SENDING
     * 同步落盘，回调 SENT/FAILED，无回调/崩溃恢复 UNKNOWN 不自动重发，
     * 手动触发可放行 UNKNOWN 一次。见 {@link SparkSendLedger}。
     */
    private static SparkSendLedger sendLedger = new SparkSendLedger();

    /**
     * 队列 + 账本 + RUNNING 状态转移共用一把锁。
     *
     * 三者必须原子地一起变：入队与「标记已处理」要同一次落盘，
     * 出队与「开始执行」之间不能让新请求插队抢跑。拆成两把锁只会
     * 引入锁序问题，这里统一一把（synchronized 可重入，嵌套调用安全）。
     */
    private static final Object QUEUE_LOCK = new Object();

    /**
     * 被当前轮次挡住、排队等后续轮次的手动请求（FIFO，发送类优先于刷新）。
     *
     * 队列与去重账本写在同一个文件里、每一次变更都同步落盘：
     * 以前是内存单槽 + 先写账本后执行，进程在排队期间被杀、或新请求
     * 覆盖旧请求，请求就丢了而账本却记着「已处理」，永远不会补发。
     * 现在进程死后重启能从账本文件恢复队列继续执行（太旧的丢弃，
     * 见 {@link #QUEUE_RESTORE_TTL_MS}）；执行开始前先出队落盘，
     * 执行中途被杀也不会重启重发 —— 宁可漏发，绝不重复发送。
     *
     * 访问必须持有 {@link #QUEUE_LOCK}。
     */
    private static final List<PendingRun> pendingQueue = new ArrayList<>();

    /** 队列上限。用户连点也到不了这个数；满了就拒绝接受（不写账本，下次 onResume 重试）。 */
    private static final int MAX_PENDING = 8;

    /**
     * 恢复队列时请求的最大年龄。排队期间进程被杀、用户隔天才打开抖音，
     * 昨天的手选不该在今天毫无征兆地发出去；30 分钟内的恢复执行
     * 符合「点了就该发」的预期。进程存活期间排队不受此限
     * （长轮次本身就可能排队超过 30 分钟）。
     */
    private static final long QUEUE_RESTORE_TTL_MS = 30 * 60_000L;

    /** 自动轮全失败/熔断后的重试退避，避免每 60 秒切页就重跑一轮猛发。 */
    private static final long AUTO_FAIL_BACKOFF_MS = 30 * 60_000L;
    private static volatile long lastAutoFailAt = 0L;

    /** 跨零点/进时段的补检查（Handler 延时回调，不起常驻线程）。 */
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final Runnable WINDOW_RECHECK = () -> {
        try {
            maybeAutoRun();
        } catch (Throwable t) {
            HookLog.e(TAG, "时段补检查失败", t);
        }
    };
    private static volatile boolean windowRecheckScheduled = false;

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
            HookLog.i(TAG, "读取链路自检跳过：ClassLoader 为空");
            return;
        }
        SparkImBridge.logChain(loader);
        // 昵称链路单独一条：它和会话读取是两回事，断了只表现为「名字变成数字」
        SparkUserBridge.logChain(loader);
    }

    /**
     * 一份被排队的手动请求。config 在真正执行时现读，避免用过期规则。
     *
     * 字段可变：同类请求合并时原地更新（保住排队位置），见 {@link #enqueueLocked}。
     */
    private static final class PendingRun {
        boolean refreshOnly;
        List<String> selected; // 非空 = 手选名单；null = 按规则
        long forceAt;
        long refreshAt;
        long enqueuedAt;

        PendingRun(boolean refreshOnly, List<String> selected, long forceAt, long refreshAt) {
            this.refreshOnly = refreshOnly;
            this.selected = selected;
            this.forceAt = forceAt;
            this.refreshAt = refreshAt;
            this.enqueuedAt = System.currentTimeMillis();
        }

        /** 落盘用的类型标记。 */
        String kind() {
            if (refreshOnly) {
                return "refresh";
            }
            return selected != null && !selected.isEmpty() ? "selected" : "run";
        }
    }

    /**
     * 从宿主私有目录恢复去重账本 + 待执行队列。只恢复一次，取内存与磁盘的较大值，
     * 避免恢复时机晚于某次标记时把新标记盖掉。
     *
     * 队列里太旧的请求（入队超过 {@link #QUEUE_RESTORE_TTL_MS}）直接丢弃并写日志：
     * 那是上一个进程没来得及执行的请求，隔太久再发已经不是用户当时的意图。
     * 丢弃后立即回写账本文件，免得下次重启又恢复一遍。
     */
    private static void loadLedger(Context ctx) {
        if (ledgerLoaded || ctx == null) {
            return;
        }
        synchronized (QUEUE_LOCK) {
            if (ledgerLoaded) {
                return;
            }
            ledgerLoaded = true;
            try {
                File file = new File(ctx.getFilesDir(), LEDGER_FILE);
                if (!file.isFile()) {
                    return;
                }
                Properties props = new Properties();
                try (FileInputStream in = new FileInputStream(file)) {
                    props.load(in);
                }
                handledForceRunAt = Math.max(handledForceRunAt,
                        parseLong(props.getProperty("handledForceRunAt")));
                handledRefreshAt = Math.max(handledRefreshAt,
                        parseLong(props.getProperty("handledRefreshAt")));
                String day = props.getProperty("lastAutoRunDay", "");
                if (day != null && day.compareTo(lastAutoRunDay) > 0) {
                    lastAutoRunDay = day;
                }
                int restored = 0;
                int droppedStale = 0;
                if (pendingQueue.isEmpty()) {
                    long now = System.currentTimeMillis();
                    int count = (int) parseLong(props.getProperty("queueSize"));
                    for (int i = 0; i < count && i < MAX_PENDING; i++) {
                        String prefix = "q" + i + ".";
                        String kind = props.getProperty(prefix + "kind", "");
                        PendingRun entry = new PendingRun(
                                "refresh".equals(kind),
                                "selected".equals(kind)
                                        ? splitCsv(props.getProperty(prefix + "selected", ""))
                                        : null,
                                parseLong(props.getProperty(prefix + "forceAt")),
                                parseLong(props.getProperty(prefix + "refreshAt")));
                        entry.enqueuedAt = parseLong(props.getProperty(prefix + "enqueuedAt"));
                        // 手选名单读出来是空的说明账本损坏：丢弃，绝不能退化成按规则全发
                        boolean brokenSelected = "selected".equals(kind)
                                && (entry.selected == null || entry.selected.isEmpty());
                        if (brokenSelected || entry.enqueuedAt <= 0L
                                || now - entry.enqueuedAt > QUEUE_RESTORE_TTL_MS) {
                            droppedStale++;
                            continue;
                        }
                        pendingQueue.add(entry);
                        restored++;
                    }
                }
                sendLedger = SparkSendLedger.readFrom(props, "send.");
                int recoveredUnknown = sendLedger.recoverSendingToUnknown(
                        System.currentTimeMillis());
                if (recoveredUnknown > 0) {
                    HookLog.w(TAG, "续火花发送账本恢复：" + recoveredUnknown
                            + " 条上次发送无回调，已记 UNKNOWN 不自动重发"
                            + "（手动触发可放行一次）");
                }
                HookLog.i(TAG, "续火花账本已恢复：forceAt=" + handledForceRunAt
                        + " autoDay=" + lastAutoRunDay
                        + " 恢复排队请求=" + restored
                        + " 发送账本=" + sendLedger.size() + " 条"
                        + (droppedStale > 0 ? " 丢弃过期排队请求=" + droppedStale : ""));
                if (droppedStale > 0 || recoveredUnknown > 0) {
                    persistLedger();
                }
            } catch (Throwable t) {
                // 账本读不出来就退回内存去重，不能因此把子系统拖挂
                HookLog.w(TAG, "续火花账本恢复失败，退回内存去重: " + t);
            }
        }
    }

    private static List<String> splitCsv(String raw) {
        List<String> out = new ArrayList<>();
        if (raw != null && !raw.isEmpty()) {
            for (String part : raw.split(",")) {
                String s = part.trim();
                if (!s.isEmpty()) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    /**
     * 账本 + 队列落盘。文件只有几行，同步写（先写临时文件再改名，防写一半被杀）。
     * 必须在请求被接受/排队/出队的当下调用 —— 晚一秒进程被杀，
     * 重启就会重发（账本没记）或丢请求（队列没记）。
     */
    /** @return 是否落盘成功；发送前 SENDING 落盘失败必须放弃发送。 */
    private static boolean persistLedger() {
        Context ctx = appContext;
        if (ctx == null) {
            return false;
        }
        synchronized (QUEUE_LOCK) {
            try {
                Properties props = new Properties();
                props.setProperty("handledForceRunAt", String.valueOf(handledForceRunAt));
                props.setProperty("handledRefreshAt", String.valueOf(handledRefreshAt));
                props.setProperty("lastAutoRunDay", lastAutoRunDay == null ? "" : lastAutoRunDay);
                props.setProperty("queueSize", String.valueOf(pendingQueue.size()));
                for (int i = 0; i < pendingQueue.size(); i++) {
                    PendingRun entry = pendingQueue.get(i);
                    String prefix = "q" + i + ".";
                    props.setProperty(prefix + "kind", entry.kind());
                    props.setProperty(prefix + "forceAt", String.valueOf(entry.forceAt));
                    props.setProperty(prefix + "refreshAt", String.valueOf(entry.refreshAt));
                    props.setProperty(prefix + "enqueuedAt", String.valueOf(entry.enqueuedAt));
                    if (entry.selected != null && !entry.selected.isEmpty()) {
                        StringBuilder sb = new StringBuilder();
                        for (String id : entry.selected) {
                            if (sb.length() > 0) {
                                sb.append(',');
                            }
                            sb.append(id);
                        }
                        props.setProperty(prefix + "selected", sb.toString());
                    }
                }
                sendLedger.writeTo(props, "send.");
                File dir = ctx.getFilesDir();
                File tmp = new File(dir, LEDGER_FILE + ".tmp");
                try (FileOutputStream out = new FileOutputStream(tmp)) {
                    props.store(out, "spark ledger");
                    out.flush();
                    out.getFD().sync();
                }
                File target = new File(dir, LEDGER_FILE);
                if (!tmp.renameTo(target)) {
                    // 改名失败就直接覆盖写，账本丢了比写一半更糟
                    try (FileOutputStream out = new FileOutputStream(target)) {
                        props.store(out, "spark ledger");
                        out.flush();
                        out.getFD().sync();
                    }
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
                return true;
            } catch (Throwable t) {
                HookLog.w(TAG, "续火花账本落盘失败（重启后可能重复执行）: " + t);
                return false;
            }
        }
    }

    private static long parseLong(String value) {
        try {
            return value == null ? 0L : Long.parseLong(value.trim());
        } catch (Throwable ignored) {
            return 0L;
        }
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
            loadLedger(appContext);
            maybeLogChain();
            // 先接上恢复的/遗留的排队请求（它们被接受得更早），
            // 再看新请求与自动触发；新手动请求会排在它们后面
            drainPending();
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
         * 去重靠落盘账本：远程偏好只读，App 写的标记 hook 消费不掉（remove 是空操作），
         * 同一个时间戳只认一次，进程重启也不重复执行。
         */
        long forceAt = SparkPreferences.readForceRunAt(prefs);
        boolean forced = SparkPreferences.isFreshRequest(forceAt)
                && forceAt > handledForceRunAt;

        long refreshAt = SparkPreferences.readRefreshAt(prefs);
        boolean refreshOnly = SparkPreferences.isFreshRequest(refreshAt)
                && refreshAt > handledRefreshAt;

        SparkPreferences.Config config = SparkPreferences.read(prefs);
        boolean handledManual = false;

        /* 发送类请求（手选 / 立即续一次）优先于「只刷新」。
         *
         * 以前刷新排在前面且处理完直接 return：两个请求同时新鲜时刷新先跑，
         * 手动请求要等下一次 onResume 才被看见，可能拖到过期。
         * 现在先处理发送、再处理刷新，刷新自然排在发送后面（队列里也一样，
         * 见 enqueueLocked 的插入规则），绝不抢跑新鲜的手动请求。
         *
         * 总开关是硬门：关时一切不发，手选也一样 —— 这才对得上 App 里
         * 总开关的标签。请求直接作废并写账本，否则会一直滞留到过期，
         * 期间用户打开开关它又会突然执行。
         *
         * 账本标记在 dispatch 内部、请求被接受（立即执行或入队落盘）的
         * 当下完成，调用方不再先标记后丢弃。
         */
        List<String> selected = SparkPreferences.readSelectedIds(prefs);
        if (forced && !selected.isEmpty()) {
            if (!config.enabled) {
                voidForceRequest(forceAt);
                HookLog.i(TAG, "收到手选名单请求但续火花总开关是关的，本次不发（请求已作废）");
            } else {
                HookLog.i(TAG, "收到手选名单请求 at=" + forceAt + "，共 " + selected.size()
                        + " 个会话（手选绕过群聊不续/不续名单，总开关除外）");
                if (!dispatchSelected(selected, forceAt)) {
                    HookLog.i(TAG, "手选请求未被接受（上下文未就绪或队列满），下次切页重试");
                }
            }
            handledManual = true;
        } else if (forced) {
            if (!config.enabled) {
                voidForceRequest(forceAt);
                HookLog.i(TAG, "收到手动请求但续火花总开关是关的，本次不执行（请求已作废）");
            } else {
                HookLog.i(TAG, "收到「立即续一次」请求 at=" + forceAt);
                // auto=false：手动补一次之后，当天的自动触发仍然应该发生
                if (!dispatch(config, false, forceAt)) {
                    HookLog.i(TAG, "手动请求未被接受（上下文未就绪或队列满），下次切页重试");
                }
            }
            handledManual = true;
        }

        /* 「只刷新」不受开关限制，也不节流。
         *
         * 它不发任何消息，只是让 hook 去读一遍会话再把快照交回来 —— 用户点
         * 「刷新状态」就是想知道「现在能不能读到、读到什么」，如果这时候因为
         * 某个开关没开就什么都不做，点了等于没点。
         * 但它排在发送请求之后：同批到达时先发后刷，刷到的还是发送后的新状态。
         */
        if (refreshOnly) {
            HookLog.i(TAG, "收到「只刷新」请求 at=" + refreshAt + "，读取会话（不发消息）");
            if (!dispatchRefresh(refreshAt)) {
                HookLog.i(TAG, "刷新请求未被接受（上下文未就绪或队列满），下次切页重试");
            }
            handledManual = true;
        }

        if (handledManual) {
            return;
        }

        if (now - lastAutoCheckAt < AUTO_CHECK_INTERVAL_MS) {
            return;
        }
        lastAutoCheckAt = now;

        if (!config.enabled) {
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
            // 用户可能一直停在前台跨零点：安排一次补检查，别等下次切页
            scheduleWindowRecheck(config);
            return;
        }
        if (now - lastAutoFailAt < AUTO_FAIL_BACKOFF_MS) {
            HookLog.i(TAG, "上一轮自动续全失败/熔断，退避中，本次不重试");
            return;
        }
        Calendar cal = Calendar.getInstance();
        int minuteOfDay = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
        if (!config.inSendWindow(minuteOfDay)) {
            HookLog.i(TAG, "当前 " + (minuteOfDay / 60) + ":" + (minuteOfDay % 60)
                    + " 不在允许时段 " + (config.windowStartMin / 60) + ":" + (config.windowStartMin % 60)
                    + "-" + (config.windowEndMin / 60) + ":" + (config.windowEndMin % 60) + "，本次不执行");
            // 时段外打开后一直停留、或跨零点不切页时，靠这次延时补检查进时段
            scheduleWindowRecheck(config);
            return;
        }
        HookLog.i(TAG, "满足自动触发条件（开关开 + 今天未跑 + 时段内），开始一轮");
        dispatch(config, true, 0L);
    }

    /**
     * 安排一次「进时段/跨天」的补检查。
     *
     * 自动触发原本只挂 onResume：时段外打开抖音后一直停在前台、或跨零点
     * 不切页，当天就漏续了。这里用主线程 Handler 延时到下一个时段起点
     * 再走一遍 maybeAutoRun（条件仍全部复查），不起常驻线程。
     * 延时封顶 6 小时，醒来发现还没到点会再排一次。
     */
    private static void scheduleWindowRecheck(SparkPreferences.Config config) {
        if (windowRecheckScheduled || config == null) {
            return;
        }
        try {
            Calendar cal = Calendar.getInstance();
            int minuteOfDay = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
            int waitMin;
            if (minuteOfDay < config.windowStartMin) {
                waitMin = config.windowStartMin - minuteOfDay;
            } else {
                // 已过今天的时段起点（含今天已跑过）：等到明天时段起点
                waitMin = 24 * 60 - minuteOfDay + config.windowStartMin;
            }
            long delayMs = Math.max(60_000L, Math.min(waitMin * 60_000L, 6 * 3600_000L));
            windowRecheckScheduled = true;
            MAIN_HANDLER.postDelayed(() -> {
                windowRecheckScheduled = false;
                WINDOW_RECHECK.run();
            }, delayMs);
            HookLog.i(TAG, "已安排时段补检查，" + (delayMs / 60_000L) + " 分钟后复查");
        } catch (Throwable t) {
            windowRecheckScheduled = false;
            HookLog.w(TAG, "安排时段补检查失败: " + t);
        }
    }


    /** 作废一个手动请求：写账本防它滞留后突然执行。 */
    private static void voidForceRequest(long forceAt) {
        synchronized (QUEUE_LOCK) {
            handledForceRunAt = Math.max(handledForceRunAt, forceAt);
            persistLedger();
        }
    }

    /**
     * 把请求放进队列（调用方必须持有 {@link #QUEUE_LOCK}）。合并策略明确如下，
     * 绝不覆盖丢失任何已接受的请求：
     *
     * - 同类合并：队列里已有「只刷新」→ 只更新时间戳（一次刷新就够，
     *   且排在发送后面刷到的状态更新）；已有「按规则续」→ 只更新时间戳
     *   （规则执行时现读，跑两轮只会给必续名单重复发）；已有「手选」→
     *   名单取并集。合并保住原排队位置。
     * - 不同类共存：手选与按规则续是两次不同的明确点击，各自成轮，FIFO。
     * - 发送优先于刷新：发送类请求插到队列中第一个刷新之前，
     *   刷新永远排队尾 —— 刷新不抢跑新鲜的手动请求。
     * - 队列满（{@link #MAX_PENDING}）且无可合并项 → 返回 false 拒绝接受，
     *   调用方不写账本，请求在有效期内下次 onResume 还会被重新看见。
     *
     * @return 是否已入队（或已合并）
     */
    private static boolean enqueueLocked(PendingRun entry) {
        for (PendingRun queued : pendingQueue) {
            if (!queued.kind().equals(entry.kind())) {
                continue;
            }
            // 同类合并：时间戳取新（结果广播要带最新的一次性标记），位置不变
            queued.forceAt = Math.max(queued.forceAt, entry.forceAt);
            queued.refreshAt = Math.max(queued.refreshAt, entry.refreshAt);
            if ("selected".equals(entry.kind())) {
                Set<String> union = new HashSet<>(queued.selected);
                for (String id : entry.selected) {
                    if (union.add(id)) {
                        queued.selected.add(id);
                    }
                }
                HookLog.i(TAG, "手选请求与排队中的手选合并，名单并集共 "
                        + queued.selected.size() + " 个会话");
            } else {
                HookLog.i(TAG, "同类请求已在排队，合并为一轮（" + entry.kind() + "）");
            }
            return true;
        }
        if (pendingQueue.size() >= MAX_PENDING) {
            HookLog.w(TAG, "排队请求已满（" + MAX_PENDING + "），本次请求不接受");
            return false;
        }
        if (entry.refreshOnly) {
            pendingQueue.add(entry);
        } else {
            int insertAt = pendingQueue.size();
            for (int i = 0; i < pendingQueue.size(); i++) {
                if (pendingQueue.get(i).refreshOnly) {
                    insertAt = i;
                    break;
                }
            }
            pendingQueue.add(insertAt, entry);
        }
        HookLog.i(TAG, "请求已入队（" + entry.kind() + "），队列共 "
                + pendingQueue.size() + " 个");
        return true;
    }

    /**
     * 接受一个手动请求：一律先入队落盘，再尝试出队执行。
     *
     * 不设「空闲就直接跑」的捷径：账本标记与入队在同一把锁内、同一份
     * 文件里落盘，且都在 worker 启动之前。进程在任何时刻被杀，重启后
     * 要么请求还在队列里等着执行，要么已经出队开始执行且账本记着
     * 已处理 —— 绝不会出现「账本记了但请求丢了」，也不会「执行了但
     * 账本没记、重启再发一遍」。配置在出队执行时现读。
     *
     * @return 是否已接受（已入队/合并）；false 时不写账本
     */
    private static boolean acceptManual(PendingRun entry) {
        if (appContext == null || hostLoader == null) {
            HookLog.i(TAG, "起不了这一轮：上下文或 ClassLoader 还没就绪");
            return false;
        }
        synchronized (QUEUE_LOCK) {
            if (!enqueueLocked(entry)) {
                return false;
            }
            // 接受当下就写账本（与队列同一次落盘），先于任何发送
            handledForceRunAt = Math.max(handledForceRunAt, entry.forceAt);
            handledRefreshAt = Math.max(handledRefreshAt, entry.refreshAt);
            persistLedger();
        }
        // 空闲就立刻接上队首（可能是刚入队的这个，也可能是更早排队的发送请求）
        drainPending();
        return true;
    }

    /**
     * 起一个后台线程跑一轮；已有一轮在跑时把手动请求排队，绝不静默丢弃。
     *
     * @param auto    true 表示自动触发（成功后要记「今天跑过了」）；false 是手动，
     *                不写「今日已跑」账本，否则用户手动跑一次之后当天的自动触发
     *                就被跳过了。自动轮撞上 RUNNING 或队列非空直接放弃即可
     *                （下次 onResume 还会检查），手动/手选/刷新是用户显式动作，
     *                必须排队等当前轮结束。
     * @param forceAt 这一轮消费掉的手动请求时间戳（0 = 不是手动触发），
     *                随结果广播回 App 清一次性标记
     * @return 是否已接受（立即执行或已排队）；false 时不写账本
     */
    private static boolean dispatch(final SparkPreferences.Config config,
                                    final boolean auto,
                                    final long forceAt) {
        if (!auto) {
            return acceptManual(new PendingRun(false, null, forceAt, 0L));
        }
        if (appContext == null || hostLoader == null) {
            HookLog.i(TAG, "起不了这一轮：上下文或 ClassLoader 还没就绪");
            return false;
        }
        synchronized (QUEUE_LOCK) {
            if (RUNNING.get() || !pendingQueue.isEmpty()) {
                HookLog.i(TAG, "已有一轮在执行或有手动请求排队，本次自动触发跳过");
                return false;
            }
            RUNNING.set(true);
        }
        HookLog.i(TAG, "开始一轮（自动）");
        startWorker(config, true, false, null, 0L, "douyin-spark-runner");
        return true;
    }

    /**
     * 只刷新：读一遍会话、发快照、回报命中数，不发任何消息。
     *
     * 和「立即续一次」走同一条读取链路（含重试与诊断），区别只在发送前返回。
     * 这样「刷新状态」看到的会话列表和真正续的时候完全一致 —— 如果两条链路
     * 各自读一遍，用户会遇到「刷新看到 5 个待续，点续却发了 3 条」这种差异。
     *
     * @return 是否已接受（立即执行或已排队）
     */
    private static boolean dispatchRefresh(long refreshAt) {
        return acceptManual(new PendingRun(true, null, 0L, refreshAt));
    }

    /**
     * 按用户手选的名单执行一轮。
     *
     * 和自动轮的区别：不写「今日已跑」账本（用户手点的一次不该顶掉当天的自动续），
     * 不受时段限制；但总开关关时不发（maybeAutoRun 入口与 execute 执行层双重把关）。
     * 群聊不续/不续名单对手选不生效，日志里如实标注（见 execute）。
     *
     * @return 是否已接受（立即执行或已排队）
     */
    private static boolean dispatchSelected(final List<String> selected, long forceAt) {
        return acceptManual(new PendingRun(false, new ArrayList<>(selected), forceAt, 0L));
    }

    /** 起 worker 线程；结束时先放 RUNNING，再接上排队的手动请求。 */
    private static void startWorker(final SparkPreferences.Config config,
                                    final boolean auto,
                                    final boolean refreshOnly,
                                    final List<String> selected,
                                    final long forceAt,
                                    String threadName) {
        final Context ctx = appContext;
        final ClassLoader loader = hostLoader;
        Thread worker = new Thread(() -> {
            try {
                execute(ctx, loader, config, auto, refreshOnly, selected, forceAt);
            } catch (Throwable t) {
                HookLog.e(TAG, "执行失败", t);
            } finally {
                synchronized (QUEUE_LOCK) {
                    RUNNING.set(false);
                }
                drainPending();
            }
        }, threadName);
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * 执行队首的排队请求（配置现读，不用排队那一刻的旧快照）。
     *
     * 出队与落盘在 worker 启动之前完成：执行中途进程被杀，重启后这个请求
     * 不在队列里、账本也记着已处理，不会重复发送。代价是出队后、真正发送前
     * 被杀会漏发这一轮 —— 防重复发送是红线，漏发可以手动再点。
     */
    private static void drainPending() {
        if (appContext == null || hostLoader == null) {
            return;
        }
        final PendingRun next;
        synchronized (QUEUE_LOCK) {
            if (RUNNING.get() || pendingQueue.isEmpty()) {
                return;
            }
            next = pendingQueue.remove(0);
            RUNNING.set(true);
            persistLedger();
        }
        try {
            HookLog.i(TAG, "执行排队中的请求（" + next.kind()
                    + " selected=" + (next.selected == null ? 0 : next.selected.size())
                    + " forceAt=" + next.forceAt + "）");
            startWorker(SparkPreferences.read(sparkPrefs()), false, next.refreshOnly,
                    next.selected, next.forceAt, "douyin-spark-" + next.kind());
        } catch (Throwable t) {
            HookLog.e(TAG, "排队请求执行失败", t);
            synchronized (QUEUE_LOCK) {
                RUNNING.set(false);
            }
            drainPending();
        }
    }

    /**
     * 带发送账本发一条：SENDING 同步落盘后才真正发送，终态再落盘。
     *
     * @return null 表示账本拦截（同日已发/UNKNOWN 未放行/SENDING 中），
     *         调用方记跳过不计失败；落盘失败返回 FAILED 且不发送
     */
    private static SparkSender.Result sendWithLedger(
            ClassLoader loader, Session session, String text,
            int timeoutSec, boolean manual, String day) {
        SparkSendLedger.Decision decision;
        synchronized (QUEUE_LOCK) {
            decision = sendLedger.beginSending(
                    day, session.id, manual, System.currentTimeMillis());
            if (decision == SparkSendLedger.Decision.ALLOW && !persistLedger()) {
                sendLedger.mark(day, session.id, SparkSendLedger.State.FAILED,
                        System.currentTimeMillis());
                HookLog.w(TAG, "发送账本 SENDING 落盘失败，放弃发送防重复 → " + session.name);
                return SparkSender.Result.failure("发送账本落盘失败，已放弃发送");
            }
        }
        if (decision != SparkSendLedger.Decision.ALLOW) {
            HookLog.i(TAG, "发送账本拦截 → " + session.name + "：" + decision
                    + (decision == SparkSendLedger.Decision.BLOCK_UNKNOWN
                            ? "（结果未知不自动重发，手动触发可放行一次）"
                            : decision == SparkSendLedger.Decision.BLOCK_SENT
                                    ? "（今天已发过）" : "（正在发送）"));
            return null;
        }
        SparkSender.Result result = SparkSender.sendText(
                loader, session.id, text, timeoutSec);
        SparkSendLedger.State state = result.outcome == SparkSender.Outcome.SENT
                ? SparkSendLedger.State.SENT
                : result.outcome == SparkSender.Outcome.UNKNOWN
                        ? SparkSendLedger.State.UNKNOWN
                        : SparkSendLedger.State.FAILED;
        synchronized (QUEUE_LOCK) {
            sendLedger.mark(day, session.id, state, System.currentTimeMillis());
            persistLedger();
        }
        HookLog.i(TAG, "发送账本 → " + session.name + "：" + state);
        return result;
    }

    /** 真正的一轮执行。 */
    private static void execute(
            Context ctx,
            ClassLoader loader,
            SparkPreferences.Config config,
            boolean auto,
            boolean refreshOnly,
            List<String> selected,
            long consumedForceAt) {

        // 记账用轮次开始时刻的日期：23:59 启动的长轮次串到次日时，
        // 不能把次日的自动轮也误标成已跑
        final String runStartDay = todayKey();

        /* 总开关硬门（执行层最后一道）。
         *
         * 入口处已经把关过，但请求可能排队很久、或从上一个进程恢复，
         * 期间用户把总开关关了 —— 关时一切不发，手选也一样。
         * 现读一份判断；远程偏好暂时读不到时退回本轮快照，
         * 不能因为一次读取抖动把已接受的请求作废。
         * 只刷新不受此限（不发消息）。
         */
        if (!refreshOnly) {
            SharedPreferences freshPrefs = sparkPrefs();
            boolean enabledNow = freshPrefs != null
                    ? SparkPreferences.read(freshPrefs).enabled
                    : config.enabled;
            if (!enabledNow) {
                HookLog.i(TAG, "总开关已关，本轮不发送（请求作废）");
                SparkEvents.publishResult(ctx, 0, 0, 0, 0, false, "", consumedForceAt);
                return;
            }
        }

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

        if (sessions.isEmpty()) {
            /* 三次都读不到：不发快照（空快照会把 App 里上一份好列表清空），
             * 但结果广播必须发 —— App 靠它清一次性请求标记，不发的话标记滞留，
             * 进程重启后旧请求会被再执行。扫描 0 的原因看上面的链路日志。
             * 自动轮读空不记「今天已跑」，退避后下次打开还能重试。 */
            HookLog.w(TAG, "重试 " + (MAX_READ_ATTEMPTS + 1) + " 次后仍无会话，本轮不执行（原因见上面的读取链路日志）");
            if (refreshOnly) {
                SparkEvents.publishRefreshResult(ctx, 0, 0);
            } else {
                SparkEvents.publishResult(ctx, 0, 0, 0, 0, false, "", consumedForceAt);
            }
            if (auto) {
                lastAutoFailAt = System.currentTimeMillis();
            }
            return;
        }

        SparkEvents.publishSnapshot(ctx, snapshotJson);

        // ── 2. 选人 ──
        // 用户手选过就只发他勾的；没选过才按规则挑
        boolean handPicked = selected != null && !selected.isEmpty();
        List<Session> candidates = handPicked
                ? pickSelected(sessions, selected)
                : pick(sessions, config);
        HookLog.i(TAG, "扫描 " + sessions.size() + "，命中 " + candidates.size()
                + (handPicked ? "（手选）" : "（规则）"));
        if (handPicked) {
            // 手选绕过群聊不续/不续名单是刻意的（逐个勾选即明确意图），
            // 但必须在日志里如实说出来，不能让用户以为规则对一切生效
            int groupCount = 0;
            int skipCount = 0;
            for (Session s : candidates) {
                if (s.isGroup && config.skipGroups) {
                    groupCount++;
                }
                if (config.forcedSkip.contains(s.id)) {
                    skipCount++;
                }
            }
            if (groupCount > 0) {
                HookLog.i(TAG, "手选中含 " + groupCount
                        + " 个群聊：群聊不续对手选不生效，按勾选发送");
            }
            if (skipCount > 0) {
                HookLog.i(TAG, "手选中含 " + skipCount
                        + " 个「不续」名单会话：手动勾选优先，按勾选发送");
            }
        }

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
                lastAutoRunDay = runStartDay;
                persistLedger();
            }
            return;
        }

        // ── 3. 逐个发送 ──
        int sent = 0;
        int failed = 0;
        int consecutiveFailures = 0;
        boolean aborted = false;
        JSONArray detail = new JSONArray();
        java.util.List<Session> failedSessions = new ArrayList<>();

        for (int i = 0; i < candidates.size(); i++) {
            Session session = candidates.get(i);
            String tpl = config.template;
            if (config.perSessionEnabled) {
                String own = config.sessionTemplates.get(session.id);
                if (own != null && !own.trim().isEmpty()) tpl = own;
            }
            String text = render(tpl, session);
            HookLog.i(TAG, "发送 " + (i + 1) + "/" + candidates.size() + " → " + session.name
                    + "（会话 " + session.id + "，文案 " + text.length() + " 字）");

            // 手动轮（手选/立即续一次）可放行 UNKNOWN 一次；自动轮绝不重发
            boolean manual = handPicked || consumedForceAt > 0;
            SparkSender.Result result = sendWithLedger(
                    loader, session, text, config.sendTimeoutSec, manual, runStartDay);
            if (result == null) {
                JSONObject skipRow = new JSONObject();
                try {
                    skipRow.put("id", session.id);
                    skipRow.put("n", session.name);
                    skipRow.put("ok", false);
                    skipRow.put("skip", "发送账本拦截（已发/结果未知）");
                } catch (Throwable ignored) {
                }
                detail.put(skipRow);
                continue;
            }

            JSONObject row = new JSONObject();
            try {
                row.put("id", session.id);
                row.put("n", session.name);
                row.put("ok", result.ok);
                row.put("state", result.outcome.name());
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
                // UNKNOWN 不进补发名单：可能已发出，重发就是重复发送
                if (result.outcome == SparkSender.Outcome.FAILED) {
                    failedSessions.add(session);
                } else {
                    HookLog.w(TAG, "结果未知不补发 → " + session.name
                            + "（手动触发可放行一次）");
                }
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
                sleepRandom(config.rulesEnabled ? config.gapMinSec : 20, config.rulesEnabled ? config.gapMaxSec : 60);
            }
        }

        // ── 3.5 补发重试（独立开关，默认关）：失败会话间隔后逐轮重试，
        // 成功即移出名单；进程被杀则本轮重试丢失，次日自动轮仍会覆盖。
        if (config.retryEnabled && !failedSessions.isEmpty()) {
            for (int round = 1; round <= config.retryRounds && !failedSessions.isEmpty(); round++) {
                HookLog.i(TAG, "补发重试第 " + round + "/" + config.retryRounds
                        + " 轮，等待 " + config.retryGapMin + " 分钟，待重试 "
                        + failedSessions.size() + " 个");
                try {
                    Thread.sleep(config.retryGapMin * 60_000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                java.util.List<Session> still = new ArrayList<>();
                for (Session session : failedSessions) {
                    String tpl = config.template;
                    if (config.perSessionEnabled) {
                        String own = config.sessionTemplates.get(session.id);
                        if (own != null && !own.trim().isEmpty()) tpl = own;
                    }
                    SparkSender.Result r = sendWithLedger(
                            loader, session, render(tpl, session),
                            config.sendTimeoutSec, false, runStartDay);
                    if (r == null) {
                        continue;
                    }
                    JSONObject row = new JSONObject();
                    try {
                        row.put("id", session.id);
                        row.put("n", session.name);
                        row.put("ok", r.ok);
                        row.put("state", r.outcome.name());
                        row.put("retry", round);
                        if (!r.ok) row.put("e", r.error);
                    } catch (Throwable ignored) {
                    }
                    detail.put(row);
                    if (r.ok) {
                        sent++;
                        failed--;
                        HookLog.i(TAG, "补发成功 → " + session.name);
                    } else if (r.outcome == SparkSender.Outcome.FAILED) {
                        still.add(session);
                        HookLog.w(TAG, "补发仍失败 " + session.name + ": " + r.error);
                    } else {
                        HookLog.w(TAG, "补发结果未知不继续重试 → " + session.name);
                    }
                    sleepRandom(config.rulesEnabled ? config.gapMinSec : 20,
                            config.rulesEnabled ? config.gapMaxSec : 60);
                }
                failedSessions = still;
            }
            if (failed == 0) aborted = false;
        }

        // 跳过明细（运行日志用）：非候选会话逐条记原因，只记有火花相关状态的，
        // 无火花会话量大且无意义，不记。
        if (config.runLogEnabled) {
            java.util.Set<String> candIds = new java.util.HashSet<>();
            for (Session s : candidates) candIds.add(s.id);
            for (Session s : sessions) {
                if (candIds.contains(s.id)) continue;
                String reason = null;
                if (config.forcedSkip.contains(s.id)) reason = "不续名单";
                else if (s.state == 1) reason = "已燃，无需续";
                else if (s.isGroup && (config.rulesEnabled ? config.skipGroups : true)
                        && (s.state == 2 || s.state == 3)) reason = "群聊不续";
                else if (config.rulesEnabled && s.state == 2 && !config.renewState2) reason = "规则未开待发";
                else if (config.rulesEnabled && s.state == 3 && !config.renewState3) reason = "规则未开待重燃";
                else if (config.rulesEnabled && s.state == 2 && s.days < config.minDays) reason = "未达待发门槛";
                else if (config.rulesEnabled && s.state == 3 && s.days < config.state3MinDays) reason = "未达待重燃门槛";
                if (reason == null) continue;
                JSONObject row = new JSONObject();
                try {
                    row.put("id", s.id);
                    row.put("n", s.name);
                    row.put("skip", reason);
                } catch (Throwable ignored) {
                }
                detail.put(row);
            }
        }

        // ── 4. 回报 ──
        SparkEvents.publishResult(
                ctx, sessions.size(), candidates.size(), sent, failed, aborted,
                detail.toString(), consumedForceAt);

        if (auto) {
            /* 只有自动轮才记「今天跑过」。手动跑不记账：用户手动补一次之后
             * 当天的自动触发仍然应该发生。
             *
             * 记账条件：至少发出一条、或一条都没失败 —— 全失败/熔断且零成功时
             * 不记账（退避 30 分钟后可重试），否则一次风控就把当天整轮吞了。
             * 只要发出过一条就必须记：forcedRenew 名单无视状态必发，
             * 重跑自动轮会给已发的人再发一遍。 */
            if (sent > 0 || failed == 0) {
                lastAutoRunDay = runStartDay;
                persistLedger();
            } else {
                lastAutoFailAt = System.currentTimeMillis();
                HookLog.w(TAG, "自动轮零成功（失败 " + failed + (aborted ? "，已熔断" : "")
                        + "），不记今日已跑，退避后可重试");
            }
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
     * 完全无视规则：不看状态门槛、不看群聊开关、也不看 forced_skip
     * （总开关除外，见 execute 的硬门；绕过情况在日志里如实标注）。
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
                // 必续是逐人明确指定，绕过群聊不续；日志如实标注
                if (s.isGroup && config.skipGroups) {
                    HookLog.i(TAG, "必续名单含群聊「" + s.name
                            + "」：群聊不续对必续不生效，按指定发送");
                }
                out.add(s);
                continue;
            }
            // 规则分级开关关：保持原有行为（待发/待重燃都续、无天数门槛、群聊不续）
            boolean skipGroups = config.rulesEnabled ? config.skipGroups : true;
            if (s.isGroup && skipGroups) {
                continue;
            }
            int state = s.state;
            int days = s.days;
            if (!config.rulesEnabled) {
                if (state == 2 || state == 3) out.add(s);
            } else if (state == 2 && config.renewState2 && days >= config.minDays) {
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
