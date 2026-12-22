package com.meshmessenger.app;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/* loaded from: classes.dex */
public final class Proto {
    public static final int BROADCAST = -1;
    public static final int MAX_PACKET = 512;
    public static final int PORT_ROUTING = 5;
    public static final int PORT_TEXT = 1;
    public static final int PORT_POSITION = 3;
    public static final int PORT_TELEMETRY = 67;

    public static final class FromRadio {
        public int channel;
        public int channelRole;
        public int configCompleteId;
        public int from;
        public int kind;
        public int myNodeNum;
        public int nodeNum;
        public int packetId;
        public boolean rebooted;
        public int requestId;
        public int rxTime;
        public int to;
        public String nodeLongName = "";
        public String nodeShortName = "";
        public String nodeUserId = "";
        public boolean nodeHasPublicKey = false;
        public long nodeLastHeard = 0L;
        public int nodeChannel = -1;
        public int nodeHopsAway = -1;
        public boolean nodeFavorite = false;
        public boolean nodeHasPosition = false;
        public double nodeLatitude = 0.0d;
        public double nodeLongitude = 0.0d;
        public int nodeAltitude = 0;
        public boolean nodeHasAltitude = false;
        public long nodePositionTime = 0L;
        public int nodeBatteryLevel = -1;
        public float nodeVoltage = 0.0f;
        public float nodeSnr = Float.NaN;
        public int channelIndex = -1;
        public String channelName = "";
        public byte[] channelPsk = new byte[0];
        public int portnum = -1;
        public byte[] payload = new byte[0];
        public int routingError = -1;
        // QueueStatus (FromRadio field 11): radio-side send queue.
        // res != 0 = packet rejected by the radio; free/maxlen =
        // queue slots; mesh_packet_id = packet it refers to.
        public int queueRes = 0;
        public int queueFree = -1;
        public int queueMaxLen = -1;
        public int queuePacketId = 0;
    }

    private Proto() {
    }

    static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        Writer() {
        }

        Writer varintField(int i, long j) {
            tag(i, 0);
            varint(j);
            return this;
        }

        Writer fixed32Field(int i, int i2) {
            tag(i, 5);
            this.out.write(i2 & 255);
            this.out.write((i2 >>> 8) & 255);
            this.out.write((i2 >>> 16) & 255);
            this.out.write((i2 >>> 24) & 255);
            return this;
        }

        Writer bytesField(int i, byte[] bArr) {
            tag(i, 2);
            varint(bArr.length);
            this.out.write(bArr, 0, bArr.length);
            return this;
        }

        Writer messageField(int i, byte[] bArr) {
            return bytesField(i, bArr);
        }

        private void tag(int i, int i2) {
            varint((i << 3) | i2);
        }

        private void varint(long j) {
            while (true) {
                int i = (int) (127 & j);
                j >>>= 7;
                if (j == 0) {
                    this.out.write(i);
                    return;
                }
                this.out.write(i | 128);
            }
        }

