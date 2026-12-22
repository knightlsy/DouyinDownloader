package com.zz.douyin.hook;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.view.View;
import android.widget.Toast;

import com.zz.douyin.FilterPreferences;

/**
 * 长按面板下载的下载链路落点。
 *
 * <p>分享面板里的「下载」项 2026-12-22 恢复：有些视频没法长按，
 * 只靠长按入口会够不着，分享面板再加一项（{@link ShareFunctionEntry}）。
 *
 * <p>这个类保留下来，是因为长按面板的点击最终走
 * {@link #startDownloadWithAweme(Context, Object)}，它要用这里缓存的 preferences
 * 读过滤设置（{@link FilterPreferences#read(SharedPreferences)}）。
 */
final class SharePanelInjector {

    private static volatile SharedPreferences preferences;

    private SharePanelInjector() {
    }

    /**
     * 只做初始化：记下 preferences 供 {@link #startDownloadWithAweme} 读过滤设置用。
     * 分享面板注入不再装载（{@link #install} 不再往宿主菜单里加任何一项）。
     */
    static void install(DouyinModule module, ClassLoader loader, SharedPreferences prefs) {
        preferences = prefs;
        ShareFunctionEntry.install(module, loader);
        HostMenuInjector.log("分享面板下载入口已装载，长按面板下载链路已就绪");
    }

    /** 分享面板「下载」项被点到：按当前占屏作品走下载链路。 */
    static void startDownload(Context context) {
        startDownloadWithAweme(context, null);
    }

    /**
     * 长按面板的下载入口：面板里带着作品对象，用它现算快照，比「当前占屏作品」准。
     *
     * <p>长按面板可能作用在非当前播放的作品上（比如作品被滑走一半），
     * 这时按屏幕上的当前作品算就会下错东西，所以优先用面板自己带的 Aweme。
     *
     * @param aweme 面板里的作品对象，允许为 null（那就退回按当前占屏作品算）
     * @return true 表示已经交给下载链路；false 表示拿不到页面/没有可下载地址
     */
    static boolean startDownloadWithAweme(Context context, Object aweme) {
        try {
            Activity activity = context == null ? null : HostMenuInjector.activityOf(context);
            if (activity == null) {
                activity = ImmersiveUi.currentActivity();
            }
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
                toast(context, "拿不到当前页面，下载已取消");
                return false;
            }
            final View decor = activity.getWindow().getDecorView();
            FeedContentTracker.Snapshot snapshot = snapshotOf(aweme, decor);
            if (snapshot == null) {
                toast(context, "读不到这个作品的信息");
                return false;
            }
            // 播放地址会过期：点的时候重新取一次
            VideoDownloader.chooseDownload(
                    activity, snapshot, () -> snapshotOf(aweme, decor));
            return true;
        } catch (Throwable error) {
            HostMenuInjector.log("长按面板下载入口失败：" + error);
            return false;
        }
    }

    /** 优先用面板里抓到的作品对象现算快照；没有就退回 FeedContentTracker 的当前作品。 */
    private static FeedContentTracker.Snapshot snapshotOf(Object aweme, View decor) {
        if (aweme != null) {
            try {
                FeedContentTracker.Snapshot snapshot = FeedContentTracker.snapshot(
                        aweme, FilterPreferences.read(preferences));
                if (snapshot != null) {
                    return snapshot;
                }
            } catch (Throwable error) {
                HostMenuInjector.log("长按面板作品快照失败：" + error);
            }
        }
        if (decor == null) {
            return null;
        }
        try {
            return FeedContentTracker.current(decor);
        } catch (Throwable error) {
            HostMenuInjector.log("长按面板读取当前作品失败：" + error);
            return null;
        }
    }

    private static void toast(Context context, String message) {
        if (context == null) {
            return;
        }
        try {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show();
        } catch (RuntimeException ignored) {
            // 个别 ROM 后台弹 Toast 会抛 SecurityException
        }
    }
}
