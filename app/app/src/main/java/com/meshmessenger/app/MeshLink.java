package com.meshmessenger.app;

// Handshake state machine mirroring the official Meshtastic Android
// app (v2.8.5, MeshConnectionManagerImpl / MeshConfigFlowManagerImpl),
// behaviour only:
//
//   transport up
//     -> heartbeat (nonce from 2, +1 per send)
//     -> delay 100 ms
//     -> want_config_id 69420          (stage 1: config)
//     -> config_complete_id 69420
//     -> delay 100 ms -> heartbeat -> delay 100 ms
//     -> want_config_id 69421          (stage 2: node info)
//     -> config_complete_id 69421      (complete)
//
// FromRadio.rebooted restarts from stage 1. A config_complete for
// the wrong stage is ignored. Pure JVM (no Android) so the exact
// sequence is proven against a simulated radio in tests.
//
// v1.16 send-failure handling: a failed want_config send (BLE
// write backlog full, transport momentarily down) is no longer
// ignored. It is kept as pending and reported via
// Listener.onSendFailed so the caller can schedule
// retryPendingSend() off the callback thread (blocking the BLE
// handler thread would stop the GATT queue draining). onReady
// fires only after the stage-2 want_config has been attempted,
// never before it.
public final class MeshLink {
    public static final int WANT_CONFIG_ONLY = 69420;
    public static final int WANT_NODES_ONLY = 69421;
    public static final long STAGE_DELAY_MS = 100L;

    public interface Sender {
        boolean send(byte[] toRadio);
    }

    public interface Sleeper {
        void sleep(long ms);
    }

    public interface Listener {
        // Stage 1 complete and stage-2 want_config attempted:
        // config/channels are in, connection is usable (official
        // app publishes Connected after stage 2; we mark ready
        // here so messaging works while nodes load, as v1.6 did).
        void onReady();

        void onNodesComplete();

        void onRestarting();

        // A handshake send failed and is pending retry. Caller
        // schedules retryPendingSend() (never inline on a BLE
        // callback thread).
        default void onSendFailed(int wantConfigId) {
        }
    }

    public enum Stage { IDLE, CONFIG, NODES, COMPLETE }

    private final Sender sender;
    private final Sleeper sleeper;
    private final Listener listener;
    private Stage stage = Stage.IDLE;
    private int heartbeatNonce;
    private long stageStartedAtMs = 0L;
    private long lastProgressAtMs = 0L;
    private int pendingWantConfig = 0;

    public MeshLink(Sender sender, Sleeper sleeper, Listener listener, int initialNonce) {
        this.sender = sender;
        this.sleeper = sleeper;
        this.listener = listener;
        this.heartbeatNonce = initialNonce < 2 ? 2 : initialNonce;
    }

    public synchronized Stage stage() {
        return stage;
    }

    public synchronized boolean isReady() {
        return stage == Stage.NODES || stage == Stage.COMPLETE;
    }

    public synchronized boolean isComplete() {
        return stage == Stage.COMPLETE;
    }

    public synchronized int nextNonce() {
        return heartbeatNonce;
    }

    public synchronized long stageStartedAtMs() {
        return stageStartedAtMs;
    }

    public synchronized long lastProgressAtMs() {
        return lastProgressAtMs;
    }

    public synchronized int pendingWantConfig() {
        return pendingWantConfig;
    }

    // Send a want_config; on failure keep it pending and tell the
    // listener so a retry gets scheduled. Returns true if sent.
    private boolean sendWantConfig(int id) {
        if (sender.send(Proto.encodeWantConfig(id))) {
            synchronized (this) {
                if (pendingWantConfig == id) {
                    pendingWantConfig = 0;
                }
            }
            return true;
        }
        synchronized (this) {
            pendingWantConfig = id;
        }
        listener.onSendFailed(id);
        return false;
    }

