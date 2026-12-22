package com.meshmessenger.app;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

// Minimal pure-Java QR encoder (no external dependency): byte
// mode, error-correction level M, versions 1-10, fixed mask 0
// (declared in the format bits, so any QR reader unmasks it).
// That covers an invite QR (username payload) with room to
// spare. A full provisioning bundle is usually larger than the
// version-10 byte capacity (213 bytes) and encode() returns
// null for it honestly instead of drawing a code that cannot
// be scanned; the caller then shows the bundle text to copy.
public final class QrEncoder {
    private QrEncoder() { }

    public static final int MAX_VERSION = 10;
    // Byte-mode payload capacity at EC level M, versions 1..10.
    private static final int[] BYTE_CAPACITY = {
            14, 26, 42, 62, 84, 106, 122, 152, 180, 213};
    // Data codewords total at EC M, versions 1..10.
    private static final int[] DATA_CODEWORDS = {
            16, 28, 44, 64, 86, 108, 124, 154, 182, 216};
    private static final int[] EC_PER_BLOCK = {
            10, 16, 26, 18, 24, 16, 18, 22, 22, 26};
    private static final int[] BLOCKS = {
            1, 1, 1, 2, 2, 4, 4, 4, 5, 5};
    private static final int[][] ALIGNMENT = {
            {}, {6, 18}, {6, 22}, {6, 26}, {6, 30}, {6, 34},
            {6, 22, 38}, {6, 24, 42}, {6, 26, 46}, {6, 28, 50}};
    private static final int[] REMAINDER_BITS = {
            0, 7, 7, 7, 7, 7, 0, 0, 0, 0};
    // Version-information bits for versions 7..10.
    private static final int[] VERSION_INFO = {
            0x07C94, 0x085BC, 0x09A99, 0x0A4D3};
    // Format information: EC level M (00), mask 0.
    static final int FORMAT_BITS_M_MASK0 = 0x5412;

    public static int maxPayloadBytes() {
        return BYTE_CAPACITY[MAX_VERSION - 1];
    }

    // Smallest version that fits, or 0 when it never fits here.
    public static int versionFor(int payloadBytes) {
        for (int v = 1; v <= MAX_VERSION; v++) {
            if (payloadBytes <= BYTE_CAPACITY[v - 1]) {
                return v;
            }
        }
        return 0;
    }

    // Module matrix [row][col], true = dark. No quiet zone;
    // the caller draws one. Null when empty or too large.
    public static boolean[][] encode(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        int version = versionFor(data.length);
        if (version == 0) {
            return null;
        }
        int[] codewords = interleavedCodewords(data, version);
        int size = 17 + 4 * version;
        boolean[][] modules = new boolean[size][size];
        boolean[][] function = new boolean[size][size];
        drawFunctionPatterns(modules, function, version);
        placeData(modules, function, codewords,
                REMAINDER_BITS[version - 1]);
        drawFormatBits(modules, function);
        return modules;
    }

