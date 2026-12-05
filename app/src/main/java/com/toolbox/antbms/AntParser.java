package com.toolbox.antbms;

import java.util.Arrays;

/**
 * ANT protection board framing: 7E A1 <func> ... <crc16 le> AA 55.
 * A request is ten bytes; an answer declares its payload length in byte 5.
 */
public final class AntParser {
    private static final int REPLY_STATUS = 0x11;

    private byte[] buf = new byte[1024];
    private int len;
    private long lastAt;
    private int goodFrames;
    private int badFrames;

    public static byte[] statusRequest() {
        return frame(0x01, 0x0000, 0xBE);
    }

    private static byte[] frame(int func, int address, int value) {
        byte[] f = new byte[10];
        f[0] = 0x7E;
        f[1] = (byte) 0xA1;
        f[2] = (byte) func;
        f[3] = (byte) (address & 0xFF);
        f[4] = (byte) ((address >>> 8) & 0xFF);
        f[5] = (byte) value;
        int crc = crc16(f, 1, 5);
        f[6] = (byte) (crc & 0xFF);
        f[7] = (byte) ((crc >>> 8) & 0xFF);
        f[8] = (byte) 0xAA;
        f[9] = 0x55;
        return f;
    }

    public void reset() {
        len = 0;
        lastAt = 0;
    }

    public int goodFrames() {
        return goodFrames;
    }

    public int badFrames() {
        return badFrames;
    }

    /** Feeds one notification; returns a reading once a whole valid status frame has landed. */
    public BmsReading feed(byte[] data, long now) {
        if (data == null || data.length == 0) return null;
        if (now - lastAt > 1500) len = 0;
        lastAt = now;
        if (len + data.length > buf.length) {
            buf = Arrays.copyOf(buf, Math.max(buf.length * 2, len + data.length));
        }
        System.arraycopy(data, 0, buf, len, data.length);
        len += data.length;

        BmsReading out = null;
        while (len >= 6) {
            int start = -1;
            for (int i = 0; i + 1 < len; i++) {
                if ((buf[i] & 0xFF) == 0x7E && (buf[i + 1] & 0xFF) == 0xA1) {
                    start = i;
                    break;
                }
            }
            if (start < 0) {
                len = 0;
                break;
            }
            if (start > 0) drop(start);
            if (len < 6) break;

            int payload = buf[5] & 0xFF;
            int total = 10 + payload;
            if (len < total) break;

            int end = -1;
            if ((buf[total - 2] & 0xFF) == 0xAA && (buf[total - 1] & 0xFF) == 0x55) {
                end = total;
            } else {
                int limit = Math.min(len - 2, total + 16);
                for (int i = total - 2; i <= limit; i++) {
                    if ((buf[i] & 0xFF) == 0xAA && (buf[i + 1] & 0xFF) == 0x55) {
                        end = i + 2;
                        break;
                    }
                }
            }
            if (end < 0) {
                if (len > total + 18) {
                    badFrames++;
                    drop(1);
                    continue;
                }
                break;
            }
            boolean crcOk = crc16(buf, 1, 5 + payload) == u16(buf, end - 4);
            if (!crcOk) {
                badFrames++;
                drop(1);
                continue;
            }
            if ((buf[2] & 0xFF) == REPLY_STATUS) {
                BmsReading r = parse(end, now);
                if (r != null) {
                    goodFrames++;
                    out = r;
                }
            }
            drop(end);
        }
        return out;
    }

