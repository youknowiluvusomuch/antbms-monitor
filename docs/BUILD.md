# 构建

本项目**不依赖 Android Studio、不依赖 Gradle、不依赖网络**。
只需要 JDK 和 Android SDK 的 build-tools。

---

## 需要什么

| 组件 | 版本 | 说明 |
|---|---|---|
| JDK | 17（8 以上都行） | `javac` 用 |
| build-tools | 34.0.0 或更高 | `aapt2` `d8` `zipalign` `apksigner` |
| platform | android-34 或更高 | 提供 `android.jar` |

不需要 Kotlin、不需要 AndroidX、不需要任何 Maven 依赖。

---

## 一句话构建

```bash
bash tools/build.sh
```

产物：`AntBmsMonitor-1.3.0.apk`

---

## 脚本里做了什么

```
[1/6] aapt2 compile    res/ -> build/res.zip
[2/6] aapt2 link       生成 base.apk + R.java
[3/6] javac            gen + src -> build/classes
[4/6] d8               build/classes -> classes.dex
[5/6] pack + zipalign  把 dex 塞进 apk 并对齐
[6/6] apksigner       签名 + 验证
```

---

## 需要改的地方

脚本顶部有几个绝对路径，按你的环境改：

```bash
JDK="/path/to/jdk17"
BT="/path/to/android-sdk/build-tools/34.0.0"
KS="/path/to/your.jks"
ALIAS="your-key-alias"
```

---

## 一个真实的坑：aapt2 和中文路径

`aapt2 link -I <android.jar>` 在路径含中文时会报：

```
Failed to stat file '.../android.jar': Illegal byte sequence
```

脚本的做法是先把 `android.jar` 复制到 `/tmp/antbuild/android.jar` 再用。
如果你的路径是纯 ASCII，这步可以省掉，但留着也没坏处。

---

## 自己生成签名密钥

```bash
keytool -genkeypair -v \
  -keystore release.jks -alias mykey \
  -keyalg RSA -keysize 3072 -validity 10000 \
  -storepass 你的密码 -keypass 你的密码 \
  -dname "CN=AntBmsMonitor"
```

然后改 `build.sh` 里的 `KS` / `ALIAS` / 密码读取路径。

**不要把 `.jks` 提交到仓库**，`.gitignore` 已经排除了。

---

## 验证签名

```bash
apksigner verify --verbose AntBmsMonitor-1.3.0.apk
apksigner verify --print-certs AntBmsMonitor-1.3.0.apk
```

应该看到 `Verifies` 和 `v2 scheme: true` / `v3 scheme: true`。

---

## 跑协议自检

构建后不需要装到手机上就能验证解析逻辑——`AntParser` / `BmsReading` / `SelfTest` 是纯 Java：

```bash
mkdir -p /tmp/t/src /tmp/t/out
cp app/src/main/java/com/toolbox/antbms/{AntParser,BmsReading,SelfTest}.java /tmp/t/src/
cat > /tmp/t/src/M.java <<'EOF'
public class M {
    public static void main(String[] a) {
        System.out.println(com.toolbox.antbms.SelfTest.run());
        System.exit(0);
    }
}
EOF
javac -encoding UTF-8 -d /tmp/t/out /tmp/t/src/*.java
java -cp /tmp/t/out M
```

期望输出：`全部通过 — 23 项通过 / 0 项失败`

---

## 装到手机

```bash
adb install -r AntBmsMonitor-1.3.0.apk
```

或者把 APK 拷到手机点开安装（需要允许「安装未知来源应用」）。
