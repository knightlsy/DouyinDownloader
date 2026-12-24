package com.zz.douyin.hook;

import android.os.Looper;
import android.os.SystemClock;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.zz.douyin.HostVersionProfile;

/**
 * 分享面板底部那排操作图标的「下载」入口 —— 走**宿主自己的数据**。
 *
 * <p>之前十几版都在 View 树里 {@code addView}，和宿主的 ConstraintLayout / RecyclerView
 * 排版搏斗，从来没稳定过（压标题、压头像、跑左上角、闪退）。这一版彻底换方向：
 * 不碰任何 View，只往 {@code ShareFunctionAdapter} 自己的数据 List 里加一项，
 * 让宿主用它的 ViewHolder、它的排版、它的点击链路把它画出来。
 *
 * <h3>宿主真实结构（全部来自 base.apk 反编译，方法体实读）</h3>
 *
 * <pre>
 * ShareFunctionAdapter extends RecyclerView.Adapter implements X.1SW5
 *   public final List f = new ArrayList();      // 渲染真正读的就是它
 *   setData(List):  f.clear(); f.addAll(list); notifyDataSetChanged();
 *   getItemCount(): f.size()
 *   getItemViewType(i):
 *       item = f.getOrNull(i) as X.1SW4
 *       if (02oz.LIZ(a.LIZ) && item != null && !item.LIZ.LJIJ()) return 1;
 *       return 2;
 *   onCreateViewHolder(parent, 1) → ShareFunctionCanvasViewHolder（canvas 渲染）
 *   onCreateViewHolder(parent, *) → ShareFunctionViewHolder（图标 + 文字，经典布局）
 *
 * X.1SW4（列表元素）: final IShareFunction LIZ; final X.1SW1 LIZIZ; final X.1TC9 LIZJ
 *
 * IShareFunction 是**抽象类**（super=Object，interfaces=[]），不是接口 ——
 * 所以 java.lang.reflect.Proxy 用不了（Proxy 只能代理接口）。做法见下。
 * </pre>
 *
 * <h3>为什么不用 Proxy，以及替代做法</h3>
 *
 * <p>{@code IShareFunction} 有 4 个抽象方法（LJI/LJII/LJIIIIZZ/LJIIL）和十几个具体方法，
 * 而且是 class 不是 interface。运行时凭空造一个子类需要 dexmaker/asm（模块里没有，
 * 也不该为这一个入口引字节码生成）。所以改成 <b>克隆宿主已有项 + 实例级拦截</b>：
 *
 * <ol>
 *   <li>从 setData 进来的 List 里挑一个**真实存在、正在被宿主正常渲染**的项当模板；</li>
 *   <li>用模板的 Class 的无参构造器 new 一个我们自己的实例（不是复用模板对象，
 *       复用会让两个格子共享状态、拦截也会连累原格子）；</li>
 *   <li>把模板的 public 字段全部抄过来（{@code a/b/d/e/g/h} 宿主在 bind 里是直接读字段的）；</li>
 *   <li>把模板 Class 继承链上所有非静态方法 hook 一遍，拦截器里按 <b>this 的身份</b>判断：
 *       是我们的实例就返回我们定的值，是宿主自己的实例就 {@code chain.proceed()} 放行；</li>
 *   <li>没被我们覆写的方法一律<b>转发给模板实例</b>调一次 —— 图标 res id、图标 URL、
 *       样式枚举这些我们一个都不猜，全部沿用宿主真实值。</li>
 * </ol>
 *
 * <p>这样做的收益：我们的项和模板项走**完全相同的渲染分支**，宿主不会出现
 * 「找不到 ViewHolder / 类型算不出来」这种问题；即使我们漏覆写了某个方法，
 * 退化的行为也是「和模板一样」，而不是崩。
 *
 * <h3>各方法返回值的依据（都有反编译证据）</h3>
 *
 * <table>
 *   <tr><th>方法</th><th>我们返回</th><th>依据</th></tr>
 *   <tr><td>{@code LJIJ()Z}</td><td>true</td>
 *       <td>{@code getItemViewType} 里 {@code !item.LIZ.LJIJ()} 为假 ⇒ 恒返回 2 ⇒
 *           走 {@code ShareFunctionViewHolder}（图标+文字），绕开 canvas 那一整套
 *           Fresco DataSource / 动画链路；bind 里 {@code LJIJ()==true} 走的是
 *           「徽标不 inflate、只隐藏 + 清动画」的分支。02oz.LIZ 不在我们提取到的
 *           6 个 dex 里，语义未验证 —— 所以不能靠它，必须让 LJIJ 自己把类型钉死。</td></tr>
 *   <tr><td>{@code LIZJ()Z}</td><td>false</td>
 *       <td>bind 里 {@code if (!zLIZJ) itemView.setAlpha(1.0f) else setAlpha(0.34f)} ——
 *           true 是**置灰禁用**。</td></tr>
 *   <tr><td>{@code LIZIZ()Z}</td><td>true</td>
 *       <td>点击监听 {@code X.1SW0.onClick} 里
 *           {@code if ((zLIZJ || LIZIZ()) && (dialog = fn.a.LIZIZ) != null) dialog.dismiss()}
 *           —— 点完让宿主自己把面板关掉（Dialog 是从模板抄来的 {@code a} 字段）。</td></tr>
 *   <tr><td>{@code LJIILIIL()Z}</td><td>跑我们的下载，返回 true</td>
 *       <td>41.6.0 静态核对：点击监听先过 adapter 点击保护，再调
 *           {@code function.LJIILIIL()} —— 这才是每项的「执行动作」，
 *           宿主的 {@code DownloadFunction} 也是覆写它。旧注释误记为
 *           {@code LJIILJJIL()Z}，实际该名是单参 void，不是点击。</td></tr>
 *   <tr><td>{@code LJIIJ()/LJII()}</td><td>"无水印下载"</td>
 *       <td>bind 里 {@code name.setText(item.LIZ.LJIIJ())}（offset 0x724-0x72e）。</td></tr>
 *   <tr><td>{@code LJIIIIZZ()/LJIIIZ()}</td><td>我们自己的 key</td>
 *       <td>{@code LJLJJLL} 里 {@code getDisabledShareEntryToast(LJIIIIZZ())} 非空就会
 *           弹 toast 并**吞掉点击**；用自己的 key 保证查不到。</td></tr>
 *   <tr><td>{@code LJIIZILJ()/LJIILL(1BYB)}</td><td>空实现</td>
 *       <td>这两个是面板侧回调（{@code SharePanelDialog.LJLLL} / 构建器 {@code X.1BXO.LIZ}），
 *           模板的行为不该替我们跑。</td></tr>
 *   <tr><td>其余（Integer 那几个、{@code LIZ()}、{@code LJFF()}）</td><td>转发给模板实例</td>
 *       <td>{@code LJI/LJIIL/LJIIJJI} 由 {@code item.LIZIZ}（样式枚举）决定用哪个当图标 res id，
 *           猜错就是图标空白甚至类型异常；直接用模板的真实值最稳。</td></tr>
 * </table>
 *
 * <h3>安全边界</h3>
 *
 * <p>任何一步失败都是「记一条日志 + 什么都不做」：不 add、不改 List、不 notify。
 * 拦截器整体包 try/catch，出错就退回 {@code chain.proceed()} 让宿主原样跑。
 * 这里<b>没有</b>任何 View 树操作。
 */
