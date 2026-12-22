package com.meshmessenger.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/* loaded from: classes.dex */
public class MeshService extends Service {
    private boolean shouldRun() {
        // Background listening for the automatic Home Assistant
        // TCP proxy connection (or a direct device sir picked),
        // whenever notifications are on and he has not disconnected.
        return Engine.get(this).notificationsOn() && !Direct.get(this).userDisconnected();
    }

    private void startConnection() {
        // Automatic HA TCP proxy only; Direct.start() itself
        // refuses while manually on HA only or disconnected.
        Switcher.get(this).start();
        Direct.get(this).start();
    }

    @Override // android.app.Service
    public void onCreate() {
        super.onCreate();
        goForeground();
        if (!shouldRun()) {
            stopSelf();
        } else {
            startConnection();
        }
    }

    @Override // android.app.Service
    public int onStartCommand(Intent intent, int i, int i2) {
        goForeground();
        if (!shouldRun()) {
            stopSelf();
            return 2;
        }
        startConnection();
        return 1;
    }

    private void goForeground() {
        NotificationManager notificationManager = (NotificationManager) getSystemService("notification");
        if (notificationManager != null) {
            notificationManager.createNotificationChannel(new NotificationChannel("listening", "Listening for messages", 2));
        }
        Intent intent = new Intent(this, (Class<?>) MainActivity.class);
        intent.setFlags(805306368);
        Notification notificationBuild = new Notification.Builder(this, "listening").setSmallIcon(R.drawable.icon).setContentTitle("Mesh Messenger").setContentText("Listening for messages").setContentIntent(PendingIntent.getActivity(this, 1, intent, 201326592)).setOngoing(true).build();
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                startForeground(1001, notificationBuild, (checkSelfPermission("android.permission.BLUETOOTH_CONNECT") == 0 || Build.VERSION.SDK_INT < 31) ? 528 : 512);
                return;
            } catch (Exception e) {
                try {
                    startForeground(1001, notificationBuild, Proto.MAX_PACKET);
                    return;
                } catch (Exception e2) {
                    stopSelf();
                    return;
                }
            }
        }
        startForeground(1001, notificationBuild);
    }

    @Override // android.app.Service
    public void onDestroy() {
        Engine engine = Engine.get(this);
        if (!engine.appForeground) {
            Switcher.get(this).stop();
            Direct.get(this).stop();
        }
        super.onDestroy();
    }

    @Override // android.app.Service
    public IBinder onBind(Intent intent) {
        return null;
    }
}