    // Retry a pending want_config send. Safe to call repeatedly;
    // a no-op when nothing is pending or the stage has moved on.
    public boolean retryPendingSend() {
        int id;
        synchronized (this) {
            id = pendingWantConfig;
            if (id == 0
                    || (id == WANT_CONFIG_ONLY && stage != Stage.CONFIG)
                    || (id == WANT_NODES_ONLY && stage != Stage.NODES)) {
                pendingWantConfig = 0;
                return true;
            }
        }
        return sendWantConfig(id);
    }

    // Transport just came up (TCP socket connected + wake bytes
    // sent, or BLE profile subscribed). Official sequence:
    // pre-handshake heartbeat, 100 ms, want_config stage 1.
    public void start() {
        synchronized (this) {
            stage = Stage.CONFIG;
            pendingWantConfig = 0;
            stageStartedAtMs = System.currentTimeMillis();
            lastProgressAtMs = stageStartedAtMs;
        }
        sendHeartbeat();
        sleeper.sleep(STAGE_DELAY_MS);
        sendWantConfig(WANT_CONFIG_ONLY);
    }

    public boolean sendHeartbeat() {
        int nonce;
        synchronized (this) {
            nonce = heartbeatNonce;
            heartbeatNonce = nonce + 1;
        }
        return sender.send(Proto.encodeHeartbeat(nonce));
    }

    // v1.32: only frames accepted for the current handshake
    // stage count as progress for the stall guard. Mesh
    // packets (kind 2), queue status, wrong-stage
    // config_complete and other traffic must not re-arm the
    // stall timer while setup is stuck. Stage 1 accepts
    // my_info (3), config (5), channel (10), metadata (13)
    // and its config_complete; stage 2 accepts node_info (4)
    // and its config_complete; rebooted is accepted in any
    // live stage (it restarts the handshake).
    public static boolean isAcceptedStageFrame(int kind, int configCompleteId,
                                               boolean rebooted, Stage stage) {
        if (stage == null || stage == Stage.IDLE) {
            return false;
        }
        if (kind == 8 && rebooted) {
            return true;
        }
        if (stage == Stage.CONFIG) {
            return kind == 3 || kind == 5 || kind == 10 || kind == 13
                    || (kind == 7 && configCompleteId == WANT_CONFIG_ONLY);
        }
        if (stage == Stage.NODES) {
            return kind == 4
                    || (kind == 7 && configCompleteId == WANT_NODES_ONLY);
        }
        return false;
    }

    // Feed one FromRadio frame. Returns the parsed frame so the
    // caller can process data (packets, nodes, channels); handshake
    // transitions are handled here.
    public Proto.FromRadio handleFrame(byte[] frame) {
        Proto.FromRadio parsed = Proto.parseFromRadio(frame);
        boolean restart = false;
        boolean ready = false;
        boolean nodesDone = false;
        synchronized (this) {
            if (isAcceptedStageFrame(parsed.kind, parsed.configCompleteId,
                    parsed.rebooted, stage)) {
                lastProgressAtMs = System.currentTimeMillis();
            }
            if (parsed.kind == 8 && parsed.rebooted && stage != Stage.IDLE) {
                restart = true;
            } else if (parsed.kind == 7 && parsed.configCompleteId == WANT_CONFIG_ONLY
                    && stage == Stage.CONFIG) {
                stage = Stage.NODES;
                stageStartedAtMs = System.currentTimeMillis();
                ready = true;
            } else if (parsed.kind == 7 && parsed.configCompleteId == WANT_NODES_ONLY
                    && stage == Stage.NODES) {
                stage = Stage.COMPLETE;
                pendingWantConfig = 0;
                nodesDone = true;
            }
        }
        if (restart) {
            listener.onRestarting();
            start();
        } else if (ready) {
            // Inter-stage, official order: delay, heartbeat, delay,
            // then stage 2 want_config. v1.16: onReady fires only
            // after that send has been attempted (and kept pending
            // for retry if it failed), so ready can never strand
            // stage 2 unsent.
            sleeper.sleep(STAGE_DELAY_MS);
            sendHeartbeat();
            sleeper.sleep(STAGE_DELAY_MS);
            sendWantConfig(WANT_NODES_ONLY);
            listener.onReady();
        } else if (nodesDone) {
            listener.onNodesComplete();
        }
        return parsed;
    }
}
