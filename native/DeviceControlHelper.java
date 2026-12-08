package com.vamshi.ai;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioManager;
import android.os.BatteryManager;
import android.os.Build;
import android.provider.AlarmClock;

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
