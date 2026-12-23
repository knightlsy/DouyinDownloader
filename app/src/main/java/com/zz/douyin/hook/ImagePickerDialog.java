package com.zz.douyin.hook;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.util.Log;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 图集下载前的选图对话框（跑在抖音进程里）。
 *
 * ## 为什么要有它
 * 原来点「图片（无水印 · 3 张）」就是全下。图文作品动辄十几张，
 * 用户常常只想要其中两三张，全下之后还得去相册手动删一堆。
 *
 * ## 为什么不用 Compose
 * 这段代码注入在抖音进程里，只带得动 Android framework 的类。
 * Compose 那一整套依赖打进来体积和类冲突都不可接受，
 * 所以界面全部用 View 代码搭，图片也自己下载 —— 不能引 Coil。
 *
 * ## 主题
 * 与无水印下载弹窗同一套 Apple 毛玻璃（GlassStyle）：宿主背景深浅采样、
 * 窗口真模糊/半透明降级、大圆角+高光描边、圆形勾选钮、胶囊按钮。
 * 此前是纯白实底卡片+方形勾选框，浮在深色抖音上很突兀（用户实测）。
 */
final class ImagePickerDialog {

    private static final String TAG = "DouyinImmersive";
    /** 缩略图下载线程。3 个够用，再多抢宿主自己的网络。 */
    /**
     * 缩略图下载池。必须是守护线程：非守护线程会让进程无法退出，
     * 且这些任务捕获了 Activity（ImageAdapter 持有），Activity 销毁后
     * 线程还活着就把宿主的内存一起吊住。
     */
    private static final ExecutorService POOL = Executors.newFixedThreadPool(3, runnable -> {
        Thread thread = new Thread(runnable, "douyin-image-picker");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * 当前打开的选图 Dialog。原来是纯局部变量，谁都不持有 ——
     * 用户在选图时按返回键或切后台，Dialog 窗口没人收（logcat 里 leaked window），
     * Activity 还被 Dialog + 线程池任务引用着，延迟回收。跑在抖音进程里，
     * 这份多余的内存直接吃掉宿主预算。由 ImmersiveUi.onActivityPaused 统一收掉。
     */
    private static volatile Dialog activeDialog;

    /**
     * 缩略图缓存按字节限额（审查条目 47）：此前 LruCache(48) 按条数，
     * 单张降采样后仍约 0.8MB，48 张峰值数十 MB 吃宿主堆。
     * 8MB 够一屏多图集来回滑，又不至于把抖音进程顶爆。
     */
    private static final int CACHE_MAX_BYTES = 8 * 1024 * 1024;
    private static final LruCache<String, Bitmap> CACHE =
            new LruCache<String, Bitmap>(CACHE_MAX_BYTES) {
                @Override
                protected int sizeOf(String key, Bitmap value) {
                    return value.getByteCount();
                }
            };

    /** 在途缩略图 URL 去重：getView 每次勾选重绘都会对未命中格子重复入队。 */
    private static final Set<String> IN_FLIGHT =
            Collections.synchronizedSet(new HashSet<>());

    /** 弹窗代次：关闭后递增，在途任务回来发现代次变了就丢弃，不再塞回缓存。 */
    private static volatile int generation;

    private ImagePickerDialog() {
    }

    interface Callback {
        /**
         * @param indices 选中图片在原列表中的下标，升序
         */
        void onConfirm(List<Integer> indices);
    }

    static void show(
            Activity activity,
            List<FeedContentTracker.ImageUrl> images,
            Callback callback
    ) {
        // isDestroyed 必须一起查：只查 isFinishing 时，已销毁 Activity
        // 上 dialog.show() 抛 BadTokenException，直接崩宿主。
        if (activity == null || activity.isFinishing() || activity.isDestroyed()
                || images == null || images.isEmpty()) {
            return;
        }

        // 密度用 float（审查条目 12）：此前 (int) density 在 2.625 密度机型上
        // 整体缩小约 24%，所有尺寸都偏小一截
        final float density = Math.max(1f, activity.getResources().getDisplayMetrics().density);
        final int screenWidth = activity.getResources().getDisplayMetrics().widthPixels;
        final int screenHeight = activity.getResources().getDisplayMetrics().heightPixels;
        // 面板左右各留 16dp，内边距 18dp，网格 3 列、间距 6dp；
        // 宽度封顶 560dp，横屏/平板上不再全宽拉伸
        final int dialogWidth = Math.min(screenWidth - px(density, 32), px(density, 560));
        final int cellSize = (dialogWidth - px(density, 36) - px(density, 12)) / 3;

        final Set<Integer> selected = new HashSet<>();
        for (int index = 0; index < images.size(); index++) {
            selected.add(index);
        }

        // 先建 Dialog/window 才能采样宿主深浅+挂真模糊，配色与玻璃弹窗同源。
        // 旧 Dialog 还开着先收掉，避免 leaked window 吊住旧 Activity。
        dismissActive();
        Dialog dialog = new Dialog(activity);
        activeDialog = dialog;
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(true);
        Window window = dialog.getWindow();
        if (window == null) {
            if (activeDialog == dialog) {
                activeDialog = null;
            }
            return;
        }
        final GlassStyle.Palette palette = GlassStyle.prepareWindow(activity, window, density);
        final int contentColor = palette.title;
        final int secondaryColor = palette.secondary;
        final int accentColor = palette.accent;

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(px(density, 18), px(density, 20), px(density, 18), px(density, 18));
        root.setBackground(GlassStyle.panelBackground(palette, density, GlassStyle.RADIUS_DP));
        root.setOnClickListener(v -> { });

        // 标题行：标题 + 全选胶囊。原来全选/取消/下载三键挤底部一行，
        // 「下载 128 张」+大字体+小屏必然互相挤压截断，挪上来后底部只剩两键。
        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(activity);
        title.setText("选择要下载的图片");
        title.setMaxLines(1);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setTextSize(17f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setTextColor(contentColor);
        header.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final TextView toggleAll = new TextView(activity);
        toggleAll.setTextSize(13.5f);
        toggleAll.setTextColor(contentColor);
        toggleAll.setBackground(GlassStyle.capsule(density, palette.chip, palette.chipStroke, 999));
        // 44dp（布局审查 L5）：全选挪标题行后曾降到 36dp，低于自家触控标准；
        // 网格高度预留同步 250->258dp（见下 gridHeight）
        toggleAll.setMinHeight(px(density, 44));
        toggleAll.setMaxLines(1);
        toggleAll.setEllipsize(TextUtils.TruncateAt.END);
        toggleAll.setGravity(Gravity.CENTER);
        toggleAll.setPadding(px(density, 14), px(density, 8), px(density, 14), px(density, 8));
        header.addView(toggleAll);
        root.addView(header);

        final TextView summary = new TextView(activity);
        summary.setTextSize(12.5f);
        summary.setPadding(0, px(density, 4), 0, px(density, 14));
        summary.setTextColor(secondaryColor);
        root.addView(summary);

        GridView grid = new GridView(activity);
        grid.setNumColumns(3);
        grid.setHorizontalSpacing(px(density, 6));
        grid.setVerticalSpacing(px(density, 6));
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        // GridView 在 Dialog 里没有父约束时高度会是 0，必须自己算：
        // 每行 cellSize，最多露 4 行，再多就滚动；同时按屏高封顶
        // （横屏时 4 行会把标题和底部按钮顶出屏幕），至少露 1 行
        int rows = (images.size() + 2) / 3;
        int maxRowsByHeight = Math.max(1,
                (int) (screenHeight * 0.55f) / Math.max(1, cellSize + px(density, 6)));
        int visibleRows = Math.min(Math.min(rows, 4), maxRowsByHeight);
        // 横屏/小高屏封顶：标题+底部按钮约占 230dp，网格再高就把按钮顶出屏；
        // 封顶后网格自己滚动，至少露 80dp
        int gridHeight = Math.min(
                visibleRows * cellSize + Math.max(0, visibleRows - 1) * px(density, 6),
                Math.max(px(density, 80), screenHeight - px(density, 258)));
        grid.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, gridHeight));

        /*
         * 点击格子时要刷新「已选 N / M 张」和「下载 N 张」这两个文案，
         * 但 refresh 依赖 adapter、adapter 又依赖 refresh —— 前向引用。
         * 用一个单元素数组打破：adapter 拿到的是「延迟解引用」的回调。
         *
         * 上一版这里偷懒传了 grid.invalidateViews()，只重绘网格不改文字，
         * 于是勾掉两张之后按钮还写着「下载 3 张」，看起来像没生效。
         */
        final Runnable[] refreshRef = new Runnable[1];
        final ImageAdapter adapter = new ImageAdapter(
                activity, images, selected, cellSize, density, palette,
                () -> {
                    Runnable target = refreshRef[0];
                    if (target != null) {
                        target.run();
                    }
                }
        );
        grid.setAdapter(adapter);
        root.addView(grid);

        // ── 底部：全选 / 取消 / 下载 ──
        LinearLayout actions = new LinearLayout(activity);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        actions.setPadding(0, px(density, 16), 0, 0);

        TextView cancel = new TextView(activity);
        cancel.setText("取消");
        cancel.setTextSize(14.5f);
        cancel.setTextColor(palette.item);
        cancel.setBackground(GlassStyle.capsule(density, Color.TRANSPARENT, palette.chipStroke, 999));
        cancel.setMinHeight(px(density, 44));
        cancel.setGravity(Gravity.CENTER);
        cancel.setPadding(px(density, 14), px(density, 10), px(density, 14), px(density, 10));
        cancel.setMaxLines(1);
        actions.addView(cancel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        View actionGap = new View(activity);
        actionGap.setLayoutParams(new LinearLayout.LayoutParams(px(density, 10), 1));
        actions.addView(actionGap);

        TextView confirm = new TextView(activity);
        confirm.setTextSize(14.5f);
        confirm.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        confirm.setTextColor(palette.accentInk);
        confirm.setBackground(GlassStyle.capsule(density, accentColor, 0, 999));
        confirm.setMinHeight(px(density, 44));
        confirm.setGravity(Gravity.CENTER);
        confirm.setPadding(px(density, 18), px(density, 10), px(density, 18), px(density, 10));
        confirm.setMaxLines(1);
        actions.addView(confirm, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f));

        root.addView(actions);

        // 全屏透明窗口 + 居中玻璃卡（与 GlassChooser 同构）：
        // 模糊/遮罩盖满整屏，点卡片以外关闭。
        FrameLayout outer = new FrameLayout(activity);
        outer.setBackgroundColor(Color.TRANSPARENT);
        FrameLayout column = GlassStyle.shadowed(activity, root, density, GlassStyle.RADIUS_DP);
        int shadowMargin = GlassStyle.dp(density, GlassStyle.SHADOW_MARGIN_DP);
        outer.addView(column, new FrameLayout.LayoutParams(
                dialogWidth + shadowMargin * 2,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
        ));
        dialog.setContentView(outer);

        final boolean[] handled = new boolean[1];
        Runnable exit = () -> {
            if (handled[0]) {
                return;
            }
            handled[0] = true;
            GlassStyle.animateOut(column, () -> dismissQuietly(dialog));
        };
        outer.setOnClickListener(v -> exit.run());
        dialog.setOnCancelListener(d -> {
            if (!handled[0]) {
                handled[0] = true;
                GlassStyle.animateOut(column, () -> dismissQuietly(dialog));
            }
        });

        // 选中数变化时刷新文案与按钮态；计数变化时轻跳一下（首帧不跳）
        final int[] lastCount = new int[]{-1};
        refreshRef[0] = () -> {
            int count = selected.size();
            summary.setText(String.format(Locale.US, "已选 %d / %d 张", count, images.size()));
            summary.setTextColor(count == 0 ? secondaryColor : accentColor);
            toggleAll.setText(count == images.size() ? "取消全选" : "全选");
            confirm.setText(count == 0 ? "未选择" : "下载 " + count + " 张");
            confirm.setAlpha(count == 0 ? 0.4f : 1f);
            if (lastCount[0] >= 0 && lastCount[0] != count) {
                GlassStyle.pulse(summary);
                GlassStyle.pulse(confirm);
            }
            lastCount[0] = count;
            adapter.notifyDataSetChanged();
        };
        refreshRef[0].run();

        toggleAll.setOnClickListener(v -> {
            if (selected.size() == images.size()) {
                selected.clear();
            } else {
                for (int index = 0; index < images.size(); index++) {
                    selected.add(index);
                }
            }
            refreshRef[0].run();
        });

        cancel.setOnClickListener(v -> exit.run());

        confirm.setOnClickListener(v -> {
            if (selected.isEmpty() || handled[0]) {
                return;
            }
            handled[0] = true;
            List<Integer> picked = new ArrayList<>(selected);
            Collections.sort(picked);
            GlassStyle.animateOut(column, () -> {
                dismissQuietly(dialog);
                // 回调跑在宿主点击分发里，抛异常就是崩宿主，必须隔离。
                try {
                    callback.onConfirm(picked);
                } catch (Throwable error) {
                    Log.w(TAG, "image picker confirm callback failed", error);
                }
            });
        });

        dialog.setOnDismissListener(d -> {
            // 关掉时清掉这一批缩略图，别把宿主的堆占着；在途任务靠代次丢弃，
            // 不会 evictAll 之后又把结果塞回来（审查条目 47）
            generation++;
            IN_FLIGHT.clear();
            CACHE.evictAll();
            // 只注销自己：万一期间又开了一个新 Dialog，别把新的引用清掉
            if (activeDialog == dialog) {
                activeDialog = null;
            }
        });
        // 构建期间 Activity 可能已经销毁，show 前再查一次；
        // 查完瞬间又销毁时 BadToken 也在这里兜住，绝不抛给宿主。
        if (activity.isFinishing() || activity.isDestroyed()) {
            if (activeDialog == dialog) {
                activeDialog = null;
            }
            return;
        }
        try {
            dialog.show();
            GlassStyle.animateIn(column, density);
        } catch (Throwable error) {
            Log.w(TAG, "image picker show failed", error);
            if (activeDialog == dialog) {
                activeDialog = null;
            }
        }
    }

    /** dp → px（float 密度，不取整截断）。 */
    private static int px(float density, float value) {
        return Math.round(density * value);
    }

    private static void dismissQuietly(Dialog dialog) {
        try {
            if (dialog != null && dialog.isShowing()) {
                dialog.dismiss();
            }
        } catch (Throwable ignored) {
            // window 可能随 Activity 一起没了
        }
    }

    /** 收掉当前选图 Dialog（Activity 暂停/模块关闭时调用）。 */
    static void dismissActive() {
        Dialog dialog = activeDialog;
        activeDialog = null;
        if (dialog == null) {
            return;
        }
        try {
            if (dialog.isShowing()) {
                dialog.dismiss();
            }
        } catch (RuntimeException ignored) {
            // Dialog 的 window 可能已经随 Activity 销毁，dismiss 抛 IllegalArgument
        }
    }

    /**
     * 网格单元：缩略图 + 序号 + 勾选。
     *
     * 图片是异步下载的，getView 里先把占位放上去，加载完再 setImageBitmap。
     * 复用 convertView 时用 tag 绑定 url，防止「划走再划回来显示成别的图」。
     */
    private static final class ImageAdapter extends BaseAdapter {

        private final Activity activity;
        private final List<FeedContentTracker.ImageUrl> images;
        private final Set<Integer> selected;
        private final int cellSize;
        private final float density;
        private final GlassStyle.Palette palette;
        /** 最近被点选的格子：重绘时只给它播勾选弹跳，播完清掉。 */
        private int lastToggled = -1;
        private final Runnable onSelectionChanged;

        ImageAdapter(
                Activity activity,
                List<FeedContentTracker.ImageUrl> images,
                Set<Integer> selected,
                int cellSize,
                float density,
                GlassStyle.Palette palette,
                Runnable onSelectionChanged
        ) {
            this.activity = activity;
            this.images = images;
            this.selected = selected;
            this.cellSize = cellSize;
            this.density = density;
            this.palette = palette;
            this.onSelectionChanged = onSelectionChanged;
        }

        @Override
        public int getCount() {
            return images.size();
        }

        @Override
        public Object getItem(int position) {
            return images.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            FrameLayout cell;
            if (convertView instanceof FrameLayout) {
                cell = (FrameLayout) convertView;
            } else {
                cell = new FrameLayout(activity);
                cell.setLayoutParams(new GridView.LayoutParams(cellSize, cellSize));

                ImageView thumb = new ImageView(activity);
                thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
                thumb.setLayoutParams(new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                ));
                // 缩略图圆角与主 UI r1/r2 之间取 12dp，clipToOutline 裁圆角
                thumb.setBackgroundColor(palette.dark ? 0xFF2A2724 : 0xFFE8E2DA);
                thumb.setClipToOutline(true);
                thumb.setOutlineProvider(new ViewOutlineProvider() {
                    @Override
                    public void getOutline(View view, Outline outline) {
                        outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(),
                                px(density, 12));
                    }
                });
                cell.addView(thumb);

                // 选中描边层：强调橙 hairline 圆角框，盖在缩略图上
                View border = new View(activity);
                border.setBackground(GlassStyle.capsule(density, Color.TRANSPARENT, palette.accent, 12));
                border.setLayoutParams(new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                ));
                cell.addView(border);

                TextView badge = new TextView(activity);
                // 10.5sp 下限（布局审查 L5）：注入侧角标与主 UI 条目 33 同步
                badge.setTextSize(10.5f);
                badge.setTextColor(Color.WHITE);
                badge.setGravity(Gravity.CENTER);
                badge.setPadding(px(density, 6), px(density, 2), px(density, 6), px(density, 2));
                badge.setBackground(GlassStyle.capsule(density, 0x59000000, 0x33FFFFFF, 999));
                FrameLayout.LayoutParams badgeParams = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                );
                badgeParams.gravity = Gravity.START | Gravity.TOP;
                badgeParams.setMargins(px(density, 6), px(density, 6), 0, 0);
                cell.addView(badge, badgeParams);

