package com.zz.douyin.hook;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import com.zz.douyin.HostVersionProfile;

/**
 * 评论长按面板那一排操作项（转发评论到日常 / 复制该评论 / 收藏 / 举报 / 识别图片 / 搜索）
 * 里的「下载评论图片 / 下载评论语音」入口 —— 走**宿主自己的数据链路**。
 *
 * <h3>宿主真实结构（全部来自 base.apk 反编译，方法体实读）</h3>
 *
 * <pre>
 * 面板项列表的构建点：
 *   X.1SVa.LIZ(X.0gAF actionParams, X.0g9Z listenerProvider) : List
 *     → 返回 List&lt;List&lt;CommentLongPressItemModel&gt;&gt;（每行一个 List）
 *     → 逐个 model.LJJI() 决定是否入列（41.6.0 实测；旧注释误记为 LJJII）
 *     → 最后 VerListRectModel.LIZ(2131415100, model) 逐个注册进 PanelModel
 *
 * 注册入口（我们 hook 的就是它）：
 *   com.ss.android.ugc.aweme.sharer.panelmodel.base.PanelModel
 *     public LIZIZ(int key, ChannelModel model) : PanelModel   // 旧版方法名为 LIZ
 *       → SparseArray i.get(key)，没有就 put 一个新 ArrayList
 *       → ((ArrayList) i.get(key)).add(model)
 *       → return this
 *
 * 渲染链路（宿主自己跑，我们一个字都不改）：
 *   X.1SXJ.LIZIZ(panelModel, root) 遍历 panelModel.i
 *     → model.LJIIL() 拿 QUIModule 的 Class（CommentLongPressItemModel 恒返回
 *       CommentLongPressItem.class）
 *     → clazz.getConstructors()[0].newInstance(key) 造 QUIModule
 *     → module.presenter() 拿 QPresenter，root.k.put(presenter, model)
 *     → if (model.g) list.add(module)          // g 是 ChannelModel 的「是否渲染」开关
 *
 * 单项模型：
 *   com.ss.android.ugc.aweme.comment.ui.longpress.CommentLongPressItemModel
 *     abstract，super = sharer.panelmodel.base.ChannelModel，implements X.1SQ7
 *     字段 k = X.0gAF（actionParams，评论对象就在它的 LJIIIIZZ 字段里）
 *          l = X.0g9Z（listenerProvider）
 *     构造器 &lt;init&gt;(X.0gAF, X.0g9Z)
 *     LJIIL()      → CommentLongPressItem.class
 *     LJJI()Z      → 这一项是否显示（41.6.0 实测：Report 在自己评论时返回 false）
 *     LJJII(FrameLayout)Z → 自定义视图开关，true 会隐藏图标和文字
 *     LJIJJ()Z     → 布局样式选择（41.6.0 实测，不是置灰）
 *
 * 具体子类（都是 CommentLongPressItemModel 的子类，构造器都是 (0gAF, 0g9Z)）：
 *   CopyActionItem / FavoriteActionItem / ReportActionItem / DeleteActionItem
 *   SaveImageActionItem / AudioAsrActionItem / CommonActionItem
 *   ForwardAsStoryActionItem / SearchActionItem / VisualSearchActionItem
 *
 * 点击链路（41.6.0 实读点击监听）：
 *   view.getModel().LJJ(model.h)       // h 是 ChannelModel 的位置字段
 *   基类 CommentLongPressItemModel.LJJ(int) 会 dismiss 面板 + 打埋点
 *   （旧版点击名为 LJJI(int)，保留名字+签名双认兼容）
 * </pre>
 *
 * <h3>为什么 hook PanelModel.LIZIZ（旧版 LIZ）而不是 X.1SVa.LIZ</h3>
 *
 * <p>{@code X.1SVa} 是混淆类名（{@code LX/1SVa;}），每版宿主都可能变；
 * {@code PanelModel} 是明文包名，且 {@code LIZIZ(int, ChannelModel)} 是**所有面板**
 * 注册子项的唯一入口。hook 它之后：
 * <ul>
 *   <li>只有当参数是 {@code CommentLongPressItemModel} 的实例时才动作 —— 分享面板等
 *       其它面板一个字节都不受影响；</li>
 *   <li>我们注入时**再调一次宿主自己的注册方法**，宿主照原样把它塞进同一个
 *       SparseArray 槽位，后续 QUIModule 创建 / presenter 绑定 / ViewHolder 复用
 *       全部由宿主完成 —— 我们不造任何 View。</li>
 * </ul>
 *
 * <h3>为什么不用 Proxy</h3>
 *
 * <p>{@code CommentLongPressItemModel} 是 <b>abstract class</b>（不是接口），
 * {@code java.lang.reflect.Proxy} 用不了；凭空造子类要 dexmaker/asm。所以沿用
 * 已经真机验证过的做法：<b>克隆宿主已有项 + 实例级拦截</b>。
 *
 * <h3>安全边界</h3>
 *
 * <p>任何一步失败都是「记一条日志 + 什么都不做」：不 add、不改宿主结构。
 * 拦截器整体包 try/catch，出错就退回 {@code chain.proceed()} 让宿主原样跑。
 * 这里<b>没有</b>任何 View 树操作 —— 上一版往 View 树里 addView 闪退过。
 */
final class CommentItemEntry {

    private static final String PANEL_MODEL_CLASS =
            "com.ss.android.ugc.aweme.sharer.panelmodel.base.PanelModel";
    private static final String CHANNEL_MODEL_CLASS =
            "com.ss.android.ugc.aweme.sharer.panelmodel.base.ChannelModel";
    private static final String ITEM_MODEL_CLASS =
            "com.ss.android.ugc.aweme.comment.ui.longpress.CommentLongPressItemModel";
    private static final String COMMENT_CLASS =
            "com.ss.android.ugc.aweme.comment.model.Comment";
    private static final String DIALOG_FRAGMENT_NAME =
            "androidx.fragment.app.DialogFragment";

    /** 图标下面那行字。图片带张数（「下载图片（3 张）」），语音只有一条不带数。 */
    private static final String TITLE_IMAGES = "无水印下载图片";
    private static final String TITLE_AUDIO = "无水印下载语音";

    private static String titleFor(boolean images, int count) {
        if (!images) {
            return TITLE_AUDIO;
        }
        return count > 0 ? TITLE_IMAGES + "（" + count + " 张）" : TITLE_IMAGES;
    }
    /** 宿主用来区分项的 tag，用自己的保证不和宿主任何一项撞上。 */
    private static final String TAG_IMAGES = "zz_douyin_comment_images";
    private static final String TAG_AUDIO = "zz_douyin_comment_audio";

    /** 宿主面板项的已知标题：克隆后字段/方法里出现这些值，说明读的是模板标题，要换成我们的。 */
    private static final String[] HOST_TITLES = {
            "举报", "识别图片", "收藏", "复制该评论", "复制", "转发评论到日常",
            "搜索", "删除", "保存图片", "下载图片", "语音转文字",
    };

    /** 挑模板用：标题命中这些词的图标天然适合「下载」。 */
    private static final String[] HINTS_DOWNLOAD = {"下载", "保存", "相册"};
    /** 挑模板用：次一档。 */
    private static final String[] HINTS_IMAGE = {"图片", "收藏"};

