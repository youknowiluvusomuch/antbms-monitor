package com.toolbox.antbms;

/** Proves the framing, the checksum and the sign convention against frames built on the device. */
public final class SelfTest {

    private static int passed;
    private static int failed;
    private static final StringBuilder report = new StringBuilder();

    public static String run() {
        passed = 0;
        failed = 0;
        report.setLength(0);

        request();
        status16();
        status24();
        badCrc();
        resync();
        splitFrames();
        signConvention();

        report.insert(0, (failed == 0 ? "全部通过 — " : "有失败 — ") + passed + " 项通过 / " + failed + " 项失败\n\n");
        return report.toString();
    }

    private static void check(boolean ok, String what) {
        if (ok) {
            passed++;
            report.append("PASS  ").append(what).append('\n');
        } else {
            failed++;
            report.append("FAIL  ").append(what).append('\n');
        }
    }

    private static void request() {
        byte[] req = AntParser.statusRequest();
        byte[] want = new byte[]{0x7E, (byte) 0xA1, 0x01, 0x00, 0x00, (byte) 0xBE, 0x18, 0x55, (byte) 0xAA, 0x55};
        check(java.util.Arrays.equals(req, want), "状态请求帧 = 7E A1 01 00 00 BE 18 55 AA 55 → " + AntParser.hex(req, 10));
    }

    private static void status16() {
        int[] cells = new int[16];
        for (int i = 0; i < 16; i++) cells[i] = 3300 + i;
        int[] temps = new int[]{250, 240};
        byte[] f = AntParser.buildStatus(16, 2, cells, temps, 52.9f, -12.4f, 77, 137, 280f, 215.6f, 3);
        BmsReading r = new AntParser().feed(f, 1000);
        check(r != null, "16 串状态帧可解析（长度 " + f.length + "）");
        if (r == null) return;
        check(r.cellCount == 16, "串数 = 16");
        check(Math.abs(r.volts - 52.9f) < 0.02f, "总电压 = " + r.volts + " V");
        check(Math.abs(r.amps + 12.4f) < 0.06f, "电流 = " + r.amps + " A（负为充电）");
        check(r.soc == 77, "SOC = " + r.soc + " %");
        check(r.cycles == 137, "循环 = " + r.cycles);
        check(r.diffMv == 15, "压差 = " + r.diffMv + " mV");
        check(r.maxCellMv == 3315 && r.minCellMv == 3300, "最高/最低 = " + r.maxCellMv + " / " + r.minCellMv + " mV");
        check(r.chargeMosOn() && r.dischargeMosOn(), "充电/放电 MOS 均导通");
        check(Math.abs(r.capacityAh - 280f) < 0.01f && Math.abs(r.remainingAh - 215.6f) < 0.01f,
                "容量 " + r.capacityAh + " Ah / 剩余 " + r.remainingAh + " Ah");
        check(r.temps.length == 2 && r.temps[0] == 250, "温度通道 = " + java.util.Arrays.toString(r.temps));
    }

    private static void status24() {
        int[] cells = new int[24];
        for (int i = 0; i < 24; i++) cells[i] = 3350 - (i % 3);
        byte[] f = AntParser.buildStatus(24, 4, cells, new int[]{300, 301, 299, 302}, 80.4f, 22.5f, 41, 88, 400f, 164f, 2);
        BmsReading r = new AntParser().feed(f, 2000);
        check(r != null && r.cellCount == 24, "24 串状态帧可解析（长度 " + f.length + "）");
        if (r == null) return;
        check(r.temps.length == 4, "4 路温度");
        check(Math.abs(r.amps - 22.5f) < 0.06f, "放电电流 = " + r.amps + " A");
    }

    private static void badCrc() {
        int[] cells = new int[16];
        java.util.Arrays.fill(cells, 3300);
        byte[] f = AntParser.buildStatus(16, 2, cells, new int[]{250, 250}, 52.8f, -1f, 50, 10, 280f, 140f, 3);
        f[40] ^= 0x01;
        check(new AntParser().feed(f, 3000) == null, "校验错误的帧被丢弃");
    }

    private static void resync() {
        int[] cells = new int[16];
        java.util.Arrays.fill(cells, 3300);
        byte[] good = AntParser.buildStatus(16, 2, cells, new int[]{250, 250}, 52.8f, -1f, 50, 10, 280f, 140f, 3);
        byte[] junk = new byte[37];
        junk[0] = 0x7E;
        for (int i = 1; i < junk.length; i++) junk[i] = (byte) (i * 0x11);
        AntParser p = new AntParser();
        check(p.feed(junk, 4000) == null, "垃圾字节不产生读数");
        check(p.feed(good, 4100) != null, "垃圾之后重新同步成功");
    }

    private static void splitFrames() {
        int[] cells = new int[16];
        java.util.Arrays.fill(cells, 3311);
        byte[] f = AntParser.buildStatus(16, 2, cells, new int[]{250, 250}, 52.98f, -3f, 55, 12, 280f, 154f, 3);
        AntParser p = new AntParser();
        BmsReading r = null;
        for (int i = 0; i < f.length; i++) {
            BmsReading got = p.feed(new byte[]{f[i]}, 5000 + i);
            if (got != null) r = got;
        }
        check(r != null, "逐字节输入也能拼出完整帧");
    }

    private static void signConvention() {
        BmsReading r = new BmsReading();
        r.valid = true;
        r.volts = 52.8f;
        r.amps = -12.0f;
        check(r.state(false) == BmsReading.STATE_CHARGING, "负电流 → 充电中");
        check(r.state(true) == BmsReading.STATE_DISCHARGING, "反转后 → 放电中");
        r.amps = 0.1f;
        check(r.state(false) == BmsReading.STATE_IDLE, "近零电流 → 静置");
        r.amps = 20f;
        check(r.state(false) == BmsReading.STATE_DISCHARGING, "正电流 → 放电中");
    }

    private SelfTest() {
    }
}
