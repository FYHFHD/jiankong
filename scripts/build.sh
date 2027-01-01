#!/usr/bin/env bash
# 简控 v0.4.6 一键构建脚本
# 依赖：JDK 17、Android SDK（android.jar + build-tools，含 aapt / apksigner / zipalign / lib/d8.jar）
# 用法示例：
#   JAVA_HOME=/path/to/jdk17 \
#   ANDROID_JAR=/path/to/android-36/android.jar \
#   BUILD_TOOLS=/path/to/build-tools/36.0.0 \
#   KS=/path/to/your.keystore KS_PASS=xxx KEY_ALIAS=xxx KEY_PASS=xxx \
#   ./scripts/build.sh
# 不提供 KS 时构建未签名 APK（简控-v0.4.6-unsigned.apk，位于项目根目录）。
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

mkdir -p "$OUT/helper_classes" "$OUT/helper_dex"

echo "[1/6] 编译服务端源码..."
"$JAVAC" -source 8 -target 8 -encoding UTF-8 -bootclasspath "$ANDROID_JAR" \
  -d "$OUT/server_classes" $(find server/src -name '*.java')

echo "[2/6] R8 压缩服务端 -> client/assets/jkc_simple_server.dex..."
"$JAVA" -cp "$D8JAR" com.android.tools.r8.R8 --release --min-api 24 \
  --lib "$ANDROID_JAR" --pg-conf scripts/pg_server.pro --output "$OUT/r8s" \
  $(find "$OUT/server_classes" -name '*.class')
mkdir -p client/assets
cp "$OUT/r8s/classes.dex" client/assets/jkc_simple_server.dex

echo "[3/6] 构建目标机麦克风助手 APK -> client/assets/jkc_mic_helper.apk..."
"$JAVAC" -source 8 -target 8 -encoding UTF-8 -bootclasspath "$ANDROID_JAR" \
  -d "$OUT/helper_classes" $(find helper/src -name '*.java')
"$JAVA" -cp "$D8JAR" com.android.tools.r8.D8 --release --min-api 24 \
  --lib "$ANDROID_JAR" --output "$OUT/helper_dex" \
  $(find "$OUT/helper_classes" -name '*.class')
"$AAPT" package -f -M helper/AndroidManifest.xml -I "$ANDROID_JAR" -F "$OUT/helper_base.apk"
(cd "$OUT/helper_dex" && "$AAPT" add "$OUT/helper_base.apk" classes.dex >/dev/null)
"$ZIPALIGN" -f 4 "$OUT/helper_base.apk" "$OUT/helper_aligned.apk"
if [[ -n "${KS:-}" ]]; then
  "$APKSIGNER" sign --ks "$KS" --ks-pass "pass:${KS_PASS:?需要 KS_PASS}" \
    --key-pass "pass:${KEY_PASS:-$KS_PASS}" --ks-key-alias "${KEY_ALIAS:?需要 KEY_ALIAS}" \
    --min-sdk-version 24 --v1-signing-enabled false --v2-signing-enabled true \
    --v3-signing-enabled true --out "$OUT/jkc_mic_helper.apk" "$OUT/helper_aligned.apk"
  cp "$OUT/jkc_mic_helper.apk" client/assets/jkc_mic_helper.apk
else
  # 无签名助手无法 pm install；仍放置占位产物，仅构建无签名客户端供本地检查
  cp "$OUT/helper_aligned.apk" client/assets/jkc_mic_helper.apk
fi

echo "[4/6] 编译客户端源码（含 MIT 许可的 curve25519-elisabeth）..."
"$JAVAC" -source 8 -target 8 -encoding UTF-8 -bootclasspath "$ANDROID_JAR" \
  -d "$OUT/client_classes" $(find client/src third_party/curve25519-elisabeth/src -name '*.java')

echo "[5/6] R8 压缩客户端 -> classes.dex..."
"$JAVA" -cp "$D8JAR" com.android.tools.r8.R8 --release --min-api 24 \
  --lib "$ANDROID_JAR" --pg-conf scripts/pg_client.pro --output "$OUT/r8c" \
  $(find "$OUT/client_classes" -name '*.class')
cp "$OUT/r8c/classes.dex" "$OUT/classes.dex"

echo "[6/6] 打包 APK..."
"$AAPT" package -f -M client/AndroidManifest.xml -S client/res -A client/assets \
  -I "$ANDROID_JAR" -F "$OUT/base.apk"
(cd "$OUT" && "$AAPT" add base.apk classes.dex >/dev/null)
"$ZIPALIGN" -f 4 "$OUT/base.apk" "$OUT/aligned.apk"

if [[ -n "${KS:-}" ]]; then
  "$APKSIGNER" sign --ks "$KS" --ks-pass "pass:${KS_PASS:?需要 KS_PASS}" \
    --key-pass "pass:${KEY_PASS:-$KS_PASS}" --ks-key-alias "${KEY_ALIAS:?需要 KEY_ALIAS}" \
    --min-sdk-version 24 --v1-signing-enabled false --v2-signing-enabled true \
    --v3-signing-enabled true --out "$ROOT/简控-v0.4.6.apk" "$OUT/aligned.apk"
  "$APKSIGNER" verify --verbose "$ROOT/简控-v0.4.6.apk"
  echo "完成：$ROOT/简控-v0.4.6.apk"
else
  cp "$OUT/aligned.apk" "$ROOT/简控-v0.4.6-unsigned.apk"
  echo "完成（未签名）：$ROOT/简控-v0.4.6-unsigned.apk"
fi