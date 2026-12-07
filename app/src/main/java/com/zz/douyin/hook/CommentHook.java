package com.zz.douyin.hook;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.zz.douyin.HookLog;

/**
 * 评论区媒体下载：评论里的图片 + 语音评论。
 *
 * 入口选型（为什么是 hook CommentActionParams 构造函数）：
 * · 抖音自带的「保存到相册」按钮链路（SaveImageActionItem.isVisible / onClick）
 *   在宿主里全是混淆方法名，每个版本都变，hook 它等于给自己埋雷 —— 不碰。
 * · CommentActionParams 是明文类，构造函数名没法被混淆（混淆器只能改类名，
 *   构造函数名必须跟类名走），所以 hook 它的全部构造函数跨版本稳定，
 *   且有现成先例（FeedContentTracker:108 的 panel 构造 hook、DoubleTapGuard 的
 *   GestureDetector 构造 hook）。
 * · 触发 UI 用我们自己的悬浮按钮 + 选择对话框（复用 ImmersiveUi 下载按钮的
 *   视觉模式），完全不依赖宿主面板结构。
 */
final class CommentHook {
    private static final String TAG = DouyinModule.TAG;
    /** HookLog 的 tag：App 侧日志页按它把评论媒体的探测结果聚在一起。 */
    private static final String LOG_TAG = "CommentHook";

    /** 宿主类名：38.8.1 实查的明文名。 */
    private static final String CLASS_ACTION_PARAMS =
            "com.ss.android.ugc.aweme.comment.CommentActionParams";
    private static final String CLASS_COMMENT =
            "com.ss.android.ugc.aweme.comment.model.Comment";

    /** 评论模型类的候选（模型类一般不混淆，但移包要兜）。 */
    private static final String[] COMMENT_CLASS_CANDIDATES = {
            CLASS_COMMENT,
            "com.ss.android.ugc.aweme.comment.Comment",
            "com.ss.android.ugc.aweme.comment.model.CommentModel",
    };

    /**
     * 参数载体类（原 CommentActionParams）的候选：包路径变体 × 类名变体。
     * 原名排第一，其余是「移包 / 改名 / 合并」的常见落点 —— 全部未验证，
     * 真机上靠 install 时的探测日志确认到底哪个存在。
     */
    private static final String[] PARAMS_PACKAGES = {
            "com.ss.android.ugc.aweme.comment",
            "com.ss.android.ugc.aweme.comment.model",
            "com.ss.android.ugc.aweme.comment.params",
            "com.ss.android.ugc.aweme.comment.action",
            "com.ss.android.ugc.aweme.comment.ui",
            "com.ss.android.ugc.aweme.comment.ui.longpress",
    };
    private static final String[] PARAMS_SIMPLE_NAMES = {
            "CommentActionParams",
            "CommentActionParam",
            "CommentLongPressParams",
            "CommentLongPressActionParams",
    };

    /**
     * 特征匹配的种子：评论相关、且在多个版本里都存在的类。
     * 按名字找不到载体类时，从它们的**方法签名 / 构造函数签名 / 字段类型**里
     * 反推「哪个类型带 Comment 字段」——比全量扫 ClassLoader 快得多也稳得多。
     */
    private static final String[] SIGNATURE_SEEDS = {
            "com.ss.android.ugc.aweme.comment.ui.longpress.CommentLongPressItemModel",
            "com.ss.android.ugc.aweme.comment.manager.longclickaction.actions.SaveImageActionItem",
            "com.ss.android.ugc.aweme.comment.model.CommentImageStruct",
            "com.ss.android.ugc.aweme.comment.model.CommentAudioStruct",
            "com.ss.android.ugc.aweme.base.model.UrlModel",
            "com.ss.android.ugc.aweme.comment.api.CommentRealApi",
    };

    /** 特征匹配最多检查多少个类型：宿主类很多，防止装载阶段被拖住。 */
    private static final int SIGNATURE_SCAN_LIMIT = 400;

    /**
     * 悬浮入口按钮的存活时间。长按操作面板是瞬态 UI，用户没点就走了的话，
     * 按钮不能一直挂在屏幕上挡评论内容 —— 到时自动撤。
     */
    private static final long BUTTON_TTL_MS = 12_000L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    /** 防重复下载：同一评论同一类媒体只允许一个在途任务。 */
    private static final Set<String> ACTIVE =
            Collections.synchronizedSet(new HashSet<>());

