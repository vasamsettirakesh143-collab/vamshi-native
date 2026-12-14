package com.vamshi.ai;

import android.app.Notification;
import android.app.Person;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.speech.tts.TextToSpeech;

import java.util.ArrayList;
import java.util.LinkedList;
import java.util.Locale;
import java.util.regex.Pattern;

public class VamshiNotificationListenerService extends NotificationListenerService {

    private static final long DEDUP_WINDOW_MS = 4000;
    private static final int MAX_RECENT_NOTIFS = 10;

    private static final Pattern SENSITIVE_PATTERN = Pattern.compile(
            "\\b(otp|one[-\\s]?time\\s+password|verification\\s+code|security\\s+code"
                    + "|login\\s+code|auth\\s+code|passcode|cvv|mpin|upi\\s+pin"
                    + "|do\\s+not\\s+share)\\b",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern PROMO_PATTERN = Pattern.compile(
            "\\b(sale|discount|offer|%\\s*off|cashback|win\\s+now|limited\\s+time"
                    + "|subscribe|promo|coupon|deal\\s+of\\s+the\\s+day)\\b",
            Pattern.CASE_INSENSITIVE);

    private static final LinkedList<String> recentNotifications = new LinkedList<>();
    private static volatile String latestDialerCallerName = "";
    private static volatile long latestDialerCallerAt = 0L;

    private TextToSpeech textToSpeech;
    private AudioManager audioManager;
    private boolean ttsReady = false;
    private String lastSpokenKey = "";
    private long lastSpokenTime = 0;

    public static String getRecentCallerName(long maxAgeMs) {
        String name = latestDialerCallerName;
        if (name == null || name.isEmpty()) return "";
        if ((System.currentTimeMillis() - latestDialerCallerAt) > maxAgeMs) {
            return "";
        }
        return name;
    }

    public static void clearRecentCallerName() {
        latestDialerCallerName = "";
        latestDialerCallerAt = 0L;
    }

    public static synchronized String getRecentNotificationsSummary() {
        if (recentNotifications.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (int i = recentNotifications.size() - 1; i >= 0 && count < 6; i--, count++) {
            sb.append(recentNotifications.get(i)).append("; ");
        }
        return sb.toString().trim();
    }

    private static synchronized void recordNotification(String appLabel, String title, String text) {
        String entry = appLabel + (title.isEmpty() ? "" : " (" + title + ")")
                + (text.isEmpty() ? "" : ": " + text);
        if (entry.length() > 140) entry = entry.substring(0, 140);
        if (!recentNotifications.isEmpty() && entry.equals(recentNotifications.getLast())) {
            return;
        }
        recentNotifications.addLast(entry);
        while (recentNotifications.size() > MAX_RECENT_NOTIFS) {
            recentNotifications.removeFirst();
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        textToSpeech = new TextToSpeech(this, status -> {
            if (status == TextToSpeech.SUCCESS && textToSpeech != null) {
                textToSpeech.setLanguage(new Locale("en", "IN"));
                ttsReady = true;
            }
        });
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;
        if (getPackageName().equals(sbn.getPackageName())) return;

        Notification notification = sbn.getNotification();
        if (notification == null) return;

        if (captureDialerCallerHint(sbn, notification)) {
            return;
        }

        if (sbn.isOngoing()) return;
        if (isInCall()) return;
        if ((notification.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;

        if (Notification.CATEGORY_TRANSPORT.equals(notification.category)
                || Notification.CATEGORY_PROGRESS.equals(notification.category)
                || Notification.CATEGORY_SYSTEM.equals(notification.category)
                || Notification.CATEGORY_CALL.equals(notification.category)) {
            return;
        }

        Bundle extras = notification.extras;
        if (extras == null) return;

        CharSequence titleChars = extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence textChars = extras.getCharSequence(Notification.EXTRA_TEXT);
        String title = titleChars != null ? titleChars.toString().trim() : "";
        String text = textChars != null ? textChars.toString().trim() : "";
        if (title.isEmpty() && text.isEmpty()) return;

        String key = sbn.getPackageName() + "|" + title + "|" + text;
        long now = System.currentTimeMillis();
        if (key.equals(lastSpokenKey) && (now - lastSpokenTime) < DEDUP_WINDOW_MS) {
            return;
        }
        lastSpokenKey = key;
        lastSpokenTime = now;

        String appLabel = getAppLabel(sbn.getPackageName());
        String combined = title + " " + text;
        boolean isSensitive = SENSITIVE_PATTERN.matcher(combined).find();
        recordNotification(appLabel, title, isSensitive ? "[Sensitive OTP hidden]" : text);

        // Respect phone Silent / Vibrate mode before speaking aloud.
        if (audioManager != null && audioManager.getRingerMode() != AudioManager.RINGER_MODE_NORMAL) {
            return;
        }

        // When Smart Notification Filtering is ON, skip marketing spam & low-priority noise.
        if (JarvisPrefs.isSmartNotifsEnabled(this)) {
            if (Notification.CATEGORY_PROMO.equals(notification.category)
                    || Notification.CATEGORY_SOCIAL.equals(notification.category)
                    || Notification.CATEGORY_RECOMMENDATION.equals(notification.category)
                    || PROMO_PATTERN.matcher(combined).find()) {
                return;
            }
            String pkgLower = sbn.getPackageName() != null
                    ? sbn.getPackageName().toLowerCase(Locale.US)
                    : "";
            boolean importantApp = Notification.CATEGORY_MESSAGE.equals(notification.category)
                    || Notification.CATEGORY_EMAIL.equals(notification.category)
                    || Notification.CATEGORY_ALARM.equals(notification.category)
                    || Notification.CATEGORY_REMINDER.equals(notification.category)
                    || pkgLower.contains("whatsapp")
                    || pkgLower.contains("messaging")
                    || pkgLower.contains("mms")
                    || pkgLower.contains("gmail")
                    || pkgLower.contains("telegram")
                    || pkgLower.contains("instagram")
                    || pkgLower.contains("phonepe")
                    || pkgLower.contains("gpay")
                    || pkgLower.contains("paytm");
            if (!importantApp && !isSensitive) {
                return;
            }
        }

        String toSpeak;
        if (isSensitive) {
            toSpeak = "Sensitive notification from " + appLabel + ". Content hidden.";
        } else {
            toSpeak = "Notification from " + appLabel;
            if (!title.isEmpty()) toSpeak += ": " + title;
            if (!text.isEmpty()) toSpeak += ". " + text;
        }

        if (textToSpeech != null && ttsReady) {
            applyTtsLocale(toSpeak);
            textToSpeech.speak(
                    toSpeak,
                    TextToSpeech.QUEUE_ADD,
                    null,
                    "vamshi_notif_" + now);
        }
    }

    private void applyTtsLocale(String text) {
        try {
            boolean hasTelugu = text != null && text.matches(".*[\\u0C00-\\u0C7F].*");
            String profile = JarvisPrefs.getVoiceProfile(this);
            if (hasTelugu || profile.startsWith("telugu")) {
                int res = textToSpeech.setLanguage(new Locale("te", "IN"));
                if (res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED) {
                    return;
                }
            }
            if ("jarvis".equals(profile)) {
                textToSpeech.setLanguage(Locale.UK);
            } else {
                textToSpeech.setLanguage(new Locale("en", "IN"));
            }
        } catch (Exception ignored) {}
    }

    @SuppressWarnings("deprecation")
    private boolean captureDialerCallerHint(StatusBarNotification sbn, Notification notification) {
        String pkg = sbn.getPackageName() != null
                ? sbn.getPackageName().toLowerCase(Locale.US)
                : "";
        boolean isCallCategory = Notification.CATEGORY_CALL.equals(notification.category);
        boolean isDialerPkg = pkg.contains("dialer")
                || pkg.contains("incallui")
                || pkg.contains("telecom");

        if (!isCallCategory && !isDialerPkg) {
            return false;
        }

        Bundle extras = notification.extras;
        if (extras != null) {
            String candidate = "";
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    ArrayList<Person> people = extras.getParcelableArrayList(Notification.EXTRA_PEOPLE_LIST);
                    if (people != null) {
                        for (Person person : people) {
                            if (person != null && person.getName() != null) {
                                String pname = person.getName().toString().trim();
                                if (isValidCallerHint(pname)) {
                                    candidate = pname;
                                    break;
                                }
                            }
                        }
                    }
                } catch (Exception ignored) {}
            }
            if (candidate.isEmpty()) {
                String title = readExtraString(extras, Notification.EXTRA_TITLE);
                if (isValidCallerHint(title)) {
                    candidate = title;
                }
            }
            if (candidate.isEmpty()) {
                String text = readExtraString(extras, Notification.EXTRA_TEXT);
                if (isValidCallerHint(text)) {
                    candidate = text;
                }
            }
            if (candidate.isEmpty()) {
                String sub = readExtraString(extras, Notification.EXTRA_SUB_TEXT);
                if (isValidCallerHint(sub)) {
                    candidate = sub;
                }
            }

            if (!candidate.isEmpty()) {
                latestDialerCallerName = candidate;
                latestDialerCallerAt = System.currentTimeMillis();
            }
        }
        return true;
    }

    private String readExtraString(Bundle extras, String key) {
        CharSequence cs = extras.getCharSequence(key);
        return cs != null ? cs.toString().trim() : "";
    }

    private boolean isValidCallerHint(String value) {
        if (value == null) return false;
        String v = value.trim();
        if (v.length() < 2) return false;
        String lower = v.toLowerCase(Locale.US);
        if (lower.contains("incoming call")
                || lower.contains("ongoing call")
                || lower.contains("active call")
                || lower.contains("call in progress")
                || lower.contains("tap to return")
                || lower.contains("swipe to answer")
                || lower.contains("answering")
                || lower.equals("dialing")
                || lower.equals("calling")
                || lower.equals("ringing")
                || lower.equals("phone")
                || lower.equals("voice call")
                || lower.equals("wi-fi call")
                || lower.equals("sim 1")
                || lower.equals("sim 2")
                || lower.equals("hd")) {
            return false;
        }
        return !v.matches("^\\d{1,2}:\\d{2}(:\\d{2})?$");
    }

    private boolean isInCall() {
        if (audioManager == null) return false;
        int mode = audioManager.getMode();
        return mode == AudioManager.MODE_IN_CALL
                || mode == AudioManager.MODE_IN_COMMUNICATION;
    }

    private String getAppLabel(String packageName) {
        try {
            PackageManager pm = getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString();
        } catch (Exception e) {
            return packageName;
        }
    }

    @Override
    public void onDestroy() {
        ttsReady = false;
        if (textToSpeech != null) {
            try {
                textToSpeech.shutdown();
            } catch (Exception ignored) {}
            textToSpeech = null;
        }
        super.onDestroy();
    }
}
