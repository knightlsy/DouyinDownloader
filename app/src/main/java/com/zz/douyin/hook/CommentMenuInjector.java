package com.zz.douyin.hook;

import android.content.SharedPreferences;

/**
 * 评论区：把「下载评论图片 / 下载评论语音」注入到抖音自己的**评论长按面板**里。
 *
 * <h3>这一版彻底换了方向</h3>
 *
 * <p>前几版都在 View 树里 {@code addView}（自己造 LinearLayout + TextView 往宿主的
 * ConstraintLayout / RecyclerView 里塞），和宿主的排版搏斗，从来没稳定过 —— 分享面板
 * 那边就因为往 ConstraintLayout 插自造 View **真机闪退**过。
 *
 * <p>现在和 {@link ShareFunctionEntry} 一样走**宿主自己的数据链路**：往宿主
 * {@code PanelModel} 的 SparseArray 槽位里加一个「克隆宿主已有项」的实例，
 * 宿主用它的 QUIModule、它的 presenter、它的 ViewHolder 把它画出来。
 * 这里<b>没有任何 View 树操作</b>。
 *
 * <h3>实现</h3>
 *
 * <p>全部在 {@link CommentItemEntry} 里：hook
 * {@code sharer.panelmodel.base.PanelModel.LIZ(int, ChannelModel)} —— 宿主注册面板
 * 子项的唯一入口。只有当参数是 {@code CommentLongPressItemModel} 的实例（评论长按面板
 * 的那一排项）时才动作，分享面板等其它面板一个字节都不受影响。
 *
 * <h3>为什么保留这个类</h3>
 *
 * <p>装载入口仍然从这里走（{@link CommentHook} 调的是 {@code install}），这样
 * 「评论面板注入」在日志里还是同一个位置，同一个开关门控；实现细节搬到
 * {@link CommentItemEntry} 之后这个类只剩一层薄壳。
 */
final class CommentMenuInjector {

    private CommentMenuInjector() {
    }

    /**
     * 装载：任何失败都只记日志，绝不抛。
     *
     * @param prefs 保留参数是为了不改动调用点；下载开关由
     *              {@link CommentHook#commentDownloadEnabled()} 自己读。
     */
    static void install(DouyinModule module, ClassLoader loader, SharedPreferences prefs) {
        try {
            CommentItemEntry.install(module, loader);
        } catch (Throwable error) {
            HostMenuInjector.log("评论面板注入装载失败 ← " + error);
        }
    }
}
