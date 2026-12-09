package com.toolbox.antbms;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;
import java.util.Locale;

/**
 * Single-screen monitor for ANT protection boards: scan, bind, poll and read.
 * The charging state is the headline of the screen, not a footnote.
 */
public final class MainActivity extends Activity {

    private static final int REQ_PERMISSIONS = 1001;

    private static final int C_BG = 0xFF0A1018;
    private static final int C_CARD = 0xFF131C2E;
    private static final int C_STROKE = 0xFF1F2C45;
    private static final int C_TEXT = 0xFFE8EEF7;
    private static final int C_TEXT2 = 0xFF9FB0C7;
    private static final int C_MUTED = 0xFF66788F;
    private static final int C_ACCENT = 0xFF22D3EE;
    private static final int C_CHARGE = 0xFF34D399;
    private static final int C_DISCHARGE = 0xFFFBBF24;
    private static final int C_IDLE = 0xFF7C8DA6;
    private static final int C_BAD = 0xFFF87171;

    private final Handler main = new Handler(Looper.getMainLooper());

    private BleScanner scanner;
    private BmsService service;
    private DemoSource demo;

    private TextView statusPill;
    private TextView stateText;
    private TextView stateDetail;
    private TextView voltsText;
    private TextView ampsText;
    private TextView powerText;
    private TextView socText;
    private TextView socSubText;
    private LinearLayout heroCard;
    private LinearLayout deviceList;
    private TextView deviceEmpty;
    private LinearLayout cellList;
    private TextView cellSummary;
    private TextView rowCells, rowMaxMin, rowDiff, rowTemps, rowMos, rowCap, rowCycles, rowFrames, rowAge;
    private TextView logView;
    private TextView directionButton;
    private Button scanButton, demoButton;

    private boolean invertCurrent;
    private boolean onlyAnt = true;
    private BmsReading last;
    private long lastUiAt;
    private final StringBuilder logBuffer = new StringBuilder();
    private PowerManager.WakeLock wakeLock;
    private TextView batteryOptHint;
    private TextView scaleButton;
    private TextView allToggle;