    private BmsReading parse(int size, long now) {
        int sensors = buf[8] & 0xFF;
        int cells = buf[9] & 0xFF;
        if (sensors > 8 || cells < 1 || cells > 32) return null;
        int dyn = 2 * cells + 2 * sensors;
        if (116 + dyn > size) return null;

        BmsReading r = new BmsReading();
        r.valid = true;
        r.at = now;
        r.cellCount = cells;
        r.cellMv = new int[cells];
        int max = Integer.MIN_VALUE, min = Integer.MAX_VALUE, sum = 0;
        for (int i = 0; i < cells; i++) {
            int mv = u16(buf, 34 + 2 * i);
            r.cellMv[i] = mv;
            if (mv > max) max = mv;
            if (mv < min) min = mv;
            sum += mv;
        }
        r.maxCellMv = max;
        r.minCellMv = min;
        r.diffMv = max - min;
        r.avgCellMv = sum / cells;

        r.temps = new int[Math.max(1, sensors)];
        if (sensors == 0) {
            r.temps[0] = s16(buf, 34 + dyn);
        } else {
            for (int i = 0; i < sensors; i++) r.temps[i] = s16(buf, 34 + 2 * cells + 2 * i);
        }

        r.volts = u16(buf, 38 + dyn) * 0.01f;
        r.amps = s16(buf, 40 + dyn) * 0.1f;
        r.soc = clamp(u16(buf, 42 + dyn), 0, 100);
        r.cycles = u16(buf, 44 + dyn);

        int m = 0;
        if ((buf[46 + dyn] & 0xFF) != 0) m |= 1;
        if ((buf[47 + dyn] & 0xFF) != 0) m |= 2;
        r.mos = m;

        r.capacityAh = u32(buf, 50 + dyn) / 1000000f;
        r.remainingAh = u32(buf, 54 + dyn) / 1000000f;
        r.cycleAh = u32(buf, 58 + dyn) * 0.001f;
        return r;
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private void drop(int n) {
        System.arraycopy(buf, n, buf, 0, len - n);
        len -= n;
    }

    static int crc16(byte[] data, int offset, int length) {
        int crc = 0xFFFF;
        for (int i = offset; i < offset + length; i++) {
            crc ^= data[i] & 0xFF;
            for (int b = 0; b < 8; b++) crc = (crc & 1) != 0 ? (crc >>> 1) ^ 0xA001 : crc >>> 1;
        }
        return crc & 0xFFFF;
    }

    private static int u16(byte[] b, int i) {
        return (b[i] & 0xFF) | ((b[i + 1] & 0xFF) << 8);
    }

    private static int s16(byte[] b, int i) {
        return (short) u16(b, i);
    }

    private static long u32(byte[] b, int i) {
        return (u16(b, i) | ((long) u16(b, i + 2) << 16)) & 0xFFFFFFFFL;
    }

    static void put16(byte[] b, int i, int v) {
        b[i] = (byte) (v & 0xFF);
        b[i + 1] = (byte) ((v >>> 8) & 0xFF);
    }

    static void put32(byte[] b, int i, long v) {
        put16(b, i, (int) (v & 0xFFFF));
        put16(b, i + 2, (int) ((v >>> 16) & 0xFFFF));
    }

    /**
     * Builds a 0x11 status answer with the CRC and the AA 55 tail in place. Used by the built-in
     * self test and by the demo generator, so the parser is always exercised against a real frame.
     */
    public static byte[] buildStatus(int cells, int sensors, int[] cellMv, int[] tempDeci,
                                     float volts, float amps, int soc, int cycles,
                                     float capacityAh, float remainingAh, int mosBits) {
        int dyn = 2 * cells + 2 * sensors;
        int payload = 106 + dyn;
        byte[] f = new byte[10 + payload];
        f[0] = 0x7E;
        f[1] = (byte) 0xA1;
        f[2] = 0x11;
        f[3] = 0;
        f[4] = 0;
        f[5] = (byte) payload;
        f[6] = 0;
        f[7] = (byte) (cells & 0xFF);
        f[8] = (byte) (sensors & 0xFF);
        f[9] = (byte) cells;

        for (int i = 0; i < cells; i++) {
            put16(f, 34 + 2 * i, i < cellMv.length ? cellMv[i] : 3300);
        }
        for (int i = 0; i < sensors; i++) {
            put16(f, 34 + 2 * cells + 2 * i, i < tempDeci.length ? tempDeci[i] : 250);
        }
        put16(f, 38 + dyn, Math.round(volts * 100));
        put16(f, 40 + dyn, Math.round(amps * 10));
        put16(f, 42 + dyn, soc);
        put16(f, 44 + dyn, cycles);
        f[46 + dyn] = (byte) ((mosBits & 1) != 0 ? 1 : 0);
        f[47 + dyn] = (byte) ((mosBits & 2) != 0 ? 1 : 0);
        put32(f, 50 + dyn, Math.round(capacityAh * 1000000f));
        put32(f, 54 + dyn, Math.round(remainingAh * 1000000f));
        put32(f, 58 + dyn, 4862138L);

        int crc = crc16(f, 1, 5 + payload);
        put16(f, 112 + dyn, crc);
        f[114 + dyn] = (byte) 0xAA;
        f[115 + dyn] = 0x55;
        return f;
    }

    public static String hex(byte[] d, int max) {
        if (d == null) return "";
        StringBuilder sb = new StringBuilder();
        int n = Math.min(d.length, max);
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(' ');
            sb.append(String.format("%02X", d[i] & 0xFF));
        }
        if (d.length > n) sb.append(" ...");
        return sb.toString();
    }
}
