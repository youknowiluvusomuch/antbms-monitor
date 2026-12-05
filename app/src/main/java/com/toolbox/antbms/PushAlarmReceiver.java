package com.toolbox.antbms;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Receives the chained alarm. The service is started explicitly from here so the tick arrives even
 * when the process was killed and only the alarm survived.
 */
public final class PushAlarmReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !PushAlarms.ACTION_TICK.equals(intent.getAction())) return;
        Intent svc = new Intent(context, BmsForegroundService.class);
        svc.setAction(BmsForegroundService.ACTION_TICK);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            context.startForegroundService(svc);
        } else {
            context.startService(svc);
        }
    }
}
