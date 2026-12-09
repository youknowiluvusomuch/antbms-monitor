package com.toolbox.antbms;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import java.util.Date;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Owns the BLE link and the push schedule when the app is not on screen.
 *
 * v1.3.3 核心加固：
 *  1. 闹钟在任何操作前先排期，配合单调时钟（elapsedRealtime）看门狗与 START_STICKY 防推迟活锁；
 *  2. BLE 采用 ensureConnected 防重入状态机 + Tick 触发时最多 4 秒异步等待采样 + 断线自动退避重连；
 *  3. 企微 45009 限流采用 65s/130s/300s 运行时无损冷却（不篡改用户保存的间隔，恢复即还原）；
 *  4. 永久错误（93000/93004/93008/40101）自动转入 5 分钟低频探测，防止高频请求无效地址封禁 IP；
 *  5. 持有超时自动释放的 PARTIAL_WAKE_LOCK + inFlight 25 秒硬超时熔断 + Android 14 前台服务权限防崩。
 */
public final class BmsForegroundService extends Service {

    public static final String ACTION_START = "com.toolbox.antbms.START_FOREGROUND";
    public static final String ACTION_STOP = "com.toolbox.antbms.STOP_FOREGROUND";
    public static final String ACTION_TICK = "com.toolbox.antbms.SERVICE_TICK";
    public static final String EXTRA_HANDOVER_DELAY_MS = "handover_delay_ms";

    private static final String CHANNEL_ID = "antbms-foreground";
    private static final int NOTIFICATION_ID = 0x4142;

    /** 单次发送（含等待采样 + DNS + HTTPS）的最大锁定时间，超出后强制熔断重建发送器。 */
    private static final long IN_FLIGHT_TIMEOUT_MS = 25_000L;
    /** 蓝牙瞬时闪断时允许使用最近缓存读数的最长年龄（2 分钟），并在卡片内醒目标注数据年龄。 */
    private static final long STALE_CACHE_FALLBACK_MS = 120_000L;
    /** Tick 到来时若正在重连或数据未刷新，最多异步等待新帧到达的毫秒数。 */
    private static final long SAMPLE_WAIT_MS = 4_000L;

    // ---- 进程内共享实时快照，供 MainActivity 在后台接管蓝牙期间同步刷新 UI ----
    private static volatile BmsReading liveReading;
    private static volatile long liveReadingElapsed;
    private static volatile boolean liveConnected;
    private static volatile String liveStatus = "未连接";
    private static volatile boolean serviceRunning;

    private static PowerManager.WakeLock tickWakeLock;

    public static BmsReading liveReading() {
        return liveReading;
    }

    public static long liveReadingElapsed() {
        return liveReadingElapsed;
    }

    public static boolean liveConnected() {
        return liveConnected;
    }

    public static String liveStatus() {
        return liveStatus;
    }

    public static boolean isRunning() {
        return serviceRunning;
    }

    /** 获取进程级全局唯一的 SoakLog 实例，消除 Activity 与 Service 双实例内存不同步。 */
    public static SoakLog sharedSoak(Context context) {
        final Context app = context.getApplicationContext();
        return SoakLog.shared(new SoakLog.Store() {
            private final SharedPreferences p =
                    app.getSharedPreferences("antbms_soak", Context.MODE_PRIVATE);

            @Override
            public String read() {
                return p.getString("log", "");
            }

            @Override
            public void write(String value) {
                p.edit().putString("log", value).apply();
            }
        });
    }

