package com.meshmessenger.app;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/* loaded from: classes.dex */
public final class Logic {
    private Logic() {
    }

    public static int utf8Bytes(String str) {
        if (str == null) {
            return 0;
        }
        return str.getBytes(StandardCharsets.UTF_8).length;
    }

    // Quick emoji row: common ones, one tap inserts at the cursor.
    // Emoji are multi-byte UTF-8, so insertion is cap-aware: the
    // caller passes the composer byte cap (200 plain incl. name
    // stamp handled by caller limit, 608 locked/private).
    public static final String[] QUICK_EMOJIS = {
            "😀", "😂", "🙂", "😢", "😮", "👍", "👎", "❤️",
            "🔥", "🎉", "🙏", "👋", "✅", "❌", "⚠️", "📍",
            "🏠", "🚗", "🛷", "🐟", "🦌", "🌧️", "❄️", "☀️"};

    // Emoji shortcodes: wire/history carry the short form
    // (:smile:), screens expand it back to the emoji. Same map
    // in the integration (emoji_shortcodes.py). Unknown codes
    // stay text; \:smile: is a literal :smile: on screen.
    public static final String[][] EMOJI_SHORTCODES = {
            {"smile", "😀"}, {"laugh", "😂"}, {"slight", "🙂"},
            {"cry", "😢"}, {"wow", "😮"}, {"thumbsup", "👍"},
            {"thumbsdown", "👎"}, {"heart", "❤️"}, {"fire", "🔥"},
            {"party", "🎉"}, {"pray", "🙏"}, {"wave", "👋"},
            {"check", "✅"}, {"cross", "❌"}, {"warning", "⚠️"},
            {"pin", "📍"}, {"home", "🏠"}, {"car", "🚗"},
            {"sled", "🛷"}, {"fish", "🐟"}, {"deer", "🦌"},
            {"rain", "🌧️"}, {"snow", "❄️"}, {"sun", "☀️"},
            // Aliases people already know; encode uses canonical.
            {"joy", "😂"}, {"+1", "👍"}, {"-1", "👎"},
            {"tada", "🎉"}, {"snowflake", "❄️"}};

    public static String emojiForShortcode(String name) {
        if (name == null) {
            return null;
        }
        String key = name.toLowerCase(Locale.ROOT);
        for (String[] pair : EMOJI_SHORTCODES) {
            if (pair[0].equals(key)) {
                return pair[1];
            }
        }
        return null;
    }

    public static String shortcodeForEmoji(String emoji) {
        for (String[] pair : EMOJI_SHORTCODES) {
            if (pair[1].equals(emoji)) {
                return ":" + pair[0] + ":";
            }
        }
        return null;
    }

