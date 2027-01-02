package com.zz.douyin.hook;

import android.content.SharedPreferences;
import android.util.Log;

import com.zz.douyin.FilterPreferences;
import com.zz.douyin.HookLog;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 固定视频清晰度。
 *
 * <p>抖音把多码率模型经 {@code TTVideoEngine.setVideoModel(IVideoModel)} 交给播放引擎后，
 * 由引擎内的档位策略（GearStrategy／DefaultABRModule）按网络、设备等条件挑选并中途切换
 * {@code VideoInfo} 档位。本钩子不动模型本身，只把引擎的档位查询全部钉死：
 *
 * <ul>
 *   <li>{@code getVideoInfoList()} 只返回目标清晰度的档位；</li>
 *   <li>所有返回 {@code VideoInfo} 的查询（含混淆名的方法）一律替换为目标档位，
 *       并尽量保持引擎原本要求的编码格式；</li>
 *   <li>{@code getSupportResolutions()} 只暴露目标清晰度；</li>
 *   <li>进入模型时顺手关闭 {@code VideoRef.mEnableAdaptive}，抑制自适应标记。</li>
 * </ul>
 *
 * <p>清晰度档位的识别只认分辨率字段（{@code VideoInfo.mVHeight}）和分辨率
 * 字符串（{@code mResolutionStr}／{@code mDefinition} 等），不做 qualityType
 * 粗映射兜底——DASH 音轨条目也以 VideoInfo 形式混在列表里，粗映射会把音轨
 * 误判成视频档位过滤掉，导致播放无声；高度解析不出来的条目一律原样保留。
 * 所有反射步骤独立容错，任何一步失败都退回抖音原生行为，不影响播放。
 */
final class QualityHooks {
    // 41.7.0 dex 实查：只有 TTVideoEngine，Impl/ImplV2 已不存在，
    // 留着每启动白探测两轮还刷「部分命中」噪音（2026-12-25）。
    private static final String[] ENGINE_CLASSES = {
            "com.ss.ttvideoengine.TTVideoEngine"
    };

    private static final String[] MODEL_ENTRY_METHODS = {
            "setVideoModel",
            "setPlayItem",
            "setPreloaderItem"
    };

    private static final String VIDEO_INFO_CLASS = "com.ss.ttvideoengine.model.VideoInfo";
    /** 稳定类名的模型基类，安装期直接挂钩，不依赖引擎入口触发。 */
    private static final String VIDEO_MODEL_CLASS = "com.ss.ttvideoengine.model.VideoModel";
    /** 应用层码率模型：字段名（bitRate／hitBitrate）未混淆，预加载画质在这里预选。 */
    private static final String SIM_MODEL_CLASS =
            "com.ss.android.ugc.playerkit.simapicommon.model.SimVideoUrlModel";

    /** 从字符串里解析清晰度（"720p"、"1080P"、"normal_540" 等）。 */
    private static final Pattern HEIGHT_PATTERN = Pattern.compile("(\\d{3,4})");
    private static final Pattern K_PATTERN = Pattern.compile("(\\d)k", Pattern.CASE_INSENSITIVE);

    /** 钉死结果按模型实例缓存；list 为 {@code NO_PIN} 表示已尝试但无法钉死。 */
    private static final List<Object> NO_PIN = Collections.emptyList();
    /*
     * 缓存带设置版本（条目 35）：每条缓存记下计算时的 qualitySetting，
     * 设置变化后旧缓存一律作废重算。原来只按模型实例缓存，改档位后
     * 已预加载模型仍按旧档位钉死，要等新模型或重启。
     */
    private static final class PinnedEntry {
        final String setting;
        final List<Object> list;

        PinnedEntry(String setting, List<Object> list) {
            this.setting = setting;
            this.list = list;
        }
    }

    private static final Map<Object, PinnedEntry> PINNED =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final java.util.Set<Class<?>> HOOKED_MODEL_CLASSES =
            Collections.newSetFromMap(new WeakHashMap<>());
    /** 已做过模型发现的播放器实例，避免每次 play 回调都遍历对象图。 */
    private static final java.util.Set<Object> DISCOVERED_PLAYERS =
            Collections.newSetFromMap(new WeakHashMap<>());
    /*
     * 已钉死过的 SimVideoUrlModel 实例及其原始状态（条目 35）：
     * 保存截断前的完整 bitRate 列表与 hit 字段原值，改回 auto 或换
     * 档位时先恢复原列表再按新设置重钉 —— 原来破坏性截断后恢复不了。
     */
    private static final class SimState {
        final String setting;
        final List<Object> originalBitRates;
        final Object originalHitBitrate;
        final boolean hasHitBitrate;
        final Object originalHitDashBitrate;
        final boolean hasHitDashBitrate;

        SimState(
                String setting,
                List<Object> originalBitRates,
                Object originalHitBitrate,
                boolean hasHitBitrate,
                Object originalHitDashBitrate,
                boolean hasHitDashBitrate
        ) {
            this.setting = setting;
            this.originalBitRates = originalBitRates;
            this.originalHitBitrate = originalHitBitrate;
            this.hasHitBitrate = hasHitBitrate;
            this.originalHitDashBitrate = originalHitDashBitrate;
            this.hasHitDashBitrate = hasHitDashBitrate;
        }
    }

    private static final Map<Object, SimState> PINNED_SIM =
            Collections.synchronizedMap(new WeakHashMap<>());
    /** 钉死过程的重入守卫：防止被钩方法在哈希表运算中递归触发。 */
    private static final ThreadLocal<Boolean> IN_SIM_PIN =
            ThreadLocal.withInitial(() -> Boolean.FALSE);
    /*
     * 方法/字段查找的按类+名字缓存，含负结果（抄 FeedContentTracker 的
     * FIELD_CACHE/METHOD_CACHE 模式）：探测回退链每个候选名只查一次，
     * 不存在也缓存（containsKey 区分「没查过」和「查过但不存在」），
     * 否则每次钉死计算都对每个缺失候选重新全表扫描一遍。
     */
    private static final Map<Class<?>, Map<String, Field>> FIELD_CACHE =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Class<?>, Map<String, Method>> METHOD_CACHE =
            Collections.synchronizedMap(new WeakHashMap<>());
    /** 对象图遍历用的实例字段清单按类缓存（含父类），避免每节点重扫 declaredFields。 */
    private static final Map<Class<?>, List<Field>> INSTANCE_FIELDS_CACHE =
            Collections.synchronizedMap(new WeakHashMap<>());
    /** 首次模型发现汇总只打一条（D 级，详细日志才转发）。 */
    private static final AtomicBoolean DISCOVERY_LOGGED = new AtomicBoolean(false);
    /** 安装期真实结果，给 DouyinModule 的 subsystemFailure/HookHealth 复核用。 */
    private static volatile boolean installedOk;
    private static volatile String installFailure = "画质锁定未装载";

    static boolean isInstalled() {
        return installedOk;
    }

    static String installFailure() {
        return installFailure;
    }
    /** 入口钩子诊断样本：前若干次调用把方法名和参数类型打出来。 */
    private static volatile int entrySamples;