final class ShareFunctionEntry {

    private static final String ADAPTER_CLASS =
            "com.ss.android.ugc.aweme.im.share.aweme.only.sharepanel.ui.ShareFunctionAdapter";
    private static final String FUNCTION_CLASS =
            "com.ss.android.ugc.aweme.im.share.aweme.only.sharepanel.core.IShareFunction";

    /** 图标下面那行字。和宿主自带「下载」区分开，表明走的是无水印链路。 */
    private static final String TITLE = "无水印下载";
    /** 宿主用来查「这一项被禁用了吗」的 key，用自己的保证查不到。 */
    private static final String ENTRY_KEY = "zz_douyin_download_entry";

    /** 拦截器里「这个方法我们不管，转发给模板」的哨兵。 */
    private static final Object NOT_HANDLED = new Object();

    private static DouyinModule module;
    private static ClassLoader hostLoader;
    private static Class<?> functionClass;
    private static volatile boolean installed;

    /**
     * 我们自己造出来的 IShareFunction 实例（弱引用 + 身份比较，不泄漏、不误判）。
     *
     * <p>身份表只淘汰弱引用已失效的条目，活条目不设硬上限（审查条目 16）：
     * 旧实现上限 24 且满了 remove(0)，早期面板还留在返回栈时点下去身份判定
     * 失败、走宿主模板动作。活条目数量受宿主面板本身约束，弱引用不憋住实例。
     */
    private static final List<Entry> OURS = new ArrayList<>();
    /** 跨 adapter 去重记账：同一面板多组 adapter 各构建列表时只注入一份。 */
    private static volatile String lastInjectAid = "";
    private static volatile long lastInjectAt;
    private static volatile WeakReference<Object> lastInjectAdapter;

