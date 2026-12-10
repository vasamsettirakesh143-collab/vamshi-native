package com.vamshi.ai;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.telecom.TelecomManager;
import android.telephony.SmsManager;

import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.List;

public class CallUtil {

    public static boolean placeCall(Context context, String phoneNumber) {
        boolean hasPermission = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE)
                == PackageManager.PERMISSION_GRANTED;
        if (!hasPermission || phoneNumber == null || phoneNumber.trim().isEmpty()) {
            return false;
        }
        Intent callIntent = new Intent(Intent.ACTION_CALL);
        callIntent.setData(Uri.parse("tel:" + phoneNumber));
        callIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(callIntent);
        return true;
    }

    @SuppressLint("MissingPermission")
    @SuppressWarnings("deprecation")
    public static boolean answerCall(Context context) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS)
                != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                TelecomManager tm = (TelecomManager) context.getSystemService(Context.TELECOM_SERVICE);
                if (tm != null) {
                    tm.acceptRingingCall();
                    return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    @SuppressLint("MissingPermission")
    @SuppressWarnings("deprecation")
    public static boolean endCall(Context context) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS)
                != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                TelecomManager tm = (TelecomManager) context.getSystemService(Context.TELECOM_SERVICE);
                if (tm != null) {
                    return tm.endCall();
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    @SuppressWarnings("deprecation")
    public static void setSpeakerphone(Context context, boolean enable) {
        try {
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (enable) {
                    List<AudioDeviceInfo> devices = am.getAvailableCommunicationDevices();
                    for (AudioDeviceInfo device : devices) {
                        if (device.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                            am.setCommunicationDevice(device);
                            break;
                        }
                    }
                } else {
                    am.clearCommunicationDevice();
                }
            }
            am.setSpeakerphoneOn(enable);
        } catch (Exception ignored) {}
    }

    public static String lookupCallerName(Context context, String phoneNumber) {
        if (phoneNumber == null || phoneNumber.trim().isEmpty()) {
            return "";
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
                != PackageManager.PERMISSION_GRANTED) {
            return "";
        }
        Cursor cursor = null;
        try {
            Uri uri = Uri.withAppendedPath(
                    ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                    Uri.encode(phoneNumber.trim()));
            cursor = context.getContentResolver().query(
                    uri,
                    new String[]{ContactsContract.PhoneLookup.DISPLAY_NAME},
                    null,
                    null,
                    null);
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(ContactsContract.PhoneLookup.DISPLAY_NAME);
                if (idx >= 0) {
                    String name = cursor.getString(idx);
                    if (name != null && !name.trim().isEmpty()) {
                        return name.trim();
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) {
                try { cursor.close(); } catch (Exception ignored) {}
            }
        }

        // Fallback: match last 10 digits across saved contacts (handles +91 / 0 / formatting differences)
        String rawDigits = phoneNumber.replaceAll("[^0-9]", "");
        if (rawDigits.length() >= 7) {
            String target = rawDigits.length() > 10
                    ? rawDigits.substring(rawDigits.length() - 10)
                    : rawDigits;
            Cursor phoneCursor = null;
            try {
                phoneCursor = context.getContentResolver().query(
                        ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                        new String[]{
                                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                                ContactsContract.CommonDataKinds.Phone.NUMBER
                        },
                        null,
                        null,
                        null);
                if (phoneCursor != null) {
                    int nameIdx = phoneCursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME);
                    int numIdx = phoneCursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER);
                    while (phoneCursor.moveToNext()) {
                        String candNum = numIdx >= 0 ? phoneCursor.getString(numIdx) : null;
                        if (candNum == null) continue;
                        String candDigits = candNum.replaceAll("[^0-9]", "");
                        if (candDigits.length() < 7) continue;
                        String candTail = candDigits.length() > 10
                                ? candDigits.substring(candDigits.length() - 10)
                                : candDigits;
                        if (candTail.equals(target)) {
                            String found = nameIdx >= 0 ? phoneCursor.getString(nameIdx) : "";
                            if (found != null && !found.trim().isEmpty()) {
                                return found.trim();
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (phoneCursor != null) {
                    try { phoneCursor.close(); } catch (Exception ignored) {}
                }
            }
        }
        return "";
    }

    public static String[] lookupRecentCallLogEntry(Context context) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG)
                != PackageManager.PERMISSION_GRANTED) {
            return new String[]{"", ""};
        }
        Cursor cursor = null;
        try {
            cursor = context.getContentResolver().query(
                    CallLog.Calls.CONTENT_URI,
                    new String[]{
                            CallLog.Calls.NUMBER,
                            CallLog.Calls.CACHED_NAME,
                            CallLog.Calls.DATE
                    },
                    null,
                    null,
                    CallLog.Calls.DATE + " DESC");
            if (cursor != null && cursor.moveToFirst()) {
                int numIdx = cursor.getColumnIndex(CallLog.Calls.NUMBER);
                int nameIdx = cursor.getColumnIndex(CallLog.Calls.CACHED_NAME);
                int dateIdx = cursor.getColumnIndex(CallLog.Calls.DATE);
                long callTime = dateIdx >= 0 ? cursor.getLong(dateIdx) : 0L;
                if (System.currentTimeMillis() - callTime <= 25000L) {
                    String num = numIdx >= 0 && cursor.getString(numIdx) != null
                            ? cursor.getString(numIdx).trim() : "";
                    String cached = nameIdx >= 0 && cursor.getString(nameIdx) != null
                            ? cursor.getString(nameIdx).trim() : "";
                    if (cached.isEmpty() && !num.isEmpty()) {
                        cached = lookupCallerName(context, num);
                    }
                    return new String[]{num, cached};
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) {
                try { cursor.close(); } catch (Exception ignored) {}
            }
        }
        return new String[]{"", ""};
    }

    @SuppressWarnings("deprecation")
    public static boolean sendSms(Context context, String phoneNumber, String message) {
        if (phoneNumber == null || phoneNumber.trim().isEmpty()
                || message == null || message.trim().isEmpty()) {
            return false;
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS)
                != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        try {
            SmsManager smsManager = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    ? context.getSystemService(SmsManager.class)
                    : SmsManager.getDefault();
            if (smsManager == null) {
                smsManager = SmsManager.getDefault();
            }
            if (smsManager == null) return false;
            ArrayList<String> parts = smsManager.divideMessage(message.trim());
            if (parts != null && parts.size() > 1) {
                smsManager.sendMultipartTextMessage(phoneNumber.trim(), null, parts, null, null);
            } else {
                smsManager.sendTextMessage(phoneNumber.trim(), null, message.trim(), null, null);
            }
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }
}