    private static volatile DouyinModule module;
    private static volatile String qualitySetting = FilterPreferences.DEFAULT_VIDEO_QUALITY;
    private static volatile boolean moduleEnabled = true;
    private static volatile boolean guardLogged;
    /*
     * 偏好监听器静态持有（条目 35）：SharedPreferences 只弱引用监听器，
     * 原来传匿名 lambda 不保存引用，有被 GC 后改设置不再生效的风险。
     * prefs 本身也静态持有，换新 prefs 时先注销旧的。
     */
    private static SharedPreferences qualityPreferences;
    private static final SharedPreferences.OnSharedPreferenceChangeListener
            PREFERENCE_LISTENER = (prefs, key) -> readPreferences(prefs);

    // -------------------------------------------------------------- 实机调试设施
    // 通过 system property 动态开关各钉死分层，格式 "sim=0,list=1,query=0"，如：
    //   adb shell setprop debug.dxr.quality "sim=0"
    // 便于不重新构建安装就能二分定位问题层。
    // 构建类型门控（条目 48）：正式包（release）完全不读 setprop、
    // 不写 dump 文件，各分层恒开；只有 debug 包保留诊断设施。
    private static final boolean DIAGNOSTICS_ENABLED =
            com.knightlsy.douyin.BuildConfig.DEBUG;
    private static volatile long flagsReadAt;
    private static volatile Map<String, Boolean> layerFlags;
    private static volatile boolean flagsLogged;

    private static boolean layerEnabled(String key) {
        if (!DIAGNOSTICS_ENABLED) {
            return true;
        }
        Map<String, Boolean> flags = layerFlags;
        long now = System.currentTimeMillis();
        if (flags == null || now - flagsReadAt > 1000) {
            flags = readLayerFlags();
            layerFlags = flags;
            flagsReadAt = now;
        }
        Boolean enabled = flags.get(key);
        return enabled == null || enabled;
    }

    private static Map<String, Boolean> readLayerFlags() {
        Map<String, Boolean> out = new HashMap<>();
        String raw = null;
        try {
            Method get = Class.forName("android.os.SystemProperties")
                    .getMethod("get", String.class, String.class);
            raw = (String) get.invoke(null, "debug.dxr.quality", "");
        } catch (Throwable error) {
            if (!flagsLogged) {
                flagsLogged = true;
                Log.w(DouyinModule.TAG, "quality flag prop unavailable", error);
            }
        }
        if (raw != null && !raw.isEmpty()) {
            for (String pair : raw.split("[,;\\s]+")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                out.put(pair.substring(0, eq), !"0".equals(pair.substring(eq + 1)));
            }
            if (!flagsLogged) {
                flagsLogged = true;
                Log.i(DouyinModule.TAG, "quality flags active: " + raw);
            }
        }
        return out;
    }

    /** 文件转储计数与上限：写进抖音内部缓存，root 可读，绕开 logd 的丢失。 */
    private static volatile int fileDumps;

    /** 转储开关：默认关闭，通过 debug.dxr.quality "dump=1" 显式开启。 */
    private static boolean dumpEnabled() {
        if (!DIAGNOSTICS_ENABLED) {
            return false;
        }
        layerEnabled("probe");
        Map<String, Boolean> flags = layerFlags;
        return flags != null && Boolean.TRUE.equals(flags.get("dump"));
    }

    private static void dumpLine(String line) {
        if (fileDumps >= 400 || !dumpEnabled()) {
            return;
        }
        fileDumps++;
        try {
            java.io.File file = new java.io.File(
                    "/data/data/com.ss.android.ugc.aweme/cache/dxr_quality_dump.txt");
            try (java.io.Writer writer = new java.io.FileWriter(file, true)) {
                writer.write(System.currentTimeMillis() + " " + line + "\n");
            }
        } catch (Throwable ignored) {
            // 文件诊断失败不影响功能。
        }
    }

    private QualityHooks() {
    }

    static void install(
            DouyinModule host,
            ClassLoader loader,
            SharedPreferences preferences
    ) {
        module = host;
        readPreferences(preferences);
        synchronized (QualityHooks.class) {
            if (qualityPreferences != null && qualityPreferences != preferences) {
                try {
                    qualityPreferences.unregisterOnSharedPreferenceChangeListener(
                            PREFERENCE_LISTENER
                    );
                } catch (RuntimeException ignored) {
                    // 旧远程偏好桥已死，下面换新的。
                }
            }
            qualityPreferences = preferences;
            if (preferences != null) {
                preferences.registerOnSharedPreferenceChangeListener(PREFERENCE_LISTENER);
            }
        }

        installedOk = false;
        installFailure = "画质锁定装载未完成";
        int hooked = 0;
        // 引擎候选类聚合：三个是同一引擎的版本变体，缺一两个是常态，
        // 逐个记 W 只是噪音。三个全灭才一条固定键 W；部分命中一条 INFO 汇总。
        int enginePresent = 0;
        StringBuilder engineAbsent = new StringBuilder();
        for (String className : ENGINE_CLASSES) {
            try {
                Class<?> type = Class.forName(className, false, loader);
                enginePresent++;
                hooked += hookEngineEntry(type);
            } catch (ClassNotFoundException ignored) {
                host.log(Log.DEBUG, DouyinModule.TAG, "engine class absent: " + className);
                if (engineAbsent.length() > 0) {
                    engineAbsent.append(',');
                }
                engineAbsent.append(className.substring(className.lastIndexOf('.') + 1));
            } catch (Throwable error) {
                enginePresent++;
                host.log(Log.WARN, DouyinModule.TAG,
                        "quality hook failed for " + className, error);
            }
        }
        if (enginePresent == 0) {
            HookFailure.record(HookFailure.TARGET_ABSENT,
                    "TTVideoEngine 候选类全部不存在（" + engineAbsent + "）");
        } else if (engineAbsent.length() > 0) {
            HookLog.i(DouyinModule.TAG, "引擎候选类部分命中: 在 " + enginePresent
                    + "/" + ENGINE_CLASSES.length + "，缺 " + engineAbsent);
        }

        // 模型基类直接安装期挂钩：即使引擎入口换了方法名，只要引擎查询
        // VideoModel 的档位列表，钉死就会生效。
        try {
            Class<?> modelType = Class.forName(VIDEO_MODEL_CLASS, false, loader);
            hooked += hookModelClass(modelType);
        } catch (ClassNotFoundException error) {
            host.log(Log.WARN, DouyinModule.TAG,
                    "video model class absent: " + VIDEO_MODEL_CLASS);
            HookFailure.record(HookFailure.TARGET_ABSENT, VIDEO_MODEL_CLASS + "#hook");
        } catch (Throwable error) {
            host.log(Log.WARN, DouyinModule.TAG,
                    "video model hook failed", error);
        }

        // 应用层模型：预加载的画质在 SimVideoUrlModel 里就被预选，
        // 引擎层钉死覆盖不到，这里直接把 bitRate 列表替换成目标档位。
        try {
            Class<?> simType = Class.forName(SIM_MODEL_CLASS, false, loader);
            hooked += hookSimUrlModel(simType);
        } catch (ClassNotFoundException error) {
            host.log(Log.WARN, DouyinModule.TAG, "sim url model absent");
            HookFailure.record(HookFailure.TARGET_ABSENT, SIM_MODEL_CLASS + "#hook");
        } catch (Throwable error) {
            host.log(Log.WARN, DouyinModule.TAG, "sim url model hook failed", error);
        }

        host.log(Log.INFO, DouyinModule.TAG,
                "installed " + hooked + " video-quality entry hooks (setting="
                        + qualitySetting + ")");
        installedOk = hooked > 0;
        installFailure = installedOk ? null
                : "引擎/模型/Sim 全部入口未命中，清晰度钉死不会生效";
        if (hooked == 0) {
            // 全部入口未命中：钉死完全不会生效，必须显式留痕。
            host.log(Log.WARN, DouyinModule.TAG,
                    "画质锁定全部入口未命中，清晰度钉死不会生效");
            HookFailure.record(HookFailure.TARGET_ABSENT, "画质锁定全部入口未命中");
        }
        dumpLine("INSTALL setting=" + qualitySetting);
    }

