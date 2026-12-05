package com.toolbox.antbms;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Rebuilds the alarm chain after a reboot.
 *
 * Without this the first alarm of a session is the only one that ever fires: reboot clears the
 * AlarmManager queue, so a phone that restarts at noon stays silent until someone opens the app.
 */
public final class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !"android.intent.action.QUICKBOOT_POWERON".equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }
        PushSettings settings = new PushSettings(context);
        if (!settings.enabled) return;
        BmsForegroundService.start(context);
    }
}
