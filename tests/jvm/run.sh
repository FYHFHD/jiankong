#!/usr/bin/env bash
# 简控 v0.4.0 JVM 自检：配对/TLS/明文 ADB/等比适配 + SPAKE2 512 条官方向量
# 用法：JAVA_HOME=/path/to/jdk17 bash tests/jvm/run.sh
# 可选：CONSCRYPT_JAR=/path/to/conscrypt-openjdk-uber-2.5.2.jar（不设则自动下载到 tests/jvm/）
set -e
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}"
JAVAC="$JAVA_HOME/bin/javac"
JAVA="$JAVA_HOME/bin/java"
CONSCRYPT_JAR="${CONSCRYPT_JAR:-$HERE/conscrypt-openjdk-uber-2.5.2.jar}"
if [ ! -f "$CONSCRYPT_JAR" ]; then
  curl -sSL -m 90 -o "$CONSCRYPT_JAR" \
    "https://repo1.maven.org/maven2/org/conscrypt/conscrypt-openjdk-uber/2.5.2/conscrypt-openjdk-uber-2.5.2.jar"
fi
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT

echo "[1/3] 编译客户端（不含 MainActivity）+ JVM 测试桩..."
"$JAVAC" -encoding UTF-8 -cp "$CONSCRYPT_JAR" -d "$OUT" \
  $(find "$ROOT/client/src/com/jkc/remote/simple" "$ROOT/third_party/curve25519-elisabeth/src" "$HERE/src" -name '*.java' ! -name 'MainActivity.java')

echo "[2/3] 运行 JvmSelfTest（50 项）..."
"$JAVA" --add-opens java.base/java.net=ALL-UNNAMED --add-opens java.base/sun.security.x509=ALL-UNNAMED \
  -cp "$OUT:$CONSCRYPT_JAR" jvmtest.JvmSelfTest

echo "[3/3] 运行 SPAKE2 BoringSSL oracle 向量（512 条）..."
mkdir -p "$OUT/spake"
gzip -dc "$HERE/vectors.tsv.gz" > "$OUT/spake/vectors.tsv"
"$JAVAC" -encoding UTF-8 -d "$OUT/spake" \
  "$ROOT/client/src/com/jkc/remote/simple/AdbSpake2.java" \
  $(find "$ROOT/third_party/curve25519-elisabeth/src" -name '*.java') \
  "$HERE/Spake2VectorTest.java"
"$JAVA" -cp "$OUT/spake" Spake2VectorTest "$OUT/spake/vectors.tsv"
