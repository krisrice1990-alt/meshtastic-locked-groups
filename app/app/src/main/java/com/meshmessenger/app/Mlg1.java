package com.meshmessenger.app;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

// MLG2 locked-group wire protocol, exactly as the node-network
// server integration defines it (docs/PROTOCOL.md there):
// MLG2:<base85(header || nonce || ChaCha20-Poly1305 ciphertext+tag
//              || Ed25519 signature on downlinks)>
// Downlinks are signed by the server: the group key alone would
// let any member forge a relay with another member's name, so an
// unsigned or bad-signature relay is dropped, never shown.
// Pure Java, no dependencies: platform ChaCha20-Poly1305 needs
// API 28 and this app supports API 26, so the AEAD, HKDF-SHA256
// and base85 are implemented here and proven against independent
// test vectors in tests/LockedChecks.java.
public final class Mlg1 {
    private Mlg1() {
    }

    public static final String PREFIX = "MLG2:";
    public static final int KIND_UPLINK = 1;
    public static final int KIND_DOWNLINK = 2;
    public static final int KIND_KEY_UPDATE = 3;
    public static final int MAX_PLAINTEXT = 114;
    // Signed downlink chunk: 114 - 64 signature - 12 meta = 38.
    public static final int MAX_DOWNLINK_CHUNK = 38;
    public static final int MAX_UPLINK_CHUNK = 108;
    public static final int MAX_PARTS = 16;
    public static final int MAX_MESSAGE_BYTES =
            MAX_PARTS * MAX_DOWNLINK_CHUNK; // 608, both directions
    public static final int SIGNATURE_BYTES = 64;

    public static final class Envelope {
        public int kind;
        public byte[] groupTag;
        public int memberId;
        public int epoch;
        public long counter;
        public byte[] nonce;
        public byte[] ciphertext; // includes 16-byte Poly1305 tag
        public byte[] signature; // downlinks only, else empty
        public byte[] header;
    }

    public static boolean isEnvelopeText(String text) {
        return text != null && text.startsWith(PREFIX);
    }

    // ---- keys ----------------------------------------------------

