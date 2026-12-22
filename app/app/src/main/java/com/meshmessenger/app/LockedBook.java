package com.meshmessenger.app;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
        // Uplink message id for own messages (0 = unknown, e.g.
        // messages filed before ids were kept). Receipts and
        // own-relay matching key on this, never on text alone
        // when an id is known.
        public long messageId;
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
        // Public Access group creator username ("" otherwise).
        public String creator = "";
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
    // Admin/head setup over mesh.  Role is bound server-side to
    // this account by a one-time claim code; the app only mirrors
    // what the signed reply/sync says, and the server re-checks
    // every op.  Empty role = no admin entry in the UI.
    public String meshRole = "";
    public String meshRoleBody = "";
    // Last admin reply (lists/counts), with any shown-once bundle
    // or claim code already stripped out by PublicAccess.
    public String meshAdminReply = "";
    public String meshAdminStatus = "";
    // Shown-once bundle/claim code: memory only, never serialized,
    // never logged.  Cleared when the user taps Clear or logs out.
    public String meshAdminOnceLabel = "";
    public String meshAdminOnceText = "";
    // Local-only mute keys (usernames, "member:<id>", conversation
    // ids). Hides on this phone only; never sent anywhere.
    public final java.util.Set<String> mutedKeys =
            new LinkedHashSet<>();
    // Check-in safety timer state, persisted with the book.
    public Logic.SafetyTimer safetyTimer = new Logic.SafetyTimer();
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
        // Only emergencies may send multiple times: identical
        // locked repeat inside 60s is blocked here too.
        for (Message old : g.messages) {
            if (old.outgoing && text.equals(old.text)
                    && nowSeconds - old.ts < 30
                    && nowSeconds >= old.ts) {
                throw new IllegalArgumentException(
                        "Already sent that exact message. "
                        + "Only emergencies can repeat.");
            }
        }
        Message m = new Message();
        m.ts = nowSeconds;
        m.senderMemberId = g.memberId;
        m.text = text;
        m.outgoing = true;
        m.status = "waiting";
        java.util.List<Pending> out = sealPending(g, text, nowSeconds);
        m.messageId = out.get(0).messageId;
        g.messages.add(m);
        return out;
    }

    // Seals one uplink text into waiting Pending parts. The
    // counter is taken and advanced here; the caller must
    // persist the book before the envelopes go on the radio.
    private java.util.List<Pending> sealPending(Group g, String text,
                                                long nowSeconds) {
        long firstCounter = g.nextCounter;
        long messageId = firstCounter;
        java.util.List<String> envelopes = Mlg1.sealUplinkParts(
                g.groupKey, g.memberSecret, Mlg1.hexDecode(g.tagHex),
                g.memberId, g.epoch, firstCounter, messageId, text);
        g.nextCounter = firstCounter + envelopes.size();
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

    // ---- catch-up (restricted locked groups) ----
    // Request rides the locked uplink as plain text inside the
    // seal: MLGCATCH1:<after_ts>:<after_id> (first request,
    // no local message yet: MLGCATCH1:0:). The server answers
    // on a signed downlink (sender 0) with MLGCATCHR1:<json>,
    // json at most 597 bytes so the whole text fits the
    // 608-byte locked cap: {group_tag, messages[{id, ts,
    // sender_member_id, sender, text, truncated?}],
    // next_after_ts, next_after_id, has_more}. Neither is
    // ever filed as a chat message.
    public static final String CATCH_UP_REQUEST_PREFIX = "MLGCATCH1:";
    public static final String CATCH_UP_REPLY_PREFIX = "MLGCATCHR1:";

    // Cursor from the last local message: {after_ts, after_id}.
    public static long[] catchUpCursor(Group g) {
        long afterTs = 0;
        long afterId = 0;
        if (g != null) {
            for (Message m : g.messages) {
                if (m.ts > afterTs
                        || (m.ts == afterTs
                                && m.messageId > afterId)) {
                    afterTs = m.ts;
                    afterId = m.messageId;
                }
            }
        }
        return new long[]{afterTs, afterId};
    }

    // Seals a catch-up request as Pending only: no local chat
    // message is filed and the repeat-send block does not apply,
    // so tapping catch-up twice is harmless. Caller persists
    // (counter) then flushes pending like any locked uplink.
    public java.util.List<Pending> sealCatchUpRequest(
            Group g, long nowSeconds) {
        long[] cursor = catchUpCursor(g);
        // Exact wire form; an unknown after_id stays empty, so
        // the first request is MLGCATCH1:0: .
        String text = CATCH_UP_REQUEST_PREFIX + cursor[0] + ":"
                + (cursor[1] > 0 ? String.valueOf(cursor[1]) : "");
        return sealPending(g, text, nowSeconds);
    }

    // A verified server receipt (signature already checked by
    // the caller) marks ONLY the one outgoing message its ref
    // names exactly -- ref is tagHex:memberId:messageId -- and
    // drops that message's waiting parts. Every other message
    // and pending part is untouched. True when it matched.
    public boolean applyVerifiedReceipt(Logic.Receipt receipt) {
        if (receipt == null || receipt.ref == null) {
            return false;
        }
        String[] parts = receipt.ref.split(":", -1);
        if (parts.length != 3) {
            return false;
        }
        Group g = this.groups.get(parts[0]);
        long memberId;
        long messageId;
        try {
            memberId = Long.parseLong(parts[1]);
            messageId = Long.parseLong(parts[2]);
        } catch (NumberFormatException bad) {
            return false;
        }
        if (g == null || messageId <= 0
                || memberId != g.memberId) {
            return false;
        }
        for (Message m : g.messages) {
            if (m.outgoing && m.senderMemberId == memberId
                    && m.messageId == messageId) {
                m.status = receipt.status + " \u2713";
                this.pending.removeIf(p -> p.tagHex.equals(g.tagHex)
                        && p.messageId == messageId);
                return true;
            }
        }
        return false;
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
                boolean same = p.messageId > 0 && m.messageId > 0
                        ? m.messageId == p.messageId
                        : m.text.equals(p.text);
                if (m.outgoing && "waiting".equals(m.status) && same) {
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
        // Catch-up reply: only the server (sender 0) may send
        // one, on this signed downlink. It merges into history
        // and is never filed as chat text. A member-sent copy
        // is dropped, not shown.
        if (wholeText.startsWith(CATCH_UP_REPLY_PREFIX)
                || wholeText.startsWith(CATCH_UP_REQUEST_PREFIX)) {
            if (d.senderMemberId != 0
                    || !wholeText.startsWith(
                            CATCH_UP_REPLY_PREFIX)) {
                return Incoming.IGNORED;
            }
            return applyCatchUpReply(g, wholeText.substring(
                    CATCH_UP_REPLY_PREFIX.length()));
        }
        if (d.senderMemberId == g.memberId) {
            // Own relay: match by messageId when known. A text
            // match only counts for legacy messages whose id was
            // never kept -- identical repeats stay distinct.
            Message legacy = null;
            for (int i = g.messages.size() - 1; i >= 0; i--) {
                Message m = g.messages.get(i);
                if (!m.outgoing) {
                    continue;
                }
                if (d.messageId > 0 && m.messageId == d.messageId) {
                    m.status = "relayed by server";
                    return Incoming.OWN_RELAY;
                }
                if (legacy == null && m.messageId == 0
                        && m.text.equals(wholeText)) {
                    legacy = m;
                }
            }
            if (legacy != null) {
                legacy.messageId = d.messageId;
                legacy.status = "relayed by server";
                return Incoming.OWN_RELAY;
            }
        }
        Message m = new Message();
        m.ts = d.timestamp > 0 ? d.timestamp : nowSeconds;
        m.senderMemberId = d.senderMemberId;
        m.text = wholeText;
        m.outgoing = d.senderMemberId == g.memberId;
        m.status = m.outgoing ? "relayed by server" : "received";
        m.messageId = d.messageId;
        g.messages.add(m);
        return Incoming.FILED;
    }

    // ---- local mute + catch-up merge ----

    // Flips one mute key; returns true when it is now muted.
    // A bad key changes nothing and returns false.
    public boolean toggleMute(String key) {
        String normalized = Logic.normalizeMuteKey(key);
        if (normalized.isEmpty()) {
            return false;
        }
        if (!this.mutedKeys.remove(normalized)) {
            this.mutedKeys.add(normalized);
            return true;
        }
        return false;
    }

    public boolean isMuted(String... keys) {
        return Logic.isMuted(this.mutedKeys, keys);
    }

    // Group messages with muted senders hidden (by member id or
    // by name). Own messages always show.
    public List<Message> visibleMessages(Group g) {
        if (g == null) {
            return new ArrayList<>();
        }
        return Logic.filterUnmuted(g.messages, this.mutedKeys,
                m -> m.outgoing ? null
                        : (isMuted("member:" + m.senderMemberId)
                                ? "member:" + m.senderMemberId
                                : g.memberNames.get(
                                        m.senderMemberId)));
    }

    static String catchUpKey(Message m) {
        return m.senderMemberId + "|" + m.ts + "|"
                + (m.text == null ? "" : m.text);
    }

    // Merges catch-up/history messages into a group: duplicates
    // (same sender + messageId when known, else same sender +
    // timestamp + text) are dropped, the rest file in timestamp
    // order. A duplicate of an own waiting message still
    // upgrades its status when the catch-up copy proves the
    // server relayed it. Returns how many messages were added.
    public int mergeCatchUp(Group g, List<Message> incoming) {
        if (g == null || incoming == null || incoming.isEmpty()) {
            return 0;
        }
        int added = 0;
        for (Message m : incoming) {
            if (m == null) {
                continue;
            }
            Message existing = null;
            for (Message old : g.messages) {
                boolean sameId = m.messageId > 0
                        && old.messageId == m.messageId
                        && old.senderMemberId == m.senderMemberId;
                if (sameId || catchUpKey(old).equals(catchUpKey(m))) {
                    existing = old;
                    break;
                }
            }
            if (existing != null) {
                if (existing.messageId == 0 && m.messageId > 0) {
                    existing.messageId = m.messageId;
                }
                if (existing.outgoing
                        && ("relayed by server".equals(m.status)
                                || "delivered".equals(m.status)
                                || m.status.startsWith("delivered"))) {
                    existing.status = m.status;
                }
                continue;
            }
            g.messages.add(m);
            added++;
        }
        // Stable sort: catch-up lands in time order, equal
        // timestamps keep the order they arrived in.
        g.messages.sort((a, b) -> Long.compare(a.ts, b.ts));
        return added;
    }

    // MLGCATCHR1 payload, exact integration wire form:
    // {group_tag, messages[{id, ts, sender_member_id, sender,
    // text, truncated?}], next_after_ts, next_after_id,
    // has_more}. A reply naming another group, or json past
    // 597 bytes (608 with the prefix), is dropped whole.
    // Merged, never filed as chat text.
    Incoming applyCatchUpReply(Group g, String json) {
        if (json == null || json.getBytes(StandardCharsets.UTF_8)
                        .length > 597) {
            return Incoming.IGNORED;
        }
        String groupTag = JsonMini.jsonString(json, "group_tag");
        if (!groupTag.isEmpty() && !groupTag.equals(g.tagHex)) {
            return Incoming.IGNORED;
        }
        List<Message> incoming = new ArrayList<>();
        int truncatedCount = 0;
        for (String obj : messageObjects(json)) {
            Message m = new Message();
            m.ts = JsonMini.jsonLong(obj, "ts",
                    JsonMini.jsonLong(obj, "timestamp", 0));
            long sender = JsonMini.jsonLong(obj, "sender_member_id",
                    JsonMini.jsonLong(obj, "member_id",
                            JsonMini.jsonLong(obj, "sender", 0)));
            m.senderMemberId = (int) sender;
            m.text = JsonMini.jsonString(obj, "text");
            m.messageId = JsonMini.jsonLong(obj, "message_id",
                    JsonMini.jsonLong(obj, "id", 0));
            m.outgoing = m.senderMemberId == g.memberId
                    || obj.contains("\"outgoing\":true")
                    || JsonMini.jsonLong(obj, "out", 0) == 1;
            String status = JsonMini.jsonString(obj, "status");
            m.status = !status.isEmpty() ? status
                    : m.outgoing ? "relayed by server" : "received";
            boolean truncated = obj.contains("\"truncated\":true")
                    || JsonMini.jsonLong(obj, "truncated", 0) == 1;
            if (truncated) {
                truncatedCount++;
                m.status = m.status + " (truncated)";
            }
            String senderName = JsonMini.jsonString(obj, "sender");
            if (m.senderMemberId > 0 && !senderName.isEmpty()) {
                g.memberNames.putIfAbsent(
                        m.senderMemberId, senderName);
            }
            if (!m.text.isEmpty()) {
                incoming.add(m);
            }
        }
        int added = mergeCatchUp(g, incoming);
        boolean hasMore = json.contains("\"has_more\":true")
                || JsonMini.jsonLong(json, "has_more", 0) == 1;
        long nextTs = JsonMini.jsonLong(json, "next_after_ts",
                JsonMini.jsonLong(json, "next_cursor_ts", 0));
        long nextId = JsonMini.jsonLong(json, "next_after_id",
                JsonMini.jsonLong(json, "next_cursor_id", 0));
        g.notice = "Catch-up: " + added + " missed message(s) added."
                + (truncatedCount > 0
                        ? " " + truncatedCount
                                + " arrived truncated."
                        : "")
                + (hasMore
                        ? " More waiting \u2014 tap Catch up again."
                                + (nextTs > 0
                                        ? " (next cursor " + nextTs
                                                + ":" + nextId + ")"
                                        : "")
                        : "");
        return added > 0 ? Incoming.FILED : Incoming.NOTICE;
    }

    // Top-level {...} objects of the "messages" array (or of a
    // bare top-level array), respecting JSON strings.
    static List<String> messageObjects(String json) {
        List<String> out = new ArrayList<>();
        if (json == null) {
            return out;
        }
        int arrayAt = json.indexOf("\"messages\"");
        int i = arrayAt >= 0 ? json.indexOf('[', arrayAt)
                : json.indexOf('[');
        if (i < 0) {
            return out;
        }
        int depth = 0;
        int start = -1;
        boolean inString = false;
        for (int j = i; j < json.length(); j++) {
            char c = json.charAt(j);
            if (inString) {
                if (c == '\\') {
                    j++;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '{') {
                if (depth == 0) {
                    start = j;
                }
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0 && start >= 0) {
                    out.add(json.substring(start, j + 1));
                    start = -1;
                }
            } else if (c == ']' && depth == 0) {
                break;
            }
        }
        return out;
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
                .append(",\"muted\":\"")
                .append(JsonMini.jsonEscape(
                        Logic.serializeMuteSet(this.mutedKeys)))
                .append("\",\"safety_timer\":\"")
                .append(JsonMini.jsonEscape(this.safetyTimer == null
                        ? "" : this.safetyTimer.serialize()))
                .append("\",\"groups\":[");
        boolean firstGroup = true;
        for (Group g : this.groups.values()) {
            if (!firstGroup) {
                out.append(',');
            }
            firstGroup = false;
            out.append("{\"tag\":\"").append(g.tagHex)
                    .append("\",\"kind\":\"")
                    .append(JsonMini.jsonEscape(g.kind))
                    .append("\",\"creator\":\"")
                    .append(JsonMini.jsonEscape(g.creator))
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
                        .append(",\"message_id\":").append(m.messageId)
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
                .append("\",\"mesh_role\":\"")
                .append(JsonMini.jsonEscape(this.meshRole))
                .append("\",\"mesh_role_body\":\"")
                .append(JsonMini.jsonEscape(this.meshRoleBody))
                .append("\",\"mesh_admin_reply\":\"")
                .append(JsonMini.jsonEscape(this.meshAdminReply))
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
            book.mutedKeys.addAll(Logic.parseMuteSet(
                    JsonMini.jsonString(json, "muted")));
            book.safetyTimer = Logic.parseSafetyTimer(
                    JsonMini.jsonString(json, "safety_timer"));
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
            book.meshRole = JsonMini.jsonString(json, "mesh_role");
            book.meshRoleBody = JsonMini.jsonString(
                    json, "mesh_role_body");
            book.meshAdminReply = JsonMini.jsonString(
                    json, "mesh_admin_reply");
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
                g.creator = JsonMini.jsonString(obj, "creator");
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
                    m.messageId = JsonMini.jsonLong(
                            msgObj, "message_id", 0);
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