    private static int[] interleavedCodewords(byte[] data,
                                              int version) {
        int dataTotal = DATA_CODEWORDS[version - 1];
        // Bit stream: mode 0100, length, bytes, terminator, pads.
        List<Boolean> bits = new ArrayList<>();
        appendBits(bits, 0x4, 4);
        appendBits(bits, data.length, version <= 9 ? 8 : 16);
        for (byte b : data) {
            appendBits(bits, b & 0xff, 8);
        }
        int capacityBits = dataTotal * 8;
        int terminator = Math.min(4, capacityBits - bits.size());
        appendBits(bits, 0, terminator);
        while (bits.size() % 8 != 0) {
            bits.add(false);
        }
        for (int pad = 0xEC; bits.size() < capacityBits;
                pad ^= 0xEC ^ 0x11) {
            appendBits(bits, pad, 8);
        }
        int[] dataCw = new int[dataTotal];
        for (int i = 0; i < dataTotal; i++) {
            int v = 0;
            for (int j = 0; j < 8; j++) {
                v = (v << 1) | (bits.get(i * 8 + j) ? 1 : 0);
            }
            dataCw[i] = v;
        }
        // Split into blocks (short blocks first), EC per block.
        int blocks = BLOCKS[version - 1];
        int ecLen = EC_PER_BLOCK[version - 1];
        int shortLen = dataTotal / blocks;
        int longBlocks = dataTotal % blocks;
        int[][] blockData = new int[blocks][];
        int[][] blockEc = new int[blocks][];
        int at = 0;
        for (int b = 0; b < blocks; b++) {
            int len = shortLen + (b >= blocks - longBlocks ? 1 : 0);
            blockData[b] = new int[len];
            System.arraycopy(dataCw, at, blockData[b], 0, len);
            at += len;
            blockEc[b] = reedSolomon(blockData[b], ecLen);
        }
        List<Integer> out = new ArrayList<>();
        int maxLen = shortLen + (longBlocks > 0 ? 1 : 0);
        for (int i = 0; i < maxLen; i++) {
            for (int b = 0; b < blocks; b++) {
                if (i < blockData[b].length) {
                    out.add(blockData[b][i]);
                }
            }
        }
        for (int i = 0; i < ecLen; i++) {
            for (int b = 0; b < blocks; b++) {
                out.add(blockEc[b][i]);
            }
        }
        int[] result = new int[out.size()];
        for (int i = 0; i < out.size(); i++) {
            result[i] = out.get(i);
        }
        return result;
    }

    private static void appendBits(List<Boolean> bits, int value,
                                   int count) {
        for (int i = count - 1; i >= 0; i--) {
            bits.add(((value >>> i) & 1) != 0);
        }
    }

