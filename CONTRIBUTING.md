# 贡献指南

## 报 bug 时请带上

1. 手机型号 + Android 版本 + ROM 版本（真我 / MIUI / 鸿蒙差别很大）
2. 保护板型号和串数（16 串 / 24 串）
3. **「通信日志」卡片里的原始字节**（`→` 和 `←` 两行），这是定位协议问题最快的路径
4. 如果是推送问题，附上 soak 面板导出的 CSV

## 提 PR 前

- 跑一遍 `bash tools/build.sh`，确保能出 APK
- 改了协议解析的话，长按标题跑一遍自检，23 项必须全过
- 不要把 `build/`、`gen/`、`*.jks` 提交进来

## 代码风格

这个项目刻意不用 Gradle、不用 AndroidX、不用第三方库：

- UI 用纯代码布局，没有 XML layout（除了小组件那类必须用 XML 的地方）
- JSON 用 `org.json`（系统自带），不引 Gson
- 网络用 `HttpURLConnection`，不引 OkHttp
- 时间用 `SystemClock.elapsedRealtime()`，不用 `System.currentTimeMillis()` 算间隔

不是反对这些库，是为了让 APK 保持在 150 KB 以内，并且在 Termux 里也能编译。
