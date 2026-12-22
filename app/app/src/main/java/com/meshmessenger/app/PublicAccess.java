package com.meshmessenger.app;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

// Public Access: everybody makes their own account (username +
// password) and logs in over the Meshtastic mesh.  Control payloads
// (MPA1 frames) are sealed to Home Assistant's X25519 key with an
// ephemeral phone keypair; replies are sealed back and signed with
// HA's Ed25519 key, pinned on first hello.  The password never
// travels: a PBKDF2 verifier does, inside the sealed payload.
// Private/group chats then ride the MLG2 locked relay; public and
// emergency channels live under this sign-in in the UI.
public final class PublicAccess {
    public static final String PREFIX = "MPA1:";
    static final int PBKDF2_ITERATIONS = 120000;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern USERNAME =
            Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_.-]{2,23}$");

    // Same words as POLICY.md in both repos and the setup
    // web page Policy section.
    public static final String POLICY_TEXT =
            "# Policy\n"
            + "\n"
            + "Plain words. This policy covers Public Access, locked groups, the public channel, and the emergency channel, in the app and on the setup web page.\n"
            + "\n"
            + "## Privacy\n"
            + "\n"
            + "- No selling your data. No ads. No tracking.\n"
            + "- What is stored: your username, a password verifier (never your password), the chats you joined, and sealed message history in Home Assistant.\n"
            + "- Private and locked messages are locked on the mesh. The admin does not read them as part of running the network.\n"
            + "- The public channel is public. Anybody in range with a Meshtastic radio can read it. Do not put private things there.\n"
            + "- Location is off unless you turn it on or attach it to a message. When you attach it, you choose exact, approximate (about 1 km), or area only (about 11 km).\n"
            + "- Delete your account in the app (Delete my account) and your account stops working right away; nobody has to approve it. A backup of the deleted account/chat is kept on the Home Assistant computer (kept 30 days, then auto-purged with its keys and sealed history) so the admin can restore an accidental delete, or purge the backup and its sealed history for good. Messages other people already received stay on their phones.\n"
            + "\n"
            + "## Chat rules\n"
            + "\n"
            + "- No spam. No harassment. No impersonating other people.\n"
            + "- No fake emergency warnings.\n"
            + "- No flooding the mesh. The mesh is shared and slow; keep messages short and do not send the same thing over and over.\n"
            + "- No illegal use.\n"
            + "- Block anyone who bothers you. Report rule-breaking to the admin.\n"
            + "- The admin can disable or delete accounts that break these rules.\n"
            + "\n"
            + "## Admin access\n"
            + "\n"
            + "- The admin cannot silently join a private chat.\n"
            + "- If the admin needs to join a private chat, they must type a reason. It is logged, members see that the admin joined and the reason, and the admin only sees messages from then on, not past messages.\n"
            + "- Admin/head setup can be done in the app over the mesh. A Public Access account alone grants no role: the admin/head gives a one-time claim code (expires in 15 minutes, works once), the person claims it in the app, and the role is bound on the server to that account. Head/deputy roles cover their own body only. Bindings expire and can be revoked. No Home Assistant password ever travels over the mesh, and the web setup page stays local and optional.\n"
            + "\n"
            + "## Emergency channel\n"
            + "\n"
            + "- The emergency channel is not 911. It does not replace calling emergency services.\n"
            + "- Delivery is never guaranteed. A message may be delayed, lost, or never seen.\n"
            + "\n"
            + "## Your account\n"
            + "\n"
            + "- Your password and recovery code are yours to keep safe. Nobody running this network can see your password.\n"
            + "- If you lose both your password and your recovery code, your account cannot be recovered.\n"
            + "\n"
            + "## Honest limits\n"
            + "\n"
            + "- Mesh range and delivery are not guaranteed. Radios, hills, weather, and a busy mesh all affect it.\n"
            + "- Even when a message is locked, radio metadata is visible: that a radio sent something, and roughly when. Locked hides the words, not the sending.\n"
            + "- This software is provided as-is, with no warranty.\n"
            + "- Location is shared only when you tap share. SOS is not 911.\n";

    // Signup agree gate: no tick, no account.
    public static String signupAgreeProblem(boolean agreed) {
        return agreed ? null
                : "Read the policy and tick agree first.";
    }

    private PublicAccess() { }

    public static String usernameProblem(String username) {
        String name = username == null ? "" : username.trim();
        if (!USERNAME.matcher(name).matches()) {
            return "Username must be 3-24 characters: letters, "
                    + "numbers, _ . -";
        }
        String key = name.toLowerCase(Locale.ROOT);
        for (String reserved : new String[]{"admin", "administrator",
                "system", "server", "homeassistant", "meshtastic",
                "public", "emergency", "support", "root",
                "moderator", "official"}) {
            if (key.equals(reserved)) {
                return "That username is reserved.";
            }
        }
        return null;
    }

    public static byte[] randomBytes(int n) {
        byte[] out = new byte[n];
        RANDOM.nextBytes(out);
        return out;
    }

    public static byte[] verifier(String password, byte[] salt) {
        try {
            PBEKeySpec spec = new PBEKeySpec(
                    password.toCharArray(), salt, PBKDF2_ITERATIONS, 256);
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static String newRecoveryCode() {
        String alphabet = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < 12; i++) {
            if (i == 4 || i == 8) {
                out.append('-');
            }
            out.append(alphabet.charAt(RANDOM.nextInt(alphabet.length())));
        }
        return out.toString();
    }

    public static String recoveryHash(String code) {
        String clean = code.replaceAll("[^A-Za-z0-9]", "")
                .toUpperCase(Locale.ROOT);
        return hex(sha256(("mpa1/recovery/" + clean)
                .getBytes(StandardCharsets.UTF_8)));
    }

    static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String hex(byte[] data) {
        return Mlg1.hexEncode(data);
    }

    public static String proof(byte[] accountSecret, String op,
                               String username, String nonce) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(accountSecret, "HmacSHA256"));
            return hex(mac.doFinal(("mpa1/" + op + "/"
                    + username.toLowerCase(Locale.ROOT) + "/" + nonce)
                    .getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- X25519 (pure Java, RFC 7748) ------------------------------
    private static final BigInteger P = BigInteger.ONE
            .shiftLeft(255).subtract(BigInteger.valueOf(19));
    private static final BigInteger A24 = BigInteger.valueOf(121665);

    public static byte[] x25519Public(byte[] privateKey) {
        byte[] base = new byte[32];
        base[0] = 9;
        return x25519(privateKey, base);
    }

    public static byte[] x25519(byte[] privateKey, byte[] publicKey) {
        byte[] k = privateKey.clone();
        k[0] &= (byte) 248;
        k[31] &= (byte) 127;
        k[31] |= (byte) 64;
        BigInteger scalar = littleEndian(k);
        byte[] uBytes = publicKey.clone();
        uBytes[31] &= (byte) 127;
        BigInteger x1 = littleEndian(uBytes).mod(P);
        BigInteger x2 = BigInteger.ONE, z2 = BigInteger.ZERO;
        BigInteger x3 = x1, z3 = BigInteger.ONE;
        int swap = 0;
        for (int t = 254; t >= 0; t--) {
            int bit = scalar.testBit(t) ? 1 : 0;
            swap ^= bit;
            if (swap == 1) {
                BigInteger tmp = x2; x2 = x3; x3 = tmp;
                tmp = z2; z2 = z3; z3 = tmp;
            }
            swap = bit;
            BigInteger a = x2.add(z2).mod(P);
            BigInteger aa = a.multiply(a).mod(P);
            BigInteger b = x2.subtract(z2).mod(P);
            BigInteger bb = b.multiply(b).mod(P);
            BigInteger e = aa.subtract(bb).mod(P);
            BigInteger c = x3.add(z3).mod(P);
            BigInteger d = x3.subtract(z3).mod(P);
            BigInteger da = d.multiply(a).mod(P);
            BigInteger cb = c.multiply(b).mod(P);
            x3 = da.add(cb).mod(P).pow(2).mod(P);
            z3 = x1.multiply(da.subtract(cb).mod(P).pow(2)).mod(P);
            x2 = aa.multiply(bb).mod(P);
            z2 = e.multiply(aa.add(A24.multiply(e)).mod(P)).mod(P);
        }
        if (swap == 1) {
            BigInteger tmp = x2; x2 = x3; x3 = tmp;
            tmp = z2; z2 = z3; z3 = tmp;
        }
        BigInteger result = x2.multiply(z2.modPow(
                P.subtract(BigInteger.TWO), P)).mod(P);
        byte[] out = new byte[32];
        byte[] raw = result.toByteArray();
        for (int i = 0; i < raw.length && i < 32; i++) {
            out[i] = raw[raw.length - 1 - i];
        }
        return out;
    }

    private static BigInteger littleEndian(byte[] bytes) {
        byte[] reversed = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) {
            reversed[i] = bytes[bytes.length - 1 - i];
        }
        return new BigInteger(1, reversed);
    }

    // ---- MPA1 frames -------------------------------------------------
    static byte[] controlKey(byte[] shared, String info) {
        return Mlg1.hkdf(shared, null,
                ("mpa1/" + info).getBytes(StandardCharsets.UTF_8));
    }

    static byte[] sealControl(byte[] key, byte[] plaintext) {
        byte[] nonce = randomBytes(12);
        byte[] ct = Mlg1.aeadEncrypt(key, nonce, plaintext,
                "MPA1".getBytes(StandardCharsets.UTF_8));
        byte[] out = Arrays.copyOf(nonce, nonce.length + ct.length);
        System.arraycopy(ct, 0, out, nonce.length, ct.length);
        return out;
    }

    static byte[] openControl(byte[] key, byte[] sealed) {
        if (sealed == null || sealed.length < 28) {
            return null;
        }
        return Mlg1.aeadDecrypt(key, Arrays.copyOf(sealed, 12),
                Arrays.copyOfRange(sealed, 12, sealed.length),
                "MPA1".getBytes(StandardCharsets.UTF_8));
    }

    public static List<String> frames(byte[] payload, byte[] ephPublic,
                                      boolean hello) {
        String id = hex(randomBytes(4));
        List<String> out = new ArrayList<>();
        int count = Math.max(1, (payload.length + 71) / 72);
        for (int i = 0; i < count; i++) {
            int off = i * 72;
            int take = Math.min(72, payload.length - off);
            String frame = "{\"v\":1,\"id\":\"" + id + "\",\"i\":" + i
                    + ",\"n\":" + count + ",\"e\":\""
                    + (ephPublic == null ? ""
                            : Mlg1.b85Encode(ephPublic))
                    + "\",\"d\":\"" + Mlg1.b85Encode(
                            Arrays.copyOfRange(payload, off, off + take))
                    + "\"" + (hello ? ",\"h\":1" : "") + "}";
            out.add(PREFIX + frame);
        }
        return out;
    }

    // Queue one control request on the book; caller flushes frames
    // over the mesh.  Returns error text or null.
    public static String queueHello(LockedBook book) {
        String nonce = hex(randomBytes(8));
        book.publicPendingNonce = nonce;
        book.publicPendingOp = "hello";
        String payload = "{\"op\":\"hello\",\"nonce\":\"" + nonce + "\"}";
        book.publicPendingFrames.addAll(frames(
                payload.getBytes(StandardCharsets.UTF_8), null, true));
        return null;
    }

    public static String queueSealed(LockedBook book, String op,
                                     String payloadJson) {
        if (book.serverXPublicKey == null) {
            return "Not connected to the network yet. Tap Connect first.";
        }
        byte[] ephPrivate = randomBytes(32);
        byte[] ephPublic = x25519Public(ephPrivate);
        byte[] shared = x25519(ephPrivate, book.serverXPublicKey);
        book.publicPendingShared = shared;
        book.publicPendingOp = op;
        byte[] sealed = sealControl(controlKey(shared, "request"),
                payloadJson.getBytes(StandardCharsets.UTF_8));
        book.publicPendingFrames.addAll(frames(sealed, ephPublic, false));
        return null;
    }

    public static String queueAuthed(LockedBook book, String op,
                                     String extraJson) {
        if (book.publicUsername.isEmpty() || book.accountSecret == null) {
            return "Log in first.";
        }
        // Timestamped nonce: the server only accepts proofs
        // inside a 7-day window and remembers every nonce in
        // that window, so captured frames cannot be replayed.
        String nonce = (System.currentTimeMillis() / 1000L)
                + "." + hex(randomBytes(8));
        String payload = "{\"op\":\"" + op + "\",\"username\":\""
                + JsonMini.jsonEscape(book.publicUsername)
                + "\",\"nonce\":\"" + nonce + "\",\"proof\":\""
                + proof(book.accountSecret, op, book.publicUsername, nonce)
                + "\"" + (extraJson == null || extraJson.isEmpty()
                        ? "" : "," + extraJson) + "}";
        return queueSealed(book, op, payload);
    }

    // One MPA1 frame heard on the mesh.  True when the book changed.
    public static boolean onFrame(LockedBook book, String text) {
        if (text == null || !text.startsWith(PREFIX)) {
            return false;
        }
        String json = text.substring(PREFIX.length());
        String id = JsonMini.jsonString(json, "id");
        long index = JsonMini.jsonLong(json, "i", -1);
        long count = JsonMini.jsonLong(json, "n", -1);
        if (id.isEmpty() || index < 0 || count < 1 || count > 32
                || index >= count) {
            return false;
        }
        byte[] chunk;
        try {
            chunk = Mlg1.b85Decode(JsonMini.jsonString(json, "d"));
        } catch (IllegalArgumentException bad) {
            return false;
        }
        if (!id.equals(book.publicReplyId)) {
            book.publicReplyId = id;
            book.publicReplyParts.clear();
            book.publicReplyCount = (int) count;
        }
        book.publicReplyParts.put((int) index, chunk);
        if (book.publicReplyParts.size() < book.publicReplyCount) {
            return false;
        }
        java.io.ByteArrayOutputStream whole =
                new java.io.ByteArrayOutputStream();
        for (int i = 0; i < book.publicReplyCount; i++) {
            byte[] part = book.publicReplyParts.get(i);
            if (part == null) {
                return false;
            }
            whole.write(part, 0, part.length);
        }
        book.publicReplyParts.clear();
        book.publicReplyId = "";
        byte[] payload = whole.toByteArray();
        boolean hello = json.contains("\"h\":1")
                || "hello".equals(book.publicPendingOp);
        String replyJson;
        if (hello) {
            replyJson = new String(payload, StandardCharsets.UTF_8);
        } else {
            if (book.publicPendingShared == null) {
                return false;
            }
            byte[] opened = openControl(
                    controlKey(book.publicPendingShared, "reply"), payload);
            if (opened == null) {
                book.publicStatus = "Reply failed its lock check.";
                return true;
            }
            replyJson = new String(opened, StandardCharsets.UTF_8);
        }
        return applyReply(book, replyJson);
    }

    static boolean applyReply(LockedBook book, String replyJson) {
        String sigText = JsonMini.jsonString(replyJson, "sig");
        int resultAt = replyJson.indexOf("\"result\":");
        if (resultAt < 0 || sigText.isEmpty()) {
            return false;
        }
        String result = replyJson.substring(
                resultAt + "\"result\":".length(),
                replyJson.lastIndexOf(",\"sig\":"));
        byte[] signingKey = book.serverPublicKey;
        String offered = JsonMini.jsonString(result, "signing_public_key");
        if (!offered.isEmpty()) {
            byte[] offeredKey = Base64.getDecoder().decode(offered);
            if (signingKey != null
                    && !Arrays.equals(signingKey, offeredKey)) {
                book.publicStatus = "Server key changed. Not trusted.";
                return true;
            }
            signingKey = offeredKey;
        }
        if (signingKey == null) {
            return false;
        }
        byte[] body = concat("mpa1/reply\0".getBytes(StandardCharsets.UTF_8),
                canonical(result).getBytes(StandardCharsets.UTF_8));
        byte[] sig;
        try {
            sig = Mlg1.b85Decode(sigText);
        } catch (IllegalArgumentException bad) {
            return false;
        }
        if (!Mlg1.ed25519Verify(signingKey, sig, body)) {
            book.publicStatus = "Reply signature failed. Dropped.";
            return true;
        }
        book.serverPublicKey = signingKey;
        String error = JsonMini.jsonString(result, "error");
        String earlyOp = JsonMini.jsonString(result, "op");
        if (!error.isEmpty()) {
            book.publicStatus = error;
            if (earlyOp.startsWith("admin_")) {
                book.meshAdminStatus = error;
                if ("no_binding".equals(
                        JsonMini.jsonString(result, "code"))) {
                    // Role revoked/expired server-side: the admin
                    // entry disappears until a new claim.
                    book.meshRole = "";
                    book.meshRoleBody = "";
                    book.meshAdminReply = "";
                }
            }
            return true;
        }
        if (earlyOp.startsWith("admin_")) {
            return applyAdminReply(book, result);
        }
        String xKey = JsonMini.jsonString(result, "x_public_key");
        if (!xKey.isEmpty()) {
            book.serverXPublicKey = Base64.getDecoder().decode(xKey);
            book.publicTransportSlot = (int) JsonMini.jsonLong(
                    result, "transport_slot", 1);
            book.publicStatus = "Connected. Create an account or log in.";
            return true;
        }
        String salt = JsonMini.jsonString(result, "salt");
        if (!salt.isEmpty() && book.publicPendingNonce.contains("\n")) {
            String[] parts = book.publicPendingNonce.split("\n", 2);
            book.publicPendingNonce = "";
            byte[] saltBytes = Base64.getDecoder().decode(salt);
            String payload = "{\"op\":\"login\",\"username\":\""
                    + JsonMini.jsonEscape(parts[0])
                    + "\",\"verifier\":\""
                    + Base64.getEncoder().encodeToString(
                            verifier(parts[1], saltBytes)) + "\"}";
            book.publicUsername = parts[0];
            String loginError = queueSealed(book, "login", payload);
            book.publicStatus = loginError != null ? loginError
                    : "Logging in over the mesh…";
            return true;
        }
        if (result.contains("\"deleted\":true")) {
            applyDeletedAccount(book);
            return true;
        }
        String secret = JsonMini.jsonString(result, "account_secret");
        if (!secret.isEmpty()) {
            book.accountSecret = Base64.getDecoder().decode(secret);
        }
        String op = JsonMini.jsonString(result, "op");
        if ("catch_up".equals(op)) {
            return applyCatchUp(book, result);
        }
        if ("loc_poll".equals(op)) {
            StringBuilder sb = new StringBuilder("Last seen:");
            for (String obj : objectsIn(result, "roster")) {
                sb.append("\n").append(
                        JsonMini.jsonString(obj, "name"))
                        .append(" — ").append(
                                JsonMini.jsonString(obj, "status"));
            }
            book.publicStatus = sb.toString();
            return true;
        }
        if ("loc_share".equals(op) || "safety_checkin".equals(op)
                || "ha_command".equals(op)) {
            book.publicStatus = "Done over the mesh.";
            return true;
        }
        applySync(book, result);
        book.publicStatus = "Logged in as " + book.publicUsername + ".";
        return true;
    }

    // Public catch-up reply, same wire shape as restricted:
    // {group_tag, messages[{id, ts, sender_member_id, sender,
    // text, truncated?}], next_after_ts, next_after_id,
    // has_more} -- or a rate-limit error, shown plainly and
    // adding nothing.
    static boolean applyCatchUp(LockedBook book, String result) {
        String error = JsonMini.jsonString(result, "error");
        if (!error.isEmpty()) {
            book.publicStatus = error;
            return true;
        }
        LockedBook.Group group = book.groups.get(
                JsonMini.jsonString(result, "group_tag"));
        if (group == null) {
            book.publicStatus = "Catch-up reply for a chat that "
                    + "is not on this phone. Nothing added.";
            return true;
        }
        java.util.List<LockedBook.Message> incoming =
                new java.util.ArrayList<>();
        for (String obj : objectsIn(result, "messages")) {
            LockedBook.Message m = new LockedBook.Message();
            m.ts = JsonMini.jsonLong(obj, "ts",
                    JsonMini.jsonLong(obj, "timestamp", 0));
            m.text = JsonMini.jsonString(obj, "text");
            m.messageId = JsonMini.jsonLong(obj, "message_id",
                    JsonMini.jsonLong(obj, "id", 0));
            long senderId = JsonMini.jsonLong(
                    obj, "sender_member_id",
                    JsonMini.jsonLong(obj, "member_id", 0));
            String sender = JsonMini.jsonString(obj, "sender");
            if (senderId > 0) {
                m.senderMemberId = (int) senderId;
            } else {
                for (java.util.Map.Entry<Integer, String> e
                        : group.memberNames.entrySet()) {
                    if (e.getValue().equalsIgnoreCase(sender)) {
                        m.senderMemberId = e.getKey();
                    }
                }
            }
            m.outgoing = (senderId > 0
                    && senderId == group.memberId)
                    || sender.equalsIgnoreCase(book.publicUsername);
            String status = JsonMini.jsonString(obj, "status");
            m.status = !status.isEmpty() ? status
                    : m.outgoing ? "relayed by server" : "caught up";
            if (obj.contains("\"truncated\":true")
                    || JsonMini.jsonLong(obj, "truncated", 0) == 1) {
                m.status = m.status + " (truncated)";
            }
            if (m.senderMemberId > 0 && !sender.isEmpty()) {
                group.memberNames.putIfAbsent(
                        m.senderMemberId, sender);
            }
            if (!m.text.isEmpty()) {
                incoming.add(m);
            }
        }
        int added = book.mergeCatchUp(group, incoming);
        boolean hasMore = result.contains("\"has_more\":true")
                || JsonMini.jsonLong(result, "has_more", 0) == 1;
        long nextTs = JsonMini.jsonLong(result, "next_after_ts",
                JsonMini.jsonLong(result, "next_cursor_ts",
                        JsonMini.jsonLong(result, "after_ts", 0)));
        long nextId = JsonMini.jsonLong(result, "next_after_id",
                JsonMini.jsonLong(result, "next_cursor_id",
                        JsonMini.jsonLong(result, "after_id", 0)));
        book.publicStatus = "Catch-up: " + added
                + " missed message(s) added."
                + (hasMore
                        ? " More waiting \u2014 tap Catch up again."
                                + (nextTs > 0
                                        ? " (next cursor " + nextTs
                                                + ":" + nextId + ")"
                                        : "")
                        : "");
        return true;
    }

    // HA signs json.dumps(result, sort_keys=True, separators=(",",":"));
    // our result text already arrives in that exact form.
    static String canonical(String result) {
        return result;
    }

    static byte[] concat(byte[] a, byte[] b) {
        byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    // Admin/head setup reply (already signature-verified above).
    // A provisioning bundle or freshly issued claim code is the one
    // shown-once exception: it goes to memory-only fields and is
    // stripped from the stored reply, so it never persists.
    static boolean applyAdminReply(LockedBook book, String result) {
        if (result.contains("\"mesh_role\":")) {
            book.meshRole = JsonMini.jsonString(result, "mesh_role");
            book.meshRoleBody = JsonMini.jsonString(
                    result, "mesh_role_body");
        }
        String bundle = extractObject(result, "provisioning_bundle");
        String claimCode = JsonMini.jsonString(result, "claim_code");
        if (!bundle.isEmpty()) {
            book.meshAdminOnceLabel =
                    "Provisioning bundle \u2014 shown once. Give it "
                    + "only to that member, then tap Clear.";
            book.meshAdminOnceText = bundle;
        } else if (!claimCode.isEmpty()) {
            book.meshAdminOnceLabel =
                    "Claim code \u2014 shown once. Give it only to "
                    + "that person; it expires in 15 minutes.";
            book.meshAdminOnceText = claimCode;
        }
        book.meshAdminReply = stripOnceSecrets(result);
        String summary = adminSummary(result);
        book.meshAdminStatus = summary;
        book.publicStatus = summary;
        return true;
    }

    static String adminSummary(String result) {
        String message = JsonMini.jsonString(result, "message");
        if (!message.isEmpty()) {
            return message;
        }
        String kind = JsonMini.jsonString(result, "kind");
        if (!kind.isEmpty() && result.contains("\"items\":")) {
            int shown = objectsIn(result, "items").size();
            long total = JsonMini.jsonLong(result, "total", shown);
            boolean more = result.contains("\"has_more\":true");
            return kind.replace('_', ' ') + ": " + shown
                    + " shown of " + total
                    + (more ? " \u2014 tap Next page for more" : "");
        }
        if (result.contains("\"pending_bodies\":")
                || result.contains("\"public_accounts\":")) {
            return "Diagnostics (counts only): bodies "
                    + JsonMini.jsonLong(result, "bodies", 0)
                    + ", chats " + JsonMini.jsonLong(result, "chats", 0)
                    + ", members "
                    + JsonMini.jsonLong(result, "members", 0)
                    + ", Public Access accounts "
                    + JsonMini.jsonLong(result, "public_accounts", 0)
                    + ", waiting approval "
                    + JsonMini.jsonLong(result, "pending_bodies", 0)
                    + ", delete requests "
                    + JsonMini.jsonLong(
                            result, "pending_delete_requests", 0)
                    + ", backups "
                    + JsonMini.jsonLong(result, "deleted_backups", 0)
                    + ". Plain relay "
                    + (result.contains(
                            "\"plain_channel_relay\":true")
                            ? "on" : "off")
                    + ". Web setup page "
                    + (result.contains(
                            "\"web_setup_enabled\":false")
                            ? "off" : "on")
                    + ", remote access "
                    + (result.contains(
                            "\"web_remote_access\":true")
                            ? "on" : "off (local only)") + ".";
        }
        if (result.contains("\"web_setup_enabled\":")
                && result.contains("\"web_remote_access\":")) {
            return "Web setup page "
                    + (result.contains(
                            "\"web_setup_enabled\":true")
                            ? "on" : "off")
                    + ", remote access "
                    + (result.contains(
                            "\"web_remote_access\":true")
                            ? "on" : "off (local network only)")
                    + ".";
        }
        String limit = JsonMini.jsonString(result, "limit");
        String status = JsonMini.jsonString(result, "status");
        String name = JsonMini.jsonString(result, "name");
        StringBuilder sb = new StringBuilder("Done over the mesh.");
        if (!name.isEmpty()) {
            sb.append(' ').append(name);
        }
        if (!status.isEmpty()) {
            sb.append(" \u2014 ").append(status);
        }
        if (!limit.isEmpty()) {
            sb.append(' ').append(limit);
        }
        String next = JsonMini.jsonString(result, "next");
        if (!next.isEmpty()) {
            sb.append(' ').append(next);
        }
        return sb.toString();
    }

    // Exact JSON object text for "key":{...}, or "".
    static String extractObject(String json, String key) {
        int at = json.indexOf("\"" + key + "\":");
        if (at < 0) {
            return "";
        }
        int start = json.indexOf('{', at);
        if (start < 0) {
            return "";
        }
        int depth = 0;
        boolean inString = false;
        for (int j = start; j < json.length(); j++) {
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
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return json.substring(start, j + 1);
                }
            }
        }
        return "";
    }

    static String stripOnceSecrets(String result) {
        String out = result;
        String bundle = extractObject(out, "provisioning_bundle");
        if (!bundle.isEmpty()) {
            out = out.replace(bundle, "null");
        }
        String code = JsonMini.jsonString(out, "claim_code");
        if (!code.isEmpty()) {
            out = out.replace(
                    "\"claim_code\":\"" + code + "\"",
                    "\"claim_code\":\"\"");
        }
        return out;
    }

    // Server confirmed self-delete: wipe the local Public Access
    // sign-in, account secret, contacts/requests, and public
    // chats from this phone. Restricted locked groups stay.
    static void applyDeletedAccount(LockedBook book) {
        book.publicUsername = "";
        book.accountSecret = null;
        book.meshRole = "";
        book.meshRoleBody = "";
        book.meshAdminReply = "";
        book.meshAdminOnceLabel = "";
        book.meshAdminOnceText = "";
        book.publicContacts.clear();
        book.publicBlocked.clear();
        book.publicRequestsIn.clear();
        book.publicRequestsOut.clear();
        book.publicInvites.clear();
        book.groups.values().removeIf(
                g -> g.kind.startsWith("public_"));
        book.publicStatus = "Account deleted.";
    }

    static void applySync(LockedBook book, String result) {
        String username = JsonMini.jsonString(result, "username");
        if (!username.isEmpty()) {
            book.publicUsername = username;
        }
        if (result.contains("\"mesh_role\":")) {
            book.meshRole = JsonMini.jsonString(result, "mesh_role");
            book.meshRoleBody = JsonMini.jsonString(
                    result, "mesh_role_body");
            if (book.meshRole.isEmpty()) {
                book.meshAdminReply = "";
            }
        }
        book.publicContacts = stringArray(result, "contacts");
        book.publicBlocked = stringArray(result, "blocked");
        book.publicRequestsIn = stringArray(result, "requests_in");
        book.publicRequestsOut = stringArray(result, "requests_out");
        book.publicInvites.clear();
        for (String obj : objectsIn(result, "invites")) {
            book.publicInvites.add(
                    JsonMini.jsonString(obj, "group_tag") + "\t"
                    + JsonMini.jsonString(obj, "group_name") + "\t"
                    + JsonMini.jsonString(obj, "from"));
        }
        // Chats: sealed bundles open only with the account secret.
        java.util.Set<String> live = new java.util.HashSet<>();
        for (String obj : objectsIn(result, "chats")) {
            String tag = JsonMini.jsonString(obj, "group_tag");
            live.add(tag);
            String sealedText = JsonMini.jsonString(obj, "sealed_bundle");
            if (sealedText.isEmpty() || book.accountSecret == null) {
                continue;
            }
            byte[] opened = openControl(
                    controlKey(book.accountSecret, "bundle/" + tag),
                    Mlg1.b85Decode(sealedText));
            if (opened == null) {
                continue;
            }
            String bundleJson = new String(opened, StandardCharsets.UTF_8);
            String[] error = {""};
            Mlg1.Bundle bundle = Mlg1.parseBundle(bundleJson, error);
            if (bundle == null) {
                continue;
            }
            LockedBook.Group group = book.importBundle(bundle);
            group.kind = JsonMini.jsonString(obj, "kind");
            group.creator = JsonMini.jsonString(obj, "creator");
            String names = bundleJson.substring(
                    Math.max(0, bundleJson.indexOf("\"member_names\"")));
            Matcher m = Pattern.compile("\"(\\d+)\":\"([^\"]*)\"")
                    .matcher(names);
            while (m.find()) {
                group.memberNames.put(
                        Integer.parseInt(m.group(1)), m.group(2));
            }
            if ("public_private".equals(group.kind)) {
                for (String member : stringArray(obj, "members")) {
                    // Admin break-glass member does not rename the chat.
                    if (!member.equalsIgnoreCase(book.publicUsername)
                            && !member.equals("Admin")) {
                        group.name = member;
                    }
                }
            }
        }
        // Drop public chats the server no longer lists (removed/left).
        book.groups.values().removeIf(g ->
                g.kind.startsWith("public_") && !live.contains(g.tagHex));
    }

    static List<String> stringArray(String json, String key) {
        List<String> out = new ArrayList<>();
        int at = json.indexOf("\"" + key + "\":[");
        if (at < 0) {
            return out;
        }
        int end = json.indexOf(']', at);
        if (end < 0) {
            return out;
        }
        Matcher m = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"")
                .matcher(json.substring(at, end));
        boolean first = true;
        while (m.find()) {
            if (first) {
                first = false; // the key itself
                continue;
            }
            out.add(m.group(1).replace("\\\"", "\"")
                    .replace("\\\\", "\\"));
        }
        return out;
    }

    static List<String> objectsIn(String json, String key) {
        List<String> out = new ArrayList<>();
        int at = json.indexOf("\"" + key + "\":[");
        if (at < 0) {
            return out;
        }
        int i = json.indexOf('[', at);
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
}
