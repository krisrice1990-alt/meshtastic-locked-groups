package com.meshmessenger.app;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

// Plain-JVM checks for the pure logic (no Android): conversations, DM
// addressing, username stamp, address parsing, direct auto order.
// Run with tests/run-unit-checks.sh.
public final class UnitChecks {
    private static int passed = 0;

    private static void check(String name, boolean ok) {
        if (!ok) {
            throw new AssertionError("FAILED: " + name);
        }
        passed++;
        System.out.println("ok - " + name);
    }

    private static void hostPort(String name, Logic.HostPort actual, String host, int port) {
        check(name, actual != null && host.equals(actual.host) && actual.port == port);
    }

    public static void main(String[] args) {
        // Conversations (per-person messaging)
        int node = (int) 0xA1B2C3D4L;
        check("node conversation unsigned roundtrip",
                Logic.conversationNode(Logic.nodeConversation(node)) == node
                        && Logic.isNodeConversation(Logic.nodeConversation(node)));
        check("channel conversation roundtrip",
                Logic.conversationChannel(Logic.channelConversation(3), 0) == 3
                        && Logic.isChannelConversation(Logic.channelConversation(3)));
        check("plain channel filing slot7/public + label",
                Logic.conversationForPacket(111, Proto.BROADCAST, 222, 7)
                        .equals("channel:7")
                && Logic.conversationForPacket(111, Proto.BROADCAST, 222, 0)
                        .equals("channel:0")
                && Logic.channelLabel(7).equals("Channel 8 (slot 7)")
                && Logic.channelLabel(0).equals("Channel 1 (slot 0)"));
        check("DM classification",
                Logic.isDirectMessagePacket(42, 42)
                        && !Logic.isDirectMessagePacket(Proto.BROADCAST, 42)
                        && !Logic.isDirectMessagePacket(7, 42)
                        && Logic.isChannelPacket(Proto.BROADCAST));

        // DM encode carries to=node; channel encode broadcasts.
        byte[] dm = Proto.encodeTextPacket(node, 0, 123,
                "Alex: hi".getBytes(StandardCharsets.UTF_8));
        check("DM encode carries to=node num", containsFixed32(dm, node));
        byte[] channel = Proto.encodeTextPacket(0, 124,
                "Alex: hi".getBytes(StandardCharsets.UTF_8));
        check("channel encode broadcasts", containsFixed32(channel, Proto.BROADCAST));

        // Incoming DM packet parse: from=sender, to=us, text payload.
        int me = 0x11223344;
        int sender = 0x55667788;
        byte[] packet = new Proto.Writer()
                .fixed32Field(1, sender)
                .fixed32Field(2, me)
                .varintField(3, 0)
                .messageField(4, new Proto.Writer()
                        .varintField(1, Proto.PORT_TEXT)
                        .bytesField(2, "Dad: hello".getBytes(StandardCharsets.UTF_8))
                        .toBytes())
                .fixed32Field(6, 999)
                .toBytes();
        byte[] fromRadio = new Proto.Writer().messageField(2, packet).toBytes();
        Proto.FromRadio parsed = Proto.parseFromRadio(fromRadio);
        check("incoming DM parse",
                parsed.kind == 2 && parsed.from == sender && parsed.to == me
                        && parsed.portnum == Proto.PORT_TEXT
                        && "Dad: hello".equals(new String(parsed.payload, StandardCharsets.UTF_8))
                        && Logic.isDirectMessagePacket(parsed.to, me));

        // Username stamp + 200-byte limit
        check("username stamp", "Alex: hello".equals(Logic.stampedText("Alex", "hello")));
        check("stamp fits limit", Logic.fitsLimit("Alex", "hello", 200));
        char[] longText = new char[210];
        Arrays.fill(longText, 'x');
        check("stamp counted in limit", !Logic.fitsLimit("Alex", new String(longText), 200));
        check("queue owner by username",
                "user:alex".equals(Logic.queueOwnerForUsername(" Alex "))
                        && "no-username".equals(Logic.queueOwnerForUsername(" ")));

        // Address parsing (HA proxy + direct Wi-Fi share host:port)
        hostPort("bare host default port", Logic.parseHostPort("192.168.1.50", 4403),
                "192.168.1.50", 4403);
        hostPort("host:port", Logic.parseHostPort("192.168.1.50:4404", 4403),
                "192.168.1.50", 4404);
        hostPort("scheme and path stripped",
                Logic.parseHostPort("http://homeassistant.local:8123/lovelace", 4403),
                "homeassistant.local", 8123);
        hostPort("bracketed IPv6 with port", Logic.parseHostPort("[fd00::1]:4403", 4403),
                "fd00::1", 4403);
        check("invalid port rejected", Logic.parseHostPort("192.168.1.50:99999", 4403) == null);
        check("space rejected", Logic.parseHostPort("my host", 4403) == null);
        check("empty rejected", Logic.parseHostPort("  ", 4403) == null);
        check("userinfo rejected", Logic.parseHostPort("user@192.168.1.50", 4403) == null);

        // HA proxy address: web ports become the proxy port
        hostPort("HA bare host -> proxy port", Logic.parseHaProxyAddress("192.168.1.10"),
                "192.168.1.10", 4403);
        hostPort("HA web address -> proxy port",
                Logic.parseHaProxyAddress("http://192.168.1.10:8123"), "192.168.1.10", 4403);
        hostPort("HA custom proxy port kept", Logic.parseHaProxyAddress("192.168.1.10:4405"),
                "192.168.1.10", 4405);
        check("HA host distinct from node host",
                !Logic.parseHaProxyAddress("192.168.1.10").host
                        .equals(Logic.parseHostPort("192.168.1.50", 4403).host));

        // v1.20: ONLY Home Assistant TCP proxy automatic; direct manual.
        check("HA configured gate (typed/answered only)",
                !Logic.haConfigured(false, "192.168.1.10", false)
                        && !Logic.haConfigured(true, "", false)
                        && Logic.haConfigured(true, "192.168.1.10", false)
                        && Logic.haConfigured(false, "192.168.1.10", true));
        check("direct order Wi-Fi preferred over Bluetooth",
                Logic.directAutoOrder(false, false).equals(Arrays.asList("wifi", "ble"))
                        && Logic.directAutoOrder(true, true).equals(Arrays.asList("wifi", "ble")));
        check("saved Bluetooth only: Wi-Fi still preferred",
                Logic.directAutoOrder(false, true).equals(Arrays.asList("wifi", "ble")));
        check("saved Wi-Fi only: Wi-Fi first",
                Logic.directAutoOrder(true, false).equals(Arrays.asList("wifi", "ble")));
        check("HA attempt from auto cycle / switch button / typed connect",
                Logic.haAttemptAllowed("auto-cycle")
                        && Logic.haAttemptAllowed("switch-button")
                        && Logic.haAttemptAllowed("typed-address-connect")
                        && !Logic.haAttemptAllowed("manual-disconnect")
                        && !Logic.haAttemptAllowed(null));
        check("HA auto always due (no cooldown), manual device suppresses",
                Logic.haAutoDue(0L, 100000L, false)
                        && Logic.haAutoDue(100000L, 100001L, false)
                        && Logic.haAutoDue(100000L, 100000L + Logic.HA_AUTO_COOLDOWN_MS, false)
                        && !Logic.haAutoDue(0L, 100000L, true));
        check("drop: auto redetects, manual HA waits, disconnect stays",
                "redetect-auto".equals(Logic.afterDropAction("wifi", false))
                        && "redetect-auto".equals(Logic.afterDropAction("ble", false))
                        && "redetect-auto".equals(Logic.afterDropAction("ha", false))
                        && "wait-for-tap".equals(Logic.afterDropAction("ha", false, true))
                        && "stay-disconnected".equals(Logic.afterDropAction("wifi", true))
                        && "stay-disconnected".equals(Logic.afterDropAction("ha", true, true)));
        long haStart = 100000L;
        check("manual HA attempt total deadline",
                !Logic.haDeadlineExceeded(haStart, haStart + Logic.HA_ATTEMPT_BUDGET_MS - 1)
                        && Logic.haDeadlineExceeded(haStart, haStart + Logic.HA_ATTEMPT_BUDGET_MS)
                        && Logic.haRemainingMs(haStart, haStart + 1000L)
                                == Logic.HA_ATTEMPT_BUDGET_MS - 1000L);
        check("connected status names path plainly",
                Logic.connectedStatus("wifi", "Node1", "").equals("Connected \u2014 Wi-Fi: Node1")
                        && Logic.connectedStatus("ble", "Node1", "").equals("Connected \u2014 Bluetooth: Node1")
                        && Logic.connectedStatus("ha", "Home Assistant", "")
                                .equals("Connected \u2014 Home Assistant: Home Assistant"));
        check("path mode label: TCP proxy automatic only / manual modes",
                Logic.pathModeLabel(false, false).contains("Automatic: Home Assistant TCP proxy only")
                        && Logic.pathModeLabel(false, false).contains("only when you pick a device")
                        && Logic.pathModeLabel(false, true, true).contains("Direct device only")
                        && Logic.pathModeLabel(true, true).contains("Home Assistant only"));
        check("saved retry backoff 2/4/8/16/30s",
                Logic.savedRetryDelayMs(1) == 2000L
                        && Logic.savedRetryDelayMs(2) == 4000L
                        && Logic.savedRetryDelayMs(3) == 8000L
                        && Logic.savedRetryDelayMs(4) == 16000L
                        && Logic.savedRetryDelayMs(9) == 30000L);
        check("meshtastic.local re-resolve after 3 failures, discovery-picked only",
                !Logic.shouldReresolveMeshtasticLocal(2, true)
                        && Logic.shouldReresolveMeshtasticLocal(3, true)
                        && !Logic.shouldReresolveMeshtasticLocal(5, false));
        check("found saved device auto-connects once, not latched/manual listing",
                Logic.shouldAutoConnectFound(true, false, false, false)
                        && !Logic.shouldAutoConnectFound(false, false, false, false)
                        && !Logic.shouldAutoConnectFound(true, true, false, false)
                        && !Logic.shouldAutoConnectFound(true, false, true, false)
                        && !Logic.shouldAutoConnectFound(true, false, false, true));

        // v1.12 official-app protocol checks
        byte[] framed = Proto.frameStream(Proto.encodeWantConfig(69420));
        check("stream framing 0x94 0xc3 + length + want_config 69420",
                (framed[0] & 0xFF) == 0x94 && (framed[1] & 0xFF) == 0xC3
                        && framed.length == 4 + Proto.encodeWantConfig(69420).length
                        && ((framed[2] & 0xFF) << 8 | (framed[3] & 0xFF)) == framed.length - 4);
        check("want_config/nodes ids match official app",
                Proto.encodeWantConfig(69420).length > 0 && Proto.encodeWantConfig(69421).length > 0
                        && !java.util.Arrays.equals(Proto.encodeWantConfig(69420), Proto.encodeWantConfig(69421)));
        check("BLE write type from characteristic properties (official)",
                Logic.bleWriteType(8) == 2 && Logic.bleWriteType(4) == 1 && Logic.bleWriteType(12) == 1);
        check("BLE bond needed unless already bonded (official)",
                Logic.bleBondNeeded(10) && Logic.bleBondNeeded(11) && !Logic.bleBondNeeded(12));
        Proto.StreamFramer framer = new Proto.StreamFramer();
        byte[] noisy = new byte[framed.length + 3];
        noisy[0] = 'x'; noisy[1] = (byte) 0x94; noisy[2] = 'y';
        System.arraycopy(framed, 0, noisy, 3, framed.length);
        check("stream framer resyncs after noise", framer.feed(noisy, 0, noisy.length).size() == 1);
        check("stream framer terminates at exact frame boundary (old loop hung)",
                new Proto.StreamFramer().feed(framed, 0, framed.length).size() == 1);
        check("stream framer terminates on noise-only read",
                new Proto.StreamFramer().feed(new byte[]{1, 2, 3}, 0, 3).isEmpty());
        Proto.StreamFramer split = new Proto.StreamFramer();
        check("stream framer keeps split header/frame across reads",
                split.feed(framed, 0, 3).isEmpty()
                        && split.feed(framed, 3, framed.length - 3).size() == 1);


        // v1.20 cycle: automatic = HA TCP proxy ONLY (never
        // direct Wi-Fi/Bluetooth); manual device session =
        // direct-only cycle, no HA.
        check("automatic cycle is HA TCP proxy only, saved or not",
                Logic.autoCyclePlan(true, false).equals(Arrays.asList("ha"))
                        && Logic.autoCyclePlan(true, true, true).equals(Arrays.asList("ha"))
                        && Logic.autoCyclePlan(false, false).equals(Arrays.asList("ha"))
                        && Logic.autoCyclePlan(false, true, true).equals(Arrays.asList("ha")));
        check("manual device cycle: direct only, no HA",
                Logic.autoCyclePlan(true, true, false).equals(Arrays.asList("wifi-saved", "wifi-rediscover", "ble"))
                        && Logic.autoCyclePlan(false, true, false).equals(Arrays.asList("wifi-rediscover", "ble")));
        check("Wi-Fi failure reasons name stage and host",
                Logic.wifiFailureStatus("a1b2", "192.168.1.50", "connect-timeout")
                        .contains("a1b2 didn't answer on Wi-Fi at 192.168.1.50 (timed out)")
                        && Logic.wifiFailureStatus("a1b2", "192.168.1.50", "refused")
                                .contains("refused the Wi-Fi connection")
                        && Logic.wifiFailureStatus("a1b2", "192.168.1.50", "unknown-host")
                                .contains("address may have changed")
                        && Logic.wifiFailureStatus("a1b2", "192.168.1.50", "no-answer")
                                .contains("sent nothing back")
                        && Logic.wifiFailureStatus("a1b2", "192.168.1.50", "setup-incomplete")
                                .contains("didn't finish setup")
                        && Logic.wifiFailureStatus("a1b2", "192.168.1.50", "closed")
                                .contains("closed the Wi-Fi connection"));
        long wifiStart = 200000L;
        check("Wi-Fi handshake total deadline, setup done exempt",
                !Logic.wifiHandshakeDeadlineExceeded(wifiStart,
                        wifiStart + Logic.WIFI_HANDSHAKE_BUDGET_MS - 1, false)
                        && Logic.wifiHandshakeDeadlineExceeded(wifiStart,
                                wifiStart + Logic.WIFI_HANDSHAKE_BUDGET_MS, false)
                        && !Logic.wifiHandshakeDeadlineExceeded(wifiStart,
                                wifiStart + Logic.WIFI_HANDSHAKE_BUDGET_MS + 60000L, true)
                        && Logic.wifiHandshakeRemainingMs(wifiStart, wifiStart + 5000L)
                                == Logic.WIFI_HANDSHAKE_BUDGET_MS - 5000L);
        check("rediscovery picks same device by id over first found",
                Logic.pickRediscoveredIndex(new String[]{"other", "a1b2-id"},
                        new String[]{"Other", "a1b2"}, new String[]{"192.168.1.60", "192.168.1.99"},
                        "a1b2-id", "a1b2", "192.168.1.50") == 1);
        // v1.32: a saved identity must never settle for a
        // different node (name match / first found no longer
        // overrides a saved id/host).
        check("rediscovery saved identity rejects different node",
                Logic.pickRediscoveredIndex(new String[]{"", ""},
                        new String[]{"Other", "a1b2"}, new String[]{"192.168.1.60", "192.168.1.99"},
                        "", "a1b2", "192.168.1.50") == -1
                        && Logic.pickRediscoveredIndex(new String[]{"x"},
                                new String[]{"Other"}, new String[]{"192.168.1.60"},
                                "a1b2-id", "a1b2", "192.168.1.50") == -1
                        && Logic.pickRediscoveredIndex(new String[0], new String[0], new String[0],
                                "a1b2-id", "a1b2", "192.168.1.50") == -1);
        check("stale host update only for same device at new host",
                Logic.rediscoveredHostMoved("a1b2-id", "a1b2", "192.168.1.50",
                        "a1b2-id", "a1b2", "192.168.1.99")
                        && Logic.rediscoveredHostMoved("", "a1b2", "192.168.1.50",
                                "", "a1b2", "192.168.1.99")
                        && !Logic.rediscoveredHostMoved("a1b2-id", "a1b2", "192.168.1.50",
                                "a1b2-id", "a1b2", "192.168.1.50")
                        && !Logic.rediscoveredHostMoved("a1b2-id", "a1b2", "192.168.1.50",
                                "other-id", "Other", "192.168.1.99"));

        // v1.14 official-sequence checks
        check("BLE autoConnect only without advertisement",
                !Logic.bleAutoConnect(true) && Logic.bleAutoConnect(false));
        check("BLE locate scan plan bonded 1, unbonded 3",
                Logic.bleLocateScanAttempts(true) == 1
                        && Logic.bleLocateScanAttempts(false) == 3);
        check("CCCD kind from properties",
                Logic.bleCccdKind(0x10) == 1 && Logic.bleCccdKind(0x20) == 2
                        && Logic.bleCccdKind(0x30) == 1 && Logic.bleCccdKind(0x08) == 0);
        check("bond outcome official rules",
                "bonded".equals(Logic.bleBondOutcome(12, false, 0))
                        && "failed".equals(Logic.bleBondOutcome(10, true, 0))
                        && "wait".equals(Logic.bleBondOutcome(10, false, 500))
                        && "failed".equals(Logic.bleBondOutcome(10, false, 1000))
                        && "wait".equals(Logic.bleBondOutcome(11, true, 0)));
        check("handshake stall guard 12s progress, stage caps",
                !Logic.handshakeStalled(1000, 1000, 1000 + 11999, false)
                        && Logic.handshakeStalled(1000, 1000, 1000 + 12000, false)
                        && Logic.handshakeStalled(29000, 0, 30000, false)
                        && !Logic.handshakeStalled(59000, 0, 59999, true)
                        && Logic.handshakeStalled(59000, 0, 60000, true));
        check("BLE write backlog cap 4",
                !Logic.bleWriteBacklogFull(3) && Logic.bleWriteBacklogFull(4));
        check("wake bytes are four START1",
                Proto.WAKE_BYTES.length == 4
                        && Proto.WAKE_BYTES[0] == -108 && Proto.WAKE_BYTES[3] == -108);
        // Framer byte machine: wake bytes + noise + split frame +
        // desync re-feed + oversize length resync.
        Proto.StreamFramer framer14 = new Proto.StreamFramer();
        byte[] payload14 = Proto.encodeWantConfig(69420);
        byte[] framed14 = Proto.frameStream(payload14);
        java.util.List<byte[]> out1 = framer14.feed(
                new byte[]{-108, -108, -108, -108, 'l', 'o', 'g', '\n'}, 0, 8);
        check("framer14 absorbs wake bytes and log noise", out1.isEmpty());
        java.util.List<byte[]> out2 = framer14.feed(framed14, 0, 3);
        java.util.List<byte[]> out3 = framer14.feed(framed14, 3, framed14.length - 3);
        check("framer14 split frame delivered whole",
                out2.isEmpty() && out3.size() == 1
                        && java.util.Arrays.equals(out3.get(0), payload14));
        byte[] bad = new byte[]{-108, 0x41, -108, -61, 0x7f, -1};
        java.util.List<byte[]> out4 = framer14.feed(bad, 0, bad.length);
        java.util.List<byte[]> out5 = framer14.feed(framed14, 0, framed14.length);
        check("framer14 resyncs after desync and oversize length",
                out4.isEmpty() && out5.size() == 1);
        // MeshLink stage order with a recording sender (no sleep).
        final java.util.List<byte[]> sent = new java.util.ArrayList();
        final java.util.List<String> linkEvents = new java.util.ArrayList();
        MeshLink link = new MeshLink(
                new MeshLink.Sender() {
                    @Override public boolean send(byte[] toRadio) {
                        sent.add(toRadio);
                        return true;
                    }
                },
                new MeshLink.Sleeper() {
                    @Override public void sleep(long ms) {
                    }
                },
                new MeshLink.Listener() {
                    @Override public void onReady() {
                        linkEvents.add("ready");
                    }

                    @Override public void onNodesComplete() {
                        linkEvents.add("nodes");
                    }

                    @Override public void onRestarting() {
                        linkEvents.add("restarting");
                    }
                }, 2);
        link.start();
        check("MeshLink start sends heartbeat then want_config 69420",
                sent.size() == 2
                        && java.util.Arrays.equals(sent.get(1), Proto.encodeWantConfig(69420)));
        link.handleFrame(new Proto.Writer().varintField(7, 99999).toBytes());
        check("MeshLink ignores wrong-stage config_complete",
                sent.size() == 2 && linkEvents.isEmpty() && !link.isReady());
        link.handleFrame(new Proto.Writer().varintField(7, 69420).toBytes());
        check("MeshLink stage1 complete: ready, heartbeat, want_config 69421",
                link.isReady() && linkEvents.contains("ready") && sent.size() == 4
                        && java.util.Arrays.equals(sent.get(3), Proto.encodeWantConfig(69421)));
        link.handleFrame(new Proto.Writer().varintField(7, 69421).toBytes());
        check("MeshLink complete after stage2",
                link.isComplete() && linkEvents.contains("nodes"));

        // v1.16 queueStatus parse (FromRadio field 11)
        byte[] queueFrame = new Proto.Writer().messageField(11,
                new Proto.Writer().varintField(1, 0).varintField(2, 3)
                        .varintField(3, 16).varintField(4, 424242).toBytes()).toBytes();
        Proto.FromRadio queueParsed = Proto.parseFromRadio(queueFrame);
        check("queueStatus parsed res/free/maxlen/packet id",
                queueParsed.kind == 11 && queueParsed.queueRes == 0
                        && queueParsed.queueFree == 3 && queueParsed.queueMaxLen == 16
                        && queueParsed.queuePacketId == 424242);
        byte[] queueReject = new Proto.Writer().messageField(11,
                new Proto.Writer().varintField(1, 0xFFFFFFFFL).varintField(2, 0)
                        .varintField(4, 777).toBytes()).toBytes();
        Proto.FromRadio rejectParsed = Proto.parseFromRadio(queueReject);
        check("queueStatus rejection res != 0 with packet id",
                rejectParsed.kind == 11 && rejectParsed.queueRes != 0
                        && rejectParsed.queueFree == 0 && rejectParsed.queuePacketId == 777);

        // v1.16 HA failure reasons by stage + budget
        check("HA budget covers slow proxy handshake, connect capped",
                Logic.HA_ATTEMPT_BUDGET_MS >= 30000L
                        && Logic.HA_CONNECT_TIMEOUT_MS <= 8000L);
        check("HA failure reasons name stage and host",
                Logic.haFailureStatus("192.168.1.10", 4403, "refused")
                        .contains("refused the connection")
                && Logic.haFailureStatus("192.168.1.10", 4403, "refused")
                        .contains("Enable TCP Proxy")
                && Logic.haFailureStatus("homeassistant.local", 4403, "unknown-host")
                        .contains("Can't find Home Assistant")
                && Logic.haFailureStatus("192.168.1.10", 4403, "connect-timeout")
                        .contains("didn't answer")
                && Logic.haFailureStatus("192.168.1.10", 4403, "no-answer")
                        .contains("radio sent nothing back")
                && Logic.haFailureStatus("192.168.1.10", 4403, "setup-incomplete")
                        .contains("setup didn't finish")
                && Logic.haFailureStatus("", 4403, "not-found")
                        .contains("Couldn't find Home Assistant"));

        // v1.17 HA candidate plan: saved first, discovery after a
        // stale saved address, deduped; subnet scan capped at /24.
        java.util.List<Logic.HostPort> plan = new java.util.ArrayList();
        check("HA plan saved then discovery deduped",
                Logic.addHaCandidate(plan, "192.168.1.50", 4403)
                && Logic.addHaCandidate(plan, "192.168.1.60", 4403)
                && !Logic.addHaCandidate(plan, "192.168.1.60", 4403)
                && Logic.addHaCandidate(plan, "homeassistant.local", 4403)
                && !Logic.addHaCandidate(plan, "HOMEASSISTANT.LOCAL", 4403)
                && !Logic.addHaCandidate(plan, "", 4403)
                && plan.size() == 3
                && "192.168.1.50".equals(plan.get(0).host)
                && "192.168.1.60".equals(plan.get(1).host));
        java.util.List<String> scan24 = Logic.subnetScanHosts("192.168.1.20", 24);
        check("subnet scan /24 excludes phone/network/broadcast",
                scan24.size() == 253 && scan24.contains("192.168.1.50")
                && !scan24.contains("192.168.1.20")
                && !scan24.contains("192.168.1.0")
                && !scan24.contains("192.168.1.255"));
        check("subnet scan wider network capped at phone /24",
                Logic.subnetScanHosts("10.0.5.20", 16).size() == 253
                && Logic.subnetScanHosts("10.0.5.20", 16).contains("10.0.5.114")
                && !Logic.subnetScanHosts("10.0.5.20", 16).contains("10.0.6.1"));
        check("subnet scan narrower subnet and bad address",
                Logic.subnetScanHosts("192.168.1.20", 28).size() == 13
                && Logic.subnetScanHosts("not-an-ip", 24).isEmpty()
                && Logic.subnetScanHosts("fd00::1", 64).isEmpty()
                && Logic.parseIpv4("192.168.1.50") > 0
                && Logic.parseIpv4("192.168.1.999") < 0);

        // v1.16 send pacing
        check("send pacing spaces bursts, wider when queue nearly full",
                Logic.sendPacingDelayMs(0, 1000, -1) == 0L
                        && Logic.sendPacingDelayMs(1000, 1000, -1) == 350L
                        && Logic.sendPacingDelayMs(1000, 1400, -1) == 0L
                        && Logic.sendPacingDelayMs(1000, 1000, 1) == 1000L
                        && Logic.sendPacingDelayMs(1000, 1000, 0) == 2000L);

        // v1.16 MeshLink: failed want_config is pending + reported,
        // retry sends it; onReady only after 69421 attempted.
        final java.util.List<byte[]> sent16 = new java.util.ArrayList();
        final java.util.List<String> events16 = new java.util.ArrayList();
        final boolean[] failNextWantConfig = {true};
        MeshLink link16 = new MeshLink(
                new MeshLink.Sender() {
                    @Override public boolean send(byte[] toRadio) {
                        boolean isWantConfig = java.util.Arrays.equals(toRadio,
                                Proto.encodeWantConfig(69420))
                                || java.util.Arrays.equals(toRadio,
                                Proto.encodeWantConfig(69421));
                        if (isWantConfig && failNextWantConfig[0]) {
                            failNextWantConfig[0] = false;
                            return false;
                        }
                        sent16.add(toRadio);
                        return true;
                    }
                },
                new MeshLink.Sleeper() {
                    @Override public void sleep(long ms) {
                    }
                },
                new MeshLink.Listener() {
                    @Override public void onReady() {
                        events16.add("ready sent=" + sent16.size());
                    }
                    @Override public void onNodesComplete() {
                        events16.add("nodes");
                    }
                    @Override public void onRestarting() {
                        events16.add("restarting");
                    }
                    @Override public void onSendFailed(int wantConfigId) {
                        events16.add("sendFailed " + wantConfigId);
                    }
                }, 2);
        link16.start();
        check("MeshLink failed want_config 69420 pending and reported",
                link16.pendingWantConfig() == 69420
                        && events16.contains("sendFailed 69420"));
        check("MeshLink retryPendingSend sends pending want_config",
                link16.retryPendingSend() && link16.pendingWantConfig() == 0
                        && java.util.Arrays.equals(sent16.get(sent16.size() - 1),
                                Proto.encodeWantConfig(69420)));
        failNextWantConfig[0] = true;
        link16.handleFrame(new Proto.Writer().varintField(7, 69420).toBytes());
        check("MeshLink stage2 send failure pending, ready after attempt",
                link16.pendingWantConfig() == 69421
                        && events16.contains("sendFailed 69421")
                        && events16.toString().contains("ready"));
        check("MeshLink stage2 retry sends 69421, complete follows",
                link16.retryPendingSend() && link16.pendingWantConfig() == 0);
        link16.handleFrame(new Proto.Writer().varintField(7, 69421).toBytes());
        check("MeshLink complete after retried stage2", link16.isComplete());

        // v1.19 step log + fast silent-proxy candidate failure
        check("step log keeps last lines only",
                Logic.lastLines(java.util.Arrays.asList("a", "b", "c"), 2).equals("b\nc")
                && Logic.lastLines(java.util.Collections.<String>emptyList(), 8).isEmpty());
        check("HA silent proxy fails candidate fast, frames keep budget",
                Logic.HA_NO_FRAME_MS <= 8000L && Logic.HA_CONNECT_TIMEOUT_MS <= 4000L
                && Logic.HA_ATTEMPT_BUDGET_MS >= 30000L);

        // v1.21 LAN connect: IP literal bytes, no DNS
        byte[] ipb = Logic.ipv4Bytes("192.168.1.51");
        check("ipv4Bytes literal, no DNS",
                (ipb[0] & 0xFF) == 192 && (ipb[1] & 0xFF) == 168
                && ipb[2] == 1 && ipb[3] == 51);

        // v1.22 separate chats like integration: filing + node DB parse
        check("separate chat filing channel/dm/self-echo/other",
                Logic.conversationForPacket(sender, Proto.BROADCAST, me, 2).equals("channel:2")
                && Logic.conversationForPacket(sender, me, me, 0)
                        .equals(Logic.nodeConversation(sender))
                && Logic.conversationForPacket(me, sender, me, 0)
                        .equals(Logic.nodeConversation(sender))
                && Logic.conversationForPacket(me, Proto.BROADCAST, me, 1).equals("channel:1")
                && Logic.conversationForPacket(sender, 12345, me, 0).isEmpty());
        byte[] nodeInfo = new Proto.Writer().messageField(4,
                new Proto.Writer().varintField(1, sender & 0xFFFFFFFFL)
                        .messageField(2, new Proto.Writer()
                                .bytesField(1, "!55667788".getBytes(StandardCharsets.UTF_8))
                                .bytesField(2, "Dad".getBytes(StandardCharsets.UTF_8))
                                .bytesField(3, "DAD".getBytes(StandardCharsets.UTF_8))
                                .bytesField(8, new byte[32]).toBytes())
                        .fixed32Field(5, 1700000000)
                        .varintField(7, 1).varintField(9, 2).varintField(10, 1)
                        .toBytes()).toBytes();
        Proto.FromRadio nodeParsed = Proto.parseFromRadio(nodeInfo);
        check("nodeInfo parse name/id/key/lastHeard/channel/hops/favorite",
                nodeParsed.kind == 4 && nodeParsed.nodeNum == sender
                && "Dad".equals(nodeParsed.nodeLongName)
                && "DAD".equals(nodeParsed.nodeShortName)
                && "!55667788".equals(nodeParsed.nodeUserId)
                && nodeParsed.nodeHasPublicKey
                && nodeParsed.nodeLastHeard == 1700000000L
                && nodeParsed.nodeChannel == 1 && nodeParsed.nodeHopsAway == 2
                && nodeParsed.nodeFavorite);
        byte[] nameless = new Proto.Writer().messageField(4,
                new Proto.Writer().varintField(1, 0x99AABBCCL).toBytes()).toBytes();
        Proto.FromRadio namelessParsed = Proto.parseFromRadio(nameless);
        check("nameless nodeInfo still a node (separate chat by !hex)",
                namelessParsed.kind == 4 && namelessParsed.nodeNum == (int) 0x99AABBCCL
                && namelessParsed.nodeLongName.isEmpty()
                && "!99aabbcc".equals(Proto.nodeIdHex(namelessParsed.nodeNum)));

        // v1.24 node map: position/telemetry parse + mercator math
        int latI = (int) Math.round(49.1828d * 1.0e7d);
        int lonI = (int) Math.round(-57.4154d * 1.0e7d);
        byte[] posMsg = new Proto.Writer().fixed32Field(1, latI)
                .fixed32Field(2, lonI).varintField(3, 27)
                .fixed32Field(7, 1700000100).toBytes();
        byte[] metricsMsg = new Proto.Writer().varintField(1, 87)
                .fixed32Field(2, Float.floatToIntBits(4.01f)).toBytes();
        byte[] nodeMapInfo = new Proto.Writer().messageField(4,
                new Proto.Writer().varintField(1, sender & 0xFFFFFFFFL)
                        .messageField(3, posMsg)
                        .fixed32Field(4, Float.floatToIntBits(6.5f))
                        .fixed32Field(5, 1700000200)
                        .messageField(6, metricsMsg)
                        .varintField(9, 1).toBytes()).toBytes();
        Proto.FromRadio mapParsed = Proto.parseFromRadio(nodeMapInfo);
        check("nodeInfo position/snr/battery parse for map",
                mapParsed.nodeHasPosition
                && Math.abs(mapParsed.nodeLatitude - 49.1828d) < 1.0e-6d
                && Math.abs(mapParsed.nodeLongitude - -57.4154d) < 1.0e-6d
                && mapParsed.nodeAltitude == 27 && mapParsed.nodeHasAltitude
                && mapParsed.nodePositionTime == 1700000100L
                && Math.abs(mapParsed.nodeSnr - 6.5f) < 0.01f
                && mapParsed.nodeBatteryLevel == 87
                && Math.abs(mapParsed.nodeVoltage - 4.01f) < 0.01f);
        byte[] livePos = new Proto.Writer().messageField(2,
                new Proto.Writer().fixed32Field(1, sender)
                        .fixed32Field(2, Proto.BROADCAST)
                        .messageField(4, new Proto.Writer()
                                .varintField(1, Proto.PORT_POSITION)
                                .bytesField(2, posMsg).toBytes())
                        .toBytes()).toBytes();
        Proto.FromRadio liveParsed = Proto.parseFromRadio(livePos);
        check("live position packet parse moves marker",
                liveParsed.portnum == Proto.PORT_POSITION
                && liveParsed.from == sender && liveParsed.nodeHasPosition);
        byte[] liveTel = new Proto.Writer().messageField(2,
                new Proto.Writer().fixed32Field(1, sender)
                        .fixed32Field(2, Proto.BROADCAST)
                        .messageField(4, new Proto.Writer()
                                .varintField(1, Proto.PORT_TELEMETRY)
                                .bytesField(2, new Proto.Writer()
                                        .messageField(2, metricsMsg).toBytes())
                                .toBytes())
                        .toBytes()).toBytes();
        check("live telemetry packet parse battery",
                Proto.parseFromRadio(liveTel).nodeBatteryLevel == 87);
        byte[] noFix = new Proto.Writer().messageField(4,
                new Proto.Writer().varintField(1, sender & 0xFFFFFFFFL)
                        .messageField(3, new Proto.Writer()
                                .fixed32Field(1, 0).fixed32Field(2, 0).toBytes())
                        .toBytes()).toBytes();
        check("0,0 position is no-fix, not plotted",
                !Proto.parseFromRadio(noFix).nodeHasPosition
                && !Logic.validPosition(0.0d, 0.0d)
                && Logic.validPosition(49.1828d, -57.4154d));
        check("mercator roundtrip + tile + zoom clamp",
                Math.abs(Logic.longitudeAtWorldX(Logic.worldX(-57.4154d, 13), 13)
                        - -57.4154d) < 1.0e-6d
                && Math.abs(Logic.latitudeAtWorldY(Logic.worldY(49.1828d, 13), 13)
                        - 49.1828d) < 1.0e-6d
                && Logic.tileX(-57.4154d, 11) >= 0
                && Logic.tileY(49.1828d, 11) >= 0
                && Logic.clampZoom(1) == 3 && Logic.clampZoom(99) == 18);
        check("ago label last heard",
                "just now".equals(Logic.agoLabel(1000L, 1030L))
                && "5 min ago".equals(Logic.agoLabel(1000L, 1300L))
                && "2 h ago".equals(Logic.agoLabel(1000L, 8200L))
                && "unknown".equals(Logic.agoLabel(0L, 8200L)));

        check("conversation list search/preview/time",
                Logic.matchesSearch("", "Everyone")
                && Logic.matchesSearch("dad", "Dad", "!55667788")
                && Logic.matchesSearch("5566", "Dad", "!55667788")
                && !Logic.matchesSearch("cabin", "Dad", "!55667788")
                && "You: hi".equals(Logic.conversationPreview("Me", "hi", true, ""))
                && "Dad: hello".equals(Logic.conversationPreview("Dad", "hello", false, ""))
                && "fallback".equals(Logic.conversationPreview("", "", false, "fallback"))
                && Logic.listTimeLabel(1700000000L, 1700003600L,
                        java.util.TimeZone.getTimeZone("UTC")).contains(":")
                && "Nov 14".equals(Logic.listTimeLabel(1700000000L,
                        1700000000L + 30L * 86400L,
                        java.util.TimeZone.getTimeZone("UTC"))));

        // ---- v1.32 direct Wi-Fi/BLE audit fixes ----
        check("rediscovery id match required when both ids known",
                Logic.pickRediscoveredIndex(new String[]{"other-id"},
                        new String[]{"a1b2"}, new String[]{"192.168.1.50"},
                        "a1b2-id", "a1b2", "192.168.1.50") == -1
                        && Logic.pickRediscoveredIndex(
                                new String[]{"other-id", "a1b2-id"},
                                new String[]{"Other", "a1b2"},
                                new String[]{"192.168.1.50", "192.168.1.99"},
                                "a1b2-id", "a1b2", "192.168.1.50") == 1);
        check("rediscovery exact host when candidate id unknown",
                Logic.pickRediscoveredIndex(new String[]{"", "other-id"},
                        new String[]{"a1b2", "Other"},
                        new String[]{"192.168.1.50", "192.168.1.60"},
                        "a1b2-id", "a1b2", "192.168.1.50") == 0
                        && Logic.pickRediscoveredIndex(new String[]{""},
                                new String[]{"a1b2"},
                                new String[]{"192.168.1.99"},
                                "a1b2-id", "a1b2", "192.168.1.50") == -1);
        check("rediscovery exact host only with saved host",
                Logic.pickRediscoveredIndex(new String[]{"x", "y"},
                        new String[]{"Other", "a1b2"},
                        new String[]{"192.168.1.60", "192.168.1.50"},
                        "", "a1b2", "192.168.1.50") == 1
                        && Logic.pickRediscoveredIndex(new String[]{"y"},
                                new String[]{"a1b2"},
                                new String[]{"192.168.1.99"},
                                "", "a1b2", "192.168.1.50") == -1);
        check("rediscovery first only with no saved identity",
                Logic.pickRediscoveredIndex(new String[]{"x", "y"},
                        new String[]{"Other", "a1b2"},
                        new String[]{"192.168.1.60", "192.168.1.99"},
                        "", "", "") == 0
                        && Logic.pickRediscoveredIndex(new String[]{"x"},
                                new String[]{"a1b2"},
                                new String[]{"192.168.1.60"},
                                null, null, null) == 0);
        check("rediscovery name-only identity exact name",
                Logic.pickRediscoveredIndex(new String[]{"", ""},
                        new String[]{"Other", "a1b2"},
                        new String[]{"192.168.1.60", "192.168.1.99"},
                        "", "a1b2", "") == 1
                        && Logic.pickRediscoveredIndex(new String[]{""},
                                new String[]{"Other"},
                                new String[]{"192.168.1.60"},
                                "", "a1b2", "") == -1);
        boolean frame512ok = Proto.frameStream(new byte[512]).length == 516;
        boolean frame513rejected = false;
        try {
            Proto.frameStream(new byte[513]);
        } catch (IllegalArgumentException e) {
            frame513rejected = true;
        }
        boolean frameNullRejected = false;
        try {
            Proto.frameStream(null);
        } catch (IllegalArgumentException e) {
            frameNullRejected = true;
        }
        check("frameStream accepts 512 rejects over 512",
                frame512ok && frame513rejected && frameNullRejected);
        check("handshake progress only accepted stage frames",
                MeshLink.isAcceptedStageFrame(3, 0, false, MeshLink.Stage.CONFIG)
                && MeshLink.isAcceptedStageFrame(5, 0, false, MeshLink.Stage.CONFIG)
                && MeshLink.isAcceptedStageFrame(10, 0, false, MeshLink.Stage.CONFIG)
                && MeshLink.isAcceptedStageFrame(13, 0, false, MeshLink.Stage.CONFIG)
                && MeshLink.isAcceptedStageFrame(7, 69420, false, MeshLink.Stage.CONFIG)
                && !MeshLink.isAcceptedStageFrame(7, 69421, false, MeshLink.Stage.CONFIG)
                && !MeshLink.isAcceptedStageFrame(2, 0, false, MeshLink.Stage.CONFIG)
                && !MeshLink.isAcceptedStageFrame(11, 0, false, MeshLink.Stage.CONFIG)
                && !MeshLink.isAcceptedStageFrame(4, 0, false, MeshLink.Stage.CONFIG)
                && MeshLink.isAcceptedStageFrame(4, 0, false, MeshLink.Stage.NODES)
                && MeshLink.isAcceptedStageFrame(7, 69421, false, MeshLink.Stage.NODES)
                && !MeshLink.isAcceptedStageFrame(7, 69420, false, MeshLink.Stage.NODES)
                && !MeshLink.isAcceptedStageFrame(2, 0, false, MeshLink.Stage.NODES)
                && MeshLink.isAcceptedStageFrame(8, 0, true, MeshLink.Stage.NODES)
                && !MeshLink.isAcceptedStageFrame(8, 0, false, MeshLink.Stage.NODES)
                && !MeshLink.isAcceptedStageFrame(3, 0, false, MeshLink.Stage.IDLE)
                && !MeshLink.isAcceptedStageFrame(3, 0, false, MeshLink.Stage.COMPLETE));
        // Live MeshLink: mesh packet + wrong complete do not
        // move lastProgress; an accepted stage frame does.
        final java.util.List<byte[]> sent32 = new java.util.ArrayList();
        MeshLink link32 = new MeshLink(
                new MeshLink.Sender() {
                    @Override public boolean send(byte[] toRadio) {
                        sent32.add(toRadio);
                        return true;
                    }
                },
                new MeshLink.Sleeper() {
                    @Override public void sleep(long ms) {
                    }
                },
                new MeshLink.Listener() {
                    @Override public void onReady() {
                    }
                    @Override public void onNodesComplete() {
                    }
                    @Override public void onRestarting() {
                    }
                }, 2);
        link32.start();
        long progressAtStart = link32.lastProgressAtMs();
        link32.handleFrame(new Proto.Writer().messageField(2,
                new Proto.Writer().fixed32Field(1, 123).toBytes()).toBytes());
        link32.handleFrame(new Proto.Writer().varintField(7, 99999).toBytes());
        check("mesh packet/wrong complete are not handshake progress",
                link32.lastProgressAtMs() == progressAtStart
                        && link32.stage() == MeshLink.Stage.CONFIG);
        try {
            Thread.sleep(5L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        link32.handleFrame(new Proto.Writer().messageField(3,
                new Proto.Writer().varintField(1, 0x11223344L).toBytes()).toBytes());
        check("accepted stage frame is handshake progress",
                link32.lastProgressAtMs() > progressAtStart);
        check("BLE address normalized uppercase",
                "AA:BB:CC:DD:EE:FF".equals(
                        Logic.normalizeBleAddress(" aa:bb:cc:dd:ee:ff "))
                        && "".equals(Logic.normalizeBleAddress(null))
                        && "".equals(Logic.normalizeBleAddress("  ")));



        // ---- v1.26 emergency block ----
        check("emergency prefix exact sort and strip",
                "emergency".equals(Logic.classifyPlainKind(
                        "EMERGENCY: bridge out"))
                && "bridge out".equals(Logic.emergencyDisplayText(
                        "EMERGENCY: bridge out"))
                && "public".equals(Logic.classifyPlainKind("hello"))
                && "hello".equals(Logic.emergencyDisplayText("hello")));
        check("emergency prefix case-insensitive like integration",
                Logic.isEmergencyText("emergency: flood")
                && "flood".equals(Logic.emergencyDisplayText(
                        "emergency: flood"))
                && Logic.isEmergencyText("Emergency: flood"));
        check("emergency needs prefix at start with space",
                !Logic.isEmergencyText("EMERGENCY:bridge")
                && !Logic.isEmergencyText("Name: EMERGENCY: bridge")
                && !Logic.isEmergencyText(" EMERGENCY: bridge")
                && !Logic.isEmergencyText(null));
        check("emergency filing public channel only, no duplicate",
                Logic.EMERGENCY_CONVERSATION.equals(
                        Logic.conversationForPlainPacket(
                                "channel:0", "EMERGENCY: fire", true))
                && "channel:1".equals(Logic.conversationForPlainPacket(
                        "channel:1", "EMERGENCY: fire", false))
                && Logic.nodeConversation(sender).equals(
                        Logic.conversationForPlainPacket(
                                Logic.nodeConversation(sender),
                                "EMERGENCY: fire", true))
                && "channel:0".equals(Logic.conversationForPlainPacket(
                        "channel:0", "plain hello", true)));
        check("emergency wire prefix first, name after, no double prefix",
                "EMERGENCY: Alex: bridge out".equals(
                        Logic.emergencyWireText("Alex", "bridge out"))
                && "EMERGENCY: Alex: bridge out".equals(
                        Logic.emergencyWireText("Alex",
                                "EMERGENCY: bridge out"))
                && "EMERGENCY: bridge out".equals(
                        Logic.emergencyWireText("", "bridge out")));
        check("emergency verified only on evidence",
                "Verified".equals(Logic.emergencyVerifiedLabel(true))
                && "Unverified".equals(Logic.emergencyVerifiedLabel(false)));

        // ---- v1.26 location attach ----
        check("location format compact plain coordinates",
                "[loc:49.182800,-57.415400]".equals(
                        Logic.formatLocation(49.1828d, -57.4154d))
                && Logic.formatLocation(0.0d, 0.0d).isEmpty()
                && Logic.formatLocation(91.0d, 0.0d).isEmpty()
                && Logic.formatLocation(Double.NaN, 0.0d).isEmpty());
        double[] parsedLoc = Logic.parseLocation(
                "meet here [loc:49.182800,-57.415400] please");
        check("location parse roundtrip",
                parsedLoc != null
                && Math.abs(parsedLoc[0] - 49.1828d) < 1.0e-9d
                && Math.abs(parsedLoc[1] + 57.4154d) < 1.0e-9d
                && Logic.parseLocation("no location") == null);
        check("location parse rejects bad coordinates",
                Logic.parseLocation("[loc:999,999]") == null
                && Logic.parseLocation("[loc:abc,def]") == null
                && Logic.parseLocation("[loc:49.1]") == null
                && Logic.parseLocation(null) == null);
        String withLoc = Logic.appendLocationWithinLimit(
                "help", 49.1828d, -57.4154d, 114);
        check("location appended within locked 114 limit",
                "help [loc:49.182800,-57.415400]".equals(withLoc)
                && Logic.utf8Bytes(withLoc) <= 114);
        StringBuilder longLocText = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            longLocText.append('x');
        }
        check("location over locked limit refused, nothing attached",
                Logic.appendLocationWithinLimit(
                        longLocText.toString(), 49.1828d, -57.4154d,
                        114) == null
                && Logic.appendLocationWithinLimit(
                        "help", 0.0d, 0.0d, 114) == null);
        check("location byte limit counts utf8 bytes",
                Logic.appendLocationWithinLimit(
                        "éééééééééééééééééééééééééééééééééééééééééééééééééééé",
                        49.1828d, -57.4154d, 114) == null);
        check("location attach permission logic, never automatic",
                "request-permission".equals(
                        Logic.locationAttachAction(false, true))
                && "request-permission".equals(
                        Logic.locationAttachAction(false, false))
                && "no-fix".equals(Logic.locationAttachAction(true, false))
                && "attach".equals(Logic.locationAttachAction(true, true)));

        // Quick emoji row insert + caps.
        check("emoji row common set",
                Logic.QUICK_EMOJIS.length >= 16
                && "😀".equals(Logic.QUICK_EMOJIS[0]));
        check("emoji inserts at cursor",
                "hi 😀there".equals(Logic.insertEmojiWithinLimit(
                        "hi there", 3, 3, "😀", 200)));
        check("emoji replaces selection",
                "hi 👍".equals(Logic.insertEmojiWithinLimit(
                        "hi you", 3, 6, "👍", 608)));
        StringBuilder nearPlain = new StringBuilder();
        for (int i = 0; i < 197; i++) {
            nearPlain.append('x');
        }
        check("emoji cap 200 plain counts utf8",
                Logic.insertEmojiWithinLimit(
                        nearPlain.toString(), 197, 197, "😀", 200) == null
                && Logic.insertEmojiWithinLimit(
                        nearPlain.toString(), 197, 197, "x", 200) != null);
        StringBuilder nearLocked = new StringBuilder();
        for (int i = 0; i < 605; i++) {
            nearLocked.append('x');
        }
        check("emoji cap 608 locked counts utf8",
                Logic.insertEmojiWithinLimit(
                        nearLocked.toString(), 605, 605, "😀", 608) == null
                && Logic.insertEmojiWithinLimit(
                        nearLocked.substring(0, 604), 604, 604,
                        "😀", 608) != null);
        // Location precision choices round before sending.
        check("location approximate rounds to about 1 km",
                "[loc:49.18,-57.42]".equals(Logic.formatLocation(
                        49.182806d, -57.415366d,
                        Logic.LOCATION_APPROXIMATE)));
        check("location area rounds to about 11 km",
                "[loc:49.2,-57.4]".equals(Logic.formatLocation(
                        49.182806d, -57.415366d, Logic.LOCATION_AREA)));
        check("location append honours precision choice",
                "here [loc:49.18,-57.42]".equals(
                        Logic.appendLocationWithinLimit(
                                "here", 49.182806d, -57.415366d, 200,
                                Logic.LOCATION_APPROXIMATE))
                && Logic.parseLocation("[loc:49.18,-57.42]") != null);

        // Emoji shortcodes: wire short form, screen expanded.
        check("shortcode expand known and alias",
                "hi 😀 😂 ❤️ 👍 🔥 ❄️".equals(
                        Logic.expandEmojiShortcodes(
                                "hi :smile: :laugh: :heart: "
                                        + ":thumbsup: :fire: :snow:"))
                && "😂 👍 🎉".equals(Logic.expandEmojiShortcodes(
                        ":joy: :+1: :tada:")));
        check("shortcode unknown stays, escape literal",
                ":unknown: stays".equals(Logic.expandEmojiShortcodes(
                        ":unknown: stays"))
                && "literal :smile:".equals(
                        Logic.expandEmojiShortcodes(
                                "literal \\:smile:")));
        check("shortcode encode round trip",
                "hi :smile: :heart: :rain: :warning:".equals(
                        Logic.encodeEmojiShortcodes("hi 😀 ❤️ 🌧️ ⚠️"))
                && ":smile: \\:heart: :unknown:".equals(
                        Logic.encodeEmojiShortcodes(
                                ":smile: \\:heart: :unknown:"))
                && "meet :home: :car:".equals(
                        Logic.encodeEmojiShortcodes(
                                Logic.expandEmojiShortcodes(
                                        "meet :home: :car:"))));
        check("picker inserts shortcode within cap",
                ":smile:".equals(Logic.shortcodeForEmoji("😀"))
                && Logic.insertEmojiWithinLimit(
                        nearPlain.toString(), 197, 197,
                        Logic.shortcodeForEmoji("😀"), 200) == null
                && "hi :smile:".equals(Logic.insertEmojiWithinLimit(
                        "hi ", 3, 3, Logic.shortcodeForEmoji("😀"),
                        608)));

        // Reactions + quotes.
        String ref = Logic.messageRef("channel:0", 0xA1B2C3D4,
                1700000000L);
        check("message ref valid", Logic.validMessageRef(ref)
                && !Logic.validMessageRef("bad ref!")
                && !Logic.validMessageRef(""));
        check("reaction encode forms agree",
                ("[rx:" + ref + ":thumbsup]").equals(
                        Logic.reactionText(ref, "👍"))
                && Logic.reactionText(ref, ":thumbsup:").equals(
                        Logic.reactionText(ref, "thumbsup"))
                && Logic.reactionText(ref, "🦄") == null
                && Logic.reactionText("bad ref", "👍") == null);
        Logic.Reaction rx = Logic.parseReaction(
                Logic.reactionText(ref, "❤️"));
        check("reaction parse + display",
                rx != null && rx.ref.equals(ref)
                && "heart".equals(rx.code) && "❤️".equals(rx.emoji)
                && "Bob reacted ❤️".equals(
                        Logic.reactionDisplayText("Bob",
                                Logic.reactionText(ref, "❤️")))
                && Logic.parseReaction("just words") == null
                && Logic.parseReaction("[rx:" + ref + ":nope]") == null);
        check("reaction clear + summary",
                Logic.parseReaction(Logic.reactionText(ref, ""))
                        .cleared
                && "👍×2 ❤️".equals(Logic.summarizeReactions(
                        Arrays.asList(
                                Logic.reactionText(ref, "👍"),
                                Logic.reactionText(ref, "👍"),
                                Logic.reactionText(ref, "❤️"),
                                Logic.reactionText(ref, ""),
                                Logic.reactionText("other:1:2", "🔥")),
                        ref)));
        String quote = Logic.quoteText(ref, "bridge: out ] now",
                "copy that :thumbsup:", 200);
        Logic.Quote parsedQuote = Logic.parseQuote(quote);
        check("quote roundtrip with colon ref + bracket snippet",
                parsedQuote != null && parsedQuote.ref.equals(ref)
                && "bridge: out ] now".equals(parsedQuote.snippet)
                && "copy that :thumbsup:".equals(parsedQuote.body)
                && Logic.quoteDisplayText(quote).contains("👍")
                && Logic.quoteDisplayText(quote)
                        .contains("bridge: out ] now"));
        StringBuilder longSnippet = new StringBuilder();
        for (int i = 0; i < 80; i++) {
            longSnippet.append('s');
        }
        String shrunk = Logic.quoteText(ref, longSnippet.toString(),
                "short body", 60);
        check("quote snippet shrinks, body never truncates",
                shrunk != null && Logic.utf8Bytes(shrunk) <= 60
                && Logic.parseQuote(shrunk).body.equals("short body")
                && Logic.quoteText(ref, "x", longSnippet.toString(),
                        40) == null
                && Logic.parseQuote("[q:" + ref + "] ") == null);
        check("display text one call",
                "hi 😀".equals(Logic.displayTextForMessage("hi :smile:"))
                && Logic.displayTextForMessage(
                        Logic.reactionText(ref, "🔥"))
                        .equals("reacted 🔥"));

        // Local mute set.
        java.util.Set<String> muted = Logic.parseMuteSet(
                "Bob, node:123 ,bob,,channel:0");
        check("mute serialize sorted deduped",
                "bob,channel:0,node:123".equals(
                        Logic.serializeMuteSet(muted))
                && Logic.normalizeMuteKey("  Alice   Smith ")
                        .equals("alice smith")
                && Logic.normalizeMuteKey("a,b").isEmpty());
        check("mute toggle + any-key match",
                Logic.withMuteToggled(muted, "Carol")
                        .contains("carol")
                && !Logic.withMuteToggled(muted, "bob")
                        .contains("bob")
                && muted.contains("bob")
                && Logic.isMuted(muted, "nobody", "BOB")
                && !Logic.isMuted(muted, "nobody"));
        check("mute filter keeps order + keyless",
                Logic.filterUnmuted(
                        Arrays.asList("Bob", "Carol", null, "bob"),
                        muted, name -> name)
                        .equals(Arrays.asList("Carol")));

        // QR invite / bundle text.
        String inviteQr = Logic.qrInviteText("invite-code-123");
        String[] qrError = {""};
        Logic.QrText parsedQr = Logic.parseQrText(inviteQr, qrError);
        check("qr invite roundtrip",
                inviteQr.startsWith("MLGQR1:invite:")
                && parsedQr != null
                && "invite".equals(parsedQr.kind)
                && "invite-code-123".equals(parsedQr.payload)
                && qrError[0].isEmpty()
                && Logic.isQrText(inviteQr));
        String bundleJson = "{\"format\":\"mlg2-provisioning\"}";
        Logic.QrText parsedBundleQr = Logic.parseQrText(
                Logic.qrBundleText(bundleJson));
        check("qr bundle roundtrip",
                parsedBundleQr != null
                && "bundle".equals(parsedBundleQr.kind)
                && bundleJson.equals(parsedBundleQr.payload));
        String tamperedQr = inviteQr.substring(0,
                inviteQr.length() - 1)
                + (inviteQr.endsWith("0") ? "1" : "0");
        check("qr checksum catches tamper",
                Logic.parseQrText(tamperedQr, qrError) == null
                && !qrError[0].isEmpty()
                && Logic.parseQrText("MLGQR1:other:abc:12345678")
                        == null
                && Logic.qrText("invite", "") == null
                && Logic.qrText("nope", "x") == null);
        StringBuilder bigPayload = new StringBuilder();
        for (int i = 0; i < Logic.QR_MAX_PAYLOAD_BYTES + 1; i++) {
            bigPayload.append('x');
        }
        check("qr payload cap",
                Logic.qrInviteText(bigPayload.toString()) == null);

        // SOS text.
        String sos = Logic.sosText("Kris", "truck stuck",
                49.182806d, -57.415366d, Logic.LOCATION_APPROXIMATE,
                1700000000L, "sos1");
        Logic.Sos parsedSos = Logic.parseSos(sos);
        check("sos build + parse",
                sos.startsWith("SOS: Kris: truck stuck")
                && parsedSos != null
                && "Kris".equals(parsedSos.name)
                && "truck stuck".equals(parsedSos.body)
                && parsedSos.hasLocation
                && Math.abs(parsedSos.lat - 49.18d) < 0.001d
                && "sos1".equals(parsedSos.id)
                && parsedSos.epochSeconds == 1700000000L
                && Logic.sosDisplayText(sos).contains("🆘")
                && Logic.sosDisplayText(sos).contains("Kris"));
        check("sos no fix no location, cap honoured",
                !Logic.parseSos(Logic.sosText("Kris", "help",
                        0, 0, Logic.LOCATION_EXACT, 0, ""))
                        .hasLocation
                && Logic.sosTextWithinLimit("Kris", "help",
                        49.18d, -57.42d, Logic.LOCATION_EXACT,
                        1700000000L, "sos1", 200) != null
                && Logic.sosTextWithinLimit("Kris", "help",
                        49.18d, -57.42d, Logic.LOCATION_EXACT,
                        1700000000L, "sos1", 20) == null
                && Logic.parseSos("EMERGENCY: hi") == null
                && !Logic.isSosText("sos help"));

        // Safety timer state.
        Logic.SafetyTimer timer = new Logic.SafetyTimer();
        long t0 = 1700000000000L;
        check("safety timer rejects bad durations",
                !timer.start(t0, 30000L)
                && !timer.start(t0, Logic.SAFETY_MAX_MS + 1)
                && "off".equals(timer.state(t0))
                && !timer.checkIn(t0));
        check("safety timer running due-soon overdue",
                timer.start(t0, 2L * 3600000L)
                && "running".equals(timer.state(t0))
                && timer.remainingMs(t0) == 2L * 3600000L
                && "due-soon".equals(timer.state(
                        t0 + 2L * 3600000L - 240000L))
                && "overdue".equals(timer.state(
                        t0 + 2L * 3600000L))
                && timer.label(t0).contains("2 h"));
        check("safety timer alerts once, check-in resets",
                timer.markAlertedIfOverdue(t0 + 2L * 3600000L)
                && !timer.markAlertedIfOverdue(
                        t0 + 2L * 3600000L + 60000L)
                && timer.checkIn(t0 + 2L * 3600000L)
                && "running".equals(
                        timer.state(t0 + 2L * 3600000L)));
        Logic.SafetyTimer restored = Logic.parseSafetyTimer(
                timer.serialize());
        check("safety timer serialize roundtrip",
                restored.isActive()
                && restored.deadlineMs() == timer.deadlineMs()
                && restored.durationMs() == timer.durationMs()
                && !Logic.parseSafetyTimer("garbage").isActive()
                && !Logic.parseSafetyTimer("").isActive());
        timer.cancel();
        check("safety timer cancel",
                !timer.isActive() && timer.serialize().isEmpty());

        // Offline map tile list math.
        long tileCount = Logic.offlineTileCount(
                49.18d, -57.42d, 12, 12, 5.0d);
        java.util.List<Logic.Tile> tiles = Logic.offlineTiles(
                49.18d, -57.42d, 12, 12, 5.0d);
        Logic.Tile centre = new Logic.Tile(12,
                Logic.tileX(-57.42d, 12), Logic.tileY(49.18d, 12));
        check("offline tiles count matches list, centre included",
                tileCount > 0 && tiles != null
                && tiles.size() == tileCount
                && tiles.contains(centre));
        check("offline tiles zoom range adds up",
                Logic.offlineTileCount(49.18d, -57.42d, 10, 12, 5.0d)
                        == Logic.offlineTileCount(
                                49.18d, -57.42d, 10, 10, 5.0d)
                        + Logic.offlineTileCount(
                                49.18d, -57.42d, 11, 11, 5.0d)
                        + tileCount
                && Logic.offlineTileCount(49.18d, -57.42d, 12, 10,
                        5.0d) == Logic.offlineTileCount(
                                49.18d, -57.42d, 10, 12, 5.0d));
        check("offline tiles radius + count caps refuse",
                Logic.offlineTileCount(49.18d, -57.42d, 12, 12,
                        Logic.MAX_OFFLINE_RADIUS_KM + 1) == -1
                && Logic.offlineTiles(49.18d, -57.42d, 12, 12,
                        101.0d) == null
                && Logic.offlineTiles(49.18d, -57.42d, 12, 12,
                        5.0d, 2) == null
                && Logic.offlineTileCount(91.0d, 0, 12, 12, 5.0d)
                        == -1
                && Logic.offlineTileCount(49.18d, -57.42d, 12, 12,
                        0) == -1);
        java.util.List<Logic.Tile> wrapped = Logic.offlineTiles(
                49.18d, 179.95d, 10, 10, 20.0d, 5000);
        boolean wraps = false;
        if (wrapped != null) {
            for (Logic.Tile tile : wrapped) {
                if (tile.x == 0 || tile.x == (1 << 10) - 1) {
                    wraps = true;
                }
            }
        }
        check("offline tiles cross antimeridian",
                wrapped != null && wraps
                && wrapped.size() == Logic.offlineTileCount(
                        49.18d, 179.95d, 10, 10, 20.0d));
        check("tile url + byte estimate labels",
                ("https://tiles.example/12/" + centre.x + "/"
                        + centre.y + ".png").equals(Logic.tileUrl(
                                "https://tiles.example/{z}/{x}/{y}.png",
                                centre))
                && Logic.tileUrl("https://x/{z}/{x}.png", centre)
                        == null
                && Logic.estimateOfflineBytes(100, 15000) == 1500000L
                && "1.4 MB".equals(Logic.formatByteSize(1500000L))
                && "512 B".equals(Logic.formatByteSize(512)));

        // Catch-up merge dedupe (generic).
        check("catch-up merge dedupes by key, order kept",
                Logic.mergeCatchUp(
                        Arrays.asList("a:1", "b:2"),
                        Arrays.asList("b:2", "c:3", "c:3", "d:4"),
                        line -> line)
                        .equals(Arrays.asList(
                                "a:1", "b:2", "c:3", "d:4"))
                && Logic.mergeCatchUp(
                        Arrays.asList("x"), Arrays.asList("y", "y"),
                        line -> null).size() == 3);

        // Signed receipt verify (JDK signs in the test only; the
        // app verifies with Mlg1's pure-Java Ed25519).
        try {
            java.security.KeyPair pair = java.security.KeyPairGenerator
                    .getInstance("Ed25519").generateKeyPair();
            byte[] encodedPub = pair.getPublic().getEncoded();
            byte[] rawPub = Arrays.copyOfRange(encodedPub,
                    encodedPub.length - 32, encodedPub.length);
            java.security.Signature signer =
                    java.security.Signature.getInstance("Ed25519");
            signer.initSign(pair.getPrivate());
            signer.update(Logic.receiptSignedBody(
                    ref, "delivered", 1700000000L));
            String receipt = Logic.buildReceiptText(
                    ref, "delivered", 1700000000L, signer.sign());
            Logic.Receipt verified = Logic.verifyReceipt(
                    receipt, rawPub);
            check("receipt verify with server key",
                    receipt != null
                    && receipt.startsWith("MLGRC1:")
                    && verified != null
                    && verified.ref.equals(ref)
                    && "delivered".equals(verified.status)
                    && "Delivered ✓ verified".equals(
                            Logic.receiptLabel(verified, true)));
            check("receipt tamper + wrong key rejected",
                    Logic.verifyReceipt(receipt.replace(
                            "delivered", "read"), rawPub) == null
                    && Logic.verifyReceipt(receipt,
                            new byte[32]) == null
                    && Logic.parseReceipt(receipt) != null
                    && Logic.parseReceipt("MLGRC1:x:bogus:1:abc")
                            == null
                    && Logic.buildReceiptText(ref, "bogus",
                            1700000000L, new byte[64]) == null);
        } catch (java.security.GeneralSecurityException e) {
            throw new AssertionError("receipt test signing: " + e);
        }

        check("repeat block + sos cooldown kept",
                Logic.REPEAT_BLOCK_MS == 30000L
                && Logic.SOS_COOLDOWN_MS == 60000L
                && Logic.sosDue(0, 1000)
                && !Logic.sosDue(1000, 30000)
                && Logic.sosDue(1000, 61000)
                && Logic.sosWaitMs(1000, 31000) == 30000L
                && Logic.sosWaitMs(1000, 99999) == 0L);

        // QR encoder matrix basics (byte mode, EC M, mask 0).
        String inviteText = Logic.qrInviteText("Alice_1");
        boolean[][] qr = QrEncoder.encode(inviteText);
        int qrSize = qr == null ? 0 : qr.length;
        check("qr invite encodes at a sane version",
                qr != null && qrSize >= 21 && (qrSize - 17) % 4 == 0
                && QrEncoder.versionFor(
                        inviteText.getBytes(
                                java.nio.charset.StandardCharsets.UTF_8)
                                .length) == (qrSize - 17) / 4);
        check("qr finder + timing + dark module",
                qr[0][0] && qr[0][6] && qr[6][0] && qr[6][6]
                && !qr[1][1] && qr[3][3]
                && qr[0][qrSize - 1] && qr[qrSize - 1][0]
                && qr[6][8] && !qr[6][9] && qr[8][6]
                && qr[qrSize - 8][8]);
        int format = 0;
        for (int i = 0; i <= 5; i++) {
            if (qr[8][i]) format |= 1 << i;
        }
        if (qr[8][7]) format |= 1 << 6;
        if (qr[8][8]) format |= 1 << 7;
        if (qr[7][8]) format |= 1 << 8;
        for (int i = 9; i < 15; i++) {
            if (qr[14 - i][8]) format |= 1 << i;
        }
        check("qr format bits say EC M mask 0",
                format == 0x5412);
        // First data bits zigzag from the bottom-right corner,
        // unmasked (mask 0 flips even row+col): mode 0100 then
        // the 8-bit byte length.
        int firstBits = 0;
        int[][] firstCells = {{qrSize - 1, qrSize - 1},
                {qrSize - 1, qrSize - 2}, {qrSize - 2, qrSize - 1},
                {qrSize - 2, qrSize - 2}, {qrSize - 3, qrSize - 1},
                {qrSize - 3, qrSize - 2}, {qrSize - 4, qrSize - 1},
                {qrSize - 4, qrSize - 2}, {qrSize - 5, qrSize - 1},
                {qrSize - 5, qrSize - 2}, {qrSize - 6, qrSize - 1},
                {qrSize - 6, qrSize - 2}};
        for (int[] cell : firstCells) {
            boolean dark = qr[cell[0]][cell[1]];
            if ((cell[0] + cell[1]) % 2 == 0) {
                dark = !dark;
            }
            firstBits = (firstBits << 1) | (dark ? 1 : 0);
        }
        check("qr data starts byte mode + length",
                (firstBits >> 8) == 0x4
                && (firstBits & 0xff) == inviteText.getBytes(
                        java.nio.charset.StandardCharsets.UTF_8)
                        .length);
        check("qr capacity cap is honest",
                QrEncoder.maxPayloadBytes() == 213
                && QrEncoder.encode("x".repeat(213)) != null
                && QrEncoder.encode("x".repeat(214)) == null
                && QrEncoder.encode("") == null
                && QrEncoder.encode(null) == null
                && !java.util.Arrays.deepEquals(
                        QrEncoder.encode("Alice_1"),
                        QrEncoder.encode("Bob_22")));
        System.out.println("ALL " + passed + " UNIT CHECKS PASSED");
    }

    private static boolean containsFixed32(byte[] bytes, int value) {
        for (int i = 0; i + 3 < bytes.length; i++) {
            int v = (bytes[i] & 0xFF) | ((bytes[i + 1] & 0xFF) << 8)
                    | ((bytes[i + 2] & 0xFF) << 16) | (bytes[i + 3] << 24);
            if (v == value) {
                return true;
            }
        }
        return false;
    }
}
