#!/usr/bin/env bash
# 蚂蚁BMS 构建脚本：aapt2 -> javac -> d8 -> zip -> zipalign -> apksigner
# 依赖：JDK 17、build-tools 34.0.0、platform android-34+，无需 Gradle、无需联网
#
# 用法：  bash tools/build.sh
#
# 可用环境变量覆盖：
#   JDK_HOME     JDK 根目录（默认读 JAVA_HOME）
#   ANDROID_SDK  Android SDK 根目录（默认找 ANDROID_HOME / ANDROID_SDK_ROOT）
#   KS           签名 keystore（默认 ./release.jks，不存在则只出未签名 APK）
#   ALIAS        keystore 别名（默认 antbms）
#   KS_PASS      签名密码（默认读 keystore 同目录的 password.txt）
#   VER          版本号（默认 1.3.0）
set -euo pipefail

APP="$(cd "$(dirname "$0")/.." && pwd)"
cd "$APP"
VER="${VER:-1.3.0}"

if [ -n "${JDK_HOME:-}" ]; then export JAVA_HOME="$JDK_HOME"; fi

SDK="${ANDROID_SDK:-${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}}"
if [ -z "$SDK" ]; then
  echo "错误：没找到 Android SDK，请设置 ANDROID_SDK 环境变量。" >&2; exit 1
fi
BT="$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1)"
if [ -z "$BT" ]; then echo "错误：$SDK/build-tools 为空" >&2; exit 1; fi
PLATFORM="$(ls -d "$SDK"/platforms/android-* 2>/dev/null | sort -V | tail -1)"
if [ -z "$PLATFORM" ] || [ ! -f "$PLATFORM/android.jar" ]; then
  echo "错误：$SDK/platforms 下没有 android.jar" >&2; exit 1
fi
if [ -n "${JAVA_HOME:-}" ]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
export PATH="$BT:$PATH"

# Windows 上这些是 .bat / .exe，Linux / macOS 上是无后缀可执行文件
tool() {
  local name="$1"
  for cand in "$BT/$name" "$BT/$name.bat" "$BT/$name.exe" "$BT/$name.cmd"; do
    if [ -f "$cand" ]; then echo "$cand"; return 0; fi
  done
  echo "错误：在 $BT 里找不到 $name" >&2
  return 1
}
AAPT2="$(tool aapt2)"
D8="$(tool d8)"
ZIPALIGN="$(tool zipalign)"
APKSIGNER="$(tool apksigner)"

# aapt2 在含非 ASCII 字符的路径上 stat 会失败，先把 android.jar 复制到 ASCII 临时路径
TMP="${TMPDIR:-/tmp}/antbms-build"
mkdir -p "$TMP"
AJAR="$TMP/android.jar"
if [ ! -f "$AJAR" ] || [ "$PLATFORM/android.jar" -nt "$AJAR" ]; then cp "$PLATFORM/android.jar" "$AJAR"; fi

KS="${KS:-$APP/release.jks}"
ALIAS="${ALIAS:-antbms}"
if [ -z "${KS_PASS:-}" ] && [ -f "$(dirname "$KS")/password.txt" ]; then
  KS_PASS="$(tr -d '\r\n' < "$(dirname "$KS")/password.txt")"
fi

echo "JDK:         ${JAVA_HOME:-$(command -v javac || echo none)}"
echo "build-tools: $BT"
echo "platform:    $PLATFORM"
echo "version:     $VER"

rm -rf build gen
mkdir -p build/classes build/dex build/apk gen

echo "[1/6] aapt2 compile"
"$AAPT2" compile --dir app/src/main/res -o build/res.zip

echo "[2/6] aapt2 link"
"$AAPT2" link -o build/apk/base.apk -I "$AJAR" \
  --manifest app/src/main/AndroidManifest.xml \
  --java gen --min-sdk-version 24 --target-sdk-version 34 build/res.zip

echo "[3/6] javac"
javac -encoding UTF-8 -source 8 -target 8 -nowarn -Xlint:none -classpath "$AJAR" \
  -d build/classes $(find gen app/src/main/java -name '*.java') > build/javac.log 2>&1 || {
    echo "JAVAC 失败："; iconv -f GBK -t UTF-8 build/javac.log 2>/dev/null | head -40 || head -40 build/javac.log; exit 1; }
echo "      $(find build/classes -name '*.class' | wc -l) 个 class"

echo "[4/6] d8"
"$D8" --lib "$AJAR" --min-api 24 --release --output build/dex \
  $(find build/classes -name '*.class' | tr '\n' ' ') > build/d8.log 2>&1 || { echo "D8 失败："; cat build/d8.log; exit 1; }

echo "[5/6] pack + zipalign"
cp build/apk/base.apk build/apk/unsigned.apk
# zip 在 Git Bash 里可能没有，退回到 Python 的 zipfile
if command -v zip >/dev/null 2>&1; then
  (cd build && zip -q -j apk/unsigned.apk dex/classes.dex)
else
  python - <<'PY'
import shutil, zipfile
shutil.copy("build/apk/base.apk", "build/apk/unsigned.apk")
with zipfile.ZipFile("build/apk/unsigned.apk", "a", zipfile.ZIP_DEFLATED) as z:
    z.write("build/dex/classes.dex", "classes.dex")
PY
fi
"$ZIPALIGN" -p -f 4 build/apk/unsigned.apk build/apk/aligned.apk

echo "[6/6] sign"
OUT="AntBmsMonitor-$VER.apk"
if [ -f "$KS" ] && [ -n "${KS_PASS:-}" ]; then
  "$APKSIGNER" sign --ks "$KS" --ks-key-alias "$ALIAS" \
    --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
    --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
    --out "$OUT" build/apk/aligned.apk
  "$APKSIGNER" verify "$OUT" && echo "签名验证通过"
else
  echo "跳过签名（没找到 $KS 或密码），产出未签名包"
  cp build/apk/aligned.apk "$OUT"
fi

ls -la "$OUT"
sha256sum "$OUT" 2>/dev/null || sha1sum "$OUT"
echo
echo "装到手机： adb install -r $OUT"
