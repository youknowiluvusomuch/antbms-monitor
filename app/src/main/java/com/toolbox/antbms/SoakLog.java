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
 * exactly that, and the record keeps it.
 *
 * Two things are kept apart on purpose:
 *
 *  - the <em>window</em> is the detailed row list, capped so the stored blob stays small. When it
 *    fills, the oldest rows are dropped and the newest are kept;
 *  - the <em>totals</em> are running counters that never reset until the user clears the log.
 *
 * The first version only had the window, so the panel printed the window size and stopped counting at
 * the cap. That reads exactly like a send limit, and it is not one: nothing on the send path is capped.
 * Misses are counted once, at append time, from the interval the caller passes in — so the number
 * stays honest after the rows that produced it have aged out.
 *
 * Everything here is plain Java so the statistics can be run on a JVM without a device.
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
        /** Rows still held in the detailed window. */
        public int windowSize;
        /** Every tick ever recorded since the last clear — not capped. */
        public int total;
        public int ok;
        public int fail;
        public int missed;
        public long maxGapMs;
        public long minGapMs;
        public long maxDriftMs;
        public long avgDriftMs;
        public long coveredMs;
        public int reboots;
        public long longestUptimeMs;
        public long lastFiredWall;
        public long firstFiredWall;
        public int intervalSeconds;
        /** True once the window started dropping rows; the panel says so instead of silently freezing. */
        public boolean trimmed;
        /** Rows dropped from the window so far. */
        public int dropped;

        public float successRate() {
            return total == 0 ? 0f : ok * 100f / total;
        }

        public float continuity() {
            if (total <= 1) return 100f;
            int transitions = total - 1;
            return Math.max(0f, (transitions - missed) * 100f / transitions);
        }
    }

    /** Detail rows kept on disk. The running totals are unaffected by this number. */
    public static final int WINDOW = 400;
    private static final String SEP = "\n";
    /** Prefix that carries the counters, so they survive window trimming. */
    private static final String TOTALS = "#T|";
    /** A gap wider than this multiple of the interval counts as a missed tick. */
    private static final float MISS_FACTOR = 1.6f;

    private final Store store;
    private final List<Entry> entries = new ArrayList<>();
    private long nextSeq = 1;

    private long totalCount;
    private long totalOk;
    private long totalFail;
    private long totalMissed;
    private long lastFiredWall;
    private long firstFiredWall;
    private long prevFiredWall;

    public SoakLog(Store store) {
        this.store = store;
        load();
    }

    private void load() {
        String raw = store.read();
        if (raw == null || raw.isEmpty()) return;
        for (String line : raw.split(SEP)) {
            if (line.startsWith(TOTALS)) {
                readTotals(line.substring(TOTALS.length()));
                continue;
            }
            Entry e = Entry.fromLine(line);
            if (e != null) {
                entries.add(e);
                if (e.seq >= nextSeq) nextSeq = e.seq + 1;
            }
        }
        trimWindow();
    }

    private void readTotals(String body) {
        String[] p = body.split("\\|", -1);
        if (p.length < 7) return;
        try {
            totalCount = Long.parseLong(p[0]);
            totalOk = Long.parseLong(p[1]);
            totalFail = Long.parseLong(p[2]);
            totalMissed = Long.parseLong(p[3]);
            lastFiredWall = Long.parseLong(p[4]);
            firstFiredWall = Long.parseLong(p[5]);
            prevFiredWall = Long.parseLong(p[6]);
        } catch (NumberFormatException ignored) {
        }
    }

    private String totalsLine() {
        return TOTALS + totalCount + "|" + totalOk + "|" + totalFail + "|" + totalMissed
                + "|" + lastFiredWall + "|" + firstFiredWall + "|" + prevFiredWall;
    }

    /** Drops the oldest detail rows only; the counters above are untouched. */
    private void trimWindow() {
        while (entries.size() > WINDOW) entries.remove(0);
    }

    /**
     * Records one tick. {@code intervalSeconds} is what the schedule was set to; pass 0 for a manual
     * send, where a wide gap means nothing. The miss decision is made here, once, so it survives the
     * row being trimmed out later.
     */
    public synchronized void append(Entry e, int intervalSeconds) {
        e.seq = nextSeq++;

        if (intervalSeconds > 0 && prevFiredWall > 0
                && e.firedWall - prevFiredWall > (long) (intervalSeconds * 1000L * MISS_FACTOR)) {
            totalMissed++;
        }

        totalCount++;
        if (e.ok) totalOk++;
        else totalFail++;

        if (firstFiredWall == 0 || e.firedWall < firstFiredWall) firstFiredWall = e.firedWall;
        if (e.firedWall > lastFiredWall) lastFiredWall = e.firedWall;
        prevFiredWall = e.firedWall;

        entries.add(e);
        trimWindow();
        flush();
    }

    /** Convenience for manual sends and probes: no miss evaluation. */
    public synchronized void append(Entry e) {
        append(e, 0);
    }

    private void flush() {
        StringBuilder sb = new StringBuilder();
        sb.append(totalsLine());
        for (Entry e : entries) {
            sb.append(SEP).append(e.toLine());
        }
        store.write(sb.toString());
    }

    public synchronized List<Entry> entries() {
        return new ArrayList<>(entries);
    }

    public synchronized void clear() {
        entries.clear();
        nextSeq = 1;
        totalCount = 0;
        totalOk = 0;
        totalFail = 0;
        totalMissed = 0;
        lastFiredWall = 0;
        firstFiredWall = 0;
        prevFiredWall = 0;
        store.write("");
    }

    public synchronized Stats stats(int intervalSeconds) {
        Stats s = new Stats();
        s.intervalSeconds = intervalSeconds;
        s.windowSize = entries.size();
        s.dropped = (int) Math.max(0, totalCount - entries.size());
        s.trimmed = s.dropped > 0;

        // The counters carry the history the window no longer holds.
        s.total = (int) Math.min(Integer.MAX_VALUE, totalCount);
        s.ok = (int) Math.min(Integer.MAX_VALUE, totalOk);
        s.fail = (int) Math.min(Integer.MAX_VALUE, totalFail);
        s.missed = (int) Math.min(Integer.MAX_VALUE, totalMissed);
        s.lastFiredWall = lastFiredWall;
        s.firstFiredWall = firstFiredWall;
        s.coveredMs = Math.max(0, lastFiredWall - firstFiredWall);

        if (entries.isEmpty()) return s;

        long prevUptime = -1;
        long prevFired = -1;
        long sumDrift = 0;
        s.minGapMs = Long.MAX_VALUE;

        for (Entry e : entries) {
            sumDrift += Math.abs(e.driftMs);
            s.maxDriftMs = Math.max(s.maxDriftMs, Math.abs(e.driftMs));

            if (prevFired > 0) {
                long gap = e.firedWall - prevFired;
                s.maxGapMs = Math.max(s.maxGapMs, gap);
                s.minGapMs = Math.min(s.minGapMs, gap);
            }
            prevFired = e.firedWall;

            if (prevUptime >= 0 && e.uptimeMs < prevUptime) s.reboots++;
            if (e.uptimeMs > s.longestUptimeMs) s.longestUptimeMs = e.uptimeMs;
            prevUptime = e.uptimeMs;
        }

        s.avgDriftMs = sumDrift / Math.max(1, entries.size());
        if (s.minGapMs == Long.MAX_VALUE) s.minGapMs = 0;
        return s;
    }

    /** CSV of the detailed window; the totals ride along as a trailing comment line. */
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
        sb.append("# total=").append(totalCount)
                .append(" ok=").append(totalOk)
                .append(" fail=").append(totalFail)
                .append(" missed=").append(totalMissed)
                .append(" window=").append(entries.size())
                .append('\n');
        return sb.toString();
    }
}
