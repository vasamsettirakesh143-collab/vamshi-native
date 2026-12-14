package com.vamshi.ai;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class AppLauncherUtil {

    private static final Map<String, String[]> APP_ALIASES = new HashMap<>();

    static {
        APP_ALIASES.put("yt", new String[]{"youtube"});
        APP_ALIASES.put("you tube", new String[]{"youtube"});
        APP_ALIASES.put("yt music", new String[]{"yt music", "youtube music"});
        APP_ALIASES.put("youtube music", new String[]{"yt music", "youtube music"});
        APP_ALIASES.put("insta", new String[]{"instagram"});
        APP_ALIASES.put("ig", new String[]{"instagram"});
        APP_ALIASES.put("wa", new String[]{"whatsapp"});
        APP_ALIASES.put("whats app", new String[]{"whatsapp"});
        APP_ALIASES.put("fb", new String[]{"facebook"});
        APP_ALIASES.put("gpay", new String[]{"gpay", "google pay"});
        APP_ALIASES.put("g pay", new String[]{"gpay", "google pay"});
        APP_ALIASES.put("google pay", new String[]{"google pay", "gpay"});
        APP_ALIASES.put("play store", new String[]{"google play store", "play store"});
        APP_ALIASES.put("playstore", new String[]{"google play store", "play store"});
        APP_ALIASES.put("google maps", new String[]{"maps", "google maps"});
        APP_ALIASES.put("mail", new String[]{"gmail"});
        APP_ALIASES.put("x", new String[]{"x", "twitter"});
        APP_ALIASES.put("twitter", new String[]{"x", "twitter"});
        APP_ALIASES.put("hotstar", new String[]{"jiohotstar", "hotstar", "disney+ hotstar"});
        APP_ALIASES.put("prime", new String[]{"prime video", "amazon prime video"});
        APP_ALIASES.put("prime video", new String[]{"prime video", "amazon prime video"});
        APP_ALIASES.put("phone", new String[]{"phone", "contacts"});
        APP_ALIASES.put("calc", new String[]{"calculator"});
        APP_ALIASES.put("sms", new String[]{"messages", "messaging"});
    }

    public static boolean launch(Context context, String packageName) {
        if (context == null || packageName == null || packageName.trim().isEmpty()) {
            return false;
        }
        try {
            PackageManager packageManager = context.getPackageManager();
            Intent launchIntent = packageManager.getLaunchIntentForPackage(packageName);
            if (launchIntent == null) {
                return false;
            }
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            context.startActivity(launchIntent);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static class AppEntry {
        public final String label;
        public final String packageName;

        public AppEntry(String label, String packageName) {
            this.label = label;
            this.packageName = packageName;
        }
    }

    public static List<AppEntry> getLaunchableApps(Context context) {
        List<AppEntry> result = new ArrayList<>();
        if (context == null) return result;
        PackageManager packageManager = context.getPackageManager();

        Intent mainIntent = new Intent(Intent.ACTION_MAIN, null);
        mainIntent.addCategory(Intent.CATEGORY_LAUNCHER);

        List<ResolveInfo> apps = packageManager.queryIntentActivities(mainIntent, 0);

        for (ResolveInfo info : apps) {
            CharSequence rawLabel = info.loadLabel(packageManager);
            String label = rawLabel != null ? rawLabel.toString() : info.activityInfo.packageName;
            String packageName = info.activityInfo.packageName;
            result.add(new AppEntry(label, packageName));
        }

        return result;
    }

    private static String compact(String s) {
        if (s == null) return "";
        return s.toLowerCase(Locale.US).replaceAll("[^a-z0-9]", "");
    }

    public static AppEntry findBestMatch(Context context, String spokenName) {
        if (context == null || spokenName == null) return null;
        String query = spokenName.toLowerCase(Locale.US).trim();
        if (query.isEmpty()) {
            return null;
        }

        List<String> candidates = new ArrayList<>();
        candidates.add(query);
        String[] aliases = APP_ALIASES.get(query);
        if (aliases != null) {
            for (String alias : aliases) {
                if (!candidates.contains(alias)) {
                    candidates.add(alias);
                }
            }
        }

        String selfPkg = context.getPackageName();
        boolean askingForVamshi = query.contains("vamshi");
        List<AppEntry> apps = getLaunchableApps(context);
        AppEntry bestMatch = null;
        int bestScore = Integer.MIN_VALUE;

        for (AppEntry app : apps) {
            if (!askingForVamshi && selfPkg != null && selfPkg.equals(app.packageName)) {
                continue;
            }
            String label = app.label.toLowerCase(Locale.US).trim();
            String labelCompact = compact(label);
            String pkgCompact = compact(app.packageName);

            for (int ci = 0; ci < candidates.size(); ci++) {
                String cand = candidates.get(ci);
                String candCompact = compact(cand);
                int penalty = ci == 0 ? 0 : 2;
                int score = Integer.MIN_VALUE;

                if (label.equals(cand) || (!candCompact.isEmpty() && labelCompact.equals(candCompact))) {
                    score = 100 - penalty;
                } else if (label.startsWith(cand) || (!candCompact.isEmpty() && labelCompact.startsWith(candCompact))) {
                    score = 80 - Math.max(0, label.length() - cand.length()) - penalty;
                } else if (label.contains(cand) || (!candCompact.isEmpty() && labelCompact.contains(candCompact))) {
                    score = 60 - Math.max(0, label.length() - cand.length()) - penalty;
                } else if (cand.contains(label) && label.length() > 2) {
                    score = 40 - penalty;
                } else if (candCompact.length() >= 3 && pkgCompact.contains(candCompact)) {
                    score = 35 - penalty;
                }

                if (score > bestScore) {
                    bestScore = score;
                    bestMatch = app;
                }
            }
        }

        return bestMatch;
    }
}
