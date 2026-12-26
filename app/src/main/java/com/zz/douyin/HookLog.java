package com.zz.douyin;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * hook 侧唯一的日志入口。
 *
 * ## 为什么需要它
 *
 * hook 跑在抖音进程里，它打的日志进的是 logcat —— 那要走 adb 才能看到，手机上
 * 没有入口。所以「抖音那边到底发生了什么」这件事，从用户视角永远是空白。
 *
 * 这里做一件事：每条日志同时写 logcat（保留原有排查手段）并通过广播送到 App，
 * 由 {@link HookLogReceiver} 写进统一的日志仓库（来源标 HOOK）。
 *
 * ## 怎么保证不拖慢抖音主线程
 *
 * 调用方线程上只做四件纯内存的事：写一条 logcat、截断字符串、过一个限流计数、
 * 往有界队列里 {@code offer} 一条记录。**没有任何 IPC、没有任何反射、没有任何
 * 锁等待**。真正序列化 + 发广播全在一条守护线程上做。
 *
 * 具体约束：
 *
 * - **限流**：每 1 秒窗口最多转发 {@link #MAX_PER_WINDOW} 条。其中 I/D 最多占
 *   {@link #LOW_PRIORITY_BUDGET} 条，剩下的名额只有 W/E 能用 —— 出错时不会被
 *   一堆「正常」日志挤掉。超出的一律丢弃，并在下一个窗口开头补一条
 *   「限流丢弃 N 条」的汇总（W 级，拆分 I/D 与 W/E 构成；丢过 W/E 时
 *   汇总走 wMust 保底且不占窗口名额）。
 * - **开关关时**：I/D 在限流记账之前就短路，不占限流预算、不计入丢弃——
 *   否则关着开关刷的 I/D 会把 W/E 的名额和丢弃汇总一起污染。
 * - **截断**：单条消息最多 {@link #MAX_MSG_CHARS} 字符，tag 最多
 *   {@link #MAX_TAG_CHARS} 字符。
 * - **有界队列**：队列满直接丢（并计入汇总），绝不阻塞调用方。
 * - **合批**：一条广播最多带 {@link #BATCH_MAX} 条，最多等
 *   {@link #BATCH_WAIT_MS} 毫秒 —— 广播次数比日志条数少一个数量级。
 * - **没有 Context 时**：onPackageReady 阶段还没有 Context，这时的日志先攒在
 *   有界的暂存区里（{@link #PENDING_CAPACITY} 条），{@link #init} 拿到 Context
 *   后再灌进队列。
 *
 * 宁可丢日志，也绝不拖慢抖音 —— 用户在抖音里刷视频的手感比日志完整性重要得多。
 */
public final class HookLog {

    /** 广播 action。App 侧 {@link HookLogReceiver} 接。 */
    public static final String ACTION = "com.zz.douyin.HOOK_LOG";

    /** 广播里携带数据的 key：JSON 数组，元素 {"l","t","m","at"}。 */
    public static final String EXTRA_BATCH = "batch";

    /** 每秒最多转发多少条。 */
    private static final int MAX_PER_WINDOW = 20;

    /** 其中 I/D 最多占多少条。剩下 {@code MAX_PER_WINDOW - LOW_PRIORITY_BUDGET}
     *  个名额留给 W/E。 */
    private static final int LOW_PRIORITY_BUDGET = 12;

    private static final long WINDOW_MS = 1_000L;

    private static final int MAX_MSG_CHARS = 500;
    private static final int MAX_TAG_CHARS = 32;

    private static final int QUEUE_CAPACITY = 64;
    private static final int PENDING_CAPACITY = 100;
    private static final int BATCH_MAX = 10;
    private static final long BATCH_WAIT_MS = 200L;

    private static final Object LOCK = new Object();
    /** 开关复查间隔。用户改了开关最多 30 秒生效，不用它实时性。 */
    private static final long SWITCH_CHECK_MS = 30_000L;

    private static final ArrayBlockingQueue<Entry> QUEUE = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private static final Deque<Entry> PENDING = new ArrayDeque<>();

    private static volatile Context appContext;

    /**
     * 是否转发日志到 App。默认 false —— 普通用户不需要，开着只会持续产生无用数据。
     *
     * 这个值在调用方线程上被读（enqueue 第一行），所以必须是 volatile 且读取零成本：
     * 关了就连队都不入，不占队列、不占广播、不占 CPU。
     */
    private static volatile boolean forwardEnabled;

    /** content_filter 那组偏好 —— hook 唯一能读到的、App 也能写的那份。 */
    private static volatile SharedPreferences modulePrefs;

    private static volatile long lastSwitchCheckAt;
    private static volatile boolean workerStarted;

    // 限流账本，只在 LOCK 内读写
    private static long windowStart = 0L;
    private static int forwarded = 0;
    private static int lowForwarded = 0;
    /** 限流/队列丢弃按级别拆分：丢 W/E 是分诊事故，丢 I/D 只是噪音被裁。 */
    private static int droppedLow = 0;
    private static int droppedHigh = 0;

    /** 调用方须已持有 LOCK。 */
    private static void countDropped(char level) {
        if (level == 'W' || level == 'E') {
            droppedHigh++;
        } else {
            droppedLow++;
        }
    }

    private HookLog() {
    }

    /**
     * 告诉日志通道当前进程里的 Context。
     *
     * 由 {@link SparkRunner#onActivityResumed} 在第一次拿到 Context 时调用；
     * 之前攒在暂存区里的日志这时才真正送得出去。
     */
    /**
     * 把 App 那组远程偏好交进来，用于读日志开关。
     *
     * 不传 prefs 的话 forwardEnabled 永远是 false（默认关），日志一条都不会转发 ——
     * 这是有意的 fail-closed：宁可没日志，也不要在用户不知情时持续产生数据。
     */
    public static void setPrefs(SharedPreferences prefs) {
        modulePrefs = prefs;
        refreshSwitch(true);
    }

    /**
     * content_filter 那组远程偏好（可能为 null = 配置通道未通）。
     * 下载命名/相册名等 hook 侧要读的 App 设置也存在这一组，
     * 由 DouyinModule 在装 hook 前经 setPrefs 交进来。
     */
    public static SharedPreferences prefs() {
        return modulePrefs;
    }

    /**
     * 重新读开关。调用方线程不用它，只在 enqueue 前的低频路径和 init 时调。
     *
     * @param force true 表示忽略 30 秒节流立即读
     */
    private static void refreshSwitch(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - lastSwitchCheckAt < SWITCH_CHECK_MS) {
            return;
        }
        lastSwitchCheckAt = now;
        SharedPreferences prefs = modulePrefs;
        if (prefs == null) {
            forwardEnabled = false;
            return;
        }
        try {
            forwardEnabled = prefs.getBoolean(
                    com.zz.douyin.FilterPreferences.KEY_LOG_ENABLED, false);
        } catch (Throwable t) {
            forwardEnabled = false;
        }
    }

    public static void init(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        if (app == null) {
            app = context;
        }
        appContext = app;
        // 入口失效事件队列借同一 Context 补发（无 Context 时攒着）
        EntryFailureEvents.attach(app);
        refreshSwitch(false);
        startWorker();
        List<Entry> stash;
        synchronized (LOCK) {
            if (PENDING.isEmpty()) {
                return;
            }
            stash = new ArrayList<>(PENDING);
            PENDING.clear();
        }
        for (Entry entry : stash) {
            // 灌队列失败也要计数：暂存区有 100 条、队列只有 64，
            // 启动日志溢出的部分以前无声消失，连丢弃汇总都看不到。
            if (!QUEUE.offer(entry)) {
                synchronized (LOCK) {
                    countDropped(entry.level);
                }
            }
        }
    }

    public static void d(String tag, String msg) {
        write('D', tag, msg);
    }

    public static void i(String tag, String msg) {
        write('I', tag, msg);
    }

    public static void w(String tag, String msg) {
        write('W', tag, msg);
    }

    /**
     * 保底送达的 W 级：绕过每秒限流。
     *
     * 只给「丢了就没法分诊」的汇总行用（如昵称四级全失败）——诊断 dump
     * 一刷屏，关键行被限流丢掉，下一轮真机日志就白拿了。调用方必须
     * 自己节流，别拿它当普通日志刷。
     */
    public static void wMust(String tag, String msg) {
        write('W', tag, msg, true);
    }

    public static void e(String tag, String msg) {
        write('E', tag, msg);
    }

    /** 带异常：只取异常的 toString，堆栈留给 logcat（广播里带堆栈太占带宽）。 */
    public static void e(String tag, String msg, Throwable error) {
        write('E', tag, msg + " ← " + error);
    }

    private static void write(char level, String tag, String msg) {
        write(level, tag, msg, false);
    }

    private static void write(char level, String tag, String msg, boolean must) {
        if (tag == null) {
            tag = "hook";
        }
        if (msg == null) {
            msg = "";
        }
        // logcat 不限流：它是本地环形缓冲，代价极低，而且 adb 排查时需要完整
        switch (level) {
            case 'D':
                Log.d(tag, msg);
                break;
            case 'W':
                Log.w(tag, msg);
                break;
            case 'E':
                Log.e(tag, msg);
                break;
            default:
                Log.i(tag, msg);
                break;
        }

        // 开关复查（内部 30 秒节流）：用户在 App 改了开关，抖音不重启也能生效。
        // 此前只在 setPrefs/init 读一次，改开关后详细日志一直不转发。
        refreshSwitch(false);
        boolean high = level == 'W' || level == 'E';
        // 开关关时 I/D 不转发（见 enqueue），那就更不该占限流预算：
        // 在记账前短路。窗口汇总仍要照常发出，所以短路只跳过本条记账，
        // 不跳过下面的窗口滚动与汇总生成。
        boolean suppressedLow = !forwardEnabled && !high && !must;
        Entry entry = null;
        Entry summary = null;
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            if (now - windowStart >= WINDOW_MS) {
                windowStart = now;
                forwarded = 0;
                lowForwarded = 0;
                if (droppedHigh == 0) {
                    // 只丢 I/D 是噪音被裁，不发汇总行（源头收敛优先，
                    // 汇总本身也是刷屏）；计数清零不带进下一窗口。
                    droppedLow = 0;
                }
                if (droppedHigh > 0) {
                    // 汇总拆分构成：只丢 I/D 是噪音被裁，丢过 W/E 是分诊
                    // 事故——后者汇总走 wMust 保底（不占窗口名额），
                    // 前者占一个名额即可。
                    summary = new Entry('W', "hooklog",
                            "限流丢弃 " + (droppedLow + droppedHigh) + " 条（I/D "
                                    + droppedLow + "，W/E " + droppedHigh
                                    + "；每秒上限 " + MAX_PER_WINDOW
                                    + " 条，I/D 最多 " + LOW_PRIORITY_BUDGET + " 条）",
                            now);
                    forwarded = 0;
                    droppedLow = 0;
                    droppedHigh = 0;
                }
            }
            if (suppressedLow) {
                // 不占预算、不计丢弃：开关关着时这条本来就不转发。
            } else if (must || (forwarded < MAX_PER_WINDOW
                    && (high || lowForwarded < LOW_PRIORITY_BUDGET))) {
                forwarded++;
                if (!high) {
                    lowForwarded++;
                }
                entry = new Entry(level, clip(tag, MAX_TAG_CHARS),
                        clip(msg, MAX_MSG_CHARS), now);
            } else {
                countDropped(level);
            }
        }

        if (summary != null) {
            enqueue(summary);
        }
        if (entry != null) {
            enqueue(entry);
        }
    }

    /** 非阻塞入队。队列满就丢，丢的条数算进下一个窗口的汇总。 */
    private static void enqueue(Entry entry) {
        /* 开关只控详细日志（I/D）。**警告和错误始终转发**。
         *
         * 理由：日志默认关是为了不给普通用户产生大量数据，但「出问题时一条都
         * 没有」等于把排查能力一起关掉了 —— 用户就得先开开关、再重现一遍。
         * W/E 本来量就少（正常使用几乎不产生），而且正是排查要用的。
         */
        // level 是 char（'D'/'I'/'W'/'E'），不能跟 Log.WARN（int 5）比大小 ——
        // 按 ASCII 比的话 'D'=68 也大于 5，判断会整个失效。显式判字符。
        if (!forwardEnabled && entry.level != 'W' && entry.level != 'E') {
            return;
        }
        if (appContext == null) {
            synchronized (LOCK) {
                if (PENDING.size() >= PENDING_CAPACITY) {
                    Entry evicted = PENDING.pollFirst();
                    if (evicted != null) {
                        countDropped(evicted.level);
                    }
                }
                PENDING.addLast(entry);
            }
            return;
        }
        startWorker();
        if (!QUEUE.offer(entry)) {
            synchronized (LOCK) {
                countDropped(entry.level);
            }
        }
    }

    private static void startWorker() {
        if (workerStarted) {
            return;
        }
        synchronized (LOCK) {
            if (workerStarted) {
                return;
            }
            workerStarted = true;
        }
        Thread worker = new Thread(HookLog::drainLoop, "douyin-hook-log");
        worker.setDaemon(true);
        worker.start();
    }

    private static void drainLoop() {
        List<Entry> batch = new ArrayList<>(BATCH_MAX);
        while (true) {
            try {
                Entry first = QUEUE.take();
                batch.clear();
                batch.add(first);
                long deadline = System.currentTimeMillis() + BATCH_WAIT_MS;
                while (batch.size() < BATCH_MAX) {
                    long wait = deadline - System.currentTimeMillis();
                    if (wait <= 0L) {
                        break;
                    }
                    Entry next = QUEUE.poll(wait, TimeUnit.MILLISECONDS);
                    if (next == null) {
                        break;
                    }
                    batch.add(next);
                }
                flush(batch);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (Throwable ignored) {
                // 日志通道自己绝不能把宿主搞崩
            }
        }
    }

    private static void flush(List<Entry> batch) {
        Context context = appContext;
        if (context == null) {
            // 理论上 init 之后才起 worker，这里只是防御
            synchronized (LOCK) {
                for (Entry entry : batch) {
                    if (PENDING.size() >= PENDING_CAPACITY) {
                        Entry evicted = PENDING.pollFirst();
                        if (evicted != null) {
                            countDropped(evicted.level);
                        }
                    }
                    PENDING.addLast(entry);
                }
            }
            return;
        }
        String json;
        try {
            JSONArray array = new JSONArray();
            for (Entry entry : batch) {
                JSONObject object = new JSONObject();
                object.put("l", String.valueOf(entry.level));
                object.put("t", entry.tag);
                object.put("m", entry.msg);
                object.put("at", entry.at);
                array.put(object);
            }
            json = array.toString();
        } catch (Throwable error) {
            Log.w("hooklog", "hook 日志批次序列化失败", error);
            return;
        }
        // 可靠送达优先：ContentProvider 同步 IPC，insert 返回非空才算送达；
        // 广播无回执、后台限制下静默丢弃（真机已出现下载日志整批不到达），
        // 只在 Provider 失败时兜底。
        if (sendViaProvider(context, json)) {
            return;
        }
        SparkEvents.send(context, ACTION, intent -> intent.putExtra(EXTRA_BATCH, json));
    }

    /** 经 DiagLogProvider 入库；返回 true 表示 App 侧已确认接收。 */
    private static boolean sendViaProvider(Context context, String json) {
        try {
            Uri uri = Uri.parse("content://"
                    + com.knightlsy.douyin.BuildConfig.APPLICATION_ID
                    + ".diaglog/batch");
            ContentValues values = new ContentValues();
            values.put(EXTRA_BATCH, json);
            return context.getContentResolver().insert(uri, values) != null;
        } catch (Throwable error) {
            Log.w("hooklog", "日志 Provider 送达失败，退回广播: " + error);
            return false;
        }
    }

    private static String clip(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    /** 一条待转发的日志。字段都是已经截断过的。 */
    private static final class Entry {
        final char level;
        final String tag;
        final String msg;
        final long at;

        Entry(char level, String tag, String msg, long at) {
            this.level = level;
            this.tag = tag;
            this.msg = msg;
            this.at = at;
        }
    }
}
