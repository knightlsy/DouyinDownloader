package com.zz.douyin.hook;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/**
 * 「无水印下载」选项弹窗（跑在抖音进程里）：一张 Apple 毛玻璃卡片。
 *
 * 标题 + 副信息在卡片顶部，选项是玻璃内嵌胶囊行（主操作/第一项用
 * 主 UI 强调橙填充），「取消」收进卡片底部做次级胶囊 —— 与卡片
 * 同材质同描边，不再是两块割裂的灰胶囊。材质/token/深浅采样/真模糊
 * 与降级全部走 {@link GlassStyle}，与图集多选面板同一套语言。
 *
 * 全程 try/catch，任何一步失败返回 null，调用方退回 AlertDialog。
 * 选项与点击行为与旧版一致，只换皮排版。
 */
final class GlassChooser {

    interface OnPick {
        void onPick(int index);
    }

    private static final String TAG = DouyinModule.TAG;
    private static final int PANEL_MAX_WIDTH_DP = 360;
    private static final int PANEL_MARGIN_DP = 28;
    private static final int CONTENT_PADDING_DP = 18;
    private static final int ROW_MIN_HEIGHT_DP = 50;

    private GlassChooser() {
    }

    static Dialog show(Activity activity, String title, List<String> labels, OnPick onPick) {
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
            int screenHeight = activity.getResources().getDisplayMetrics().heightPixels;

            dialog = new Dialog(activity);
            final Dialog shown = dialog;
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            dialog.setCancelable(true);
            dialog.setCanceledOnTouchOutside(true);
            Window window = dialog.getWindow();
            if (window == null) {
                return null;
            }
            GlassStyle.Palette palette = GlassStyle.prepareWindow(activity, window, density);

            FrameLayout root = new FrameLayout(activity);
            root.setBackgroundColor(Color.TRANSPARENT);

            int panelWidth = Math.min(
                    screenWidth - GlassStyle.dp(density, PANEL_MARGIN_DP * 2),
                    GlassStyle.dp(density, PANEL_MAX_WIDTH_DP)
            );
            int shadowMargin = GlassStyle.dp(density, GlassStyle.SHADOW_MARGIN_DP);

            LinearLayout card = new LinearLayout(activity);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(
                    GlassStyle.dp(density, CONTENT_PADDING_DP),
                    GlassStyle.dp(density, 20),
                    GlassStyle.dp(density, CONTENT_PADDING_DP),
                    GlassStyle.dp(density, 10)
            );
            card.setOnClickListener(v -> { });

            TextView titleView = new TextView(activity);
            titleView.setText(title);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
            titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            titleView.setTextColor(palette.title);
            titleView.setGravity(Gravity.CENTER);
            card.addView(titleView);

            TextView subtitle = new TextView(activity);
            subtitle.setText("选择要保存的内容");
            subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            subtitle.setTextColor(palette.secondary);
            subtitle.setGravity(Gravity.CENTER);
            subtitle.setPadding(0, GlassStyle.dp(density, 4), 0, GlassStyle.dp(density, 16));
            card.addView(subtitle);

            final boolean[] handled = new boolean[1];
            final View[] columnRef = new View[1];

            for (int index = 0; index < labels.size(); index++) {
                final int picked = index;
                boolean primary = index == 0;
                TextView row = new TextView(activity);
                row.setText(labels.get(index));
                row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
                if (primary) {
                    row.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                }
                row.setTextColor(primary ? palette.accentInk : palette.item);
                row.setGravity(Gravity.CENTER);
                row.setMaxLines(2);
                row.setEllipsize(TextUtils.TruncateAt.END);
                row.setMinHeight(GlassStyle.dp(density, ROW_MIN_HEIGHT_DP));
                row.setPadding(GlassStyle.dp(density, 16), 0, GlassStyle.dp(density, 16), 0);
                row.setBackground(primary
                        ? GlassStyle.capsule(density, palette.accent, 0, 999)
                        : GlassStyle.capsule(density, palette.chip, palette.chipStroke, 999));
                row.setOnClickListener(v -> {
                    if (handled[0]) {
                        return;
                    }
                    handled[0] = true;
                    exitThen(shown, columnRef[0], () -> {
                        try {
                            onPick.onPick(picked);
                        } catch (Throwable error) {
                            Log.w(TAG, "glass chooser pick callback failed", error);
                        }
                    });
                });
                LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                );
                if (index > 0) {
                    rowParams.topMargin = GlassStyle.dp(density, 10);
                }
                card.addView(row, rowParams);
            }

