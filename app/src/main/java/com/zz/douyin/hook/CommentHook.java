package com.zz.douyin.hook;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 评论区媒体下载：评论里的图片 + 语音评论。
 *
 * 入口选型（为什么是 hook CommentActionParams 构造函数）：
 * · 抖音自带的「保存到相册」按钮链路（SaveImageActionItem.isVisible / onClick）
 *   在宿主里全是混淆方法名，每个版本都变，hook 它等于给自己埋雷 —— 不碰。
 * · CommentActionParams 是明文类，构造函数名没法被混淆（混淆器只能改类名，
 *   构造函数名必须跟类名走），所以 hook 它的全部构造函数跨版本稳定，
 *   且有现成先例（FeedContentTracker:108 的 panel 构造 hook、DoubleTapGuard 的
 *   GestureDetector 构造 hook）。
 * · 触发 UI 用我们自己的悬浮按钮 + 选择对话框（复用 ImmersiveUi 下载按钮的
 *   视觉模式），完全不依赖宿主面板结构。
 */
final class CommentHook {
    private static final String TAG = DouyinModule.TAG;

    /** 宿主类名：38.8.1 实查的明文名。 */
    private static final String CLASS_ACTION_PARAMS =
            "com.ss.android.ugc.aweme.comment.CommentActionParams";
    private static final String CLASS_COMMENT =
            "com.ss.android.ugc.aweme.comment.model.Comment";

    /**
     * 悬浮入口按钮的存活时间。长按操作面板是瞬态 UI，用户没点就走了的话，
     * 按钮不能一直挂在屏幕上挡评论内容 —— 到时自动撤。
     */
    private static final long BUTTON_TTL_MS = 12_000L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    /** 防重复下载：同一评论同一类媒体只允许一个在途任务。 */
    private static final Set<String> ACTIVE =
            Collections.synchronizedSet(new HashSet<>());

    private static SharedPreferences preferences;
    private static Class<?> commentClass;
    /** CommentActionParams 里类型为 Comment 的字段（名字混淆过，只能按类型定位）。 */
    private static Field commentField;

    /** 长按时的提取快照：Comment 对象被回收后的兜底（URL 签名短期有效）。 */
    private static volatile Media snapshot;
    /** 弱引用持有宿主 Comment —— 不给宿主对象续命，点按钮时还活着就重新提取。 */
    private static volatile WeakReference<Object> currentComment =
            new WeakReference<>(null);

    private static WeakReference<TextView> saveButton = new WeakReference<>(null);
    private static Runnable hideButton;
    private static AlertDialog chooser;

    private CommentHook() {
    }

