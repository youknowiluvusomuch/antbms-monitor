package com.toolbox.antbms;

import android.os.Handler;
import android.os.Looper;

/**
 * Offline source: it builds real ANT status frames, byte for byte, and feeds them through the same
 * parser the radio path uses, so the UI, the sign convention and the framing can all be checked
 * with no battery present.
 */
public final class DemoSource {

    public interface Listener {
        void onReading(BmsReading reading);
    }

    private static final int CELLS = 16;
    private static final int SENSORS = 2;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AntParser parser = new AntParser();
    private final int[] cellMv = new int[CELLS];
    private final int[] temps = new int[SENSORS];

    private Listener listener;
    private boolean running;
    private long startedAt;
    private float soc = 62f;
    private float capacityAh = 280f;

    public DemoSource() {
        for (int i = 0; i < CELLS; i++) cellMv[i] = 3290 + (i % 4) * 3;
        temps[0] = 268;
        temps[1] = 251;
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public boolean running() {
        return running;
    }

    public void start() {
        if (running) return;
        running = true;
        startedAt = android.os.SystemClock.elapsedRealtime();
        parser.reset();
        main.post(tick);
    }

    public void stop() {
        running = false;
        main.removeCallbacks(tick);
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            emit();
            main.postDelayed(this, 900L);
        }
    };

    private void emit() {
        long now = android.os.SystemClock.elapsedRealtime() - startedAt;
        double phase = (now % 60000L) / 60000.0;

        // First two thirds of every minute the pack charges, the rest it discharges.
        boolean charging = phase < 0.66;
        float amps;
        if (charging) {
            amps = -(8f + (float) (4f * Math.sin(phase * 9.0)));
        } else {
            amps = 12f + (float) (6f * Math.sin(phase * 7.0));
        }
        float ripple = (float) Math.sin(now / 700.0) * 6f;
        for (int i = 0; i < CELLS; i++) {
            cellMv[i] = (int) (3300 + 18 * Math.sin((now / 4000.0) + i * 0.45) + i * 1.2);
        }
        float volts = 0;
        for (int mv : cellMv) volts += mv / 1000f;

        float delta = amps * (0.9f / 3600f);
        soc = Math.max(3f, Math.min(100f, soc - delta * 100f / capacityAh));
        float remaining = capacityAh * soc / 100f;

        temps[0] = 268 + (int) (ripple);
        temps[1] = 251;

        int mosBits = charging ? 3 : 2;
        byte[] frame = AntParser.buildStatus(CELLS, SENSORS, cellMv, temps, volts + 0.02f, amps,
                Math.round(soc), 137, capacityAh, remaining, mosBits);
        BmsReading r = parser.feed(frame, now);
        if (r != null && listener != null) listener.onReading(r);
    }
}
