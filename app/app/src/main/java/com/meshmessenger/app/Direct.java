package com.meshmessenger.app;

import android.app.NotificationManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.DhcpInfo;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelUuid;
import android.os.PowerManager;
import com.meshmessenger.app.Engine;
import com.meshmessenger.app.Proto;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/* loaded from: classes.dex */
public class Direct {
    public static final int MAX_BYTES = 200;
    public static final String MDNS_SERVICE_TYPE = "_meshtastic._tcp";
    // v1.20 (sir): ONLY the Home Assistant TCP proxy connects
    // automatically (saved -> mDNS -> homeassistant.local ->
    // subnet scan, Wi-Fi-bound sockets). Direct Wi-Fi/Bluetooth
    // never connect by themselves — only when sir picks a
    // device himself or taps Switch to device (direct only for
    // this session). First ready connection latches.
    public static final int TCP_PORT = 4403;
    public static final String HA_PROXY_NOT_ANSWERING =
            "Home Assistant's Meshtastic TCP proxy isn't answering at that address. "
            + "In Home Assistant: Settings \u2192 Devices & services \u2192 Meshtastic gateway "
            + "\u2192 Configure \u2192 Meshtastic TCP Proxy \u2192 turn on Enable TCP Proxy "
            + "(TCP Port 4403), then Submit.";
    private static final int WANT_CONFIG_ONLY = MeshLink.WANT_CONFIG_ONLY;
    private static final int WANT_NODES_ONLY = MeshLink.WANT_NODES_ONLY;
    private static final UUID LOGRADIO_UUID = UUID.fromString("5a3d6e49-06e6-4422-9944-e9de8cdf9547");
    private static Direct instance;
    private final Context ctx;
    private final Engine engine;
    private volatile BluetoothGattCharacteristic fromNumChar;
    private volatile BluetoothGattCharacteristic fromRadioChar;
    private volatile BluetoothGatt gatt;
    public volatile long lastConnectedAtMs;
    private volatile Thread loopThread;
    private WifiManager.MulticastLock multicastLock;
    private NsdManager.DiscoveryListener nsdListener;
    private NsdManager nsdManager;
    private volatile WriteCallback pendingBleWrite;
    private volatile BluetoothGatt pendingBleGatt;
    // v1.16 per-attempt BLE identity: every bleConnectOnce gets a
    // fresh attempt id; callbacks from any older attempt are stale
    // and must not touch the current attempt's queue, latch, or
    // pending write (loopGen alone is shared across retries).
    private volatile int bleAttemptSeq = 0;
    private volatile int bleCurrentAttempt = 0;
    private volatile int drainRetryCount = 0;
    private volatile boolean drainRetryScheduled = false;
    private volatile PowerManager.WakeLock bleWakeLock;
    private volatile int lastQueueFree = -1;
    private volatile String lastHaFailure = "";
    private volatile String haStepLabel = "";
    private final ExecutorService sendExecutor = Executors.newSingleThreadExecutor();
    private volatile long lastDispatchAtMs = 0L;
    private final SharedPreferences prefs;
    private ScanCallback scanCallback;
    private BluetoothLeScanner scanner;
    private volatile OutputStream tcpOut;
    private volatile Socket tcpSocket;
    // v1.32: socket currently inside connectLan(), registered
    // so stop() can cancel an in-flight connect instead of
    // letting a stale attempt finish and hijack shared state.
    private volatile Socket tcpConnectingSocket;
    private volatile BluetoothGattCharacteristic toRadioChar;
    public static final UUID SERVICE_UUID = UUID.fromString("6ba1b218-15a8-461f-9fa8-5dcae273eafd");
    public static final UUID TORADIO_UUID = UUID.fromString("f75c76d2-129e-4dad-a1dd-7866124401e7");
    public static final UUID FROMRADIO_UUID = UUID.fromString("2c55e69e-4993-11ed-b878-0242ac120002");
    public static final UUID FROMNUM_UUID = UUID.fromString("ed9da18c-a800-4f66-a670-aa7547e34453");
    private static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private final List<Engine.Msg> messages = new ArrayList();
    private final List<Engine.ChannelInfo> channels = new ArrayList();
    private final List<Listener> listeners = new ArrayList();
    private final Map<Integer, String> nodeNames = new ConcurrentHashMap();
    // v1.22 separate chats: every node the radio knows (stage-2
    // node DB, plus anyone heard on a channel / DM), keyed by node
    // num. Nameless nodes included under their !hex id.
    private final Map<Integer, Engine.Person> nodes = new ConcurrentHashMap();
    private final Set<Integer> ownPacketIds = ConcurrentHashMap.newKeySet();
    private volatile long lastPeopleNotifyAt = 0L;
    private volatile boolean peopleNotifyPending = false;
    private final Map<Integer, String> pendingAck = new ConcurrentHashMap();
    public volatile String status = "Looking for Home Assistant (TCP proxy)\u2026";
    public volatile boolean connected = false;
    public volatile boolean setupDone = false;
    public volatile String deviceLabel = "";
    public volatile String myNodeName = "";
    private volatile int myNodeNum = 0;
    private volatile int configId = 0;
    private volatile boolean running = false;
    private volatile int loopGen = 0;
    private volatile long lastFromRadioAt = 0;
    private volatile long transportUpAt = 0;
    private volatile boolean nodesRequested = false;
    private volatile boolean timeSent = false;
    private volatile int scanGen = 0;
    private volatile long lastNodeSaveAt = 0;
    private volatile int loopThreadGen = -1;
    private final Object tcpWriteLock = new Object();
    private final List<Found> wifiFound = new ArrayList();
    public volatile boolean wifiSearching = false;
    public volatile String wifiDiscoveryStatus = "";
    private final ArrayDeque<NsdServiceInfo> resolveQueue = new ArrayDeque<>();
    private boolean resolving = false;
    private long resolvingSinceMs = 0L;
    // v1.32 NSD resolve token: each resolve gets a fresh
    // token; only the current token's callback may clear the
    // resolving state or add a found device. A hung resolve
    // abandoned by the watchdog (or a lost service) has its
    // token invalidated, so its late callback cannot clear a
    // newer resolve's state and start a concurrent resolve.
    private int resolveTokenSeq = 0;
    private int resolvingToken = 0;
    private String resolvingServiceName = null;
    private final Set<String> resolveRetried = new HashSet();
    private volatile int wifiDiscoveryGen = 0;
    private volatile boolean wifiAutoConnect = false;
    private volatile boolean manualPickSuppress = false;
    private volatile boolean autoConnectedThisSession = false;
    // Paths: "ha" (automatic TCP proxy, or manual override),
    // "wifi"/"ble" (direct, manual only). Once connected and
    // ready it latches: no searching or switching until drop.
    public volatile String activePath = "";
    public volatile String haProxyStatus = "";
    // Session-only manual overrides, never persisted: haManual =
    // legacy/manual HA-only (waits for his tap after a drop);
    // deviceManual = sir tapped "Switch to device" or picked a
    // device himself (direct only, automatic HA suppressed).
    // Fresh launch / Reconnect = automatic HA TCP proxy only.
    private volatile boolean haManual = false;
    private volatile boolean deviceManual = false;
    private volatile long lastHaAutoFailureMs = 0L;
    // Last exact Wi-Fi failure (stage + reason), kept in the status
    // through retries/rediscovery instead of being overwritten by
    // a bare "Trying again".
    private volatile String lastWifiFailure = "";
    private volatile boolean manualTransportChosen = false;
    // v1.15: explicit manual pick is attempted first, alone.
    private volatile String manualPickPath = "";
    private final java.util.ArrayDeque<String> diagLog = new java.util.ArrayDeque<>();
    public String diagnostics() {
        StringBuilder sb = new StringBuilder();
        sb.append("Mesh Messenger diagnostics\nstatus: ").append(this.status)
          .append("\npath: ").append(this.activePath)
          .append(" connected=").append(this.connected)
          .append(" setupDone=").append(this.setupDone)
          .append("\nsaved wifi host: ").append(wifiHost())
          .append(" name: ").append(wifiDeviceName())
          .append("\nsaved ble: ").append(bleAddress()).append(" ").append(bleName())
          .append("\nha host: ").append(haAddressText())
          .append(" haManual=").append(this.haManual)
          .append(" deviceManual=").append(this.deviceManual)
          .append(" lastHaAutoFailureAgeMs=").append(this.lastHaAutoFailureMs == 0 ? -1
                  : System.currentTimeMillis() - this.lastHaAutoFailureMs)
          .append("\nlast HA failure: ").append(this.lastHaFailure)
          .append("\nha step: ").append(this.haStepLabel)
          .append("\npeople: ").append(people().size())
          .append(" channels: ").append(channels().size())
          .append(" myNode: ").append(Proto.nodeIdHex(this.myNodeNum))
          .append(" mapNodes: ").append(mapNodes().size())
          .append("\nradio queue free: ").append(this.lastQueueFree)
          .append("\nlast inbound age ms: ")
          .append(this.lastFromRadioAt == 0 ? -1 : System.currentTimeMillis() - this.lastFromRadioAt)
          .append("\n--- log ---\n");
        synchronized (this.diagLog) { for (String s : this.diagLog) sb.append(s).append("\n"); }
        return sb.toString();
    }
    void diag(String s) {
        synchronized (this.diagLog) {
            this.diagLog.addLast(new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                    .format(new java.util.Date()) + " " + s);
            while (this.diagLog.size() > 120) this.diagLog.removeFirst();
        }
        notifyListeners();
    }

    // Prominent on-screen step log (v1.19): last lines of the
    // connection log, shown under the status so sir can see
    // exactly which step automatic connection reached.
    public String stepLogText() {
        java.util.List<String> lines;
        synchronized (this.diagLog) {
            lines = new ArrayList<>(this.diagLog);
        }
        return Logic.lastLines(lines, 8);
    }

    // v1.19/v1.20: a fresh app launch is automatic HA TCP
    // proxy again. Manual overrides are session-only, but the
    // foreground service keeps the process (and the flags)
    // alive across close/reopen, so a Switch tap could silently
    // suppress automatic HA forever. Clear them on fresh launch.
    public void onFreshLaunch() {
        boolean wasManual = this.haManual || this.deviceManual;
        this.haManual = false;
        this.deviceManual = false;
        this.lastHaAutoFailureMs = 0L;
        diag("fresh launch: automatic Home Assistant TCP proxy only"
                + (wasManual ? " (manual override cleared)" : "")
                + (userDisconnected() ? " — but manually disconnected, tap Reconnect" : ""));
        if (wasManual && this.running && !latchedConnected()) {
            restart();
        }
    }

