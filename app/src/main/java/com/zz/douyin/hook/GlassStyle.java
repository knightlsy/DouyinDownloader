package com.zz.douyin.hook;

import android.app.Activity;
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
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.util.Log;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;

import java.util.Random;

/**
 * 注入弹窗共用的 Apple 毛玻璃语言（跑在抖音进程里）。
 *
 * 无水印下载弹窗（GlassChooser）与图集多选面板（ImagePickerDialog）
 * 共用这一套 token 与组件，不各写一份：宿主背景深浅采样、窗口级真模糊
 * （API 31+ setBackgroundBlurRadius，反射调用）/ 半透明+噪点降级、
 * 大圆角玻璃面板（顶部高光 + 全圈 hairline 描边 + 径向柔光 + 柔影）、
 * 按压反馈、胶囊按钮。配色与主 UI 同源：暖黑/暖白底、橙强调
 * （深色 #FF7A3A / 浅色压暗 #AC4A1B），不引入新色相。
 */
final class GlassStyle {

    private static final String TAG = DouyinModule.TAG;

    /** 苹果弹窗量级的大圆角，手机屏 28~32dp，两弹窗统一。 */
    static final int RADIUS_DP = 30;
    private static final int BLUR_RADIUS_DP = 48;
    /** 苹果的遮罩比系统默认 0.6 淡得多 —— 背景还有一层模糊撑着。 */
    static final float DIM_AMOUNT = 0.28f;
    /** 给外投影留的空间：投影画在面板外侧。 */
    static final int SHADOW_MARGIN_DP = 20;

    private static final long ENTER_SAFETY_MS = 400L;

    /** 降级用的噪点贴图，只生成一次。 */
    private static volatile Bitmap noise;

    private GlassStyle() {
    }

    /** 一次弹窗的全部配色：深浅由宿主采样决定，真模糊与否决定玻璃 alpha。 */
    static final class Palette {
        final boolean dark;
        final boolean realBlur;
        final int glass;
        final int title;
        final int item;
        final int secondary;
        final int separator;
        final int pressed;
        final int sheen;
        final int stroke;
        /** 主 UI 强调橙（深色亮橙 / 浅色压暗橙，保证对比度）。 */
        final int accent;
        /** 强调色填充上的文字色。 */
        final int accentInk;
        /** 玻璃内嵌行/胶囊的填充与描边。 */
        final int chip;
        final int chipStroke;
        final Bitmap noiseBitmap;

        private Palette(boolean dark, boolean realBlur) {
            this.dark = dark;
            this.realBlur = realBlur;
            if (dark) {
                // 真模糊上只叠一层极淡的白提亮；降级时用暖黑半透明，
                // 不用中性灰 —— 灰底压在抖音深色画面上发闷（用户实测）。
                glass = realBlur ? 0x14FFFFFF : 0xD9161412;
                title = 0xF2FFFFFF;
                item = 0xE6FFFFFF;
                secondary = 0x99FFFFFF;
                separator = 0x1AFFFFFF;
                pressed = 0x24FFFFFF;
                sheen = 0x1AFFFFFF;
                stroke = 0x33FFFFFF;
                accent = 0xFFFF7A3A;
                accentInk = 0xFF1C1612;
                chip = 0x1FFFFFFF;
                chipStroke = 0x2EFFFFFF;
            } else {
                glass = realBlur ? 0xA6FFFFFF : 0xD9FFFFFF;
                title = 0xF21C1612;
                item = 0xD91C1612;
                secondary = 0x991C1612;
                separator = 0x1A000000;
                pressed = 0x14000000;
                sheen = 0x26FFFFFF;
                stroke = 0x1F000000;
                accent = 0xFFAC4A1B;
                accentInk = 0xFFFFFFFF;
                chip = 0x0D000000;
                chipStroke = 0x1A000000;
            }
            noiseBitmap = realBlur ? null : noiseBitmap();
        }
    }

    /**
     * 配置弹窗窗口（全屏透明 + 淡遮罩 + 尽量挂真模糊）并给出配色。
     * 全屏窗口让模糊/遮罩盖满背后整屏，点面板以外等于点外面关闭。
     */
    static Palette prepareWindow(Activity activity, Window window, float density) {
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setDimAmount(DIM_AMOUNT);
        WindowManager.LayoutParams attributes = window.getAttributes();
        if (attributes != null) {
            attributes.width = ViewGroup.LayoutParams.MATCH_PARENT;
            attributes.height = ViewGroup.LayoutParams.MATCH_PARENT;
            attributes.gravity = android.view.Gravity.CENTER;
            attributes.format = PixelFormat.TRANSLUCENT;
            window.setAttributes(attributes);
        }
        boolean dark = isDark(activity);
        Boolean supported = crossWindowBlurSupported(activity);
        int blurPx = Math.round(BLUR_RADIUS_DP * density);
        boolean realBlur = applyBackgroundBlur(window, blurPx);
        Log.i(TAG, "glass window: sdk=" + Build.VERSION.SDK_INT
                + " crossWindowBlurSupported=" + supported
                + " path=" + (realBlur ? "real-blur" : "fallback-translucent")
                + " dark=" + dark);
        return new Palette(dark, realBlur);
    }

