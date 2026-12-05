package com.toolbox.antbms;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.UUID;

/** One GATT link to an ANT protection board: subscribe, poll, hand whole frames to the parser. */
public final class BmsService {

    public interface Listener {
        void onStatus(String text, boolean connected);

        void onReading(BmsReading reading);

        void onLog(String line);
    }

    public static final UUID FFE0 = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb");
    public static final UUID FFE1 = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final UUID BATTERY_SERVICE = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb");

    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AntParser parser = new AntParser();

    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic channel;
    private Listener listener;
    private boolean polling;
    private boolean subscribing;
    private long startedAt;
    private volatile long lastDataAt;
    private int pollMs = 1000;
    private volatile BmsReading lastReading;

    public BmsService(Context context) {
        this.context = context.getApplicationContext();
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setPollMs(int pollMs) {
        this.pollMs = Math.max(300, Math.min(5000, pollMs));
    }

    public boolean connected() {
        return channel != null;
    }

    public long lastDataAt() {
        return lastDataAt;
    }

    public AntParser parser() {
        return parser;
    }

    /** The most recent parsed frame, for the foreground service and the push card. */
    public BmsReading lastReading() {
        return lastReading;
    }

    @SuppressLint("MissingPermission")
    public void connect(BluetoothDevice device) {
        disconnect();
        parser.reset();
        startedAt = SystemClock.elapsedRealtime();
        lastDataAt = 0;
        log("连接 " + device.getAddress());
        post("连接中…", false);
        try {
            // AUTO keeps a dual-mode board reachable when it also advertises BR/EDR.
            gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_AUTO);
        } catch (SecurityException e) {
            post("缺少连接权限", false);
            return;
        } catch (IllegalArgumentException e) {
            gatt = device.connectGatt(context, false, callback);
        }
        if (gatt == null) {
            post("连接失败：无法建立 GATT", false);
        }
    }

    @SuppressLint("MissingPermission")
    public void disconnect() {
        stopPolling();
        channel = null;
        polling = false;
        subscribing = false;
        lastReading = null;
        if (gatt != null) {
            try {
                gatt.disconnect();
                gatt.close();
            } catch (SecurityException ignored) {
            }
            gatt = null;
        }
        post("未连接", false);
    }

    public void setNotificationsEnabled(boolean on) {
        polling = on;
        if (on) {
            startPolling();
        } else {
            stopPolling();
        }
    }

    private void startPolling() {
        main.removeCallbacks(pollTask);
        main.post(pollTask);
    }

    private void stopPolling() {
        main.removeCallbacks(pollTask);
    }

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            if (!polling || channel == null) return;
            write(AntParser.statusRequest());
            main.postDelayed(this, pollMs);
        }
    };

    private void post(String text, boolean connected) {
        if (listener != null) listener.onStatus(text, connected);
    }

    private void log(String line) {
        if (listener != null) listener.onLog(line);
    }

    private final BluetoothGattCallback callback = new BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                log("已连接 (status=" + status + ")，发现服务…");
                post("发现服务…", false);
                try {
                    g.discoverServices();
                } catch (SecurityException e) {
                    post("缺少连接权限", false);
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                log("链路断开 (status=" + status + ")");
                channel = null;
                polling = false;
                subscribing = false;
                stopPolling();
                post("已断开", false);
                // colorOS drops the link when the app is backgrounded; retry once the user returns.
                if (status == 133 || status == 8) {
                    log("状态 " + status + " 通常表示链路被系统回收，请点设备重连");
                }
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("服务发现失败 status=" + status);
                post("服务发现失败", false);
                return;
            }
            channel = findChannel(g);
            if (channel == null) {
                log("未找到 FFE1 通道，该设备可能不是蚂蚁保护板");
                post("未找到数据通道", false);
                return;
            }
            log("使用服务 " + channel.getService().getUuid() + " / 通道 " + channel.getUuid());
            // One GATT operation at a time: ask for the MTU first, subscribe when it answers.
            if (!g.requestMtu(247)) {
                log("MTU 请求未被受理，直接用默认值订阅");
                enableNotifications(g, channel);
            }
        }

        @SuppressLint("MissingPermission")
        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor descriptor, int status) {
            if (CCCD.equals(descriptor.getUuid())) {
                subscribing = false;
                log("通知已开启 (status=" + status + ")，开始轮询");
                post("已连接", true);
                polling = true;
                startPolling();
            }
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            handle(value);
        }

        @SuppressWarnings("deprecation")
        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            handle(c.getValue());
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            log("MTU = " + mtu + " (status=" + status + ")");
            // The MTU answer is the first safe moment to subscribe: the previous GATT op is done.
            if (channel != null && !polling) {
                enableNotifications(g, channel);
            }
        }
    };

    private void handle(byte[] value) {
        if (value == null || value.length == 0) return;
        lastDataAt = SystemClock.elapsedRealtime();
        long now = lastDataAt - startedAt;
        log("← " + AntParser.hex(value, 24));
        BmsReading r = parser.feed(value, now);
        if (r != null) {
            lastReading = r;
            if (listener != null) listener.onReading(r);
        }
    }

    @SuppressLint("MissingPermission")
    private BluetoothGattCharacteristic findChannel(BluetoothGatt g) {
        BluetoothGattService svc = g.getService(FFE0);
        if (svc != null) {
            BluetoothGattCharacteristic c = svc.getCharacteristic(FFE1);
            if (c != null) return c;
            for (BluetoothGattCharacteristic candidate : svc.getCharacteristics()) {
                if ((candidate.getProperties() & (BluetoothGattCharacteristic.PROPERTY_NOTIFY
                        | BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0) {
                    return candidate;
                }
            }
        }
        for (BluetoothGattService any : g.getServices()) {
            if (BATTERY_SERVICE.equals(any.getUuid())) continue;
            for (BluetoothGattCharacteristic candidate : any.getCharacteristics()) {
                if ((candidate.getProperties() & (BluetoothGattCharacteristic.PROPERTY_NOTIFY
                        | BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0
                        && (candidate.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) {
                    return candidate;
                }
            }
        }
        return null;
    }

    @SuppressLint("MissingPermission")
    private void enableNotifications(BluetoothGatt g, BluetoothGattCharacteristic c) {
        if (subscribing) return;
        subscribing = true;
        g.setCharacteristicNotification(c, true);
        BluetoothGattDescriptor d = c.getDescriptor(CCCD);
        if (d == null) {
            log("通道没有 CCCD，直接开始轮询");
            subscribing = false;
            post("已连接", true);
            polling = true;
            startPolling();
            return;
        }
        boolean indicate = (c.getProperties() & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0;
        byte[] value = indicate ? BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                : BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
        boolean queued;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            queued = g.writeDescriptor(d, value) == BluetoothStatusCodes.SUCCESS;
        } else {
            d.setValue(value);
            queued = g.writeDescriptor(d);
        }
        if (!queued) {
            // A previous GATT op is still in flight on some stacks; retry once shortly after.
            log("订阅被占用，200ms 后重试");
            subscribing = false;
            main.postDelayed(() -> {
                if (channel != null && !polling) enableNotifications(g, c);
            }, 200L);
        }
    }

    @SuppressLint("MissingPermission")
    private void write(byte[] payload) {
        BluetoothGattCharacteristic c = channel;
        if (c == null || gatt == null) return;
        log("→ " + AntParser.hex(payload, 16));
        int props = c.getProperties();
        int type = (props & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(c, payload, type);
        } else {
            c.setWriteType(type);
            c.setValue(payload);
            gatt.writeCharacteristic(c);
        }
    }
}
