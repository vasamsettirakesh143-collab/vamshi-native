package com.vamshi.ai;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.view.Display;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

public class JarvisScreenHelper {

    public interface ScreenCallback {
        void onResult(String reply);
    }

    public interface ScreenshotBase64Callback {
        void onCaptured(String base64Jpeg);
    }

    private static final String TAG = "JarvisScreenHelper";
    private static final String SELF_PACKAGE = "com.vamshi.ai";
    private static final int MAX_SCREENSHOT_DIM = 1280;
    private static final int JPEG_QUALITY = 80;
    private static final int MAX_TEXT_CHARS = 3200;
    private static final long SCREENSHOT_TIMEOUT_MS = 10000;
    private static final int HTTP_TIMEOUT_MS = 45000;
    private static final Handler mainHandler = new Handler(Looper.getMainLooper());

    @SuppressWarnings("deprecation")
    private static void safeRecycle(AccessibilityNodeInfo node) {
        if (node != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                node.recycle();
            } catch (Exception ignored) {}
        }
    }

    public static void captureBase64ForAgent(final Context context, final ScreenshotBase64Callback callback) {
        if (callback == null) return;
        final AtomicBoolean done = new AtomicBoolean(false);
        final VamshiAccessibilityService service = VamshiAccessibilityService.getInstance();

        if (JarvisScreenProjectionHelper.isActive() && context != null) {
            JarvisScreenProjectionHelper.captureBitmap(context.getApplicationContext(), (bmp, err) -> {
                if (bmp != null && done.compareAndSet(false, true)) {
                    byte[] jpeg = resizeAndCompress(bmp);
                    callback.onCaptured("data:image/jpeg;base64," + Base64.encodeToString(jpeg, Base64.NO_WRAP));
                } else if (!done.get()) {
                    captureViaAccessibility(service, done, callback);
                }
            });
            return;
        }

        captureViaAccessibility(service, done, callback);
    }

    private static void captureViaAccessibility(
            final VamshiAccessibilityService service,
            final AtomicBoolean done,
            final ScreenshotBase64Callback callback) {
        if (service != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            final Runnable timeout = () -> {
                if (done.compareAndSet(false, true)) callback.onCaptured(null);
            };
            mainHandler.postDelayed(timeout, 3500);
            try {
                service.takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        service.getMainExecutor(),
                        new AccessibilityService.TakeScreenshotCallback() {
                            @Override
                            public void onSuccess(@NonNull AccessibilityService.ScreenshotResult result) {
                                mainHandler.removeCallbacks(timeout);
                                if (!done.compareAndSet(false, true)) return;
                                Bitmap bmp = extractSoftwareBitmap(result);
                                if (bmp == null) {
                                    callback.onCaptured(null);
                                } else {
                                    byte[] jpeg = resizeAndCompress(bmp);
                                    callback.onCaptured("data:image/jpeg;base64,"
                                            + Base64.encodeToString(jpeg, Base64.NO_WRAP));
                                }
                            }

                            @Override
                            public void onFailure(int errorCode) {
                                mainHandler.removeCallbacks(timeout);
                                if (done.compareAndSet(false, true)) callback.onCaptured(null);
                            }
                        });
            } catch (Exception e) {
                mainHandler.removeCallbacks(timeout);
                if (done.compareAndSet(false, true)) callback.onCaptured(null);
            }
            return;
        }

        if (done.compareAndSet(false, true)) {
            callback.onCaptured(null);
        }
    }

    public static void analyzeScreen(
            final Context context,
            final String userCommand,
            final String visionUrl,
            final String chatUrl,
            final ScreenCallback callback) {
        captureAndAsk(context, VamshiAccessibilityService.getInstance(), userCommand, visionUrl, chatUrl, callback);
    }

    public static void captureAndAsk(
            final Context context,
            final VamshiAccessibilityService service,
            final String userCommand,
            final String visionUrl,
            final String chatUrl,
            final ScreenCallback callback) {
        final String extractedText = service != null ? extractAllScreenText(service) : "";
        final AtomicBoolean delivered = new AtomicBoolean(false);
        final String langPref = context != null ? JarvisPrefs.getLanguagePref(context) : "auto";

        // Priority 1: 1-tap MediaProjection Screen Eye (works on all Android 14-16 devices).
        if (JarvisScreenProjectionHelper.isActive() && context != null) {
            mainHandler.postDelayed(() ->
                    JarvisScreenProjectionHelper.captureBitmap(context.getApplicationContext(), (bmp, err) -> {
                        if (bmp != null) {
                            sendBitmapToVision(bmp, userCommand, extractedText, langPref, visionUrl, chatUrl, delivered, callback);
                        } else if (service != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            captureAccessibilityScreenshot(
                                    service, userCommand, extractedText, langPref,
                                    visionUrl, chatUrl, delivered, callback, true);
                        } else {
                            String reason = err != null ? err : "screen share stopped";
                            fallbackToTextOnly(userCommand, extractedText, langPref, chatUrl, delivered, callback, reason);
                        }
                    }),
                    200);
            return;
        }

        // Priority 2: Accessibility screenshot / text when Screen Eye hasn't been tapped yet.
        if (service == null) {
            postOnce(delivered, callback,
                    "Open the Vamshi app and tap Screen Eye once so I can see your screen anytime.");
            return;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            mainHandler.postDelayed(() ->
                    captureAccessibilityScreenshot(
                            service, userCommand, extractedText, langPref,
                            visionUrl, chatUrl, delivered, callback, true),
                    200);
        } else {
            fallbackToTextOnly(userCommand, extractedText, langPref, chatUrl, delivered, callback, "tap Screen Eye in the app");
        }
    }

    private static void sendBitmapToVision(
            final Bitmap readyBitmap,
            final String userCommand,
            final String extractedText,
            final String langPref,
            final String visionUrl,
            final String chatUrl,
            final AtomicBoolean delivered,
            final ScreenCallback callback) {
        Thread t = new Thread(() -> {
            try {
                byte[] jpeg = resizeAndCompress(readyBitmap);
                String prompt = "The user asked about their Android phone screen: \""
                        + userCommand
                        + "\". Look closely at the screenshot (any photo, person, image, video, app, or text). "
                        + "Ignore status bar icons and battery indicators. Answer warmly and naturally in 1 to 3 concise spoken sentences with no markdown or emojis.";
                if (!extractedText.isEmpty()) {
                    String snippet = extractedText.length() > 700
                            ? extractedText.substring(0, 700)
                            : extractedText;
                    prompt += "\nVisible text hint: " + snippet;
                }
                String reply = postVision(visionUrl, prompt, jpeg, langPref);
                postOnce(delivered, callback, reply);
            } catch (Exception e) {
                Log.e(TAG, "Screen vision upload failed: " + e.getMessage());
                fallbackToTextOnly(userCommand, extractedText, langPref, chatUrl, delivered, callback,
                        "vision upload failed: " + e.getClass().getSimpleName());
            }
        }, "vamshi-screen-vision");
        t.setDaemon(true);
        t.start();
    }

    @RequiresApi(api = Build.VERSION_CODES.R)
    private static void captureAccessibilityScreenshot(
            final AccessibilityService service,
            final String userCommand,
            final String extractedText,
            final String langPref,
            final String visionUrl,
            final String chatUrl,
            final AtomicBoolean delivered,
            final ScreenCallback callback,
            final boolean allowRetry) {
        final AtomicBoolean screenshotHandled = new AtomicBoolean(false);
        final Runnable timeoutTask = () -> {
            if (screenshotHandled.compareAndSet(false, true)) {
                fallbackToTextOnly(userCommand, extractedText, langPref, chatUrl, delivered, callback,
                        "tap Screen Eye in the Vamshi app once");
            }
        };
        mainHandler.postDelayed(timeoutTask, SCREENSHOT_TIMEOUT_MS);

        try {
            service.takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    service.getMainExecutor(),
                    new AccessibilityService.TakeScreenshotCallback() {
                        @Override
                        public void onSuccess(@NonNull AccessibilityService.ScreenshotResult result) {
                            if (!screenshotHandled.compareAndSet(false, true)) return;
                            mainHandler.removeCallbacks(timeoutTask);
                            Bitmap swBitmap = extractSoftwareBitmap(result);
                            if (swBitmap == null) {
                                fallbackToTextOnly(userCommand, extractedText, langPref, chatUrl, delivered, callback,
                                        "tap Screen Eye in the Vamshi app once");
                                return;
                            }
                            sendBitmapToVision(swBitmap, userCommand, extractedText, langPref, visionUrl, chatUrl, delivered, callback);
                        }

                        @Override
                        public void onFailure(int errorCode) {
                            if (!screenshotHandled.compareAndSet(false, true)) return;
                            mainHandler.removeCallbacks(timeoutTask);
                            if (errorCode == 3 && allowRetry) {
                                mainHandler.postDelayed(() ->
                                        captureAccessibilityScreenshot(
                                                service, userCommand, extractedText, langPref,
                                                visionUrl, chatUrl, delivered, callback, false),
                                        1100);
                                return;
                            }
                            String reason = errorCode == 6
                                    ? "this app blocks screenshots for privacy"
                                    : "tap Screen Eye in the Vamshi app once";
                            fallbackToTextOnly(userCommand, extractedText, langPref, chatUrl, delivered, callback, reason);
                        }
                    });
        } catch (Exception e) {
            if (screenshotHandled.compareAndSet(false, true)) {
                mainHandler.removeCallbacks(timeoutTask);
                fallbackToTextOnly(userCommand, extractedText, langPref, chatUrl, delivered, callback,
                        "Android blocked Accessibility capture. Tap Screen Eye in the Vamshi app once");
            }
        }
    }

    @RequiresApi(api = Build.VERSION_CODES.R)
    private static Bitmap extractSoftwareBitmap(AccessibilityService.ScreenshotResult result) {
        HardwareBuffer hb = null;
        try {
            hb = result.getHardwareBuffer();
            if (hb == null) return null;
            ColorSpace cs = result.getColorSpace();
            Bitmap hwBitmap = null;
            try {
                hwBitmap = Bitmap.wrapHardwareBuffer(hb, cs);
            } catch (Exception ignored) {}
            if (hwBitmap == null) {
                try {
                    hwBitmap = Bitmap.wrapHardwareBuffer(hb, null);
                } catch (Exception ignored) {}
            }
            if (hwBitmap != null) {
                Bitmap copy = hwBitmap.copy(Bitmap.Config.ARGB_8888, false);
                hwBitmap.recycle();
                if (copy != null) {
                    return copy;
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "HardwareBuffer convert failed: " + e.getMessage());
        } finally {
            if (hb != null) {
                try { hb.close(); } catch (Exception ignored) {}
            }
        }
        return null;
    }

    private static void fallbackToTextOnly(
            final String userCommand,
            final String extractedText,
            final String langPref,
            final String chatUrl,
            final AtomicBoolean delivered,
            final ScreenCallback callback,
            final String failReason) {
        if (extractedText == null || extractedText.trim().isEmpty()) {
            postOnce(delivered, callback, "I cannot see the screen right now — " + failReason + ".");
            return;
        }
        Thread t = new Thread(() -> {
            try {
                String prompt = "The user asked about their Android phone screen: \""
                        + userCommand
                        + "\".\nHere is the visible text captured from the screen:\n"
                        + extractedText
                        + "\n\nAnswer briefly and naturally in 1 to 3 spoken sentences with no markdown or bullet points.";
                String reply = postChat(chatUrl, prompt, langPref);
                postOnce(delivered, callback, reply);
            } catch (Exception e) {
                Log.e(TAG, "Screen chat fallback error: " + e.getMessage());
                postOnce(delivered, callback, "I hit a snag reading that screen, Rakesh.");
            }
        }, "vamshi-screen-text");
        t.setDaemon(true);
        t.start();
    }

    public static String extractAllScreenText(AccessibilityService service) {
        if (service == null) return "";
        StringBuilder sb = new StringBuilder();
        try {
            List<AccessibilityWindowInfo> windows = service.getWindows();
            if (windows != null && !windows.isEmpty()) {
                // Pass 1: Active non-self application window.
                for (AccessibilityWindowInfo win : windows) {
                    if (win == null || win.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                    if (!win.isActive()) continue;
                    AccessibilityNodeInfo root = win.getRoot();
                    if (root != null) {
                        try {
                            CharSequence pkg = root.getPackageName();
                            if (pkg != null && SELF_PACKAGE.equals(pkg.toString())) continue;
                            collectNodeText(root, sb, 0);
                        } finally {
                            safeRecycle(root);
                        }
                    }
                }
                // Pass 2: Any non-self application window (if active check missed).
                if (sb.length() < 40) {
                    for (AccessibilityWindowInfo win : windows) {
                        if (win == null || win.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                        if (win.isActive()) continue;
                        AccessibilityNodeInfo root = win.getRoot();
                        if (root != null) {
                            try {
                                CharSequence pkg = root.getPackageName();
                                if (pkg != null && SELF_PACKAGE.equals(pkg.toString())) continue;
                                collectNodeText(root, sb, 0);
                            } finally {
                                safeRecycle(root);
                            }
                        }
                    }
                }
                // Pass 3: Fallback to any active application window (including self if no other app open).
                if (sb.length() == 0) {
                    for (AccessibilityWindowInfo win : windows) {
                        if (win == null || win.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                        if (!win.isActive()) continue;
                        AccessibilityNodeInfo root = win.getRoot();
                        if (root != null) {
                            try {
                                collectNodeText(root, sb, 0);
                            } finally {
                                safeRecycle(root);
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "getWindows error: " + e.getMessage());
        }
        if (sb.length() == 0) {
            AccessibilityNodeInfo root = null;
            try {
                root = service.getRootInActiveWindow();
                if (root != null) {
                    collectNodeText(root, sb, 0);
                }
            } catch (Exception e) {
                Log.w(TAG, "getRootInActiveWindow error: " + e.getMessage());
            } finally {
                safeRecycle(root);
            }
        }
        return sb.toString().trim();
    }

    private static void collectNodeText(AccessibilityNodeInfo node, StringBuilder sb, int depth) {
        if (node == null || depth > 22 || sb.length() >= MAX_TEXT_CHARS) return;
        if (!node.isVisibleToUser()) return;
        appendClean(sb, node.getText());
        appendClean(sb, node.getContentDescription());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (node.getText() == null || node.getText().length() == 0) {
                appendClean(sb, node.getHintText());
            }
        }
        int count = node.getChildCount();
        for (int i = 0; i < count && sb.length() < MAX_TEXT_CHARS; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                collectNodeText(child, sb, depth + 1);
                safeRecycle(child);
            }
        }
    }

    private static void appendClean(StringBuilder sb, CharSequence seq) {
        if (seq == null) return;
        String s = seq.toString().replaceAll("\\s+", " ").trim();
        if (s.isEmpty() || sb.length() >= MAX_TEXT_CHARS) return;
        if (sb.indexOf(s) == -1) {
            sb.append(s).append(". ");
        }
    }

    private static byte[] resizeAndCompress(Bitmap bitmap) {
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        int maxDim = Math.max(w, h);
        Bitmap out = bitmap;
        if (maxDim > MAX_SCREENSHOT_DIM) {
            float scale = (float) MAX_SCREENSHOT_DIM / maxDim;
            int nw = Math.max(1, Math.round(w * scale));
            int nh = Math.max(1, Math.round(h * scale));
            out = Bitmap.createScaledBitmap(bitmap, nw, nh, true);
            if (out != bitmap && !bitmap.isRecycled()) {
                bitmap.recycle();
            }
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        out.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos);
        if (!out.isRecycled()) {
            out.recycle();
        }
        return baos.toByteArray();
    }

    private static String postVision(String visionUrl, String prompt, byte[] jpegBytes, String langPref) throws Exception {
        JSONObject body = new JSONObject();
        body.put("message", prompt);
        body.put("saveFace", false);
        body.put("languagePref", langPref != null ? langPref : "auto");
        JSONObject img = new JSONObject();
        img.put("data", Base64.encodeToString(jpegBytes, Base64.NO_WRAP));
        img.put("mimeType", "image/jpeg");
        body.put("image", img);
        return postJsonForReply(visionUrl, body);
    }

    private static String postChat(String chatUrl, String prompt, String langPref) throws Exception {
        JSONObject body = new JSONObject();
        body.put("message", prompt);
        body.put("languagePref", langPref != null ? langPref : "auto");
        return postJsonForReply(chatUrl, body);
    }

    private static String postJsonForReply(String endpointUrl, JSONObject body) throws Exception {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(endpointUrl);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            conn.setDoOutput(true);
            conn.setConnectTimeout(HTTP_TIMEOUT_MS);
            conn.setReadTimeout(HTTP_TIMEOUT_MS);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
            int code = conn.getResponseCode();
            InputStream stream = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            StringBuilder sb = new StringBuilder();
            if (stream != null) {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        sb.append(line);
                    }
                }
            }
            if (code >= 400) {
                throw new RuntimeException("HTTP " + code);
            }
            JSONObject resp = new JSONObject(sb.toString());
            return resp.optString("reply", "I looked at your screen, but could not summarize it clearly.");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static void postOnce(AtomicBoolean delivered, ScreenCallback callback, String reply) {
        if (callback == null) return;
        if (delivered.compareAndSet(false, true)) {
            mainHandler.post(() -> callback.onResult(reply));
        }
    }
}
