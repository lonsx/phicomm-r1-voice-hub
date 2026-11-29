package com.r1.hub.auth;

import com.r1.hub.net.B64;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * 纯 Java 二维码与 PNG 生成器（ISO/IEC 18004 Byte 模式，纠错等级 L，Version 1~10）。
 *
 * <p>用途：网易云音乐直登只提供短链接 {@code https://music.163.com/login?codekey=...}，
 * 音箱无物理屏幕且不想引入 zxing，大体积依赖。本类用 ~200 行标准库生成标准 PNG
 * {@code data:image/png;base64,...} 直接渲染到 WebUI 与手机 App。</p>
 */
public final class QrGen {

    private static final int[] DATA_CODEWORDS_L = {
            0, 19, 34, 55, 80, 108, 136, 156, 194, 232, 274
    };
    private static final int[] EC_PER_BLOCK_L = {
            0, 7, 10, 15, 20, 26, 18, 20, 24, 30, 18
    };
    private static final int[] BLOCKS_G1_L = {
            0, 1, 1, 1, 1, 1, 2, 2, 2, 2, 2
    };
    private static final int[] BLOCKS_G2_L = {
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2
    };
    private static final int[][] ALIGN_POS = {
            {},
            {},
            {6, 18},
            {6, 22},
            {6, 26},
            {6, 30},
            {6, 34},
            {6, 22, 38},
            {6, 24, 42},
            {6, 26, 46},
            {6, 28, 50},
    };

    private QrGen() { }

    public static String toPngDataUri(String text, int scale, int marginModules) {
        boolean[][] m = encode(text);
        byte[] png = renderPng(m, scale, marginModules);
        return "data:image/png;base64," + B64.encode(png);
    }

    public static boolean[][] encode(String text) {
        byte[] raw;
        try {
            raw = text.getBytes("UTF-8");
        } catch (Throwable t) {
            raw = text.getBytes();
        }
        int ver = chooseVersion(raw.length);
        int size = 17 + 4 * ver;
        byte[] codewords = buildCodewords(raw, ver);

        boolean[][] best = null;
        int bestPenalty = Integer.MAX_VALUE;
        for (int mask = 0; mask < 8; mask++) {
            boolean[][] mod = new boolean[size][size];
            boolean[][] isFunc = new boolean[size][size];
            drawFunctionPatterns(mod, isFunc, ver);
            drawCodewords(mod, isFunc, codewords);
            applyMask(mod, isFunc, mask);
            drawFormatInfo(mod, isFunc, mask);
            int p = penalty(mod);
            if (p < bestPenalty) {
                bestPenalty = p;
                best = mod;
            }
        }
        return best;
    }

    private static int chooseVersion(int byteLen) {
        for (int v = 1; v <= 10; v++) {
            int hdrBits = 4 + (v <= 9 ? 8 : 16);
            int capBits = DATA_CODEWORDS_L[v] * 8;
            if (hdrBits + byteLen * 8 <= capBits) return v;
        }
        throw new IllegalArgumentException("QR text too long: " + byteLen);
    }

    private static byte[] buildCodewords(byte[] raw, int ver) {
        int totalData = DATA_CODEWORDS_L[ver];
        int[] bits = new int[totalData * 8];
        int pos = 0;
        pos = putBits(bits, pos, 0x4, 4); // Byte mode
        pos = putBits(bits, pos, raw.length, ver <= 9 ? 8 : 16);
        for (int i = 0; i < raw.length; i++) {
            pos = putBits(bits, pos, raw[i] & 0xff, 8);
        }
        // Terminator (up to 4 zero bits)
        int term = Math.min(4, bits.length - pos);
        pos += term;
        // Pad to byte boundary
        while ((pos & 7) != 0) pos++;
        byte[] data = new byte[totalData];
        for (int i = 0; i < pos / 8; i++) {
            int b = 0;
            for (int j = 0; j < 8; j++) b = (b << 1) | bits[i * 8 + j];
            data[i] = (byte) b;
        }
        for (int i = pos / 8, k = 0; i < totalData; i++, k++) {
            data[i] = (byte) ((k & 1) == 0 ? 0xec : 0x11);
        }

        // Split blocks & compute RS EC
        int g1 = BLOCKS_G1_L[ver];
        int g2 = BLOCKS_G2_L[ver];
        int numBlocks = g1 + g2;
        int shortLen = totalData / numBlocks;
        int ecLen = EC_PER_BLOCK_L[ver];
        byte[][] dataBlocks = new byte[numBlocks][];
        byte[][] ecBlocks = new byte[numBlocks][];
        byte[] div = rsGenerator(ecLen);
        int off = 0;
        for (int i = 0; i < numBlocks; i++) {
            int len = shortLen + (i >= g1 ? 1 : 0);
            dataBlocks[i] = new byte[len];
            System.arraycopy(data, off, dataBlocks[i], 0, len);
            off += len;
            ecBlocks[i] = rsRemainder(dataBlocks[i], div);
        }

        byte[] out = new byte[totalData + numBlocks * ecLen];
        int k = 0;
        int maxDataLen = shortLen + (g2 > 0 ? 1 : 0);
        for (int i = 0; i < maxDataLen; i++) {
            for (int b = 0; b < numBlocks; b++) {
                if (i < dataBlocks[b].length) out[k++] = dataBlocks[b][i];
            }
        }
        for (int i = 0; i < ecLen; i++) {
            for (int b = 0; b < numBlocks; b++) {
                out[k++] = ecBlocks[b][i];
            }
        }
        return out;
    }

    private static int putBits(int[] bits, int pos, int val, int n) {
        for (int i = n - 1; i >= 0; i--) {
            bits[pos++] = (val >> i) & 1;
        }
        return pos;
    }

    private static void drawFunctionPatterns(boolean[][] m, boolean[][] f, int ver) {
        int n = m.length;
        // Timing patterns
        for (int i = 0; i < n; i++) {
            setFunc(m, f, 6, i, (i & 1) == 0);
            setFunc(m, f, i, 6, (i & 1) == 0);
        }
        // Finder patterns + 1-module white separators
        drawFinder(m, f, 3, 3);
        drawFinder(m, f, n - 4, 3);
        drawFinder(m, f, 3, n - 4);
        // Alignment patterns
        int[] ap = ALIGN_POS[ver];
        for (int i = 0; i < ap.length; i++) {
            for (int j = 0; j < ap.length; j++) {
                if ((i == 0 && j == 0) || (i == 0 && j == ap.length - 1)
                        || (i == ap.length - 1 && j == 0)) continue;
                drawAlign(m, f, ap[i], ap[j]);
            }
        }
        // Format placeholders
        for (int i = 0; i <= 8; i++) {
            if (i != 6) {
                setFunc(m, f, 8, i, false);
                setFunc(m, f, i, 8, false);
            }
        }
        for (int i = 0; i < 7; i++) setFunc(m, f, 8, n - 1 - i, false);
        for (int i = 0; i < 8; i++) setFunc(m, f, n - 1 - i, 8, false);
        setFunc(m, f, 8, n - 8, true); // Dark module
        // Version info (V7..V10)
        if (ver >= 7) {
            int rem = ver;
            for (int i = 0; i < 12; i++) rem = (rem << 1) ^ ((rem >> 11) * 0x1f25);
            int bits = (ver << 12) | rem;
            for (int i = 0; i < 18; i++) {
                boolean bit = ((bits >> i) & 1) != 0;
                int a = n - 11 + i % 3;
                int b = i / 3;
                setFunc(m, f, a, b, bit);
                setFunc(m, f, b, a, bit);
            }
        }
    }

    private static void drawFinder(boolean[][] m, boolean[][] f, int cx, int cy) {
        int n = m.length;
        for (int dy = -4; dy <= 4; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                int x = cx + dx, y = cy + dy;
                if (x < 0 || x >= n || y < 0 || y >= n) continue;
                int dist = Math.max(Math.abs(dx), Math.abs(dy));
                setFunc(m, f, x, y, dist != 2 && dist != 4);
            }
        }
    }

    private static void drawAlign(boolean[][] m, boolean[][] f, int cx, int cy) {
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                int dist = Math.max(Math.abs(dx), Math.abs(dy));
                setFunc(m, f, cx + dx, cy + dy, dist != 1);
            }
        }
    }

    private static void setFunc(boolean[][] m, boolean[][] f, int x, int y, boolean dark) {
        m[y][x] = dark;
        f[y][x] = true;
    }

    private static void drawFormatInfo(boolean[][] m, boolean[][] f, int mask) {
        int n = m.length;
        int data = (1 << 3) | mask; // EC level L = 01
        int rem = data;
        for (int i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >> 9) * 0x537);
        int bits = ((data << 10) | rem) ^ 0x5412;
        for (int i = 0; i <= 5; i++) setFunc(m, f, 8, i, ((bits >> i) & 1) != 0);
        setFunc(m, f, 8, 7, ((bits >> 6) & 1) != 0);
        setFunc(m, f, 8, 8, ((bits >> 7) & 1) != 0);
        setFunc(m, f, 7, 8, ((bits >> 8) & 1) != 0);
        for (int i = 9; i < 15; i++) setFunc(m, f, 14 - i, 8, ((bits >> i) & 1) != 0);
        for (int i = 0; i < 8; i++) setFunc(m, f, n - 1 - i, 8, ((bits >> i) & 1) != 0);
        for (int i = 8; i < 15; i++) setFunc(m, f, 8, n - 15 + i, ((bits >> i) & 1) != 0);
    }

    private static void drawCodewords(boolean[][] m, boolean[][] f, byte[] codewords) {
        int n = m.length;
        int bitIdx = 0;
        int totalBits = codewords.length * 8;
        for (int right = n - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            for (int vert = 0; vert < n; vert++) {
                boolean upward = (((right + 1) & 2) == 0);
                int y = upward ? n - 1 - vert : vert;
                for (int j = 0; j < 2; j++) {
                    int x = right - j;
                    if (!f[y][x]) {
                        boolean dark = false;
                        if (bitIdx < totalBits) {
                            dark = (((codewords[bitIdx >> 3] & 0xff) >> (7 - (bitIdx & 7))) & 1) != 0;
                            bitIdx++;
                        }
                        m[y][x] = dark;
                    }
                }
            }
        }
    }

    private static void applyMask(boolean[][] m, boolean[][] f, int mask) {
        int n = m.length;
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                if (f[y][x]) continue;
                boolean inv;
                switch (mask) {
                    case 0: inv = (x + y) % 2 == 0; break;
                    case 1: inv = y % 2 == 0; break;
                    case 2: inv = x % 3 == 0; break;
                    case 3: inv = (x + y) % 3 == 0; break;
                    case 4: inv = (x / 3 + y / 2) % 2 == 0; break;
                    case 5: inv = (x * y) % 2 + (x * y) % 3 == 0; break;
                    case 6: inv = ((x * y) % 2 + (x * y) % 3) % 2 == 0; break;
                    default: inv = ((x + y) % 2 + (x * y) % 3) % 2 == 0; break;
                }
                if (inv) m[y][x] = !m[y][x];
            }
        }
    }

    private static int penalty(boolean[][] m) {
        int n = m.length;
        int score = 0;
        for (int y = 0; y < n; y++) {
            int run = 0;
            boolean prev = false;
            for (int x = 0; x < n; x++) {
                if (m[y][x] == prev) {
                    run++;
                    if (run == 5) score += 3;
                    else if (run > 5) score++;
                } else {
                    prev = m[y][x];
                    run = 1;
                }
            }
        }
        for (int x = 0; x < n; x++) {
            int run = 0;
            boolean prev = false;
            for (int y = 0; y < n; y++) {
                if (m[y][x] == prev) {
                    run++;
                    if (run == 5) score += 3;
                    else if (run > 5) score++;
                } else {
                    prev = m[y][x];
                    run = 1;
                }
            }
        }
        for (int y = 0; y < n - 1; y++) {
            for (int x = 0; x < n - 1; x++) {
                boolean c = m[y][x];
                if (c == m[y][x + 1] && c == m[y + 1][x] && c == m[y + 1][x + 1]) score += 3;
            }
        }
        return score;
    }

    private static byte[] rsGenerator(int degree) {
        byte[] result = new byte[degree];
        result[degree - 1] = 1;
        int root = 1;
        for (int i = 0; i < degree; i++) {
            for (int j = 0; j < result.length; j++) {
                result[j] = (byte) gfMul(result[j] & 0xff, root);
                if (j + 1 < result.length) result[j] ^= result[j + 1];
            }
            root = gfMul(root, 0x02);
        }
        return result;
    }

    private static byte[] rsRemainder(byte[] data, byte[] divisor) {
        int degree = divisor.length;
        byte[] result = new byte[degree];
        for (int i = 0; i < data.length; i++) {
            int factor = (data[i] ^ result[0]) & 0xff;
            System.arraycopy(result, 1, result, 0, degree - 1);
            result[degree - 1] = 0;
            for (int j = 0; j < degree; j++) {
                result[j] ^= (byte) gfMul(divisor[j] & 0xff, factor);
            }
        }
        return result;
    }

    private static int gfMul(int x, int y) {
        int z = 0;
        for (int i = 7; i >= 0; i--) {
            z = (z << 1) ^ ((z >> 7) * 0x11d);
            z ^= ((y >> i) & 1) * x;
        }
        return z;
    }

    private static byte[] renderPng(boolean[][] m, int scale, int margin) {
        int s = Math.max(1, scale);
        int mg = Math.max(2, margin);
        int dim = (m.length + mg * 2) * s;
        byte[] raw = new byte[dim * (1 + dim)];
        for (int y = 0; y < dim; y++) {
            int rowOff = y * (1 + dim);
            raw[rowOff] = 0; // filter none
            int my = y / s - mg;
            for (int x = 0; x < dim; x++) {
                int mx = x / s - mg;
                boolean dark = my >= 0 && my < m.length && mx >= 0 && mx < m.length && m[my][mx];
                raw[rowOff + 1 + x] = (byte) (dark ? 0x00 : 0xff);
            }
        }
        ByteArrayOutputStream idat = new ByteArrayOutputStream();
        Deflater def = new Deflater(Deflater.BEST_SPEED);
        def.setInput(raw);
        def.finish();
        byte[] buf = new byte[4096];
        while (!def.finished()) {
            int n = def.deflate(buf);
            idat.write(buf, 0, n);
        }
        def.end();

        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(new byte[]{(byte) 137, 80, 78, 71, 13, 10, 26, 10});
            ByteArrayOutputStream ihdr = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(ihdr);
            dos.writeInt(dim);
            dos.writeInt(dim);
            dos.writeByte(8); // bit depth
            dos.writeByte(0); // grayscale
            dos.writeByte(0);
            dos.writeByte(0);
            dos.writeByte(0);
            dos.flush();
            writeChunk(out, "IHDR", ihdr.toByteArray());
            writeChunk(out, "IDAT", idat.toByteArray());
            writeChunk(out, "IEND", new byte[0]);
            return out.toByteArray();
        } catch (Throwable t) {
            return new byte[0];
        }
    }

    private static void writeChunk(ByteArrayOutputStream out, String type, byte[] data) throws Exception {
        DataOutputStream dos = new DataOutputStream(out);
        dos.writeInt(data.length);
        byte[] tb = type.getBytes("ASCII");
        dos.write(tb);
        dos.write(data);
        CRC32 crc = new CRC32();
        crc.update(tb);
        crc.update(data);
        dos.writeInt((int) crc.getValue());
    }
}
