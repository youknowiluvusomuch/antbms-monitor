package com.toolbox.antbms;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;

/**
 * The alarm chain.
 *
 * A repeating alarm is not used: setRepeating is inexact since API 19 and gets batched into
 * increasingly wide windows on Chinese ROMs. Instead every tick schedules exactly one follow-up with
 * setExactAndAllowWhileIdle, so each report carries its own doze exemption and the drift stays
 * measurable. If a tick never arrives, the chain visibly stops — which is precisely the signal the
 * soak log is looking for.
 */
public final class PushAlarms {

    public static final String ACTION_TICK = "com.toolbox.antbms.PUSH_TICK";
    public static final String ACTION_BOOT = "android.intent.action.BOOT_COMPLETED";

    private static final int REQ_TICK = 1001;
    private static final int REQ_BOOT = 1002;

    private PushAlarms() {
    }

    public static PendingIntent tickIntent(Context context) {
        Intent i = new Intent(context, PushAlarmReceiver.class);
        i.setAction(ACTION_TICK);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(context, REQ_TICK, i, flags);
    }

    public static PendingIntent bootIntent(Context context) {
        Intent i = new Intent(context, BootReceiver.class);
        i.setAction(ACTION_BOOT);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(context, REQ_BOOT, i, flags);
    }

    /** Schedules the next tick exactly intervalSeconds from now and returns the wall time it lands on. */
    public static long scheduleNext(Context context, int intervalSeconds, long uptimeNow, long wallNow) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return 0L;
        long triggerUptime = uptimeNow + intervalSeconds * 1000L;
        long triggerWall = wallNow + intervalSeconds * 1000L;
        PendingIntent pi = tickIntent(context);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                // Permission revoked mid-run: fall back rather than throw, the log will show the drift.
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerUptime, pi);
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerUptime, pi);
            }
        } catch (SecurityException e) {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerUptime, pi);
        }
        return triggerWall;
    }

    public static void cancel(Context context) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        am.cancel(tickIntent(context));
    }

    /** True when the user has allowed exact alarms; on S+ this is a separate settings toggle. */
    public static boolean exactAllowed(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true;
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        return am != null && am.canScheduleExactAlarms();
    }

    public static long wallNow() {
        return System.currentTimeMillis();
    }

    public static long uptimeNow() {
        return SystemClock.elapsedRealtime();
    }
}
