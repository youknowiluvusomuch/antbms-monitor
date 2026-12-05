# 代码结构

```
MainActivity ─┬─ BleScanner ──── 扫描、已配对补录
              ├─ BmsService ──── GATT 连接 / 订阅 / 轮询（前台时用）
              ├─ DemoSource ─── 离线模拟（构造真实帧）
              ├─ WeComBot ───── webhook 客户端（测试发送）
              └─ SoakLog ────── 读服务写下的记录

BmsForegroundService ─┬─ BmsService ─── 同一个类，服务侧实例
                      ├─ PushAlarms ─── 闹钟链
                      ├─ WeComBot ───── 定时推送
                      └─ SoakLog ────── 写记录

PushAlarmReceiver ──> BmsForegroundService（ACTION_TICK）
BootReceiver      ──> BmsForegroundService（启动）
```

---

## 数据流

### 蓝牙读数

```
BLE 通知 (byte[])
    ↓
AntParser.feed()      按 7E A1 找头 → 读长度 → 校验 CRC → 解析
    ↓
BmsReading            纯数据对象（电压/电流/电芯/温度/MOS）
    ↓
MainActivity.applyReading()   或   BmsForegroundService（存档供推送用）
    ↓
UI 更新 / PushCard.markdown()
```

### 定时推送

```
用户点「开始定时」
    ↓
push.enabled = true，存 SharedPreferences
    ↓
BmsForegroundService.start()  →  bindSavedBoard() 重连保护板
    ↓
armNextTick()  →  PushAlarms.scheduleNext()
    ↓
AlarmManager.setExactAndAllowWhileIdle(now + interval)
    ↓
（到点）PUSH_TICK 广播  →  PushAlarmReceiver
    ↓
BmsForegroundService.onStartCommand(ACTION_TICK)
    ↓
onAlarmTick()  →  读 bms.lastReading()
    ↓
PushCard.markdown()  →  WeComBot.send()
    ↓
SoakLog.append(记录计划时间/实际时间/漂移/成功与否)
    ↓
armNextTick()  ← 关键：每次发完立刻重排下一次
```

---

## 各文件职责

### 协议层

| 文件 | 职责 |
|---|---|
| `AntParser` | 帧的组包与拆包：`statusRequest()`、`feed()`、CRC16、重同步、`buildStatus()`（构造测试帧） |
| `BmsReading` | 读数模型，`state()` 判定充电/放电/静置，`currentA(invert)` 处理符号反转 |
| `SelfTest` | 23 项断言，纯 Java，可在 JVM 跑 |

### 连接层

| 文件 | 职责 |
|---|---|
| `BmsService` | GATT 生命周期、服务发现、订阅、1 秒轮询、MTU、写类型选择 |
| `BleScanner` | 扫描、已配对设备补录、`looksLikeAnt()` 名称判断 |

### 调度层

| 文件 | 职责 |
|---|---|
| `PushAlarms` | `setExactAndAllowWhileIdle` 精确闹钟，权限检查与降级 |
| `PushAlarmReceiver` | 闹钟落地点，拉起服务 |
| `BootReceiver` | 开机 / 覆盖安装后重建链 |

### 业务层

| 文件 | 职责 |
|---|---|
| `BmsForegroundService` | 持有 BLE 链路 + 闹钟链，`START_STICKY` |
| `WeComBot` | 单线程 executor 发 POST，解析 `errcode` |
| `PushCard` | markdown 生成，纯 Java |
| `PushSettings` | SharedPreferences 读写 |
| `SoakLog` | 记录 + 统计（连续率、漂移、漏触发） |

### UI 层

| 文件 | 职责 |
|---|---|
| `MainActivity` | 单页，纯代码布局，约 1100 行 |

---

## 几个设计取舍

### 为什么不用 `setRepeating`

API 19 起它就不再精确，会被系统按 Doze 窗口合并。国产 ROM 上更激进，实际可能变成 15–30 分钟才触发一次，而你以为设的是 2 分钟。

链式续期（每次发完用 `setExactAndAllowWhileIdle` 排下一次）的好处：

- 每次触发都单独申请 doze 豁免
- 漂移可以被精确测量（这就是 soak 面板的数据来源）
- 链条断了能立刻看出来（下一个 tick 不会来）

### 为什么用广播落地而不是直接拉起 Service

Android 8+ 对后台启动 Service 有严格限制，`PendingIntent.getService` 让闹钟直接拉起服务会在部分场景被静默拒绝（`BackgroundServiceStartNotAllowed`）。

改成 `PendingIntent.getBroadcast` → `BroadcastReceiver` → `startForegroundService()`，是唯一可靠的路径。

### 为什么 BLE 要放在前台服务里

Activity 一退到后台，进程就进了 cached 桶，随时可能被杀。BLE 链路一断，下一次 tick 就没数据可发。

前台服务（`connectedDevice` 类型）是第三方应用能拿到的最强常驻信号。代价是必须显示一个不可取消的通知——这是 Android 的规则。

### 为什么自己写 JSON 和 HTTP

项目目标是 **APK < 150 KB**，并且在 Termux 里也能编译。

- `org.json` 是系统自带的，不打包额外代码
- `HttpURLConnection` 比 OkHttp 少约 800 KB
- 不用 Gson 是因为就一个消息体，手拼也就十几行

### 为什么布局全用代码写

不用 XML layout 是因为这个页面元素不多，而且代码布局能直接放条件逻辑（比如按状态改卡片背景），不用写一堆 `setVisibility`。

代价是 `MainActivity` 有 1100 行——但结构是扁平的，找东西比翻 6 个 XML 快。

### 为什么 soak 数据要存 SharedPreferences

记录最多 400 条，加起来几十 KB，用一个字符串塞进去足够。用 Room/SQLite 要引入额外的构建复杂度，不值得。

导出成 CSV 是为了让数据能离开手机——**手机上的面板只能看趋势，真正判断需要把 CSV 拉出来算分布**。

---

## 想改代码的话

**加一个新的推送渠道（钉钉 / 飞书 / Server酱）：**

1. 抄 `WeComBot`，改 URL 和 JSON 结构
2. `PushCard.markdown()` 可以复用，或者针对目标平台的格式改
3. 在 `PushSettings` 里加一个渠道选择

**支持别的保护板：**

1. 新建一个类实现「喂字节 → 返回 BmsReading」的逻辑
2. 参考 `AntParser` 的重同步实现
3. 在扫描结果的名称匹配里加上新的前缀

**改 UI：**

全在 `MainActivity.buildUi()` 及其调用的各个 `xxxCard()` 方法里。颜色常量在类顶部（`C_CHARGE` 等），改一处全局生效。

