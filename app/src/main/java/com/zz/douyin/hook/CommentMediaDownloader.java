package com.zz.douyin.hook;

import android.annotation.TargetApi;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 评论区媒体的落盘：图片进相册（Pictures），语音转 MP3 进音乐目录（Music）。
 *
 * 网络/转码直接复用 VideoDownloader / AudioTranscoder 的既有实现
 * （双 UA 回退、JPEG 归一化、MediaCodec→MP3），这里只做编排和入库。
 */
final class CommentMediaDownloader {

    /**
     * 下载结束回调（在下载线程触发，UI 操作需自行回主线程）。
     *
     * @param result 终态：success / failed / cancelled（与服务端 result
     *               枚举一致，下载记录上报用；部分图片保存成功算 success）
     * @param files  已保存文件的裸文件名（历史记录用，App 侧按名在
     *               MediaStore 里兼容查找）；失败/取消时可能为空或部分
     */
    interface Callback {
        void onFinish(String message, boolean success, String result,
                      List<String> files);
    }

    private static final ExecutorService WORKER =
            Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "DouyinCommentDownload");
                thread.setDaemon(true);
                return thread;
            });

    /** 已提交未结束的任务数：排队位置靠它算，排队不再无声（审查条目 36）。 */
    private static final AtomicInteger PENDING = new AtomicInteger();

    private CommentMediaDownloader() {
    }

    /**
     * 提交评论媒体下载。进度/取消/终态走 VideoDownloader 的同一套通知
     * （审查条目 36）：提交即建任务占通知，排队中显示前面还有几个，
     * 通知上可取消；部分失败报「已保存 X/Y 张」。
     */
    static void downloadAsync(
            Context context,
            CommentHook.Media media,
            boolean images,
            Callback done
    ) {
        Context app = context.getApplicationContext();
        int ahead = PENDING.getAndIncrement();
        String label = images ? "评论图片" : "评论语音";
        VideoDownloader.ExternalTask task = VideoDownloader.beginExternalTask(
                app, label,
                ahead > 0
                        ? "排队中，前面还有 " + ahead + " 个任务"
                        : (images ? "开始保存评论图片…" : "开始保存评论语音…"));
        WORKER.execute(() -> {
            String message;
            String title;
            boolean success;
            String result;
            List<String> files = new ArrayList<>();
            task.bindCurrentThread();
            try {
                if (task.isCancelled()) {
                    throw new IOException("下载已取消");
                }
                if (images) {
                    int total = media.imageCandidates.size();
                    task.progressCount(
                            "正在保存评论图片… 已完成 0/" + total, 0, total);
                    int saved = saveImages(app, media, task, files);
                    success = saved > 0;
                    result = success ? "success" : "failed";
                    if (saved == total) {
                        title = "下载完成";
                        message = "评论图片已保存到相册（" + saved + " 张）";
                    } else if (saved > 0) {
                        // 部分失败如实报 X/Y，不再只报成功数（审查条目 36）
                        title = "部分保存成功";
                        message = "评论图片已保存 " + saved + "/" + total + " 张（"
                                + (total - saved) + " 张失败）";
                    } else {
                        title = "下载失败";
                        message = "评论图片保存失败";
                    }
                } else {
                    task.progressText("正在下载评论语音并转 MP3…");
                    files.add(saveAudio(app, media, task));
                    success = true;
                    result = "success";
                    title = "下载完成";
                    message = "评论语音已转 MP3，保存在音乐目录";
                }
            } catch (Throwable error) {
                if (task.isCancelled()) {
                    Log.i(DouyinModule.TAG, "comment media download cancelled");
                    success = false;
                    result = "cancelled";
                    title = "下载已取消";
                    message = "已停止保存" + label;
                } else {
                    Log.e(DouyinModule.TAG, "comment media download failed", error);
                    success = false;
                    result = "failed";
                    title = "下载失败";
                    message = "评论媒体保存失败：" + describe(error);
                }
            } finally {
                task.unbindCurrentThread();
                PENDING.decrementAndGet();
            }
            task.finish(title, message);
            try {
                done.onFinish(message, success, result, files);
            } catch (RuntimeException ignored) {
                // 回调方异常不影响下载线程
            }
        });
    }

    private static int saveImages(
            Context context, CommentHook.Media media,
            VideoDownloader.ExternalTask task,
            /** 已保存文件名收集（历史记录用），边存边加，取消/失败时保留已存部分 */
            List<String> savedFiles)
            throws IOException {
        int total = media.imageCandidates.size();
        int saved = 0;
        List<String> failures = new ArrayList<>();
        long stamp = System.currentTimeMillis();
        for (int index = 0; index < total; index++) {
            VideoDownloader.ensureEnabled();
            boolean savedThis = false;
            String lastError = null;
            for (String url : media.imageCandidates.get(index)) {
                File temp = null;
                File prepared = null;
                try {
                    VideoDownloader.ensureEnabled();
                    temp = File.createTempFile(
                            "douyin-comment-img-", ".tmp", context.getCacheDir());
                    VideoDownloader.downloadBinary(url, temp, "image/*");
                    if (VideoDownloader.isGzip(temp)) {
                        File expanded = VideoDownloader.gunzip(context, temp);
                        if (!temp.delete()) {
                            Log.w(DouyinModule.TAG, "could not delete gzipped comment image");
                        }
                        temp = expanded;
                    }
                    // 嗅探不出格式时按 JPEG 走：抖音评论图绝大多数是 JPEG，
                    // 真猜错了 normalizeImage 解码会抛错，自动换下一个候选，不会存坏图。
                    String mime = VideoDownloader.sniffImageMime(temp);
                    if (mime == null) {
                        mime = "image/jpeg";
                    }
                    VideoDownloader.PreparedImage normalized =
                            VideoDownloader.normalizeImage(context, temp, mime);
                    prepared = normalized.file;
                    String fileName = "douyin_comment_" + stamp
                            + (total > 1 ? "_" + (index + 1) : "")
                            + VideoDownloader.extensionOf(normalized.mime);
                    publish(context, prepared, fileName, normalized.mime,
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                            Environment.DIRECTORY_PICTURES + "/" + albumName());
                    Log.i(DouyinModule.TAG, "comment image saved: " + fileName);
                    savedFiles.add(fileName);
                    saved++;
                    savedThis = true;
                    break;
                } catch (Throwable error) {
                    if (task.isCancelled()) {
                        // 用户取消：整批停下，不换候选、不继续下一张
                        throw new IOException("下载已取消");
                    }
                    // 连 OOM 一起接：转码是全内存操作，大图会撑出 Error 而非 Exception，
                    // 漏接会导致整批图片被判死而不是换下一个候选（同 VideoDownloader 的教训）
                    lastError = describe(error);
                    Log.w(DouyinModule.TAG, "comment image candidate failed: " + url, error);
                } finally {
                    if (temp != null && !temp.delete()) {
                        Log.w(DouyinModule.TAG, "could not delete temporary comment image");
                    }
                    if (prepared != null && prepared != temp && !prepared.delete()) {
                        Log.w(DouyinModule.TAG, "could not delete converted comment image");
                    }
                }
            }
            if (!savedThis) {
                failures.add(lastError);
            }
            task.progressCount(
                    "正在保存评论图片… 已完成 " + saved + "/" + total
                            + (failures.isEmpty() ? "" : "（" + failures.size() + " 张失败）"),
                    index + 1, total);
        }
        if (saved == 0 && !failures.isEmpty()) {
            throw new IOException(failures.get(0));
        }
        return saved;
    }

    /** @return 已保存的 MP3 裸文件名（历史记录用） */
    private static String saveAudio(
            Context context, CommentHook.Media media,
            VideoDownloader.ExternalTask task)
            throws IOException {
        String lastError = null;
        for (String url : media.audioCandidates) {
            File source = null;
            File mp3 = null;
            try {
                VideoDownloader.ensureEnabled();
                source = File.createTempFile(
                        "douyin-comment-audio-", ".tmp", context.getCacheDir());
                VideoDownloader.downloadBinary(url, source, "audio/*");
                mp3 = File.createTempFile(
                        "douyin-comment-mp3-", ".mp3", context.getCacheDir());
                // 语音评论原始是 AAC/MP4 容器，相册和文件管理器普遍不认 ——
                // 转成 MP3 再入库，这是本模块比参考项目强的地方（参考项目直接存原容器）
                AudioTranscoder.toMp3(source, mp3);
                String fileName =
                        "douyin_comment_" + System.currentTimeMillis() + ".mp3";
                publish(context, mp3,
                        fileName,
                        "audio/mpeg",
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        Environment.DIRECTORY_MUSIC + "/" + albumName());
                Log.i(DouyinModule.TAG, "comment audio saved as mp3");
                return fileName;
            } catch (Throwable error) {
                if (task.isCancelled()) {
                    throw new IOException("下载已取消");
                }
                lastError = describe(error);
                Log.w(DouyinModule.TAG, "comment audio candidate failed: " + url, error);
            } finally {
                if (source != null && !source.delete()) {
                    Log.w(DouyinModule.TAG, "could not delete temporary comment audio");
                }
                if (mp3 != null && !mp3.delete()) {
                    Log.w(DouyinModule.TAG, "could not delete temporary comment mp3");
                }
            }
        }
        throw new IOException(lastError == null ? "语音评论下载失败" : lastError);
    }

    /** 保存相册名（App 设置同步到 content_filter 组），与其它下载链路统一。 */
    private static String albumName() {
        return com.zz.douyin.FilterPreferences.readAlbumName(
                com.zz.douyin.HookLog.prefs());
    }

    /**
     * 写入 MediaStore 的通用入口。
     *
     * 不复用 VideoDownloader.publishToMediaStore：那个把 RELATIVE_PATH 钉死在
     * Download 目录，而评论图片要进 Pictures、语音要进 Music。与其改它的签名
     * 牵动视频下载链路，不如复制这一小段并参数化集合与目录 —— 失败面更小。
     */
    private static void publish(
            Context context,
            File source,
            String fileName,
            String mimeType,
            Uri collection,
            String relativePath
    ) throws IOException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            publishScoped(context, source, fileName, mimeType, collection, relativePath);
            return;
        }
        // API 26-28 没有 RELATIVE_PATH，直接写公共目录再扫媒体库（需要宿主有存储权限）。
        // relativePath 形如 Pictures/<相册名>：第一段是公共目录类型，其余是子目录。
        String[] segments = relativePath.split("/", 2);
        File directory = Environment.getExternalStoragePublicDirectory(segments[0]);
        if (segments.length > 1 && !segments[1].isEmpty()) {
            directory = new File(directory, segments[1]);
        }
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new IOException("无法创建 " + relativePath + " 目录");
        }
        File destination = new File(directory, fileName);
        boolean copied = false;
        try (InputStream input = new FileInputStream(source);
                OutputStream output = new FileOutputStream(destination)) {
            copy(input, output);
            copied = true;
        } finally {
            if (!copied && !destination.delete()) {
                Log.w(DouyinModule.TAG, "partial comment media cleanup failed");
            }
        }
        MediaScannerConnection.scanFile(
                context,
                new String[]{destination.getAbsolutePath()},
                new String[]{mimeType},
                null
        );
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private static void publishScoped(
            Context context,
            File source,
            String fileName,
            String mimeType,
            Uri collection,
            String relativePath
    ) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mimeType);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri destination = resolver.insert(collection, values);
        if (destination == null) {
            throw new IOException("无法在 " + relativePath + " 创建文件");
        }
        boolean published = false;
        try {
            try (InputStream input = new FileInputStream(source);
                    OutputStream output = resolver.openOutputStream(destination, "w")) {
                if (output == null) {
                    throw new IOException("无法写入文件");
                }
                copy(input, output);
            }
            VideoDownloader.ensureEnabled();
            values.clear();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(destination, values, null, null) != 1) {
                throw new IOException("无法保存文件");
            }
            published = true;
        } finally {
            if (!published) {
                resolver.delete(destination, null, null);
            }
        }
    }

    private static void copy(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = input.read(buffer)) != -1) {
            output.write(buffer, 0, read);
        }
        output.flush();
    }

    private static String describe(Throwable error) {
        if (error == null) {
            return "未知错误";
        }
        String message = error.getMessage();
        if (message == null || message.isBlank()) {
            return error.getClass().getSimpleName();
        }
        return message;
    }
}
