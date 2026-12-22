package com.zz.douyin.hook;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Region;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;
import java.util.Random;

/**
 * 「下载当前内容」的苹果风毛玻璃弹窗（跑在抖音进程里）。
 *
 * ## 为什么单独一个类
 * 原来这里是 {@code AlertDialog.Builder.setItems}，系统默认样式：白底、硬边、
 * 默认 0.6 的黑遮罩、默认缩放弹跳。换成自定义外观需要自己 {@code setContentView}，
 * 才能控制背景、圆角和窗口级模糊 —— 塞进 VideoDownloader 会把「外观」和
 * 「点了走哪条下载分支」搅在一起。
 *
 * ## 模糊走哪条路
 * 只有一条能真的模糊「弹窗背后那层抖音画面」的路：
 * {@code Window.setBackgroundBlurRadius}（API 31+，要求设备
 * {@code WindowManager.isCrossWindowBlurEnabled()}）。这两个符号用反射调 ——
 * 与本文件里 {@code sendWithIdentity} 同理，跑在宿主进程里，能不引入
 * 高版本符号依赖就不引入。
 *
 * {@code View.setRenderEffect} 模糊的是**该 View 自己画的内容**，拿不到它身后的
 * 窗口，所以不能拿来当 backdrop blur 用，这里不用。
 *
 * 拿不到真模糊（API < 31 / 设备不支持 / 反射失败）时降级成「半透明色 + 噪点」，
 * alpha 抬高但**仍然半透明** —— 留成纯不透明就是观感断层。
 *
 * ## 安全
 * 全程 try/catch，任何一步失败都返回 null，由调用方退回原来的 AlertDialog。
 * 这里绝不能往宿主抛异常。
 */
final class GlassChooser {

    /** 选中某一项（弹窗已 dismiss）。 */
    interface OnPick {
        void onPick(int index);
    }

    private static final String TAG = DouyinModule.TAG;

    // ── 形状 / 排版（dp） ──
    /** 苹果弹窗量级的大圆角，手机屏 28~32dp。 */
    private static final int RADIUS_DP = 30;
    private static final int ROW_MIN_HEIGHT_DP = 52;
    private static final int ROW_PADDING_DP = 20;
    private static final int TITLE_TOP_DP = 20;
    private static final int TITLE_BOTTOM_DP = 10;
    private static final int PANEL_MAX_WIDTH_DP = 360;
    private static final int PANEL_MARGIN_DP = 28;
    private static final int GROUP_GAP_DP = 10;
    /** 给外投影留的空间：投影画在面板外侧，面板背景 drawable 画不出自己的边界。 */
    private static final int SHADOW_MARGIN_DP = 20;
    private static final int ROW_PRESS_INSET_DP = 8;
    private static final int ROW_PRESS_RADIUS_DP = 12;

    // ── 模糊 / 遮罩 ──
    private static final int BLUR_RADIUS_DP = 48;
    /** 苹果的遮罩比系统默认 0.6 淡得多 —— 背景还有一层模糊撑着，不需要压那么黑。 */
    private static final float DIM_AMOUNT = 0.28f;

    // ── 动效 ──
    private static final long ENTER_MS = 180L;
    private static final float ENTER_SCALE_FROM = 0.96f;
    /** 兜底：动画万一没跑起来，400ms 后强制显示，绝不能留一个看不见的弹窗。 */
    private static final long ENTER_SAFETY_MS = 400L;

    // ── 配色：深色 ──
    private static final int GLASS_DARK = 0x0FFFFFFF;          // 6% 白，叠在真模糊上
    private static final int GLASS_DARK_FALLBACK = 0xB31C1C1E; // 70% 深灰，降级时抬 alpha
    private static final int TEXT_TITLE_DARK = 0xF2FFFFFF;
    private static final int TEXT_ITEM_DARK = 0xE6FFFFFF;
    private static final int SEPARATOR_DARK = 0x14FFFFFF;      // 8% 白
    private static final int PRESSED_DARK = 0x1FFFFFFF;        // 12% 白
    private static final int SHEEN_DARK = 0x1AFFFFFF;          // 10% 白

