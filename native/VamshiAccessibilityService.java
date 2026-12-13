package com.vamshi.ai;

import android.Manifest;
import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import androidx.core.content.ContextCompat;

import java.util.List;
import java.util.Locale;

public class VamshiAccessibilityService extends AccessibilityService {

    private static volatile VamshiAccessibilityService instance;

    private static final String YOUTUBE_PACKAGE = "com.google.android.youtube";
    private static final long SEARCH_TIMEOUT_MS = 12000;
    private static final int MAX_DEPTH = 18;
    private static final int MAX_INTERACTIVE_CHARS = 3200;

    private static volatile String pendingYouTubeSearch = null;
    private static volatile boolean youtubeSearchRunning = false;
    private static volatile long searchStartTime = 0;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean callbackScheduled = false;

    public static boolean isRunning() {
        return instance != null;
    }

    public static VamshiAccessibilityService getInstance() {
        return instance;
    }

    public static boolean canAutoHeal(Context context) {
        if (context == null) return false;
        return ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_SECURE_SETTINGS)
                == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean tryAutoHealAccessibility(Context context) {
        if (isRunning()) return true;
        if (!canAutoHeal(context)) return false;
        try {
            String myService = new ComponentName(context, VamshiAccessibilityService.class).flattenToString();
            String current = Settings.Secure.getString(
                    context.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (current == null) current = "";
            if (!current.contains(myService)) {
                String updated = current.isEmpty() ? myService : current + ":" + myService;
                Settings.Secure.putString(
                        context.getContentResolver(),
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        updated);
            }
            Settings.Secure.putInt(
                    context.getContentResolver(),
                    Settings.Secure.ACCESSIBILITY_ENABLED,
                    1);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private static void safeRecycle(AccessibilityNodeInfo node) {
        if (node != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                node.recycle();
            } catch (Exception ignored) {}
        }
    }

    private void scheduleStep(long delayMs, Runnable action) {
        if (callbackScheduled) return;
        callbackScheduled = true;
        handler.postDelayed(() -> {
            callbackScheduled = false;
            action.run();
        }, delayMs);
    }

    public static boolean launchApp(String packageName) {
        if (instance == null || packageName == null || packageName.trim().isEmpty()) {
            return false;
        }
        try {
            Intent launchIntent = instance.getPackageManager().getLaunchIntentForPackage(packageName.trim());
            if (launchIntent == null) return false;
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            instance.startActivity(launchIntent);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean searchYouTube(String query) {
        if (instance == null || query == null || query.trim().isEmpty()) {
            return false;
        }
        pendingYouTubeSearch = query.trim();
        youtubeSearchRunning = true;
        searchStartTime = System.currentTimeMillis();

        Intent launchIntent = instance.getPackageManager().getLaunchIntentForPackage(YOUTUBE_PACKAGE);
        if (launchIntent == null) {
            youtubeSearchRunning = false;
            pendingYouTubeSearch = null;
            return false;
        }
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            instance.startActivity(launchIntent);
        } catch (Exception e) {
            youtubeSearchRunning = false;
            pendingYouTubeSearch = null;
            return false;
        }
        instance.scheduleStep(1600, instance::continueYouTubeSearch);
        return true;
    }

    private void continueYouTubeSearch() {
        if (!youtubeSearchRunning || pendingYouTubeSearch == null) return;
        if (searchTimedOut()) {
            finishYouTubeSearch();
            return;
        }
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            retryYouTubeSearch();
            return;
        }
        try {
            AccessibilityNodeInfo editable = findEditableNode(root);
            if (editable != null) {
                enterYouTubeSearch(editable);
                return;
            }
            AccessibilityNodeInfo searchBtn = findNode(root, "search");
            if (searchBtn != null && clickNodeOrGesture(searchBtn)) {
                scheduleStep(700, this::fillYouTubeSearchBox);
                return;
            }
            retryYouTubeSearch();
        } finally {
            safeRecycle(root);
        }
    }

    private void fillYouTubeSearchBox() {
        if (!youtubeSearchRunning || pendingYouTubeSearch == null) return;
        if (searchTimedOut()) {
            finishYouTubeSearch();
            return;
        }
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            retryYouTubeSearch();
            return;
        }
        try {
            AccessibilityNodeInfo editable = findEditableNode(root);
            if (editable == null) {
                editable = findNode(root, "search youtube");
            }
            if (editable == null) {
                retryYouTubeSearch();
                return;
            }
            enterYouTubeSearch(editable);
        } finally {
            safeRecycle(root);
        }
    }

    private void enterYouTubeSearch(AccessibilityNodeInfo field) {
        field.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        Bundle arguments = new Bundle();
        arguments.putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                pendingYouTubeSearch);
        boolean typed = field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments);
        if (!typed) {
            retryYouTubeSearch();
            return;
        }
        scheduleStep(450, this::submitYouTubeSearch);
    }

    private void submitYouTubeSearch() {
        if (!youtubeSearchRunning || pendingYouTubeSearch == null) return;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            retryYouTubeSearch();
            return;
        }
        try {
            AccessibilityNodeInfo editable = findEditableNode(root);
            boolean onSearchScreen = editable != null;
            if (editable != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                boolean submitted = editable.performAction(
                        AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
                if (submitted) {
                    finishYouTubeSearch();
                    return;
                }
            }
            if (onSearchScreen) {
                AccessibilityNodeInfo search = findNode(root, "search");
                if (search != null && clickNodeOrGesture(search)) {
                    finishYouTubeSearch();
                    return;
                }
                AccessibilityNodeInfo go = findNode(root, "go");
                if (go != null && clickNodeOrGesture(go)) {
                    finishYouTubeSearch();
                    return;
                }
            }
            retryYouTubeSearch();
        } finally {
            safeRecycle(root);
        }
    }

    private void retryYouTubeSearch() {
        if (!youtubeSearchRunning) return;
        if (searchTimedOut()) {
            finishYouTubeSearch();
            return;
        }
        scheduleStep(700, this::continueYouTubeSearch);
    }

    private boolean searchTimedOut() {
        return System.currentTimeMillis() - searchStartTime > SEARCH_TIMEOUT_MS;
    }

    private void finishYouTubeSearch() {
        youtubeSearchRunning = false;
        pendingYouTubeSearch = null;
        callbackScheduled = false;
    }

    private AccessibilityNodeInfo findNode(AccessibilityNodeInfo node, String target) {
        if (node == null || target == null) return null;
        String targetLower = target.toLowerCase(Locale.US);

        CharSequence text = node.getText();
        if (text != null && text.toString().toLowerCase(Locale.US).contains(targetLower)) {
            return node;
        }
        CharSequence description = node.getContentDescription();
        if (description != null && description.toString().toLowerCase(Locale.US).contains(targetLower)) {
            return node;
        }
        String viewId = node.getViewIdResourceName();
        if (viewId != null && viewId.toLowerCase(Locale.US).contains(targetLower)) {
            return node;
        }

        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            AccessibilityNodeInfo result = findNode(child, target);
            if (result != null) {
                if (result != child) safeRecycle(child);
                return result;
            }
            safeRecycle(child);
        }
        return null;
    }

    private AccessibilityNodeInfo findEditableNode(AccessibilityNodeInfo node) {
        if (node == null) return null;
        if (node.isEditable()) return node;
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            AccessibilityNodeInfo result = findEditableNode(child);
            if (result != null) {
                if (result != child) safeRecycle(child);
                return result;
            }
            safeRecycle(child);
        }
        return null;
    }

    private boolean clickNodeOrGesture(AccessibilityNodeInfo node) {
        if (node == null) return false;
        AccessibilityNodeInfo current = node;
        int hops = 0;
        while (current != null && hops < 5) {
            if (current.isClickable()) {
                boolean ok = current.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                if (current != node) safeRecycle(current);
                if (ok) return true;
                break;
            }
            AccessibilityNodeInfo parent = current.getParent();
            if (current != node) safeRecycle(current);
            current = parent;
            hops++;
        }
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        if (!bounds.isEmpty() && bounds.centerX() > 0 && bounds.centerY() > 0) {
            return tapXY(bounds.centerX(), bounds.centerY());
        }
        return false;
    }

    public static boolean clickText(String text) {
        if (instance == null || text == null || text.trim().isEmpty()) {
            return false;
        }
        AccessibilityNodeInfo root = instance.getRootInActiveWindow();
        if (root == null) return false;
        try {
            String target = text.trim();
            List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByText(target);
            if (nodes != null && !nodes.isEmpty()) {
                for (AccessibilityNodeInfo node : nodes) {
                    if (instance.clickNodeOrGesture(node)) {
                        return true;
                    }
                }
            }
            AccessibilityNodeInfo fallback = instance.findNode(root, target);
            if (fallback != null) {
                return instance.clickNodeOrGesture(fallback);
            }
            return false;
        } finally {
            safeRecycle(root);
        }
    }

    public static boolean typeText(String text) {
        return typeText(text, -1, -1, false);
    }

    public static boolean typeText(String text, int targetX, int targetY, boolean submit) {
        if (instance == null || text == null) {
            return false;
        }
        if (targetX > 0 && targetY > 0) {
            tapXY(targetX, targetY);
            try { Thread.sleep(320); } catch (InterruptedException ignored) {}
        }
        AccessibilityNodeInfo root = instance.getRootInActiveWindow();
        if (root == null) return false;
        try {
            AccessibilityNodeInfo focusedNode = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (focusedNode == null) {
                focusedNode = instance.findEditableNode(root);
            }
            if (focusedNode == null) {
                return false;
            }
            if (!focusedNode.isFocused()) {
                focusedNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                focusedNode.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            }
            Bundle arguments = new Bundle();
            arguments.putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    text);
            boolean setOk = focusedNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments);
            if (!setOk) return false;

            if (submit) {
                try { Thread.sleep(240); } catch (InterruptedException ignored) {}
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    boolean enterOk = focusedNode.performAction(
                            AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
                    if (enterOk) return true;
                }
                AccessibilityNodeInfo sendBtn = instance.findNode(root, "send");
                if (sendBtn != null && instance.clickNodeOrGesture(sendBtn)) return true;
                AccessibilityNodeInfo searchBtn = instance.findNode(root, "search");
                if (searchBtn != null && instance.clickNodeOrGesture(searchBtn)) return true;
            }
            return true;
        } finally {
            safeRecycle(root);
        }
    }

    public static boolean isTextVisible(String text) {
        if (instance == null || text == null || text.trim().isEmpty()) {
            return false;
        }
        AccessibilityNodeInfo root = instance.getRootInActiveWindow();
        if (root == null) return false;
        try {
            AccessibilityNodeInfo result = instance.findNode(root, text);
            return result != null;
        } finally {
            safeRecycle(root);
        }
    }

    public static boolean tapXY(int x, int y) {
        if (instance == null || x < 0 || y < 0) return false;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false;
        try {
            Path path = new Path();
            path.moveTo(x, y);
            GestureDescription.StrokeDescription stroke =
                    new GestureDescription.StrokeDescription(path, 0, 65);
            GestureDescription gesture = new GestureDescription.Builder()
                    .addStroke(stroke)
                    .build();
            return instance.dispatchGesture(gesture, null, null);
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean scrollScreen(String direction) {
        if (instance == null) return false;
        String dir = direction == null ? "down" : direction.toLowerCase(Locale.US).trim();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                DisplayMetrics dm = instance.getResources().getDisplayMetrics();
                int w = dm != null && dm.widthPixels > 0 ? dm.widthPixels : 1080;
                int h = dm != null && dm.heightPixels > 0 ? dm.heightPixels : 2200;

                float startX = w * 0.5f;
                float startY = h * 0.72f;
                float endX = w * 0.5f;
                float endY = h * 0.28f;

                if (dir.contains("up")) {
                    startY = h * 0.30f;
                    endY = h * 0.75f;
                } else if (dir.contains("left")) {
                    startX = w * 0.80f;
                    endX = w * 0.20f;
                    startY = h * 0.5f;
                    endY = h * 0.5f;
                } else if (dir.contains("right")) {
                    startX = w * 0.20f;
                    endX = w * 0.80f;
                    startY = h * 0.5f;
                    endY = h * 0.5f;
                }

                Path path = new Path();
                path.moveTo(startX, startY);
                path.lineTo(endX, endY);
                GestureDescription.StrokeDescription stroke =
                        new GestureDescription.StrokeDescription(path, 0, 340);
                GestureDescription gesture = new GestureDescription.Builder()
                        .addStroke(stroke)
                        .build();
                if (instance.dispatchGesture(gesture, null, null)) {
                    return true;
                }
            } catch (Exception ignored) {}
        }

        AccessibilityNodeInfo root = instance.getRootInActiveWindow();
        if (root == null) return false;
        try {
            int action = dir.contains("up")
                    ? AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    : AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
            return scrollFirstScrollable(root, action);
        } finally {
            safeRecycle(root);
        }
    }

    private static boolean scrollFirstScrollable(AccessibilityNodeInfo node, int action) {
        if (node == null) return false;
        if (node.isScrollable() && node.performAction(action)) return true;
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            boolean ok = scrollFirstScrollable(child, action);
            safeRecycle(child);
            if (ok) return true;
        }
        return false;
    }

    public static String getForegroundPackage() {
        if (instance == null) return "";
        AccessibilityNodeInfo root = null;
        try {
            root = instance.getRootInActiveWindow();
            if (root != null && root.getPackageName() != null) {
                return root.getPackageName().toString();
            }
        } catch (Exception ignored) {
        } finally {
            safeRecycle(root);
        }
        return "";
    }

    public static String extractInteractiveSummary() {
        if (instance == null) return "";
        AccessibilityNodeInfo root = null;
        try {
            root = instance.getRootInActiveWindow();
            if (root == null) {
                List<AccessibilityWindowInfo> windows = instance.getWindows();
                if (windows != null) {
                    for (AccessibilityWindowInfo w : windows) {
                        if (w != null && w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION && w.isActive()) {
                            root = w.getRoot();
                            break;
                        }
                    }
                }
            }
            if (root == null) return "";
            StringBuilder sb = new StringBuilder();
            int[] idx = new int[]{1};
            collectInteractiveNodes(root, sb, 0, idx);
            return sb.toString().trim();
        } catch (Exception e) {
            return "";
        } finally {
            safeRecycle(root);
        }
    }

    private static void collectInteractiveNodes(AccessibilityNodeInfo node, StringBuilder sb, int depth, int[] idx) {
        if (node == null || depth > MAX_DEPTH || sb.length() >= MAX_INTERACTIVE_CHARS) return;

        boolean clickable = node.isClickable();
        boolean editable = node.isEditable();
        boolean checkable = node.isCheckable();

        if (clickable || editable || checkable) {
            String label = "";
            if (node.getText() != null && node.getText().length() > 0) {
                label = node.getText().toString();
            } else if (node.getContentDescription() != null && node.getContentDescription().length() > 0) {
                label = node.getContentDescription().toString();
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.getHintText() != null) {
                label = node.getHintText().toString();
            }
            label = label.replaceAll("\\s+", " ").trim();
            String resId = node.getViewIdResourceName();
            String shortId = "";
            if (resId != null && resId.contains("/")) {
                shortId = resId.substring(resId.lastIndexOf('/') + 1);
            }
            if (!label.isEmpty() || editable || !shortId.isEmpty()) {
                if (label.length() > 42) label = label.substring(0, 42);
                Rect r = new Rect();
                node.getBoundsInScreen(r);
                int cx = (r.left + r.right) / 2;
                int cy = (r.top + r.bottom) / 2;
                if (cx > 0 && cy > 0 && !r.isEmpty()) {
                    String tag = editable ? "input" : (checkable ? "switch" : "btn");
                    sb.append("[#").append(idx[0]++).append(" ").append(tag)
                            .append(" \"").append(label.isEmpty() ? shortId : label).append("\"");
                    if (!shortId.isEmpty() && !shortId.equals(label)) {
                        sb.append(" id=").append(shortId);
                    }
                    if (checkable) {
                        sb.append(" checked=").append(node.isChecked());
                    }
                    sb.append(" @(").append(cx).append(",").append(cy).append(")]\n");
                }
            }
        }

        int count = node.getChildCount();
        for (int i = 0; i < count && sb.length() < MAX_INTERACTIVE_CHARS; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            collectInteractiveNodes(child, sb, depth + 1, idx);
            safeRecycle(child);
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info != null) {
                info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                        | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                        | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
                setServiceInfo(info);
            }
        } catch (Exception ignored) {}
    }

    public static String debugCurrentScreen() {
        if (instance == null) return "Accessibility service is not running.";
        String multiWindow = JarvisScreenHelper.extractAllScreenText(instance);
        if (multiWindow != null && !multiWindow.isEmpty()) return multiWindow;
        return "No readable elements found.";
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || event.getPackageName() == null) return;
        String packageName = event.getPackageName().toString();
        if (youtubeSearchRunning && YOUTUBE_PACKAGE.equals(packageName)) {
            scheduleStep(350, this::continueYouTubeSearch);
        }
    }

    @Override
    public void onInterrupt() {}

    @Override
    public boolean onUnbind(Intent intent) {
        handler.removeCallbacksAndMessages(null);
        youtubeSearchRunning = false;
        pendingYouTubeSearch = null;
        callbackScheduled = false;
        if (instance == this) instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        handler.removeCallbacksAndMessages(null);
        youtubeSearchRunning = false;
        pendingYouTubeSearch = null;
        callbackScheduled = false;
        if (instance == this) instance = null;
    }
}
