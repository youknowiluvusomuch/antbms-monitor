package com.toolbox.antbms;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * Receives the chained alarm. The service is started explicitly from here so the tick arrives even
 * when the process was killed and only the alarm survived.
 */
public final class PushAlarmReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !PushAlarms.ACTION_TICK.equals(intent.getAction())) return;
        PushSettings settings = new PushSettings(context);
        if (!settings.enabled) {
            PushAlarms.cancel(context);
            return;
        }
        // 在广播唤醒窗口内立即接力持有 PARTIAL_WAKE_LOCK，防止息屏 Doze 下异步蓝牙采样与 HTTPS 握手途中 CPU 休眠
        BmsForegroundService.acquireTickWakeLock(context, 25_000L);

        Intent svc = new Intent(context, BmsForegroundService.class);
        svc.setAction(BmsForegroundService.ACTION_TICK);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svc);
            } else {
                context.startService(svc);
            }
        } catch (Throwable t) {
            // 极端后台受限场景下即使服务未能拉起，也先续上下一拍闹钟，确保链条绝不中断
            PushAlarms.scheduleNext(context, settings.intervalSeconds,
                    PushAlarms.uptimeNow(), PushAlarms.wallNow());
        }
    }
}
