package com.toolbox.antbms;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Everything the push side remembers: where the webhook is, how often to report and whether the
 * background reporter is armed. Kept in one small object so the UI, the timer and the foreground
 * service all read the same values.
 */
public final class PushSettings {

    /** Report intervals the picker offers, in seconds. 120 and 600 are the two the panel is for. */
    public static final int[] INTERVALS = {10, 30, 60, 120, 300, 600};

    private static final String PREFS = "antbms_push";
    private static final String KEY_URL = "webhook";
    private static final String KEY_INTERVAL = "interval";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_INVERT = "invert";
    private static final String KEY_SOAK = "soak";
    private static final String KEY_DEVICE = "device";

    public String webhook = "";
    public int intervalSeconds = 120;
    public boolean enabled = false;
    /** Mirrors the on-screen direction toggle so the service renders the same sign. */
    public boolean invertCurrent = false;
    /** Whether the soak panel is recording, independent of whether pushes are armed. */
    public boolean soakOn = false;
    /** MAC of the last board the user connected to, so the service can re-bind without the screen. */
    public String deviceAddress = "";

    private final SharedPreferences prefs;

    public PushSettings(Context context) {
        prefs = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        reload();
    }

    /** Re-reads the stored values; the service and the activity are separate instances. */
    public void reload() {
        webhook = prefs.getString(KEY_URL, "");
        intervalSeconds = prefs.getInt(KEY_INTERVAL, 120);
        enabled = prefs.getBoolean(KEY_ENABLED, false);
        invertCurrent = prefs.getBoolean(KEY_INVERT, false);
        soakOn = prefs.getBoolean(KEY_SOAK, false);
        deviceAddress = prefs.getString(KEY_DEVICE, "");
    }

    public void save() {
        prefs.edit()
                .putString(KEY_URL, webhook)
                .putInt(KEY_INTERVAL, intervalSeconds)
                .putBoolean(KEY_ENABLED, enabled)
                .putBoolean(KEY_INVERT, invertCurrent)
                .putBoolean(KEY_SOAK, soakOn)
                .putString(KEY_DEVICE, deviceAddress == null ? "" : deviceAddress)
                .apply();
    }

    /** 校验完整 Webhook URL 或纯机器人 Key，保持与 WeComBot 提取逻辑完全一致。 */
    public boolean ready() {
        return WeComBot.looksLikeKey(WeComBot.extractKey(webhook));
    }

    /** 是否已绑定过真实保护板的蓝牙 MAC 地址。 */
    public boolean hasDevice() {
        return deviceAddress != null && !deviceAddress.trim().isEmpty();
    }

    /** 提取当前配置对应的标准化机器人 Key，用于识别用户是否更换了 Webhook。 */
    public String webhookKey() {
        return WeComBot.extractKey(webhook);
    }

    /** Notified whenever the service rewrites the stored values, so the screen can refresh. */
    public static String actionChanged() {
        return "com.toolbox.antbms.SETTINGS_CHANGED";
    }

    /** "2 分钟" / "10 分钟" / "30 秒" — the interval written the way it is spoken. */
    public static String describe(int seconds) {
        if (seconds % 60 == 0) return (seconds / 60) + " 分钟";
        return seconds + " 秒";
    }
}
