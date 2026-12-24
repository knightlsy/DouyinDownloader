package com.zz.douyin.hook;

import android.app.Activity;
import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Feed 长按面板（图文/视频长按弹出的那一排操作）注入「下载」项。
 *
 * <h3>跟评论面板为什么不一样</h3>
 *
 * <p>评论长按走 {@code PanelModel.LIZIZ(int, ChannelModel)}（旧版为 LIZ）—— 一个方法收所有面板子项，
 * 靠参数类型区分，见 {@link CommentItemEntry}。那套注入进去的只是「数据」，
 * 宿主自己负责渲染，不碰生命周期。
 *
 * <p>Feed 长按走 Kiwi {@code QUIModule} 模块树：每个操作项都是一个 Module 对象，
 * 继承 {@code LongPressPanelAbsModule}，由 {@code LongPressPanelConfigGroupModule.LJJIIZ()}
 * （旧版 LJJIJ）逐个造出来并自接线，再挂进树里渲染。<b>每个 Module 自带 presenter 和 View 构建流程</b>，
 * 所以只有一种做法能稳：<b>直接 new 宿主自己的 Module 实例挂上去</b>，
 * 绝不自己写子类 —— 那要补全套抽象方法，一处接不上就是整块面板空白。
 *
 * <h3>三处 hook</h3>
 *
 * <ol>
 *   <li>{@code LongPressPanelConfigGroupModule.LJJIIZ()}（旧版 LJJIJ）—— 项级聚合点。宿主在这里 new 出
 *       全部面板项、赋 f/g/h 配置字段、调 LJJIIZI/LJJIIJ 接线、按 visibility 过滤。
 *       我们在它返回后往 List 追加一个实例，<b>宿主紧接着的接线循环会自动带它一起走</b>。</li>
 *   <li>{@code LppDownloadModule.LJIJ(params)}（旧版 LJIL）—— 可见性。宿主这个「下载」项只对视频放行，
 *       图文场景返回 8（GONE）。我们在自己实例上强制返回 0。</li>
 *   <li>{@code LppDownloadModule.LJJIJ(View)}（旧版 LJJIJIIJIL）—— 点击。宿主原逻辑走它自己的
 *       ShareAction 链路；我们实例上改成走本模块的下载入口。</li>
 * </ol>
 *
 * <h3>安全边界（用户明确要求过）</h3>
 *
 * <p>对宿主 List 的 add 只有一处，包在 try/catch 里；被宿主调用的两个拦截方法都按返回值
 * 类型给安全兜底；目标类/方法找不到时<b>什么都不做</b>，只记一条 W 日志。
 * 任何异常都不许冒泡到宿主 —— 长按面板闪退比没有下载项严重得多。
 */
final class FeedLongPressPanelEntry {

    /** 明文类名，来源：抖音 APK 静态分析（classes25 / classes44）。 */
    private static final String GROUP_MODULE =
            "com.ss.android.ugc.aweme.feed.long_press_panel.modules.panelconfig"
                    + ".LongPressPanelConfigGroupModule";
    private static final String DOWNLOAD_MODULE =
            "com.ss.android.ugc.aweme.feed.long_press_panel.modules.business.homepage"
                    + ".LppDownloadModule";

    /** 注入项的 id，写进 AbsModule.g。带前缀，不和宿主自己的 id 撞。 */
    private static final String OUR_ID = "zz_douyin_download";

    /**
     * 判「这一项是不是我们造的」只认 id 字段，不再维护静态集合。
     *
     * <p>历史问题：原来用 {@code Set<Object> HANDLED}（IdentityHashMap 强引用）
     * 记录已处理面板、用 {@code Map<Object, WeakReference>} 记录我们的项，两者的
     * <b>key 都是强引用</b> —— 每打开一次长按面板就永久留下一个 panel / item 实例，
     * 弱引用形同虚设。现在改成「读 item.g 比对 id」，零静态状态、零泄漏。
     */
    private static volatile boolean warnedAwemeFieldMissing;