    static byte[] hkdf(byte[] ikm, byte[] salt, byte[] info) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            byte[] realSalt = salt == null ? new byte[32] : salt;
            mac.init(new SecretKeySpec(realSalt, "HmacSHA256"));
            byte[] prk = mac.doFinal(ikm);
            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            mac.update(info);
            mac.update((byte) 1);
            return mac.doFinal(); // 32 bytes, one expand block
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] concat(byte[]... parts) {
        int len = 0;
        for (byte[] p : parts) {
            len += p.length;
        }
        byte[] out = new byte[len];
        int off = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, off, p.length);
            off += p.length;
        }
        return out;
    }

    private static byte[] u16(int v) {
        return new byte[]{(byte) (v >> 8), (byte) v};
    }

    public static byte[] uplinkKey(byte[] groupKey, byte[] memberSecret,
                                   byte[] groupTag, int memberId, int epoch) {
        return hkdf(memberSecret, groupKey, concat(
                "mlg2/uplink/".getBytes(StandardCharsets.UTF_8),
                groupTag, u16(memberId), u16(epoch)));
    }

    public static byte[] downlinkKey(byte[] groupKey, byte[] groupTag,
                                     int epoch) {
        return hkdf(groupKey, null, concat(
                "mlg2/downlink/".getBytes(StandardCharsets.UTF_8),
                groupTag, u16(epoch)));
    }

    public static byte[] keyUpdateKey(byte[] memberSecret, byte[] groupTag,
                                      int memberId, int epoch) {
        return hkdf(memberSecret, null, concat(
                "mlg2/key-update/".getBytes(StandardCharsets.UTF_8),
                groupTag, u16(memberId), u16(epoch)));
    }

    // ---- seal / open ----------------------------------------------

    private static byte[] header(int kind, byte[] groupTag, int memberId,
                                 int epoch, long counter) {
        byte[] h = new byte[14];
        h[0] = 2;
        h[1] = (byte) kind;
        System.arraycopy(groupTag, 0, h, 2, 4);
        h[6] = (byte) (memberId >> 8);
        h[7] = (byte) memberId;
        h[8] = (byte) (epoch >> 8);
        h[9] = (byte) epoch;
        h[10] = (byte) (counter >> 24);
        h[11] = (byte) (counter >> 16);
        h[12] = (byte) (counter >> 8);
        h[13] = (byte) counter;
        return h;
    }

    public static String seal(int kind, byte[] groupTag, int memberId,
                              int epoch, long counter, byte[] key,
                              byte[] plaintext) {
        byte[] nonce = new byte[12];
        new SecureRandom().nextBytes(nonce);
        return sealWithNonce(kind, groupTag, memberId, epoch, counter,
                key, plaintext, nonce);
    }

    static String sealWithNonce(int kind, byte[] groupTag, int memberId,
                                int epoch, long counter, byte[] key,
                                byte[] plaintext, byte[] nonce) {
        if (groupTag == null || groupTag.length != 4) {
            throw new IllegalArgumentException("group_tag must be 4 bytes");
        }
        if (plaintext.length > MAX_PLAINTEXT) {
            throw new IllegalArgumentException("message too long: "
                    + plaintext.length + " bytes, max " + MAX_PLAINTEXT);
        }
        byte[] header = header(kind, groupTag, memberId, epoch, counter);
        byte[] ct = aeadEncrypt(key, nonce, plaintext, header);
        return PREFIX + b85Encode(concat(header, nonce, ct));
    }

    // Splits one whole message into uplink part envelopes.
    // Counters run firstCounter, +1, ... one per part; messageId
    // ties the parts together at the server.
    public static java.util.List<String> sealUplinkParts(
            byte[] groupKey, byte[] memberSecret, byte[] groupTag,
            int memberId, int epoch, long firstCounter, long messageId,
            String text) {
        byte[] plain = text.getBytes(StandardCharsets.UTF_8);
        if (plain.length == 0) {
            throw new IllegalArgumentException("Type a message first.");
        }
        if (plain.length > MAX_MESSAGE_BYTES) {
            throw new IllegalArgumentException("Too long for one locked "
                    + "message: " + plain.length + " bytes, max "
                    + MAX_MESSAGE_BYTES + " bytes. Shorten it.");
        }
        int count = (plain.length + MAX_UPLINK_CHUNK - 1)
                / MAX_UPLINK_CHUNK;
        java.util.List<String> out = new java.util.ArrayList<>();
        byte[] key = uplinkKey(groupKey, memberSecret, groupTag,
                memberId, epoch);
        for (int i = 0; i < count; i++) {
            int off = i * MAX_UPLINK_CHUNK;
            int take = Math.min(MAX_UPLINK_CHUNK, plain.length - off);
            byte[] part = new byte[6 + take];
            part[0] = (byte) (messageId >> 24);
            part[1] = (byte) (messageId >> 16);
            part[2] = (byte) (messageId >> 8);
            part[3] = (byte) messageId;
            part[4] = (byte) i;
            part[5] = (byte) count;
            System.arraycopy(plain, off, part, 6, take);
            out.add(seal(KIND_UPLINK, groupTag, memberId, epoch,
                    firstCounter + i, key, part));
        }
        return out;
    }

    // Returns null when the text is not an MLG2 envelope at all;
    // throws IllegalArgumentException when it claims to be one but
    // is malformed.
    public static Envelope parse(String text) {
        if (!isEnvelopeText(text)) {
            return null;
        }
        byte[] raw = b85Decode(text.substring(PREFIX.length()));
        if (raw.length < 14 + 12 + 16) {
            throw new IllegalArgumentException("envelope too short");
        }
        if (raw[0] != 2) {
            throw new IllegalArgumentException("unsupported envelope version");
        }
        int kind = raw[1] & 0xff;
        if (kind < 1 || kind > 3) {
            throw new IllegalArgumentException("unknown envelope kind");
        }
        Envelope e = new Envelope();
        e.kind = kind;
        e.groupTag = Arrays.copyOfRange(raw, 2, 6);
        e.memberId = ((raw[6] & 0xff) << 8) | (raw[7] & 0xff);
        e.epoch = ((raw[8] & 0xff) << 8) | (raw[9] & 0xff);
        e.counter = ((long) (raw[10] & 0xff) << 24)
                | ((long) (raw[11] & 0xff) << 16)
                | ((long) (raw[12] & 0xff) << 8) | (raw[13] & 0xff);
        e.header = Arrays.copyOfRange(raw, 0, 14);
        e.nonce = Arrays.copyOfRange(raw, 14, 26);
        e.ciphertext = Arrays.copyOfRange(raw, 26, raw.length);
        e.signature = new byte[0];
        if (kind == KIND_DOWNLINK
                && e.ciphertext.length > SIGNATURE_BYTES + 16) {
            e.signature = Arrays.copyOfRange(e.ciphertext,
                    e.ciphertext.length - SIGNATURE_BYTES,
                    e.ciphertext.length);
            e.ciphertext = Arrays.copyOf(e.ciphertext,
                    e.ciphertext.length - SIGNATURE_BYTES);
        }
        return e;
    }

    // Returns plaintext, or null when authentication fails.
    public static byte[] open(Envelope e, byte[] key) {
        return aeadDecrypt(key, e.nonce, e.ciphertext, e.header);
    }

    public static final class Downlink {
        public int senderMemberId;
        public long timestamp;
        public long messageId;
        public int partIndex;
        public int partCount;
        public byte[] chunk = new byte[0];
    }

    // True only for a relay the server actually signed.
    public static boolean verifyDownlink(Envelope e,
                                         byte[] serverPublicKey) {
        if (e == null || e.kind != KIND_DOWNLINK
                || serverPublicKey == null
                || serverPublicKey.length != 32) {
            return false;
        }
        byte[] body = concat("mlg2/downlink".getBytes(
                StandardCharsets.UTF_8), e.header, e.nonce, e.ciphertext);
        return ed25519Verify(serverPublicKey, e.signature, body);
    }

    // Verifies the server signature first, then opens. Null means
    // forged/unsigned/damaged: caller drops it, never shows it.
    public static Downlink openDownlink(Envelope e, byte[] groupKey,
                                        byte[] serverPublicKey) {
        if (e.kind != KIND_DOWNLINK
                || !verifyDownlink(e, serverPublicKey)) {
            return null;
        }
        byte[] plain = open(e, downlinkKey(groupKey, e.groupTag, e.epoch));
        if (plain == null || plain.length < 12) {
            return null;
        }
        Downlink d = new Downlink();
        d.senderMemberId = ((plain[0] & 0xff) << 8) | (plain[1] & 0xff);
        d.timestamp = ((long) (plain[2] & 0xff) << 24)
                | ((long) (plain[3] & 0xff) << 16)
                | ((long) (plain[4] & 0xff) << 8) | (plain[5] & 0xff);
        d.messageId = ((long) (plain[6] & 0xff) << 24)
                | ((long) (plain[7] & 0xff) << 16)
                | ((long) (plain[8] & 0xff) << 8) | (plain[9] & 0xff);
        d.partIndex = plain[10] & 0xff;
        d.partCount = plain[11] & 0xff;
        d.chunk = Arrays.copyOfRange(plain, 12, plain.length);
        return d;
    }

    // ---- signed emergency warnings --------------------------------
    // Wire after "EMERGENCY: ": "<text> [sig:<80 base85 chars>]".
    // Signature costs 87 wire bytes; warning text caps at 102.

    public static String stripEmergencySignature(String text) {
        if (text == null) {
            return "";
        }
        int at = text.lastIndexOf(" [sig:");
        if (at >= 0 && text.endsWith("]")
                && text.length() - at == 6 + 80 + 1) {
            return text.substring(0, at);
        }
        return text;
    }

    // text is the part after "EMERGENCY: ".
    public static boolean verifyEmergency(String text,
                                          byte[] serverPublicKey) {
        if (text == null || serverPublicKey == null
                || serverPublicKey.length != 32) {
            return false;
        }
        int at = text.lastIndexOf(" [sig:");
        if (at < 0 || !text.endsWith("]")
                || text.length() - at != 6 + 80 + 1) {
            return false;
        }
        byte[] sig;
        try {
            sig = b85Decode(text.substring(at + 6, text.length() - 1));
        } catch (IllegalArgumentException bad) {
            return false;
        }
        String warning = text.substring(0, at);
        byte[] body = concat("mlg2/emergency\0".getBytes(
                StandardCharsets.UTF_8),
                warning.getBytes(StandardCharsets.UTF_8));
        return ed25519Verify(serverPublicKey, sig, body);
    }

    public static byte[] openKeyUpdate(Envelope e, byte[] memberSecret) {
        if (e.kind != KIND_KEY_UPDATE) {
            return null;
        }
        byte[] plain = open(e, keyUpdateKey(memberSecret, e.groupTag,
                e.memberId, e.epoch));
        return plain != null && plain.length == 32 ? plain : null;
    }

    // ---- provisioning bundle ---------------------------------------

    public static final class Bundle {
        public byte[] groupTag;
        public String groupTagHex = "";
        public String groupName = "";
        public int epoch;
        public byte[] groupKey;
        public int memberId;
        public String memberName = "";
        public byte[] memberSecret;
        public byte[] serverPublicKey;
        // Private transport slot this group rides (body channel).
        // Old bundles without it default to slot 1.
        public int channelSlot = 1;
    }

    // Validates a pasted provisioning bundle. Returns null and fills
    // error[0] with a plain reason. Secrets are never put in errors.
    public static Bundle parseBundle(String json, String[] error) {
        String s = json == null ? "" : json.trim();
        if (!"mlg2-provisioning".equals(
                JsonMini.jsonString(s, "format"))) {
            error[0] = "That is not a locked-group provisioning bundle.";
            return null;
        }
        Bundle b = new Bundle();
        b.groupTagHex = JsonMini.jsonString(s, "group_tag")
                .toLowerCase(java.util.Locale.ROOT);
        b.groupTag = hexDecode(b.groupTagHex);
        b.groupName = JsonMini.jsonString(s, "group_name");
        b.epoch = (int) JsonMini.jsonLong(s, "epoch", 0);
        b.memberId = (int) JsonMini.jsonLong(s, "member_id", 0);
        b.memberName = JsonMini.jsonString(s, "member_name");
        long slot = JsonMini.jsonLong(s, "channel_slot", 1);
        if (slot < 0 || slot > 7) {
            error[0] = "That bundle's channel slot is damaged. "
                    + "Ask for a fresh bundle.";
            return null;
        }
        b.channelSlot = (int) slot;
        try {
            b.groupKey = Base64.getDecoder().decode(
                    JsonMini.jsonString(s, "group_key"));
            b.memberSecret = Base64.getDecoder().decode(
                    JsonMini.jsonString(s, "member_secret"));
            b.serverPublicKey = Base64.getDecoder().decode(
                    JsonMini.jsonString(s, "server_public_key"));
        } catch (IllegalArgumentException e) {
            error[0] = "That bundle's keys are damaged. Ask for a fresh bundle.";
            return null;
        }
        if (b.groupTag == null || b.groupTag.length != 4
                || b.groupName.isEmpty() || b.epoch < 1 || b.epoch > 0xffff
                || b.memberId < 1 || b.memberId > 0xffff
                || b.groupKey.length != 32 || b.memberSecret.length != 32
                || b.serverPublicKey.length != 32) {
            error[0] = "That bundle is incomplete or damaged (old "
                    + "bundles no longer work). Ask for a fresh bundle.";
            return null;
        }
        error[0] = "";
        return b;
    }

    public static String hexEncode(byte[] bytes) {
        StringBuilder out = new StringBuilder();
        for (byte b : bytes) {
            out.append(String.format(java.util.Locale.ROOT, "%02x", b & 0xff));
        }
        return out.toString();
    }

    public static byte[] hexDecode(String hex) {
        if (hex == null || hex.length() % 2 != 0) {
            return null;
        }
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) {
                return null;
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    // ---- Ed25519 verify (RFC 8032, verify only) -------------------
    // Pure Java: platform Ed25519 needs a newer API than this app
    // supports. Extended twisted-Edwards coordinates, BigInteger
    // field math. Proven against RFC 8032 vectors in LockedChecks.

    private static final BigInteger ED_P = BigInteger.ONE
            .shiftLeft(255).subtract(BigInteger.valueOf(19));
    private static final BigInteger ED_L = BigInteger.ONE
            .shiftLeft(252).add(new BigInteger(
                    "27742317777372353535851937790883648493"));
    private static final BigInteger ED_D = new BigInteger(
            "37095705934669439343138083508754565189542113879843219016388785533085940283555");
    private static final BigInteger ED_I = BigInteger.TWO
            .modPow(ED_P.subtract(BigInteger.ONE)
                    .shiftRight(2), ED_P);

    private static BigInteger edMod(BigInteger v) {
        BigInteger r = v.mod(ED_P);
        return r;
    }

    private static final class EdPoint {
        final BigInteger x;
        final BigInteger y;
        final BigInteger z;
        final BigInteger t;

        EdPoint(BigInteger x, BigInteger y, BigInteger z, BigInteger t) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.t = t;
        }
    }

    private static EdPoint edFromAffine(BigInteger x, BigInteger y) {
        return new EdPoint(x, y, BigInteger.ONE, edMod(x.multiply(y)));
    }

    private static EdPoint edBase() {
        BigInteger by = edMod(BigInteger.valueOf(4)
                .multiply(BigInteger.valueOf(5).modInverse(ED_P)));
        BigInteger bx = edRecoverX(by, 0);
        return edFromAffine(bx, by);
    }

    private static BigInteger edRecoverX(BigInteger y, int sign) {
        BigInteger y2 = edMod(y.multiply(y));
        BigInteger xx = edMod(y2.subtract(BigInteger.ONE)
                .multiply(edMod(ED_D.multiply(y2).add(BigInteger.ONE))
                        .modInverse(ED_P)));
        BigInteger x = xx.modPow(
                ED_P.add(BigInteger.valueOf(3)).shiftRight(3), ED_P);
        if (!edMod(x.multiply(x)).equals(xx)) {
            x = edMod(x.multiply(ED_I));
        }
        if (!edMod(x.multiply(x)).equals(xx)) {
            return null;
        }
        if (x.testBit(0) != (sign == 1)) {
            x = ED_P.subtract(x);
        }
        return x;
    }

    private static EdPoint edDecompress(byte[] bytes) {
        if (bytes == null || bytes.length != 32) {
            return null;
        }
        byte[] le = bytes.clone();
        int sign = (le[31] >> 7) & 1;
        le[31] &= 0x7f;
        BigInteger y = new BigInteger(1, reversed(le));
        if (y.compareTo(ED_P) >= 0) {
            return null;
        }
        BigInteger x = edRecoverX(y, sign);
        return x == null ? null : edFromAffine(x, y);
    }

    private static EdPoint edAdd(EdPoint p1, EdPoint p2) {
        BigInteger a = edMod(p1.y.subtract(p1.x)
                .multiply(p2.y.subtract(p2.x)));
        BigInteger b = edMod(p1.y.add(p1.x)
                .multiply(p2.y.add(p2.x)));
        BigInteger c = edMod(BigInteger.TWO.multiply(ED_D)
                .multiply(p1.t).multiply(p2.t));
        BigInteger d = edMod(BigInteger.TWO
                .multiply(p1.z).multiply(p2.z));
        BigInteger e = edMod(b.subtract(a));
        BigInteger f = edMod(d.subtract(c));
        BigInteger g = edMod(d.add(c));
        BigInteger h = edMod(b.add(a));
        return new EdPoint(edMod(e.multiply(f)), edMod(g.multiply(h)),
                edMod(f.multiply(g)), edMod(e.multiply(h)));
    }

    private static EdPoint edDouble(EdPoint p1) {
        BigInteger a = edMod(p1.x.multiply(p1.x));
        BigInteger b = edMod(p1.y.multiply(p1.y));
        BigInteger c = edMod(BigInteger.TWO
                .multiply(p1.z).multiply(p1.z));
        BigInteger d = edMod(a.negate());
        BigInteger e = edMod(p1.x.add(p1.y).multiply(p1.x.add(p1.y))
                .subtract(a).subtract(b));
        BigInteger g = edMod(d.add(b));
        BigInteger f = edMod(g.subtract(c));
        BigInteger h = edMod(d.subtract(b));
        return new EdPoint(edMod(e.multiply(f)), edMod(g.multiply(h)),
                edMod(f.multiply(g)), edMod(e.multiply(h)));
    }

    private static EdPoint edScalarMult(EdPoint point, BigInteger scalar) {
        EdPoint result = edFromAffine(BigInteger.ZERO, BigInteger.ONE);
        EdPoint addend = point;
        BigInteger k = scalar;
        while (k.signum() > 0) {
            if (k.testBit(0)) {
                result = edAdd(result, addend);
            }
            addend = edDouble(addend);
            k = k.shiftRight(1);
        }
        return result;
    }

    private static boolean edEqual(EdPoint p1, EdPoint p2) {
        return edMod(p1.x.multiply(p2.z))
                .equals(edMod(p2.x.multiply(p1.z)))
                && edMod(p1.y.multiply(p2.z))
                        .equals(edMod(p2.y.multiply(p1.z)));
    }

    public static boolean ed25519Verify(byte[] publicKey, byte[] signature,
                                        byte[] message) {
        try {
            if (publicKey == null || publicKey.length != 32
                    || signature == null
                    || signature.length != SIGNATURE_BYTES) {
                return false;
            }
            EdPoint a = edDecompress(publicKey);
            EdPoint r = edDecompress(
                    Arrays.copyOfRange(signature, 0, 32));
            if (a == null || r == null) {
                return false;
            }
            BigInteger s = new BigInteger(1, reversed(
                    Arrays.copyOfRange(signature, 32, 64)));
            if (s.compareTo(ED_L) >= 0) {
                return false;
            }
            MessageDigest sha = MessageDigest.getInstance("SHA-512");
            sha.update(signature, 0, 32);
            sha.update(publicKey);
            sha.update(message);
            BigInteger k = new BigInteger(1,
                    reversed(sha.digest())).mod(ED_L);
            EdPoint left = edScalarMult(edBase(), s);
            EdPoint right = edAdd(r, edScalarMult(a, k));
            return edEqual(left, right);
        } catch (Exception e) {
            return false;
        }
    }

    // ---- base85 (Python b85 alphabet) -------------------------------

    private static final String B85 =
            "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
            + "abcdefghijklmnopqrstuvwxyz!#$%&()*+-;<=>?@^_`{|}~";

    public static String b85Encode(byte[] data) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < data.length) {
            int remaining = data.length - i;
            long value = 0;
            for (int j = 0; j < 4; j++) {
                value = (value << 8) | (j < remaining ? data[i + j] & 0xff : 0);
            }
            char[] chars = new char[5];
            for (int j = 4; j >= 0; j--) {
                chars[j] = B85.charAt((int) (value % 85));
                value /= 85;
            }
            int take = remaining >= 4 ? 5 : remaining + 1;
            out.append(chars, 0, take);
            i += 4;
        }
        return out.toString();
    }

    public static byte[] b85Decode(String s) {
        if (s.length() % 5 == 1) {
            throw new IllegalArgumentException("invalid base85 length");
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int i = 0;
        while (i < s.length()) {
            int remaining = s.length() - i;
            int take = Math.min(5, remaining);
            long value = 0;
            for (int j = 0; j < 5; j++) {
                int digit = j < take ? B85.indexOf(s.charAt(i + j)) : 84;
                if (digit < 0) {
                    throw new IllegalArgumentException("invalid base85");
                }
                value = value * 85 + digit;
            }
            if (value > 0xffffffffL) {
                throw new IllegalArgumentException("invalid base85 value");
            }
            int bytes = take == 5 ? 4 : take - 1;
            for (int j = 0; j < bytes; j++) {
                out.write((int) (value >> (24 - 8 * j)) & 0xff);
            }
            i += 5;
        }
        return out.toByteArray();
    }

    // ---- ChaCha20-Poly1305 (RFC 8439) ------------------------------

    private static int rotl(int v, int n) {
        return (v << n) | (v >>> (32 - n));
    }

    private static void quarterRound(int[] x, int a, int b, int c, int d) {
        x[a] += x[b]; x[d] = rotl(x[d] ^ x[a], 16);
        x[c] += x[d]; x[b] = rotl(x[b] ^ x[c], 12);
        x[a] += x[b]; x[d] = rotl(x[d] ^ x[a], 8);
        x[c] += x[d]; x[b] = rotl(x[b] ^ x[c], 7);
    }

    private static int le32(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8)
                | ((b[off + 2] & 0xff) << 16) | ((b[off + 3] & 0xff) << 24);
    }

    private static byte[] chachaBlock(byte[] key, byte[] nonce, int counter) {
        int[] state = new int[16];
        state[0] = 0x61707865;
        state[1] = 0x3320646e;
        state[2] = 0x79622d32;
        state[3] = 0x6b206574;
        for (int i = 0; i < 8; i++) {
            state[4 + i] = le32(key, i * 4);
        }
        state[12] = counter;
        for (int i = 0; i < 3; i++) {
            state[13 + i] = le32(nonce, i * 4);
        }
        int[] x = state.clone();
        for (int round = 0; round < 10; round++) {
            quarterRound(x, 0, 4, 8, 12);
            quarterRound(x, 1, 5, 9, 13);
            quarterRound(x, 2, 6, 10, 14);
            quarterRound(x, 3, 7, 11, 15);
            quarterRound(x, 0, 5, 10, 15);
            quarterRound(x, 1, 6, 11, 12);
            quarterRound(x, 2, 7, 8, 13);
            quarterRound(x, 3, 4, 9, 14);
        }
        byte[] out = new byte[64];
        for (int i = 0; i < 16; i++) {
            int v = x[i] + state[i];
            out[i * 4] = (byte) v;
            out[i * 4 + 1] = (byte) (v >> 8);
            out[i * 4 + 2] = (byte) (v >> 16);
            out[i * 4 + 3] = (byte) (v >> 24);
        }
        return out;
    }

    private static byte[] chacha20(byte[] key, byte[] nonce, int counter,
                                   byte[] input) {
        byte[] out = new byte[input.length];
        int off = 0;
        int ctr = counter;
        while (off < input.length) {
            byte[] block = chachaBlock(key, nonce, ctr++);
            int take = Math.min(64, input.length - off);
            for (int i = 0; i < take; i++) {
                out[off + i] = (byte) (input[off + i] ^ block[i]);
            }
            off += take;
        }
        return out;
    }

    private static final BigInteger POLY_P =
            BigInteger.ONE.shiftLeft(130).subtract(BigInteger.valueOf(5));

    private static byte[] poly1305(byte[] msg, byte[] key32) {
        byte[] rBytes = Arrays.copyOfRange(key32, 0, 16);
        rBytes[3] &= 15;
        rBytes[7] &= 15;
        rBytes[11] &= 15;
        rBytes[15] &= 15;
        rBytes[4] &= (byte) 252;
        rBytes[8] &= (byte) 252;
        rBytes[12] &= (byte) 252;
        BigInteger r = new BigInteger(1, reversed(rBytes));
        BigInteger s = new BigInteger(1,
                reversed(Arrays.copyOfRange(key32, 16, 32)));
        BigInteger acc = BigInteger.ZERO;
        int off = 0;
        while (off < msg.length) {
            int take = Math.min(16, msg.length - off);
            byte[] block = Arrays.copyOfRange(msg, off, off + take);
            BigInteger n = new BigInteger(1, reversed(block))
                    .add(BigInteger.ONE.shiftLeft(8 * take));
            acc = acc.add(n).multiply(r).mod(POLY_P);
            off += take;
        }
        BigInteger tag = acc.add(s).mod(BigInteger.ONE.shiftLeft(128));
        byte[] tagBytes = tag.toByteArray();
        byte[] out = new byte[16];
        for (int i = 0; i < tagBytes.length && i < 16; i++) {
            out[i] = tagBytes[tagBytes.length - 1 - i];
        }
        return out;
    }

    private static byte[] reversed(byte[] b) {
        byte[] out = new byte[b.length];
        for (int i = 0; i < b.length; i++) {
            out[i] = b[b.length - 1 - i];
        }
        return out;
    }

    private static byte[] aeadMacData(byte[] aad, byte[] ciphertext) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(aad, 0, aad.length);
        for (int i = aad.length % 16; i != 0 && i < 16; i++) {
            out.write(0);
        }
        out.write(ciphertext, 0, ciphertext.length);
        for (int i = ciphertext.length % 16; i != 0 && i < 16; i++) {
            out.write(0);
        }
        for (int i = 0; i < 8; i++) {
            out.write((int) (((long) aad.length >> (8 * i)) & 0xff));
        }
        for (int i = 0; i < 8; i++) {
            out.write((int) (((long) ciphertext.length >> (8 * i)) & 0xff));
        }
        return out.toByteArray();
    }

    static byte[] aeadEncrypt(byte[] key, byte[] nonce, byte[] plaintext,
                              byte[] aad) {
        byte[] polyKey = Arrays.copyOf(chachaBlock(key, nonce, 0), 32);
        byte[] ciphertext = chacha20(key, nonce, 1, plaintext);
        byte[] tag = poly1305(aeadMacData(aad, ciphertext), polyKey);
        return concat(ciphertext, tag);
    }

    static byte[] aeadDecrypt(byte[] key, byte[] nonce,
                              byte[] ciphertextAndTag, byte[] aad) {
        if (ciphertextAndTag.length < 16) {
            return null;
        }
        byte[] ciphertext = Arrays.copyOf(
                ciphertextAndTag, ciphertextAndTag.length - 16);
        byte[] tag = Arrays.copyOfRange(ciphertextAndTag,
                ciphertextAndTag.length - 16, ciphertextAndTag.length);
        byte[] polyKey = Arrays.copyOf(chachaBlock(key, nonce, 0), 32);
        byte[] expected = poly1305(aeadMacData(aad, ciphertext), polyKey);
        if (!MessageDigest.isEqual(expected, tag)) {
            return null;
        }
        return chacha20(key, nonce, 1, ciphertext);
    }
}
