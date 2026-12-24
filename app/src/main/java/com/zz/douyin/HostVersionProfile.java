package com.zz.douyin;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;

/**
 * 抖音版本档案表：注入用到的关键混淆方法名按抖音 versionCode 分版存放。
 *
 * <p>抖音混淆名大版本之间会变（41.6.0 点击 LJJI→LJJ 就是一例），散写死在
 * 注入代码里时，一改名就得全仓搜替换。集中到这里后，新版抖音只需：
 * 拿到安装包静态核对方法名 → 往 {@link #PROFILES} 加一份档案 → 发小版本。
 *
 * <p>匹配键是 versionCode 不是 versionName：41.7.0 灰度包出现过
 * versionName 不变、versionCode 变（410601→410701）的情况。
 *
 * <p>未命中的版本：{@link #active()} 返回 {@link #FALLBACK}（名字取最近
 * 一版的核对结果，注入代码另有签名兜底），并由调用方记日志带上
 * versionCode，方便下次补档案。
 *
 * <p>App 进程与 hook 进程共用本类：设置页/主页显示「当前版本是否受支持」
 * 读的也是这张表，保证 UI 说的支持范围和注入实际用的档案永远一致。
 */
public final class HostVersionProfile {

    public static final String HOST_PACKAGE = "com.ss.android.ugc.aweme";

    // ── 评论长按面板（CommentItemEntry）──
    /** PanelModel 加项方法（首选）。 */
    public final String commentPanelAdd;
    /** PanelModel 加项方法（备选）。 */
    public final String commentPanelAddAlt;
    /** 评论项点击 void(int)。 */
    public final String commentClick;
    /** 评论项点击旧名 void(int)，兼容更早版本。 */
    public final String commentClickLegacy;
    /** 评论项标题。 */
    public final String commentTitle;
    /** 评论项 tag。 */
    public final String commentTag;
    /** 评论项可见性 boolean()。 */
    public final String commentVisibility;
    /** 评论项自定义视图开关 boolean(FrameLayout)。 */
    public final String commentCustomView;
    /** 评论项布局样式 boolean()。 */
    public final String commentLayoutStyle;

    // ── 分享面板（ShareFunctionEntry / IShareFunction）──
    /** 分享项标题（两个名字都认）。 */
    public final String shareTitle;
    public final String shareTitleAlt;
    /** 分享项 key（两个名字都认）。 */
    public final String shareKey;
    public final String shareKeyAlt;
    /** 分享项点击 boolean()。 */
    public final String shareClick;
    /** 分享项点击旧名 boolean()。 */
    public final String shareClickLegacy;
    /** 分享项置灰 boolean()（true=置灰）。 */
    public final String shareGreyed;
    /** 分享项点完关面板 boolean()。 */
    public final String shareDismiss;
    /** 分享项经典渲染 boolean()。 */
    public final String shareClassicRender;
    /** 分享项面板侧回调（空实现，两个名字）。 */
    public final String sharePanelCallback;
    public final String sharePanelCallbackAlt;

    /** 档案对应的抖音 versionCode；FALLBACK 为 -1。 */
    public final long versionCode;
    /** 档案对应的抖音 versionName，仅供展示。 */
    public final String versionName;

    private HostVersionProfile(long versionCode, String versionName, String[] names) {
        this.versionCode = versionCode;
        this.versionName = versionName;
        int i = 0;
        commentPanelAdd = names[i++];
        commentPanelAddAlt = names[i++];
        commentClick = names[i++];
        commentClickLegacy = names[i++];
        commentTitle = names[i++];
        commentTag = names[i++];
        commentVisibility = names[i++];
        commentCustomView = names[i++];
        commentLayoutStyle = names[i++];
        shareTitle = names[i++];
        shareTitleAlt = names[i++];
        shareKey = names[i++];
        shareKeyAlt = names[i++];
        shareClick = names[i++];
        shareClickLegacy = names[i++];
        shareGreyed = names[i++];
        shareDismiss = names[i++];
        shareClassicRender = names[i++];
        sharePanelCallback = names[i++];
        sharePanelCallbackAlt = names[i];
    }

    /**
     * 41.6.0 / 410601 静态核对结果（2026-12-22，REA + dexdump 实读）。
     * 顺序与构造器字段一一对应，改名时只改对应位置。
     */
    private static final String[] NAMES_41_6_0 = {
            "LIZIZ", "LIZ",           // commentPanelAdd / Alt
            "LJJ", "LJJI",            // commentClick / Legacy
            "getTitle", "getTag",     // commentTitle / Tag
            "LJJI", "LJJII", "LJIJJ", // commentVisibility / CustomView / LayoutStyle
            "LJIIJ", "LJII",          // shareTitle / Alt
            "LJIIIIZZ", "LJIIIZ",     // shareKey / Alt
            "LJIILIIL", "LJIILJJIL",  // shareClick / Legacy
            "LIZJ", "LIZIZ", "LJIJ",  // shareGreyed / Dismiss / ClassicRender
            "LJIIZILJ", "LJIILL",     // sharePanelCallback / Alt
    };

