package com.meshmessenger.app;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

// One connection engine (Direct). v1.20: only the Home
// Assistant TCP proxy connects automatically; direct Wi-Fi/
// Bluetooth only when sir picks a device or taps Switch to
// device. Switcher owns the offline queue and a tick that
// keeps the loop running while disconnected (never after a
// manual disconnect, never while manually locked to HA only)
// and does nothing (latch) while connected and ready.
public final class Switcher {
    private static Switcher instance;
    private final Context ctx;
    private final Direct direct;
    private final Engine engine;
    private final SharedPreferences prefs;
    private final Logic.OutQueue queue = new Logic.OutQueue();
    private volatile boolean running = false;
    private volatile int gen = 0;
    public volatile String switchStatus = "";

    private Switcher(Context context) {
        this.ctx = context.getApplicationContext();
        this.prefs = this.ctx.getSharedPreferences("meshmessenger", 0);
        this.engine = Engine.get(this.ctx);
        this.direct = Direct.get(this.ctx);
        loadQueue();
    }

    public static synchronized Switcher get(Context context) {
        if (instance == null) {
            instance = new Switcher(context);
        }
        return instance;
    }

    public boolean activeReady() {
        return this.direct.connected && this.direct.setupDone;
    }

    public String activeLabel() {
        // Never claim a path is in use before its handshake finished:
        // a half-open Home Assistant probe is not a connection.
        return activeReady() ? this.direct.pathLabel() : "Not connected";
    }

