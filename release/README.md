# 发布产物

## 最新版

**`AntBmsMonitor_v1.3.0.apk`** — 143 KB

- 充电状态大字显示 + 整卡变色
- 企业微信推送，间隔 2–10 分钟可调
- 前台服务 + 精确闹钟链，息屏后可继续
- soak 面板记录连续率与漂移，可导出 CSV

安装：下载后直接在手机上点开安装。首次打开允许「附近的设备」权限。

## 历史版本

| 版本 | 主要变化 |
|---|---|
| v1.3.0 | 前台服务接管 BLE、精确闹钟链、开机恢复、soak 面板 |
| v1.2.0 | 企业微信推送、间隔可调、测试发送 |
| v1.1.0 | 真我 / colorOS 适配、自适应图标 |
| v1.0.0 | 首个可用版本 |

## 校验

```bash
apksigner verify -v --min-sdk-version 24 AntBmsMonitor_v1.3.0.apk
# 应输出 Verifies / v2 scheme: true / v3 scheme: true

sha256sum AntBmsMonitor_v1.3.0.apk
```

v1.3.0 的 SHA256：

```
3c6a8c74ab669e8905e495ee5e44298f6d74c83dd6789408a28ec48c8b8a434d
```

## 签名信息

自签名证书，非官方。同一 App 的所有版本必须用同一把密钥签名，所以升级时不要卸载（否则配置会清除，需要重新填 webhook）。

```bash
apksigner verify --print-certs AntBmsMonitor_v1.3.0.apk
```

## 自己编译

见 [../docs/BUILD.md](../docs/BUILD.md)。产物哈希会与上面不同（因为签名密钥不同），这是正常的。