    /**
     * 跨分组去重（2026-12-23 真机事故：三个分组各出现一个「保存至相册」）。
     *
     * <p>列表构建方法每个配置分组各调一次、每组是不同的 List，原来只查
     * 「当前 List 里有没有我们的 id」——每组都查不到，于是每组各注入一份。
     * 同一面板的各分组共享同一份 params 对象（接线时读的就是它），以它为
     * 身份键记录「这个面板已经处理过」；WeakHashMap 不憋住宿主对象。
     * 时间窗兜底：params 被宿主复用到下一次打开时，过了窗口仍能再注入；
     * 同一面板的分组构建在同一帧内，1.5 秒足够覆盖。
     *
     * <p>E3：身份键拿不到时<b>不再退回全局时间窗</b>。旧实现 key 为 null
     * 就看「全局最近 1.5 秒注入过没有」——用户快速长按下一个作品时，
     * 上一个面板的注入会把这个面板的入口误抑制掉。现在身份键按
     * params → presenter → link → 面板作品对象（Aweme）逐级找；
     * 全都拿不到就只靠「当前 List 里已有我们的 id」这一层去重，
     * 宁可极端情况下同面板多一份（标题相同、点击都走同一下载链路），
     * 也不误杀别的面板。跨分组记账不变：同一面板各分组共享
     * params/Aweme，任一键命中即跳过后续分组。
     */
    // 2026-12-25 系统修：不再用时间窗记账误杀。跨分组只认「已有我们的项」：
    // 同一 panelKey 下先前分组 List 里有我们的项时，把它从旧 List 摘掉、
    // 注入当前分组（最新分组胜出）。预构建/已关闭面板的旧 List 被摘干净，
    // 真正显示的分组永远有且只有一个入口；关掉重开是新 List，照常注入。
    private static final Map<Object, List<WeakReference<List<Object>>>> PANEL_LISTS =
            new WeakHashMap<>();

    private FeedLongPressPanelEntry() {
    }

    /** 装载真实结果（审查条目 9）：内部失败都 catch 后 return，外层看不出，必须自报。 */
    private static volatile boolean installedOk;
    private static volatile String installFailure;

    static boolean isInstalled() { return installedOk; }
    static String installFailure() { return installFailure; }

    private static void markFailed(String reason) {
        installedOk = false;
        installFailure = reason;
    }

