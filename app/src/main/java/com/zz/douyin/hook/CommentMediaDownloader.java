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

/**
 * 评论区媒体的落盘：图片进相册（Pictures），语音转 MP3 进音乐目录（Music）。
 *
 * 网络/转码直接复用 VideoDownloader / AudioTranscoder 的既有实现
 * （双 UA 回退、JPEG 归一化、MediaCodec→MP3），这里只做编排和入库。
 */
final class CommentMediaDownloader {

    /** 下载结束回调（在下载线程触发，UI 操作需自行回主线程）。 */
    interface Callback {
        void onFinish(String message, boolean success);
    }

    private static final ExecutorService WORKER =
            Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "DouyinCommentDownload");
                thread.setDaemon(true);
                return thread;
            });

    private CommentMediaDownloader() {
    }

    static void downloadAsync(
            Context context,
            CommentHook.Media media,
            boolean images,
            Callback done
    ) {
        Context app = context.getApplicationContext();
        WORKER.execute(() -> {
            String message;
            boolean success;
            try {
                if (images) {
                    int saved = saveImages(app, media);
                    success = saved > 0;
                    message = success
                            ? "评论图片已保存到相册（" + saved + " 张）"
                            : "评论图片保存失败";
                } else {
                    saveAudio(app, media);
                    success = true;
                    message = "评论语音已转 MP3，保存在音乐目录";
                }
            } catch (Throwable error) {
                Log.e(DouyinModule.TAG, "comment media download failed", error);
                success = false;
                message = "评论媒体保存失败：" + describe(error);
            }
            try {
                done.onFinish(message, success);
            } catch (RuntimeException ignored) {
                // 回调方异常不影响下载线程
            }
        });
    }

    private static int saveImages(Context context, CommentHook.Media media)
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
                            Environment.DIRECTORY_PICTURES);
                    Log.i(DouyinModule.TAG, "comment image saved: " + fileName);
                    saved++;
                    savedThis = true;
                    break;
                } catch (Throwable error) {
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
        }
        if (saved == 0 && !failures.isEmpty()) {
            throw new IOException(failures.get(0));
        }
        return saved;
    }

    private static void saveAudio(Context context, CommentHook.Media media)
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
                publish(context, mp3,
                        "douyin_comment_" + System.currentTimeMillis() + ".mp3",
                        "audio/mpeg",
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        Environment.DIRECTORY_MUSIC);
                Log.i(DouyinModule.TAG, "comment audio saved as mp3");
                return;
            } catch (Throwable error) {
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
        // API 26-28 没有 RELATIVE_PATH，直接写公共目录再扫媒体库（需要宿主有存储权限）
        File directory = Environment.getExternalStoragePublicDirectory(relativePath);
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
