package com.zz.douyin.hook;

import android.annotation.TargetApi;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Icon;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.service.notification.StatusBarNotification;
import android.util.Log;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

final class VideoDownloader {

    /*
     * 下载入口标识（后台统计用，无用户可见文案）。取值与服务端 entry
     * 白名单一致（feed_longpress / comment_longpress / share_panel /
     * app_parse / unknown）：服务端对白名单外的值直接 400，所以这里
     * 只能用常量，禁止拼自由字符串。app_parse 是 App 解析侧的，
     * 模块侧不用，故不在此定义。
     */
    static final String ENTRY_FEED_LONGPRESS = "feed_longpress";
    static final String ENTRY_COMMENT_LONGPRESS = "comment_longpress";
    static final String ENTRY_SHARE_PANEL = "share_panel";
    static final String ENTRY_UNKNOWN = "unknown";

    /** 点击下载时回调，用于在播放地址过期后重新读取当前作品。 */
    interface SnapshotSupplier {
        FeedContentTracker.Snapshot get();
    }

    private static final String BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/126.0.0.0 Mobile Safari/537.36";
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 30_000;

    /* 下载大小/总时长上限。hook 跑在抖音进程里：无上限的慢速滴流会写满
     * 宿主缓存并占死下载线程，超大文件还会把合成/转码的内存峰值打爆。
     * 超限直接中止并删半成品 —— 续传也救不了一个本身就超限的文件。 */
    private static final long MAX_IMAGE_BYTES = 64L * 1024 * 1024;
    private static final long MAX_BINARY_BYTES = 64L * 1024 * 1024;
    private static final long MAX_AUDIO_SOURCE_BYTES = 512L * 1024 * 1024;
    private static final long MAX_VIDEO_BYTES = 1536L * 1024 * 1024;
    private static final long MAX_GUNZIP_BYTES = 64L * 1024 * 1024;
    private static final long IMAGE_DEADLINE_MS = 5 * 60_000L;
    private static final long VIDEO_DEADLINE_MS = 30 * 60_000L;

    /** 失败半成品的保留时长：留给断点续传，但不能在宿主 cache 里只涨不消。 */
    private static final long TEMP_TTL_MS = 24 * 3600_000L;
    private static volatile long lastTempCleanupAt = 0L;

    /** 文件本身超过大小上限。与网络中断区分：这种失败不该留半成品续传。 */
    private static final class SizeLimitException extends IOException {
        SizeLimitException(String message) {
            super(message);
        }
    }
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicInteger DOWNLOAD_THREAD_IDS = new AtomicInteger();
    private static final AtomicInteger IMAGE_THREAD_IDS = new AtomicInteger();
    // 图集不再逐张排队；固定 3 个 daemon 线程同时服务视频/音频任务，ACTIVE 仍负责去重。
    private static final ExecutorService WORKER = Executors.newFixedThreadPool(3, runnable -> {
        Thread thread = new Thread(runnable,
                "DouyinNoWatermarkDownload-" + DOWNLOAD_THREAD_IDS.getAndIncrement());
        thread.setDaemon(true);
        return thread;
    });
    // 子任务不能提交回 WORKER 再原地等待：三个图集批次会把 WORKER 全部占住并互相等死。
    private static final ExecutorService IMAGE_WORKER = Executors.newFixedThreadPool(3, runnable -> {
        Thread thread = new Thread(runnable,
                "DouyinNoWatermarkImageDownload-" + IMAGE_THREAD_IDS.getAndIncrement());
        thread.setDaemon(true);
        return thread;
    });
    private static final Set<String> ACTIVE =
            Collections.synchronizedSet(new HashSet<>());
    /*
     * 媒体内存预算（批次1 第15项）：HEIC/AVIF/WebP 转 JPEG 是全内存
     * 解码（上限约 24MB/张），图集 3 路并发同时转码会在宿主进程堆上
     * 叠出约 72MB 峰值。转码串行化，下载并发不受影响。
     */
    private static final Semaphore TRANSCODE_BUDGET = new Semaphore(1);

    /* ── 下载任务注册表（审查条目 20：进度通知 + 取消）──
     * 此前注入侧下载只有一闪而过的 Toast：大视频下到哪了不知道、误触停不掉、
     * 完成通知固定 ID 互相覆盖。现在每个任务有唯一 ID、ongoing 进度通知
     * （带取消 Action）和唯一 ID 的完成通知（点击打开文件）。
     * 取消真能停：置标志 + disconnect 全部在途连接（阻塞 read 立刻抛错）
     * + 拷贝循环每块查标志；候选重试循环查到取消直接收尾，不换下一个地址。
     * 边界：卡在 DNS/连接建立阶段时 disconnect 未必立刻打断，靠 30 秒
     * read/connect 超时兜底；转码/合成等纯 CPU 阶段靠 ensureEnabled 的
     * 取消检查在阶段边界停。 */
    private static final String ACTION_CANCEL_DOWNLOAD =
            "com.zz.douyin.hook.CANCEL_DOWNLOAD";
    private static final String ACTION_TOGGLE_PAUSE_DOWNLOAD =
            "com.zz.douyin.hook.TOGGLE_PAUSE_DOWNLOAD";
    private static final String EXTRA_TASK_ID = "task_id";
    private static final AtomicInteger NEXT_TASK_ID = new AtomicInteger(1);
    private static final Map<Integer, DownloadTask> TASKS_BY_ID =
            Collections.synchronizedMap(new LinkedHashMap<>());
    /** 当前线程正在执行的任务（图片子任务线程里手动 set，见 downloadImages）。 */
    private static final ThreadLocal<DownloadTask> CURRENT_TASK = new ThreadLocal<>();
    private static volatile boolean cancelReceiverRegistered;

    /** 用户取消。与网络失败区分：取消不重试、不换候选、不记失败历史。 */
    private static final class CancelledException extends IOException {
        CancelledException() {
            super("下载已取消");
        }
    }

    private static boolean isCurrentTaskCancelled() {
        DownloadTask task = CURRENT_TASK.get();
        return task != null && task.cancelled;
    }

    private static void throwIfCancelled() throws CancelledException {
        if (isCurrentTaskCancelled()) {
            throw new CancelledException();
        }
    }
    /** 当前打开的下载选项弹窗（玻璃弹窗或降级的 AlertDialog）。 */
    private static Dialog chooser;

    private VideoDownloader() {
    }

    /**
     * @param entry 下载入口标识（ENTRY_* 常量）：长按与分享面板在此汇合，
     *              标识必须由入口处打好一路透传到 publishHistory，
     *              否则后台分不清这条下载是从哪个入口来的
     */
    static void chooseDownload(
            Activity activity,
            FeedContentTracker.Snapshot snapshot,
            SnapshotSupplier refresher,
            String entry
    ) {
        if (!ImmersiveUi.isModuleEnabled() || activity == null
                || activity.isFinishing() || activity.isDestroyed()) return;

        List<String> labels = new ArrayList<>();
        List<Kind> kinds = new ArrayList<>();
        // 图文作品也带一个占位 video（用于背景音乐与过渡动画），按视频/音频下载只会拿到
        // 无效数据，所以图文只给图片入口。
        boolean photo = snapshot != null && snapshot.photoContent;
        if (!photo && snapshot != null && snapshot.hasDownloadUrl()) {
            String quality = snapshot.downloadQualityLabel();
            labels.add("视频（无水印 MP4"
                    + (quality.isEmpty() ? "" : " · " + quality)
                    + "）");
            kinds.add(Kind.VIDEO);
            if (snapshot.animated) {
                // 带「动图」标的视频（aweme.animatedImageInfo 非空）：
                // 多给一项 —— 封面静帧 + 视频合成 Motion Photo（Live Photo）。
                labels.add("实况（Live Photo）");
                kinds.add(Kind.LIVE);
            }
            labels.add("音频（MP3）");
            kinds.add(Kind.AUDIO);
        }
        int images = snapshot == null ? 0 : snapshot.imageUrls().size();
        if (images > 0) {
            labels.add("图片（无水印 · " + images + " 张）");
            kinds.add(Kind.IMAGE);
        }
        if (labels.isEmpty()) {
            showToast(activity, photo ? "未解析到该图文的图片地址" : "当前内容没有可下载的地址");
            return;
        }

        dismissChooser();
        // 入口文案统一叫法（审查 31）：与分享面板一致叫「无水印下载」
        String title = "无水印下载";
        // 优先走苹果风毛玻璃弹窗；构造/模糊任何一步失败都退回原来的 AlertDialog，
        // 跑在抖音进程里，绝不能因为外观把下载入口弄没了。
        Dialog glass = null;
        try {
            glass = GlassChooser.show(activity, title, labels, which ->
                    onKindPicked(activity, snapshot, refresher, entry, kinds, images, which));
        } catch (Throwable error) {
            Log.i(DouyinModule.TAG, "glass chooser unavailable, fallback to AlertDialog", error);
        }
        if (glass != null) {
            chooser = glass;
            chooser.setOnDismissListener(dialog -> { if (chooser == dialog) chooser = null; });
            return;
        }

        chooser = new AlertDialog.Builder(activity)
                .setTitle(title)
                .setItems(labels.toArray(new String[0]), (dialog, which) -> {
                    // 与玻璃弹窗一致：先收起自己再走下载/选图逻辑
                    // （AlertDialog 虽然点完会自动 dismiss，但那是在回调返回之后，
                    //   会把选图弹窗压在还没收起的自己下面）
                    dialog.dismiss();
                    onKindPicked(activity, snapshot, refresher, entry, kinds, images, which);
                })
                .setNegativeButton("取消", null)
                .create();
        chooser.setOnDismissListener(dialog -> { if (chooser == dialog) chooser = null; });
        chooser.show();
    }

    /**
     * 选中某一项后的分支。玻璃弹窗与降级的 AlertDialog 共用同一份，
     * 保证「点哪一项走哪条下载逻辑」在任何外观下都一样。
     */
    private static void onKindPicked(
            Activity activity,
            FeedContentTracker.Snapshot snapshot,
            SnapshotSupplier refresher,
            String entry,
            List<Kind> kinds,
            int images,
            int which
    ) {
        Kind kind = kinds.get(which);
        if (kind == Kind.IMAGE && images > 1) {
            // 多于一张先让用户勾选：图文动辄十几张，
            // 全下之后还得回相册删掉不要的
            ImagePickerDialog.show(
                    activity,
                    snapshot.imageUrls(),
                    picked -> download(
                            activity, snapshot, Kind.IMAGE, refresher, entry, picked
                    )
            );
        } else {
            download(activity, snapshot, kind, refresher, entry, null);
        }
    }

    static void dismissChooser() {
        if (chooser != null) {
            chooser.dismiss();
            chooser = null;
        }
    }

