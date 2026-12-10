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
import java.util.Locale;
import java.util.regex.Pattern;

public class VamshiNotificationListenerService extends NotificationListenerService {

    private static final long DEDUP_WINDOW_MS = 4000;
    private static final Pattern SENSITIVE_PATTERN = Pattern.compile(
            "\\b(otp|one[-\\s]?time\\s+password|verification\\s+code|security\\s+code"
                    + "|login\\s+code|auth\\s+code|passcode|cvv|mpin|upi\\s+pin"
                    + "|do\\s+not\\s+share)\\b",
            Pattern.CASE_INSENSITIVE);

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

    @Override
    public void onCreate() {
        super.onCreate();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        textToSpeech = new TextToSpeech(this, status -> {
            if (status == TextToSpeech.SUCCESS && textToSpeech != null) {
                textToSpeech.setLanguage(Locale.US);
                ttsReady = true;
            }
        });
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;

        // Ignore our own "Listening for Vamshi..." notification.
        if (getPackageName().equals(sbn.getPackageName())) return;

        Notification notification = sbn.getNotification();
        if (notification == null) return;

        if (captureDialerCallerHint(sbn, notification)) {
            return;
        }

        // Ignore ongoing notifications (downloads, music bars, timers, system monitors).
        if (sbn.isOngoing()) return;

        // Don't talk over active phone/VoIP calls.
        if (isInCall()) return;

        // Ignore group summaries (e.g. "5 new messages") that duplicate individual alerts.
        if ((notification.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;

        // Ignore media controls, progress bars, and low-level system status alerts.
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

        // Skip duplicate re-fires within 4 seconds.
        String key = sbn.getPackageName() + "|" + title + "|" + text;
        long now = System.currentTimeMillis();
        if (key.equals(lastSpokenKey) && (now - lastSpokenTime) < DEDUP_WINDOW_MS) {
            return;
        }
        lastSpokenKey = key;
        lastSpokenTime = now;

        String appLabel = getAppLabel(sbn.getPackageName());
        String combined = title + " " + text;
        String toSpeak;
        if (SENSITIVE_PATTERN.matcher(combined).find()) {
            toSpeak = "Sensitive notification from " + appLabel + ". Content hidden.";
        } else {
            toSpeak = "Notification from " + appLabel;
            if (!title.isEmpty()) toSpeak += ": " + title;
            if (!text.isEmpty()) toSpeak += ". " + text;
        }

        if (textToSpeech != null && ttsReady) {
            textToSpeech.speak(
                    toSpeak,
                    TextToSpeech.QUEUE_ADD,
                    null,
                    "vamshi_notif_" + now);
        }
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
