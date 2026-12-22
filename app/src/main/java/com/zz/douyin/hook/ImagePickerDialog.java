package com.zz.douyin.hook;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.util.Log;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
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
 * 不写死颜色，尽量跟随宿主（抖音）当前的浅色/深色。
 * 仅在拿不到主题色时才退到第 3 步的兜底值。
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
    private static final LruCache<String, Bitmap> CACHE = new LruCache<>(48);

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
        // 对话框左右各 16dp，网格 3 列、列间距 3dp；宽度封顶 560dp，
        // 横屏/平板上不再全宽拉伸（选图浮层尺寸自适应）
        final int dialogWidth = Math.min(screenWidth, px(density, 560));
        final int cellSize = (dialogWidth - px(density, 32) - px(density, 6)) / 3;

        final Set<Integer> selected = new HashSet<>();
        for (int index = 0; index < images.size(); index++) {
            selected.add(index);
        }

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(px(density, 16), px(density, 14), px(density, 16), px(density, 10));

        // 这一对颜色必须自己定，不能交给 TextView 默认色：
        // 背板用 resolveSurfaceColor 算（抖音没给 colorBackground 时落到浅色 #F7F7F7），
        // 而 TextView 默认色跟随抖音主题（深色主题 → 浅字），两者来自不同来源，必然冲突。
        final int surfaceColor = resolveSurfaceColor(activity);
        final int contentColor = resolveContentColor(surfaceColor);
        final int secondaryColor = resolveSecondaryColor(surfaceColor);
        final int accentColor = resolveAccentColor(surfaceColor);

        TextView title = new TextView(activity);
        title.setText("选择要下载的图片");
        title.setTextSize(17f);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setTextColor(contentColor);
        root.addView(title);

        final TextView summary = new TextView(activity);
        summary.setTextSize(12f);
        summary.setPadding(0, px(density, 3), 0, px(density, 8));
        summary.setTextColor(secondaryColor);
        root.addView(summary);

        GridView grid = new GridView(activity);
        grid.setNumColumns(3);
        grid.setHorizontalSpacing(px(density, 3));
        grid.setVerticalSpacing(px(density, 3));
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        // GridView 在 Dialog 里没有父约束时高度会是 0，必须自己算：
        // 每行 cellSize，最多露 4 行，再多就滚动；同时按屏高封顶
        // （横屏时 4 行会把标题和底部按钮顶出屏幕），至少露 1 行
        int rows = (images.size() + 2) / 3;
        int maxRowsByHeight = Math.max(1,
                (int) (screenHeight * 0.55f) / Math.max(1, cellSize + px(density, 3)));
        int visibleRows = Math.min(Math.min(rows, 4), maxRowsByHeight);
        grid.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                visibleRows * cellSize + Math.max(0, visibleRows - 1) * px(density, 3)
        ));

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
                activity, images, selected, cellSize, density, accentColor,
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
        actions.setPadding(0, px(density, 10), 0, 0);

        TextView toggleAll = new TextView(activity);
        toggleAll.setTextSize(13f);
        toggleAll.setTextColor(contentColor);
        // 底部三键热区 ≥44dp（审查条目 12：此前全选约 32dp、取消/确认约 40dp）
        toggleAll.setMinHeight(px(density, 44));
        toggleAll.setGravity(Gravity.CENTER_VERTICAL);
        toggleAll.setPadding(px(density, 8), px(density, 8), px(density, 8), px(density, 8));
        actions.addView(toggleAll);

        View spacer = new View(activity);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 1f));
        actions.addView(spacer);

        TextView cancel = new TextView(activity);
        cancel.setText("取消");
        cancel.setTextSize(14f);
        cancel.setTextColor(contentColor);
        cancel.setMinHeight(px(density, 44));
        cancel.setGravity(Gravity.CENTER);
        cancel.setPadding(px(density, 14), px(density, 10), px(density, 14), px(density, 10));
        actions.addView(cancel);

        TextView confirm = new TextView(activity);
        confirm.setTextSize(14f);
        confirm.setTypeface(null, android.graphics.Typeface.BOLD);
        confirm.setTextColor(accentColor);
        confirm.setMinHeight(px(density, 44));
        confirm.setGravity(Gravity.CENTER);
        confirm.setPadding(px(density, 18), px(density, 10), px(density, 18), px(density, 10));
        actions.addView(confirm);

        root.addView(actions);

        // 上一个选图 Dialog 还开着就先收掉：直接覆盖 activeDialog 会让
        // 旧窗口没人持有、没人 dismiss，leaked window + 吊住旧 Activity。
        dismissActive();
        Dialog dialog = new Dialog(activity);
        activeDialog = dialog;
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(root);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            // 圆角背板：不依赖宿主的卡片背景，自己画一层
            GradientDrawable background = new GradientDrawable();
            // 圆角向玻璃弹窗（30dp）靠拢（审查 31 三种弹窗语言）：选图是
            // 大面板，24dp 介于原 16 与玻璃 30 之间，不显得是另一套 UI
            background.setCornerRadius(px(density, 24));
            background.setColor(surfaceColor);
            root.setBackground(background);
            window.setLayout(
                    dialogWidth,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
        }

        // 选中数变化时刷新文案与按钮态
        refreshRef[0] = () -> {
            int count = selected.size();
            summary.setText(String.format(Locale.US, "已选 %d / %d 张", count, images.size()));
            summary.setTextColor(count == 0 ? secondaryColor : accentColor);
            toggleAll.setText(count == images.size() ? "取消全选" : "全选");
            confirm.setText(count == 0 ? "未选择" : "下载 " + count + " 张");
            confirm.setAlpha(count == 0 ? 0.4f : 1f);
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

        cancel.setOnClickListener(v -> dismissQuietly(dialog));

        confirm.setOnClickListener(v -> {
            if (selected.isEmpty()) {
                return;
            }
            List<Integer> picked = new ArrayList<>(selected);
            Collections.sort(picked);
            dismissQuietly(dialog);
            // 回调跑在宿主点击分发里，抛异常就是崩宿主，必须隔离。
            try {
                callback.onConfirm(picked);
            } catch (Throwable error) {
                Log.w(TAG, "image picker confirm callback failed", error);
            }
        });

        dialog.setOnDismissListener(d -> {
            // 关掉时清掉这一批缩略图，别把宿主的堆占着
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
        /** 复选框的勾选色：跟随背板明暗取深橙/亮橙，否则默认色在浅背板上发虚。 */
        private final int accentColor;
        private final Runnable onSelectionChanged;

        ImageAdapter(
                Activity activity,
                List<FeedContentTracker.ImageUrl> images,
                Set<Integer> selected,
                int cellSize,
                float density,
                int accentColor,
                Runnable onSelectionChanged
        ) {
            this.activity = activity;
            this.images = images;
            this.selected = selected;
            this.cellSize = cellSize;
            this.density = density;
            this.accentColor = accentColor;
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
                thumb.setBackgroundColor(0xFFEEEEEE);
                cell.addView(thumb);

                TextView badge = new TextView(activity);
                badge.setTextSize(9f);
                badge.setTextColor(Color.WHITE);
                badge.setPadding(px(density, 3), px(density, 1), px(density, 3), px(density, 1));
                badge.setBackgroundColor(0x99000000);
                FrameLayout.LayoutParams badgeParams = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                );
                badgeParams.gravity = Gravity.START | Gravity.TOP;
                badgeParams.setMargins(px(density, 3), px(density, 3), 0, 0);
                cell.addView(badge, badgeParams);

                CheckBox check = new CheckBox(activity);
                check.setClickable(false);
                check.setFocusable(false);
                check.setButtonTintList(ColorStateList.valueOf(accentColor));
                FrameLayout.LayoutParams checkParams = new FrameLayout.LayoutParams(
                        px(density, 26), px(density, 26)
                );
                checkParams.gravity = Gravity.END | Gravity.TOP;
                checkParams.setMargins(0, px(density, 2), px(density, 2), 0);
                cell.addView(check, checkParams);

                TextView live = new TextView(activity);
                live.setTextSize(8f);
                live.setTextColor(Color.WHITE);
                live.setPadding(px(density, 3), px(density, 1), px(density, 3), px(density, 1));
                live.setBackgroundColor(0x99000000);
                FrameLayout.LayoutParams liveParams = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                );
                liveParams.gravity = Gravity.START | Gravity.BOTTOM;
                liveParams.setMargins(px(density, 3), 0, 0, px(density, 3));
                cell.addView(live, liveParams);

                cell.setTag(new CellHolder(thumb, badge, check, live));
            }

            CellHolder holder = (CellHolder) cell.getTag();
            FeedContentTracker.ImageUrl image = images.get(position);
            String url = image.primary();

            holder.badge.setText(String.valueOf(position + 1));
            holder.check.setChecked(selected.contains(position));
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
                holder.thumb.setBackgroundColor(0xFFEEEEEE);
                loadThumb(image, holder.thumb);
            }

            cell.setOnClickListener(v -> {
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
            POOL.execute(() -> {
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
                final Bitmap loaded = bitmap;
                CACHE.put(image.primary(), loaded);
                activity.runOnUiThread(() -> {
                    // 只在这个 ImageView 还挂着同一张图时才贴，否则复用时会把
                    // A 图的缩略图贴到 B 格上
                    if (image.primary().equals(target.getTag())) {
                        target.setBackgroundColor(0);
                        target.setImageBitmap(loaded);
                    }
                });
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
        final TextView badge;
        final CheckBox check;
        final TextView live;

        CellHolder(ImageView thumb, TextView badge, CheckBox check, TextView live) {
            this.thumb = thumb;
            this.badge = badge;
            this.check = check;
            this.live = live;
        }
    }

    /** 跟随宿主深浅色的背板颜色。取不到就用中性灰白。 */
    private static int resolveSurfaceColor(Activity activity) {
        try {
            android.util.TypedValue value = new android.util.TypedValue();
            boolean resolved = activity.getTheme().resolveAttribute(
                    android.R.attr.colorBackground, value, true);
            if (resolved && value.data != 0) {
                // 有些主题给的是引用，保证不透明
                return value.data | 0xFF000000;
            }
        } catch (Throwable ignored) {
            // 落到兜底
        }
        return 0xFFF7F7F7;
    }

    /**
     * 相对亮度（WCAG 2.x 的相对亮度公式，0 = 纯黑，1 = 纯白）。
     *
     * 用来决定「这块背景上该用深字还是浅字」。不能只靠判断宿主是不是深色主题：
     * 抖音的 theme 里没有 android:colorBackground，resolveSurfaceColor 会退到
     * 兜底的浅色 #F7F7F7，而 TextView 的默认文字色仍然跟着宿主深色主题走 ——
     * 于是白底配浅字，整个对话框的文字都糊成一片。
     */
    private static double relativeLuminance(int color) {
        double r = ((color >> 16) & 0xFF) / 255.0;
        double g = ((color >> 8) & 0xFF) / 255.0;
        double b = (color & 0xFF) / 255.0;
        return 0.2126 * r + 0.7152 * g + 0.0722 * b;
    }

    /** 是这个背景偏亮吗。 */
    private static boolean isLightSurface(int surface) {
        return relativeLuminance(surface) > 0.5;
    }

    /**
     * 主文字色。亮底用深字（对 #F7F7F7 约 13:1），暗底用浅字（对 #0C0B0A 约 17:1）。
     *
     * 一定要显式设：TextView 的默认色继承宿主主题，本对话框内部背板色
     * 由 resolveSurfaceColor 独立决定，两者不是同源，默认值必然对不上。
     */
    private static int resolveContentColor(int surface) {
        return isLightSurface(surface) ? 0xFF1C1612 : 0xFFF2EFEC;
    }

    /** 次要文字色（未选中提示、计数为空时的灰字）。 */
    private static int resolveSecondaryColor(int surface) {
        return isLightSurface(surface) ? 0xFF66615D : 0xFFB0AAA4;
    }

    /**
     * 强调色（选中计数、下载按钮）。亮底用压暗的橙 #AC4A1B（对 #F7F7F7 约 5.6:1），
     * 暗底用亮橙 #FF7A3A（对 #0C0B0A 约 7.3:1）。
     * 原来不分深浅一律用 #FF6B35，在白底上只有 2.6:1，字发虚。
     */
    private static int resolveAccentColor(int surface) {
        return isLightSurface(surface) ? 0xFFAC4A1B : 0xFFFF7A3A;
    }


    /** 和播放链路一致的 UA，抖音 CDN 对陌生 UA 会限速 */
    private static final String PLAYER_LIKE_UA =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/120.0.0.0 Mobile Safari/537.36";
}