    // ── 配色：浅色 ──
    private static final int GLASS_LIGHT = 0x9EFFFFFF;         // 62% 白
    private static final int GLASS_LIGHT_FALLBACK = 0xCCFFFFFF;// 80% 白，降级时抬 alpha
    private static final int TEXT_TITLE_LIGHT = 0xF2000000;
    private static final int TEXT_ITEM_LIGHT = 0xD9000000;
    private static final int SEPARATOR_LIGHT = 0x14000000;     // 8% 黑
    private static final int PRESSED_LIGHT = 0x14000000;       // 8% 黑
    private static final int SHEEN_LIGHT = 0x26FFFFFF;         // 15% 白

    // ── 两套模式共用 ──
    private static final int HIGHLIGHT_TOP = 0x80FFFFFF;       // 顶部 1px 高光，50% 白
    private static final int EDGE_BOTTOM = 0x1F000000;         // 底部 1px 暗边，12% 黑
    private static final float SHADOW_LAYER_ALPHA = 0.014f;    // 单层 alpha，14 层叠加
    private static final int SHADOW_LAYERS = 14;
    private static final int SHADOW_STEP_DP = 1;
    private static final int SHADOW_SHIFT_DP = 3;

    /** 降级用的噪点贴图，只生成一次。 */
    private static volatile Bitmap noise;

    private GlassChooser() {
    }