        byte[] toBytes() {
            return this.out.toByteArray();
        }
    }

    static final class Reader {
        private final byte[] data;
        private final int end;
        private int pos;
        int wireType;

        Reader(byte[] bArr) {
            this(bArr, 0, bArr == null ? 0 : bArr.length);
        }

        Reader(byte[] bArr, int i, int i2) {
            this.data = bArr;
            this.pos = i;
            this.end = Math.min(i2, bArr == null ? 0 : bArr.length);
        }

        boolean hasNext() {
            return this.pos < this.end;
        }

        int nextField() {
            if (this.pos >= this.end) {
                return -1;
            }
            long varint = readVarint();
            if (varint < 0) {
                return -1;
            }
            this.wireType = (int) (7 & varint);
            int i = (int) (varint >>> 3);
            if (i <= 0) {
                return -1;
            }
            return i;
        }

        long readVarint() {
            long j = 0;
            int i = 0;
            while (true) {
                int i2 = this.pos;
                if (i2 < this.end && i < 64) {
                    byte[] bArr = this.data;
                    this.pos = i2 + 1;
                    j |= (long) (bArr[i2] & 127) << i;
                    if ((bArr[i2] & 255 & 128) == 0) {
                        return j;
                    }
                    i += 7;
                } else {
                    return -1L;
                }
            }
        }

        int readFixed32() {
            int i = this.end;
            int i2 = this.pos;
            if (i - i2 < 4) {
                this.pos = i;
                return 0;
            }
            byte[] bArr = this.data;
            int i3 = ((bArr[i2 + 2] & 255) << 16) | ((bArr[i2 + 3] & 255) << 24) | (bArr[i2] & 255) | ((bArr[i2 + 1] & 255) << 8);
            this.pos = i2 + 4;
            return i3;
        }

        byte[] readBytes() {
            long varint = readVarint();
            if (varint >= 0) {
                int i = this.end;
                int i2 = this.pos;
                if (varint <= i - i2) {
                    int i3 = (int) varint;
                    byte[] bArr = new byte[i3];
                    System.arraycopy(this.data, i2, bArr, 0, i3);
                    this.pos += i3;
                    return bArr;
                }
            }
            this.pos = this.end;
            return null;
        }

        String readString() {
            byte[] bytes = readBytes();
            return bytes == null ? "" : new String(bytes, StandardCharsets.UTF_8);
        }

        // Cleaned up from the decompile (its switch fall-through and
        // always-false return were decompiler artifacts): skip one field
        // value, true when skipped cleanly.
        boolean skip() {
            switch (this.wireType) {
                case 0:
                    for (int i = 0; i < 10 && this.pos < this.end; i++) {
                        byte[] bArr = this.data;
                        int i2 = this.pos;
                        this.pos = i2 + 1;
                        if ((bArr[i2] & 128) == 0) {
                            return true;
                        }
                    }
                    return false;
                case 1:
                    if (this.end - this.pos < 8) {
                        this.pos = this.end;
                        return false;
                    }
                    this.pos += 8;
                    return true;
                case 2:
                    return readBytes() != null;
                case 5:
                    if (this.end - this.pos < 4) {
                        this.pos = this.end;
                        return false;
                    }
                    this.pos += 4;
                    return true;
                default:
                    this.pos = this.end;
                    return false;
            }
        }
    }

    public static byte[] encodeWantConfig(int i) {
        return new Writer().varintField(3, i & 4294967295L).toBytes();
    }

    public static byte[] encodeHeartbeat(int i) {
        return new Writer().messageField(7, new Writer().varintField(1, i & 4294967295L).toBytes()).toBytes();
    }

    public static byte[] encodeTextPacket(int i, int i2, byte[] bArr) {
        return encodeTextPacket(BROADCAST, i, i2, bArr);
    }

    // v1.7: same text packet addressed to one node (to = node num) instead of
    // broadcast, for per-person messages in direct mode. want_ack (field 10)
    // stays set so the existing ack tracking proves delivery the same way.
    public static byte[] encodeTextPacket(int to, int i, int i2, byte[] bArr) {
        return new Writer().messageField(1, new Writer().fixed32Field(2, to).varintField(3, i).messageField(4, new Writer().varintField(1, 1L).bytesField(2, bArr).toBytes()).fixed32Field(6, i2).varintField(10, 1L).toBytes()).toBytes();
    }

    // Official sends AdminMessage.set_time_only (field 43,
    // fixed32 epoch) to its own node on my_info. ADMIN_APP=6.
    public static byte[] encodeSetTimeOnly(int myNodeNum, int packetId, long epochSeconds) {
        byte[] admin = new Writer().fixed32Field(43, (int) epochSeconds).toBytes();
        return new Writer().messageField(1, new Writer().fixed32Field(2, myNodeNum)
                .varintField(3, 0)
                .messageField(4, new Writer().varintField(1, 6L).bytesField(2, admin).toBytes())
                .fixed32Field(6, packetId).toBytes()).toBytes();
    }

    public static FromRadio parseFromRadio(byte[] bArr) {
        byte[] bytes;
        FromRadio fromRadio = new FromRadio();
        if (bArr == null || bArr.length == 0) {
            return fromRadio;
        }
        try {
            Reader reader = new Reader(bArr);
            while (true) {
                int iNextField = reader.nextField();
                if (iNextField <= 0) {
                    break;
                }
                if (iNextField > 0) {
                    if (iNextField > 0) {
                        boolean z = true;
                        switch (iNextField) {
                            case Speaker.UNAVAILABLE /* 2 */:
                                bytes = reader.wireType == 2 ? reader.readBytes() : null;
                                if (bytes != null) {
                                    fromRadio.kind = 2;
                                    parseMeshPacket(bytes, fromRadio);
                                    break;
                                } else {
                                    if (!reader.skip()) {
                                        return fromRadio;
                                    }
                                    break;
                                }
                            case 3:
                                bytes = reader.wireType == 2 ? reader.readBytes() : null;
                                if (bytes != null) {
                                    fromRadio.kind = 3;
                                    Reader reader2 = new Reader(bytes);
                                    while (true) {
                                        int iNextField2 = reader2.nextField();
                                        if (iNextField2 <= 0) {
                                            break;
                                        }
                                        if (iNextField2 == 1 && reader2.wireType == 0) {
                                            fromRadio.myNodeNum = (int) reader2.readVarint();
                                        } else if (!reader2.skip()) {
                                            break;
                                        }
                                    }
                                    break;
                                } else {
                                    if (!reader.skip()) {
                                        return fromRadio;
                                    }
                                    break;
                                }
                            case 4:
                                bytes = reader.wireType == 2 ? reader.readBytes() : null;
                                if (bytes != null) {
                                    fromRadio.kind = 4;
                                    parseNodeInfo(bytes, fromRadio);
                                    break;
                                } else {
                                    if (!reader.skip()) {
                                        return fromRadio;
                                    }
                                    break;
                                }
                            case PORT_ROUTING /* 5 */:
                            case 6:
                            case 9:
                            default:
                                if (!reader.skip()) {
                                    return fromRadio;
                                }
                                break;
                            case 7:
                                if (reader.wireType == 0) {
                                    fromRadio.kind = 7;
                                    fromRadio.configCompleteId = (int) reader.readVarint();
                                    break;
                                } else {
                                    if (!reader.skip()) {
                                        return fromRadio;
                                    }
                                    break;
                                }
                            case 8:
                                if (reader.wireType == 0) {
                                    fromRadio.kind = 8;
                                    if (reader.readVarint() == 0) {
                                        z = false;
                                    }
                                    fromRadio.rebooted = z;
                                    break;
                                } else {
                                    if (!reader.skip()) {
                                        return fromRadio;
                                    }
                                    break;
                                }
                            case 10:
                                bytes = reader.wireType == 2 ? reader.readBytes() : null;
                                if (bytes != null) {
                                    fromRadio.kind = 10;
                                    parseChannel(bytes, fromRadio);
                                    break;
                                } else {
                                    if (!reader.skip()) {
                                        return fromRadio;
                                    }
                                    break;
                                }
                            case 11:
                                bytes = reader.wireType == 2 ? reader.readBytes() : null;
                                if (bytes != null) {
                                    fromRadio.kind = 11;
                                    parseQueueStatus(bytes, fromRadio);
                                    break;
                                } else {
                                    if (!reader.skip()) {
                                        return fromRadio;
                                    }
                                    break;
                                }
                        }
                    }
                }
            }
        } catch (Exception e) {
        }
        return fromRadio;
    }

    private static void parseMeshPacket(byte[] bArr, FromRadio fromRadio) {
        Reader reader = new Reader(bArr);
        while (true) {
            int iNextField = reader.nextField();
            if (iNextField > 0) {
                switch (iNextField) {
                    case 1:
                        if (reader.wireType != 5) {
                            if (reader.skip()) {
                                break;
                            } else {
                                return;
                            }
                        } else {
                            fromRadio.from = reader.readFixed32();
                            break;
                        }
                    case Speaker.UNAVAILABLE /* 2 */:
                        if (reader.wireType != 5) {
                            if (reader.skip()) {
                                break;
                            } else {
                                return;
                            }
                        } else {
                            fromRadio.to = reader.readFixed32();
                            break;
                        }
                    case 3:
                        if (reader.wireType != 0) {
                            if (reader.skip()) {
                                break;
                            } else {
                                return;
                            }
                        } else {
                            fromRadio.channel = (int) reader.readVarint();
                            break;
                        }
                    case 4:
                        byte[] bytes = reader.wireType == 2 ? reader.readBytes() : null;
                        if (bytes != null) {
                            parseData(bytes, fromRadio);
                            break;
                        } else if (reader.skip()) {
                            break;
                        } else {
                            return;
                        }
                    case PORT_ROUTING /* 5 */:
                    default:
                        if (reader.skip()) {
                            break;
                        } else {
                            return;
                        }
                    case 6:
                        if (reader.wireType != 5) {
                            if (reader.skip()) {
                                break;
                            } else {
                                return;
                            }
                        } else {
                            fromRadio.packetId = reader.readFixed32();
                            break;
                        }
                    case 7:
                        if (reader.wireType != 5) {
                            if (reader.skip()) {
                                break;
                            } else {
                                return;
                            }
                        } else {
                            fromRadio.rxTime = reader.readFixed32();
                            break;
                        }
                }
            } else {
                return;
            }
        }
    }

    private static void parseData(byte[] bArr, FromRadio fromRadio) {
        Reader reader = new Reader(bArr);
        while (true) {
            int iNextField = reader.nextField();
            if (iNextField > 0) {
                switch (iNextField) {
                    case 1:
                        if (reader.wireType != 0) {
                            if (reader.skip()) {
                                break;
                            } else {
                                return;
                            }
                        } else {
                            fromRadio.portnum = (int) reader.readVarint();
                            break;
                        }
                    case Speaker.UNAVAILABLE /* 2 */:
                        if (reader.wireType != 2) {
                            if (reader.skip()) {
                                break;
                            } else {
                                return;
                            }
                        } else {
                            byte[] bytes = reader.readBytes();
                            if (bytes == null) {
                                bytes = new byte[0];
                            }
                            fromRadio.payload = bytes;
                            break;
                        }
                    case 6:
                        if (reader.wireType != 5) {
                            if (reader.skip()) {
                                break;
                            } else {
                                return;
                            }
                        } else {
                            fromRadio.requestId = reader.readFixed32();
                            break;
                        }
                    default:
                        if (reader.skip()) {
                            break;
                        } else {
                            return;
                        }
                }
            } else if (fromRadio.portnum == PORT_POSITION) {
                parsePosition(fromRadio.payload, fromRadio);
                return;
            } else if (fromRadio.portnum == PORT_TELEMETRY) {
                parseTelemetry(fromRadio.payload, fromRadio);
                return;
            } else if (fromRadio.portnum == 5) {
                fromRadio.routingError = 0;
                Reader reader2 = new Reader(fromRadio.payload);
                while (true) {
                    int iNextField2 = reader2.nextField();
                    if (iNextField2 > 0) {
                        if (iNextField2 == 3 && reader2.wireType == 0) {
                            long varint = reader2.readVarint();
                            if (varint >= 0) {
                                fromRadio.routingError = (int) varint;
                            } else {
                                fromRadio.routingError = -1;
                                return;
                            }
                        } else if (!reader2.skip()) {
                            fromRadio.routingError = -1;
                            return;
                        }
                    } else {
                        return;
                    }
                }
            } else {
                return;
            }
        }
    }

    // NodeInfo: num=1, user=2 (id=1, long_name=2, short_name=3,
    // public_key=8), position=3, snr=4, last_heard=5,
    // device_metrics=6, channel=7, via_mqtt=8, hops_away=9,
    // is_favorite=10. A node with no user/name is still a node:
    // it gets its own separate chat under its !hex id.
    private static void parseNodeInfo(byte[] bArr, FromRadio fromRadio) {
        Reader reader = new Reader(bArr);
        while (true) {
            int iNextField = reader.nextField();
            if (iNextField <= 0) {
                return;
            }
            if (iNextField == 1 && reader.wireType == 0) {
                fromRadio.nodeNum = (int) reader.readVarint();
            } else if (iNextField == 2 && reader.wireType == 2) {
                byte[] bytes = reader.readBytes();
                if (bytes == null) {
                    return;
                }
                Reader reader2 = new Reader(bytes);
                while (true) {
                    int iNextField2 = reader2.nextField();
                    if (iNextField2 <= 0) {
                        break;
                    }
                    if (iNextField2 == 1 && reader2.wireType == 2) {
                        fromRadio.nodeUserId = reader2.readString();
                    } else if (iNextField2 == 2 && reader2.wireType == 2) {
                        fromRadio.nodeLongName = reader2.readString();
                    } else if (iNextField2 == 3 && reader2.wireType == 2) {
                        fromRadio.nodeShortName = reader2.readString();
                    } else if (iNextField2 == 8 && reader2.wireType == 2) {
                        byte[] key = reader2.readBytes();
                        fromRadio.nodeHasPublicKey = key != null && key.length > 0;
                    } else if (!reader2.skip()) {
                        break;
                    }
                }
            } else if (iNextField == 3 && reader.wireType == 2) {
                byte[] pos = reader.readBytes();
                if (pos == null) {
                    return;
                }
                parsePosition(pos, fromRadio);
            } else if (iNextField == 4 && reader.wireType == 5) {
                fromRadio.nodeSnr = Float.intBitsToFloat(reader.readFixed32());
            } else if (iNextField == 6 && reader.wireType == 2) {
                byte[] metrics = reader.readBytes();
                if (metrics == null) {
                    return;
                }
                parseDeviceMetrics(metrics, fromRadio);
            } else if (iNextField == 5 && (reader.wireType == 0 || reader.wireType == 5)) {
                fromRadio.nodeLastHeard = reader.wireType == 5
                        ? Integer.toUnsignedLong(reader.readFixed32()) : reader.readVarint();
            } else if (iNextField == 7 && reader.wireType == 0) {
                fromRadio.nodeChannel = (int) reader.readVarint();
            } else if (iNextField == 9 && reader.wireType == 0) {
                fromRadio.nodeHopsAway = (int) reader.readVarint();
            } else if (iNextField == 10 && reader.wireType == 0) {
                fromRadio.nodeFavorite = reader.readVarint() != 0;
            } else if (!reader.skip()) {
                return;
            }
        }
    }

    // Position: latitude_i=1 sfixed32, longitude_i=2 sfixed32
    // (degrees x 1e7), altitude=3, time=4 fixed32, timestamp=7
    // fixed32. 0,0 is Meshtastic's "no fix" and is not plotted.
    static void parsePosition(byte[] bArr, FromRadio fromRadio) {
        if (bArr == null) return;
        Reader reader = new Reader(bArr);
        int latI = 0, lonI = 0;
        boolean haveLat = false, haveLon = false;
        while (true) {
            int f = reader.nextField();
            if (f <= 0) break;
            if (f == 1 && reader.wireType == 5) {
                latI = reader.readFixed32(); haveLat = true;
            } else if (f == 2 && reader.wireType == 5) {
                lonI = reader.readFixed32(); haveLon = true;
            } else if (f == 3 && reader.wireType == 0) {
                fromRadio.nodeAltitude = (int) reader.readVarint();
                fromRadio.nodeHasAltitude = true;
            } else if ((f == 4 || f == 7) && reader.wireType == 5) {
                long t = Integer.toUnsignedLong(reader.readFixed32());
                if (t > fromRadio.nodePositionTime) fromRadio.nodePositionTime = t;
            } else if (!reader.skip()) {
                break;
            }
        }
        if (haveLat && haveLon && (latI != 0 || lonI != 0)) {
            double lat = latI / 1.0e7d, lon = lonI / 1.0e7d;
            if (lat >= -90.0d && lat <= 90.0d && lon >= -180.0d && lon <= 180.0d) {
                fromRadio.nodeLatitude = lat;
                fromRadio.nodeLongitude = lon;
                fromRadio.nodeHasPosition = true;
            }
        }
    }

    // DeviceMetrics: battery_level=1 (0-100, >100 = plugged in
    // on some firmware), voltage=2 float.
    static void parseDeviceMetrics(byte[] bArr, FromRadio fromRadio) {
        if (bArr == null) return;
        Reader reader = new Reader(bArr);
        while (true) {
            int f = reader.nextField();
            if (f <= 0) break;
            if (f == 1 && reader.wireType == 0) {
                fromRadio.nodeBatteryLevel = (int) reader.readVarint();
            } else if (f == 2 && reader.wireType == 5) {
                fromRadio.nodeVoltage = Float.intBitsToFloat(reader.readFixed32());
            } else if (!reader.skip()) {
                break;
            }
        }
    }

    // Telemetry: time=1 fixed32, device_metrics=2.
    static void parseTelemetry(byte[] bArr, FromRadio fromRadio) {
        if (bArr == null) return;
        Reader reader = new Reader(bArr);
        while (true) {
            int f = reader.nextField();
            if (f <= 0) break;
            if (f == 2 && reader.wireType == 2) {
                byte[] metrics = reader.readBytes();
                if (metrics == null) return;
                parseDeviceMetrics(metrics, fromRadio);
            } else if (!reader.skip()) {
                break;
            }
        }
    }

    // QueueStatus: res (1, int32), free (2, uint32),
    // maxlen (3, uint32), mesh_packet_id (4, uint32).
    private static void parseQueueStatus(byte[] bArr, FromRadio fromRadio) {
        Reader reader = new Reader(bArr);
        while (true) {
            int iNextField = reader.nextField();
            if (iNextField > 0) {
                if (reader.wireType != 0) {
                    if (!reader.skip()) {
                        return;
                    }
                } else if (iNextField == 1) {
                    fromRadio.queueRes = (int) reader.readVarint();
                } else if (iNextField == 2) {
                    fromRadio.queueFree = (int) reader.readVarint();
                } else if (iNextField == 3) {
                    fromRadio.queueMaxLen = (int) reader.readVarint();
                } else if (iNextField == 4) {
                    fromRadio.queuePacketId = (int) reader.readVarint();
                } else if (!reader.skip()) {
                    return;
                }
            } else {
                return;
            }
        }
    }

    private static void parseChannel(byte[] bArr, FromRadio fromRadio) {
        Reader reader = new Reader(bArr);
        while (true) {
            int iNextField = reader.nextField();
            if (iNextField > 0) {
                if (iNextField == 1 && reader.wireType == 0) {
                    fromRadio.channelIndex = (int) reader.readVarint();
                } else if (iNextField == 3 && reader.wireType == 0) {
                    fromRadio.channelRole = (int) reader.readVarint();
                } else if (iNextField == 2 && reader.wireType == 2) {
                    byte[] bytes = reader.readBytes();
                    if (bytes == null) {
                        return;
                    }
                    Reader reader2 = new Reader(bytes);
                    while (true) {
                        int iNextField2 = reader2.nextField();
                        if (iNextField2 > 0) {
                            if (iNextField2 != 2 || reader2.wireType != 2) {
                                if (iNextField2 == 3 && reader2.wireType == 2) {
                                    fromRadio.channelName = reader2.readString();
                                } else if (!reader2.skip()) {
                                    break;
                                }
                            } else {
                                byte[] bytes2 = reader2.readBytes();
                                if (bytes2 == null) {
                                    bytes2 = new byte[0];
                                }
                                fromRadio.channelPsk = bytes2;
                            }
                        } else {
                            break;
                        }
                    }
                } else if (!reader.skip()) {
                    return;
                }
            } else {
                return;
            }
        }
    }

    public static boolean isPublicPsk(byte[] bArr) {
        return bArr == null || bArr.length <= 1;
    }

    public static boolean isSimplePsk(byte[] bArr) {
        return bArr != null && bArr.length == 1 && (bArr[0] & 255) >= 2;
    }

    public static boolean isPrivatePsk(byte[] bArr) {
        return bArr != null && (bArr.length == 16 || bArr.length == 32);
    }

    public static String nodeIdHex(int i) {
        return String.format("!%08x", Integer.valueOf(i));
    }

    public static byte[] frameStream(byte[] bArr) {
        // v1.32: the stream framer rejects payloads over
        // MAX_PACKET (512) as lost sync, so framing one would
        // send bytes the peer can only drop/desync on. Refuse.
        if (bArr == null || bArr.length > MAX_PACKET) {
            throw new IllegalArgumentException(
                    "stream frame payload over " + MAX_PACKET + " bytes");
        }
        byte[] bArr2 = new byte[bArr.length + 4];
        bArr2[0] = -108;
        bArr2[1] = -61;
        bArr2[2] = (byte) ((bArr.length >>> 8) & 255);
        bArr2[3] = (byte) (bArr.length & 255);
        System.arraycopy(bArr, 0, bArr2, 4, bArr.length);
        return bArr2;
    }

    // Wake bytes the official app sends on TCP connect, before
    // anything else (StreamFrameCodec.WAKE_BYTES, TcpTransport):
    // four START1 bytes, flushed. v1.12 wrongly called these
    // serial-only — the official TCP transport sends them too.
    public static final byte[] WAKE_BYTES = {-108, -108, -108, -108};

    // Stream framing 0x94 0xc3 + 2-byte big-endian length,
    // mirroring the official app's StreamFrameCodec.step()
    // byte-at-a-time state machine exactly:
    //   ptr 0 hunting: 0x94 -> 1, other bytes are device log noise
    //   ptr 1: 0xc3 -> 2; 0x94 again stays (wake bytes absorbed);
    //          anything else = lost sync, re-feed byte once
    //   ptr 2: length MSB; ptr 3: length, >512 lost sync + re-feed,
    //          0 = empty packet emitted
    //   ptr >=4: payload until complete, then emit, ptr = 0
    public static final class StreamFramer {
        private int ptr = 0;
        private int msb = 0;
        private int packetLen = 0;
        private final byte[] rxPacket = new byte[MAX_PACKET];
        private final List<byte[]> emitted = new ArrayList();

        public List<byte[]> feed(byte[] bArr, int i, int i2) {
            emitted.clear();
            if (bArr == null || i2 <= 0) {
                return new ArrayList(emitted);
            }
            for (int j = i; j < i + i2; j++) {
                if (!step(bArr[j])) {
                    step(bArr[j]);
                }
            }
            return new ArrayList(emitted);
        }

        // Returns false on lost sync; caller re-feeds the byte once
        // so a 0x94 that caused the desync can start a new frame.
        boolean step(byte b) {
            switch (ptr) {
                case 0:
                    if (b == -108) {
                        ptr = 1;
                    }
                    return true;
                case 1:
                    if (b == -61) {
                        ptr = 2;
                        return true;
                    }
                    if (b == -108) {
                        return true;
                    }
                    ptr = 0;
                    return false;
                case 2:
                    msb = b & 255;
                    ptr = 3;
                    return true;
                case 3:
                    packetLen = (msb << 8) | (b & 255);
                    if (packetLen > MAX_PACKET) {
                        ptr = 0;
                        return false;
                    }
                    if (packetLen == 0) {
                        emitted.add(new byte[0]);
                        ptr = 0;
                    } else {
                        ptr = 4;
                    }
                    return true;
                default:
                    rxPacket[ptr - 4] = b;
                    if (ptr - 3 == packetLen) {
                        byte[] frame = new byte[packetLen];
                        System.arraycopy(rxPacket, 0, frame, 0, packetLen);
                        emitted.add(frame);
                        ptr = 0;
                    } else {
                        ptr++;
                    }
                    return true;
            }
        }
    }
}