    /** 玻璃面板背景：半透明底 + 柔光 + 顶部高光 + 全圈 hairline 描边。 */
    static Drawable panelBackground(Palette palette, float density, int radiusDp) {
        return new GlassPanelDrawable(
                dp(density, radiusDp),
                Math.max(1f, density),
                palette.glass,
                palette.sheen,
                0x99FFFFFF,
                0x1F000000,
                palette.stroke,
                palette.noiseBitmap
        );
    }

    /** 面板外面再套一层柔影（投影必须画在面板边界之外）。 */
    static FrameLayout shadowed(Activity activity, View panel, float density, int radiusDp) {
        int margin = dp(density, SHADOW_MARGIN_DP);
        FrameLayout wrapper = new FrameLayout(activity);
        wrapper.setBackground(new SoftShadowDrawable(
                margin,
                dp(density, radiusDp),
                0.014f,
                14,
                dp(density, 1),
                dp(density, 3)
        ));
        wrapper.setPadding(margin, margin, margin, margin);
        wrapper.addView(panel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        return wrapper;
    }

    static View separator(Activity activity, float density, int color, int leftMarginDp) {
        View line = new View(activity);
        line.setBackgroundColor(color);
        android.widget.LinearLayout.LayoutParams params =
                new android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        Math.max(1, Math.round(density * 0.5f))
                );
        params.leftMargin = dp(density, leftMarginDp);
        line.setLayoutParams(params);
        return line;
    }

    /** 按下即刻反馈（苹果的「按下就亮」），内缩以免顶到圆角外。 */
    static Drawable pressedBackground(float density, int pressedColor, int radiusDp, int insetDp) {
        GradientDrawable pressed = new GradientDrawable();
        pressed.setColor(pressedColor);
        pressed.setCornerRadius(dp(density, radiusDp));
        int inset = dp(density, insetDp);
        int vertical = dp(density, 4);
        StateListDrawable states = new StateListDrawable();
        states.addState(
                new int[]{android.R.attr.state_pressed},
                new InsetDrawable(pressed, inset, vertical, inset, vertical)
        );
        states.addState(new int[0], new ColorDrawable(Color.TRANSPARENT));
        return states;
    }