    /**
     * 构建并显示玻璃弹窗。
     *
     * @return 已 show 的 Dialog；任何一步失败都返回 null（调用方退回 AlertDialog）。
     */
    static Dialog show(
            Activity activity,
            String title,
            List<String> labels,
            OnPick onPick
    ) {
        if (activity == null || labels == null || labels.isEmpty() || onPick == null) {
            return null;
        }
        Dialog dialog = null;
        try {
            if (activity.isFinishing() || activity.isDestroyed()) {
                return null;
            }
            float density = Math.max(1f, activity.getResources().getDisplayMetrics().density);
            int screenWidth = activity.getResources().getDisplayMetrics().widthPixels;
            boolean dark = isDark(activity);

            // 先把 Dialog 和 window 建起来：模糊能不能用得先有 window 才知道，
            // 而玻璃层用哪套 alpha 取决于「真模糊 / 降级」。
            dialog = new Dialog(activity);
            // lambda 里要引用它，而外层 dialog 变量还要能被 catch 收掉 → 固定一份别名
            final Dialog shown = dialog;
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            dialog.setCancelable(true);
            dialog.setCanceledOnTouchOutside(true);

            Window window = dialog.getWindow();
            if (window == null) {
                return null;
            }
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(DIM_AMOUNT);
            WindowManager.LayoutParams attributes = window.getAttributes();
            if (attributes != null) {
                // 全屏透明窗口：模糊与遮罩盖满弹窗背后整屏（苹果的 alert 就是整屏
                // 压一层模糊），点面板以外的地方等于点外面 → dismiss。
                attributes.width = ViewGroup.LayoutParams.MATCH_PARENT;
                attributes.height = ViewGroup.LayoutParams.MATCH_PARENT;
                attributes.gravity = Gravity.CENTER;
                attributes.format = PixelFormat.TRANSLUCENT;
                window.setAttributes(attributes);
            }

            Boolean crossWindowBlur = crossWindowBlurSupported(activity);
            int blurPx = Math.round(BLUR_RADIUS_DP * density);
            boolean realBlur = applyBackgroundBlur(window, blurPx);
            Log.i(TAG, "glass chooser blur: sdk=" + Build.VERSION.SDK_INT
                    + " crossWindowBlurSupported=" + crossWindowBlur
                    + " path=" + (realBlur ? "real-blur" : "fallback-translucent")
                    + " blurRadiusPx=" + (realBlur ? blurPx : 0)
                    + " dark=" + dark);

            int glass = realBlur
                    ? (dark ? GLASS_DARK : GLASS_LIGHT)
                    : (dark ? GLASS_DARK_FALLBACK : GLASS_LIGHT_FALLBACK);
            int titleColor = dark ? TEXT_TITLE_DARK : TEXT_TITLE_LIGHT;
            int itemColor = dark ? TEXT_ITEM_DARK : TEXT_ITEM_LIGHT;
            int separatorColor = dark ? SEPARATOR_DARK : SEPARATOR_LIGHT;
            int pressedColor = dark ? PRESSED_DARK : PRESSED_LIGHT;
            int sheenColor = dark ? SHEEN_DARK : SHEEN_LIGHT;
            Bitmap noiseBitmap = realBlur ? null : noiseBitmap();

            final FrameLayout root = new FrameLayout(activity);
            root.setBackgroundColor(Color.TRANSPARENT);

            final LinearLayout column = new LinearLayout(activity);
            column.setOrientation(LinearLayout.VERTICAL);
            int panelWidth = Math.min(
                    screenWidth - dp(density, PANEL_MARGIN_DP * 2),
                    dp(density, PANEL_MAX_WIDTH_DP)
            );
            int shadowMargin = dp(density, SHADOW_MARGIN_DP);
            FrameLayout.LayoutParams columnParams = new FrameLayout.LayoutParams(
                    panelWidth + shadowMargin * 2,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
            );
            root.addView(column, columnParams);

            // ── 选项组 ──
            final boolean[] handled = new boolean[1];
            LinearLayout panel = new LinearLayout(activity);
            panel.setOrientation(LinearLayout.VERTICAL);
            panel.setBackground(new GlassPanelDrawable(
                    dp(density, RADIUS_DP),
                    Math.max(1f, density),   // 1pt ≈ 1dp：苹果的 hairline 量级
                    glass,
                    sheenColor,
                    HIGHLIGHT_TOP,
                    EDGE_BOTTOM,
                    noiseBitmap
            ));
            // 面板自己吞掉点击：点面板空白处不该把弹窗关掉。
            panel.setOnClickListener(v -> { });

            TextView titleView = new TextView(activity);
            titleView.setText(title);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
            titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            titleView.setTextColor(titleColor);
            titleView.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            titleView.setPadding(
                    dp(density, ROW_PADDING_DP), dp(density, TITLE_TOP_DP),
                    dp(density, ROW_PADDING_DP), dp(density, TITLE_BOTTOM_DP)
            );
            panel.addView(titleView);
            panel.addView(separator(activity, density, separatorColor));

            for (int index = 0; index < labels.size(); index++) {
                if (index > 0) {
                    panel.addView(separator(activity, density, separatorColor));
                }
                final int picked = index;
                TextView row = new TextView(activity);
                row.setText(labels.get(index));
                row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
                row.setTextColor(itemColor);
                row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                row.setMinHeight(dp(density, ROW_MIN_HEIGHT_DP));
                row.setPadding(
                        dp(density, ROW_PADDING_DP), 0,
                        dp(density, ROW_PADDING_DP), 0
                );
                row.setBackground(rowBackground(density, pressedColor));
                row.setOnClickListener(v -> {
                    if (handled[0]) {
                        return;
                    }
                    handled[0] = true;
                    dismissQuietly(shown);
                    // 回调跑在宿主点击分发里，抛异常就是崩宿主，必须隔离。
                    try {
                        onPick.onPick(picked);
                    } catch (Throwable error) {
                        Log.w(TAG, "glass chooser pick callback failed", error);
                    }
                });
                panel.addView(row);
            }
            column.addView(shadowed(activity, panel, density));

            // ── 取消单独一组 ──
            // 取消与选项区分（审查 31：此前同色同字重）：取消用 medium 字重
            // + 标题色（更实），选项保持 regular —— iOS alert 的取消就是加粗的
            TextView cancel = new TextView(activity);
            cancel.setText("取消");
            cancel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
            cancel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            cancel.setTextColor(titleColor);
            cancel.setGravity(Gravity.CENTER);
            cancel.setMinHeight(dp(density, ROW_MIN_HEIGHT_DP));
            cancel.setBackground(rowBackground(density, pressedColor));
            cancel.setOnClickListener(v -> {
                if (handled[0]) {
                    return;
                }
                handled[0] = true;
                dismissQuietly(shown);
            });
            LinearLayout cancelPanel = new LinearLayout(activity);
            cancelPanel.setOrientation(LinearLayout.VERTICAL);
            cancelPanel.setBackground(new GlassPanelDrawable(
                    dp(density, RADIUS_DP),
                    Math.max(1f, density),
                    glass,
                    sheenColor,
                    HIGHLIGHT_TOP,
                    EDGE_BOTTOM,
                    noiseBitmap
            ));
            cancelPanel.setOnClickListener(v -> { });
            cancelPanel.addView(cancel, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            ));
            View gap = new View(activity);
            gap.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(density, GROUP_GAP_DP)
            ));
            column.addView(gap);
            column.addView(shadowed(activity, cancelPanel, density));

            // 点面板以外（遮罩区）关闭
            root.setOnClickListener(v -> dismissQuietly(shown));

            dialog.setContentView(root);

            // ── 入场：0.96 → 1.0 + 淡入，180ms decelerate ──
            column.setAlpha(0f);
            column.setScaleX(ENTER_SCALE_FROM);
            column.setScaleY(ENTER_SCALE_FROM);
            dialog.setOnShowListener(d -> {
                try {
                    column.animate()
                            .alpha(1f)
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(ENTER_MS)
                            .setInterpolator(new DecelerateInterpolator())
                            .start();
                } catch (Throwable error) {
                    Log.w(TAG, "glass chooser enter animation failed", error);
                    revealNow(column);
                }
            });

            // 构建期间 Activity 可能已经 finish/destroy（用户切后台、宿主
            // 回收页面），show 前再查一次，免得 BadToken 抛到宿主脸上；
            // 即便查完瞬间又销毁，下面的 catch 也兜得住并退回 AlertDialog。
            if (activity.isFinishing() || activity.isDestroyed()) {
                return null;
            }
            dialog.show();
            // 兜底：OnShow 没触发 / 动画被吞时也要看得见弹窗。
            try {
                column.postDelayed(() -> revealNow(column), ENTER_SAFETY_MS);
            } catch (Throwable error) {
                revealNow(column);
            }
            return dialog;
        } catch (Throwable error) {
            Log.w(TAG, "glass chooser failed, caller falls back to AlertDialog", error);
            // 已经 show 出来的窗口不能留在屏幕上：调用方马上还会再弹一个 AlertDialog
            dismissQuietly(dialog);
            return null;
        }
    }

    /** 强制把面板恢复到完全可见（动画失败 / 没跑起来时的兜底）。 */
    private static void revealNow(View column) {
        try {
            column.animate().cancel();
            column.setAlpha(1f);
            column.setScaleX(1f);
            column.setScaleY(1f);
        } catch (Throwable ignored) {
            // 已经到了这一步，能做的都做了
        }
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

    /** 面板外面再套一层：外投影必须画在面板边界之外，背景 drawable 做不到。 */
    private static FrameLayout shadowed(Activity activity, View panel, float density) {
        int margin = dp(density, SHADOW_MARGIN_DP);
        FrameLayout wrapper = new FrameLayout(activity);
        wrapper.setBackground(new SoftShadowDrawable(
                margin,
                dp(density, RADIUS_DP),
                SHADOW_LAYER_ALPHA,
                SHADOW_LAYERS,
                dp(density, SHADOW_STEP_DP),
                dp(density, SHADOW_SHIFT_DP)
        ));
        wrapper.setPadding(margin, margin, margin, margin);
        wrapper.addView(panel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        return wrapper;
    }

    private static View separator(Activity activity, float density, int color) {
        View line = new View(activity);
        line.setBackgroundColor(color);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                Math.max(1, Math.round(density * 0.5f))
        );
        params.leftMargin = dp(density, ROW_PADDING_DP);
        line.setLayoutParams(params);
        return line;
    }

    /** 按下即刻反馈（苹果的「按下就亮」），内缩一圈以免顶到面板圆角外。 */
    private static Drawable rowBackground(float density, int pressedColor) {
        GradientDrawable pressed = new GradientDrawable();
        pressed.setColor(pressedColor);
        pressed.setCornerRadius(dp(density, ROW_PRESS_RADIUS_DP));
        int inset = dp(density, ROW_PRESS_INSET_DP);
        int vertical = dp(density, 4);
        StateListDrawable states = new StateListDrawable();
        states.addState(
                new int[]{android.R.attr.state_pressed},
                new InsetDrawable(pressed, inset, vertical, inset, vertical)
        );
        states.addState(new int[0], new ColorDrawable(Color.TRANSPARENT));
        return states;
    }

    /**
     * 判宿主当前深浅（审查条目 31）。
     *
     * 此前只看系统 uiMode：系统浅色 + 抖音深色（抖音内单独开深色）时，
     * 面板按浅色画、压在深色画面上对比度靠运气。现在先采样宿主自己的
     * 背景色算亮度（复用选图弹窗的 luminance 方案）：decor 背景 →
     * 主题 colorBackground / windowBackground 属性，任一拿到实色就以
     * 亮度为准；全拿不到才退回 uiMode。任何一步失败不抛，降级链完整，
     * 调用方还有 AlertDialog 兜底。
     */
    private static boolean isDark(Activity activity) {
        try {
            Integer sampled = sampleHostBackground(activity);
            if (sampled != null) {
                boolean dark = relativeLuminance(sampled) <= 0.5;
                Log.i(TAG, "glass chooser theme: sampled=#"
                        + Integer.toHexString(sampled) + " dark=" + dark);
                return dark;
            }
            int uiMode = activity.getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK;
            return uiMode == Configuration.UI_MODE_NIGHT_YES;
        } catch (Throwable error) {
            Log.w(TAG, "glass chooser: theme probe failed, assume light", error);
            return false;
        }
    }

    /** 采样宿主背景实色；拿不到返回 null（调用方退 uiMode）。 */
    private static Integer sampleHostBackground(Activity activity) {
        try {
            View decor = activity.getWindow() == null
                    ? null : activity.getWindow().getDecorView();
            Integer fromDecor = solidColorOf(decor == null ? null : decor.getBackground());
            if (fromDecor != null) {
                return fromDecor;
            }
            // 内容根视图的背景（抖音页面底色常挂在这里）
            if (decor instanceof ViewGroup group && group.getChildCount() > 0) {
                Integer fromContent = solidColorOf(group.getChildAt(0).getBackground());
                if (fromContent != null) {
                    return fromContent;
                }
            }
            for (int attr : new int[]{
                    android.R.attr.colorBackground,
                    android.R.attr.windowBackground}) {
                TypedValue value = new TypedValue();
                if (!activity.getTheme().resolveAttribute(attr, value, true)) {
                    continue;
                }
                if (value.type >= TypedValue.TYPE_FIRST_COLOR_INT
                        && value.type <= TypedValue.TYPE_LAST_COLOR_INT
                        && Color.alpha(value.data) > 0) {
                    return value.data | 0xFF000000;
                }
                if (value.resourceId != 0) {
                    try {
                        Integer fromDrawable = solidColorOf(
                                activity.getResources().getDrawable(
                                        value.resourceId, activity.getTheme()));
                        if (fromDrawable != null) {
                            return fromDrawable;
                        }
                    } catch (Throwable ignored) {
                        // 资源是图片/选择器就跳过，继续试下一个属性
                    }
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "glass chooser: sample host background failed", error);
        }
        return null;
    }

    /** drawable 是实色（或渐变取首色）时返回其颜色，否则 null。 */
    private static Integer solidColorOf(Drawable drawable) {
        if (drawable instanceof ColorDrawable colorDrawable) {
            int color = colorDrawable.getColor();
            return Color.alpha(color) > 0 ? (color | 0xFF000000) : null;
        }
        if (drawable instanceof GradientDrawable gradient) {
            try {
                int[] colors = gradient.getColors();
                if (colors != null && colors.length > 0
                        && Color.alpha(colors[0]) > 0) {
                    return colors[0] | 0xFF000000;
                }
                ColorStateList solid = gradient.getColor();
                if (solid != null && Color.alpha(solid.getDefaultColor()) > 0) {
                    return solid.getDefaultColor() | 0xFF000000;
                }
            } catch (Throwable ignored) {
                // getColors/getColor 在个别 ROM 上可能抛，拿不到就退 uiMode
            }
        }
        return null;
    }

    /** 相对亮度（与 ImagePickerDialog 同一公式）：0 纯黑，1 纯白。 */
    private static double relativeLuminance(int color) {
        double r = ((color >> 16) & 0xFF) / 255.0;
        double g = ((color >> 8) & 0xFF) / 255.0;
        double b = (color & 0xFF) / 255.0;
        return 0.2126 * r + 0.7152 * g + 0.0722 * b;
    }

    /**
     * 设备是否支持跨窗口模糊。反射调用：WindowManager#isCrossWindowBlurEnabled
     * 是 API 31 才加的默认方法，直接引用会让低版本宿主在解析时多背一个符号依赖。
     *
     * @return true/false；反射失败返回 null（日志里如实记成 unknown）。
     */
    private static Boolean crossWindowBlurSupported(Activity activity) {
        if (Build.VERSION.SDK_INT < 31) {
            return false;
        }
        try {
            Object manager = activity.getSystemService(Context.WINDOW_SERVICE);
            if (manager == null) {
                return false;
            }
            Object enabled = WindowManager.class
                    .getMethod("isCrossWindowBlurEnabled")
                    .invoke(manager);
            return Boolean.TRUE.equals(enabled);
        } catch (Throwable error) {
            Log.w(TAG, "glass chooser: cross window blur probe failed", error);
            return null;
        }
    }

    /** 给窗口挂上背景模糊（API 31+）。返回是否真的挂上了。 */
    private static boolean applyBackgroundBlur(Window window, int blurPx) {
        if (Build.VERSION.SDK_INT < 31) {
            return false;
        }
        try {
            Window.class
                    .getMethod("setBackgroundBlurRadius", int.class)
                    .invoke(window, blurPx);
            return true;
        } catch (Throwable error) {
            Log.w(TAG, "glass chooser: setBackgroundBlurRadius failed", error);
            return false;
        }
    }

    private static int dp(float density, int value) {
        return Math.round(density * value);
    }

    /** 64×64 的极淡白色噪点，只在降级路径用，防止纯色半透明看着像塑料板。 */
    private static Bitmap noiseBitmap() {
        Bitmap cached = noise;
        if (cached != null) {
            return cached;
        }
        try {
            int size = 64;
            Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            int[] pixels = new int[size * size];
            Random random = new Random(0x5EED_1CE5L);
            for (int index = 0; index < pixels.length; index++) {
                // 每像素 0~5% 的白，叠起来只是极细的颗粒
                pixels[index] = (random.nextInt(14) << 24) | 0x00FFFFFF;
            }
            bitmap.setPixels(pixels, 0, size, 0, 0, size, size);
            noise = bitmap;
            return bitmap;
        } catch (Throwable error) {
            Log.w(TAG, "glass chooser: noise bitmap failed", error);
            return null;
        }
    }

    /**
     * 玻璃面板本体：底色 + 径向柔光 + 顶部 1px 高光 + 底部 1px 暗边。
     *
     * 四层光影缺一层就不像玻璃：
     * 1. 顶部 1px 白色高光（inset，alpha 0.5）
     * 2. 底部 1px 暗边（inset，alpha 0.12）
     * 3. 表面极淡的径向柔光
     * 4. 外投影（见 {@link SoftShadowDrawable}）
     */
    private static final class GlassPanelDrawable extends Drawable {

        private final float radius;
        private final float hairline;
        private final int tint;
        private final int sheenColor;
        private final int highlightColor;
        private final int edgeColor;
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint sheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint noisePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path clipPath = new Path();
        private final RectF rect = new RectF();
        private RadialGradient sheen;
        private int alpha = 255;

        GlassPanelDrawable(
                float radius,
                float hairline,
                int tint,
                int sheenColor,
                int highlightColor,
                int edgeColor,
                Bitmap noise
        ) {
            this.radius = radius;
            this.hairline = hairline;
            this.tint = tint;
            this.sheenColor = sheenColor;
            this.highlightColor = highlightColor;
            this.edgeColor = edgeColor;
            if (noise != null) {
                noisePaint.setShader(new BitmapShader(
                        noise, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT));
            }
        }

        @Override
        protected void onBoundsChange(Rect bounds) {
            rect.set(bounds);
            clipPath.reset();
            clipPath.addRoundRect(rect, radius, radius, Path.Direction.CW);
            // 柔光从左上方来（光从上面打下来），半径盖住整个面板
            float cx = bounds.left + bounds.width() * 0.32f;
            float cy = bounds.top;
            float r = Math.max(bounds.width(), bounds.height()) * 0.95f;
            sheen = new RadialGradient(
                    cx, cy, Math.max(r, 1f),
                    new int[]{sheenColor, 0x00FFFFFF},
                    new float[]{0f, 1f},
                    Shader.TileMode.CLAMP
            );
        }

        @Override
        public void draw(Canvas canvas) {
            if (rect.isEmpty()) {
                return;
            }
            int save = canvas.save();
            canvas.clipPath(clipPath);
            try {
                // 1. 玻璃底色（半透明，真模糊或降级色）
                fillPaint.setColor(tint);
                fillPaint.setAlpha(Math.round(Color.alpha(tint) * alpha / 255f));
                canvas.drawRect(rect, fillPaint);

                // 3. 表面径向柔光
                if (sheen != null) {
                    sheenPaint.setShader(sheen);
                    sheenPaint.setAlpha(alpha);
                    canvas.drawRect(rect, sheenPaint);
                }

                // 降级路径的噪点
                if (noisePaint.getShader() != null) {
                    noisePaint.setAlpha(alpha);
                    canvas.drawRect(rect, noisePaint);
                }

                // 2. 顶部 1px 高光（两端渐隐，落在圆角里不会顶出去）
                drawEdgeLine(canvas, rect.top, highlightColor);
                // 底部 1px 暗边
                drawEdgeLine(canvas, rect.bottom - hairline, edgeColor);
            } finally {
                canvas.restoreToCount(save);
            }
        }

        private void drawEdgeLine(Canvas canvas, float top, int color) {
            float fade = Math.min(radius, rect.width() / 2f);
            linePaint.setShader(new LinearGradient(
                    rect.left + fade, 0f, rect.right - fade, 0f,
                    new int[]{color & 0x00FFFFFF, color, color, color & 0x00FFFFFF},
                    new float[]{0f, 0.25f, 0.75f, 1f},
                    Shader.TileMode.CLAMP
            ));
            linePaint.setAlpha(alpha);
            canvas.drawRect(rect.left, top, rect.right, top + hairline, linePaint);
        }

        @Override
        public void setAlpha(int value) {
            alpha = value;
            invalidateSelf();
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            fillPaint.setColorFilter(colorFilter);
            invalidateSelf();
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    /**
     * 柔和外投影：多层逐级外扩的圆角矩形，每层极低 alpha，叠加出「大范围、软、淡」
     * 的影子；用 clipOut 把面板本体挖掉，避免投影透过半透明玻璃把内容压暗。
     *
     * 不用 elevation 的原因：elevation 的阴影颜色/柔和度由系统给，容易变成默认的
     * 黑色硬阴影，而且半透明 View 会把整片影子画在自己身下、透过玻璃显出来。
     */
    private static final class SoftShadowDrawable extends Drawable {

        private final float inset;
        private final float radius;
        private final float layerAlpha;
        private final int layers;
        private final float step;
        private final float shiftY;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path inner = new Path();
        private final RectF panel = new RectF();
        private final RectF layer = new RectF();
        private int alpha = 255;

        SoftShadowDrawable(
                float inset,
                float radius,
                float layerAlpha,
                int layers,
                float step,
                float shiftY
        ) {
            this.inset = inset;
            this.radius = radius;
            this.layerAlpha = layerAlpha;
            this.layers = layers;
            this.step = step;
            this.shiftY = shiftY;
        }

        @Override
        protected void onBoundsChange(Rect bounds) {
            panel.set(
                    bounds.left + inset,
                    bounds.top + inset,
                    bounds.right - inset,
                    bounds.bottom - inset
            );
            inner.reset();
            inner.addRoundRect(panel, radius, radius, Path.Direction.CW);
        }

        @Override
        public void draw(Canvas canvas) {
            if (panel.isEmpty()) {
                return;
            }
            int save = canvas.save();
            try {
                // 面板本体不画影子：否则会透过半透明玻璃把背后的画面压暗
                if (Build.VERSION.SDK_INT >= 26) {
                    canvas.clipOutPath(inner);
                } else {
                    canvas.clipPath(inner, Region.Op.DIFFERENCE);
                }
                paint.setColor(0xFF000000);
                int layerValue = Math.round(255 * layerAlpha * alpha / 255f);
                // 由外向内画：越靠近面板边缘叠的层数越多，影子越实
                for (int index = layers - 1; index >= 0; index--) {
                    float grow = index * step;
                    float shift = Math.min(grow, shiftY);
                    layer.set(
                            panel.left - grow,
                            panel.top - grow + shift,
                            panel.right + grow,
                            panel.bottom + grow + shift
                    );
                    paint.setAlpha(layerValue);
                    canvas.drawRoundRect(layer, radius + grow, radius + grow, paint);
                }
            } finally {
                canvas.restoreToCount(save);
            }
        }

        @Override
        public void setAlpha(int value) {
            alpha = value;
            invalidateSelf();
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
            invalidateSelf();
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
