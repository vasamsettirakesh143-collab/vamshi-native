package com.vamshi.ai;

import android.accessibilityservice.AccessibilityService;
import android.app.NotificationManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.provider.AlarmClock;
import android.provider.Settings;

import java.lang.reflect.Field;
import java.util.Locale;

public class DeviceControlHelper {

    public static String setFlashlight(Context context, boolean enable) {
        try {
            CameraManager manager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
            if (manager == null) {
                return "I cannot access the flashlight right now.";
            }
            String torchCameraId = null;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics c = manager.getCameraCharacteristics(id);
                Boolean hasFlash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                if (Boolean.TRUE.equals(hasFlash)) {
                    torchCameraId = id;
                    if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                        break;
                    }
                }
            }
            if (torchCameraId == null) {
                return "This phone does not seem to have a flashlight available.";
            }
            manager.setTorchMode(torchCameraId, enable);
            return enable ? "Flashlight is on, sir." : "Flashlight is off.";
        } catch (Exception e) {
            return "Could not change the flashlight right now.";
        }
    }

    public static String adjustVolume(Context context, String direction) {
        try {
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) {
                return "I cannot adjust volume right now.";
            }
            String dir = direction == null ? "" : direction.toLowerCase(Locale.US).trim();
            int stream = AudioManager.STREAM_MUSIC;
            int max = am.getStreamMaxVolume(stream);
            int current = am.getStreamVolume(stream);

            if (dir.contains("mute") && !dir.contains("unmute")) {
                am.setStreamVolume(stream, 0, AudioManager.FLAG_SHOW_UI);
                return "Muted media volume.";
            } else if (dir.contains("unmute")) {
                int target = Math.max(1, max / 2);
                am.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI);
                return "Volume is back on.";
            } else if (dir.contains("max") || dir.contains("full")) {
                am.setStreamVolume(stream, max, AudioManager.FLAG_SHOW_UI);
                return "Volume set to maximum.";
            } else if (dir.contains("down") || dir.contains("low") || dir.contains("quiet")) {
                int step = Math.max(1, max / 5);
                int next = Math.max(0, current - step);
                am.setStreamVolume(stream, next, AudioManager.FLAG_SHOW_UI);
                int pct = Math.round((next * 100f) / Math.max(1, max));
                return "Turned volume down to " + pct + " percent.";
            } else {
                int step = Math.max(1, max / 5);
                int next = Math.min(max, current + step);
                am.setStreamVolume(stream, next, AudioManager.FLAG_SHOW_UI);
                int pct = Math.round((next * 100f) / Math.max(1, max));
                return "Turned volume up to " + pct + " percent.";
            }
        } catch (Exception e) {
            return "Could not change volume right now.";
        }
    }

    public static String getBatteryStatus(Context context) {
        try {
            Intent status = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            int level = -1;
            boolean charging = false;

            if (status != null) {
                int rawLevel = status.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = status.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                if (rawLevel >= 0 && scale > 0) {
                    level = Math.round((rawLevel * 100f) / scale);
                }
                int state = status.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                charging = (state == BatteryManager.BATTERY_STATUS_CHARGING
                        || state == BatteryManager.BATTERY_STATUS_FULL);
            }

            if (level < 0) {
                BatteryManager bm = (BatteryManager) context.getSystemService(Context.BATTERY_SERVICE);
                if (bm != null) {
                    level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                }
            }

            if (level < 0) {
                return "I could not read the battery level right now.";
            }
            if (charging) {
                return "Battery is at " + level + " percent and charging, Rakesh.";
            }
            if (level <= 20) {
                return "Battery is down to " + level + " percent, Rakesh. You might want to plug in soon.";
            }
            return "Battery is at " + level + " percent, sir.";
        } catch (Exception e) {
            return "I could not read the battery level right now.";
        }
    }

    public static String setAlarm(Context context, int hour, int minute, String label) {
        if (hour < 0 || hour > 23 || minute < 0 || minute > 59) {
            return "Tell me what time you want the alarm, like set alarm for 7 30 AM.";
        }
        try {
            Intent intent = new Intent(AlarmClock.ACTION_SET_ALARM);
            intent.putExtra(AlarmClock.EXTRA_HOUR, hour);
            intent.putExtra(AlarmClock.EXTRA_MINUTES, minute);
            intent.putExtra(AlarmClock.EXTRA_SKIP_UI, true);
            if (label != null && !label.trim().isEmpty()) {
                intent.putExtra(AlarmClock.EXTRA_MESSAGE, label.trim());
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return "Alarm set for " + formatTime12h(hour, minute) + ", sir.";
        } catch (Exception e) {
            return "I could not open the clock app to set that alarm.";
        }
    }

    public static String setTimer(Context context, int seconds, String label) {
        if (seconds <= 0) {
            return "Tell me how long the timer should be, like set a 5 minute timer.";
        }
        try {
            Intent intent = new Intent(AlarmClock.ACTION_SET_TIMER);
            intent.putExtra(AlarmClock.EXTRA_LENGTH, seconds);
            intent.putExtra(AlarmClock.EXTRA_SKIP_UI, true);
            if (label != null && !label.trim().isEmpty()) {
                intent.putExtra(AlarmClock.EXTRA_MESSAGE, label.trim());
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return "Timer set for " + formatDuration(seconds) + ", sir.";
        } catch (Exception e) {
            return "I could not start the timer right now.";
        }
    }

    public static String lockScreen() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return "Lock screen needs Android 9 or newer.";
        }
        if (runGlobalAccessibilityAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)) {
            return "Locking your screen.";
        }
        return "Please enable the Vamshi accessibility service so I can lock the screen.";
    }

    public static String takeScreenshot() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return "Taking screenshots needs Android 9 or newer.";
        }
        if (runGlobalAccessibilityAction(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT)) {
            return "Screenshot taken, sir.";
        }
        return "Please enable the Vamshi accessibility service so I can take a screenshot.";
    }

    public static String goHome(Context context) {
        if (runGlobalAccessibilityAction(AccessibilityService.GLOBAL_ACTION_HOME)) {
            return "Going home.";
        }
        try {
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(home);
            return "Going home.";
        } catch (Exception e) {
            return "Could not go to the home screen.";
        }
    }

    public static String goBack() {
        if (runGlobalAccessibilityAction(AccessibilityService.GLOBAL_ACTION_BACK)) {
            return "Going back.";
        }
        return "Please enable the Vamshi accessibility service so I can press back.";
    }

    public static boolean canWriteSystemSettings(Context context) {
        if (context == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return Settings.System.canWrite(context);
        }
        return true;
    }

    public static boolean openWriteSettingsPermission(Context context) {
        if (context == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                Intent intent = new Intent(
                        Settings.ACTION_MANAGE_WRITE_SETTINGS,
                        Uri.parse("package:" + context.getPackageName()));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(intent);
                return true;
            } catch (Exception ignored) {}
        }
        return false;
    }

    public static boolean hasDndPolicyAccess(Context context) {
        if (context == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            return nm != null && nm.isNotificationPolicyAccessGranted();
        }
        return true;
    }

    public static boolean openDndPolicySettings(Context context) {
        if (context == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                Intent intent = new Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(intent);
                return true;
            } catch (Exception ignored) {}
        }
        return false;
    }

    public static String openUrl(Context context, String rawUrl) {
        if (context == null || rawUrl == null || rawUrl.trim().isEmpty()) {
            return "Which website URL should I open, Rakesh?";
        }
        String url = rawUrl.trim();
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            url = "https://" + url;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return "Opening it in your browser, sir.";
        } catch (Exception e) {
            return "I could not open a browser for that link.";
        }
    }

    public static String changeSetting(Context context, String rawSetting, String rawValue) {
        if (context == null) return "Context unavailable.";
        String key = rawSetting == null ? "" : rawSetting.toLowerCase(Locale.US).trim();
        String val = rawValue == null ? "" : rawValue.toLowerCase(Locale.US).trim();

        if (key.contains("bright")) {
            return setBrightness(context, val);
        }
        if (key.contains("timeout") || key.contains("sleep")) {
            return setScreenTimeout(context, val);
        }
        if (key.contains("rotate") || key.contains("rotation")) {
            return setAutoRotate(context, val);
        }
        if (key.contains("ringer") || key.contains("dnd") || key.contains("silent")
                || key.contains("vibrate") || key.contains("sound_mode")) {
            return setRingerMode(context, val);
        }
        if (key.contains("wifi") || key.contains("internet") || key.contains("network")) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                if (launchSettingsAction(context, Settings.Panel.ACTION_INTERNET_CONNECTIVITY)) {
                    return "Opening quick internet panel, sir.";
                }
            }
            if (launchSettingsAction(context, Settings.ACTION_WIFI_SETTINGS)) {
                return "Opening Wi-Fi settings, sir.";
            }
            return "Could not open Wi-Fi settings.";
        }
        if (key.contains("bluetooth")) {
            if (launchSettingsAction(context, Settings.ACTION_BLUETOOTH_SETTINGS)) {
                return "Opening Bluetooth settings, sir.";
            }
            return "Could not open Bluetooth settings.";
        }
        if (key.contains("dark") || key.contains("display") || key.contains("theme")) {
            if (launchSettingsAction(context, Settings.ACTION_DISPLAY_SETTINGS)) {
                return "Opening display settings, sir.";
            }
            return "Could not open display settings.";
        }
        if (key.contains("battery") || key.contains("power")) {
            if (launchSettingsAction(context, Settings.ACTION_BATTERY_SAVER_SETTINGS)) {
                return "Opening battery saver settings, sir.";
            }
            return "Could not open battery settings.";
        }
        if (key.contains("hotspot") || key.contains("tether")) {
            if (launchSettingsAction(context, Settings.ACTION_WIRELESS_SETTINGS)) {
                return "Opening wireless and hotspot settings, sir.";
            }
            return "Could not open hotspot settings.";
        }
        if (key.contains("sound") || key.contains("audio")) {
            if (launchSettingsAction(context, Settings.ACTION_SOUND_SETTINGS)) {
                return "Opening sound settings, sir.";
            }
            return "Could not open sound settings.";
        }
        if (key.contains("storage")) {
            if (launchSettingsAction(context, Settings.ACTION_INTERNAL_STORAGE_SETTINGS)) {
                return "Opening storage settings, sir.";
            }
            return "Could not open storage settings.";
        }
        if (key.contains("accessibility")) {
            if (launchSettingsAction(context, Settings.ACTION_ACCESSIBILITY_SETTINGS)) {
                return "Opening accessibility settings, sir.";
            }
            return "Could not open accessibility settings.";
        }
        if (key.contains("location") || key.contains("gps")) {
            if (launchSettingsAction(context, Settings.ACTION_LOCATION_SOURCE_SETTINGS)) {
                return "Opening location settings, sir.";
            }
            return "Could not open location settings.";
        }
        if (key.contains("app")) {
            if (launchSettingsAction(context, Settings.ACTION_APPLICATION_SETTINGS)) {
                return "Opening apps settings, sir.";
            }
            return "Could not open apps settings.";
        }
        if (launchSettingsAction(context, Settings.ACTION_SETTINGS)) {
            return "Opening phone settings, sir.";
        }
        return "Could not open that setting right now.";
    }

    private static boolean launchSettingsAction(Context context, String action) {
        try {
            Intent intent = new Intent(action);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String setBrightness(Context context, String val) {
        if (!canWriteSystemSettings(context)) {
            openWriteSettingsPermission(context);
            return "Please allow Modify System Settings for Vamshi so I can adjust screen brightness.";
        }
        try {
            ContentResolver cr = context.getContentResolver();
            if (val.contains("auto")) {
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE,
                        Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC);
                return "Adaptive brightness is back on, sir.";
            }

            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            int curRaw = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128);
            int pct;
            if (val.contains("max") || val.contains("full")) {
                pct = 100;
            } else if (val.contains("min") || val.contains("dim")) {
                pct = 12;
            } else if (val.contains("up") || val.contains("high") || val.contains("increase")) {
                pct = Math.min(100, Math.round((curRaw * 100f) / 255f) + 25);
            } else if (val.contains("down") || val.contains("low") || val.contains("decrease")) {
                pct = Math.max(8, Math.round((curRaw * 100f) / 255f) - 25);
            } else {
                String digits = val.replaceAll("[^0-9]", "");
                if (digits.isEmpty()) {
                    pct = 65;
                } else {
                    pct = Math.max(5, Math.min(100, Integer.parseInt(digits)));
                }
            }
            int level = Math.max(10, Math.min(255, Math.round((pct / 100f) * 255f)));
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, level);
            return "Brightness set to " + pct + " percent, sir.";
        } catch (Exception e) {
            return "Could not change brightness: " + e.getClass().getSimpleName();
        }
    }

    private static String setScreenTimeout(Context context, String val) {
        if (!canWriteSystemSettings(context)) {
            openWriteSettingsPermission(context);
            return "Please allow Modify System Settings for Vamshi to change screen timeout.";
        }
        try {
            String digits = val.replaceAll("[^0-9]", "");
            int seconds = digits.isEmpty() ? 60 : Integer.parseInt(digits);
            if (val.contains("min") || val.contains("minute")) {
                seconds *= 60;
            }
            seconds = Math.max(15, Math.min(1800, seconds));
            Settings.System.putInt(context.getContentResolver(),
                    Settings.System.SCREEN_OFF_TIMEOUT, seconds * 1000);
            if (seconds >= 60 && seconds % 60 == 0) {
                int mins = seconds / 60;
                return "Screen timeout set to " + mins + (mins == 1 ? " minute, sir." : " minutes, sir.");
            }
            return "Screen timeout set to " + seconds + " seconds, sir.";
        } catch (Exception e) {
            return "Could not change screen timeout.";
        }
    }

    private static String setAutoRotate(Context context, String val) {
        if (!canWriteSystemSettings(context)) {
            openWriteSettingsPermission(context);
            return "Please allow Modify System Settings for Vamshi to change auto rotate.";
        }
        try {
            boolean enable = !val.contains("off") && !val.contains("lock") && !val.contains("false") && !val.equals("0");
            Settings.System.putInt(context.getContentResolver(),
                    Settings.System.ACCELEROMETER_ROTATION, enable ? 1 : 0);
            return enable ? "Auto-rotate is on, sir." : "Auto-rotate is off, sir.";
        } catch (Exception e) {
            return "Could not change auto-rotate.";
        }
    }

    private static String setRingerMode(Context context, String val) {
        try {
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return "Could not access ringer settings.";
            if (val.contains("vibrate")) {
                am.setRingerMode(AudioManager.RINGER_MODE_VIBRATE);
                return "Phone set to vibrate mode, sir.";
            }
            if (val.contains("silent") || val.contains("mute") || val.contains("dnd") || val.contains("off")) {
                if (!hasDndPolicyAccess(context)) {
                    openDndPolicySettings(context);
                    return "Please allow Do Not Disturb access for Vamshi so I can switch to silent mode.";
                }
                am.setRingerMode(AudioManager.RINGER_MODE_SILENT);
                return "Phone set to silent mode, sir.";
            }
            am.setRingerMode(AudioManager.RINGER_MODE_NORMAL);
            return "Ringer set to normal mode, sir.";
        } catch (SecurityException se) {
            openDndPolicySettings(context);
            return "Please allow Do Not Disturb access for Vamshi to switch silent mode.";
        } catch (Exception e) {
            return "Could not change ringer mode.";
        }
    }

    private static boolean runGlobalAccessibilityAction(int action) {
        if (!VamshiAccessibilityService.isRunning()) return false;
        try {
            Field f = VamshiAccessibilityService.class.getDeclaredField("instance");
            f.setAccessible(true);
            Object obj = f.get(null);
            if (obj instanceof AccessibilityService) {
                return ((AccessibilityService) obj).performGlobalAction(action);
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static String formatTime12h(int hour24, int minute) {
        String amPm = hour24 >= 12 ? "PM" : "AM";
        int h = hour24 % 12;
        if (h == 0) h = 12;
        if (minute == 0) return h + " " + amPm;
        return String.format(Locale.US, "%d:%02d %s", h, minute, amPm);
    }

    private static String formatDuration(int totalSeconds) {
        int hours = totalSeconds / 3600;
        int minutes = (totalSeconds % 3600) / 60;
        int secs = totalSeconds % 60;
        StringBuilder sb = new StringBuilder();
        if (hours > 0) sb.append(hours).append(hours == 1 ? " hour " : " hours ");
        if (minutes > 0) sb.append(minutes).append(minutes == 1 ? " minute " : " minutes ");
        if (secs > 0 && hours == 0) sb.append(secs).append(secs == 1 ? " second" : " seconds");
        return sb.toString().trim();
    }
}