            TextView cancel = new TextView(activity);
            cancel.setText("取消");
            cancel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
            cancel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            cancel.setTextColor(palette.item);
            cancel.setGravity(Gravity.CENTER);
            cancel.setMinHeight(GlassStyle.dp(density, ROW_MIN_HEIGHT_DP));
            cancel.setBackground(GlassStyle.capsule(
                    density, Color.TRANSPARENT, palette.chipStroke, 999));
            cancel.setOnClickListener(v -> {
                if (handled[0]) {
                    return;
                }
                handled[0] = true;
                exitThen(shown, columnRef[0], null);
            });
            // 取消移出滚动区固定卡片底部（布局审查 L17）：横屏/大字体时选项多，
            // 取消曾沉到滚动区下方且无滚动提示，看不出可滚也找不到出口。
            // 结构：outer(玻璃底) = ScrollView(标题+选项) + 取消胶囊。
            ScrollView scroll = new ScrollView(activity) {
                @Override
                protected void onMeasure(int widthSpec, int heightSpec) {
                    // 预留取消胶囊(50+10) + 卡片上下边距，滚动区封顶不顶出取消
                    int cap = Math.max(GlassStyle.dp(density, 160),
                            screenHeight - GlassStyle.dp(density, 180));
                    super.onMeasure(widthSpec,
                            MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST));
                }
            };
            scroll.setVerticalScrollBarEnabled(false);
            // 渐隐边缘提示可滚（滚动条关着时唯一的滚动暗示）
            scroll.setVerticalFadingEdgeEnabled(true);
            scroll.setFadingEdgeLength(GlassStyle.dp(density, 24));
            scroll.addView(card, new ScrollView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));

            LinearLayout outerCard = new LinearLayout(activity);
            outerCard.setOrientation(LinearLayout.VERTICAL);
            outerCard.setBackground(GlassStyle.panelBackground(palette, density, GlassStyle.RADIUS_DP));
            outerCard.setOnClickListener(v -> { });
            outerCard.addView(scroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams cancelParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            cancelParams.setMargins(
                    GlassStyle.dp(density, CONTENT_PADDING_DP), 0,
                    GlassStyle.dp(density, CONTENT_PADDING_DP),
                    GlassStyle.dp(density, CONTENT_PADDING_DP));
            outerCard.addView(cancel, cancelParams);
            FrameLayout column = GlassStyle.shadowed(activity, outerCard, density, GlassStyle.RADIUS_DP);
            columnRef[0] = column;
            FrameLayout.LayoutParams columnParams = new FrameLayout.LayoutParams(
                    panelWidth + shadowMargin * 2,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
            );
            root.addView(column, columnParams);
            root.setOnClickListener(v -> {
                if (handled[0]) {
                    return;
                }
                handled[0] = true;
                exitThen(shown, column, null);
            });
            dialog.setOnCancelListener(d -> {
                if (!handled[0]) {
                    handled[0] = true;
                    exitThen(shown, column, null);
                }
            });

            dialog.setContentView(root);
            if (activity.isFinishing() || activity.isDestroyed()) {
                return null;
            }
            dialog.show();
            GlassStyle.animateIn(column, density);
            return dialog;
        } catch (Throwable error) {
            Log.i(TAG, "glass chooser failed, caller falls back to AlertDialog", error);
            dismissQuietly(dialog);
            return null;
        }
    }

    /** 退场动画播完再 dismiss + 回调；动画失败也保证回调只跑一次。 */
    private static void exitThen(Dialog dialog, View column, Runnable after) {
        Runnable finish = () -> {
            dismissQuietly(dialog);
            if (after != null) {
                after.run();
            }
        };
        if (column == null) {
            finish.run();
            return;
        }
        GlassStyle.animateOut(column, finish);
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
}
