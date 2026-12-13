package com.vamshi.ai;

import android.content.Context;
import android.content.SharedPreferences;

public class JarvisPrefs {

    private static final String PREF_NAME = "vamshi_jarvis_prefs";
    private static final String KEY_VOICE_PROFILE = "voice_profile";
    private static final String KEY_LANG_PREF = "language_pref";
    private static final String KEY_STT_LANG = "stt_lang";
    private static final String KEY_DEVIL_THEME = "devil_theme";
    private static final String KEY_SMART_NOTIFS = "smart_notifs";
    private static final String KEY_AUTO_RECEP = "auto_receptionist";

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    public static String getVoiceProfile(Context ctx) {
        return prefs(ctx).getString(KEY_VOICE_PROFILE, "jarvis");
    }

    public static void setVoiceProfile(Context ctx, String voice) {
        String clean = (voice == null || voice.trim().isEmpty()) ? "jarvis" : voice.trim().toLowerCase();
        String langPref = clean.startsWith("telugu") ? "te" : "auto";
        String stt = clean.startsWith("telugu") ? "te-IN" : "en-IN";
        prefs(ctx).edit()
                .putString(KEY_VOICE_PROFILE, clean)
                .putString(KEY_LANG_PREF, langPref)
                .putString(KEY_STT_LANG, stt)
                .apply();
    }

    public static String getLanguagePref(Context ctx) {
        return prefs(ctx).getString(KEY_LANG_PREF, "auto");
    }

    public static String getSttLanguage(Context ctx) {
        return prefs(ctx).getString(KEY_STT_LANG, "en-IN");
    }

    public static String cycleVoiceMode(Context ctx) {
        String cur = getVoiceProfile(ctx);
        String next;
        if ("jarvis".equals(cur)) {
            next = "indian";
        } else if ("indian".equals(cur)) {
            next = "telugu";
        } else {
            next = "jarvis";
        }
        setVoiceProfile(ctx, next);
        return next;
    }

    public static String getVoiceShortLabel(Context ctx) {
        String cur = getVoiceProfile(ctx);
        if ("indian".equals(cur)) return "EN-IN";
        if ("telugu".equals(cur)) return "తెలుగు";
        if ("telugu_female".equals(cur)) return "తె-F";
        return "EN-UK";
    }

    public static boolean isDevilTheme(Context ctx) {
        return prefs(ctx).getBoolean(KEY_DEVIL_THEME, false);
    }

    public static boolean toggleDevilTheme(Context ctx) {
        boolean next = !isDevilTheme(ctx);
        prefs(ctx).edit().putBoolean(KEY_DEVIL_THEME, next).apply();
        return next;
    }

    public static boolean isSmartNotifsEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_SMART_NOTIFS, true);
    }

    public static void setSmartNotifsEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_SMART_NOTIFS, enabled).apply();
    }

    public static boolean isAutoReceptionistEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_AUTO_RECEP, false);
    }

    public static void setAutoReceptionistEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_AUTO_RECEP, enabled).apply();
    }
}
