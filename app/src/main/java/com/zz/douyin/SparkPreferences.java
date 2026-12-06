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
     * 最近一次的读取诊断（JSON）。
     *
     * hook 在抖音进程里，它打的日志进 logcat，App 的日志页看不到 ——
     * 用户那边只剩「没有数据」四个字，什么线索都没有。把诊断写进远程偏好，
     * App 就能直接显示「卡在第几环」，不用 root 抓 logcat。
     */
    public static final String KEY_DIAG = "diag";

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
     * 这个是**一次性的**执行指令（「这次就续这些人」）。写完被 hook 消费掉即清空，
     * 不会影响下一轮自动执行。
     *
     * 用户勾了谁就发谁：无视状态门槛、无视群聊限制、也无视 forced_skip ——
     * 他已经在列表上明确点了这个人，那就是他的意图。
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
            int gapMin = clamp(num(p, KEY_GAP_MIN_SEC, 0), 0, 600);
            int gapMax = clamp(num(p, KEY_GAP_MAX_SEC, 0), 0, 600);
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
        }

        /** 现在是否在允许发送的时段内。start/end 相同视为不限。 */
        public boolean inSendWindow(int nowMinuteOfDay) {
            if (windowStartMin == windowEndMin) {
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
     * 今天是否已经跑过。
     *
     * 存在远程偏好里而不是 app 私有文件：hook 侧写不了对端进程的文件（沙盒），
     * 但远程偏好是 LSPosed 托管的中立存储，两边都能写。
     */
    public static boolean ranToday(SharedPreferences prefs, String todayKey) {
        if (prefs == null) {
            return false;
        }
        return todayKey.equals(str(prefs, KEY_LAST_RUN_DAY, ""));
    }

    public static void markRanToday(SharedPreferences prefs, String todayKey) {
        if (prefs == null) {
            return;
        }
        try {
            prefs.edit().putString(KEY_LAST_RUN_DAY, todayKey).apply();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 是否有待处理的手动触发请求。
     *
     * 有效期 5 分钟：用户点了「立即续一次」，但抖音可能过很久才被拉到前台
     * （或者根本没拉起来）。过期的请求不该在半夜突然执行 —— 用户当时的意图
     * 是「现在这一下」。
     */
    public static boolean hasPendingForceRun(SharedPreferences prefs) {
        if (prefs == null) {
            return false;
        }
        try {
            long at = prefs.getLong(KEY_FORCE_RUN_AT, 0L);
            if (at <= 0L) {
                return false;
            }
            return System.currentTimeMillis() - at < FORCE_RUN_TTL_MS;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 写入诊断结果（覆盖）。 */
    public static void writeDiag(SharedPreferences prefs, String json) {
        if (prefs == null || json == null) {
            return;
        }
        try {
            prefs.edit().putString(KEY_DIAG, json).apply();
        } catch (Throwable ignored) {
        }
    }

    /** 读诊断结果。没跑过时返回空串。 */
    public static String readDiag(SharedPreferences prefs) {
        return str(prefs, KEY_DIAG, "");
    }

    /** 是否有待处理的「只刷新」请求。时效同样是 5 分钟。 */
    public static boolean hasPendingRefresh(SharedPreferences prefs) {
        if (prefs == null) {
            return false;
        }
        try {
            long at = prefs.getLong(KEY_FORCE_REFRESH_AT, 0L);
            return at > 0L && System.currentTimeMillis() - at < FORCE_RUN_TTL_MS;
        } catch (Throwable t) {
            return false;
        }
    }

    public static void consumeRefresh(SharedPreferences prefs) {
        if (prefs == null) {
            return;
        }
        try {
            prefs.edit().remove(KEY_FORCE_REFRESH_AT).apply();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 取走并清空一次性选定名单。
     *
     * 「取走即清空」是必须的：如果留着，下一次自动执行也会只发这些人，
     * 用户会以为自动续坏了。它是执行指令不是配置。
     */
    public static List<String> consumeSelectedIds(SharedPreferences prefs) {
        if (prefs == null) {
            return new ArrayList<>();
        }
        try {
            String raw = prefs.getString(KEY_SELECTED_IDS, "");
            prefs.edit().remove(KEY_SELECTED_IDS).apply();
            return splitIds(raw);
        } catch (Throwable t) {
            return new ArrayList<>();
        }
    }

    /** 消费掉手动触发请求，避免同一请求被执行两次。 */
    public static void consumeForceRun(SharedPreferences prefs) {
        if (prefs == null) {
            return;
        }
        try {
            prefs.edit().remove(KEY_FORCE_RUN_AT).apply();
        } catch (Throwable ignored) {
        }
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
