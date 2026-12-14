package com.vamshi.ai;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

public class JarvisOverlayHelper {

    private static final Handler mainHandler = new Handler(Looper.getMainLooper());
    private static WindowManager windowManager;
    private static LinearLayout pillView;
    private static TextView statusLabel;
    private static Runnable stopCallback;

    public static boolean canDrawOverlays(Context context) {
        if (context == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return Settings.canDrawOverlays(context);
        }
        return true;
    }

    public static void show(final Context context, final String text, final Runnable onStop) {
        if (context == null || !canDrawOverlays(context)) return;
        stopCallback = onStop;
        mainHandler.post(() -> {
            try {
                if (pillView != null && statusLabel != null) {
                    statusLabel.setText(text);
                    return;
                }
                Context appCtx = context.getApplicationContext();
                windowManager = (WindowManager) appCtx.getSystemService(Context.WINDOW_SERVICE);
                if (windowManager == null) return;

                LinearLayout root = new LinearLayout(appCtx);
                root.setOrientation(LinearLayout.HORIZONTAL);
                root.setGravity(Gravity.CENTER_VERTICAL);
                int padH = dp(appCtx, 12);
                int padV = dp(appCtx, 7);
                root.setPadding(padH, padV, padH, padV);

                GradientDrawable bg = new GradientDrawable();
                bg.setColor(0xE80A1220);
                bg.setCornerRadius(dp(appCtx, 20));
                bg.setStroke(dp(appCtx, 1), 0xFF00E5FF);
                root.setBackground(bg);

                TextView label = new TextView(appCtx);
                label.setText(text);
                label.setTextColor(0xFFE2E8F0);
                label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
                label.setMaxWidth(dp(appCtx, 190));
                label.setMaxLines(1);
                label.setSingleLine(true);
                label.setEllipsize(TextUtils.TruncateAt.END);
                root.addView(label);

                TextView stopBtn = new TextView(appCtx);
                stopBtn.setText("STOP");
                stopBtn.setTextColor(Color.WHITE);
                stopBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
                stopBtn.setPadding(dp(appCtx, 9), dp(appCtx, 4), dp(appCtx, 9), dp(appCtx, 4));
                LinearLayout.LayoutParams stopLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
                stopLp.leftMargin = dp(appCtx, 8);
                stopBtn.setLayoutParams(stopLp);

                GradientDrawable stopBg = new GradientDrawable();
                stopBg.setColor(0xFFB91C1C);
                stopBg.setCornerRadius(dp(appCtx, 12));
                stopBtn.setBackground(stopBg);

                stopBtn.setOnClickListener(v -> {
                    Runnable cb = stopCallback;
                    hide();
                    if (cb != null) cb.run();
                });
                root.addView(stopBtn);

                int overlayType = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE;

                WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        overlayType,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT);
                params.gravity = Gravity.BOTTOM | Gravity.END;
                params.x = dp(appCtx, 12);
                params.y = dp(appCtx, 22);

                windowManager.addView(root, params);
                pillView = root;
                statusLabel = label;
            } catch (Exception ignored) {
                pillView = null;
                statusLabel = null;
            }
        });
    }

    public static void update(final Context context, final String text) {
        if (pillView == null) {
            show(context, text, stopCallback);
            return;
        }
        mainHandler.post(() -> {
            if (statusLabel != null) {
                statusLabel.setText(text);
            }
        });
    }

    public static void hide() {
        mainHandler.post(() -> {
            if (pillView != null && windowManager != null) {
                try {
                    windowManager.removeView(pillView);
                } catch (Exception ignored) {}
            }
            pillView = null;
            statusLabel = null;
        });
    }

    private static int dp(Context ctx, int value) {
        return Math.round(value * ctx.getResources().getDisplayMetrics().density);
    }
}