    /** SimVideoUrlModel 的无参方法都作为触发点：首次调用时把档位列表钉死到字段里。 */
    private static int hookSimUrlModel(Class<?> type) {
        int count = 0;
        for (Method method : type.getDeclaredMethods()) {
            if (method.getParameterCount() != 0
                    || Modifier.isStatic(method.getModifiers())
                    || Modifier.isAbstract(method.getModifiers())
                    || Modifier.isNative(method.getModifiers())) {
                continue;
            }
            String name = method.getName();
            // hashCode/toString 会被哈希表、日志等基础机制高频调用，
            // 挂钩它们既拖速度又容易和 PINNED_SIM 的键运算形成重入。
            if ("hashCode".equals(name) || "toString".equals(name)) {
                continue;
            }
            module.hook(method)
                    .setId("douyin-quality-sim-" + method.toGenericString())
                    .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        // enforcing 是 volatile 读，先判它：auto（默认）时
                        // 每个 Sim 无参方法调用立刻透传（条目 37）。
                        if (enforcing() && layerEnabled("sim") && !IN_SIM_PIN.get()) {
                            IN_SIM_PIN.set(Boolean.TRUE);
                            try {
                                pinSimModelOnce(chain.getThisObject());
                            } finally {
                                IN_SIM_PIN.set(Boolean.FALSE);
                            }
                        }
                        return chain.proceed();
                    });
            count++;
        }
        return count;
    }

    private static void pinSimModelOnce(Object model) {
        if (model == null || !enforcing()) {
            return;
        }
        String setting = qualitySetting;
        synchronized (PINNED_SIM) {
            SimState state = PINNED_SIM.get(model);
            if (state != null && setting.equals(state.setting)) {
                return;
            }
            if (state != null) {
                // 设置已变化：先恢复原始完整列表，再按新档位重钉（条目 35）。
                PINNED_SIM.remove(model);
                restoreSimModel(model, state);
            }
        }
        Field bitRateField = cachedField(model.getClass(), "bitRate");
        if (bitRateField == null) {
            // 结构变了就没有可钉死的字段，标记完成避免反复反射。
            synchronized (PINNED_SIM) {
                PINNED_SIM.put(model,
                        new SimState(setting, null, null, false, null, false));
            }
            HookFailure.record(HookFailure.FIELD_ABSENT, "SimVideoUrlModel#bitRate");
            return;
        }
        Object raw;
        try {
            raw = bitRateField.get(model);
        } catch (ReflectiveOperationException | RuntimeException error) {
            HookFailure.record(HookFailure.ACCESS_DENIED, "SimVideoUrlModel#bitRate", error);
            return;
        }
        if (!(raw instanceof List<?> variants) || variants.isEmpty()) {
            // 列表还没填好，等下一次方法调用再试。
            return;
        }
        // 截断前保存原始完整列表与 hit 字段原值（条目 35），
        // 改回 auto/换档位时靠它恢复，不再破坏性截断。
        SimState state = captureSimState(model, setting, variants);
        synchronized (PINNED_SIM) {
            PINNED_SIM.put(model, state);
        }
        if (variants.size() < 2) {
            return;
        }

        int target = targetHeight();
        if (simDumpSamples < 10) {
            simDumpSamples++;
            logSimDump(model, variants);
        }
        int bestHeight = -1;
        for (Object variant : variants) {
            int height = simEntryHeight(variant);
            if (height <= 0) {
                continue;
            }
            if (target == Integer.MAX_VALUE) {
                bestHeight = Math.max(bestHeight, height);
            } else if (height == target) {
                bestHeight = target;
                break;
            } else if (height < target) {
                if (bestHeight < 0 || bestHeight > target || bestHeight < height) {
                    bestHeight = height;
                }
            } else if (bestHeight < 0 || bestHeight > target) {
                if (bestHeight < 0 || height < bestHeight) {
                    bestHeight = height;
                }
            }
        }
        if (bestHeight <= 0) {
            checkVariantHeightsOnce(variants);
            return;
        }

        List<Object> kept = new ArrayList<>();
        for (Object variant : variants) {
            int height = simEntryHeight(variant);
            // 高度解析不出来的条目（DASH 音轨等）必须原样保留，
            // 丢掉它们会导致 DASH 音视频配对失败、播放无声。
            if (height <= 0 || height == bestHeight) {
                kept.add(variant);
            }
        }
        if (kept.isEmpty() || kept.size() == variants.size()) {
            return;
        }

        try {
            bitRateField.set(model, new ArrayList<>(kept));
            // hitBitrate 与 hitDashVideoBitrate 的字段类型不同（普通条目与
            // DASH 条目是两个混淆类），各自只在保留列表里找到同类型条目时
            // 才同步，避免 DASH 场景音视频配对失效。
            syncSimHitField(model, "hitBitrate", kept);
            syncSimHitField(model, "hitDashVideoBitrate", kept);
        } catch (ReflectiveOperationException | RuntimeException error) {
            Log.w(DouyinModule.TAG, "quality sim pin failed", error);
            synchronized (PINNED_SIM) {
                PINNED_SIM.remove(model);
            }
            return;
        }
        StringBuilder available = new StringBuilder();
        for (Object variant : variants) {
            if (available.length() > 0) {
                available.append(',');
            }
            int height = simEntryHeight(variant);
            available.append(height > 0 ? height + "p" : "nonvideo");
        }
        Log.i(DouyinModule.TAG, "quality pinned(sim) target=" + describeTarget(target)
                + " kept=" + bestHeight + "p variants=" + kept.size() + "/" + variants.size()
                + " available=[" + available + "]");
    }

    /** 截断前快照 Sim 模型原始状态；hit 字段读不到就标记为无，恢复时不动它。 */
    private static SimState captureSimState(
            Object model,
            String setting,
            List<?> variants
    ) {
        Object hit = null;
        boolean hasHit = false;
        Object hitDash = null;
        boolean hasHitDash = false;
        try {
            Field hitField = cachedField(model.getClass(), "hitBitrate");
            if (hitField != null) {
                hit = hitField.get(model);
                hasHit = true;
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // 读不到原值就不恢复这个字段，列表恢复是主要部分。
        }
        try {
            Field hitDashField = cachedField(model.getClass(), "hitDashVideoBitrate");
            if (hitDashField != null) {
                hitDash = hitDashField.get(model);
                hasHitDash = true;
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // 同上。
        }
        return new SimState(
                setting,
                new ArrayList<>(variants),
                hit,
                hasHit,
                hitDash,
                hasHitDash
        );
    }

    /** 把 Sim 模型恢复到钉死前的原始列表与 hit 字段（条目 35）。 */
    private static void restoreSimModel(Object model, SimState state) {
        if (model == null || state == null || state.originalBitRates == null) {
            return;
        }
        try {
            Field bitRateField = cachedField(model.getClass(), "bitRate");
            if (bitRateField != null) {
                bitRateField.set(model, new ArrayList<>(state.originalBitRates));
            }
            if (state.hasHitBitrate) {
                Field hitField = cachedField(model.getClass(), "hitBitrate");
                if (hitField != null) {
                    hitField.set(model, state.originalHitBitrate);
                }
            }
            if (state.hasHitDashBitrate) {
                Field hitDashField =
                        cachedField(model.getClass(), "hitDashVideoBitrate");
                if (hitDashField != null) {
                    hitDashField.set(model, state.originalHitDashBitrate);
                }
            }
        } catch (ReflectiveOperationException | RuntimeException error) {
            Log.w(DouyinModule.TAG, "quality sim restore failed", error);
        }
    }

    /** 设置变化时恢复全部已钉死 Sim 模型并清空登记，下次调用按新设置重钉。 */
    private static void restoreAllSimModels() {
        java.util.Map<Object, SimState> snapshot;
        synchronized (PINNED_SIM) {
            snapshot = new java.util.IdentityHashMap<>(PINNED_SIM);
            PINNED_SIM.clear();
        }
        for (java.util.Map.Entry<Object, SimState> entry : snapshot.entrySet()) {
            restoreSimModel(entry.getKey(), entry.getValue());
        }
        if (!snapshot.isEmpty()) {
            Log.i(DouyinModule.TAG,
                    "quality setting changed: restored " + snapshot.size()
                            + " sim model(s) to original bitrate lists");
        }
    }

    /**
     * 把 Sim 模型的 hit 字段同步到保留列表里的最高码率条目。只考虑与字段
     * 类型匹配的条目（bitRate 列表里普通条目与 DASH 条目类型不同），
     * 找不到匹配就不动原值。
     */
    private static void syncSimHitField(Object model, String fieldName, List<Object> kept) {
        Field field = cachedField(model.getClass(), fieldName);
        if (field == null) {
            return;
        }
        Object best = null;
        int bestBitrate = Integer.MIN_VALUE;
        for (Object candidate : kept) {
            if (!field.getType().isInstance(candidate)) {
                continue;
            }
            Object value = invokeNoArgQuiet(candidate, "getBitRate");
            int bitrate = value instanceof Number number ? number.intValue() : Integer.MIN_VALUE;
            if (bitrate > bestBitrate) {
                bestBitrate = bitrate;
                best = candidate;
            }
        }
        if (best != null) {
            try {
                field.set(model, best);
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // 同步失败只影响 hit 预选，列表过滤仍然是主要钉死手段。
            }
        }
    }

    private static int simEntryHeight(Object entry) {
        if (mediaTypeOf(entry) != 0) {
            return -1;
        }
        Object value = invokeNoArgQuiet(entry, "getVideoHeight");
        if (value instanceof Integer height && height > 0) {
            return height;
        }
        return -1;
    }

    /** Sim 层诊断样本数。 */
    private static volatile int simDumpSamples;

    /** 诊断：打印 Sim 模型的条目类型与 DASH 相关字段，定位音视频配对。 */
    private static void logSimDump(Object model, List<?> variants) {
        StringBuilder entries = new StringBuilder();
        int limit = Math.min(4, variants.size());
        for (int index = 0; index < limit; index++) {
            Object entry = variants.get(index);
            entries.append(index).append(":cls=").append(entry.getClass().getName())
                    .append(",br=").append(invokeNoArgQuiet(entry, "getBitRate"))
                    .append(",h=").append(simEntryHeight(entry)).append(' ');
        }
        Log.i(DouyinModule.TAG, "quality sim dump: model=" + model.getClass().getName()
                + " entries=[" + entries + "]"
                + " hitBitrate=" + describeRef(model, "hitBitrate")
                + " hitDashVideoBitrate=" + describeRef(model, "hitDashVideoBitrate")
                + " hitDashAudioBitrate=" + describeRef(model, "hitDashAudioBitrate")
                + " audioBitrate=" + describeRef(model, "audioBitrate")
                + " dashVideoInfo=" + describeRef(model, "dashVideoInfo")
                + " silentPlay=" + readFieldQuiet(model, "silentPlay"));
        dumpLine("SIM model=" + model.getClass().getName()
                + " entries=[" + entries + "]"
                + " hitBitrate=" + describeRef(model, "hitBitrate")
                + " hitDashVideoBitrate=" + describeRef(model, "hitDashVideoBitrate")
                + " hitDashAudioBitrate=" + describeRef(model, "hitDashAudioBitrate")
                + " audioBitrate=" + describeRef(model, "audioBitrate")
                + " dashVideoInfo=" + describeRef(model, "dashVideoInfo")
                + " silentPlay=" + readFieldQuiet(model, "silentPlay"));
    }

    private static String describeRef(Object model, String fieldName) {
        Object value = readFieldQuiet(model, fieldName);
        if (value == null) {
            return "null";
        }
        String text = String.valueOf(value);
        if (text.length() > 40) {
            text = text.substring(0, 40) + "...";
        }
        return value.getClass().getSimpleName() + "(" + text + ")";
    }

    /** 按类与字段名缓存查找（findField 已含负结果缓存），这里只补 setAccessible。 */
    private static Field cachedField(Class<?> type, String name) {
        Field field = findField(type, name);
        if (field == null) {
            return null;
        }
        try {
            field.setAccessible(true);
            return field;
        } catch (RuntimeException ignored) {
            // 不把「被拒」写进查找缓存冒充「不存在」：调用方按字段不可用处理。
            return null;
        }
    }

    private static void readPreferences(SharedPreferences preferences) {
        boolean previousEnabled = moduleEnabled;
        String previousSetting = qualitySetting;
        moduleEnabled = FilterPreferences.readModuleEnabled(preferences);
        qualitySetting = FilterPreferences.readVideoQuality(preferences);
        if (previousEnabled != moduleEnabled
                || !previousSetting.equals(qualitySetting)) {
            // 设置变化立刻生效（条目 35）：清钉死缓存、恢复 Sim 原列表。
            // 已预加载模型下一次查询/Sim 方法调用时按新档位重算；
            // 改回 auto 后恢复的是完整档位列表，不再残留旧截断。
            PINNED.clear();
            restoreAllSimModels();
            guardLogged = false;
            Log.i(DouyinModule.TAG,
                    "quality setting changed: " + previousSetting
                            + " -> " + qualitySetting
                            + ", moduleEnabled=" + moduleEnabled);
        }
    }

    private static int hookEngineEntry(Class<?> type) {
        int count = 0;
        for (Method method : type.getDeclaredMethods()) {
            if (method.getParameterCount() != 1
                    || Modifier.isStatic(method.getModifiers())
                    || Modifier.isAbstract(method.getModifiers())) {
                continue;
            }
            String name = method.getName();
            boolean entry = false;
            for (String candidate : MODEL_ENTRY_METHODS) {
                entry |= candidate.equals(name);
            }
            if (!entry) {
                continue;
            }
            module.hook(method)
                    .setId("douyin-quality-entry-" + method.toGenericString())
                    .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object argument = chain.getArgs().get(0);
                        Object model = extractVideoModel(argument);
                        if (entrySamples < 10) {
                            entrySamples++;
                            Log.i(DouyinModule.TAG, "quality entry: " + method.getName()
                                    + " arg=" + (argument == null
                                    ? "null"
                                    : argument.getClass().getName())
                                    + (model == null ? "" : " model=true"));
                        }
                        if (model != null) {
                            disableAdaptive(model);
                            hookModelClass(model.getClass());
                        }
                        return chain.proceed();
                    });
            count++;
        }
        return count;
    }

    /**
     * 播放跟踪发现的播放器实例（如 MTTVideoEngine，继承自 TTVideoEngine）。
     * 从它身上取出当前 VideoModel 并挂上查询钩子；抖音升级把模型入口换成
     * 别的方法名时，这条运行时发现的路径仍然有效。
     */
    static void onEngineObserved(Object player) {
        DouyinModule host = module;
        if (host == null || player == null) {
            return;
        }
        if (!guardLogged) {
            guardLogged = true;
            Log.i(DouyinModule.TAG, "quality guard state: setting=" + qualitySetting
                    + ", enforcing=" + enforcing());
        }
        if (!enforcing()) {
            return;
        }
        synchronized (DISCOVERED_PLAYERS) {
            if (!DISCOVERED_PLAYERS.add(player)) {
                return;
            }
        }
        Map<Object, Boolean> seen = java.util.Collections.synchronizedMap(
                new java.util.IdentityHashMap<>());
        Class<?> found = null;
        try {
            found = discoverModels(player, 0, seen);
        } catch (Throwable error) {
            Log.w(DouyinModule.TAG, "quality engine discovery failed", error);
        }
        // 首次发现结束打一条汇总（D 级）：这条运行时发现是兜底路径，
        // 找到/没找到都不代表画质锁定失效（引擎入口+模型基类钩子才是主路径），
        // 默认不该每进程刷一条；开详细日志排查时仍能看到扫描结果。
        if (DISCOVERY_LOGGED.compareAndSet(false, true)) {
            HookLog.d(DouyinModule.TAG, "模型发现汇总：扫描 " + seen.size()
                    + " 节点，模型=" + (found == null
                    ? "未找到（兜底路径，入口钩子仍在）" : found.getName()));
        }
    }

    /**
     * 沿对象图找出实现了 getVideoInfoList 的模型并挂钩，深度和数量都有限制。
     * 找到即逐层短路返回模型类（找不到返回 null）——原来找到后仍把整棵
     * 对象图扫完，每个节点都白付一轮反射探测。
     */
    private static Class<?> discoverModels(
            Object node,
            int depth,
            Map<Object, Boolean> seen
    ) {
        if (node == null || depth > 3 || seen.size() > 120) {
            return null;
        }
        if (seen.put(node, Boolean.TRUE) != null) {
            return null;
        }
        Class<?> type = node.getClass();
        if (looksLikeVideoModel(node)) {
            hookModelClass(type);
            return type;
        }
        Object model = invokeNoArgQuiet(node, "getVideoModel");
        if (looksLikeVideoModel(model)) {
            hookModelClass(model.getClass());
            return model.getClass();
        }
        for (Field field : instanceFields(type)) {
            if (field.getType().isPrimitive()) {
                continue;
            }
            try {
                field.setAccessible(true);
                Class<?> found = discoverModels(field.get(node), depth + 1, seen);
                if (found != null) {
                    return found;
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // 对象图随版本变化，读不出来的字段直接跳过。
            }
        }
        return null;
    }

    /** PlayItem／PreloaderItem 这类包装对象会包一层 VideoModel，逐个尝试拆出真正的模型。 */
    private static Object extractVideoModel(Object candidate) {
        if (looksLikeVideoModel(candidate)) {
            return candidate;
        }
        return unwrapModelContainer(candidate);
    }

    private static Object unwrapModelContainer(Object container) {
        if (container == null) {
            return null;
        }
        Object nested = invokeNoArgQuiet(container, "getVideoModel");
        if (looksLikeVideoModel(nested)) {
            return nested;
        }
        for (Field field : instanceFields(container.getClass())) {
            try {
                field.setAccessible(true);
                Object value = field.get(container);
                if (looksLikeVideoModel(value)) {
                    return value;
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // 包装结构随版本变化，字段读不出来就跳过。
            }
        }
        return null;
    }

    private static boolean looksLikeVideoModel(Object value) {
        return value != null && findNoArgMethod(value.getClass(), "getVideoInfoList") != null;
    }

    /** @return 本次新挂上的钩子数（已挂过/挂不了返回 0），安装期并入 hooked 汇总。 */
    private static int hookModelClass(Class<?> type) {
        DouyinModule host = module;
        if (host == null) {
            return 0;
        }
        Class<?> videoInfoType;
        try {
            videoInfoType = Class.forName(VIDEO_INFO_CLASS, false, type.getClassLoader());
        } catch (ClassNotFoundException error) {
            return 0;
        }

        synchronized (HOOKED_MODEL_CLASSES) {
            if (!HOOKED_MODEL_CLASSES.add(type)) {
                return 0;
            }
        }

        int count = 0;
        StringBuilder names = new StringBuilder();
        for (Class<?> current = type; current != null && current != Object.class;
                current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (Modifier.isStatic(method.getModifiers())
                        || Modifier.isAbstract(method.getModifiers())
                        || Modifier.isNative(method.getModifiers())) {
                    continue;
                }
                String name = method.getName();
                try {
                    if ("getVideoInfoList".equals(name) && method.getParameterCount() == 0) {
                        hookVideoInfoList(method);
                        count++;
                        names.append(name).append(' ');
                    } else if ("getSupportResolutions".equals(name)
                            && method.getParameterCount() == 0
                            && method.getReturnType().isArray()) {
                        hookSupportResolutions(method);
                        count++;
                        names.append(name).append(' ');
                    } else if (method.getReturnType() == videoInfoType) {
                        hookVideoInfoQuery(method);
                        count++;
                        names.append(name).append(' ');
                    }
                } catch (Throwable error) {
                    host.log(Log.WARN, DouyinModule.TAG,
                            "model hook failed: " + method, error);
                }
            }
        }
        Log.i(DouyinModule.TAG,
                "quality model hooks installed: " + type.getName() + " (" + count + ")"
                        + " methods=[" + names + "]");
        return count;
    }

    /** 模型档位查询的样本数：前几次把可用档位打出来，便于实机诊断。 */
    private static volatile int querySamples;
    /** 全字段转储的样本数。 */
    private static volatile int dumpSamples;

    private static void hookVideoInfoList(Method method) {
        module.hook(method)
                .setId("douyin-quality-list-" + method.toGenericString())
                .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    if (!(result instanceof List<?> original) || original.isEmpty()) {
                        return result;
                    }
                    if (querySamples < 5) {
                        querySamples++;
                        Log.i(DouyinModule.TAG, describeVariants(
                                chain.getThisObject(), original));
                    }
                    if (dumpSamples < 8) {
                        dumpSamples++;
                        dumpLine("MODEL " + dumpFields(chain.getThisObject()));
                        int limit = Math.min(6, original.size());
                        for (int index = 0; index < limit; index++) {
                            dumpLine("ENTRY" + index + " " + dumpFields(original.get(index)));
                        }
                    }
                    if (original.size() < 2 || !layerEnabled("list")) {
                        return result;
                    }
                    List<Object> pinned = ensurePinned(chain.getThisObject(), original);
                    // 返回可变副本：引擎侧万一要排序或增删，也不会碰到缓存本体。
                    return pinned == null ? result : new ArrayList<>(pinned);
                });
    }

    private static String describeVariants(Object model, List<?> variants) {
        StringBuilder heights = new StringBuilder();
        for (Object variant : variants) {
            if (heights.length() > 0) {
                heights.append(',');
            }
            int height = videoHeightOf(variant);
            String codec = stringField(variant, "mCodecType");
            heights.append(height > 0 ? height + "p" : "nonvideo")
                    .append(codec == null ? "" : "/" + codec)
                    .append(mediaTypeOf(variant) != 0 ? "/audio" : "");
        }
        return "quality model queried: class=" + model.getClass().getName()
                + " variants=" + variants.size() + " heights=[" + heights + "]"
                + " setting=" + qualitySetting;
    }

    private static void hookSupportResolutions(Method method) {
        module.hook(method)
                .setId("douyin-quality-resolutions-" + method.toGenericString())
                .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    if (!(result instanceof Object[] original) || original.length < 2
                            || !layerEnabled("res")) {
                        return result;
                    }
                    Object model = chain.getThisObject();
                    List<Object> pinned = pinnedOf(model);
                    if (pinned == null || pinned.isEmpty()) {
                        return result;
                    }
                    Object replacement = resolutionsOf(pinned, original.getClass()
                            .getComponentType());
                    return replacement == null ? result : replacement;
                });
    }

    /** 查询替换的日志样本数。 */
    private static volatile int replaceSamples;

    private static void hookVideoInfoQuery(Method method) {
        final String name = method.getName();
        module.hook(method)
                .setId("douyin-quality-info-" + method.toGenericString())
                .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    if (result == null || !layerEnabled("query")) {
                        return result;
                    }
                    List<Object> pinned = pinnedOf(chain.getThisObject());
                    if (pinned == null || pinned.isEmpty() || pinned.contains(result)) {
                        return result;
                    }
                    Object replacement = pickReplacement(pinned, result);
                    if (replacement != result) {
                        if (replaceSamples < 40) {
                            replaceSamples++;
                            Log.i(DouyinModule.TAG, "quality query replaced: " + name
                                    + " from=[" + describeInfo(result) + "]"
                                    + " to=[" + describeInfo(replacement) + "]");
                        }
                        dumpLine("REPLACE " + name + " from=[" + describeInfo(result)
                                + "] to=[" + describeInfo(replacement) + "]");
                    }
                    return replacement == null ? result : replacement;
                });
    }

    // ------------------------------------------------------------------ 钉死结果

    /** 取当前设置版本下的钉死缓存；版本不符视为未计算（条目 35）。 */
    private static List<Object> cachedPinned(Object model) {
        synchronized (PINNED) {
            PinnedEntry entry = PINNED.get(model);
            if (entry == null || !qualitySetting.equals(entry.setting)) {
                return null;
            }
            return entry.list == NO_PIN ? null : entry.list;
        }
    }

    private static boolean hasCurrentPinnedEntry(Object model) {
        synchronized (PINNED) {
            PinnedEntry entry = PINNED.get(model);
            return entry != null && qualitySetting.equals(entry.setting);
        }
    }

    private static List<Object> pinnedOf(Object model) {
        if (model == null || !enforcing()) {
            return null;
        }
        if (hasCurrentPinnedEntry(model)) {
            return cachedPinned(model);
        }
        // 尚未计算（或设置已变化）：通过 getVideoInfoList 触发一次
        // 钉死计算（会走上面的钩子，按当前设置重算）。
        invokeNoArg(model, "getVideoInfoList");
        return cachedPinned(model);
    }

    private static List<Object> ensurePinned(Object model, List<?> original) {
        if (!enforcing()) {
            return null;
        }
        if (hasCurrentPinnedEntry(model)) {
            return cachedPinned(model);
        }

        String setting = qualitySetting;
        List<Object> pinned = computePinned(original);
        synchronized (PINNED) {
            PINNED.put(model,
                    new PinnedEntry(setting, pinned == null ? NO_PIN : pinned));
        }
        if (pinned != null) {
            Log.i(DouyinModule.TAG, describePin(targetHeight(), original, pinned));
        }
        return pinned;
    }

    private static String describePin(int target, List<?> original, List<?> pinned) {
        StringBuilder available = new StringBuilder();
        for (Object variant : original) {
            if (available.length() > 0) {
                available.append(',');
            }
            int height = videoHeightOf(variant);
            String codec = stringField(variant, "mCodecType");
            available.append(height > 0 ? height + "p" : "nonvideo")
                    .append(codec == null ? "" : "/" + codec)
                    .append(mediaTypeOf(variant) != 0 ? "/audio" : "");
        }
        Object sample = null;
        for (Object variant : pinned) {
            if (!isNonVideoStream(variant)) {
                sample = variant;
                break;
            }
        }
        if (sample == null) {
            sample = pinned.get(0);
        }
        String codec = stringField(sample, "mCodecType");
        return "quality pinned target=" + describeTarget(target)
                + " kept=" + videoHeightOf(sample) + "p"
                + (codec == null ? "" : "/" + codec)
                + " variants=" + pinned.size() + "/" + original.size()
                + " available=[" + available + "]";
    }

    private static String describeTarget(int target) {
        return target == Integer.MAX_VALUE ? "max" : target + "p";
    }

    private static boolean enforcing() {
        return moduleEnabled && !FilterPreferences.QUALITY_AUTO.equals(qualitySetting);
    }

    private static int targetHeight() {
        if (FilterPreferences.QUALITY_MAX.equals(qualitySetting)) {
            return Integer.MAX_VALUE;
        }
        try {
            return Integer.parseInt(qualitySetting);
        } catch (NumberFormatException ignored) {
            // 设置串既不是数字也不是 max/auto：钉死会完全不生效，原本零报错。
            if (!FilterPreferences.QUALITY_AUTO.equals(qualitySetting)) {
                HookFailure.record(HookFailure.PARSE_FAILED,
                        "QualityHooks#targetHeight:清晰度设置无效,钉死不会生效 setting="
                                + qualitySetting);
            }
            return 0;
        }
    }

    /**
     * 从原始档位里挑出目标清晰度：优先精确匹配；没有就取不高于目标的最大档；
     * 再没有（视频最高清晰度低于目标）就取可用的最低档。同一清晰度保留全部
     * 编码／帧率变体，编码选择仍交给引擎。
     *
     * <p>DASH 模式下音轨也会以 {@code VideoInfo} 形式混在列表里（mVHeight 为 0、
     * 编码为 aac/opus 等）。音轨条目一律原样保留，绝不参与档位竞争——
     * 过滤掉它们会导致视频完全无声。
     */
    private static List<Object> computePinned(List<?> variants) {
        int target = targetHeight();
        if (target <= 0 || variants == null || variants.size() < 2) {
            return null;
        }

        // 选择档位：精确匹配 > 不高于目标的最大档 > 高于目标的最小档。
        // 只有明确是视频流（能解析出高度且不是音频编码）的条目参与竞争。
        int bestHeight = -1;
        for (Object variant : variants) {
            if (isNonVideoStream(variant)) {
                continue;
            }
            int height = videoHeightOf(variant);
            if (height <= 0) {
                continue;
            }
            if (target == Integer.MAX_VALUE) {
                bestHeight = Math.max(bestHeight, height);
            } else if (height == target) {
                bestHeight = target;
                break;
            } else if (height < target) {
                if (bestHeight < 0 || bestHeight > target || bestHeight < height) {
                    bestHeight = height;
                }
            } else if (bestHeight < 0 || bestHeight > target) {
                if (bestHeight < 0 || height < bestHeight) {
                    bestHeight = height;
                }
            }
        }
        if (bestHeight <= 0) {
            checkVariantHeightsOnce(variants);
            return null;
        }

        List<Object> kept = new ArrayList<>();
        for (Object variant : variants) {
            if (isNonVideoStream(variant) || videoHeightOf(variant) == bestHeight) {
                kept.add(variant);
            }
        }
        if (kept.isEmpty() || kept.size() == variants.size()) {
            return null;
        }
        return Collections.unmodifiableList(kept);
    }

    /** 档位高度检查只跑一次的标记：不能每帧扫。 */
    private static volatile boolean variantHeightsChecked;

    /**
     * 首次检查档位列表：所有条目高度都解析不出来时告警一次，
     * 说明分辨率字段名可能已改版，钉死将选不出目标档位。
     */
    private static void checkVariantHeightsOnce(List<?> variants) {
        if (variantHeightsChecked || variants == null || variants.isEmpty()) {
            return;
        }
        variantHeightsChecked = true;
        for (Object variant : variants) {
            if (videoHeightOf(variant) > 0) {
                return;
            }
        }
        HookFailure.record(HookFailure.FIELD_TYPE,
                "VideoInfo#mVHeight:无法解析任何档位高度,字段名可能已改版");
    }

    /** 引擎想要的档位不在钉死集合里时，挑一个同编码、同清晰度的替代品。 */
    private static Object pickReplacement(List<Object> pinned, Object requested) {
        // 引擎要的是音轨等非视频条目时绝不能换成视频档位，否则音频管线
        // 拿到视频流就不会创建音频解码器，表现为完全无声。
        if (isNonVideoStream(requested)) {
            return requested;
        }
        String codec = stringField(requested, "mCodecType");
        // 编码不明的查询结果很可能是 DASH 音轨（字段布局与视频条目相同、
        // 高度继承自视频轨），替换它会弄丢音频流，宁可放过不替换。
        if (!isVideoCodec(codec)) {
            return requested;
        }
        Object best = null;
        int bestBitrate = Integer.MIN_VALUE;
        for (Object candidate : pinned) {
            // 钉死集合里保留着 DASH 音轨（防无声），替换视频查询时
            // 绝不能把音轨当替代品返回（批次1 第14项查缺：旧循环只比
            // 码率，音轨码率更高时会被选中，音频管线拿到视频查询结果
            // 反而错位）。同编码直返也要先确认是视频条目。
            if (isNonVideoStream(candidate)) {
                continue;
            }
            if (codec != null && codec.equals(stringField(candidate, "mCodecType"))) {
                return candidate;
            }
            int bitrate = intOrMin(candidate, "mBitrate", "mBitrateVer2");
            if (bitrate > bestBitrate) {
                bestBitrate = bitrate;
                best = candidate;
            }
        }
        return best;
    }

    private static Object resolutionsOf(List<Object> pinned, Class<?> componentType) {
        List<Object> distinct = new ArrayList<>();
        for (Object variant : pinned) {
            if (isNonVideoStream(variant)) {
                continue;
            }
            Object resolution = readFieldQuiet(variant, "mResolution");
            if (resolution == null || distinct.contains(resolution)) {
                continue;
            }
            distinct.add(resolution);
        }
        if (distinct.isEmpty()) {
            return null;
        }
        Object array = java.lang.reflect.Array.newInstance(componentType, distinct.size());
        for (int index = 0; index < distinct.size(); index++) {
            java.lang.reflect.Array.set(array, index, distinct.get(index));
        }
        return array;
    }

    // ------------------------------------------------------------------ 档位识别

    /**
     * 判断条目是否不是可钉死的视频档位：DASH 模式下音轨会以 VideoInfo 的形式
     * 出现在档位列表里（{@code mMediaType=1}、mVHeight/mVWidth 为 0，且带着
     * "360p" 的 mResolution 字符串）。识别依据按可信度排列：mMediaType >
     * 音频编码字符串 > 高度完全解析不出来。判定为非视频的条目一律原样保留
     * 且不被替换，否则会被当成 360P 档位过滤掉，导致视频完全无声。
     */
    private static boolean isNonVideoStream(Object variant) {
        if (mediaTypeOf(variant) != 0) {
            return true;
        }
        if (isAudioCodec(stringField(variant, "mCodecType"))) {
            return true;
        }
        return videoHeightOf(variant) <= 0;
    }

    /** 媒体类型：0=视频，1=音轨（DASH）。读不出时按 0（视频）处理。 */
    private static int mediaTypeOf(Object variant) {
        Object value = readFieldQuiet(variant, "mMediaType");
        if (value instanceof Number number) {
            return number.intValue();
        }
        return 0;
    }

    /** 常见音频编码关键字；VideoInfo 的 mCodecType 对音轨是 aac/mp4a/opus 等。 */
    private static boolean isAudioCodec(String codec) {
        if (codec == null || codec.isEmpty()) {
            return false;
        }
        String lower = codec.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("aac") || lower.contains("mp4a") || lower.contains("opus")
                || lower.contains("ac-3") || lower.contains("ec-3")
                || lower.contains("flac") || lower.contains("audio");
    }

    /** 明确的视频编码关键字；只有编码可确认是视频时才允许替换查询结果。 */
    private static boolean isVideoCodec(String codec) {
        if (codec == null || codec.isEmpty()) {
            return false;
        }
        String lower = codec.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("h264") || lower.contains("h265") || lower.contains("h266")
                || lower.contains("avc") || lower.contains("hevc")
                || lower.contains("av1") || lower.contains("bytevc");
    }

    /** 诊断：把一个条目的关键字段拼成可读字符串。 */
    private static String describeInfo(Object info) {
        if (info == null) {
            return "null";
        }
        return "cls=" + info.getClass().getSimpleName()
                + " h=" + videoHeightOf(info)
                + " codec=" + stringField(info, "mCodecType")
                + " br=" + intOrMin(info, "mBitrate", "mBitrateVer2")
                + " qtype=" + intField(info, "mQualityType")
                + " def=" + stringField(info, "mDefinition");
    }

    /** 诊断：反射打印对象的全部实例字段（截断长值），用于看清条目真实布局。 */
    private static String dumpFields(Object obj) {
        if (obj == null) {
            return "null";
        }
        StringBuilder out = new StringBuilder(obj.getClass().getName()).append(" {");
        for (Class<?> type = obj.getClass(); type != null && type != Object.class;
                type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    String value = String.valueOf(field.get(obj));
                    if (value.length() > 50) {
                        value = value.substring(0, 50) + "...";
                    }
                    out.append(field.getName()).append('=').append(value).append(' ');
                    if (out.length() > 1800) {
                        return out.append("...TRUNC}").toString();
                    }
                } catch (Throwable ignored) {
                    // 诊断专用，读不出的字段直接跳过。
                }
            }
        }
        return out.append('}').toString();
    }

    /**
     * 视频条目的“确凿”高度：只认分辨率字段和分辨率字符串，不做
     * {@code mQualityType} 粗映射兜底——音轨条目常带 qualityType 与 "360p"
     * 的 mResolution 字符串，兜底映射会把它误判成 360P 视频档而被过滤掉，
     * 导致无声。音轨（mMediaType!=0）直接返回 -1。
     */
    private static int videoHeightOf(Object variant) {
        if (mediaTypeOf(variant) != 0) {
            return -1;
        }
        Integer height = intField(variant, "mVHeight");
        if (height == null || height <= 0) {
            height = intField(variant, "mVHeightVer2");
        }
        if (height != null && height > 0) {
            return height;
        }
        String[] textFields = {
                "mResolutionStr", "mDefinition", "mDefinitionVer2",
                "mQuality", "mQualityVer2", "mQualityDesc"
        };
        for (String field : textFields) {
            int parsed = parseHeight(stringField(variant, field));
            if (parsed > 0) {
                return parsed;
            }
        }
        Object resolution = readFieldQuiet(variant, "mResolution");
        if (resolution != null) {
            int parsed = parseHeight(stringField(resolution, "resolution"));
            if (parsed > 0) {
                return parsed;
            }
            parsed = parseHeight(resolution.toString());
            if (parsed > 0) {
                return parsed;
            }
        }
        return -1;
    }

    private static int parseHeight(String value) {
        if (value == null || value.isEmpty()) {
            return -1;
        }
        Matcher k = K_PATTERN.matcher(value);
        if (k.find()) {
            try {
                switch (Integer.parseInt(k.group(1))) {
                    case 2:
                        return 1440;
                    case 4:
                        return 2160;
                    case 8:
                        return 4320;
                    default:
                        break;
                }
            } catch (NumberFormatException ignored) {
                // 继续按普通数字解析。
            }
        }
        Matcher matcher = HEIGHT_PATTERN.matcher(value);
        if (matcher.find()) {
            try {
                int height = Integer.parseInt(matcher.group(1));
                if (height >= 144 && height <= 4320) {
                    return height;
                }
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }
        return -1;
    }

    /** 关掉 VideoRef 上的自适应标记，尽力而为，失败不影响主流程。 */
    private static void disableAdaptive(Object model) {
        if (!enforcing() || !layerEnabled("adaptive")) {
            return;
        }
        for (String refField : new String[]{"videoRef", "vodVideoRef"}) {
            Object ref = readFieldQuiet(model, refField);
            if (ref == null) {
                continue;
            }
            try {
                Field adaptive = findField(ref.getClass(), "mEnableAdaptive");
                if (adaptive != null && adaptive.getType() == boolean.class) {
                    adaptive.setAccessible(true);
                    adaptive.setBoolean(ref, false);
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // 标记字段消失就跳过，档位查询钉死仍然生效。
            }
        }
    }

    // ------------------------------------------------------------------ 反射工具

    /** 按类+名字缓存的方法查找，含负结果。 */
    private static Method findNoArgMethod(Class<?> type, String name) {
        synchronized (METHOD_CACHE) {
            Map<String, Method> byName = METHOD_CACHE.get(type);
            if (byName != null && byName.containsKey(name)) {
                return byName.get(name);
            }
        }
        Method resolved = lookupNoArgMethod(type, name);
        synchronized (METHOD_CACHE) {
            METHOD_CACHE.computeIfAbsent(type, ignored -> new HashMap<>())
                    .put(name, resolved);
        }
        return resolved;
    }

    private static Method lookupNoArgMethod(Class<?> type, String name) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (method.getName().equals(name) && method.getParameterCount() == 0) {
                    return method;
                }
            }
        }
        try {
            return type.getMethod(name);
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    /** 按类+名字缓存的字段查找，含负结果。 */
    private static Field findField(Class<?> type, String name) {
        synchronized (FIELD_CACHE) {
            Map<String, Field> byName = FIELD_CACHE.get(type);
            if (byName != null && byName.containsKey(name)) {
                return byName.get(name);
            }
        }
        Field resolved = null;
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (field.getName().equals(name)) {
                    resolved = field;
                    break;
                }
            }
            if (resolved != null) {
                break;
            }
        }
        synchronized (FIELD_CACHE) {
            FIELD_CACHE.computeIfAbsent(type, ignored -> new HashMap<>())
                    .put(name, resolved);
        }
        return resolved;
    }

    /** 实例字段清单（含父类、去 static）按类缓存，供对象图遍历用。 */
    private static List<Field> instanceFields(Class<?> type) {
        synchronized (INSTANCE_FIELDS_CACHE) {
            List<Field> cached = INSTANCE_FIELDS_CACHE.get(type);
            if (cached != null) {
                return cached;
            }
        }
        List<Field> fields = new ArrayList<>();
        for (Class<?> current = type; current != null && current != Object.class;
                current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers())) {
                    fields.add(field);
                }
            }
        }
        List<Field> resolved = Collections.unmodifiableList(fields);
        synchronized (INSTANCE_FIELDS_CACHE) {
            INSTANCE_FIELDS_CACHE.put(type, resolved);
        }
        return resolved;
    }

    /**
     * 大声版：方法缺失也记 W。只留给「本该存在」的调用（getVideoInfoList）——
     * 回退链探测一律走 {@link #invokeNoArgQuiet}，否则每个候选名缺失都是一条
     * 拼运行时类名的 W，既刷屏又耗 HookFailure 的键上限与 HookLog 配额。
     */
    private static Object invokeNoArg(Object instance, String name) {
        return invokeNoArg(instance, name, false);
    }

    /**
     * 静默探测版：方法不存在返回 null 不记（回退链的常态）；存在但调用被拒
     * 才记 ACCESS_DENIED，键固定为「QualityHooks.invoke#方法名」，不拼运行时类名。
     */
    private static Object invokeNoArgQuiet(Object instance, String name) {
        return invokeNoArg(instance, name, true);
    }

    private static Object invokeNoArg(Object instance, String name, boolean quiet) {
        if (instance == null) {
            return null;
        }
        Method method = findNoArgMethod(instance.getClass(), name);
        if (method == null) {
            if (!quiet) {
                // 返回 null 会被上层当成「值就是 null」，方法缺失必须留痕。
                HookFailure.record(HookFailure.METHOD_ABSENT,
                        instance.getClass().getName() + "#" + name);
            }
            return null;
        }
        try {
            method.setAccessible(true);
            return method.invoke(instance);
        } catch (ReflectiveOperationException | RuntimeException error) {
            HookFailure.record(HookFailure.ACCESS_DENIED,
                    quiet ? "QualityHooks.invoke#" + name
                            : instance.getClass().getName() + "#" + name,
                    error);
            return null;
        }
    }

    /**
     * 静默探测版字段读取：字段不存在返回 null 不记（回退链的常态）；存在但
     * 读取被拒才记 ACCESS_DENIED 固定键。全部字段回退链（mMediaType／
     * mVHeight*／mResolution*／mQuality*／mCodecType／mBitrate*／videoRef／
     * Sim 诊断字段等）都走这里；Sim bitRate 的缺失由 pinSimModelOnce 用
     * 固定键单独记，不靠这里。
     */
    private static Object readFieldQuiet(Object instance, String name) {
        if (instance == null) {
            return null;
        }
        Field field = findField(instance.getClass(), name);
        if (field == null) {
            return null;
        }
        try {
            field.setAccessible(true);
            return field.get(instance);
        } catch (ReflectiveOperationException | RuntimeException error) {
            HookFailure.record(HookFailure.ACCESS_DENIED,
                    "QualityHooks.read#" + name, error);
            return null;
        }
    }

    private static Integer intField(Object instance, String name) {
        Object value = readFieldQuiet(instance, name);
        return value instanceof Integer number ? number : null;
    }

    private static String stringField(Object instance, String name) {
        Object value = readFieldQuiet(instance, name);
        return value instanceof String text ? text : null;
    }

    private static int intOrMin(Object instance, String primary, String secondary) {
        Integer value = intField(instance, primary);
        if (value == null) {
            value = intField(instance, secondary);
        }
        return value == null ? Integer.MIN_VALUE : value;
    }
}
