package com.zz.douyin.hook;

import android.view.View;
import android.view.ViewGroup;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.annotation.Annotation;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URLDecoder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * 通用对象探测：不认类名，只认「字段形状」。
 *
 * ## 为什么必须这样
 *
 * 真机日志已经证明：按类名找候选这条路是死的 —— 上一版列的 8 个候选类在当前宿主
 * 里一个都不存在，整个 {@code com.ss.android.ugc.aweme.comment} 包都不在了。
 * 继续枚举包路径变体没有意义。
 *
 * 但「评论区里那个承载评论数据、并且能拿到图片/语音 URL 的对象」一定存在，
 * 而且它一定带着模型字段。模型类即使被混淆改名，字段上的
 * {@code @SerializedName("image_list")} 这类注解值通常保留（Gson 靠它反序列化，
 * 改了就解析不了）。所以这里按「字段名 + 序列化名 + 值形状」识别，
 * 不依赖任何一个类名字符串。
 *
 * ## 三件事
 *
 * 1. {@link #commentScore(Object)}：这个对象像不像一条评论（决定要不要弹入口）。
 * 2. {@link #scan(Object)}：递归扫字段（深度 3，跳过 java./android./kotlin. 包），
 *    找出图片 URL 组与语音 URL。
 * 3. {@link #inventory(Object, int)}：把对象的字段类型清单打出来 ——
 *    这是下次写死正确反射路径唯一需要的输入。
 *
 * ## 防误抓
 *
 * 通用扫描最大的风险是把评论者头像、表情包、视频封面一起当成「评论媒体」。
 * 这里按**路径**排除：路径上出现 avatar / user / author / emoji / cover / video
 * 之类的词，整棵子树直接不采。宁可少下，不下错。
 */
final class CommentMediaProbe {

    /** 递归深度：3 层足够穿过 comment → imageStruct → urlModel → urlList。 */
    static final int MAX_DEPTH = 3;

    /** 扫描预算：一次长按最多看这么多节点，防止大对象把主线程拖住。 */
    private static final int MAX_NODES = 600;
    private static final int MAX_FIELDS_PER_OBJECT = 120;
    private static final int MAX_COLLECTION_ELEMENTS = 40;
    private static final int MAX_URLS_PER_GROUP = 6;
    private static final int MAX_GROUPS = 12;
    private static final int MAX_AUDIO_URLS = 8;
    /** 超长字符串直接跳过：评论正文、JSON 之外的大段文本都不是媒体。 */
    private static final int MAX_STRING_LENGTH = 4096;

    /** 这些包里的类型不递归：它们是容器/框架，不是业务模型。 */
    private static final String[] SKIP_PACKAGES = {
            "java.", "javax.", "android.", "androidx.", "kotlin.", "kotlinx.",
            "dalvik.", "sun.", "org.json.", "com.google.gson.",
    };

    /** 路径上出现这些词，整棵子树不采：头像、表情、封面、视频都不是评论媒体。 */
    private static final String[] EXCLUDE_HINTS = {
            "avatar", "emoji", "sticker", "icon", "badge", "logo", "head",
            "user", "author", "nickname", "cover", "video", "play", "music",
            "share", "qrcode", "watermark", "background", "banner",
    };

    /** 正文类字段：里面的链接是评论文字的一部分，不是媒体（但允许语音 JSON）。 */
    private static final String[] TEXT_HINTS = {
            "text", "content", "desc", "title", "link", "signature",
    };

    /** 路径带这些词 = 这条 URL 属于图片/图集。 */
    private static final String[] IMAGE_HINTS = {"image", "img", "photo", "pic", "url"};

    /** 路径带这些词 = 这条 URL 属于语音。 */
    private static final String[] AUDIO_HINTS = {"audio", "voice"};

    /** 评论对象的强特征：命中任意一个就基本可以确定是评论。 */
    private static final String[] STRONG_COMMENT_HINTS = {"comment", "reply"};

    /** 评论对象的弱特征：命中越多越像。 */
    private static final String[] MEDIUM_COMMENT_HINTS = {
            "text", "content", "digg_count", "like_count", "create_time",
            "user", "author", "ip_label", "cid",
    };

    private static final Map<Class<?>, List<FieldInfo>> FIELD_CACHE =
            Collections.synchronizedMap(new WeakHashMap<>());

    private CommentMediaProbe() {
    }

    /** 一次扫描的结果。全部是纯字符串/纯数据，不持有任何宿主对象。 */
    static final class Result {
        /** 每张图片一组候选 URL（同一张图的多个 CDN 镜像在一组里）。 */
        final List<List<String>> imageGroups = new ArrayList<>();
        /** 语音候选 URL。 */
        final List<String> audioUrls = new ArrayList<>();
        /** 扫到的 URL 总数（含被去重的）。 */
        int urlCount;
        /** 第一个 URL 的前 40 字符，给日志看形态用。 */
        String sample = "";
        /** 实际扫描的节点数，扫描预算用尽时它会顶到上限。 */
        int nodes;
        /*
         * 评论元数据（下载记录上报用，见 CommentHook.publishCommentHistory）：
         * 与媒体 URL 同一趟扫描顺带采集，采不到一律留空字符串，绝不猜。
         * 字段识别与本类其它逻辑一致：字段名 + @SerializedName 双路匹配，
         * 值形状校验不过就当没采到。
         */
        /** 评论 id（cid / comment_id），采不到为空。 */
        String commentId = "";
        /** 评论所属作品 id（aweme_id），采不到为空。 */
        String awemeId = "";
        /** 评论文字（text），语音评论的 JSON content 不算正文；采不到为空。 */
        String text = "";
        /** 评论作者昵称（user/author 下的 nickname），采不到为空。 */
        String author = "";

        boolean isEmpty() {
            return imageGroups.isEmpty() && audioUrls.isEmpty();
        }
    }

    /**
     * 这个对象像不像一条评论。分数越高越像；{@code >= 3} 才当作评论。
     *
     * 评分只看字段名与序列化名，不看类名（类名可能已被混淆）——
     * 类名里带 comment 只作为额外加分。
     */
    static int commentScore(Object root) {
        if (root == null || isSkipped(root.getClass())) {
            return 0;
        }
        int score = 0;
        String className = root.getClass().getName().toLowerCase(Locale.ROOT);
        if (className.contains("comment")) {
            score += 3;
        }
        Set<String> names = new LinkedHashSet<>();
        for (FieldInfo info : fieldsOf(root.getClass())) {
            names.add(info.name);
            if (info.serialized != null) {
                names.add(info.serialized);
            }
        }
        for (String name : names) {
            if (containsAny(name, STRONG_COMMENT_HINTS)) {
                score += 3;
                break;
            }
        }
        int medium = 0;
        for (String hint : MEDIUM_COMMENT_HINTS) {
            for (String name : names) {
                if (name.contains(hint)) {
                    medium++;
                    break;
                }
            }
        }
        return score + Math.min(medium, 4);
    }

    /** 递归扫对象，找出所有可下载的媒体 URL。 */
    static Result scan(Object root) {
        Result result = new Result();
        if (root == null) {
            return result;
        }
        Scan scan = new Scan(result);
        scan.object(root, simpleName(root.getClass()), 0, "g0");
        scan.finish();
        extractMeta(root, result);
        if (result.nodes == 0 || result.urlCount == 0) {
            // 「扫了但空」是常态（很多评论本来就没媒体）：键固定不含计数，
            // 靠 HookFailure 去重只报第一次，不会刷屏
            HookFailure.record(HookFailure.EMPTY_RESULT, "评论媒体扫描无结果");
        }
        return result;
    }

    /**
     * 字段类型清单：类名 + 每个字段的「名字:类型@序列化名」。
     * 这是诊断里最重要的一条 —— 下次靠它就能写死正确的反射路径。
     */
    static List<String> inventory(Object root, int maxFields) {
        List<String> lines = new ArrayList<>();
        if (root == null) {
            lines.add("item 对象为 null");
            return lines;
        }
        lines.add("item类=" + root.getClass().getName());
        List<FieldInfo> fields = fieldsOf(root.getClass());
        StringBuilder chunk = new StringBuilder("字段: ");
        int shown = 0;
        for (FieldInfo info : fields) {
            if (shown >= maxFields) {
                break;
            }
            if (shown > 0) {
                chunk.append(", ");
            }
            chunk.append(info.field.getName())
                    .append(':')
                    .append(simpleName(info.field.getType()));
            if (info.serialized != null) {
                chunk.append('@').append(info.serialized);
            }
            shown++;
            if (chunk.length() > 360) {
                lines.add(chunk.toString());
                chunk = new StringBuilder("字段(续): ");
            }
        }
        if (chunk.length() > "字段: ".length()) {
            lines.add(chunk.toString());
        }
        if (fields.size() > shown) {
            lines.add("字段总数=" + fields.size() + "，仅列出前 " + shown + " 个");
        }
        return lines;
    }

    // ---------------------------------------------------------------- 评论元数据

    /**
     * 从评论对象顶层字段采上报用的元数据（评论 id / 作品 id / 正文 / 作者）。
     *
     * 只看顶层字段（作者昵称多看一层 user/author 对象），不递归：
     * 递归扫到的同名字段多半是回复链、引用评论等别人的数据，采错比采不到糟。
     * 每个字段都做值形状校验，校验不过留空 —— 上报侧对空值有降级
     * （content_id 空服务端放宽、original_url 空仅 comment_longpress 放行），
     * 但采错一个 id 会把记录挂到别人作品上，没有降级可言。
     */
    private static void extractMeta(Object root, Result result) {
        String contentText = "";
        for (FieldInfo info : fieldsOf(root.getClass())) {
            Object value = readValue(info, root);
            if (value == null) {
                continue;
            }
            if (result.commentId.isEmpty()
                    && matches(info, "cid", "comment_id", "commentid")) {
                result.commentId = idValue(value);
            } else if (result.awemeId.isEmpty()
                    && matches(info, "aweme_id", "awemeid")) {
                result.awemeId = idValue(value);
            } else if (result.text.isEmpty() && matches(info, "text")) {
                result.text = textValue(value);
            } else if (contentText.isEmpty() && matches(info, "content")) {
                // content 可能是语音评论的 JSON（{"video_list":...}），
                // textValue 会把 JSON 形态挡掉；正文优先用 text 字段
                contentText = textValue(value);
            } else if (result.author.isEmpty()
                    && matches(info, "user", "author")) {
                result.author = nicknameOf(value);
            } else if (result.author.isEmpty() && matches(info, "nickname")) {
                result.author = textValue(value);
            }
        }
        if (result.text.isEmpty()) {
            result.text = contentText;
        }
    }

    /** 字段名或 @SerializedName 任一命中即算（混淆后字段名不可靠，序列化名通常保留）。 */
    private static boolean matches(FieldInfo info, String... names) {
        for (String name : names) {
            if (name.equals(info.name) || name.equals(info.serialized)) {
                return true;
            }
        }
        return false;
    }

    private static Object readValue(FieldInfo info, Object target) {
        try {
            return info.field.get(target);
        } catch (Throwable error) {
            // Scan.object 已对同一字段的读取失败留痕，这里不重复报
            return null;
        }
    }

    /**
     * id 值校验：字符串或数字，长度与字符集都像 id 才采。
     * "0"/空/超长/带空格的一律当没采到（服务端 content_id 上限 64）。
     */
    private static String idValue(Object value) {
        String text;
        if (value instanceof String string) {
            text = string.trim();
        } else if (value instanceof Number number) {
            long id = number.longValue();
            if (id <= 0) {
                return "";
            }
            text = Long.toString(id);
        } else {
            return "";
        }
        if (text.length() < 5 || text.length() > 64) {
            return "";
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z') || c == '_' || c == '-';
            if (!ok) {
                return "";
            }
        }
        return text;
    }

    /** 正文/昵称校验：非空字符串、不是 JSON 形态，上限 500 字（与服务端 title 上限一致）。 */
    private static String textValue(Object value) {
        if (!(value instanceof String string)) {
            return "";
        }
        String text = string.trim();
        if (text.isEmpty() || text.startsWith("{") || text.startsWith("[")) {
            return "";
        }
        return text.length() <= 500 ? text : text.substring(0, 500);
    }

    /** 作者对象里读 nickname（字段名/序列化名双路），读不到留空。 */
    private static String nicknameOf(Object authorObject) {
        if (authorObject == null || isSkipped(authorObject.getClass())) {
            return "";
        }
        for (FieldInfo info : fieldsOf(authorObject.getClass())) {
            if (matches(info, "nickname")) {
                String nickname = textValue(readValue(info, authorObject));
                if (!nickname.isEmpty()) {
                    return nickname;
                }
            }
        }
        return "";
    }

    // ---------------------------------------------------------------- 扫描

    private static final class Scan {
        private final Result result;
        /** 组 id → 该组的 URL；保持插入顺序，顺序即下载优先级。 */
        private final Map<String, List<String>> imageGroups = new LinkedHashMap<>();
        private final Set<String> seenUrls = new LinkedHashSet<>();
        private final List<String> audio = new ArrayList<>();
        private int nodes;

        Scan(Result result) {
            this.result = result;
        }

        void object(Object target, String path, int depth, String group) {
            if (target == null || nodes >= MAX_NODES || depth > MAX_DEPTH) {
                return;
            }
            if (isSkipped(target.getClass())) {
                return;
            }
            nodes++;
            for (FieldInfo info : fieldsOf(target.getClass())) {
                Object value;
                try {
                    value = info.field.get(target);
                } catch (Throwable error) {
                    // 单个字段读不到（隐藏 API 限制/类型不匹配）：跳过这一个，但要留痕
                    HookFailure.record(HookFailure.FIELD_ABSENT, "Scan.object#field.get", error);
                    continue;
                }
                if (value == null) {
                    continue;
                }
                String label = info.serialized != null ? info.serialized : info.name;
                value(value, path + '.' + label, depth, group);
            }
        }

        private void value(Object value, String path, int depth, String group) {
            if (isExcluded(path)) {
                return;
            }
            if (value instanceof String text) {
                string(text, path, group);
                return;
            }
            if (value instanceof Collection<?> collection) {
                collection(collection, path, depth, group);
                return;
            }
            if (value.getClass().isArray()) {
                int length = Array.getLength(value);
                List<Object> items = new ArrayList<>(Math.min(length, MAX_COLLECTION_ELEMENTS));
                for (int index = 0; index < length && index < MAX_COLLECTION_ELEMENTS; index++) {
                    items.add(Array.get(value, index));
                }
                collection(items, path, depth, group);
                return;
            }
            if (value instanceof Map) {
                // Map 的 key/value 语义不明，猜错就是下错文件：整块不采
                return;
            }
            object(value, path, depth + 1, group);
        }

        private void collection(Collection<?> source, String path, int depth, String group) {
            List<?> items;
            try {
                items = new ArrayList<>(source);
            } catch (Throwable error) {
                // 宿主自定义集合可能在拷贝时抛异常：整组放弃，但要留痕
                HookFailure.record(HookFailure.ACCESS_DENIED, "Scan.collection#copy", error);
                return;
            }
            int limit = Math.min(items.size(), MAX_COLLECTION_ELEMENTS);
            boolean allStrings = true;
            for (int index = 0; index < limit; index++) {
                if (!(items.get(index) instanceof String)) {
                    allStrings = false;
                    break;
                }
            }
            if (allStrings) {
                // urlList 这种「同一张图的多个镜像」：全部落进同一组
                for (int index = 0; index < limit; index++) {
                    string((String) items.get(index), path, group);
                }
                return;
            }
            for (int index = 0; index < limit; index++) {
                Object item = items.get(index);
                if (item == null) {
                    continue;
                }
                if (item instanceof String text) {
                    string(text, path, group);
                } else {
                    // 图集里的每张图各自成组：一个元素 = 一张图
                    object(item, path + '[' + index + ']', depth + 1, group + '#' + index);
                }
            }
        }

        private void string(String text, String path, String group) {
            if (text.isEmpty() || text.length() > MAX_STRING_LENGTH) {
                return;
            }
            String lower = text.toLowerCase(Locale.ROOT);
            if (lower.startsWith("{")) {
                // 语音评论的 content 就是一段 JSON：{"video_list":[{"main_url":...}]}
                if (lower.contains("video_list") || lower.contains("main_url")) {
                    audio(parseAudioUrls(text));
                }
                return;
            }
            if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
                return;
            }
            if (containsAny(path, TEXT_HINTS)) {
                // 评论正文里的链接不是媒体
                return;
            }
            boolean hinted = containsAny(path, IMAGE_HINTS) || containsAny(path, AUDIO_HINTS);
            if (!hinted && !hasMediaToken(lower)) {
                return;
            }
            if (containsAny(path, AUDIO_HINTS) || hasAudioToken(lower)) {
                audio(Collections.singletonList(text));
            } else {
                image(group, text);
            }
        }

        private void image(String group, String url) {
            List<String> urls = imageGroups.computeIfAbsent(group, key -> new ArrayList<>());
            if (urls.size() >= MAX_URLS_PER_GROUP || seenUrls.contains(url)) {
                return;
            }
            seenUrls.add(url);
            urls.add(url);
            result.urlCount++;
        }

        private void audio(List<String> urls) {
            for (String url : urls) {
                if (audio.size() >= MAX_AUDIO_URLS || seenUrls.contains(url)) {
                    continue;
                }
                seenUrls.add(url);
                audio.add(url);
                result.urlCount++;
            }
        }

        void finish() {
            result.nodes = nodes;
            List<String> firstUrls = new ArrayList<>();
            for (List<String> urls : imageGroups.values()) {
                if (urls.isEmpty() || firstUrls.contains(urls.get(0))) {
                    continue;
                }
                firstUrls.add(urls.get(0));
                result.imageGroups.add(urls);
                if (result.imageGroups.size() >= MAX_GROUPS) {
                    break;
                }
            }
            result.audioUrls.addAll(audio);
            String first = !result.imageGroups.isEmpty()
                    ? result.imageGroups.get(0).get(0)
                    : (audio.isEmpty() ? "" : audio.get(0));
            result.sample = first.length() <= 40 ? first : first.substring(0, 40);
        }
    }

    // ---------------------------------------------------------------- 语音 JSON

    /**
     * commentAudio.content 的形态：
     * {@code {"video_list":[{"main_url":"https://...","backup_url":"https://..."}]}}
     * main_url 通常是 URL 编码过的（%3A%2F），解码后放前面，原串兜底。
     */
    private static List<String> parseAudioUrls(String json) {
        List<String> out = new ArrayList<>();
        try {
            JSONObject root = new JSONObject(json);
            JSONArray videoList = root.optJSONArray("video_list");
            if (videoList == null) {
                return out;
            }
            for (int index = 0; index < videoList.length(); index++) {
                JSONObject entry = videoList.optJSONObject(index);
                if (entry == null) {
                    continue;
                }
                addDecoded(out, entry.optString("main_url"));
                addDecoded(out, entry.optString("backup_url"));
            }
        } catch (Throwable error) {
            // 脏 JSON 直接放弃：语音是可选功能，不能因它影响图片，但要留痕
            HookFailure.record(HookFailure.PARSE_FAILED, "CommentMediaProbe#parseAudioUrls", error);
        }
        return out;
    }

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
            } catch (Throwable error) {
                // URL 解码失败就用原串兜底，但要留痕
                HookFailure.record(HookFailure.PARSE_FAILED, "CommentMediaProbe#addDecoded", error);
            }
        }
        if (!out.contains(raw)) {
            out.add(raw);
        }
    }

    // ---------------------------------------------------------------- 反射工具

    private static final class FieldInfo {
        final Field field;
        /** 小写字段名。 */
        final String name;
        /** 小写的 @SerializedName 值，没有就是 null。 */
        final String serialized;

        FieldInfo(Field field, String name, String serialized) {
            this.field = field;
            this.name = name;
            this.serialized = serialized;
        }
    }

    private static List<FieldInfo> fieldsOf(Class<?> type) {
        List<FieldInfo> cached = FIELD_CACHE.get(type);
        if (cached != null) {
            return cached;
        }
        List<FieldInfo> fields = new ArrayList<>();
        for (Class<?> current = type;
                current != null && fields.size() < MAX_FIELDS_PER_OBJECT;
                current = current.getSuperclass()) {
            Field[] declared;
            try {
                declared = current.getDeclaredFields();
            } catch (Throwable error) {
                // 该层类的字段清单拿不到：跳过这一层，但要留痕
                HookFailure.record(HookFailure.ACCESS_DENIED,
                        "CommentMediaProbe.fieldsOf#getDeclaredFields", error);
                continue;
            }
            for (Field field : declared) {
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                } catch (Throwable error) {
                    // 拿不到访问权就跳过：读不了的字段本来也用不上，但要留痕
                    HookFailure.record(HookFailure.ACCESS_DENIED,
                            "CommentMediaProbe.fieldsOf#setAccessible", error);
                }
                fields.add(new FieldInfo(
                        field,
                        field.getName().toLowerCase(Locale.ROOT),
                        serializedName(field)
                ));
                if (fields.size() >= MAX_FIELDS_PER_OBJECT) {
                    break;
                }
            }
        }
        List<FieldInfo> result = Collections.unmodifiableList(fields);
        FIELD_CACHE.put(type, result);
        return result;
    }

    /** 读 Gson 的 @SerializedName 值：模型字段名被混淆后，它通常还留着真名。 */
    private static String serializedName(Field field) {
        Annotation[] annotations;
        try {
            annotations = field.getDeclaredAnnotations();
        } catch (Throwable error) {
            // 注解读不出来：等于没有序列化名，识别评分会降级，要留痕
            HookFailure.record(HookFailure.PARSE_FAILED,
                    "CommentMediaProbe.serializedName#annotations", error);
            return null;
        }
        for (Annotation annotation : annotations) {
            String typeName = annotation.annotationType().getName();
            if (!typeName.endsWith("SerializedName")) {
                continue;
            }
            try {
                Method value = annotation.annotationType().getMethod("value");
                Object raw = value.invoke(annotation);
                if (raw instanceof String text && !text.isEmpty()) {
                    return text.toLowerCase(Locale.ROOT);
                }
            } catch (Throwable error) {
                // 宿主换了 Gson 运行时取不到 value：当作没有序列化名，但要留痕
                HookFailure.record(HookFailure.PARSE_FAILED,
                        "CommentMediaProbe.serializedName#value", error);
            }
        }
        return null;
    }

    private static boolean isSkipped(Class<?> type) {
        if (type == null || type.isPrimitive() || type.isArray() || type.isEnum()) {
            return true;
        }
        String name = type.getName();
        for (String prefix : SKIP_PACKAGES) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isExcluded(String path) {
        return containsAny(path, EXCLUDE_HINTS);
    }

    private static boolean containsAny(String path, String[] hints) {
        for (String hint : hints) {
            if (path.contains(hint)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasMediaToken(String lowerUrl) {
        return hasImageToken(lowerUrl) || hasAudioToken(lowerUrl);
    }

    private static boolean hasImageToken(String lowerUrl) {
        return lowerUrl.contains(".jpeg") || lowerUrl.contains(".jpg")
                || lowerUrl.contains(".png") || lowerUrl.contains(".webp")
                || lowerUrl.contains(".gif") || lowerUrl.contains(".heic")
                || lowerUrl.contains(".bmp")
                || (lowerUrl.contains("tplv-")
                && (lowerUrl.contains("jpeg") || lowerUrl.contains("webp")
                || lowerUrl.contains("png")));
    }

    private static boolean hasAudioToken(String lowerUrl) {
        return lowerUrl.contains(".mp3") || lowerUrl.contains(".m4a")
                || lowerUrl.contains(".aac") || lowerUrl.contains(".wav")
                || lowerUrl.contains(".opus") || lowerUrl.contains(".amr");
    }

    private static String simpleName(Class<?> type) {
        String name = type.getSimpleName();
        return name == null || name.isEmpty() ? type.getName() : name;
    }

    // ---------------------------------------------------------------- 候选收集

    /**
     * 从一个宿主对象（ViewHolder / adapter / 自定义 View）里把「可能是业务模型」的
     * 对象挖出来。深度默认 2，够穿过一层包装。
     *
     * 这里**不做路径排除**：排除规则只用于挑媒体 URL，挑候选对象时排除掉
     * user/avatar 之类会把整条评论对象误杀。误抓由 {@link #commentScore} 兜。
     */
    static List<Object> collectCandidates(Object holder, int maxDepth, int limit) {
        List<Object> out = new ArrayList<>();
        if (holder == null) {
            return out;
        }
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        collect(holder, maxDepth, limit, out, seen, new int[]{0});
        return out;
    }

    private static void collect(
            Object target,
            int depth,
            int limit,
            List<Object> out,
            Set<Object> seen,
            int[] budget
    ) {
        if (target == null || depth < 0 || out.size() >= limit || budget[0] >= MAX_NODES) {
            return;
        }
        if (isSkipped(target.getClass())) {
            return;
        }
        budget[0]++;
        for (FieldInfo info : fieldsOf(target.getClass())) {
            Object value;
            try {
                value = info.field.get(target);
            } catch (Throwable error) {
                // 候选收集时字段读不到：少收一个候选，但要留痕
                HookFailure.record(HookFailure.FIELD_ABSENT,
                        "CommentMediaProbe.collect#field.get", error);
                continue;
            }
            if (value == null || isScalar(value)) {
                continue;
            }
            if (value instanceof Collection<?> collection) {
                int index = 0;
                for (Object item : collection) {
                    if (item == null || isScalar(item) || isSkipped(item.getClass())) {
                        continue;
                    }
                    if (seen.add(item)) {
                        out.add(item);
                        if (out.size() >= limit) {
                            return;
                        }
                    }
                    if (index++ >= MAX_COLLECTION_ELEMENTS) {
                        break;
                    }
                }
                continue;
            }
            if (value.getClass().isArray() || value instanceof Map
                    || isSkipped(value.getClass())) {
                continue;
            }
            if (seen.add(value)) {
                out.add(value);
                if (out.size() >= limit) {
                    return;
                }
            }
            if (depth > 0) {
                collect(value, depth - 1, limit, out, seen, budget);
            }
        }
    }

    /**
     * 从 adapter 里找出 items 列表。
     *
     * 优先「长度等于 getItemCount()」的那个集合 —— 那是真正的数据源；
     * 长度对不上时退化成「元素是业务对象的最大集合」。
     */
    static List<?> findItemList(Object adapter) {
        if (adapter == null) {
            return null;
        }
        int itemCount = -1;
        try {
            Method method = adapter.getClass().getMethod("getItemCount");
            Object value = method.invoke(adapter);
            if (value instanceof Integer count) {
                itemCount = count;
            }
        } catch (Throwable error) {
            // 拿不到 itemCount 也不影响：退化成按大小挑，但要留痕
            HookFailure.record(HookFailure.METHOD_ABSENT, "Adapter#getItemCount", error);
        }
        List<List<?>> candidates = new ArrayList<>();
        collectLists(adapter, 2, candidates, new int[]{0});
        List<?> best = null;
        int bestScore = Integer.MIN_VALUE;
        for (List<?> list : candidates) {
            int score = list.size();
            if (itemCount >= 0 && list.size() == itemCount) {
                score += 1000;
            }
            if (score > bestScore) {
                bestScore = score;
                best = list;
            }
        }
        return best;
    }

    private static void collectLists(
            Object target,
            int depth,
            List<List<?>> out,
            int[] budget
    ) {
        if (target == null || depth < 0 || budget[0] >= MAX_NODES || out.size() >= 8) {
            return;
        }
        if (isSkipped(target.getClass())) {
            return;
        }
        budget[0]++;
        for (FieldInfo info : fieldsOf(target.getClass())) {
            Object value;
            try {
                value = info.field.get(target);
            } catch (Throwable error) {
                // 找 items 列表时字段读不到：少看一个候选列表，但要留痕
                HookFailure.record(HookFailure.FIELD_ABSENT,
                        "CommentMediaProbe.collectLists#field.get", error);
                continue;
            }
            if (value == null) {
                continue;
            }
            if (value instanceof Collection<?> collection) {
                List<?> snapshot;
                try {
                    snapshot = new ArrayList<>(collection);
                } catch (Throwable copyError) {
                    // 宿主集合拷贝失败：这个候选列表放弃，但要留痕
                    HookFailure.record(HookFailure.ACCESS_DENIED,
                            "CommentMediaProbe.collectLists#copy", copyError);
                    continue;
                }
                boolean hasModel = false;
                for (Object item : snapshot) {
                    if (item != null && !isScalar(item) && !isSkipped(item.getClass())) {
                        hasModel = true;
                        break;
                    }
                }
                if (hasModel) {
                    out.add(snapshot);
                }
                continue;
            }
            if (isScalar(value) || value.getClass().isArray() || value instanceof Map
                    || isSkipped(value.getClass())) {
                continue;
            }
            collectLists(value, depth - 1, out, budget);
        }
    }

    /**
     * 从 itemView 子树里挖业务对象：View 的 tag + 宿主自定义 View 的字段。
     * 只用公开的 {@code getTag()}，不猜 resource id（猜错会读错对象）。
     */
    static List<Object> collectFromView(View root, int maxViews) {
        List<Object> out = new ArrayList<>();
        if (root == null) {
            return out;
        }
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<View> queue = new ArrayDeque<>();
        queue.add(root);
        int visited = 0;
        while (!queue.isEmpty() && visited < maxViews) {
            View view = queue.poll();
            visited++;
            try {
                Object tag = view.getTag();
                if (tag != null && !isScalar(tag) && !isSkipped(tag.getClass())
                        && seen.add(tag)) {
                    out.add(tag);
                }
            } catch (Throwable error) {
                // 个别 View 的 getTag 会抛：跳过这个 View，但要留痕
                HookFailure.record(HookFailure.ACCESS_DENIED, "View#getTag", error);
            }
            for (FieldInfo info : fieldsOf(view.getClass())) {
                Object value;
                try {
                    value = info.field.get(view);
                } catch (Throwable error) {
                    // 从 View 字段挖候选时读不到：少收一个候选，但要留痕
                    HookFailure.record(HookFailure.FIELD_ABSENT,
                            "CommentMediaProbe.collectFromView#field.get", error);
                    continue;
                }
                if (value == null || isScalar(value) || value instanceof Collection
                        || value.getClass().isArray() || value instanceof Map
                        || isSkipped(value.getClass())) {
                    continue;
                }
                if (seen.add(value)) {
                    out.add(value);
                }
            }
            if (view instanceof ViewGroup group) {
                for (int index = 0;
                        index < group.getChildCount() && queue.size() < maxViews;
                        index++) {
                    View child = group.getChildAt(index);
                    if (child != null) {
                        queue.add(child);
                    }
                }
            }
        }
        return out;
    }

    private static boolean isScalar(Object value) {
        return value instanceof String || value instanceof Number
                || value instanceof Boolean || value instanceof Character;
    }
}
