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
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }

        startInForeground();
        bindSavedBoard();

        if (ACTION_TICK.equals(action)) {
            onAlarmTick();
        } else {
            // Fresh start or a restart after the system killed us: rebuild the chain immediately.
            armNextTick();
        }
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

        int interval = settings.intervalSeconds;

        if (!settings.ready()) {
            e.ok = false;
            e.reason = "未配置 webhook";
            soak.append(e, interval);
            armNextTick();
            return;
        }

        BmsReading r = bms.lastReading();
        if (r == null) {
            e.ok = false;
            e.reason = "无读数";
            soak.append(e, interval);
            armNextTick();
            return;
        }

        String markdown = PushCard.markdown(r, settings.invertCurrent, "前台服务 · " + lastLine);
        bot.send(settings.webhook, markdown, (ok, detail) -> {
            e.ok = ok;
            e.reason = ok ? "ok" : "send";
            e.detail = detail;
            SoakLog.Entry copy = e;
            copy.gapMs = nextScheduledWall == 0 ? 0 : copy.firedWall - nextScheduledWall;
            soak.append(copy, interval);
            armNextTick();
            updateNotification(ok ? "上次推送成功" : ("上次推送失败：" + detail));
        });
    }

    private void armNextTick() {
        long scheduled = PushAlarms.scheduleNext(this, settings.intervalSeconds,
                PushAlarms.uptimeNow(), PushAlarms.wallNow());
        nextScheduledWall = scheduled;
        updateNotification(scheduled == 0 ? "闹钟未排上" : "下次 " + PushSettings.describe(settings.intervalSeconds) + " 后");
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
        PushAlarms.cancel(this);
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