    // ---- Reed-Solomon over GF(256), primitive 0x11D ----
    private static final int[] GF_EXP = new int[512];
    private static final int[] GF_LOG = new int[256];
    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            GF_EXP[i] = x;
            GF_LOG[x] = i;
            x <<= 1;
            if ((x & 0x100) != 0) {
                x ^= 0x11D;
            }
        }
        for (int i = 255; i < 512; i++) {
            GF_EXP[i] = GF_EXP[i - 255];
        }
    }

    private static int gfMul(int a, int b) {
        return a == 0 || b == 0 ? 0
                : GF_EXP[GF_LOG[a] + GF_LOG[b]];
    }

    private static int[] reedSolomon(int[] data, int ecLen) {
        // Generator polynomial coefficients (highest degree first,
        // leading 1 dropped in the division loop below).
        int[] divisor = new int[ecLen];
        divisor[ecLen - 1] = 1;
        int root = 1;
        for (int i = 0; i < ecLen; i++) {
            for (int j = 0; j < divisor.length; j++) {
                divisor[j] = gfMul(divisor[j], root);
                if (j + 1 < divisor.length) {
                    divisor[j] ^= divisor[j + 1];
                }
            }
            root = gfMul(root, 0x02);
        }
        int[] result = new int[ecLen];
        for (int b : data) {
            int factor = b ^ result[0];
            System.arraycopy(result, 1, result, 0, ecLen - 1);
            result[ecLen - 1] = 0;
            for (int i = 0; i < ecLen; i++) {
                result[i] ^= gfMul(divisor[i], factor);
            }
        }
        return result;
    }

    // ---- module placement ----
    private static void set(boolean[][] m, boolean[][] fn,
                            int row, int col, boolean dark) {
        if (row >= 0 && row < m.length && col >= 0
                && col < m.length) {
            m[row][col] = dark;
            fn[row][col] = true;
        }
    }

    private static void drawFunctionPatterns(boolean[][] m,
                                             boolean[][] fn,
                                             int version) {
        int size = m.length;
        // Timing patterns.
        for (int i = 0; i < size; i++) {
            set(m, fn, 6, i, i % 2 == 0);
            set(m, fn, i, 6, i % 2 == 0);
        }
        // Finder patterns with separators (three corners).
        drawFinder(m, fn, 3, 3);
        drawFinder(m, fn, size - 4, 3);
        drawFinder(m, fn, 3, size - 4);
        // Alignment patterns, skipping the finder corners.
        int[] centers = ALIGNMENT[version - 1];
        for (int r : centers) {
            for (int c : centers) {
                boolean corner = (r == centers[0] && c == centers[0])
                        || (r == centers[0]
                                && c == centers[centers.length - 1])
                        || (r == centers[centers.length - 1]
                                && c == centers[0]);
                if (!corner) {
                    drawAlignment(m, fn, r, c);
                }
            }
        }
        // Reserve format-bit cells (drawn for real at the end)
        // plus the always-dark module.
        for (int i = 0; i < 9; i++) {
            fn[8][i] = true;
            fn[i][8] = true;
        }
        for (int i = 0; i < 8; i++) {
            fn[8][size - 1 - i] = true;
            fn[size - 1 - i][8] = true;
        }
        set(m, fn, size - 8, 8, true);
        // Version information blocks (versions 7+).
        if (version >= 7) {
            int bits = VERSION_INFO[version - 7];
            for (int i = 0; i < 18; i++) {
                boolean dark = ((bits >>> i) & 1) != 0;
                set(m, fn, i / 3, size - 11 + i % 3, dark);
                set(m, fn, size - 11 + i % 3, i / 3, dark);
            }
        }
    }

    private static void drawFinder(boolean[][] m, boolean[][] fn,
                                   int centerRow, int centerCol) {
        for (int dr = -4; dr <= 4; dr++) {
            for (int dc = -4; dc <= 4; dc++) {
                int dist = Math.max(Math.abs(dr), Math.abs(dc));
                set(m, fn, centerRow + dr, centerCol + dc,
                        dist != 2 && dist != 4);
            }
        }
    }

    private static void drawAlignment(boolean[][] m, boolean[][] fn,
                                      int centerRow, int centerCol) {
        for (int dr = -2; dr <= 2; dr++) {
            for (int dc = -2; dc <= 2; dc++) {
                set(m, fn, centerRow + dr, centerCol + dc,
                        Math.max(Math.abs(dr), Math.abs(dc)) != 1);
            }
        }
    }

    private static void placeData(boolean[][] m, boolean[][] fn,
                                  int[] codewords,
                                  int remainderBits) {
        int size = m.length;
        int totalBits = codewords.length * 8 + remainderBits;
        int bitIndex = 0;
        // Zigzag in 2-column bands from the bottom right,
        // skipping the vertical timing column (6).
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) {
                right = 5;
            }
            for (int vert = 0; vert < size; vert++) {
                for (int j = 0; j < 2; j++) {
                    int col = right - j;
                    boolean upward = ((right + 1) & 2) == 0;
                    int row = upward ? size - 1 - vert : vert;
                    if (fn[row][col]) {
                        continue;
                    }
                    boolean dark = false;
                    if (bitIndex < codewords.length * 8) {
                        dark = ((codewords[bitIndex / 8]
                                >>> (7 - bitIndex % 8)) & 1) != 0;
                    }
                    bitIndex++;
                    if (bitIndex > totalBits) {
                        dark = false;
                    }
                    // Mask 0: flip where (row + col) is even.
                    if ((row + col) % 2 == 0) {
                        dark = !dark;
                    }
                    m[row][col] = dark;
                }
            }
        }
    }

    private static void drawFormatBits(boolean[][] m,
                                       boolean[][] fn) {
        int size = m.length;
        int bits = FORMAT_BITS_M_MASK0;
        // First copy, around the top-left finder.
        for (int i = 0; i <= 5; i++) {
            set(m, fn, 8, i, getBit(bits, i));
        }
        set(m, fn, 8, 7, getBit(bits, 6));
        set(m, fn, 8, 8, getBit(bits, 7));
        set(m, fn, 7, 8, getBit(bits, 8));
        for (int i = 9; i < 15; i++) {
            set(m, fn, 14 - i, 8, getBit(bits, i));
        }
        // Second copy, split along the other two finders.
        for (int i = 0; i < 8; i++) {
            set(m, fn, size - 1 - i, 8, getBit(bits, i));
        }
        for (int i = 8; i < 15; i++) {
            set(m, fn, 8, size - 15 + i, getBit(bits, i));
        }
        set(m, fn, size - 8, 8, true); // always-dark module
    }

    private static boolean getBit(int bits, int i) {
        return ((bits >>> i) & 1) != 0;
    }
}