    private static SharedPreferences preferences;
    private static Class<?> commentClass;
    /** 载体类（原 CommentActionParams）里类型为 Comment 的字段（名字混淆过，只能按类型定位）。 */
    private static Field commentField;
    /** 实际挂钩的载体类：按名字或按签名找到的，install 期确定，之后不再变。 */
    private static Class<?> carrierClass;

    /**
     * 子系统可用性。找不到载体类时必须能被 App 侧看到 —— 不能在用户点了
     * 下载按钮时静默失败。
     */
    private static volatile boolean available;
    private static volatile String unavailableReason;

    /** App 侧/其它模块查询：评论媒体下载在当前宿主版本上是否可用。 */
    static boolean isAvailable() {
        return available;
    }

    /** 不可用原因（可用时为 null），给日志和 App 侧展示用。 */
    static String unavailableReason() {
        return unavailableReason;
    }

    /** 同一 Comment 实例的重复触发去重：防止签名 hook 落在列表滚动路径上反复提取。 */
    private static volatile WeakReference<Object> lastComment = new WeakReference<>(null);
    private static volatile long lastCommentAt;
    private static final long DEDUPE_WINDOW_MS = 500L;

    /** 长按时的提取快照：Comment 对象被回收后的兜底（URL 签名短期有效）。 */
    private static volatile Media snapshot;
    /** 弱引用持有宿主 Comment —— 不给宿主对象续命，点按钮时还活着就重新提取。 */
    private static volatile WeakReference<Object> currentComment =
            new WeakReference<>(null);

    private static WeakReference<TextView> saveButton = new WeakReference<>(null);
    private static Runnable hideButton;
    private static AlertDialog chooser;

    private CommentHook() {
    }

    /**
     * 装载入口。**绝不抛异常**：任何一个类不在都只影响本子系统自己，
     * 其余 20 个子系统照常装载（真机上就是一个 ClassNotFoundException
     * 把整个评论媒体下载废掉的）。
     */
    static void install(
            DouyinModule module,
            ClassLoader loader,
            SharedPreferences prefs
    ) {
        preferences = prefs;
        available = false;
        unavailableReason = null;
        try {
            installInternal(module, loader);
        } catch (Throwable error) {
            markUnavailable(module, "装载过程抛异常: " + error);
        }
    }

    private static void installInternal(DouyinModule module, ClassLoader loader) {
        // 1) 逐个探测宿主类存在性，存在/不存在都进日志（HookLog）。
        //    下一版真机日志不用再单独加一轮诊断。
        Map<String, Class<?>> probed = probeHostClasses(module, loader);

        // 2) 评论模型类：候选名里第一个存在的
        commentClass = null;
        for (String name : COMMENT_CLASS_CANDIDATES) {
            Class<?> type = probed.get(name);
            if (type != null) {
                commentClass = type;
                break;
            }
        }
        if (commentClass == null) {
            markUnavailable(module, "宿主缺少评论模型类，候选 "
                    + String.join(" / ", COMMENT_CLASS_CANDIDATES) + " 均未命中");
            return;
        }

        // 3) 参数载体类：先按候选名，再按签名特征反推
        Class<?> carrier = resolveCarrierByName(module, probed);
        if (carrier == null) {
            carrier = resolveCarrierBySignature(module, probed);
        }
        if (carrier == null) {
            markUnavailable(module, "宿主缺少 " + CLASS_ACTION_PARAMS
                    + "，候选列表 " + String.join(" / ", paramsCandidateNames())
                    + " 均未命中，特征匹配（从评论相关类的方法签名反推）也没有找到"
                    + "带 " + commentClass.getName() + " 字段的载体类");
            return;
        }

        commentField = findCommentField(carrier);
        if (commentField == null) {
            markUnavailable(module, "载体类 " + carrier.getName()
                    + " 里找不到 " + commentClass.getName() + " 类型字段（宿主结构可能已变）");
            return;
        }
        carrierClass = carrier;

        // 4) 挂钩：构造函数（原有行为）+ 以载体类为入参的方法（按签名匹配）
        int hooked = hookCarrierConstructors(module, carrier);
        hooked += hookCarrierSignatureEntries(module, carrier, probed);
        if (hooked == 0) {
            markUnavailable(module, "载体类 " + carrier.getName()
                    + " 一个可挂钩的入口都没有（构造函数与方法签名均为空或全部挂钩失败）");
            return;
        }

        available = true;
        unavailableReason = null;
        HookLog.i(LOG_TAG, "评论媒体下载可用：载体类=" + carrier.getName()
                + " comment字段=" + commentField.getName()
                + " 挂钩入口=" + hooked + " 个");
        module.log(Log.INFO, TAG, "comment media hook installed on " + carrier.getName());
    }

