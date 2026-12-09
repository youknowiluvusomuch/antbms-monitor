package com.toolbox.antbms;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;

/**
 * Owns the BLE link and the push schedule when the app is not on screen.
 *
 * Two things buy survival here, neither of them guarantees it:
 *  - START_STICKY asks the system to rebuild the service after an OOM kill;
 *  - the foreground notification of type connectedDevice is the strongest standing signal a
 *    third-party app can hold on a colorOS build, and it keeps the process out of the cached bucket.
 *
 * What it does not do is pretend the chain is unbreakable. Every tick is written to SoakLog with the
 * drift between the moment it was supposed to fire and the moment it did, so a ten minute soak on a
 * real phone produces a survival curve instead of an opinion.
 */
public final class BmsForegroundService extends Service {

    public static final String ACTION_START = "com.toolbox.antbms.START_FOREGROUND";
    public static final String ACTION_STOP = "com.toolbox.antbms.STOP_FOREGROUND";
    public static final String ACTION_TICK = "com.toolbox.antbms.SERVICE_TICK";

    private static final String CHANNEL_ID = "antbms-foreground";
    private static final int NOTIFICATION_ID = 0x4142;

    private PushSettings settings;
    private SoakLog soak;
    private WeComBot bot;
    private BmsService bms;
    private long nextScheduledWall;
    private String lastLine = "等待读数";

