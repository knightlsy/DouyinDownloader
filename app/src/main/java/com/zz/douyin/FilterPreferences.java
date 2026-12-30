package com.zz.douyin;

import android.content.SharedPreferences;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class FilterPreferences {
    public static final String NAME = "content_filter";
    public static final String KEY_MODULE_ENABLED = "module_enabled";

    /**
     * 日志开关（App 与 hook 共用）。
     *
     * App 自己的日志开关存在私有 prefs 里，hook 跑在抖音进程读不到 ——
     * 所以关掉日志后 hook 还在往外发广播，白耗电、白唤醒。这个键放在
     * content_filter 组（hook 唯一能读的那组），App 改开关时同步写一份。
     *
     * 默认 false：普通用户不需要日志，开着只会持续产生无用数据。
     */
    public static final String KEY_LOG_ENABLED = "log_enabled";

    public static final String KEY_BLOCK_DOUBLE_TAP = "block_double_tap";
    public static final String KEY_IMMERSIVE_ENABLED = "immersive_enabled";
    public static final String KEY_SKIP_ADS = "skip_ads";
    public static final String KEY_SKIP_IMAGES = "skip_images";
    public static final String KEY_SKIP_LIVES = "skip_lives";
    public static final String KEY_VIDEO_KEYWORDS = "video_keywords";
    /*
     * 以下三个**都有完整 hook 链路，但此前一直没有 UI 入口**（现已补上）：
     *
     *   show_danmaku        → ImmersiveUi:290 → :729 沉浸式下保留并铺开弹幕层
     *   double_tap_comments → ImmersiveUi:292 → :147-173 + DoubleTapGuard 双击进评论
     *   video_quality       → QualityHooks:472 钉死档位；FeedContentTracker:601
     *                          按档位把目标码率的 play_addr 排到最前（直接影响下载画质）
     *
     * 教训：查「配置项有没有被读」要 grep `readXxxKey(prefs)` 这个方法调用，
     * 而不是 Values 里的字段名（`.showDanmaku`）—— 方法名和字段名不同，
     * 只搜字段会得出「没人读」的错误结论。
     */
    public static final String KEY_SHOW_DANMAKU = "show_danmaku";
    /** 播完自动下一条。默认开 = 保持既有行为，用户可在设置里关。 */
    public static final String KEY_AUTO_NEXT_ON_COMPLETE = "auto_next_on_complete";
    /** 播放出错自动跳下一条。默认开 = 保持既有行为，与播完翻页分开可关。 */
    public static final String KEY_AUTO_SKIP_ON_ERROR = "auto_skip_on_error";
    public static final String KEY_DOUBLE_TAP_COMMENTS = "double_tap_comments";
    public static final String KEY_VIDEO_QUALITY = "video_quality";

    /*
     * 播放页组件移除（数据源层）。
     *
     * 和 immersive_enabled 是两套东西，别混：
     *   immersive_enabled 是白名单 —— 只留视频层，其余 View 全部 alpha=0
     *                      （ImmersiveUi.hideOutsidePreservedPaths），
     *                      还要靠 OnPreDraw 每帧重新断言防刷新复活。
     *   这一组是黑名单 —— 只摘掉点名的几个组件，让宿主根本不创建它们，
     *                      其余 UI 保持原样。省布局、省绘制、不用每帧重断言。
     *
     * 默认关：摘错组件可能导致宿主空指针，而用户很难联想到是「隐藏点赞」引起的。
     */
    public static final String KEY_HIDE_FLUX_COMPONENTS = "hide_flux_components";
    public static final String KEY_FLUX_BLOCKED_COMPONENTS = "flux_blocked_components";

    /*
     * 评论区媒体下载（图片 + 语音）。
     * 打开后长按带图/带语音的评论，会出现模块自己的保存入口：
     * 图片进相册 Pictures、语音转 MP3 进音乐目录 Music。
     */
    public static final String KEY_COMMENT_DOWNLOAD = "comment_download";

    /** 短剧插播广告跳过。默认关，改开关要重启抖音。 */
    public static final String KEY_AD_SKIP_PLAYLET = "ad_skip_playlet";
    /** 小游戏激励广告跳过。默认关，改开关要重启抖音。 */
    public static final String KEY_AD_SKIP_MINIGAME = "ad_skip_minigame";

    /** 清晰度选项：跟随抖音自动调整。 */
    public static final String QUALITY_AUTO = "auto";
    /** 清晰度选项：始终选择可用档位中最高的。 */
    public static final String QUALITY_MAX = "max";
    public static final String DEFAULT_VIDEO_QUALITY = QUALITY_AUTO;

    public static final boolean DEFAULT_SKIP_ADS = true;
    public static final boolean DEFAULT_SKIP_IMAGES = true;
    public static final boolean DEFAULT_SKIP_LIVES = true;
    public static final boolean DEFAULT_SHOW_DANMAKU = false;
    public static final boolean DEFAULT_AUTO_NEXT_ON_COMPLETE = true;
    public static final boolean DEFAULT_AUTO_SKIP_ON_ERROR = true;
    public static final boolean DEFAULT_DOUBLE_TAP_COMMENTS = false;
    public static final boolean DEFAULT_HIDE_FLUX_COMPONENTS = false;
    /**
     * 默认只摘这三个。
     *
     * 挑的都是「不参与布局计算、不被其他组件按下标引用」的：
     * DIGG 点赞按钮、TITLE 视频标题、MUSIC_COVER 音乐封面。
     * COMMENT/SHARE/AVATAR 之类彼此有联动，没放进默认值。
     */
    public static final String DEFAULT_FLUX_BLOCKED_COMPONENTS = "DIGG,TITLE,MUSIC_COVER";

    /** 评论区媒体下载：新功能默认关，愿意用的人自己开。 */
    public static final boolean DEFAULT_COMMENT_DOWNLOAD = false;
    public static final boolean DEFAULT_AD_SKIP_PLAYLET = false;
    public static final boolean DEFAULT_AD_SKIP_MINIGAME = false;

    /*
     * 「从未设置」与「读不到」必须分开（审查条目 10）：
     * prefs 非空但键不存在 = 从未设置，按默认值（沉浸/过滤默认开）；
     * prefs 为 null 或读取抛异常 = 配置通道失效，此时绝不能 fail-open
     * 把用户关掉的沉浸/过滤/自动翻页重新打开 —— 保持上次成功读到的值，
     * 从未成功读到过则 fail-closed（沉浸关、过滤全关、自动翻页关）。
     * 缓存是进程内的：hook 进程与 App 进程各一份，互不影响。
     */
    private static Boolean lastImmersiveEnabled;
    private static Boolean lastAutoNextOnComplete;
    private static Boolean lastAutoSkipOnError;
    private static Values lastValues;
    private static boolean prefsUnavailableLogged;

    /*
     * 下载命名模板 / 保存相册名（审查条目 24）。
     *
     * App 设置页写本应用私有 prefs 的同时同步一份到这里（content_filter 组），
     * hook 在抖音进程里只能读这一组。值与 App 侧 DownloadSettings 的枚举名一致：
     * naming ∈ {CLASSIC, AUTHOR_TITLE, TITLE, AUTHOR_ID}，默认 CLASSIC
     * （= 改动前的 douyin_<aid>_<时间戳>）；album 是单段目录名，默认 Douyin，
     * 视频进 Movies/<album>、图片进 Pictures/<album>、音频进 Music/<album>。
     */
    public static final String KEY_DOWNLOAD_NAMING = "download_naming";
    public static final String KEY_ALBUM_NAME = "album_name";
    /**
     * 自定义下载目录的相对路径（如 Movies/MyDir）。SAF 授权属于 App，
     * 抖音进程用不了 tree Uri；App 选目录后把可推导的标准媒体相对路径
     * 同步到这里，hook 用 MediaStore RELATIVE_PATH 落盘。空 = 默认相册。
     * 非标准目录（SD 卡、Documents 等）推导不出相对路径，此键为空，
     * 模块下载回退默认相册，App 内下载仍走 SAF。
     */
    public static final String KEY_SAVE_DIR_RELATIVE = "save_dir_relative";
    public static final String DEFAULT_DOWNLOAD_NAMING = "CLASSIC";
    public static final String DEFAULT_ALBUM_NAME = "Douyin";

    public static String readDownloadNaming(SharedPreferences preferences) {
        if (preferences == null) {
            return DEFAULT_DOWNLOAD_NAMING;
        }
        String value = preferences.getString(KEY_DOWNLOAD_NAMING, DEFAULT_DOWNLOAD_NAMING);
        if ("AUTHOR_TITLE".equals(value) || "TITLE".equals(value)
                || "AUTHOR_ID".equals(value) || "CLASSIC".equals(value)) {
            return value;
        }
        return DEFAULT_DOWNLOAD_NAMING;
    }

    public static String readAlbumName(SharedPreferences preferences) {
        if (preferences == null) {
            return DEFAULT_ALBUM_NAME;
        }
        String value = preferences.getString(KEY_ALBUM_NAME, DEFAULT_ALBUM_NAME);
        return sanitizeAlbumName(value);
    }

    /** 读自定义下载目录相对路径；非法/非标准顶层一律返回空（回退默认相册）。 */
    public static String readSaveDirRelative(SharedPreferences preferences) {
        if (preferences == null) {
            return "";
        }
        String value = preferences.getString(KEY_SAVE_DIR_RELATIVE, "");
        if (value == null) {
            return "";
        }
        value = value.trim().replace('\\', '/');
        while (value.startsWith("/")) value = value.substring(1);
        while (value.endsWith("/")) value = value.substring(0, value.length() - 1);
        if (value.isEmpty() || value.contains("..")) {
            return "";
        }
        String top = value.split("/")[0];
        if (!top.equals("Movies") && !top.equals("Pictures") && !top.equals("Music")
                && !top.equals("DCIM") && !top.equals("Download")) {
            return "";
        }
        return value;
    }

    /** 相册名只允许单段目录名，与 App 侧 DownloadSettings.sanitizeAlbum 同口径。 */
    public static String sanitizeAlbumName(String raw) {
        if (raw == null) {
            return DEFAULT_ALBUM_NAME;
        }
        String cleaned = raw.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_")
                .replaceAll("\\s+", " ")
                .trim();
        while (cleaned.startsWith(".")) {
            cleaned = cleaned.substring(1).trim();
        }
        while (cleaned.endsWith(".")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1).trim();
        }
        if (cleaned.length() > 40) {
            cleaned = cleaned.substring(0, 40).trim();
        }
        return cleaned.isEmpty() ? DEFAULT_ALBUM_NAME : cleaned;
    }

    private FilterPreferences() {
    }

    private static synchronized void notePrefsUnavailable(String what) {
        if (!prefsUnavailableLogged) {
            prefsUnavailableLogged = true;
            Log.w("DouyinImmersive",
                    "远程偏好读不到（" + what + "）：沉浸/过滤/自动翻页保持上次已知值，"
                            + "无已知值时按关闭处理，不再 fail-open");
        }
    }

    private static synchronized void notePrefsAvailable() {
        prefsUnavailableLogged = false;
    }

    public static boolean readModuleEnabled(SharedPreferences preferences) {
        return preferences == null || preferences.getBoolean(KEY_MODULE_ENABLED, true);
    }

    public static boolean readBlockDoubleTap(SharedPreferences preferences) {
        return preferences != null && preferences.getBoolean(KEY_BLOCK_DOUBLE_TAP, false);
    }

    public static boolean readImmersiveEnabled(SharedPreferences preferences) {
        if (preferences == null) {
            notePrefsUnavailable("immersive_enabled");
            synchronized (FilterPreferences.class) {
                return lastImmersiveEnabled != null && lastImmersiveEnabled;
            }
        }
        try {
            boolean value = preferences.getBoolean(KEY_IMMERSIVE_ENABLED, true);
            synchronized (FilterPreferences.class) {
                lastImmersiveEnabled = value;
            }
            notePrefsAvailable();
            return value;
        } catch (RuntimeException error) {
            notePrefsUnavailable("immersive_enabled: " + error);
            synchronized (FilterPreferences.class) {
                return lastImmersiveEnabled != null && lastImmersiveEnabled;
            }
        }
    }

    public static boolean readAutoNextOnComplete(SharedPreferences preferences) {
        return readAutoAdvance(
                preferences,
                KEY_AUTO_NEXT_ON_COMPLETE,
                DEFAULT_AUTO_NEXT_ON_COMPLETE,
                true
        );
    }

    public static boolean readAutoSkipOnError(SharedPreferences preferences) {
        return readAutoAdvance(
                preferences,
                KEY_AUTO_SKIP_ON_ERROR,
                DEFAULT_AUTO_SKIP_ON_ERROR,
                false
        );
    }

    private static boolean readAutoAdvance(
            SharedPreferences preferences,
            String key,
            boolean defaultValue,
            boolean isComplete
    ) {
        if (preferences == null) {
            notePrefsUnavailable(key);
            synchronized (FilterPreferences.class) {
                Boolean last = isComplete ? lastAutoNextOnComplete : lastAutoSkipOnError;
                return last != null && last;
            }
        }
        try {
            boolean value = preferences.getBoolean(key, defaultValue);
            synchronized (FilterPreferences.class) {
                if (isComplete) {
                    lastAutoNextOnComplete = value;
                } else {
                    lastAutoSkipOnError = value;
                }
            }
            notePrefsAvailable();
            return value;
        } catch (RuntimeException error) {
            notePrefsUnavailable(key + ": " + error);
            synchronized (FilterPreferences.class) {
                Boolean last = isComplete ? lastAutoNextOnComplete : lastAutoSkipOnError;
                return last != null && last;
            }
        }
    }

    public static Values defaults() {
        return new Values(
                DEFAULT_SKIP_ADS,
                DEFAULT_SKIP_IMAGES,
                DEFAULT_SKIP_LIVES,
                ""
        );
    }

    /** 配置读不到且无上次已知值时的过滤值：全关，绝不替用户划走内容。 */
    public static Values failClosed() {
        return new Values(false, false, false, "");
    }

    public static Values read(SharedPreferences preferences) {
        if (preferences == null) {
            notePrefsUnavailable("content_filter");
            synchronized (FilterPreferences.class) {
                return lastValues != null ? lastValues : failClosed();
            }
        }
        try {
            Values values = new Values(
                    preferences.getBoolean(KEY_SKIP_ADS, DEFAULT_SKIP_ADS),
                    preferences.getBoolean(KEY_SKIP_IMAGES, DEFAULT_SKIP_IMAGES),
                    preferences.getBoolean(KEY_SKIP_LIVES, DEFAULT_SKIP_LIVES),
                    preferences.getString(KEY_VIDEO_KEYWORDS, "")
            );
            synchronized (FilterPreferences.class) {
                lastValues = values;
            }
            notePrefsAvailable();
            return values;
        } catch (RuntimeException error) {
            notePrefsUnavailable("content_filter: " + error);
            synchronized (FilterPreferences.class) {
                return lastValues != null ? lastValues : failClosed();
            }
        }
    }

    public static boolean readShowDanmaku(SharedPreferences preferences) {
        return preferences == null
                ? DEFAULT_SHOW_DANMAKU
                : preferences.getBoolean(KEY_SHOW_DANMAKU, DEFAULT_SHOW_DANMAKU);
    }

    public static boolean readDoubleTapComments(SharedPreferences preferences) {
        return preferences != null
                && preferences.getBoolean(
                KEY_DOUBLE_TAP_COMMENTS,
                DEFAULT_DOUBLE_TAP_COMMENTS
        );
    }

    public static boolean readHideFluxComponents(SharedPreferences preferences) {
        return preferences != null
                && preferences.getBoolean(
                KEY_HIDE_FLUX_COMPONENTS,
                DEFAULT_HIDE_FLUX_COMPONENTS
        );
    }

    /**
     * 读取要移除的组件 id 常量名（DIGG / TITLE / MUSIC_COVER ...）。
     *
     * 用<b>常量名</b>而不是序号：枚举顺序会随版本调整，按序号定位等于埋雷。
     * 这些名字在宿主里是明文（FluxComponentId 枚举没混淆），
     * 只有枚举的<b>值</b>是混淆的，所以按名反射是安全的。
     */
    public static List<String> readBlockedComponents(SharedPreferences preferences) {
        String raw = preferences == null
                ? DEFAULT_FLUX_BLOCKED_COMPONENTS
                : preferences.getString(
                KEY_FLUX_BLOCKED_COMPONENTS,
                DEFAULT_FLUX_BLOCKED_COMPONENTS
        );
        if (raw == null || raw.trim().isEmpty()) {
            return Collections.emptyList();
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String part : raw.split("[\\r\\n,，;；\\s]+")) {
            String name = part.trim();
            if (!name.isEmpty()) {
                unique.add(name);
            }
        }
        return unique.isEmpty()
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(unique));
    }

    public static boolean readCommentDownload(SharedPreferences preferences) {
        return preferences != null
                && preferences.getBoolean(
                KEY_COMMENT_DOWNLOAD,
                DEFAULT_COMMENT_DOWNLOAD
        );
    }

    public static boolean readAdSkipPlaylet(SharedPreferences preferences) {
        return preferences != null
                && preferences.getBoolean(KEY_AD_SKIP_PLAYLET, DEFAULT_AD_SKIP_PLAYLET);
    }

    public static boolean readAdSkipMinigame(SharedPreferences preferences) {
        return preferences != null
                && preferences.getBoolean(KEY_AD_SKIP_MINIGAME, DEFAULT_AD_SKIP_MINIGAME);
    }

    public static String readVideoQuality(SharedPreferences preferences) {
        if (preferences == null) {
            return DEFAULT_VIDEO_QUALITY;
        }
        String value = preferences.getString(KEY_VIDEO_QUALITY, DEFAULT_VIDEO_QUALITY);
        return isKnownQuality(value) ? value : DEFAULT_VIDEO_QUALITY;
    }

    private static boolean isKnownQuality(String value) {
        if (value == null) {
            return false;
        }
        if (QUALITY_AUTO.equals(value) || QUALITY_MAX.equals(value)) {
            return true;
        }
        try {
            int height = Integer.parseInt(value);
            return height >= 144 && height <= 8640;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    public static final class Values {
        public final boolean skipAds;
        public final boolean skipImages;
        public final boolean skipLives;
        public final String keywordText;
        private final List<String> keywords;

        public Values(
                boolean skipAds,
                boolean skipImages,
                boolean skipLives,
                String keywordText
        ) {
            this.skipAds = skipAds;
            this.skipImages = skipImages;
            this.skipLives = skipLives;
            this.keywordText = keywordText == null ? "" : keywordText;
            this.keywords = parseKeywords(this.keywordText);
        }

        public List<String> keywords() {
            return keywords;
        }

        public String matchingVideoKeyword(String title, String description) {
            if (keywords.isEmpty()) {
                return null;
            }
            String searchable = safeLower(title) + "\n" + safeLower(description);
            for (String keyword : keywords) {
                if (searchable.contains(safeLower(keyword))) {
                    return keyword;
                }
            }
            return null;
        }

        private static List<String> parseKeywords(String raw) {
            if (raw == null || raw.trim().isEmpty()) {
                return Collections.emptyList();
            }
            Set<String> unique = new LinkedHashSet<>();
            for (String part : raw.split("[\\r\\n,，;；]+")) {
                String keyword = part.trim();
                if (!keyword.isEmpty()) {
                    unique.add(keyword);
                }
            }
            return unique.isEmpty()
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(unique));
        }

        private static String safeLower(String value) {
            return value == null ? "" : value.toLowerCase(Locale.ROOT);
        }
    }
}
