package com.zz.douyin.hook;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 下载候选治理的纯逻辑（批次1，2027-01-03 同类项目参考第 1/2 项的自研实现）。
 * 不依赖 Android，单测可直接覆盖；App 侧对应 DownloadGovernance，两边同口径。
 *
 * <p>原则 fail-closed 但不误杀：明确水印流（playwm 路径、watermark=1）与
 * 明确音轨地址直接排除；未经样本验证的嫌疑标记（c000-ce 转码流说法）
 * 只降序到队尾不排除，落盘前另有轨道校验兜底。
 */
final class DownloadCandidatePolicy {

    private static final Pattern WATERMARK_PARAM =
            Pattern.compile("[?&]watermark=1(?=&|$)");
    private static final Pattern SUSPECT_TRANSCODE =
            Pattern.compile("(^|[/\\-_~.:])c000-ce([/\\-_~.:?]|$)");

    private DownloadCandidatePolicy() {
    }

    /** 路径段 playwm 或 watermark=1：服务端明确下发的带水印流。 */
    static boolean isExplicitWatermarkUrl(String url) {
        if (url == null) {
            return false;
        }
        String lower = url.toLowerCase(Locale.ROOT);
        int query = lower.indexOf('?');
        String path = query >= 0 ? lower.substring(0, query) : lower;
        if (path.contains("/playwm/") || path.endsWith("/playwm")) {
            return true;
        }
        return WATERMARK_PARAM.matcher(lower).find();
    }

    /** DASH 音轨地址的明确标记。 */
    static boolean isAudioTrackUrl(String url) {
        if (url == null) {
            return false;
        }
        String lower = url.toLowerCase(Locale.ROOT);
        int query = lower.indexOf('?');
        String path = query >= 0 ? lower.substring(0, query) : lower;
        return lower.contains("/audio/")
                || lower.contains("media-audio")
                || lower.contains("mime_type=audio")
                || lower.contains("mime_type=audio%2f")
                || path.endsWith(".mp3")
                || path.endsWith(".m4a")
                || path.endsWith(".aac");
    }

    /** 疑似转码水印流标记（c000-ce）：无样本验证，只降序不排除。 */
    static boolean isSuspectTranscodeUrl(String url) {
        return url != null
                && SUSPECT_TRANSCODE.matcher(url.toLowerCase(Locale.ROOT)).find();
    }

    /**
     * HEIC/HEIF/AVIF 地址的 jpeg 变体：只改路径扩展名，query 原样保留。
     * 变体只是排在原地址之前的额外候选，落盘前有魔数+解码校验，
     * 拿不到/解不开自动回到原地址。非 heic/heif/avif 返回 null。
     */
    static String jpegVariantUrl(String url) {
        if (url == null) {
            return null;
        }
        int query = url.indexOf('?');
        String path = query >= 0 ? url.substring(0, query) : url;
        String suffix = query >= 0 ? url.substring(query) : "";
        String lower = path.toLowerCase(Locale.ROOT);
        for (String ext : new String[]{".heic", ".heif", ".avif"}) {
            if (lower.endsWith(ext)) {
                return path.substring(0, path.length() - ext.length())
                        + ".jpeg" + suffix;
            }
        }
        return null;
    }

    /** 镜像列表展开：每个 heic/heif/avif 地址前插入其 jpeg 变体（去重保序）。 */
    static List<String> withJpegVariants(List<String> urls) {
        List<String> out = new ArrayList<>();
        if (urls == null) {
            return out;
        }
        for (String url : urls) {
            String variant = jpegVariantUrl(url);
            if (variant != null && !out.contains(variant) && !urls.contains(variant)) {
                out.add(variant);
            }
            if (url != null && !out.contains(url)) {
                out.add(url);
            }
        }
        return out;
    }
}