    /**
     * 41.7.0 / 410701 静态核对结果（2026-12-24，dexdump 实读）：
     * 与 41.6.0 关键方法名一致。分开存一份，以后哪版变了只改那份。
     */
    private static final String[] NAMES_41_7_0 = {
            "LIZIZ", "LIZ",
            "LJJ", "LJJI",
            "getTitle", "getTag",
            "LJJI", "LJJII", "LJIJJ",
            "LJIIJ", "LJII",
            "LJIIIIZZ", "LJIIIZ",
            "LJIILIIL", "LJIILJJIL",
            "LIZJ", "LIZIZ", "LJIJ",
            "LJIIZILJ", "LJIILL",
    };

    /** 已核对支持的版本档案，新的往后加。 */
    public static final HostVersionProfile[] PROFILES = {
            new HostVersionProfile(410601L, "41.6.0", NAMES_41_6_0),
            new HostVersionProfile(410701L, "41.7.0", NAMES_41_7_0),
    };

    /** 未命中版本时用的兜底档案：取最近一版的名字，靠签名兜底纠错。 */
    public static final HostVersionProfile FALLBACK =
            new HostVersionProfile(-1L, "未知", NAMES_41_7_0);

    private static volatile HostVersionProfile active;
    private static volatile long activeHostCode = -1L;
    private static volatile String activeHostName;

    /** 按 versionCode 查档案；未命中返回 null。 */
    public static HostVersionProfile forVersionCode(long code) {
        for (HostVersionProfile profile : PROFILES) {
            if (profile.versionCode == code) {
                return profile;
            }
        }
        return null;
    }

    public static boolean isSupported(long code) {
        return forVersionCode(code) != null;
    }

    /** 当前支持的版本展示串，如「41.6.0、41.7.0」。 */
    public static String supportedVersionNames() {
        StringBuilder sb = new StringBuilder();
        for (HostVersionProfile profile : PROFILES) {
            if (sb.length() > 0) {
                sb.append("、");
            }
            sb.append(profile.versionName);
        }
        return sb.toString();
    }

    /**
     * hook 进程启动时调用一次：读宿主 versionCode 选档案并缓存。
     *
     * @return 命中的档案；未命中返回 {@link #FALLBACK}，
     *         调用方应记日志（带 {@link #activeHostCode()}）提示补档案
     */
    public static HostVersionProfile init(Context context) {
        HostVersionInfo info = readHostVersion(context);
        activeHostCode = info.versionCode;
        activeHostName = info.versionName;
        HostVersionProfile matched = forVersionCode(info.versionCode);
        active = matched != null ? matched : FALLBACK;
        return active;
    }

    /** 当前生效档案；init 前返回 FALLBACK，注入代码可安全直接读。 */
    public static HostVersionProfile active() {
        HostVersionProfile current = active;
        return current != null ? current : FALLBACK;
    }

    /** init 时读到的宿主 versionCode；读不到为 -1。 */
    public static long activeHostCode() {
        return activeHostCode;
    }

    public static String activeHostName() {
        return activeHostName;
    }

    public static boolean activeSupported() {
        return isSupported(activeHostCode);
    }

    /** 读抖音版本（App 与 hook 进程通用）；读不到 versionCode=-1、versionName=null，不抛。 */
    private static volatile String lastReadError = "";

    /** 上次读版本失败原因（日志用）；成功为空串。 */
    public static String lastReadError() {
        return lastReadError;
    }

    public static HostVersionInfo readHostVersion(Context context) {
        Context ctx = context;
        if (ctx == null) {
            // hook 进程 onPackageReady 早于 Application 创建，调用方传的
            // Context 常为 null；自己再从 ActivityThread 捞一次。
            try {
                Object app = Class.forName("android.app.ActivityThread")
                        .getMethod("currentApplication").invoke(null);
                if (app instanceof Context) {
                    ctx = (Context) app;
                }
            } catch (Throwable ignored) {
                // 下面统一报原因
            }
        }
        if (ctx == null) {
            lastReadError = "Context 为 null（Application 尚未创建）";
            return new HostVersionInfo(null, -1L);
        }
        try {
            PackageInfo info = ctx.getPackageManager()
                    .getPackageInfo(HOST_PACKAGE, 0);
            long code = Build.VERSION.SDK_INT >= 28
                    ? info.getLongVersionCode() : info.versionCode;
            lastReadError = "";
            return new HostVersionInfo(info.versionName, code);
        } catch (Throwable error) {
            lastReadError = error.getClass().getSimpleName() + ": " + error.getMessage();
            return new HostVersionInfo(null, -1L);
        }
    }

    /** 抖音版本读数。 */
    public static final class HostVersionInfo {
        public final String versionName;
        public final long versionCode;

        HostVersionInfo(String versionName, long versionCode) {
            this.versionName = versionName;
            this.versionCode = versionCode;
        }

        public boolean known() {
            return versionCode > 0;
        }

        public boolean supported() {
            return isSupported(versionCode);
        }

        /** 如「抖音 41.7.0 · 受支持」/「抖音 41.8.0 · 不支持」/「抖音版本未知」。 */
        public String displayLine() {
            if (!known()) {
                return "抖音版本未知";
            }
            String name = versionName != null ? versionName : String.valueOf(versionCode);
            return "抖音 " + name + " · " + (supported() ? "受支持" : "不支持");
        }
    }
}