    /** 装载。目标类不存在（宿主改版）时只记日志，不影响任何其它子系统。 */
    static void install(DouyinModule module, ClassLoader loader) {
        installedOk = false;
        installFailure = null;
        final Class<?> groupClass;
        final Class<?> downloadClass;
        try {
            groupClass = Class.forName(GROUP_MODULE, false, loader);
            downloadClass = Class.forName(DOWNLOAD_MODULE, false, loader);
        } catch (Throwable absent) {
            HookFailure.record(HookFailure.TARGET_ABSENT, "LongPressPanelConfigGroupModule 或 LppDownloadModule 不存在", absent);
            markFailed("宿主长按面板类不存在（抖音改版？）");
            return;
        }

        final Method listBuilder = findListBuilder(groupClass);
        if (listBuilder == null) {
            HookFailure.record(HookFailure.METHOD_ABSENT,
                    "LongPressPanelConfigGroupModule.LJJIIZ()/LJJIJ() 均不存在", null);
            markFailed("宿主长按面板构建方法不存在");
            return;
        }
        try {
            module.hook(listBuilder)
                    .setId("douyin-lpp-group-build")
                    .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        // 宿主原逻辑先跑完：它负责 new 全部项、赋 f/g/h、自接线。
                        Object result = chain.proceed();
                        try {
                            appendOurs(chain.getThisObject(), downloadClass, result);
                        } catch (Throwable error) {
                            HookFailure.record(HookFailure.PARSE_FAILED, "FeedLongPressPanelEntry.appendOurs", error);
                        }
                        return result;
                    });
        } catch (Throwable error) {
            HookFailure.record(HookFailure.METHOD_ABSENT,
                    "hook " + listBuilder.getName() + " 失败", error);
            markFailed("长按面板挂钩失败: " + error);
            return;
        }

        // 可见性与点击方法同样按 41.6.0 新名优先、旧名兜底，兼容两个宿主版本。
        Method visibility = findSingleArg(downloadClass, "LJIJ", int.class);
        if (visibility == null) {
            visibility = findSingleArg(downloadClass, "LJIL", int.class);
        }
        if (visibility != null) {
            final Class<?> visibilityReturn = visibility.getReturnType();
            try {
                module.hook(visibility)
                        .setId("douyin-lpp-visibility")
                        .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            if (!isOurs(chain.getThisObject())) {
                                return chain.proceed();
                            }
                            try {
                                if (paramsHasAweme(chain.getArgs())) {
                                    return zeroOf(visibilityReturn);
                                }
                            } catch (Throwable error) {
                                HookFailure.record(HookFailure.PARSE_FAILED, "FeedLongPressPanelEntry.visibility", error);
                            }
                            return chain.proceed();
                        });
            } catch (Throwable error) {
                HookFailure.record(HookFailure.METHOD_ABSENT,
                        "hook " + visibility.getName() + " 失败", error);
            }
        } else {
            HookFailure.record(HookFailure.METHOD_ABSENT,
                    "LppDownloadModule.LJIJ/LJIL 均不存在", null);
        }

        Method click = findSingleArg(downloadClass, "LJJIJ", void.class);
        if (click == null) {
            click = findSingleArg(downloadClass, "LJJIJIIJIL", void.class);
        }
        if (click != null) {
            try {
                module.hook(click)
                        .setId("douyin-lpp-click")
                        .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object self = chain.getThisObject();
                            if (!isOurs(self)) {
                                return chain.proceed();
                            }
                            try {
                                if (onOurClick(self)) {
                                    return null;   // void 方法：返回 null 表示已处理
                                }
                            } catch (Throwable error) {
                                HookFailure.record(HookFailure.PARSE_FAILED, "FeedLongPressPanelEntry.onOurClick", error);
                            }
                            // 我们自己的项点击一律吃掉：异常时交回宿主等于走宿主下载动作
                            return null;
                        });
            } catch (Throwable error) {
                HookFailure.record(HookFailure.METHOD_ABSENT,
                        "hook " + click.getName() + " 失败", error);
            }
        } else {
            HookFailure.record(HookFailure.METHOD_ABSENT,
                    "LppDownloadModule.LJJIJ/LJJIJIIJIL 均不存在", null);
            markFailed("长按下载项点击方法不存在，入口点了没反应");
        }

        // 标题：宿主下载模块建 View 时把标题写死成字符串资源「保存至相册」
        // （41.6.0 dex 实查 LJIJJLI(Context,ViewGroup)View 里 view.LLLZ(resId)）。
        // 只在我们自己的实例上、建完 View 后把文字换成模块标题；按签名找方法
        // （返回 View、参数 Context+ViewGroup），不认混淆名，找不到就不改名，
        // 入口照常能用。宿主自己的下载项不受影响（isOurs 门控）。
        Method buildView = findBuildView(downloadClass);
        if (buildView != null) {
            try {
                module.hook(buildView)
                        .setId("douyin-lpp-title")
                        .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object view = chain.proceed();
                            try {
                                if (isOurs(chain.getThisObject()) && view instanceof View) {
                                    retitle((View) view);
                                }
                            } catch (Throwable error) {
                                HookFailure.record(HookFailure.PARSE_FAILED,
                                        "FeedLongPressPanelEntry.retitle", error);
                            }
                            return view;
                        });
            } catch (Throwable error) {
                HookFailure.record(HookFailure.METHOD_ABSENT,
                        "hook " + buildView.getName() + "（建 View）失败", error);
            }
        }

        installedOk = installFailure == null;
        HostMenuInjector.info("长按面板注入已装载");
    }

    // ------------------------------------------------------------------ 注入项

    /** 往宿主返回的 List 追加一个下载项。宿主紧接着会自己接线并渲染它。 */
    @SuppressWarnings("unchecked")
    private static void appendOurs(Object group, Class<?> downloadClass, Object result) {
        if (group == null || !(result instanceof List)) {
            return;
        }
        List<Object> list = (List<Object>) result;
        if (list.isEmpty()) {
            return;
        }
        // 总开关现读（S3）：关了就不再往新面板注入，已注入的靠点击检查拦截
        if (!CommentHook.masterEnabledNow()) {
            return;
        }
        Object panelKey = panelKeyOf(group, list);
        boolean hostHasOwn = false;
        for (Object item : list) {
            if (item == null) {
                continue;
            }
            if (OUR_ID.equals(readField(item, "g"))) {
                return; // 当前 List 已有我们的项（同面板重复构建）
            }
            if (downloadClass.isInstance(item)) {
                hostHasOwn = true;
            }
        }
        /* 宿主已有下载项也照样注入我们的「无水印下载」（审查条目 15）：
         * 旧判据是「List 里有 LppDownloadModule 实例就跳过」，但宿主先建 List
         * 再按 visibility 过滤 —— 图文场景宿主项在 List 里却被隐藏（返回 8），
         * 我们也跳过，结果一个下载入口都没有。且分组顺序不同时旧逻辑本来就会
         * 两项并存（宿主项在后续分组时我们已先注入），行为不一致。
         * 标题已区分（保存至相册 vs 无水印下载），并存可接受；跨分组去重记账不变。 */
        if (hostHasOwn) {
            HostMenuInjector.info("长按面板：宿主已有下载项，仍注入无水印下载（标题区分）");
        }
        Object ours = buildItem(group, downloadClass, list);
        if (ours == null) {
            // 造项失败不记账：下一组还有机会重试，面板不至于完全没入口。
            return;
        }
        // 摘掉同一面板先前分组里的我们的项，保证全面板只有一个入口，
        // 且入口落在最新构建的分组（预构建/旧面板不会把入口带走）。
        removeOursFromPriorLists(panelKey, list);
        list.add(ours);   // ← 唯一一处对宿主 List 的写，已在 caller 的 try/catch 内
        rememberPanelList(panelKey, list);
        HostMenuInjector.info("长按面板注入「下载」项成功");
    }

    /**
     * 面板身份键：各分组共享的 params 对象；拿不到依次退 presenter、link，
     * 再不行从同组宿主项的 params 里取作品对象（Aweme）记账（E3）。
     * 全都拿不到返回 null —— 调用方只靠当前 List 的 id 检查去重，
     * 绝不用全局时间窗误抑制别的面板。
     */
    private static Object panelKeyOf(Object group, List<Object> list) {
        Object params = callNoArg(group, "LJIILJJIL");
        if (params == null) {
            params = callNoArg(group, "LJIIZILJ");
        }
        if (params != null) {
            return params;
        }
        Object presenter = callNoArg(group, "LJIIJJI");
        if (presenter != null) {
            return presenter;
        }
        Object link = callNoArg(group, "LJIILIIL");
        if (link != null) {
            return link;
        }
        // 宿主项字段 e 是 params（41.6.0 接线实查，见 buildItem），
        // params.a 是作品对象：同面板各分组的作品是同一个，
        // 跨分组记账成立；换作品长按是另一个 Aweme，不会被误抑制。
        for (Object item : list) {
            if (item == null) {
                continue;
            }
            Object itemParams = readField(item, "e");
            Object aweme = itemParams == null ? null : readField(itemParams, "a");
            if (aweme != null) {
                return aweme;
            }
        }
        return null;
    }

    private static void removeOursFromPriorLists(Object panelKey, List<Object> current) {
        if (panelKey == null) {
            return;
        }
        synchronized (PANEL_LISTS) {
            List<WeakReference<List<Object>>> lists = PANEL_LISTS.get(panelKey);
            if (lists == null) {
                return;
            }
            Iterator<WeakReference<List<Object>>> it = lists.iterator();
            while (it.hasNext()) {
                List<Object> prior = it.next().get();
                if (prior == null) {
                    it.remove();
                    continue;
                }
                if (prior == current) {
                    continue;
                }
                try {
                    prior.removeIf(item -> item != null
                            && OUR_ID.equals(readField(item, "g")));
                } catch (Throwable ignored) {
                    // 旧 List 不可写就算了，当前分组照常注入，宁可多一份不误杀
                }
            }
        }
    }

    private static void rememberPanelList(Object panelKey, List<Object> list) {
        if (panelKey == null) {
            return;
        }
        synchronized (PANEL_LISTS) {
            List<WeakReference<List<Object>>> lists =
                    PANEL_LISTS.computeIfAbsent(panelKey, k -> new ArrayList<>());
            for (WeakReference<List<Object>> ref : lists) {
                if (ref.get() == list) {
                    return;
                }
            }
            lists.add(new WeakReference<>(list));
        }
    }

    /** 按签名找建 View 方法：声明在下载模块类上、返回 View、参数 (Context, ViewGroup)。 */
    private static Method findBuildView(Class<?> downloadClass) {
        for (Method method : downloadClass.getDeclaredMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if (types.length == 2
                    && types[0] == Context.class
                    && types[1] == ViewGroup.class
                    && View.class.isAssignableFrom(method.getReturnType())) {
                method.setAccessible(true);
                return method;
            }
        }
        return null;
    }

    /** 把我们那项的标题文字换成模块标题。只改写着宿主原名的 TextView，不碰其它文字。 */
    private static void retitle(View view) {
        if (view instanceof TextView) {
            CharSequence text = ((TextView) view).getText();
            if (text != null && "保存至相册".contentEquals(text)) {
                ((TextView) view).setText("无水印下载");
            }
            return;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                retitle(group.getChildAt(i));
            }
        }
    }

    /**
     * 造一个下载项实例并按宿主的方式接线。
     *
     * <p>任何一步失败都返回 null（不注入）：半接线状态下的项点起来是空指针，
     * 比"没有这个项"严重得多。
     */
    private static Object buildItem(Object group, Class<?> downloadClass, List<Object> hostList) {
        try {
            Constructor<?> constructor = downloadClass.getDeclaredConstructor();
            constructor.setAccessible(true);
            Object ours = constructor.newInstance();

            // 配置字段：从同列表的宿主项抄一份，避免 presenter 拿到 null。
            Object sibling = hostList.get(0);
            if (!copyField(sibling, ours, "f") || !copyField(sibling, ours, "h")) {
                HookFailure.record(HookFailure.FIELD_ABSENT, "LppDownloadModule 配置字段 f/h", null);
                return null;
            }

            // 项 id 用自己的，宿主会拿 g 做埋点和去重。
            setField(ours, "g", OUR_ID);

            // 接线。41.6.0 起宿主把接线方式改了（setter 换名 + 去掉了 context 参数）：
            //   41.6.0: params=group.LJIILJJIL()（字段 e），presenter=group.LJIIJJI() → 字段 d，
            //           link=group.LJIILIIL() → ours.LJJII(link)（字段 b）；
            //           ours 侧 params setter = LJJIII
            //   旧版:   params=LJIIZILJ()、context=LJIILLIIL()、holder=LJIILL()
            //           ours 侧 LJJIIZI(params)、LJJIIJ(context)、字段 d = holder
            Object params = callNoArg(group, "LJIILJJIL");
            if (params != null) {
                callOneArg(ours, "LJJIII", params);
                if (readField(ours, "e") == null) {
                    setField(ours, "e", params);
                }
                Object presenter = callNoArg(group, "LJIIJJI");
                if (presenter != null) {
                    setField(ours, "d", presenter);
                }
                Object link = callNoArg(group, "LJIILIIL");
                if (link != null) {
                    callOneArg(ours, "LJJII", link);
                    if (readField(ours, "b") == null) {
                        setField(ours, "b", link);
                    }
                }
                if (readField(ours, "e") == null || readField(ours, "d") == null) {
                    HookFailure.record(HookFailure.FIELD_ABSENT,
                            "LppDownloadModule 接线字段 e/d（41.6.0）", null);
                    return null;
                }
            } else {
                Object oldParams = callNoArg(group, "LJIIZILJ");
                Object context = callNoArg(group, "LJIILLIIL");
                Object holder = callNoArg(group, "LJIILL");
                if (oldParams == null || context == null || holder == null) {
                    HookFailure.record(HookFailure.FIELD_ABSENT, "LppDownloadModule 接线参数 params 为 null", null);
                    return null;
                }
                callOneArg(ours, "LJJIIZI", oldParams);
                callOneArg(ours, "LJJIIJ", context);
                setField(ours, "d", holder);
            }

            // 写完读回：任何一项没落进去，这个项点起来就是空指针，宁可不注入。
            if (!OUR_ID.equals(readField(ours, "g")) || readField(ours, "d") == null) {
                HookFailure.record(HookFailure.FIELD_ABSENT, "LppDownloadModule 接线字段 g/d", null);
                return null;
            }
            return ours;
        } catch (Throwable error) {
            HookFailure.record(HookFailure.PARSE_FAILED, "FeedLongPressPanelEntry.buildItem", error);
            return null;
        }
    }

    // ------------------------------------------------------------------ 点击

    /** 我们自己项上的点击。返回 true 表示已处理（吃掉宿主逻辑），false 交回宿主。 */
    private static boolean onOurClick(Object self) {
        // 41.6.0 起 params 的 getter 从 LJIIZILJ 改成了 LJIILJJIL（基类 LongPressPanelAbsModule 上）
        Object params = callNoArg(self, "LJIILJJIL");
        if (params == null) {
            params = callNoArg(self, "LJIIZILJ");
        }
        Object aweme = params == null ? null : readField(params, "a");
        Context context = contextOf(self);
        if (context == null) {
            HookFailure.record(HookFailure.EMPTY_RESULT, "长按面板点击拿不到 Context", null);
            // 我们自己的项：点击一律吃掉，失败也不能交回宿主模板动作（那是宿主下载）
            return true;
        }
        closePanel(self);
        // S3 运行时急停：入口已注入宿主 Module 树撤不回来，点击时现读
        // 总开关，关着就提示并吃掉点击（不交回宿主下载动作）。
        // 此前这里一路静默：chooseDownload 查的是缓存标志且不提示，
        // 用户关了开关点入口毫无反应、以为入口坏了。
        if (CommentHook.masterSwitchBlocks(context)) {
            return true;
        }
        // 只认面板自带的作品对象；读不到就拒绝，不退回「当前占屏作品」防下错（条目 2）。
        SharePanelInjector.startDownloadWithAweme(context, aweme);
        return true;
    }

    /** 关掉面板。失败不影响下载，最多是面板多留一层。 */
    private static void closePanel(Object self) {
        try {
            callNoArg(self, "LJIJJ");
        } catch (Throwable ignored) {
            // 关不掉就算了，下载已经触发
        }
    }

    private static Context contextOf(Object self) {
        try {
            Object holder = readField(self, "d");
            if (holder != null) {
                Object fragment = callNoArg(holder, "LIZJ");
                if (fragment instanceof Context) {
                    return (Context) fragment;
                }
                Object activity = callNoArg(holder, "LIZIZ");
                if (activity instanceof Activity) {
                    return (Context) activity;
                }
            }
        } catch (Throwable ignored) {
            // 往下兜底
        }
        try {
            Activity current = ImmersiveUi.currentActivity();
            if (current != null) {
                return current;
            }
        } catch (Throwable ignored) {
            // 真的没有了
        }
        return null;
    }

    // ------------------------------------------------------------------ 场景判断

    /**
     * 面板参数里有没有作品对象。
     *
     * <p>判不出来一律返回 <b>false</b>：宁可让下载项在少数场景不显示（宿主自己的
     * visibility 还会再过滤一次），也不能在没作品的面板上放行 —— 点下去就是空指针。
     */
    private static boolean paramsHasAweme(List<Object> args) {
        if (args == null || args.isEmpty()) {
            return false;
        }
        Object params = args.get(0);
        if (params == null) {
            return false;
        }
        Object aweme = readField(params, "a");
        if (aweme == null && !warnedAwemeFieldMissing) {
            warnedAwemeFieldMissing = true;
            HookFailure.record(HookFailure.FIELD_ABSENT, "LongPressPanelParams.a（作品字段）", null);
        }
        return aweme != null;
    }

    // ------------------------------------------------------------------ 反射工具

    /** 找列表构建方法：41.6.0 的 LJJIIZ() 优先，旧版 LJJIJ() 兜底；均为无参、返回 List。 */
    private static Method findListBuilder(Class<?> type) {
        for (String name : new String[]{"LJJIIZ", "LJJIJ"}) {
            for (Method method : type.getDeclaredMethods()) {
                if (!name.equals(method.getName())) {
                    continue;
                }
                if (method.getParameterTypes().length != 0) {
                    continue;
                }
                if (!List.class.isAssignableFrom(method.getReturnType())) {
                    continue;
                }
                method.setAccessible(true);
                return method;
            }
        }
        return null;
    }

    /**
     * 按名字找 <b>单参</b> 方法。参数类型不写死 —— 混淆后的参数类名跨版本会变。
     *
     * <p>历史问题：原来找不到单参就退回去 hook 同名 2 参方法。那个 2 参方法的参数
     * 语义从未验证过，宿主版本一变就可能 hook 到一条完全不相干的逻辑（闪退源）。
     * 现在只认单参，多参只记一条 miss，不 hook。
     */
    /**
     * 按名字找单参方法，并校验返回类型。
     *
     * <p>只认精确签名（技能第 1 条）：参数个数不对的直接放弃，不做「找不到单参就 hook
     * 同名多参」的兜底 —— 那种兜底名字对上了但语义不对，会 hook 到一条不相干的逻辑。
     * 返回类型也要对上：{@code LJIL} 必须返回 int（可见性），点击必须返回 void，
     * 宿主哪天改了返回类型，我们 hook 上去就是类型不匹配异常。
     *
     * @param expectReturn 期望的返回类型；传 null 表示不校验
     */
    private static Method findSingleArg(Class<?> type, String name, Class<?> expectReturn) {
        boolean sawOtherArity = false;
        for (Method method : type.getDeclaredMethods()) {
            if (!name.equals(method.getName())) {
                continue;
            }
            if (method.getParameterTypes().length != 1) {
                sawOtherArity = true;
                continue;
            }
            if (expectReturn != null && method.getReturnType() != expectReturn) {
                HookFailure.record(HookFailure.FIELD_TYPE,
                        "LongPressPanel." + name + " 返回类型不符（实际 "
                                + method.getReturnType().getSimpleName() + "）", null);
                continue;
            }
            method.setAccessible(true);
            return method;
        }
        if (sawOtherArity) {
            HookFailure.record(HookFailure.METHOD_ABSENT,
                    "LongPressPanel." + name + " 没有单参版本（只有多参）", null);
        }
        return null;
    }

    /** 认身份只读 id 字段：既不用静态集合，也就不会憋住宿主的项实例。 */
    private static boolean isOurs(Object candidate) {
        return candidate != null && OUR_ID.equals(readField(candidate, "g"));
    }

    private static Object zeroOf(Class<?> type) {
        if (type == int.class || type == Integer.class) {
            return 0;
        }
        if (type == long.class || type == Long.class) {
            return 0L;
        }
        if (type == boolean.class || type == Boolean.class) {
            return Boolean.FALSE;
        }
        return null;
    }

    private static Object readField(Object owner, String name) {
        if (owner == null) {
            return null;
        }
        for (Class<?> type = owner.getClass(); type != null && type != Object.class;
                type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(owner);
            } catch (NoSuchFieldException ignored) {
                // 往父类找
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static void setField(Object owner, String name, Object value) {
        if (owner == null) {
            return;
        }
        for (Class<?> type = owner.getClass(); type != null && type != Object.class;
                type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                field.set(owner, value);
                return;
            } catch (NoSuchFieldException ignored) {
                // 往父类找
            } catch (Throwable ignored) {
                return;
            }
        }
    }

    /**
     * 把一个字段从一个实例抄到另一个实例。
     *
     * @return 字段存在且写入成功为 true；字段不存在 / 写入抛异常为 false。
     *         调用方靠这个返回值决定是否放弃注入 —— 半抄过来的项渲染时会空指针。
     */
    private static boolean copyField(Object from, Object to, String name) {
        if (from == null || to == null) {
            return false;
        }
        for (Class<?> type = from.getClass(); type != null && type != Object.class;
                type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                setField(to, name, field.get(from));
                return true;
            } catch (NoSuchFieldException ignored) {
                // 往父类找
            } catch (Throwable error) {
                return false;
            }
        }
        return false;
    }

    private static Object callNoArg(Object owner, String name) {
        if (owner == null) {
            return null;
        }
        for (Class<?> type = owner.getClass(); type != null && type != Object.class;
                type = type.getSuperclass()) {
            for (Method method : type.getDeclaredMethods()) {
                if (!name.equals(method.getName()) || method.getParameterTypes().length != 0) {
                    continue;
                }
                try {
                    method.setAccessible(true);
                    return method.invoke(owner);
                } catch (Throwable ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    private static void callOneArg(Object owner, String name, Object arg) {
        if (owner == null || arg == null) {
            return;
        }
        for (Class<?> type = owner.getClass(); type != null && type != Object.class;
                type = type.getSuperclass()) {
            for (Method method : type.getDeclaredMethods()) {
                if (!name.equals(method.getName()) || method.getParameterTypes().length != 1) {
                    continue;
                }
                Class<?> wanted = method.getParameterTypes()[0];
                if (!wanted.isInstance(arg)) {
                    continue;
                }
                try {
                    method.setAccessible(true);
                    method.invoke(owner, arg);
                    return;
                } catch (Throwable ignored) {
                    return;
                }
            }
        }
    }
}
