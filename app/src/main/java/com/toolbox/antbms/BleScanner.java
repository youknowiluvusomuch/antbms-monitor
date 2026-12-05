package com.toolbox.antbms;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Wraps a low-energy scan and keeps the rows the UI lists. */
public final class BleScanner {

    /** One advertisement row. */
    public static final class Hit {
        public final String address;
        public String name;
        public int rssi;
        public boolean antLikely;
        public long seenAt;

        Hit(String address, String name, int rssi) {
            this.address = address;
            this.name = name;
            this.rssi = rssi;
            this.seenAt = System.currentTimeMillis();
        }

        public String label() {
            return name == null || name.isEmpty() ? address : name + "  " + address;
        }
    }

    public interface Listener {
        void onChanged(List<Hit> hits, boolean scanning);
    }

    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, Hit> hits = new LinkedHashMap<>();
    private BluetoothLeScanner scanner;
    private boolean scanning;
    private Listener listener;
    private Runnable timeout;

    public BleScanner(Context context) {
        this.context = context.getApplicationContext();
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public boolean scanning() {
        return scanning;
    }

    public List<Hit> hits() {
        return new ArrayList<>(hits.values());
    }

    /** Starts a scan; returns null on success or the reason it could not start. */
    @SuppressLint("MissingPermission")
    public String start() {
        BluetoothManager manager = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null) return "本机没有蓝牙适配器";
        if (!adapter.isEnabled()) return "蓝牙未开启，请先打开蓝牙";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                return "缺少「附近的设备」权限";
            }
            if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                return "缺少「蓝牙连接」权限";
            }
        } else if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return "缺少定位权限（Android 11 及以下扫描 BLE 必需）";
        }

        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) return "蓝牙扫描器不可用";
        hits.clear();
        seedPaired(adapter);

        // No service filter on purpose: the ANT boards usually advertise a bare name and leave
        // FFE0 for the service discovery step, so a filtered scan finds nothing on some phones.
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setReportDelay(0)
                .build();
        try {
            scanner.startScan(null, settings, callback);
        } catch (IllegalStateException e) {
            return "扫描启动失败：" + e.getMessage();
        } catch (SecurityException e) {
            return "扫描被系统拒绝，请检查权限";
        }
        scanning = true;
        notifyListener();
        timeout = this::stop;
        main.postDelayed(timeout, 20000L);
        return null;
    }

    /** Devices already paired in system settings never show up in a scan; list them anyway. */
    @SuppressLint("MissingPermission")
    private void seedPaired(BluetoothAdapter adapter) {
        try {
            for (BluetoothDevice d : adapter.getBondedDevices()) {
                if (d == null) continue;
                String name = d.getName();
                Hit h = new Hit(d.getAddress(), name, 0);
                h.antLikely = looksLikeAnt(name);
                hits.put(d.getAddress(), h);
            }
        } catch (SecurityException ignored) {
        }
    }

    @SuppressLint("MissingPermission")
    public void stop() {
        if (timeout != null) {
            main.removeCallbacks(timeout);
            timeout = null;
        }
        if (scanner != null && scanning) {
            try {
                scanner.stopScan(callback);
            } catch (IllegalStateException ignored) {
            }
        }
        scanning = false;
        notifyListener();
    }

    private void notifyListener() {
        if (listener != null) listener.onChanged(hits(), scanning);
    }

    private final ScanCallback callback = new ScanCallback() {
        @Override
        public void onScanResult(int type, ScanResult result) {
            merge(result);
        }

        @Override
        public void onBatchScanResults(List<ScanResult> results) {
            for (ScanResult r : results) merge(r);
        }

        @Override
        public void onScanFailed(int errorCode) {
            scanning = false;
            notifyListener();
        }
    };

    @SuppressLint("MissingPermission")
    private void merge(ScanResult result) {
        BluetoothDevice device = result.getDevice();
        if (device == null) return;
        String address = device.getAddress();
        String name = null;
        try {
            name = device.getName();
        } catch (SecurityException ignored) {
        }
        if (name == null || name.isEmpty()) {
            ScanRecord record = result.getScanRecord();
            if (record != null) name = record.getDeviceName();
        }
        Hit existing = hits.get(address);
        if (existing == null) {
            existing = new Hit(address, name, result.getRssi());
            hits.put(address, existing);
        } else {
            existing.rssi = result.getRssi();
            if (name != null && !name.isEmpty()) existing.name = name;
            existing.seenAt = System.currentTimeMillis();
        }
        existing.antLikely = looksLikeAnt(existing.name);
        notifyListener();
    }

    /** ANT boards advertise as ANT@, ANT-BMS, ANT24S and friends. */
    public static boolean looksLikeAnt(String name) {
        if (name == null) return false;
        String lower = name.trim().toLowerCase(Locale.ROOT);
        return lower.contains("ant@") || lower.startsWith("ant") || lower.contains("ant-") || lower.contains("antbms");
    }
}