    // All Wi-Fi networks (not VPN), best first: validated +
    // internet-capable, then any Wi-Fi. With a VPN up,
    // getAllNetworks can also list local-only / Wi-Fi-aware
    // networks whose bindSocket returns EPERM (sir's v1.20 log:
    // "Binding socket to network 290 failed: EPERM"), so never
    // trust just the first Wi-Fi network found.
    private List<Network> wifiNetworks() {
        List<Network> validated = new ArrayList();
        List<Network> plain = new ArrayList();
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    this.ctx.getSystemService("connectivity");
            if (cm == null) return plain;
            for (Network network : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                if (caps == null
                        || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                        || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                    continue;
                }
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    validated.add(network);
                } else if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    plain.add(0, network);
                } else {
                    plain.add(network);
                }
            }
        } catch (Exception e) {
            diag("wifi network lookup error: " + e);
        }
        validated.addAll(plain);
        return validated;
    }

    private Network wifiNetwork() {
        List<Network> nets = wifiNetworks();
        return nets.isEmpty() ? null : nets.get(0);
    }

    // Ask Android explicitly for a Wi-Fi (not VPN) network and
    // wait briefly for it. A network obtained this way is one
    // this app is allowed to use, which avoids stale/local-only
    // entries from getAllNetworks that bindSocket rejects.
    private Network requestedWifiNetwork() {
        final Network[] got = new Network[1];
        final CountDownLatch latch = new CountDownLatch(1);
        ConnectivityManager cm = (ConnectivityManager)
                this.ctx.getSystemService("connectivity");
        if (cm == null) return null;
        ConnectivityManager.NetworkCallback cb =
                new ConnectivityManager.NetworkCallback() {
                    @Override public void onAvailable(Network network) {
                        got[0] = network;
                        latch.countDown();
                    }
                };
        try {
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
            cm.requestNetwork(req, cb, 3000);
            latch.await(3, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            diag("wifi requestNetwork error: " + e);
        } finally {
            try { cm.unregisterNetworkCallback(cb); } catch (Exception e) { }
        }
        if (got[0] != null) diag("wifi network via requestNetwork: " + got[0]);
        return got[0];
    }

    private InetAddress wifiLocalAddress(Network network) {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    this.ctx.getSystemService("connectivity");
            LinkProperties props = cm == null || network == null ? null
                    : cm.getLinkProperties(network);
            if (props != null) {
                for (LinkAddress la : props.getLinkAddresses()) {
                    if (la.getAddress() instanceof Inet4Address) {
                        return la.getAddress();
                    }
                }
            }
        } catch (Exception e) { }
        return null;
    }

    // Connect a TCP socket to a LAN host, bypassing any VPN.
    // Tries, each with a FRESH socket (a socket whose bindSocket
    // failed with EPERM is poisoned — reusing it on the default
    // VPN route was the v1.20 failure):
    //   1. each Wi-Fi network's socket factory (binds at birth)
    //   2. bindSocket on each Wi-Fi network
    //   3. requestNetwork Wi-Fi, factory + bindSocket
    //   4. source-address bind to the phone's Wi-Fi IP
    //   5. plain socket, pre-resolved address (no DNS for IPs)
    // First success wins; every failure is logged exactly.
    // If Android itself forbids leaving the VPN (always-on VPN
    // + block-without-VPN), all fail and the log says so plainly.
    // Register an in-flight connect socket for stop()
    // cancellation. False = generation already stale.
    private boolean registerConnectingSocket(Socket sock, int gen) {
        synchronized (this) {
            if (!this.running || gen != this.loopGen) {
                return false;
            }
            this.tcpConnectingSocket = sock;
            return true;
        }
    }

    private void unregisterConnectingSocket(Socket sock) {
        synchronized (this) {
            if (this.tcpConnectingSocket == sock) {
                this.tcpConnectingSocket = null;
            }
        }
    }

    private void closeConnectingTcp() {
        Socket sock;
        synchronized (this) {
            sock = this.tcpConnectingSocket;
            this.tcpConnectingSocket = null;
        }
        if (sock != null) {
            try { sock.close(); } catch (Exception e) { }
        }
    }

    private Socket connectLan(String host, int port, int timeoutMs,
                              String what, int gen) throws IOException {
        InetAddress addr;
        try {
            addr = InetAddress.getByName(host);
        } catch (UnknownHostException e) {
            // Hostname (homeassistant.local) may only resolve via
            // Wi-Fi DNS; try each Wi-Fi network's resolver.
            addr = null;
            for (Network net : wifiNetworks()) {
                try {
                    InetAddress[] all = net.getAllByName(host);
                    if (all.length > 0) { addr = all[0]; break; }
                } catch (Exception e2) { }
            }
            if (addr == null) throw e;
        }
        InetSocketAddress target = new InetSocketAddress(addr, port);
        // Cap each strategy so trying several cannot stall the cycle.
        timeoutMs = Math.min(timeoutMs, 2500);
        List<Network> nets = wifiNetworks();
        diag(what + ": " + nets.size() + " Wi-Fi network(s), target " + target);
        IOException last = null;
        boolean sawEperm = false;
        for (int i = 0; i < nets.size(); i++) {
            Network net = nets.get(i);
            // 1. socket factory
            Socket factorySock = null;
            try {
                factorySock = net.getSocketFactory().createSocket();
                if (!registerConnectingSocket(factorySock, gen)) {
                    throw new IOException("stale connection attempt");
                }
                factorySock.connect(target, timeoutMs);
                if (!this.running || gen != this.loopGen) {
                    throw new IOException("stale connection attempt");
                }
                diag(what + ": connected via Wi-Fi network factory " + net);
                return factorySock;
            } catch (IOException e) {
                last = e;
                if (String.valueOf(e).contains("EPERM")) sawEperm = true;
                diag(what + ": factory " + net + " failed: " + e);
                if (factorySock != null) {
                    unregisterConnectingSocket(factorySock);
                    try { factorySock.close(); } catch (Exception e2) { }
                }
                if (!this.running || gen != this.loopGen) throw e;
            }
            // 2. bindSocket, fresh socket
            Socket sock = new Socket();
            try {
                if (!registerConnectingSocket(sock, gen)) {
                    throw new IOException("stale connection attempt");
                }
                net.bindSocket(sock);
                sock.connect(target, timeoutMs);
                if (!this.running || gen != this.loopGen) {
                    throw new IOException("stale connection attempt");
                }
                diag(what + ": connected via bindSocket " + net);
                return sock;
            } catch (IOException e) {
                last = e;
                if (String.valueOf(e).contains("EPERM")) sawEperm = true;
                diag(what + ": bindSocket " + net + " failed: " + e);
                unregisterConnectingSocket(sock);
                try { sock.close(); } catch (Exception e2) { }
                if (!this.running || gen != this.loopGen) throw e;
            }
        }
        // 3. explicitly requested Wi-Fi network
        Network req = requestedWifiNetwork();
        if (req != null && !nets.contains(req)) {
            Socket reqSock = null;
            try {
                reqSock = req.getSocketFactory().createSocket();
                if (!registerConnectingSocket(reqSock, gen)) {
                    throw new IOException("stale connection attempt");
                }
                reqSock.connect(target, timeoutMs);
                if (!this.running || gen != this.loopGen) {
                    throw new IOException("stale connection attempt");
                }
                diag(what + ": connected via requested Wi-Fi " + req);
                return reqSock;
            } catch (IOException e) {
                last = e;
                if (String.valueOf(e).contains("EPERM")) sawEperm = true;
                diag(what + ": requested Wi-Fi failed: " + e);
                if (reqSock != null) {
                    unregisterConnectingSocket(reqSock);
                    try { reqSock.close(); } catch (Exception e2) { }
                }
                if (!this.running || gen != this.loopGen) throw e;
            }
        }
        // 4. source-address bind to phone's Wi-Fi IP
        for (Network net : nets) {
            InetAddress local = wifiLocalAddress(net);
            if (local == null) continue;
            Socket sock = new Socket();
            try {
                if (!registerConnectingSocket(sock, gen)) {
                    throw new IOException("stale connection attempt");
                }
                sock.bind(new InetSocketAddress(local, 0));
                sock.connect(target, timeoutMs);
                if (!this.running || gen != this.loopGen) {
                    throw new IOException("stale connection attempt");
                }
                diag(what + ": connected via source bind " + local);
                return sock;
            } catch (IOException e) {
                last = e;
                diag(what + ": source bind " + local + " failed: " + e);
                unregisterConnectingSocket(sock);
                try { sock.close(); } catch (Exception e2) { }
                if (!this.running || gen != this.loopGen) throw e;
            }
            break;
        }
        // 5. plain socket, resolved address
        Socket sock = new Socket();
        try {
            if (!registerConnectingSocket(sock, gen)) {
                throw new IOException("stale connection attempt");
            }
            sock.connect(target, timeoutMs);
            if (!this.running || gen != this.loopGen) {
                throw new IOException("stale connection attempt");
            }
            diag(what + ": connected via default route");
            return sock;
        } catch (IOException e) {
            last = e;
            diag(what + ": default route failed: " + e);
            unregisterConnectingSocket(sock);
            try { sock.close(); } catch (Exception e2) { }
        }
        if (sawEperm) {
            diag(what + ": Android/VPN is blocking this app from the "
                    + "Wi-Fi LAN (EPERM). Fix on phone: exclude Mesh "
                    + "Messenger from the VPN (split tunnelling / allow "
                    + "LAN), or turn off 'Block connections without VPN'.");
        }
        throw last != null ? last : new IOException("connect failed");
    }

    public boolean haManual() {
        return this.haManual;
    }

    public boolean deviceManual() {
        return this.deviceManual;
    }

    public boolean manualTransportChosen() {
        return this.manualTransportChosen;
    }

    // True when a healthy connection exists, so no discovery, scanning
    // or auto-connect may run (find once, connect, stay).
    public boolean latchedConnected() {
        return this.connected && this.setupDone;
    }

    private boolean autoDiscoveryBlocked(StringBuilder why) {
        if (latchedConnected()) {
            why.append("Already connected to ").append(this.deviceLabel.isEmpty() ? "your device" : this.deviceLabel).append(" — staying on this connection. Tap Search only if you want to change device yourself.");
            return true;
        }
        return false;
    }
    private final List<Found> found = new ArrayList();
    public volatile boolean scanning = false;
    public volatile String bleDiscoveryStatus = "";
    private volatile boolean bleAutoConnect = false;
    private volatile long lastFoundNotifyAt = 0;
    private final Queue<Runnable> gattQueue = new ArrayDeque();
    private boolean gattBusy = false;
    private volatile boolean drainWanted = false;
    private volatile boolean drainAgain = false;
    private volatile boolean initialDrainDone = false;
    private final Map<Object, WriteCallback> queuedWriteCallbacks = new ConcurrentHashMap();
    private final Object bleLock = new Object();
    private volatile long gattOpStartedAt = 0;
    private volatile long bleConnectedAt = 0;
    private volatile boolean discoverStarted = false;
    private volatile long lastHeartbeatAt = 0;
    private volatile int bleMtu = 0;
    // Official data-layer heartbeat nonce: starts at 2 and keeps
    // climbing across reconnects for the life of the process.
    private volatile int heartbeatNonce = 2;
    private volatile MeshLink link;
    private volatile ExecutorService tcpWriter;
    private volatile BluetoothGattCharacteristic logRadioChar;
    private volatile CountDownLatch bleDisconnectLatch;
    private final List<Long> scanStartTimes = new ArrayList();

    public static class Found {
        public String address;
        public String host;
        public String name;
        public int rssi;
        public String kind = "ble";
        public int port = Direct.TCP_PORT;
        public String id = "";
        public String detail = "";
        public String serviceName = "";
    }

    public interface Listener {
        void onChanged();
    }

    interface WriteCallback {
        void onDone(boolean z);
    }

    public static synchronized Direct get(Context context) {
        if (instance == null) {
            try {
                instance = new Direct(context.getApplicationContext());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        return instance;
    }

    private Direct(Context context) throws JSONException, IOException {
        this.lastConnectedAtMs = 0L;
        this.ctx = context;
        this.prefs = context.getSharedPreferences("meshmessenger", 0);
        this.engine = Engine.get(context);
        this.lastConnectedAtMs = this.prefs.getLong("directLastConnectedAt", 0L);
        loadCache();
        loadNodeNames();
    }

    public String transport() {
        String saved = this.prefs.getString("directTransport", "wifi");
        if ("wifi".equals(saved) || "ble".equals(saved)) {
            return saved;
        }
        if ("ha".equals(saved)) {
            return saved;
        }
        return !wifiHost().isEmpty() ? "wifi" : !bleAddress().isEmpty() ? "ble" : "wifi";
    }

    public String haHost() {
        return this.prefs.getString("haProxyHost", "").trim();
    }

    public int haPort() {
        int port = this.prefs.getInt("haProxyPort", TCP_PORT);
        return port >= 1 && port <= 65535 ? port : TCP_PORT;
    }

    public boolean haAddressManual() {
        return this.prefs.getBoolean("haProxyManual", false) && !haHost().isEmpty();
    }

    // The v1.6 gate, restored: HA counts as set up only with a typed
    // address or a proxy that has answered a handshake before.
    public boolean haConfigured() {
        return Logic.haConfigured(this.prefs.getBoolean("haProxyManual", false),
                haHost(), this.prefs.getBoolean("haProxyAnswered", false));
    }

    public String haAddressText() {
        return haHost().isEmpty() ? "" : haHost() + ":" + haPort();
    }

    // Typing a Home Assistant address and tapping Connect saves
    // it and returns to automatic TCP proxy (saved address is
    // tried first, then discovery; retries by itself).
    public void chooseHaAddress(String host, int port) {
        this.autoConnectedThisSession = false;
        this.manualPickSuppress = false;
        this.manualTransportChosen = false;
        this.prefs.edit().putBoolean("directDisconnected", false)
                .putString("haProxyHost", host == null ? "" : host.trim())
                .putInt("haProxyPort", port >= 1 && port <= 65535 ? port : TCP_PORT)
                .putBoolean("haProxyManual", true)
                .putBoolean("haProxyAnswered", false)
                .putString("directTransport", "ha").apply();
        this.haManual = false;
        this.deviceManual = false;
        this.lastHaAutoFailureMs = 0L;
        restart();
    }

    public void clearHaAddress() {
        this.manualTransportChosen = false;
        this.prefs.edit().remove("haProxyHost").remove("haProxyPort")
                .putBoolean("haProxyManual", false)
                .putBoolean("haProxyAnswered", false)
                .putString("directTransport",
                        !wifiHost().isEmpty() ? "wifi" : !bleAddress().isEmpty() ? "ble" : "wifi")
                .apply();
        this.haProxyStatus = "";
        this.haManual = false;
        this.deviceManual = false;
        this.lastHaAutoFailureMs = 0L;
        restart();
    }

    public String pathLabel() {
        String path = this.activePath.isEmpty() ? transport() : this.activePath;
        if ("ha".equals(path)) {
            return "Home Assistant";
        }
        if ("wifi".equals(path)) {
            String name = wifiDeviceName().isEmpty() ? wifiHost() : wifiDeviceName();
            return name.isEmpty() ? "Wi-Fi device" : name + " (Wi-Fi)";
        }
        String name = bleName();
        return name.isEmpty() ? "Bluetooth device" : name + " (Bluetooth)";
    }

    public void setTransport(String str) {
        this.prefs.edit().putString("directTransport", str).apply();
    }

    public String bleAddress() {
        // v1.32: always uppercase (legacy saved lowercase
        // addresses must still connect and compare equal).
        return Logic.normalizeBleAddress(
                this.prefs.getString("directBleAddr", ""));
    }

    public String bleName() {
        return this.prefs.getString("directBleName", "");
    }

    public String wifiHost() {
        return this.prefs.getString("directHost", "");
    }

    public String wifiDeviceId() {
        return this.prefs.getString("directWifiId", "");
    }

    public String wifiDeviceName() {
        return this.prefs.getString("directWifiName", "");
    }

    public int wifiPort() {
        return this.prefs.getInt("directPort", TCP_PORT);
    }

    public boolean hasDevice() {
        return hasSavedDevice() || haConfigured();
    }

    public boolean hasSavedDevice() {
        return !wifiHost().isEmpty() || !bleAddress().isEmpty();
    }

    public int channel() {
        return this.prefs.getInt("directChannel", -1);
    }

    public int effectiveChannel() {
        int iChannel = channel();
        if (iChannel < 0) {
            return 0;
        }
        return iChannel;
    }

    public void setChannel(int i) {
        this.prefs.edit().putInt("directChannel", i).putString("directConversation", Logic.channelConversation(i)).apply();
        notifyListeners();
    }

    // v1.7 per-person messaging in direct mode. People are the nodes the
    // radio knows (node DB names, persisted) plus anyone who has sent us a
    // message; the radio gives no favourite/public-key info here, so direct
    // DMs go on the picked channel addressed to that one node.
    public String selectedConversation() {
        String str = this.prefs.getString("directConversation", "");
        if (Logic.isNodeConversation(str) || Logic.isChannelConversation(str)
                || Logic.isEmergencyConversation(str)) {
            return str;
        }
        return Logic.channelConversation(effectiveChannel());
    }

    public void setSelectedConversation(String str) {
        if (str == null || str.isEmpty()) {
            return;
        }
        this.prefs.edit().putString("directConversation", str).apply();
        if (Logic.isChannelConversation(str)) {
            this.prefs.edit().putInt("directChannel", Logic.conversationChannel(str, effectiveChannel())).apply();
        }
        notifyListeners();
    }

    // Record/update one known node. Returns true when the people
    // list visibly changed (new node, new name, favourite).
    private boolean recordNode(int num, String longName, String shortName,
                               String userId, long lastHeard, int hopsAway,
                               boolean favorite, int channel, boolean hasPublicKey) {
        if (num == 0) {
            return false;
        }
        Engine.Person person = this.nodes.get(Integer.valueOf(num));
        boolean isNew = person == null;
        if (isNew) {
            person = new Engine.Person();
            person.num = num;
            person.conversation = Logic.nodeConversation(num);
            person.userId = Proto.nodeIdHex(num);
            this.nodes.put(Integer.valueOf(num), person);
        }
        boolean changed = isNew;
        String name = longName != null && !longName.isEmpty() ? longName
                : shortName != null && !shortName.isEmpty() ? shortName : "";
        if (!name.isEmpty() && !name.equals(person.name)) {
            person.name = name;
            changed = true;
        }
        if (person.name == null || person.name.isEmpty()) {
            String saved = this.nodeNames.get(Integer.valueOf(num));
            person.name = saved != null && !saved.isEmpty()
                    ? saved : "Node " + Proto.nodeIdHex(num);
        }
        if (shortName != null && !shortName.isEmpty()) {
            person.shortName = shortName;
        }
        if (userId != null && !userId.isEmpty()) {
            person.userId = userId;
        }
        if (lastHeard > person.lastHeard) {
            person.lastHeard = lastHeard;
        }
        if (hopsAway >= 0) {
            person.hopsAway = hopsAway;
        }
        if (favorite != person.favorite) {
            person.favorite = favorite;
            changed = true;
        }
        if (channel >= 0) {
            person.channel = channel;
        }
        if (hasPublicKey) {
            person.hasPublicKey = true;
        }
        if (!name.isEmpty() && !name.equals(this.nodeNames.get(Integer.valueOf(num)))) {
            this.nodeNames.put(Integer.valueOf(num), name);
            try {
                saveNodeNamesThrottled();
            } catch (Exception e) {
            }
        }
        return changed;
    }

    // v1.24 node map: fold position/telemetry/SNR from a node DB
    // entry or a live position/telemetry packet into the node.
    // Returns true when anything map-visible changed.
    private boolean recordNodeMapData(int num, Proto.FromRadio fr) {
        if (num == 0 || fr == null) return false;
        Engine.Person person = this.nodes.get(Integer.valueOf(num));
        if (person == null) {
            recordNode(num, "", "", "", 0L, -1, false, -1, false);
            person = this.nodes.get(Integer.valueOf(num));
            if (person == null) return false;
        }
        boolean changed = false;
        if (fr.nodeHasPosition && Logic.validPosition(fr.nodeLatitude, fr.nodeLongitude)) {
            if (!person.hasPosition
                    || Math.abs(person.latitude - fr.nodeLatitude) > 1.0e-7d
                    || Math.abs(person.longitude - fr.nodeLongitude) > 1.0e-7d) {
                changed = true;
            }
            person.hasPosition = true;
            person.latitude = fr.nodeLatitude;
            person.longitude = fr.nodeLongitude;
            if (fr.nodePositionTime > person.positionTime) {
                person.positionTime = fr.nodePositionTime;
            }
        }
        if (fr.nodeHasAltitude) {
            person.altitude = fr.nodeAltitude;
            person.hasAltitude = true;
        }
        if (fr.nodeBatteryLevel >= 0 && fr.nodeBatteryLevel != person.batteryLevel) {
            person.batteryLevel = fr.nodeBatteryLevel;
            changed = true;
        }
        if (fr.nodeVoltage > 0.0f) person.voltage = fr.nodeVoltage;
        if (!Float.isNaN(fr.nodeSnr)) person.snr = fr.nodeSnr;
        person.isSelf = num == this.myNodeNum && this.myNodeNum != 0;
        return changed;
    }

    // Every node for the map, own node included (people() hides
    // own node because you don't chat with yourself). Sorted
    // own first, then positioned, then last heard.
    public List<Engine.Person> mapNodes() {
        ArrayList<Engine.Person> list = new ArrayList(this.nodes.values());
        for (Engine.Person person : list) {
            person.isSelf = person.num == this.myNodeNum && this.myNodeNum != 0;
        }
        Collections.sort(list, new Comparator() {
            @Override public int compare(Object aObj, Object bObj) {
                Engine.Person a = (Engine.Person) aObj;
                Engine.Person b = (Engine.Person) bObj;
                if (a.isSelf != b.isSelf) return a.isSelf ? -1 : 1;
                if (a.hasPosition != b.hasPosition) return a.hasPosition ? -1 : 1;
                if (a.lastHeard != b.lastHeard) return Long.compare(b.lastHeard, a.lastHeard);
                return a.name.compareToIgnoreCase(b.name);
            }
        });
        return list;
    }

    public int myNodeNum() {
        return this.myNodeNum;
    }

    // Node/channel arrivals stream in hundreds during stage 2;
    // refresh the picker at most ~2x/s, with a trailing refresh so
    // the final list always lands (v1.21 never notified at all,
    // so "No people yet" stayed until some unrelated refresh).
    private void notifyPeopleSoon() {
        long now = System.currentTimeMillis();
        if (now - this.lastPeopleNotifyAt >= 500L) {
            this.lastPeopleNotifyAt = now;
            notifyListeners();
            return;
        }
        synchronized (this) {
            if (this.peopleNotifyPending) {
                return;
            }
            this.peopleNotifyPending = true;
        }
        Thread thread = new Thread(new Runnable() {
            @Override public void run() {
                sleepQuiet(550L);
                synchronized (Direct.this) {
                    Direct.this.peopleNotifyPending = false;
                }
                Direct.this.lastPeopleNotifyAt = System.currentTimeMillis();
                Direct.this.notifyListeners();
            }
        }, "people-refresh");
        thread.setDaemon(true);
        thread.start();
    }

    public List<Engine.Person> people() {
        java.util.TreeMap<Integer, Engine.Person> map = new java.util.TreeMap();
        for (Engine.Person person : this.nodes.values()) {
            if (person.num != 0 && person.num != this.myNodeNum) {
                map.put(Integer.valueOf(person.num), person);
            }
        }
        // Anyone in message history (DM or channel sender) gets a
        // separate chat even before the node DB names them.
        synchronized (this.messages) {
            for (Engine.Msg msg : this.messages) {
                int num = msg.fromNum;
                String conversation = Engine.conversationOf(msg);
                if (num == 0 && Logic.isNodeConversation(conversation)) {
                    num = Logic.conversationNode(conversation);
                }
                if (num != 0 && num != this.myNodeNum
                        && !map.containsKey(Integer.valueOf(num))) {
                    Engine.Person person = new Engine.Person();
                    person.num = num;
                    person.conversation = Logic.nodeConversation(num);
                    String saved = this.nodeNames.get(Integer.valueOf(num));
                    person.name = saved != null && !saved.isEmpty() ? saved
                            : !msg.outgoing && msg.fromName != null && !msg.fromName.isEmpty()
                            ? msg.fromName : "Node " + Proto.nodeIdHex(num);
                    person.userId = Proto.nodeIdHex(num);
                    person.lastHeard = (long) msg.ts;
                    map.put(Integer.valueOf(num), person);
                }
            }
        }
        ArrayList arrayList = new ArrayList(map.values());
        Collections.sort(arrayList, new Comparator() {
            @Override
            public final int compare(Object obj, Object obj2) {
                Engine.Person a = (Engine.Person) obj;
                Engine.Person b = (Engine.Person) obj2;
                if (a.favorite != b.favorite) {
                    return a.favorite ? -1 : 1;
                }
                if (a.lastHeard != b.lastHeard) {
                    return Long.compare(b.lastHeard, a.lastHeard);
                }
                return a.name.compareToIgnoreCase(b.name);
            }
        });
        return arrayList;
    }

    public int personChannel(String conversation) {
        if (Logic.isNodeConversation(conversation)) {
            Engine.Person person = this.nodes.get(
                    Integer.valueOf(Logic.conversationNode(conversation)));
            if (person != null) {
                return person.channel;
            }
        }
        return -1;
    }

    public String personName(String conversation) {
        for (Engine.Person person : people()) {
            if (person.conversation.equals(conversation)) {
                return person.name;
            }
        }
        return "";
    }

    public double lastRead(String conversation) {
        long j = this.prefs.getLong("directRead:" + conversation, 0L);
        return j == 0 ? lastRead() : j / 1000.0d;
    }

    public void markRead(String conversation) {
        this.prefs.edit().putLong("directRead:" + conversation, System.currentTimeMillis()).apply();
        NotificationManager notificationManager = (NotificationManager) this.ctx.getSystemService("notification");
        if (notificationManager != null) {
            notificationManager.cancel(2001);
        }
    }

    public int unreadCount(String conversation) {
        int i = 0;
        double dLastRead = lastRead(conversation);
        synchronized (this.messages) {
            for (Engine.Msg msg : this.messages) {
                if (!msg.outgoing && effectiveConversation(msg).equals(conversation) && msg.ts > dLastRead) {
                    i++;
                }
            }
        }
        return i;
    }

    public boolean isRunning() {
        return this.running;
    }

    public double lastRead() {
        return this.prefs.getLong("directLastReadMs", 0L) / 1000.0d;
    }

    public void markRead() {
        this.prefs.edit().putLong("directLastReadMs", System.currentTimeMillis()).apply();
        NotificationManager notificationManager = (NotificationManager) this.ctx.getSystemService("notification");
        if (notificationManager != null) {
            notificationManager.cancel(2001);
        }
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

    public void notifyListenersPublic() {
        notifyListeners();
    }

    public void addFailedLocal(String str, String str2) {
        addFailedLocal(str, effectiveChannel(), str2);
    }

    public void addFailedLocal(String str, String conversation, String str2) {
        addFailedLocal(str, Logic.conversationChannel(conversation, effectiveChannel()), str2, conversation);
    }

    public void addFailedLocal(String str, int i, String str2) {
        addFailedLocal(str, i, str2, Logic.channelConversation(i));
    }

    private void addFailedLocal(String str, int i, String str2, String conversation) {
        Engine.Msg msg = new Engine.Msg();
        msg.id = "direct-" + UUID.randomUUID();
        msg.ts = System.currentTimeMillis() / 1000.0d;
        msg.channel = i;
        msg.conversation = conversation;
        msg.fromNum = this.myNodeNum;
        msg.toNum = Logic.isNodeConversation(conversation)
                ? Logic.conversationNode(conversation) : Proto.BROADCAST;
        msg.outgoing = true;
        msg.fromName = this.engine.directName();
        msg.sentBy = this.engine.directName();
        msg.prefix = this.engine.directName();
        msg.text = Logic.isEmergencyConversation(conversation)
                ? Logic.emergencyWireText(this.engine.directName(), str)
                : Logic.stampedText(this.engine.directName(), str.trim());
        msg.rawText = str.trim();
        msg.status = "failed";
        msg.error = str2 + " Tap to retry.";
        upsert(msg, false);
    }

    public void notifyListeners() {
        ArrayList arrayList;
        synchronized (this.listeners) {
            arrayList = new ArrayList(this.listeners);
        }
        Iterator it = arrayList.iterator();
        while (it.hasNext()) {
            ((Listener) it.next()).onChanged();
        }
    }

    public List<Engine.Msg> messagesForChannel() {
        return messagesForConversation(Logic.channelConversation(effectiveChannel()));
    }

    public List<Engine.Msg> messagesForConversation(String conversation) {
        ArrayList arrayList = new ArrayList();
        synchronized (this.messages) {
            for (Engine.Msg msg : this.messages) {
                if (effectiveConversation(msg).equals(conversation)) {
                    arrayList.add(msg);
                }
            }
        }
        Collections.sort(arrayList, new Comparator() { // from class: com.meshmessenger.app.Direct.1
            @Override // java.util.Comparator
            public final int compare(Object obj, Object obj2) {
                return Double.compare(((Engine.Msg) obj).ts, ((Engine.Msg) obj2).ts);
            }
        });
        return arrayList;
    }

    public List<Engine.ChannelInfo> channels() {
        ArrayList arrayList;
        synchronized (this.channels) {
            arrayList = new ArrayList(this.channels);
        }
        return arrayList;
    }

    // v1.26 emergency block: a channel counts as public only
    // when the radio says its key is public/simple. Unknown or
    // private channels never sort into Emergency.
    public boolean isPublicChannel(int index) {
        for (Engine.ChannelInfo info : channels()) {
            if (info.index == index) {
                return info.isPublic || info.simpleKey;
            }
        }
        return false;
    }

    public int publicChannelIndex() {
        for (Engine.ChannelInfo info : channels()) {
            if (info.isPublic || info.simpleKey) {
                return info.index;
            }
        }
        return -1;
    }

    // Where a stored message files for display: plain emergency
    // messages on a public channel file in Emergency only, never
    // duplicated in that channel's chat.
    private String effectiveConversation(Engine.Msg msg) {
        return Logic.conversationForPlainPacket(
                Engine.conversationOf(msg), msg.text,
                isPublicChannel(msg.channel));
    }

    private void upsert(Engine.Msg msg, boolean z) {
        boolean z2;
        synchronized (this.messages) {
            int i = 0;
            while (true) {
                if (i >= this.messages.size()) {
                    z2 = false;
                    break;
                } else if (!this.messages.get(i).id.equals(msg.id)) {
                    i++;
                } else {
                    this.messages.set(i, msg);
                    z2 = true;
                    break;
                }
            }
            if (!z2) {
                this.messages.add(msg);
                if (this.messages.size() > 600) {
                    Collections.sort(this.messages, new Comparator() { // from class: com.meshmessenger.app.Direct.2
                        @Override // java.util.Comparator
                        public final int compare(Object obj, Object obj2) {
                            return Double.compare(((Engine.Msg) obj).ts, ((Engine.Msg) obj2).ts);
                        }
                    });
                    while (this.messages.size() > 600) {
                        this.messages.remove(0);
                    }
                }
            }
        }
        saveCache();
        notifyListeners();
        if (z && !msg.outgoing) {
            this.engine.onDirectIncoming(msg, true, lastRead(effectiveConversation(msg)));
        }
    }

    private Engine.Msg findMsg(String str) {
        synchronized (this.messages) {
            for (Engine.Msg msg : this.messages) {
                if (msg.id.equals(str)) {
                    return msg;
                }
            }
            return null;
        }
    }

    private File cacheFile() {
        return new File(this.ctx.getFilesDir(), "messages-direct.json");
    }

    private void loadCache() throws IOException {
        try {
            File fileCacheFile = cacheFile();
            if (fileCacheFile.exists()) {
                int length = (int) fileCacheFile.length();
                byte[] bArr = new byte[length];
                FileInputStream fileInputStream = new FileInputStream(fileCacheFile);
                int i = 0;
                while (i < length) {
                    int i2 = fileInputStream.read(bArr, i, length - i);
                    if (i2 <= 0) {
                        break;
                    } else {
                        i += i2;
                    }
                }
                fileInputStream.close();
                JSONArray jSONArray = new JSONArray(new String(bArr, StandardCharsets.UTF_8));
                synchronized (this.messages) {
                    for (int i3 = 0; i3 < jSONArray.length(); i3++) {
                        JSONObject jSONObject = jSONArray.getJSONObject(i3);
                        Engine.Msg msg = new Engine.Msg();
                        msg.id = jSONObject.optString("id");
                        msg.ts = jSONObject.optDouble("ts");
                        msg.channel = jSONObject.optInt("channel");
                        msg.conversation = jSONObject.optString("conv", Logic.channelConversation(msg.channel));
                        msg.outgoing = jSONObject.optBoolean("out");
                        msg.fromName = jSONObject.optString("from");
                        msg.sentBy = jSONObject.optString("sentBy");
                        msg.text = jSONObject.optString("text");
                        msg.rawText = jSONObject.optString("raw", msg.text);
                        msg.status = jSONObject.optString("status", "received");
                        msg.error = jSONObject.optString("error");
                        msg.prefix = jSONObject.optString("prefix");
                        msg.fromNum = jSONObject.optInt("fromNum");
                        msg.toNum = jSONObject.optInt("toNum");
                        msg.verified = jSONObject.optBoolean("verified");
                        if (Mlg1.isEnvelopeText(msg.text)
                                || Mlg1.isEnvelopeText(msg.rawText)) {
                            continue; // locked envelope, never plain chat
                        }
                        if (!msg.id.isEmpty()) {
                            if ("sending".equals(msg.status)) {
                                msg.status = "unknown";
                                msg.error = "App closed while sending, so it may already have sent. Check before tapping to retry.";
                            }
                            this.messages.add(msg);
                        }
                    }
                }
            }
        } catch (Exception e) {
        }
    }

    private synchronized void saveCache() {
        try {
            JSONArray jSONArray = new JSONArray();
            synchronized (this.messages) {
                for (Engine.Msg msg : this.messages) {
                    JSONObject jSONObject = new JSONObject();
                    jSONObject.put("id", msg.id);
                    jSONObject.put("ts", msg.ts);
                    jSONObject.put("channel", msg.channel);
                    jSONObject.put("conv", Engine.conversationOf(msg));
                    jSONObject.put("out", msg.outgoing);
                    jSONObject.put("from", msg.fromName);
                    jSONObject.put("sentBy", msg.sentBy);
                    jSONObject.put("text", msg.text);
                    jSONObject.put("raw", msg.rawText);
                    jSONObject.put("status", msg.status);
                    jSONObject.put("error", msg.error);
                    jSONObject.put("prefix", msg.prefix);
                    jSONObject.put("fromNum", msg.fromNum);
                    jSONObject.put("toNum", msg.toNum);
                    jSONObject.put("verified", msg.verified);
                    jSONArray.put(jSONObject);
                }
            }
            File file = new File(this.ctx.getFilesDir(), "messages-direct.json.tmp");
            FileOutputStream fileOutputStream = new FileOutputStream(file);
            fileOutputStream.write(jSONArray.toString().getBytes(StandardCharsets.UTF_8));
            fileOutputStream.getFD().sync();
            fileOutputStream.close();
            if (!file.renameTo(cacheFile())) {
                FileOutputStream fileOutputStream2 = new FileOutputStream(cacheFile());
                fileOutputStream2.write(jSONArray.toString().getBytes(StandardCharsets.UTF_8));
                fileOutputStream2.close();
            }
        } catch (Exception e) {
        }
    }

    private void loadNodeNames() throws JSONException {
        JSONObject jSONObject;
        JSONArray jSONArrayNames;
        try {
            String string = this.prefs.getString("directNodeNames", "");
            if (!string.isEmpty() && (jSONArrayNames = (jSONObject = new JSONObject(string)).names()) != null) {
                for (int i = 0; i < jSONArrayNames.length(); i++) {
                    String string2 = jSONArrayNames.getString(i);
                    int num = Integer.parseInt(string2);
                    String savedName = jSONObject.optString(string2);
                    this.nodeNames.put(Integer.valueOf(num), savedName);
                    recordNode(num, savedName, "", "", 0L, -1, false, -1, false);
                }
            }
        } catch (Exception e) {
        }
    }

    private void saveNodeNamesThrottled() throws JSONException {
        long jCurrentTimeMillis = System.currentTimeMillis();
        if (jCurrentTimeMillis - this.lastNodeSaveAt < 5000) {
            return;
        }
        this.lastNodeSaveAt = jCurrentTimeMillis;
        saveNodeNames();
    }

    private void saveNodeNames() throws JSONException {
        while (this.nodeNames.size() > 500) {
            try {
                this.nodeNames.remove(this.nodeNames.keySet().iterator().next());
            } catch (Exception e) {
                return;
            }
        }
        JSONObject jSONObject = new JSONObject();
        for (Map.Entry<Integer, String> entry : this.nodeNames.entrySet()) {
            jSONObject.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        this.prefs.edit().putString("directNodeNames", jSONObject.toString()).apply();
    }

    // Attempt outcome: a ready connection that later dropped (search
    // again in priority order), a path that never came up (fall through
    // to the next path in this cycle), or stopped/manual change.
    private enum Attempt {
        READY_DROPPED,
        FAILED,
        STOPPED
    }

    // Connection loop: automatic HA TCP proxy only, or manual
    // direct device if sir switched/picked. Guarded so nothing
    // starts it while manually on HA only or disconnected.
    public synchronized void start() {
        if (this.running || userDisconnected() || this.haManual) {
            return;
        }
        // v1.15 loop ownership: never run two loops at once. A
        // restart thread waits for the old loop, then starts.
        Thread old = this.loopThread;
        if (old != null && old.isAlive() && old != Thread.currentThread()) {
            diag("start refused: previous loop still finishing");
            setStatus("Finishing the previous connection attempt\u2026");
            return;
        }
        this.running = true;
        final int i = this.loopGen + 1;
        this.loopGen = i;
        Thread thread = new Thread(new Runnable() {
            @Override
            public final void run() {
                Direct.this.autoLoop(i);
            }
        }, "direct-device");
        thread.setDaemon(true);
        this.loopThread = thread;
        this.loopThreadGen = i;
        thread.start();
    }

    // Automatic mode: Home Assistant TCP proxy ONLY, retrying
    // after failure/drop — direct Wi-Fi/Bluetooth are never
    // tried by themselves. Manual device mode (Switch to
    // device / manual pick): direct only, HA kept out for the
    // session. A ready connection latches inside its attempt
    // (returns only on a real drop); then the cycle reruns.
    private void autoLoop(int gen) {
        long cycleBackoff = 5000;
        try {
            while (this.running && gen == this.loopGen && !this.haManual) {
                java.util.List<String> order;
                // v1.13 cycle: saved Wi-Fi retries, then fresh mDNS
                // rediscovery, then Bluetooth — a stale saved host
                // is never looped forever on its own.
                if (this.manualTransportChosen && !this.manualPickPath.isEmpty()) {
                    order = java.util.Collections.singletonList(this.manualPickPath);
                    this.manualPickPath = "";
                } else {
                    order = Logic.autoCyclePlan(!wifiHost().isEmpty(), !bleAddress().isEmpty(),
                            Logic.haAutoDue(this.lastHaAutoFailureMs,
                                    System.currentTimeMillis(), this.deviceManual));
                }
                diag("cycle plan: " + order
                        + (this.deviceManual ? " (manual device)" : " (automatic TCP proxy only)"));
                setStatus(this.deviceManual
                        ? "Searching Wi-Fi/Bluetooth (you switched to device)\u2026"
                        : "Looking for Home Assistant (TCP proxy)\u2026");
                boolean wasReady = false;
                for (String path : order) {
                    if (!this.running || gen != this.loopGen || this.haManual) {
                        return;
                    }
                    this.activePath = "ha".equals(path) ? "ha"
                            : "ble".equals(path) ? "ble" : "wifi";
                    setTransport(this.activePath);
                    Attempt outcome;
                    try {
                        outcome = attemptPath(path, gen);
                    } catch (Throwable th) {
                        if (th instanceof InterruptedException) {
                            Thread.currentThread().interrupt();
                        }
                        outcome = Attempt.FAILED;
                    }
                    if (outcome == Attempt.STOPPED || !this.running || gen != this.loopGen) {
                        return;
                    }
                    if (outcome == Attempt.READY_DROPPED) {
                        wasReady = true;
                        this.manualTransportChosen = false;
                        this.autoConnectedThisSession = false;
                        break;
                    }
                    this.manualTransportChosen = false;
                }
                if (!this.running || gen != this.loopGen || this.haManual) {
                    return;
                }
                if (wasReady) {
                    cycleBackoff = 5000;
                    sleepQuiet(2000L);
                } else {
                    sleepQuiet(cycleBackoff);
                    // HA-only retry backs off to 30 s so an absent
                    // HA is not subnet-scanned back to back.
                    cycleBackoff = Math.min(cycleBackoff * 2,
                            this.deviceManual ? 15000L : 30000L);
                }
            }
        } finally {
            synchronized (this) {
                if (gen == this.loopGen) {
                    this.running = false;
                }
            }
        }
    }

    private Attempt attemptPath(String path, int gen) {
        if ("ha".equals(path)) {
            return haAutoAttempt(gen);
        }
        if ("wifi-rediscover".equals(path)) {
            return discoverWifiAndConnect(gen, true);
        }
        if ("wifi-saved".equals(path) || "wifi".equals(path)) {
            if (wifiHost().isEmpty()) {
                return discoverWifiAndConnect(gen, false);
            }
            String label = wifiDeviceName().isEmpty() ? wifiHost() : wifiDeviceName();
            return tcpAttempt(gen, wifiHost(), wifiPort(), label, false, 1,
                    !wifiDeviceId().isEmpty());
        }
        if (bleAddress().isEmpty()) {
            return discoverBleAndConnect(gen);
        }
        return bleAttemptPersistent(gen);
    }

    private Attempt bleAttemptPersistent(int gen) {
        return bleAttemptPersistent(gen, false);
    }

    private Attempt bleAttemptPersistent(int gen, boolean advertisementSeen) {
        return bleAttemptPersistent(gen, advertisementSeen, bleAddress(), bleName());
    }
    private Attempt bleAttemptPersistent(int gen, boolean advertisementSeen,
                                         String address, String name) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            Attempt outcome = bleAttempt(gen, advertisementSeen, address, name);
            advertisementSeen = false;
            if (outcome != Attempt.FAILED || !this.running || gen != this.loopGen) {
                return outcome;
            }
            if (!bluetoothOn() || !hasBlePermission() || attempt == 2) {
                return outcome;
            }
            setStatus(this.status + " Trying your Bluetooth device again\u2026");
            sleepQuiet(Logic.savedRetryDelayMs(attempt));
            if (!this.running || gen != this.loopGen) {
                return Attempt.STOPPED;
            }
        }
        return Attempt.FAILED;
    }

    private Attempt discoverWifiAndConnect(int gen, boolean rediscover) {
        String savedHostBefore = wifiHost();
        String savedIdBefore = wifiDeviceId();
        String savedNameBefore = wifiDeviceName();
        setStatus((rediscover && !this.lastWifiFailure.isEmpty()
                ? this.lastWifiFailure + " Searching this Wi-Fi again for your device\u2026"
                : "Looking for your device on this Wi-Fi\u2026"));
        long startedAt = System.currentTimeMillis();
        long deadline = startedAt + 15000L;
        synchronized (this.wifiFound) {
            this.wifiFound.clear();
        }
        this.wifiAutoConnect = false;
        if (!this.wifiSearching) {
            startWifiDiscoveryInternal(false);
        }
        while (this.running && gen == this.loopGen && !this.haManual) {
            List<Found> devices = wifiFoundDevices();
            if (!devices.isEmpty()) {
                String[] ids = new String[devices.size()];
                String[] names = new String[devices.size()];
                String[] hosts = new String[devices.size()];
                for (int i = 0; i < devices.size(); i++) {
                    ids[i] = devices.get(i).id;
                    names[i] = devices.get(i).name;
                    hosts[i] = devices.get(i).host;
                }
                int pickIndex = Logic.pickRediscoveredIndex(ids, names, hosts,
                        savedIdBefore, savedNameBefore, savedHostBefore);
                // v1.32: -1 = only a different node has answered
                // so far. Never connect to it and never overwrite
                // the saved identity with it; keep waiting for
                // the saved device until the deadline.
                if (pickIndex < 0) {
                    if (System.currentTimeMillis() >= deadline) {
                        break;
                    }
                    if (!this.wifiSearching) {
                        startWifiDiscoveryInternal(false);
                    }
                    sleepQuiet(500L);
                    continue;
                }
                Found pick = devices.get(pickIndex);
                stopWifiDiscovery();
                if (Logic.rediscoveredHostMoved(savedIdBefore, savedNameBefore,
                        savedHostBefore, pick.id, pick.name, pick.host)) {
                    setStatus((pick.name == null || pick.name.isEmpty() ? "Your device" : pick.name)
                            + " moved to " + pick.host + " on this Wi-Fi. Connecting there\u2026");
                }
                // v1.15: do not overwrite saved identity until this
                // device actually finishes setup.
                String label = pick.name == null || pick.name.isEmpty() ? pick.host : pick.name;
                Attempt outcome = tcpAttempt(gen, pick.host, pick.port > 0 ? pick.port : TCP_PORT, label, false, 1, true);
                // v1.32: save identity only for an accepted pick
                // (pickIndex >= 0 above: id match, exact host, or
                // no saved identity). A mismatch never reaches
                // here, so saved identity cannot be overwritten
                // by a different node.
                if (outcome == Attempt.READY_DROPPED) {
                    this.prefs.edit().putString("directTransport", "wifi")
                            .putString("directHost", pick.host)
                            .putString("directWifiId", pick.id == null ? "" : pick.id)
                            .putString("directWifiName", pick.name == null ? "" : pick.name)
                            .putInt("directPort", pick.port > 0 ? pick.port : TCP_PORT).apply();
                }
                return outcome;
            }
            if (System.currentTimeMillis() >= deadline) {
                break;
            }
            if (!this.wifiSearching) {
                startWifiDiscoveryInternal(false);
            }
            sleepQuiet(500L);
        }
        stopWifiDiscovery();
        if (!this.running || gen != this.loopGen) {
            return Attempt.STOPPED;
        }
        setStatus((!this.lastWifiFailure.isEmpty() ? this.lastWifiFailure + " " : "")
                + "No Meshtastic device found on this Wi-Fi now. Trying Bluetooth\u2026");
        return Attempt.FAILED;
    }

    private boolean hasBlePermission() {
        if (Build.VERSION.SDK_INT >= 31) {
            return this.ctx.checkSelfPermission("android.permission.BLUETOOTH_SCAN") == 0
                    && this.ctx.checkSelfPermission("android.permission.BLUETOOTH_CONNECT") == 0;
        }
        return this.ctx.checkSelfPermission("android.permission.ACCESS_FINE_LOCATION") == 0;
    }

    private Attempt discoverBleAndConnect(int gen) {
        if (!hasBlePermission()) {
            setStatus("Bluetooth permission is needed to find your device. Open Device \u2192 Bluetooth and tap Search to allow it.");
            this.bleDiscoveryStatus = "Bluetooth permission is needed to find your device. Tap Search to allow it.";
            notifyListeners();
            return Attempt.FAILED;
        }
        if (!bluetoothOn()) {
            setStatus("Bluetooth is off. Searching Wi-Fi only until Bluetooth is on.");
            return Attempt.FAILED;
        }
        setStatus("Looking for your device on Bluetooth\u2026");
        long deadline = System.currentTimeMillis() + 15000L;
        synchronized (this.found) {
            this.found.clear();
        }
        this.bleAutoConnect = false;
        // v1.32: scan restarts back off (1/2/4/8 s) instead
        // of hammering startScan every 500 ms into the
        // platform scan limiter when a scan fails.
        long scanRestartDelayMs = 1000L;
        long nextScanRestartAt = 0L;
        if (!this.scanning) {
            startScanInternal(false);
            nextScanRestartAt = System.currentTimeMillis() + scanRestartDelayMs;
        }
        while (this.running && gen == this.loopGen && !this.haManual) {
            List<Found> devices = foundDevices();
            if (!devices.isEmpty()) {
                // v1.15: bonded seed (rssi 0, not advertising) must
                // not beat a real advertisement; wait for one.
                boolean anyAdv = false;
                for (Found f : devices) {
                    if (!"Already paired with this phone".equals(f.detail)) anyAdv = true;
                }
                if (!anyAdv && System.currentTimeMillis() < deadline - 5000L) {
                    sleepQuiet(500L);
                    continue;
                }
                Found pick = null;
                for (Found found : devices) {
                    if ("Already paired with this phone".equals(found.detail)) continue;
                    if (found.address != null && found.address.equals(bleAddress())) { pick = found; break; }
                    if (pick == null || found.rssi > pick.rssi) pick = found;
                }
                if (pick == null) pick = devices.get(0);
                stopScan();
                Attempt outcome = bleAttemptPersistent(gen,
                        !"Already paired with this phone".equals(pick.detail),
                        Logic.normalizeBleAddress(pick.address),
                        pick.name == null ? "" : pick.name);
                if (outcome == Attempt.READY_DROPPED) {
                    this.prefs.edit().putString("directTransport", "ble")
                            .putString("directBleAddr",
                                    Logic.normalizeBleAddress(pick.address))
                            .putString("directBleName", pick.name == null ? "" : pick.name).apply();
                }
                return outcome;
            }
            if (System.currentTimeMillis() >= deadline) {
                break;
            }
            if (!this.scanning
                    && System.currentTimeMillis() >= nextScanRestartAt) {
                startScanInternal(false);
                scanRestartDelayMs = Math.min(scanRestartDelayMs * 2L, 8000L);
                nextScanRestartAt = System.currentTimeMillis() + scanRestartDelayMs;
            }
            sleepQuiet(500L);
        }
        stopScan();
        if (!this.running || gen != this.loopGen) {
            return Attempt.STOPPED;
        }
        setStatus("No Meshtastic device found on Bluetooth. Searching again\u2026");
        return Attempt.FAILED;
    }

    // Manual HA-only override (legacy path). HA only; on
    // failure/drop it stops and waits for his tap. Automatic
    // mode uses haAutoAttempt and retries by itself.
    public void connectHaManual() {
        this.haManual = true;
        this.deviceManual = false;
        this.lastHaAutoFailureMs = 0L;
        this.manualTransportChosen = false;
        this.autoConnectedThisSession = false;
        this.manualPickSuppress = false;
        this.prefs.edit().putBoolean("directDisconnected", false)
                .putString("directTransport", "ha").apply();
        stop();
        final int gen;
        synchronized (this) {
            this.running = true;
            gen = this.loopGen + 1;
            this.loopGen = gen;
        }
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                Direct.this.haManualRun(gen);
            }
        }, "ha-manual");
        thread.setDaemon(true);
        this.loopThread = thread;
        this.loopThreadGen = gen;
        thread.start();
    }

    private void haManualRun(int gen) {
        try {
            haAttempt(gen, true);
        } finally {
            synchronized (this) {
                if (gen == this.loopGen) {
                    this.running = false;
                }
            }
        }
    }

    // Automatic HA step: same sequence; failure does NOT fall
    // through to direct — the loop retries HA only.
    private Attempt haAutoAttempt(int gen) {
        diag("HA auto attempt");
        return haAttempt(gen, false);
    }

    // Saved HA address FIRST; if it fails (stale address — sir's
    // 192.168.1.50 case) keep looking: mDNS
    // _home-assistant._tcp hosts, then homeassistant.local,
    // then a bounded subnet scan for HA's web port 8123. Every
    // step/host named in status/diagnostics; saved address
    // updates only on a successful proxy handshake (tcpAttempt).
    private Attempt haAttempt(int gen, boolean manual) {
            this.activePath = "ha";
            this.haProxyStatus = "";
            this.lastHaFailure = "";
            List<Logic.HostPort> tried = new ArrayList();
            String savedHost = haHost();
            if (!savedHost.isEmpty()) {
                Attempt outcome = tryHaCandidate(gen, savedHost, haPort(),
                        "Trying saved Home Assistant address " + savedHost
                                + ":" + haPort() + "\u2026", tried);
                if (outcome != Attempt.FAILED || !this.running || gen != this.loopGen) {
                    return finishHaAttempt(gen, outcome, tried, manual);
                }
                diag("HA saved address failed, falling back to discovery");
                setStatus("Saved address " + savedHost + ":" + haPort()
                        + " didn't answer. Looking for Home Assistant on this Wi-Fi\u2026");
            }
            // Discovery: mDNS hosts, then homeassistant.local.
            for (String host : discoverHaHosts(gen)) {
                if (!this.running || gen != this.loopGen) {
                    return Attempt.STOPPED;
                }
                if (Logic.haCandidateKey(host, TCP_PORT)
                        .equals(Logic.haCandidateKey(savedHost, haPort()))) {
                    diag("HA discovery found the saved address again: " + host);
                    continue;
                }
                String step = "homeassistant.local".equals(host)
                        ? "Trying homeassistant.local:" + TCP_PORT + "\u2026"
                        : "Found Home Assistant at " + host
                                + " \u2014 trying its Meshtastic proxy " + host
                                + ":" + TCP_PORT + "\u2026";
                Attempt outcome = tryHaCandidate(gen, host, TCP_PORT, step, tried);
                if (outcome != Attempt.FAILED || !this.running || gen != this.loopGen) {
                    return finishHaAttempt(gen, outcome, tried, manual);
                }
            }
            // Last resort: bounded subnet scan for HA's web port.
            List<String> scanned = scanSubnetForHa(gen);
            for (String host : scanned) {
                if (!this.running || gen != this.loopGen) {
                    return Attempt.STOPPED;
                }
                boolean already = false;
                for (Logic.HostPort t : tried) {
                    if (Logic.haCandidateKey(t.host, t.port)
                            .equals(Logic.haCandidateKey(host, TCP_PORT))) {
                        already = true;
                    }
                }
                if (already) {
                    diag("HA web port answers at " + host
                            + " but its proxy was already tried and failed");
                    continue;
                }
                Attempt outcome = tryHaCandidate(gen, host, TCP_PORT,
                        "Found Home Assistant at " + host
                                + " (web port answered) \u2014 trying its Meshtastic proxy "
                                + host + ":" + TCP_PORT + "\u2026", tried);
                if (outcome != Attempt.FAILED || !this.running || gen != this.loopGen) {
                    return finishHaAttempt(gen, outcome, tried, manual);
                }
            }
            return finishHaAttempt(gen, Attempt.FAILED, tried, manual);
    }

    private Attempt tryHaCandidate(int gen, String host, int port, String step,
                                   List<Logic.HostPort> tried) {
        Logic.addHaCandidate(tried, host, port);
        this.haStepLabel = step;
        diag("HA step: " + step);
        setStatus(step);
        return tcpAttempt(gen, host, port, "Home Assistant", true, 1, false);
    }

    private Attempt finishHaAttempt(int gen, Attempt outcome,
                                    List<Logic.HostPort> tried, boolean manual) {
        if (!this.running || gen != this.loopGen || outcome == Attempt.STOPPED) {
            return Attempt.STOPPED;
        }
        if (outcome == Attempt.READY_DROPPED) {
            this.lastHaAutoFailureMs = 0L;
            setStatus(manual
                    ? "Home Assistant connection dropped. Tap Reconnect to try Home Assistant again, or pick a device in Settings to connect direct yourself."
                    : "Home Assistant connection dropped. Looking for Home Assistant again\u2026");
            return outcome;
        }
        String detail = this.lastHaFailure.isEmpty()
                ? Logic.haFailureStatus("", TCP_PORT, "not-found")
                : this.lastHaFailure;
        StringBuilder triedText = new StringBuilder();
        for (Logic.HostPort t : tried) {
            if (triedText.length() > 0) {
                triedText.append(", ");
            }
            triedText.append(t.host).append(":").append(t.port);
        }
        if (triedText.length() > 0) {
            detail = detail + " Tried: " + triedText + ".";
        }
        this.haProxyStatus = detail;
        diag("HA all candidates failed: " + detail);
        if (manual) {
            setStatus(detail
                    + " Not searching anything else. Tap Reconnect to look again, or pick a device in Settings to connect direct yourself.");
        } else {
            this.lastHaAutoFailureMs = System.currentTimeMillis();
            setStatus(detail + " Looking for Home Assistant again shortly \u2014 direct Wi-Fi/Bluetooth will not connect by themselves. Pick a device in Settings to connect direct yourself.");
            diag("HA auto failed; retrying HA only, no direct fall-through");
        }
        return Attempt.FAILED;
    }

    // Home Assistant discovery (auto cycle + manual): mDNS
    // _home-assistant._tcp for up to 8 s (2 s grace after the
    // first answer to gather alternates, IPv4 first), then
    // homeassistant.local as a name fallback.
    private List<String> discoverHaHosts(int gen) {
        List<String> hosts = new ArrayList();
        setStatus("Looking for Home Assistant on this Wi-Fi (mDNS)\u2026");
        diag("HA mDNS discovery _home-assistant._tcp");
        final List<String> found = Collections.synchronizedList(new ArrayList<String>());
        final CountDownLatch firstFound = new CountDownLatch(1);
        NsdManager nsd = null;
        NsdManager.DiscoveryListener listener = null;
        WifiManager.MulticastLock lock = null;
        try {
            WifiManager wifiManager = (WifiManager) this.ctx.getApplicationContext()
                    .getSystemService("wifi");
            if (wifiManager != null) {
                lock = wifiManager.createMulticastLock("meshmessenger-ha-mdns");
                lock.setReferenceCounted(false);
                lock.acquire();
            }
            nsd = (NsdManager) this.ctx.getSystemService("servicediscovery");
            if (nsd != null) {
                final NsdManager nsdFinal = nsd;
                listener = new NsdManager.DiscoveryListener() {
                    @Override public void onDiscoveryStarted(String type) { }
                    @Override public void onDiscoveryStopped(String type) { }
                    @Override public void onStartDiscoveryFailed(String type, int error) {
                        firstFound.countDown();
                    }
                    @Override public void onStopDiscoveryFailed(String type, int error) { }
                    @Override public void onServiceLost(NsdServiceInfo info) { }
                    @Override public void onServiceFound(NsdServiceInfo info) {
                        try {
                            nsdFinal.resolveService(info, new NsdManager.ResolveListener() {
                                @Override public void onResolveFailed(NsdServiceInfo i, int e) { diag("HA mDNS resolve failed: " + e); firstFound.countDown(); }
                                @Override public void onServiceResolved(NsdServiceInfo resolved) {
                                    try {
                                        if (resolved.getHost() != null) {
                                            String addr = resolved.getHost().getHostAddress();
                                            if (addr != null && !found.contains(addr)) {
                                                found.add(addr);
                                            }
                                        }
                                    } catch (Exception e) {
                                    }
                                    firstFound.countDown();
                                }
                            });
                        } catch (Exception e) {
                        }
                    }
                };
                nsd.discoverServices("_home-assistant._tcp", 1, listener);
                long deadline = System.currentTimeMillis() + 5000L;
                while (this.running && gen == this.loopGen
                        && System.currentTimeMillis() < deadline) {
                    try {
                        if (firstFound.await(500L, TimeUnit.MILLISECONDS)) {
                            if (!found.isEmpty()) {
                                // Short grace for alternate addresses.
                                long graceEnd = Math.min(deadline,
                                        System.currentTimeMillis() + 1000L);
                                while (this.running && gen == this.loopGen
                                        && System.currentTimeMillis() < graceEnd) {
                                    sleepQuiet(250L);
                                }
                            }
                            break;
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        } catch (Exception e) {
            diag("HA discovery error: " + e);
        } finally {
            try {
                if (nsd != null && listener != null) {
                    nsd.stopServiceDiscovery(listener);
                }
            } catch (Exception e) {
            }
            try {
                if (lock != null && lock.isHeld()) {
                    lock.release();
                }
            } catch (Exception e) {
            }
        }
        synchronized (found) {
            // IPv4 first: the proxy probe and saved address are IPv4.
            for (String addr : found) {
                if (Logic.parseIpv4(addr) >= 0 && !hosts.contains(addr)) {
                    hosts.add(addr);
                }
            }
            for (String addr : found) {
                if (!hosts.contains(addr)) {
                    hosts.add(addr);
                }
            }
        }
        for (String host : hosts) {
            diag("HA mDNS found " + host);
        }
        if (!hosts.isEmpty() && this.running && gen == this.loopGen) {
            setStatus("Found Home Assistant at " + hosts.get(0) + " on this Wi-Fi\u2026");
        }
        hosts.add("homeassistant.local");
        return hosts;
    }

    // Bounded subnet fallback: probe this
    // Wi-Fi subnet (capped at one /24) for Home Assistant's web
    // port 8123 — not 4403, so a direct Meshtastic device is
    // never mistaken for HA. 48 parallel probes, 350 ms each,
    // ~6 s worst case. Permissions already held: INTERNET,
    // ACCESS_WIFI_STATE, ACCESS_NETWORK_STATE, local network.
    private List<String> scanSubnetForHa(int gen) {
        List<String> result = new ArrayList();
        String phoneIp = "";
        int prefix = 24;
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    this.ctx.getSystemService("connectivity");
            // Wi-Fi network, not getActiveNetwork(): with a VPN up
            // the active network is the VPN (100.x) and scanning
            // that subnet never finds Home Assistant (v1.19).
            Network network = wifiNetwork();
            if (network == null && cm != null) {
                Network active = cm.getActiveNetwork();
                NetworkCapabilities caps = active == null ? null
                        : cm.getNetworkCapabilities(active);
                if (caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    network = active;
                }
            }
            LinkProperties props = network == null ? null : cm.getLinkProperties(network);
            if (props != null) {
                for (LinkAddress la : props.getLinkAddresses()) {
                    if (la.getAddress() instanceof Inet4Address) {
                        phoneIp = la.getAddress().getHostAddress();
                        prefix = la.getPrefixLength();
                        break;
                    }
                }
            }
        } catch (Exception e) {
            diag("HA subnet: link properties error " + e);
        }
        if (phoneIp.isEmpty()) {
            try {
                WifiManager wifiManager = (WifiManager) this.ctx.getApplicationContext()
                        .getSystemService("wifi");
                DhcpInfo dhcp = wifiManager == null ? null : wifiManager.getDhcpInfo();
                if (dhcp != null && dhcp.ipAddress != 0) {
                    int ip = dhcp.ipAddress;
                    phoneIp = (ip & 255) + "." + ((ip >> 8) & 255) + "."
                            + ((ip >> 16) & 255) + "." + ((ip >> 24) & 255);
                    if (dhcp.netmask != 0) {
                        prefix = Integer.bitCount(dhcp.netmask);
                    }
                }
            } catch (Exception e) {
                diag("HA subnet: dhcp error " + e);
            }
        }
        List<String> hosts = Logic.subnetScanHosts(phoneIp, prefix);
        if (hosts.isEmpty()) {
            diag("HA subnet scan skipped: no IPv4 Wi-Fi address");
            setStatus("Couldn't check this Wi-Fi subnet (no IPv4 address).");
            return result;
        }
        String subnetLabel = hosts.get(0).substring(0,
                hosts.get(0).lastIndexOf('.')) + ".x";
        setStatus("Still not found. Checking this Wi-Fi subnet (" + subnetLabel
                + ", " + hosts.size() + " addresses) for Home Assistant\u2026");
        diag("HA subnet scan " + subnetLabel + " hosts=" + hosts.size()
                + " phone=" + phoneIp + "/" + prefix);
        ExecutorService pool = Executors.newFixedThreadPool(48);
        List<Future<String>> futures = new ArrayList();
        try {
            for (final String host : hosts) {
                futures.add(pool.submit(new java.util.concurrent.Callable<String>() {
                    @Override public String call() {
                        // Fresh socket per strategy; never reuse a
                        // socket whose bindSocket failed (EPERM).
                        InetSocketAddress target;
                        try {
                            target = new InetSocketAddress(
                                    InetAddress.getByAddress(
                                            Logic.ipv4Bytes(host)), 8123);
                        } catch (Exception e) {
                            return null;
                        }
                        for (Network wifi : wifiNetworks()) {
                            Socket probe = null;
                            try {
                                probe = wifi.getSocketFactory().createSocket();
                                probe.connect(target, 350);
                                return host;
                            } catch (Exception e) {
                            } finally {
                                try { if (probe != null) probe.close(); }
                                catch (Exception e) { }
                            }
                            break;
                        }
                        Socket probe = new Socket();
                        try {
                            probe.connect(target, 350);
                            return host;
                        } catch (Exception e) {
                            return null;
                        } finally {
                            try { probe.close(); } catch (Exception e) { }
                        }
                    }
                }));
            }
            // Collect every answer; one slow probe must not
            // discard hosts that already answered (v1.19: the
            // old loop broke on the first future exception).
            long deadline = System.currentTimeMillis() + 6000L;
            java.util.List<Future<String>> pending = new ArrayList<>(futures);
            while (!pending.isEmpty() && this.running && gen == this.loopGen
                    && System.currentTimeMillis() < deadline) {
                java.util.Iterator<Future<String>> it = pending.iterator();
                boolean progressed = false;
                while (it.hasNext()) {
                    Future<String> future = it.next();
                    if (!future.isDone()) continue;
                    it.remove();
                    progressed = true;
                    try {
                        String host = future.get();
                        if (host != null && !result.contains(host)) {
                            result.add(host);
                            diag("HA subnet: web port answered at " + host);
                            setStatus("Found something answering Home Assistant's web port at "
                                    + host + "\u2026");
                        }
                    } catch (Exception e) {
                    }
                }
                if (!progressed) sleepQuiet(100L);
            }
        } finally {
            pool.shutdownNow();
        }
        Collections.sort(result, new Comparator<String>() {
            @Override public int compare(String a, String b) {
                return Long.compare(Logic.parseIpv4(a), Logic.parseIpv4(b));
            }
        });
        if (result.isEmpty() && this.running && gen == this.loopGen) {
            setStatus("No Home Assistant web port answered on this Wi-Fi subnet.");
            diag("HA subnet scan found nothing");
        }
        return result;
    }

    // Manual override button: direct Wi-Fi/Bluetooth only for
    // this session (automatic HA suppressed until Reconnect,
    // Switch to Home Assistant, or a fresh launch).
    public void switchToDevice() {
        this.haManual = false;
        this.deviceManual = true;
        this.manualTransportChosen = false;
        this.autoConnectedThisSession = false;
        this.manualPickSuppress = false;
        this.haProxyStatus = "";
        this.prefs.edit().putBoolean("directDisconnected", false)
                .putString("directTransport",
                        !wifiHost().isEmpty() ? "wifi" : !bleAddress().isEmpty() ? "ble" : "wifi")
                .apply();
        restart();
    }

    public synchronized void stop() {
        try {
            saveNodeNames();
        } catch (Exception e) {
        }
        this.running = false;
        this.loopGen++;
        if (this.connected) {
            this.status = "Disconnected";
        }
        this.connected = false;
        this.setupDone = false;
        closeBle();
        closeTcp();
        // v1.32: cancel any in-flight TCP connect too, so a
        // stale attempt cannot complete after stop/restart.
        closeConnectingTcp();
        stopScan();
        stopWifiDiscovery();
    }

    public void restart() {
        // Restart the loop in the mode currently in force:
        // automatic HA TCP proxy only, or manual direct device.
        this.prefs.edit().putBoolean("directDisconnected", false).apply();
        final int i = this.loopGen;
        stop();
        new Thread(new Runnable() {
            @Override
            public final void run() {
                try {
                    Direct.this.lambda$restart$3(i);
                } catch (Exception e) {
                    if (e instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }).start();
    }

    // Explicit Reconnect: automatic Home Assistant TCP proxy
    // again, immediately (clears manual overrides).
    public void reconnectDirect() {
        this.haManual = false;
        this.deviceManual = false;
        this.lastHaAutoFailureMs = 0L;
        this.manualTransportChosen = false;
        this.autoConnectedThisSession = false;
        this.manualPickSuppress = false;
        restart();
    }

    public void lambda$restart$3(int i) throws InterruptedException {
        // v1.32: retry start() until the old loop has exited
        // and the new loop is running, bounded at 60 s. The
        // old code waited 12 s, called start() once, and if
        // the old loop was still finishing start() refused
        // and nothing ever retried — the app stayed dead.
        long deadline = System.currentTimeMillis() + 60000L;
        while (System.currentTimeMillis() < deadline) {
            if (userDisconnected() || this.haManual || this.running) {
                return;
            }
            if (loopThreadAlive(i)) {
                sleepQuiet(200L);
                continue;
            }
            start();
            if (this.running) {
                return;
            }
            sleepQuiet(500L);
        }
        diag("restart gave up after 60 s waiting for previous loop");
    }

    private boolean loopThreadAlive(int i) {
        Thread thread = this.loopThread;
        return thread != null && thread.isAlive() && this.loopThreadGen == i;
    }

    public void chooseBleDevice(String str, String str2) {
        chooseBleDevice(str, str2, false);
    }

    public void chooseBleDevice(String str, String str2, boolean manual) {
        this.haManual = false;
        if (manual) {
            this.deviceManual = true;
            this.autoConnectedThisSession = false;
            this.manualPickSuppress = false;
            this.manualTransportChosen = true;
            this.manualPickPath = "ble";
        }
        this.prefs.edit().putBoolean("directDisconnected", false).apply();
        SharedPreferences.Editor editorPutString = this.prefs.edit().putString("directTransport", "ble").putString("directBleAddr", Logic.normalizeBleAddress(str));
        if (str2 == null) {
            str2 = "";
        }
        editorPutString.putString("directBleName", str2).apply();
        stopScan();
        restart();
    }

    public void chooseWifiDevice(Found found) {
        chooseWifiDevice(found, false);
    }

    public void chooseWifiDevice(Found found, boolean manual) {
        if (found == null || found.host == null || found.host.isEmpty()) {
            return;
        }
        this.haManual = false;
        if (manual) {
            this.deviceManual = true;
            this.autoConnectedThisSession = false;
            this.manualPickSuppress = false;
            this.manualTransportChosen = true;
            this.manualPickPath = "wifi-saved";
        }
        this.prefs.edit().putBoolean("directDisconnected", false).apply();
        this.prefs.edit().putString("directTransport", "wifi").putString("directHost", found.host).putString("directWifiId", found.id == null ? "" : found.id).putString("directWifiName", found.name != null ? found.name : "").putInt("directPort", found.port > 0 ? found.port : TCP_PORT).apply();
        stopWifiDiscovery();
        restart();
    }

    public void chooseWifiHost(String str) {
        this.haManual = false;
        this.deviceManual = true;
        // Typing an address and tapping Connect is an explicit manual choice.
        this.autoConnectedThisSession = false;
        this.manualPickSuppress = false;
        this.manualTransportChosen = true;
        this.manualPickPath = "wifi-saved";
        Logic.HostPort parsed = Logic.parseHostPort(str, TCP_PORT);
        this.prefs.edit().putBoolean("directDisconnected", false).apply();
        this.prefs.edit().putString("directTransport", "wifi")
                .putString("directHost", parsed == null ? (str == null ? "" : str.trim()) : parsed.host)
                .putString("directWifiId", "").putString("directWifiName", "")
                .putInt("directPort", parsed == null ? TCP_PORT : parsed.port).apply();
        restart();
    }

    public void clearManualSuppress() {
        this.manualPickSuppress = false;
    }

    public int unreadCount() {
        int i;
        double dLastRead = lastRead();
        synchronized (this.messages) {
            i = 0;
            for (Engine.Msg msg : this.messages) {
                if (!msg.outgoing && msg.ts > lastRead(effectiveConversation(msg))) {
                    i++;
                }
            }
        }
        return i;
    }

    public void disconnectDevice() {
        this.autoConnectedThisSession = false;
        this.manualPickSuppress = false;
        this.manualTransportChosen = false;
        this.prefs.edit().putBoolean("directDisconnected", true).apply();
        stop();
        this.status = "Disconnected. Tap Reconnect, or pick a device, to connect again. Nothing will connect by itself.";
        notifyListeners();
    }

    public boolean userDisconnected() {
        return this.prefs.getBoolean("directDisconnected", false);
    }

    public void setStatus(String str) {
        if (str != null && !str.equals(this.status)) diag(str);
        this.status = str;
        notifyListeners();
    }

    private int newPacketId() {
        int iRandom;
        do {
            iRandom = (int) (Math.random() * 4.294967295E9d);
        } while (iRandom == 0);
        return iRandom;
    }

    public void onTransportUp(final String str) {
        // Latched: stop all searching the moment a connection is up.
        stopScan();
        stopWifiDiscovery();
        this.deviceLabel = str;
        // v1.32: timestamps first, connected only after them,
        // so no observer can see connected with a stale/zero
        // transportUpAt from a previous attempt. connected is
        // set below, just before the handshake sends (BLE
        // writes require it).
        this.connected = false;
        this.setupDone = false;
        this.nodesRequested = false;
        this.timeSent = false;
        this.transportUpAt = System.currentTimeMillis();
        this.lastFromRadioAt = this.transportUpAt;
        this.lastHeartbeatAt = this.transportUpAt;
        synchronized (this.channels) {
            this.channels.clear();
        }
        setStatus("Connecting to " + str + "… reading device settings.");
        // Official handshake (MeshLink): heartbeat, 100 ms,
        // want_config 69420; inter-stage heartbeat + 69421.
        MeshLink meshLink = new MeshLink(
                new MeshLink.Sender() {
                    @Override public boolean send(byte[] toRadio) {
                        return writeToRadio(toRadio, null);
                    }
                },
                new MeshLink.Sleeper() {
                    @Override public void sleep(long ms) {
                        sleepQuiet(ms);
                    }
                },
                new MeshLink.Listener() {
                    @Override public void onReady() {
                        Direct.this.setupDone = true;
                        Direct.this.nodesRequested = true;
                        Direct.this.haProxyStatus = "";
                        Direct.this.lastConnectedAtMs = System.currentTimeMillis();
                        Direct.this.prefs.edit()
                                .putLong("directLastConnectedAt", Direct.this.lastConnectedAtMs)
                                .apply();
                        Direct.this.pickDefaultChannel();
                        String nodeName = Direct.this.myNodeName.isEmpty()
                                ? (Direct.this.myNodeNum != 0
                                        ? Proto.nodeIdHex(Direct.this.myNodeNum) : "")
                                : Direct.this.myNodeName;
                        Direct.this.setStatus(Logic.connectedStatus(
                                Direct.this.activePath, Direct.this.deviceLabel, nodeName));
                        try {
                            Switcher.get(Direct.this.ctx).tickNow();
                        } catch (Exception e) {
                        }
                    }

                    @Override public void onNodesComplete() {
                        // Stage 2 done: node DB is in. Refresh the
                        // separate-chat list and log the count so
                        // the step log proves what arrived.
                        Direct.this.diag("node list complete: "
                                + Direct.this.people().size() + " people, "
                                + Direct.this.channels().size() + " channels");
                        try {
                            Direct.this.saveNodeNames();
                        } catch (Exception e) {
                        }
                        Direct.this.notifyListeners();
                    }

                    @Override public void onRestarting() {
                        Direct.this.setupDone = false;
                        Direct.this.nodesRequested = false;
                        Direct.this.transportUpAt = System.currentTimeMillis();
                        Direct.this.setStatus("Connecting to " + str
                                + "… reading device settings.");
                    }
                    @Override public void onSendFailed(int wantConfigId) {
                        // v1.16: never lose a want_config to a full
                        // BLE backlog. Retry off this thread (the
                        // BLE handler must keep draining callbacks).
                        Direct.this.diag("handshake send failed want_config="
                                + wantConfigId + " path=" + Direct.this.activePath);
                        Direct.this.scheduleHandshakeRetry();
                    }
                },
                this.heartbeatNonce);
        this.link = meshLink;
        this.configId = WANT_CONFIG_ONLY;
        this.connected = true;
        meshLink.start();
        this.heartbeatNonce = meshLink.nextNonce();
    }

    private volatile boolean handshakeRetryRunning = false;

    // Retry a pending want_config every 500 ms until it goes out
    // or the link/transport changes (stage caps still apply in
    // the attempt loops, so this cannot hang a connection open).
    private void scheduleHandshakeRetry() {
        synchronized (this) {
            if (this.handshakeRetryRunning) {
                return;
            }
            this.handshakeRetryRunning = true;
        }
        final MeshLink retryLink = this.link;
        Thread thread = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    for (int i = 0; i < 120; i++) {
                        sleepQuiet(500L);
                        if (Direct.this.link != retryLink || retryLink == null
                                || retryLink.pendingWantConfig() == 0) {
                            return;
                        }
                        if (retryLink.retryPendingSend()) {
                            Direct.this.diag("handshake want_config retry sent");
                            return;
                        }
                    }
                } finally {
                    synchronized (Direct.this) {
                        Direct.this.handshakeRetryRunning = false;
                    }
                    // A failure that arrived while this thread was
                    // finishing still gets its retry.
                    MeshLink current = Direct.this.link;
                    if (current != null && current.pendingWantConfig() != 0) {
                        Direct.this.scheduleHandshakeRetry();
                    }
                }
            }
        }, "handshake-retry");
        thread.setDaemon(true);
        thread.start();
    }

    // v1.32: partial wakelock while BLE is connected, so
    // doze does not stall GATT callbacks/drain mid-session.
    // Released on transport down and in closeBle teardown.
    private void acquireBleWakeLock() {
        try {
            PowerManager.WakeLock lock = this.bleWakeLock;
            if (lock == null) {
                PowerManager pm = (PowerManager)
                        this.ctx.getSystemService(Context.POWER_SERVICE);
                if (pm == null) {
                    return;
                }
                lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                        "MeshMessenger:ble");
                lock.setReferenceCounted(false);
                this.bleWakeLock = lock;
            }
            if (!lock.isHeld()) {
                lock.acquire();
            }
        } catch (Exception e) {
            diag("BLE wakelock acquire failed: " + e);
        }
    }

    private void releaseBleWakeLock() {
        try {
            PowerManager.WakeLock lock = this.bleWakeLock;
            if (lock != null && lock.isHeld()) {
                lock.release();
            }
        } catch (Exception e) {
        }
    }

    public void onTransportDown(String str) {
        this.connected = false;
        this.setupDone = false;
        releaseBleWakeLock();
        MeshLink meshLink = this.link;
        if (meshLink != null) {
            this.heartbeatNonce = meshLink.nextNonce();
        }
        setStatus(str);
    }

    public void handleFromRadio(byte[] bArr) throws JSONException {
        this.lastFromRadioAt = System.currentTimeMillis();
        MeshLink meshLink = this.link;
        Proto.FromRadio fromRadio = meshLink != null
                ? meshLink.handleFrame(bArr) : Proto.parseFromRadio(bArr);
        if (meshLink != null) {
            this.heartbeatNonce = meshLink.nextNonce();
        }
        switch (fromRadio.kind) {
            case Speaker.UNAVAILABLE /* 2 */:
                handlePacket(fromRadio);
                return;
            case 3:
                this.myNodeNum = fromRadio.myNodeNum;
                if (!this.timeSent && this.myNodeNum != 0) {
                    this.timeSent = true;
                    writeToRadio(Proto.encodeSetTimeOnly(this.myNodeNum,
                            newPacketId(), System.currentTimeMillis() / 1000L), null);
                }
                String str = this.nodeNames.get(Integer.valueOf(this.myNodeNum));
                if (str != null) {
                    this.myNodeName = str;
                }
                if (this.myNodeNum != 0) {
                    recordNode(this.myNodeNum,
                            this.myNodeName, "", "", 0L, -1, false, -1, false);
                }
                notifyPeopleSoon();
                return;
            case 4: {
                // Every node DB entry is a separate chat, named or
                // not (v1.21 dropped nameless nodes and never
                // notified the UI, so people never appeared).
                boolean changed = recordNode(fromRadio.nodeNum,
                        fromRadio.nodeLongName, fromRadio.nodeShortName,
                        fromRadio.nodeUserId, fromRadio.nodeLastHeard,
                        fromRadio.nodeHopsAway, fromRadio.nodeFavorite,
                        fromRadio.nodeChannel, fromRadio.nodeHasPublicKey);
                if (recordNodeMapData(fromRadio.nodeNum, fromRadio)) {
                    changed = true;
                }
                if (fromRadio.nodeNum == this.myNodeNum
                        && !fromRadio.nodeLongName.isEmpty()) {
                    this.myNodeName = fromRadio.nodeLongName;
                    changed = true;
                }
                if (changed) {
                    notifyPeopleSoon();
                }
                return;
            }
            case Proto.PORT_ROUTING /* 5 */:
            case 6:
            case 9:
            default:
                return;
            case 7:
            case 8:
                // config_complete / rebooted: MeshLink already ran
                // the official stage transition in handleFrame.
                return;
            case 11:
                // Radio send-queue status: track free slots for
                // pacing; a rejection fails that packet now
                // instead of after the 90 s no-ACK wait.
                if (fromRadio.queueFree >= 0) {
                    this.lastQueueFree = fromRadio.queueFree;
                }
                if (fromRadio.queueRes != 0 && fromRadio.queuePacketId != 0) {
                    String rejectedId = this.pendingAck.remove(
                            Integer.valueOf(fromRadio.queuePacketId));
                    if (rejectedId != null) {
                        Engine.Msg rejected = findMsg(rejectedId);
                        if (rejected != null && rejected.outgoing
                                && ("sending".equals(rejected.status)
                                        || "sent".equals(rejected.status))) {
                            rejected.status = "failed";
                            rejected.error = "The radio queue was full, so it"
                                    + " did not take this message. Tap to retry.";
                            upsert(rejected, false);
                        }
                    }
                    diag("queueStatus rejected packet=" + fromRadio.queuePacketId
                            + " res=" + fromRadio.queueRes
                            + " free=" + fromRadio.queueFree);
                }
                return;
            case 10:
                if (fromRadio.channelIndex >= 0) {
                    final Engine.ChannelInfo channelInfo = new Engine.ChannelInfo();
                    channelInfo.index = fromRadio.channelIndex;
                    channelInfo.name = fromRadio.channelName;
                    channelInfo.primary = fromRadio.channelRole == 1;
                    channelInfo.isPublic = Proto.isPublicPsk(fromRadio.channelPsk);
                    channelInfo.simpleKey = Proto.isSimplePsk(fromRadio.channelPsk);
                    synchronized (this.channels) {
                        this.channels.removeIf(new Predicate() { // from class: com.meshmessenger.app.Direct.5
                            @Override // java.util.function.Predicate
                            public final boolean test(Object obj) {
                                return Direct.lambda$handleFromRadio$4(channelInfo, (Engine.ChannelInfo) obj);
                            }
                        });
                        if (fromRadio.channelRole != 0) {
                            this.channels.add(channelInfo);
                        }
                        Collections.sort(this.channels, new Comparator() { // from class: com.meshmessenger.app.Direct.6
                            @Override // java.util.Comparator
                            public final int compare(Object obj, Object obj2) {
                                return Integer.compare(((Engine.ChannelInfo) obj).index, ((Engine.ChannelInfo) obj2).index);
                            }
                        });
                    }
                    notifyPeopleSoon();
                    return;
                }
                return;
        }
    }

    static boolean lambda$handleFromRadio$4(Engine.ChannelInfo channelInfo, Engine.ChannelInfo channelInfo2) {
        return channelInfo2.index == channelInfo.index;
    }

    private void pickDefaultChannel() {
        int i;
        List<Engine.ChannelInfo> listChannels = channels();
        if (listChannels.isEmpty()) {
            return;
        }
        Iterator<Engine.ChannelInfo> it = listChannels.iterator();
        while (it.hasNext()) {
            if (it.next().index == channel()) {
                return;
            }
        }
        Iterator<Engine.ChannelInfo> it2 = listChannels.iterator();
        while (true) {
            if (!it2.hasNext()) {
                i = -1;
                break;
            }
            Engine.ChannelInfo next = it2.next();
            if (!next.isPublic && !next.simpleKey) {
                i = next.index;
                break;
            }
        }
        if (i < 0) {
            Iterator<Engine.ChannelInfo> it3 = listChannels.iterator();
            while (true) {
                if (!it3.hasNext()) {
                    break;
                }
                Engine.ChannelInfo next2 = it3.next();
                if (!next2.isPublic) {
                    i = next2.index;
                    break;
                }
            }
        }
        if (i < 0) {
            Iterator<Engine.ChannelInfo> it4 = listChannels.iterator();
            while (true) {
                if (!it4.hasNext()) {
                    break;
                }
                Engine.ChannelInfo next3 = it4.next();
                if (next3.primary) {
                    i = next3.index;
                    break;
                }
            }
        }
        if (i < 0) {
            i = listChannels.get(0).index;
        }
        this.prefs.edit().putInt("directChannel", i).apply();
    }

    private void handlePacket(Proto.FromRadio fromRadio) {
        Engine.Msg msgFindMsg;
        String strRemove;
        Engine.Msg msgFindMsg2;
        if (fromRadio.portnum == 5) {
            if (fromRadio.routingError < 0 || (strRemove = this.pendingAck.remove(Integer.valueOf(fromRadio.requestId))) == null || (msgFindMsg2 = findMsg(strRemove)) == null || !msgFindMsg2.outgoing) {
                return;
            }
            if (fromRadio.routingError == 0) {
                msgFindMsg2.status = "delivered";
                msgFindMsg2.error = "";
            } else {
                msgFindMsg2.status = "failed";
                msgFindMsg2.error = "The mesh said no (" + routingErrorName(fromRadio.routingError) + "). Tap to retry.";
            }
            upsert(msgFindMsg2, false);
            return;
        }
        if (fromRadio.portnum == Proto.PORT_POSITION
                || fromRadio.portnum == Proto.PORT_TELEMETRY) {
            // Live map updates: position/telemetry packets move
            // the marker and refresh battery without a reconnect.
            if (fromRadio.from != 0) {
                boolean changed = recordNode(fromRadio.from, "", "", "",
                        System.currentTimeMillis() / 1000L, -1, false,
                        fromRadio.channel, false);
                if (recordNodeMapData(fromRadio.from, fromRadio)) {
                    changed = true;
                }
                if (changed) notifyPeopleSoon();
            }
            return;
        }
        if (fromRadio.portnum != 1) {
            return;
        }
        boolean fromSelf = this.myNodeNum != 0 && fromRadio.from == this.myNodeNum;
        if (fromSelf) {
            String str = this.pendingAck.get(Integer.valueOf(fromRadio.packetId));
            if (str != null && (msgFindMsg = findMsg(str)) != null && "sending".equals(msgFindMsg.status)) {
                msgFindMsg.status = "sent";
                upsert(msgFindMsg, false);
                return;
            }
            if (this.ownPacketIds.contains(Integer.valueOf(fromRadio.packetId))) {
                return; // echo of a message this app already filed
            }
            // Sent from elsewhere on our node (HA Mesh Chat) and
            // echoed through the proxy: file it in its separate
            // chat like the integration does, instead of dropping.
        }
        String conversation = Logic.conversationForPacket(
                fromRadio.from, fromRadio.to, this.myNodeNum, fromRadio.channel);
        if (!this.running || conversation.isEmpty()) {
            return;
        }
        String str2 = new String(fromRadio.payload, StandardCharsets.UTF_8);
        if (str2.isEmpty()) {
            return;
        }
        if (Mlg1.isEnvelopeText(str2)) {
            // Locked private messaging: open/file in the locked
            // group blocks only. Raw envelope text never shows in
            // public or emergency chats, and uplinks / other
            // groups are ignored inside the locked book.
            if (LockedStore.get(this.ctx).onEnvelope(str2)) {
                notifyListeners();
            }
            return;
        }
        // Anyone heard talking gets a separate chat, even if the
        // node DB has not named them yet.
        if (!fromSelf && recordNode(fromRadio.from, "", "", "",
                System.currentTimeMillis() / 1000L, -1, false,
                fromRadio.channel, false)) {
            notifyPeopleSoon();
        }
        if (fromSelf && Logic.isNodeConversation(conversation)
                && recordNode(fromRadio.to, "", "", "", 0L, -1, false,
                fromRadio.channel, false)) {
            notifyPeopleSoon();
        }
        Engine.Msg msg = new Engine.Msg();
        msg.id = "pkt-" + fromRadio.from + "-" + fromRadio.packetId;
        synchronized (this.messages) {
            for (Engine.Msg msg2 : this.messages) {
                if (msg2.id.equals(msg.id) && (System.currentTimeMillis() / 1000.0d) - msg2.ts < 3600.0d) {
                    return;
                }
            }
            double dCurrentTimeMillis = System.currentTimeMillis() / 1000.0d;
            if (fromRadio.rxTime > dCurrentTimeMillis - 604800.0d && fromRadio.rxTime < 86400.0d + dCurrentTimeMillis) {
                dCurrentTimeMillis = fromRadio.rxTime;
            }
            msg.ts = dCurrentTimeMillis;
            msg.channel = fromRadio.channel;
            // v1.26: plain EMERGENCY: on a public channel files
            // in the Emergency block only. Mesh-received carries
            // no verified evidence this app parses (no signed
            // packet data, no authorized-node list), so verified
            // stays false and it shows as unverified.
            msg.conversation = Logic.conversationForPlainPacket(
                    conversation, str2,
                    isPublicChannel(fromRadio.channel));
            msg.verified = false;
            msg.fromNum = fromRadio.from;
            msg.toNum = fromRadio.to;
            msg.outgoing = fromSelf;
            if (fromSelf) {
                msg.fromName = this.engine.directName();
                msg.sentBy = this.engine.directName();
                msg.status = "sent";
            } else {
                String str3 = this.nodeNames.get(Integer.valueOf(fromRadio.from));
                if (str3 == null || str3.isEmpty()) {
                    Engine.Person sender = this.nodes.get(Integer.valueOf(fromRadio.from));
                    str3 = sender != null && !sender.name.isEmpty()
                            ? sender.name : "Node " + Proto.nodeIdHex(fromRadio.from);
                }
                msg.fromName = str3;
                msg.status = "received";
            }
            msg.text = str2;
            msg.rawText = str2;
            upsert(msg, !fromSelf);
        }
    }

    private static String routingErrorName(int i) {
        switch (i) {
            case 1:
                return "no route";
            case Speaker.UNAVAILABLE /* 2 */:
                return "rejected";
            case 3:
                return "timed out";
            case 4:
                return "no interface";
            case Proto.PORT_ROUTING /* 5 */:
                return "too many retries";
            case 6:
                return "no such channel";
            case 7:
                return "message too large";
            case 8:
                return "no response";
            case 9:
                return "radio busy limit";
            case 32:
                return "bad request";
            case 33:
                return "not authorized";
            default:
                return "error " + i;
        }
    }

    public void send(String str) {
        send(str, selectedConversation());
    }

    public void send(String str, int i) {
        send(str, Logic.channelConversation(i));
    }

    public void send(String str, String conversation) {
        int i = Logic.conversationChannel(conversation, effectiveChannel());
        if (Logic.isNodeConversation(conversation)) {
            int personChannel = personChannel(conversation);
            if (personChannel >= 0) {
                boolean known = channels().isEmpty();
                for (Engine.ChannelInfo info : channels()) {
                    if (info.index == personChannel) {
                        known = true;
                    }
                }
                if (known) {
                    i = personChannel;
                }
            }
        }
        String strTrim = str.trim();
        if (strTrim.isEmpty()) {
            return;
        }
        // v1.26 emergency send path (plain, unverified): from the
        // Emergency block, or an EMERGENCY: message typed in a
        // public channel chat. Goes plain on the public channel
        // with the prefix first; never claimed verified.
        boolean emergency = Logic.isEmergencyConversation(conversation)
                || (Logic.isChannelConversation(conversation)
                        && isPublicChannel(i)
                        && Logic.isEmergencyText(strTrim));
        if (emergency) {
            int publicChannel = Logic.isEmergencyConversation(conversation)
                    ? publicChannelIndex() : i;
            String wire = Logic.emergencyWireText(
                    this.engine.directName(), strTrim);
            if (Logic.utf8Bytes(wire) > MAX_BYTES) {
                addFailedLocal(strTrim, Logic.EMERGENCY_CONVERSATION,
                        "Too long. Radio messages are 200 bytes max, "
                        + "EMERGENCY: and name included. Shorten it "
                        + "and tap to retry.");
                return;
            }
            if (publicChannel < 0) {
                addFailedLocal(strTrim, Logic.EMERGENCY_CONVERSATION,
                        "No public channel is known on this device "
                        + "yet, so this emergency message was not sent.");
                return;
            }
            Engine.Msg emergencyMsg = new Engine.Msg();
            emergencyMsg.id = "direct-" + String.valueOf(UUID.randomUUID());
            emergencyMsg.ts = System.currentTimeMillis() / 1000.0d;
            emergencyMsg.channel = publicChannel;
            emergencyMsg.conversation = Logic.EMERGENCY_CONVERSATION;
            emergencyMsg.fromNum = this.myNodeNum;
            emergencyMsg.toNum = Proto.BROADCAST;
            emergencyMsg.outgoing = true;
            emergencyMsg.fromName = this.engine.directName();
            emergencyMsg.sentBy = this.engine.directName();
            emergencyMsg.prefix = this.engine.directName();
            emergencyMsg.text = wire;
            emergencyMsg.rawText = strTrim;
            emergencyMsg.verified = false;
            emergencyMsg.status = "sending";
            upsert(emergencyMsg, false);
            dispatch(emergencyMsg);
            return;
        }
        if (!Logic.fitsLimit(this.engine.directName(), strTrim, MAX_BYTES)) {
            addFailedLocal(strTrim, conversation, "Too long. Radio messages are 200 bytes max, name included. Shorten it and tap to retry.");
            return;
        }
        if (!channels().isEmpty()) {
            Iterator<Engine.ChannelInfo> it = channels().iterator();
            boolean z = false;
            while (it.hasNext()) {
                if (it.next().index == i) {
                    z = true;
                }
            }
            if (!z) {
                addFailedLocal(strTrim, conversation, "Channel " + i + " is not on this device, so this was not sent there.");
                return;
            }
        }
        Engine.Msg msg = new Engine.Msg();
        msg.id = "direct-" + String.valueOf(UUID.randomUUID());
        msg.ts = System.currentTimeMillis() / 1000.0d;
        msg.channel = i;
        msg.conversation = conversation;
        msg.fromNum = this.myNodeNum;
        msg.toNum = Logic.isNodeConversation(conversation)
                ? Logic.conversationNode(conversation) : Proto.BROADCAST;
        msg.outgoing = true;
        String strDirectName = this.engine.directName();
        msg.fromName = strDirectName;
        msg.sentBy = strDirectName;
        msg.prefix = strDirectName;
        msg.text = strDirectName.isEmpty() ? strTrim : strDirectName + ": " + strTrim;
        msg.rawText = strTrim;
        msg.status = "sending";
        upsert(msg, false);
        dispatch(msg);
    }

    // Sends one sealed MLG1 envelope as plain mesh text on the
    // private transport channel the user picked. Returns false
    // (nothing sent, caller keeps it waiting) when no mesh
    // connection is up or that channel is not on this device.
    // Never connects anything by itself.
    public boolean sendLockedEnvelope(String envelope, int channel) {
        if (!latchedConnected() || envelope == null
                || Logic.utf8Bytes(envelope) > MAX_BYTES
                || channel < 0 || channel > 7) {
            return false;
        }
        if (!channels().isEmpty()) {
            boolean known = false;
            for (Engine.ChannelInfo info : channels()) {
                if (info.index == channel) {
                    known = true;
                }
            }
            if (!known) {
                return false;
            }
        }
        Engine.Msg msg = new Engine.Msg();
        msg.id = "locked-" + String.valueOf(UUID.randomUUID());
        msg.ts = System.currentTimeMillis() / 1000.0d;
        msg.channel = channel;
        msg.conversation = "locked";
        msg.fromNum = this.myNodeNum;
        msg.toNum = Proto.BROADCAST;
        msg.outgoing = true;
        msg.text = envelope;
        msg.rawText = envelope;
        msg.status = "sending";
        dispatch(msg);
        return true;
    }

    public void retry(Engine.Msg msg) {
        if (Logic.isEmergencyConversation(Engine.conversationOf(msg))
                && publicChannelIndex() >= 0) {
            msg.channel = publicChannelIndex();
        }
        if (Logic.utf8Bytes(msg.text) > 200) {
            msg.status = "failed";
            msg.error = "Too long. Radio messages are 200 bytes max, name included. Shorten it in a new message.";
            upsert(msg, false);
        } else {
            msg.status = "sending";
            msg.error = "";
            msg.ts = System.currentTimeMillis() / 1000.0d;
            upsert(msg, false);
            dispatch(msg);
        }
    }

    // v1.16 send pacing: sends go through one queue, spaced by
    // Logic.sendPacingDelayMs (wider when the radio queue is
    // nearly full), so a burst of queued messages cannot overrun
    // the radio queue and get rejected.
    private void dispatch(final Engine.Msg msg) {
        try {
            this.sendExecutor.execute(new Runnable() {
                @Override public void run() {
                    long delay = Logic.sendPacingDelayMs(
                            Direct.this.lastDispatchAtMs,
                            System.currentTimeMillis(),
                            Direct.this.lastQueueFree);
                    if (delay > 0) {
                        sleepQuiet(delay);
                    }
                    Direct.this.lastDispatchAtMs = System.currentTimeMillis();
                    dispatchNow(msg);
                }
            });
        } catch (Exception e) {
            dispatchNow(msg);
        }
    }

    private void dispatchNow(final Engine.Msg msg) {
        if (!this.connected || !this.setupDone) {
            msg.status = "failed";
            msg.error = this.connected ? "Still connecting to the device. Tap to retry in a moment." : "Not connected to the device. Tap to retry when it is in range.";
            upsert(msg, false);
            return;
        }
        final int iNewPacketId = newPacketId();
        this.pendingAck.put(Integer.valueOf(iNewPacketId), msg.id);
        if (this.ownPacketIds.size() > 500) {
            this.ownPacketIds.clear();
        }
        this.ownPacketIds.add(Integer.valueOf(iNewPacketId));
        int destination = Logic.isNodeConversation(Engine.conversationOf(msg)) ? Logic.conversationNode(Engine.conversationOf(msg)) : Proto.BROADCAST;
        if (!writeToRadio(Proto.encodeTextPacket(destination, msg.channel, iNewPacketId, msg.text.getBytes(StandardCharsets.UTF_8)), new WriteCallback() { // from class: com.meshmessenger.app.Direct.7
            @Override // com.meshmessenger.app.Direct.WriteCallback
            public final void onDone(boolean z) {
                Direct.this.lambda$dispatch$6(msg, iNewPacketId, z);
            }
        })) {
            this.pendingAck.remove(Integer.valueOf(iNewPacketId));
            msg.status = "failed";
            msg.error = "Not connected to the device. Tap to retry when it is in range.";
            upsert(msg, false);
            return;
        }
        final String str = msg.id;
        new Thread(new Runnable() { // from class: com.meshmessenger.app.Direct.8
            @Override // java.lang.Runnable
            public final void run() {
                try {
                    Direct.this.lambda$dispatch$7(iNewPacketId, str);
                } catch (Exception e) {
                    if (e instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }).start();
    }

    public void lambda$dispatch$6(Engine.Msg msg, int i, boolean z) {
        Engine.Msg msgFindMsg = findMsg(msg.id);
        if (msgFindMsg == null) {
            return;
        }
        if (z) {
            if ("sending".equals(msgFindMsg.status)) {
                msgFindMsg.status = "sent";
                upsert(msgFindMsg, false);
                return;
            }
            return;
        }
        this.pendingAck.remove(Integer.valueOf(i));
        msgFindMsg.status = Logic.sendFailureStatus(true);
        msgFindMsg.error = "Connection dropped while sending, so it may already have sent. Check first; tap only if it did not go.";
        upsert(msgFindMsg, false);
    }

    public void lambda$dispatch$7(int i, String str) throws InterruptedException {
        try {
            Thread.sleep(90000L);
        } catch (InterruptedException e) {
        }
        if (this.pendingAck.remove(Integer.valueOf(i)) != null) {
            Engine.Msg msgFindMsg = findMsg(str);
            if (msgFindMsg != null && "sent".equals(msgFindMsg.status)) {
                msgFindMsg.status = "no_ack";
                upsert(msgFindMsg, false);
            } else if (msgFindMsg != null && "sending".equals(msgFindMsg.status)) {
                msgFindMsg.status = Logic.sendFailureStatus(true);
                msgFindMsg.error = "No answer from the device, so it may already have sent. Check first; tap only if it did not go.";
                upsert(msgFindMsg, false);
            }
        }
    }

    private boolean writeToRadio(byte[] bArr, WriteCallback writeCallback) {
        // Home Assistant proxy and direct Wi-Fi are both TCP; only
        // Bluetooth uses GATT.
        return "ble".equals(this.activePath) ? bleWrite(bArr, writeCallback) : tcpWrite(bArr, writeCallback);
    }

    private void closeTcp() {
        Socket socket = this.tcpSocket;
        ExecutorService writer = this.tcpWriter;
        this.tcpSocket = null;
        this.tcpOut = null;
        this.tcpWriter = null;
        if (writer != null) {
            writer.shutdownNow();
        }
        try {
            if (socket != null) {
                socket.close();
            }
        } catch (Exception e) {
        }
    }

    // One writer thread per socket: frames go out in the order
    // they were queued, each header+payload+flush atomic under the
    // write lock (official StreamFrameCodec.writeMutex). A stale
    // writer can only close its own socket, never a newer one.
    private boolean tcpWrite(final byte[] bArr, final WriteCallback writeCallback) {
        // v1.32: oversize payloads are refused here, plainly,
        // instead of framing bytes the peer drops as desync
        // (Proto.frameStream also throws over 512).
        if (bArr == null || bArr.length > Proto.MAX_PACKET) {
            return false;
        }
        final OutputStream outputStream = this.tcpOut;
        final Socket socket = this.tcpSocket;
        ExecutorService writer = this.tcpWriter;
        if (outputStream == null || socket == null || writer == null) {
            return false;
        }
        try {
            writer.execute(new Runnable() {
                @Override public void run() {
                    boolean z;
                    synchronized (Direct.this.tcpWriteLock) {
                        try {
                            outputStream.write(Proto.frameStream(bArr));
                            outputStream.flush();
                            z = true;
                        } catch (Exception e) {
                            z = false;
                            if (Direct.this.tcpSocket == socket) {
                                Direct.this.closeTcp();
                            }
                        }
                    }
                    if (writeCallback != null) {
                        writeCallback.onDone(z);
                    }
                }
            });
        } catch (Exception e) {
            return false;
        }
        return true;
    }

    // TCP attempts (Home Assistant proxy or direct Wi-Fi node; same
    // Meshtastic phone-API protocol either way). Connects, asks for
    // config, and only counts as connected once the handshake finishes
    // (setupDone). A ready connection latches here — this only returns
    // when it drops. A path that never gets ready returns FAILED so the
    // search falls through to the next path.
    //
    // HA candidate: one attempt under a TOTAL
    // few-second deadline (connect + handshake), re-armed after
    // every read so a trickling host cannot hold it open.
    //
    // Saved Wi-Fi device: persistent retry of the same device with
    // backoff, re-resolving meshtastic.local after repeated
    // failures if it was picked from discovery.
    // Official TCP sequence (TcpTransport/TcpRadioTransport):
    // connect (30 s, keepAlive + noDelay, linger off), wake bytes
    // 0x94x4 flushed, then onConnect -> MeshLink handshake
    // (heartbeat, 100 ms, want_config 69420, inter-stage
    // heartbeat, 69421). Read loop: 1024-byte reads through the
    // byte framer; handshake stall guard 12 s without progress
    // (stage caps 30/60 s); steady state 5 s x 18 silence
    // watchdog. HA keeps its total budget per candidate.
    // v1.32: handshake stall/cap + HA budget, evaluated at
    // the top of every read-loop pass and after every read —
    // not only when a read times out, so a host trickling
    // non-progress frames cannot hold setup open forever.
    // Returns the failure kind, or null to keep going.
    private String tcpHandshakeFailureKind(boolean isHa, long attemptStartMs,
                                           boolean anyFrame, long now) {
        if (this.setupDone) {
            return null;
        }
        if (isHa && !anyFrame && now - attemptStartMs >= Logic.HA_NO_FRAME_MS) {
            return "no-answer";
        }
        if (isHa && Logic.haDeadlineExceeded(attemptStartMs, now)) {
            return anyFrame ? "setup-incomplete" : "no-answer";
        }
        MeshLink linkNow = this.link;
        if (linkNow != null && !linkNow.isComplete()) {
            boolean stage2 = linkNow.stage() == MeshLink.Stage.NODES;
            if (Logic.handshakeStalled(linkNow.lastProgressAtMs(),
                    linkNow.stageStartedAtMs(), now, stage2)) {
                return anyFrame ? "setup-incomplete" : "no-answer";
            }
        }
        return null;
    }

    private Attempt tcpAttempt(final int gen, String host, int port, String label,
                               boolean isHa, int maxAttempts, boolean pickedFromDiscovery) {
        String currentHost = host;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (!this.running || gen != this.loopGen) {
                return Attempt.STOPPED;
            }
            boolean wasSetup = false;
            boolean deadlineHit = false;
            boolean socketConnected = false;
            boolean anyFrame = false;
            String failureKind = "lost";
            long attemptStartMs = System.currentTimeMillis();
            Socket socket = null;
            try {
                diag("tcp attempt " + (isHa ? "HA " : "wifi ") + currentHost + ":" + port);
                setStatus(isHa
                        ? (this.haStepLabel.isEmpty()
                                ? "Connecting to Home Assistant at " + currentHost + ":" + port + "\u2026"
                                : this.haStepLabel)
                        : "Connecting to " + label + " over Wi-Fi at " + currentHost + "\u2026");
                int connectTimeoutMs = isHa
                        ? (int) Math.min(Logic.HA_CONNECT_TIMEOUT_MS,
                                Math.max(1L, Logic.haRemainingMs(attemptStartMs, System.currentTimeMillis())))
                        : 12000;
                socket = connectLan(currentHost, port, connectTimeoutMs,
                        isHa ? "HA tcp" : "wifi tcp", gen);
                // v1.32 stale-connect guard: generation checked
                // before touching shared state, before wake
                // bytes and before onTransportUp. A stale
                // socket is closed and shared state left alone.
                OutputStream out;
                synchronized (this) {
                    if (!this.running || gen != this.loopGen) {
                        unregisterConnectingSocket(socket);
                        try { socket.close(); } catch (Exception e) { }
                        return Attempt.STOPPED;
                    }
                    this.tcpSocket = socket;
                    socketConnected = true;
                    out = socket.getOutputStream();
                    this.tcpOut = out;
                    this.tcpWriter = Executors.newSingleThreadExecutor();
                    unregisterConnectingSocket(socket);
                }
                // Socket options guarded individually (v1.32):
                // one failing option must not kill the attempt.
                try { socket.setKeepAlive(true); } catch (Exception e) { }
                try { socket.setTcpNoDelay(true); } catch (Exception e) { }
                try {
                    socket.setSoLinger(false, 0);
                } catch (Exception e) {
                }
                if (!this.running || gen != this.loopGen) {
                    return Attempt.STOPPED;
                }
                // Wake bytes first, flushed, before onConnect —
                // exactly as the official TCP transport does.
                out.write(Proto.WAKE_BYTES);
                out.flush();
                if (!this.running || gen != this.loopGen
                        || this.tcpSocket != socket) {
                    return Attempt.STOPPED;
                }
                onTransportUp(label);
                final Socket heartbeatSocket = socket;
                Thread thread = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        Direct.this.tcpHeartbeatLoop(gen, heartbeatSocket);
                    }
                }, "direct-heartbeat");
                thread.setDaemon(true);
                thread.start();
                InputStream inputStream = socket.getInputStream();
                Proto.StreamFramer streamFramer = new Proto.StreamFramer();
                byte[] buf = new byte[1024];
                int silenceTicks = 0;
                while (this.running && gen == this.loopGen && this.tcpSocket == socket) {
                    // v1.32: stall/cap evaluated at loop top,
                    // every pass — not only on read timeout.
                    String stallKind = tcpHandshakeFailureKind(isHa,
                            attemptStartMs, anyFrame, System.currentTimeMillis());
                    if (stallKind != null) {
                        deadlineHit = true;
                        failureKind = stallKind;
                        break;
                    }
                    MeshLink meshLink = this.link;
                    boolean complete = meshLink != null && meshLink.isComplete();
                    long waitMs;
                    if (isHa && !this.setupDone) {
                        waitMs = Math.max(1L, Logic.haRemainingMs(
                                attemptStartMs, System.currentTimeMillis()));
                    } else if (!complete) {
                        long lastProgress = meshLink != null
                                ? meshLink.lastProgressAtMs() : attemptStartMs;
                        long stageStart = meshLink != null
                                ? meshLink.stageStartedAtMs() : attemptStartMs;
                        boolean stage2 = meshLink != null
                                && meshLink.stage() == MeshLink.Stage.NODES;
                        waitMs = Logic.handshakeWaitMs(lastProgress, stageStart,
                                System.currentTimeMillis(), stage2);
                    } else {
                        waitMs = 5000L;
                    }
                    try {
                        socket.setSoTimeout((int) Math.min(waitMs, 5000L));
                    } catch (Exception e) {
                    }
                    int read;
                    try {
                        read = inputStream.read(buf);
                    } catch (SocketTimeoutException timeout) {
                        long now = System.currentTimeMillis();
                        String timeoutKind = tcpHandshakeFailureKind(isHa,
                                attemptStartMs, anyFrame, now);
                        if (timeoutKind != null) {
                            deadlineHit = true;
                            failureKind = timeoutKind;
                            break;
                        }
                        MeshLink linkNow = this.link;
                        if (linkNow != null && !linkNow.isComplete() && !this.setupDone) {
                            continue;
                        }
                        // Steady state silence watchdog: 5 s x 18.
                        silenceTicks++;
                        if (silenceTicks >= 18) {
                            failureKind = "lost";
                            break;
                        }
                        continue;
                    }
                    if (read < 0) {
                        break;
                    }
                    if (read == 0) {
                        continue;
                    }
                    silenceTicks = 0;
                    for (byte[] frame : streamFramer.feed(buf, 0, read)) {
                        if (frame.length > 0) {
                            anyFrame = true;
                            handleFromRadio(frame);
                        }
                    }
                    if (this.setupDone && !wasSetup) {
                        wasSetup = true;
                        this.lastWifiFailure = "";
                        if (isHa) {
                            this.haProxyStatus = "";
                            this.prefs.edit().putString("haProxyHost", currentHost)
                                    .putInt("haProxyPort", port)
                                    .putBoolean("haProxyAnswered", true).apply();
                        }
                    }
                    // v1.32: and again after every read, so a
                    // trickle of non-progress frames that never
                    // lets the read time out still hits the
                    // stall guard / stage cap / HA budget.
                    String readKind = tcpHandshakeFailureKind(isHa,
                            attemptStartMs, anyFrame, System.currentTimeMillis());
                    if (readKind != null) {
                        deadlineHit = true;
                        failureKind = readKind;
                        break;
                    }
                }
                if (this.setupDone && !deadlineHit) {
                    wasSetup = true;
                }
                if (!wasSetup && !deadlineHit) {
                    failureKind = anyFrame ? "setup-incomplete" : "closed";
                }
                if (this.running && gen == this.loopGen) {
                    if (!isHa && !wasSetup) {
                        this.lastWifiFailure = Logic.wifiFailureStatus(label, currentHost, failureKind);
                    }
                    if (isHa && !wasSetup) {
                        this.lastHaFailure = Logic.haFailureStatus(currentHost, port, failureKind);
                    }
                    onTransportDown(wasSetup
                            ? (isHa ? "Home Assistant connection dropped."
                                    : label + " closed the Wi-Fi connection. Searching again…")
                            : (isHa ? this.lastHaFailure : this.lastWifiFailure));
                }
            } catch (ConnectException e) {
                if (this.running && gen == this.loopGen) {
                    if (!isHa) {
                        this.lastWifiFailure = Logic.wifiFailureStatus(label, currentHost, "refused");
                    } else {
                        this.lastHaFailure = Logic.haFailureStatus(currentHost, port, "refused");
                    }
                    onTransportDown(isHa ? this.lastHaFailure : this.lastWifiFailure);
                }
            } catch (SocketTimeoutException e) {
                if (this.running && gen == this.loopGen) {
                    wasSetup = this.setupDone && !deadlineHit;
                    failureKind = !socketConnected ? "connect-timeout"
                            : anyFrame ? "setup-incomplete" : "no-answer";
                    if (!isHa && !wasSetup) {
                        this.lastWifiFailure = Logic.wifiFailureStatus(label, currentHost, failureKind);
                    }
                    if (isHa && !wasSetup) {
                        this.lastHaFailure = Logic.haFailureStatus(currentHost, port, failureKind);
                    }
                    onTransportDown(wasSetup
                            ? (isHa ? "Home Assistant went quiet."
                                    : label + " went quiet on Wi-Fi. Searching again…")
                            : (isHa ? this.lastHaFailure : this.lastWifiFailure));
                }
            } catch (UnknownHostException e) {
                if (this.running && gen == this.loopGen) {
                    if (!isHa) {
                        this.lastWifiFailure = Logic.wifiFailureStatus(label, currentHost, "unknown-host");
                    } else {
                        this.lastHaFailure = Logic.haFailureStatus(currentHost, port, "unknown-host");
                    }
                    onTransportDown(isHa ? this.lastHaFailure : this.lastWifiFailure);
                }
            } catch (Throwable th) {
                if (th instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                if (this.running && gen == this.loopGen) {
                    wasSetup = this.setupDone && !deadlineHit;
                    if (!isHa && !wasSetup) {
                        this.lastWifiFailure = Logic.wifiFailureStatus(label, currentHost,
                                anyFrame ? "setup-incomplete" : "lost");
                    }
                    if (isHa && !wasSetup) {
                        this.lastHaFailure = Logic.haFailureStatus(currentHost, port,
                                anyFrame ? "setup-incomplete" : "lost");
                    }
                    onTransportDown(wasSetup ? (isHa ? "Home Assistant connection lost." : "Connection lost. Searching again…")
                            : (isHa ? this.lastHaFailure : this.lastWifiFailure));
                }
            } finally {
                if (socket != null) {
                    unregisterConnectingSocket(socket);
                    if (this.tcpSocket == socket) {
                        // Our socket is still the shared one:
                        // clear it even if stale, so no writer
                        // can use a closed socket. Only touch
                        // connected/setupDone for our generation.
                        closeTcp();
                        if (gen == this.loopGen) {
                            this.connected = false;
                            this.setupDone = false;
                        }
                    } else {
                        // A newer attempt owns shared state:
                        // close only our stale socket.
                        try {
                            socket.close();
                        } catch (Exception e) {
                        }
                    }
                }
            }
            if (!this.running || gen != this.loopGen) {
                return Attempt.STOPPED;
            }
            if (wasSetup) {
                return Attempt.READY_DROPPED;
            }
            if (attempt < maxAttempts) {
                setStatus((this.lastWifiFailure.isEmpty() ? "" : this.lastWifiFailure + " ")
                        + "Trying " + label + " again over Wi-Fi (attempt "
                        + (attempt + 1) + " of " + maxAttempts + ")…");
                sleepQuiet(Logic.savedRetryDelayMs(attempt));
            }
        }
        return Attempt.FAILED;
    }

    // Bounded meshtastic.local re-resolve (v1.6 did this after 3
    // failures to a discovery-picked device whose address changed).
    private String reresolveMeshtasticLocal(int gen) {
        final String[] resolved = {null};
        Thread resolver = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    InetAddress local = InetAddress.getByName("meshtastic.local");
                    if (local != null) {
                        resolved[0] = local.getHostAddress();
                    }
                } catch (Exception e) {
                }
            }
        }, "meshtastic-local-resolve");
        resolver.setDaemon(true);
        resolver.start();
        try {
            resolver.join(2000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return this.running && gen == this.loopGen ? resolved[0] : null;
    }

    private void tcpHeartbeatLoop(int gen, Socket socket) {
        while (this.running && gen == this.loopGen && this.tcpSocket == socket) {
            sleepQuiet(30000L);
            if (this.running && gen == this.loopGen && this.tcpSocket == socket) {
                MeshLink meshLink = this.link;
                if (meshLink != null) {
                    meshLink.sendHeartbeat();
                    this.heartbeatNonce = meshLink.nextNonce();
                }
            } else {
                return;
            }
        }
    }

    public static boolean isMeshtasticBleName(String str) {
        boolean z;
        if (str == null) {
            return false;
        }
        String strTrim = str.trim();
        if (strTrim.regionMatches(true, 0, "Meshtastic", 0, 10)) {
            return true;
        }
        int iLastIndexOf = strTrim.lastIndexOf(95);
        if (iLastIndexOf <= 0 || iLastIndexOf > 4 || strTrim.length() - iLastIndexOf != 5) {
            return false;
        }
        for (int i = iLastIndexOf + 1; i < strTrim.length(); i++) {
            char cCharAt = strTrim.charAt(i);
            if ((cCharAt < '0' || cCharAt > '9') && ((cCharAt < 'a' || cCharAt > 'f') && (cCharAt < 'A' || cCharAt > 'F'))) {
                z = false;
            } else {
                z = true;
            }
            if (!z) {
                return false;
            }
        }
        return true;
    }

    public static String wifiDisplayName(String str, String str2, String str3) {
        return (str == null || str.trim().isEmpty()) ? (str2 == null || str2.trim().isEmpty()) ? (str3 == null || str3.isEmpty()) ? "Meshtastic device" : str3 : str2.trim() : str.trim();
    }

    public List<Found> wifiFoundDevices() {
        ArrayList arrayList;
        synchronized (this.wifiFound) {
            arrayList = new ArrayList(this.wifiFound);
        }
        return arrayList;
    }

    // Device-screen Wi-Fi listing ONLY (v1.20): a found device
    // never connects by itself — sir taps Connect. The
    // autoConnect argument is ignored and forced off. While
    // latched, never searches.
    public void startWifiDiscovery(boolean autoConnect) {
        autoConnect = false;
        StringBuilder why = new StringBuilder();
        if (autoDiscoveryBlocked(why)) {
            this.wifiDiscoveryStatus = why.toString();
            notifyListeners();
            return;
        }
        this.manualPickSuppress = !autoConnect;
        if (this.wifiSearching) {
            // Already listing (maybe for the auto search): do not
            // restart and clear the found list under it.
            this.wifiAutoConnect = autoConnect;
            notifyListeners();
            return;
        }
        startWifiDiscoveryInternal(autoConnect);
    }

    void startWifiDiscoveryInternal(boolean autoConnect) {
        if (this.wifiSearching) {
            stopWifiDiscovery();
        }
        this.wifiAutoConnect = autoConnect;
        final int i = this.wifiDiscoveryGen + 1;
        this.wifiDiscoveryGen = i;
        synchronized (this.resolveQueue) {
            this.resolveQueue.clear();
            this.resolving = false;
            this.resolvingServiceName = null;
            this.resolvingToken = ++this.resolveTokenSeq;
        }
        synchronized (this.wifiFound) {
            this.wifiFound.clear();
        }
        this.wifiSearching = true;
        this.wifiDiscoveryStatus = "Searching this Wi-Fi for Meshtastic devices…";
        notifyListeners();
        try {
            WifiManager wifiManager = (WifiManager) this.ctx.getApplicationContext().getSystemService("wifi");
            if (wifiManager != null) {
                WifiManager.MulticastLock multicastLockCreateMulticastLock = wifiManager.createMulticastLock("meshmessenger-mdns");
                this.multicastLock = multicastLockCreateMulticastLock;
                multicastLockCreateMulticastLock.setReferenceCounted(false);
                this.multicastLock.acquire();
            }
            NsdManager nsdManager = (NsdManager) this.ctx.getSystemService("servicediscovery");
            this.nsdManager = nsdManager;
            if (nsdManager == null) {
                this.wifiDiscoveryStatus = "Wi-Fi discovery is not available on this phone. Use Advanced to type the address.";
                this.wifiSearching = false;
                releaseMulticastLock();
                notifyListeners();
                return;
            }
            C0001AnonymousClass1 c0001AnonymousClass1 = new C0001AnonymousClass1(i);
            this.nsdListener = c0001AnonymousClass1;
            this.nsdManager.discoverServices(MDNS_SERVICE_TYPE, 1, c0001AnonymousClass1);
            new Thread(new Runnable() { // from class: com.meshmessenger.app.Direct.11
                @Override // java.lang.Runnable
                public final void run() {
                    try {
                        Direct.this.lambda$startWifiDiscovery$10(i);
                    } catch (Exception e) {
                        if (e instanceof InterruptedException) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            }, "wifi-discovery-fallback").start();
        } catch (Exception e) {
            this.wifiSearching = false;
            this.wifiDiscoveryStatus = "Wi-Fi search could not start. Check Wi-Fi is on, then tap Search.";
            releaseMulticastLock();
            notifyListeners();
        }
    }

    /* renamed from: com.meshmessenger.app.Direct$AnonymousClass1, reason: case insensitive filesystem */
    class C0001AnonymousClass1 implements NsdManager.DiscoveryListener {
        final int val$gen;

        C0001AnonymousClass1(int i) {
            this.val$gen = i;
        }

        @Override // android.net.nsd.NsdManager.DiscoveryListener
        public void onDiscoveryStarted(String str) {
        }

        @Override // android.net.nsd.NsdManager.DiscoveryListener
        public void onDiscoveryStopped(String str) {
        }

        @Override // android.net.nsd.NsdManager.DiscoveryListener
        public void onStartDiscoveryFailed(String str, int i) {
            if (this.val$gen != Direct.this.wifiDiscoveryGen) {
                return;
            }
            Direct.this.wifiSearching = false;
            Direct.this.wifiDiscoveryStatus = "Wi-Fi search could not start. Check Wi-Fi is on, then tap Search.";
            Direct.this.releaseMulticastLock();
            Direct.this.notifyListeners();
        }

        @Override // android.net.nsd.NsdManager.DiscoveryListener
        public void onStopDiscoveryFailed(String str, int i) {
        }

        @Override // android.net.nsd.NsdManager.DiscoveryListener
        public void onServiceFound(NsdServiceInfo nsdServiceInfo) {
            String serviceType;
            if (this.val$gen == Direct.this.wifiDiscoveryGen && (serviceType = nsdServiceInfo.getServiceType()) != null && serviceType.contains(Direct.MDNS_SERVICE_TYPE)) {
                synchronized (Direct.this.resolveQueue) {
                    // v1.32: dedupe queued AND in-flight resolves.
                    if (nsdServiceInfo.getServiceName() != null
                            && nsdServiceInfo.getServiceName()
                                    .equals(Direct.this.resolvingServiceName)) {
                        return;
                    }
                    Iterator it = Direct.this.resolveQueue.iterator();
                    while (it.hasNext()) {
                        NsdServiceInfo nsdServiceInfo2 = (NsdServiceInfo) it.next();
                        if (nsdServiceInfo2.getServiceName() != null && nsdServiceInfo2.getServiceName().equals(nsdServiceInfo.getServiceName())) {
                            return;
                        }
                    }
                    Direct.this.resolveQueue.add(nsdServiceInfo);
                    Direct.this.pumpResolveQueue(this.val$gen);
                }
            }
        }

        @Override // android.net.nsd.NsdManager.DiscoveryListener
        public void onServiceLost(final NsdServiceInfo nsdServiceInfo) {
            if (this.val$gen == Direct.this.wifiDiscoveryGen) {
                // v1.32: a lost service leaves the resolve
                // queue too, and an in-flight resolve for it
                // is token-invalidated so its late callback
                // cannot add it back or clear newer state.
                synchronized (Direct.this.resolveQueue) {
                    Direct.this.resolveQueue.removeIf(info ->
                            info.getServiceName() != null
                                    && info.getServiceName().equals(
                                            nsdServiceInfo.getServiceName()));
                    if (nsdServiceInfo.getServiceName() != null
                            && nsdServiceInfo.getServiceName()
                                    .equals(Direct.this.resolvingServiceName)) {
                        Direct.this.resolving = false;
                        Direct.this.resolvingServiceName = null;
                        Direct.this.resolvingToken =
                                ++Direct.this.resolveTokenSeq;
                    }
                }
                Direct.this.pumpResolveQueue(this.val$gen);
                synchronized (Direct.this.wifiFound) {
                    Direct.this.wifiFound.removeIf(new Predicate() { // from class: com.meshmessenger.app.Direct.AnonymousClass1.1
                        @Override // java.util.function.Predicate
                        public final boolean test(Object obj) {
                            return C0001AnonymousClass1.this.lambda$onServiceLost$0(nsdServiceInfo, (Found) obj);
                        }
                    });
                }
                Direct.this.notifyListeners();
            }
        }

        boolean lambda$onServiceLost$0(NsdServiceInfo nsdServiceInfo, Found found) {
            return nsdServiceInfo.getServiceName() != null && nsdServiceInfo.getServiceName().equals(found.serviceName);
        }
    }

    public void lambda$startWifiDiscovery$10(int i) throws InterruptedException, UnknownHostException {
        // NSD resolve can hang with no callback; unstick the queue
        // (official app serializes resolves the same way, with the
        // queue never allowed to stall discovery forever).
        // Official NSD: resolves serialized, each capped at 10 s.
        // Watchdog ticks for the whole listing so a hung resolve
        // is abandoned and the queue moves on.
        for (int tick = 0; tick < 3; tick++) {
            sleepQuiet(2000L);
            if (i != this.wifiDiscoveryGen || !this.wifiSearching) {
                return;
            }
            synchronized (this.resolveQueue) {
                if (this.resolving && this.resolvingSinceMs > 0
                        && System.currentTimeMillis() - this.resolvingSinceMs > 10000L) {
                    // Abandon hung resolve: invalidate its
                    // token so the late callback is ignored.
                    this.resolving = false;
                    this.resolvingServiceName = null;
                    this.resolvingToken = ++this.resolveTokenSeq;
                }
            }
            pumpResolveQueue(i);
        }
        new Thread(new Runnable() {
            @Override public void run() {
                while (i == Direct.this.wifiDiscoveryGen && Direct.this.wifiSearching) {
                    Direct.this.sleepQuiet(2000L);
                    synchronized (Direct.this.resolveQueue) {
                        if (Direct.this.resolving && Direct.this.resolvingSinceMs > 0
                                && System.currentTimeMillis() - Direct.this.resolvingSinceMs > 10000L) {
                            Direct.this.resolving = false;
                            Direct.this.resolvingServiceName = null;
                            Direct.this.resolvingToken =
                                    ++Direct.this.resolveTokenSeq;
                        }
                    }
                    Direct.this.pumpResolveQueue(i);
                }
            }
        }, "nsd-resolve-watchdog").start();
        if (i != this.wifiDiscoveryGen || !this.wifiSearching) {
            return;
        }
        if (wifiFoundDevices().isEmpty()) {
            try {
                InetAddress byName = InetAddress.getByName("meshtastic.local");
                if (i == this.wifiDiscoveryGen && this.wifiSearching && wifiFoundDevices().isEmpty()) {
                    Found found = new Found();
                    found.kind = "wifi";
                    found.host = byName.getHostAddress();
                    found.name = "Meshtastic device";
                    found.detail = "Found as meshtastic.local · " + found.host;
                    addWifiFound(found, i);
                    return;
                }
            } catch (Exception e) {
            }
        }
        sleepQuiet(9000L);
        if (i == this.wifiDiscoveryGen && this.wifiSearching && wifiFoundDevices().isEmpty()) {
            this.wifiDiscoveryStatus = "No device found on this Wi-Fi yet. Check the device has Wi-Fi turned on, this phone is on the same Wi-Fi, and no other app is already connected to it. Still searching…";
            notifyListeners();
        }
        sleepQuiet(45000L);
        if (i == this.wifiDiscoveryGen && this.wifiSearching) {
            stopWifiDiscovery();
            if (wifiFoundDevices().isEmpty()) {
                this.wifiDiscoveryStatus = "No device found on this Wi-Fi. Check the device has Wi-Fi turned on, this phone is on the same Wi-Fi, and no other app is already connected to it. Tap Search to retry.";
            }
            notifyListeners();
        }
    }

    public void pumpResolveQueue(int i) {
        synchronized (this.resolveQueue) {
            // v1.32: one resolve at a time, current discovery
            // generation only, each with a fresh token.
            if (this.resolving || i != this.wifiDiscoveryGen
                    || this.nsdManager == null) {
                return;
            }
            NsdServiceInfo nsdServiceInfoPoll = this.resolveQueue.poll();
            if (nsdServiceInfoPoll == null) {
                return;
            }
            this.resolving = true;
            this.resolvingSinceMs = System.currentTimeMillis();
            this.resolvingServiceName = nsdServiceInfoPoll.getServiceName();
            int token = ++this.resolveTokenSeq;
            this.resolvingToken = token;
            try {
                this.nsdManager.resolveService(nsdServiceInfoPoll,
                        new C0002AnonymousClass2(i, token));
            } catch (Exception e) {
                if (this.resolvingToken == token) {
                    this.resolving = false;
                    this.resolvingServiceName = null;
                }
            }
        }
    }

    /* renamed from: com.meshmessenger.app.Direct$AnonymousClass2, reason: case insensitive filesystem */
    class C0002AnonymousClass2 implements NsdManager.ResolveListener {
        final int val$gen;
        final int token;

        C0002AnonymousClass2(int i, int token) {
            this.val$gen = i;
            this.token = token;
        }

        // True only for the current resolve; a stale token's
        // callback must not clear state, add a device, or
        // pump the queue into a concurrent resolve.
        private boolean claimCallback() {
            synchronized (Direct.this.resolveQueue) {
                if (this.val$gen != Direct.this.wifiDiscoveryGen
                        || this.token != Direct.this.resolvingToken
                        || !Direct.this.resolving) {
                    return false;
                }
                Direct.this.resolving = false;
                Direct.this.resolvingServiceName = null;
                return true;
            }
        }

        @Override // android.net.nsd.NsdManager.ResolveListener
        public void onResolveFailed(final NsdServiceInfo nsdServiceInfo, int i) {
            if (claimCallback()) {
                // Official: delay 1 s, move to next queued service,
                // no retry of the same service in this loop.
                final int gen = this.val$gen;
                new Thread(new Runnable() {
                    @Override public void run() {
                        Direct.this.sleepQuiet(1000L);
                        Direct.this.pumpResolveQueue(gen);
                    }
                }, "nsd-resolve-next").start();
            }
        }

        @Override // android.net.nsd.NsdManager.ResolveListener
        public void onServiceResolved(NsdServiceInfo nsdServiceInfo) {
            if (claimCallback()) {
                try {
                    if (this.val$gen == Direct.this.wifiDiscoveryGen && nsdServiceInfo.getHost() != null) {
                        Map<String, byte[]> attributes = nsdServiceInfo.getAttributes();
                        String strTxt = Direct.txt(attributes, "shortname");
                        String strTxt2 = Direct.txt(attributes, "id");
                        Found found = new Found();
                        found.kind = "wifi";
                        found.host = nsdServiceInfo.getHost().getHostAddress();
                        if (found.host != null && found.host.contains("%")) {
                            found.host = found.host.substring(0, found.host.indexOf(37));
                        }
                        found.port = nsdServiceInfo.getPort() > 0 ? nsdServiceInfo.getPort() : Direct.TCP_PORT;
                        found.id = strTxt2;
                        found.serviceName = nsdServiceInfo.getServiceName() == null ? "" : nsdServiceInfo.getServiceName();
                        found.name = Direct.wifiDisplayName(strTxt, nsdServiceInfo.getServiceName(), found.host);
                        found.detail = (strTxt2.isEmpty() ? "" : strTxt2 + " · ") + found.host;
                        Direct.this.addWifiFound(found, this.val$gen);
                    }
                } catch (Exception e) {
                }
                Direct.this.pumpResolveQueue(this.val$gen);
            }
        }
    }

    public static String txt(Map<String, byte[]> map, String str) {
        byte[] bArr;
        return (map == null || (bArr = map.get(str)) == null) ? "" : new String(bArr, StandardCharsets.UTF_8).trim();
    }

    public void addWifiFound(final Found found, int i) {
        if (i != this.wifiDiscoveryGen) {
            return;
        }
        synchronized (this.wifiFound) {
            this.wifiFound.removeIf(new Predicate() { // from class: com.meshmessenger.app.Direct.12
                @Override // java.util.function.Predicate
                public final boolean test(Object obj) {
                    return Direct.lambda$addWifiFound$11(found, (Found) obj);
                }
            });
            this.wifiFound.add(found);
        }
        this.wifiDiscoveryStatus = "Found on this Wi-Fi — tap your device to connect.";
        notifyListeners();
        boolean matchesSaved = (!wifiDeviceId().isEmpty() && wifiDeviceId().equals(found.id))
                || (!wifiHost().isEmpty() && wifiHost().equals(found.host));
        if (this.wifiAutoConnect && Logic.shouldAutoConnectFound(matchesSaved,
                latchedConnected(), this.manualPickSuppress, this.autoConnectedThisSession)) {
            // v1.6 behaviour restored: the saved device was found, so
            // connect to it. Once only, until that connection drops.
            this.wifiDiscoveryStatus = "Found your saved device on this Wi-Fi — connecting…";
            notifyListeners();
            chooseWifiDevice(found, true);
            this.autoConnectedThisSession = true;
        }
    }

    static boolean lambda$addWifiFound$11(Found found, Found found2) {
        return (!found.id.isEmpty() && found.id.equals(found2.id)) || (!found.serviceName.isEmpty() && found.serviceName.equals(found2.serviceName)) || (found.host != null && found.host.equals(found2.host));
    }

    public void stopWifiDiscovery() {
        NsdManager.DiscoveryListener discoveryListener;
        this.wifiDiscoveryGen++;
        this.wifiSearching = false;
        this.wifiAutoConnect = false;
        try {
            NsdManager nsdManager = this.nsdManager;
            if (nsdManager != null && (discoveryListener = this.nsdListener) != null) {
                nsdManager.stopServiceDiscovery(discoveryListener);
            }
        } catch (Exception e) {
        }
        this.nsdListener = null;
        synchronized (this.resolveQueue) {
            this.resolveQueue.clear();
            this.resolving = false;
            this.resolvingServiceName = null;
            this.resolvingToken = ++this.resolveTokenSeq;
        }
        synchronized (this.resolveRetried) {
            this.resolveRetried.clear();
        }
        releaseMulticastLock();
    }

    public void releaseMulticastLock() {
        try {
            WifiManager.MulticastLock multicastLock = this.multicastLock;
            if (multicastLock != null && multicastLock.isHeld()) {
                this.multicastLock.release();
            }
        } catch (Exception e) {
        }
        this.multicastLock = null;
    }

    public List<Found> foundDevices() {
        ArrayList arrayList;
        synchronized (this.found) {
            arrayList = new ArrayList(this.found);
        }
        return arrayList;
    }

    public BluetoothAdapter adapter() {
        BluetoothManager bluetoothManager = (BluetoothManager) this.ctx.getSystemService("bluetooth");
        if (bluetoothManager == null) {
            return null;
        }
        return bluetoothManager.getAdapter();
    }

    public boolean bluetoothOn() {
        BluetoothAdapter bluetoothAdapterAdapter = adapter();
        return bluetoothAdapterAdapter != null && bluetoothAdapterAdapter.isEnabled();
    }

    public void startScan() {
        startScan(false);
    }

    // Device-screen Bluetooth listing ONLY (v1.20); same
    // forced-off autoConnect as startWifiDiscovery.
    public void startScan(boolean autoConnect) {
        autoConnect = false;
        StringBuilder why = new StringBuilder();
        if (autoDiscoveryBlocked(why)) {
            this.bleDiscoveryStatus = why.toString();
            notifyListeners();
            return;
        }
        this.manualPickSuppress = !autoConnect;
        if (this.scanning) {
            this.bleAutoConnect = autoConnect;
            notifyListeners();
            return;
        }
        startScanInternal(autoConnect);
    }

    // v1.32: scan-start limiter (5 per 30 s, official Kable).
    // Reserve a slot BEFORE clearing the found list, so a
    // refused scan leaves the previous list on screen.
    // Returns the reservation time, or 0 if refused.
    private long reserveScanStart() {
        synchronized (this.scanStartTimes) {
            long now = System.currentTimeMillis();
            this.scanStartTimes.removeIf(t -> now - t > 30000L);
            if (this.scanStartTimes.size() >= 5) {
                return 0L;
            }
            this.scanStartTimes.add(now);
            return now;
        }
    }

    private void releaseScanStart(long reservation) {
        if (reservation <= 0L) {
            return;
        }
        synchronized (this.scanStartTimes) {
            this.scanStartTimes.remove(Long.valueOf(reservation));
        }
    }

    void startScanInternal(boolean autoConnect) {
        String name;
        if (this.scanning) {
            this.bleAutoConnect = autoConnect;
            return;
        }
        this.bleAutoConnect = autoConnect;
        BluetoothAdapter bluetoothAdapterAdapter = adapter();
        if (bluetoothAdapterAdapter == null) {
            this.bleDiscoveryStatus = "This phone has no Bluetooth.";
            notifyListeners();
            return;
        }
        if (!bluetoothAdapterAdapter.isEnabled()) {
            synchronized (this.found) {
                this.found.clear();
            }
            this.bleDiscoveryStatus = "Bluetooth is off. Turn Bluetooth on, then scan again.";
            notifyListeners();
            return;
        }
        // Limiter first (v1.32): a refused scan must not
        // clear the found list sir is looking at.
        long scanReservation = reserveScanStart();
        if (scanReservation == 0L) {
            this.bleDiscoveryStatus = "Bluetooth scan was refused for scanning too often. Wait a few seconds, then tap Search.";
            notifyListeners();
            return;
        }
        stopScan();
        this.bleAutoConnect = autoConnect;
        synchronized (this.found) {
            this.found.clear();
        }
        try {
            Set<BluetoothDevice> bondedDevices = bluetoothAdapterAdapter.getBondedDevices();
            if (bondedDevices != null) {
                for (BluetoothDevice bluetoothDevice : bondedDevices) {
                    try {
                        name = bluetoothDevice.getName();
                    } catch (SecurityException e) {
                        name = null;
                    }
                    if (isMeshtasticBleName(name) || Logic.normalizeBleAddress(bluetoothDevice.getAddress()).equals(bleAddress())) {
                        Found found = new Found();
                        found.kind = "ble";
                        found.address = Logic.normalizeBleAddress(bluetoothDevice.getAddress());
                        if (name == null || name.isEmpty()) {
                            name = "Meshtastic device";
                        }
                        found.name = name;
                        found.rssi = 0;
                        found.detail = "Already paired with this phone";
                        synchronized (this.found) {
                            this.found.add(found);
                        }
                    }
                }
            }
        } catch (Exception e2) {
        }
        BluetoothLeScanner bluetoothLeScanner = bluetoothAdapterAdapter.getBluetoothLeScanner();
        this.scanner = bluetoothLeScanner;
        if (bluetoothLeScanner == null) {
            releaseScanStart(scanReservation);
            this.bleDiscoveryStatus = "Bluetooth scanning is not available right now.";
            notifyListeners();
            return;
        }
        this.scanCallback = new C0003AnonymousClass3();
        try {
            // Official Kable scanner: platform-default ScanSettings
            // (no setters), service-UUID filter. Scan-start
            // limiter slot was reserved above, before clearing.
            this.scanner.startScan(java.util.Collections.singletonList(new ScanFilter.Builder().setServiceUuid(new android.os.ParcelUuid(SERVICE_UUID)).build()), new ScanSettings.Builder().build(), this.scanCallback);
            this.scanning = true;
            this.bleDiscoveryStatus = "Searching for Meshtastic devices nearby…";
            final int i = this.scanGen + 1;
            this.scanGen = i;
            new Thread(new Runnable() { // from class: com.meshmessenger.app.Direct.13
                @Override // java.lang.Runnable
                public final void run() {
                    try {
                        Direct.this.lambda$startScan$12(i);
                    } catch (Exception e3) {
                        if (e3 instanceof InterruptedException) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            }).start();
        } catch (SecurityException e3) {
            releaseScanStart(scanReservation);
            this.scanning = false;
            this.bleDiscoveryStatus = "Bluetooth permission is not allowed for Mesh Messenger. Allow it in the phone Settings → Apps → Mesh Messenger → Permissions, then scan again.";
            notifyListeners();
        } catch (Exception e4) {
            releaseScanStart(scanReservation);
            this.scanning = false;
            this.bleDiscoveryStatus = "Bluetooth scan could not start. Try again.";
            notifyListeners();
        }
        notifyListeners();
    }

    /* renamed from: com.meshmessenger.app.Direct$AnonymousClass3, reason: case insensitive filesystem */
    class C0003AnonymousClass3 extends ScanCallback {
        C0003AnonymousClass3() {
        }

        @Override // android.bluetooth.le.ScanCallback
        public void onScanResult(int i, ScanResult scanResult) {
            String deviceName;
            if (Direct.this.scanning) {
                try {
                    BluetoothDevice device = scanResult.getDevice();
                    Found found = null;
                    try {
                        deviceName = device.getName();
                    } catch (SecurityException e) {
                        deviceName = null;
                    }
                    boolean z = false;
                    if (scanResult.getScanRecord() != null) {
                        if (deviceName == null) {
                            deviceName = scanResult.getScanRecord().getDeviceName();
                        }
                        List<ParcelUuid> serviceUuids = scanResult.getScanRecord().getServiceUuids();
                        if (serviceUuids != null) {
                            Iterator<ParcelUuid> it = serviceUuids.iterator();
                            while (true) {
                                if (it.hasNext()) {
                                    if (Direct.SERVICE_UUID.equals(it.next().getUuid())) {
                                        z = true;
                                        break;
                                    }
                                } else {
                                    break;
                                }
                            }
                        }
                    }
                    if (z || Direct.isMeshtasticBleName(deviceName)) {
                        String address = Logic.normalizeBleAddress(device.getAddress());
                        synchronized (Direct.this.found) {
                            for (Found found2 : Direct.this.found) {
                                if (found2.address.equals(address)) {
                                    found2.rssi = scanResult.getRssi();
                                    if (deviceName != null && !deviceName.isEmpty()) {
                                        found2.name = deviceName;
                                    }
                                    if (z) {
                                        found2.detail = "";
                                    }
                                    found = found2;
                                }
                            }
                            if (found == null) {
                                found = new Found();
                                found.kind = "ble";
                                found.address = address;
                                if (deviceName == null || deviceName.isEmpty()) {
                                    deviceName = "Meshtastic device";
                                }
                                found.name = deviceName;
                                found.rssi = scanResult.getRssi();
                                Direct.this.found.add(found);
                            }
                            Collections.sort(Direct.this.found, new Comparator() { // from class: com.meshmessenger.app.Direct.AnonymousClass3.1
                                @Override // java.util.Comparator
                                public final int compare(Object obj, Object obj2) {
                                    return Integer.compare(((Found) obj2).rssi, ((Found) obj).rssi);
                                }
                            });
                        }
                        Direct.this.bleDiscoveryStatus = "Found nearby — tap your device to connect.";
                        long jCurrentTimeMillis = System.currentTimeMillis();
                        if (jCurrentTimeMillis - Direct.this.lastFoundNotifyAt > 1000) {
                            Direct.this.lastFoundNotifyAt = jCurrentTimeMillis;
                            Direct.this.notifyListeners();
                        }
                        if (Direct.this.bleAutoConnect && Logic.shouldAutoConnectFound(
                                address != null && address.equals(Direct.this.bleAddress()),
                                Direct.this.latchedConnected(), Direct.this.manualPickSuppress,
                                Direct.this.autoConnectedThisSession)) {
                            Direct.this.bleDiscoveryStatus = "Found your saved device on Bluetooth — connecting…";
                            Direct.this.notifyListeners();
                            Direct.this.chooseBleDevice(address, deviceName, true);
                            Direct.this.autoConnectedThisSession = true;
                        }
                    }
                } catch (Exception e2) {
                }
            }
        }

        @Override // android.bluetooth.le.ScanCallback
        public void onScanFailed(int i) {
            String str;
            if (Direct.this.scanning) {
                Direct.this.scanning = false;
                Direct direct = Direct.this;
                if (i == 2) {
                    str = "Bluetooth scan was refused for scanning too often. Wait a few seconds, then tap Search.";
                } else {
                    str = "Bluetooth scan failed. Check Bluetooth is on and permission is allowed, then try again.";
                }
                direct.bleDiscoveryStatus = str;
                Direct.this.notifyListeners();
            }
        }
    }

    public void lambda$startScan$12(int i) throws InterruptedException {
        try {
            Thread.sleep(30000L);
        } catch (InterruptedException e) {
        }
        if (this.scanning && i == this.scanGen) {
            stopScan();
            if (foundDevices().isEmpty()) {
                this.bleDiscoveryStatus = "No device found. If your device is on Wi-Fi, its Bluetooth is off — use the Wi-Fi tab. If it's on Bluetooth, make sure it's powered, nearby, and not already connected to another phone.";
                notifyListeners();
            } else {
                this.bleDiscoveryStatus = "Found nearby — tap your device to connect. Tap Search to look for more.";
                notifyListeners();
            }
        }
    }

    public void stopScan() {
        ScanCallback scanCallback;
        this.scanning = false;
        this.scanGen++;
        this.bleAutoConnect = false;
        try {
            BluetoothLeScanner bluetoothLeScanner = this.scanner;
            if (bluetoothLeScanner != null && (scanCallback = this.scanCallback) != null) {
                bluetoothLeScanner.stopScan(scanCallback);
            }
        } catch (Exception e) {
        }
        this.scanCallback = null;
    }

    private void closeBle() {
        closeBle(false);
    }

    private void closeBle(boolean waitForDisconnect) {
        ArrayList arrayList;
        WriteCallback writeCallback;
        synchronized (this.bleLock) {
            arrayList = new ArrayList(this.queuedWriteCallbacks.values());
            this.queuedWriteCallbacks.clear();
            this.gattQueue.clear();
            this.gattBusy = false;
            this.drainWanted = false;
            writeCallback = this.pendingBleWrite;
            this.pendingBleWrite = null;
            this.pendingBleGatt = null;
            this.drainRetryCount = 0;
            this.drainRetryScheduled = false;
        }
        // v1.32: wakelock released on BLE teardown.
        releaseBleWakeLock();
        if (writeCallback != null) {
            writeCallback.onDone(false);
        }
        Iterator it = arrayList.iterator();
        while (it.hasNext()) {
            WriteCallback writeCallback2 = (WriteCallback) it.next();
            if (writeCallback2 != null) {
                writeCallback2.onDone(false);
            }
        }
        BluetoothGatt gattToClose = this.gatt;
        this.gatt = null;
        this.toRadioChar = null;
        this.fromRadioChar = null;
        this.fromNumChar = null;
        this.logRadioChar = null;
        if (gattToClose != null) {
            try {
                gattToClose.disconnect();
            } catch (Exception e) {
            }
            if (waitForDisconnect) {
                CountDownLatch latch = this.bleDisconnectLatch;
                if (latch != null) {
                    try {
                        latch.await(5L, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
            try {
                gattToClose.close();
            } catch (Exception e) {
            }
        }
    }

    public void gattEnqueue(Runnable runnable) {
        synchronized (this.bleLock) {
            this.gattQueue.add(runnable);
            if (this.gattBusy) {
                return;
            }
            this.gattBusy = true;
            runNextGattOp();
        }
    }

    private void runNextGattOp() {
        Runnable runnablePoll;
        synchronized (this.bleLock) {
            runnablePoll = this.gattQueue.poll();
            if (runnablePoll == null) {
                this.gattBusy = false;
                this.gattOpStartedAt = 0L;
                return;
            }
            this.gattOpStartedAt = System.currentTimeMillis();
        }
        try {
            runnablePoll.run();
        } catch (Exception e) {
            gattOpDone();
        }
    }

    public void gattOpDone() {
        runNextGattOp();
    }

    boolean gattOpStalled() {
        boolean z;
        synchronized (this.bleLock) {
            z = this.gattBusy && this.gattOpStartedAt > 0 && System.currentTimeMillis() - this.gattOpStartedAt > 10000L;
        }
        return z;
    }

    private boolean bleWrite(final byte[] bArr, final WriteCallback writeCallback) {
        final BluetoothGatt bluetoothGatt = this.gatt;
        final BluetoothGattCharacteristic bluetoothGattCharacteristic = this.toRadioChar;
        if (bluetoothGatt == null || bluetoothGattCharacteristic == null || !this.connected) {
            return false;
        }
        if (!Logic.blePayloadFits(this.bleMtu, bArr.length)) {
            setStatus("That message is too long for this Bluetooth link (MTU " + this.bleMtu + "). Shorten it or use Wi-Fi.");
            return false;
        }
        synchronized (this.bleLock) {
            int backlog = this.gattQueue.size() + (this.pendingBleWrite != null ? 1 : 0);
            if (Logic.bleWriteBacklogFull(backlog)) {
                return false;
            }
        }
        final Object obj = new Object();
        if (writeCallback != null) {
            this.queuedWriteCallbacks.put(obj, writeCallback);
        }
        gattEnqueue(new Runnable() { // from class: com.meshmessenger.app.Direct.14
            @Override // java.lang.Runnable
            public final void run() {
                Direct.this.lambda$bleWrite$13(obj, bluetoothGatt, bluetoothGattCharacteristic, bArr, writeCallback);
            }
        });
        return true;
    }

    public void lambda$bleWrite$13(Object obj, BluetoothGatt bluetoothGatt, BluetoothGattCharacteristic bluetoothGattCharacteristic, byte[] bArr, WriteCallback writeCallback) {
        boolean zWriteCharacteristic;
        this.queuedWriteCallbacks.remove(obj);
        if (bluetoothGatt != this.gatt) {
            // Stale queued write from a previous attempt: never
            // issue it, never advance the current queue for it.
            if (writeCallback != null) {
                writeCallback.onDone(false);
            }
            return;
        }
        // v1.16: record the pending write BEFORE issuing it, so a
        // callback that fires immediately cannot be missed or
        // consume a later write's callback.
        this.pendingBleWrite = writeCallback;
        this.pendingBleGatt = bluetoothGatt;
        try {
            int writeType = Logic.bleWriteType(bluetoothGattCharacteristic.getProperties());
            if (Build.VERSION.SDK_INT >= 33) {
                zWriteCharacteristic = bluetoothGatt.writeCharacteristic(bluetoothGattCharacteristic, bArr, writeType) == 0;
            } else {
                bluetoothGattCharacteristic.setWriteType(writeType);
                bluetoothGattCharacteristic.setValue(bArr);
                zWriteCharacteristic = bluetoothGatt.writeCharacteristic(bluetoothGattCharacteristic);
            }
        } catch (SecurityException e) {
            zWriteCharacteristic = false;
        }
        if (!zWriteCharacteristic) {
            boolean wasPending = this.pendingBleWrite == writeCallback;
            if (wasPending) {
                this.pendingBleWrite = null;
                this.pendingBleGatt = null;
            }
            // Only report failure if closeBle() has not already
            // reported it for this write.
            if (wasPending && writeCallback != null) {
                writeCallback.onDone(false);
            }
            gattOpDone();
            return;
        }
    }

    public void requestDrain() {
        requestDrain(this.bleCurrentAttempt);
    }

    // v1.32 attemptId guard: a drain requested by a previous
    // BLE attempt (heartbeat thread, retry thread, stale
    // callback) must not enqueue against, or clear the drain
    // state of, the current attempt.
    public void requestDrain(final int attemptId) {
        synchronized (this.bleLock) {
            if (attemptId != this.bleCurrentAttempt) {
                return;
            }
            if (this.drainWanted) {
                this.drainAgain = true;
            } else {
                this.drainWanted = true;
                gattEnqueue(new Runnable() {
                    @Override // java.lang.Runnable
                    public final void run() {
                        Direct.this.drainStep(attemptId);
                    }
                });
            }
        }
    }

    public void drainStep(int attemptId) {
        boolean characteristic;
        if (attemptId != this.bleCurrentAttempt) {
            // Stale queued drain: advance the GATT queue past
            // this op, touch nothing of the current attempt.
            gattOpDone();
            return;
        }
        BluetoothGatt bluetoothGatt = this.gatt;
        BluetoothGattCharacteristic bluetoothGattCharacteristic = this.fromRadioChar;
        if (bluetoothGatt == null || bluetoothGattCharacteristic == null) {
            synchronized (this.bleLock) {
                this.drainWanted = false;
            }
            gattOpDone();
            return;
        }
        try {
            characteristic = bluetoothGatt.readCharacteristic(bluetoothGattCharacteristic);
        } catch (SecurityException e) {
            characteristic = false;
        }
        if (!characteristic) {
            synchronized (this.bleLock) {
                this.drainWanted = false;
                this.drainAgain = false;
            }
            gattOpDone();
            // Transient drain failure must not strand whatever
            // is waiting in fromRadio until the next fromNum
            // notify. Retry (uncapped, v1.32) below.
            scheduleDrainRetry(bluetoothGatt, attemptId);
        }
    }

    // v1.32: drain retry is uncapped while the attempt is
    // current (500 ms apart, count reset on a successful
    // read) — at least until setup completes, a capped retry
    // could strand the config/node frames forever. One retry
    // chain at a time; it ends when the attempt ends.
    private void scheduleDrainRetry(final BluetoothGatt gattAtFailure,
                                    final int attemptId) {
        int retryCount;
        synchronized (this.bleLock) {
            if (attemptId != this.bleCurrentAttempt
                    || this.drainRetryScheduled) {
                return;
            }
            this.drainRetryScheduled = true;
            retryCount = ++this.drainRetryCount;
        }
        if (retryCount == 1 || retryCount % 20 == 0) {
            diag("BLE drain retry " + retryCount
                    + " (setupDone=" + this.setupDone + ")");
        }
        Thread thread = new Thread(new Runnable() {
            @Override public void run() {
                sleepQuiet(500L);
                synchronized (Direct.this.bleLock) {
                    Direct.this.drainRetryScheduled = false;
                }
                if (Direct.this.gatt == gattAtFailure
                        && Direct.this.bleCurrentAttempt == attemptId
                        && (Direct.this.connected || !Direct.this.setupDone)) {
                    Direct.this.requestDrain(attemptId);
                }
            }
        }, "ble-drain-retry");
        thread.setDaemon(true);
        thread.start();
    }

    // Official BLE sequence (BleDeviceLocator + bondDeviceBefore-
    // Connect + KableBleConnection + Kable peripheral):
    //   locate (scan 5 s; bonded once, unbonded up to 3x, 1 s apart)
    //   -> bond before connect (30 s, 500 ms poll)
    //   -> connectGatt(autoConnect = no advertisement, LE, PHY 1M,
    //      handler thread); direct failure retries autoConnect
    //      after 1 s; establishment budget 15 s
    //   -> requestMtu(512) awaited, failure fails the connection
    //   -> discoverServices (up to 5 attempts if list empty)
    //   -> CCCD fromNum (+ logRadio if present), priority HIGH
    //      then BALANCED after 30 s
    //   -> onConnect: MeshLink heartbeat/100 ms/want_config
    // Drain: read fromRadio until empty, on fromNum notify,
    // initial trigger, and after every toRadio write.
    private Attempt bleAttempt(int gen, boolean advertisementSeen) {
        return bleAttempt(gen, advertisementSeen, bleAddress(), bleName());
    }
    // v1.32: every BLE attempt starts from a clean slate —
    // no stale transportUpAt/link/setupDone/connected from a
    // previous attempt may leak into this one's stall,
    // heartbeat or ready checks. Heartbeat nonce is kept.
    private void resetBleAttemptState() {
        MeshLink oldLink = this.link;
        if (oldLink != null) {
            this.heartbeatNonce = oldLink.nextNonce();
        }
        this.link = null;
        this.transportUpAt = 0L;
        this.setupDone = false;
        this.connected = false;
        this.initialDrainDone = false;
        this.bleConnectedAt = 0L;
        this.discoverStarted = false;
        this.bleMtu = 0;
        this.lastHeartbeatAt = 0L;
        this.drainRetryCount = 0;
        synchronized (this.bleLock) {
            this.drainRetryScheduled = false;
        }
    }

    private Attempt bleAttempt(int gen, boolean advertisementSeen,
                               String address, String pickedName) {
        address = Logic.normalizeBleAddress(address);
        BluetoothAdapter adapter = adapter();
        if (address.isEmpty()) {
            setStatus("No Bluetooth device picked yet.");
            return Attempt.FAILED;
        }
        if (adapter == null) {
            setStatus("This phone has no Bluetooth.");
            return Attempt.FAILED;
        }
        if (!adapter.isEnabled()) {
            onTransportDown("Bluetooth is off. Turn Bluetooth on, or switch back to Home Assistant.");
            sleepQuiet(5000L);
            return this.running && gen == this.loopGen ? Attempt.FAILED : Attempt.STOPPED;
        }
        String label = pickedName == null || pickedName.isEmpty() ? "Meshtastic device" : pickedName;
        resetBleAttemptState();
        BluetoothDevice device;
        try {
            device = adapter.getRemoteDevice(address);
        } catch (IllegalArgumentException e) {
            setStatus("Saved Bluetooth device address is not valid. Pick the device again.");
            return Attempt.FAILED;
        }
        try {
            boolean bonded = device.getBondState() == BluetoothDevice.BOND_BONDED;
            // Locate: fresh advertisement decides direct vs
            // autoConnect, exactly as the official locator does.
            if (!advertisementSeen) {
                setStatus("Searching for " + label + "…");
                advertisementSeen = locateBleDevice(gen, address, bonded);
                if (!this.running || gen != this.loopGen) {
                    return Attempt.STOPPED;
                }
                bonded = device.getBondState() == BluetoothDevice.BOND_BONDED;
                if (!advertisementSeen && !bonded) {
                    onTransportDown("Couldn't find " + label
                            + " on Bluetooth. Make sure it is powered and nearby.");
                    return Attempt.FAILED;
                }
            }
            // Bond before connect.
            if (!bonded && !bondBleDevice(gen, device, label)) {
                return this.running && gen == this.loopGen
                        ? Attempt.FAILED : Attempt.STOPPED;
            }
            // Connect: max 2 attempts inside a 15 s establishment
            // budget; direct first when seen, autoConnect fallback.
            long establishDeadline = System.currentTimeMillis() + 15000L;
            boolean autoConnect = Logic.bleAutoConnect(advertisementSeen);
            for (int connectTry = 1; connectTry <= 2; connectTry++) {
                Attempt outcome = bleConnectOnce(gen, device, label,
                        autoConnect, establishDeadline);
                if (outcome != Attempt.FAILED || !this.running || gen != this.loopGen) {
                    return outcome;
                }
                if (connectTry == 1 && !autoConnect
                        && System.currentTimeMillis() < establishDeadline) {
                    sleepQuiet(1000L);
                    autoConnect = true;
                    continue;
                }
                return outcome;
            }
            return Attempt.FAILED;
        } catch (SecurityException e) {
            setStatus("Bluetooth permission is not allowed for Mesh Messenger. Allow it in the phone Settings → Apps → Mesh Messenger → Permissions.");
            return Attempt.FAILED;
        }
    }

    // Official locator scan: address filter, default settings,
    // 5 s per scan. Returns true if a fresh advertisement was seen.
    private boolean locateBleDevice(int gen, String address, boolean bonded) {
        address = Logic.normalizeBleAddress(address);
        final String locateAddress = address;
        BluetoothAdapter adapter = adapter();
        if (adapter == null || !hasBlePermission()) {
            return false;
        }
        int scans = Logic.bleLocateScanAttempts(bonded);
        for (int scan = 0; scan < scans; scan++) {
            if (!this.running || gen != this.loopGen) {
                return false;
            }
            if (reserveScanStart() == 0L) {
                return false;
            }
            BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) {
                return false;
            }
            final CountDownLatch seen = new CountDownLatch(1);
            ScanCallback callback = new ScanCallback() {
                @Override public void onScanResult(int type, ScanResult result) {
                    try {
                        if (result.getDevice() != null
                                && locateAddress.equals(Logic.normalizeBleAddress(
                                        result.getDevice().getAddress()))) {
                            seen.countDown();
                        }
                    } catch (Exception e) {
                    }
                }
            };
            boolean started = false;
            try {
                scanner.startScan(
                        java.util.Collections.singletonList(new ScanFilter.Builder()
                                .setDeviceAddress(address).build()),
                        new ScanSettings.Builder().build(), callback);
                started = true;
                seen.await(5L, TimeUnit.SECONDS);
            } catch (SecurityException e) {
                return false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } finally {
                if (started) {
                    try {
                        scanner.stopScan(callback);
                    } catch (Exception e) {
                    }
                }
            }
            if (seen.getCount() == 0) {
                return true;
            }
            if (scan + 1 < scans) {
                sleepQuiet(1000L);
            }
        }
        return false;
    }

    // Official bond wait: 30 s overall, 500 ms poll, createBond
    // false + BONDING is in-progress, NONE after bonding observed
    // is rejection, 1 s grace for a bond we just created.
    private boolean bondBleDevice(int gen, BluetoothDevice device, String label) {
        setStatus("Pairing with " + label + "… enter the PIN it shows if asked.");
        boolean created = false;
        try {
            created = device.createBond();
        } catch (SecurityException e) {
        }
        if (!created && device.getBondState() == BluetoothDevice.BOND_BONDED) {
            return true;
        }
        if (!created && device.getBondState() != BluetoothDevice.BOND_BONDING) {
            // Still give the grace window below a chance: some
            // stacks report NONE briefly after createBond.
            if (device.getBondState() != BluetoothDevice.BOND_NONE) {
                onTransportDown("Pairing with " + label + " did not finish. Make sure it is powered and nearby, enter the PIN it shows, then try again.");
                return false;
            }
        }
        long deadline = System.currentTimeMillis() + 30000L;
        long noneSince = System.currentTimeMillis();
        boolean bondingObserved = device.getBondState() == BluetoothDevice.BOND_BONDING;
        while (this.running && gen == this.loopGen
                && System.currentTimeMillis() < deadline) {
            int state = device.getBondState();
            if (state == BluetoothDevice.BOND_BONDING) {
                bondingObserved = true;
                noneSince = System.currentTimeMillis();
            }
            String outcome = Logic.bleBondOutcome(state, bondingObserved,
                    state == BluetoothDevice.BOND_NONE
                            ? System.currentTimeMillis() - noneSince : 0L);
            if ("bonded".equals(outcome)) {
                return true;
            }
            if ("failed".equals(outcome)) {
                break;
            }
            sleepQuiet(500L);
        }
        if (device.getBondState() == BluetoothDevice.BOND_BONDED) {
            return true;
        }
        if (this.running && gen == this.loopGen) {
            onTransportDown("Pairing with " + label + " did not finish. Make sure it is powered and nearby, enter the PIN it shows, then try again.");
        }
        return false;
    }

    private Attempt bleConnectOnce(int gen, BluetoothDevice device, String label,
                                   boolean autoConnect, long establishDeadline) {
        resetBleAttemptState();
        Object doneLock = new Object();
        boolean[] finished = {false};
        HandlerThread handlerThread = new HandlerThread("mesh-ble");
        handlerThread.start();
        Handler handler = new Handler(handlerThread.getLooper());
        this.bleDisconnectLatch = new CountDownLatch(1);
        final int attemptId = ++this.bleAttemptSeq;
        this.bleCurrentAttempt = attemptId;
        BleCallback callback = new BleCallback(gen, attemptId, doneLock, finished, label);
        try {
            // Kable: connectGatt(context, autoConnect, callback,
            // TRANSPORT_LE, PHY_LE_1M_MASK, handlerThread handler).
            this.gatt = device.connectGatt(this.ctx, autoConnect, callback, 2, 1, handler);
        } catch (IllegalArgumentException e) {
            handlerThread.quitSafely();
            setStatus("Saved Bluetooth device address is not valid. Pick the device again.");
            return Attempt.FAILED;
        }
        if (this.gatt == null) {
            handlerThread.quitSafely();
            onTransportDown("Could not start the Bluetooth connection.");
            return Attempt.FAILED;
        }
        callback.expectedGatt = this.gatt;
        try {
            synchronized (doneLock) {
                while (!finished[0] && this.running && gen == this.loopGen) {
                    long now = System.currentTimeMillis();
                    if (!this.connected && now >= establishDeadline) {
                        break;
                    }
                    try {
                        doneLock.wait(1000L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    if (this.connected) {
                        now = System.currentTimeMillis();
                        if (gattOpStalled()) {
                            onTransportDown("Device stopped answering over Bluetooth. Searching again…");
                            break;
                        }
                        MeshLink meshLink = this.link;
                        if (!this.setupDone && this.transportUpAt > 0) {
                            long lastProgress = meshLink != null
                                    ? meshLink.lastProgressAtMs() : this.transportUpAt;
                            long stageStart = meshLink != null
                                    ? meshLink.stageStartedAtMs() : this.transportUpAt;
                            boolean stage2 = meshLink != null
                                    && meshLink.stage() == MeshLink.Stage.NODES;
                            if (Logic.handshakeStalled(lastProgress, stageStart, now, stage2, false)) {
                                onTransportDown("Device did not finish connecting.");
                                break;
                            }
                        }
                        if (this.setupDone) {
                            if (now - this.lastHeartbeatAt > 30000L
                                    && meshLink != null) {
                                // v1.32: heartbeat timestamp only
                                // on a successful send; a failed
                                // send retries next pass instead
                                // of looking alive for 30 s.
                                boolean sent = meshLink.sendHeartbeat();
                                this.heartbeatNonce = meshLink.nextNonce();
                                if (sent) {
                                    this.lastHeartbeatAt = now;
                                }
                                // Official: drain 200 ms after
                                // heartbeat, attempt-guarded.
                                final int heartbeatAttempt = attemptId;
                                final BluetoothGatt heartbeatGatt = this.gatt;
                                new Thread(new Runnable() {
                                    @Override public void run() {
                                        Direct.this.sleepQuiet(200L);
                                        if (Direct.this.bleCurrentAttempt
                                                == heartbeatAttempt
                                                && Direct.this.gatt
                                                        == heartbeatGatt
                                                && Direct.this.connected) {
                                            Direct.this.requestDrain(
                                                    heartbeatAttempt);
                                        }
                                    }
                                }).start();
                            }
                            if (now - this.lastFromRadioAt > 60000) {
                                onTransportDown("Device went quiet. Searching again…");
                                break;
                            }
                        }
                    }
                }
            }
        } finally {
            boolean wasSetup = this.setupDone;
            if (gen == this.loopGen) {
                closeBle(true);
                this.connected = false;
                this.setupDone = false;
            }
            if (this.bleCurrentAttempt == attemptId) {
                this.bleCurrentAttempt = 0;
            }
            handlerThread.quitSafely();
            if (!this.running || gen != this.loopGen) {
                return Attempt.STOPPED;
            }
            return wasSetup ? Attempt.READY_DROPPED : Attempt.FAILED;
        }
    }

    class BleCallback extends BluetoothGattCallback {
        final Object val$doneLock;
        final boolean[] val$finished;
        final int val$gen;
        final int attemptId;
        final String val$label;
        volatile BluetoothGatt expectedGatt;
        int discoverAttempts = 0;

        BleCallback(int i, int attemptId, Object obj, boolean[] zArr, String str) {
            this.val$gen = i;
            this.attemptId = attemptId;
            this.val$doneLock = obj;
            this.val$finished = zArr;
            this.val$label = str;
        }

        // v1.16: stale = not the current attempt. loopGen alone
        // is shared by every retry in one auto-detect loop, so an
        // old attempt's callback used to pass this check and
        // poison the new attempt (queue, latch, pending write).
        private boolean stale(BluetoothGatt bluetoothGatt) {
            return this.attemptId != Direct.this.bleCurrentAttempt
                    || this.val$gen != Direct.this.loopGen
                    || (this.expectedGatt != null && bluetoothGatt != this.expectedGatt);
        }

        @Override
        public void onConnectionStateChange(BluetoothGatt bluetoothGatt, int status, int newState) {
            if (stale(bluetoothGatt)) {
                return;
            }
            if (newState == 0) {
                CountDownLatch latch = Direct.this.bleDisconnectLatch;
                if (latch != null) {
                    latch.countDown();
                }
            }
            if (newState == 2) {
                if (status != 0) {
                    finish();
                    return;
                }
                try {
                    // Kable: MTU 512 requested before discovery and
                    // awaited; failure fails the connection.
                    if (!bluetoothGatt.requestMtu(Proto.MAX_PACKET)) {
                        finish();
                    }
                } catch (SecurityException e) {
                    finish();
                }
                return;
            }
            if (newState == 0) {
                if (Direct.this.running && this.val$gen == Direct.this.loopGen
                        && Direct.this.connected) {
                    Direct.this.onTransportDown("Device out of range or turned off. Searching again…");
                }
                finish();
            }
        }

        private void discoverOnce(BluetoothGatt bluetoothGatt) {
            if (Direct.this.discoverStarted) {
                return;
            }
            Direct.this.discoverStarted = true;
            try {
                if (!bluetoothGatt.discoverServices()) {
                    finish();
                }
            } catch (SecurityException e) {
                finish();
            }
        }

        private void finish() {
            synchronized (this.val$doneLock) {
                this.val$finished[0] = true;
                this.val$doneLock.notifyAll();
            }
        }

        @Override
        public void onMtuChanged(BluetoothGatt bluetoothGatt, int mtu, int status) {
            if (stale(bluetoothGatt)) {
                return;
            }
            if (status != 0) {
                // Official: MTU failure is a connection failure,
                // no small-MTU fallback.
                finish();
                return;
            }
            Direct.this.bleMtu = mtu;
            discoverOnce(bluetoothGatt);
        }

        @Override
        public void onServicesDiscovered(final BluetoothGatt bluetoothGatt, int status) {
            if (stale(bluetoothGatt)) {
                return;
            }
            if (status != 0) {
                finish();
                return;
            }
            BluetoothGattService service = bluetoothGatt.getService(Direct.SERVICE_UUID);
            if (service == null) {
                // Kable retries discovery up to 5 times when the
                // service list comes back empty.
                this.discoverAttempts++;
                if (bluetoothGatt.getServices().isEmpty() && this.discoverAttempts < 5) {
                    Direct.this.discoverStarted = false;
                    discoverOnce(bluetoothGatt);
                    return;
                }
                Direct.this.setStatus("That device does not offer the Meshtastic Bluetooth service. Pick a Meshtastic device.");
                finish();
                return;
            }
            Direct.this.toRadioChar = service.getCharacteristic(Direct.TORADIO_UUID);
            Direct.this.fromRadioChar = service.getCharacteristic(Direct.FROMRADIO_UUID);
            Direct.this.fromNumChar = service.getCharacteristic(Direct.FROMNUM_UUID);
            Direct.this.logRadioChar = service.getCharacteristic(Direct.LOGRADIO_UUID);
            if (Direct.this.toRadioChar == null || Direct.this.fromRadioChar == null
                    || Direct.this.fromNumChar == null) {
                Direct.this.setStatus("That device is missing the Meshtastic Bluetooth channels. It may need a firmware update.");
                finish();
                return;
            }
            Direct.this.gattEnqueue(new Runnable() {
                @Override public void run() {
                    BleCallback.this.subscribeFromNum(bluetoothGatt);
                }
            });
        }

        // Kable Observation: setCharacteristicNotification first,
        // then CCCD write (value from properties), awaited.
        // Missing CCCD counts as subscribed.
        private boolean subscribe(BluetoothGatt bluetoothGatt,
                                  BluetoothGattCharacteristic characteristic) {
            try {
                if (!bluetoothGatt.setCharacteristicNotification(characteristic, true)) {
                    return false;
                }
                int kind = Logic.bleCccdKind(characteristic.getProperties());
                BluetoothGattDescriptor descriptor =
                        characteristic.getDescriptor(Direct.CCCD_UUID);
                if (kind == 0 || descriptor == null) {
                    return true;
                }
                byte[] value = kind == 1
                        ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        : BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
                if (Build.VERSION.SDK_INT >= 33) {
                    return bluetoothGatt.writeDescriptor(descriptor, value) == 0;
                }
                descriptor.setValue(value);
                return bluetoothGatt.writeDescriptor(descriptor);
            } catch (SecurityException e) {
                return false;
            }
        }

        private void subscribeFromNum(BluetoothGatt bluetoothGatt) {
            if (stale(bluetoothGatt) || Direct.this.fromNumChar == null) {
                Direct.this.gattOpDone();
                return;
            }
            if (!subscribe(bluetoothGatt, Direct.this.fromNumChar)) {
                Direct.this.setStatus("Could not subscribe to the device. If it shows a Bluetooth PIN, pair with it first, then try again.");
                Direct.this.gattOpDone();
                finish();
                // v1.16: return — falling through used to run the
                // success path (onSubscribed) after a failure.
                return;
            }
            // Success completes in onDescriptorWrite; a missing
            // CCCD (subscribe returned true with no write) is
            // handled by the no-descriptor path below.
            if (Direct.this.fromNumChar.getDescriptor(Direct.CCCD_UUID) == null
                    || Logic.bleCccdKind(Direct.this.fromNumChar.getProperties()) == 0) {
                Direct.this.gattOpDone();
                onSubscribed(bluetoothGatt);
            }
        }

        private void onSubscribed(final BluetoothGatt bluetoothGatt) {
            if (stale(bluetoothGatt) || Direct.this.connected) {
                return;
            }
            // v1.32: connected is set inside onTransportUp,
            // after its timestamps — not here before them.
            Direct.this.deviceLabel = this.val$label;
            try {
                // Official: HIGH priority now, BALANCED after 30 s.
                bluetoothGatt.requestConnectionPriority(
                        BluetoothGatt.CONNECTION_PRIORITY_HIGH);
            } catch (Exception e) {
            }
            new Thread(new Runnable() {
                @Override public void run() {
                    Direct.this.sleepQuiet(30000L);
                    try {
                        if (Direct.this.gatt == bluetoothGatt && Direct.this.connected) {
                            bluetoothGatt.requestConnectionPriority(
                                    BluetoothGatt.CONNECTION_PRIORITY_BALANCED);
                        }
                    } catch (Exception e) {
                    }
                }
            }).start();
            // Initial drain trigger + onConnect handshake, as the
            // official profile does; want_config does not wait for
            // an empty drain.
            Direct.this.requestDrain(this.attemptId);
            Direct.this.onTransportUp(this.val$label);
            Direct.this.bleConnectedAt = System.currentTimeMillis();
            Direct.this.acquireBleWakeLock();
            if (Direct.this.logRadioChar != null) {
                Direct.this.gattEnqueue(new Runnable() {
                    @Override public void run() {
                        if (stale(bluetoothGatt) || Direct.this.logRadioChar == null) {
                            Direct.this.gattOpDone();
                            return;
                        }
                        boolean started = subscribe(bluetoothGatt, Direct.this.logRadioChar);
                        boolean noWrite = Direct.this.logRadioChar.getDescriptor(Direct.CCCD_UUID) == null
                                || Logic.bleCccdKind(Direct.this.logRadioChar.getProperties()) == 0;
                        if (!started || noWrite) {
                            Direct.this.gattOpDone();
                        }
                        // else onDescriptorWrite advances the queue once.
                    }
                });
            }
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt bluetoothGatt,
                                      BluetoothGattDescriptor descriptor, int status) {
            if (stale(bluetoothGatt)) {
                return;
            }
            Direct.this.gattOpDone();
            if (status == 0) {
                if (descriptor.getCharacteristic() == Direct.this.fromNumChar) {
                    onSubscribed(bluetoothGatt);
                }
                return;
            }
            if (descriptor.getCharacteristic() == Direct.this.fromNumChar) {
                Direct.this.setStatus("Device refused the Bluetooth subscription. If it shows a pairing PIN, pair with it in the phone Bluetooth settings first.");
                finish();
            }
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt bluetoothGatt,
                                            BluetoothGattCharacteristic characteristic,
                                            byte[] value) {
            if (!stale(bluetoothGatt) && Direct.FROMNUM_UUID.equals(characteristic.getUuid())) {
                Direct.this.requestDrain(this.attemptId);
            }
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt bluetoothGatt,
                                            BluetoothGattCharacteristic characteristic) {
            if (!stale(bluetoothGatt) && Direct.FROMNUM_UUID.equals(characteristic.getUuid())) {
                Direct.this.requestDrain(this.attemptId);
            }
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt bluetoothGatt,
                                         BluetoothGattCharacteristic characteristic,
                                         byte[] value, int status) {
            if (stale(bluetoothGatt)) {
                // Never advance the current attempt's queue for a
                // previous attempt's callback.
                return;
            }
            handleBleRead(bluetoothGatt, value, status);
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt bluetoothGatt,
                                         BluetoothGattCharacteristic characteristic,
                                         int status) {
            if (stale(bluetoothGatt)) {
                return;
            }
            handleBleRead(bluetoothGatt, characteristic.getValue(), status);
        }

        private void handleBleRead(BluetoothGatt bluetoothGatt, byte[] value, int status) {
            if (status != 0) {
                synchronized (Direct.this.bleLock) {
                    Direct.this.drainWanted = false;
                    Direct.this.drainAgain = false;
                }
                Direct.this.gattOpDone();
                if (status == 5 || status == 15) {
                    Direct.this.setStatus("Device wants pairing first. Pair with it in the phone Bluetooth settings (enter the PIN it shows), then reconnect.");
                    finish();
                } else {
                    // v1.16: transient drain error — retry after
                    // 500 ms instead of stranding queued data
                    // until the next fromNum notify.
                    Direct.this.scheduleDrainRetry(bluetoothGatt, this.attemptId);
                }
                return;
            }
            Direct.this.drainRetryCount = 0;
            if (value == null || value.length <= 0) {
                boolean again;
                synchronized (Direct.this.bleLock) {
                    Direct.this.drainWanted = false;
                    again = Direct.this.drainAgain;
                    Direct.this.drainAgain = false;
                }
                Direct.this.initialDrainDone = true;
                Direct.this.gattOpDone();
                if (again) {
                    Direct.this.requestDrain(this.attemptId);
                }
                return;
            }
            Direct.this.gattOpDone();
            try {
                Direct.this.handleFromRadio(value);
            } catch (Exception e) {
            }
            Direct.this.gattEnqueue(new Runnable() {
                @Override public void run() {
                    Direct.this.drainStep(BleCallback.this.attemptId);
                }
            });
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt bluetoothGatt,
                                          BluetoothGattCharacteristic characteristic,
                                          int status) {
            if (stale(bluetoothGatt)) {
                return;
            }
            WriteCallback writeCallback = Direct.this.pendingBleGatt == bluetoothGatt
                    ? Direct.this.pendingBleWrite : null;
            if (writeCallback != null) {
                Direct.this.pendingBleWrite = null;
                Direct.this.pendingBleGatt = null;
            }
            Direct.this.gattOpDone();
            if (writeCallback != null) {
                writeCallback.onDone(status == 0);
            }
            if (status == 5 || status == 15) {
                Direct.this.setStatus("Device wants pairing first. Pair with it in the phone Bluetooth settings (enter the PIN it shows), then reconnect.");
                // v1.32: write error also triggers drain /
                // failure counting, not only success.
                Direct.this.scheduleDrainRetry(bluetoothGatt, this.attemptId);
            } else if (status == 0) {
                Direct.this.requestDrain(this.attemptId);
            } else {
                Direct.this.diag("BLE write error status=" + status);
                Direct.this.scheduleDrainRetry(bluetoothGatt, this.attemptId);
            }
        }
    }

    public void sleepQuiet(long j) {
        try {
            Thread.sleep(j);
        } catch (InterruptedException e) {
        }
    }
}
