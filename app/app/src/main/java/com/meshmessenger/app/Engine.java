package com.meshmessenger.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

// v1.8: no Home Assistant login. The username is only the display name
// stamped on messages so people know who is messaging; it is typed once
// in the app, stored on this phone, and never checked anywhere. All
// transports (Home Assistant TCP proxy, direct Wi-Fi, Bluetooth) live in
// Direct. Engine keeps the shared message/person types, the username,
// read-aloud, and notifications.
public class Engine {
    private static Engine instance;
    private final Context ctx;
    private final SharedPreferences prefs;
    private final Speaker speaker;
    private volatile String ttsNotice;
    private final List<Listener> listeners = new ArrayList();
    public volatile boolean appForeground = false;
    public volatile int maxBytes = Direct.MAX_BYTES;

    public static class ChannelInfo {
        public int index;
        public boolean isPublic;
        public String name = "";
        public boolean primary;
        public boolean simpleKey;
    }

    public interface Listener {
        void onChanged();
    }

    // One person (Meshtastic node) known to the connected radio.
    public static class Person {
        public int num;
        public String conversation = "";
        public String name = "";
        public String shortName = "";
        public String userId = "";
        public boolean favorite;
        public boolean hasPublicKey;
        public long lastHeard;
        public int hopsAway = -1;
        public int channel = -1;
        // v1.24 node map: last known position/telemetry from the
        // node DB or live position/telemetry packets.
        public boolean hasPosition = false;
        public double latitude = 0.0d;
        public double longitude = 0.0d;
        public int altitude = 0;
        public boolean hasAltitude = false;
        public long positionTime = 0L;
        public int batteryLevel = -1;
        public float voltage = 0.0f;
        public float snr = Float.NaN;
        public boolean isSelf = false;
    }

    public static class Msg {
        public int channel;
        public String conversation = "";
        public String id;
        public boolean outgoing;
        public double ts;
        public String fromName = "";
        public String sentBy = "";
        public String text = "";
        public String status = "received";
        public String error = "";
        public String rawText = "";
        public String prefix = "";
        public boolean fromGateway = false;
        public String gateway = "";
        public int fromNum = 0;
        public int toNum = 0;
        // Emergency only: true only on real verified evidence
        // (server history flag). Mesh-received stays false.
        public boolean verified = false;
    }

    public static synchronized Engine get(Context context) {
        if (instance == null) {
            instance = new Engine(context.getApplicationContext());
        }
        return instance;
    }

    private Engine(Context context) {
        this.ctx = context;
        this.prefs = context.getSharedPreferences("meshmessenger", 0);
        migrateFromLoginVersions();
        this.speaker = new Speaker(context, new Speaker.Callback() {
            @Override
            public void onStateChanged() {
                Engine.this.notifyListeners();
            }

            @Override
            public void onUnavailable() {
                Engine.this.ttsNotice = "Text-to-speech isn't available on this phone. Check Settings → Read aloud → Hear a test message.";
                Engine.this.prefs.edit().putString("ttsNotice", Engine.this.ttsNotice).apply();
                Engine.this.notifyListeners();
            }
        });
        this.ttsNotice = this.prefs.getString("ttsNotice", "");
    }

    // Upgrade: keep the person's name as their username and clear
    // old login fields. v1.11 migration: clear old auto-HA/mode
    // prefs — auto-detect is Wi-Fi/Bluetooth only and Home Assistant
    // is manual-button only. Saved device/username/history kept;
    // default path is direct auto-detect.
    private void migrateFromLoginVersions() {
        SharedPreferences.Editor editor = this.prefs.edit();
        String name = this.prefs.getString("directName", "").trim();
        if (name.isEmpty()) {
            name = this.prefs.getString("displayName", "").trim();
        }
        if (name.isEmpty()) {
            name = this.prefs.getString("username", "").trim();
        }
        if (!name.isEmpty()) {
            editor.putString("directName", name);
        }
        if (!this.prefs.getBoolean("v111Migrated", false)) {
            boolean manual = this.prefs.getBoolean("haProxyManual", false);
            String host = this.prefs.getString("haProxyHost", "").trim();
            boolean answered = this.prefs.getBoolean("haProxyAnswered", false);
            boolean configured = Logic.haConfigured(manual, host, answered);
            if (!configured) {
                // Seeded/never-answered HA target: forget it. HA is
                // used only via the Switch button with a typed
                // address (Device \u2192 Home Assistant).
                editor.remove("haProxyHost").remove("haProxyPort")
                        .putBoolean("haProxyManual", false)
                        .putBoolean("haProxyAnswered", false);
                if ("ha".equals(this.prefs.getString("directTransport", ""))) {
                    editor.putString("directTransport",
                            !this.prefs.getString("directHost", "").trim().isEmpty() ? "wifi"
                                    : !this.prefs.getString("directBleAddr", "").trim().isEmpty() ? "ble"
                                    : "wifi");
                }
            }
            // Default is direct auto-detect on first v1.11 launch.
            editor.remove("connectionMode").remove("autoPaused")
                    .putBoolean("directDisconnected", false);
            if ("ha".equals(this.prefs.getString("directTransport", ""))) {
                editor.putString("directTransport",
                        !this.prefs.getString("directHost", "").trim().isEmpty() ? "wifi"
                                : !this.prefs.getString("directBleAddr", "").trim().isEmpty() ? "ble"
                                : "wifi");
            }
            editor.putBoolean("v111Migrated", true);
        }
        editor.remove("access").remove("refresh").remove("expiresAt")
                .remove("username").remove("displayName").remove("base")
                .remove("mode").remove("pinFails").remove("pinLockUntil")
                .remove("haConversation").remove("haLastConnectedAt")
                .remove("autoPaused");
        editor.apply();
    }