    private static void markUnavailable(DouyinModule module, String reason) {
        available = false;
        unavailableReason = reason;
        commentField = null;
        carrierClass = null;
        HookLog.w(LOG_TAG, "评论媒体下载不可用：" + reason);
        try {
            module.log(Log.WARN, TAG, "comment media download unavailable: " + reason);
        } catch (Throwable ignored) {
            // 日志本身失败不影响其它子系统
        }
    }

    /** 本类引用的每一个宿主类名（含全部候选与特征匹配种子）。 */
    private static List<String> probeNames() {
        List<String> names = new ArrayList<>();
        names.add(CLASS_ACTION_PARAMS);
        Collections.addAll(names, COMMENT_CLASS_CANDIDATES);
        names.addAll(paramsCandidateNames());
        Collections.addAll(names, SIGNATURE_SEEDS);
        List<String> unique = new ArrayList<>();
        for (String name : names) {
            if (!unique.contains(name)) {
                unique.add(name);
            }
        }
        return unique;
    }

    /** 载体类候选名：包路径变体 × 类名变体。 */
    private static List<String> paramsCandidateNames() {
        List<String> names = new ArrayList<>();
        for (String pkg : PARAMS_PACKAGES) {
            for (String simple : PARAMS_SIMPLE_NAMES) {
                String name = pkg + '.' + simple;
                if (!names.contains(name)) {
                    names.add(name);
                }
            }
        }
        return names;
    }

    /**
     * 逐个 Class.forName 探测，存在/不存在都写日志。
     * 缺失一律 W 级并带完整类名；最后再补一条汇总，防止限流把明细丢掉。
     */
    private static Map<String, Class<?>> probeHostClasses(
            DouyinModule module,
            ClassLoader loader
    ) {
        Map<String, Class<?>> resolved = new LinkedHashMap<>();
        List<String> present = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (String name : probeNames()) {
            Class<?> type = null;
            try {
                type = Class.forName(name, false, loader);
            } catch (ClassNotFoundException absent) {
                // 这一版宿主没有这个类：正常情况，只记日志
            } catch (Throwable error) {
                HookLog.w(LOG_TAG, "探测类抛异常 " + name + " ← " + error);
            }
            resolved.put(name, type);
            if (type == null) {
                missing.add(name);
                HookLog.w(LOG_TAG, "宿主类不存在: " + name);
                module.log(Log.WARN, TAG, "comment host class absent: " + name);
            } else {
                present.add(name);
                HookLog.i(LOG_TAG, "宿主类存在: " + name);
                module.log(Log.INFO, TAG, "comment host class present: " + name);
            }
        }
        HookLog.i(LOG_TAG, "探测汇总: 存在 " + present.size() + " 个 " + present
                + "；缺失 " + missing.size() + " 个 " + missing);
        return resolved;
    }

    /** 按候选类名找载体类：必须存在、可实例化、且带 Comment 类型字段。 */
    private static Class<?> resolveCarrierByName(
            DouyinModule module,
            Map<String, Class<?>> probed
    ) {
        for (String name : paramsCandidateNames()) {
            Class<?> type = probed.get(name);
            if (type == null) {
                continue;
            }
            if (type.isInterface() || Modifier.isAbstract(type.getModifiers())) {
                HookLog.w(LOG_TAG, "候选载体类不可实例化，跳过: " + name);
                continue;
            }
            if (findCommentField(type) == null) {
                HookLog.w(LOG_TAG, "候选载体类存在但没有 " + commentClass.getName()
                        + " 类型字段，跳过: " + name);
                continue;
            }
            HookLog.i(LOG_TAG, "按候选名命中载体类: " + name);
            module.log(Log.INFO, TAG, "comment carrier resolved by name: " + name);
            return type;
        }
        return null;
    }

