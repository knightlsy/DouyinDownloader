package com.zz.douyin;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/**
 * 续火花逐会话发送账本（纯逻辑，落盘由 SparkRunner 同步完成）。
 *
 * <p>语义（防重复发送红线）：
 * <ul>
 *   <li>发送前先记 SENDING 并同步落盘，落盘失败就不发；</li>
 *   <li>回调成功记 SENT、明确失败记 FAILED（FAILED 可重试）；</li>
 *   <li>无回调超时/已派出后异常记 UNKNOWN，自动流程绝不重发；</li>
 *   <li>进程崩溃后恢复到的 SENDING 一律转 UNKNOWN；</li>
 *   <li>UNKNOWN 只有用户手动触发时可放行一次，放行后再次 UNKNOWN
 *       当天不再放行（次日新账本自然解除）；</li>
 *   <li>同日已 SENT 的会话任何流程都不再发。</li>
 * </ul>
 * 键为「日期|会话ID」，只保留最近若干天的条目防无限增长。
 */
public final class SparkSendLedger {

    public enum State {SENDING, SENT, FAILED, UNKNOWN}

    public enum Decision {
        ALLOW,
        BLOCK_SENT,
        BLOCK_UNKNOWN,
        BLOCK_SENDING
    }

    private static final int MAX_ENTRIES = 2000;

    private static final class Entry {
        State state;
        long updatedAt;
        boolean manualReleaseUsed;

        Entry(State state, long updatedAt, boolean manualReleaseUsed) {
            this.state = state;
            this.updatedAt = updatedAt;
            this.manualReleaseUsed = manualReleaseUsed;
        }
    }

    private final Map<String, Entry> entries = new LinkedHashMap<>();

    private static String key(String day, String conversationId) {
        return (day == null ? "" : day) + "|" + (conversationId == null ? "" : conversationId);
    }

    public synchronized State stateOf(String day, String conversationId) {
        Entry entry = entries.get(key(day, conversationId));
        return entry == null ? null : entry.state;
    }

    /**
     * 发送前判定并（允许时）记 SENDING。调用方必须在真正发送前把
     * 本账本同步落盘，落盘失败应放弃发送并调用 {@link #mark} 回 FAILED。
     *
     * @param manual true=用户手动触发（UNKNOWN 可放行一次）
     */
    public synchronized Decision beginSending(String day, String conversationId,
                                              boolean manual, long now) {
        String k = key(day, conversationId);
        Entry entry = entries.get(k);
        if (entry != null) {
            switch (entry.state) {
                case SENT:
                    return Decision.BLOCK_SENT;
                case SENDING:
                    return Decision.BLOCK_SENDING;
                case UNKNOWN:
                    if (!manual || entry.manualReleaseUsed) {
                        return Decision.BLOCK_UNKNOWN;
                    }
                    entry.manualReleaseUsed = true;
                    break;
                case FAILED:
                default:
                    break;
            }
        }
        boolean releaseUsed = entry != null && entry.manualReleaseUsed;
        entries.put(k, new Entry(State.SENDING, now, releaseUsed));
        prune(day);
        return Decision.ALLOW;
    }

    /** 回调/超时后落终态。SENT/FAILED/UNKNOWN 之外的值忽略。 */
    public synchronized void mark(String day, String conversationId, State state, long now) {
        if (state == null || state == State.SENDING) {
            return;
        }
        String k = key(day, conversationId);
        Entry entry = entries.get(k);
        boolean releaseUsed = entry != null && entry.manualReleaseUsed;
        entries.put(k, new Entry(state, now, releaseUsed));
        prune(day);
    }

    /**
     * 崩溃恢复：上个进程留下的 SENDING 说明「可能已发出但没等到回调」，
     * 一律转 UNKNOWN 不自动重发。
     *
     * @return 被转 UNKNOWN 的条数
     */
    public synchronized int recoverSendingToUnknown(long now) {
        int count = 0;
        for (Entry entry : entries.values()) {
            if (entry.state == State.SENDING) {
                entry.state = State.UNKNOWN;
                entry.updatedAt = now;
                count++;
            }
        }
        return count;
    }

    /** 只保留当天与前一天的条目（跨零点长轮次需要前一天），并封顶总量。 */
    private void prune(String today) {
        if (today != null && !today.isEmpty()) {
            entries.keySet().removeIf(k -> {
                String day = k.substring(0, Math.max(0, k.indexOf('|')));
                return day.compareTo(today) < 0 && !isYesterday(day, today);
            });
        }
        while (entries.size() > MAX_ENTRIES) {
            String first = entries.keySet().iterator().next();
            entries.remove(first);
        }
    }

    private static boolean isYesterday(String day, String today) {
        // 日期键格式 yyyy-MM-dd；只做字符串层面的「昨天」近似：
        // 同月日减一，或月末/年末边界交给总量封顶兜底，不误删当天。
        try {
            int y = Integer.parseInt(today.substring(0, 4));
            int m = Integer.parseInt(today.substring(5, 7));
            int d = Integer.parseInt(today.substring(8, 10));
            if (d > 1) {
                return day.equals(String.format("%04d-%02d-%02d", y, m, d - 1));
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 序列化进 Properties（与请求账本同一文件不同键前缀）。 */
    public synchronized void writeTo(Properties props, String prefix) {
        int i = 0;
        for (Map.Entry<String, Entry> e : entries.entrySet()) {
            String p = prefix + i + ".";
            props.setProperty(p + "key", e.getKey());
            props.setProperty(p + "state", e.getValue().state.name());
            props.setProperty(p + "at", String.valueOf(e.getValue().updatedAt));
            props.setProperty(p + "release", e.getValue().manualReleaseUsed ? "1" : "0");
            i++;
        }
        props.setProperty(prefix + "size", String.valueOf(i));
    }

    public static SparkSendLedger readFrom(Properties props, String prefix) {
        SparkSendLedger ledger = new SparkSendLedger();
        if (props == null) {
            return ledger;
        }
        int size = 0;
        try {
            size = Integer.parseInt(props.getProperty(prefix + "size", "0").trim());
        } catch (Throwable ignored) {
        }
        for (int i = 0; i < size && i < MAX_ENTRIES; i++) {
            String p = prefix + i + ".";
            String k = props.getProperty(p + "key", "");
            String stateName = props.getProperty(p + "state", "");
            if (k.isEmpty() || stateName.isEmpty()) {
                continue;
            }
            State state;
            try {
                state = State.valueOf(stateName.trim());
            } catch (Throwable ignored) {
                continue;
            }
            long at = 0L;
            try {
                at = Long.parseLong(props.getProperty(p + "at", "0").trim());
            } catch (Throwable ignored) {
            }
            boolean release = "1".equals(props.getProperty(p + "release", "0"));
            ledger.entries.put(k, new Entry(state, at, release));
        }
        return ledger;
    }

    public synchronized int size() {
        return entries.size();
    }
}
