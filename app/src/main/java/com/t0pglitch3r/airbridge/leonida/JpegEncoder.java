package com.t0pglitch3r.airbridge.leonida;

import java.util.Arrays;

/**
 * Baseline JPEG encoder ported 1:1 from the Leonida Web Server's codec.mjs (ITU T.81, annex K tables).
 * The PS5 side decodes baseline Huffman only, with one DC + one AC table for all components:
 * this writes exactly that, byte for byte like the PC server.
 */
public final class JpegEncoder {
    private static final int[] ZZ = {0, 1, 8, 16, 9, 2, 3, 10, 17, 24, 32, 25, 18, 11, 4, 5, 12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13, 6, 7, 14, 21,
            28, 35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51, 58, 59, 52, 45, 38, 31, 39, 46, 53, 60, 61, 54, 47, 55, 62, 63};
    private static final int[] QL = {16, 11, 10, 16, 24, 40, 51, 61, 12, 12, 14, 19, 26, 58, 60, 55, 14, 13, 16, 24, 40, 57, 69, 56, 14, 17, 22, 29, 51,
            87, 80, 62, 18, 22, 37, 56, 68, 109, 103, 77, 24, 35, 55, 64, 81, 104, 113, 92, 49, 64, 78, 87, 103, 121, 120, 101, 72, 92,
            95, 98, 112, 100, 103, 99};
    private static final int[] QC = new int[64];
    private static final int[] DC_BITS = {0, 1, 5, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0};
    private static final int[] DC_VAL = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11};
    private static final int[] AC_BITS = {0, 2, 1, 3, 3, 2, 4, 3, 5, 5, 4, 4, 0, 0, 1, 0x7d};
    private static final int[] AC_VAL = {0x01, 0x02, 0x03, 0x00, 0x04, 0x11, 0x05, 0x12, 0x21, 0x31, 0x41, 0x06, 0x13, 0x51, 0x61, 0x07, 0x22, 0x71,
            0x14, 0x32, 0x81, 0x91, 0xa1, 0x08, 0x23, 0x42, 0xb1, 0xc1, 0x15, 0x52, 0xd1, 0xf0, 0x24, 0x33, 0x62, 0x72, 0x82, 0x09, 0x0a,
            0x16, 0x17, 0x18, 0x19, 0x1a, 0x25, 0x26, 0x27, 0x28, 0x29, 0x2a, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3a, 0x43, 0x44, 0x45,
            0x46, 0x47, 0x48, 0x49, 0x4a, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69, 0x6a,
            0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7a, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89, 0x8a, 0x92, 0x93, 0x94, 0x95, 0x96,
            0x97, 0x98, 0x99, 0x9a, 0xa2, 0xa3, 0xa4, 0xa5, 0xa6, 0xa7, 0xa8, 0xa9, 0xaa, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6, 0xb7, 0xb8, 0xb9,
            0xba, 0xc2, 0xc3, 0xc4, 0xc5, 0xc6, 0xc7, 0xc8, 0xc9, 0xca, 0xd2, 0xd3, 0xd4, 0xd5, 0xd6, 0xd7, 0xd8, 0xd9, 0xda, 0xe1, 0xe2,
            0xe3, 0xe4, 0xe5, 0xe6, 0xe7, 0xe8, 0xe9, 0xea, 0xf1, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8, 0xf9, 0xfa};
    private static final int[][] DC_T = huffCodes(DC_BITS, DC_VAL);
    private static final int[][] AC_T = huffCodes(AC_BITS, AC_VAL);
    private static final double[] COS = new double[64];

    static {
        int[] head = {17, 18, 24, 47, 99, 99, 99, 99, 18, 21, 26, 66, 99, 99, 99, 99, 24, 26, 56, 99, 99, 99, 99, 99, 47, 66, 99, 99, 99, 99, 99, 99};
        Arrays.fill(QC, 99);
        System.arraycopy(head, 0, QC, 0, head.length);
        for (int u = 0; u < 8; u++)
            for (int x = 0; x < 8; x++)
                COS[u * 8 + x] = (u != 0 ? 0.5 : Math.sqrt(0.5) / 2) * Math.cos((2 * x + 1) * u * Math.PI / 16);
    }

    private static int[][] huffCodes(int[] bits, int[] vals) {
        int[][] t = new int[256][];
        int code = 0, k = 0;
        for (int l = 1; l <= 16; l++) {
            for (int i = 0; i < bits[l - 1]; i++) t[vals[k++]] = new int[]{code++, l};
            code <<= 1;
        }
        return t;
    }

    private static int[] scaleQ(int[] base, int q) {
        int s = q < 50 ? 5000 / q : 200 - 2 * q;
        int[] r = new int[64];
        for (int i = 0; i < 64; i++) r[i] = Math.min(255, Math.max(1, (int) Math.floor((base[i] * s + 50) / 100.0)));
        return r;
    }

    private static final class Bits {
        byte[] b; int n; long acc; int cnt;
        Bits(int size) { b = new byte[size]; }
        void put8(int v) {
            if (n >= b.length) b = Arrays.copyOf(b, b.length * 2);
            b[n++] = (byte) v;
        }
        void put(int code, int len) {
            acc = ((acc << len) | code) & 0xFFFFFFFFL;
            cnt += len;
            while (cnt >= 8) {
                int v = (int) ((acc >>> (cnt - 8)) & 255);
                put8(v);
                if (v == 255) put8(0);
                cnt -= 8;
            }
            acc &= (1L << cnt) - 1;
        }
        void flush() { if (cnt != 0) put((1 << (8 - cnt)) - 1, 8 - cnt); }
    }

    private final double[] blk = new double[64], tmp = new double[64];
    private double[] bufY, bufCb, bufCr, bufCbFull, bufCrFull;
    private Bits bits;
    private final int[] out = new int[64];

    private static int cat(int v) { int a = v < 0 ? -v : v, n = 0; while (a != 0) { n++; a >>= 1; } return n; }
    private static int val(int v, int n) { return v < 0 ? v + (1 << n) - 1 : v; }

    private int block(Bits bw, double[] plane, int pw, int bx, int by, int[] qt, int prevDc) {
        for (int y = 0; y < 8; y++) for (int x = 0; x < 8; x++) blk[y * 8 + x] = plane[(by + y) * pw + bx + x];
        for (int y = 0; y < 8; y++) for (int u = 0; u < 8; u++) {
            double s = 0; for (int x = 0; x < 8; x++) s += COS[u * 8 + x] * blk[y * 8 + x]; tmp[y * 8 + u] = s;
        }
        for (int u = 0; u < 8; u++) for (int v = 0; v < 8; v++) {
            double s = 0; for (int y = 0; y < 8; y++) s += COS[v * 8 + y] * tmp[y * 8 + u]; blk[v * 8 + u] = s;
        }
        for (int k = 0; k < 64; k++) out[k] = (int) Math.round(blk[ZZ[k]] / qt[ZZ[k]]);
        int d = out[0] - prevDc, dn = cat(d);
        bw.put(DC_T[dn][0], DC_T[dn][1]);
        if (dn != 0) bw.put(val(d, dn), dn);
        int run = 0;
        for (int k = 1; k < 64; k++) {
            int v = out[k];
            if (v == 0) { run++; continue; }
            while (run > 15) { bw.put(AC_T[0xf0][0], AC_T[0xf0][1]); run -= 16; }
            int n = cat(v), s = run << 4 | n;
            bw.put(AC_T[s][0], AC_T[s][1]);
            bw.put(val(v, n), n);
            run = 0;
        }
        if (run != 0) bw.put(AC_T[0][0], AC_T[0][1]);
        return out[0];
    }

    /** @param src ARGB pixels (Android Bitmap.getPixels layout), sw pixels per row. */
    public byte[] encode(int[] src, int sw, int x, int y, int w, int h, int quality, int sub) {
        int m = 8 * sub, pw = (w + m - 1) / m * m, ph = (h + m - 1) / m * m, cw = pw / sub, ch = ph / sub;
        // planes are reused between calls (one encoder per thread): no garbage per frame
        if (bufY == null || bufY.length < pw * ph) { bufY = new double[pw * ph]; bufCbFull = new double[pw * ph]; bufCrFull = new double[pw * ph]; }
        if (bufCb == null || bufCb.length < cw * ch) { bufCb = new double[cw * ch]; bufCr = new double[cw * ch]; }
        double[] Y = bufY, Cb = bufCb, Cr = bufCr;
        double[] cb = sub > 1 ? bufCbFull : Cb, cr = sub > 1 ? bufCrFull : Cr;
        for (int j = 0; j < ph; j++) {
            int sy = y + Math.min(j, h - 1);
            for (int i = 0; i < pw; i++) {
                int p = src[sy * sw + x + Math.min(i, w - 1)];
                int r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255, k = j * pw + i;
                Y[k] = 0.299 * r + 0.587 * g + 0.114 * b - 128;
                cb[k] = -0.168736 * r - 0.331264 * g + 0.5 * b;
                cr[k] = 0.5 * r - 0.418688 * g - 0.081312 * b;
            }
        }
        if (sub > 1)
            for (int j = 0; j < ch; j++) for (int i = 0; i < cw; i++) {
                int k = 2 * j * pw + 2 * i;
                Cb[j * cw + i] = (cb[k] + cb[k + 1] + cb[k + pw] + cb[k + pw + 1]) / 4;
                Cr[j * cw + i] = (cr[k] + cr[k + 1] + cr[k + pw] + cr[k + pw + 1]) / 4;
            }
        int q = Math.max(1, Math.min(100, quality));
        int[] ql = scaleQ(QL, q), qc = scaleQ(QC, q);
        if (bits == null || bits.b.length < 4096 + w * h) bits = new Bits(4096 + w * h);
        Bits bw = bits; bw.n = 0; bw.acc = 0; bw.cnt = 0;
        bw.put8(0xff); bw.put8(0xd8);
        int[] dqt = new int[130];
        dqt[0] = 0; for (int i = 0; i < 64; i++) dqt[1 + i] = ql[ZZ[i]];
        dqt[65] = 1; for (int i = 0; i < 64; i++) dqt[66 + i] = qc[ZZ[i]];
        seg(bw, 0xdb, dqt);
        seg(bw, 0xc0, new int[]{8, h >> 8, h & 255, w >> 8, w & 255, 3, 1, sub << 4 | sub, 0, 2, 0x11, 1, 3, 0x11, 1});
        int[] dht = new int[1 + 16 + 12 + 1 + 16 + 162];
        int o = 0;
        dht[o++] = 0x00; for (int v : DC_BITS) dht[o++] = v; for (int v : DC_VAL) dht[o++] = v;
        dht[o++] = 0x10; for (int v : AC_BITS) dht[o++] = v; for (int v : AC_VAL) dht[o++] = v;
        seg(bw, 0xc4, dht);
        seg(bw, 0xda, new int[]{3, 1, 0x00, 2, 0x00, 3, 0x00, 0, 63, 0});
        int dy = 0, du = 0, dv = 0;
        for (int my = 0; my < ph; my += m)
            for (int mx = 0; mx < pw; mx += m) {
                for (int by = 0; by < sub; by++) for (int bx = 0; bx < sub; bx++)
                    dy = block(bw, Y, pw, mx + bx * 8, my + by * 8, ql, dy);
                du = block(bw, Cb, cw, mx / sub, my / sub, qc, du);
                dv = block(bw, Cr, cw, mx / sub, my / sub, qc, dv);
            }
        bw.flush(); bw.put8(0xff); bw.put8(0xd9);
        return Arrays.copyOf(bw.b, bw.n);
    }

    private static void seg(Bits bw, int marker, int[] body) {
        bw.put8(0xff); bw.put8(marker);
        bw.put8((body.length + 2) >> 8); bw.put8((body.length + 2) & 255);
        for (int v : body) bw.put8(v);
    }

    /** Changed 32-px tiles between cur and ref (ARGB, w x h) merged into rectangles {x, y, w, h}; same as codec.mjs dirtyRects. */
    public static java.util.List<int[]> dirtyRects(int[] cur, int[] ref, int w, int h) {
        final int tile = 32;
        int tx = (w + tile - 1) / tile, ty = (h + tile - 1) / tile;
        byte[] dirty = new byte[tx * ty];
        for (int j = 0; j < ty; j++)
            for (int i = 0; i < tx; i++) {
                int x0 = i * tile, x1 = Math.min(w, (i + 1) * tile);
                outer:
                for (int yy = j * tile, ye = Math.min(h, yy + tile); yy < ye; yy++) {
                    int row = yy * w;
                    for (int xx = x0; xx < x1; xx++) if (cur[row + xx] != ref[row + xx]) { dirty[j * tx + i] = 1; break outer; }
                }
            }
        java.util.List<int[]> rects = new java.util.ArrayList<>();
        for (int j = 0; j < ty; j++)
            for (int i = 0; i < tx; i++) {
                if (dirty[j * tx + i] != 1) continue;
                int i2 = i; while (i2 + 1 < tx && dirty[j * tx + i2 + 1] == 1) i2++;
                int j2 = j;
                for (;;) {
                    if (j2 + 1 >= ty) break;
                    boolean all = true;
                    for (int k = i; k <= i2; k++) if (dirty[(j2 + 1) * tx + k] != 1) { all = false; break; }
                    if (!all) break;
                    j2++;
                }
                for (int jj = j; jj <= j2; jj++) for (int k = i; k <= i2; k++) dirty[jj * tx + k] = 2;
                int x = i * tile, y = j * tile;
                rects.add(new int[]{x, y, Math.min(w, (i2 + 1) * tile) - x, Math.min(h, (j2 + 1) * tile) - y});
            }
        return rects;
    }
}