    /**
     * 特征匹配兜底：不扫全量 ClassLoader（太慢），只从已确认存在的评论相关类出发，
     * 看它们的**方法签名 / 构造函数签名 / 字段类型**里出现的宿主类型，
     * 哪个自己带 Comment 字段 —— 那个就是改名/移包后的载体类。
     */
    private static Class<?> resolveCarrierBySignature(
            DouyinModule module,
            Map<String, Class<?>> probed
    ) {
        Map<Class<?>, Integer> signatureHits = new LinkedHashMap<>();
        Map<Class<?>, Integer> otherHits = new LinkedHashMap<>();
        Map<Class<?>, String> evidence = new LinkedHashMap<>();
        int scanned = 0;

        for (String seedName : SIGNATURE_SEEDS) {
            Class<?> seed = probed.get(seedName);
            if (seed == null) {
                continue;
            }
            try {
                for (Method method : seed.getDeclaredMethods()) {
                    for (Class<?> parameter : method.getParameterTypes()) {
                        scanned++;
                        considerCarrierCandidate(parameter, signatureHits, evidence,
                                seedName + "#" + method.getName() + "() 入参");
                    }
                    scanned++;
                    considerCarrierCandidate(method.getReturnType(), otherHits, evidence,
                            seedName + "#" + method.getName() + "() 返回值");
                }
                for (Constructor<?> constructor : seed.getDeclaredConstructors()) {
                    for (Class<?> parameter : constructor.getParameterTypes()) {
                        scanned++;
                        considerCarrierCandidate(parameter, signatureHits, evidence,
                                seedName + " 构造函数入参");
                    }
                }
                for (Field field : seed.getDeclaredFields()) {
                    scanned++;
                    considerCarrierCandidate(field.getType(), otherHits, evidence,
                            seedName + " 字段 " + field.getName());
                }
            } catch (Throwable error) {
                HookLog.w(LOG_TAG, "特征匹配扫描种子失败 " + seedName + " ← " + error);
            }
            if (scanned >= SIGNATURE_SCAN_LIMIT) {
                HookLog.w(LOG_TAG, "特征匹配达到扫描上限 " + SIGNATURE_SCAN_LIMIT + "，停止");
                break;
            }
        }

        Class<?> best = null;
        int bestScore = Integer.MIN_VALUE;
        boolean tie = false;
        for (Class<?> candidate : evidence.keySet()) {
            int score = 2 * signatureHits.getOrDefault(candidate, 0)
                    + otherHits.getOrDefault(candidate, 0)
                    + nameBonus(candidate);
            if (score > bestScore) {
                best = candidate;
                bestScore = score;
                tie = false;
            } else if (score == bestScore) {
                tie = true;
            }
        }
        if (best == null) {
            HookLog.w(LOG_TAG, "特征匹配没有找到任何带 Comment 字段的载体类型");
            return null;
        }
        if (tie) {
            // 多个同分候选：宁可不装，也不猜一个错类去 hook 宿主正常流程
            HookLog.w(LOG_TAG, "特征匹配命中多个同分候选，未自动选择: " + evidence.keySet());
            return null;
        }
        HookLog.i(LOG_TAG, "按特征匹配命中载体类: " + best.getName()
                + "（来源 " + evidence.get(best) + "，得分 " + bestScore + "）");
        module.log(Log.INFO, TAG, "comment carrier resolved by signature: " + best.getName());
        return best;
    }

    /** 类名里的语义加分：带 Param / Action 的更可能是长按面板的参数载体。 */
    private static int nameBonus(Class<?> type) {
        String simple = type.getSimpleName().toLowerCase(Locale.ROOT);
        int bonus = 0;
        if (simple.contains("param")) {
            bonus += 3;
        }
        if (simple.contains("action")) {
            bonus += 1;
        }
        return bonus;
    }

    /** 把一个类型记成载体候选：必须自己带 Comment 字段，且是宿主自己的具体类。 */
    private static void considerCarrierCandidate(
            Class<?> type,
            Map<Class<?>, Integer> hits,
            Map<Class<?>, String> evidence,
            String from
    ) {
        if (type == null || type.isPrimitive() || type.isArray() || type == commentClass) {
            return;
        }
        String name = type.getName();
        if (name.startsWith("java.") || name.startsWith("javax.")
                || name.startsWith("android.") || name.startsWith("androidx.")
                || name.startsWith("kotlin.") || name.startsWith("kotlinx.")) {
            return;
        }
        if (type.isInterface() || Modifier.isAbstract(type.getModifiers())) {
            return;
        }
        if (findCommentField(type) == null) {
            return;
        }
        hits.merge(type, 1, Integer::sum);
        evidence.putIfAbsent(type, from);
        HookLog.i(LOG_TAG, "特征匹配候选载体: " + name + "（来自 " + from + "）");
    }

