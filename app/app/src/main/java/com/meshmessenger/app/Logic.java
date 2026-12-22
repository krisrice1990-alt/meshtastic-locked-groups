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

    // ---- reactions + quotes (plain text, any conversation) ----
    // Wire forms ride inside the normal message text, so they work
    // on the plain 200-byte channels and in locked 608-byte
    // messages alike, and old apps just show the raw tag.
    //   reaction: [rx:<ref>:<shortcode>]   ([rx:<ref>:-] clears)
    //   quote:    [q:<ref>|<snippet>] <body>   or   [q:<ref>] <body>
    // <ref> names the target message (see messageRef); it is a
    // display link only, never proof of who sent what.

    public static boolean validMessageRef(String ref) {
        if (ref == null || ref.isEmpty() || ref.length() > 64) {
            return false;
        }
        for (int i = 0; i < ref.length(); i++) {
            char c = ref.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == ':' || c == '_'
                    || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    // Stable-enough target name from what every screen already
    // has: conversation + sender + timestamp (seconds).
    public static String messageRef(String conversation, int sender,
                                    long epochSeconds) {
        String convo = conversation == null ? "chat" : conversation;
        StringBuilder clean = new StringBuilder();
        for (int i = 0; i < convo.length() && clean.length() < 24; i++) {
            char c = convo.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-';
            clean.append(ok ? c : '_');
        }
        if (clean.length() == 0) {
            clean.append("chat");
        }
        return clean + ":" + (sender & 0xffffffffL) + ":" + epochSeconds;
    }

    public static final class Reaction {
        public String ref = "";
        public String code = "";   // shortcode name, "" when cleared
        public String emoji = "";  // "" when cleared
        public boolean cleared;
    }

    // emojiOrCode: "👍", ":thumbsup:" or "thumbsup"; ""/"-"/null
    // clears. Null return = bad ref or unknown emoji, send nothing.
    public static String reactionText(String ref, String emojiOrCode) {
        if (!validMessageRef(ref)) {
            return null;
        }
        String code = reactionCode(emojiOrCode);
        if (code == null) {
            return null;
        }
        return "[rx:" + ref + ":" + (code.isEmpty() ? "-" : code) + "]";
    }

    private static String reactionCode(String emojiOrCode) {
        if (emojiOrCode == null) {
            return "";
        }
        String s = emojiOrCode.trim();
        if (s.isEmpty() || s.equals("-")) {
            return "";
        }
        if (s.startsWith(":") && s.endsWith(":") && s.length() > 2) {
            s = s.substring(1, s.length() - 1);
        }
        if (emojiForShortcode(s) != null) {
            return s.toLowerCase(Locale.ROOT);
        }
        String fromEmoji = shortcodeForEmoji(s);
        return fromEmoji == null ? null
                : fromEmoji.substring(1, fromEmoji.length() - 1);
    }

    public static Reaction parseReaction(String text) {
        if (text == null) {
            return null;
        }
        String s = text.trim();
        if (!s.startsWith("[rx:") || !s.endsWith("]")) {
            return null;
        }
        String inside = s.substring(4, s.length() - 1);
        int split = inside.lastIndexOf(':');
        if (split <= 0) {
            return null;
        }
        String ref = inside.substring(0, split);
        String code = inside.substring(split + 1);
        if (!validMessageRef(ref)) {
            return null;
        }
        Reaction r = new Reaction();
        r.ref = ref;
        if (code.equals("-")) {
            r.cleared = true;
            return r;
        }
        String emoji = emojiForShortcode(code);
        if (emoji == null) {
            return null;
        }
        r.code = code.toLowerCase(Locale.ROOT);
        r.emoji = emoji;
        return r;
    }

    public static boolean isReactionText(String text) {
        return parseReaction(text) != null;
    }

    // Screen line for a reaction, or null when not a reaction.
    public static String reactionDisplayText(String text) {
        return reactionDisplayText(null, text);
    }

    public static String reactionDisplayText(String senderName,
                                             String text) {
        Reaction r = parseReaction(text);
        if (r == null) {
            return null;
        }
        String who = senderName == null ? "" : senderName.trim();
        String head = who.isEmpty() ? "" : who + " ";
        return r.cleared ? head + "removed a reaction"
                : head + "reacted " + r.emoji;
    }

    // "👍×2 ❤️×1" over reaction texts aimed at one ref, first-seen
    // order. Clears and other refs do not count.
    public static String summarizeReactions(List<String> texts,
                                            String ref) {
        java.util.Map<String, Integer> counts =
                new java.util.LinkedHashMap<>();
        if (texts != null) {
            for (String text : texts) {
                Reaction r = parseReaction(text);
                if (r != null && !r.cleared && r.ref.equals(ref)) {
                    Integer n = counts.get(r.emoji);
                    counts.put(r.emoji, n == null ? 1 : n + 1);
                }
            }
        }
        StringBuilder out = new StringBuilder();
        for (java.util.Map.Entry<String, Integer> e
                : counts.entrySet()) {
            if (out.length() > 0) {
                out.append(' ');
            }
            out.append(e.getKey());
            if (e.getValue() > 1) {
                out.append('×').append(e.getValue());
            }
        }
        return out.toString();
    }

    public static final class Quote {
        public String ref = "";
        public String snippet = "";  // quoted words, may be ""
        public String body = "";     // the new message words
    }

    // Quote wire text within maxBytes UTF-8. The snippet shrinks
    // to fit; the body never truncates. Null = body alone is too
    // long or the ref is bad: send nothing, say so plainly.
    public static String quoteText(String ref, String snippet,
                                   String body, int maxBytes) {
        if (!validMessageRef(ref) || maxBytes <= 0) {
            return null;
        }
        String words = body == null ? "" : body.trim();
        if (words.isEmpty()) {
            return null;
        }
        String snip = snippet == null ? ""
                : snippet.replace('\n', ' ').replace('\r', ' ').trim();
        if (snip.length() > 80) {
            snip = snip.substring(0, 80).trim();
        }
        while (true) {
            String head = snip.isEmpty() ? "[q:" + ref + "]"
                    : "[q:" + ref + "|"
                            + snip.replace("\\", "\\\\")
                                    .replace("]", "\\]") + "]";
            String joined = head + " " + words;
            if (utf8Bytes(joined) <= maxBytes) {
                return joined;
            }
            if (snip.isEmpty()) {
                return null;
            }
            int cut = snip.length() > 8 ? snip.length() - 8 : 0;
            snip = snip.substring(0, cut).trim();
        }
    }

    public static Quote parseQuote(String text) {
        if (text == null) {
            return null;
        }
        String s = text.trim();
        if (!s.startsWith("[q:")) {
            return null;
        }
        StringBuilder inside = new StringBuilder();
        int i = 3;
        boolean closed = false;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()
                    && (s.charAt(i + 1) == ']'
                            || s.charAt(i + 1) == '\\')) {
                inside.append(s.charAt(i + 1));
                i += 2;
            } else if (c == ']') {
                closed = true;
                i++;
                break;
            } else {
                inside.append(c);
                i++;
            }
        }
        if (!closed) {
            return null;
        }
        String body = s.substring(i).trim();
        if (body.isEmpty()) {
            return null;
        }
        String head = inside.toString();
        int split = head.indexOf('|');
        Quote q = new Quote();
        q.ref = split < 0 ? head : head.substring(0, split);
        q.snippet = split < 0 ? "" : head.substring(split + 1);
        q.body = body;
        return validMessageRef(q.ref) ? q : null;
    }

    public static boolean isQuoteText(String text) {
        return parseQuote(text) != null;
    }

    // Screen form: quoted words first, then the reply. Shortcodes
    // expand on both. Null when not a quote.
    public static String quoteDisplayText(String text) {
        Quote q = parseQuote(text);
        if (q == null) {
            return null;
        }
        String body = expandEmojiShortcodes(q.body);
        if (q.snippet.isEmpty()) {
            return "↩ " + body;
        }
        return "↩ “" + expandEmojiShortcodes(q.snippet) + "”\n" + body;
    }

    // One call for a message row: reaction/quote screen form, else
    // the words with shortcodes expanded.
    public static String displayTextForMessage(String text) {
        String reaction = reactionDisplayText(text);
        if (reaction != null) {
            return reaction;
        }
        String quote = quoteDisplayText(text);
        if (quote != null) {
            return quote;
        }
        return expandEmojiShortcodes(text == null ? "" : text);
    }

    // ---- local mute set (this phone only, never sent) ----
    // Keys are whatever the screen mutes by: a username, a
    // conversation id ("node:123", "channel:0"), "member:7".
    // Muting hides locally; it tells nobody and blocks nothing
    // on the mesh.

    public static String normalizeMuteKey(String key) {
        if (key == null) {
            return "";
        }
        String s = key.trim().toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", " ");
        if (s.isEmpty() || s.length() > 64) {
            return "";
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ',' || c == ';' || c < 0x20 || c == 0x7f) {
                return "";
            }
        }
        return s;
    }

    // Sorted, de-duplicated, comma-joined (keys never hold commas).
    public static String serializeMuteSet(
            java.util.Collection<String> muted) {
        java.util.TreeSet<String> clean = new java.util.TreeSet<>();
        if (muted != null) {
            for (String key : muted) {
                String normalized = normalizeMuteKey(key);
                if (!normalized.isEmpty()) {
                    clean.add(normalized);
                }
            }
        }
        return String.join(",", clean);
    }

    public static java.util.LinkedHashSet<String> parseMuteSet(
            String serialized) {
        java.util.LinkedHashSet<String> out =
                new java.util.LinkedHashSet<>();
        if (serialized != null) {
            for (String part : serialized.split(",")) {
                String normalized = normalizeMuteKey(part);
                if (!normalized.isEmpty()) {
                    out.add(normalized);
                }
            }
        }
        return out;
    }

    // New set with the key flipped; the input is not changed.
    // A bad key returns the set unchanged (cleaned).
    public static java.util.LinkedHashSet<String> withMuteToggled(
            java.util.Collection<String> muted, String key) {
        java.util.LinkedHashSet<String> out = parseMuteSet(
                serializeMuteSet(muted));
        String normalized = normalizeMuteKey(key);
        if (!normalized.isEmpty() && !out.remove(normalized)) {
            out.add(normalized);
        }
        return out;
    }

    // True when any of the given keys (sender name, conversation,
    // member id...) is muted.
    public static boolean isMuted(java.util.Collection<String> muted,
                                  String... keys) {
        if (muted == null || muted.isEmpty() || keys == null) {
            return false;
        }
        java.util.Set<String> clean = parseMuteSet(
                serializeMuteSet(muted));
        for (String key : keys) {
            String normalized = normalizeMuteKey(key);
            if (!normalized.isEmpty() && clean.contains(normalized)) {
                return true;
            }
        }
        return false;
    }

    // Items whose key is not muted, order kept. Items with no key
    // stay visible: hiding needs a name to hide by.
    public static <T> List<T> filterUnmuted(
            List<T> items, java.util.Collection<String> muted,
            java.util.function.Function<T, String> keyOf) {
        List<T> out = new ArrayList<>();
        if (items == null) {
            return out;
        }
        for (T item : items) {
            String key = item == null || keyOf == null
                    ? null : keyOf.apply(item);
            if (item != null && !isMuted(muted, key)) {
                out.add(item);
            }
        }
        return out;
    }

    // ---- QR invite / bundle text ----
    // MLGQR1:<kind>:<base85 payload>:<8-hex checksum>
    // kind is "invite" or "bundle". The checksum (first 4 bytes of
    // SHA-256 over everything before it) catches a mis-scanned or
    // hand-copied code; it proves nothing about who made it. A
    // bundle payload carries group secrets: show its QR only on
    // purpose, never log it. Parsing a bundle QR only unwraps the
    // text; Mlg1.parseBundle still validates the bundle itself.

    public static final String QR_PREFIX = "MLGQR1:";
    public static final String QR_KIND_INVITE = "invite";
    public static final String QR_KIND_BUNDLE = "bundle";
    public static final int QR_MAX_PAYLOAD_BYTES = 1500;

    public static final class QrText {
        public String kind = "";
        public String payload = "";
    }

    public static String qrText(String kind, String payload) {
        if (!QR_KIND_INVITE.equals(kind)
                && !QR_KIND_BUNDLE.equals(kind)) {
            return null;
        }
        if (payload == null || payload.trim().isEmpty()
                || utf8Bytes(payload) > QR_MAX_PAYLOAD_BYTES) {
            return null;
        }
        String body = QR_PREFIX + kind + ":"
                + Mlg1.b85Encode(payload.getBytes(StandardCharsets.UTF_8));
        return body + ":" + qrChecksum(body);
    }

    public static String qrInviteText(String payload) {
        return qrText(QR_KIND_INVITE, payload);
    }

    public static String qrBundleText(String bundleJson) {
        return qrText(QR_KIND_BUNDLE, bundleJson);
    }

    public static boolean isQrText(String text) {
        return text != null && text.trim().startsWith(QR_PREFIX);
    }

    public static QrText parseQrText(String text) {
        return parseQrText(text, new String[]{""});
    }

    // Null + plain reason in error[0] when the code is not ours,
    // is damaged, or fails its checksum. Payload never in errors.
    public static QrText parseQrText(String text, String[] error) {
        String s = text == null ? "" : text.trim();
        if (!s.startsWith(QR_PREFIX)) {
            error[0] = "That is not a Mesh Messenger QR code.";
            return null;
        }
        String rest = s.substring(QR_PREFIX.length());
        int first = rest.indexOf(':');
        int last = rest.lastIndexOf(':');
        if (first <= 0 || last <= first) {
            error[0] = "That QR code is damaged. Scan it again.";
            return null;
        }
        String kind = rest.substring(0, first);
        String encoded = rest.substring(first + 1, last);
        String checksum = rest.substring(last + 1);
        if (!QR_KIND_INVITE.equals(kind)
                && !QR_KIND_BUNDLE.equals(kind)) {
            error[0] = "That QR code is for something else.";
            return null;
        }
        String body = QR_PREFIX + kind + ":" + encoded;
        if (!qrChecksum(body).equals(
                checksum.toLowerCase(Locale.ROOT))) {
            error[0] = "That QR code did not scan clean. Scan it again.";
            return null;
        }
        byte[] raw;
        try {
            raw = Mlg1.b85Decode(encoded);
        } catch (IllegalArgumentException bad) {
            error[0] = "That QR code is damaged. Scan it again.";
            return null;
        }
        if (raw.length == 0 || raw.length > QR_MAX_PAYLOAD_BYTES) {
            error[0] = "That QR code is damaged. Scan it again.";
            return null;
        }
        QrText qr = new QrText();
        qr.kind = kind;
        qr.payload = new String(raw, StandardCharsets.UTF_8);
        error[0] = "";
        return qr;
    }

    private static String qrChecksum(String body) {
        try {
            byte[] digest = java.security.MessageDigest
                    .getInstance("SHA-256")
                    .digest(body.getBytes(StandardCharsets.UTF_8));
            return Mlg1.hexEncode(
                    java.util.Arrays.copyOf(digest, 4));
        } catch (java.security.NoSuchAlgorithmException e) {
            return "00000000"; // SHA-256 is always present
        }
    }

    // ---- SOS text (plain, unverified, anyone can type it) ----
    // SOS: <name>: <words> [loc:lat,lon] [sos:<id>:<epochSeconds>]
    // Location only when a valid fix is passed in, at the
    // precision passed in; never attached automatically here.

    public static final String SOS_PREFIX = "SOS: ";

    public static final class Sos {
        public String name = "";
        public String body = "";
        public boolean hasLocation;
        public double lat = Double.NaN;
        public double lon = Double.NaN;
        public String id = "";
        public long epochSeconds;
    }

    public static boolean isSosText(String text) {
        return text != null && text.trim().toUpperCase(Locale.ROOT)
                .startsWith(SOS_PREFIX);
    }

    public static String sosText(String username, String body,
                                 double lat, double lon, int decimals,
                                 long epochSeconds, String id) {
        String words = body == null ? "" : body.trim();
        if (isSosText(words)) {
            words = words.substring(SOS_PREFIX.length()).trim();
        }
        String name = username == null ? "" : username.trim()
                .replace(':', ' ').replace('\n', ' ')
                .replaceAll("\\s+", " ");
        if (name.length() > 32) {
            name = name.substring(0, 32).trim();
        }
        StringBuilder out = new StringBuilder(SOS_PREFIX);
        if (!name.isEmpty()) {
            out.append(name).append(": ");
        }
        out.append(words);
        String loc = formatLocation(lat, lon, decimals);
        if (!loc.isEmpty()) {
            out.append(' ').append(loc);
        }
        if (validMessageRef(id) && id.indexOf(':') < 0) {
            out.append(" [sos:").append(id);
            if (epochSeconds > 0) {
                out.append(':').append(epochSeconds);
            }
            out.append(']');
        }
        return out.toString();
    }

    // Null when the SOS would pass maxBytes: never truncate an
    // SOS silently; the caller says so and sends nothing.
    public static String sosTextWithinLimit(String username,
                                            String body, double lat,
                                            double lon, int decimals,
                                            long epochSeconds,
                                            String id, int maxBytes) {
        String text = sosText(username, body, lat, lon, decimals,
                epochSeconds, id);
        return maxBytes > 0 && utf8Bytes(text) <= maxBytes
                ? text : null;
    }

    public static Sos parseSos(String text) {
        if (!isSosText(text)) {
            return null;
        }
        String rest = text.trim().substring(SOS_PREFIX.length()).trim();
        Sos sos = new Sos();
        int tagAt = rest.lastIndexOf("[sos:");
        if (tagAt >= 0 && rest.endsWith("]")) {
            String inside = rest.substring(tagAt + 5,
                    rest.length() - 1);
            int split = inside.lastIndexOf(':');
            String id = split < 0 ? inside
                    : inside.substring(0, split);
            if (validMessageRef(id)) {
                sos.id = id;
                if (split >= 0) {
                    try {
                        sos.epochSeconds = Long.parseLong(
                                inside.substring(split + 1));
                    } catch (NumberFormatException ignored) {
                        sos.epochSeconds = 0;
                    }
                }
                rest = rest.substring(0, tagAt).trim();
            }
        }
        double[] loc = parseLocation(rest);
        if (loc != null) {
            sos.hasLocation = true;
            sos.lat = loc[0];
            sos.lon = loc[1];
            int at = rest.indexOf("[loc:");
            int end = rest.indexOf(']', at);
            if (at >= 0 && end > at) {
                rest = (rest.substring(0, at)
                        + rest.substring(end + 1)).trim()
                        .replaceAll("\\s+", " ");
            }
        }
        int split = rest.indexOf(": ");
        if (split > 0 && split <= 32
                && looksNameStamped(rest)) {
            sos.name = rest.substring(0, split).trim();
            sos.body = rest.substring(split + 2).trim();
        } else {
            sos.body = rest;
        }
        return sos;
    }

    public static String sosDisplayText(String text) {
        Sos sos = parseSos(text);
        if (sos == null) {
            return null;
        }
        StringBuilder out = new StringBuilder("🆘 SOS");
        if (!sos.name.isEmpty()) {
            out.append(" — ").append(sos.name);
        }
        if (!sos.body.isEmpty()) {
            out.append(": ").append(expandEmojiShortcodes(sos.body));
        }
        if (sos.hasLocation) {
            out.append(" [").append(String.format(Locale.US,
                    "%.5f, %.5f", sos.lat, sos.lon)).append(']');
        }
        return out.toString();
    }

    // ---- safety timer (check-in deadline, this phone) ----
    // Pure state: the screen/alarm layer asks state(now) and
    // markAlertedIfOverdue(now); serialize() survives a restart.

    public static final long SAFETY_MIN_MS = 60000L;
    public static final long SAFETY_MAX_MS = 24L * 3600000L;
    public static final long SAFETY_DUE_SOON_MS = 300000L;

    public static final class SafetyTimer {
        private long startedAtMs;
        private long deadlineMs;
        private long durationMs;
        private boolean alerted;

        public boolean start(long nowMs, long durationMs) {
            if (durationMs < SAFETY_MIN_MS
                    || durationMs > SAFETY_MAX_MS) {
                return false;
            }
            this.startedAtMs = nowMs;
            this.durationMs = durationMs;
            this.deadlineMs = nowMs + durationMs;
            this.alerted = false;
            return true;
        }

        public void cancel() {
            startedAtMs = 0;
            deadlineMs = 0;
            durationMs = 0;
            alerted = false;
        }

        public boolean isActive() {
            return deadlineMs > 0;
        }

        // "I'm OK": same length again from now. False when off.
        public boolean checkIn(long nowMs) {
            if (!isActive()) {
                return false;
            }
            startedAtMs = nowMs;
            deadlineMs = nowMs + durationMs;
            alerted = false;
            return true;
        }

        public long remainingMs(long nowMs) {
            return isActive() ? deadlineMs - nowMs : 0;
        }

        public long deadlineMs() {
            return deadlineMs;
        }

        public long durationMs() {
            return durationMs;
        }

        // off | running | due-soon | overdue
        public String state(long nowMs) {
            if (!isActive()) {
                return "off";
            }
            long remaining = remainingMs(nowMs);
            if (remaining <= 0) {
                return "overdue";
            }
            return remaining <= SAFETY_DUE_SOON_MS
                    ? "due-soon" : "running";
        }

        // True exactly once per overdue stretch, so the caller
        // alerts once instead of every tick.
        public boolean markAlertedIfOverdue(long nowMs) {
            if (!alerted && "overdue".equals(state(nowMs))) {
                alerted = true;
                return true;
            }
            return false;
        }

        public String label(long nowMs) {
            if (!isActive()) {
                return "Safety timer off";
            }
            long remaining = remainingMs(nowMs);
            if (remaining <= 0) {
                return "Safety check overdue by "
                        + durationLabel(-remaining);
            }
            return "Safety check in " + durationLabel(remaining);
        }

        public String serialize() {
            if (!isActive()) {
                return "";
            }
            return "ST1:" + startedAtMs + ":" + deadlineMs + ":"
                    + durationMs + ":" + (alerted ? 1 : 0);
        }
    }

    private static String durationLabel(long ms) {
        long minutes = (ms + 59999L) / 60000L;
        if (minutes < 60) {
            return minutes + (minutes == 1 ? " min" : " min");
        }
        long hours = minutes / 60;
        long rest = minutes % 60;
        return rest == 0 ? hours + " h"
                : hours + " h " + rest + " min";
    }

    // Damaged/empty saved state loads as an off timer.
    public static SafetyTimer parseSafetyTimer(String serialized) {
        SafetyTimer timer = new SafetyTimer();
        if (serialized == null) {
            return timer;
        }
        String[] parts = serialized.trim().split(":");
        if (parts.length != 5 || !"ST1".equals(parts[0])) {
            return timer;
        }
        try {
            long started = Long.parseLong(parts[1]);
            long deadline = Long.parseLong(parts[2]);
            long duration = Long.parseLong(parts[3]);
            if (duration < SAFETY_MIN_MS || duration > SAFETY_MAX_MS
                    || deadline <= started) {
                return timer;
            }
            timer.startedAtMs = started;
            timer.deadlineMs = deadline;
            timer.durationMs = duration;
            timer.alerted = "1".equals(parts[4]);
        } catch (NumberFormatException ignored) {
            return new SafetyTimer();
        }
        return timer;
    }

    // ---- offline map area tiles (slippy z/x/y) ----
    // The list math for "download this area": every tile touching
    // the circle's bounding box at each zoom in range. Count
    // first, download second: over the cap the list is null,
    // never a silent partial area.

    public static final double MAX_OFFLINE_RADIUS_KM = 100.0d;
    public static final int MAX_OFFLINE_TILES = 2500;

    public static final class Tile {
        public final int z;
        public final int x;
        public final int y;

        public Tile(int z, int x, int y) {
            this.z = z;
            this.x = x;
            this.y = y;
        }

        public String key() {
            return z + "/" + x + "/" + y;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof Tile)) {
                return false;
            }
            Tile t = (Tile) other;
            return z == t.z && x == t.x && y == t.y;
        }

        @Override
        public int hashCode() {
            return (z * 1000003) ^ (x * 9176) ^ y;
        }

        @Override
        public String toString() {
            return key();
        }
    }

    private static boolean validMapCentre(double lat, double lon) {
        return !Double.isNaN(lat) && !Double.isNaN(lon)
                && !Double.isInfinite(lat) && !Double.isInfinite(lon)
                && lat >= -90.0d && lat <= 90.0d
                && lon >= -180.0d && lon <= 180.0d;
    }

    // Per-zoom tile ranges {xMinRaw, xMaxRaw, yMin, yMax}; x is
    // unwrapped so an area crossing the antimeridian still works.
    private static int[] offlineTileRange(double lat, double lon,
                                          int zoom,
                                          double radiusKm) {
        double dLat = radiusKm / 111.32d;
        double cos = Math.max(0.01d,
                Math.cos(Math.toRadians(clampLatitude(lat))));
        double dLon = radiusKm / (111.32d * cos);
        int n = 1 << zoom;
        int xMin = (int) Math.floor((lon - dLon + 180.0d) / 360.0d * n);
        int xMax = (int) Math.floor((lon + dLon + 180.0d) / 360.0d * n);
        int yMin = tileY(Math.min(90.0d, lat + dLat), zoom);
        int yMax = tileY(Math.max(-90.0d, lat - dLat), zoom);
        return new int[]{xMin, xMax, yMin, yMax};
    }

    // Exact tile count, or -1 for a bad centre/radius. Radius
    // past MAX_OFFLINE_RADIUS_KM is refused, not clamped.
    public static long offlineTileCount(double lat, double lon,
                                        int zoomMin, int zoomMax,
                                        double radiusKm) {
        if (!validMapCentre(lat, lon) || Double.isNaN(radiusKm)
                || radiusKm <= 0.0d
                || radiusKm > MAX_OFFLINE_RADIUS_KM) {
            return -1;
        }
        int lo = clampZoom(Math.min(zoomMin, zoomMax));
        int hi = clampZoom(Math.max(zoomMin, zoomMax));
        long total = 0;
        for (int z = lo; z <= hi; z++) {
            int[] range = offlineTileRange(lat, lon, z, radiusKm);
            long width = Math.min((long) (1 << z),
                    (long) range[1] - range[0] + 1);
            long height = (long) range[3] - range[2] + 1;
            total += width * height;
        }
        return total;
    }

    public static List<Tile> offlineTiles(double lat, double lon,
                                          int zoomMin, int zoomMax,
                                          double radiusKm) {
        return offlineTiles(lat, lon, zoomMin, zoomMax, radiusKm,
                MAX_OFFLINE_TILES);
    }

    // Null when invalid or over maxTiles (say so, offer a smaller
    // area/zoom). Sorted by zoom, then row, then column.
    public static List<Tile> offlineTiles(double lat, double lon,
                                          int zoomMin, int zoomMax,
                                          double radiusKm,
                                          int maxTiles) {
        long count = offlineTileCount(lat, lon, zoomMin, zoomMax,
                radiusKm);
        if (count < 0 || maxTiles <= 0 || count > maxTiles) {
            return null;
        }
        int lo = clampZoom(Math.min(zoomMin, zoomMax));
        int hi = clampZoom(Math.max(zoomMin, zoomMax));
        List<Tile> out = new ArrayList<>();
        for (int z = lo; z <= hi; z++) {
            int n = 1 << z;
            int[] range = offlineTileRange(lat, lon, z, radiusKm);
            java.util.TreeSet<Integer> xs = new java.util.TreeSet<>();
            for (int raw = range[0]; raw <= range[1]; raw++) {
                xs.add(((raw % n) + n) % n);
            }
            for (int y = range[2]; y <= range[3]; y++) {
                for (int x : xs) {
                    out.add(new Tile(z, x, y));
                }
            }
        }
        return out;
    }

    public static long estimateOfflineBytes(long tileCount,
                                            long avgTileBytes) {
        if (tileCount <= 0 || avgTileBytes <= 0) {
            return 0;
        }
        return tileCount * avgTileBytes;
    }

    public static String formatByteSize(long bytes) {
        if (bytes < 1024) {
            return Math.max(0, bytes) + " B";
        }
        if (bytes < 1024L * 1024L) {
            return String.format(Locale.US, "%.0f KB",
                    bytes / 1024.0d);
        }
        if (bytes < 1024L * 1024L * 1024L) {
            return String.format(Locale.US, "%.1f MB",
                    bytes / (1024.0d * 1024.0d));
        }
        return String.format(Locale.US, "%.2f GB",
                bytes / (1024.0d * 1024.0d * 1024.0d));
    }

    // "https://…/{z}/{x}/{y}.png" -> one tile's address, or null
    // when the template lacks a placeholder.
    public static String tileUrl(String template, Tile tile) {
        if (template == null || tile == null
                || !template.contains("{z}")
                || !template.contains("{x}")
                || !template.contains("{y}")) {
            return null;
        }
        return template.replace("{z}", Integer.toString(tile.z))
                .replace("{x}", Integer.toString(tile.x))
                .replace("{y}", Integer.toString(tile.y));
    }

    // ---- catch-up merge (dedupe by key, order kept) ----
    // Existing items first in their order, then incoming items
    // whose key was not seen (in existing or earlier incoming).
    // Items with no key are kept: no key, no safe dedupe.

    public static <T> List<T> mergeCatchUp(
            List<T> existing, List<T> incoming,
            java.util.function.Function<T, String> keyOf) {
        List<T> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        List<List<T>> both = new ArrayList<>();
        both.add(existing);
        both.add(incoming);
        for (List<T> list : both) {
            if (list == null) {
                continue;
            }
            for (T item : list) {
                if (item == null) {
                    continue;
                }
                String key = keyOf == null ? null : keyOf.apply(item);
                if (key == null || key.isEmpty() || seen.add(key)) {
                    out.add(item);
                }
            }
        }
        return out;
    }

    // ---- signed delivery receipt (server Ed25519) ----
    // MLGRC1:<ref>:<status>:<epochSeconds>:<80-char base85 sig>
    // Signed bytes: "mlg1/receipt\0<ref>\0<status>\0<epochSeconds>".
    // parseReceipt only reads the shape; a receipt means nothing
    // until verifyReceipt passes with the server public key.

    public static final String RECEIPT_PREFIX = "MLGRC1:";
    public static final String[] RECEIPT_STATUSES = {
            "queued", "relayed", "delivered", "read", "failed"};

    public static final class Receipt {
        public String ref = "";
        public String status = "";
        public long epochSeconds;
    }

    public static boolean validReceiptStatus(String status) {
        if (status == null) {
            return false;
        }
        for (String known : RECEIPT_STATUSES) {
            if (known.equals(status)) {
                return true;
            }
        }
        return false;
    }

    public static byte[] receiptSignedBody(String ref, String status,
                                           long epochSeconds) {
        return ("mlg1/receipt\0" + ref + "\0" + status + "\0"
                + epochSeconds).getBytes(StandardCharsets.UTF_8);
    }

    // Text from a signature the server made; this phone holds no
    // signing key and cannot mint receipts.
    public static String buildReceiptText(String ref, String status,
                                          long epochSeconds,
                                          byte[] signature) {
        if (!validMessageRef(ref) || !validReceiptStatus(status)
                || epochSeconds <= 0 || signature == null
                || signature.length != Mlg1.SIGNATURE_BYTES) {
            return null;
        }
        return RECEIPT_PREFIX + ref + ":" + status + ":"
                + epochSeconds + ":" + Mlg1.b85Encode(signature);
    }

    public static Receipt parseReceipt(String text) {
        if (text == null) {
            return null;
        }
        String s = text.trim();
        if (!s.startsWith(RECEIPT_PREFIX)) {
            return null;
        }
        String rest = s.substring(RECEIPT_PREFIX.length());
        int sigSplit = rest.lastIndexOf(':');
        if (sigSplit <= 0
                || rest.length() - sigSplit - 1 != 80) {
            return null;
        }
        String head = rest.substring(0, sigSplit);
        int tsSplit = head.lastIndexOf(':');
        if (tsSplit <= 0) {
            return null;
        }
        String refAndStatus = head.substring(0, tsSplit);
        int statusSplit = refAndStatus.lastIndexOf(':');
        if (statusSplit <= 0) {
            return null;
        }
        Receipt r = new Receipt();
        r.ref = refAndStatus.substring(0, statusSplit);
        r.status = refAndStatus.substring(statusSplit + 1);
        try {
            r.epochSeconds = Long.parseLong(
                    head.substring(tsSplit + 1));
        } catch (NumberFormatException bad) {
            return null;
        }
        if (!validMessageRef(r.ref)
                || !validReceiptStatus(r.status)
                || r.epochSeconds <= 0) {
            return null;
        }
        try {
            if (Mlg1.b85Decode(rest.substring(sigSplit + 1)).length
                    != Mlg1.SIGNATURE_BYTES) {
                return null;
            }
        } catch (IllegalArgumentException bad) {
            return null;
        }
        return r;
    }

    // The receipt only when the server signature checks out.
    public static Receipt verifyReceipt(String text,
                                        byte[] serverPublicKey) {
        Receipt r = parseReceipt(text);
        if (r == null || serverPublicKey == null
                || serverPublicKey.length != 32) {
            return null;
        }
        String s = text.trim();
        byte[] signature;
        try {
            signature = Mlg1.b85Decode(
                    s.substring(s.lastIndexOf(':') + 1));
        } catch (IllegalArgumentException bad) {
            return null;
        }
        return Mlg1.ed25519Verify(serverPublicKey, signature,
                receiptSignedBody(r.ref, r.status, r.epochSeconds))
                ? r : null;
    }

    public static String receiptLabel(Receipt receipt,
                                      boolean verified) {
        if (receipt == null) {
            return "";
        }
        String word = receipt.status.substring(0, 1)
                .toUpperCase(Locale.ROOT) + receipt.status.substring(1);
        return verified ? word + " ✓ verified"
                : word + " (unverified)";
    }

    // Repeat-send guard: identical plain/locked text inside this
    // window is blocked (emergencies excepted by the caller).
    public static final long REPEAT_BLOCK_MS = 30000L;

    // SOS taps coalesce: at most one SOS send per minute from
    // this phone, however often the button is tapped.
    public static final long SOS_COOLDOWN_MS = 60000L;

    public static boolean sosDue(long lastSentMs, long nowMs) {
        return lastSentMs <= 0 || nowMs - lastSentMs >= SOS_COOLDOWN_MS;
    }

    public static long sosWaitMs(long lastSentMs, long nowMs) {
        return sosDue(lastSentMs, nowMs) ? 0L
                : SOS_COOLDOWN_MS - (nowMs - lastSentMs);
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
