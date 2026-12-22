package com.meshmessenger.app;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

// Simulated Meshtastic radio over in-JVM pipes (sandbox Java
// loopback TCP corrupts bytes, see AGENTS.md; pipes carry the
// identical byte stream). The
// client side runs the exact app sequence: wake bytes, MeshLink
// heartbeat -> 100 ms -> want_config 69420, inter-stage heartbeat
// -> want_config 69421, periodic heartbeat, reboot restart.
// The fake radio asserts every byte the app sends and replies
// with framed my_info / channel / node_info / config_complete,
// split across writes with log noise, like a real radio.
public final class SimRadioChecks {
    private static int passed = 0;

    private static void check(String name, boolean ok) {
        if (!ok) {
            throw new AssertionError("FAILED: " + name);
        }
        passed++;
        System.out.println("ok - sim: " + name);
    }

    // Decode a ToRadio frame: returns {kind, value}
    // kind 3 = want_config_id, 7 = heartbeat nonce.
    private static int[] decodeToRadio(byte[] frame) {
        Proto.Reader reader = new Proto.Reader(frame);
        int field;
        while ((field = reader.nextField()) > 0) {
            if (field == 3 && reader.wireType == 0) {
                return new int[]{3, (int) reader.readVarint()};
            }
            if (field == 7 && reader.wireType == 2) {
                byte[] inner = reader.readBytes();
                Proto.Reader innerReader = new Proto.Reader(inner);
                int innerField;
                while ((innerField = innerReader.nextField()) > 0) {
                    if (innerField == 1 && innerReader.wireType == 0) {
                        return new int[]{7, (int) innerReader.readVarint()};
                    }
                    if (!innerReader.skip()) {
                        break;
                    }
                }
                return new int[]{7, -1};
            }
            if (!reader.skip()) {
                break;
            }
        }
        return new int[]{-1, -1};
    }

    private static byte[] myInfo(int nodeNum) {
        return new Proto.Writer().messageField(3,
                new Proto.Writer().varintField(1, nodeNum & 4294967295L).toBytes()).toBytes();
    }

    private static byte[] channel(int index, String name) {
        byte[] settings = new Proto.Writer()
                .bytesField(2, new byte[]{1})
                .bytesField(3, name.getBytes(StandardCharsets.UTF_8))
                .toBytes();
        return new Proto.Writer().messageField(10,
                new Proto.Writer().varintField(1, index)
                        .messageField(2, settings)
                        .varintField(3, 1)
                        .toBytes()).toBytes();
    }

    private static byte[] nodeInfo(int nodeNum, String longName, String shortName) {
        byte[] user = new Proto.Writer()
                .bytesField(2, longName.getBytes(StandardCharsets.UTF_8))
                .bytesField(3, shortName.getBytes(StandardCharsets.UTF_8))
                .toBytes();
        return new Proto.Writer().messageField(4,
                new Proto.Writer().varintField(1, nodeNum & 4294967295L)
                        .messageField(2, user)
                        .toBytes()).toBytes();
    }

    private static byte[] configComplete(int id) {
        return new Proto.Writer().varintField(7, id).toBytes();
    }

    private static byte[] rebooted() {
        return new Proto.Writer().varintField(8, 1).toBytes();
    }

    private static String seqToString(List<int[]> seq) {
        StringBuilder sb = new StringBuilder();
        for (int[] item : seq) {
            sb.append('[').append(item[0]).append(',').append(item[1]).append(']');
        }
        return sb.toString();
    }

