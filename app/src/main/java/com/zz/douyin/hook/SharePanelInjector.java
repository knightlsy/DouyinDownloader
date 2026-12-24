package com.zz.douyin.hook;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.view.View;
import android.widget.Toast;

import com.zz.douyin.FilterPreferences;

/**
 * 长按/分享面板下载的下载链路落点。
 *
 * <p>分享面板里的「下载」项 2026-12-22 恢复：有些视频没法长按，
 * 只靠长按入口会够不着，分享面板再加一项（{@link ShareFunctionEntry}）。
 *
 * <p>这个类保留下来，是因为长按面板的点击最终走
 * {@link #startDownloadWithAweme(Context, Object)}，它要用这里缓存的 preferences
 * 读过滤设置（{@link FilterPreferences#read(SharedPreferences)}）。
 *
 * <h3>作品身份纪律（审查条目 2）</h3>
 *
 * <p>旧实现点击时无条件按「当前占屏作品」下载：分享 Adapter 被个人页、搜索页、
 * 直播间等非 Feed 场景共用时，面板里也出现「无水印下载」，点下去下的是后台
 * Feed 的当前视频。现在两条入口都必须先确认作品身份：
 * <ul>
 *   <li>长按入口只认面板自带的 Aweme 对象，读不到就拒绝，不退回占屏作品；</li>
 *   <li>分享入口注入时绑定当时占屏作品的 aid（{@link #currentWorkAid()}，
 *       确认不了就不注入），点击时 aid 对不上就拒绝（{@link #startDownloadBound}）。</li>
 * </ul>
 */
final class SharePanelInjector {

    private static volatile SharedPreferences preferences;

    private SharePanelInjector() {
    }

    /** 只做初始化：记下 preferences，并装载分享面板注入。 */
    static void install(DouyinModule module, ClassLoader loader, SharedPreferences prefs) {
        preferences = prefs;
        ShareFunctionEntry.install(module, loader);
        // 装载成功走 info（I 级，详细日志才转发）；未装载仍 log（W 级默认可见）。
        if (ShareFunctionEntry.isInstalled()) {
            HostMenuInjector.info("分享面板下载入口已装载，长按面板下载链路已就绪");
        } else {
            HostMenuInjector.log("分享面板下载入口未装载: "
                    + ShareFunctionEntry.installFailure());
        }
    }

    /**
     * 当前占屏作品的 aid，确认不了返回 null。
     *
     * <p>分享注入前的场景判断用：Feed/详情等有占屏作品面板的场景能拿到 aid；
     * 个人页、搜索页、直播间等场景占屏面板不存在或不可见，返回 null，
     * 调用方据此不注入，避免出现点了下错作品的入口。aid 为 unknown
     * （字段漂移）同样算确认不了。
     */
    static String currentWorkAid() {
        FeedContentTracker.Snapshot snapshot = currentSnapshot();
        return snapshot == null ? null : knownAid(snapshot.aid);
    }

    /**
     * 分享面板「下载」项被点到：只下注入时绑定的那个作品。
     *
     * <p>点击时重新读占屏作品并比对 aid：对不上（面板是旧的、作品已切换、
     * 或当前根本不在作品页）直接拒绝并提示，绝不按新占屏作品将错就错。
     * 地址刷新同样走占屏作品，aid 一致性由 VideoDownloader.freshPlayUrls 把关。
     */
    static void startDownloadBound(String expectedAid) {
        Activity activity = null;
        try {
            activity = ImmersiveUi.currentActivity();
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
                HostMenuInjector.log("分享面板下载：拿不到当前页面，下载已取消");
                return;
            }
            // 总开关关闭时补提示（同长按/评论入口的 masterSwitchBlocks）：
            // 此前一路走到 chooseDownload 静默 return，点了毫无反应
            if (CommentHook.masterSwitchBlocks(activity)) {
                return;
            }
            final View decor = activity.getWindow().getDecorView();
            FeedContentTracker.Snapshot snapshot = currentSnapshot(decor);
            if (snapshot == null || expectedAid == null
                    || !expectedAid.equals(knownAid(snapshot.aid))) {
                toast(activity, "作品已切换，下载已取消");
                HostMenuInjector.log("分享面板下载拒绝：绑定 aid=" + expectedAid
                        + "，当前 aid=" + (snapshot == null ? "无" : snapshot.aid));
                return;
            }
            // 入口打标：本方法只被分享面板调用，标识在此定死，
            // 透传到 publishHistory 进后台统计（无用户可见文案）
            VideoDownloader.chooseDownload(
                    activity, snapshot, () -> currentSnapshot(decor),
                    VideoDownloader.ENTRY_SHARE_PANEL);
        } catch (Throwable error) {
            HostMenuInjector.log("分享面板下载入口失败：" + error);
            toast(activity, "下载入口出错，请重试");
        }
    }

    /**
     * 长按面板的下载入口：面板里带着作品对象，用它现算快照。
     *
     * <p>长按面板可能作用在非当前播放的作品上（比如作品被滑走一半），
     * 按屏幕上的当前作品算就会下错东西。所以这里只认面板自带的 Aweme：
     * 对象为空或快照读不到就拒绝，不退回「当前占屏作品」。
     *
     * @param aweme 面板里的作品对象
     * @return true 表示已经交给下载链路；false 表示已拒绝（调用方应吃掉点击，
     *         不要交回宿主模板动作）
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
            FeedContentTracker.Snapshot snapshot = snapshotOf(aweme);
            if (snapshot == null) {
                toast(activity, "读不到这个作品的信息，下载已取消");
                return false;
            }
            // 播放地址会过期：刷新时仍从同一个作品对象现算，不换作品。
            // 入口打标：本方法只被 Feed 长按面板调用，标识在此定死，
            // 透传到 publishHistory 进后台统计（无用户可见文案）
            VideoDownloader.chooseDownload(
                    activity, snapshot, () -> snapshotOf(aweme),
                    VideoDownloader.ENTRY_FEED_LONGPRESS);
            return true;
        } catch (Throwable error) {
            HostMenuInjector.log("长按面板下载入口失败：" + error);
            toast(context, "下载入口出错，请重试");
            return false;
        }
    }

    /** 从作品对象现算快照；对象为空/读不到返回 null，不做任何退回。 */
    private static FeedContentTracker.Snapshot snapshotOf(Object aweme) {
        if (aweme == null) {
            return null;
        }
        try {
            return FeedContentTracker.snapshot(
                    aweme, FilterPreferences.read(preferences));
        } catch (Throwable error) {
            HostMenuInjector.log("面板作品快照失败：" + error);
            return null;
        }
    }

    private static FeedContentTracker.Snapshot currentSnapshot() {
        Activity activity = ImmersiveUi.currentActivity();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return null;
        }
        return currentSnapshot(activity.getWindow().getDecorView());
    }

    private static FeedContentTracker.Snapshot currentSnapshot(View decor) {
        if (decor == null) {
            return null;
        }
        try {
            return FeedContentTracker.current(decor);
        } catch (Throwable error) {
            HostMenuInjector.log("读取当前作品失败：" + error);
            return null;
        }
    }

    /** aid 可用才返回本身；null/空/unknown 一律算确认不了。 */
    private static String knownAid(String aid) {
        return aid == null || aid.isEmpty() || "unknown".equals(aid) ? null : aid;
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