    private PushSettings push;
    private SoakLog soak;
    private WeComBot bot;
    private TextView soakHeadline;
    private TextView soakBody;
    private EditText webhookInput;
    private TextView intervalButton;
    private TextView pushStatus;
    private Button pushTestButton;
    private Button pushToggleButton;
    private float fontScale = 1.0f;
    private final java.util.List<TextView> scaleTargets = new java.util.ArrayList<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Window w = getWindow();
        w.setStatusBarColor(C_BG);
        w.setNavigationBarColor(C_BG);
        // realme UI draws its own bar over the app; ask for the app to be laid out below it.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            w.setDecorFitsSystemWindows(true);
        } else {
            w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }
        w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        scanner = new BleScanner(this);
        service = new BmsService(this);
        demo = new DemoSource();
        push = new PushSettings(this);
        invertCurrent = push.invertCurrent;
        bot = new WeComBot();
        buildUi();
        wireListeners();
        setUpScheduler();
        requestPermissionsIfNeeded();
        refreshAgeTick();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Only held while the screen is on: the panel is meant to be watched, not run in the background.
        if (wakeLock == null) {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "antbms:screen");
                wakeLock.setReferenceCounted(false);
            }
        }
        if (wakeLock != null && !wakeLock.isHeld()) {
            try {
                wakeLock.acquire(60 * 60 * 1000L);
            } catch (RuntimeException ignored) {
            }
        }
        refreshBatteryHint();
        if (push != null) push.reload();
        refreshPushStatus();
        refreshSoakPanel();
        startSoakTick();
    }

    /** The service writes to disk while this screen is open; poll the panel once a second. */
    private void startSoakTick() {
        main.removeCallbacks(soakTick);
        main.postDelayed(soakTick, 1500L);
    }

    private final Runnable soakTick = new Runnable() {
        @Override
        public void run() {
            if (isFinishing()) return;
            if (payingAttention()) {
                push.reload();
                refreshSoakPanel();
                refreshPushStatus();
            }
            main.postDelayed(this, 3000L);
        }
    };

    private boolean payingAttention() {
        return !isFinishing() && !isDestroyed();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (RuntimeException ignored) {
            }
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        main.removeCallbacksAndMessages(null);
        if (scanner != null) scanner.stop();
        if (service != null) service.disconnect();
        if (demo != null) demo.stop();
        if (bot != null) bot.shutdown();
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (RuntimeException ignored) {
            }
        }
    }

    // ---------------------------------------------------------------- layout

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(C_BG);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(14), dp(16), dp(28));
        scroll.addView(root, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(header());
        root.addView(hero());
        root.addView(actionRow());
        root.addView(section("附近设备", deviceCard()));
        root.addView(section("电芯电压", cellCard()));
        root.addView(section("电池信息", detailCard()));
        root.addView(section("企业微信推送", pushCard()));
        root.addView(section("长时间运行记录", soakCard()));
        root.addView(section("通信日志", logCard()));

        batteryOptHint = new TextView(this);
        batteryOptHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        batteryOptHint.setTextColor(C_DISCHARGE);
        batteryOptHint.setPadding(dp(12), dp(10), dp(12), dp(10));
        batteryOptHint.setBackgroundResource(R.drawable.card);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = dp(14);
        batteryOptHint.setLayoutParams(hlp);
        batteryOptHint.setOnClickListener(v -> openBatterySettings());
        root.addView(batteryOptHint);

        TextView footer = new TextView(this);
        footer.setText("蚂蚁保护板 · 7E A1 协议 · 只读轮询，不写任何设置");
        footer.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        footer.setTextColor(C_MUTED);
        footer.setGravity(Gravity.CENTER);
        footer.setPadding(0, dp(18), 0, 0);
        root.addView(footer);

        setContentView(scroll);
    }

    private View header() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(0, 0, 0, dp(12));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView title = new TextView(this);
        title.setText("蚂蚁BMS");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(C_TEXT);
        title.setOnLongClickListener(v -> {
            runSelfTest();
            return true;
        });
        titles.addView(title);

        TextView sub = new TextView(this);
        sub.setText("ANT BMS · BLE 实时监视");
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        sub.setTextColor(C_MUTED);
        titles.addView(sub);

        bar.addView(titles);

        statusPill = new TextView(this);
        statusPill.setText("未连接");
        statusPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        statusPill.setTextColor(C_TEXT2);
        statusPill.setTypeface(Typeface.DEFAULT_BOLD);
        statusPill.setPadding(dp(12), dp(6), dp(12), dp(6));
        statusPill.setBackgroundResource(R.drawable.pill_idle);
        bar.addView(statusPill);
        return bar;
    }

    private View hero() {
        heroCard = card();

        LinearLayout stateRow = new LinearLayout(this);
        stateRow.setOrientation(LinearLayout.HORIZONTAL);
        stateRow.setGravity(Gravity.CENTER_VERTICAL);

        stateText = new TextView(this);
        stateText.setText("待机");
        stateText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 34);
        stateText.setTypeface(Typeface.DEFAULT_BOLD);
        stateText.setTextColor(C_IDLE);
        stateText.setIncludeFontPadding(false);
        tracked(stateText, 34f);
        stateRow.addView(stateText);

        stateDetail = new TextView(this);
        stateDetail.setText("");
        stateDetail.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        stateDetail.setTextColor(C_TEXT2);
        stateDetail.setPadding(dp(10), 0, 0, dp(2));
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stateRow.addView(stateDetail, dlp);

        heroCard.addView(stateRow);

        TextView voltLabel = new TextView(this);
        voltLabel.setText("总电压");
        voltLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        voltLabel.setTextColor(C_MUTED);
        voltLabel.setPadding(0, dp(10), 0, 0);
        heroCard.addView(voltLabel);

        LinearLayout voltRow = new LinearLayout(this);
        voltRow.setOrientation(LinearLayout.HORIZONTAL);
        voltRow.setGravity(Gravity.BOTTOM);
        voltsText = bigNumber("--.-", 40, C_TEXT);
        voltRow.addView(voltsText);
        voltRow.addView(unit("V"));
        heroCard.addView(voltRow);

        LinearLayout tri = new LinearLayout(this);
        tri.setOrientation(LinearLayout.HORIZONTAL);
        tri.setPadding(0, dp(14), 0, 0);

        LinearLayout ampsBox = metric("电流", "±0.0", "A");
        ampsText = valueOf(ampsBox);
        tri.addView(ampsBox, weighted());

        LinearLayout powerBox = metric("功率", "±0", "W");
        powerText = valueOf(powerBox);
        tri.addView(powerBox, weighted());

        LinearLayout socBox = metric("电量", "--", "%");
        socText = valueOf(socBox);
        tri.addView(socBox, weighted());

        heroCard.addView(tri);

        socSubText = new TextView(this);
        socSubText.setText("");
        socSubText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        socSubText.setTextColor(C_MUTED);
        socSubText.setPadding(0, dp(10), 0, 0);
        heroCard.addView(socSubText);

        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        tools.setPadding(0, dp(12), 0, 0);

        directionButton = new TextView(this);
        directionButton.setText("电流方向：标准");
        directionButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        directionButton.setTextColor(C_TEXT2);
        directionButton.setPadding(dp(10), dp(6), dp(10), dp(6));
        directionButton.setBackgroundResource(R.drawable.btn_ghost);
        directionButton.setClickable(true);
        directionButton.setOnClickListener(v -> toggleCurrentDirection());
        tools.addView(directionButton);

        scaleButton = new TextView(this);
        scaleButton.setText("字号：100%");
        scaleButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        scaleButton.setTextColor(C_TEXT2);
        scaleButton.setPadding(dp(10), dp(6), dp(10), dp(6));
        scaleButton.setBackgroundResource(R.drawable.btn_ghost);
        scaleButton.setClickable(true);
        scaleButton.setOnClickListener(v -> cycleFontScale());
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.leftMargin = dp(8);
        tools.addView(scaleButton, slp);

        heroCard.addView(tools);

        return heroCard;
    }

    private View actionRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(14), 0, dp(4));

        scanButton = new Button(this);
        scanButton.setText("扫描设备");
        scanButton.setAllCaps(false);
        scanButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        scanButton.setTextColor(0xFF06131B);
        scanButton.setTypeface(Typeface.DEFAULT_BOLD);
        scanButton.setBackgroundResource(R.drawable.btn_primary);
        scanButton.setStateListAnimator(null);
        row.addView(scanButton, weighted(1f, 46));

        demoButton = new Button(this);
        demoButton.setText("模拟数据");
        demoButton.setAllCaps(false);
        demoButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        demoButton.setTextColor(C_TEXT);
        demoButton.setBackgroundResource(R.drawable.btn_ghost);
        demoButton.setStateListAnimator(null);
        LinearLayout.LayoutParams dlp = weighted(1f, 46);
        dlp.leftMargin = dp(10);
        row.addView(demoButton, dlp);
        return row;
    }

    private View deviceCard() {
        LinearLayout box = card();

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        allToggle = new TextView(this);
        allToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        allToggle.setTextColor(C_ACCENT);
        allToggle.setPadding(0, dp(2), 0, dp(6));
        allToggle.setClickable(true);
        allToggle.setOnClickListener(v -> {
            onlyAnt = !onlyAnt;
            renderDevices(scanner.hits(), scanner.scanning());
        });
        topRow.addView(allToggle);
        box.addView(topRow);

        deviceEmpty = new TextView(this);
        deviceEmpty.setText("点「扫描设备」搜索附近的蚂蚁保护板\nBLE 名称通常含 ANT，服务 FFE0");
        deviceEmpty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        deviceEmpty.setTextColor(C_MUTED);
        deviceEmpty.setPadding(0, dp(8), 0, dp(4));
        box.addView(deviceEmpty);

        deviceList = new LinearLayout(this);
        deviceList.setOrientation(LinearLayout.VERTICAL);
        box.addView(deviceList);
        return box;
    }

    private View cellCard() {
        LinearLayout box = card();
        cellSummary = new TextView(this);
        cellSummary.setText("最高 -- mV · 最低 -- mV · 压差 -- mV");
        cellSummary.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        cellSummary.setTextColor(C_TEXT2);
        cellSummary.setPadding(0, dp(6), 0, dp(8));
        box.addView(cellSummary);

        HorizontalScrollView hscroll = new HorizontalScrollView(this);
        hscroll.setHorizontalScrollBarEnabled(false);
        cellList = new LinearLayout(this);
        cellList.setOrientation(LinearLayout.HORIZONTAL);
        hscroll.addView(cellList);
        box.addView(hscroll);
        return box;
    }

    private View detailCard() {
        LinearLayout box = card();
        rowCells = row(box, "串数");
        rowMaxMin = row(box, "最高 / 最低");
        rowDiff = row(box, "压差");
        rowTemps = row(box, "温度");
        rowMos = row(box, "MOS");
        rowCap = row(box, "容量");
        rowCycles = row(box, "循环");
        rowFrames = row(box, "帧统计");
        rowAge = row(box, "数据年龄");
        return box;
    }

    private View logCard() {
        LinearLayout box = card();
        logView = new TextView(this);
        logView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextColor(C_TEXT2);
        logView.setText("等待数据…");
        logView.setPadding(0, dp(6), 0, 0);
        box.addView(logView);
        return box;
    }

    // ---------------------------------------------------------------- helpers

    private LinearLayout section(String title, View content) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(0, dp(16), 0, 0);

        TextView label = new TextView(this);
        label.setText(title.toUpperCase(Locale.ROOT));
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        label.setLetterSpacing(0.12f);
        label.setTextColor(C_MUTED);
        label.setPadding(dp(4), 0, 0, dp(6));
        wrap.addView(label);
        wrap.addView(content);
        return wrap;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackgroundResource(R.drawable.card);
        c.setPadding(dp(16), dp(14), dp(16), dp(14));
        return c;
    }

    private TextView bigNumber(String text, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        t.setTag(R.id.tag_base_sp, (float) sp);
        scaleTargets.add(t);
        return t;
    }

    private TextView tracked(TextView t, float baseSp) {
        t.setTag(R.id.tag_base_sp, baseSp);
        scaleTargets.add(t);
        return t;
    }

    private TextView unit(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        t.setTextColor(C_MUTED);
        t.setPadding(dp(6), 0, 0, dp(4));
        return t;
    }

    private LinearLayout metric(String label, String value, String unit) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        TextView l = new TextView(this);
        l.setText(label);
        l.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        l.setTextColor(C_MUTED);
        box.addView(l);

        LinearLayout line = new LinearLayout(this);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.BOTTOM);
        TextView v = bigNumber(value, 20, C_TEXT);
        line.addView(v);
        TextView u = unit(unit);
        u.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        line.addView(u);
        box.addView(line);
        return box;
    }

    /** The number view inside a metric block: the block is [label, row], the row is [value, unit]. */
    private TextView valueOf(LinearLayout block) {
        LinearLayout line = (LinearLayout) block.getChildAt(1);
        return (TextView) line.getChildAt(0);
    }

    private LinearLayout.LayoutParams weighted() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    private LinearLayout.LayoutParams weighted(float weight, int heightDp) {
        return new LinearLayout.LayoutParams(0, dp(heightDp), weight);
    }

    private TextView row(LinearLayout parent, String key) {
        LinearLayout line = new LinearLayout(this);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setPadding(0, dp(6), 0, dp(6));

        TextView k = new TextView(this);
        k.setText(key);
        k.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        k.setTextColor(C_TEXT2);
        k.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        line.addView(k);

        TextView v = new TextView(this);
        v.setText("--");
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setTextColor(C_TEXT);
        line.addView(v);

        parent.addView(line);
        return v;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }

    // ---------------------------------------------------------------- wiring

    private void wireListeners() {
        scanButton.setOnClickListener(v -> {
            if (scanner.scanning()) {
                scanner.stop();
                return;
            }
            if (demo.running()) stopDemo();
            String problem = scanner.start();
            if (problem != null) toast(problem);
        });

        demoButton.setOnClickListener(v -> {
            if (demo.running()) {
                stopDemo();
            } else {
                startDemo();
            }
        });

        scanner.setListener((hits, scanning) -> runOnUiThread(() -> renderDevices(hits, scanning)));

        service.setListener(new BmsService.Listener() {
            @Override
            public void onStatus(String text, boolean connected) {
                runOnUiThread(() -> {
                    statusPill.setText(text);
                    statusPill.setBackgroundResource(connected
                            ? R.drawable.pill_ok : R.drawable.pill_idle);
                    statusPill.setTextColor(connected ? C_CHARGE : C_TEXT2);
                });
            }

            @Override
            public void onReading(BmsReading reading) {
                runOnUiThread(() -> applyReading(reading, false));
            }

            @Override
            public void onLog(String line) {
                runOnUiThread(() -> appendLog(line));
            }
        });

        demo.setListener(reading -> runOnUiThread(() -> applyReading(reading, true)));
    }

    private void startDemo() {
        service.disconnect();
        scanner.stop();
        demo.start();
        demoButton.setText("停止模拟");
        demoButton.setTextColor(C_ACCENT);
        statusPill.setText("模拟中");
        statusPill.setBackgroundResource(R.drawable.pill_warn);
        statusPill.setTextColor(C_DISCHARGE);
        appendLog("开始模拟：使用真实帧格式，1 秒一帧");
    }

    private void stopDemo() {
        demo.stop();
        demoButton.setText("模拟数据");
        demoButton.setTextColor(C_TEXT);
        statusPill.setText("未连接");
        statusPill.setBackgroundResource(R.drawable.pill_idle);
        statusPill.setTextColor(C_TEXT2);
        setHeroIdle();
        appendLog("停止模拟");
    }

    private void applyReading(BmsReading r, boolean fromDemo) {
        last = r;
        lastUiAt = SystemClock.elapsedRealtime();

        voltsText.setText(String.format(Locale.ROOT, "%.2f", r.volts));
        float amps = r.currentA(invertCurrent);
        ampsText.setText(String.format(Locale.ROOT, "%+.1f", amps));
        float power = r.volts * amps;
        powerText.setText(String.format(Locale.ROOT, "%+.0f", power));
        socText.setText(String.valueOf(r.soc));

        int state = r.state(invertCurrent);
        switch (state) {
            case BmsReading.STATE_CHARGING:
                stateText.setText("充电中");
                stateText.setTextColor(C_CHARGE);
                heroCard.setBackgroundResource(R.drawable.card_charge);
                stateDetail.setText(String.format(Locale.ROOT, "电流 %.1f A 进入电池", Math.abs(amps)));
                break;
            case BmsReading.STATE_DISCHARGING:
                stateText.setText("放电中");
                stateText.setTextColor(C_DISCHARGE);
                heroCard.setBackgroundResource(R.drawable.card_discharge);
                stateDetail.setText(String.format(Locale.ROOT, "电流 %.1f A 输出", Math.abs(amps)));
                break;
            case BmsReading.STATE_IDLE:
                stateText.setText("静置");
                stateText.setTextColor(C_IDLE);
                heroCard.setBackgroundResource(R.drawable.card);
                stateDetail.setText("电流接近 0");
                break;
            default:
                setHeroIdle();
                break;
        }

        StringBuilder sub = new StringBuilder();
        sub.append(String.format(Locale.ROOT, "剩余 %.1f Ah / %.1f Ah", r.remainingAh, r.capacityAh));
        if (r.chargeMosOn() || r.dischargeMosOn()) {
            sub.append(" · MOS ");
            sub.append(r.chargeMosOn() ? "充" : "");
            sub.append(r.dischargeMosOn() ? "放" : "");
        }
        if (state == BmsReading.STATE_CHARGING && amps < -0.5f) {
            float need = Math.max(0f, r.capacityAh - r.remainingAh);
            float rate = Math.abs(amps) * 0.92f;
            if (rate > 0.2f) {
                int minutes = Math.round(need / rate * 60f);
                sub.append(String.format(Locale.ROOT, " · 约 %d 小时 %d 分充满", minutes / 60, minutes % 60));
            }
        }
        socSubText.setText(sub.toString());

        cellSummary.setText(String.format(Locale.ROOT,
                "最高 %d mV · 最低 %d mV · 压差 %d mV · 均压 %d mV",
                r.maxCellMv, r.minCellMv, r.diffMv, r.avgCellMv));
        renderCells(r);

        rowCells.setText(String.valueOf(r.cellCount));
        rowMaxMin.setText(r.maxCellMv + " / " + r.minCellMv + " mV");
        rowDiff.setText(r.diffMv + " mV");
        rowDiff.setTextColor(r.diffMv > 60 ? C_BAD : (r.diffMv > 30 ? C_DISCHARGE : C_CHARGE));

        StringBuilder temps = new StringBuilder();
        for (int i = 0; i < r.temps.length; i++) {
            if (i > 0) temps.append("  ");
            temps.append(String.format(Locale.ROOT, "%.1f℃", r.temps[i] / 10f));
        }
        rowTemps.setText(temps.length() == 0 ? "--" : temps.toString());

        String mos = (r.chargeMosOn() ? "充电 MOS 通" : "充电 MOS 断")
                + " · " + (r.dischargeMosOn() ? "放电 MOS 通" : "放电 MOS 断");
        rowMos.setText(mos);
        rowMos.setTextColor(r.chargeMosOn() && r.dischargeMosOn() ? C_TEXT : C_BAD);

        rowCap.setText(String.format(Locale.ROOT, "%.1f / %.1f Ah", r.remainingAh, r.capacityAh));
        rowCycles.setText(String.valueOf(r.cycles));
        rowFrames.setText(service.parser().goodFrames() + " 好 / " + service.parser().badFrames() + " 坏"
                + (fromDemo ? "（模拟）" : ""));
    }

    private void renderCells(BmsReading r) {
        cellList.removeAllViews();
        int max = Math.max(r.maxCellMv, 1);
        int min = r.minCellMv;
        for (int i = 0; i < r.cellMv.length; i++) {
            int mv = r.cellMv[i];
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setGravity(Gravity.CENTER_HORIZONTAL);
            col.setPadding(dp(5), 0, dp(5), 0);

            TextView v = new TextView(this);
            v.setText(String.valueOf(mv));
            v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9);
            v.setTextColor(mv <= min ? C_DISCHARGE : C_TEXT2);
            col.addView(v);

            ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            bar.setMax(1000);
            bar.setProgress(Math.round((mv - 2500) / 1000f * 1000f));
            bar.setProgressDrawable(getResources().getDrawable(R.drawable.cell_bar, getTheme()));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(14), dp(58));
            blp.topMargin = dp(3);
            blp.bottomMargin = dp(4);
            col.addView(bar, blp);

            TextView idx = new TextView(this);
            idx.setText(String.valueOf(i + 1));
            idx.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8);
            idx.setTextColor(C_MUTED);
            col.addView(idx);

            cellList.addView(col);
        }
    }

    private void runSelfTest() {
        appendLog("———— 协议自检 ————");
        String[] lines = SelfTest.run().split("\n");
        for (String line : lines) {
            if (line.isEmpty()) continue;
            appendLog(line);
        }
        appendLog("———— 自检结束 ————");
    }

    /** Flips the current sign for boards whose firmware reports it the other way round. */
    private void toggleCurrentDirection() {
        invertCurrent = !invertCurrent;
        directionButton.setText(invertCurrent ? "电流方向：反向" : "电流方向：标准");
        directionButton.setTextColor(invertCurrent ? C_DISCHARGE : C_TEXT2);
        push.invertCurrent = invertCurrent;
        push.save();
        appendLog("电流方向切换为 " + (invertCurrent ? "反向（正=充电）" : "标准（负=充电）"));
        if (last != null) applyReading(last, demo.running());
    }

    // ---------------------------------------------------------------- 企业微信推送

    private View pushCard() {
        LinearLayout box = card();

        TextView hint = new TextView(this);
        hint.setText("把充电状态发到企业微信群。密钥在群设置 → 群机器人 → 添加机器人里取。");
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        hint.setTextColor(C_MUTED);
        hint.setPadding(0, dp(2), 0, dp(8));
        box.addView(hint);

        webhookInput = new EditText(this);
        webhookInput.setHint("粘贴 webhook 地址或 key");
        webhookInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        webhookInput.setTextColor(C_TEXT);
        webhookInput.setHintTextColor(C_MUTED);
        webhookInput.setBackgroundResource(R.drawable.input_box);
        webhookInput.setPadding(dp(10), dp(8), dp(10), dp(8));
        webhookInput.setSingleLine(true);
        webhookInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        webhookInput.setText(push.webhook);
        webhookInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                push.webhook = s.toString().trim();
                push.save();
                refreshPushStatus();
            }
        });
        box.addView(webhookInput);

        LinearLayout intervalRow = new LinearLayout(this);
        intervalRow.setOrientation(LinearLayout.HORIZONTAL);
        intervalRow.setGravity(Gravity.CENTER_VERTICAL);
        intervalRow.setPadding(0, dp(12), 0, dp(4));

        TextView intervalLabel = new TextView(this);
        intervalLabel.setText("推送间隔");
        intervalLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        intervalLabel.setTextColor(C_TEXT2);
        intervalLabel.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        intervalRow.addView(intervalLabel);

        intervalButton = new TextView(this);
        intervalButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        intervalButton.setTypeface(Typeface.DEFAULT_BOLD);
        intervalButton.setTextColor(C_ACCENT);
        intervalButton.setPadding(dp(12), dp(8), dp(12), dp(8));
        intervalButton.setBackgroundResource(R.drawable.btn_ghost);
        intervalButton.setClickable(true);
        intervalButton.setOnClickListener(v -> showIntervalPicker());
        intervalRow.addView(intervalButton);
        box.addView(intervalRow);

        TextView intervalHint = new TextView(this);
        intervalHint.setText("可选 10 秒 / 30 秒 / 1 分钟 / 2 分钟 / 5 分钟 / 10 分钟");
        intervalHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        intervalHint.setTextColor(C_MUTED);
        intervalHint.setPadding(0, 0, 0, dp(12));
        box.addView(intervalHint);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);

        pushTestButton = new Button(this);
        pushTestButton.setText("测试发送");
        pushTestButton.setAllCaps(false);
        pushTestButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        pushTestButton.setTextColor(0xFF06131B);
        pushTestButton.setTypeface(Typeface.DEFAULT_BOLD);
        pushTestButton.setBackgroundResource(R.drawable.btn_primary);
        pushTestButton.setStateListAnimator(null);
        pushTestButton.setOnClickListener(v -> testSend());
        buttons.addView(pushTestButton, weighted(1f, 42));

        pushToggleButton = new Button(this);
        pushToggleButton.setText("开始定时");
        pushToggleButton.setAllCaps(false);
        pushToggleButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        pushToggleButton.setTextColor(C_TEXT);
        pushToggleButton.setBackgroundResource(R.drawable.btn_ghost);
        pushToggleButton.setStateListAnimator(null);
        pushToggleButton.setOnClickListener(v -> toggleSchedule());
        LinearLayout.LayoutParams tlp = weighted(1f, 42);
        tlp.leftMargin = dp(10);
        buttons.addView(pushToggleButton, tlp);
        box.addView(buttons);

        pushStatus = new TextView(this);
        pushStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        pushStatus.setTextColor(C_TEXT2);
        pushStatus.setPadding(0, dp(10), 0, 0);
        box.addView(pushStatus);

        return box;
    }

    private void showIntervalPicker() {
        String[] labels = new String[PushSettings.INTERVALS.length];
        int checked = 0;
        for (int i = 0; i < PushSettings.INTERVALS.length; i++) {
            labels[i] = PushSettings.describe(PushSettings.INTERVALS[i]);
            if (PushSettings.INTERVALS[i] == push.intervalSeconds) checked = i;
        }
        // 2 分钟 and 10 分钟 are the two the panel is really for; keep them at the top of the list.
        new AlertDialog.Builder(this)
                .setTitle("推送间隔")
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    push.intervalSeconds = PushSettings.INTERVALS[which];
                    push.save();
                    if (push.enabled) {
                        // Re-sending ACTION_START is enough: the service reloads the settings and
                        // re-arms the same PendingIntent with the new period. Stopping it first
                        // would race with stopSelf and could leave the chain cancelled.
                        BmsForegroundService.start(MainActivity.this);
                        appendLog("推送间隔改为 " + PushSettings.describe(push.intervalSeconds));
                    }
                    refreshPushStatus();
                    dialog.dismiss();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void testSend() {
        if (!push.ready()) {
            toast("请先填写有效的企业微信机器人 webhook 地址或 36 位 key");
            return;
        }
        BmsReading sample = last != null ? last : BmsForegroundService.liveReading();
        pushTestButton.setEnabled(false);
        pushTestButton.setText("发送中…");
        appendLog("→ 测试推送");
        long seqPreview = soak == null ? 0L : soak.nextSequencePreview();
        String markdown = PushCard.markdown(sample, invertCurrent,
                lastSourceLabel() + " · 测试", new java.util.Date(), seqPreview, 0L);
        long firedWall = System.currentTimeMillis();
        bot.send(push.webhook, markdown, (WeComBot.Result res) -> {
            pushTestButton.setEnabled(true);
            pushTestButton.setText("测试发送");
            appendLog((res.ok ? "✅ " : "❌ ") + "测试推送：" + res.detail);
            pushStatus.setText(res.ok ? "测试成功，已发到群里" : "测试失败：" + res.detail);
            pushStatus.setTextColor(res.ok ? C_CHARGE : C_BAD);
            if (soak != null) {
                SoakLog.Entry e = new SoakLog.Entry();
                e.scheduledWall = firedWall;
                e.firedWall = firedWall;
                e.gapMs = 0;
                e.driftMs = 0;
                e.uptimeMs = SystemClock.elapsedRealtime();
                e.ok = res.ok;
                e.reason = res.ok ? "手动测试" : (res.isRateLimited() ? "企微限流" : (res.isPermanent() ? "配置错误" : "手动测试失败"));
                e.detail = res.detail;
                // 间隔传 0：手动发送不参与漏触发判定，但照样计入累计次数
                soak.append(e, 0);
                refreshSoakPanel();
            }
        });
    }

    private void toggleSchedule() {
        if (push.enabled) {
            push.enabled = false;
            push.save();
            PushAlarms.cancel(this);
            BmsForegroundService.stop(this);
            appendLog("前台服务已停止，可手动重连设备");
            pushToggleButton.setText("开始定时");
            pushToggleButton.setTextColor(C_TEXT);
            statusPill.setText("未连接");
            statusPill.setBackgroundResource(R.drawable.pill_idle);
            statusPill.setTextColor(C_TEXT2);
            appendLog("停止定时推送，闹钟链已撤销");
        } else {
            if (!push.ready()) {
                toast("请先填写有效的企业微信机器人 webhook 地址或 36 位 key");
                return;
            }
            if (!push.hasDevice()) {
                toast("请先在「附近设备」扫描并连接一次真实保护板，后台定时才能自动采集");
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                requestPermissionsIfNeeded();
                toast("请先授予「附近的设备」蓝牙权限后再开启定时");
                return;
            }
            if (!ensureExactAlarmPermission()) return;

            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
                appendLog("⚠ 提示：尚未将电池设为「不受限制」，息屏久了可能被系统断网（可点底部黄色提示卡片设置）");
            }

            if (demo != null && demo.running()) {
                stopDemo();
            }
            push.enabled = true;
            push.invertCurrent = invertCurrent;
            push.save();
            // Hand the link over: 释放 Activity 侧连接后预留 650ms 让单连接保护板恢复广播，避免撞出 status=133
            boolean handedOver = false;
            if (service.connected() || service.connecting()) {
                service.disconnect();
                handedOver = true;
                appendLog("蓝牙链路平滑移交前台服务（650ms 广播恢复缓冲）");
            }
            BmsForegroundService.startWithHandoverDelay(this, handedOver ? 650L : 0L);
            pushToggleButton.setText("停止定时");
            pushToggleButton.setTextColor(C_DISCHARGE);
            appendLog("开始定时推送，每 " + PushSettings.describe(push.intervalSeconds) + " 一次（前台服务 + 精确闹钟）");
        }
        refreshPushStatus();
    }

    /** Android 12+ needs a separate toggle for exact alarms; send the user straight to it. */
    private boolean ensureExactAlarmPermission() {
        if (PushAlarms.exactAllowed(this)) return true;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                startActivity(new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                        Uri.parse("package:" + getPackageName())));
                toast("请开启「闹钟和提醒」权限后返回，再点击「开始定时」");
                return false;
            } catch (ActivityNotFoundException e) {
                try {
                    startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + getPackageName())));
                    toast("请在应用设置中开启「闹钟和提醒」权限");
                    return false;
                } catch (Throwable ignored) {
                    // 极端裁剪 ROM 无对应设置页时降级使用非精确闹钟放行，不卡死用户
                }
            }
        }
        return true;
    }

    private void refreshPushStatus() {
        if (pushStatus == null) return;
        if (intervalButton != null) {
            intervalButton.setText(PushSettings.describe(push.intervalSeconds));
        }
        if (pushToggleButton != null) {
            pushToggleButton.setText(push.enabled ? "停止定时" : "开始定时");
            pushToggleButton.setTextColor(push.enabled ? C_DISCHARGE : C_TEXT);
        }
        StringBuilder sb = new StringBuilder();
        if (!push.ready()) {
            sb.append("未配置有效 webhook 或 key");
            pushStatus.setTextColor(C_MUTED);
        } else if (push.enabled) {
            sb.append("定时中 · 每 ").append(PushSettings.describe(push.intervalSeconds)).append(" 一次");
            if (PushAlarms.exactAllowed(this)) sb.append(" · 持续运行中");
            pushStatus.setTextColor(C_CHARGE);
        } else {
            sb.append("已配置 · 定时未开启");
            if (!push.hasDevice()) sb.append("（尚未绑定保护板）");
            pushStatus.setTextColor(C_TEXT2);
        }
        if (!PushAlarms.exactAllowed(this)) {
            sb.append("　⚠ 精确闹钟未授权");
        }
        SoakLog.Stats st = soakStats();
        if (st != null && st.total > 0 && st.lastFiredWall > 0) {
            long ago = Math.max(0, (System.currentTimeMillis() - st.lastFiredWall) / 1000);
            sb.append("　上次 ").append(ago < 60 ? ago + " 秒前" : (ago / 60) + " 分钟前");
        }
        pushStatus.setText(sb.toString());
    }

    private String lastSourceLabel() {
        if (demo != null && demo.running()) return "模拟数据";
        if (service.connected()) return "蓝牙实时";
        if (BmsForegroundService.liveConnected()) return "后台实时";
        return "上次读数";
    }

    // ---------------------------------------------------------------- realme / colorOS battery policy

    /** realme UI freezes BLE sockets once the app leaves the foreground; this is the shortest path out. */
    private void openBatterySettings() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        boolean ignoring = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        if (ignoring) {
            appendLog("已允许后台运行，无需改动");
            toast("已在不受限制名单中");
            return;
        }
        String[] candidates = new String[]{
                "com.coloros.safecenter",
                "com.coloros.oppoguardelf",
                "com.oplus.battery",
                "com.oplus.safecenter",
                "com.oppo.safe"
        };
        for (String pkg : candidates) {
            Intent i = new Intent();
            i.setClassName(pkg, pkg + ".permission.startup.StartupAppListActivity");
            if (startQuietly(i)) return;
            Intent j = new Intent();
            j.setClassName(pkg, pkg + ".startupapp.StartupAppListActivity");
            if (startQuietly(j)) return;
        }
        Intent generic = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
        if (startQuietly(generic)) return;
        Intent detail = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        detail.setData(Uri.parse("package:" + getPackageName()));
        if (startQuietly(detail)) return;
        toast("请在系统设置里把本应用设为「不受限制」");
    }

    private boolean startQuietly(Intent intent) {
        try {
            startActivity(intent);
            appendLog("已打开系统电池设置");
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }

    private void refreshBatteryHint() {
        if (batteryOptHint == null) return;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        boolean ignoring = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        if (ignoring) {
            batteryOptHint.setVisibility(View.GONE);
        } else {
            batteryOptHint.setVisibility(View.VISIBLE);
            batteryOptHint.setText("真我 / colorOS 会把后台蓝牙断开。点这里把本应用设为「不受限制」，"
                    + "再到「应用管理 → 自启动」打开开关，长时间看电压更稳。");
        }
    }

    /** Cycles a whole-screen scale so the panel still reads from a handlebar mount. */
    private void cycleFontScale() {
        fontScale = fontScale >= 1.29f ? 1.0f : fontScale + 0.15f;
        for (TextView label : scaleTargets) {
            if (label == null || label.getTag(R.id.tag_base_sp) == null) continue;
            float base = (Float) label.getTag(R.id.tag_base_sp);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, base * fontScale);
        }
        scaleButton.setText(String.format(Locale.ROOT, "字号：%.0f%%", fontScale * 100));
        if (last != null) applyReading(last, demo != null && demo.running());
    }

    private void setUpScheduler() {
        // 与前台服务共享同一个进程级 SoakLog 单例，界面刷新、手动测试与清空实时同步无覆盖
        soak = BmsForegroundService.sharedSoak(this);
        if (push.enabled) {
            pushToggleButton.setText("停止定时");
            pushToggleButton.setTextColor(C_DISCHARGE);
            if (!BmsForegroundService.isRunning() && push.ready() && push.hasDevice()) {
                try {
                    BmsForegroundService.start(this);
                } catch (Throwable ignored) {
                }
            }
        }
        refreshSoakPanel();
        refreshPushStatus();
    }

    private SoakLog.Stats soakStats() {
        return soak == null ? null : soak.stats(push.intervalSeconds);
    }

    private void refreshSoakPanel() {
        if (soakBody == null) return;
        SoakLog.Stats s = soakStats();
        if (s == null || s.total == 0) {
            soakBody.setText("还没有记录。开启定时推送后，每一次触发都会记下「计划时间 / 实际时间 / 漂移」，"
                    + "锁屏几小时再回来看这一栏。");
            soakHeadline.setText("尚未开始");
            soakHeadline.setTextColor(C_MUTED);
            return;
        }
        boolean healthy = s.continuity() >= 95f;
        soakHeadline.setText(String.format(Locale.ROOT, "%s 次触发 · 连续率 %.0f%%",
                count(s.total), s.continuity()));
        soakHeadline.setTextColor(healthy ? C_CHARGE : (s.continuity() >= 80f ? C_DISCHARGE : C_BAD));

        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT, "成功率 %.0f%%（%s 成功 / %s 失败）\n",
                s.successRate(), count(s.ok), count(s.fail)));
        int winFailTotal = s.windowFailNoData + s.windowFailRateLimit
                + s.windowFailNetwork + s.windowFailConfig + s.windowFailOther;
        if (winFailTotal > 0) {
            sb.append(String.format(Locale.ROOT,
                    "近窗失败分布：无读数 %d · 网络 %d · 限流 %d · 配置 %d",
                    s.windowFailNoData, s.windowFailNetwork, s.windowFailRateLimit, s.windowFailConfig));
            if (s.windowFailOther > 0) {
                sb.append(" · 其他 ").append(s.windowFailOther);
            }
            sb.append('\n');
            if (s.lastFailSummary != null && !s.lastFailSummary.isEmpty()) {
                sb.append("最近异常：").append(s.lastFailSummary).append('\n');
            }
        }
        sb.append(String.format(Locale.ROOT, "覆盖时长 %s　重启 %d 次\n", duration(s.coveredMs), s.reboots));
        sb.append(String.format(Locale.ROOT, "间隔 最小 %.1fs / 最大 %.1fs\n", s.minGapMs / 1000f, s.maxGapMs / 1000f));
        sb.append(String.format(Locale.ROOT, "漂移 平均 %dms / 最大 %dms\n", s.avgDriftMs, s.maxDriftMs));
        sb.append(String.format(Locale.ROOT, "漏触发 %d 次（间隔 > %.1f 倍）\n", s.missed, 1.6f));
        if (s.trimmed) {
            // 明细只保留最近这些行，累计值不受影响——写清楚，免得被当成发送上限
            sb.append(String.format(Locale.ROOT, "明细保留最近 %d 条（已滚出 %s 条），累计不受影响",
                    s.windowSize, count(s.dropped)));
        } else {
            sb.append(String.format(Locale.ROOT, "明细保留全部 %d 条", s.windowSize));
        }
        soakBody.setText(sb.toString());
    }

    /** 1234 -> "1,234"，让五位数一眼能读。 */
    private static String count(int n) {
        return String.format(Locale.ROOT, "%,d", n);
    }

    private static String duration(long ms) {
        long sec = ms / 1000;
        if (sec < 60) return sec + " 秒";
        if (sec < 3600) return (sec / 60) + " 分 " + (sec % 60) + " 秒";
        return (sec / 3600) + " 小时 " + ((sec % 3600) / 60) + " 分";
    }

    private void exportSoakCsv() {
        SoakLog.Stats before = soakStats();
        if (before == null || before.total == 0) {
            toast("还没有可导出的记录");
            return;
        }
        String csv = soak.toCsv();
        java.io.File dir = new java.io.File(getExternalFilesDir(null), "soak");
        if (!dir.exists() && !dir.mkdirs()) {
            toast("无法创建导出目录");
            return;
        }
        String name = String.format(Locale.ROOT, "soak-%s.csv",
                new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new java.util.Date()));
        java.io.File out = new java.io.File(dir, name);
        try (java.io.FileWriter w = new java.io.FileWriter(out)) {
            w.write(csv);
            appendLog("已导出 " + out.getAbsolutePath());
            toast("已导出到 " + out.getAbsolutePath());
        } catch (java.io.IOException e) {
            toast("导出失败：" + e.getMessage());
        }
    }

    private void clearSoak() {
        if (soak == null) return;
        soak.clear();
        refreshSoakPanel();
        appendLog("已清空 soak 记录");
    }

    private View soakCard() {
        LinearLayout box = card();

        soakHeadline = new TextView(this);
        soakHeadline.setText("尚未开始");
        soakHeadline.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        soakHeadline.setTypeface(Typeface.DEFAULT_BOLD);
        soakHeadline.setTextColor(C_MUTED);
        box.addView(soakHeadline);

        soakBody = new TextView(this);
        soakBody.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        soakBody.setTextColor(C_TEXT2);
        soakBody.setPadding(0, dp(8), 0, dp(10));
        soakBody.setText("还没有记录。开启定时推送后，每一次触发都会记下「计划时间 / 实际时间 / 漂移」，"
                + "锁屏几小时再回来看这一栏。");
        box.addView(soakBody);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);

        TextView exportButton = new TextView(this);
        exportButton.setText("导出 CSV");
        exportButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        exportButton.setTextColor(C_ACCENT);
        exportButton.setPadding(dp(12), dp(9), dp(12), dp(9));
        exportButton.setBackgroundResource(R.drawable.btn_ghost);
        exportButton.setClickable(true);
        exportButton.setOnClickListener(v -> exportSoakCsv());
        buttons.addView(exportButton, weighted(1f, 40));

        TextView clearButton = new TextView(this);
        clearButton.setText("清空");
        clearButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        clearButton.setTextColor(C_TEXT2);
        clearButton.setPadding(dp(12), dp(9), dp(12), dp(9));
        clearButton.setBackgroundResource(R.drawable.btn_ghost);
        clearButton.setClickable(true);
        clearButton.setOnClickListener(v -> clearSoak());
        LinearLayout.LayoutParams clp = weighted(1f, 40);
        clp.leftMargin = dp(10);
        buttons.addView(clearButton, clp);

        box.addView(buttons);
        return box;
    }

    private void setHeroIdle() {
        stateText.setText("待机");
        stateText.setTextColor(C_IDLE);
        heroCard.setBackgroundResource(R.drawable.card);
        stateDetail.setText("等待读数");
        socSubText.setText("");
    }

    private void renderDevices(List<BleScanner.Hit> hits, boolean scanning) {
        deviceList.removeAllViews();
        scanButton.setText(scanning ? "停止扫描" : "扫描设备");
        if (allToggle != null) {
            allToggle.setText(onlyAnt ? "只显示疑似蚂蚁设备 · 点此显示全部" : "显示全部设备 · 点此只看蚂蚁");
        }

        int shown = 0;
        for (BleScanner.Hit hit : hits) {
            if (onlyAnt && !hit.antLikely) continue;
            shown++;
            deviceList.addView(deviceRow(hit));
        }
        if (shown == 0) {
            deviceEmpty.setVisibility(View.VISIBLE);
            deviceEmpty.setText(scanning
                    ? "扫描中…（15 秒）"
                    : "点「扫描设备」搜索附近的蚂蚁保护板\nBLE 名称通常含 ANT，服务 FFE0");
        } else {
            deviceEmpty.setVisibility(View.GONE);
        }
    }

    @SuppressLint("MissingPermission")
    private View deviceRow(BleScanner.Hit hit) {
        LinearLayout line = new LinearLayout(this);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setPadding(0, dp(8), 0, dp(8));
        line.setBackgroundResource(R.drawable.row_selector);
        line.setClickable(true);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView name = new TextView(this);
        name.setText(hit.name == null || hit.name.isEmpty() ? "未知设备" : hit.name);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        name.setTextColor(C_TEXT);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        texts.addView(name);

        TextView addr = new TextView(this);
        addr.setText(hit.address + "   RSSI " + hit.rssi + " dBm" + (hit.antLikely ? "   · 疑似蚂蚁" : ""));
        addr.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        addr.setTextColor(hit.antLikely ? C_ACCENT : C_MUTED);
        texts.addView(addr);

        line.addView(texts);

        TextView go = new TextView(this);
        go.setText("连接");
        go.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        go.setTextColor(C_ACCENT);
        go.setTypeface(Typeface.DEFAULT_BOLD);
        go.setPadding(dp(12), dp(6), dp(4), dp(6));
        line.addView(go);

        line.setOnClickListener(v -> connectTo(hit));
        return line;
    }

    @SuppressLint("MissingPermission")
    private void connectTo(BleScanner.Hit hit) {
        if (demo.running()) stopDemo();
        scanner.stop();
        BluetoothManager manager = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null) {
            toast("本机没有蓝牙适配器");
            return;
        }
        BluetoothDevice device;
        try {
            device = adapter.getRemoteDevice(hit.address);
        } catch (IllegalArgumentException e) {
            toast("地址无效：" + hit.address);
            return;
        }
        push.deviceAddress = hit.address;
        push.save();
        if (push.enabled) {
            // 定时运行期间由前台服务独占唯一 GATT 链路；直接重发 ACTION_START 即可热切换设备，无需先 stop 造成竞态
            if (service.connected() || service.connecting()) {
                service.disconnect();
            }
            BmsForegroundService.startWithHandoverDelay(this, 350L);
            appendLog("定时进行中：交由前台服务连接 " + hit.label());
            toast("定时推送已接管并连接新设备");
            return;
        }
        service.connect(device);
        appendLog("选择设备 " + hit.label());
    }

    private void appendLog(String line) {
        String stamp = String.format(Locale.ROOT, "%tT ", System.currentTimeMillis());
        logBuffer.insert(0, stamp + line + "\n");
        if (logBuffer.length() > 4000) logBuffer.setLength(4000);
        logView.setText(logBuffer.toString());
    }

    private void toast(String text) {
        android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show();
        appendLog(text);
    }

    private void refreshAgeTick() {
        main.postDelayed(new Runnable() {
            private long lastSyncedBgElapsed;

            @Override
            public void run() {
                if (push != null && push.enabled && (demo == null || !demo.running())) {
                    boolean bgConn = BmsForegroundService.liveConnected();
                    String bgText = BmsForegroundService.liveStatus();
                    if (bgText != null && !bgText.isEmpty()) {
                        statusPill.setText(bgText);
                        statusPill.setBackgroundResource(bgConn ? R.drawable.pill_ok : R.drawable.pill_idle);
                        statusPill.setTextColor(bgConn ? C_CHARGE : C_TEXT2);
                    }
                    BmsReading bgReading = BmsForegroundService.liveReading();
                    long bgElapsed = BmsForegroundService.liveReadingElapsed();
                    if (bgReading != null && bgElapsed > lastSyncedBgElapsed) {
                        lastSyncedBgElapsed = bgElapsed;
                        applyReading(bgReading, false);
                        lastUiAt = bgElapsed;
                    }
                }
                if (last != null) {
                    long age = Math.max(0L, (SystemClock.elapsedRealtime() - lastUiAt) / 1000);
                    if (age < 2) {
                        rowAge.setText("刚刚");
                        rowAge.setTextColor(C_CHARGE);
                    } else if (age < 10) {
                        rowAge.setText(age + " 秒前");
                        rowAge.setTextColor(C_TEXT);
                    } else {
                        rowAge.setText(age + " 秒前（数据过期）");
                        rowAge.setTextColor(C_BAD);
                    }
                    if (!push.enabled) {
                        rowFrames.setText(service.parser().goodFrames() + " 好 / " + service.parser().badFrames() + " 坏"
                                + (demo.running() ? "（模拟）" : ""));
                    } else {
                        rowFrames.setText("前台服务守护采集中");
                    }
                }
                main.postDelayed(this, 1000);
            }
        }, 1000);
    }

    // ---------------------------------------------------------------- permissions

    private void requestPermissionsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            // The foreground notification is what keeps the process out of the cached bucket.
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1002);
        }
        // realme UI shows one "附近的设备" dialog for both BLE permissions; ask together.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            boolean scan = checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED;
            boolean conn = checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
            if (!scan || !conn) {
                requestPermissions(new String[]{
                        Manifest.permission.BLUETOOTH_SCAN,
                        Manifest.permission.BLUETOOTH_CONNECT}, REQ_PERMISSIONS);
            }
        } else if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_PERMISSIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERMISSIONS) return;
        int denied = 0;
        for (int r : grantResults) if (r != PackageManager.PERMISSION_GRANTED) denied++;
        if (denied > 0) {
            toast("缺少蓝牙权限，扫描与连接不可用；可先用「模拟数据」查看界面");
            appendLog("提示：设置 → 应用管理 → 蚂蚁BMS → 权限 → 附近的设备");
        }
    }

    @Override
    public void onBackPressed() {
        if (scanner != null && scanner.scanning()) {
            scanner.stop();
            return;
        }
        super.onBackPressed();
    }
}
