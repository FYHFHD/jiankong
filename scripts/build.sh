#!/usr/bin/env bash
# 简控 v0.4.1 一键构建脚本
# 依赖：JDK 17、Android SDK（android.jar + build-tools，含 aapt / apksigner / zipalign / lib/d8.jar）
# 用法示例：
#   JAVA_HOME=/path/to/jdk17 \
#   ANDROID_JAR=/path/to/android-36/android.jar \
#   BUILD_TOOLS=/path/to/build-tools/36.0.0 \
#   KS=/path/to/your.keystore KS_PASS=xxx KEY_ALIAS=xxx KEY_PASS=xxx \
#   ./scripts/build.sh
# 不提供 KS 时构建未签名 APK（简控-v0.4.1-unsigned.apk，位于项目根目录）。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

: "${JAVA_HOME:?请设置 JAVA_HOME 指向 JDK 17}"
: "${ANDROID_JAR:?请设置 ANDROID_JAR 指向 android.jar}"
: "${BUILD_TOOLS:?请设置 BUILD_TOOLS 指向 Android build-tools 目录}"
JAVAC="$JAVA_HOME/bin/javac"
JAVA="$JAVA_HOME/bin/java"
AAPT="$BUILD_TOOLS/aapt"
APKSIGNER="$BUILD_TOOLS/apksigner"
ZIPALIGN="$BUILD_TOOLS/zipalign"
D8JAR="$BUILD_TOOLS/lib/d8.jar"
OUT="$ROOT/build"
rm -rf "$OUT"
mkdir -p "$OUT/server_classes" "$OUT/client_classes" "$OUT/r8s" "$OUT/r8c"

echo "[1/5] 编译服务端源码..."
"$JAVAC" -source 8 -target 8 -encoding UTF-8 -bootclasspath "$ANDROID_JAR" \
  -d "$OUT/server_classes" $(find server/src -name '*.java')

echo "[2/5] R8 压缩服务端 -> client/assets/jkc_simple_server.dex..."
"$JAVA" -cp "$D8JAR" com.android.tools.r8.R8 --release --min-api 24 \
  --lib "$ANDROID_JAR" --pg-conf scripts/pg_server.pro --output "$OUT/r8s" \
  $(find "$OUT/server_classes" -name '*.class')
mkdir -p client/assets
cp "$OUT/r8s/classes.dex" client/assets/jkc_simple_server.dex

echo "[3/5] 编译客户端源码（含 MIT 许可的 curve25519-elisabeth）..."
"$JAVAC" -source 8 -target 8 -encoding UTF-8 -bootclasspath "$ANDROID_JAR" \
  -d "$OUT/client_classes" $(find client/src third_party/curve25519-elisabeth/src -name '*.java')

echo "[4/5] R8 压缩客户端 -> classes.dex..."
"$JAVA" -cp "$D8JAR" com.android.tools.r8.R8 --release --min-api 24 \
  --lib "$ANDROID_JAR" --pg-conf scripts/pg_client.pro --output "$OUT/r8c" \
  $(find "$OUT/client_classes" -name '*.class')
cp "$OUT/r8c/classes.dex" "$OUT/classes.dex"

echo "[5/5] 打包 APK..."
"$AAPT" package -f -M client/AndroidManifest.xml -S client/res -A client/assets \
  -I "$ANDROID_JAR" -F "$OUT/base.apk"
(cd "$OUT" && "$AAPT" add base.apk classes.dex >/dev/null)
"$ZIPALIGN" -f 4 "$OUT/base.apk" "$OUT/aligned.apk"

if [[ -n "${KS:-}" ]]; then
  "$APKSIGNER" sign --ks "$KS" --ks-pass "pass:${KS_PASS:?需要 KS_PASS}" \
    --key-pass "pass:${KEY_PASS:-$KS_PASS}" --ks-key-alias "${KEY_ALIAS:?需要 KEY_ALIAS}" \
    --min-sdk-version 24 --v1-signing-enabled false --v2-signing-enabled true \
    --v3-signing-enabled true --out "$ROOT/简控-v0.4.1.apk" "$OUT/aligned.apk"
  "$APKSIGNER" verify --verbose "$ROOT/简控-v0.4.1.apk"
  echo "完成：$ROOT/简控-v0.4.1.apk"
else
  cp "$OUT/aligned.apk" "$ROOT/简控-v0.4.1-unsigned.apk"
  echo "完成（未签名）：$ROOT/简控-v0.4.1-unsigned.apk"
fi