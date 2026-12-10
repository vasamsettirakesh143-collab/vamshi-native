package com.vamshi.ai;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.telephony.TelephonyManager;

import androidx.core.content.ContextCompat;

public class VamshiCallReceiver extends BroadcastReceiver {

    @Override
    @SuppressWarnings("deprecation")
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        if (!TelephonyManager.ACTION_PHONE_STATE_CHANGED.equals(intent.getAction())) {
            return;
        }

        String state = intent.getStringExtra(TelephonyManager.EXTRA_STATE);
        if (state == null || state.isEmpty()) return;

        String incomingNumber = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER);
        if (incomingNumber == null) incomingNumber = "";

        if (VamshiForegroundService.dispatchCallState(state, incomingNumber)) {
            return;
        }

        try {
            Intent svcIntent = new Intent(context, VamshiForegroundService.class);
            svcIntent.putExtra("call_state", state);
            svcIntent.putExtra("call_number", incomingNumber);
            ContextCompat.startForegroundService(context, svcIntent);
        } catch (Exception ignored) {}
    }
}