                // 圆形勾选钮（Apple 相册风）：选中强调橙填充+白勾，
                // 未选中半透明黑底+白描边圆，压在任何图片上都读得出
                TextView check = new TextView(activity);
                check.setText("✓");
                check.setTextSize(13f);
                check.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                check.setGravity(Gravity.CENTER);
                check.setIncludeFontPadding(false);
                FrameLayout.LayoutParams checkParams = new FrameLayout.LayoutParams(
                        px(density, 24), px(density, 24)
                );
                checkParams.gravity = Gravity.END | Gravity.TOP;
                checkParams.setMargins(0, px(density, 6), px(density, 6), 0);
                cell.addView(check, checkParams);

                TextView live = new TextView(activity);
                live.setTextSize(10.5f);
                live.setTextColor(Color.WHITE);
                live.setGravity(Gravity.CENTER);
                live.setPadding(px(density, 6), px(density, 2), px(density, 6), px(density, 2));
                live.setBackground(GlassStyle.capsule(density, 0x59000000, 0x33FFFFFF, 999));
                FrameLayout.LayoutParams liveParams = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                );
                liveParams.gravity = Gravity.START | Gravity.BOTTOM;
                liveParams.setMargins(px(density, 6), 0, 0, px(density, 6));
                cell.addView(live, liveParams);

                cell.setTag(new CellHolder(thumb, border, badge, check, live));
            }

            CellHolder holder = (CellHolder) cell.getTag();
            FeedContentTracker.ImageUrl image = images.get(position);
            String url = image.primary();

            holder.badge.setText(String.valueOf(position + 1));
            boolean isSelected = selected.contains(position);
            holder.border.setVisibility(isSelected ? View.VISIBLE : View.GONE);
            holder.check.setTextColor(isSelected ? palette.accentInk : Color.TRANSPARENT);
            holder.check.setBackground(isSelected
                    ? GlassStyle.capsule(density, palette.accent, 0x66FFFFFF, 999)
                    : GlassStyle.capsule(density, 0x33000000, 0xCCFFFFFF, 999));
            // 未选中图片轻微压暗，选中态一眼分得清
            holder.thumb.setAlpha(isSelected ? 1f : 0.72f);
            if (position == lastToggled) {
                lastToggled = -1;
                if (isSelected) {
                    GlassStyle.pop(holder.check);
                }
            }
            holder.live.setVisibility(image.isLive() ? View.VISIBLE : View.GONE);
            if (image.isLive()) {
                holder.live.setText("实况");
            }

            holder.thumb.setTag(url);
            Bitmap cached = CACHE.get(url);
            if (cached != null) {
                holder.thumb.setImageDrawable(null);
                holder.thumb.setImageBitmap(cached);
            } else {
                holder.thumb.setImageDrawable(null);
                holder.thumb.setBackgroundColor(palette.dark ? 0xFF2A2724 : 0xFFE8E2DA);
                loadThumb(image, holder.thumb);
            }

            cell.setOnClickListener(v -> {
                lastToggled = position;
                if (!selected.remove(position)) {
                    selected.add(position);
                }
                onSelectionChanged.run();
            });
            return cell;
        }

        /**
         * 异步取缩略图。
         *
         * ## 为什么要把 url_list 全试一遍
         * 下载那边早就这么做了，缩略图之前偷懒只取 urls.get(0)。
         * 抖音 url_list 里同一个图有多个镜像/编码，第一条挂掉或者返回 webp
         * 解不出来的时候，整格就是一块灰底 —— 这就是「悬浮窗没有图片预览」。
         *
         * ## 为什么固定 inSampleSize
         * 一张 2160×2880 解码后是 20MB 级别，9 张同时读就够把抖音进程的堆打爆。
         * 格子最大也就 300 多 px，按 4 倍降采样（→ 540px）绰绰有余，
         * 而且单遍解码，不像上一版先 probe 一次再真解一次、白跑一趟网络。
         */
        private void loadThumb(FeedContentTracker.ImageUrl image, ImageView target) {
            final String key = image.primary();
            if (!IN_FLIGHT.add(key)) {
                return; // 同 URL 已在下载，重复入队只会抢线程池
            }
            final int gen = generation;
            POOL.execute(() -> {
                try {
                    Bitmap bitmap = null;
                    for (String candidate : image.urls) {
                        bitmap = decode(candidate);
                        if (bitmap != null) {
                            break;
                        }
                    }
                    if (bitmap == null) {
                        Log.w(TAG, "缩略图全部镜像都失败，格子留灰底 urls=" + image.urls.size());
                        return;
                    }
                    if (gen != generation) {
                        return; // 弹窗已关闭，结果丢弃，不塞回已清空的缓存
                    }
                    final Bitmap loaded = bitmap;
                    CACHE.put(key, loaded);
                    activity.runOnUiThread(() -> {
                    // 只在这个 ImageView 还挂着同一张图时才贴，否则复用时会把
                    // A 图的缩略图贴到 B 格上
                        if (key.equals(target.getTag())) {
                            target.setBackgroundColor(0);
                            target.setImageBitmap(loaded);
                        }
                    });
                } finally {
                    IN_FLIGHT.remove(key);
                }
            });
        }

        private Bitmap decode(String url) {
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new URL(url).openConnection();
                connection.setConnectTimeout(8000);
                connection.setReadTimeout(15000);
                connection.setInstanceFollowRedirects(true);
                connection.setRequestProperty("User-Agent", PLAYER_LIKE_UA);
                connection.setRequestProperty("Referer", "https://www.douyin.com/");
                connection.setRequestProperty("Accept", "image/avif,image/webp,image/*,*/*;q=0.8");

                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inSampleSize = 4;
                options.inPreferredConfig = Bitmap.Config.RGB_565;
                try (InputStream input = connection.getInputStream()) {
                    Bitmap bitmap = BitmapFactory.decodeStream(input, null, options);
                    if (bitmap == null) {
                        Log.d(TAG, "缩略图解码为空 " + connection.getContentType()
                                + " " + connection.getResponseCode());
                    }
                    return bitmap;
                }
            } catch (Throwable error) {
                Log.d(TAG, "缩略图加载失败 " + error.getClass().getSimpleName()
                        + ": " + error.getMessage());
                return null;
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
        }
    }

    private static final class CellHolder {
        final ImageView thumb;
        final View border;
        final TextView badge;
        final TextView check;
        final TextView live;

        CellHolder(ImageView thumb, View border, TextView badge, TextView check, TextView live) {
            this.thumb = thumb;
            this.border = border;
            this.badge = badge;
            this.check = check;
            this.live = live;
        }
    }

    /** 和播放链路一致的 UA，抖音 CDN 对陌生 UA 会限速 */
    private static final String PLAYER_LIKE_UA =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/120.0.0.0 Mobile Safari/537.36";
}
