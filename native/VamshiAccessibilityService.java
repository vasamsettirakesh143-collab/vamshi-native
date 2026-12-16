package com.vamshi.ai;

import android.Manifest;
import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Path;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import androidx.core.content.ContextCompat;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class VamshiAccessibilityService extends AccessibilityService {

    private static volatile VamshiAccessibilityService instance;
    private static final String SELF_PACKAGE = "com.vamshi.ai";
    private static final String YOUTUBE_PACKAGE = "com.google.android.youtube";
    private static final long SEARCH_TIMEOUT_MS = 12000;
    private static final int MAX_DEPTH = 28;
    private static final int MAX_INTERACTIVE_CHARS = 4200;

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

    @SuppressWarnings("deprecation")
    public static int[] getScreenDimensions() {
        int width = 1080;
        int height = 2400;
        if (instance == null) {
            return new int[]{width, height};
        }
        try {
            WindowManager wm = (WindowManager) instance.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Rect b = wm.getCurrentWindowMetrics().getBounds();
                    if (b.width() > 0 && b.height() > 0) {
                        return new int[]{b.width(), b.height()};
                    }
                } else {
                    DisplayMetrics dm = new DisplayMetrics();
                    android.view.Display d = wm.getDefaultDisplay();
                    if (d != null) {
                        d.getRealMetrics(dm);
                        if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                            return new int[]{dm.widthPixels, dm.heightPixels};
                        }
                    }
                }
            }
            DisplayMetrics dm = instance.getResources().getDisplayMetrics();
            if (dm != null && dm.widthPixels > 0 && dm.heightPixels > 0) {
                return new int[]{dm.widthPixels, dm.heightPixels};
            }
        } catch (Exception ignored) {}
        return new int[]{width, height};
    }

    private AccessibilityNodeInfo getActiveAppRoot(boolean preferNonSelf) {
        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows != null && !windows.isEmpty()) {
                AccessibilityNodeInfo firstAppRoot = null;
                AccessibilityNodeInfo activeAppRoot = null;
                for (AccessibilityWindowInfo w : windows) {
                    if (w == null || w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) {
                        continue;
                    }
                    AccessibilityNodeInfo root = w.getRoot();
                    if (root == null) continue;
                    CharSequence pkgSeq = root.getPackageName();
                    String pkg = pkgSeq != null ? pkgSeq.toString() : "";
                    boolean isSelf = SELF_PACKAGE.equals(pkg);

                    if (preferNonSelf && !isSelf) {
                        if (w.isActive()) {
                            safeRecycle(firstAppRoot);
                            safeRecycle(activeAppRoot);
                            return root;
                        }
                        if (firstAppRoot == null) {
                            firstAppRoot = root;
                            continue;
                        }
                    } else if (!preferNonSelf && w.isActive()) {
                        safeRecycle(firstAppRoot);
                        safeRecycle(activeAppRoot);
                        return root;
                    } else if (activeAppRoot == null && w.isActive()) {
                        activeAppRoot = root;
                        continue;
                    }
                    safeRecycle(root);
                }
                if (firstAppRoot != null) {
                    safeRecycle(activeAppRoot);
                    return firstAppRoot;
                }
                if (activeAppRoot != null) {
                    return activeAppRoot;
                }
            }
        } catch (Exception ignored) {}
        try {
            return getRootInActiveWindow();
        } catch (Exception ignored) {
            return null;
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
        String cleanQuery = query.trim();

        // Priority 1: Direct YouTube Search Deep Link (instant, reliable across all YouTube versions).
        try {
            Uri searchUri = Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(cleanQuery));
            Intent ytIntent = new Intent(Intent.ACTION_VIEW, searchUri);
            ytIntent.setPackage(YOUTUBE_PACKAGE);
            ytIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            if (ytIntent.resolveActivity(instance.getPackageManager()) != null) {
                instance.startActivity(ytIntent);
                return true;
            }
        } catch (Exception ignored) {}

        // Priority 2: Launch YouTube app & drive UI via Accessibility.
        pendingYouTubeSearch = cleanQuery;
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

        AccessibilityNodeInfo root = getActiveAppRoot(true);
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

            AccessibilityNodeInfo searchBtn = findNode(root, "search", false);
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

        AccessibilityNodeInfo root = getActiveAppRoot(true);
        if (root == null) {
            retryYouTubeSearch();
            return;
        }

        try {
            AccessibilityNodeInfo editable = findEditableNode(root);
            if (editable == null) {
                editable = findNode(root, "search youtube", false);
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
        AccessibilityNodeInfo root = getActiveAppRoot(true);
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
                AccessibilityNodeInfo search = findNode(root, "search", true);
                if (search != null && clickNodeOrGesture(search)) {
                    finishYouTubeSearch();
                    return;
                }

                AccessibilityNodeInfo go = findNode(root, "go", true);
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

    private AccessibilityNodeInfo findNode(AccessibilityNodeInfo node, String target, boolean skipEditable) {
        if (node == null || target == null) return null;
        String targetLower = target.toLowerCase(Locale.US);

        if (!(skipEditable && node.isEditable()) && node.isVisibleToUser()) {
            CharSequence text = node.getText();
            if (text != null && text.toString().toLowerCase(Locale.US).contains(targetLower)) {
                return node;
            }
            CharSequence description = node.getContentDescription();
            if (description != null && description.toString().toLowerCase(Locale.US).contains(targetLower)) {
                return node;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                CharSequence hint = node.getHintText();
                if (hint != null && hint.toString().toLowerCase(Locale.US).contains(targetLower)) {
                    return node;
                }
            }
            String viewId = node.getViewIdResourceName();
            if (viewId != null && viewId.toLowerCase(Locale.US).contains(targetLower)) {
                return node;
            }
        }

        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            AccessibilityNodeInfo result = findNode(child, target, skipEditable);
            if (result != null) {
                if (result != child) safeRecycle(child);
                return result;
            }
            safeRecycle(child);
        }
        return null;
    }

    private static class ScoredNode {
        AccessibilityNodeInfo node;
        int score;
    }

    private void findBestMatchNode(AccessibilityNodeInfo node, String targetLower, ScoredNode best, int depth) {
        if (node == null || depth > MAX_DEPTH || !node.isVisibleToUser()) return;
        int score = scoreNodeMatch(node, targetLower);
        if (score > best.score) {
            if (best.node != null) safeRecycle(best.node);
            best.node = AccessibilityNodeInfo.obtain(node);
            best.score = score;
        }
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            findBestMatchNode(child, targetLower, best, depth + 1);
            safeRecycle(child);
        }
    }

    private int scoreNodeMatch(AccessibilityNodeInfo node, String targetLower) {
        String text = node.getText() != null ? node.getText().toString().trim().toLowerCase(Locale.US) : "";
        String desc = node.getContentDescription() != null
                ? node.getContentDescription().toString().trim().toLowerCase(Locale.US) : "";
        String hint = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.getHintText() != null)
                ? node.getHintText().toString().trim().toLowerCase(Locale.US) : "";
        String viewId = node.getViewIdResourceName() != null
                ? node.getViewIdResourceName().toLowerCase(Locale.US) : "";
        String shortId = viewId.contains("/") ? viewId.substring(viewId.lastIndexOf('/') + 1) : viewId;

        int matchScore = 0;
        if (text.equals(targetLower) || desc.equals(targetLower)) {
            matchScore = 100;
        } else if (text.startsWith(targetLower) || desc.startsWith(targetLower)) {
            matchScore = 80;
        } else if (text.contains(targetLower) || desc.contains(targetLower)) {
            matchScore = 65;
        } else if (hint.equals(targetLower) || shortId.equals(targetLower)) {
            matchScore = 55;
        } else if (hint.contains(targetLower) || shortId.contains(targetLower)) {
            matchScore = 45;
        } else if (node.isClickable()) {
            String snippet = collectChildLabelSnippet(node, 0).toLowerCase(Locale.US);
            if (snippet.equals(targetLower)) {
                matchScore = 85;
            } else if (snippet.contains(targetLower)) {
                matchScore = 58;
            }
        }
        if (matchScore == 0) return 0;

        if (hasClickableAncestor(node)) {
            matchScore += 25;
        }
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        int[] dims = getScreenDimensions();
        if (!r.isEmpty() && r.centerX() > 0 && r.centerY() > 0
                && r.centerX() < dims[0] && r.centerY() < dims[1]) {
            matchScore += 15;
        } else {
            matchScore -= 40;
        }
        if (!node.isEnabled()) {
            matchScore -= 30;
        }
        return matchScore;
    }

    private boolean hasClickableAncestor(AccessibilityNodeInfo node) {
        if (node == null) return false;
        if (node.isClickable()) return true;
        AccessibilityNodeInfo current = node.getParent();
        int hops = 0;
        while (current != null && hops < 5) {
            boolean clickable = current.isClickable();
            AccessibilityNodeInfo parent = current.getParent();
            safeRecycle(current);
            if (clickable) {
                safeRecycle(parent);
                return true;
            }
            current = parent;
            hops++;
        }
        if (current != null) safeRecycle(current);
        return false;
    }

    private AccessibilityNodeInfo findEditableNode(AccessibilityNodeInfo node) {
        if (node == null || !node.isVisibleToUser()) return null;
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
            if (current.isClickable() && current.isEnabled()) {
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
        if (current != null && current != node) safeRecycle(current);
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        int[] dims = getScreenDimensions();
        Rect visible = new Rect(0, 0, Math.max(1, dims[0]), Math.max(1, dims[1]));
        if (bounds.intersect(visible) && !bounds.isEmpty()) {
            return tapXY(bounds.centerX(), bounds.centerY());
        }
        return false;
    }

    public static boolean clickText(String text) {
        if (instance == null || text == null || text.trim().isEmpty()) {
            return false;
        }
        AccessibilityNodeInfo root = instance.getActiveAppRoot(true);
        if (root == null) return false;

        try {
            String target = text.trim();
            if ("send".equalsIgnoreCase(target) && clickWhatsAppSend()) {
                return true;
            }
            ScoredNode best = new ScoredNode();
            instance.findBestMatchNode(root, target.toLowerCase(Locale.US), best, 0);
            if (best.node != null) {
                try {
                    if (instance.clickNodeOrGesture(best.node)) {
                        return true;
                    }
                } finally {
                    safeRecycle(best.node);
                }
            }

            List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByText(target);
            if (nodes != null && !nodes.isEmpty()) {
                for (AccessibilityNodeInfo node : nodes) {
                    if (node != null && node.isVisibleToUser() && instance.clickNodeOrGesture(node)) {
                        return true;
                    }
                }
            }
            AccessibilityNodeInfo fallback = instance.findNode(root, target, false);
            if (fallback != null) {
                return instance.clickNodeOrGesture(fallback);
            }
            return false;
        } finally {
            safeRecycle(root);
        }
    }

    public static boolean clickWhatsAppSend() {
        if (instance == null) return false;
        AccessibilityNodeInfo root = instance.getActiveAppRoot(true);
        if (root == null) return false;
        try {
            CharSequence pkgSeq = root.getPackageName();
            String pkg = pkgSeq != null ? pkgSeq.toString() : "";
            if (!"com.whatsapp".equals(pkg) && !"com.whatsapp.w4b".equals(pkg)) {
                return false;
            }
            AccessibilityNodeInfo sendById = instance.findWhatsAppSendNode(root, true, 0);
            if (sendById != null) {
                try {
                    if (instance.clickNodeOrGesture(sendById)) return true;
                } finally {
                    safeRecycle(sendById);
                }
            }
            AccessibilityNodeInfo sendByDesc = instance.findWhatsAppSendNode(root, false, 0);
            if (sendByDesc != null) {
                try {
                    if (instance.clickNodeOrGesture(sendByDesc)) return true;
                } finally {
                    safeRecycle(sendByDesc);
                }
            }
            return false;
        } finally {
            safeRecycle(root);
        }
    }

    private AccessibilityNodeInfo findWhatsAppSendNode(AccessibilityNodeInfo node, boolean byIdOnly, int depth) {
        if (node == null || depth > MAX_DEPTH || !node.isVisibleToUser()) return null;
        if (!node.isEditable() && node.isEnabled() && (node.isClickable() || hasClickableAncestor(node))) {
            String viewId = node.getViewIdResourceName() != null
                    ? node.getViewIdResourceName().toLowerCase(Locale.US) : "";
            String shortId = viewId.contains("/") ? viewId.substring(viewId.lastIndexOf('/') + 1) : viewId;
            if (byIdOnly) {
                if ("send".equals(shortId)) {
                    return AccessibilityNodeInfo.obtain(node);
                }
            } else if (!"voice_note_btn".equals(shortId)) {
                String desc = node.getContentDescription() != null
                        ? node.getContentDescription().toString().trim().toLowerCase(Locale.US) : "";
                if ("send".equals(desc)) {
                    return AccessibilityNodeInfo.obtain(node);
                }
            }
        }
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            AccessibilityNodeInfo found = findWhatsAppSendNode(child, byIdOnly, depth + 1);
            safeRecycle(child);
            if (found != null) return found;
        }
        return null;
    }

    public static boolean typeText(String text) {
        return typeText(text, -1, -1, false);
    }
    private boolean pasteTextIntoNode(AccessibilityNodeInfo node, String text) {
        if (node == null || text == null) return false;
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean copied = new AtomicBoolean(false);
        Runnable clipTask = () -> {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("vamshi_input", text));
                    copied.set(true);
                }
            } catch (Exception ignored) {
            } finally {
                latch.countDown();
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            clipTask.run();
        } else {
            handler.post(clipTask);
            try { latch.await(500, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
        }
        if (!copied.get()) return false;
        return node.performAction(AccessibilityNodeInfo.ACTION_PASTE);
    }

    private boolean tryClickImeWindowAction() {
        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows == null) return false;
            for (AccessibilityWindowInfo w : windows) {
                if (w == null || w.getType() != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue;
                AccessibilityNodeInfo imeRoot = w.getRoot();
                if (imeRoot == null) continue;
                try {
                    String[] keys = new String[]{"search", "go", "send", "done", "enter", "next"};
                    for (String k : keys) {
                        AccessibilityNodeInfo keyNode = findNode(imeRoot, k, true);
                        if (keyNode != null && clickNodeOrGesture(keyNode)) {
                            return true;
                        }
                    }
                    Rect imeBounds = new Rect();
                    w.getBoundsInScreen(imeBounds);
                    if (!imeBounds.isEmpty() && imeBounds.width() > 200 && imeBounds.height() > 120) {
                        int actionX = Math.round(imeBounds.right - imeBounds.width() * 0.085f);
                        int actionY = Math.round(imeBounds.bottom - imeBounds.height() * 0.14f);
                        return tapXY(actionX, actionY);
                    }
                } finally {
                    safeRecycle(imeRoot);
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    public static boolean typeText(String text, int targetX, int targetY, boolean submit) {
        if (instance == null || text == null) {
            return false;
        }
        if (targetX > 0 && targetY > 0) {
            tapXY(targetX, targetY);
        }

        AccessibilityNodeInfo root = null;
        AccessibilityNodeInfo focusedNode = null;
        int attempts = (targetX > 0 && targetY > 0) ? 9 : 2;
        for (int i = 0; i < attempts; i++) {
            if (i > 0 || (targetX > 0 && targetY > 0)) {
                try { Thread.sleep(210); } catch (InterruptedException ignored) {}
            }
            safeRecycle(root);
            root = instance.getActiveAppRoot(true);
            if (root == null) continue;
            focusedNode = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (focusedNode == null || !focusedNode.isEditable()) {
                focusedNode = instance.findEditableNode(root);
            }
            if (focusedNode != null) break;
        }

        if (root == null || focusedNode == null) {
            safeRecycle(root);
            return false;
        }

        try {
            if (!focusedNode.isFocused()) {
                focusedNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                focusedNode.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            }
            Bundle arguments = new Bundle();
            arguments.putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    text);
            boolean setOk = focusedNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments);
            if (!setOk) {
                setOk = instance.pasteTextIntoNode(focusedNode, text);
            }
            if (!setOk) return false;

            if (submit) {
                try { Thread.sleep(260); } catch (InterruptedException ignored) {}
                CharSequence rootPkgSeq = root.getPackageName();
                String rootPkg = rootPkgSeq != null ? rootPkgSeq.toString() : "";
                if (("com.whatsapp".equals(rootPkg) || "com.whatsapp.w4b".equals(rootPkg))
                        && clickWhatsAppSend()) {
                    return true;
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    boolean enterOk = focusedNode.performAction(
                            AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
                    if (enterOk) return true;
                }
                AccessibilityNodeInfo submitRoot = instance.getActiveAppRoot(true);
                if (submitRoot != null) {
                    try {
                        String[] btnLabels = new String[]{"send", "search", "go", "submit", "done"};
                        for (String lbl : btnLabels) {
                            AccessibilityNodeInfo btn = instance.findNode(submitRoot, lbl, true);
                            if (btn != null && instance.clickNodeOrGesture(btn)) {
                                return true;
                            }
                        }
                    } finally {
                        safeRecycle(submitRoot);
                    }
                }
                if (instance.tryClickImeWindowAction()) {
                    return true;
                }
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
        AccessibilityNodeInfo root = instance.getActiveAppRoot(true);
        if (root == null) return false;
        try {
            AccessibilityNodeInfo result = instance.findNode(root, text, false);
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

            if (Looper.myLooper() == Looper.getMainLooper()) {
                return instance.dispatchGesture(gesture, null, null);
            }
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicBoolean completed = new AtomicBoolean(false);
            final AtomicBoolean cancelled = new AtomicBoolean(false);
            boolean dispatched = instance.dispatchGesture(gesture, new GestureResultCallback() {
                @Override
                public void onCompleted(GestureDescription gestureDescription) {
                    completed.set(true);
                    latch.countDown();
                }

                @Override
                public void onCancelled(GestureDescription gestureDescription) {
                    cancelled.set(true);
                    latch.countDown();
                }
            }, instance.handler);
            if (!dispatched) return false;
            try {
                latch.await(600, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {}
            return completed.get() || !cancelled.get();
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean scrollScreen(String direction) {
        if (instance == null) return false;
        String dir = direction == null ? "down" : direction.toLowerCase(Locale.US).trim();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                int[] dims = getScreenDimensions();
                int w = dims[0];
                int h = dims[1];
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
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    if (instance.dispatchGesture(gesture, null, null)) {
                        return true;
                    }
                } else {
                    final CountDownLatch latch = new CountDownLatch(1);
                    final AtomicBoolean completed = new AtomicBoolean(false);
                    boolean dispatched = instance.dispatchGesture(gesture, new GestureResultCallback() {
                        @Override
                        public void onCompleted(GestureDescription gestureDescription) {
                            completed.set(true);
                            latch.countDown();
                        }

                        @Override
                        public void onCancelled(GestureDescription gestureDescription) {
                            latch.countDown();
                        }
                    }, instance.handler);
                    if (dispatched) {
                        try { latch.await(700, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
                        return true;
                    }
                }
            } catch (Exception ignored) {}
        }

        AccessibilityNodeInfo root = instance.getActiveAppRoot(true);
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
            root = instance.getActiveAppRoot(true);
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
            root = instance.getActiveAppRoot(true);
            if (root == null) return "";
            int[] dims = getScreenDimensions();
            StringBuilder sb = new StringBuilder();
            sb.append("[SCREEN ").append(dims[0]).append("x").append(dims[1]).append("]\n");
            int[] idx = new int[]{1};
            collectInteractiveNodes(root, sb, 0, idx, dims[0], dims[1]);
            return sb.toString().trim();
        } catch (Exception e) {
            return "";
        } finally {
            safeRecycle(root);
        }
    }

    private static String collectChildLabelSnippet(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 6) return "";
        StringBuilder snippet = new StringBuilder();
        int count = Math.min(node.getChildCount(), 14);
        for (int i = 0; i < count && snippet.length() < 90; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            try {
                if (!child.isVisibleToUser()) continue;
                CharSequence t = child.getText();
                if (t == null || t.length() == 0) t = child.getContentDescription();
                if ((t == null || t.length() == 0) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    t = child.getHintText();
                }
                if (t != null && t.length() > 0) {
                    String s = t.toString().replaceAll("\\s+", " ").trim();
                    if (!s.isEmpty()) {
                        if (snippet.length() > 0) snippet.append(" - ");
                        snippet.append(s);
                    }
                } else {
                    String nested = collectChildLabelSnippet(child, depth + 1);
                    if (!nested.isEmpty()) {
                        if (snippet.length() > 0) snippet.append(" - ");
                        snippet.append(nested);
                    }
                }
            } finally {
                safeRecycle(child);
            }
        }
        String out = snippet.toString().trim();
        return out.length() > 82 ? out.substring(0, 82) : out;
    }

    private static void collectInteractiveNodes(
            AccessibilityNodeInfo node,
            StringBuilder sb,
            int depth,
            int[] idx,
            int screenW,
            int screenH) {
        if (node == null || depth > MAX_DEPTH || sb.length() >= MAX_INTERACTIVE_CHARS) return;
        if (!node.isVisibleToUser()) return;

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
            if (label.isEmpty() && (clickable || checkable)) {
                label = collectChildLabelSnippet(node, 0);
            }
            String resId = node.getViewIdResourceName();
            String shortId = "";
            if (resId != null && resId.contains("/")) {
                shortId = resId.substring(resId.lastIndexOf('/') + 1);
            }
            if (!label.isEmpty() || editable || !shortId.isEmpty()) {
                if (label.length() > 85) label = label.substring(0, 85);
                Rect r = new Rect();
                node.getBoundsInScreen(r);
                if (!r.isEmpty() && r.right > 0 && r.bottom > 0 && r.left < screenW && r.top < screenH) {
                    int w = Math.max(0, r.right - r.left);
                    int h = Math.max(0, r.bottom - r.top);
                    int cx = Math.max(1, Math.min(screenW - 1, (r.left + r.right) / 2));
                    int cy = Math.max(1, Math.min(screenH - 1, (r.top + r.bottom) / 2));
                    boolean isCard = clickable && !editable && !checkable && w >= (screenW * 0.45f) && h >= 130;
                    String tag = editable ? "input" : (checkable ? "switch" : (isCard ? "card" : "btn"));
                    sb.append("[#").append(idx[0]++).append(" ").append(tag)
                            .append(" \"").append(label.isEmpty() ? shortId : label).append("\"");
                    if (isCard) {
                        sb.append(" ").append(w).append("x").append(h);
                    }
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
            collectInteractiveNodes(child, sb, depth + 1, idx, screenW, screenH);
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

    public static boolean playFirstYouTubeVideo() {
        if (instance == null) return false;
        int[] dims = getScreenDimensions();
        int screenW = dims[0];
        int screenH = dims[1];

        for (int attempt = 0; attempt < 5; attempt++) {
            if (attempt > 0) {
                try { Thread.sleep(450); } catch (InterruptedException ignored) {}
            }
            AccessibilityNodeInfo root = instance.getActiveAppRoot(true);
            if (root == null) continue;
            try {
                CharSequence pkgSeq = root.getPackageName();
                String pkg = pkgSeq != null ? pkgSeq.toString() : "";
                if (!YOUTUBE_PACKAGE.equals(pkg)) continue;

                ScoredNode best = new ScoredNode();
                findBestYouTubeVideoNode(root, best, screenW, screenH, 0);
                if (best.node != null) {
                    try {
                        if (instance.clickNodeOrGesture(best.node)) {
                            return true;
                        }
                    } finally {
                        safeRecycle(best.node);
                    }
                }
            } finally {
                safeRecycle(root);
            }
        }
        return false;
    }

    private static void findBestYouTubeVideoNode(
            AccessibilityNodeInfo node,
            ScoredNode best,
            int screenW,
            int screenH,
            int depth) {
        if (node == null || depth > MAX_DEPTH) return;
        if (!node.isVisibleToUser()) return;

        if (node.isClickable() && node.isEnabled() && !node.isEditable()) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            int w = r.right - r.left;
            int h = r.bottom - r.top;
            if (!r.isEmpty()
                    && r.top >= Math.round(screenH * 0.12f)
                    && r.bottom <= Math.round(screenH * 0.92f)
                    && w >= Math.round(screenW * 0.45f)
                    && h >= Math.round(screenH * 0.065f)) {
                String label = "";
                if (node.getContentDescription() != null) {
                    label = node.getContentDescription().toString();
                } else if (node.getText() != null) {
                    label = node.getText().toString();
                }
                if (label.trim().isEmpty()) {
                    label = collectChildLabelSnippet(node, 0);
                }
                String lower = label.trim().toLowerCase(Locale.US);
                boolean skip = lower.startsWith("sponsored")
                        || lower.contains("ad ·")
                        || lower.contains("visit advertiser")
                        || lower.equals("play video")
                        || lower.equals("shorts")
                        || lower.startsWith("shorts ")
                        || lower.contains(" - shorts")
                        || lower.equals("filters")
                        || lower.startsWith("action menu")
                        || lower.equals("voice search")
                        || lower.equals("search youtube")
                        || lower.equals("subscribe")
                        || lower.equals("like")
                        || lower.equals("share");
                if (!skip && !lower.trim().isEmpty()) {
                    int score = 1000 - Math.round((r.top / (float) Math.max(1, screenH)) * 400f);
                    if (lower.matches(".*\\b\\d+:\\d+\\b.*")
                            || lower.contains("views")
                            || lower.contains("ago")
                            || lower.contains("minutes")
                            || lower.contains("seconds")) {
                        score += 220;
                    }
                    if (h >= Math.round(screenH * 0.18f)) {
                        score += 120;
                    }
                    if (score > best.score) {
                        best.score = score;
                        safeRecycle(best.node);
                        best.node = AccessibilityNodeInfo.obtain(node);
                    }
                }
            }
        }

        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            findBestYouTubeVideoNode(child, best, screenW, screenH, depth + 1);
            safeRecycle(child);
        }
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
