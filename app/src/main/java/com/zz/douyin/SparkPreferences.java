package com.zz.douyin;

import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 续火花的配置读取层（hook 侧）。
 *
 * ## 配置存在哪
 *
 * 走 LSPosed 远程偏好，**独立一组**（{@link #NAME}），不和内容过滤混在一起。
 * App 侧通过 {@link XposedServiceBridge#prefs(String)} 写同一份，
 * hook 侧每次执行前重读 —— 用户在 App 里改完规则，下一轮就生效，不用重启抖音。
 *
 * ## hook 侧只能读，不能写
 *
 * libxposed API 102 的官方契约（XposedInterface#getRemotePreferences）：
 * 「Gets remote preferences stored in Xposed framework.
 *  **Note that those are read-only in hooked apps.**」
 *
 * 所以这个类里**一个 edit() 都不许有**：诊断、「今天跑过」的账本、请求的
 * 消费（remove）全部写不进去，写了也不会报错 —— 只会让功能静默失效。
 * hook → App 方向的数据一律走广播（{@link SparkEvents}）。
 *
 * ## 为什么每个读取方法都要给默认值
 *
 * 用户可能从来没打开过设置页。这时远程偏好是一份空 XML，所有 get 都会返回
 * 默认值。默认值的选择原则：**保守**。宁可少续几个，也不要在用户不知情的
 * 情况下大批量发私信。
 *
 * 具体体现：
 * - 总开关默认 false（不自己开）
 * - 自动续默认 false（必须用户主动开）
 * - 群聊默认不续（群里发消息影响面大）
 * - 连续失败 2 次就熔断（不硬撑）
 * - 允许时段默认 0-0（表示不限，但 UI 上会引导用户设一个）
 */
public final class SparkPreferences {

    private static final String TAG = "DouyinSpark";

    /** 独立偏好组。App 侧写同名组，两边才通。 */
    public static final String NAME = "spark";

    public static final String KEY_ENABLED = "enabled";
    public static final String KEY_AUTO_RUN = "auto_run";
    public static final String KEY_RENEW_STATE2 = "renew_state2";
    public static final String KEY_RENEW_STATE3 = "renew_state3";
    public static final String KEY_MIN_DAYS = "min_days";
    public static final String KEY_STATE3_MIN_DAYS = "state3_min_days";
    public static final String KEY_SKIP_GROUPS = "skip_groups";
    public static final String KEY_WINDOW_START_MIN = "window_start_min";
    public static final String KEY_WINDOW_END_MIN = "window_end_min";
    public static final String KEY_GAP_MIN_SEC = "gap_min_sec";
    public static final String KEY_GAP_MAX_SEC = "gap_max_sec";
    public static final String KEY_MAX_FAILURES = "max_failures";
    public static final String KEY_SEND_TIMEOUT_SEC = "send_timeout_sec";
    public static final String KEY_TEMPLATE = "template";
    public static final String KEY_FORCED_RENEW = "forced_renew";
    public static final String KEY_FORCED_SKIP = "forced_skip";
    public static final String KEY_BOARD_ENABLED = "board_enabled";
    public static final String KEY_WAKE_CHECK_ENABLED = "wake_check_enabled";
    public static final String KEY_PER_SESSION_ENABLED = "per_session_enabled";
    public static final String KEY_SESSION_TEMPLATES = "session_templates";
    public static final String KEY_RULES_ENABLED = "rules_enabled";
    public static final String KEY_RETRY_ENABLED = "retry_enabled";
    public static final String KEY_RETRY_ROUNDS = "retry_rounds";
    public static final String KEY_RETRY_GAP_MIN = "retry_gap_min";
    public static final String KEY_RUN_LOG_ENABLED = "run_log_enabled";
    public static final String KEY_TIMED_WAKE_ENABLED = "timed_wake_enabled";
    public static final String KEY_WAKE_MINUTE = "wake_minute";
    /**
     * 「今天自动跑过了」的账本。
     *
     * hook 侧写不进去（远程偏好只读），现在由 {@link SparkRunner} 记在进程内存里；
     * App 侧改为从执行流水（{@link SparkStore#readResults}）判断今天跑没跑过。
     * 这个键保留只为兼容旧版本。
     */
    public static final String KEY_LAST_RUN_DAY = "last_run_day";

    /**
     * 手动触发的请求时间戳。
     *
     * App 侧「立即续一次」写这个键，hook 侧读到比上次执行更新就强制跑一轮。
     *
     * 为什么不用广播：从本应用往抖音进程发广播要注册 exported receiver，
     * 而 exported 意味着任何第三方应用都能发同一条 action 触发续火花 ——
     * 那是把一个「会发私信的动作」暴露给了所有应用。远程偏好是 LSPosed
     * 托管的中立存储，只有本模块的 App 和 hook 两侧能写，没有这个口子。
     */
    public static final String KEY_FORCE_RUN_AT = "force_run_at";

    /**
     * 只刷新、不发送的请求时间戳。
     *
     * 「立即续一次」和「刷新状态」是两件事：前者会真的发私信，后者只想看看
     * 现在能读到什么。如果两者共用一个标记，用户点「刷新状态」时会意外把消息
     * 发出去 —— 那是最不能接受的一种 bug。
     */
    public static final String KEY_FORCE_REFRESH_AT = "force_refresh_at";

    /**
     * 用户手选的会话 ID 名单（逗号分隔）。
     *
     * 和 forced_renew 的区别：forced_renew 是**持久的**规则配置（「这个人以后每次都要续」），
     * 这个是**一次性的**执行指令（「这次就续这些人」）。
     *
     * 用户勾了谁就发谁：无视状态门槛、无视群聊限制、也无视 forced_skip ——
     * 他已经在列表上明确点了这个人，那就是他的意图。
     * 唯一例外是总开关（{@link #KEY_ENABLED}）：关时一切不发，手选也一样，
     * 这和 App 里总开关的标签语义一致。群聊/不续的绕过会在 UI 文案与
     * hook 日志里如实标注，不装作规则对一切生效。
     *
     * 注意：hook 侧远程偏好只读，**消费不掉**这份名单。hook 靠「请求时间戳 +
     * 内存里已处理的标记」去重，见 {@link #readSelectedIds}。
     */
    public static final String KEY_SELECTED_IDS = "selected_ids";

    /** 手动触发请求的有效期：超过这个时间的请求作废，避免上次没跑成的请求一直滞留。 */
    private static final long FORCE_RUN_TTL_MS = 5 * 60 * 1000L;

    /** 默认文案。用户不改也能跑，改了就用自己的。 */
    public static final String DEFAULT_TEMPLATE = "早呀～";

    private SparkPreferences() {
    }

    /**
     * 一份配置快照。
     *
     * 为什么做成不可变对象而不是每次现读：一轮执行里要读十几次配置，
     * 分散读会出现「选人时是一个规则、发送时又变成另一个规则」的错觉。
     * 一次性读完存进对象，整轮用同一份。
     */
    public static final class Config {

        public final boolean enabled;
        public final boolean autoRun;
        public final boolean renewState2;
        public final boolean renewState3;
        public final int minDays;
        public final int state3MinDays;
        public final boolean skipGroups;
        public final int windowStartMin;
        public final int windowEndMin;
        public final int gapMinSec;
        public final int gapMaxSec;
        public final int maxFailures;
        public final int sendTimeoutSec;
        public final String template;
        public final List<String> forcedRenew;
        public final List<String> forcedSkip;
        public final boolean perSessionEnabled;
        public final java.util.Map<String, String> sessionTemplates;
        public final boolean rulesEnabled;
        public final boolean retryEnabled;
        public final int retryRounds;
        public final int retryGapMin;
        public final boolean runLogEnabled;
        public final boolean timedWakeEnabled;
        public final int wakeMinute;

        Config(SharedPreferences p) {
            enabled = bool(p, KEY_ENABLED, false);
            autoRun = bool(p, KEY_AUTO_RUN, false);
            renewState2 = bool(p, KEY_RENEW_STATE2, true);
            renewState3 = bool(p, KEY_RENEW_STATE3, true);
            minDays = clamp(num(p, KEY_MIN_DAYS, 0), 0, 999);
            state3MinDays = clamp(num(p, KEY_STATE3_MIN_DAYS, 0), 0, 999);
            skipGroups = bool(p, KEY_SKIP_GROUPS, true);
            windowStartMin = clamp(num(p, KEY_WINDOW_START_MIN, 0), 0, 1439);
            windowEndMin = clamp(num(p, KEY_WINDOW_END_MIN, 0), 0, 1439);
            // 间隔默认值必须与 App 侧 SparkConfigStore 一致（20–60 秒）：
            // 以前 hook 侧默认 0/0，用户没打开过设置页时两条连发无间隔，
            // 和 App 显示的「20–60 秒」完全对不上，还容易触发风控。
            int gapMin = clamp(num(p, KEY_GAP_MIN_SEC, 20), 0, 600);
            int gapMax = clamp(num(p, KEY_GAP_MAX_SEC, 60), 0, 600);
            if (gapMax < gapMin) {
                gapMax = gapMin;
            }
            gapMinSec = gapMin;
            gapMaxSec = gapMax;
            maxFailures = clamp(num(p, KEY_MAX_FAILURES, 2), 1, 10);
            sendTimeoutSec = clamp(num(p, KEY_SEND_TIMEOUT_SEC, 15), 3, 120);
            String t = str(p, KEY_TEMPLATE, DEFAULT_TEMPLATE);
            template = t.trim().isEmpty() ? DEFAULT_TEMPLATE : t;
            forcedRenew = splitIds(str(p, KEY_FORCED_RENEW, ""));
            forcedSkip = splitIds(str(p, KEY_FORCED_SKIP, ""));
            perSessionEnabled = bool(p, KEY_PER_SESSION_ENABLED, false);
            sessionTemplates = parseTemplates(str(p, KEY_SESSION_TEMPLATES, ""));
            rulesEnabled = bool(p, KEY_RULES_ENABLED, false);
            retryEnabled = bool(p, KEY_RETRY_ENABLED, false);
            retryRounds = clamp(num(p, KEY_RETRY_ROUNDS, 1), 1, 5);
            retryGapMin = clamp(num(p, KEY_RETRY_GAP_MIN, 10), 1, 120);
            runLogEnabled = bool(p, KEY_RUN_LOG_ENABLED, false);
            timedWakeEnabled = bool(p, KEY_TIMED_WAKE_ENABLED, false);
            wakeMinute = clamp(num(p, KEY_WAKE_MINUTE, 540), 0, 1439);
        }

        private static java.util.Map<String, String> parseTemplates(String raw) {
            java.util.Map<String, String> map = new java.util.HashMap<>();
            if (raw == null || raw.trim().isEmpty()) return map;
            try {
                org.json.JSONObject o = new org.json.JSONObject(raw);
                java.util.Iterator<String> it = o.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    String v = o.optString(k, "");
                    if (!v.trim().isEmpty()) map.put(k, v);
                }
            } catch (Throwable ignored) {
            }
            return map;
        }

        /** 现在是否在允许发送的时段内。start/end 相同视为不限。 */
        public boolean inSendWindow(int nowMinuteOfDay) {
            if (!rulesEnabled || windowStartMin == windowEndMin) {
                return true;
            }
            if (windowStartMin < windowEndMin) {
                return nowMinuteOfDay >= windowStartMin && nowMinuteOfDay < windowEndMin;
            }
            // 跨零点时段，例如 22:00 - 02:00
            return nowMinuteOfDay >= windowStartMin || nowMinuteOfDay < windowEndMin;
        }
    }

    /** 读一份配置。prefs 为 null（LSPosed 未连接）时返回全默认值。 */
    public static Config read(SharedPreferences prefs) {
        if (prefs == null) {
            return new Config(emptyPrefs());
        }
        return new Config(prefs);
    }

    /**
     * 空偏好对象。只在 LSPosed 服务没连上时用 —— 保证 Config 构造不会 NPE，
     * 让调用方用「总开关是 false」这一个条件就能安全短路。
     */
    private static SharedPreferences emptyPrefs() {
        return new SharedPreferences() {
            @Override
            public java.util.Map<String, ?> getAll() {
                return new java.util.HashMap<>();
            }

            @Override
            public String getString(String key, String defValue) {
                return defValue;
            }

            @Override
            public Set<String> getStringSet(String key, Set<String> defValues) {
                return defValues;
            }

            @Override
            public int getInt(String key, int defValue) {
                return defValue;
            }

            @Override
            public long getLong(String key, long defValue) {
                return defValue;
            }

            @Override
            public float getFloat(String key, float defValue) {
                return defValue;
            }

            @Override
            public boolean getBoolean(String key, boolean defValue) {
                return defValue;
            }

            @Override
            public boolean contains(String key) {
                return false;
            }

            @Override
            public Editor edit() {
                return new Editor() {
                    @Override
                    public Editor putString(String key, String value) {
                        return this;
                    }

                    @Override
                    public Editor putStringSet(String key, Set<String> values) {
                        return this;
                    }

                    @Override
                    public Editor putInt(String key, int value) {
                        return this;
                    }

                    @Override
                    public Editor putLong(String key, long value) {
                        return this;
                    }

                    @Override
                    public Editor putFloat(String key, float value) {
                        return this;
                    }

                    @Override
                    public Editor putBoolean(String key, boolean value) {
                        return this;
                    }

                    @Override
                    public Editor remove(String key) {
                        return this;
                    }

                    @Override
                    public Editor clear() {
                        return this;
                    }

                    @Override
                    public boolean commit() {
                        return false;
                    }

                    @Override
                    public void apply() {
                    }
                };
            }

            @Override
            public void registerOnSharedPreferenceChangeListener(
                    OnSharedPreferenceChangeListener listener) {
            }

            @Override
            public void unregisterOnSharedPreferenceChangeListener(
                    OnSharedPreferenceChangeListener listener) {
            }
        };
    }

    /**
     * 读「立即执行」请求的时间戳。0 表示没有。
     *
     * 只读：libxposed API 102 的官方契约明确写着远程偏好
     * 「those are read-only in hooked apps」，hook 侧 edit() 写不进去。
     * 所以请求的「消费」不能靠 remove，只能由 {@link SparkRunner} 在进程内存里
     * 记一个已处理的时间戳做去重。
     */
    public static long readForceRunAt(SharedPreferences prefs) {
        return longOf(prefs, KEY_FORCE_RUN_AT);
    }

    /** 「只刷新」请求的时间戳。0 表示没有。 */
    public static long readRefreshAt(SharedPreferences prefs) {
        return longOf(prefs, KEY_FORCE_REFRESH_AT);
    }

    /**
     * 读一次性选定名单（**只读，不消费**）。
     *
     * 原来这里是「读完就 remove」——hook 侧写不了远程偏好，remove 是空操作，
     * 于是同一份名单会被反复执行。现在改成只读，去重交给
     * {@link SparkRunner} 的内存标记（按请求时间戳）。
     */
    public static List<String> readSelectedIds(SharedPreferences prefs) {
        return splitIds(str(prefs, KEY_SELECTED_IDS, ""));
    }

    /**
     * 请求是否还在有效期内。
     *
     * 有效期 5 分钟：用户点了「立即续一次」，但抖音可能过很久才被拉到前台
     * （或者根本没拉起来）。过期的请求不该在半夜突然执行 —— 用户当时的意图
     * 是「现在这一下」。
     */
    public static boolean isFreshRequest(long at) {
        long age = System.currentTimeMillis() - at;
        // 未来时间戳（改过系统时钟）不能算新鲜，否则会滞留到那个时刻才过期
        return at > 0L && age >= 0L && age < FORCE_RUN_TTL_MS;
    }

    // ── 小工具 ──

    private static boolean bool(SharedPreferences p, String key, boolean def) {
        try {
            return p.getBoolean(key, def);
        } catch (Throwable t) {
            return def;
        }
    }

    private static int num(SharedPreferences p, String key, int def) {
        try {
            return p.getInt(key, def);
        } catch (Throwable t) {
            // 有些实现把值存成 String，退回字符串解析
            try {
                return Integer.parseInt(str(p, key, String.valueOf(def)));
            } catch (Throwable ignored) {
                return def;
            }
        }
    }

    private static String str(SharedPreferences p, String key, String def) {
        try {
            String v = p.getString(key, def);
            return v == null ? def : v;
        } catch (Throwable t) {
            return def;
        }
    }

    /** 读 long。实现可能把值存成 String 或 Integer，退化时按字符串解析。 */
    private static long longOf(SharedPreferences p, String key) {
        if (p == null) {
            return 0L;
        }
        try {
            return p.getLong(key, 0L);
        } catch (Throwable t) {
            try {
                return Long.parseLong(str(p, key, "0"));
            } catch (Throwable ignored) {
                return 0L;
            }
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /**
     * 解析「固定发/不发名单」。
     *
     * 允许逗号、空格、换行分隔（用户从别处粘贴 uid 列表时什么分隔都可能）。
     * 去重且保序 —— LinkedHashSet。
     */
    private static List<String> splitIds(String raw) {
        Set<String> set = new LinkedHashSet<>();
        if (raw != null && !raw.isEmpty()) {
            for (String part : raw.split("[,，\\s]+")) {
                String s = part.trim();
                if (!s.isEmpty()) {
                    set.add(s);
                }
            }
        }
        return new ArrayList<>(set);
    }
}