    // Screen form: :smile: -> emoji, \:smile: -> literal :smile:,
    // :unknown: stays exactly as typed.
    public static String expandEmojiShortcodes(String text) {
        if (text == null || text.indexOf(':') < 0) {
            return text == null ? "" : text;
        }
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < text.length()) {
            if (text.charAt(i) == '\\' && i + 1 < text.length()
                    && text.charAt(i + 1) == ':') {
                int end = text.indexOf(':', i + 2);
                if (end > i + 2 && emojiForShortcode(
                        text.substring(i + 2, end)) != null) {
                    out.append(text, i + 1, end + 1);
                    i = end + 1;
                    continue;
                }
            }
            if (text.charAt(i) == ':') {
                int end = text.indexOf(':', i + 1);
                if (end > i + 1) {
                    String emoji = emojiForShortcode(
                            text.substring(i + 1, end));
                    if (emoji != null) {
                        out.append(emoji);
                        i = end + 1;
                        continue;
                    }
                }
            }
            out.append(text.charAt(i));
            i++;
        }
        return out.toString();
    }

    // Wire form: known emoji -> :shortcode:. Escaped shortcodes
    // and unknown codes pass through untouched.
    public static String encodeEmojiShortcodes(String text) {
        if (text == null || text.isEmpty()) {
            return text == null ? "" : text;
        }
        String out = text;
        // Longest emoji first so ❤️/🌧️/⚠️ win over their base.
        String[][] sorted = EMOJI_SHORTCODES.clone();
        java.util.Arrays.sort(sorted,
                (a, b) -> b[1].length() - a[1].length());
        java.util.Set<String> done = new java.util.HashSet<>();
        for (String[] pair : sorted) {
            if (done.add(pair[1])) {
                out = out.replace(pair[1], ":" + pair[0] + ":");
            }
        }
        return out;
    }

    // Text with emoji inserted replacing [start,end), or null when
    // the result would pass maxBytes (UTF-8). Null = insert
    // nothing, say so plainly; never silently truncate.
    public static String insertEmojiWithinLimit(String text, int start,
                                                int end, String emoji,
                                                int maxBytes) {
        if (emoji == null || emoji.isEmpty() || maxBytes <= 0) {
            return null;
        }
        String base = text == null ? "" : text;
        int from = Math.max(0, Math.min(start, base.length()));
        int to = Math.max(from, Math.min(end, base.length()));
        String joined = base.substring(0, from) + emoji
                + base.substring(to);
        return utf8Bytes(joined) <= maxBytes ? joined : null;
    }

    public static String stampedText(String str, String str2) {
        String strTrim = str2 == null ? "" : str2.trim();
        if (str == null || str.trim().isEmpty()) {
            return strTrim;
        }
        return str.trim() + ": " + strTrim;
    }

    public static int stampedBytes(String str, String str2) {
        return utf8Bytes(stampedText(str, str2));
    }

    public static boolean fitsLimit(String str, String str2, int i) {
        String strTrim = str2 == null ? "" : str2.trim();
        return !strTrim.isEmpty() && stampedBytes(str, strTrim) <= i;
    }

    public static String shortName(String str) {
        if (str == null) {
            return "";
        }
        String[] strArrSplit = str.trim().split("\\s+");
        if (strArrSplit.length == 0 || strArrSplit[0].isEmpty()) {
            return "";
        }
        return strArrSplit.length < 2 ? strArrSplit[0] : strArrSplit[0] + " " + strArrSplit[strArrSplit.length - 1].charAt(0) + ".";
    }

    public static String spokenText(String str, String str2, String str3, String str4, boolean z) {
        String strTrim = str == null ? "" : str.trim();
        String strTrim2 = str3 != null ? str3.trim() : "";
        if (str2 != null && !str2.trim().isEmpty() && !str2.trim().equals(strTrim) && strTrim.endsWith(str2.trim())) {
            String strTrim3 = str2.trim();
            return strTrim2.isEmpty() ? strTrim3 : strTrim2 + ": " + strTrim3;
        }
        String[] strArr = {str4, strTrim2, shortName(strTrim2)};
        for (int i = 0; i < 3; i++) {
            String str5 = strArr[i];
            if (str5 != null && !str5.trim().isEmpty() && strTrim.startsWith(str5.trim() + ": ")) {
                String strTrim4 = strTrim.substring(str5.trim().length() + 2).trim();
                if (strTrim2.isEmpty()) {
                    strTrim2 = str5.trim();
                }
                return strTrim2 + ": " + strTrim4;
            }
        }
        return ((z && looksNameStamped(strTrim)) || strTrim2.isEmpty()) ? strTrim : strTrim2 + ": " + strTrim;
    }

    static boolean looksNameStamped(String str) {
        int iIndexOf = str.indexOf(": ");
        if (iIndexOf <= 0 || iIndexOf > 32) {
            return false;
        }
        String strSubstring = str.substring(0, iIndexOf);
        if (strSubstring.contains("!") || strSubstring.contains("?") || strSubstring.contains(",") || strSubstring.contains("#") || strSubstring.contains("@")) {
            return false;
        }
        String[] strArrSplit = strSubstring.split("\\s+");
        if (strArrSplit.length > 3) {
            return false;
        }
        for (String str2 : strArrSplit) {
            if (str2.isEmpty() || !Character.isLetter(str2.charAt(0))) {
                return false;
            }
        }
        return true;
    }

    public static long nextBackoff(long j, long j2) {
        return j <= 0 ? Math.min(2000L, j2) : Math.min(j * 2, j2);
    }

    public static boolean isChannelPacket(int i) {
        return i == -1;
    }

    // v1.7 per-person messaging: a conversation is "channel:<index>" for the
    // group channel or "node:<unsigned node num>" for one person, matching the
    // Meshtastic integration chat API (chat.py channel_conversation /
    // node_conversation).
    public static String channelConversation(int i) {
        return "channel:" + i;
    }

    // Plain channel label: slot 7 is the eighth channel, shown
    // "Channel 8 (slot 7)" so people counting channels 1-8 and
    // people reading slot numbers 0-7 mean the same channel.
    public static String channelLabel(int slot) {
        return "Channel " + (slot + 1) + " (slot " + slot + ")";
    }

    public static String nodeConversation(int i) {
        return "node:" + Integer.toUnsignedString(i);
    }

    public static boolean isNodeConversation(String str) {
        return str != null && str.startsWith("node:");
    }

    public static boolean isChannelConversation(String str) {
        return str != null && str.startsWith("channel:");
    }

    public static int conversationChannel(String str, int fallback) {
        if (isChannelConversation(str)) {
            try {
                return Integer.parseInt(str.substring("channel:".length()));
            } catch (Exception e) {
                return fallback;
            }
        }
        return fallback;
    }

    public static int conversationNode(String str) {
        if (isNodeConversation(str)) {
            try {
                return (int) Long.parseLong(str.substring("node:".length()));
            } catch (Exception e) {
                return 0;
            }
        }
        return 0;
    }

    // A direct packet is a DM for us only when addressed to our own node num
    // (and we know it); broadcast is the channel; anything else is not ours.
    public static boolean isDirectMessagePacket(int to, int myNodeNum) {
        return myNodeNum != 0 && to == myNodeNum;
    }

    // Separate chats like the integration Mesh Chat: every channel
    // is channel:<index>, every node is node:<num>. Filing for a
    // text packet, whoever sent it: broadcast -> that channel;
    // addressed to us -> sender's chat; sent by us (e.g. from HA
    // Mesh Chat, echoed through the proxy) -> recipient's chat;
    // anything else is not ours ("").
    public static String conversationForPacket(int from, int to, int myNodeNum, int channel) {
        if (isChannelPacket(to)) {
            return channelConversation(channel);
        }
        if (isDirectMessagePacket(to, myNodeNum)) {
            return nodeConversation(from);
        }
        if (myNodeNum != 0 && from == myNodeNum && to != 0) {
            return nodeConversation(to);
        }
        return "";
    }

    public static String sendFailureStatus(boolean z) {
        return z ? "unknown" : "failed";
    }

    public static boolean blePayloadFits(int i, int i2) {
        return i <= 0 || i2 <= i + (-3);
    }

    // Official Meshtastic app (v2.8.5, KableMeshtasticRadioProfile):
    // toRadio write type comes from the characteristic properties —
    // WITHOUT_RESPONSE only if PROPERTY_WRITE_NO_RESPONSE (4) is
    // advertised, else WITH_RESPONSE. We always forced no-response.
    public static int bleWriteType(int properties) {
        return (properties & 4) != 0 ? 1 : 2; // 1=NO_RESPONSE, 2=DEFAULT (v1.15 fix: was inverted)
    }

    // Official app bonds before connecting (bondDeviceBeforeConnect);
    // Meshtastic BLE characteristics require bonding/PIN on most
    // firmware. Bond only when not already bonded (state 12).
    public static boolean bleBondNeeded(int bondState) {
        return bondState != 12;
    }

    // Official BLE connect (KableBleConnection): autoConnect is
    // true only when no fresh advertisement was seen (bonded-handle
    // fallback); a scanned device connects direct. A failed direct
    // attempt retries once with autoConnect after 1 s.
    public static boolean bleAutoConnect(boolean advertisementSeen) {
        return !advertisementSeen;
    }

    // Official device locator scan plan: bonded device gets one
    // 5 s scan for a fresh advertisement, then the bonded handle;
    // unbonded gets up to 3 scans of 5 s, 1 s apart.
    public static int bleLocateScanAttempts(boolean bonded) {
        return bonded ? 1 : 3;
    }

    // Official CCCD value from characteristic properties
    // (Kable Observation): notify (0x10) -> ENABLE_NOTIFICATION,
    // else indicate (0x20) -> ENABLE_INDICATION, else no write.
    // Returns 1 = notification, 2 = indication, 0 = none.
    public static int bleCccdKind(int properties) {
        if ((properties & 0x10) != 0) {
            return 1;
        }
        if ((properties & 0x20) != 0) {
            return 2;
        }
        return 0;
    }

    // Official bond wait outcome (AndroidBluetoothRepository):
    // bonded wins; NONE after bonding was observed = rejected;
    // NONE with a bond we just created gets a 1 s grace first.
    // Returns "bonded", "failed", or "wait".
    public static String bleBondOutcome(int bondState, boolean bondingObserved,
                                        long noneForMs) {
        if (bondState == 12) {
            return "bonded";
        }
        if (bondState == 10 && bondingObserved) {
            return "failed";
        }
        if (bondState == 10 && noneForMs >= 1000L) {
            return "failed";
        }
        return "wait";
    }

    // Official handshake stall guard for TCP: 12 s without a
    // progress packet (stage caps 30 s stage 1 / 60 s stage 2).
    public static final long HANDSHAKE_STALL_MS = 12000L;
    public static final long STAGE1_CAP_MS = 30000L;
    public static final long STAGE2_CAP_MS = 60000L;

    public static boolean handshakeStalled(long lastProgressMs, long stageStartMs,
                                           long nowMs, boolean stage2) {
        return handshakeStalled(lastProgressMs, stageStartMs, nowMs, stage2, true);
    }
    // Official: 12 s fast stall is TCP/USB only; BLE gets stage
    // caps only (30 s / 60 s).
    public static boolean handshakeStalled(long lastProgressMs, long stageStartMs,
                                           long nowMs, boolean stage2, boolean fastStall) {
        long cap = stage2 ? STAGE2_CAP_MS : STAGE1_CAP_MS;
        return (fastStall && nowMs - lastProgressMs >= HANDSHAKE_STALL_MS)
                || nowMs - stageStartMs >= cap;
    }

    public static long handshakeWaitMs(long lastProgressMs, long stageStartMs,
                                       long nowMs, boolean stage2) {
        long cap = stage2 ? STAGE2_CAP_MS : STAGE1_CAP_MS;
        long stallLeft = HANDSHAKE_STALL_MS - (nowMs - lastProgressMs);
        long capLeft = cap - (nowMs - stageStartMs);
        return Math.max(1L, Math.min(stallLeft, capLeft));
    }

    // Official BLE write backlog: 4 permits; a full backlog
    // rejects the packet instead of queueing without bound.
    public static boolean bleWriteBacklogFull(int queuedOrPending) {
        return queuedOrPending >= 4;
    }

    // Queued messages belong to the username they were written under, so
    // changing the username cannot send them under the new name.
    public static String queueOwnerForUsername(String str) {
        String name = str == null ? "" : str.trim().toLowerCase(Locale.ROOT);
        return name.isEmpty() ? "no-username" : "user:" + name;
    }

    public static final class HostPort {
        public final String host;
        public final int port;

        public HostPort(String host, int port) {
            this.host = host;
            this.port = port;
        }
    }

    // Parse a typed Home Assistant / device address: "192.168.1.50",
    // "homeassistant.local:4403", "http://192.168.1.50:8123" (the port in a
    // typed HA web address is replaced by defaultPort only when the caller
    // asks for the proxy port and no explicit non-web port was given --
    // see parseHaProxyAddress). Returns null for anything unusable.
    public static HostPort parseHostPort(String input, int defaultPort) {
        if (input == null) {
            return null;
        }
        String s = input.trim();
        if (s.isEmpty() || s.contains(" ") || s.contains("\t")) {
            return null;
        }
        int scheme = s.indexOf("://");
        if (scheme >= 0) {
            s = s.substring(scheme + 3);
        }
        int slash = s.indexOf('/');
        if (slash >= 0) {
            s = s.substring(0, slash);
        }
        if (s.isEmpty()) {
            return null;
        }
        String host;
        int port = defaultPort;
        if (s.startsWith("[")) {
            int close = s.indexOf(']');
            if (close < 0) {
                return null;
            }
            host = s.substring(1, close);
            String rest = s.substring(close + 1);
            if (!rest.isEmpty()) {
                if (!rest.startsWith(":")) {
                    return null;
                }
                Integer parsed = parsePort(rest.substring(1));
                if (parsed == null) {
                    return null;
                }
                port = parsed;
            }
        } else {
            int colon = s.lastIndexOf(':');
            if (colon > 0 && s.indexOf(':') == colon) {
                Integer parsed = parsePort(s.substring(colon + 1));
                if (parsed == null) {
                    return null;
                }
                host = s.substring(0, colon);
                port = parsed;
            } else {
                host = s;
            }
        }
        host = host.trim();
        if (host.isEmpty() || host.contains("/") || host.contains("@")) {
            return null;
        }
        return new HostPort(host, port);
    }

    private static Integer parsePort(String s) {
        try {
            int port = Integer.parseInt(s.trim());
            return port >= 1 && port <= 65535 ? port : null;
        } catch (Exception e) {
            return null;
        }
    }

    // A typed Home Assistant address for the TCP proxy: a bare host or
    // host:4403 is used as-is; a pasted HA web address (...:8123) keeps
    // the host but uses the proxy port, since 8123 is the web UI, not
    // the Meshtastic proxy.
    public static HostPort parseHaProxyAddress(String input) {
        HostPort parsed = parseHostPort(input, 4403);
        if (parsed == null) {
            return null;
        }
        if (parsed.port == 8123 || parsed.port == 443 || parsed.port == 80) {
            return new HostPort(parsed.host, 4403);
        }
        return parsed;
    }

    // v1.20 (sir: "Don't make the HA and Wi-Fi and Bluetooth
    // automatically — I want TCP to be automatically"): ONLY the
    // Home Assistant TCP proxy connects automatically — saved
    // address, mDNS _home-assistant._tcp, homeassistant.local,
    // then bounded subnet scan for HA's web port 8123 (v1.17
    // sequence) — probing its Meshtastic TCP proxy on port 4403,
    // no login. On launch / Reconnect / a drop it looks for HA
    // again and latches when it answers. Direct Wi-Fi/Bluetooth
    // NEVER connect by themselves: only when sir picks a device
    // himself or taps Switch to device. No fall-through to
    // direct and no cooldown hiding HA. Budget is the official
    // stage-1 cap (30 s): the old 6 s total killed slow proxy
    // handshakes (gateway radio busy / node DB still loading)
    // before setup could finish. Connect itself is capped at 8 s
    // in Direct so a wrong address still fails fast.
    public static final long HA_ATTEMPT_BUDGET_MS = 30000L;
    public static final long HA_CONNECT_TIMEOUT_MS = 4000L;
    public static final long HA_AUTO_COOLDOWN_MS = 300000L;
    // v1.19: proxy accepted but no frame at all -> candidate
    // fails fast; a live proxy on the same Wi-Fi answers in
    // well under a second. Frames flowing keeps the 30 s cap.
    public static final long HA_NO_FRAME_MS = 8000L;

    // Last n lines joined, for the on-screen step log.
    public static String lastLines(java.util.List<String> lines, int n) {
        if (lines == null || lines.isEmpty() || n <= 0) return "";
        int from = Math.max(0, lines.size() - n);
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < lines.size(); i++) {
            if (sb.length() > 0) sb.append("\n");
            sb.append(lines.get(i));
        }
        return sb.toString();
    }

    // Automatic HA (TCP proxy) is always due — launch, Reconnect,
    // after a drop, and retrying after a failure — unless sir has
    // manually switched to a direct device for this session.
    // lastAutoFailureMs/nowMs kept for call-site compatibility;
    // there is no cooldown in v1.20.
    public static boolean haAutoDue(long lastAutoFailureMs, long nowMs,
                                    boolean manuallyOnDevice) {
        return !manuallyOnDevice;
    }

    // Exact Home Assistant proxy failure, by stage. kind:
    // refused / unknown-host / connect-timeout / no-answer
    // (proxy accepted, radio sent nothing) / setup-incomplete /
    // closed / lost / not-found (discovery found no HA).
    public static String haFailureStatus(String host, int port, String kind) {
        String at = host == null || host.isEmpty() ? "" : " at " + host + ":" + port;
        String enable = " In Home Assistant: Settings \u2192 Devices & services"
                + " \u2192 Meshtastic gateway \u2192 Configure \u2192 Meshtastic"
                + " TCP Proxy \u2192 turn on Enable TCP Proxy (TCP Port 4403),"
                + " then Submit.";
        if ("not-found".equals(kind)) {
            return "Couldn't find Home Assistant on this Wi-Fi. Make sure the"
                    + " phone is on the same Wi-Fi as Home Assistant, or type"
                    + " its address below." + enable;
        }
        if ("refused".equals(kind)) {
            return "Home Assistant" + at + " refused the connection \u2014 the"
                    + " Meshtastic TCP proxy is off, or that is not Home"
                    + " Assistant's address." + enable;
        }
        if ("unknown-host".equals(kind)) {
            return "Can't find Home Assistant" + at + " on this Wi-Fi. Its"
                    + " address may have changed \u2014 check it below.";
        }
        if ("connect-timeout".equals(kind)) {
            return "Home Assistant" + at + " didn't answer (timed out). Is"
                    + " the phone on the same Wi-Fi as Home Assistant?";
        }
        if ("no-answer".equals(kind)) {
            return "Home Assistant" + at + " accepted the connection but the"
                    + " radio sent nothing back. Is the node connected in"
                    + " Home Assistant (gateway showing connected)?" + enable;
        }
        if ("setup-incomplete".equals(kind)) {
            return "Home Assistant" + at + " answered but setup didn't"
                    + " finish. Is the node connected in Home Assistant?";
        }
        if ("closed".equals(kind)) {
            return "Home Assistant" + at + " closed the connection before"
                    + " setup finished." + enable;
        }
        return "Home Assistant connection was lost" + at + " before setup finished.";
    }

    // Send pacing: the radio queue is small; bursting queued
    // messages at it gets packets rejected (queueStatus res != 0).
    // Space sends out, wider when the radio reports few free
    // queue slots. queueFree < 0 = unknown yet.
    public static long sendPacingDelayMs(long lastSendMs, long nowMs, int queueFree) {
        long interval = queueFree == 0 ? 2000L : queueFree == 1 ? 1000L : 350L;
        if (lastSendMs <= 0) {
            return 0L;
        }
        return Math.max(0L, interval - (nowMs - lastSendMs));
    }

    // v1.17 HA candidate plan: saved address first, then mDNS
    // hosts, then homeassistant.local, then subnet-scan hosts —
    // deduped by host:port so a stale saved address can no longer
    // block discovery, and the same host is never retried.
    public static String haCandidateKey(String host, int port) {
        return (host == null ? "" : host.trim().toLowerCase(Locale.ROOT)) + ":" + port;
    }

    public static boolean addHaCandidate(List<HostPort> list, String host, int port) {
        if (host == null || host.trim().isEmpty() || port < 1 || port > 65535) {
            return false;
        }
        String key = haCandidateKey(host, port);
        for (HostPort existing : list) {
            if (haCandidateKey(existing.host, existing.port).equals(key)) {
                return false;
            }
        }
        list.add(new HostPort(host.trim(), port));
        return true;
    }

    // Hosts to probe for Home Assistant's web port on the phone's
    // subnet. Capped at one /24 around the phone even on wider
    // networks, so the scan stays a few seconds; narrower subnets
    // scan only their own hosts. Excludes network, broadcast, and
    // the phone itself. Returns empty for a non-IPv4 address.
    public static List<String> subnetScanHosts(String phoneIpv4, int prefixLen) {
        List<String> hosts = new ArrayList();
        long ip = parseIpv4(phoneIpv4);
        if (ip < 0) {
            return hosts;
        }
        int prefix = prefixLen < 24 ? 24 : Math.min(prefixLen, 30);
        long mask = (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
        long network = ip & mask;
        long broadcast = network | (~mask & 0xFFFFFFFFL);
        for (long addr = network + 1; addr < broadcast; addr++) {
            if (addr != ip) {
                hosts.add(formatIpv4(addr));
            }
        }
        return hosts;
    }

    // Raw bytes for an IPv4 literal, so sockets can connect
    // without any DNS lookup (VPN DNS must never see LAN IPs).
    public static byte[] ipv4Bytes(String s) {
        long ip = parseIpv4(s);
        if (ip < 0) return new byte[4];
        return new byte[]{(byte) (ip >> 24), (byte) (ip >> 16),
                (byte) (ip >> 8), (byte) ip};
    }

    public static long parseIpv4(String s) {
        if (s == null) {
            return -1L;
        }
        String[] parts = s.trim().split("\\.");
        if (parts.length != 4) {
            return -1L;
        }
        long value = 0L;
        for (String part : parts) {
            try {
                int octet = Integer.parseInt(part);
                if (octet < 0 || octet > 255 || part.isEmpty()) {
                    return -1L;
                }
                value = (value << 8) | octet;
            } catch (Exception e) {
                return -1L;
            }
        }
        return value;
    }

    public static String formatIpv4(long value) {
        return ((value >> 24) & 255) + "." + ((value >> 16) & 255) + "."
                + ((value >> 8) & 255) + "." + (value & 255);
    }

    public static boolean haConfigured(boolean manualAddress, String host, boolean proxyAnsweredBefore) {
        return host != null && !host.trim().isEmpty() && (manualAddress || proxyAnsweredBefore);
    }

    // Manual direct order (Switch to device / manual pick only):
    // Wi-Fi before Bluetooth. Never automatic.
    public static List<String> directAutoOrder(boolean wifiSaved, boolean bleSaved) {
        List<String> order = new ArrayList();
        // Wi-Fi preferred always (sir's rule), even if only
        // Bluetooth is saved.
        order.add("wifi");
        order.add("ble");
        return order;
    }

    // One connection cycle (v1.20). Automatic mode (haDue):
    // Home Assistant TCP proxy ONLY — direct Wi-Fi/Bluetooth
    // are never in the automatic plan. Manual device mode
    // (haDue false, sir tapped Switch to device): saved Wi-Fi,
    // FRESH mDNS rediscovery, then Bluetooth, no HA. First
    // ready connection latches; nothing switches while up.
    public static List<String> autoCyclePlan(boolean wifiSaved, boolean bleSaved) {
        return autoCyclePlan(wifiSaved, bleSaved, true);
    }

    public static List<String> autoCyclePlan(boolean wifiSaved, boolean bleSaved,
                                             boolean haDue) {
        List<String> plan = new ArrayList();
        if (haDue) {
            plan.add("ha");
            return plan;
        }
        if (wifiSaved) {
            plan.add("wifi-saved");
            plan.add("wifi-rediscover");
            plan.add("ble");
        } else {
            plan.add("wifi-rediscover");
            plan.add("ble");
        }
        return plan;
    }

    // Total Wi-Fi handshake budget (official stage-1 timeout is
    // 30s): connect + config handshake together, so a device that
    // accepts and trickles mesh packets but never finishes setup
    // cannot hold the search forever (per-read idle timeout alone
    // never fires then).
    public static final long WIFI_HANDSHAKE_BUDGET_MS = 30000L;

    public static boolean wifiHandshakeDeadlineExceeded(long attemptStartMs, long nowMs,
                                                        boolean setupDone) {
        return !setupDone && nowMs - attemptStartMs >= WIFI_HANDSHAKE_BUDGET_MS;
    }

    public static long wifiHandshakeRemainingMs(long attemptStartMs, long nowMs) {
        return Math.max(0L, WIFI_HANDSHAKE_BUDGET_MS - (nowMs - attemptStartMs));
    }

    // Exact Wi-Fi failure, said plainly with the stage that failed.
    // kind: connect-timeout / refused / unknown-host /
    // no-answer (connected, nothing back) / setup-incomplete
    // (connected, handshake never finished) / closed / lost.
    public static String wifiFailureStatus(String label, String host, String kind) {
        String name = label == null || label.isEmpty() ? "Your device" : label;
        String at = host == null || host.isEmpty() ? "" : " at " + host;
        if ("connect-timeout".equals(kind)) {
            return name + " didn't answer on Wi-Fi" + at + " (timed out). Is it on and on this Wi-Fi?";
        }
        if ("refused".equals(kind)) {
            return name + " refused the Wi-Fi connection" + at
                    + ". Another app may already be connected to it \u2014 it only takes one connection at a time.";
        }
        if ("unknown-host".equals(kind)) {
            return "Can't find " + name + at + " on this Wi-Fi. Its address may have changed.";
        }
        if ("no-answer".equals(kind)) {
            return name + " connected on Wi-Fi" + at + " but sent nothing back, so setup never started.";
        }
        if ("setup-incomplete".equals(kind)) {
            return name + " connected on Wi-Fi" + at + " but didn't finish setup.";
        }
        if ("closed".equals(kind)) {
            return name + " closed the Wi-Fi connection" + at + " before setup finished.";
        }
        return name + " Wi-Fi connection was lost" + at + " before setup finished.";
    }

    // Rediscovery pick (v1.32): when a saved identity exists,
    // NEVER settle for a different node. If both ids are known
    // the id must match; otherwise the exact saved host must
    // match (a candidate whose known id differs from the saved
    // id is a different node even at the saved host). A name
    // alone is not identity when an id/host is saved — names
    // repeat. Only with no saved identity at all may the first
    // device found be picked (manual direct-device session).
    // -1 = nothing acceptable found yet; caller keeps waiting.
    public static int pickRediscoveredIndex(String[] ids, String[] names, String[] hosts,
                                            String savedId, String savedName, String savedHost) {
        if (hosts == null || hosts.length == 0) {
            return -1;
        }
        boolean hasSavedId = savedId != null && !savedId.isEmpty();
        boolean hasSavedName = savedName != null && !savedName.isEmpty();
        boolean hasSavedHost = savedHost != null && !savedHost.isEmpty();
        if (!hasSavedId && !hasSavedName && !hasSavedHost) {
            return 0;
        }
        if (hasSavedId) {
            for (int i = 0; i < hosts.length; i++) {
                if (ids != null && i < ids.length && savedId.equals(ids[i])) {
                    return i;
                }
            }
        }
        if (hasSavedHost) {
            for (int i = 0; i < hosts.length; i++) {
                String foundId = ids != null && i < ids.length ? ids[i] : null;
                boolean idConflict = hasSavedId && foundId != null
                        && !foundId.isEmpty() && !savedId.equals(foundId);
                if (!idConflict && savedHost.equals(hosts[i])) {
                    return i;
                }
            }
            return -1;
        }
        if (!hasSavedId && hasSavedName) {
            // Name is the only saved identity there is.
            for (int i = 0; i < hosts.length; i++) {
                if (names != null && i < names.length && savedName.equals(names[i])) {
                    return i;
                }
            }
        }
        return -1;
    }

    // Same saved device found at a different host: its address
    // moved and the saved host must be updated. Proven by id
    // match, or by name only when neither side has an id.
    public static boolean rediscoveredHostMoved(String savedId, String savedName, String savedHost,
                                                String foundId, String foundName, String foundHost) {
        boolean savedIdKnown = savedId != null && !savedId.isEmpty();
        boolean foundIdKnown = foundId != null && !foundId.isEmpty();
        boolean same = (savedIdKnown && savedId.equals(foundId))
                || (!savedIdKnown && !foundIdKnown
                        && savedName != null && !savedName.isEmpty()
                        && savedName.equals(foundName));
        return same && foundHost != null && !foundHost.isEmpty()
                && savedHost != null && !savedHost.equals(foundHost);
    }

    // Android Bluetooth addresses are uppercase MACs;
    // getRemoteDevice/setDeviceAddress reject lowercase.
    // Normalize every saved/found/compared BLE address (v1.32).
    public static String normalizeBleAddress(String address) {
        return address == null ? "" : address.trim().toUpperCase(Locale.ROOT);
    }

    // HA TCP proxy is attempted automatically (launch /
    // Reconnect / drop / retry) and from the Switch button /
    // typed address. Never after a manual disconnect or while
    // manually switched to a direct device.
    public static boolean haAttemptAllowed(String trigger) {
        return "auto-cycle".equals(trigger) || "switch-button".equals(trigger)
                || "typed-address-connect".equals(trigger);
    }

    // What happens when a connection drops: automatic mode
    // looks for the HA TCP proxy again; a manual direct-device
    // session retries that device. Unless sir disconnected
    // manually or is manually locked to HA (wait-for-tap there).
    public static String afterDropAction(String path, boolean userDisconnected) {
        return afterDropAction(path, userDisconnected, false);
    }

    public static String afterDropAction(String path, boolean userDisconnected,
                                         boolean haManual) {
        if (userDisconnected) {
            return "stay-disconnected";
        }
        if ("ha".equals(path) && haManual) {
            return "wait-for-tap";
        }
        return "redetect-auto";
    }

    // Total deadline for one HA candidate attempt (connect +
    // handshake), not a per-read idle timeout.
    public static boolean haDeadlineExceeded(long attemptStartMs, long nowMs) {
        return nowMs - attemptStartMs >= HA_ATTEMPT_BUDGET_MS;
    }

    public static long haRemainingMs(long attemptStartMs, long nowMs) {
        return Math.max(0L, HA_ATTEMPT_BUDGET_MS - (nowMs - attemptStartMs));
    }

    // Saved direct device retry: keep trying the same device with
    // backoff instead of abandoning it after a try or two.
    public static long savedRetryDelayMs(int failures) {
        if (failures <= 1) {
            return 2000L;
        }
        if (failures == 2) {
            return 4000L;
        }
        if (failures == 3) {
            return 8000L;
        }
        if (failures == 4) {
            return 16000L;
        }
        return 30000L;
    }

    public static boolean shouldReresolveMeshtasticLocal(int failures, boolean pickedFromDiscovery) {
        return pickedFromDiscovery && failures >= 3;
    }

    // Device-screen listing never connects by itself in v1.20
    // (listing only; sir taps Connect). Kept for the listing
    // guards: never while latched, never after a manual Search.
    public static boolean shouldAutoConnectFound(boolean matchesSavedDevice, boolean latched,
                                                 boolean manualListingSuppress,
                                                 boolean alreadyAutoConnected) {
        return matchesSavedDevice && !latched && !manualListingSuppress && !alreadyAutoConnected;
    }

    // Plain connected status naming the path actually in use.
    public static String connectedStatus(String path, String label, String nodeName) {
        String name = label == null || label.isEmpty() ? "your device" : label;
        String suffix = nodeName == null || nodeName.isEmpty() ? "" : " (" + nodeName + ")";
        if ("ha".equals(path)) {
            return "Connected \u2014 Home Assistant: " + name + suffix;
        }
        if ("ble".equals(path)) {
            return "Connected \u2014 Bluetooth: " + name + suffix;
        }
        return "Connected \u2014 Wi-Fi: " + name + suffix;
    }

    // Which path the app is on, said plainly wherever status shows.
    public static String pathModeLabel(boolean haManual, boolean haConfigured) {
        return pathModeLabel(haManual, false, haConfigured);
    }

    public static String pathModeLabel(boolean haManual, boolean deviceManual,
                                       boolean haConfigured) {
        if (haManual) {
            return "Home Assistant only \u2014 you switched to it with the button. Pick a device in Settings to connect direct yourself.";
        }
        if (deviceManual) {
            return "Direct device only \u2014 you picked it yourself. Tap Reconnect in Settings to go back to automatic TCP proxy.";
        }
        return "Automatic: Home Assistant TCP proxy only. It finds Home Assistant on this Wi-Fi and connects by itself, and stays until it drops. Wi-Fi/Bluetooth direct only when you pick a device yourself in Settings.";
    }

    // ---- v1.24 node map (Web Mercator / OSM slippy tiles) ----
    public static double clampLatitude(double lat) {
        return Math.max(-85.05112878d, Math.min(85.05112878d, lat));
    }

    public static double clampLongitude(double lon) {
        double wrapped = ((lon + 180.0d) % 360.0d + 360.0d) % 360.0d - 180.0d;
        return wrapped;
    }

    // World pixel coordinates at a zoom (tile = 256px).
    public static double worldX(double lon, int zoom) {
        double scale = 256.0d * (1 << zoom);
        return (clampLongitude(lon) + 180.0d) / 360.0d * scale;
    }

    public static double worldY(double lat, int zoom) {
        double scale = 256.0d * (1 << zoom);
        double sin = Math.sin(Math.toRadians(clampLatitude(lat)));
        return (0.5d - Math.log((1.0d + sin) / (1.0d - sin)) / (4.0d * Math.PI)) * scale;
    }

    public static double longitudeAtWorldX(double x, int zoom) {
        double scale = 256.0d * (1 << zoom);
        return clampLongitude(x / scale * 360.0d - 180.0d);
    }

    public static double latitudeAtWorldY(double y, int zoom) {
        double scale = 256.0d * (1 << zoom);
        double n = Math.PI - 2.0d * Math.PI * y / scale;
        return clampLatitude(Math.toDegrees(Math.atan(Math.sinh(n))));
    }

    public static int tileX(double lon, int zoom) {
        int max = (1 << zoom) - 1;
        return Math.max(0, Math.min(max, (int) Math.floor(worldX(lon, zoom) / 256.0d)));
    }

    public static int tileY(double lat, int zoom) {
        int max = (1 << zoom) - 1;
        return Math.max(0, Math.min(max, (int) Math.floor(worldY(lat, zoom) / 256.0d)));
    }

    public static int clampZoom(int zoom) {
        return Math.max(3, Math.min(18, zoom));
    }

    public static boolean validPosition(double lat, double lon) {
        return !Double.isNaN(lat) && !Double.isNaN(lon)
                && lat >= -90.0d && lat <= 90.0d
                && lon >= -180.0d && lon <= 180.0d
                && (lat != 0.0d || lon != 0.0d);
    }

    // "just now / 5 min ago / 3 h ago / 2 d ago" for last heard.
    public static String agoLabel(long epochSeconds, long nowSeconds) {
        if (epochSeconds <= 0) return "unknown";
        long diff = nowSeconds - epochSeconds;
        if (diff < 0) diff = 0;
        if (diff < 90) return "just now";
        if (diff < 3600) return Math.max(1, diff / 60) + " min ago";
        if (diff < 86400) return (diff / 3600) + " h ago";
        return (diff / 86400) + " d ago";
    }

    // ---- v1.24 conversation list (integration Mesh Chat way) ----
    public static boolean matchesSearch(String query, String... fields) {
        if (query == null || query.trim().isEmpty()) return true;
        String q = query.trim().toLowerCase(java.util.Locale.ROOT);
        if (fields != null) {
            for (String field : fields) {
                if (field != null && field.toLowerCase(java.util.Locale.ROOT).contains(q)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static String conversationPreview(String fromName, String text,
                                             boolean outgoing, String fallback) {
        String body = text == null ? "" : text.replace('\n', ' ').trim();
        if (body.isEmpty()) return fallback == null ? "" : fallback;
        if (outgoing) return "You: " + body;
        if (fromName != null && !fromName.trim().isEmpty()) {
            return fromName.trim() + ": " + body;
        }
        return body;
    }

    // List-row time: today = clock, this week = weekday, else date.
    public static String listTimeLabel(long epochSeconds, long nowSeconds,
                                       java.util.TimeZone zone) {
        if (epochSeconds <= 0) return "";
        java.util.Calendar then = java.util.Calendar.getInstance(zone);
        then.setTimeInMillis(epochSeconds * 1000L);
        java.util.Calendar now = java.util.Calendar.getInstance(zone);
        now.setTimeInMillis(nowSeconds * 1000L);
        java.text.SimpleDateFormat fmt;
        if (then.get(java.util.Calendar.YEAR) == now.get(java.util.Calendar.YEAR)
                && then.get(java.util.Calendar.DAY_OF_YEAR)
                        == now.get(java.util.Calendar.DAY_OF_YEAR)) {
            fmt = new java.text.SimpleDateFormat("h:mm a", java.util.Locale.US);
        } else if (nowSeconds - epochSeconds < 6L * 86400L
                && epochSeconds < nowSeconds) {
            fmt = new java.text.SimpleDateFormat("EEE", java.util.Locale.US);
        } else {
            fmt = new java.text.SimpleDateFormat("MMM d", java.util.Locale.US);
        }
        fmt.setTimeZone(zone);
        return fmt.format(then.getTime());
    }


    // ---- v1.26 emergency block (plain, public channel) ----
    // Exact prefix and sorting from the integration's models.py
    // classify_plain: a plain message whose text starts with
    // "EMERGENCY: " (case-insensitive, as there) files in the
    // emergency block with the prefix stripped for display. The
    // prefix alone proves nothing: anyone can type it.
    public static final String EMERGENCY_PREFIX = "EMERGENCY: ";
    public static final String EMERGENCY_CONVERSATION = "emergency";

    public static boolean isEmergencyConversation(String str) {
        return EMERGENCY_CONVERSATION.equals(str);
    }

    public static boolean isEmergencyText(String str) {
        return str != null && str.toUpperCase(Locale.ROOT)
                .startsWith(EMERGENCY_PREFIX);
    }

    // "emergency" or "public", exactly as classify_plain sorts.
    public static String classifyPlainKind(String str) {
        return isEmergencyText(str) ? "emergency" : "public";
    }

    public static String emergencyDisplayText(String str) {
        if (str == null) {
            return "";
        }
        String text = isEmergencyText(str)
                ? str.substring(EMERGENCY_PREFIX.length()) : str;
        // Server-signed warnings carry a [sig:...] suffix on the
        // wire; it is proof, not words, so it never displays.
        return Mlg1.stripEmergencySignature(text);
    }

    // Filing for one plain packet: only a broadcast on a public
    // channel sorts into Emergency. Direct messages and private
    // channels stay where they were; nothing is duplicated.
    public static String conversationForPlainPacket(String conversation,
                                                    String text,
                                                    boolean publicChannel) {
        if (publicChannel && isChannelConversation(conversation)
                && isEmergencyText(text)) {
            return EMERGENCY_CONVERSATION;
        }
        return conversation == null ? "" : conversation;
    }

    // Wire text for a plain emergency message this phone sends:
    // prefix first (so the integration and other apps sort it),
    // then the username stamp, then the words. This is a plain,
    // unverified message; sending one never makes it verified.
    public static String emergencyWireText(String username, String body) {
        String text = emergencyDisplayText(body == null ? "" : body.trim())
                .trim();
        String name = username == null ? "" : username.trim();
        return EMERGENCY_PREFIX + (name.isEmpty() ? text
                : name + ": " + text);
    }

    // Verified only on real evidence: the server history
    // "verified" flag, or a valid server signature on the mesh
    // warning itself (checked by the caller with the server
    // public key from the bundle/login). Anything else is
    // labelled unverified, plainly.
    public static String emergencyVerifiedLabel(boolean verifiedEvidence) {
        return verifiedEvidence ? "Verified" : "Unverified";
    }

    // ---- v1.26 location attach (explicit tap only) ----
    // Compact plain coordinates inside the message text itself,
    // so they travel in locked and plain messages alike and count
    // toward the byte limit. Format: [loc:49.123456,-57.123456]
    // Precision the user picks when attaching: exact (6 decimals,
    // metres), approximate (2 decimals, about 1 km), area
    // (1 decimal, about 11 km). Rounding happens before sending,
    // so a coarse choice never leaks the exact fix.
    public static final int LOCATION_EXACT = 6;
    public static final int LOCATION_APPROXIMATE = 2;
    public static final int LOCATION_AREA = 1;

    public static String formatLocation(double lat, double lon) {
        return formatLocation(lat, lon, LOCATION_EXACT);
    }

    public static String formatLocation(double lat, double lon,
                                        int decimals) {
        if (!validPosition(lat, lon)) {
            return "";
        }
        int places = decimals == LOCATION_APPROXIMATE
                || decimals == LOCATION_AREA ? decimals : LOCATION_EXACT;
        double scale = Math.pow(10.0d, places);
        double roundedLat = Math.round(lat * scale) / scale;
        double roundedLon = Math.round(lon * scale) / scale;
        if (!validPosition(roundedLat, roundedLon)) {
            return "";
        }
        String fmt = "[loc:%." + places + "f,%." + places + "f]";
        return String.format(Locale.US, fmt, roundedLat, roundedLon);
    }

    // First [loc:lat,lon] in the text, or null. Invalid or
    // out-of-range coordinates are not a location.
    public static double[] parseLocation(String str) {
        if (str == null) {
            return null;
        }
        int at = str.indexOf("[loc:");
        while (at >= 0) {
            int end = str.indexOf(']', at + 5);
            if (end < 0) {
                return null;
            }
            String inside = str.substring(at + 5, end);
            int comma = inside.indexOf(',');
            if (comma > 0) {
                try {
                    double lat = Double.parseDouble(
                            inside.substring(0, comma).trim());
                    double lon = Double.parseDouble(
                            inside.substring(comma + 1).trim());
                    if (validPosition(lat, lon)) {
                        return new double[]{lat, lon};
                    }
                } catch (NumberFormatException ignored) {
                }
            }
            at = str.indexOf("[loc:", end);
        }
        return null;
    }

    public static String locationLabel(double lat, double lon) {
        return String.format(Locale.US, "%.6f, %.6f", lat, lon);
    }

    // Message text with the location attached, or null when the
    // fix is invalid or the result would pass maxBytes (UTF-8).
    // Null means: attach nothing, send nothing, say so plainly.
    public static String appendLocationWithinLimit(String text, double lat,
                                                   double lon,
                                                   int maxBytes) {
        return appendLocationWithinLimit(text, lat, lon, maxBytes,
                LOCATION_EXACT);
    }

    public static String appendLocationWithinLimit(String text, double lat,
                                                   double lon,
                                                   int maxBytes,
                                                   int decimals) {
        String loc = formatLocation(lat, lon, decimals);
        if (loc.isEmpty() || maxBytes <= 0) {
            return null;
        }
        String base = text == null ? "" : text.trim();
        String joined = base.isEmpty() ? loc : base + " " + loc;
        return utf8Bytes(joined) <= maxBytes ? joined : null;
    }

    // What an attach tap may do next. No permission means ask
    // first (runtime request); permission but no fix means say
    // so and attach/send nothing; never attach automatically.
    public static String locationAttachAction(boolean hasPermission,
                                              boolean hasFix) {
        if (!hasPermission) {
            return "request-permission";
        }
        return hasFix ? "attach" : "no-fix";
    }

    public static final class OutQueue {
        private final List<Item> items = new ArrayList();

        public static final class Item {
            public final int channel;
            public final String conversation;
            public final String id;
            public final String mode;
            public final String owner;
            public final String text;
            public final long tsMs;

            public Item(String str, String str2, long j) {
                this(str, str2, j, "", -1, "");
            }

            public Item(String str, String str2, long j, String str3, int i, String str4) {
                this(str, str2, j, str3, i, str4, "");
            }

            public Item(String str, String str2, long j, String str3, int i, String str4, String str5) {
                this.id = str;
                this.text = str2;
                this.tsMs = j;
                this.owner = str3 == null ? "" : str3;
                this.channel = i;
                this.mode = str4 == null ? "" : str4;
                this.conversation = str5 == null ? "" : str5;
            }
        }

        public synchronized boolean enqueue(Item item) {
            if (item != null) {
                if (item.text != null && !item.text.trim().isEmpty()) {
                    Iterator<Item> it = this.items.iterator();
                    while (it.hasNext()) {
                        if (it.next().id.equals(item.id)) {
                            return false;
                        }
                    }
                    this.items.add(item);
                    return true;
                }
            }
            return false;
        }

        public synchronized Item peek() {
            return this.items.isEmpty() ? null : this.items.get(0);
        }

        public synchronized boolean remove(String str) {
            for (int i = 0; i < this.items.size(); i++) {
                if (this.items.get(i).id.equals(str)) {
                    this.items.remove(i);
                    return true;
                }
            }
            return false;
        }

        public synchronized int size() {
            return this.items.size();
        }

        public synchronized List<Item> snapshot() {
            return new ArrayList(this.items);
        }

        public synchronized void clear() {
            this.items.clear();
        }

        public synchronized int dropNotOwnedBy(String str) {
            int i;
            i = 0;
            for (int size = this.items.size() - 1; size >= 0; size--) {
                if (!this.items.get(size).owner.equals(str == null ? "" : str)) {
                    this.items.remove(size);
                    i++;
                }
            }
            return i;
        }
    }
}
