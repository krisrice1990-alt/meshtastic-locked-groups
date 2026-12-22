package com.meshmessenger.app;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

// MLG2 locked-messaging checks. Envelope/signature vectors were
// generated independently of this Java code by the server
// integration's protocol.py (fixed keys/nonce/signing seed below),
// plus the RFC 8032 Ed25519 vector.
public final class LockedChecks {
    private static int passed = 0;

    private static void check(String name, boolean ok) {
        if (!ok) {
            throw new AssertionError("FAILED: " + name);
        }
        passed++;
        System.out.println("ok - " + name);
    }

    private static byte[] range(int from, int to) {
        byte[] out = new byte[to - from];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (from + i);
        }
        return out;
    }

    private static String repeat(String s, int n) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < n; i++) {
            out.append(s);
        }
        return out.toString();
    }

    public static void main(String[] args) {
        byte[] groupKey = range(0, 32);
        byte[] memberSecret = range(32, 64);
        byte[] tag = Mlg1.hexDecode("a1b2c3d4");
        byte[] nonce = range(0, 12);
        // Server signing public key for seed bytes 0..31.
        byte[] serverPub = Mlg1.hexDecode(
                "03a107bff3ce10be1d70dd18e74bc09967e4d6309ba50d5f1ddc8664125531b8");

        check("uplink key vector", Mlg1.hexEncode(Mlg1.uplinkKey(
                groupKey, memberSecret, tag, 7, 2)).equals(
                "4740856988320f462c434020a359e6bad3541400abe77051ceaf4d73540f20d3"));
        check("downlink key vector", Mlg1.hexEncode(Mlg1.downlinkKey(
                groupKey, tag, 2)).equals(
                "25bd944cd54b7380564cdfb0565cc6cc96362eeff51467c8b01e253478c1e833"));
        check("key-update key vector", Mlg1.hexEncode(Mlg1.keyUpdateKey(
                memberSecret, tag, 7, 3)).equals(
                "9e6d7c183bd36929858dddd62c2e0b685f9e4a9f8ed7e7c95be78e0d28f48538"));

        // Byte-exact vectors from protocol.py.
        String uplink = "MLG2:0s*12!_)u=00IC204e|h0s{mE1_uZU3Jd5!Qemt8lathNK0fu)=gy%&fUbbi_e#QnDi>T0w~lYTh5";
        java.util.List<String> sealed = Mlg1.sealUplinkParts(
                groupKey, memberSecret, tag, 7, 2, 42, 1,
                "Bridge is out");
        check("uplink part opens", sealed.size() == 1
                && Mlg1.parse(sealed.get(0)).counter == 42);
        check("uplink vector parses MLG2", Mlg1.isEnvelopeText(uplink)
                && Mlg1.parse(uplink).memberId == 7);
        String downlink = "MLG2:0s^73!_)u(00IC20Am0F0s{mE1_uZU3JVGTmZ4TmOH-(?zNIS~fc#5IV|KTKliO#2h~gA@xKSHVz$6^>cl4k(K)*8efuyTpMQ~dJ4F4v~z!~TXj^AV{OP!Q)7&y&HwdNXhkT+snF?`YEDVDcjtHLj35G5zk8&=w1>j(";
        String keyUpdate = "MLG2:0t2D4!_)u=00RI300jU60s{mE1_uZU3JYUJ^nl9;-BWf+JY6%c$$O$nc3mId7vevTf3&)ofd$uUH~>$>R4M_-pal+}d&v";
        check("base85 vector", Mlg1.b85Encode(
                "hello world!".getBytes(StandardCharsets.UTF_8))
                .equals("Xk~0{Zy<MXa%^NF"));
        check("base85 roundtrip all lengths", base85Roundtrip());

        // Ed25519: RFC 8032 vector + tamper.
        check("ed25519 rfc8032 vector", Mlg1.ed25519Verify(
                Mlg1.hexDecode("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"),
                Mlg1.hexDecode("e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"),
                new byte[0]));
        check("ed25519 tampered message fails", !Mlg1.ed25519Verify(
                Mlg1.hexDecode("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"),
                Mlg1.hexDecode("e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"),
                new byte[]{1}));

        // Signed downlink opens; forged/unsigned/wrong-key drop.
        Mlg1.Envelope parsedDown = Mlg1.parse(downlink);
        Mlg1.Downlink opened = Mlg1.openDownlink(
                parsedDown, groupKey, serverPub);
        check("signed downlink opens with verified sender",
                opened != null && opened.senderMemberId == 7
                && opened.timestamp == 1700000000L
                && opened.messageId == 12345
                && "Plow leaving".equals(new String(
                        opened.chunk, StandardCharsets.UTF_8)));
        check("downlink wrong group key fails",
                Mlg1.openDownlink(parsedDown, range(64, 96),
                        serverPub) == null);
        check("downlink wrong server key fails",
                Mlg1.openDownlink(parsedDown, groupKey,
                        range(64, 96)) == null);
        // Member-forged relay: group key only, no server signature.
        byte[] fakePlain = new byte[12 + 4];
        fakePlain[1] = 1; // claims sender member 1
        System.arraycopy("fake".getBytes(StandardCharsets.UTF_8),
                0, fakePlain, 12, 4);
        String forged = Mlg1.seal(Mlg1.KIND_DOWNLINK, tag, 0, 2, 500,
                Mlg1.downlinkKey(groupKey, tag, 2), fakePlain);
        check("member-forged relay dropped",
                Mlg1.openDownlink(Mlg1.parse(forged), groupKey,
                        serverPub) == null);
        String tamperedDown = downlink.substring(0, 30)
                + (downlink.charAt(30) == 'A' ? 'B' : 'A')
                + downlink.substring(31);
        check("tampered signed relay dropped",
                Mlg1.openDownlink(Mlg1.parse(tamperedDown), groupKey,
                        serverPub) == null);
        check("key update opens", Arrays.equals(
                Mlg1.openKeyUpdate(Mlg1.parse(keyUpdate), memberSecret),
                range(64, 96)));
        check("plain text is not an envelope",
                Mlg1.parse("hello mesh") == null);

        // Signed emergency warning.
        String emergency = "EMERGENCY: Bridge closed at mile 12 [sig:AR*mEAv+nmH72))9^hfNl<kvd9W&!I#$&~s+jH|wQ1+*TBk=pi5=#B!oQ>U)Qd3MSo+zZCh8?;&Hp2G;]";
        String emergencyBody = emergency.substring(
                Logic.EMERGENCY_PREFIX.length());
        check("signed emergency verifies",
                Mlg1.verifyEmergency(emergencyBody, serverPub));
        check("emergency display strips signature",
                Logic.emergencyDisplayText(emergency).equals(
                        "Bridge closed at mile 12"));
        check("tampered emergency fails", !Mlg1.verifyEmergency(
                emergencyBody.replace("Bridge", "Tunnel"), serverPub));
        check("unsigned emergency fails",
                !Mlg1.verifyEmergency("Bridge closed", serverPub));

        // Limits: 608 whole, parts split, over refused.
        check("608-byte message splits uplink", Mlg1.sealUplinkParts(
                groupKey, memberSecret, tag, 7, 2, 1, 1,
                repeat("x", 608)).size() == 6);
        check("609-byte message refused", !sealOk(groupKey,
                memberSecret, tag, repeat("x", 609)));
        check("multibyte counted as bytes", !sealOk(groupKey,
                memberSecret, tag, repeat("é", 305))); // 610 bytes

        // Bundle: mlg2 + server public key required.
        String[] error = {""};
        String bundleJson = "{\"format\":\"mlg2-provisioning\","
                + "\"server_public_key\":"
                + "\"A6EHv/POEL4dcN0Y50vAmWfk1jCbpQ1fHdyGZBJVMbg=\","
                + "\"group_tag\":\"a1b2c3d4\",\"group_name\":\"Rescue\","
                + "\"epoch\":2,\"group_key\":"
                + "\"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=\","
                + "\"member_id\":7,\"member_name\":\"Member Seven\","
                + "\"member_secret\":"
                + "\"ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8=\"}";
        Mlg1.Bundle bundle = Mlg1.parseBundle(bundleJson, error);
        check("bundle imports with server key", bundle != null
                && Arrays.equals(bundle.serverPublicKey, serverPub));
        check("old mlg1 bundle rejected",
                Mlg1.parseBundle(bundleJson.replace(
                        "mlg2-provisioning", "mlg1-provisioning"),
                        error) == null);
        check("bundle without server key rejected",
                Mlg1.parseBundle(bundleJson.replace(
                        "\"A6EHv/POEL4dcN0Y50vAmWfk1jCbpQ1fHdyGZBJVMbg=\"",
                        "\"AAAA\""), error) == null);
        check("bundle error carries no secret",
                !error[0].contains("ICEi"));
        check("old bundle without channel defaults slot 1",
                bundle.channelSlot == 1);
        Mlg1.Bundle slotBundle = Mlg1.parseBundle(bundleJson.replace(
                "\"member_secret\"",
                "\"channel_slot\":2,\"member_secret\""), error);
        check("bundle channel slot parsed",
                slotBundle != null && slotBundle.channelSlot == 2);
        check("bundle bad channel slot rejected",
                Mlg1.parseBundle(bundleJson.replace(
                        "\"member_secret\"",
                        "\"channel_slot\":9,\"member_secret\""),
                        error) == null);

        // Book: long outgoing splits, counters persist, forged
        // relay dropped with counter+notice, parts reassemble.
        LockedBook book = new LockedBook();
        LockedBook.Group group = book.importBundle(slotBundle);
        check("import stores group channel slot",
                group.channelSlot == 2);
        java.util.List<LockedBook.Pending> pending = book.sealOutgoing(
                group, repeat("y", 250), 1700000100L);
        check("long outgoing splits into pending parts",
                pending.size() == 3
                && group.nextCounter == 4
                && group.messages.size() == 1);
        LockedBook emojiBook = new LockedBook();
        LockedBook.Group emojiGroup = emojiBook.importBundle(slotBundle);
        emojiBook.sealOutgoing(emojiGroup, "hi 😀 :heart:", 1700000101L);
        check("locked outgoing wire form is shortcode",
                emojiGroup.messages.get(0).text.equals(
                        "hi :smile: :heart:"));
        String saved = book.serialize();
        LockedBook restored = LockedBook.deserialize(saved);
        check("pending parts carry group channel slot",
                pending.get(0).channelSlot == 2
                && restored.pending.get(0).channelSlot == 2
                && restored.groups.get("a1b2c3d4").channelSlot == 2);
        check("pending parts + server key persist",
                restored.pending.size() == 3
                && Arrays.equals(restored.serverPublicKey, serverPub)
                && restored.groups.get("a1b2c3d4").nextCounter == 4);
        check("forged relay dropped in book",
                book.onEnvelope(forged, 1700000300L)
                        == LockedBook.Incoming.NOTICE
                && book.forgedRelayDropped == 1
                && group.messages.size() == 1
                && group.notice.contains("not signed by the server"));
        check("signed downlink filed",
                book.onEnvelope(downlink, 1700000301L)
                        == LockedBook.Incoming.FILED
                && group.messages.size() == 2
                && group.messages.get(1).text.equals("Plow leaving"));
        check("duplicate downlink dropped",
                book.onEnvelope(downlink, 1700000302L)
                        == LockedBook.Incoming.DUPLICATE);
        check("uplink ignored by members",
                book.onEnvelope(uplink, 1700000303L)
                        == LockedBook.Incoming.IGNORED);
        // Signed long downlink parts, out of order, file whole once.
        String part0 = "MLG2:0s^73!_)u(00IC20Lc21zv<ighLhmImRKrngia#0^3M4&NDjdwte|+ilViLgAbK4TQvu7L6c#5#!x!*`bO1l%L?);L(ZrT6IVZh4Quic@4my7LB5~ng-m6TD7Zm9+Dinz~Vzey9_;_8Dfv9axWeUN@61Y$-5t-{~Yqs(svv0U~b^Ax?euQ_6!b8NT%_+_TntvD$";
        String part1 = "MLG2:0s^73!_)u(00IC20Lgd2s}&&}j9<CK_2OwujvjYtP|RBkkmqPoxn|{CR085#a0$8-rvWm1uej)OA`M*h{8Rl^1Uy~$&VA-dF}i1&wzglC4+-AvnT;ZJjx^}j@7RBxUWN(Q^qnHs;|9A18vhW+STn$oDyhLdT;?zGWIK@AgI{5ag{@mlkd7bxXo3mZDFD1mGV1&Z";
        String part2 = "MLG2:0s^73!_)u(00IC20LrYV%_7*r*BEa$W5ewTHGAe{<U7HXm>YeiYW?1;tTym;_w8%DI6~Oz)Q*>x7VQCk!9QBT&P#BBHg27&sx@0Vp@Cd<bOH$A2)2mO3A&|})=E#9dTf@Mg&zT*gsK<VH)xv+U$)O)Wh!pSal)XoJ@!-!Kd2GLkv2DghX4";
        int before = group.messages.size();
        check("part 2 first waits",
                book.onEnvelope(part2, 1700000400L)
                        == LockedBook.Incoming.IGNORED
                && group.messages.size() == before);
        check("part 0 waits",
                book.onEnvelope(part0, 1700000401L)
                        == LockedBook.Incoming.IGNORED
                && group.messages.size() == before);
        check("part 1 completes whole message",
                book.onEnvelope(part1, 1700000402L)
                        == LockedBook.Incoming.FILED
                && group.messages.get(group.messages.size() - 1).text
                        .equals("Road report: " + repeat("x", 87)));
        check("key update rotates epoch and key",
                book.onEnvelope(keyUpdate, 1700000500L)
                        == LockedBook.Incoming.KEY_UPDATED
                && group.epoch == 3);
        check("raw envelope never filed as message text",
                !group.messages.toString().contains("MLG2:"));

        // Offline scope: no internet account surface in the app.
        // Locked groups = bundle paste + mesh only.
        try {
            java.nio.file.Path src = java.nio.file.Paths.get(
                    "app/src/main/java/com/meshmessenger/app");
            check("no NodeServer internet surface files",
                    !java.nio.file.Files.exists(src.resolve("NodeServer.java"))
                    && !java.nio.file.Files.exists(
                            src.resolve("NodeServerLogic.java")));
            String main = new String(java.nio.file.Files.readAllBytes(
                    src.resolve("MainActivity.java")),
                    StandardCharsets.UTF_8);
            for (String gone : new String[] {"NodeServer", "loadHistory",
                    "check_in", "presence", "my_groups", "setMyContact",
                    "verifyEmail", "privateRequest", "claimBundle",
                    "websocket", "showNodeServer"}) {
                check("app has no " + gone, !main.contains(gone));
            }
            check("bundle paste import present",
                    main.contains("Provisioning bundle")
                    && main.contains("parseBundle")
                    && main.contains("importBundle")
                    && main.contains("Add locked group from bundle"));
            check("mesh-only wording present",
                    main.contains("Meshtastic mesh only"));
            check("group channel shown plainly",
                    main.contains("Logic.channelLabel(group.channelSlot)")
                    && main.contains("pending.channelSlot"));
            check("no single transport picker left",
                    !main.contains("Save transport channel"));
        } catch (java.io.IOException e) {
            throw new AssertionError("source grep failed: " + e);
        }

        // Local mute + safety timer + catch-up merge on the book.
        LockedBook book2 = new LockedBook();
        LockedBook.Group g2 = new LockedBook.Group();
        g2.tagHex = "a1b2c3d4";
        g2.name = "Family";
        g2.epoch = 2;
        g2.groupKey = range(0, 32);
        g2.memberId = 7;
        g2.memberName = "Kris";
        g2.memberSecret = range(32, 64);
        g2.memberNames.put(7, "Kris");
        g2.memberNames.put(8, "Bob");
        g2.memberNames.put(9, "Carol");
        book2.groups.put(g2.tagHex, g2);
        LockedBook.Message own = new LockedBook.Message();
        own.ts = 100;
        own.senderMemberId = 7;
        own.text = "on my way";
        own.outgoing = true;
        own.status = "waiting";
        LockedBook.Message fromBob = new LockedBook.Message();
        fromBob.ts = 110;
        fromBob.senderMemberId = 8;
        fromBob.text = "copy";
        fromBob.status = "received";
        LockedBook.Message fromCarol = new LockedBook.Message();
        fromCarol.ts = 120;
        fromCarol.senderMemberId = 9;
        fromCarol.text = "hi all";
        fromCarol.status = "received";
        g2.messages.addAll(java.util.Arrays.asList(
                own, fromBob, fromCarol));
        check("book mute toggle + visible hides sender only",
                book2.toggleMute("member:8")
                && book2.isMuted("member:8")
                && book2.visibleMessages(g2).size() == 2
                && book2.visibleMessages(g2).contains(own)
                && !book2.toggleMute("member:8")
                && book2.visibleMessages(g2).size() == 3
                && book2.toggleMute("Carol")
                && book2.visibleMessages(g2).size() == 2
                && !book2.toggleMute("bad,key"));
        LockedBook.Message ownRelayed = new LockedBook.Message();
        ownRelayed.ts = 100;
        ownRelayed.senderMemberId = 7;
        ownRelayed.text = "on my way";
        ownRelayed.status = "relayed by server";
        LockedBook.Message bobDup = new LockedBook.Message();
        bobDup.ts = 110;
        bobDup.senderMemberId = 8;
        bobDup.text = "copy";
        bobDup.status = "received";
        LockedBook.Message older = new LockedBook.Message();
        older.ts = 90;
        older.senderMemberId = 9;
        older.text = "earlier catch-up";
        older.status = "received";
        LockedBook.Message newer = new LockedBook.Message();
        newer.ts = 130;
        newer.senderMemberId = 8;
        newer.text = "later catch-up";
        newer.status = "received";
        int added = book2.mergeCatchUp(g2, java.util.Arrays.asList(
                newer, bobDup, ownRelayed, older, older));
        check("book catch-up merge dedupes + sorts + upgrades",
                added == 2
                && g2.messages.size() == 5
                && g2.messages.get(0).text.equals("earlier catch-up")
                && g2.messages.get(4).text.equals("later catch-up")
                && "relayed by server".equals(own.status)
                && book2.mergeCatchUp(g2,
                        java.util.Arrays.asList(bobDup)) == 0);
        long safetyT0 = 1700000000000L;
        check("book safety timer starts",
                book2.safetyTimer.start(safetyT0, 3600000L));
        LockedBook reloaded = LockedBook.deserialize(
                book2.serialize());
        check("book mute + safety + messages survive roundtrip",
                reloaded.isMuted("carol")
                && reloaded.safetyTimer.isActive()
                && reloaded.safetyTimer.deadlineMs()
                        == safetyT0 + 3600000L
                && reloaded.groups.get("a1b2c3d4").messages.size()
                        == 5
                && reloaded.visibleMessages(
                        reloaded.groups.get("a1b2c3d4")).size() == 3);
        check("old book without mute/safety loads clean",
                LockedBook.deserialize("{}").mutedKeys.isEmpty()
                && !LockedBook.deserialize("{}").safetyTimer
                        .isActive());


        // Receipt ref matches one message only; messageId kept.
        LockedBook receiptBook = new LockedBook();
        LockedBook.Group rg = receiptBook.importBundle(slotBundle);
        receiptBook.sealOutgoing(rg, "first note", 1700001000L);
        receiptBook.sealOutgoing(rg, "second note", 1700001001L);
        long firstId = rg.messages.get(0).messageId;
        long secondId = rg.messages.get(1).messageId;
        LockedBook receiptRestored = LockedBook.deserialize(
                receiptBook.serialize());
        check("outgoing messageId set + persisted",
                firstId > 0 && secondId > firstId
                && receiptRestored.groups.get(rg.tagHex)
                        .messages.get(0).messageId == firstId
                && receiptRestored.groups.get(rg.tagHex)
                        .messages.get(1).messageId == secondId);
        Logic.Receipt exact = new Logic.Receipt();
        exact.ref = rg.tagHex + ":" + rg.memberId + ":" + firstId;
        exact.status = "delivered";
        exact.epochSeconds = 1700001100L;
        int pendingBefore = receiptBook.pending.size();
        check("verified receipt marks only exact ref message",
                receiptBook.applyVerifiedReceipt(exact)
                && rg.messages.get(0).status.startsWith("delivered")
                && "waiting".equals(rg.messages.get(1).status)
                && receiptBook.pending.size() == pendingBefore - 1
                && receiptBook.pending.stream().allMatch(
                        p -> p.messageId == secondId));
        Logic.Receipt wrongMember = new Logic.Receipt();
        wrongMember.ref = rg.tagHex + ":99:" + secondId;
        wrongMember.status = "delivered";
        Logic.Receipt wrongId = new Logic.Receipt();
        wrongId.ref = rg.tagHex + ":" + rg.memberId + ":999999";
        wrongId.status = "delivered";
        Logic.Receipt wrongTag = new Logic.Receipt();
        wrongTag.ref = "deadbeef:" + rg.memberId + ":" + secondId;
        wrongTag.status = "delivered";
        check("receipt wrong member/id/tag changes nothing",
                !receiptBook.applyVerifiedReceipt(wrongMember)
                && !receiptBook.applyVerifiedReceipt(wrongId)
                && !receiptBook.applyVerifiedReceipt(wrongTag)
                && "waiting".equals(rg.messages.get(1).status)
                && receiptBook.pending.size() == pendingBefore - 1);

        // Restricted catch-up: request is Pending only, reply
        // merges and is never filed as chat text.
        LockedBook catchBook = new LockedBook();
        LockedBook.Group cg = catchBook.importBundle(slotBundle);
        catchBook.sealOutgoing(cg, "already here", 1700002000L);
        long ownId = cg.messages.get(0).messageId;
        int msgsBefore = cg.messages.size();
        java.util.List<LockedBook.Pending> catchPending =
                catchBook.sealCatchUpRequest(cg, 1700002001L);
        java.util.List<LockedBook.Pending> catchPending2 =
                catchBook.sealCatchUpRequest(cg, 1700002002L);
        LockedBook freshBook = new LockedBook();
        LockedBook.Group freshGroup =
                freshBook.importBundle(slotBundle);
        check("first catch-up request is exactly MLGCATCH1:0:",
                freshBook.sealCatchUpRequest(freshGroup,
                        1700002000L).get(0).text
                        .equals("MLGCATCH1:0:")
                && freshGroup.messages.isEmpty());
        check("catch-up request pending only, no local message, "
                        + "repeat tap allowed",
                catchPending.size() == 1
                && catchPending2.size() == 1
                && catchPending.get(0).text.equals(
                        "MLGCATCH1:1700002000:" + ownId)
                && cg.messages.size() == msgsBefore);
        try {
            java.security.KeyPair pair = java.security.KeyPairGenerator
                    .getInstance("Ed25519").generateKeyPair();
            byte[] encodedPub = pair.getPublic().getEncoded();
            byte[] rawPub = Arrays.copyOfRange(encodedPub,
                    encodedPub.length - 32, encodedPub.length);
            cg.serverPublicKey = rawPub;
            catchBook.serverPublicKey = rawPub;
            String reply = "MLGCATCHR1:{\"group_tag\":\""
                    + cg.tagHex + "\",\"messages\":["
                    + "{\"id\":501,\"ts\":1700001900,"
                    + "\"sender_member_id\":8,\"sender\":\"Bob\","
                    + "\"text\":\"missed one\"},"
                    + "{\"id\":502,\"ts\":1700001950,"
                    + "\"sender_member_id\":8,\"sender\":\"Bob\","
                    + "\"text\":\"missed two\","
                    + "\"truncated\":true}],"
                    + "\"has_more\":true,\"next_after_ts\":1700001950,"
                    + "\"next_after_id\":502}";
            LockedBook.Incoming last = LockedBook.Incoming.IGNORED;
            long counter = 900;
            for (String env : signedDownlinkParts(pair, cg, 0,
                    1700002100L, 777, reply, counter)) {
                last = catchBook.onEnvelope(env, 1700002100L);
                counter++;
            }
            check("signed catch-up reply merges, not filed as text",
                    last == LockedBook.Incoming.FILED
                    && cg.messages.size() == msgsBefore + 2
                    && cg.messages.stream().anyMatch(
                            m -> m.text.equals("missed one")
                                    && m.messageId == 501)
                    && cg.messages.stream().noneMatch(
                            m -> m.text.startsWith("MLGCATCH"))
                    && cg.notice.contains("More waiting")
                    && cg.notice.contains("1700001950:502")
                    && cg.notice.contains("truncated")
                    && cg.messages.stream().anyMatch(
                            m -> m.messageId == 502
                                    && m.status.contains(
                                            "truncated")));
            // A member-sent catch-up reply is dropped.
            int sizeBeforeFake = cg.messages.size();
            for (String env : signedDownlinkParts(pair, cg, 8,
                    1700002200L, 778,
                    "MLGCATCHR1:{\"messages\":[{\"ts\":1700002150,"
                            + "\"sender_member_id\":8,\"id\":503,"
                            + "\"text\":\"fake missed\"}]}",
                    950)) {
                catchBook.onEnvelope(env, 1700002200L);
            }
            check("member-sent catch-up reply dropped",
                    cg.messages.size() == sizeBeforeFake
                    && cg.messages.stream().noneMatch(
                            m -> m.text.equals("fake missed")));
            // Own relay matches by messageId, not identical text.
            LockedBook relayBook = new LockedBook();
            LockedBook.Group relayGroup =
                    relayBook.importBundle(slotBundle);
            relayGroup.serverPublicKey = rawPub;
            relayBook.serverPublicKey = rawPub;
            relayBook.sealOutgoing(relayGroup, "same words",
                    1700003000L);
            relayBook.sealOutgoing(relayGroup, "same words",
                    1700003100L);
            long relayFirstId =
                    relayGroup.messages.get(0).messageId;
            long relaySecondId =
                    relayGroup.messages.get(1).messageId;
            LockedBook.Incoming relayResult =
                    LockedBook.Incoming.IGNORED;
            // Downlink messageId carries the second message's id
            // (server echoes the uplink id it relayed).
            for (String env : signedDownlinkParts(pair, relayGroup,
                    relayGroup.memberId, 1700003100L,
                    relaySecondId, "same words", 1200)) {
                relayResult = relayBook.onEnvelope(
                        env, 1700003200L);
            }
            check("own relay matches exact messageId only",
                    relayResult == LockedBook.Incoming.OWN_RELAY
                    && relayFirstId != relaySecondId
                    && "waiting".equals(
                            relayGroup.messages.get(0).status)
                    && "relayed by server".equals(
                            relayGroup.messages.get(1).status)
                    && relayGroup.messages.size() == 2);
        } catch (java.security.GeneralSecurityException e) {
            throw new AssertionError("catch-up signing: " + e);
        }

        System.out.println("LockedChecks: " + passed + " passed");
    }


    // Signed downlink part envelopes for a whole text, signed
    // the way the server signs: Ed25519 over
    // "mlg2/downlink" || header || nonce || ciphertext, with
    // the signature appended after the ciphertext.
    private static java.util.List<String> signedDownlinkParts(
            java.security.KeyPair pair, LockedBook.Group group,
            int senderMemberId, long timestamp, long messageId,
            String text, long firstCounter)
            throws java.security.GeneralSecurityException {
        byte[] whole = text.getBytes(StandardCharsets.UTF_8);
        int count = Math.max(1,
                (whole.length + Mlg1.MAX_DOWNLINK_CHUNK - 1)
                        / Mlg1.MAX_DOWNLINK_CHUNK);
        java.util.List<String> out = new java.util.ArrayList<>();
        for (int i = 0; i < count; i++) {
            int off = i * Mlg1.MAX_DOWNLINK_CHUNK;
            int take = Math.min(Mlg1.MAX_DOWNLINK_CHUNK,
                    whole.length - off);
            byte[] plain = new byte[12 + take];
            plain[0] = (byte) (senderMemberId >> 8);
            plain[1] = (byte) senderMemberId;
            plain[2] = (byte) (timestamp >> 24);
            plain[3] = (byte) (timestamp >> 16);
            plain[4] = (byte) (timestamp >> 8);
            plain[5] = (byte) timestamp;
            plain[6] = (byte) (messageId >> 24);
            plain[7] = (byte) (messageId >> 16);
            plain[8] = (byte) (messageId >> 8);
            plain[9] = (byte) messageId;
            plain[10] = (byte) i;
            plain[11] = (byte) count;
            System.arraycopy(whole, off, plain, 12, take);
            String sealed = Mlg1.seal(Mlg1.KIND_DOWNLINK,
                    Mlg1.hexDecode(group.tagHex), 0, group.epoch,
                    firstCounter + i,
                    Mlg1.downlinkKey(group.groupKey,
                            Mlg1.hexDecode(group.tagHex),
                            group.epoch),
                    plain);
            byte[] raw = Mlg1.b85Decode(
                    sealed.substring(Mlg1.PREFIX.length()));
            java.security.Signature signer =
                    java.security.Signature.getInstance("Ed25519");
            signer.initSign(pair.getPrivate());
            signer.update("mlg2/downlink".getBytes(
                    StandardCharsets.UTF_8));
            signer.update(raw);
            byte[] sig = signer.sign();
            byte[] joined = Arrays.copyOf(raw,
                    raw.length + sig.length);
            System.arraycopy(sig, 0, joined, raw.length,
                    sig.length);
            out.add(Mlg1.PREFIX + Mlg1.b85Encode(joined));
        }
        return out;
    }

    private static boolean base85Roundtrip() {
        for (int len = 0; len <= 64; len++) {
            byte[] data = range(0, len);
            if (!Arrays.equals(Mlg1.b85Decode(Mlg1.b85Encode(data)), data)) {
                return false;
            }
        }
        return true;
    }

    private static boolean sealOk(byte[] gk, byte[] ms, byte[] tag,
                                  String text) {
        try {
            java.util.List<String> parts = Mlg1.sealUplinkParts(
                    gk, ms, tag, 7, 2, 1, 1, text);
            for (String part : parts) {
                if (part.length() > 200) {
                    return false;
                }
            }
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
