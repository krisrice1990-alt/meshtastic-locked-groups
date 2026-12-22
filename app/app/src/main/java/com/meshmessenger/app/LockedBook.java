package com.meshmessenger.app;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

// The phone's locked-group book: provisioned groups (keys included),
// their message blocks, uplink counters, replay window and waiting
// uplinks. Pure Java so it is unit-testable; LockedStore encrypts
// the serialized book with an Android KeyStore key before it ever
// touches storage, so group keys and member secrets are never
// stored or logged in plain text.
public final class LockedBook {
    public static final class Message {
        public long ts;
        public int senderMemberId;
        public String text = "";
        public boolean outgoing;
        public String status = "";
    }

    public static final class Group {
        public String tagHex = "";
        public String name = "";
        public int epoch;
        public byte[] groupKey;
        public int memberId;
        public String memberName = "";
        public byte[] memberSecret;
        public byte[] serverPublicKey;
        // Body channel slot from the bundle; uplinks for this
        // group go out on this slot.  Old groups default to the
        // old single transport slot (see deserialize).
        public int channelSlot = 1;
        public long nextCounter = 1;
        public long maxSeenDownlink = 0;
        public final List<Long> seenDownlinks = new ArrayList<>();
        public final List<Message> messages = new ArrayList<>();
        public final Map<Integer, String> memberNames = new LinkedHashMap<>();
        public String notice = "";
        // group (locked section) | public_private | public_group
        public String kind = "group";
    }

    public static final class Pending {
        public String tagHex = "";
        public int channelSlot = 1;
        public String envelope = "";
        public String text = "";
        public long ts;
        public long messageId;
    }

    // Part reassembly for signed downlinks. Bounded: at most 64
    // sets, incomplete sets expire after 10 minutes, a conflicting
    // part drops the whole set. Nothing partial is ever filed.
    static final class PartAssembler {
        static final long TIMEOUT_SECONDS = 600;
        static final int MAX_SETS = 64;
        final Map<String, Object[]> sets = new LinkedHashMap<>();
        long droppedSets = 0;
        long expiredSets = 0;