    /** Fires if no tick arrives, and re-arms the chain itself. Survives a cleared AlarmManager. */
    private final android.os.Handler guard = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            if (!settings.enabled) return;
            // Three intervals of silence means the alarm will not come back on its own.
            long overdue = PushAlarms.wallNow() - lastTickWall;
            long limit = Math.max(90_000L, settings.intervalSeconds * 3000L);
            if (overdue > limit) {
                armNextTick();
                bindSavedBoard();
                updateNotification("看门狗补排一次（" + (overdue / 1000) + "s 无触发）");
            }
            guard.postDelayed(this, Math.max(30_000L, settings.intervalSeconds * 1000L / 2L));
        }
    };
    private volatile long lastTickWall;
    /** Consecutive non-permanent failures, surfaced in the notification only. Never stops the chain. */
    private int failures;
    /** True while a webhook POST is in flight, so a slow socket cannot pile up overlapping sends. */
    private final java.util.concurrent.atomic.AtomicBoolean inFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    @Override
    public void onCreate() {
        super.onCreate();
        settings = new PushSettings(this);
        soak = new SoakLog(new SoakLog.Store() {
            private final SharedPreferences p =
                    getSharedPreferences("antbms_soak", Context.MODE_PRIVATE);

            @Override
            public String read() {
                return p.getString("log", "");
            }

            @Override
            public void write(String value) {
                p.edit().putString("log", value).apply();
            }
        });
        bot = new WeComBot();
        bms = new BmsService(this);
        bms.setListener(new BmsService.Listener() {
            @Override
            public void onStatus(String text, boolean connected) {
                updateNotification(connected ? "已连接 · " + lastLine : text);
            }

            @Override
            public void onReading(BmsReading reading) {
                lastLine = String.format(java.util.Locale.ROOT, "%.2f V %+.1f A %d%%",
                        reading.volts, reading.currentA(settings.invertCurrent), reading.soc);
            }

            @Override
            public void onLog(String line) {
                // The service keeps no log buffer; the activity owns that view.
            }
        });
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopWatchdog();
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }

        // The activity writes the settings; this process must not hold a stale copy. Redoing the
        // read here is what makes an interval change take effect on the very next tick.
        settings.reload();

        startInForeground();
        bindSavedBoard();

        if (ACTION_TICK.equals(action)) {
            onAlarmTick();
        } else {
            // Fresh start or a restart after the system killed us: rebuild the chain immediately.
            armNextTick();
        }
        startWatchdog();
        return START_STICKY;
    }

    /**
     * Re-attaches to the board the user last connected to.
     *
     * Without this the service has no reading at all and every tick would log "无读数": the
     * address lives in the activity's scan result, which no longer exists once the process is
     * rebuilt by the alarm. The MAC is the one piece that has to survive.
     */
    private void bindSavedBoard() {
        if (bms.connected()) return;
        String address = settings.deviceAddress;
        if (address == null || address.isEmpty()) {
            updateNotification("未记录设备，先在 App 里连一次");
            return;
        }
        android.bluetooth.BluetoothManager manager =
                (android.bluetooth.BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        android.bluetooth.BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            updateNotification("蓝牙未开启，等待恢复");
            return;
        }
        try {
            android.bluetooth.BluetoothDevice device = adapter.getRemoteDevice(address);
            bms.connect(device);
            updateNotification("正在重连 " + address);
        } catch (IllegalArgumentException e) {
            updateNotification("设备地址无效，请在 App 里重连");
        } catch (SecurityException e) {
            updateNotification("缺少蓝牙权限");
        }
    }

    private void onAlarmTick() {
        long firedWall = PushAlarms.wallNow();
        long uptime = PushAlarms.uptimeNow();
        SoakLog.Entry e = new SoakLog.Entry();
        e.scheduledWall = nextScheduledWall;
        e.firedWall = firedWall;
        e.uptimeMs = uptime;
        e.driftMs = nextScheduledWall == 0 ? 0 : firedWall - nextScheduledWall;
        e.gapMs = e.driftMs;

        int interval = settings.intervalSeconds;

        // The next alarm is armed before anything can fail. The chain used to be re-armed from the
        // send callback, so a callback that never arrived — a stalled socket, a killed process, an
        // exception in the worker — stopped the whole schedule until the user pressed start again.
        // Arming first makes "keeps sending until the human stops it" a structural property rather
        // than something that depends on every send succeeding.
        armNextTick();

        if (!settings.ready()) {
            e.ok = false;
            e.reason = "未配置 webhook";
            soak.append(e, interval);
            return;
        }

        BmsReading r = bms.lastReading();
        if (r == null) {
            e.ok = false;
            e.reason = "无读数";
            soak.append(e, interval);
            // Nothing to send, but keep the link warm so the next tick has data.
            bindSavedBoard();
            return;
        }

        // A send still running from an earlier tick means the network is slower than the interval.
        // Record the skip and let the next tick try; the chain is already armed either way.
        if (!inFlight.compareAndSet(false, true)) {
            e.ok = false;
            e.reason = "上一轮未完成";
            soak.append(e, interval);
            return;
        }

        String markdown = PushCard.markdown(r, settings.invertCurrent, "前台服务 · " + lastLine);
        bot.send(settings.webhook, markdown, (ok, detail) -> {
            inFlight.set(false);
            e.ok = ok;
            e.reason = ok ? "ok" : "send";
            e.detail = detail;
            soak.append(e, interval);

            if (ok) {
                failures = 0;
                updateNotification("上次推送成功 · 每 " + PushSettings.describe(interval));
                return;
            }

            if (WeComBot.isRateLimited(detail)) {
                // Too fast for the robot: push the next alarm out instead of retrying into the limit.
                int slower = Math.min(600, Math.max(interval * 2, interval + 30));
                settings.intervalSeconds = slower;
                settings.save();
                armNextTick();
                updateNotification("触发频率限制，已放慢到 " + PushSettings.describe(slower));
            } else if (WeComBot.isPermanent(detail)) {
                updateNotification("webhook 无效，请在 App 里重新配置");
            } else {
                failures++;
                updateNotification("推送失败（连续 " + failures + " 次）：" + detail);
            }
        });
    }

    private void armNextTick() {
        long scheduled = PushAlarms.scheduleNext(this, settings.intervalSeconds,
                PushAlarms.uptimeNow(), PushAlarms.wallNow());
        nextScheduledWall = scheduled;
        lastTickWall = PushAlarms.wallNow();
        updateNotification(scheduled == 0
                ? "闹钟未排上"
                : "下次 " + PushSettings.describe(settings.intervalSeconds) + " 后");
    }

    private void startWatchdog() {
        guard.removeCallbacks(watchdog);
        guard.postDelayed(watchdog, Math.max(30_000L, settings.intervalSeconds * 1000L));
    }

    private void stopWatchdog() {
        guard.removeCallbacksAndMessages(null);
    }

    // ------------------------------------------------------------ notification

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "蚂蚁BMS 后台监视",
                NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("保持蓝牙链路并按时推送状态到企业微信");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification(String line) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);

        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setContentTitle("蚂蚁BMS 后台运行中")
                .setContentText(line)
                .setSmallIcon(R.drawable.ic_stat_bms)
                .setOngoing(true)
                .setContentIntent(pi)
                .setPriority(Notification.PRIORITY_LOW);
        return b.build();
    }

    private void startInForeground() {
        Notification n = buildNotification("正在保持蓝牙链路");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, n,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(NOTIFICATION_ID, n);
        }
    }

    private void updateNotification(String line) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification(line));
    }

    @SuppressWarnings("deprecation")
    private void stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        stopWatchdog();
        // Cancel only when the user actually turned the schedule off. The system also destroys this
        // service when it reclaims memory; cancelling then would kill the alarm that is supposed to
        // bring us back, and the chain would stay dead until someone opened the app.
        settings.reload();
        if (!settings.enabled) {
            PushAlarms.cancel(this);
        }
        if (bot != null) bot.shutdown();
        if (bms != null) bms.disconnect();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ------------------------------------------------------------ entry points

    public static void start(Context context) {
        Intent i = new Intent(context, BmsForegroundService.class);
        i.setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(i);
        } else {
            context.startService(i);
        }
    }

    public static void stop(Context context) {
        Intent i = new Intent(context, BmsForegroundService.class);
        i.setAction(ACTION_STOP);
        context.startService(i);
    }

    public static long uptime() {
        return SystemClock.elapsedRealtime();
    }
}
