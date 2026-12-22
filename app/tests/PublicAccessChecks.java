package com.meshmessenger.app;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

// Public Access checks: X25519 vector, verifier, frames, proof,
// sealed bundle sync, labels/cap constants.
public final class PublicAccessChecks {
    private static int passed = 0;

    private static void check(String name, boolean ok) {
        if (!ok) {
            throw new AssertionError("FAILED: " + name);
        }
        passed++;
        System.out.println("ok - " + name);
    }

    public static void main(String[] args) {
        // RFC 7748 X25519 test vector.
        byte[] priv = Mlg1.hexDecode(
                "a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4");
        byte[] pub = Mlg1.hexDecode(
                "1c9fd88f45606d932a80c71824ae151d15d73e77de38e8e000852e614fae7019");
        check("x25519 public vector",
                Arrays.equals(PublicAccess.x25519Public(priv), pub));
        byte[] otherPriv = Mlg1.hexDecode(
                "4b66e9d4d1b4673c5ad22691957d6af5c11b6421e0ea01d42ca4db5e5d8b2c2a");
        byte[] sharedA = PublicAccess.x25519(
                priv, PublicAccess.x25519Public(otherPriv));
        byte[] sharedB = PublicAccess.x25519(otherPriv, pub);
        check("x25519 shared agrees", Arrays.equals(sharedA, sharedB));

        check("username rules", PublicAccess.usernameProblem("Sam_1") == null
                && PublicAccess.usernameProblem("admin") != null
                && PublicAccess.usernameProblem("x") != null
                && PublicAccess.usernameProblem("bad name") != null);
        byte[] salt = new byte[16];
        byte[] verifier = PublicAccess.verifier("hunter22", salt);
        check("verifier is 32 bytes, not password", verifier.length == 32
                && !new String(verifier, StandardCharsets.UTF_8)
                        .contains("hunter22"));
        check("recovery hash stable",
                PublicAccess.recoveryHash("abcd-1234")
                        .equals(PublicAccess.recoveryHash("ABCD1234")));

        List<String> frames = PublicAccess.frames(
                new byte[300], pub, false);
        check("control frames under 200 bytes", frames.size() > 1
                && frames.stream().allMatch(f -> f.length() <= 200
                        && f.startsWith("MPA1:")));

        LockedBook book = new LockedBook();
        book.publicUsername = "Alice";
        book.accountSecret = new byte[32];
        String proof = PublicAccess.proof(
                book.accountSecret, "sync", "Alice", "nonce1");
        check("proof deterministic", proof.length() == 64
                && proof.equals(PublicAccess.proof(
                        book.accountSecret, "sync", "alice", "nonce1")));

        // Sealed bundle sync: only the account secret opens it.
        String bundleJson = "{\"format\":\"mlg2-provisioning\","
                + "\"server_public_key\":\""
                + "A6EHv/POEL4dcN0Y50vAmWfk1jCbpQ1fHdyGZBJVMbg=\","
                + "\"group_tag\":\"a1b2c3d4\",\"group_name\":\"Private chat\","
                + "\"epoch\":1,\"group_key\":\""
                + "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=\","
                + "\"member_id\":1,\"member_name\":\"Alice\","
                + "\"member_secret\":\""
                + "ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8=\","
                + "\"channel_slot\":1,\"kind\":\"public_private\","
                + "\"member_names\":{\"1\":\"Alice\",\"2\":\"Bob\"}}";
        byte[] sealed = PublicAccess.sealControl(
                PublicAccess.controlKey(book.accountSecret,
                        "bundle/a1b2c3d4"),
                bundleJson.getBytes(StandardCharsets.UTF_8));
        String result = "{\"username\":\"Alice\",\"contacts\":[\"Bob\"],"
                + "\"blocked\":[],\"requests_in\":[],\"requests_out\":[],"
                + "\"invites\":[],\"chats\":[{\"group_tag\":\"a1b2c3d4\","
                + "\"name\":\"Private chat\",\"kind\":\"public_private\","
                + "\"members\":[\"Alice\",\"Bob\"],\"creator\":\"\","
                + "\"sealed_bundle\":\"" + Mlg1.b85Encode(sealed)
                + "\"}]}";
        PublicAccess.applySync(book, result);
        check("sync imports private chat named for other person",
                book.groups.size() == 1
                && book.groups.get("a1b2c3d4").name.equals("Bob")
                && book.groups.get("a1b2c3d4").kind.equals("public_private")
                && book.publicContacts.equals(List.of("Bob")));
        check("sender username shown", book.senderLabel(
                book.groups.get("a1b2c3d4"),
                messageFrom(2)).equals("Bob"));

        // Serialize round-trip keeps Public Access sign-in + kind.
        LockedBook loaded = LockedBook.deserialize(book.serialize());
        check("book round-trip public state",
                loaded.publicUsername.equals("Alice")
                && loaded.accountSecret != null
                && loaded.groups.get("a1b2c3d4").kind
                        .equals("public_private"));

        LockedBook.Message notice = messageFrom(99);
        notice.text = "Admin joined this chat. Reason: safety check";
        check("admin notice sender plain", book.senderLabel(
                book.groups.get("a1b2c3d4"), notice).equals("Admin"));
        check("608 cap 16 parts", Mlg1.MAX_MESSAGE_BYTES == 608
                && Mlg1.MAX_PARTS == 16);
        check("signup agree required",
                PublicAccess.signupAgreeProblem(false) != null
                && PublicAccess.signupAgreeProblem(true) == null);
        check("policy text present",
                PublicAccess.POLICY_TEXT.contains("No selling your data")
                && PublicAccess.POLICY_TEXT.contains("## Chat rules")
                && PublicAccess.POLICY_TEXT.contains("No spam")
                && PublicAccess.POLICY_TEXT.contains("not 911")
                && PublicAccess.POLICY_TEXT.contains(
                        "cannot silently join")
                && PublicAccess.POLICY_TEXT.contains(
                        "radio metadata is visible"));
        check("policy delete and location precision wording",
                PublicAccess.POLICY_TEXT.contains(
                        "Delete your account in the app")
                && PublicAccess.POLICY_TEXT.contains(
                        "exact, approximate (about 1 km), or area only")
                && PublicAccess.POLICY_TEXT.contains("kept 30 days"));
        PublicAccess.applyDeletedAccount(book);
        check("self-delete reply wipes local public state",
                book.publicUsername.isEmpty()
                && book.accountSecret == null
                && book.groups.isEmpty()
                && book.publicContacts.isEmpty()
                && "Account deleted.".equals(book.publicStatus));
        // QR invite text + local mute filter (shared Logic).
        Logic.QrText invite = Logic.parseQrText(
                Logic.qrInviteText("public-invite-42"));
        check("public invite qr roundtrip",
                invite != null && "invite".equals(invite.kind)
                && "public-invite-42".equals(invite.payload));
        check("public bundle qr keeps kind apart from invite",
                "bundle".equals(Logic.parseQrText(
                        Logic.qrBundleText("{}")).kind)
                && Logic.parseQrText("MLGQR1:invite:bad:00000000")
                        == null);
        check("mute filter hides muted contact names locally",
                Logic.filterUnmuted(
                        List.of("Bob", "Carol"),
                        Logic.parseMuteSet("bob"), name -> name)
                        .equals(List.of("Carol")));
        check("unverified receipt label says so plainly",
                "Delivered (unverified)".equals(Logic.receiptLabel(
                        Logic.parseReceipt(Logic.buildReceiptText(
                                "channel_0:1:2", "delivered",
                                1700000000L, new byte[64])), false)));


        check("policy has no typing indicator line",
                !PublicAccess.POLICY_TEXT.toLowerCase(
                        java.util.Locale.ROOT).contains("typing"));

        // Public catch-up: sender_member_id + id parsed, next
        // cursor / has_more surfaced in the status.
        LockedBook catchBook = new LockedBook();
        catchBook.publicUsername = "Alice";
        LockedBook.Group cg = new LockedBook.Group();
        cg.tagHex = "a1b2c3d4";
        cg.name = "Bob";
        cg.kind = "public_private";
        cg.memberId = 1;
        cg.memberNames.put(1, "Alice");
        cg.memberNames.put(2, "Bob");
        catchBook.groups.put(cg.tagHex, cg);
        String catchResult = "{\"op\":\"catch_up\","
                + "\"group_tag\":\"a1b2c3d4\",\"messages\":["
                + "{\"ts\":1700004000,\"sender_member_id\":2,"
                + "\"sender\":\"Bob\",\"id\":601,"
                + "\"text\":\"missed public one\"},"
                + "{\"ts\":1700004100,\"sender_member_id\":1,"
                + "\"sender\":\"Alice\",\"id\":602,"
                + "\"text\":\"my relayed one\"}],"
                + "\"has_more\":true,\"next_after_ts\":1700004100,"
                + "\"next_after_id\":602}";
        check("public catch-up parses ids + cursor status",
                PublicAccess.applyCatchUp(catchBook, catchResult)
                && cg.messages.size() == 2
                && cg.messages.get(0).senderMemberId == 2
                && cg.messages.get(0).messageId == 601
                && !cg.messages.get(0).outgoing
                && cg.messages.get(1).outgoing
                && cg.messages.get(1).messageId == 602
                && catchBook.publicStatus.contains("2 missed")
                && catchBook.publicStatus.contains("More waiting")
                && catchBook.publicStatus.contains(
                        "1700004100:602"));
        check("public catch-up cursor from last local message",
                LockedBook.catchUpCursor(cg)[0] == 1700004100L
                && LockedBook.catchUpCursor(cg)[1] == 602L);


        check("public catch-up rate error shown, nothing added",
                PublicAccess.applyCatchUp(catchBook,
                        "{\"op\":\"catch_up\",\"error\":"
                                + "\"Too many catch-up requests. "
                                + "Wait a bit.\"}")
                && catchBook.publicStatus.contains(
                        "Too many catch-up")
                && cg.messages.size() == 2);

        // Admin/head over mesh: role mirrors sync/claim replies,
        // shown-once bundle/code never persist in the stored reply
        // or the serialized book.
        LockedBook adminBook = new LockedBook();
        adminBook.publicUsername = "Boss";
        adminBook.accountSecret = new byte[32];
        PublicAccess.applySync(adminBook,
                "{\"username\":\"Boss\",\"mesh_role\":\"\","
                        + "\"mesh_role_body\":\"\",\"contacts\":[],"
                        + "\"blocked\":[],\"requests_in\":[],"
                        + "\"requests_out\":[],\"invites\":[],"
                        + "\"chats\":[]}");
        check("sync with no binding shows no admin role",
                adminBook.meshRole.isEmpty());
        PublicAccess.applyAdminReply(adminBook,
                "{\"op\":\"admin_claim\",\"mesh_role\":\"head\","
                        + "\"mesh_role_body\":\"body1\","
                        + "\"message\":\"head role bound\"}");
        check("claim reply binds head role in app",
                "head".equals(adminBook.meshRole)
                && "body1".equals(adminBook.meshRoleBody));
        String provResult = "{\"op\":\"admin_provision\","
                + "\"group_tag\":\"a1b2c3d4\",\"member_id\":2,"
                + "\"provisioning_bundle\":{\"format\":"
                + "\"mlg2-provisioning\",\"group_key\":\"SECRETKEY\","
                + "\"member_secret\":\"SECRET2\"},"
                + "\"message\":\"Bundle shown once\"}";
        PublicAccess.applyAdminReply(adminBook, provResult);
        check("bundle shown once in memory only",
                adminBook.meshAdminOnceText.contains("SECRETKEY")
                && !adminBook.meshAdminReply.contains("SECRETKEY")
                && !adminBook.serialize().contains("SECRETKEY")
                && !adminBook.serialize().contains("SECRET2"));
        PublicAccess.applyAdminReply(adminBook,
                "{\"op\":\"admin_issue_code\","
                        + "\"claim_code\":\"ABCD-EFGH-JKLM\","
                        + "\"role\":\"deputy\"}");
        check("claim code shown once in memory only",
                "ABCD-EFGH-JKLM".equals(adminBook.meshAdminOnceText)
                && !adminBook.meshAdminReply.contains("ABCD-EFGH")
                && !adminBook.serialize().contains("ABCD-EFGH"));
        PublicAccess.applyAdminReply(adminBook,
                "{\"op\":\"admin_list\",\"kind\":\"accounts\","
                        + "\"items\":[{\"username\":\"Bob\","
                        + "\"status\":\"active\",\"contacts\":1,"
                        + "\"blocked\":0,\"reports\":0}],"
                        + "\"total\":1,\"has_more\":false,"
                        + "\"mesh_role\":\"head\","
                        + "\"mesh_role_body\":\"body1\"}");
        check("admin list reply stored without secrets",
                adminBook.meshAdminReply.contains("Bob")
                && adminBook.meshAdminStatus.contains("accounts")
                && LockedBook.deserialize(adminBook.serialize())
                        .meshRole.equals("head"));
        PublicAccess.applyAdminReply(adminBook,
                "{\"op\":\"admin_unbind\",\"mesh_role\":\"\","
                        + "\"mesh_role_body\":\"\","
                        + "\"message\":\"Role unbound\"}");
        check("unbind reply clears admin entry",
                adminBook.meshRole.isEmpty());
        check("policy covers admin/head over mesh",
                PublicAccess.POLICY_TEXT.contains(
                        "claim code")
                && PublicAccess.POLICY_TEXT.contains(
                        "account alone grants no"));

        System.out.println("PublicAccessChecks: " + passed + " passed");
    }

    private static LockedBook.Message messageFrom(int sender) {
        LockedBook.Message m = new LockedBook.Message();
        m.senderMemberId = sender;
        m.text = "hi";
        return m;
    }
}