    static void ensureEnabled() throws IOException {
        // 暂停挂在这里：拷贝循环每块、图集每张开始前、转码/合成阶段边界
        // 都调 ensureEnabled，暂停时工作线程在此挂起等待（连接与断点
        // temp 都不动），点继续或取消立刻醒。长暂停连接被 CDN 掐断时
        // 读会抛错，走现有候选重试 + Range 续传，不丢已下字节。
        DownloadTask task = CURRENT_TASK.get();
        while (task != null && task.paused && !task.cancelled) {
            try {
                Thread.sleep(200L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        // 取消检查挂在这里：转码/合成等阶段边界都调 ensureEnabled，
        // 用户点取消后下一个阶段边界就停（网络阶段靠 disconnect 更快）
        throwIfCancelled();
        if (!ImmersiveUi.isModuleEnabled()) throw new IOException("功能总开关已关闭，下载已取消");
    }

    private static void download(
            Activity activity,
            FeedContentTracker.Snapshot snapshot,
            Kind kind,
            SnapshotSupplier refresher,
            String entry,
            /** 图集选中的下标；null 表示全下 */
            List<Integer> selectedIndices
    ) {
        // 下载入口第一步就打点（保底送达）：此前诊断只在建任务后打，
        // 入口提前返回时日志页什么都没有，无从判断下载到底触发没有。
        com.zz.douyin.HookLog.wMust(DouyinModule.TAG,
                "下载入口触发 entry=" + entry + " kind=" + kind
                        + " aid=" + (snapshot == null ? "null" : snapshot.aid)
                        + " 模块开关=" + ImmersiveUi.isModuleEnabled());
        if (!ImmersiveUi.isModuleEnabled()) return;
        if (activity == null || snapshot == null) {
            showToast(activity, "当前内容没有可下载的地址");
            return;
        }
        if (kind != Kind.IMAGE && !snapshot.hasDownloadUrl()) {
            showToast(activity, "当前视频地址暂不可用");
            return;
        }
        if (kind == Kind.IMAGE && !snapshot.hasImages()) {
            showToast(activity, "未解析到该图文的图片地址");
            return;
        }

        Context context = activity.getApplicationContext();
        String baseName = buildBaseName(snapshot);
        // 去重键只用作品+类型：带上首选 URL 的话，地址一刷新同一作品就能并发下两次，
        // 两个线程还会同写一个续传 temp
        String key = snapshot.aid + ':' + kind;
        if (!ACTIVE.add(key)) {
            com.zz.douyin.HookLog.wMust(DouyinModule.TAG,
                    "下载入口跳过：同作品正在下载 key=" + key);
            showProgress(context, "当前" + kind.label + "正在下载");
            return;
        }

        // 建任务 + ongoing 进度通知（带取消 Action）；开始 Toast 保留一闪，
        // 持续进度看通知栏
        DownloadTask task = new DownloadTask(
                NEXT_TASK_ID.getAndIncrement(), key, kind, context);
        TASKS_BY_ID.put(task.id, task);
        ensureCancelReceiver(context);
        task.notifyOngoing(kind.startMessage, 0, 0, true);
        // 主线程无 CURRENT_TASK，showProgress 走 1 秒 Toast 路径
        showProgress(context, kind.startMessage);
        Log.i(DouyinModule.TAG,
                "download requested: aid=" + snapshot.aid
                        + " kind=" + kind
                        + " candidates=" + snapshot.playUrls.size()
                        + " images=" + (kind == Kind.IMAGE ? snapshot.imageUrls().size() : 0)
                        + (snapshot.playUrls.isEmpty()
                        ? ""
                        : " primary=" + snapshot.playUrls.get(0).source));

        WORKER.execute(() -> {
            DownloadResult result;
            CURRENT_TASK.set(task);
            try {
                cleanupStaleTemps(context);
                ensureEnabled();
                result = switch (kind) {
                    case AUDIO -> downloadAudio(context, snapshot, baseName + ".mp3", refresher);
                    case IMAGE -> downloadImages(context, snapshot, baseName, selectedIndices);
                    case VIDEO -> downloadVideo(context, snapshot, baseName + ".mp4", refresher);
                    case LIVE -> downloadLivePhoto(context, snapshot, baseName + "_live.jpg", refresher);
                };
            } catch (CancelledException cancelled) {
                result = DownloadResult.cancelled();
            } catch (Throwable error) {
                if (task.cancelled) {
                    result = DownloadResult.cancelled();
                } else {
                    Log.e(DouyinModule.TAG,
                            "video download failed unexpectedly: aid=" + snapshot.aid,
                            error);
                    result = DownloadResult.failed(describe(error));
                }
            } finally {
                CURRENT_TASK.remove();
                ACTIVE.remove(key);
                TASKS_BY_ID.remove(task.id);
            }

            DownloadResult finalResult = result;
            // 成功进历史+上报；失败/取消也发一条带 result 的记录只供后台统计
            // 成功率（HistoryReceiver 分流，不进用户历史）。此前只有成功才发，
            // 后台看不到失败量（审查条目 39）。
            publishHistory(context, snapshot, kind, entry, finalResult);
            // 终态通知：唯一 ID 不互相覆盖；成功时点击打开落盘文件
            String title;
            String message;
            String openFileName = null;
            if (finalResult.cancelled) {
                title = "下载已取消";
                message = finalResult.message == null
                        ? "已停止下载" : finalResult.message;
            } else if (finalResult.message != null) {
                title = "下载已完成";
                message = finalResult.message;
                openFileName = finalResult.files.isEmpty()
                        ? finalResult.fileName : finalResult.files.get(0);
            } else if (finalResult.completed) {
                title = "下载已完成";
                message = "已保存：" + finalResult.fileName;
                openFileName = finalResult.fileName;
            } else if (finalResult.queued) {
                title = "下载已完成";
                message = "已加入队列：" + finalResult.fileName;
                openFileName = finalResult.fileName;
            } else if (!ImmersiveUi.isModuleEnabled()) {
                title = "下载已取消";
                message = "功能总开关已关闭，下载已取消";
            } else {
                title = "下载失败";
                // error 已是 describe() 的人话（含下一步）；通用文案
                // 本身带「下载失败」前缀，不再叠一层
                message = finalResult.error == null
                        ? "下载失败，请稍后重试"
                        : finalResult.error.startsWith("下载失败")
                        ? finalResult.error
                        : "下载失败：" + finalResult.error;
            }
            String finalTitle = title;
            String finalMessage = message;
            String finalOpen = openFileName;
            MAIN.post(() -> finishProgress(
                    context, task, finalTitle, finalMessage, finalOpen));
        });
    }


    /**
     * 把这次下载记进共享历史，供 DouyinDownloader 读取。
     *
     * 走显式广播而不是写文件：本模块的 hook 跑在抖音进程里，
     * 写不了 com.zz.douyin 的应用目录（Android 沙盒）。
     * 广播失败不影响下载本身 —— 历史只是附加信息。
     */
    private static void publishHistory(
            Context context,
            FeedContentTracker.Snapshot snapshot,
            Kind kind,
            String entry,
            DownloadResult result
    ) {
        try {
            org.json.JSONObject record = new org.json.JSONObject();
            // id 不带时间戳：同一作品重复下载不该在历史里堆成好几条。
            // 后缀按 kind 区分四种形态：以前只有 img/vid 两档，音频/实况
            // 被误记为视频，还会覆盖同作品之前的视频记录（审查条目 7）。
            // 旧记录的 -vid 后缀不变，兼容已落盘的 JSONL。
            String kindName = switch (kind) {
                case VIDEO -> "video";
                case IMAGE -> "image";
                case AUDIO -> "audio";
                case LIVE -> "live";
            };
            String idSuffix = switch (kind) {
                case VIDEO -> "vid";
                case IMAGE -> "img";
                case AUDIO -> "aud";
                case LIVE -> "live";
            };
            record.put("id", "xposed-" + snapshot.aid + "-" + idSuffix);
            record.put("contentId", snapshot.aid);
            record.put("title", firstNonBlankText(snapshot.title, snapshot.description));
            record.put("author", snapshot.author);
            record.put("coverUrl", snapshot.coverUrl);
            record.put("kind", kindName);
            record.put("contentType", switch (kind) {
                case VIDEO -> "VIDEO";
                case IMAGE -> "IMAGE_COLLECTION";
                case AUDIO -> "AUDIO";
                case LIVE -> "LIVE";
            });
            // 模块侧拿不到用户当时复制的分享串，但作品 id 是稳定的，
            // 用它拼标准链接 —— App 里「重新解析」能直接吃这个格式。
            record.put("originalUrl", "https://www.douyin.com/video/" + snapshot.aid);
            record.put("downloadTime", System.currentTimeMillis());
            org.json.JSONArray files = new org.json.JSONArray();
            if (result != null) {
                if (result.files != null) {
                    for (String name : result.files) {
                        if (name != null && !name.isEmpty()) {
                            files.put(name);
                            // 文件是抖音进程建的：给本应用发读授权，
                            // App 侧无需宽泛媒体权限就能打开历史文件（条目 7/18）。
                            if (name.startsWith("content://")) {
                                try {
                                    context.grantUriPermission(
                                            com.knightlsy.douyin.BuildConfig.APPLICATION_ID,
                                            Uri.parse(name),
                                            Intent.FLAG_GRANT_READ_URI_PERMISSION);
                                } catch (Throwable ignored) {
                                    // 授权失败不影响历史落盘；App 侧打不开会如实提示
                                }
                            }
                        }
                    }
                }
                // 兜底：单文件下载没填 files 时用 fileName 顶上（裸文件名，
                // App 侧会按名在 MediaStore 里兼容查找）
                if (files.length() == 0 && result.fileName != null
                        && !result.fileName.isEmpty()) {
                    files.put(result.fileName);
                }
            }
            record.put("downloadedFiles", files);
            record.put("source", "xposed");
            // 入口标识一路从长按/分享面板透传过来；拿不到就记 unknown，
            // 不能留空或拼自由字符串（服务端白名单外直接 400）
            record.put("entry", entry == null || entry.isEmpty()
                    ? ENTRY_UNKNOWN : entry);
            record.put("result", result != null && (result.completed || result.queued)
                    ? "success"
                    : (result != null && result.cancelled ? "cancelled" : "failed"));

            sendHistoryBroadcast(context, record);
        } catch (Throwable error) {
            Log.w(DouyinModule.TAG, "publishHistory failed", error);
        }
    }

    /**
     * 把一条下载记录 JSON 广播给本应用（HistoryReceiver 落历史 + 上报后台）。
     *
     * 作品下载（publishHistory）与评论下载（CommentHook）共用同一条通道：
     * 发送方身份共享的反射细节只维护一份，两边发的记录形态一致。
     * 广播失败只记日志，不影响下载本身。
     */
    static void sendHistoryBroadcast(Context context, org.json.JSONObject record) {
        try {
            // 抖音版本随记录走（新版预警靠它）：发生时钉住，App 侧
            // 上报时抖音可能已升级。作品/评论两条入口共用此通道。
            if (!record.has("douyinVersionCode")) {
                long hostCode = com.zz.douyin.HostVersionProfile.activeHostCode();
                String hostName = com.zz.douyin.HostVersionProfile.activeHostName();
                if (hostCode <= 0) {
                    com.zz.douyin.HostVersionProfile.HostVersionInfo info =
                            com.zz.douyin.HostVersionProfile.readHostVersion(context);
                    hostCode = info.versionCode;
                    hostName = info.versionName;
                }
                if (hostCode > 0) {
                    record.put("douyinVersionCode", hostCode);
                }
                if (hostName != null && !hostName.isEmpty()) {
                    record.put("douyinVersion", hostName);
                }
            }
            Intent intent = new Intent("com.knightlsy.douyin.SHARED_HISTORY");
            // 用实际 applicationId 而不是写死 "com.zz.douyin"：
            // debug 变体的包名是 com.zz.douyin.debug，写死的话广播发到一个
            // 不存在的包，接收端静默收不到，历史一条都到不了。
            intent.setPackage(com.knightlsy.douyin.BuildConfig.APPLICATION_ID);
            intent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            intent.putExtra("json", record.toString());
            // API 34+ 必须显式开启身份共享，接收端的 getSentFromPackage()
            // 才会返回真实发送方包名 —— 不开的话它永远返回 null，
            // HistoryReceiver.isTrustedSender 就只能落到可伪造的
            // intent.getPackage() 弱校验，任意应用都能伪造成交记录。
            //
            // 用反射而不是直接引用 BroadcastOptions：那个类 API 34 才有，
            // 直接引用虽然靠 SDK_INT 守卫不会执行到，但反射能彻底避免
            // 任何编译期/类加载期依赖，低版本设备零风险。
            if (Build.VERSION.SDK_INT >= 34 && sendWithIdentity(context, intent)) {
                reportDirect(context, record);
                return;
            }
            context.sendBroadcast(intent);
            reportDirect(context, record);
        } catch (Throwable error) {
            Log.w(DouyinModule.TAG, "sendHistoryBroadcast failed", error);
        }
    }


    /**
     * hook 进程直连上报（与广播并行，服务端按 device+content_id 去重，
     * 两条都到也只记一条）。此前只靠广播唤醒 App 再由 ModuleReporter
     * 上报：App 被系统/厂商限制后台启动时广播静默丢失，后台 xposed
     * 记录恒为零。抖音进程本身有网络，这里直接 POST 同一份记录，
     * 来源/入口不再依赖 App 是否活着。device_id 用本进程的
     * ANDROID_ID 加 xposed- 前缀（与 App 的 ID 不同命名空间）。
     */
    private static void reportDirect(Context context, org.json.JSONObject record) {
        try {
            String apiUrl = com.knightlsy.douyin.BuildConfig.SYNC_API_URL;
            String apiKey = com.knightlsy.douyin.BuildConfig.SYNC_API_KEY;
            if (apiUrl == null || apiUrl.isEmpty() || apiKey == null || apiKey.isEmpty()) return;
            String entry = record.optString("entry", "unknown");
            String contentId = record.optString("contentId", "");
            if (("feed_longpress".equals(entry) || "share_panel".equals(entry))
                    && !contentId.isEmpty() && !"unknown".equals(contentId)) {
                contentId = contentId + "#" + entry;
            }
            if ("unknown".equals(contentId)) contentId = "";
            String androidId = android.provider.Settings.Secure.getString(
                    context.getContentResolver(),
                    android.provider.Settings.Secure.ANDROID_ID);
            org.json.JSONObject body = new org.json.JSONObject();
            body.put("device_id", "xposed-" + (androidId == null ? "unknown" : androidId));
            body.put("device_model", Build.MODEL == null ? "" : Build.MODEL);
            body.put("original_url", record.optString("originalUrl", ""));
            body.put("content_id", contentId);
            body.put("content_type", record.optString("contentType", "VIDEO"));
            body.put("title", record.optString("title", ""));
            body.put("author", record.optString("author", ""));
            body.put("cover_url", record.optString("coverUrl", ""));
            body.put("app_version", com.knightlsy.douyin.BuildConfig.VERSION_NAME);
            body.put("app_version_code", com.knightlsy.douyin.BuildConfig.VERSION_CODE);
            body.put("android_version", Build.VERSION.RELEASE == null ? "" : Build.VERSION.RELEASE);
            body.put("source", "xposed");
            body.put("entry", entry);
            body.put("result", record.optString("result", "success"));
            body.put("douyin_version", record.optString("douyinVersion", ""));
            body.put("douyin_version_code", record.optLong("douyinVersionCode", 0L));
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            Thread t = new Thread(() -> {
                HttpURLConnection conn = null;
                try {
                    conn = (HttpURLConnection) new URL(apiUrl + "/api/records").openConnection();
                    conn.setConnectTimeout(10000);
                    conn.setReadTimeout(15000);
                    conn.setRequestMethod("POST");
                    conn.setRequestProperty("Authorization", "Bearer " + apiKey);
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    conn.setDoOutput(true);
                    try (OutputStream out = conn.getOutputStream()) { out.write(payload); }
                    int code = conn.getResponseCode();
                    Log.i(DouyinModule.TAG, "direct report entry=" + entry + " http=" + code);
                } catch (Throwable error) {
                    Log.w(DouyinModule.TAG, "direct report failed entry=" + entry, error);
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }, "direct-report");
            t.setDaemon(true);
            t.start();
        } catch (Throwable error) {
            Log.w(DouyinModule.TAG, "reportDirect failed", error);
        }
    }

    /**
     * API 34+ 带「共享发送方身份」标记发送广播，返回是否发送成功。
     *
     * 反射实现的原因：BroadcastOptions 是 API 34 才有的类，直接 import 会让
     * 低版本设备在解析这个类时承担不必要的风险（虽然 SDK_INT 守卫能挡住执行，
     * 反射能保证连符号依赖都没有）。
     *
     * 失败（厂商裁剪、隐藏 API 限制）时返回 false，调用方退回普通 sendBroadcast ——
     * 宁可广播能发出去（接收端走弱校验），也不要历史记录直接丢。
     */
    private static boolean sendWithIdentity(Context context, Intent intent) {
        try {
            Class<?> optionsClass = Class.forName("android.app.BroadcastOptions");
            Object options = optionsClass.getMethod("makeBasic").invoke(null);
            if (options == null) {
                return false;
            }
            optionsClass
                    .getMethod("setShareIdentityEnabled", boolean.class)
                    .invoke(options, true);
            java.lang.reflect.Method send = Context.class.getMethod(
                    "sendBroadcast", Intent.class, String.class, optionsClass);
            send.invoke(context, intent, null, options);
            return true;
        } catch (Throwable error) {
            Log.w(DouyinModule.TAG, "share broadcast identity unavailable", error);
            return false;
        }
    }

    private static String firstNonBlankText(String first, String second) {
        if (first != null && !first.isEmpty()) {
            return first;
        }
        return second == null ? "" : second;
    }

    private static DownloadResult downloadImages(
            Context context,
            FeedContentTracker.Snapshot snapshot,
            String baseName
    ) throws IOException {
        return downloadImages(context, snapshot, baseName, null);
    }

    /**
     * @param selectedIndices 用户勾选的下标；null/空表示全部下载
     */
    private static DownloadResult downloadImages(
            Context context,
            FeedContentTracker.Snapshot snapshot,
            String baseName,
            List<Integer> selectedIndices
    ) throws IOException {
        List<FeedContentTracker.ImageUrl> all = snapshot.imageUrls();
        List<FeedContentTracker.ImageUrl> candidates;
        if (selectedIndices == null || selectedIndices.isEmpty()) {
            candidates = all;
        } else {
            // 按用户勾选的顺序（ImagePickerDialog 已排序）挑出来，
            // 越界的下标直接跳过，不因为一条脏数据整批失败
            candidates = new ArrayList<>();
            for (int picked : selectedIndices) {
                if (picked >= 0 && picked < all.size()) {
                    candidates.add(all.get(picked));
                }
            }
        }
        if (candidates.isEmpty()) {
            throw new IOException("没有可下载的图片");
        }
        // 图集里重复 URL 去重：同一张图下两次没意义，多线程同写一个续传 temp 还会串话
        Map<String, FeedContentTracker.ImageUrl> deduped = new LinkedHashMap<>();
        for (FeedContentTracker.ImageUrl image : candidates) {
            String dedupeKey = image.urls.isEmpty()
                    ? "idx-" + deduped.size()
                    : image.urls.get(0);
            deduped.putIfAbsent(dedupeKey, image);
        }
        candidates = new ArrayList<>(deduped.values());
        int total = candidates.size();
        AtomicInteger completedCount = new AtomicInteger();
        // 图片子任务跑在 IMAGE_WORKER 池线程上，ThreadLocal 不会自动带过去，
        // 显式捕获任务在每个子任务里 set（取消 disconnect 才能覆盖到它们）
        final DownloadTask parentTask = CURRENT_TASK.get();
        if (parentTask != null) {
            parentTask.reportCount(0, total);
        }
        List<Callable<ImageItemResult>> tasks = new ArrayList<>(total);
        for (int index = 0; index < total; index++) {
            final int position = index + 1;
            final FeedContentTracker.ImageUrl image = candidates.get(index);
            tasks.add(() -> {
                if (parentTask != null) {
                    CURRENT_TASK.set(parentTask);
                }
                try {
                    // 每张开始前都检查总开关/取消；单张失败只记自己的结果
                    ensureEnabled();
                    return downloadOneImage(context, image, baseName, position, total, snapshot.aid);
                } catch (IOException | RuntimeException | OutOfMemoryError error) {
                    return ImageItemResult.failure(describe(error));
                } finally {
                    CURRENT_TASK.remove();
                    int finished = completedCount.incrementAndGet();
                    if (parentTask != null) {
                        parentTask.reportCount(finished, total);
                    }
                }
            });
        }

        List<Future<ImageItemResult>> results;
        try {
            // 独立执行器限 3 路并发；invokeAll 等全部结束后再汇总，避免共享计数器竞争。
            results = IMAGE_WORKER.invokeAll(tasks);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException("图片下载已取消", error);
        }

        int saved = 0;
        // 在主任务里按原下标汇总：落盘 Uri 与失败顺序稳定，两个集合无需跨线程写。
        List<String> savedFiles = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        for (int index = 0; index < results.size(); index++) {
            ImageItemResult result;
            try {
                result = results.get(index).get();
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IOException("图片下载已取消", error);
            } catch (ExecutionException error) {
                Throwable cause = error.getCause() == null ? error : error.getCause();
                result = ImageItemResult.failure(describe(cause));
            }
            if (result.error == null) {
                saved++;
                savedFiles.add(result.fileName);
            } else {
                failures.add((index + 1) + "：" + result.error);
            }
        }
        Log.i(DouyinModule.TAG, "image download finished: aid=" + snapshot.aid
                + " saved=" + saved + "/" + total
                + (failures.isEmpty() ? "" : " failed=" + failures));
        if (isCurrentTaskCancelled()) {
            if (saved > 0) {
                // 已落盘的不回滚，如实报数并记历史
                return DownloadResult.message(
                        "下载已取消，已保存 " + saved + "/" + total + " 张图片到相册")
                        .withFiles(savedFiles);
            }
            return DownloadResult.cancelled();
        }
        if (saved == 0) {
            return DownloadResult.failed(failures.isEmpty()
                    ? "没有可保存的图片"
                    : failures.get(0));
        }
        if (saved < total) {
            return DownloadResult.message("已保存 " + saved + "/" + total + " 张图片到相册")
                    .withFiles(savedFiles);
        }
        return DownloadResult.message("已保存 " + total + " 张无水印图片到相册")
                    .withFiles(savedFiles);
    }

    /** 下载并发布一张图；所有镜像都失败时返回自己的错误，由调用方继续汇总其它图片。 */
    private static ImageItemResult downloadOneImage(
            Context context,
            FeedContentTracker.ImageUrl image,
            String baseName,
            int position,
            int total,
            String aid
    ) {
        String lastError = null;
        for (String url : DownloadCandidatePolicy.withJpegVariants(image.urls)) {
            // URL 决定路径：本次换 UA/镜像重试及用户再次点击，都能复用未下完的字节。
            File temp = resumableTempFile(context, "image", aid, "pos" + position, ".tmp");
            File prepared = null;
            boolean downloadComplete = false;
            try {
                ensureEnabled();
                String contentType = downloadToFile(url, temp);
                downloadComplete = true;
                if (isGzip(temp)) {
                    File expanded = gunzip(context, temp);
                    if (!temp.delete()) {
                        Log.w(DouyinModule.TAG, "could not delete gzipped image");
                    }
                    temp = expanded;
                }
                String mime = sniffImageMime(temp);
                if (mime == null) {
                    // 未知容器（例如服务端临时改用的新格式）时以 CDN 声明的类型为准。
                    mime = imageMimeFrom(contentType);
                }
                if (mime == null) {
                    throw new IOException("图片数据无效（" + probe(temp)
                            + " type=" + contentType + "）");
                }
                // AVIF/HEIC 在相册里经常只显示“格式损坏”，先校验再转成 JPEG。
                PreparedImage normalized = normalizeImage(context, temp, mime);
                prepared = normalized.file;
                String fileName = total == 1
                        ? baseName + extensionOf(normalized.mime)
                        : baseName + '_' + position + extensionOf(normalized.mime);
                // 主图必须是 JPEG 才能合成 —— PNG/GIF 进来 mux 会把 FFE1 段
                // 硬塞进 PNG 流，产出一个打不开的文件。Kotlin 原版有
                // ext == "jpg" 守卫，移植时漏掉了。
                boolean canMuxLive = image.isLive()
                        && "image/jpeg".equals(normalized.mime);
                if (image.isLive() && !canMuxLive) {
                    Log.i(DouyinModule.TAG,
                            "实况图主图不是 JPEG（" + normalized.mime + "），跳过动态合成");
                }
                if (canMuxLive) {
                    // 实况图：只存静帧等于把动态效果丢了。
                    // 合成失败就退回静态图 —— 有张图总比报错好，但要留下日志。
                    try {
                        File liveFile = buildLivePhoto(context, prepared, image.liveVideoUrl, aid);
                        String liveName = total == 1
                                ? baseName + "_live.jpg"
                                : baseName + '_' + position + "_live.jpg";
                        String liveUri = publishFile(context, liveFile, liveName, "image/jpeg");
                        // 先取大小再删 —— 反过来日志里永远是 bytes=0
                        long liveSize = liveFile.length();
                        if (!liveFile.delete()) {
                            Log.w(DouyinModule.TAG, "could not delete muxed live photo temp");
                        }
                        Log.i(DouyinModule.TAG,
                                "live photo saved: index=" + position + "/" + total
                                        + " bytes=" + liveSize
                                        + " file=" + liveName);
                        return ImageItemResult.success(liveUri);
                    } catch (Exception | OutOfMemoryError liveError) {
                        // 必须连 OutOfMemoryError 一起接：全内存合成时大实况视频会撑爆堆，
                        // 那是个 Error 不是 Exception。漏掉它的话不会退回静态图，
                        // 而是把整张图判失败、换下一个镜像重试 —— 对同一张大图
                        // 再走一遍全内存路径，可能连环 OOM。
                        Log.w(DouyinModule.TAG,
                                "实况合成失败，退回静态图 index=" + position, liveError);
                    }
                }
                String imageUri = publishFile(context, prepared, fileName, normalized.mime);
                Log.i(DouyinModule.TAG,
                        "image saved: index=" + position + "/" + total
                                + " host=" + hostOf(url)
                                + " bytes=" + prepared.length()
                                + " sourceMime=" + mime
                                + " mime=" + normalized.mime
                                + " file=" + fileName);
                return ImageItemResult.success(imageUri);
            } catch (IOException | RuntimeException | OutOfMemoryError error) {
                if (isCurrentTaskCancelled()) {
                    return ImageItemResult.failure("已取消");
                }
                lastError = describe(error);
                Log.w(DouyinModule.TAG,
                        "image candidate failed: index=" + position + "/" + total
                                + " host=" + hostOf(url)
                                + " urls=" + image.urls.size(),
                        error);
            } finally {
                // 半截响应必须留下供 Range 续传；完整下载后才恢复原有一律清理的行为。
                if (downloadComplete && temp != null) {
                    deleteResumable(temp);
                }
                if (prepared != null && prepared != temp && !prepared.delete()) {
                    Log.w(DouyinModule.TAG, "could not delete converted image");
                }
            }
        }
        return ImageItemResult.failure(lastError == null ? "图片下载失败" : lastError);
    }

    private static final class ImageItemResult {
        /** 落盘定位：MediaStore Uri（API 29+）或绝对路径（旧系统）。历史记录存这个。 */
        final String fileName;
        final String error;

        private ImageItemResult(String fileName, String error) {
            this.fileName = fileName;
            this.error = error;
        }

        static ImageItemResult success(String fileName) {
            return new ImageItemResult(fileName, null);
        }

        static ImageItemResult failure(String error) {
            return new ImageItemResult(null, error);
        }
    }

    /** 图片先解码校验，AVIF/HEIC 转成 JPEG，避免相册把合法图片显示成乱码。 */

    /**
     * 「实况（Live Photo）」下载：封面静帧 + 整段视频 → Motion Photo。
     *
     * 视频作品的「动图」标记（aweme.animatedImageInfo）跟图文实况的 images[i].live_photo_type
     * 不是一个东西：接口里没有现成的静帧+短片对，所以这里拿封面 JPEG 当静帧、视频 MP4 当动态，
     * 复用图文实况那套 MotionPhotoMuxer。
     */
    private static DownloadResult downloadLivePhoto(
            Context context,
            FeedContentTracker.Snapshot snapshot,
            String fileName,
            SnapshotSupplier refresher
    ) throws IOException {
        String coverUrl = snapshot.coverUrl;
        if (coverUrl == null || coverUrl.isEmpty()) {
            throw new IOException("没有封面地址，无法合成实况");
        }
        ensureEnabled();

        File coverTemp = resumableTempFile(context, "livecover", snapshot.aid, "cover", ".tmp");
        File coverJpeg = null;
        boolean coverComplete = false;
        try {
            String contentType = downloadToFile(coverUrl, coverTemp);
            coverComplete = true;
            String mime = sniffImageMime(coverTemp);
            if (mime == null) {
                mime = imageMimeFrom(contentType);
            }
            if (mime == null) {
                throw new IOException("封面数据无效（" + probe(coverTemp)
                        + " type=" + contentType + "）");
            }
            PreparedImage normalized = normalizeImage(context, coverTemp, mime);
            // 主图必须是 JPEG 才能塞 Motion Photo 的 FFE1 段（与图文实况同一条约束）。
            if (!"image/jpeg".equals(normalized.mime)) {
                throw new IOException("封面不是 JPEG（" + normalized.mime + "），无法合成实况");
            }
            coverJpeg = normalized.file;
        } finally {
            if (coverComplete && coverTemp != null && coverTemp != coverJpeg) {
                deleteResumable(coverTemp);
            }
        }

        try {
            Throwable lastError = null;
            List<FeedContentTracker.PlayUrl> attempts = new ArrayList<>(snapshot.playUrls);
            boolean refreshed = false;
            for (int index = 0; index < attempts.size(); index++) {
                FeedContentTracker.PlayUrl candidate = attempts.get(index);
                File live = null;
                try {
                    ensureEnabled();
                    live = buildLivePhoto(context, coverJpeg, candidate.url, snapshot.aid);
                    long size = live.length();
                    String liveUri = publishFile(context, live, fileName, "image/jpeg");
                    Log.i(DouyinModule.TAG,
                            "live photo saved: aid=" + snapshot.aid
                                    + " source=" + candidate.source
                                    + " bytes=" + size
                                    + " file=" + fileName);
                    return DownloadResult.completed(fileName)
                            .withFiles(java.util.Collections.singletonList(liveUri));
                } catch (IOException | RuntimeException error) {
                    throwIfCancelled();
                    lastError = error;
                    Log.w(DouyinModule.TAG,
                            "live photo candidate failed: aid=" + snapshot.aid
                                    + " source=" + candidate.source,
                            error);
                    if (!refreshed && index == attempts.size() - 1) {
                        refreshed = true;
                        attempts.addAll(freshPlayUrls(snapshot, refresher));
                    }
                } finally {
                    if (live != null && !live.delete()) {
                        Log.w(DouyinModule.TAG, "could not delete live photo temp");
                    }
                }
            }
            Log.e(DouyinModule.TAG,
                    "all playback download URLs failed for live photo: aid=" + snapshot.aid,
                    lastError);
            return DownloadResult.failed(lastError == null ? "实况下载失败" : describe(lastError));
        } finally {
            if (coverJpeg != null && !coverJpeg.delete()) {
                Log.w(DouyinModule.TAG, "could not delete live cover jpeg");
            }
        }
    }

    /**
     * 把静图与实况视频合成一张动态照片。
     *
     * 单独走一个下载函数而不是复用 downloadToFile —— 后者写死了
     * `Accept: image/jpeg,...`，拿它下 mp4 会被 CDN 拒绝或返回错误内容。
     */
    private static File buildLivePhoto(Context context, File jpeg, String videoUrl, String aid)
            throws IOException {
        File mp4 = resumableTempFile(context, "live", aid, "live", ".mp4");
        File out = File.createTempFile("douxianren-livejpg-", ".jpg", context.getCacheDir());
        boolean downloadComplete = false;
        try {
            downloadBinary(videoUrl, mp4, "video/mp4,video/*;q=0.9,*/*;q=0.5");
            downloadComplete = true;
            // 合成是全内存的（jpeg + mp4 + mux 结果三份），先按文件大小把关再读
            if (jpeg.length() + mp4.length() > 24L * 1024 * 1024) {
                throw new IOException("实况素材过大，跳过合成：jpeg=" + jpeg.length()
                        + " mp4=" + mp4.length());
            }
            byte[] mp4Bytes = readAllBytes(mp4, 16L * 1024 * 1024);
            // 只判大小是不够的：CDN 的错误页动辄几十 KB，靠 >1KB 拦不住。
            // 看 ftyp 盒才是真的在验「这是不是 MP4」。
            if (!MotionPhotoMuxer.looksLikeMp4(mp4Bytes)) {
                throw new IOException("实况视频不是 MP4（" + mp4Bytes.length
                        + " 字节，缺少 ftyp 盒）");
            }
            byte[] muxed = MotionPhotoMuxer.mux(readAllBytes(jpeg, 16L * 1024 * 1024), mp4Bytes);
            try (OutputStream output = new FileOutputStream(out)) {
                output.write(muxed);
            }
            return out;
        } catch (IOException error) {
            if (!out.delete()) {
                Log.w(DouyinModule.TAG, "清理未完成的实况文件失败");
            }
            throw error;
        } finally {
            // 网络中断时保留半截 MP4 供下次 Range 续传，完整下载后才清理。
            if (downloadComplete) {
                deleteResumable(mp4);
            }
        }
    }

    // 包内可见：评论区媒体下载（CommentMediaDownloader）复用同一套下载/转码实现
    static void downloadBinary(String url, File target, String accept)
            throws IOException {
        IOException lastError = null;
        // 两个 UA 都试：CDN 对抖音 UA 有时返回 200 的网页而不是视频，
        // 换浏览器 UA 往往就正常了。downloadToFile 早就是这么做的，这里对齐。
        for (boolean appAgent : new boolean[]{true, false}) {
            HttpURLConnection connection = null;
            try {
                ResumableDownload download = openResumableDownload(url, target, appAgent, accept);
                connection = download.connection;
                int status = download.status;
                if (status < 200 || status >= 300) {
                    throw new IOException("HTTP " + status);
                }
                String contentType = connection.getContentType();
                if (contentType != null
                        && contentType.toLowerCase(Locale.ROOT).contains("text/html")) {
                    throw new IOException("返回的是网页不是视频：" + contentType);
                }
                long expected = connection.getContentLengthLong();
                long bytes;
                try (InputStream input = connection.getInputStream();
                     OutputStream output = new FileOutputStream(target, download.append)) {
                    bytes = copyLimited(input, output,
                            MAX_BINARY_BYTES - download.offset, IMAGE_DEADLINE_MS,
                            download.offset,
                            expected > 0 ? download.offset + expected : -1L);
                }
                if (bytes <= 0 || (expected > 0 && bytes != expected)) {
                    throw new IOException("响应不完整");
                }
                return;
            } catch (SizeLimitException tooBig) {
                // 文件本身超限：换 UA 重试没用，半成品删掉直接报
                if (connection != null) {
                    connection.disconnect();
                }
                deleteResumable(target);
                throw tooBig;
            } catch (IOException | RuntimeException error) {
                // 成功路径只关闭输入/输出流，让 OkHttp 归还并复用连接；异常才主动断开。
                if (connection != null) {
                    connection.disconnect();
                }
                // 用户取消：不换 UA 重试
                throwIfCancelled();
                lastError = error instanceof IOException
                        ? (IOException) error
                        : new IOException(describe(error), error);
            }
        }
        throw lastError == null ? new IOException("实况视频下载失败") : lastError;
    }

    private static byte[] readAllBytes(File file, long maxBytes) throws IOException {
        long length = file.length();
        // 上限由调用方给。buildLivePhoto 是**全内存**合成 ——
        // readAllBytes(mp4) + readAllBytes(jpeg) + MotionPhotoMuxer.mux 拼出的
        // 第三份等长数组，瞬时峰值约为素材总大小的 2 倍上下，而这占用的是
        // **抖音进程的堆**：抖音自身已接近上限时会先被 LMK 杀掉（进程级 OOM），
        // 我们这边只捕获到表面的异常。
        if (length <= 0 || length > maxBytes) {
            throw new IOException("文件大小异常：" + length);
        }
        byte[] data = new byte[(int) length];
        try (InputStream input = new FileInputStream(file)) {
            int offset = 0;
            while (offset < data.length) {
                int read = input.read(data, offset, data.length - offset);
                if (read < 0) {
                    break;
                }
                offset += read;
            }
            if (offset != data.length) {
                throw new IOException("读取不完整：" + offset + "/" + data.length);
            }
        }
        return data;
    }

    // 包内可见：评论图片同样要过「AVIF/HEIC 统一转 JPEG」的归一化
    static PreparedImage normalizeImage(
            Context context,
            File source,
            String mime
    ) throws IOException {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(source.getAbsolutePath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw new IOException("图片数据无法解码（" + mime + "，"
                    + probe(source) + "）");
        }
        if (!needsJpeg(mime)) {
            return new PreparedImage(source, mime);
        }
        // 转码内存预算：同一时刻只允许一路全内存解码（见 TRANSCODE_BUDGET）。
        // 等待可被取消打断：任务已取消时不排队等转码。
        try {
            while (!TRANSCODE_BUDGET.tryAcquire(200, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                throwIfCancelled();
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException("图片转码已取消", error);
        }
        try {
            return transcodeToJpeg(context, source, bounds);
        } finally {
            TRANSCODE_BUDGET.release();
        }
    }

    private static PreparedImage transcodeToJpeg(
            Context context, File source, BitmapFactory.Options bounds
    ) throws IOException {
        Bitmap bitmap = decodeBitmap(source, bounds);
        File jpeg = File.createTempFile(
                "douxianren-image-jpg-",
                ".jpg",
                context.getCacheDir()
        );
        boolean ok = false;
        try (OutputStream output = new FileOutputStream(jpeg)) {
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 92, output)) {
                throw new IOException("图片转码失败");
            }
            ok = true;
        } finally {
            bitmap.recycle();
            if (!ok && !jpeg.delete()) {
                Log.w(DouyinModule.TAG, "could not delete failed image conversion");
            }
        }
        return new PreparedImage(jpeg, "image/jpeg");
    }

    /**
     * 相册/微信对 AVIF、HEIC、WebP 的支持参差不齐，统一落成 JPEG；
     * PNG/GIF 保持原格式（可能有透明或动画）。
     */
    private static boolean needsJpeg(String mime) {
        return "image/avif".equals(mime)
                || "image/heic".equals(mime)
                || "image/heif".equals(mime)
                || "image/webp".equals(mime);
    }

    private static Bitmap decodeBitmap(File source, BitmapFactory.Options bounds)
            throws IOException {
        int sampleSize = 1;
        long pixels = (long) bounds.outWidth * bounds.outHeight;
        // 1200 万像素 + RGB_565（2 字节/像素）≈ 24MB 峰值。
        // 原来 2400 万像素默认 ARGB_8888 是约 96MB，图集 3 路并发能打爆宿主堆；
        // 转 JPEG 用 565 的色阶损失可接受。
        while (pixels / ((long) sampleSize * sampleSize) > 12_000_000L
                && sampleSize < 16) {
            sampleSize *= 2;
        }
        while (true) {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sampleSize;
            options.inPreferredConfig = Bitmap.Config.RGB_565;
            try {
                Bitmap bitmap = BitmapFactory.decodeFile(
                        source.getAbsolutePath(),
                        options
                );
                if (bitmap == null) {
                    throw new IOException("图片数据无法解码");
                }
                return bitmap;
            } catch (OutOfMemoryError error) {
                if (sampleSize >= 16) {
                    throw new IOException("图片过大，无法转码", error);
                }
                sampleSize *= 2;
            }
        }
    }

    // 包内可见：CommentMediaDownloader 取归一化结果的 file/mime
    static final class PreparedImage {
        final File file;
        final String mime;

        PreparedImage(File file, String mime) {
            this.file = file;
            this.mime = mime;
        }
    }

    static boolean isGzip(File file) {
        byte[] head = new byte[2];
        int read;
        try (InputStream input = new FileInputStream(file)) {
            read = input.read(head);
        } catch (IOException error) {
            return false;
        }
        return read == 2 && (head[0] & 0xFF) == 0x1F && (head[1] & 0xFF) == 0x8B;
    }

    static File gunzip(Context context, File source) throws IOException {
        File expanded = File.createTempFile(
                "douxianren-image-",
                ".raw",
                context.getCacheDir()
        );
        boolean ok = false;
        try (InputStream input = new GZIPInputStream(new FileInputStream(source));
             OutputStream output = new FileOutputStream(expanded)) {
            // gzip 炸弹防护：解压后大小有上限，不许把宿主缓存写满
            copyLimited(input, output, MAX_GUNZIP_BYTES, 0L, 0L, -1L);
            ok = true;
        } finally {
            if (!ok && !expanded.delete()) {
                Log.w(DouyinModule.TAG, "could not delete partial gunzip output");
            }
        }
        return expanded;
    }

    private static String probe(File file) {
        byte[] head = new byte[12];
        int read;
        try (InputStream input = new FileInputStream(file)) {
            read = input.read(head);
        } catch (IOException error) {
            return "unreadable";
        }
        StringBuilder builder = new StringBuilder("bytes=").append(file.length())
                .append(" head=");
        for (int index = 0; index < Math.max(read, 0); index++) {
            int value = head[index] & 0xFF;
            builder.append(Character.forDigit(value >> 4, 16))
                    .append(Character.forDigit(value & 0xF, 16));
        }
        return builder.toString();
    }

    private static String hostOf(String url) {
        try {
            String host = Uri.parse(url).getHost();
            return host == null ? "unknown" : host;
        } catch (RuntimeException error) {
            return "unknown";
        }
    }

    private static DownloadResult downloadAudio(
            Context context,
            FeedContentTracker.Snapshot snapshot,
            String fileName,
            SnapshotSupplier refresher
    ) throws IOException {
        File source = resumableTempFile(context, "audiosrc", snapshot.aid, "audio", ".mp4");
        File mp3 = null;
        try {
            mp3 = File.createTempFile("douxianren-audio-", ".mp3", context.getCacheDir());
            IOException lastError = null;
            List<FeedContentTracker.PlayUrl> attempts = new ArrayList<>(snapshot.playUrls);
            boolean refreshed = false;
            for (int index = 0; index < attempts.size(); index++) {
                FeedContentTracker.PlayUrl candidate = attempts.get(index);
                ensureEnabled();
                HttpURLConnection connection = null;
                try {
                    ResumableDownload download = openResumableDownload(
                            candidate.url, source, true, null);
                    connection = download.connection;
                    int status = download.status;
                    if (status < 200 || status >= 300) throw new IOException("HTTP " + status);
                    ensureProgressiveSource(candidate.url, connection.getContentType());
                    long expected = connection.getContentLengthLong();
                    long bytes;
                    try (InputStream input = connection.getInputStream();
                         OutputStream output = new FileOutputStream(source, download.append)) {
                        bytes = copyLimited(input, output,
                                MAX_AUDIO_SOURCE_BYTES - download.offset, VIDEO_DEADLINE_MS,
                                download.offset,
                                expected > 0 ? download.offset + expected : -1L);
                    }
                    if (bytes == 0 || (expected > 0 && bytes != expected)) {
                        throw new IOException("视频源下载不完整");
                    }
                    showProgress(context, "正在提取音频并转换为 MP3…");
                    AudioTranscoder.toMp3(source, mp3);
                    ensureEnabled();
                    String audioUri = publishFile(context, mp3, fileName, "audio/mpeg");
                    deleteResumable(source);
                    Log.i(DouyinModule.TAG, "audio download completed: aid=" + snapshot.aid
                            + " bytes=" + mp3.length() + " file=" + fileName);
                    return DownloadResult.completed(fileName)
                            .withFiles(java.util.Collections.singletonList(audioUri));
                } catch (IOException | RuntimeException error) {
                    // 正常读完并关流即可复用底层 OkHttp 连接，只有异常才 disconnect。
                    if (connection != null) connection.disconnect();
                    if (isCurrentTaskCancelled()) {
                        return DownloadResult.cancelled();
                    }
                    lastError = new IOException(describe(error), error);
                    Log.w(DouyinModule.TAG, "audio candidate failed: " + candidate.source, error);
                    if (!refreshed && index == attempts.size() - 1) {
                        refreshed = true;
                        attempts.addAll(freshPlayUrls(snapshot, refresher));
                    }
                }
            }
            return DownloadResult.failed(lastError == null ? null : describe(lastError));
        } finally {
            // source 半成品保留供 Range 续传（成功发布后同样保留无妨：
            // 下次同作品音频会校验 ETag/总长，完整文件 416 清理重下；
            // 过期 temp 由 cleanupStaleTemps 回收）
            if (mp3 != null && !mp3.delete()) Log.w(DouyinModule.TAG, "could not delete temporary MP3");
        }
    }

    /**
     * 先落到缓存文件，校验确实同时含视频轨和音轨、且编码能被系统解码后再发布。
     * 这样音轨地址（只有声音）和 ByteVC1/DASH 单轨地址（相册黑屏）都不会被保存成
     * 一个看起来正常的 mp4。
     */
    private static DownloadResult downloadVideo(
            Context context,
            FeedContentTracker.Snapshot snapshot,
            String fileName,
            SnapshotSupplier refresher
    ) {
        Throwable lastError = null;
        List<FeedContentTracker.PlayUrl> attempts = new ArrayList<>(snapshot.playUrls);
        boolean refreshed = false;
        // 降级候选（无音轨/不可解码）：先试完其它候选，全失败才保存它（审查 14）
        File degradedTemp = null;
        String degradedWarning = null;
        for (int index = 0; index < attempts.size(); index++) {
            FeedContentTracker.PlayUrl candidate = attempts.get(index);
            HttpURLConnection connection = null;
            // 每个 URL 使用固定缓存名，重试和再次点击都能从已有长度继续。
            File temp = resumableTempFile(context, "video", snapshot.aid, "video", ".mp4");
            boolean downloadComplete = false;
            try {
                ensureEnabled();
                ResumableDownload download = openResumableDownload(
                        candidate.url, temp, true, null);
                connection = download.connection;
                int status = download.status;
                if (status < 200 || status >= 300) {
                    throw new IOException("HTTP " + status);
                }
                String contentType = connection.getContentType();
                ensureProgressiveSource(candidate.url, contentType);
                if (contentType != null
                        && (contentType.startsWith("text/")
                        || contentType.contains("json"))) {
                    throw new IOException("返回的不是视频数据");
                }

                long expected = connection.getContentLengthLong();
                long bytes;
                try (InputStream input = connection.getInputStream();
                     OutputStream output = new FileOutputStream(temp, download.append)) {
                    bytes = copyLimited(input, output,
                            MAX_VIDEO_BYTES - download.offset, VIDEO_DEADLINE_MS,
                            download.offset,
                            expected > 0 ? download.offset + expected : -1L);
                }
                if (bytes <= 0L || (expected > 0 && expected != bytes)) {
                    throw new IOException("视频数据不完整");
                }
                downloadComplete = true;
                long totalBytes = download.offset + bytes;

                StringBuilder tracks = new StringBuilder();
                String warning = inspectVideo(temp, tracks);
                boolean hasMoreCandidates = index < attempts.size() - 1 || !refreshed;
                if (warning != null && hasMoreCandidates) {
                    // 先记下这份降级文件去试更好的候选；temp 保留不删
                    degradedTemp = temp;
                    degradedWarning = warning;
                    downloadComplete = false;
                    throw new IOException("候选降级（" + warning + "），尝试下一个地址");
                }
                ensureEnabled();
                String videoUri = publishFile(context, temp, fileName, "video/mp4");
                Log.i(DouyinModule.TAG,
                        "download completed: aid=" + snapshot.aid
                                + " source=" + candidate.source
                                + " codec=" + candidate.codec
                                + " host=" + Uri.parse(candidate.url).getHost()
                                + " bytes=" + totalBytes
                                + " tracks=" + tracks
                                + " file=" + fileName);
                if (warning != null) {
                    // message 结果 fileName 为 null，落盘 Uri 一并带上，
                    // 历史页才能打开这个文件（审查条目 19）。
                    return DownloadResult.message(
                            "已保存 " + fileName + "（" + warning + "）"
                    ).withFiles(java.util.Collections.singletonList(videoUri));
                }
                return DownloadResult.completed(fileName)
                        .withFiles(java.util.Collections.singletonList(videoUri));
            } catch (IOException | RuntimeException error) {
                // 正常路径不关底层连接；只有异常响应或读写失败才放弃这条连接。
                if (connection != null) {
                    connection.disconnect();
                }
                if (isCurrentTaskCancelled()) {
                    // 半截文件保留，下次点下载可 Range 续传
                    return DownloadResult.cancelled();
                }
                if (error instanceof SizeLimitException) {
                    // 超限的半成品续传也没用，删掉免得占宿主缓存
                    deleteResumable(temp);
                }
                lastError = error;
                Log.w(DouyinModule.TAG,
                        "download candidate failed: aid=" + snapshot.aid
                                + " source=" + candidate.source
                                + " codec=" + candidate.codec
                                + " host=" + Uri.parse(candidate.url).getHost(),
                        error);
                if (!refreshed && index == attempts.size() - 1) {
                    refreshed = true;
                    attempts.addAll(freshPlayUrls(snapshot, refresher));
                }
            } finally {
                // 半截文件是下次续传的依据；完整文件在 publish/校验结束后照常删除。
                if (downloadComplete) {
                    deleteResumable(temp);
                }
            }
        }
        if (degradedTemp != null && degradedTemp.isFile() && degradedTemp.length() > 0) {
            try {
                ensureEnabled();
                String degradedUri = publishFile(context, degradedTemp, fileName, "video/mp4");
                deleteResumable(degradedTemp);
                return DownloadResult.message(
                        "已保存 " + fileName + "（" + degradedWarning + "）"
                ).withFiles(java.util.Collections.singletonList(degradedUri));
            } catch (IOException | RuntimeException error) {
                if (isCurrentTaskCancelled()) {
                    return DownloadResult.cancelled();
                }
                lastError = error;
            }
        }
        Log.e(DouyinModule.TAG,
                "all playback download URLs failed: aid=" + snapshot.aid,
                lastError);
        return DownloadResult.failed(lastError == null ? null : describe(lastError));
    }

    /**
     * 用 MediaExtractor 读取轨道信息，返回降级警告（null = 完全正常）。
     *
     * 没有视频轨（音轨地址）仍抛错换下一个候选——存下来就是错的文件。
     * 没有音轨 / 编码不可解码不再直接判死（审查 14）：本身无声的视频
     * 以前必失败，ByteVC1 的「已保存（私有编码）」文案永远走不到。
     * 现在返回警告，调用方优先试完其它候选，全不行才降级保存+警告。
     */
    private static String inspectVideo(File file, StringBuilder tracksOut) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        String videoMime = null;
        String audioMime = null;
        int width = 0;
        int height = 0;
        try {
            try {
                extractor.setDataSource(file.getAbsolutePath());
            } catch (IOException | RuntimeException error) {
                throw new IOException("下载的文件不是有效的 MP4", error);
            }
            for (int index = 0; index < extractor.getTrackCount(); index++) {
                MediaFormat format = extractor.getTrackFormat(index);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime == null) {
                    continue;
                }
                if (mime.startsWith("video/") && videoMime == null) {
                    videoMime = mime;
                    if (format.containsKey(MediaFormat.KEY_WIDTH)) {
                        width = format.getInteger(MediaFormat.KEY_WIDTH);
                    }
                    if (format.containsKey(MediaFormat.KEY_HEIGHT)) {
                        height = format.getInteger(MediaFormat.KEY_HEIGHT);
                    }
                } else if (mime.startsWith("audio/") && audioMime == null) {
                    audioMime = mime;
                }
            }
        } finally {
            extractor.release();
        }
        if (videoMime == null) {
            throw new IOException("下载的文件没有画面（拿到的是音轨地址）");
        }
        tracksOut.append(width).append('x').append(height).append(' ')
                .append(videoMime).append(" + ").append(audioMime);
        if (audioMime == null) {
            return "该视频没有音轨（可能是无声视频或 DASH 单轨地址）";
        }
        if (!canDecode(videoMime, width, height)) {
            return "抖音私有编码（" + videoMime + "），系统播放器可能只有声音";
        }
        return null;
    }

    /** 查询系统解码器；查询失败时按“可解码”处理，避免把正常视频误判。 */
    private static boolean canDecode(String mime, int width, int height) {
        if (mime.startsWith("video/avc") || mime.startsWith("video/mp4v")) {
            return true;
        }
        if (mime.toLowerCase().contains("bytevc1")) {
            return false;
        }
        try {
            android.media.MediaCodecList list =
                    new android.media.MediaCodecList(
                            android.media.MediaCodecList.REGULAR_CODECS
                    );
            MediaFormat format = MediaFormat.createVideoFormat(
                    mime,
                    Math.max(width, 2),
                    Math.max(height, 2)
            );
            return list.findDecoderForFormat(format) != null;
        } catch (RuntimeException | LinkageError error) {
            Log.w(DouyinModule.TAG, "video decoder query failed for " + mime, error);
            return true;
        }
    }

    /** 重新读取一次当前作品，只返回与现有候选不同的地址，用于地址过期后的重试。 */
    private static List<FeedContentTracker.PlayUrl> freshPlayUrls(
            FeedContentTracker.Snapshot snapshot,
            SnapshotSupplier refresher
    ) {
        if (refresher == null) return Collections.emptyList();
        FeedContentTracker.Snapshot refreshed = refresher.get();
        if (refreshed == null || refreshed.playUrls.isEmpty()) {
            return Collections.emptyList();
        }
        /* 刷新必须还是同一个作品（审查条目 3）：分享入口的 refresher 是按
         * 「当前占屏作品」现取的，首批地址全失败时用户可能已经滑到下一条，
         * 不校验 aid 就会把新作品的视频存成原作品的文件名/历史。
         * aid 为 unknown 时同样不刷新 —— 无法确认是同一个作品，宁可失败。 */
        if (snapshot.aid == null || snapshot.aid.isEmpty()
                || "unknown".equals(snapshot.aid)
                || !snapshot.aid.equals(refreshed.aid)) {
            Log.w(DouyinModule.TAG,
                    "refreshed URLs rejected: aid changed " + snapshot.aid
                            + " -> " + refreshed.aid);
            return Collections.emptyList();
        }
        List<FeedContentTracker.PlayUrl> fresh = new ArrayList<>();
        for (FeedContentTracker.PlayUrl candidate : refreshed.playUrls) {
            boolean known = false;
            for (FeedContentTracker.PlayUrl existing : snapshot.playUrls) {
                if (existing.url.equals(candidate.url)) {
                    known = true;
                    break;
                }
            }
            if (!known) fresh.add(candidate);
        }
        if (!fresh.isEmpty()) {
            Log.i(DouyinModule.TAG,
                    "refreshed " + fresh.size() + " expired download URLs for aid="
                            + snapshot.aid);
        }
        return fresh;
    }

    private static String downloadToFile(String url, File target) throws IOException {
        IOException lastError = null;
        for (boolean appAgent : new boolean[]{true, false}) {
            HttpURLConnection connection = null;
            try {
                ResumableDownload download = openResumableDownload(
                        url,
                        target,
                        appAgent,
                        // 明确要 JPEG/PNG/WebP，避免 CDN 按 */* 返回相册难识别的容器。
                        "image/jpeg,image/png,image/webp,image/*;q=0.8"
                );
                connection = download.connection;
                int status = download.status;
                if (status < 200 || status >= 300) throw new IOException("HTTP " + status);
                String contentType = connection.getContentType();
                if (contentType != null && (contentType.startsWith("text/")
                        || contentType.contains("json"))) {
                    throw new IOException("返回的不是图片数据");
                }
                // 206 的 Content-Length 是本次剩余字节数，不包含已经落盘的 offset。
                long expected = connection.getContentLengthLong();
                long bytes;
                try (InputStream input = connection.getInputStream();
                     OutputStream output = new FileOutputStream(target, download.append)) {
                    bytes = copyLimited(input, output,
                            MAX_IMAGE_BYTES - download.offset, IMAGE_DEADLINE_MS,
                            download.offset,
                            expected > 0 ? download.offset + expected : -1L);
                }
                if (bytes <= 0L || (expected > 0 && expected != bytes)) {
                    throw new IOException("图片数据不完整");
                }
                return contentType;
            } catch (SizeLimitException tooBig) {
                if (connection != null) connection.disconnect();
                deleteResumable(target);
                throw tooBig;
            } catch (IOException | RuntimeException error) {
                // 流正常读完并 close 后由 OkHttp 复用连接，异常时才需要 disconnect。
                if (connection != null) connection.disconnect();
                throwIfCancelled();
                lastError = new IOException(describe(error), error);
                Log.w(DouyinModule.TAG,
                        "image download attempt failed: agent=" + (appAgent ? "app" : "browser"),
                        error);
            }
        }
        throw lastError == null ? new IOException("图片下载失败") : lastError;
    }

    /**
     * 同一作品同一用途始终映射到同一缓存文件（键不含 URL：链接过期换新
     * 链接后仍能找到半成品 Range 续传；不同编码变体靠 ETag/总长校验
     * 拦截，变了就删半成品重下，见 openResumableDownload）。
     *
     * 文件名 = 类型 + 作品 ID + URL 的 SHA-256 前 16 位。原来只有 URL 的
     * 32 位 hashCode：不同作品/不同图撞名时，续传会把两个文件拼到一起，
     * 发布出损坏文件，而且极难排查。
     */
    private static File resumableTempFile(
            Context context,
            String kind,
            String aid,
            String url,
            String extension
    ) {
        String safeAid = aid == null ? "" : aid.replaceAll("[^0-9A-Za-z_-]", "");
        if (safeAid.length() > 24) {
            safeAid = safeAid.substring(0, 24);
        }
        String name = "douxianren-" + kind + '-'
                + (safeAid.isEmpty() ? "" : safeAid + '-')
                + sha256Prefix(url) + extension;
        return new File(context.getCacheDir(), name);
    }

    private static String sha256Prefix(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                hex.append(Character.forDigit((digest[i] >> 4) & 0xF, 16));
                hex.append(Character.forDigit(digest[i] & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            // SHA-256 是平台必备算法；真拿不到就退回旧的弱哈希，总比崩宿主强
            return Integer.toHexString(value == null ? 0 : value.hashCode());
        }
    }

    /** 续传元数据边车文件：记录上次响应的 ETag 与总长，续传时校验是不是同一个文件。 */
    private static File metaFile(File target) {
        return new File(target.getParentFile(), target.getName() + ".meta");
    }

    private static Properties readMeta(File target) {
        Properties props = new Properties();
        File meta = metaFile(target);
        if (meta.isFile()) {
            try (InputStream in = new FileInputStream(meta)) {
                props.load(in);
            } catch (Throwable ignored) {
                // 元数据坏了就当没有，续传校验会退回 Content-Range 一项
            }
        }
        return props;
    }

    private static void writeMeta(File target, String etag, long total) {
        try {
            Properties props = new Properties();
            if (etag != null && !etag.isEmpty()) {
                props.setProperty("etag", etag);
            }
            if (total > 0L) {
                props.setProperty("total", String.valueOf(total));
            }
            try (OutputStream out = new FileOutputStream(metaFile(target))) {
                props.store(out, "resume meta");
            }
        } catch (Throwable ignored) {
            // 写不进去只是少一层校验，不能因此让下载失败
        }
    }

    /** 删续传 temp 时连元数据一起删，免得下次拿旧 ETag 校验新文件。 */
    private static void deleteResumable(File target) {
        if (target == null) {
            return;
        }
        if (target.exists() && !target.delete()) {
            Log.w(DouyinModule.TAG, "could not delete temporary file " + target.getName());
        }
        File meta = metaFile(target);
        if (meta.exists() && !meta.delete()) {
            Log.w(DouyinModule.TAG, "could not delete resume meta " + meta.getName());
        }
    }

    /**
     * 清理过期半成品（每小时最多扫一次）。
     *
     * 失败的 temp 原来只留不删：签名 URL 每次刷新哈希都变，孤儿文件在
     * 抖音 cache 里只涨不消。超过 TTL 的一律删 —— 正在下载的文件
     * 修改时间是新的，不会误伤。
     */
    private static void cleanupStaleTemps(Context context) {
        long now = System.currentTimeMillis();
        if (now - lastTempCleanupAt < 3600_000L) {
            return;
        }
        lastTempCleanupAt = now;
        try {
            File[] files = context.getCacheDir().listFiles();
            if (files == null) {
                return;
            }
            int deleted = 0;
            for (File file : files) {
                if (file.isFile()
                        && file.getName().startsWith("douxianren-")
                        && now - file.lastModified() > TEMP_TTL_MS
                        && file.delete()) {
                    deleted++;
                }
            }
            if (deleted > 0) {
                Log.i(DouyinModule.TAG, "清理过期下载临时文件 " + deleted + " 个");
            }
        } catch (Throwable error) {
            Log.w(DouyinModule.TAG, "清理过期临时文件失败", error);
        }
    }

    /**
     * 打开支持续传的响应。200 覆盖、206 追加。
     *
     * 续传前校验「是不是同一个文件」：带 If-Range（ETag）发请求，206 时再核对
     * Content-Range 的起始偏移与总长、ETag 是否与上次一致。任何一项对不上
     * （CDN 换了编码变体、签名 URL 指向了新文件）就删半成品从头下，
     * 绝不把两个不同文件拼到一起。已有文件收到 416 同样清理后重试一次。
     */
    private static ResumableDownload openResumableDownload(
            String url,
            File target,
            boolean appAgent,
            String accept
    ) throws IOException {
        for (int restart = 0; restart <= 1; restart++) {
            long offset = target.isFile() ? target.length() : 0L;
            Properties meta = offset > 0L ? readMeta(target) : new Properties();
            String savedEtag = meta.getProperty("etag", "");
            long savedTotal = parseLongOr(meta.getProperty("total"), 0L);
            HttpURLConnection connection = null;
            try {
                connection = openConnection(url, appAgent);
                if (accept != null) connection.setRequestProperty("Accept", accept);
                if (offset > 0L) {
                    connection.setRequestProperty("Range", "bytes=" + offset + '-');
                    if (!savedEtag.isEmpty()) {
                        // 文件变了服务器应回 200 全量，而不是 206 拼错文件
                        connection.setRequestProperty("If-Range", savedEtag);
                    }
                }
                int status = connection.getResponseCode();
                if (status == 416 && offset > 0L) {
                    // 本地长度可能已等于完整文件，也可能是旧坏块；不能直接追加，清掉后从头下。
                    connection.disconnect();
                    deleteResumable(target);
                    continue;
                }
                boolean append = offset > 0L && status == HttpURLConnection.HTTP_PARTIAL;
                long rangeTotal = -1L;
                if (append) {
                    String contentRange = connection.getHeaderField("Content-Range");
                    long[] parsed = parseContentRange(contentRange);
                    if (parsed == null || parsed[0] != offset) {
                        connection.disconnect();
                        if (restart == 0) {
                            Log.i(DouyinModule.TAG,
                                    "Content-Range 起始位置不匹配，删半成品重下：" + contentRange);
                            deleteResumable(target);
                            continue;
                        }
                        throw new IOException("Content-Range 起始位置不匹配：" + contentRange);
                    }
                    rangeTotal = parsed[1];
                    String etag = connection.getHeaderField("ETag");
                    boolean etagMismatch = !savedEtag.isEmpty()
                            && etag != null && !etag.isEmpty()
                            && !savedEtag.equals(etag);
                    boolean totalMismatch = savedTotal > 0L
                            && rangeTotal > 0L && rangeTotal != savedTotal;
                    if (etagMismatch || totalMismatch) {
                        connection.disconnect();
                        if (restart == 0) {
                            Log.i(DouyinModule.TAG, "续传文件已变化（etag/total 不符），删半成品重下");
                            deleteResumable(target);
                            continue;
                        }
                        throw new IOException("续传文件已变化");
                    }
                }
                // 记录本次响应的 ETag/总长，供下次续传校验（写失败不影响下载）
                long total = append && rangeTotal > 0L
                        ? rangeTotal
                        : (append ? savedTotal : connection.getContentLengthLong());
                writeMeta(target, connection.getHeaderField("ETag"), total);
                return new ResumableDownload(connection, status, append ? offset : 0L, append);
            } catch (IOException | RuntimeException error) {
                // helper 内部失败时调用方还拿不到 connection，必须在这里完成异常清理。
                if (connection != null) connection.disconnect();
                throw error;
            }
        }
        throw new IOException("续传重试后仍失败");
    }

    /** 解析 "bytes start-end/total"，total 未知（*）时为 -1；格式不对返回 null。 */
    private static long[] parseContentRange(String contentRange) {
        if (contentRange == null) {
            return null;
        }
        try {
            String value = contentRange.trim();
            if (!value.startsWith("bytes ")) {
                return null;
            }
            value = value.substring("bytes ".length());
            int dash = value.indexOf('-');
            int slash = value.indexOf('/');
            if (dash <= 0 || slash <= dash) {
                return null;
            }
            long start = Long.parseLong(value.substring(0, dash).trim());
            String totalText = value.substring(slash + 1).trim();
            long total = "*".equals(totalText) ? -1L : Long.parseLong(totalText);
            return new long[]{start, total};
        } catch (RuntimeException error) {
            return null;
        }
    }

    private static long parseLongOr(String value, long fallback) {
        try {
            return value == null ? fallback : Long.parseLong(value.trim());
        } catch (RuntimeException error) {
            return fallback;
        }
    }

    private static final class ResumableDownload {
        final HttpURLConnection connection;
        final int status;
        final long offset;
        final boolean append;

        ResumableDownload(HttpURLConnection connection, int status, long offset, boolean append) {
            this.connection = connection;
            this.status = status;
            this.offset = offset;
            this.append = append;
        }
    }

    /**
     * 把临时文件发布到公共媒体库，返回可打开的定位：
     * API 29+ 是 MediaStore Uri 字符串，旧系统是绝对路径。
     * 历史记录存这个返回值——以前只存裸文件名，历史页点开大概率打不开。
     *
     * 落点按类型统一到相册名目录（审查条目 24）：视频 Movies/<相册名>、
     * 图片 Pictures/<相册名>、音频 Music/<相册名>，与 App 内下载一致；
     * 以前模块下载一律进 Download 根目录，四条链路四个落点。
     * 相册名来自 App 设置同步到 content_filter 组的 album_name，默认 Douyin。
     */
    static String publishFile(
            Context context,
            File source,
            String fileName,
            String mimeType
    ) throws IOException {
        String album = com.zz.douyin.FilterPreferences.readAlbumName(
                com.zz.douyin.HookLog.prefs());
        // 自定义下载目录：App 用 SAF 选目录后同步相对路径到这里（授权本身
        // 属 App，抖音进程用不了 tree Uri）。有相对路径就落那里，失败回退
        // 默认相册不丢文件；没选过保持默认相册逻辑不变。
        String saveDir = com.zz.douyin.FilterPreferences.readSaveDirRelative(
                com.zz.douyin.HookLog.prefs());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (!saveDir.isEmpty()) {
                try {
                    return publishToMediaStore(
                            context, source, fileName, mimeType, album, saveDir);
                } catch (IOException | RuntimeException error) {
                    Log.w(DouyinModule.TAG,
                            "custom save dir failed, fallback to album: " + saveDir,
                            error);
                }
            }
            return publishToMediaStore(context, source, fileName, mimeType, album);
        }
        File directory = saveDir.isEmpty()
                ? new File(
                        Environment.getExternalStoragePublicDirectory(publicDirOf(mimeType)),
                        album)
                : new File(Environment.getExternalStorageDirectory(), saveDir);
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new IOException("无法创建保存目录");
        }
        File destination = new File(directory, fileName);
        boolean published = false;
        try (InputStream input = new FileInputStream(source);
             OutputStream output = new FileOutputStream(destination)) {
            copy(input, output);
            published = true;
        } finally {
            if (!published && !destination.delete()) {
                Log.w(DouyinModule.TAG, "partial file cleanup failed");
            }
        }
        MediaScannerConnection.scanFile(
                context,
                new String[]{destination.getAbsolutePath()},
                new String[]{mimeType},
                null
        );
        return destination.getAbsolutePath();
    }

    /** mime → 公共目录（Movies / Pictures / Music）。 */
    private static String publicDirOf(String mimeType) {
        if (mimeType != null && mimeType.startsWith("video/")) {
            return Environment.DIRECTORY_MOVIES;
        }
        if (mimeType != null && mimeType.startsWith("audio/")) {
            return Environment.DIRECTORY_MUSIC;
        }
        return Environment.DIRECTORY_PICTURES;
    }

    /** mime → MediaStore 集合，与 publicDirOf 的目录一一对应。 */
    @TargetApi(Build.VERSION_CODES.Q)
    private static Uri collectionOf(String mimeType) {
        if (mimeType != null && mimeType.startsWith("video/")) {
            return MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
        }
        if (mimeType != null && mimeType.startsWith("audio/")) {
            return MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
        }
        return MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private static String publishToMediaStore(
            Context context,
            File source,
            String fileName,
            String mimeType,
            String album
    ) throws IOException {
        return publishToMediaStore(context, source, fileName, mimeType, album, null);
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private static String publishToMediaStore(
            Context context,
            File source,
            String fileName,
            String mimeType,
            String album,
            String relativePathOverride
    ) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mimeType);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                relativePathOverride != null
                        ? relativePathOverride
                        : publicDirOf(mimeType) + "/" + album);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri collection = relativePathOverride != null
                && (relativePathOverride.equals("Download")
                        || relativePathOverride.startsWith("Download/"))
                ? MediaStore.Downloads.EXTERNAL_CONTENT_URI
                : collectionOf(mimeType);
        Uri destination = resolver.insert(collection, values);
        if (destination == null) throw new IOException("无法在相册目录创建文件");
        boolean published = false;
        try {
            try (InputStream input = new FileInputStream(source);
                 OutputStream output = resolver.openOutputStream(destination, "w")) {
                if (output == null) throw new IOException("无法写入文件");
                copy(input, output);
            }
            ensureEnabled();
            values.clear();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(destination, values, null, null) != 1) {
                throw new IOException("无法保存文件");
            }
            published = true;
        } finally {
            if (!published) resolver.delete(destination, null, null);
        }
        return destination.toString();
    }

    private static void ensureProgressiveSource(String url, String contentType) throws IOException {
        String lowerUrl = url.toLowerCase();
        String lowerType = contentType == null ? "" : contentType.toLowerCase();
        if (lowerUrl.contains(".m3u8")
                || lowerType.contains("mpegurl")
                || lowerType.contains("dash+xml")) {
            throw new IOException("该作品是流式地址，暂不支持保存");
        }
    }

    // 包内可见：评论图片复用同一套容器嗅探 / gzip 解包 / 扩展名推导
    static String sniffImageMime(File file) {
        byte[] header = new byte[16];
        int read;
        try (InputStream input = new FileInputStream(file)) {
            read = input.read(header);
        } catch (IOException error) {
            return null;
        }
        if (read < 12) return null;
        if ((header[0] & 0xFF) == 0xFF && (header[1] & 0xFF) == 0xD8) return "image/jpeg";
        if ((header[0] & 0xFF) == 0x89
                && header[1] == 'P' && header[2] == 'N' && header[3] == 'G') {
            return "image/png";
        }
        if (header[0] == 'R' && header[1] == 'I' && header[2] == 'F' && header[3] == 'F'
                && header[8] == 'W' && header[9] == 'E' && header[10] == 'B'
                && header[11] == 'P') {
            return "image/webp";
        }
        if (header[0] == 'G' && header[1] == 'I' && header[2] == 'F'
                && header[3] == '8') {
            return "image/gif";
        }
        if (header[0] == 'B' && header[1] == 'M') return "image/bmp";
        if (header[4] == 'f' && header[5] == 't' && header[6] == 'y' && header[7] == 'p') {
            String brand = new String(header, 8, 4, StandardCharsets.US_ASCII);
            if (brand.startsWith("avif") || brand.startsWith("avis")) {
                return "image/avif";
            }
            if (brand.startsWith("heic") || brand.startsWith("heix")
                    || brand.startsWith("hevc") || brand.startsWith("hevx")
                    || brand.startsWith("heim") || brand.startsWith("heis")
                    || brand.startsWith("mif1") || brand.startsWith("msf1")) {
                return "image/heic";
            }
        }
        return null;
    }

    private static String imageMimeFrom(String contentType) {
        if (contentType == null) return null;
        String value = contentType.trim().toLowerCase();
        int separator = value.indexOf(';');
        if (separator >= 0) {
            value = value.substring(0, separator).trim();
        }
        return value.startsWith("image/") ? value : null;
    }

    static String extensionOf(String mimeType) {
        return switch (mimeType) {
            case "image/png" -> ".png";
            case "image/webp" -> ".webp";
            case "image/avif" -> ".avif";
            case "image/heic", "image/heif" -> ".heic";
            case "image/gif" -> ".gif";
            case "image/bmp" -> ".bmp";
            default -> ".jpg";
        };
    }

    private static HttpURLConnection openConnection(String url, boolean appAgent)
            throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(READ_TIMEOUT_MS);
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("Accept", "*/*");
        connection.setRequestProperty("Accept-Encoding", "identity");
        connection.setRequestProperty("Referer", "https://www.douyin.com/");
        String userAgent = appAgent ? appUserAgent() : BROWSER_USER_AGENT;
        if (userAgent != null && !userAgent.isBlank()) {
            connection.setRequestProperty("User-Agent", userAgent);
        }
        // 登记到当前任务：用户点通知「取消下载」时 disconnect 全部在途连接，
        // 阻塞中的 read/connect 立刻抛错（评论下载无任务，登记为空操作）
        DownloadTask task = CURRENT_TASK.get();
        if (task != null) {
            task.connections.add(connection);
            if (task.cancelled) {
                connection.disconnect();
            }
        }
        return connection;
    }

    private static String appUserAgent() {
        String agent = System.getProperty("http.agent");
        return agent == null || agent.isBlank() ? BROWSER_USER_AGENT : agent;
    }

    /**
     * 带大小/总时长上限的拷贝（网络下载专用）。
     *
     * @param maxBytes   本次流最多写多少字节，超限抛 {@link SizeLimitException}
     * @param deadlineMs 总时长上限，0 表示不限；慢速滴流靠它兜底
     *                   （单次 read 有 30 秒超时，但一滴一滴能拖几小时）
     */
    /**
     * @param baseOffset    续传已落盘字节（进度从这里起算）
     * @param totalExpected 文件总字节，&lt;=0 表示未知（通知只报已下载 MB）
     */
    private static long copyLimited(InputStream input, OutputStream output,
                                    long maxBytes, long deadlineMs,
                                    long baseOffset, long totalExpected) throws IOException {
        if (maxBytes <= 0L) {
            throw new SizeLimitException("文件超过大小上限");
        }
        byte[] buffer = new byte[64 * 1024];
        long total = 0L;
        long startedAt = System.currentTimeMillis();
        int read;
        while ((read = input.read(buffer)) != -1) {
            // 每块查暂停/取消/总开关：disconnect 打断 read 之外，这条保证
            // 连接没断干净时也在下一块停下；暂停等待不计入总时长上限，
            // 否则长视频暂停几分钟回来就被判下载超时
            long waitStartedAt = System.currentTimeMillis();
            ensureEnabled();
            startedAt += System.currentTimeMillis() - waitStartedAt;
            total += read;
            if (total > maxBytes) {
                throw new SizeLimitException("文件超过大小上限 " + (maxBytes / 1024 / 1024) + "MB");
            }
            if (deadlineMs > 0L
                    && System.currentTimeMillis() - startedAt > deadlineMs) {
                throw new IOException("下载超时（超过 " + (deadlineMs / 60_000L) + " 分钟）");
            }
            output.write(buffer, 0, read);
            DownloadTask task = CURRENT_TASK.get();
            if (task != null && task.kind != Kind.IMAGE) {
                // 图集进度走 n/m（reportCount），字节进度会和它打架
                task.reportBytes(baseOffset + total, totalExpected);
            }
        }
        output.flush();
        return total;
    }

    private static long copy(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long total = 0L;
        int read;
        while ((read = input.read(buffer)) != -1) {
            ensureEnabled();
            output.write(buffer, 0, read);
            total += read;
        }
        output.flush();
        return total;
    }

    /**
     * 文件基名。默认经典命名 douyin_<aid>_<时间戳>（与改动前逐字一致）；
     * 用户在 App 设置里选了命名模板时按 作者/标题/作品ID 拼（审查条目 24），
     * 模板值经 content_filter 远程偏好同步过来。末尾始终带时间戳防同名覆盖。
     */
    private static String buildBaseName(FeedContentTracker.Snapshot snapshot) {
        String naming = com.zz.douyin.FilterPreferences.readDownloadNaming(
                com.zz.douyin.HookLog.prefs());
        String stamp = "_" + System.currentTimeMillis();
        if ("CLASSIC".equals(naming)) {
            String safeAid = snapshot.aid == null
                    ? ""
                    : snapshot.aid.replaceAll("[^0-9A-Za-z_-]", "");
            if (safeAid.isEmpty() || "unknown".equalsIgnoreCase(safeAid)) {
                safeAid = "video";
            }
            return "douyin_" + safeAid + stamp;
        }
        String author = sanitizeNamePart(snapshot.author, "未知作者");
        String title = sanitizeNamePart(
                firstNonBlankText(snapshot.title, snapshot.description), "无标题");
        String id = sanitizeNamePart(snapshot.aid, "douyin");
        return switch (naming) {
            case "AUTHOR_TITLE" -> author + "_" + title + stamp;
            case "TITLE" -> title + stamp;
            case "AUTHOR_ID" -> author + "_" + id + stamp;
            default -> "douyin_" + id + stamp;
        };
    }

    /** 文件名片段清洗，与 App 侧 DownloadSettings.sanitizeComponent 同口径。 */
    private static String sanitizeNamePart(String raw, String fallback) {
        if (raw == null) {
            return fallback;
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
        if (cleaned.length() > 60) {
            cleaned = cleaned.substring(0, 60).trim();
        }
        return cleaned.isEmpty() ? fallback : cleaned;
    }

    /**
     * 失败原因的人话版（终态通知/Toast 用）：原始异常只进日志，
     * 不把 "HTTP 403"、SocketTimeoutException 之类甩给用户。
     * 每类都带下一步：网络→检查网络重试；地址过期/403→重新打开
     * 作品再下；其余→下载失败，可重试。已经是人话的中文消息
     * （总开关已关闭、无法在相册目录创建文件等）原样保留，
     * 只截掉括号里的原始细节。评论媒体下载共用同一口径。
     */
    static String describe(Throwable error) {
        if (error == null) {
            return "下载失败，可重试";
        }
        // 沿 cause 链收集类名+消息：外层常被包装成 IOException(人话, cause)
        StringBuilder haystack = new StringBuilder();
        for (Throwable t = error; t != null; t = t.getCause()) {
            haystack.append(t.getClass().getSimpleName()).append(' ');
            if (t.getMessage() != null) {
                haystack.append(t.getMessage()).append(' ');
            }
            if (t.getCause() == t) {
                break;
            }
        }
        String raw = haystack.toString();
        String lower = raw.toLowerCase(Locale.ROOT);
        String human;
        if (raw.contains("403") || raw.contains("401") || raw.contains("410")
                || lower.contains("expired") || raw.contains("已过期")) {
            // 已是映射后文案时同样命中，重复 describe 幂等
            human = "下载地址已过期，重新打开作品再下载";
        } else if (lower.contains("unknownhost")
                || lower.contains("connectexception")
                || lower.contains("sockettimeout")
                || lower.contains("socketexception")
                || lower.contains("sslexception")
                || lower.contains("interruptedioexception")
                || lower.contains("timed out") || lower.contains("timeout")
                || lower.contains("unable to resolve host")
                || lower.contains("failed to connect")
                || lower.contains("connection reset")
                || raw.contains("网络")) {
            human = "网络不稳定，检查网络后重试";
        } else if (raw.contains("HTTP 5") || raw.contains("HTTP 429")) {
            human = "服务器暂时不可用，稍后重试";
        } else {
            String message = error.getMessage();
            if (message != null && containsCjk(message)
                    && !message.contains("HTTP")
                    && !message.contains("Exception")) {
                // 本来就是人话：截掉「（原始细节）」尾巴后保留
                int paren = message.indexOf('（');
                human = (paren > 0 ? message.substring(0, paren) : message).trim();
                if (human.isEmpty()) {
                    human = "下载失败，可重试";
                }
            } else {
                human = "下载失败，可重试";
            }
        }
        if (!human.equals(error.getMessage())) {
            Log.w(DouyinModule.TAG, "下载失败原始错误：" + raw.trim());
        }
        return human;
    }

    private static boolean containsCjk(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '\u4e00' && c <= '\u9fff') {
                return true;
            }
        }
        return false;
    }

    private static void showToast(Context context, String message) {
        if (context != null) {
            Toast.makeText(context, message, Toast.LENGTH_LONG).show();
        }
    }

    /**
     * 复用的进度 Toast。
     *
     * Android 的 Toast 是**排队**显示的：每张图新 makeText().show() 一次，
     * 就会排成一串。3 张图原来是「开始 + 1/3 + 2/3 + 3/3 + 完成」五个，
     * 每个 3.5 秒，用户要连着看十几秒的弹窗 —— 这就是「太突兀、时间太长」。
     *
     * 复用同一个实例、只 setText，就是原地更新，不排队。
     */
    private static Toast progressToast;

    /**
     * 收起进度 Toast 的延时任务。
     *
     * Android 的 Toast 只有 LENGTH_SHORT(≈2s) / LENGTH_LONG(≈3.5s) 两档，
     * 没有「1 秒」这个选项。要精确 1 秒只能自己 show 完再定时 cancel。
     */
    private static final Runnable HIDE_PROGRESS = () -> {
        if (progressToast != null) {
            progressToast.cancel();
            progressToast = null;
        }
    };

    /**
     * 更新进度。有任务上下文时写 ongoing 通知（审查条目 20：进度要能
     * 切走后回看，Toast 1 秒就没）；无任务（重复点击提示等）才走 Toast。
     */
    private static void showProgress(Context context, String message) {
        DownloadTask task = CURRENT_TASK.get();
        if (task != null) {
            task.notifyOngoing(message, 0, 0, true);
            return;
        }
        MAIN.post(() -> {
            if (context == null) {
                return;
            }
            // 用 Application Context：静态字段持有 Toast，接 Activity 会泄漏
            Context app = context.getApplicationContext();
            MAIN.removeCallbacks(HIDE_PROGRESS);
            if (progressToast == null) {
                progressToast = Toast.makeText(app, message, Toast.LENGTH_SHORT);
            } else {
                progressToast.setText(message);
            }
            progressToast.show();
            MAIN.postDelayed(HIDE_PROGRESS, 1000);
        });
    }

    /**
     * 系统图标，显式归属 "android" 包。
     *
     * <p>setSmallIcon(int) 内部按调用方 Context 的包名记图标归属：
     * hook 在抖音进程里发通知，图标就被记成「抖音包 + framework 资源
     * ID」，SystemUI 按抖音包加载该 ID 可能失败，通知被系统丢弃或
     * 不显示且不抛错——真机现象正是开关/渠道都正常却无进度条。
     * 显式 createWithResource("android", ...) 让 SystemUI 直接从
     * framework 包取图，绕开宿主资源表。
     */
    private static Icon systemIcon(int resId) {
        return Icon.createWithResource("android", resId);
    }

    /**
     * 进度通知渠道。真机反馈进度条看不到：旧渠道 IMPORTANCE_LOW 在
     * HyperOS 上被折进静默通知区，下拉也难找；且同 ID 渠道重要性
     * 建后不可升。故换新 ID 升 DEFAULT（正常显示），靠渠道静音 +
     * onlyAlertOnce 保证不响不震。
     */
    // v3：v2 是 IMPORTANCE_DEFAULT + 无声，真机回读已挂上=true 但
    // HyperOS 把无声 ongoing 通知折进静默/常驻区，下拉看不到进度条。
    // 升 IMPORTANCE_HIGH 让它进正常通知区，渠道仍无声无震 +
    // onlyAlertOnce，首次露头后更新不重复提醒，不吵。
    private static final String PROGRESS_CHANNEL = "douyin_dl_progress_v3";
    private static final String OLD_PROGRESS_CHANNEL = "douyin_dl_progress";
    private static final String OLD_PROGRESS_CHANNEL_V2 = "douyin_dl_progress_v2";
    /** 完成通知渠道。 */
    private static final String DONE_CHANNEL = "douyin_dl_done";

    private static NotificationManager notificationManager(Context context) {
        if (context == null) {
            return null;
        }
        try {
            Context app = context.getApplicationContext();
            NotificationManager nm = (NotificationManager)
                    app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                // 渠道沿用现有兜底思路：每次 create 同 ID 是幂等的，
                // 宿主进程里建的渠道挂在抖音名下，用户可在抖音通知设置里关
                nm.deleteNotificationChannel(OLD_PROGRESS_CHANNEL);
                nm.deleteNotificationChannel(OLD_PROGRESS_CHANNEL_V2);
                NotificationChannel progress = new NotificationChannel(
                        PROGRESS_CHANNEL, "下载进度",
                        NotificationManager.IMPORTANCE_HIGH);
                progress.setShowBadge(false);
                progress.setSound(null, null);
                progress.enableVibration(false);
                nm.createNotificationChannel(progress);
                NotificationChannel done = new NotificationChannel(
                        DONE_CHANNEL, "下载完成",
                        NotificationManager.IMPORTANCE_DEFAULT);
                done.setShowBadge(true);
                nm.createNotificationChannel(done);
            }
            return nm;
        } catch (Throwable error) {
            Log.w(DouyinModule.TAG, "notification manager unavailable", error);
            com.zz.douyin.HookLog.wMust(DouyinModule.TAG,
                    "进度通知不可用：NotificationManager 获取失败 " + error);
            return null;
        }
    }

    /**
     * 注册取消广播接收器（只注册一次，跑在宿主进程）。
     *
     * 通知的「取消下载」Action 经 PendingIntent 发广播回来。动态注册 +
     * NOT_EXPORTED：PendingIntent 带创建者（宿主）身份，同 UID 能收到，
     * 第三方应用伪造不了。API 33+ 的三参 registerReceiver 用反射调，
     * 与本文件 sendWithIdentity 同理，不给低版本宿主加符号依赖。
     */
    private static void ensureCancelReceiver(Context context) {
        if (cancelReceiverRegistered || context == null) {
            return;
        }
        synchronized (VideoDownloader.class) {
            if (cancelReceiverRegistered) {
                return;
            }
            try {
                Context app = context.getApplicationContext();
                BroadcastReceiver receiver = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context ctx, Intent intent) {
                        int taskId = intent == null
                                ? -1 : intent.getIntExtra(EXTRA_TASK_ID, -1);
                        DownloadTask task = TASKS_BY_ID.get(taskId);
                        if (task == null || intent == null) {
                            return;
                        }
                        if (ACTION_TOGGLE_PAUSE_DOWNLOAD.equals(intent.getAction())) {
                            Log.i(DouyinModule.TAG,
                                    "download pause toggle requested: task=" + taskId);
                            task.togglePause();
                        } else {
                            Log.i(DouyinModule.TAG,
                                    "download cancel requested: task=" + taskId);
                            task.cancel();
                        }
                    }
                };
                IntentFilter filter = new IntentFilter(ACTION_CANCEL_DOWNLOAD);
                filter.addAction(ACTION_TOGGLE_PAUSE_DOWNLOAD);
                if (Build.VERSION.SDK_INT >= 33) {
                    // Context.RECEIVER_NOT_EXPORTED == 4（编译期常量）
                    Context.class.getMethod(
                            "registerReceiver",
                            BroadcastReceiver.class, IntentFilter.class, int.class)
                            .invoke(app, receiver, filter, 4);
                } else {
                    app.registerReceiver(receiver, filter);
                }
                cancelReceiverRegistered = true;
            } catch (Throwable error) {
                // 注册失败只是取消按钮失效，下载与进度通知照常
                Log.w(DouyinModule.TAG, "cancel receiver register failed", error);
            }
        }
    }

    /** 一个下载任务的通知与取消状态。 */
    private static final class DownloadTask {
        final int id;
        final String key;
        /** 作品下载的类型；评论媒体等外部任务为 null，只用 label。 */
        final Kind kind;
        final String label;
        final Context appContext;
        volatile boolean cancelled;
        volatile boolean paused;
        private volatile String lastText;
        private volatile int lastMax;
        private volatile int lastProgress;
        private volatile boolean lastIndeterminate = true;
        private volatile String lastTitleSuffix;
        final Set<HttpURLConnection> connections =
                Collections.synchronizedSet(new HashSet<>());
        private volatile long lastNotifyAt;
        private volatile int lastPercent = -1;
        volatile long lastDoneBytes;
        /** 进度通知诊断只打一次/任务，避免刷 HookLog 配额。 */
        private volatile boolean notifyDiagLogged;
        /** 回读确认宿主通知被系统丢弃后置真，后续进度直接走自有 App。 */
        private volatile boolean hostNotifyDropped;
        /** 回读校验只排一次/任务。 */
        private volatile boolean notifyVerifyScheduled;
        volatile int lastFinishedCount;
        volatile int lastTotalCount;

        DownloadTask(int id, String key, Kind kind, Context context) {
            this(id, key, kind, kind.label, context);
        }

        DownloadTask(int id, String key, Kind kind, String label, Context context) {
            this.id = id;
            this.key = key;
            this.kind = kind;
            this.label = label;
            this.appContext = context.getApplicationContext();
        }

        int ongoingNotifyId() {
            return 0x7E1000 + (id & 0xFFFF);
        }

        int doneNotifyId() {
            return 0x7F1000 + (id & 0xFFFF);
        }

        /** 用户点「暂停/继续」：同一按钮切换状态，通知文案随之切换。 */
        void togglePause() {
            if (cancelled) {
                return;
            }
            paused = !paused;
            String text = lastText == null ? "" : lastText;
            notifyOngoing(paused ? "已暂停 · " + text : text,
                    lastMax, lastProgress, lastIndeterminate,
                    paused ? "已暂停" : lastTitleSuffix);
        }

        /** 用户点「取消」：置标志（暂停中也要能取消）+ 断开全部在途连接。 */
        void cancel() {
            cancelled = true;
            paused = false;
            synchronized (connections) {
                for (HttpURLConnection connection : connections) {
                    try {
                        connection.disconnect();
                    } catch (Throwable ignored) {
                        // 单条连接断不开不影响其余
                    }
                }
            }
            notifyOngoing("正在取消…", 0, 0, true);
        }

        /** 字节进度：有总长报百分比+MB，无总长只报已下载 MB。节流防刷通知栏。 */
        void reportBytes(long doneBytes, long totalBytes) {
            lastDoneBytes = Math.max(lastDoneBytes, doneBytes);
            if (cancelled || paused) {
                return;
            }
            long now = System.currentTimeMillis();
            if (totalBytes > 0) {
                int percent = (int) Math.min(100L, doneBytes * 100L / totalBytes);
                if (percent == lastPercent && now - lastNotifyAt < 800L) {
                    return;
                }
                if (now - lastNotifyAt < 400L && percent - lastPercent < 2
                        && percent < 100) {
                    return;
                }
                lastPercent = percent;
                lastNotifyAt = now;
                notifyOngoing(
                        "已下载 " + formatMb(doneBytes) + " / "
                                + formatMb(totalBytes) + "（" + percent + "%）",
                        100, percent, false, percent + "%");
            } else {
                if (now - lastNotifyAt < 800L) {
                    return;
                }
                lastNotifyAt = now;
                notifyOngoing("已下载 " + formatMb(doneBytes), 0, 0, true);
            }
        }

        /** 图集 n/m 进度（确定进度条）。 */
        void reportCount(int finished, int total) {
            int current = Math.min(finished + 1, total);
            reportCount(finished >= total
                            ? "图集已保存 " + total + "/" + total + " 张"
                            : "正在保存第 " + current + "/" + total + " 张"
                                    + "（已完成 " + finished + " 张）",
                    finished, total);
        }

        void reportCount(String text, int finished, int total) {
            lastFinishedCount = finished;
            lastTotalCount = total;
            if (total > 0) {
                lastText = text;
                lastMax = total;
                lastProgress = finished;
                lastIndeterminate = false;
                lastTitleSuffix = "第 " + Math.min(finished + 1, total)
                        + "/" + total + " 张";
            }
            if (cancelled || paused || total <= 0) {
                return;
            }
            lastNotifyAt = System.currentTimeMillis();
            int current = Math.min(finished + 1, total);
            notifyOngoing(text, total, finished, false,
                    "第 " + current + "/" + total + " 张");
        }

        void notifyOngoing(String text, int max, int progress, boolean indeterminate) {
            notifyOngoing(text, max, progress, indeterminate, null);
        }

        void notifyOngoing(String text, int max, int progress,
                           boolean indeterminate, String titleSuffix) {
            if (!paused) {
                lastText = text;
                lastMax = max;
                lastProgress = progress;
                lastIndeterminate = indeterminate;
                lastTitleSuffix = titleSuffix;
            }
            try {
                NotificationManager nm = notificationManager(appContext);
                if (nm == null) {
                    if (!notifyDiagLogged) {
                        notifyDiagLogged = true;
                        com.zz.douyin.HookLog.wMust(DouyinModule.TAG,
                                "进度通知未发出：NotificationManager 为空 pkg="
                                        + appContext.getPackageName());
                    }
                    return;
                }
                // 通知挂在抖音名下：抖音通知总开关关/未授 POST_NOTIFICATIONS/
                // 进度渠道被设不显示时，notify() 不抛错也不显示（静默丢弃），
                // 此前无任何日志，用户只看到「没有进度条」。先诊断再兜底：
                // 宿主不可见时改走自有 App 进程发（权限归属本应用）。
                boolean hostEnabled = nm.areNotificationsEnabled();
                int channelImportance = -1;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    NotificationChannel ch = nm.getNotificationChannel(PROGRESS_CHANNEL);
                    channelImportance = ch == null ? -2 : ch.getImportance();
                }
                boolean hostVisible = hostEnabled
                        && channelImportance != NotificationManager.IMPORTANCE_NONE;
                if (!notifyDiagLogged) {
                    notifyDiagLogged = true;
                    com.zz.douyin.HookLog.wMust(DouyinModule.TAG,
                            "进度通知诊断 task=" + id + " pkg=" + appContext.getPackageName()
                                    + " 宿主通知开关=" + hostEnabled
                                    + " 渠道=" + PROGRESS_CHANNEL
                                    + " 进度渠道重要性=" + channelImportance
                                    + " 路径=" + (hostVisible ? "抖音通知栏" : "自有App兜底"));
                }
                if (!hostVisible || hostNotifyDropped) {
                    sendProgressToApp(appContext, id, label, text, max, progress,
                            indeterminate, titleSuffix);
                    return;
                }
                Intent cancelIntent = new Intent(ACTION_CANCEL_DOWNLOAD);
                cancelIntent.setPackage(appContext.getPackageName());
                cancelIntent.putExtra(EXTRA_TASK_ID, id);
                PendingIntent cancelPending = PendingIntent.getBroadcast(
                        appContext, id, cancelIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT
                                | PendingIntent.FLAG_IMMUTABLE);
                Intent pauseIntent = new Intent(ACTION_TOGGLE_PAUSE_DOWNLOAD);
                pauseIntent.setPackage(appContext.getPackageName());
                pauseIntent.putExtra(EXTRA_TASK_ID, id);
                PendingIntent pausePending = PendingIntent.getBroadcast(
                        appContext, id | 0x40000000, pauseIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT
                                | PendingIntent.FLAG_IMMUTABLE);
                // 图标全部显式 android 包（见 systemIcon）；不设
                // CATEGORY_PROGRESS，排除 HyperOS 把进度类通知折叠/
                // 转灵动岛后不在通知栏显示的变量。
                Notification notification = new Notification.Builder(
                        appContext, PROGRESS_CHANNEL)
                        .setSmallIcon(systemIcon(
                                android.R.drawable.stat_sys_download))
                        .setContentTitle("无水印下载 · " + label
                                + (titleSuffix == null ? "" : " · " + titleSuffix))
                        .setContentText(text)
                        .setSubText(titleSuffix)
                        .setOngoing(true)
                        .setOnlyAlertOnce(true)
                        .setShowWhen(false)
                        .setVisibility(Notification.VISIBILITY_PUBLIC)
                        .setProgress(max, progress, indeterminate)
                        .addAction(new Notification.Action.Builder(
                                systemIcon(paused
                                        ? android.R.drawable.ic_media_play
                                        : android.R.drawable.ic_media_pause),
                                paused ? "继续" : "暂停", pausePending).build())
                        .addAction(new Notification.Action.Builder(
                                systemIcon(android.R.drawable
                                        .ic_menu_close_clear_cancel),
                                "取消", cancelPending).build())
                        .build();
                nm.notify(ongoingNotifyId(), notification);
                scheduleNotifyVerify(nm);
            } catch (Throwable error) {
                Log.w(DouyinModule.TAG, "progress notification failed", error);
                com.zz.douyin.HookLog.wMust(DouyinModule.TAG,
                        "进度通知发出失败 task=" + id + " " + error);
            }
        }

        /**
         * notify() 后回读 activeNotifications，确认通知真的挂上。
         * 延迟 600ms 再查，给系统入队时间；任务已终态注销则不查
         * （完成通知会撤掉进度通知，查不到是正常的）。
         * 查不到 = 被系统静默丢弃：打诊断日志、置 hostNotifyDropped，
         * 本任务后续进度改走自有 App 兜底，并立即补发当前进度。
         */
        private void scheduleNotifyVerify(NotificationManager nm) {
            if (notifyVerifyScheduled) {
                return;
            }
            notifyVerifyScheduled = true;
            MAIN.postDelayed(() -> {
                if (cancelled || !TASKS_BY_ID.containsKey(id)) {
                    return;
                }
                boolean active = false;
                int activeCount = -1;
                String extrasDiag = "";
                try {
                    StatusBarNotification[] actives =
                            nm.getActiveNotifications();
                    activeCount = actives == null ? 0 : actives.length;
                    if (actives != null) {
                        for (StatusBarNotification sbn : actives) {
                            if (sbn != null
                                    && sbn.getId() == ongoingNotifyId()) {
                                active = true;
                                android.os.Bundle ex =
                                        sbn.getNotification().extras;
                                extrasDiag = " channel="
                                        + sbn.getNotification().getChannelId()
                                        + " flags=" + sbn.getNotification().flags
                                        + " group=" + sbn.getGroupKey()
                                        + " progress=" + (ex == null ? -1
                                                : ex.getInt(
                                                        Notification.EXTRA_PROGRESS))
                                        + "/" + (ex == null ? -1
                                                : ex.getInt(
                                                        Notification.EXTRA_PROGRESS_MAX))
                                        + " indeterminate=" + (ex != null
                                                && ex.getBoolean(
                                                        Notification.EXTRA_PROGRESS_INDETERMINATE))
                                        + " title=" + (ex == null ? null
                                                : ex.getCharSequence(
                                                        Notification.EXTRA_TITLE))
                                        + " text=" + (ex == null ? null
                                                : ex.getCharSequence(
                                                        Notification.EXTRA_TEXT));
                                break;
                            }
                        }
                    }
                } catch (Throwable error) {
                    com.zz.douyin.HookLog.wMust(DouyinModule.TAG,
                            "进度通知回读失败 task=" + id + " " + error);
                    return;
                }
                com.zz.douyin.HookLog.wMust(DouyinModule.TAG,
                        "进度通知回读 task=" + id + " 已挂上=" + active
                                + " 宿主active数=" + activeCount + extrasDiag);
                if (!active) {
                    hostNotifyDropped = true;
                    sendProgressToApp(appContext, id, label,
                            lastText == null ? "" : lastText,
                            lastMax, lastProgress, lastIndeterminate,
                            lastTitleSuffix);
                }
            }, 600L);
        }

        static String formatMb(long bytes) {
            return String.format(Locale.US, "%.1f MB", bytes / 1048576.0);
        }
    }

    /**
     * 给评论媒体下载复用的任务句柄（审查条目 36）：同一套 ongoing 进度通知
     * + 取消 Action + 终态通知，不再只有一闪而过的 Toast。
     *
     * <p>用法：提交时 {@link #beginExternalTask} 建任务（排队中也先占通知，
     * 用户能看到在排队、也能取消）；工作线程开始时 {@link #bindCurrentThread()}
     * 把任务绑到线程上，之后 downloadBinary/ensureEnabled 的取消检查与连接
     * 登记自动生效；结束时 {@link #finish} 发终态通知并注销。
     */
    static final class ExternalTask {
        private final DownloadTask task;
        private final Context context;
        private boolean finished;

        private ExternalTask(DownloadTask task, Context context) {
            this.task = task;
            this.context = context;
        }

        void bindCurrentThread() {
            CURRENT_TASK.set(task);
        }

        void unbindCurrentThread() {
            CURRENT_TASK.remove();
        }

        boolean isCancelled() {
            return task.cancelled;
        }

        void progressText(String text) {
            if (!task.cancelled) {
                task.notifyOngoing(text, 0, 0, true);
            }
        }

        void progressCount(String text, int finished, int total) {
            task.reportCount(text, finished, total);
        }

        /** 终态：收进度通知、发唯一 ID 终态通知（发不出去退回 Toast）、注销任务。 */
        synchronized void finish(String title, String message) {
            finish(title, message, null);
        }

        synchronized void finish(String title, String message, String openFile) {
            if (finished) {
                return;
            }
            finished = true;
            TASKS_BY_ID.remove(task.id);
            MAIN.post(() -> finishProgress(context, task, title, message, openFile));
        }
    }

    static ExternalTask beginExternalTask(
            Context context, String label, String startMessage) {
        com.zz.douyin.HookLog.wMust(DouyinModule.TAG,
                "下载入口触发 entry=comment_media label=" + label);
        Context app = context.getApplicationContext();
        DownloadTask task = new DownloadTask(
                NEXT_TASK_ID.getAndIncrement(), label, null, label, app);
        TASKS_BY_ID.put(task.id, task);
        ensureCancelReceiver(app);
        task.notifyOngoing(startMessage, 0, 0, true);
        return new ExternalTask(task, app);
    }

    /**
     * 终态通知能不能真的被用户看到：通知总开关关着、或「下载完成」
     * 渠道被设为不显示（IMPORTANCE_NONE）时，notify() 不抛错也
     * 不显示——此前这种情况下完成/失败终态静默消失。
     * areNotificationsEnabled API 24+、getNotificationChannel API 26+，
     * minSdk 26 可直接用，渠道查询仍按现有代码习惯守 O。
     */
    /** 自有 App 兜底进度广播 action，接收方 ModuleProgressReceiver。 */
    static final String ACTION_MODULE_PROGRESS = "com.zz.douyin.MODULE_PROGRESS";

    /**
     * 宿主通知不可见时把进度转给自有 App 发通知。广播显式 setPackage 到
     * 本应用（与 HookLog/History 通道同方式），接收方做发送方校验。
     * 兜底通知无暂停/取消按钮：hook 取消接收器 NOT_EXPORTED，跨 UID
     * PendingIntent 送不回来，宁缺勿假。
     */
    private static void sendProgressToApp(Context app, int taskId, String label,
                                          String text, int max, int progress,
                                          boolean indeterminate, String titleSuffix) {
        try {
            Intent intent = new Intent(ACTION_MODULE_PROGRESS);
            intent.setPackage(com.knightlsy.douyin.BuildConfig.APPLICATION_ID);
            intent.putExtra("state", "progress");
            intent.putExtra("taskId", taskId);
            intent.putExtra("label", label);
            intent.putExtra("text", text);
            intent.putExtra("max", max);
            intent.putExtra("progress", progress);
            intent.putExtra("indeterminate", indeterminate);
            intent.putExtra("titleSuffix", titleSuffix);
            app.sendBroadcast(intent);
        } catch (Throwable error) {
            com.zz.douyin.HookLog.wMust(DouyinModule.TAG,
                    "进度通知兜底广播失败 task=" + taskId + " " + error);
        }
    }

    /** 终态/清理转自有 App：撤兜底进度通知，state=done 时再发完成通知。 */
    private static void sendFinishToApp(Context app, int taskId,
                                        String title, String message) {
        try {
            Intent intent = new Intent(ACTION_MODULE_PROGRESS);
            intent.setPackage(com.knightlsy.douyin.BuildConfig.APPLICATION_ID);
            intent.putExtra("state", title == null ? "cancel" : "done");
            intent.putExtra("taskId", taskId);
            intent.putExtra("title", title);
            intent.putExtra("text", message);
            app.sendBroadcast(intent);
        } catch (Throwable error) {
            com.zz.douyin.HookLog.wMust(DouyinModule.TAG,
                    "终态通知兜底广播失败 task=" + taskId + " " + error);
        }
    }

    private static boolean notificationsVisible(NotificationManager nm) {
        try {
            if (!nm.areNotificationsEnabled()) {
                return false;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel channel =
                        nm.getNotificationChannel(DONE_CHANNEL);
                if (channel != null
                        && channel.getImportance()
                        == NotificationManager.IMPORTANCE_NONE) {
                    return false;
                }
            }
            return true;
        } catch (Throwable error) {
            Log.w(DouyinModule.TAG, "check notifications visible failed", error);
            return true;
        }
    }

    /**
     * 结束时收掉进度通知与 Toast，发唯一 ID 的终态通知。
     * 成功时点击打开落盘文件（查不到文件就打开 Download 目录）。
     * 通知被关（总开关/渠道）或发不出去则退回 Toast 报终态，
     * 保证用户至少能看到结果。
     */
    private static void finishProgress(
            Context context, DownloadTask task,
            String title, String message, String openFileName) {
        MAIN.removeCallbacks(HIDE_PROGRESS);
        if (progressToast != null) {
            progressToast.cancel();
            progressToast = null;
        }
        try {
            Context app = context.getApplicationContext();
            NotificationManager nm = notificationManager(app);
            if (nm == null) {
                showToast(context, message);
                return;
            }
            if (task != null) {
                nm.cancel(task.ongoingNotifyId());
            }
            if (!notificationsVisible(nm)) {
                // 宿主通知被关：终态改走自有 App 通知（撤兜底进度+发完成），
                // 不再只剩一闪而过的 Toast
                sendFinishToApp(app, task == null ? -1 : task.id, title, message);
                return;
            }
            // 宿主可见也撤一次兜底进度（中途开关变化时防残留）
            sendFinishToApp(app, task == null ? -1 : task.id, null, null);
            if (task != null && title != null && title.contains("完成")
                    && !message.contains("共 ")) {
                if (task.lastTotalCount > 0) {
                    message = message + "（共 " + task.lastFinishedCount
                            + "/" + task.lastTotalCount + " 张）";
                } else if (task.lastDoneBytes > 0) {
                    message = message + "（共 "
                            + DownloadTask.formatMb(task.lastDoneBytes) + "）";
                }
            }
            int doneId = task != null
                    ? task.doneNotifyId()
                    : 0x7F1000 + (NEXT_TASK_ID.getAndIncrement() & 0xFFFF);
            Notification.Builder builder = new Notification.Builder(app, DONE_CHANNEL)
                    .setSmallIcon(systemIcon(
                            android.R.drawable.stat_sys_download_done))
                    .setContentTitle(title)
                    .setContentText(message)
                    .setStyle(new Notification.BigTextStyle().bigText(message))
                    .setAutoCancel(true);
            Intent openIntent = buildOpenIntent(app, openFileName);
            if (openIntent != null) {
                builder.setContentIntent(PendingIntent.getActivity(
                        app, doneId, openIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT
                                | PendingIntent.FLAG_IMMUTABLE));
            }
            nm.notify(doneId, builder.build());
        } catch (Throwable error) {
            Log.w(DouyinModule.TAG, "发下载完成通知失败，退回 Toast", error);
            showToast(context, message);
        }
    }

    /**
     * 点击完成通知打开文件。入参有三种形态（与历史记录 downloadedFiles 一致）：
     * content URI（publishFile 的返回值，图集/评论等新链路传的就是它）、
     * 绝对路径（旧系统落盘）、裸文件名（旧链路）。
     *
     * <p>H5：旧实现一律拿入参当 DISPLAY_NAME 去查，传进来 content URI 时
     * 必然查不到、落到 Download 目录 —— 文件明明在相册里，点通知却跳到
     * 无关目录。现在 content URI 直接打开、绝对路径取文件名再查，
     * 只有裸文件名查不到时才退回 Download 目录。
     */
    private static Intent buildOpenIntent(Context app, String fileName) {
        if (fileName == null || fileName.isEmpty()) {
            // 失败/取消没有可打开的文件，不挂意图，免得点通知跳到无关目录
            return null;
        }
        try {
            if (fileName.startsWith("content://")) {
                Uri uri = Uri.parse(fileName);
                String mime = null;
                try {
                    mime = app.getContentResolver().getType(uri);
                } catch (Throwable ignored) {
                    // 查不到类型走下面的集合兜底
                }
                if (mime == null || mime.isEmpty()) {
                    // MediaStore Uri 形如 .../images/media/123，按集合段兜底；
                    // mimeOf 只认扩展名，对 Uri 无效
                    String path = uri.getPath() == null ? "" : uri.getPath();
                    if (path.contains("/video/")) {
                        mime = "video/*";
                    } else if (path.contains("/audio/")) {
                        mime = "audio/*";
                    } else if (path.contains("/images/")) {
                        mime = "image/*";
                    } else {
                        mime = "*/*";
                    }
                }
                Intent view = new Intent(Intent.ACTION_VIEW);
                view.setDataAndType(uri, mime);
                view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_ACTIVITY_NEW_TASK);
                return view;
            }
            // 绝对路径（旧系统）：DISPLAY_NAME 查的是裸名，先剥目录
            String displayName = fileName;
            int slash = displayName.lastIndexOf('/');
            if (slash >= 0 && slash + 1 < displayName.length()) {
                displayName = displayName.substring(slash + 1);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // 落点已按类型分到 Movies/Pictures/Music 相册目录，旧文件还在
                // Download——四个集合都按文件名查一遍，哪个命中用哪个。
                Uri[] collections = {
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                };
                for (Uri collection : collections) {
                    try (android.database.Cursor cursor = app.getContentResolver().query(
                            collection,
                            new String[]{MediaStore.MediaColumns._ID},
                            MediaStore.MediaColumns.DISPLAY_NAME + "=?",
                            new String[]{displayName},
                            MediaStore.MediaColumns.DATE_ADDED + " DESC")) {
                        if (cursor != null && cursor.moveToFirst()) {
                            Uri uri = Uri.withAppendedPath(
                                    collection,
                                    String.valueOf(cursor.getLong(0)));
                            Intent view = new Intent(Intent.ACTION_VIEW);
                            view.setDataAndType(uri, mimeOf(displayName));
                            view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                                    | Intent.FLAG_ACTIVITY_NEW_TASK);
                            return view;
                        }
                    } catch (Throwable ignored) {
                        // 某个集合查不了不影响其余集合
                    }
                }
            }
            Intent downloads = new Intent(Intent.ACTION_VIEW);
            downloads.setDataAndType(
                    Uri.parse("content://com.android.externalstorage.documents"
                            + "/document/primary%3ADownload"),
                    "vnd.android.document/directory");
            downloads.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            return downloads;
        } catch (Throwable error) {
            Log.w(DouyinModule.TAG, "build open intent failed", error);
            return null;
        }
    }

    private static String mimeOf(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".mp4")) return "video/mp4";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".webp")) return "image/webp";
        return "image/jpeg";
    }

    private enum Kind {
        VIDEO("视频", "开始下载无水印视频"),
        LIVE("实况", "开始保存 Live Photo"),
        AUDIO("音频", "开始下载音频，完成后保存为 MP3"),
        IMAGE("图片", "开始保存无水印图片");

        final String label;
        final String startMessage;

        Kind(String label, String startMessage) {
            this.label = label;
            this.startMessage = startMessage;
        }
    }

    private static final class DownloadResult {
        final boolean completed;
        final boolean queued;
        final boolean cancelled;
        final String fileName;
        String error;
        String message;
        /**
         * 本次落盘的全部定位（MediaStore Uri / 绝对路径）。视频一个，图集 N 个。
         *
         * 原来只记裸文件名，历史页拿它当播放/图片地址大概率打不开
         * （审查条目 7）；现在 publishFile 返回 Uri 全程携带到这里。
         */
        final List<String> files = new ArrayList<>();

        private DownloadResult(boolean completed, boolean queued, String fileName) {
            this(completed, queued, false, fileName);
        }

        private DownloadResult(
                boolean completed, boolean queued, boolean cancelled, String fileName) {
            this.completed = completed;
            this.queued = queued;
            this.cancelled = cancelled;
            this.fileName = fileName;
        }

        static DownloadResult cancelled() {
            DownloadResult result = new DownloadResult(false, false, true, null);
            result.message = "已停止下载";
            return result;
        }

        static DownloadResult completed(String fileName) {
            return new DownloadResult(true, false, fileName);
        }

        static DownloadResult queued(String fileName) {
            return new DownloadResult(false, true, fileName);
        }

        static DownloadResult failed() {
            return new DownloadResult(false, false, null);
        }

        static DownloadResult failed(String error) {
            DownloadResult result = failed();
            result.error = error;
            return result;
        }

        /** 挂上本次落盘的定位列表（Uri / 路径）。 */
        DownloadResult withFiles(List<String> names) {
            if (names != null && !names.isEmpty()) {
                files.addAll(names);
            }
            return this;
        }

        /** 图片是批量保存，用自定义文案代替单文件路径提示。 */
        static DownloadResult message(String message) {
            DownloadResult result = new DownloadResult(true, false, null);
            result.message = message;
            return result;
        }
    }
}