    /** 一个 panel 最多收集多少个候选（那一排只有 6~8 项，纯粹防失控）。 */
    private static final int MAX_CANDIDATES = 32;
    /** 诊断里候选标题串的最大长度，别把日志撑爆。 */
    private static final int MAX_TITLE_LOG = 160;

    /** 拦截器里「这个方法我们不管，转发给模板」的哨兵。 */
    private static final Object NOT_HANDLED = new Object();
    /** 拦截器里「放行宿主原实现、在我们自己的实例上执行」的哨兵（setter/曝光回调）。 */
    private static final Object PROCEED = new Object();

    /** 构造器参数上限：面板项都是 2~3 参，超过就是认错类了。 */
    private static final int MAX_CTOR_ARGS = 4;

    private static DouyinModule module;
    private static Class<?> panelModelClass;
    private static Class<?> channelModelClass;
    private static Class<?> itemModelClass;
    private static Class<?> commentClass;
    private static Method addMethod;
    private static Handler mainHandler;
    private static volatile boolean installed;

    /**
     * 我们自己造出来的项（弱引用 + 身份比较，不泄漏、不误判）。
     *
     * <p>身份表只淘汰弱引用已失效的条目，活条目不设硬上限（审查条目 16）：
     * 旧实现上限 24（每面板占 2 条，12 个面板即满），早期面板还留在返回栈时
     * 点「无水印下载图片」身份判定失败、走模板的举报/收藏动作。
     */
    private static final List<Entry> OURS = new ArrayList<>();

    /** 最近一次成功注入的时刻（uptimeMillis）：悬浮按钮据此判断双入口是否重复。 */
    private static volatile long lastInjectedAt;
    /** 最近一次成功注入的评论 id（采不到为空串）：双入口判定先认身份、再看时间窗。 */
    private static volatile String lastInjectedCommentId = "";
    /** 已经 hook 过的方法：同一个方法重复 hook 会静默失效，必须记住。 */
    private static final Set<Method> HOOKED = new HashSet<>();
    /** 每个被宿主调用的方法只记一次，避免刷屏。 */
    private static final Set<String> LOGGED_METHODS = new HashSet<>();
    /**
     * 已注入记账（E2）：key 是 PanelModel 实例，value 是<b>为哪条评论</b>注入的。
     *
     * <p>旧实现只记 PanelModel 身份：宿主复用同一个 PanelModel 打开另一条
     * 评论的面板时，新评论被误判「已处理」直接跳过，入口凭空消失。
     * 反过来只记评论身份也不行：同一条评论的面板关掉重开时宿主多半造新
     * PanelModel、评论对象却还是列表里那一个，只认评论会把重开也跳过。
     * 所以记 (panel, 评论) 对：同 panel 换评论 → 重新注入；新 panel
     * 同评论 → 重新注入；同 panel 同评论重复注册 → 跳过防双入口。
     * value 用弱引用，不给宿主评论对象续命。
     */
    private static final Map<Object, WeakReference<Object>> PROCESSED =
            Collections.synchronizedMap(new WeakHashMap<>());
    /**
     * 已注入记账（跨分组）：key 是 PanelModel，value 是评论 id 字符串。
     * 面板多分组各构建列表、每组注册是独立一批，评论对象身份在组间
     * 可能不是同一个实例，只认对象身份会漏判 → 第二组（举报组）再
     * 注入一份，出现两个下载入口。评论 id 跨组稳定，以它为准。
     */
    private static final Map<Object, String> PROCESSED_IDS =
            Collections.synchronizedMap(new WeakHashMap<>());
    /** 全局最近注入（跨 PanelModel 实例）：各分组可能是不同 PanelModel，
     *  只按 panel 记账会漏判。同一评论 5 秒内只注入一次，关掉重开不受影响。 */
    private static volatile String lastGlobalCommentKey = "";
    private static volatile long lastGlobalInjectedAt;
    /** 正在收集候选、还没注入的 panel：key 是 PanelModel 实例（弱引用，不泄漏）。 */
    private static final Map<Object, Pending> PENDING =
            Collections.synchronizedMap(new WeakHashMap<>());

    private CommentItemEntry() {
    }

    /** 我们自己的一个项：记着它是图片还是语音入口，以及它克隆自哪个宿主项。 */
    private static final class Entry {
        final WeakReference<Object> ref;
        final WeakReference<Object> template;
        final boolean images;
        /** 图片张数（标题显示用）；语音为 0。 */
        final int count;

        Entry(Object instance, Object template, boolean images, int count) {
            this.ref = new WeakReference<>(instance);
            this.template = new WeakReference<>(template);
            this.images = images;
            this.count = count;
        }
    }

    /** 宿主注册的候选模板：记着它进的是哪个槽位、标题是什么。 */
    private static final class Candidate {
        final Object key;
        final Object item;
        final String title;

        Candidate(Object key, Object item, String title) {
            this.key = key;
            this.item = item;
            this.title = title;
        }
    }

    /** 一个还没注入的 panel：候选池 + 这批候选属于哪条评论 + 是否已经排期。 */
    private static final class Pending {
        final List<Candidate> candidates = new ArrayList<>();
        /** 这批候选的评论对象（首个能解析出评论的候选定身份）；解析不到为 null。 */
        Object comment;
        boolean scheduled;
    }

    // ---------------------------------------------------------------- 装载

    private static volatile String installFailure;

    static boolean isInstalled() { return installed; }
    static String installFailure() { return installFailure; }

