package com.zz.douyin.hook;

import android.app.Activity;
import android.os.Looper;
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
 *     → 逐个 model.LJJII() 决定是否入列
 *     → 最后 VerListRectModel.LIZ(2131415100, model) 逐个注册进 PanelModel
 *
 * 注册入口（我们 hook 的就是它）：
 *   com.ss.android.ugc.aweme.sharer.panelmodel.base.PanelModel
 *     public LIZ(int key, ChannelModel model) : PanelModel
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
 *     LJJII()Z     → 这一项是否显示（1SVa 用它过滤）
 *     LJIJJ()Z     → true 会把整项 alpha 设成 0.6（置灰）
 *
 * 具体子类（都是 CommentLongPressItemModel 的子类，构造器都是 (0gAF, 0g9Z)）：
 *   CopyActionItem / FavoriteActionItem / ReportActionItem / DeleteActionItem
 *   SaveImageActionItem / AudioAsrActionItem / CommonActionItem
 *   ForwardAsStoryActionItem / SearchActionItem / VisualSearchActionItem
 *
 * 点击链路（实读 X.ACListenerS115S0300000_48 / X.ACListenerS277S0200000_48）：
 *   view.getModel().LJJI(model.h)      // h 是 ChannelModel 的位置字段
 *   基类 CommentLongPressItemModel.LJJI(int) 会 dismiss 面板 + 打埋点
 * </pre>
 *
 * <h3>为什么 hook PanelModel.LIZ 而不是 X.1SVa.LIZ</h3>
 *
 * <p>{@code X.1SVa} 是混淆类名（{@code LX/1SVa;}），每版宿主都可能变；
 * {@code PanelModel} 是明文包名，且 {@code LIZ(int, ChannelModel)} 是**所有面板**
 * 注册子项的唯一入口。hook 它之后：
 * <ul>
 *   <li>只有当参数是 {@code CommentLongPressItemModel} 的实例时才动作 —— 分享面板等
 *       其它面板一个字节都不受影响；</li>
 *   <li>我们注入时**再调一次宿主自己的 {@code LIZ}**，宿主照原样把它塞进同一个
 *       SparseArray 槽位，后续 QUIModule 创建 / presenter 绑定 / ViewHolder 复用
 *       全部由宿主完成 —— 我们不造任何 View。</li>
 * </ul>
 *
 * <h3>为什么不用 Proxy</h3>
 *
 * <p>{@code CommentLongPressItemModel} 是 <b>abstract class</b>（不是接口），
 * {@code java.lang.reflect.Proxy} 用不了；凭空造子类要 dexmaker/asm。所以沿用
 * {@link ShareFunctionEntry} 已经真机验证过的做法：<b>克隆宿主已有项 + 实例级拦截</b>。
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

    /** 图标下面那行字。 */
    private static final String TITLE_IMAGES = "下载评论图片";
    private static final String TITLE_AUDIO = "下载评论语音";
    /** 宿主用来区分项的 tag，用自己的保证不和宿主任何一项撞上。 */
    private static final String TAG_IMAGES = "zz_douyin_comment_images";
    private static final String TAG_AUDIO = "zz_douyin_comment_audio";

    /** 拦截器里「这个方法我们不管，转发给模板」的哨兵。 */
    private static final Object NOT_HANDLED = new Object();

    /** 最多记多少个我们自己的实例（面板是低频事件，够用；防止无限增长）。 */
    private static final int MAX_TRACKED = 24;
    /** 构造器参数上限：面板项都是 2~3 参，超过就是认错类了。 */
    private static final int MAX_CTOR_ARGS = 4;

    private static DouyinModule module;
    private static Class<?> panelModelClass;
    private static Class<?> channelModelClass;
    private static Class<?> itemModelClass;
    private static Class<?> commentClass;
    private static Method addMethod;
    private static volatile boolean installed;

    /** 我们自己造出来的项（弱引用 + 身份比较，不泄漏、不误判）。 */
    private static final List<Entry> OURS = new ArrayList<>();
    /** 已经 hook 过的方法：同一个方法重复 hook 会静默失效，必须记住。 */
    private static final Set<Method> HOOKED = new HashSet<>();
    /** 每个被宿主调用的方法只记一次，避免刷屏。 */
    private static final Set<String> LOGGED_METHODS = new HashSet<>();
    /** 这个 PanelModel 实例已经处理过了：LIZ 每加一项都会进来一次。 */
    private static final Map<Object, Boolean> PROCESSED =
            Collections.synchronizedMap(new WeakHashMap<>());

    private CommentItemEntry() {
    }

    /** 我们自己的一个项：记着它是图片还是语音入口。 */
    private static final class Entry {
        final WeakReference<Object> ref;
        final boolean images;

        Entry(Object instance, boolean images) {
            this.ref = new WeakReference<>(instance);
            this.images = images;
        }
    }

    // ---------------------------------------------------------------- 装载

    /** 装载：只 hook 一个 PanelModel.LIZ。任何失败都只记日志。 */
    static void install(DouyinModule mod, ClassLoader loader) {
        if (installed) {
            return;
        }
        module = mod;
        try {
            panelModelClass = Class.forName(PANEL_MODEL_CLASS, false, loader);
            channelModelClass = Class.forName(CHANNEL_MODEL_CLASS, false, loader);
            itemModelClass = Class.forName(ITEM_MODEL_CLASS, false, loader);
        } catch (Throwable absent) {
            HostMenuInjector.log("评论面板数据注入不可用：宿主类不存在 ← " + absent);
            return;
        }
        try {
            commentClass = Class.forName(COMMENT_CLASS, false, loader);
        } catch (Throwable absent) {
            commentClass = null;
        }

        Method add = HostMenuInjector.methodInHierarchy(
                panelModelClass, "LIZ", new Class<?>[]{int.class, channelModelClass});
        String problem = HostMenuInjector.shapeProblem(add, panelModelClass);
        if (problem != null) {
            HostMenuInjector.log("评论面板数据注入不可用：PanelModel.LIZ(int,ChannelModel) "
                    + problem);
            return;
        }
        addMethod = add;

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
            HostMenuInjector.log("评论面板数据注入已挂钩：PanelModel#LIZ(int,ChannelModel)"
                    + "（往宿主自己的 SparseArray 槽位里加一项，不碰 View 树）");
        } catch (Throwable error) {
            HostMenuInjector.log("评论面板数据注入挂钩失败 ← " + error);
        }
    }

    // ---------------------------------------------------------------- 宿主加了一项之后

    private static void onHostAddItem(Object panel, Object key, Object template) {
        if (!ImmersiveUi.isModuleEnabled()) {
            return;
        }
        if (!CommentHook.commentDownloadEnabled()) {
            logOnce("评论面板数据注入跳过：评论下载开关是关的");
            return;
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            logOnce("PanelModel.LIZ：不在主线程，本次不注入（避免和宿主并发）");
            return;
        }
        if (Boolean.TRUE.equals(PROCESSED.get(panel))) {
            return;
        }

        Object comment = resolveComment(template);
        if (comment == null) {
            logOnce("评论面板未注入：模板项里拿不到评论对象（模板="
                    + template.getClass().getName() + "）");
            return;
        }
        CommentHook.Media media;
        try {
            media = CommentHook.mediaOf(comment);
        } catch (Throwable error) {
            HostMenuInjector.log("评论面板未注入：探测媒体失败 ← " + error);
            return;
        }
        if (media == null || media.isEmpty()) {
            logOnce("评论面板未注入：这条评论没有图片也没有语音");
            return;
        }

        PROCESSED.put(panel, Boolean.TRUE);

        int added = 0;
        if (media.hasImages()) {
            added += injectOne(panel, key, template, true) ? 1 : 0;
        }
        if (media.hasAudio()) {
            added += injectOne(panel, key, template, false) ? 1 : 0;
        }
        HostMenuInjector.log("评论面板注入" + (added > 0 ? "成功" : "失败")
                + "：模板=" + template.getClass().getName()
                + " 槽位=" + key
                + " 加了 " + added + " 项"
                + " 图片=" + media.imageCandidates.size()
                + " 语音=" + media.audioCandidates.size()
                + " 评论=" + comment.getClass().getName());
    }

    private static boolean injectOne(
            Object panel, Object key, Object template, boolean images
    ) {
        Object ours = cloneItem(template);
        if (ours == null) {
            return false;
        }
        remember(ours, images);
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
        HostMenuInjector.log("评论面板注入一项：" + (images ? TITLE_IMAGES : TITLE_AUDIO)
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
                HostMenuInjector.log("已克隆评论面板项：" + itemClass.getName()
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
                        || method.isSynthetic()) {
                    continue;
                }
                hookOnce(mod, method, template);
            }
        }
    }

    private static void hookOnce(DouyinModule mod, Method method, Object template) {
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
                        if (!isOurs(self)) {
                            // 宿主自己的项：一个字节都不改
                            return chain.proceed();
                        }
                        try {
                            logMethodOnce(method);
                            Object value = ourValue(method, self);
                            if (value != NOT_HANDLED) {
                                return value;
                            }
                            return delegate(method, template, chain.getArgs());
                        } catch (Throwable error) {
                            HostMenuInjector.log("评论面板入口代理异常 " + method.getName()
                                    + " ← " + error);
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
    private static Object ourValue(Method method, Object self) {
        Class<?> returnType = method.getReturnType();
        switch (method.getName()) {
            case "getTitle":
                // 标题：presenter.onBind 里 textView.setText(model.getTitle())
                return CharSequence.class.isAssignableFrom(returnType)
                        ? titleOf(self) : NOT_HANDLED;
            case "getTag":
                // 宿主用来区分项的 tag，用自己的保证不撞
                return returnType == String.class ? tagOf(self) : NOT_HANDLED;
            case "LJJI":
                // 点击动作：ACListenerS115S0300000_48.onClick 里 model.LJJI(model.h)
                // 返回类型是 void 时返回 null（拦截器原样交回宿主）。
                if (returnType == void.class) {
                    onClick(self);
                    return null;
                }
                return NOT_HANDLED;
            case "LJJII":
                // 这一项是否显示：我们的入口只要有媒体就一定要显示
                return returnType == boolean.class ? Boolean.TRUE : NOT_HANDLED;
            case "LJIJJ":
                // true 会把整项 alpha 设成 0.6（置灰）：我们的入口永远可用
                return returnType == boolean.class ? Boolean.FALSE : NOT_HANDLED;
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

    /** 兜底返回值：boolean 给 false、int 给 0、String 给空串、void 给 null。 */
    private static Object safeDefault(Class<?> returnType) {
        if (returnType == boolean.class) {
            return Boolean.FALSE;
        }
        if (returnType == int.class) {
            return 0;
        }
        if (returnType == String.class) {
            return "";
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

    private static void remember(Object ours, boolean images) {
        synchronized (OURS) {
            pruneTracked();
            if (OURS.size() >= MAX_TRACKED) {
                OURS.remove(0);
            }
            OURS.add(new Entry(ours, images));
        }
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
        return entry != null && !entry.images ? TITLE_AUDIO : TITLE_IMAGES;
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
        HostMenuInjector.log("评论面板入口：宿主调了 " + key);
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