    public synchronized void start() {
        if (this.running) {
            return;
        }
        this.running = true;
        final int i = this.gen + 1;
        this.gen = i;
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                Switcher.this.loop(i);
            }
        }, "direct-tick");
        thread.setDaemon(true);
        thread.start();
        tickNow();
    }

    public synchronized void stop() {
        this.running = false;
        this.gen++;
    }

    private void loop(int i) {
        while (this.running && i == this.gen) {
            try {
                tickFromAsync(i);
            } catch (Throwable th) {
            }
            try {
                Thread.sleep(2000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    public synchronized void tickNow() {
        tickLocked();
    }

    synchronized void tickFromAsync(int i) {
        if (this.running && i == this.gen) {
            tickLocked();
        }
    }

    private void tickLocked() {
        purgeForeignQueue();
        // Latch: once connected and ready, stay. No searching, no
        // switching because another path appeared.
        if (activeReady()) {
            this.direct.stopScan();
            this.direct.stopWifiDiscovery();
            flushQueueIfReady();
            return;
        }
        // Automatic HA TCP proxy (or manual direct session).
        // Never after a manual disconnect, never while sir is
        // manually locked to HA only (that drop waits for tap).
        if (!this.direct.isRunning() && !this.direct.userDisconnected()
                && !this.direct.haManual()) {
            this.direct.start();
        }
        flushQueueIfReady();
    }

    public String currentOwner() {
        return Logic.queueOwnerForUsername(this.engine.username());
    }

    public synchronized int purgeForeignQueue() {
        int dropped = this.queue.dropNotOwnedBy(currentOwner());
        if (dropped > 0) {
            saveQueue();
            this.switchStatus = "A waiting message from the previous username was removed, so it cannot send under the wrong name.";
        }
        return dropped;
    }

    public synchronized void clearQueue() {
        this.queue.clear();
        saveQueue();
    }

    public int queuedCount() {
        purgeForeignQueue();
        return this.queue.size();
    }

    public List<Engine.Msg> queuedMessages() {
        return queuedMessages(null);
    }

    public List<Engine.Msg> queuedMessages(String conversation) {
        purgeForeignQueue();
        ArrayList<Engine.Msg> arrayList = new ArrayList();
        for (Logic.OutQueue.Item item : this.queue.snapshot()) {
            String itemConversation = item.conversation == null || item.conversation.isEmpty()
                    ? Logic.channelConversation(item.channel >= 0 ? item.channel : this.direct.effectiveChannel())
                    : item.conversation;
            if (conversation != null && !conversation.equals(itemConversation)) {
                continue;
            }
            Engine.Msg msg = new Engine.Msg();
            msg.conversation = itemConversation;
            msg.id = item.id;
            msg.ts = item.tsMs / 1000.0d;
            msg.channel = item.channel >= 0 ? item.channel : this.direct.effectiveChannel();
            msg.outgoing = true;
            msg.sentBy = this.engine.username();
            msg.fromName = this.engine.username();
            msg.prefix = this.engine.username();
            msg.text = Logic.isEmergencyConversation(itemConversation)
                    ? Logic.emergencyWireText(this.engine.username(), item.text)
                    : Logic.stampedText(this.engine.username(), item.text);
            msg.rawText = item.text;
            msg.status = "queued";
            msg.error = "Waiting for a connection — will send once connected.";
            arrayList.add(msg);
        }
        return arrayList;
    }

    public synchronized boolean send(String str) {
        String strTrim = str == null ? "" : str.trim();
        if (strTrim.isEmpty()) {
            return true;
        }
        purgeForeignQueue();
        String conversation = this.direct.selectedConversation();
        int channel = Logic.isEmergencyConversation(conversation)
                && this.direct.publicChannelIndex() >= 0
                ? this.direct.publicChannelIndex()
                : this.direct.effectiveChannel();
        if (activeReady()) {
            dispatch(strTrim, conversation);
            return true;
        }
        Logic.OutQueue.Item item = new Logic.OutQueue.Item(
                "queued-" + UUID.randomUUID(), strTrim, System.currentTimeMillis(),
                currentOwner(), channel, this.direct.transport(), conversation);
        this.queue.enqueue(item);
        if (!saveQueue()) {
            this.queue.remove(item.id);
            saveQueue();
            this.direct.addFailedLocal(strTrim, conversation,
                    "Could not save this waiting message on the phone.");
            return true;
        }
        this.switchStatus = "No connection right now — your message is waiting and will send once connected.";
        this.direct.notifyListenersPublic();
        if (!this.direct.userDisconnected() && !this.direct.haManual()) {
            this.direct.start();
        }
        return false;
    }

    private void dispatch(String str, String conversation) {
        try {
            this.direct.send(str, conversation);
        } catch (Exception e) {
            try {
                this.direct.addFailedLocal(str, conversation, "Could not send: " + e.getMessage());
            } catch (Exception e2) {
            }
        }
    }

    private synchronized void flushQueueIfReady() {
        purgeForeignQueue();
        while (activeReady()) {
            Logic.OutQueue.Item itemPeek = this.queue.peek();
            if (itemPeek == null) {
                return;
            }
            this.queue.remove(itemPeek.id);
            if (!saveQueue()) {
                this.queue.enqueue(itemPeek);
                this.switchStatus = "Waiting message could not be saved safely, so it was not sent yet.";
                return;
            }
            String conversation = itemPeek.conversation == null || itemPeek.conversation.isEmpty()
                    ? Logic.channelConversation(itemPeek.channel >= 0 ? itemPeek.channel : this.direct.effectiveChannel())
                    : itemPeek.conversation;
            dispatch(itemPeek.text, conversation);
            this.direct.notifyListenersPublic();
        }
    }

    private void loadQueue() {
        try {
            String string = this.prefs.getString("outQueue", "");
            if (string.isEmpty()) {
                return;
            }
            JSONArray jSONArray = new JSONArray(string);
            int i = 0;
            for (int i2 = 0; i2 < jSONArray.length(); i2++) {
                JSONObject jSONObject = jSONArray.optJSONObject(i2);
                if (jSONObject != null) {
                    String owner = jSONObject.optString("owner", "");
                    if (owner.isEmpty()) {
                        i++;
                    } else {
                        this.queue.enqueue(new Logic.OutQueue.Item(
                                jSONObject.optString("id", "queued-" + UUID.randomUUID()),
                                jSONObject.optString("text"),
                                jSONObject.optLong("ts", System.currentTimeMillis()),
                                owner, jSONObject.optInt("channel", -1),
                                jSONObject.optString("mode", ""),
                                jSONObject.optString("conv", "")));
                    }
                }
            }
            if (i > 0) {
                saveQueue();
                this.switchStatus = "An old waiting message with no owner was removed, so it cannot send under the wrong name.";
            }
        } catch (Exception e) {
        }
    }

    private boolean saveQueue() {
        try {
            JSONArray jSONArray = new JSONArray();
            for (Logic.OutQueue.Item item : this.queue.snapshot()) {
                JSONObject jSONObject = new JSONObject();
                jSONObject.put("id", item.id);
                jSONObject.put("text", item.text);
                jSONObject.put("ts", item.tsMs);
                jSONObject.put("owner", item.owner);
                jSONObject.put("channel", item.channel);
                jSONObject.put("mode", item.mode);
                jSONObject.put("conv", item.conversation);
                jSONArray.put(jSONObject);
            }
            return this.prefs.edit().putString("outQueue", jSONArray.toString()).commit();
        } catch (Exception e) {
            return false;
        }
    }
}
