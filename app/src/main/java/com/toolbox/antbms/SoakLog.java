package com.toolbox.antbms;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * The soak test's memory: every scheduled tick, when it was supposed to fire, when it actually fired,
 * and whether the push went through.
 *
 * The gap between scheduledAt and firedAt is the number that matters. A phone that holds the alarm
 * chain shows drifts in the tens of milliseconds; a phone that froze the process for six minutes shows
 * exactly that, and the record keeps it. Everything here is plain Java so the statistics can be run
 * on a JVM without a device.
 */
public final class SoakLog {

    /** Where the serialised log lives; the Android side backs it with SharedPreferences. */
    public interface Store {
        String read();

        void write(String value);
    }

    public static final class Entry {
        public long seq;
        public long scheduledWall;
        public long firedWall;
        public long gapMs;
        public long driftMs;
        public long uptimeMs;
        public boolean ok;
        public String reason = "";
        public String detail = "";

        public String toLine() {
            return seq + "|" + scheduledWall + "|" + firedWall + "|" + gapMs + "|" + driftMs
                    + "|" + uptimeMs + "|" + (ok ? 1 : 0) + "|" + safe(reason) + "|" + safe(detail);
        }

        static Entry fromLine(String line) {
            String[] p = line.split("\\|", -1);
            if (p.length < 9) return null;
            try {
                Entry e = new Entry();
                e.seq = Long.parseLong(p[0]);
                e.scheduledWall = Long.parseLong(p[1]);
                e.firedWall = Long.parseLong(p[2]);
                e.gapMs = Long.parseLong(p[3]);
                e.driftMs = Long.parseLong(p[4]);
                e.uptimeMs = Long.parseLong(p[5]);
                e.ok = "1".equals(p[6]);
                e.reason = p[7];
                e.detail = p[8];
                return e;
            } catch (NumberFormatException e) {
                return null;
            }
        }

        private static String safe(String s) {
            if (s == null) return "";
            return s.replace('|', '/').replace('\n', ' ');
        }
    }

    /** What the panel shows. */
    public static final class Stats {
        public int total;
        public int ok;
        public int fail;
        public int missed;          // ticks whose gap ran past 1.6 x the interval
        public long maxGapMs;
        public long minGapMs;
        public long maxDriftMs;
        public long avgDriftMs;
        public long coveredMs;      // wall-clock span the log covers
        public int reboots;         // times uptime went backwards
        public long longestUptimeMs;
        public long lastFiredWall;
        public int intervalSeconds;

        public float successRate() {
            return total == 0 ? 0f : ok * 100f / total;
        }

        /**
         * Share of the transitions that arrived inside the window, as a percentage.
         * With one entry there is no transition to judge, so it reads 100 rather than 0.
         */
        public float continuity() {
            if (total <= 1) return 100f;
            int transitions = total - 1;
            return Math.max(0f, (transitions - missed) * 100f / transitions);
        }
    }

    private static final int MAX_ENTRIES = 400;
    private static final String SEP = "\n";

    private final Store store;
    private final List<Entry> entries = new ArrayList<>();
    private long nextSeq = 1;

    public SoakLog(Store store) {
        this.store = store;
        load();
    }

    private void load() {
        String raw = store.read();
        if (raw == null || raw.isEmpty()) return;
        for (String line : raw.split(SEP)) {
            Entry e = Entry.fromLine(line);
            if (e != null) {
                entries.add(e);
                if (e.seq >= nextSeq) nextSeq = e.seq + 1;
            }
        }
        trim();
    }

    private void trim() {
        while (entries.size() > MAX_ENTRIES) entries.remove(0);
    }

    public synchronized void append(Entry e) {
        e.seq = nextSeq++;
        entries.add(e);
        trim();
        flush();
    }

    private void flush() {
        StringBuilder sb = new StringBuilder();
        for (Entry e : entries) {
            if (sb.length() > 0) sb.append(SEP);
            sb.append(e.toLine());
        }
        store.write(sb.toString());
    }

    public synchronized List<Entry> entries() {
        return new ArrayList<>(entries);
    }

    public synchronized void clear() {
        entries.clear();
        nextSeq = 1;
        store.write("");
    }

    public synchronized Stats stats(int intervalSeconds) {
        Stats s = new Stats();
        s.intervalSeconds = intervalSeconds;
        s.total = entries.size();
        if (entries.isEmpty()) return s;

        long prevUptime = -1;
        long prevFired = -1;
        long sumDrift = 0;
        s.minGapMs = Long.MAX_VALUE;
        long missThreshold = intervalSeconds * 1600L;

        for (Entry e : entries) {
            if (e.ok) s.ok++;
            else s.fail++;
            sumDrift += Math.abs(e.driftMs);
            s.maxDriftMs = Math.max(s.maxDriftMs, Math.abs(e.driftMs));

            if (prevFired > 0) {
                long gap = e.firedWall - prevFired;
                s.maxGapMs = Math.max(s.maxGapMs, gap);
                s.minGapMs = Math.min(s.minGapMs, gap);
                if (gap > missThreshold) s.missed++;
            }
            prevFired = e.firedWall;

            if (prevUptime >= 0 && e.uptimeMs < prevUptime) s.reboots++;
            if (e.uptimeMs > s.longestUptimeMs) s.longestUptimeMs = e.uptimeMs;
            prevUptime = e.uptimeMs;

            s.lastFiredWall = Math.max(s.lastFiredWall, e.firedWall);
        }
        s.avgDriftMs = sumDrift / Math.max(1, s.total);
        if (s.minGapMs == Long.MAX_VALUE) s.minGapMs = 0;
        Entry first = entries.get(0);
        s.coveredMs = Math.max(0, s.lastFiredWall - first.firedWall);
        return s;
    }

    /** CSV for pulling off the phone; columns line up with the soak panel's numbers. */
    public synchronized String toCsv() {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
        StringBuilder sb = new StringBuilder("seq,scheduled,fired,gap_s,drift_ms,uptime_s,ok,reason,detail\n");
        for (Entry e : entries) {
            sb.append(e.seq).append(',')
                    .append(fmt.format(new Date(e.scheduledWall))).append(',')
                    .append(fmt.format(new Date(e.firedWall))).append(',')
                    .append(String.format(Locale.ROOT, "%.1f", e.gapMs / 1000.0)).append(',')
                    .append(e.driftMs).append(',')
                    .append(e.uptimeMs / 1000).append(',')
                    .append(e.ok ? 1 : 0).append(',')
                    .append(e.reason).append(',')
                    .append(e.detail).append('\n');
        }
        return sb.toString();
    }

    private SoakLog() {
        this.store = null;
    }
}