    public static void main(String[] args) throws Exception {
        final List<int[]> receivedByRadio = new CopyOnWriteArrayList();
        final List<String> radioErrors = new CopyOnWriteArrayList();
        final PipedOutputStream clientToRadio = new PipedOutputStream();
        final PipedInputStream radioIn = new PipedInputStream(clientToRadio, 65536);
        final PipedOutputStream radioToClient = new PipedOutputStream();
        final PipedInputStream clientIn = new PipedInputStream(radioToClient, 65536);

        Thread radio = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    InputStream in = radioIn;
                    OutputStream out = radioToClient;
                    // Wake bytes first: 0x94 x4, unframed.
                    byte[] wake = new byte[4];
                    int got = 0;
                    while (got < 4) {
                        int read = in.read(wake, got, 4 - got);
                        if (read < 0) {
                            throw new AssertionError("EOF before wake bytes");
                        }
                        got += read;
                    }
                    for (byte b : wake) {
                        if (b != -108) {
                            radioErrors.add("wake byte not 0x94");
                        }
                    }
                    receivedByRadio.add(new int[]{0, 4});
                    Proto.StreamFramer framer = new Proto.StreamFramer();
                    byte[] buf = new byte[1024];
                    boolean sentStage1 = false;
                    boolean sentStage2 = false;
                    boolean sentReboot = false;
                    while (true) {
                        int read = in.read(buf);
                        if (read < 0) {
                            return;
                        }
                        for (byte[] frame : framer.feed(buf, 0, read)) {
                            if (frame.length == 0) {
                                continue;
                            }
                            int[] decoded = decodeToRadio(frame);
                            receivedByRadio.add(decoded);
                            if (decoded[0] == 3 && decoded[1] == 69420 && !sentStage1) {
                                sentStage1 = true;
                                // Log noise, then frames split mid-header.
                                out.write("radio log line\n".getBytes(StandardCharsets.UTF_8));
                                byte[] framed = Proto.frameStream(myInfo(0x11223344));
                                out.write(framed, 0, 3);
                                out.flush();
                                Thread.sleep(30);
                                out.write(framed, 3, framed.length - 3);
                                out.write(Proto.frameStream(channel(0, "LongFast")));
                                out.write(Proto.frameStream(configComplete(69420)));
                                out.flush();
                            } else if (decoded[0] == 3 && decoded[1] == 69421 && !sentStage2) {
                                sentStage2 = true;
                                out.write(Proto.frameStream(nodeInfo(0x55667788, "Dad", "DAD")));
                                out.write(Proto.frameStream(configComplete(69421)));
                                out.flush();
                                // Then tell the app the radio rebooted;
                                // it must restart stage 1 by itself.
                                Thread.sleep(150);
                                sentReboot = true;
                                out.write(Proto.frameStream(rebooted()));
                                out.flush();
                            } else if (decoded[0] == 3 && decoded[1] == 69420 && sentReboot) {
                                receivedByRadio.add(new int[]{99, 69420});
                                out.write(Proto.frameStream(myInfo(0x11223344)));
                                out.write(Proto.frameStream(configComplete(69420)));
                                out.flush();
                            } else if (decoded[0] == 3 && decoded[1] == 69421 && sentReboot) {
                                out.write(Proto.frameStream(configComplete(69421)));
                                out.flush();
                            }
                        }
                    }
                } catch (Throwable t) {
                    radioErrors.add(String.valueOf(t));
                }
            }
        }, "sim-radio");
        radio.setDaemon(true);
        radio.start();

        // Client: the app's exact TCP sequence.
        final OutputStream clientOut = clientToRadio;
        clientOut.write(Proto.WAKE_BYTES);
        clientOut.flush();

        final List<String> events = new CopyOnWriteArrayList();
        final List<Proto.FromRadio> frames = new CopyOnWriteArrayList();
        MeshLink link = new MeshLink(
                new MeshLink.Sender() {
                    @Override public boolean send(byte[] toRadio) {
                        try {
                            synchronized (clientOut) {
                                clientOut.write(Proto.frameStream(toRadio));
                                clientOut.flush();
                            }
                            return true;
                        } catch (Exception e) {
                            return false;
                        }
                    }
                },
                new MeshLink.Sleeper() {
                    @Override public void sleep(long ms) {
                        try {
                            Thread.sleep(ms);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                },
                new MeshLink.Listener() {
                    @Override public void onReady() {
                        events.add("ready");
                    }

                    @Override public void onNodesComplete() {
                        events.add("nodes");
                    }

                    @Override public void onRestarting() {
                        events.add("restarting");
                    }
                },
                2);

        Thread reader = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    InputStream in = clientIn;
                    Proto.StreamFramer framer = new Proto.StreamFramer();
                    byte[] buf = new byte[1024];
                    int read;
                    while ((read = in.read(buf)) > 0) {
                        for (byte[] frame : framer.feed(buf, 0, read)) {
                            if (frame.length > 0) {
                                frames.add(link.handleFrame(frame));
                            }
                        }
                    }
                } catch (Exception e) {
                    // socket closed at end of test
                }
            }
        }, "sim-client-reader");
        reader.setDaemon(true);
        reader.start();

        link.start();

        long deadline = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < deadline
                && !(events.contains("ready") && events.contains("nodes")
                        && events.contains("restarting"))) {
            Thread.sleep(25);
        }
        // Wait for the post-reboot stage 2 to complete too.
        deadline = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < deadline
                && !(link.isComplete() && receivedByRadio.size() >= 8)) {
            Thread.sleep(25);
        }
        link.sendHeartbeat();
        Thread.sleep(300);

        System.out.println("sim seq=" + seqToString(receivedByRadio)
                + " events=" + events + " errors=" + radioErrors);
        check("radio saw wake bytes first",
                receivedByRadio.size() > 0 && receivedByRadio.get(0)[0] == 0);
        check("no radio errors", radioErrors.isEmpty());
        List<int[]> seq = new ArrayList(receivedByRadio);
        check("pre-handshake heartbeat nonce 2",
                seq.size() > 1 && seq.get(1)[0] == 7 && seq.get(1)[1] == 2);
        check("want_config 69420 after heartbeat",
                seq.size() > 2 && seq.get(2)[0] == 3 && seq.get(2)[1] == 69420);
        check("inter-stage heartbeat nonce 3",
                seq.size() > 3 && seq.get(3)[0] == 7 && seq.get(3)[1] == 3);
        check("want_config 69421 after inter-stage heartbeat",
                seq.size() > 4 && seq.get(4)[0] == 3 && seq.get(4)[1] == 69421);
        check("ready event fired", events.contains("ready"));
        check("nodes complete event fired", events.contains("nodes"));
        boolean sawMyInfo = false;
        boolean sawChannel = false;
        boolean sawNode = false;
        for (Proto.FromRadio frame : frames) {
            if (frame.kind == 3 && frame.myNodeNum == 0x11223344) {
                sawMyInfo = true;
            }
            if (frame.kind == 10 && frame.channelIndex == 0) {
                sawChannel = true;
            }
            if (frame.kind == 4 && frame.nodeNum == 0x55667788
                    && "Dad".equals(frame.nodeLongName)) {
                sawNode = true;
            }
        }
        check("my_info parsed through split frame + noise", sawMyInfo);
        check("channel parsed", sawChannel);
        check("node_info parsed", sawNode);
        check("reboot restarted handshake", events.contains("restarting"));
        boolean sawRestartWantConfig = false;
        for (int[] item : seq) {
            if (item[0] == 99) {
                sawRestartWantConfig = true;
            }
        }
        check("want_config re-sent after reboot", sawRestartWantConfig);
        check("link complete after reboot cycle", link.isComplete());
        check("heartbeat nonce kept climbing", link.nextNonce() >= 6);

        clientToRadio.close();
        radioToClient.close();
        System.out.println("SIM RADIO CHECKS PASSED: " + passed);
    }
}
