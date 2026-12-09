package com.toolbox.antbms;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * The markdown a 企业微信群机器人 renders. Kept free of Android types so it can be exercised on a
 * plain JVM — the card is the part users actually read, so it gets tested separately from the socket.
 */
public final class PushCard {

    public static String markdown(BmsReading r, boolean inverted, String source) {
        return markdown(r, inverted, source, new Date(), 0L, 0L);
    }

    public static String markdown(BmsReading r, boolean inverted, String source, Date when) {
        return markdown(r, inverted, source, when, 0L, 0L);
    }

    /**
     * 生成企业微信 Markdown 消息卡片。
     *
     * @param seq       递增推送序号（>0 时展示，避免企微重复文本风控并方便核对连续性）
     * @param dataAgeMs 读数距今毫秒数（>30s 时提示数据为最近缓存，蓝牙正在重连）
     */
    public static String markdown(BmsReading r, boolean inverted, String source,
                                  Date when, long seq, long dataAgeMs) {
        if (r == null) {
            return "**蚂蚁BMS**\n> 还没有读到数据，请先在手机上连接保护板。";
        }
        int state = r.state(inverted);
        String headline;
        String color;
        switch (state) {
            case BmsReading.STATE_CHARGING:
                headline = "🔋 充电中";
                color = "info";
                break;
            case BmsReading.STATE_DISCHARGING:
                headline = "⚡ 放电中";
                color = "warning";
                break;
            case BmsReading.STATE_IDLE:
                headline = "🛑 静置";
                color = "comment";
                break;
            default:
                headline = "❔ 未知";
                color = "comment";
                break;
        }
        float amps = r.currentA(inverted);
        float power = r.volts * amps;
        StringBuilder sb = new StringBuilder();
        sb.append("## ").append(headline);
        if (seq > 0) {
            sb.append(" #").append(seq);
        }
        sb.append('\n');
        sb.append("> 来源：").append(source == null ? "未知" : source).append("　时间：")
                .append(new SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT).format(when)).append('\n');
        if (dataAgeMs > 30_000L) {
            sb.append(String.format(Locale.ROOT,
                    "> ⚠ 数据采集于 **%d 秒前**（蓝牙重连中，暂报最近有效读数）\n", dataAgeMs / 1000L));
        }
        sb.append(String.format(Locale.ROOT,
                "> 总电压 **%.2f V**　电流 **%+.1f A**　功率 **%+.0f W**\n", r.volts, amps, power));
        sb.append(String.format(Locale.ROOT,
                "> 电量 **%d%%**　剩余 **%.1f / %.1f Ah**\n", r.soc, r.remainingAh, r.capacityAh));
        sb.append(String.format(Locale.ROOT,
                "> 压差 **%d mV**　最高 %d mV　最低 %d mV\n", r.diffMv, r.maxCellMv, r.minCellMv));
        int tempDeci = r.maxTempDeci();
        sb.append(String.format(Locale.ROOT,
                "> 温度 **%.1f℃**　循环 **%d**　串数 **%d**\n",
                tempDeci == Integer.MIN_VALUE ? 0f : tempDeci / 10f, r.cycles, r.cellCount));
        sb.append("> MOS：").append(r.chargeMosOn() ? "充 ✅" : "充 ❌")
                .append("　").append(r.dischargeMosOn() ? "放 ✅" : "放 ❌").append('\n');
        if (state == BmsReading.STATE_CHARGING) {
            float need = Math.max(0f, r.capacityAh - r.remainingAh);
            float rate = Math.abs(amps) * 0.92f;
            if (rate > 0.2f) {
                int minutes = Math.round(need / rate * 60f);
                sb.append(String.format(Locale.ROOT, "> 预计 **%d 小时 %d 分** 充满\n",
                        minutes / 60, minutes % 60));
            }
        }
        sb.append("\n<font color=\"").append(color).append("\">蚂蚁保护板 · ANT BMS</font>");
        return sb.toString();
    }

    private PushCard() {
    }
}
