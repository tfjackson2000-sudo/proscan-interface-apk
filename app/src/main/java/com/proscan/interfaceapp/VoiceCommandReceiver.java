package com.proscan.interfaceapp;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class VoiceCommandReceiver extends BroadcastReceiver {

    public static final String ACT_VOICE_CMD = "com.proscan.interfaceapp.VOICE_CMD";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String cmd = intent.getStringExtra("cmd");
        if (cmd == null || cmd.trim().isEmpty()) cmd = intent.getStringExtra("command");
        if (cmd == null || cmd.trim().isEmpty()) cmd = intent.getStringExtra("q");
        if (cmd == null || cmd.trim().isEmpty()) cmd = intent.getStringExtra("text");
        if (cmd == null || cmd.trim().isEmpty()) return;
        MainActivity.dispatchExternalCommandStatic(context.getApplicationContext(), cmd.trim());
    }
}