    /** 我们自己的一个项：克隆自哪个模板实例、注入时绑定的是哪个作品。 */
    private static final class Entry {
        final WeakReference<Object> ref;
        /** delegate 按实例取模板（审查条目 46），不用 hook 时闭包捕获的旧模板。 */
        final WeakReference<Object> template;
        /** 注入时占屏作品的 aid；点击时对不上就拒绝下载（审查条目 2）。 */
        final String boundAid;

        Entry(Object instance, Object template, String boundAid) {
            this.ref = new WeakReference<>(instance);
            this.template = new WeakReference<>(template);
            this.boundAid = boundAid;
        }
    }

    /** 已经 hook 过的方法：同一个方法重复 hook 会静默失效，必须记住。 */
    private static final Set<Method> HOOKED = new HashSet<>();
    /** 每个被宿主调用的方法只记一次，避免刷屏。 */
    private static final Set<String> LOGGED_METHODS = new HashSet<>();

    private ShareFunctionEntry() {
    }

    private static volatile String installFailure;

    static boolean isInstalled() { return installed; }
    static String installFailure() { return installFailure; }

    /** 装载：只 hook 一个 setData。任何失败都只记日志。 */
    static void install(DouyinModule mod, ClassLoader loader) {
        if (installed) {
            return;
        }
        installFailure = null;
        module = mod;
        hostLoader = loader;
        Class<?> adapter;
        try {
            adapter = Class.forName(ADAPTER_CLASS, false, loader);
            functionClass = Class.forName(FUNCTION_CLASS, false, loader);
        } catch (Throwable absent) {
            HostMenuInjector.log("分享面板数据注入不可用：宿主类不存在 ← " + absent);
            installFailure = "宿主分享面板类不存在（抖音改版？）";
            return;
        }

        Method setData = HostMenuInjector.methodInHierarchy(
                adapter, "setData", new Class<?>[]{List.class});
        if (setData == null) {
            HostMenuInjector.log("分享面板数据注入不可用：ShareFunctionAdapter 没有 setData(List)");
            installFailure = "分享面板 setData 方法不存在";
            return;
        }
        try {
            mod.hook(setData)
                    .setId("douyin-share-function-set-data")
                    .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            onSetData(chain.getThisObject(), chain.getArgs());
                        } catch (Throwable error) {
                            HostMenuInjector.log("分享面板数据注入回调异常：" + error);
                        }
                        return result;
                    });
            installed = true;
            HostMenuInjector.info("分享面板数据注入已挂钩：ShareFunctionAdapter#setData(List)"
                    + "（往 adapter 自己的 List 里加一项，不碰 View 树）");
        } catch (Throwable error) {
            HostMenuInjector.log("分享面板数据注入挂钩失败 ← " + error);
            installFailure = "分享面板挂钩失败: " + error;
            return;
        }
        hookClickGuard(adapter);
    }

    /**
     * 点击保护：宿主点击监听先调 {@code adapter.LJLJJLL(context, item, pos, Function0)}，
     * 它返回 true 就把点击**吞掉**（被禁用 / 被 IImShareCallback 拦截），根本走不到
     * {@code LJIILIIL()}。我们那一项必须永远放行，否则点了没反应。
     *
     * <p>只对**我们自己的项**改返回值，宿主其它项原样 {@code chain.proceed()}。
     * 41.6.0 起方法名为 LJLIL，旧版 LJLJJLL 仍按相同签名兼容。
     */
    private static void hookClickGuard(Class<?> adapter) {
        DouyinModule mod = module;
        if (mod == null) {
            return;
        }
        Method guard = null;
        for (Class<?> type = adapter; type != null && type != Object.class;
                type = type.getSuperclass()) {
            for (Method method : type.getDeclaredMethods()) {
                // 41.6.0 将点击保护改名为 LJLIL；两个名字都接受，参数与返回类型校验不变。
                if ((!"LJLIL".equals(method.getName())
                        && !"LJLJJLL".equals(method.getName()))
                        || method.getParameterCount() != 4
                        || method.getReturnType() != boolean.class) {
                    continue;
                }
                guard = method;
                break;
            }
            if (guard != null) {
                break;
            }
        }
        if (guard == null) {
            HostMenuInjector.log("分享面板点击保护放弃：adapter 上没有 LJLIL/LJLJJLL(4 参)boolean");
            return;
        }
        try {
            mod.hook(guard)
                    .setId("douyin-share-function-click-guard")
                    .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        try {
                            List<Object> args = chain.getArgs();
                            if (args != null && args.size() > 1
                                    && isOurs(itemFunction(args.get(1)))) {
                                return Boolean.FALSE;
                            }
                        } catch (Throwable error) {
                            HostMenuInjector.log("分享面板点击保护判断失败：" + error);
                        }
                        return chain.proceed();
                    });
            HostMenuInjector.info("分享面板点击保护已挂钩：" + guard.getName()
                    + "（我们那一项永不被宿主吞掉）");
        } catch (Throwable error) {
            HostMenuInjector.log("分享面板点击保护挂钩失败 ← " + error);
        }
    }

    // ---------------------------------------------------------------- setData 之后

    private static void onSetData(Object adapter, List<Object> args) {
        if (adapter == null || !ImmersiveUi.isModuleEnabled()) {
            return;
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            logOnce("setData：不在主线程，本次不注入（避免和 RecyclerView 并发）");
            return;
        }

        List<Object> list = adapterList(adapter);
        if (list == null) {
            logOnce("setData：拿不到 adapter 的 List 字段，放弃");
            return;
        }
        String listClass = list.getClass().getName();
        int before = list.size();
        HostMenuInjector.info("setData 命中：list=" + listClass + " size=" + before
                + " 参数=" + (args == null || args.isEmpty() ? "无"
                : args.get(0) == null ? "null" : args.get(0).getClass().getName()));

        if (before == 0) {
            logOnce("setData：列表是空的，没有模板可用，本次不注入");
            return;
        }
        /* 场景判断（审查条目 2）：这个 Adapter 被所有分享面板共用，旧实现无条件
         * 注入，点击按「当前占屏作品」下载 —— 个人页/搜索页/直播间打开分享面板
         * 也会出现入口，点下去下的是后台 Feed 的视频。现在注入前必须确认当前
         * 有占屏作品并绑定它的 aid，确认不了就不注入；点击时再比对一次 aid，
         * 面板过期/作品已切换就拒绝。 */
        String boundAid = SharePanelInjector.currentWorkAid();
        if (boundAid == null) {
            logOnce("setData：当前没有可确认的占屏作品（非 Feed/详情场景），本次不注入");
            return;
        }
        // 旧克隆清理：boundAid 过期的移除、多份只留一份；留有有效一份就跳过。
        if (pruneOurs(list, boundAid)) {
            logOnce("setData：列表里已经有我们的入口了，跳过");
            return;
        }
        // 跨 adapter 不再用时间窗记账（会误杀重开的面板）；
        // 同面板重复靠上面列表内已有入口的清理/跳过。

        Object templateItem = pickTemplate(list);
        if (templateItem == null) {
            logOnce("setData：列表里没有能当模板的项（拿不到 IShareFunction），本次不注入");
            return;
        }
        Object templateFunction = itemFunction(templateItem);
        if (templateFunction == null) {
            logOnce("setData：模板项里没有 IShareFunction，本次不注入");
            return;
        }

        Object ours = cloneFunction(templateFunction, boundAid);
        if (ours == null) {
            return;
        }

        Object wrapper = buildItem(templateItem, ours);
        if (wrapper == null) {
            return;
        }

        /* 插到第 0 位，让「下载」排在面板最前面。
         *
         * 用户反馈排在最后一项不好找（底部那排可能有 15 项，得往右滑）。
         * 宿主对这个 List 只做渲染，顺序由数据决定，所以插头部是安全的。
         */
        try {
            list.add(0, wrapper);
        } catch (Throwable unsupported) {
            // 少数 List 实现不支持按下标插入，退回追加
            try {
                list.add(wrapper);
                HostMenuInjector.log("setData：宿主 List 不支持按下标插入，已改为追加到末尾");
            } catch (Throwable error) {
                HostMenuInjector.log("setData：往宿主 List 里 add 失败（"
                        + listClass + "）← " + error);
                return;
            }
        }

        Integer viewType = viewTypeOf(adapter, list.size() - 1);
        HostMenuInjector.info("分享面板注入成功：模板=" + templateFunction.getClass().getName()
                + " list=" + listClass + " " + before + "→" + list.size()
                + " getItemViewType(" + (list.size() - 1) + ")=" + viewType
                + "（2=图标+文字的经典 ViewHolder，1=canvas）");

        lastInjectAid = boundAid;
        lastInjectAt = SystemClock.uptimeMillis();
        lastInjectAdapter = new WeakReference<>(adapter);
        notifyChanged(adapter);
    }

    /** adapter 自己那个 List 字段（优先按名字找，找不到就按类型找，混淆改名也不怕）。 */
    private static List<Object> adapterList(Object adapter) {
        Field byName = null;
        Field byType = null;
        for (Class<?> type = adapter.getClass(); type != null && type != Object.class;
                type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())
                        || !List.class.isAssignableFrom(field.getType())) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    if (!(field.get(adapter) instanceof List)) {
                        continue;
                    }
                } catch (Throwable ignored) {
                    continue;
                }
                if ("f".equals(field.getName())) {
                    byName = field;
                } else if (byType == null) {
                    byType = field;
                }
            }
        }
        Field chosen = byName != null ? byName : byType;
        if (chosen == null) {
            return null;
        }
        try {
            chosen.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<Object> list = (List<Object>) chosen.get(adapter);
            return list;
        } catch (Throwable error) {
            HostMenuInjector.log("读取 adapter 的 List 字段失败 ← " + error);
            return null;
        }
    }

    /** 列表元素（X.1SW4）里那个 IShareFunction 字段。 */
    private static Object itemFunction(Object item) {
        if (item == null) {
            return null;
        }
        for (Class<?> type = item.getClass(); type != null && type != Object.class;
                type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                boolean matches = functionClass != null
                        && functionClass.isAssignableFrom(field.getType());
                if (!matches) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    Object value = field.get(item);
                    if (value != null) {
                        return value;
                    }
                } catch (Throwable ignored) {
                    // 换下一个候选字段
                }
            }
        }
        return null;
    }

    /**
     * 清理列表里的旧克隆：boundAid 与当前作品不一致的移除（死入口），
     * 有效的多份只留第一份。返回是否留有有效一份。
     */
    private static boolean pruneOurs(List<Object> list, String boundAid) {
        boolean kept = false;
        for (int i = list.size() - 1; i >= 0; i--) {
            Entry entry = entryOf(itemFunction(list.get(i)));
            if (entry == null) {
                continue;
            }
            if (!boundAid.equals(entry.boundAid) || kept) {
                try {
                    list.remove(i);
                    HostMenuInjector.info("分享面板旧入口已清理：boundAid=" + entry.boundAid);
                } catch (Throwable ignored) {
                    // List 不可变就留着，点击侧 boundAid 校验兜底
                    kept = true;
                }
            } else {
                kept = true;
            }
        }
        return kept;
    }

    /**
     * 挑模板项。优先宿主自带的下载类入口（图标就是下载箭头，语义最贴），
     * 其次本地保存类，其余按顺序取第一个能用的。
     */
    private static Object pickTemplate(List<Object> list) {
        Object best = null;
        int bestScore = -1;
        for (Object item : list) {
            Object function = itemFunction(item);
            if (function == null) {
                continue;
            }
            String name = function.getClass().getName();
            int score;
            if (name.contains("Download")) {
                score = 100;
            } else if (name.contains("SaveLocal")) {
                score = 80;
            } else if (name.contains("Local")) {
                score = 60;
            } else {
                score = 10;
            }
            if (score > bestScore) {
                bestScore = score;
                best = item;
            }
        }
        return best;
    }

    // ---------------------------------------------------------------- 造我们自己的项

    /** 用模板的 Class 无参构造器造一个新实例，并把模板的字段全抄过来。 */
    private static Object cloneFunction(Object template, String boundAid) {
        Object ours;
        try {
            Constructor<?> constructor = template.getClass().getDeclaredConstructor();
            constructor.setAccessible(true);
            ours = constructor.newInstance();
        } catch (Throwable error) {
            HostMenuInjector.log("造自己的 IShareFunction 失败（模板="
                    + template.getClass().getName() + "，无参构造器不可用）← " + error);
            return null;
        }
        int copied = copyFields(template, ours);
        remember(ours, template, boundAid);
        installFunctionHooks(template);
        HostMenuInjector.info("已克隆宿主项：" + template.getClass().getName()
                + "，抄到字段 " + copied + " 个");
        return ours;
    }

    /** 抄实例字段：宿主在 bind 里是直接读字段的（a/b/d/e/g/h），不抄就对不上模板。 */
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
                    // 单个字段抄不到不影响其它字段
                }
            }
        }
        return copied;
    }

    /**
     * 用模板项的字段值 + 我们的 function 造一个新的列表元素（X.1SW4）。
     *
     * <p>构造器参数按**类型**去模板项里找同类型的字段取值，不写死字段名，
     * 也不写死混淆类名（元素类是从模板项的 getClass() 拿的）。
     */
    private static Object buildItem(Object templateItem, Object ourFunction) {
        Class<?> itemClass = templateItem.getClass();
        Constructor<?>[] constructors = itemClass.getDeclaredConstructors();
        // 参数多的优先：X.1SW4 的 3 参构造器 (IShareFunction, 1SW1, 1TC9) 是完整版
        java.util.Arrays.sort(constructors,
                (a, b) -> Integer.compare(b.getParameterCount(), a.getParameterCount()));
        for (Constructor<?> constructor : constructors) {
            Class<?>[] types = constructor.getParameterTypes();
            if (types.length == 0 || types.length > 3) {
                continue;
            }
            Object[] arguments = new Object[types.length];
            boolean ok = true;
            for (int i = 0; i < types.length; i++) {
                if (types[i].isAssignableFrom(ourFunction.getClass())) {
                    arguments[i] = ourFunction;
                    continue;
                }
                Object value = fieldValueOfType(templateItem, types[i]);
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
                return constructor.newInstance(arguments);
            } catch (Throwable error) {
                HostMenuInjector.log("造列表元素失败（" + types.length + " 参构造器）← " + error);
            }
        }
        HostMenuInjector.log("造列表元素失败：模板项 " + itemClass.getName()
                + " 没有能用的构造器");
        return null;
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
     * 拦截器按 this 的**身份**判断：不是我们的实例就原样放行，宿主自己的项不受任何影响。
     */
    private static void installFunctionHooks(Object template) {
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
                    // hashCode/equals/toString 不 hook（审查条目 46）：转发给模板会让
                    // 克隆项与模板同 hash/相等，污染宿主的集合与去重逻辑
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
                    .setId("douyin-share-function-" + method.getDeclaringClass().getName()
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
                            Object value = ourValue(method, chain.getArgs(), entry);
                            if (value != NOT_HANDLED) {
                                return value;
                            }
                            /* delegate 按实例取模板（审查条目 46）：这个方法只会被
                             * hook 一次，闭包捕获的模板是第一次注入时的、早就过期，
                             * 后续面板未覆写方法会转发给旧模板。模板已被回收时
                             * 在克隆体自己身上跑原实现（字段已从模板抄齐）。 */
                            Object template = entry.template.get();
                            if (template == null) {
                                return chain.proceed();
                            }
                            return delegate(method, template, chain.getArgs());
                        } catch (Throwable error) {
                            HostMenuInjector.log("分享面板入口代理异常 " + method.getName()
                                    + " ← " + error);
                            // 点击方法异常时吃掉，绝不 proceed 走宿主模板的下载动作
                            if (HostVersionProfile.active().shareClick
                                            .equals(method.getName())
                                    && method.getParameterCount() == 0
                                    && booleanOrBoolean(method.getReturnType())) {
                                return Boolean.TRUE;
                            }
                            try {
                                return chain.proceed();
                            } catch (Throwable ignored) {
                                return safeDefault(method.getReturnType());
                            }
                        }
                    });
        } catch (Throwable error) {
            HostMenuInjector.log("hook IShareFunction 方法失败 " + method.getName()
                    + " ← " + error);
        }
    }

    /** 我们自己定的返回值；不归我们管的方法返回 {@link #NOT_HANDLED}。 */
    private static Object ourValue(Method method, List<Object> args, Entry entry) {
        Class<?> returnType = method.getReturnType();
        boolean noArg = method.getParameterCount() == 0;
        // 档案名 → 规范名；未命中档案的方法名原样进 switch
        HostVersionProfile profile = HostVersionProfile.active();
        String name = method.getName();
        String canonical = name;
        if (profile.shareTitle.equals(name) || profile.shareTitleAlt.equals(name)) {
            canonical = "LJIIJ";
        } else if (profile.shareKey.equals(name) || profile.shareKeyAlt.equals(name)) {
            canonical = "LJIIIIZZ";
        } else if (profile.shareClick.equals(name)) {
            canonical = "LJIILIIL";
        } else if (profile.shareClickLegacy.equals(name)) {
            canonical = "LJIILJJIL";
        } else if (profile.shareGreyed.equals(name)) {
            canonical = "LIZJ";
        } else if (profile.shareDismiss.equals(name)) {
            canonical = "LIZIZ";
        } else if (profile.shareClassicRender.equals(name)) {
            canonical = "LJIJ";
        } else if (profile.sharePanelCallback.equals(name)
                || profile.sharePanelCallbackAlt.equals(name)) {
            canonical = "LJIIZILJ";
        }
        switch (canonical) {
            case "LJIIJ":
            case "LJII":
                // 标题：bind 里 name.setText(LJIIJ())
                return noArg && String.class.isAssignableFrom(returnType)
                        ? TITLE : NOT_HANDLED;
            case "LJIIIIZZ":
            case "LJIIIZ":
                // key：点击保护用它查「这一项被禁用了吗」，用自己的保证查不到
                return noArg && String.class.isAssignableFrom(returnType)
                        ? ENTRY_KEY : NOT_HANDLED;
            case "LJIILIIL":
                // 点击动作（41.6.0 实测）：名字+无参+boolean 返回三重校验。
                // 旧代码认的 LJIILJJIL()Z 不存在，点下去走的是模板的宿主动作。
                if (noArg && booleanOrBoolean(returnType)) {
                    // 只下注入时绑定的作品，aid 对不上拒绝（审查条目 2）
                    SharePanelInjector.startDownloadBound(entry.boundAid);
                    return Boolean.TRUE;
                }
                return NOT_HANDLED;
            case "LJIILJJIL":
                // 实际是 LJIILJJIL(单参)V（基类空实现），不是点击。
                // 空实现放行，绝不转发模板、更不能当点击触发下载。
                return returnType == void.class ? null : NOT_HANDLED;
            case "LIZJ":
                // false = 可用（true 会 setAlpha(0.34f) 置灰）
                return noArg && booleanOrBoolean(returnType)
                        ? Boolean.FALSE : NOT_HANDLED;
            case "LIZIZ":
                // true = 点完让宿主 dismiss 面板
                return noArg && booleanOrBoolean(returnType)
                        ? Boolean.TRUE : NOT_HANDLED;
            case "LJIJ":
                // true ⇒ getItemViewType 恒 2（经典 ViewHolder）+ 徽标走「不 inflate」分支
                return noArg && booleanOrBoolean(returnType)
                        ? Boolean.TRUE : NOT_HANDLED;
            case "LJIIZILJ":
            case "LJIILL":
                // 面板侧回调，模板的行为不该替我们跑：直接空实现
                return returnType == void.class ? null : NOT_HANDLED;
            default:
                return NOT_HANDLED;
        }
    }

    private static boolean booleanOrBoolean(Class<?> type) {
        return type == boolean.class || type == Boolean.class;
    }

    /** 没被我们覆写的方法：转发给模板实例，拿到宿主真实值。 */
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

    // ---------------------------------------------------------------- 身份登记

    private static void remember(Object ours, Object template, String boundAid) {
        synchronized (OURS) {
            pruneTracked();
            // 活条目不淘汰（审查条目 16）：上限淘汰会让还活着的注入项点击走模板动作
            OURS.add(new Entry(ours, template, boundAid));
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

    // ---------------------------------------------------------------- 诊断小工具

    /** 拿 adapter 自己的 getItemViewType 算一下我们那一项的类型，只用于记日志。 */
    private static Integer viewTypeOf(Object adapter, int position) {
        try {
            Method method = HostMenuInjector.methodInHierarchy(
                    adapter.getClass(), "getItemViewType", new Class<?>[]{int.class});
            if (method == null) {
                return null;
            }
            method.setAccessible(true);
            Object value = method.invoke(adapter, position);
            return value instanceof Integer ? (Integer) value : null;
        } catch (Throwable error) {
            HostMenuInjector.log("读 getItemViewType 失败 ← " + error);
            return null;
        }
    }

    private static void notifyChanged(Object adapter) {
        try {
            Method method = HostMenuInjector.methodInHierarchy(
                    adapter.getClass(), "notifyDataSetChanged", new Class<?>[0]);
            if (method == null) {
                HostMenuInjector.log("adapter 没有 notifyDataSetChanged，列表可能不刷新");
                return;
            }
            method.setAccessible(true);
            method.invoke(adapter);
        } catch (Throwable error) {
            HostMenuInjector.log("notifyDataSetChanged 失败 ← " + error);
        }
    }

    private static void logMethodOnce(Method method) {
        String key = method.getDeclaringClass().getName() + "#" + method.getName();
        synchronized (LOGGED_METHODS) {
            if (!LOGGED_METHODS.add(key)) {
                return;
            }
        }
        HostMenuInjector.info("分享面板入口：宿主调了 " + key);
    }

    private static void logOnce(String message) {
        synchronized (LOGGED_METHODS) {
            if (!LOGGED_METHODS.add("once:" + message)) {
                return;
            }
        }
        HostMenuInjector.log(message);
    }
}
