package com.zz.douyin.hook;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import com.zz.douyin.HookLog;

/**
 * 静默失败的统一记录点。
 *
 * <p>hook 层原本到处是 {@code catch (Throwable ignored)}。吞掉本身没错 —— 宿主进程里
 * 任何异常都绝不能冒泡 —— 但「吞掉且不留痕迹」会让用户反馈的「下载不出来」「清晰度
 * 不生效」在日志里变成一片空白，排查只能靠猜。
 *
 * <p>这里做三件事：
 * <ol>
 *   <li>按 <b>类别 + 键</b> 去重：同一个失败点只报第一次。触摸、feed 这类高频路径
 *       不会被刷屏（这是 HookLog 的 20 条/秒限流之外的第二道闸）。</li>
 *   <li>同时写 logcat 和统一日志：App 侧日志页看得到，adb 也能看。</li>
 *   <li>键总数封顶：避免宿主字段大批漂移时把日志挤爆。</li>
 * </ol>
 *
 * <p>用法：
 * <pre>{@code
 * } catch (Throwable error) {
 *     HookFailure.record(HookFailure.FIELD_ABSENT, "SimVideoUrlModel.bitRate", error);
 * }</pre>
 * 键写「类.字段 / 类.方法」这种能定位的形式，不要拼运行时值。
 */
final class HookFailure {
    /** 宿主类名改了 / 类不在这个版本里。 */
    static final String TARGET_ABSENT = "目标类不存在";
    /** 方法名改了 / 签名变了。 */
    static final String METHOD_ABSENT = "目标方法不存在";
    /** 字段名改了 / 字段不在。 */
    static final String FIELD_ABSENT = "目标字段不存在";
    /** 字段/参数类型和预期不一致。 */
    static final String FIELD_TYPE = "类型不符";
    /** setAccessible / invoke 被宿主或 SELinux 拒绝。 */
    static final String ACCESS_DENIED = "反射被拒";
    /** 数据拿到了但解析不出来（JSON/字符串格式变了）。 */
    static final String PARSE_FAILED = "数据解析失败";
    /** 扫完/读完结果是空的（不是没扫，是扫了没有）。 */
    static final String EMPTY_RESULT = "结果为空";

    /** 键总数上限：防止字段大批漂移时把日志挤爆。 */
    private static final int MAX_KEYS = 200;
    private static final Set<String> SEEN = Collections.synchronizedSet(new HashSet<>());
    /** 键上限溢出只报一次（wMust 保底），之后新键静默丢弃。 */
    private static boolean overflowLogged;

    private HookFailure() {
    }

    static void record(String category, String key, Throwable error) {
        if (recordOnce(category, key)) {
            String message = "[" + category + "] " + key
                    + (error == null ? "" : " ← " + brief(error));
            // HookLog.w 本身已写 logcat，这里再 Log.w 一遍是同一条打两遍。
            HookLog.w(DouyinModule.TAG, message);
            // 失效即自动上报（结构化字段，App 侧指纹去重）：只带
            // 类别/键/异常类名，不带 message（可能含用户数据）。
            // key 形如「类.方法」即期望方法；实际方法名只有签名兜底
            // 命中时调用方才知道，这里没有就不编。
            com.zz.douyin.EntryFailureEvents.record(
                    key, "runtime", category, key, "",
                    error == null ? "" : error.getClass().getName());
        }
    }

    /** 只有「拿到结果但内容不对」这类无法用异常表达的失败走这个。 */
    static void record(String category, String key) {
        record(category, key, null);
    }

    /** @return true 表示这是这个键第一次被记录。 */
    private static boolean recordOnce(String category, String key) {
        String tag = category + ':' + key;
        boolean overflow = false;
        synchronized (SEEN) {
            if (SEEN.size() >= MAX_KEYS && !SEEN.contains(tag)) {
                // 溢出后新失败全部静默消失，必须留一条保底痕迹说明
                // 「日志不全是因为键满了」，否则分诊会误判成没失败。
                overflow = !overflowLogged;
                overflowLogged = true;
            } else {
                return SEEN.add(tag);
            }
        }
        if (overflow) {
            HookLog.wMust(DouyinModule.TAG,
                    "HookFailure 键已达上限 " + MAX_KEYS + "，后续新失败不再记录");
        }
        return false;
    }

    /** 异常只留「类名 + 首条 message」，完整栈进 logcat 就够，别塞爆统一日志。 */
    private static String brief(Throwable error) {
        String message = error.getMessage();
        String simple = error.getClass().getSimpleName();
        if (message == null || message.isEmpty()) {
            return simple;
        }
        return simple + ": " + (message.length() > 120 ? message.substring(0, 120) : message);
    }
}