    static void install(
            DouyinModule module,
            ClassLoader loader,
            SharedPreferences prefs
    ) throws ReflectiveOperationException {
        Class<?> paramsClass = Class.forName(CLASS_ACTION_PARAMS, false, loader);
        commentClass = Class.forName(CLASS_COMMENT, false, loader);
        preferences = prefs;

        commentField = findCommentField(paramsClass);
        if (commentField == null) {
            // 找不到说明宿主结构变了：直接抛，让 installSubsystem 记一条失败、
            // 静默降级，不影响其他子系统。
            throw new NoSuchFieldException(
                    "CommentActionParams 里找不到 Comment 类型字段（宿主结构可能已变）");
        }

        for (Constructor<?> constructor : paramsClass.getDeclaredConstructors()) {
            module.hook(constructor)
                    .setId("douyin-comment-action-" + constructor.toGenericString())
                    .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            onActionParams(chain.getThisObject());
                        } catch (Throwable error) {
                            // 提取失败绝不外抛：这是宿主的正常流程，只留日志
                            Log.w(TAG, "comment media extract failed", error);
                        }
                        return result;
                    });
        }
        module.log(Log.INFO, TAG, "comment media hook installed");
    }

    /**
     * CommentActionParams.comment 的字段名是混淆的（38.8.1 里是 LJIIIIZZ），
     * 每版都变，按名读必然跨版本崩。改按「类型为 Comment 的字段」定位：
     * Comment 模型类本身是明文，类型签名跨混淆稳定。
     */
    private static Field findCommentField(Class<?> paramsClass) {
        for (Class<?> type = paramsClass; type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                if (commentClass.isAssignableFrom(field.getType())) {
                    field.setAccessible(true);
                    return field;
                }
            }
        }
        return null;
    }

    private static void onActionParams(Object params) {
        if (!ImmersiveUi.isModuleEnabled() || !enabled()) {
            return;
        }
        Object comment = null;
        try {
            comment = commentField.get(params);
        } catch (Throwable error) {
            Log.w(TAG, "read CommentActionParams.comment failed", error);
        }
        if (comment == null || !commentClass.isInstance(comment)) {
            return;
        }

        Media media = extractMedia(comment);
        // 纯文字评论（无图无语音）不打扰：不弹按钮、不弹提示
        if (media == null || media.isEmpty()) {
            return;
        }
        currentComment = new WeakReference<>(comment);
        snapshot = media;
        // 构造 hook 可能在任意线程触发，UI 一律丢回主线程
        MAIN.post(() -> showSaveButton(media));
    }

    private static boolean enabled() {
        try {
            return com.zz.douyin.FilterPreferences.readCommentDownload(preferences);
        } catch (RuntimeException error) {
            return false;
        }
    }

    /**
     * 从 Comment 里提取媒体 URL。所有反射读取都包住：字段名跨版本可能变，
     * 单个字段读不到只影响对应媒体，不该把整次提取带崩。
     */
    static Media extractMedia(Object comment) {
        Media media = new Media();
        try {
            Object imageList = readField(comment, "imageList");
            if (imageList instanceof List<?> images) {
                for (Object image : images) {
                    if (image == null) {
                        continue;
                    }
                    List<String> urls = new ArrayList<>();
                    // originUrl 是原画质，downloadUrl 是压缩版可能为空 —— 优先原画质
                    addUrlModelCandidates(urls, readField(image, "originUrl"));
                    addUrlModelCandidates(urls, readField(image, "downloadUrl"));
                    if (!urls.isEmpty()) {
                        media.imageCandidates.add(urls);
                    }
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "comment imageList extract failed", error);
        }
        try {
            Object audio = readField(comment, "commentAudio");
            if (audio != null) {
                Object content = readField(audio, "content");
                if (content instanceof String json && !json.isBlank()) {
                    media.audioCandidates.addAll(parseAudioUrls(json));
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "comment commentAudio extract failed", error);
        }
        return media;
    }

    /** UrlModel 的候选字段名：38.8.1 明文是 urlList，历史版本出现过 urls / uriList。 */
    private static void addUrlModelCandidates(List<String> out, Object urlModel) {
        if (urlModel == null) {
            return;
        }
        for (String name : new String[]{"urlList", "urls", "uriList"}) {
            Object value = readField(urlModel, name);
            if (value instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof String url && !url.isBlank()) {
                        out.add(url);
                    }
                }
                if (!out.isEmpty()) {
                    return;
                }
            }
        }
        // 字段名全变了的兜底：按类型找 UrlModel 里第一个装着 String 的 List 字段。
        // 找不到就放弃 —— 宁可少下，不猜一个错 URL。
        try {
            for (Class<?> type = urlModel.getClass(); type != null;
                    type = type.getSuperclass()) {
                for (Field field : type.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())
                            || !List.class.isAssignableFrom(field.getType())) {
                        continue;
                    }
                    field.setAccessible(true);
                    Object value = field.get(urlModel);
                    if (!(value instanceof List<?> list)) {
                        continue;
                    }
                    for (Object item : list) {
                        if (item instanceof String url && !url.isBlank()) {
                            out.add(url);
                        }
                    }
                    if (!out.isEmpty()) {
                        return;
                    }
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "UrlModel fallback scan failed", error);
        }
    }

    /**
     * commentAudio.content 是个 JSON 字符串：
     * {"video_list":[{"main_url":"https://...","backup_url":"https://..."}]}
     * main_url 通常还是 URL 编码过的（%3A%2F），要解码后再下载。
     */
    private static List<String> parseAudioUrls(String json) {
        List<String> out = new ArrayList<>();
        try {
            JSONObject root = new JSONObject(json);
            JSONArray videoList = root.optJSONArray("video_list");
            if (videoList == null) {
                return out;
            }
            for (int i = 0; i < videoList.length(); i++) {
                JSONObject entry = videoList.optJSONObject(i);
                if (entry == null) {
                    continue;
                }
                addDecoded(out, entry.optString("main_url"));
                addDecoded(out, entry.optString("backup_url"));
            }
        } catch (Throwable error) {
            // 脏 JSON 只记日志：语音是可选功能，不能因它影响其他流程
            Log.w(TAG, "comment audio json parse failed: " + json, error);
        }
        return out;
    }

    /** 解码版排前面（宿主数据是编码形态），原串留作兜底候选。 */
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
            } catch (Throwable ignored) {
                // 解不了就用原串，交给下载层去试
            }
        }
        if (!out.contains(raw)) {
            out.add(raw);
        }
    }

    /** 按名读宿主字段，沿父类链找；失败只记日志返回 null，绝不抛。 */
    private static Object readField(Object target, String name) {
        if (target == null) {
            return null;
        }
        try {
            for (Class<?> type = target.getClass(); type != null;
                    type = type.getSuperclass()) {
                try {
                    Field field = type.getDeclaredField(name);
                    field.setAccessible(true);
                    return field.get(target);
                } catch (NoSuchFieldException ignored) {
                    // 往父类继续找
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "read field failed: " + name, error);
        }
        return null;
    }

    /**
     * 点按钮时优先从缓存的 Comment 重新提取（URL 带签名，重新拿更稳）；
     * 对象已被 GC 就退回长按时的快照 —— 快照里的 URL 几秒内仍然有效。
     */
    private static Media refreshMedia() {
        Object comment = currentComment.get();
        if (comment != null) {
            try {
                Media fresh = extractMedia(comment);
                if (fresh != null && !fresh.isEmpty()) {
                    return fresh;
                }
            } catch (Throwable error) {
                Log.w(TAG, "refresh comment media failed", error);
            }
        }
        return snapshot;
    }

    /** 悬浮入口按钮：非模态，不挡抖音自己的长按面板（视觉复用暂停下载按钮的模式）。 */
    private static void showSaveButton(Media media) {
        Activity activity = ImmersiveUi.currentActivity();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        View decor = activity.getWindow().getDecorView();
        if (!(decor instanceof FrameLayout container)) {
            return;
        }

        removeSaveButton();
        TextView button = new TextView(activity);
        button.setText("↓\n评论");
        button.setTextColor(Color.WHITE);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        button.setGravity(Gravity.CENTER);
        button.setIncludeFontPadding(false);
        button.setContentDescription("保存该评论的图片或语音");
        button.setClickable(true);
        button.setFocusable(true);
        button.setElevation(dp(decor, 6));
        GradientDrawable background = new GradientDrawable();
        background.setShape(GradientDrawable.OVAL);
        background.setColor(0x73000000);
        background.setStroke(dp(decor, 1), 0x66FFFFFF);
        button.setBackground(background);
        button.setOnClickListener(ignored -> {
            removeSaveButton();
            showChooser(activity);
        });

        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                dp(decor, 52),
                dp(decor, 52),
                Gravity.BOTTOM | Gravity.END
        );
        // 悬在评论输入框上方：太低会被输入法顶掉，太高盖住评论内容
        params.bottomMargin = dp(decor, 150);
        params.rightMargin = dp(decor, 12);
        container.addView(button, params);
        button.bringToFront();
        saveButton = new WeakReference<>(button);
        hideButton = CommentHook::removeSaveButton;
        MAIN.postDelayed(hideButton, BUTTON_TTL_MS);
    }

    private static void removeSaveButton() {
        if (hideButton != null) {
            MAIN.removeCallbacks(hideButton);
            hideButton = null;
        }
        TextView button = saveButton.get();
        if (button != null) {
            View parent = (View) button.getParent();
            if (parent instanceof ViewGroup group) {
                group.removeView(button);
            }
        }
        saveButton = new WeakReference<>(null);
    }

    private static void showChooser(Activity activity) {
        Media media = refreshMedia();
        if (media == null || media.isEmpty()) {
            toast(activity, "该评论没有可下载的图片或语音");
            return;
        }
        List<String> labels = new ArrayList<>();
        List<Boolean> imageKind = new ArrayList<>();
        if (media.hasImages()) {
            labels.add("评论图片（" + media.imageCandidates.size() + " 张）");
            imageKind.add(Boolean.TRUE);
        }
        if (media.hasAudio()) {
            labels.add("评论语音（MP3）");
            imageKind.add(Boolean.FALSE);
        }

        dismissChooser();
        chooser = new AlertDialog.Builder(activity)
                .setTitle("保存评论媒体")
                .setItems(labels.toArray(new String[0]), (dialog, which) ->
                        startDownload(activity, media, imageKind.get(which)))
                .setNegativeButton("取消", null)
                .create();
        chooser.setOnDismissListener(dialog -> {
            if (chooser == dialog) {
                chooser = null;
            }
        });
        chooser.show();
    }

    private static void dismissChooser() {
        if (chooser != null) {
            chooser.dismiss();
            chooser = null;
        }
    }

    private static void startDownload(Activity activity, Media media, boolean images) {
        Context context = activity.getApplicationContext();
        String key = media.cacheKey() + ':' + (images ? "images" : "audio");
        if (!ACTIVE.add(key)) {
            toast(context, "该评论媒体正在保存");
            return;
        }
        toast(context, images ? "开始保存评论图片…" : "开始保存评论语音…");
        CommentMediaDownloader.downloadAsync(context, media, images, (message, success) -> {
            ACTIVE.remove(key);
            // 回调在下载线程触发，Toast 必须回主线程
            MAIN.post(() -> toast(context, message));
        });
    }

    private static void toast(Context context, String message) {
        if (context == null) {
            return;
        }
        try {
            Toast.makeText(context, message, Toast.LENGTH_LONG).show();
        } catch (RuntimeException ignored) {
            // 个别 ROM 在后台弹 Toast 会抛 SecurityException，忽略
        }
    }

    private static int dp(View view, int value) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value,
                view.getResources().getDisplayMetrics()
        );
    }

    /** 触发时提取的纯字符串快照：之后不再持有任何宿主对象。 */
    static final class Media {
        /** 每张评论图片的候选 URL：originUrl 的 urlList 在前（原画质），downloadUrl 兜底。 */
        final List<List<String>> imageCandidates = new ArrayList<>();
        /** 语音候选：main_url 解码版在前，原串 / backup_url 兜底。 */
        final List<String> audioCandidates = new ArrayList<>();

        boolean hasImages() {
            return !imageCandidates.isEmpty();
        }

        boolean hasAudio() {
            return !audioCandidates.isEmpty();
        }

        boolean isEmpty() {
            return !hasImages() && !hasAudio();
        }

        /** 防重复下载的去重键：首个图片/语音候选的散列足够区分。 */
        String cacheKey() {
            String image = imageCandidates.isEmpty()
                    ? "" : imageCandidates.get(0).get(0);
            String audio = audioCandidates.isEmpty()
                    ? "" : audioCandidates.get(0);
            return image + '|' + audio;
        }
    }
}