    /** 胶囊/圆角填充（可带 hairline 描边），按钮、角标、勾选钮共用。 */
    static GradientDrawable capsule(float density, int fill, int stroke, int radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(density, radiusDp));
        if (stroke != 0) {
            drawable.setStroke(Math.max(1, Math.round(density)), stroke);
        }
        return drawable;
    }

    /**
     * 入场：scale 0.92 → 1 + 轻微上移 + fade，overshoot 弹性但克制
     * （张力 1.1，只过冲一点点），总时长 280ms。动画期间不拦截点击。
     */
    static void animateIn(View column, float density) {
        column.setAlpha(0f);
        column.setScaleX(0.92f);
        column.setScaleY(0.92f);
        column.setTranslationY(dp(density, 14));
        try {
            column.animate()
                    .alpha(1f)
                    .setDuration(200L)
                    .setInterpolator(new DecelerateInterpolator())
                    .start();
            column.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .translationY(0f)
                    .setDuration(280L)
                    .setInterpolator(new OvershootInterpolator(1.1f))
                    .start();
        } catch (Throwable error) {
            Log.w(TAG, "glass enter animation failed", error);
            revealNow(column);
            return;
        }
        try {
            column.postDelayed(() -> revealNow(column), ENTER_SAFETY_MS);
        } catch (Throwable error) {
            revealNow(column);
        }
    }

    /** 退场：fade + scale 0.96 + 轻微下沉，150ms 快于入场；finish 只跑一次。 */
    static void animateOut(View column, Runnable finish) {
        final boolean[] done = new boolean[1];
        Runnable once = () -> {
            if (!done[0]) {
                done[0] = true;
                finish.run();
            }
        };
        try {
            column.animate().cancel();
            column.animate()
                    .alpha(0f)
                    .scaleX(0.96f)
                    .scaleY(0.96f)
                    .translationY(dp(column.getResources().getDisplayMetrics().density, 8))
                    .setDuration(150L)
                    .setInterpolator(new AccelerateInterpolator())
                    .withEndAction(once)
                    .start();
            column.postDelayed(once, 260L);
        } catch (Throwable error) {
            once.run();
        }
    }

    /** 勾选钮弹跳：1 → 1.18 → 1，220ms overshoot（Apple 相册式反馈）。 */
    static void pop(View view) {
        try {
            view.animate().cancel();
            view.setScaleX(0.6f);
            view.setScaleY(0.6f);
            view.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(220L)
                    .setInterpolator(new OvershootInterpolator(2.2f))
                    .start();
        } catch (Throwable ignored) {
            view.setScaleX(1f);
            view.setScaleY(1f);
        }
    }

    /** 计数变化轻跳：scale 1 → 1.12 → 1，不打断阅读。 */
    static void pulse(View view) {
        try {
            view.animate().cancel();
            view.setScaleX(1.12f);
            view.setScaleY(1.12f);
            view.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(180L)
                    .setInterpolator(new DecelerateInterpolator())
                    .start();
        } catch (Throwable ignored) {
            view.setScaleX(1f);
            view.setScaleY(1f);
        }
    }

    private static void revealNow(View column) {
        try {
            // 只兜「动画没跑起来 alpha 还卡在 0」；退场中 alpha 在 0~1 之间不碰
            if (column.getAlpha() == 0f || column.getAlpha() >= 1f) {
                column.setAlpha(1f);
                column.setScaleX(1f);
                column.setScaleY(1f);
                column.setTranslationY(0f);
            }
        } catch (Throwable ignored) {
            // 能做的都做了
        }
    }

    static int dp(float density, int value) {
        return Math.round(density * value);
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
    static boolean isDark(Activity activity) {
        try {
            Integer sampled = sampleHostBackground(activity);
            if (sampled != null) {
                boolean dark = relativeLuminance(sampled) <= 0.5;
                Log.i(TAG, "glass theme: sampled=#"
                        + Integer.toHexString(sampled) + " dark=" + dark);
                return dark;
            }
            int uiMode = activity.getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK;
            return uiMode == Configuration.UI_MODE_NIGHT_YES;
        } catch (Throwable error) {
            Log.w(TAG, "glass: theme probe failed, assume light", error);
            return false;
        }
    }

    /** 采样宿主背景实色；拿不到返回 null（调用方退 uiMode）。 */
    static Integer sampleHostBackground(Activity activity) {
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
            Log.w(TAG, "glass: sample host background failed", error);
        }
        return null;
    }

    /** drawable 是实色（或渐变取首色）时返回其颜色，否则 null。 */
    static Integer solidColorOf(Drawable drawable) {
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
    static double relativeLuminance(int color) {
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
    static Boolean crossWindowBlurSupported(Activity activity) {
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
            Log.w(TAG, "glass: cross window blur probe failed", error);
            return null;
        }
    }

    /** 给窗口挂上背景模糊（API 31+）。返回是否真的挂上了。 */
    static boolean applyBackgroundBlur(Window window, int blurPx) {
        if (Build.VERSION.SDK_INT < 31) {
            return false;
        }
        try {
            Window.class
                    .getMethod("setBackgroundBlurRadius", int.class)
                    .invoke(window, blurPx);
            return true;
        } catch (Throwable error) {
            Log.w(TAG, "glass: setBackgroundBlurRadius failed", error);
            return false;
        }
    }

    /** 64×64 的极淡白色噪点，只在降级路径用，防止纯色半透明看着像塑料板。 */
    static Bitmap noiseBitmap() {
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
    static final class GlassPanelDrawable extends Drawable {

        private final float radius;
        private final float hairline;
        private final int tint;
        private final int sheenColor;
        private final int highlightColor;
        private final int edgeColor;
        private final int strokeColor;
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
                int strokeColor,
                Bitmap noise
        ) {
            this.radius = radius;
            this.hairline = hairline;
            this.tint = tint;
            this.sheenColor = sheenColor;
            this.highlightColor = highlightColor;
            this.edgeColor = edgeColor;
            this.strokeColor = strokeColor;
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
                // 全圈 hairline 描边：玻璃的边缘张力，没有它面板会糊进背景
                linePaint.setShader(null);
                linePaint.setStyle(Paint.Style.STROKE);
                linePaint.setStrokeWidth(hairline);
                linePaint.setColor(strokeColor);
                linePaint.setAlpha(Math.round(Color.alpha(strokeColor) * alpha / 255f));
                float half = hairline / 2f;
                canvas.drawRoundRect(
                        rect.left + half, rect.top + half,
                        rect.right - half, rect.bottom - half,
                        radius, radius, linePaint);
                linePaint.setStyle(Paint.Style.FILL);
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
    static final class SoftShadowDrawable extends Drawable {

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