        // Returns whole message bytes on completion, else null.
        byte[] add(String key, int partIndex, int partCount,
                   byte[] chunk, long nowSeconds) {
            java.util.Iterator<Map.Entry<String, Object[]>> it =
                    sets.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Object[]> e = it.next();
                if (nowSeconds - (Long) e.getValue()[2]
                        > TIMEOUT_SECONDS) {
                    it.remove();
                    expiredSets++;
                }
            }
            if (partCount < 1 || partCount > Mlg1.MAX_PARTS
                    || partIndex < 0 || partIndex >= partCount
                    || chunk.length > Mlg1.MAX_DOWNLINK_CHUNK) {
                sets.remove(key);
                droppedSets++;
                return null;
            }
            Object[] entry = sets.get(key);
            if (entry == null) {
                if (sets.size() >= MAX_SETS) {
                    String oldest = sets.keySet().iterator().next();
                    sets.remove(oldest);
                    expiredSets++;
                }
                entry = new Object[]{partCount,
                        new java.util.HashMap<Integer, byte[]>(),
                        nowSeconds, 0};
                sets.put(key, entry);
            }
            if ((Integer) entry[0] != partCount) {
                sets.remove(key);
                droppedSets++;
                return null;
            }
            @SuppressWarnings("unchecked")
            Map<Integer, byte[]> parts =
                    (Map<Integer, byte[]>) entry[1];
            byte[] existing = parts.get(partIndex);
            if (existing != null) {
                if (java.util.Arrays.equals(existing, chunk)) {
                    return null; // duplicate part
                }
                sets.remove(key); // conflicting part kills the set
                droppedSets++;
                return null;
            }
            parts.put(partIndex, chunk);
            entry[3] = (Integer) entry[3] + chunk.length;
            if ((Integer) entry[3] > Mlg1.MAX_MESSAGE_BYTES) {
                sets.remove(key);
                droppedSets++;
                return null;
            }
            if (parts.size() < partCount) {
                return null;
            }
            java.io.ByteArrayOutputStream whole =
                    new java.io.ByteArrayOutputStream();
            for (int i = 0; i < partCount; i++) {
                byte[] part = parts.get(i);
                whole.write(part, 0, part.length);
            }
            sets.remove(key);
            return whole.toByteArray();
        }
    }

    final PartAssembler downlinkParts = new PartAssembler();
    public long forgedRelayDropped = 0;
    public byte[] serverPublicKey;

    public final Map<String, Group> groups = new LinkedHashMap<>();
    public final List<Pending> pending = new ArrayList<>();
    // Legacy single transport slot (pre channel-assignment).
    // Kept only to migrate old groups; new groups carry their
    // own slot from their bundle.
    public int transportChannel = -1;
    // Public Access sign-in state (separate from locked groups).
    public String publicUsername = "";
    public byte[] accountSecret;
    public byte[] serverXPublicKey;
    public int publicTransportSlot = 1;
    public String publicStatus = "";
    public java.util.List<String> publicContacts = new ArrayList<>();
    public java.util.List<String> publicBlocked = new ArrayList<>();
    public java.util.List<String> publicRequestsIn = new ArrayList<>();
    public java.util.List<String> publicRequestsOut = new ArrayList<>();
    public java.util.List<String> publicInvites = new ArrayList<>();
    public final java.util.List<String> publicPendingFrames =
            new ArrayList<>();
    public String publicPendingOp = "";
    public String publicPendingNonce = "";
    public byte[] publicPendingShared;
    public String publicReplyId = "";
    public int publicReplyCount = 0;
    public final java.util.Map<Integer, byte[]> publicReplyParts =
            new java.util.HashMap<>();

    public Group importBundle(Mlg1.Bundle b) {
        Group g = this.groups.get(b.groupTagHex);
        if (g == null) {
            g = new Group();
            g.tagHex = b.groupTagHex;
            this.groups.put(b.groupTagHex, g);
        }
        g.name = b.groupName;
        g.epoch = b.epoch;
        g.groupKey = b.groupKey;
        g.memberId = b.memberId;
        g.memberName = b.memberName;
        g.memberSecret = b.memberSecret;
        g.serverPublicKey = b.serverPublicKey;
        g.channelSlot = b.channelSlot;
        this.serverPublicKey = b.serverPublicKey;
        g.notice = "";
        if (!b.memberName.isEmpty()) {
            g.memberNames.put(b.memberId, b.memberName);
        }
        return g;
    }

    public void removeGroup(String tagHex) {
        this.groups.remove(tagHex);
        this.pending.removeIf(p -> p.tagHex.equals(tagHex));
    }

    // Seals one locked message and files the local copy. The counter
    // is taken from the group and advanced here; the caller must
    // persist the book before the envelope goes on the radio, so a
    // restart can never reuse a counter.
    public java.util.List<Pending> sealOutgoing(Group g, String rawText,
                                                long nowSeconds) {
        // Wire/history form is the shortcode (:smile:); screens
        // expand it. Cap is checked on the wire form.
        String text = Logic.encodeEmojiShortcodes(
                rawText == null ? "" : rawText);
        byte[] plain = text.getBytes(StandardCharsets.UTF_8);
        if (plain.length == 0) {
            throw new IllegalArgumentException("Type a message first.");
        }
        if (plain.length > Mlg1.MAX_MESSAGE_BYTES) {
            throw new IllegalArgumentException("Too long for one locked "
                    + "message: " + plain.length + " bytes, max "
                    + Mlg1.MAX_MESSAGE_BYTES + " bytes. Shorten it.");
        }
        long firstCounter = g.nextCounter;
        long messageId = firstCounter;
        java.util.List<String> envelopes = Mlg1.sealUplinkParts(
                g.groupKey, g.memberSecret, Mlg1.hexDecode(g.tagHex),
                g.memberId, g.epoch, firstCounter, messageId, text);
        g.nextCounter = firstCounter + envelopes.size();
        Message m = new Message();
        m.ts = nowSeconds;
        m.senderMemberId = g.memberId;
        m.text = text;
        m.outgoing = true;
        m.status = "waiting";
        g.messages.add(m);
        java.util.List<Pending> out = new ArrayList<>();
        for (String envelope : envelopes) {
            Pending p = new Pending();
            p.tagHex = g.tagHex;
            p.channelSlot = g.channelSlot;
            p.envelope = envelope;
            p.text = text;
            p.ts = nowSeconds;
            p.messageId = messageId;
            this.pending.add(p);
            out.add(p);
        }
        return out;
    }

    public void markPendingSent(Pending p) {
        this.pending.remove(p);
        Group g = this.groups.get(p.tagHex);
        boolean moreParts = false;
        for (Pending q : this.pending) {
            if (q.tagHex.equals(p.tagHex)
                    && q.messageId == p.messageId) {
                moreParts = true;
                break;
            }
        }
        if (g != null && !moreParts) {
            for (int i = g.messages.size() - 1; i >= 0; i--) {
                Message m = g.messages.get(i);
                if (m.outgoing && "waiting".equals(m.status)
                        && m.text.equals(p.text)) {
                    m.status = "sent to radio";
                    break;
                }
            }
        }
    }

    public enum Incoming {
        FILED, OWN_RELAY, DUPLICATE, IGNORED, KEY_UPDATED, NOTICE
    }

    // Handles one MLG1 envelope heard on the mesh. Raw envelope text
    // is never filed anywhere; uplinks and other groups are ignored,
    // downlinks open only for provisioned groups at the current
    // epoch, key updates rotate this phone's group key.
    public Incoming onEnvelope(String text, long nowSeconds) {
        Mlg1.Envelope e;
        try {
            e = Mlg1.parse(text);
        } catch (IllegalArgumentException bad) {
            return Incoming.IGNORED;
        }
        if (e == null) {
            return Incoming.IGNORED;
        }
        Group g = this.groups.get(Mlg1.hexEncode(e.groupTag));
        if (g == null) {
            return Incoming.IGNORED; // not one of this person's groups
        }
        if (e.kind == Mlg1.KIND_UPLINK) {
            return Incoming.IGNORED; // members read the server downlink
        }
        if (e.kind == Mlg1.KIND_KEY_UPDATE) {
            if (e.memberId != g.memberId || e.epoch <= g.epoch) {
                return Incoming.IGNORED;
            }
            byte[] newKey = Mlg1.openKeyUpdate(e, g.memberSecret);
            if (newKey == null) {
                return Incoming.IGNORED;
            }
            g.groupKey = newKey;
            g.epoch = e.epoch;
            g.notice = "Group key updated by the server (epoch "
                    + e.epoch + ").";
            return Incoming.KEY_UPDATED;
        }
        // Downlink: server signature verified before anything is
        // trusted or recorded. A member-forged relay (group key
        // only) is dropped with a counter and a plain notice.
        if (e.epoch > g.epoch) {
            g.notice = "A locked message arrived with a newer group key "
                    + "than this phone has. This phone missed a key "
                    + "update — ask the admin to re-send it or "
                    + "re-provision this phone.";
            return Incoming.NOTICE;
        }
        if (e.epoch < g.epoch) {
            return Incoming.IGNORED; // old epoch, rejected
        }
        byte[] pub = g.serverPublicKey != null
                ? g.serverPublicKey : this.serverPublicKey;
        Mlg1.Downlink d = Mlg1.openDownlink(e, g.groupKey, pub);
        if (d == null) {
            this.forgedRelayDropped++;
            g.notice = "Dropped a locked message that was not "
                    + "signed by the server. It was not shown.";
            return Incoming.NOTICE;
        }
        if (g.seenDownlinks.contains(e.counter)
                || (g.maxSeenDownlink > 0
                        && e.counter < g.maxSeenDownlink - 128)) {
            return Incoming.DUPLICATE; // replay / ancient duplicate
        }
        g.seenDownlinks.add(e.counter);
        if (g.seenDownlinks.size() > 256) {
            g.seenDownlinks.remove(0);
        }
        g.maxSeenDownlink = Math.max(g.maxSeenDownlink, e.counter);
        byte[] whole = this.downlinkParts.add(
                g.tagHex + ":" + d.messageId, d.partIndex, d.partCount,
                d.chunk, nowSeconds);
        if (whole == null) {
            return Incoming.IGNORED; // waiting for more parts
        }
        String wholeText = new String(whole, StandardCharsets.UTF_8);
        if (d.senderMemberId == g.memberId) {
            for (int i = g.messages.size() - 1; i >= 0; i--) {
                Message m = g.messages.get(i);
                if (m.outgoing && m.text.equals(wholeText)) {
                    m.status = "relayed by server";
                    return Incoming.OWN_RELAY;
                }
            }
        }
        Message m = new Message();
        m.ts = d.timestamp > 0 ? d.timestamp : nowSeconds;
        m.senderMemberId = d.senderMemberId;
        m.text = wholeText;
        m.outgoing = d.senderMemberId == g.memberId;
        m.status = m.outgoing ? "relayed by server" : "received";
        g.messages.add(m);
        return Incoming.FILED;
    }

    public String senderLabel(Group g, Message m) {
        if (m.outgoing) {
            return "You";
        }
        String name = g.memberNames.get(m.senderMemberId);
        if ((name == null || name.isEmpty()) && m.text != null
                && (m.text.startsWith("Admin joined this chat.")
                    || m.text.equals("Admin left this chat."))) {
            return "Admin";
        }
        return name == null || name.isEmpty()
                ? "Member " + m.senderMemberId : name;
    }

    // ---- serialization (encrypted by LockedStore before storage) --

    public String serialize() {
        StringBuilder out = new StringBuilder();
        out.append("{\"transport\":").append(this.transportChannel)
                .append(",\"server_public_key\":\"")
                .append(this.serverPublicKey == null ? ""
                        : Base64.getEncoder().encodeToString(
                                this.serverPublicKey))
                .append("\",\"forged_dropped\":")
                .append(this.forgedRelayDropped)
                .append(",\"groups\":[");
        boolean firstGroup = true;
        for (Group g : this.groups.values()) {
            if (!firstGroup) {
                out.append(',');
            }
            firstGroup = false;
            out.append("{\"tag\":\"").append(g.tagHex)
                    .append("\",\"kind\":\"")
                    .append(JsonMini.jsonEscape(g.kind))
                    .append("\",\"name\":\"")
                    .append(JsonMini.jsonEscape(g.name))
                    .append("\",\"epoch\":").append(g.epoch)
                    .append(",\"channel_slot\":").append(g.channelSlot)
                    .append(",\"group_key\":\"")
                    .append(Base64.getEncoder().encodeToString(g.groupKey))
                    .append("\",\"member_id\":").append(g.memberId)
                    .append(",\"member_name\":\"")
                    .append(JsonMini.jsonEscape(g.memberName))
                    .append("\",\"member_secret\":\"")
                    .append(Base64.getEncoder()
                            .encodeToString(g.memberSecret))
                    .append("\",\"next_counter\":").append(g.nextCounter)
                    .append(",\"max_seen\":").append(g.maxSeenDownlink)
                    .append(",\"seen\":\"");
            for (int i = 0; i < g.seenDownlinks.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                out.append(g.seenDownlinks.get(i));
            }
            out.append("\",\"notice\":\"")
                    .append(JsonMini.jsonEscape(g.notice))
                    .append("\",\"member_names\":\"");
            boolean firstName = true;
            for (Map.Entry<Integer, String> e : g.memberNames.entrySet()) {
                if (!firstName) {
                    out.append('\n');
                }
                firstName = false;
                out.append(e.getKey()).append('\t')
                        .append(e.getValue().replace('\t', ' ')
                                .replace('\n', ' '));
            }
            out.append("\",\"messages\":[");
            boolean firstMsg = true;
            for (Message m : g.messages) {
                if (!firstMsg) {
                    out.append(',');
                }
                firstMsg = false;
                out.append("{\"ts\":").append(m.ts)
                        .append(",\"sender\":").append(m.senderMemberId)
                        .append(",\"out\":").append(m.outgoing ? 1 : 0)
                        .append(",\"status\":\"")
                        .append(JsonMini.jsonEscape(m.status))
                        .append("\",\"text\":\"")
                        .append(JsonMini.jsonEscape(m.text))
                        .append("\"}");
            }
            out.append("]}");
        }
        out.append("],\"pending\":[");
        boolean firstPending = true;
        for (Pending p : this.pending) {
            if (!firstPending) {
                out.append(',');
            }
            firstPending = false;
            out.append("{\"tag\":\"").append(p.tagHex)
                    .append("\",\"channel_slot\":").append(p.channelSlot)
                    .append(",\"message_id\":").append(p.messageId)
                    .append(",\"ts\":").append(p.ts)
                    .append(",\"envelope\":\"")
                    .append(JsonMini.jsonEscape(p.envelope))
                    .append("\",\"text\":\"")
                    .append(JsonMini.jsonEscape(p.text))
                    .append("\"}");
        }
        out.append("],\"public_username\":\"")
                .append(JsonMini.jsonEscape(this.publicUsername))
                .append("\",\"account_secret\":\"")
                .append(this.accountSecret == null ? ""
                        : Base64.getEncoder().encodeToString(
                                this.accountSecret))
                .append("\",\"server_x_public_key\":\"")
                .append(this.serverXPublicKey == null ? ""
                        : Base64.getEncoder().encodeToString(
                                this.serverXPublicKey))
                .append("\",\"public_transport_slot\":")
                .append(this.publicTransportSlot)
                .append(",\"public_contacts\":\"")
                .append(JsonMini.jsonEscape(
                        String.join("\n", this.publicContacts)))
                .append("\",\"public_blocked\":\"")
                .append(JsonMini.jsonEscape(
                        String.join("\n", this.publicBlocked)))
                .append("\",\"public_requests_in\":\"")
                .append(JsonMini.jsonEscape(
                        String.join("\n", this.publicRequestsIn)))
                .append("\",\"public_requests_out\":\"")
                .append(JsonMini.jsonEscape(
                        String.join("\n", this.publicRequestsOut)))
                .append("\",\"public_invites\":\"")
                .append(JsonMini.jsonEscape(
                        String.join("\n", this.publicInvites)))
                .append("\"}");
        return out.toString();
    }

    private static java.util.List<String> splitLines(String text) {
        java.util.List<String> out = new ArrayList<>();
        if (text != null && !text.isEmpty()) {
            for (String line : text.split("\n")) {
                if (!line.isEmpty()) {
                    out.add(line);
                }
            }
        }
        return out;
    }

    // Tolerant load: a damaged book loads as empty rather than
    // crashing the app; groups can be re-provisioned.
    public static LockedBook deserialize(String json) {
        LockedBook book = new LockedBook();
        if (json == null || json.isEmpty()) {
            return book;
        }
        try {
            book.transportChannel =
                    (int) JsonMini.jsonLong(json, "transport", -1);
            String serverKey = JsonMini.jsonString(
                    json, "server_public_key");
            if (!serverKey.isEmpty()) {
                try {
                    byte[] decoded = Base64.getDecoder().decode(serverKey);
                    if (decoded.length == 32) {
                        book.serverPublicKey = decoded;
                    }
                } catch (IllegalArgumentException ignored) { }
            }
            book.forgedRelayDropped = JsonMini.jsonLong(
                    json, "forged_dropped", 0);
            book.publicUsername = JsonMini.jsonString(
                    json, "public_username");
            String accountSecret = JsonMini.jsonString(
                    json, "account_secret");
            if (!accountSecret.isEmpty()) {
                try {
                    book.accountSecret = Base64.getDecoder()
                            .decode(accountSecret);
                } catch (IllegalArgumentException ignored) { }
            }
            String serverX = JsonMini.jsonString(
                    json, "server_x_public_key");
            if (!serverX.isEmpty()) {
                try {
                    book.serverXPublicKey = Base64.getDecoder()
                            .decode(serverX);
                } catch (IllegalArgumentException ignored) { }
            }
            book.publicTransportSlot = (int) JsonMini.jsonLong(
                    json, "public_transport_slot", 1);
            book.publicContacts = splitLines(JsonMini.jsonString(
                    json, "public_contacts"));
            book.publicBlocked = splitLines(JsonMini.jsonString(
                    json, "public_blocked"));
            book.publicRequestsIn = splitLines(JsonMini.jsonString(
                    json, "public_requests_in"));
            book.publicRequestsOut = splitLines(JsonMini.jsonString(
                    json, "public_requests_out"));
            book.publicInvites = splitLines(JsonMini.jsonString(
                    json, "public_invites"));
            for (String obj : splitObjects(json, "\"tag\"")) {
                // Pending entries also carry "tag"; they are parsed
                // below from the pending section only.
                if (!obj.contains("\"group_key\"")) {
                    continue;
                }
                Group g = new Group();
                g.tagHex = JsonMini.jsonString(obj, "tag");
                String kind = JsonMini.jsonString(obj, "kind");
                g.kind = kind.isEmpty() ? "group" : kind;
                g.name = JsonMini.jsonString(obj, "name");
                g.epoch = (int) JsonMini.jsonLong(obj, "epoch", 0);
                long slot = JsonMini.jsonLong(obj, "channel_slot", -1);
                g.channelSlot = slot >= 0 && slot <= 7 ? (int) slot
                        : (book.transportChannel >= 0
                                && book.transportChannel <= 7
                                ? book.transportChannel : 1);
                g.groupKey = Base64.getDecoder().decode(
                        JsonMini.jsonString(obj, "group_key"));
                g.memberId = (int) JsonMini.jsonLong(
                        obj, "member_id", 0);
                g.memberName = JsonMini.jsonString(obj, "member_name");
                g.memberSecret = Base64.getDecoder().decode(
                        JsonMini.jsonString(obj, "member_secret"));
                String groupServerKey = JsonMini.jsonString(
                        obj, "server_public_key");
                if (!groupServerKey.isEmpty()) {
                    try {
                        byte[] decoded = Base64.getDecoder()
                                .decode(groupServerKey);
                        if (decoded.length == 32) {
                            g.serverPublicKey = decoded;
                        }
                    } catch (IllegalArgumentException ignored) { }
                }
                g.nextCounter = Math.max(1,
                        JsonMini.jsonLong(obj, "next_counter", 1));
                g.maxSeenDownlink =
                        JsonMini.jsonLong(obj, "max_seen", 0);
                String seen = JsonMini.jsonString(obj, "seen");
                if (!seen.isEmpty()) {
                    for (String part : seen.split(",")) {
                        try {
                            g.seenDownlinks.add(Long.parseLong(part.trim()));
                        } catch (NumberFormatException ignored) { }
                    }
                }
                g.notice = JsonMini.jsonString(obj, "notice");
                String names = JsonMini.jsonString(obj, "member_names");
                if (!names.isEmpty()) {
                    for (String line : names.split("\n")) {
                        int tab = line.indexOf('\t');
                        if (tab > 0) {
                            try {
                                g.memberNames.put(Integer.parseInt(
                                        line.substring(0, tab)),
                                        line.substring(tab + 1));
                            } catch (NumberFormatException ignored) { }
                        }
                    }
                }
                for (String msgObj : splitObjects(obj, "\"sender\"")) {
                    Message m = new Message();
                    m.ts = JsonMini.jsonLong(msgObj, "ts", 0);
                    m.senderMemberId = (int) JsonMini.jsonLong(
                            msgObj, "sender", 0);
                    m.outgoing = JsonMini.jsonLong(msgObj, "out", 0) == 1;
                    m.status = JsonMini.jsonString(msgObj, "status");
                    m.text = JsonMini.jsonString(msgObj, "text");
                    g.messages.add(m);
                }
                if (g.tagHex.length() == 8 && g.groupKey.length == 32
                        && g.memberSecret.length == 32) {
                    if (g.serverPublicKey == null
                            && book.serverPublicKey == null) {
                        g.notice = "This group was set up before "
                                + "signed relays. Ask the admin for a "
                                + "fresh bundle so this phone can "
                                + "verify server messages.";
                    }
                    book.groups.put(g.tagHex, g);
                }
            }
            int pendingAt = json.indexOf("\"pending\"");
            if (pendingAt >= 0) {
                for (String obj : splitObjects(
                        json.substring(pendingAt), "\"envelope\"")) {
                    Pending p = new Pending();
                    p.tagHex = JsonMini.jsonString(obj, "tag");
                    long pslot = JsonMini.jsonLong(
                            obj, "channel_slot", -1);
                    LockedBook.Group pg = book.groups.get(p.tagHex);
                    p.channelSlot = pslot >= 0 && pslot <= 7
                            ? (int) pslot
                            : (pg != null ? pg.channelSlot : 1);
                    p.ts = JsonMini.jsonLong(obj, "ts", 0);
                    p.messageId = JsonMini.jsonLong(
                            obj, "message_id", 0);
                    p.envelope = JsonMini.jsonString(obj, "envelope");
                    p.text = JsonMini.jsonString(obj, "text");
                    if (!p.envelope.isEmpty()
                            && book.groups.containsKey(p.tagHex)) {
                        book.pending.add(p);
                    }
                }
            }
        } catch (Exception e) {
            return new LockedBook();
        }
        return book;
    }

    // Splits out {...} objects that contain the marker key, at any
    // nesting level, respecting JSON strings.
    static List<String> splitObjects(String json, String marker) {
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < json.length()) {
            int at = json.indexOf(marker, i);
            if (at < 0) {
                break;
            }
            int start = json.lastIndexOf('{', at);
            if (start < 0) {
                break;
            }
            int depth = 0;
            boolean inString = false;
            boolean escaped = false;
            int end = -1;
            for (int j = start; j < json.length(); j++) {
                char c = json.charAt(j);
                if (inString) {
                    if (escaped) {
                        escaped = false;
                    } else if (c == '\\') {
                        escaped = true;
                    } else if (c == '"') {
                        inString = false;
                    }
                } else if (c == '"') {
                    inString = true;
                } else if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        end = j;
                        break;
                    }
                }
            }
            if (end < 0) {
                break;
            }
            out.add(json.substring(start, end + 1));
            i = end + 1;
        }
        return out;
    }
}
