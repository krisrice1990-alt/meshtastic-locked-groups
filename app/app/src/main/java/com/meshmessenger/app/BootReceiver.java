package com.meshmessenger.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/* loaded from: classes.dex */
public class BootReceiver extends BroadcastReceiver {
    @Override // android.content.BroadcastReceiver
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? "" : intent.getAction();
        if (!"android.intent.action.BOOT_COMPLETED".equals(action) && !"android.intent.action.MY_PACKAGE_REPLACED".equals(action)) {
            return;
        }
        SharedPreferences sharedPreferences = context.getSharedPreferences("meshmessenger", 0);
        // Automatic Home Assistant TCP proxy only (direct Wi-Fi/
        // Bluetooth never connect by themselves), unless
        // notifications are off or sir disconnected on purpose.
        if (sharedPreferences.getBoolean("notif", true)
                && !sharedPreferences.getBoolean("directDisconnected", false)) {
            try {
                context.startForegroundService(new Intent(context, (Class<?>) MeshService.class));
            } catch (Exception e) {
            }
        }
    }
}