    /** 在闹钟唤醒与异步 HTTPS 发送期间持有带超时保护的 CPU 唤醒锁，防止息屏 Doze 半途挂起。 */
    public static synchronized void acquireTickWakeLock(Context context, long timeoutMs) {
        try {
            if (tickWakeLock == null) {
                PowerManager pm = (PowerManager) context.getApplicationContext()
                        .getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    tickWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "antbms:tick");
                    tickWakeLock.setReferenceCounted(false);
                }
            }
            if (tickWakeLock != null) {
                tickWakeLock.acquire(timeoutMs);
            }
        } catch (Throwable ignored) {
        }
    }

    private static synchronized void releaseTickWakeLock() {
        try {
            if (tickWakeLock != null && tickWakeLock.isHeld()) {
                tickWakeLock.release();
            }
        } catch (Throwable ignored) {
        }
    }

    private PushSettings settings;
    private SoakLog soak;
    private WeComBot bot;
    private BmsService bms;
    private long nextScheduledWall;
    private long nextScheduledElapsed;
    private int currentArmedDelaySec;
    private String lastLine = "等待读数";

    /** 单调时钟看门狗：基于 elapsedRealtime 检测闹钟是否被 ROM 清理，不受系统校时跳变影响。 */
    private final Handler guard = new Handler(Looper.getMainLooper());
    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            settings.reload();
            if (!settings.enabled) return;
            int baseSec = Math.max(settings.intervalSeconds, currentArmedDelaySec);
            long overdueMs = PushAlarms.uptimeNow() - lastTickElapsed;
            long limitMs = Math.max(90_000L, baseSec * 3000L);
            if (lastTickElapsed > 0 && overdueMs > limitMs) {
                armNextTick(computeNextDelaySeconds());
                bindSavedBoard();
                updateNotification("看门狗自愈补排（" + (overdueMs / 1000L) + "s 无触发）");
            }
            guard.postDelayed(this, Math.max(30_000L, settings.intervalSeconds * 1000L / 2L));
        }
    };

    /** 蓝牙意外断开后的后台自动退避重连任务，保持链路常热。 */
    private int bleReconnectAttempts;
    private final Runnable autoReconnectTask = new Runnable() {
        @Override
        public void run() {
            settings.reload();
            if (!settings.enabled) return;
            if (!bms.connected() && !bms.connecting()) {
                bindSavedBoard();
            }
        }
    };

    private volatile long lastTickElapsed;
    private int failures;
    /** 连续命中企业微信服务端限流（45009）的阶梯计数，成功一次即清零恢复用户原定间隔。 */
    private int rateLimitStrikes;
    /** 命中永久性配置错误（93000/93004/93008/40101）时的机器人 Key，更换 Key 前按 5 分钟低频探测。 */
    private String permanentErrorKey;

    private final AtomicBoolean inFlight = new AtomicBoolean(false);
    private volatile long inFlightSinceElapsed;
    /** 正在异步等待第一帧 BLE 读数时的回调钩子，收到新帧立即提前触发发送。 */
    private Runnable pendingSampleCallback;

    @Override
    public void onCreate() {
        super.onCreate();
        serviceRunning = true;
        settings = new PushSettings(this);
        soak = sharedSoak(this);
        bot = new WeComBot();
        bms = new BmsService(this);
        bms.setListener(new BmsService.Listener() {
            @Override
            public void onStatus(String text, boolean connected) {
                liveConnected = connected;
                liveStatus = connected ? "后台已连接" : text;
                if (connected) {
                    bleReconnectAttempts = 0;
                    guard.removeCallbacks(autoReconnectTask);
                    updateNotification("已连接 · " + lastLine);
                } else {
                    updateNotification(text);
                    if ("已断开".equals(text) || text.contains("失败")) {
                        scheduleAutoReconnect();
                    }
                }
            }

            @Override
            public void onReading(BmsReading reading) {
                long nowElapsed = SystemClock.elapsedRealtime();
                liveReading = reading;
                liveReadingElapsed = nowElapsed;
                liveConnected = true;
                liveStatus = "后台已连接";
                lastLine = String.format(Locale.ROOT, "%.2f V %+.1f A %d%%",
                        reading.volts, reading.currentA(settings.invertCurrent), reading.soc);

                // 如果当前有 Tick 正在等待蓝牙采样，首帧到达立即提前触发推送
                Runnable waiting = pendingSampleCallback;
                if (waiting != null) {
                    pendingSampleCallback = null;
                    guard.removeCallbacks(waiting);
                    waiting.run();
                }
            }

            @Override
            public void onLog(String line) {
                // 通信日志由前台界面按需展示
            }
        });
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            shutdownScheduleAndStop();
            return START_NOT_STICKY;
        }

        settings.reload();
        if (!settings.enabled) {
            // 用户已关闭定时，但系统通过 START_STICKY 重拉了服务：立即清理退出
            shutdownScheduleAndStop();
            return START_NOT_STICKY;
        }

        // 若用户在界面更新了 Webhook Key，自动清除旧 Key 的永久错误降频状态
        String currentKey = settings.webhookKey();
        if (permanentErrorKey != null && !permanentErrorKey.equals(currentKey)) {
            permanentErrorKey = null;
            rateLimitStrikes = 0;
        }

        startInForegroundSafe();

        long handoverDelay = intent == null ? 0L : intent.getLongExtra(EXTRA_HANDOVER_DELAY_MS, 0L);
        if (handoverDelay > 0L) {
            // Activity 刚释放 GATT，延迟片刻待单连接保护板恢复广播后再接入，避免撞出 status=133
            guard.postDelayed(this::bindSavedBoard, handoverDelay);
        } else {
            bindSavedBoard();
        }

        if (ACTION_TICK.equals(action)) {
            onAlarmTick();
        } else if (ACTION_START.equals(action)) {
            // 用户主动开启或修改了间隔：重置退避阶梯，立即按新周期重新排期
            rateLimitStrikes = 0;
            permanentErrorKey = null;
            armNextTick(settings.intervalSeconds);
        } else {
            // intent == null（START_STICKY 内存回收重建）：若系统闹钟仍在且未过期，保留原闹钟防推迟活锁
            long nowElapsed = PushAlarms.uptimeNow();
            boolean alarmAlive = PushAlarms.hasPendingTick(this)
                    && (nextScheduledElapsed == 0 || nextScheduledElapsed > nowElapsed);
            if (!alarmAlive) {
                armNextTick(computeNextDelaySeconds());
            } else if (lastTickElapsed == 0) {
                lastTickElapsed = nowElapsed;
            }
        }
        startWatchdog();
        return START_STICKY;
    }

    private void shutdownScheduleAndStop() {
        serviceRunning = false;
        liveConnected = false;
        liveStatus = "未连接";
        pendingSampleCallback = null;
        stopWatchdog();
        PushAlarms.cancel(this);
        stopForegroundCompat();
        releaseTickWakeLock();
        stopSelf();
    }

    private void scheduleAutoReconnect() {
        if (!settings.enabled) return;
        guard.removeCallbacks(autoReconnectTask);
        bleReconnectAttempts = Math.min(5, bleReconnectAttempts + 1);
        long delayMs;
        switch (bleReconnectAttempts) {
            case 1: delayMs = 2_500L; break;
            case 2: delayMs = 5_000L; break;
            case 3: delayMs = 10_000L; break;
            default: delayMs = 20_000L; break;
        }
        guard.postDelayed(autoReconnectTask, delayMs);
    }

    /**
     * Re-attaches to the board the user last connected to.
     * 使用 ensureConnected 保护：若已在连接握手中则绝不打断，彻底消除重连死循环。
     */
    private void bindSavedBoard() {
        String address = settings.deviceAddress;
        if (address == null || address.trim().isEmpty()) {
            liveStatus = "未绑定设备";
            updateNotification("未记录保护板，请先在 App 里扫描连接一次");
            return;
        }
        if (bms.activeOrConnecting(address)) return;

        BluetoothManager manager = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            liveStatus = "蓝牙未开启";
            updateNotification("蓝牙未开启，等待恢复");
            return;
        }
        if (!hasBleConnectPermission()) {
            liveStatus = "缺少蓝牙权限";
            updateNotification("缺少「附近的设备」蓝牙权限");
            return;
        }
        try {
            BluetoothDevice device = adapter.getRemoteDevice(address);
            bms.ensureConnected(device);
            updateNotification("正在连接保护板 " + address);
        } catch (IllegalArgumentException e) {
            updateNotification("设备地址无效，请在 App 里重连");
        } catch (SecurityException e) {
            updateNotification("缺少蓝牙权限");
        }
    }

    private boolean hasBleConnectPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true;
        return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** 计算下一拍闹钟间隔：正常采用用户设定值，限流或永久错误期间采用运行时退避值（不污染保存的配置）。 */
    private int computeNextDelaySeconds() {
        int userInterval = Math.max(10, settings.intervalSeconds);
        if (permanentErrorKey != null && permanentErrorKey.equals(settings.webhookKey())) {
            return Math.max(userInterval, 300);
        }
        if (rateLimitStrikes > 0) {
            // 企微限流窗口为 60 秒，首次冷却 65 秒确保跨出滑动窗口，连续触发按 65s -> 130s -> 260s -> 300s 阶梯退避
            int factor = 1 << Math.min(3, rateLimitStrikes - 1);
            int cooldown = Math.min(300, 65 * factor);
            return Math.max(userInterval, cooldown);
        }
        return userInterval;
    }

    private void onAlarmTick() {
        acquireTickWakeLock(this, 25_000L);

        final long firedWall = PushAlarms.wallNow();
        final long uptime = PushAlarms.uptimeNow();
        final long prevScheduledWall = nextScheduledWall;
        final SoakLog.Entry e = new SoakLog.Entry();
        e.scheduledWall = prevScheduledWall == 0 ? firedWall : prevScheduledWall;
        e.firedWall = firedWall;
        e.uptimeMs = uptime;
        e.driftMs = prevScheduledWall == 0 ? 0 : firedWall - prevScheduledWall;
        e.gapMs = e.driftMs;

        final int recordInterval = Math.max(settings.intervalSeconds, currentArmedDelaySec);

        // 第一铁律：在任何可能失败的操作前先把下一拍闹钟排上，保证链条永不中断
        armNextTick(computeNextDelaySeconds());

        if (!settings.ready()) {
            e.ok = false;
            e.reason = "未配置 webhook";
            e.detail = "密钥为空或格式无效";
            soak.append(e, recordInterval);
            releaseTickWakeLock();
            return;
        }

        // 检查上一轮是否仍在执行；若卡死超过 25 秒（如电梯弱网 DNS 僵死），强制熔断并重建发送线程
        if (!acquireInFlightOrRecover(uptime)) {
            e.ok = false;
            e.reason = "上一轮未完成";
            e.detail = "网络响应慢，跳过本轮防并发堆积";
            soak.append(e, recordInterval);
            return;
        }

        // 判断当前读数是否新鲜（<= max(15s, interval)）
        long freshThresholdMs = Math.max(15_000L, settings.intervalSeconds * 1000L);
        BmsReading current = bms.lastReading();
        long dataAgeMs = current == null || bms.lastDataAt() == 0
                ? Long.MAX_VALUE
                : Math.max(0L, uptime - bms.lastDataAt());

        if (bms.connected() && current != null && dataAgeMs <= freshThresholdMs) {
            dispatchPush(e, recordInterval, current, dataAgeMs);
            return;
        }

        // 当前未连接或读数偏旧：触发非破坏性连接/轮询，并最多异步等待 4 秒采集新帧
        if (bms.connected()) {
            bms.requestImmediatePoll();
        } else {
            bindSavedBoard();
        }

        long waitMs = Math.min(SAMPLE_WAIT_MS, Math.max(1_500L, settings.intervalSeconds * 400L));
        final AtomicBoolean settled = new AtomicBoolean(false);
        Runnable finishWait = () -> {
            if (!settled.compareAndSet(false, true)) return;
            pendingSampleCallback = null;
            long nowElapsed = SystemClock.elapsedRealtime();
            BmsReading latest = bms.lastReading();
            long latestAgeMs = latest == null || bms.lastDataAt() == 0
                    ? Long.MAX_VALUE
                    : Math.max(0L, nowElapsed - bms.lastDataAt());

            if (latest != null && latestAgeMs <= STALE_CACHE_FALLBACK_MS) {
                dispatchPush(e, recordInterval, latest, latestAgeMs);
            } else {
                inFlight.set(false);
                e.ok = false;
                e.reason = "无读数";
                e.detail = describeMissingReading();
                soak.append(e, recordInterval);
                updateNotification("等待保护板数据：" + e.detail);
                releaseTickWakeLock();
            }
        };
        pendingSampleCallback = finishWait;
        guard.postDelayed(finishWait, waitMs);
    }

    private boolean acquireInFlightOrRecover(long nowElapsed) {
        if (inFlight.compareAndSet(false, true)) {
            inFlightSinceElapsed = nowElapsed;
            return true;
        }
        if (nowElapsed - inFlightSinceElapsed > IN_FLIGHT_TIMEOUT_MS) {
            // 上一轮请求已僵死超过 25 秒：果断熔断旧工作线程并创建新实例，防止永久锁死
            WeComBot stuck = bot;
            bot = new WeComBot();
            if (stuck != null) {
                try {
                    stuck.shutdown();
                } catch (Throwable ignored) {
                }
            }
            inFlightSinceElapsed = nowElapsed;
            inFlight.set(true);
            return true;
        }
        return false;
    }

    private String describeMissingReading() {
        if (!settings.hasDevice()) return "未绑定保护板地址";
        BluetoothManager manager = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) return "手机蓝牙未开启";
        if (!hasBleConnectPermission()) return "缺少蓝牙连接权限";
        if (bms.connecting()) return "蓝牙正在握手重连中";
        return "蓝牙未连接（保护板超出距离或休眠）";
    }

    private void dispatchPush(SoakLog.Entry e, int recordInterval, BmsReading reading, long dataAgeMs) {
        final String usedKey = settings.webhookKey();
        final int userInterval = settings.intervalSeconds;
        long seqPreview = soak.nextSequencePreview();
        String source = (bms.connected() ? "前台服务" : "前台缓存") + " · " + lastLine;
        String markdown = PushCard.markdown(reading, settings.invertCurrent, source,
                new Date(), seqPreview, dataAgeMs);

        bot.send(settings.webhook, markdown, (WeComBot.Result res) -> {
            inFlight.set(false);
            e.ok = res.ok;
            if (res.ok) {
                e.reason = "ok";
            } else if (res.isRateLimited()) {
                e.reason = "企微限流";
            } else if (res.isPermanent()) {
                e.reason = "配置错误";
            } else {
                e.reason = "发送失败";
            }
            e.detail = res.detail;
            soak.append(e, recordInterval);

            try {
                if (res.ok) {
                    boolean wasBackedOff = rateLimitStrikes > 0 || permanentErrorKey != null;
                    failures = 0;
                    rateLimitStrikes = 0;
                    permanentErrorKey = null;
                    if (wasBackedOff && settings.enabled) {
                        // 限流或异常解除，立即恢复用户原本设定的推送周期
                        armNextTick(settings.intervalSeconds);
                    }
                    updateNotification("上次推送成功 · 每 " + PushSettings.describe(userInterval));
                    return;
                }

                if (res.isServerRateLimited()) {
                    // 服务端 45009/45011/-1/429：进入 >=65s 无损冷却，绝不篡改用户保存的 settings.intervalSeconds
                    rateLimitStrikes = Math.min(4, rateLimitStrikes + 1);
                    int cooldown = computeNextDelaySeconds();
                    if (settings.enabled) {
                        armNextTick(cooldown);
                    }
                    updateNotification("触发企微频率限制，冷却 " + cooldown + " 秒后自动恢复");
                } else if (res.isPermanent()) {
                    // 93000/93004/93008/40101：转入 5 分钟低频探测，防止高频请求无效 Webhook 封禁出口 IP
                    permanentErrorKey = usedKey;
                    int probeSec = computeNextDelaySeconds();
                    if (settings.enabled) {
                        armNextTick(probeSec);
                    }
                    updateNotification("Webhook 异常（5分钟探测一次）：" + res.detail);
                } else {
                    failures++;
                    updateNotification("推送失败（连续 " + failures + " 次）：" + res.detail);
                }
            } finally {
                releaseTickWakeLock();
            }
        });
    }

    private void armNextTick(int delaySeconds) {
        int safeDelay = Math.max(5, delaySeconds);
        long uptimeNow = PushAlarms.uptimeNow();
        long wallNow = PushAlarms.wallNow();
        long scheduled = PushAlarms.scheduleNext(this, safeDelay, uptimeNow, wallNow);
        nextScheduledWall = scheduled;
        nextScheduledElapsed = scheduled == 0 ? 0 : (uptimeNow + safeDelay * 1000L);
        currentArmedDelaySec = safeDelay;
        lastTickElapsed = uptimeNow;
        updateNotification(scheduled == 0
                ? "闹钟未排上"
                : "下次 " + PushSettings.describe(safeDelay) + " 后");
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

    /** Android 14+ 对 connectedDevice 类型强制要求蓝牙连接权限，增加异常保护防止服务启动崩溃断链。 */
    private void startInForegroundSafe() {
        Notification n = buildNotification("正在保持蓝牙链路");
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && hasBleConnectPermission()) {
                startForeground(NOTIFICATION_ID, n,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(NOTIFICATION_ID, n);
            }
        } catch (Throwable t) {
            try {
                startForeground(NOTIFICATION_ID, n);
            } catch (Throwable ignored) {
                updateNotification("后台受限运行中");
            }
        }
    }

    private void updateNotification(String line) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification(line));
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    private void stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        serviceRunning = false;
        liveConnected = false;
        pendingSampleCallback = null;
        stopWatchdog();
        // 仅当用户主动关闭定时才撤销闹钟；系统内存回收销毁服务时保留闹钟以自动唤醒重建
        settings.reload();
        if (!settings.enabled) {
            PushAlarms.cancel(this);
        }
        if (bot != null) bot.shutdown();
        if (bms != null) bms.disconnect();
        releaseTickWakeLock();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ------------------------------------------------------------ entry points

    public static void start(Context context) {
        startWithHandoverDelay(context, 0L);
    }

    /** Activity 刚断开自身 GATT 时传入短暂交接延迟（如 650ms），让保护板恢复广播后再由服务重连。 */
    public static void startWithHandoverDelay(Context context, long delayMs) {
        Intent i = new Intent(context, BmsForegroundService.class);
        i.setAction(ACTION_START);
        if (delayMs > 0L) {
            i.putExtra(EXTRA_HANDOVER_DELAY_MS, delayMs);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(i);
        } else {
            context.startService(i);
        }
    }

    public static void stop(Context context) {
        Intent i = new Intent(context, BmsForegroundService.class);
        i.setAction(ACTION_STOP);
        try {
            context.startService(i);
        } catch (Throwable ignored) {
        }
    }

    public static long uptime() {
        return SystemClock.elapsedRealtime();
    }
}