    // The username shown in the app and stamped on outgoing messages.
    public String username() {
        return this.prefs.getString("directName", "").trim();
    }

    public void setUsername(String str) {
        this.prefs.edit().putString("directName", str == null ? "" : str.trim()).apply();
        notifyListeners();
    }

    // Legacy names kept for callers: the stamp is the full username.
    public String directName() {
        return username();
    }

    public void setDirectName(String str) {
        setUsername(str);
    }

    public String displayName() {
        return username();
    }

    public String prefixForCounter() {
        return username();
    }

    public static String shortName(String str) {
        return Logic.shortName(str);
    }

    public static String conversationOf(Msg msg) {
        if (msg.conversation != null && !msg.conversation.isEmpty()) {
            return msg.conversation;
        }
        return Logic.channelConversation(msg.channel);
    }

    public void onDirectIncoming(Msg msg, boolean isNew, double lastReadTs) {
        if (!isNew) {
            return;
        }
        if (!this.appForeground && notificationsOn() && msg.ts > lastReadTs) {
            maybeNotify(msg);
        }
        if (autoReadOn()) {
            this.speaker.speak(msg.id, spokenText(msg), false);
        }
    }

    private void maybeNotify(Msg msg) {
        NotificationManager notificationManager =
                (NotificationManager) this.ctx.getSystemService("notification");
        if (notificationManager == null) {
            return;
        }
        notificationManager.createNotificationChannel(
                new NotificationChannel("messages", "Messages", 4));
        Intent intent = new Intent(this.ctx, (Class<?>) MainActivity.class);
        intent.setFlags(805306368);
        PendingIntent activity = PendingIntent.getActivity(this.ctx, 0, intent, 201326592);
        String title = msg.fromName.isEmpty() ? "Mesh Messenger" : msg.fromName;
        Notification.Builder builder = new Notification.Builder(this.ctx, "messages");
        builder.setSmallIcon(R.drawable.icon).setContentTitle(title)
                .setContentText(Logic.emergencyDisplayText(msg.text))
                .setStyle(new Notification.BigTextStyle().bigText(Logic.emergencyDisplayText(msg.text)))
                .setContentIntent(activity).setAutoCancel(true)
                // Private visibility: no message text on the lock screen.
                .setVisibility(0);
        try {
            notificationManager.notify(2001, builder.build());
        } catch (SecurityException e) {
        }
    }

    public void cancelNotifications() {
        NotificationManager notificationManager =
                (NotificationManager) this.ctx.getSystemService("notification");
        if (notificationManager != null) {
            notificationManager.cancel(2001);
        }
    }

    public boolean notificationsOn() {
        return this.prefs.getBoolean("notif", true);
    }

    public void setNotificationsOn(boolean z) {
        this.prefs.edit().putBoolean("notif", z).apply();
    }

    public boolean autoReadOn() {
        return this.prefs.getBoolean("autoRead", false);
    }

    public void setAutoReadOn(boolean z) {
        this.prefs.edit().putBoolean("autoRead", z).apply();
    }

    public String spokenText(Msg msg) {
        String who;
        if (msg.outgoing) {
            who = msg.sentBy.isEmpty() ? "You" : msg.sentBy;
        } else {
            who = msg.fromName.isEmpty() ? "Radio" : msg.fromName;
        }
        String text = Logic.isEmergencyConversation(conversationOf(msg))
                ? Logic.emergencyDisplayText(msg.text) : msg.text;
        return Logic.spokenText(text, msg.rawText, who, msg.prefix, msg.fromGateway);
    }

    public int toggleSpeak(Msg msg) {
        return this.speaker.speak(msg.id, spokenText(msg), true);
    }

    public int speakTest() {
        return this.speaker.speak("test",
                "Mesh Messenger. This is how messages will sound when they are read out loud.", true);
    }

    public void stopSpeaking() {
        this.speaker.stop();
    }

    public boolean isSpeaking() {
        return this.speaker.isSpeakingOrQueued();
    }

    public float speechRate() {
        return this.speaker.rate();
    }

    public void setSpeechRate(float f) {
        this.speaker.setRate(f);
    }

    public boolean isSpeaking(Msg msg) {
        return this.speaker.isSpeaking(msg.id);
    }

    public void releaseSpeaker() {
        this.speaker.shutdown();
    }

    public String consumeTtsNotice() {
        String notice = this.ttsNotice;
        this.ttsNotice = "";
        this.prefs.edit().remove("ttsNotice").apply();
        return notice;
    }

    public void addListener(Listener listener) {
        synchronized (this.listeners) {
            if (!this.listeners.contains(listener)) {
                this.listeners.add(listener);
            }
        }
    }

    public void removeListener(Listener listener) {
        synchronized (this.listeners) {
            this.listeners.remove(listener);
        }
    }

    public void notifyListeners() {
        List<Listener> copy;
        synchronized (this.listeners) {
            copy = new ArrayList(this.listeners);
        }
        Iterator<Listener> it = copy.iterator();
        while (it.hasNext()) {
            it.next().onChanged();
        }
    }

    public void notifyListenersPublic() {
        notifyListeners();
    }

    public static int utf8Bytes(String str) {
        return str.getBytes(StandardCharsets.UTF_8).length;
    }
}
