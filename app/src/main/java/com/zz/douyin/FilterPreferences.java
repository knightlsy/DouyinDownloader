package com.zz.douyin;

import android.content.SharedPreferences;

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
    public static final String KEY_SKIP_VIDEOS = "skip_videos";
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

    /*
     * 暂停视频时的一次性使用提示（ImmersiveUi.maybeShowPauseHint）。
     *
     * 放 content_filter 这一组的原因和 KEY_LOG_ENABLED 一样：hook 跑在抖音进程，
     * 只能读远程偏好，App 私有偏好读不到。
     *
     * 默认 true：提示只在进程内弹一次，关掉它的用户必须是自己主动关的，
     * 不能因为「拿不到偏好」就静默不弹（读不到 ≠ 用户关掉）。
     */
    public static final String KEY_PAUSE_HINT_ENABLED = "pause_hint_enabled";

    /** 清晰度选项：跟随抖音自动调整。 */
    public static final String QUALITY_AUTO = "auto";
    /** 清晰度选项：始终选择可用档位中最高的。 */
    public static final String QUALITY_MAX = "max";
    public static final String DEFAULT_VIDEO_QUALITY = QUALITY_AUTO;

    public static final boolean DEFAULT_SKIP_ADS = true;
    public static final boolean DEFAULT_SKIP_IMAGES = true;
    public static final boolean DEFAULT_SKIP_LIVES = true;
    public static final boolean DEFAULT_SKIP_VIDEOS = false;
    public static final boolean DEFAULT_SHOW_DANMAKU = false;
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

    /** 暂停提示：默认开，行为与「读不到偏好」时的容错一致（null → true）。 */
    public static final boolean DEFAULT_PAUSE_HINT_ENABLED = true;

    private FilterPreferences() {
    }

    public static boolean readModuleEnabled(SharedPreferences preferences) {
        return preferences == null || preferences.getBoolean(KEY_MODULE_ENABLED, true);
    }

    public static boolean readBlockDoubleTap(SharedPreferences preferences) {
        return preferences != null && preferences.getBoolean(KEY_BLOCK_DOUBLE_TAP, false);
    }

    public static boolean readImmersiveEnabled(SharedPreferences preferences) {
        return preferences == null || preferences.getBoolean(KEY_IMMERSIVE_ENABLED, true);
    }

    public static Values defaults() {
        return new Values(
                DEFAULT_SKIP_ADS,
                DEFAULT_SKIP_IMAGES,
                DEFAULT_SKIP_LIVES,
                DEFAULT_SKIP_VIDEOS,
                ""
        );
    }

    public static Values read(SharedPreferences preferences) {
        if (preferences == null) {
            return defaults();
        }
        return new Values(
                preferences.getBoolean(KEY_SKIP_ADS, DEFAULT_SKIP_ADS),
                preferences.getBoolean(KEY_SKIP_IMAGES, DEFAULT_SKIP_IMAGES),
                preferences.getBoolean(KEY_SKIP_LIVES, DEFAULT_SKIP_LIVES),
                preferences.getBoolean(KEY_SKIP_VIDEOS, DEFAULT_SKIP_VIDEOS),
                preferences.getString(KEY_VIDEO_KEYWORDS, "")
        );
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

    /**
     * 暂停提示开关。
     *
     * preferences == null 时返回 true —— 照抄 readModuleEnabled / readImmersiveEnabled
     * 的容错：onPackageReady 阶段远程偏好可能整个拿不到（safeRemotePrefs 失败即 null），
     * 那时既不能误关（用户没关过）也不能误开一个用户明确关掉的功能，而这一项的
     * 默认值本来就是 true，所以「读不到」按默认走。
     */
    public static boolean readPauseHintEnabled(SharedPreferences preferences) {
        return preferences == null
                || preferences.getBoolean(
                KEY_PAUSE_HINT_ENABLED,
                DEFAULT_PAUSE_HINT_ENABLED
        );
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
        /**
         * 已停用：FeedContentTracker 里的「整条 feed 全跳过」分支已移除。
         * 字段保留只为让 prefs 里可能存在的旧值不报错，读到的值不再产生任何行为。
         */
        public final boolean skipVideos;
        public final String keywordText;
        private final List<String> keywords;

        public Values(
                boolean skipAds,
                boolean skipImages,
                boolean skipLives,
                boolean skipVideos,
                String keywordText
        ) {
            this.skipAds = skipAds;
            this.skipImages = skipImages;
            this.skipLives = skipLives;
            this.skipVideos = skipVideos;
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