    /** 装载：只 hook 一个 PanelModel.LIZIZ（旧版 LIZ）。任何失败都只记日志。 */
    static void install(DouyinModule mod, ClassLoader loader) {
        if (installed) {
            return;
        }
        installFailure = null;
        module = mod;
        try {
            panelModelClass = Class.forName(PANEL_MODEL_CLASS, false, loader);
            channelModelClass = Class.forName(CHANNEL_MODEL_CLASS, false, loader);
            itemModelClass = Class.forName(ITEM_MODEL_CLASS, false, loader);
        } catch (Throwable absent) {
            HostMenuInjector.log("评论面板数据注入不可用：宿主类不存在 ← " + absent);
            installFailure = "宿主评论面板类不存在（抖音改版？）";
            return;
        }
        try {
            commentClass = Class.forName(COMMENT_CLASS, false, loader);
        } catch (Throwable absent) {
            commentClass = null;
        }

        // 注册入口名从版本档案读（41.6.0 起 LIZIZ，旧版 LIZ）；档案名优先，备选名兜底。
        HostVersionProfile profile = HostVersionProfile.active();
        Method add = HostMenuInjector.methodInHierarchy(
                panelModelClass, profile.commentPanelAdd,
                new Class<?>[]{int.class, channelModelClass});
        if (add == null) {
            add = HostMenuInjector.methodInHierarchy(
                    panelModelClass, profile.commentPanelAddAlt,
                    new Class<?>[]{int.class, channelModelClass});
        }
        String problem = HostMenuInjector.shapeProblem(add, panelModelClass);
        if (problem != null) {
            HostMenuInjector.log("评论面板数据注入不可用：PanelModel.LIZIZ/LIZ(int,ChannelModel) "
                    + problem);
            installFailure = "评论面板注册方法不可用: " + problem;
            return;
        }
        addMethod = add;

        try {
            mainHandler = new Handler(Looper.getMainLooper());
        } catch (Throwable error) {
            // 拿不到 Handler 也能跑：onHostAddItem 里会退回「立刻注入」的旧行为
            mainHandler = null;
            HostMenuInjector.log("评论面板注入：主线程 Handler 不可用，退回立刻注入 ← " + error);
        }

        try {
            mod.hook(add)
                    .setId("douyin-comment-item-add")
                    .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            Object self = chain.getThisObject();
                            List<Object> args = chain.getArgs();
                            // 只有宿主正在注册「评论长按面板项」时才动作；
                            // 我们自己刚 add 进去的那一项要放行，否则会无限递归。
                            if (self != null && args != null && args.size() >= 2
                                    && itemModelClass.isInstance(args.get(1))
                                    && !isOurs(args.get(1))) {
                                onHostAddItem(self, args.get(0), args.get(1));
                            }
                        } catch (Throwable error) {
                            HostMenuInjector.log("评论面板数据注入回调异常：" + error);
                        }
                        return result;
                    });
            installed = true;
            HostMenuInjector.info("评论面板数据注入已挂钩：PanelModel#" + add.getName()
                    + "(int,ChannelModel)（往宿主自己的 SparseArray 槽位里加一项，不碰 View 树）");
        } catch (Throwable error) {
            HostMenuInjector.log("评论面板数据注入挂钩失败 ← " + error);
            installFailure = "评论面板挂钩失败: " + error;
        }
    }

    // ---------------------------------------------------------------- 宿主加了一项之后

    /**
     * 宿主每注册一项都会进来一次。这里**只收集候选**，不立刻注入。
     *
     * <p>原因：注入要克隆一个模板项，而模板决定图标/尺寸/样式 —— 第一项到达时后面的项
     * 还不知道，只能拿「转发评论到日常」那个循环箭头当模板（图标是错的）。所以改成：
     * 先把这一批全记进 {@link #PENDING}，等宿主注册完再挑一个图标本来就搭的模板。
     */
    private static void onHostAddItem(Object panel, Object key, Object item) {
        // 总开关现读（S3）：缓存标志的跨进程变更通知可能丢，
        // 关了开关就不再往新面板里注入（已注入的靠点击检查拦截）
        if (!CommentHook.masterEnabledNow()) {
            return;
        }
        if (!CommentHook.commentDownloadEnabled()) {
            logOnce("评论面板数据注入跳过：评论下载开关是关的");
            return;
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            logOnce("PanelModel." + addMethod.getName()
                    + "：不在主线程，本次不注入（避免和宿主并发）");
            return;
        }
        // 先认评论身份再决定跳不跳（E2）：同 panel 已为这条评论注入过才跳过，
        // 宿主复用 PanelModel 打开另一条评论时不能误杀。
        Object comment = null;
        try {
            comment = resolveComment(item);
        } catch (Throwable ignored) {
            // 解析不到评论就按未知身份收集，注入时再从候选里解析
        }
        if (comment != null && alreadyInjected(panel, comment)) {
            return;
        }

        Pending current = null;
        boolean schedule = false;
        try {
            synchronized (PENDING) {
                Pending pending = PENDING.get(panel);
                if (pending != null && pending.comment != null && comment != null
                        && pending.comment != comment) {
                    // panel 已被宿主复用到另一条评论，上一批候选还没注入：
                    // 直接丢弃而不是补注入 —— 补注入的入口 params 指向旧评论，
                    // 在新面板里点下去会下错评论的媒体。旧排期回调靠
                    // Pending 实例身份识别，不会误注入新一批（见 onScheduled）。
                    HostMenuInjector.log("评论面板复用到新评论，丢弃上一批未注入候选（"
                            + pending.candidates.size() + " 项）");
                    pending = null;
                }
                if (pending == null) {
                    pending = new Pending();
                    PENDING.put(panel, pending);
                }
                if (pending.comment == null) {
                    pending.comment = comment;
                }
                if (pending.candidates.size() < MAX_CANDIDATES) {
                    pending.candidates.add(new Candidate(key, item, hostTitle(item)));
                }
                current = pending;
                if (!pending.scheduled) {
                    pending.scheduled = true;
                    schedule = true;
                }
            }
        } catch (Throwable error) {
            HostMenuInjector.log("评论面板候选收集异常，退回立刻注入 ← " + error);
            if (current != null) {
                injectNow(panel, current, "候选收集失败");
            }
            return;
        }
        if (schedule) {
            scheduleInject(panel, current);
        }
    }

    /** 这个 panel 是否已经为这条评论注入过（(panel, 评论) 对记账，见 PROCESSED）。 */
    private static boolean alreadyInjected(Object panel, Object comment) {
        WeakReference<Object> done = PROCESSED.get(panel);
        return done != null && done.get() == comment;
    }

    /**
     * 把注入排到主线程队列**最前面**。
     *
     * <p>宿主注册是在主线程里连续调 LIZ 的，当前这条消息跑完时这一批就结束了，
     * 候选池是全的 —— 所以这一轮我们能拿到全部候选。
     *
     * <p>为什么用 {@code postAtFrontOfQueue} 而不是 {@code post}：宿主自己 post 的
     * 「渲染面板」任务还在队列里，排到队尾就可能晚于渲染 —— 注入的那一项赶不上这一轮
     * 渲染，**整项都不显示**，比图标不对更糟。抢到队首就不会。
     *
     * <p>只排一次，不反复等：万一宿主把这一批拆成多条消息注册，我们这一轮拿到的候选
     * 池不完整，也照样注入（挑不到就退回第一项 = 现在的行为），绝不因为等而错过渲染。
     */
    private static void scheduleInject(Object panel, Pending pending) {
        Handler handler = mainHandler;
        if (handler == null) {
            // 拿不到 Handler：退回旧行为，立刻用第一个项当模板（图标照旧，但不会更差）
            injectNow(panel, pending, "没有主线程 Handler");
            return;
        }
        try {
            handler.postAtFrontOfQueue(() -> onScheduled(panel, pending));
        } catch (Throwable error) {
            HostMenuInjector.log("评论面板注入排期失败，退回立刻注入 ← " + error);
            injectNow(panel, pending, "排期失败");
        }
    }

    private static void onScheduled(Object panel, Pending pending) {
        try {
            synchronized (PENDING) {
                if (PENDING.get(panel) != pending) {
                    // 这一批已被 panel 复用丢弃/替换：旧排期不能拿新一批
                    // 候选提前注入（候选还没收全，模板挑选会退化）
                    return;
                }
            }
            if (pending.comment != null && alreadyInjected(panel, pending.comment)) {
                synchronized (PENDING) {
                    PENDING.remove(panel, pending);
                }
                return;
            }
        } catch (Throwable error) {
            HostMenuInjector.log("评论面板排期回调异常 ← " + error);
            return;
        }
        injectNow(panel, pending, null);
    }

    /**
     * 真正注入：从候选池里挑一个图标搭的模板，走原来的克隆 + 注册链路。
     *
     * @param deferNote 非 null 表示没能排期、退回「立刻注入」，只用于诊断
     */
    private static void injectNow(Object panel, Pending pending, String deferNote) {
        try {
            synchronized (PENDING) {
                // 只摘自己这一批：panel 已复用到新评论时 PENDING 里是新一批，
                // 不能顺手摘掉（新一批的排期回调还要靠它认身份）
                PENDING.remove(panel, pending);
            }
        } catch (Throwable error) {
            HostMenuInjector.log("评论面板候选池读取异常 ← " + error);
            return;
        }
        if (pending == null || pending.candidates.isEmpty()) {
            return;
        }
        List<Candidate> candidates = pending.candidates;
        Candidate fallback = candidates.get(0);

        Candidate chosen = fallback;
        String reason;
        try {
            TemplateChoice choice = pickTemplate(candidates);
            chosen = choice.candidate;
            reason = choice.reason;
        } catch (Throwable error) {
            chosen = fallback;
            reason = "挑模板失败，退回第一项 ← " + error;
        }
        HostMenuInjector.info("评论面板选模板：标题=「" + titleOrUnknown(chosen)
                + "」 类=" + chosen.item.getClass().getName()
                + " 槽位=" + chosen.key
                + " 理由=" + reason
                + " 候选=" + candidates.size() + " 项"
                + (deferNote == null ? "" : "（" + deferNote + "）"));

        Object comment;
        CommentHook.Media media;
        try {
            // 身份以收集期认定的为准（E2）；没认到再从模板现解析
            comment = pending.comment;
            if (comment == null) {
                comment = resolveComment(chosen.item);
            }
            if (comment == null) {
                comment = resolveComment(fallback.item);
            }
            if (comment == null) {
                logOnce("评论面板未注入：候选模板里都拿不到评论对象（模板="
                        + chosen.item.getClass().getName() + "）");
                return;
            }
            media = CommentHook.mediaOf(comment);
        } catch (Throwable error) {
            HostMenuInjector.log("评论面板未注入：探测媒体失败 ← " + error);
            return;
        }
        if (media == null || media.isEmpty()) {
            logOnce("评论面板未注入：这条评论没有图片也没有语音");
            return;
        }
        // 跨分组去重：同一 panel 已为同一评论 id 注入过就跳过，
        // 不管这一组解析出的评论对象是不是同一个实例。
        String commentId = media.commentId == null ? "" : media.commentId;
        if (commentId.isEmpty()) {
            // cid 采不到时用首个媒体 URL 作稳定特征兜底，仍跨组一致。
            if (media.hasImages() && !media.imageCandidates.get(0).isEmpty()) {
                commentId = "url:" + media.imageCandidates.get(0).get(0);
            } else if (media.hasAudio()) {
                commentId = "url:" + media.audioCandidates.get(0);
            }
        }
        if (!commentId.isEmpty() && commentId.equals(PROCESSED_IDS.get(panel))) {
            HostMenuInjector.info("评论面板跨分组重复注入已跳过：评论id=" + commentId);
            return;
        }
        // 跨分组只靠标题存在性：候选里已有我们的下载项才跳过，
        // 不再用全局时间窗记账（2026-12-25：时间窗会误杀重开/新面板）。
        for (Candidate c : candidates) {
            String t = c.title == null ? "" : c.title;
            if (t.contains("无水印下载")) {
                HostMenuInjector.info("评论面板已有下载入口，跳过重复注入");
                return;
            }
        }
        // 举报组整批不注入、不记账：正常分组（转发/复制/收藏/保存那组）
        // 的候选里没有举报项，举报分组那一批必然含举报项。上一版只在
        // 「全是举报」时跳过，举报批次里混着标题读不到的隐藏项时被当成
        // 正常候选注入进举报组并占了全局去重名额，随后正常组被去重挡掉，
        // 入口一个都不显示（2026-12-24 真机）。含举报即整批跳过，
        // 正常组注入成功才记账，顺序无论谁先到都只剩正常组那一份。
        boolean hasReport = false;
        boolean hasNormal = false;
        for (Candidate c : candidates) {
            String t = c.title == null ? "" : c.title;
            if (t.contains("举报")
                    || c.item.getClass().getSimpleName().contains("Report")) {
                hasReport = true;
            }
            if (t.contains("保存") || t.contains("收藏") || t.contains("复制")
                    || t.contains("转发")) {
                hasNormal = true;
            }
        }
        if (hasReport && !hasNormal) {
            HostMenuInjector.info("评论面板举报分组整批不注入（不占去重名额）");
            return;
        }
        if (hasReport && (titleOrUnknown(chosen).contains("举报")
                || chosen.item.getClass().getSimpleName().contains("Report"))) {
            // 合并批次（正常项与举报同批）：模板换非举报候选，照常注入一份。
            for (Candidate c : candidates) {
                String t = c.title == null ? "" : c.title;
                if (!t.contains("举报")
                        && !c.item.getClass().getSimpleName().contains("Report")) {
                    chosen = c;
                    fallback = c;
                    break;
                }
            }
        }

        int added = 0;
        if (media.hasImages() && injectWithFallback(
                panel, chosen, fallback, true, media.imageCandidates.size())) {
            added++;
        }
        if (media.hasAudio() && injectWithFallback(panel, chosen, fallback, false, 0)) {
            added++;
        }
        if (added > 0) {
            // 注入真的成功了才记账（E2）：旧实现注入前就标记，一次克隆/注册
            // 失败这个 panel 就永远没入口了。全部失败（added==0）不标记，
            // 宿主后续再注册项/重开面板时还能重试；部分成功（图片进了、
            // 语音没进）照样标记 —— 重试会把已进的那项再注入一份成双入口，
            // 比少一个语音入口更糟，失败原因已在日志里。
            PROCESSED.put(panel, new WeakReference<>(comment));
            if (!commentId.isEmpty()) {
                PROCESSED_IDS.put(panel, commentId);
            }
            lastInjectedAt = SystemClock.uptimeMillis();
            lastInjectedCommentId = media.commentId == null ? "" : media.commentId;
        }
        String summary = "评论面板注入" + (added > 0 ? "成功" : "失败")
                + "：模板=" + chosen.item.getClass().getName()
                + " 槽位=" + chosen.key
                + " 加了 " + added + " 项"
                + " 图片=" + media.imageCandidates.size()
                + " 语音=" + media.audioCandidates.size()
                + " 评论=" + comment.getClass().getName();
        if (added > 0) {
            HostMenuInjector.info(summary);
        } else {
            HostMenuInjector.log(summary);
        }
    }

    /** 先用挑中的模板；克隆/注册失败就退回第一项（保底，行为不比原来差）。 */
    private static boolean injectWithFallback(
            Object panel, Candidate chosen, Candidate fallback, boolean images, int count
    ) {
        try {
            if (injectOne(panel, chosen.key, chosen.item, images, count)) {
                return true;
            }
        } catch (Throwable error) {
            HostMenuInjector.log("评论面板注入异常（首选模板）← " + error);
        }
        if (fallback == null || fallback.item == chosen.item) {
            return false;
        }
        HostMenuInjector.log("评论面板注入：首选模板不可用，退回第一项「"
                + titleOrUnknown(fallback) + "」");
        try {
            return injectOne(panel, fallback.key, fallback.item, images, count);
        } catch (Throwable error) {
            HostMenuInjector.log("评论面板注入异常（退回第一项）← " + error);
            return false;
        }
    }

    // ---------------------------------------------------------------- 挑模板

    private static final class TemplateChoice {
        final Candidate candidate;
        final String reason;

        TemplateChoice(Candidate candidate, String reason) {
            this.candidate = candidate;
            this.reason = reason;
        }
    }

    /**
     * 挑模板：标题含「下载/保存/相册」优先，其次「图片/收藏」，都没有就退回第一项。
     * 同分取先注册的那个（严格大于才替换）。
     */
    private static TemplateChoice pickTemplate(List<Candidate> candidates) {
        Candidate best = null;
        int bestScore = 0;
        String bestWord = null;
        StringBuilder roster = new StringBuilder();
        for (Candidate candidate : candidates) {
            String className = candidate.item.getClass().getSimpleName();
            if (roster.length() > 0) {
                roster.append('/');
            }
            roster.append(className);
            String title = candidate.title;
            // 类名分先算：标题读不到的 SaveImage 此前被 title 空跳过，
            // 反而让「识别图片」(VisualSearch，标题含图片) 当了模板。
            int score = title == null || title.isEmpty() ? 0 : scoreOf(title);
            if (className.contains("SaveImage") || className.contains("Download")) {
                score = Math.max(score, 3);
            }
            if (className.contains("Search") || className.contains("Report")) {
                score = 0;
            }
            // renders 只作加分、不作硬门槛：注册时 ChannelModel.g 可能还没
            // 置位（渲染开关在 presenter 绑定阶段才定），硬跳过会把整批
            // 候选全排除、退回第一项 VisualSearch（2026-12-25 真机日志：
            // 选模板标题读不到、克隆 VisualSearch，而保存项明明在面板里）。
            int weighted = score * 2 + (renders(candidate.item) ? 1 : 0);
            if (score > 0 && weighted > bestScore) {
                bestScore = weighted;
                best = candidate;
                bestWord = score >= 3 ? className : matchedWord(title, score);
            }
        }
        if (best != null) {
            return new TemplateChoice(best,
                    "命中「" + bestWord + "」，图标最搭；候选=" + roster);
        }
        // 实在没有保存/下载类：退回第一个非 Search/Report 候选，
        // 避免拿识别图片/举报的图标当下载入口；全是这类才退第一项，
        // 并在日志注明批次构成，方便判断是批次缺项还是判定问题。
        for (Candidate candidate : candidates) {
            String className = candidate.item.getClass().getSimpleName();
            if (!className.contains("Search") && !className.contains("Report")) {
                return new TemplateChoice(candidate,
                        "批次无保存/下载类候选，退回非识别/举报项；候选=" + roster);
            }
        }
        return new TemplateChoice(candidates.get(0),
                "批次只有识别/举报类候选，只能退回第一项；候选=" + roster);
    }

    private static int scoreOf(String title) {
        for (String word : HINTS_DOWNLOAD) {
            if (title.contains(word)) {
                return 2;
            }
        }
        for (String word : HINTS_IMAGE) {
            if (title.contains(word)) {
                return 1;
            }
        }
        return 0;
    }

    private static String matchedWord(String title, int score) {
        String[] words = score >= 2 ? HINTS_DOWNLOAD : HINTS_IMAGE;
        for (String word : words) {
            if (title.contains(word)) {
                return word;
            }
        }
        return "";
    }

    /**
     * 这一项宿主会不会渲染：读 ChannelModel 的 boolean 字段 g（渲染开关）。
     *
     * <p>优先读 {@code channelModelClass} 上声明的那个 —— 子类里同名字段含义可能完全不同，
     * 误读会把好模板排除掉。读不到就当会渲染（宁可少一层保险，也不误杀候选）。
     */
    private static boolean renders(Object item) {
        try {
            Field base = channelModelClass == null ? null
                    : channelModelClass.getDeclaredField("g");
            if (base != null && base.getType() == boolean.class) {
                base.setAccessible(true);
                return base.getBoolean(item);
            }
        } catch (Throwable ignored) {
            // 基类上没有这个字段：往下按继承链找
        }
        try {
            for (Class<?> type = item.getClass(); type != null && type != Object.class;
                    type = type.getSuperclass()) {
                for (Field field : type.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())
                            || field.getType() != boolean.class
                            || !"g".equals(field.getName())) {
                        continue;
                    }
                    field.setAccessible(true);
                    return field.getBoolean(item);
                }
            }
        } catch (Throwable ignored) {
            // 读不到就按「会渲染」处理，不因此排除候选
        }
        return true;
    }

    /** 读宿主项的标题（getTitle）。读不到返回 null —— 只影响挑选，不影响注入。 */
    private static String hostTitle(Object item) {
        try {
            Method getter = HostMenuInjector.methodInHierarchy(
                    item.getClass(), HostVersionProfile.active().commentTitle, new Class<?>[0]);
            if (getter == null || Modifier.isStatic(getter.getModifiers())
                    || !CharSequence.class.isAssignableFrom(getter.getReturnType())) {
                return null;
            }
            getter.setAccessible(true);
            Object value = getter.invoke(item);
            return value == null ? null : value.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String titleOrUnknown(Candidate candidate) {
        String title = candidate.title;
        return title == null || title.isEmpty() ? "读不到标题" : clip(title);
    }

    private static String clip(String text) {
        return text.length() <= MAX_TITLE_LOG ? text : text.substring(0, MAX_TITLE_LOG) + "…";
    }


    private static boolean injectOne(
            Object panel, Object key, Object template, boolean images, int count
    ) {
        Object ours = cloneItem(template);
        if (ours == null) {
            return false;
        }
        rewriteTitleFields(ours, titleFor(images, count));
        remember(ours, template, images, count);
        installHooks(template);
        try {
            addMethod.setAccessible(true);
            // 走宿主自己的注册入口：它照原样把我们这一项塞进同一个槽位，
            // 后面的 QUIModule 创建 / presenter 绑定 / 渲染全部由宿主完成。
            addMethod.invoke(panel, key, ours);
        } catch (Throwable error) {
            HostMenuInjector.log("评论面板注入失败：往宿主槽位里 add 失败 ← " + error);
            return false;
        }
        HostMenuInjector.info("评论面板注入一项：" + titleFor(images, count)
                + "（克隆自 " + template.getClass().getName() + "）");
        return true;
    }

    // ---------------------------------------------------------------- 克隆宿主项

    /**
     * 用模板的 Class 造一个新实例，并把模板的实例字段全抄过来。
     *
     * <p>构造器参数按<b>类型</b>去模板实例里找同类型的字段取值，不写死字段名，
     * 也不写死混淆类名（类是从模板项的 getClass() 拿的）。
     */
    private static Object cloneItem(Object template) {
        Class<?> itemClass = template.getClass();
        Constructor<?>[] constructors = itemClass.getDeclaredConstructors();
        Arrays.sort(constructors,
                (a, b) -> Integer.compare(b.getParameterCount(), a.getParameterCount()));
        for (Constructor<?> constructor : constructors) {
            Class<?>[] types = constructor.getParameterTypes();
            if (types.length == 0 || types.length > MAX_CTOR_ARGS) {
                continue;
            }
            Object[] arguments = new Object[types.length];
            boolean ok = true;
            for (int i = 0; i < types.length; i++) {
                Object value = fieldValueOfType(template, types[i]);
                if (value == null) {
                    ok = false;
                    break;
                }
                arguments[i] = value;
            }
            if (!ok) {
                continue;
            }
            try {
                constructor.setAccessible(true);
                Object ours = constructor.newInstance(arguments);
                int copied = copyFields(template, ours);
                HostMenuInjector.info("已克隆评论面板项：" + itemClass.getName()
                        + "，抄到字段 " + copied + " 个");
                return ours;
            } catch (Throwable error) {
                HostMenuInjector.log("造评论面板项失败（" + types.length + " 参构造器）← " + error);
            }
        }
        HostMenuInjector.log("造评论面板项失败：模板项 " + itemClass.getName()
                + " 没有能用的构造器");
        return null;
    }

    /** 抄实例字段：宿主在 bind 里是直接读字段的，不抄就对不上模板。 */
    private static int copyFields(Object from, Object to) {
        int copied = 0;
        for (Class<?> type = from.getClass(); type != null && type != Object.class;
                type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    field.set(to, field.get(from));
                    copied++;
                } catch (Throwable ignored) {
                    // 单个字段抄不到不影响其它字段（final 字段构造器已经设好了）
                }
            }
        }
        return copied;
    }

    /**
     * 把克隆体里等于宿主标题的 String 字段改成我们的标题。
     *
     * 2026-12-22 真机：注入项显示「举报」而不是「下载图片」——
     * 宿主新版 bind 时可能直接读字段（或标题方法改了名），
     * getTitle 拦截没生效。字段层面先改掉，方法层面再兜底。
     */
    private static void rewriteTitleFields(Object ours, String oursTitle) {
        for (Class<?> type = ours.getClass(); type != null && type != Object.class;
                type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.getType() != String.class) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    Object value = field.get(ours);
                    if (value instanceof String && isHostTitle((String) value)
                            && !oursTitle.equals(value)) {
                        field.set(ours, oursTitle);
                        HostMenuInjector.info("评论面板标题字段已改：「" + value
                                + "」→「" + oursTitle + "」字段=" + field.getName());
                    }
                } catch (Throwable ignored) {
                    // final 字段改不了，靠方法拦截兜底
                }
            }
        }
    }

    private static boolean isHostTitle(String value) {
        for (String title : HOST_TITLES) {
            if (title.equals(value)) {
                return true;
            }
        }
        return false;
    }

    /** 在对象里找一个类型完全一致的实例字段的值。 */
    private static Object fieldValueOfType(Object owner, Class<?> wanted) {
        for (Class<?> type = owner.getClass(); type != null && type != Object.class;
                type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.getType() != wanted) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    Object value = field.get(owner);
                    if (value != null) {
                        return value;
                    }
                } catch (Throwable ignored) {
                    // 换下一个
                }
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- 实例级拦截

    /**
     * 把模板 Class 继承链上的非静态方法全 hook 一遍。
     *
     * <p>每个方法只 hook 一次（同一个方法重复 hook 会静默失效）。
     * 拦截器按 this 的<b>身份</b>判断：不是我们的实例就原样放行，
     * 宿主自己的项不受任何影响。
     */
    private static void installHooks(Object template) {
        DouyinModule mod = module;
        if (mod == null) {
            return;
        }
        for (Class<?> type = template.getClass(); type != null && type != Object.class;
                type = type.getSuperclass()) {
            Method[] methods;
            try {
                methods = type.getDeclaredMethods();
            } catch (Throwable error) {
                continue;
            }
            for (Method method : methods) {
                int modifiers = method.getModifiers();
                if (Modifier.isStatic(modifiers) || Modifier.isAbstract(modifiers)
                        || method.isSynthetic() || isObjectMethod(method)) {
                    // hashCode/equals/toString 不 hook（审查条目 46）：转发模板会让
                    // 克隆项与模板同 hash/相等，污染宿主集合与去重
                    continue;
                }
                hookOnce(mod, method);
            }
        }
    }

    /** Object 的三个方法（子类覆写版）：身份语义必须留给克隆体自己。 */
    private static boolean isObjectMethod(Method method) {
        String name = method.getName();
        if ("hashCode".equals(name) || "toString".equals(name)) {
            return method.getParameterCount() == 0;
        }
        return "equals".equals(name) && method.getParameterCount() == 1
                && method.getParameterTypes()[0] == Object.class;
    }

    private static void hookOnce(DouyinModule mod, Method method) {
        synchronized (HOOKED) {
            if (!HOOKED.add(method)) {
                return;
            }
        }
        try {
            mod.hook(method)
                    .setId("douyin-comment-item-" + method.getDeclaringClass().getName()
                            + "-" + method.getName())
                    .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object self;
                        try {
                            self = chain.getThisObject();
                        } catch (Throwable error) {
                            return chain.proceed();
                        }
                        Entry entry = entryOf(self);
                        if (entry == null) {
                            // 宿主自己的项：一个字节都不改
                            return chain.proceed();
                        }
                        try {
                            logMethodOnce(method);
                            Object template = entry.template.get();
                            Object value = ourValue(method, self, template, chain.getArgs());
                            if (value == PROCEED) {
                                return chain.proceed();
                            }
                            if (value != NOT_HANDLED) {
                                return value;
                            }
                            /* 模板按**实例**取（审查条目 46）：这个方法只会被 hook 一次
                             * （HOOKED 去重），闭包捕获的模板是第一次注入时的、早就过期。
                             * 模板已被回收时在克隆体自己身上跑原实现（字段已抄齐）。 */
                            if (template == null) {
                                return chain.proceed();
                            }
                            return delegate(method, template, chain.getArgs());
                        } catch (Throwable error) {
                            HostMenuInjector.log("评论面板入口代理异常 " + method.getName()
                                    + " ← " + error);
                            // 点击方法异常时吃掉，绝不 proceed 走模板的举报/收藏动作
                            HostVersionProfile p = HostVersionProfile.active();
                            if (method.getReturnType() == void.class
                                    && method.getParameterCount() == 1
                                    && method.getParameterTypes()[0] == int.class
                                    && (p.commentClick.equals(method.getName())
                                            || p.commentClickLegacy.equals(method.getName()))) {
                                return null;
                            }
                            try {
                                return chain.proceed();
                            } catch (Throwable ignored) {
                                return safeDefault(method.getReturnType());
                            }
                        }
                    });
        } catch (Throwable error) {
            HostMenuInjector.log("hook 评论面板项方法失败 " + method.getName() + " ← " + error);
        }
    }

    /** 我们自己定的返回值；不归我们管的方法返回 {@link #NOT_HANDLED}。 */
    private static Object ourValue(
            Method method, Object self, Object template, List<Object> args) {
        Class<?> returnType = method.getReturnType();
        String name = method.getName();
        boolean voidInt = returnType == void.class && method.getParameterCount() == 1
                && method.getParameterTypes()[0] == int.class;
        // 点击名字+签名双认（41.6.0 静态核对）：真点击只有 LJJ(I)V，
        // 旧版名为 LJJI(I)V。绝不能再按「任意 void(int)」认——同层级还有
        // 曝光回调 LIZIZ(I)（presenter 显示面板时就调）和 setPos/LIZLLL
        // 两个 setter，一刀切会让面板一打开就自动触发下载。
        HostVersionProfile profile = HostVersionProfile.active();
        if (voidInt && (profile.commentClick.equals(name)
                || profile.commentClickLegacy.equals(name))) {
            onClick(self);
            return null;
        }
        // 非点击的 void(int)：明确放行宿主原实现、在我们自己的实例上执行。
        // 转发给模板会把位置/样式字段设到模板身上，我们这一项永远设不上。
        if (voidInt && ("LIZIZ".equals(name) || "setPos".equals(name)
                || "LIZLLL".equals(name) || "LJJIII".equals(name))) {
            return PROCEED;
        }
        // 档案名 → 规范名，未命中档案的方法名原样进 switch（签名兜底不变）
        String canonical = name;
        if (profile.commentTitle.equals(name)) {
            canonical = "getTitle";
        } else if (profile.commentTag.equals(name)) {
            canonical = "getTag";
        } else if (profile.commentVisibility.equals(name)) {
            canonical = "LJJI";
        } else if (profile.commentCustomView.equals(name)) {
            canonical = "LJJII";
        } else if (profile.commentLayoutStyle.equals(name)) {
            canonical = "LJIJJ";
        }
        switch (canonical) {
            case "getTitle":
                // 标题只认 getTitle()CharSequence（41.6.0 实测名字未变）。
                // 不再按「无参返回文字且值等于宿主标题」放宽认：同层级还有
                // 副标题/评论原文等文字方法，值撞上宿主标题就会被误换。
                return method.getParameterCount() == 0
                        && CharSequence.class.isAssignableFrom(returnType)
                        ? titleOf(self) : NOT_HANDLED;
            case "getTag":
                // 宿主用来区分项的 tag，用自己的保证不撞
                return method.getParameterCount() == 0 && returnType == String.class
                        ? tagOf(self) : NOT_HANDLED;
            case "LJJI":
                // 可见性 LJJI()Z（41.6.0 实测）：我们的入口只要有媒体就一定要显示。
                // void(int) 的旧版点击已在上面处理，这里只剩 boolean 无参。
                return method.getParameterCount() == 0 && returnType == boolean.class
                        ? Boolean.TRUE : NOT_HANDLED;
            case "LJJII":
                // LJJII(FrameLayout)Z 是自定义视图开关：true 会隐藏图标和文字、
                // 显示空的 FrameLayout。必须返回 false 走正常图标+文字渲染。
                // 旧版若是无参 ()Z 可见性，则返回 true 兼容。
                if (returnType != boolean.class) {
                    return NOT_HANDLED;
                }
                return method.getParameterCount() == 0 ? Boolean.TRUE : Boolean.FALSE;
            case "LJIILLIIL":
                // 不是副标题：41.6.0 presenter 实读，它是图标 URL
                // （Lighten.load(url).into(imageView)）。接管成文字会把图标弄坏，
                // 必须转发模板拿真实图标地址。
                return NOT_HANDLED;
            case "LJIJJ":
                // 布局样式选择：false = 默认布局，和同排其它项一致
                return method.getParameterCount() == 0 && returnType == boolean.class
                        ? Boolean.FALSE : NOT_HANDLED;
            default:
                return NOT_HANDLED;
        }
    }

    /** 没被我们覆写的方法：转发给模板实例，拿到宿主真实值（图标、尺寸、样式…）。 */
    private static Object delegate(Method method, Object template, List<Object> args) {
        try {
            method.setAccessible(true);
            Object[] arguments = args == null ? new Object[0] : args.toArray();
            return method.invoke(template, arguments);
        } catch (Throwable error) {
            return safeDefault(method.getReturnType());
        }
    }

    /**
     * 兜底返回值（审计 P0）：delegate/proceed 异常时绝不能给基本类型返回
     * null——宿主拿到后拆箱（longValue/doubleValue/booleanValue…）即 NPE
     * 崩在宿主进程。全部基本类型与包装类型给非 null 零值；String 给
     * 空串；数组给空数组、枚举给首个常量（宿主遍历/switch 不炸）；
     * void 与其余引用类型给 null（引用类型 null 是合法值）。
     */
    private static Object safeDefault(Class<?> returnType) {
        if (returnType == boolean.class || returnType == Boolean.class) {
            return Boolean.FALSE;
        }
        if (returnType == byte.class || returnType == Byte.class) {
            return (byte) 0;
        }
        if (returnType == short.class || returnType == Short.class) {
            return (short) 0;
        }
        if (returnType == int.class || returnType == Integer.class) {
            return 0;
        }
        if (returnType == long.class || returnType == Long.class) {
            return 0L;
        }
        if (returnType == float.class || returnType == Float.class) {
            return 0f;
        }
        if (returnType == double.class || returnType == Double.class) {
            return 0d;
        }
        if (returnType == char.class || returnType == Character.class) {
            return '\0';
        }
        if (returnType == String.class) {
            return "";
        }
        if (returnType.isArray()) {
            return java.lang.reflect.Array.newInstance(
                    returnType.getComponentType(), 0);
        }
        if (returnType.isEnum()) {
            Object[] constants = returnType.getEnumConstants();
            return constants != null && constants.length > 0 ? constants[0] : null;
        }
        return null;
    }

    // ---------------------------------------------------------------- 点击

    private static void onClick(Object self) {
        Entry entry = entryOf(self);
        if (entry == null) {
            return;
        }
        Object params = paramsOf(self);
        try {
            // S3 运行时急停：入口注入后撤不回来，点击时现读总开关。
            // 放在探测之前，关着就直接提示，不先弹「没有可下载」误导用户；
            // startDownload 里还有同一道检查兜底（拿不到 Activity 时）。
            Activity early = activityOf(params);
            if (early == null) {
                early = ImmersiveUi.currentActivity();
            }
            if (early != null && CommentHook.masterSwitchBlocks(early)) {
                return;
            }
            Object comment = params == null ? null : fieldOfType(params, commentClass);
            CommentHook.Media media = null;
            if (comment != null) {
                try {
                    media = CommentHook.mediaOf(comment);
                } catch (Throwable error) {
                    HostMenuInjector.log("评论面板点击时重扫失败 ← " + error);
                }
            }
            if (media == null || media.isEmpty()
                    || (entry.images ? !media.hasImages() : !media.hasAudio())) {
                toast(params, entry.images ? "这条评论没有可下载的图片" : "这条评论没有可下载的语音");
                return;
            }
            Activity activity = activityOf(params);
            if (activity == null) {
                activity = ImmersiveUi.currentActivity();
            }
            CommentHook.requestDownload(activity, media, entry.images);
        } catch (Throwable error) {
            HostMenuInjector.log("评论面板入口点击异常 ← " + error);
        } finally {
            // 点完让宿主自己把面板关掉（基类 LJJI 本来就会 dismiss）
            dismiss(params);
        }
    }

    private static void dismiss(Object params) {
        if (params == null) {
            return;
        }
        try {
            // 不写死 androidx 的类身份：按类名找那个 DialogFragment 字段
            Object fragment = fieldOfTypeName(params, DIALOG_FRAGMENT_NAME);
            if (fragment == null) {
                return;
            }
            Method dismiss = HostMenuInjector.methodInHierarchy(
                    fragment.getClass(), "dismissAllowingStateLoss", new Class<?>[0]);
            if (dismiss == null) {
                return;
            }
            dismiss.setAccessible(true);
            dismiss.invoke(fragment);
        } catch (Throwable error) {
            HostMenuInjector.log("评论面板入口关闭面板失败 ← " + error);
        }
    }

    // ---------------------------------------------------------------- 从我们的项里取宿主数据

    /**
     * 我们这一项的 actionParams（X.0gAF）：评论对象就在它的 LJIIIIZZ 字段里。
     *
     * <p>不写死混淆类名：在项的字段里找「自己内部还挂着 Comment 的那个对象」。
     */
    private static Object paramsOf(Object ours) {
        for (Class<?> type = ours.getClass(); type != null && type != Object.class;
                type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                Object value;
                try {
                    field.setAccessible(true);
                    value = field.get(ours);
                } catch (Throwable ignored) {
                    continue;
                }
                if (value == null || value instanceof android.view.View
                        || value.getClass().getName().startsWith("java.")) {
                    continue;
                }
                if (fieldOfType(value, commentClass) != null) {
                    return value;
                }
            }
        }
        return null;
    }

    private static Object resolveComment(Object template) {
        Object params = paramsOf(template);
        return params == null ? null : fieldOfType(params, commentClass);
    }

    /** 字段声明类型就是 wanted（或其父类型），且值是 wanted 的实例。 */
    private static Object fieldOfType(Object owner, Class<?> wanted) {
        if (owner == null || wanted == null) {
            return null;
        }
        for (Class<?> type = owner.getClass(); type != null && type != Object.class;
                type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    Object value = field.get(owner);
                    if (value != null && wanted.isInstance(value)) {
                        return value;
                    }
                } catch (Throwable ignored) {
                    // 单个字段读不到不影响其它候选
                }
            }
        }
        return null;
    }

    /**
     * 按类名找字段值：androidx 的 DialogFragment 不在模块的编译路径里，
     * 写死类身份会在宿主 ClassLoader 下找不到，所以只比类名。
     */
    private static Object fieldOfTypeName(Object owner, String wantedName) {
        if (owner == null || wantedName == null) {
            return null;
        }
        for (Class<?> type = owner.getClass(); type != null && type != Object.class;
                type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    Object value = field.get(owner);
                    if (value == null) {
                        continue;
                    }
                    for (Class<?> valueType = value.getClass(); valueType != null;
                            valueType = valueType.getSuperclass()) {
                        if (wantedName.equals(valueType.getName())) {
                            return value;
                        }
                    }
                } catch (Throwable ignored) {
                    // 单个字段读不到不影响其它候选
                }
            }
        }
        return null;
    }

    private static Activity activityOf(Object params) {
        if (params == null) {
            return null;
        }
        for (Class<?> type = params.getClass(); type != null && type != Object.class;
                type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    Object value = field.get(params);
                    if (value instanceof Activity activity) {
                        return activity;
                    }
                } catch (Throwable ignored) {
                    // 换下一个
                }
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- 身份登记

    private static void remember(Object ours, Object template, boolean images, int count) {
        synchronized (OURS) {
            pruneTracked();
            // 活条目不淘汰（审查条目 16）
            OURS.add(new Entry(ours, template, images, count));
        }
    }

    /**
     * 本次长按的这条评论，注入入口是否已经成功注入过。
     *
     * <p>悬浮按钮用（审查条目 36 双入口）：本次长按的面板里已经有注入项时
     * 不再显示悬浮圆按钮；注入没挂上/没成功时悬浮按钮照常兜底。
     *
     * <p>E2 收紧：旧实现只看时间窗（抓取时刻往前 300ms），上一条评论的
     * 面板刚注入完、用户立刻长按另一条评论且这次注入失败时，悬浮按钮被
     * 上一个面板的注入误抑制，两个入口全没。现在先认评论 id 身份，
     * id 对上才看时间；id 采不到时退回纯时间窗，但余量从 300ms 收紧到
     * 100ms —— 我们的长按阈值（450ms）本就早于宿主（~500ms），注入
     * 正常发生在抓取时刻之后，往前余量只为兜主线程卡顿下两个定时器
     * 的先后抖动，100ms 足够，窗口越小误抑制概率越低。代价：极端卡顿
     * 下注入早于抓取 100ms 以上会双入口并存（悬浮按钮 + 面板项），
     * 只是多一个入口，比误抑制丢全部入口轻。
     */
    static boolean injectedFor(String commentId, long sinceUptimeMs) {
        long at = lastInjectedAt;
        if (at == 0 || at < sinceUptimeMs - 100L) {
            return false;
        }
        if (commentId != null && !commentId.isEmpty()) {
            return commentId.equals(lastInjectedCommentId);
        }
        return true;
    }

    private static Entry entryOf(Object candidate) {
        if (candidate == null) {
            return null;
        }
        synchronized (OURS) {
            for (int i = OURS.size() - 1; i >= 0; i--) {
                Entry entry = OURS.get(i);
                Object value = entry.ref.get();
                if (value == null) {
                    OURS.remove(i);
                    continue;
                }
                if (value == candidate) {
                    return entry;
                }
            }
        }
        return null;
    }

    private static boolean isOurs(Object candidate) {
        return entryOf(candidate) != null;
    }

    private static void pruneTracked() {
        for (int i = OURS.size() - 1; i >= 0; i--) {
            if (OURS.get(i).ref.get() == null) {
                OURS.remove(i);
            }
        }
    }

    private static String titleOf(Object self) {
        Entry entry = entryOf(self);
        return entry == null ? TITLE_IMAGES : titleFor(entry.images, entry.count);
    }

    private static String tagOf(Object self) {
        Entry entry = entryOf(self);
        return entry != null && !entry.images ? TAG_AUDIO : TAG_IMAGES;
    }

    // ---------------------------------------------------------------- 诊断小工具

    private static void logMethodOnce(Method method) {
        String key = method.getDeclaringClass().getName() + "#" + method.getName();
        synchronized (LOGGED_METHODS) {
            if (!LOGGED_METHODS.add(key)) {
                return;
            }
        }
        HostMenuInjector.info("评论面板入口：宿主调了 " + key);
    }

    private static void logOnce(String message) {
        synchronized (LOGGED_METHODS) {
            if (!LOGGED_METHODS.add("once:" + message)) {
                return;
            }
        }
        HostMenuInjector.log(message);
    }

    private static void toast(Object params, String message) {
        Activity activity = activityOf(params);
        if (activity == null) {
            activity = ImmersiveUi.currentActivity();
        }
        if (activity == null) {
            return;
        }
        try {
            Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
        } catch (RuntimeException ignored) {
            // 个别 ROM 后台弹 Toast 会抛 SecurityException
        }
    }
}