    /** 挂钩载体类的全部构造函数（原有行为，跨混淆稳定）。 */
    private static int hookCarrierConstructors(DouyinModule module, Class<?> carrier) {
        int hooked = 0;
        Constructor<?>[] constructors;
        try {
            constructors = carrier.getDeclaredConstructors();
        } catch (Throwable error) {
            HookLog.w(LOG_TAG, "读取构造函数失败 " + carrier.getName() + " ← " + error);
            return 0;
        }
        for (Constructor<?> constructor : constructors) {
            try {
                module.hook(constructor)
                        .setId("douyin-comment-action-" + constructor.toGenericString())
                        .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object result = chain.proceed();
                            try {
                                onCarrier(chain.getThisObject());
                            } catch (Throwable error) {
                                // 提取失败绝不外抛：这是宿主的正常流程，只留日志
                                Log.w(TAG, "comment media extract failed", error);
                            }
                            return result;
                        });
                hooked++;
            } catch (Throwable error) {
                HookLog.w(LOG_TAG, "挂钩构造函数失败 " + constructor + " ← " + error);
            }
        }
        return hooked;
    }

    /**
     * 按**方法签名**挂钩：以载体类为入参的方法（长按面板的构建入口）。
     * 不依赖任何固定类名字符串 —— 下次宿主再改名，只要签名形状不变就仍然有效。
     * 上限 8 个，避免把滚动路径上的方法全钩上。
     */
    private static int hookCarrierSignatureEntries(
            DouyinModule module,
            Class<?> carrier,
            Map<String, Class<?>> probed
    ) {
        int hooked = 0;
        for (String seedName : SIGNATURE_SEEDS) {
            Class<?> seed = probed.get(seedName);
            if (seed == null || seed == carrier) {
                continue;
            }
            Method[] methods;
            try {
                methods = seed.getDeclaredMethods();
            } catch (Throwable error) {
                HookLog.w(LOG_TAG, "读取方法失败 " + seedName + " ← " + error);
                continue;
            }
            for (Method method : methods) {
                if (hooked >= 8) {
                    HookLog.i(LOG_TAG, "签名入口已达上限 8 个，停止挂钩");
                    return hooked;
                }
                String name = method.getName();
                if ("hashCode".equals(name) || "toString".equals(name)
                        || "equals".equals(name)) {
                    continue;
                }
                if (Modifier.isAbstract(method.getModifiers())
                        || Modifier.isNative(method.getModifiers())) {
                    continue;
                }
                if (!takesCarrier(method, carrier)) {
                    continue;
                }
                try {
                    module.hook(method)
                            .setId("douyin-comment-entry-" + method.toGenericString())
                            .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> {
                                Object result = chain.proceed();
                                try {
                                    for (Object argument : chain.getArgs()) {
                                        if (carrier.isInstance(argument)) {
                                            onCarrier(argument);
                                        }
                                    }
                                } catch (Throwable error) {
                                    Log.w(TAG, "comment media entry extract failed", error);
                                }
                                return result;
                            });
                    hooked++;
                    HookLog.i(LOG_TAG, "按签名挂钩入口: " + method.toGenericString());
                } catch (Throwable error) {
                    HookLog.w(LOG_TAG, "按签名挂钩失败 " + method + " ← " + error);
                }
            }
        }
        return hooked;
    }

    /** 方法签名里是否以载体类（或其父类型）为入参。 */
    private static boolean takesCarrier(Method method, Class<?> carrier) {
        for (Class<?> parameter : method.getParameterTypes()) {
            if (parameter == carrier) {
                return true;
            }
            // 入参声明成父类型/接口时也算：运行时实参才是载体类
            if (parameter != Object.class && parameter.isAssignableFrom(carrier)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 载体类里 comment 的字段名是混淆的（38.8.1 里是 LJIIIIZZ），
     * 每版都变，按名读必然跨版本崩。改按「类型为 Comment 的字段」定位：
     * Comment 模型类本身是明文，类型签名跨混淆稳定。
     */
    private static Field findCommentField(Class<?> paramsClass) {
        if (commentClass == null) {
            return null;
        }
        for (Class<?> type = paramsClass; type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                if (commentClass.isAssignableFrom(field.getType())) {
                    field.setAccessible(true);
                    return field;
                }
            }
        }
        return null;
    }

    /** 载体实例到手（构造函数或签名入口）：取出 Comment 并走原来的提取流程。 */
    private static void onCarrier(Object params) {
        if (!available || params == null || commentField == null || commentClass == null) {
            return;
        }
        if (!ImmersiveUi.isModuleEnabled() || !enabled()) {
            return;
        }
        Object comment = null;
        try {
            comment = commentField.get(params);
        } catch (Throwable error) {
            Log.w(TAG, "read comment carrier field failed", error);
        }
        if (comment == null || !commentClass.isInstance(comment)) {
            return;
        }
        // 签名入口可能落在列表滚动路径上：同一 Comment 短时间重复触发直接跳过，
        // 用 == 而不是 equals —— 不调宿主对象的 equals，避免它的副作用与开销。
        long now = System.currentTimeMillis();
        Object previous = lastComment == null ? null : lastComment.get();
        if (previous == comment && now - lastCommentAt < DEDUPE_WINDOW_MS) {
            return;
        }
        lastComment = new WeakReference<>(comment);
        lastCommentAt = now;

        Media media = extractMedia(comment);
        // 纯文字评论（无图无语音）不打扰：不弹按钮、不弹提示
        if (media == null || media.isEmpty()) {
            return;
        }
        currentComment = new WeakReference<>(comment);
        snapshot = media;
        // 构造 hook 可能在任意线程触发，UI 一律丢回主线程
        MAIN.post(() -> showSaveButton(media));
    }

    private static boolean enabled() {
        try {
            return com.zz.douyin.FilterPreferences.readCommentDownload(preferences);
        } catch (RuntimeException error) {
            return false;
        }
    }

    /**
     * 从 Comment 里提取媒体 URL。所有反射读取都包住：字段名跨版本可能变，
     * 单个字段读不到只影响对应媒体，不该把整次提取带崩。
     */
    static Media extractMedia(Object comment) {
        Media media = new Media();
        try {
            Object imageList = readField(comment, "imageList");
            if (imageList instanceof List<?> images) {
                for (Object image : images) {
                    if (image == null) {
                        continue;
                    }
                    List<String> urls = new ArrayList<>();
                    // originUrl 是原画质，downloadUrl 是压缩版可能为空 —— 优先原画质
                    addUrlModelCandidates(urls, readField(image, "originUrl"));
                    addUrlModelCandidates(urls, readField(image, "downloadUrl"));
                    if (!urls.isEmpty()) {
                        media.imageCandidates.add(urls);
                    }
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "comment imageList extract failed", error);
        }
        try {
            Object audio = readField(comment, "commentAudio");
            if (audio != null) {
                Object content = readField(audio, "content");
                if (content instanceof String json && !json.isBlank()) {
                    media.audioCandidates.addAll(parseAudioUrls(json));
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "comment commentAudio extract failed", error);
        }
        return media;
    }

    /** UrlModel 的候选字段名：38.8.1 明文是 urlList，历史版本出现过 urls / uriList。 */
    private static void addUrlModelCandidates(List<String> out, Object urlModel) {
        if (urlModel == null) {
            return;
        }
        for (String name : new String[]{"urlList", "urls", "uriList"}) {
            Object value = readField(urlModel, name);
            if (value instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof String url && !url.isBlank()) {
                        out.add(url);
                    }
                }
                if (!out.isEmpty()) {
                    return;
                }
            }
        }
        // 字段名全变了的兜底：按类型找 UrlModel 里第一个装着 String 的 List 字段。
        // 找不到就放弃 —— 宁可少下，不猜一个错 URL。
        try {
            for (Class<?> type = urlModel.getClass(); type != null;
                    type = type.getSuperclass()) {
                for (Field field : type.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())
                            || !List.class.isAssignableFrom(field.getType())) {
                        continue;
                    }
                    field.setAccessible(true);
                    Object value = field.get(urlModel);
                    if (!(value instanceof List<?> list)) {
                        continue;
                    }
                    for (Object item : list) {
                        if (item instanceof String url && !url.isBlank()) {
                            out.add(url);
                        }
                    }
                    if (!out.isEmpty()) {
                        return;
                    }
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "UrlModel fallback scan failed", error);
        }
    }

    /**
     * commentAudio.content 是个 JSON 字符串：
     * {"video_list":[{"main_url":"https://...","backup_url":"https://..."}]}
     * main_url 通常还是 URL 编码过的（%3A%2F），要解码后再下载。
     */
    private static List<String> parseAudioUrls(String json) {
        List<String> out = new ArrayList<>();
        try {
            JSONObject root = new JSONObject(json);
            JSONArray videoList = root.optJSONArray("video_list");
            if (videoList == null) {
                return out;
            }
            for (int i = 0; i < videoList.length(); i++) {
                JSONObject entry = videoList.optJSONObject(i);
                if (entry == null) {
                    continue;
                }
                addDecoded(out, entry.optString("main_url"));
                addDecoded(out, entry.optString("backup_url"));
            }
        } catch (Throwable error) {
            // 脏 JSON 只记日志：语音是可选功能，不能因它影响其他流程
            Log.w(TAG, "comment audio json parse failed: " + json, error);
        }
        return out;
    }

    /** 解码版排前面（宿主数据是编码形态），原串留作兜底候选。 */
    private static void addDecoded(List<String> out, String raw) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        if (raw.contains("%")) {
            try {
                String decoded = URLDecoder.decode(raw, "UTF-8");
                if (!out.contains(decoded)) {
                    out.add(decoded);
                }
            } catch (Throwable ignored) {
                // 解不了就用原串，交给下载层去试
            }
        }
        if (!out.contains(raw)) {
            out.add(raw);
        }
    }

    /** 按名读宿主字段，沿父类链找；失败只记日志返回 null，绝不抛。 */
    private static Object readField(Object target, String name) {
        if (target == null) {
            return null;
        }
        try {
            for (Class<?> type = target.getClass(); type != null;
                    type = type.getSuperclass()) {
                try {
                    Field field = type.getDeclaredField(name);
                    field.setAccessible(true);
                    return field.get(target);
                } catch (NoSuchFieldException ignored) {
                    // 往父类继续找
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "read field failed: " + name, error);
        }
        return null;
    }

    /**
     * 点按钮时优先从缓存的 Comment 重新提取（URL 带签名，重新拿更稳）；
     * 对象已被 GC 就退回长按时的快照 —— 快照里的 URL 几秒内仍然有效。
     */
    private static Media refreshMedia() {
        Object comment = currentComment.get();
        if (comment != null) {
            try {
                Media fresh = extractMedia(comment);
                if (fresh != null && !fresh.isEmpty()) {
                    return fresh;
                }
            } catch (Throwable error) {
                Log.w(TAG, "refresh comment media failed", error);
            }
        }
        return snapshot;
    }

    /** 悬浮入口按钮：非模态，不挡抖音自己的长按面板（视觉复用暂停下载按钮的模式）。 */
    private static void showSaveButton(Media media) {
        Activity activity = ImmersiveUi.currentActivity();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        View decor = activity.getWindow().getDecorView();
        if (!(decor instanceof FrameLayout container)) {
            return;
        }

        removeSaveButton();
        TextView button = new TextView(activity);
        button.setText("↓\n评论");
        button.setTextColor(Color.WHITE);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        button.setGravity(Gravity.CENTER);
        button.setIncludeFontPadding(false);
        button.setContentDescription("保存该评论的图片或语音");
        button.setClickable(true);
        button.setFocusable(true);
        button.setElevation(dp(decor, 6));
        GradientDrawable background = new GradientDrawable();
        background.setShape(GradientDrawable.OVAL);
        background.setColor(0x73000000);
        background.setStroke(dp(decor, 1), 0x66FFFFFF);
        button.setBackground(background);
        button.setOnClickListener(ignored -> {
            removeSaveButton();
            showChooser(activity);
        });

        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                dp(decor, 52),
                dp(decor, 52),
                Gravity.BOTTOM | Gravity.END
        );
        // 悬在评论输入框上方：太低会被输入法顶掉，太高盖住评论内容
        params.bottomMargin = dp(decor, 150);
        params.rightMargin = dp(decor, 12);
        container.addView(button, params);
        button.bringToFront();
        saveButton = new WeakReference<>(button);
        hideButton = CommentHook::removeSaveButton;
        MAIN.postDelayed(hideButton, BUTTON_TTL_MS);
    }

    private static void removeSaveButton() {
        if (hideButton != null) {
            MAIN.removeCallbacks(hideButton);
            hideButton = null;
        }
        TextView button = saveButton.get();
        if (button != null) {
            View parent = (View) button.getParent();
            if (parent instanceof ViewGroup group) {
                group.removeView(button);
            }
        }
        saveButton = new WeakReference<>(null);
    }

    private static void showChooser(Activity activity) {
        if (!available) {
            // 不可用时不能静默：按钮能弹出来就说明入口在，但媒体链路没装上
            toast(activity, unavailableReason == null
                    ? "评论媒体下载不可用" : "评论媒体下载不可用：" + unavailableReason);
            return;
        }
        Media media = refreshMedia();
        if (media == null || media.isEmpty()) {
            toast(activity, "该评论没有可下载的图片或语音");
            return;
        }
        List<String> labels = new ArrayList<>();
        List<Boolean> imageKind = new ArrayList<>();
        if (media.hasImages()) {
            labels.add("评论图片（" + media.imageCandidates.size() + " 张）");
            imageKind.add(Boolean.TRUE);
        }
        if (media.hasAudio()) {
            labels.add("评论语音（MP3）");
            imageKind.add(Boolean.FALSE);
        }

        dismissChooser();
        chooser = new AlertDialog.Builder(activity)
                .setTitle("保存评论媒体")
                .setItems(labels.toArray(new String[0]), (dialog, which) ->
                        startDownload(activity, media, imageKind.get(which)))
                .setNegativeButton("取消", null)
                .create();
        chooser.setOnDismissListener(dialog -> {
            if (chooser == dialog) {
                chooser = null;
            }
        });
        chooser.show();
    }

    private static void dismissChooser() {
        if (chooser != null) {
            chooser.dismiss();
            chooser = null;
        }
    }

    private static void startDownload(Activity activity, Media media, boolean images) {
        if (!available) {
            toast(activity, unavailableReason == null
                    ? "评论媒体下载不可用" : "评论媒体下载不可用：" + unavailableReason);
            return;
        }
        Context context = activity.getApplicationContext();
        String key = media.cacheKey() + ':' + (images ? "images" : "audio");
        if (!ACTIVE.add(key)) {
            toast(context, "该评论媒体正在保存");
            return;
        }
        toast(context, images ? "开始保存评论图片…" : "开始保存评论语音…");
        CommentMediaDownloader.downloadAsync(context, media, images, (message, success) -> {
            ACTIVE.remove(key);
            // 回调在下载线程触发，Toast 必须回主线程
            MAIN.post(() -> toast(context, message));
        });
    }

    private static void toast(Context context, String message) {
        if (context == null) {
            return;
        }
        try {
            Toast.makeText(context, message, Toast.LENGTH_LONG).show();
        } catch (RuntimeException ignored) {
            // 个别 ROM 在后台弹 Toast 会抛 SecurityException，忽略
        }
    }

    private static int dp(View view, int value) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value,
                view.getResources().getDisplayMetrics()
        );
    }

    /** 触发时提取的纯字符串快照：之后不再持有任何宿主对象。 */
    static final class Media {
        /** 每张评论图片的候选 URL：originUrl 的 urlList 在前（原画质），downloadUrl 兜底。 */
        final List<List<String>> imageCandidates = new ArrayList<>();
        /** 语音候选：main_url 解码版在前，原串 / backup_url 兜底。 */
        final List<String> audioCandidates = new ArrayList<>();

        boolean hasImages() {
            return !imageCandidates.isEmpty();
        }

        boolean hasAudio() {
            return !audioCandidates.isEmpty();
        }

        boolean isEmpty() {
            return !hasImages() && !hasAudio();
        }

        /** 防重复下载的去重键：首个图片/语音候选的散列足够区分。 */
        String cacheKey() {
            String image = imageCandidates.isEmpty()
                    ? "" : imageCandidates.get(0).get(0);
            String audio = audioCandidates.isEmpty()
                    ? "" : audioCandidates.get(0);
            return image + '|' + audio;
        }
    }
}
