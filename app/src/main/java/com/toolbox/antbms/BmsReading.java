package com.toolbox.antbms;

/** One parsed ANT protection-board reading, normalised to the board's own sign convention. */
public final class BmsReading {
    public static final int STATE_UNKNOWN = 0;
    public static final int STATE_CHARGING = 1;
    public static final int STATE_DISCHARGING = 2;
    public static final int STATE_IDLE = 3;

    public boolean valid;
    public long at;
    public int cellCount;
    public int[] cellMv = new int[0];
    public int[] temps = new int[0];      // 0.1 degree C, as the board reports them
    public float volts;
    public float amps;                    // board raw current: negative means charging
    public int soc;
    public float capacityAh;
    public float remainingAh;
    public float cycleAh;
    public int cycles;
    public int mos;                       // bit0 = charge MOS, bit1 = discharge MOS
    public int maxCellMv, minCellMv, avgCellMv, diffMv;

    public float powerW() {
        return volts * amps;
    }

    public float currentA(boolean invert) {
        return invert ? -amps : amps;
    }

    public int state(boolean invert) {
        if (!valid) return STATE_UNKNOWN;
        float a = currentA(invert);
        if (Math.abs(a) < 0.35f) return STATE_IDLE;
        return a < 0 ? STATE_CHARGING : STATE_DISCHARGING;
    }

    public int maxTempDeci() {
        if (temps.length == 0) return Integer.MIN_VALUE;
        int m = temps[0];
        for (int t : temps) m = Math.max(m, t);
        return m;
    }

    public boolean chargeMosOn() {
        return (mos & 1) != 0;
    }

    public boolean dischargeMosOn() {
        return (mos & 2) != 0;
    }
}
