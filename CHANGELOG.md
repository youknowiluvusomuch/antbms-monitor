# 更新日志

## v1.3 — 2026-12-06

### 新增
- **前台服务接管蓝牙链路**：`BmsForegroundService`（`connectedDevice` 类型）+ `START_STICKY`，
  息屏后进程不再进 cached 桶
- **精确闹钟链式续期**：`setExactAndAllowWhileIdle` 每次触发后重排下一次，
  不用 `setRepeating`（API 19 起非精确，国产 ROM 会批处理成越来越宽的窗口）
- **开机恢复**：`BootReceiver` 收 `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` 后重建闹钟链
- **soak 面板**：连续率、漂移、漏触发、重启次数，可导出 CSV，
  用来把「只测了两分钟」换成一组能支撑判断的数据
- 服务自动重连上次使用的保护板（MAC 存 `PushSettings.deviceAddress`）

### 修复
- **前台服务从未连接设备**：初版服务里的 `BmsService` 没有设备地址，
  每次 tick 都走「无读数」分支。改为启动时 `bindSavedBoard()`
- **双 GATT 冲突**：Activity 和服务各持一个 `BmsService`，同板第二次连接必 133。
  开启定时后 Activity 主动断开、把链路交给服务
- **`SoakLog.continuity()` 算错**：10 条无漏触发时算出 111%，已修；单条记录返回 100 而非 0

### 变更
- 移除 Activity 内的 `PushScheduler`，定时改为闹钟链驱动
- 电流方向选择持久化，服务推送时用同一方向

---

## v1.2 — 2026-12-06

### 新增
- **企业微信机器人推送**：markdown 卡片，充电状态打头
- **推送间隔可选**：10 秒 / 30 秒 / 1 分钟 / 2 分钟 / 5 分钟 / 10 分钟，默认 2 分钟
- **测试发送按钮**：立刻发一条，不等定时

### 修复
- 卡片构建逻辑抽到 `PushCard`（纯 Java），可在 JVM 上测

---

## v1.1 — 2026-12-06

### 新增
- **真我 / colorOS 适配**：无过滤扫描、已配对设备补录、GATT 严格串行、
  订阅互斥重试、`SCREEN_DIM_WAKE_LOCK`、电池白名单跳转卡片、字号三档
- 自适应图标（`mipmap-anydpi-v26` + monochrome）

### 修复
- `metric()` 取值索引错（`getChildAt(1)` 拿到 LinearLayout 强转 TextView 会崩），已修

---

## v1.0 — 2026-12-06

首个可用版本。

### 功能
- 7E A1 协议解析：组包、拆包、CRC16-MODBUS、重同步、逐字节拼接
- 16 / 24 串电芯电压、总电压、电流、SOC、容量、循环、温度、MOS
- 充电 / 放电 / 静置三态判定，整卡变色
- BLE 扫描 + FFE0/FFE1 订阅 + 1 秒轮询
- 离线模拟数据（构造真实帧走同一解析器）
- 23 项协议自检
