# JVM 自检（v0.3.0 新增，v0.3.6 起 48 项）

不依赖真机/模拟器，用桌面 JVM + Conscrypt 验证：

- **JvmSelfTest.java（48 项）**：HKDF-SHA256 RFC 5869 TC1、AES-128-GCM 往返与篡改拒绝、自签 X.509 证书（SPKI/签名/公钥匹配）、密钥文件持久化复用、配对 PeerInfo 编码、`AdbPairing.pair` 对 mock TLS 1.3 配对服务器（exporter + SPAKE2 + HKDF + AES-GCM）、错误 6 位配对码拒绝、配对后 `SelfAdb` 用同一密钥走 mock ADB TLS 端口连接成功（两次连接：明文探测 A_STLS → 重连 TLS 升级）、按 AOSP adbd_auth_verify 规则（解析 524 字节 Android 公钥、校验 n0inv/rr/exponent、原始 RSA 公钥运算比对 PKCS#1 v1.5 块 = DigestInfo || 原始 20 字节 token，不再二次 SHA-1）验证 AUTH_SIGNATURE 与公私钥自检、公钥载荷 `base64 + " jiankong@android" + NUL`（718 字节）、传统明文 ADB 5555 首次连接生成持久密钥并通过签名/公钥授权（`wasAuthPrompted=true`）、已授权后同一持久密钥一次签名轮直接 CNXN（不重复授权，`wasAuthPrompted=false`，mock adbd 按 AOSP 规则验签客户端签名）、密钥文件复用不重新生成、`ViewportFit.fit` 与 `fullPlace` 全屏铺满用例。
- **Spake2VectorTest.java + vectors.tsv.gz（512 条）**：BoringSSL spake25519 fuzz oracle 向量，逐字节比对 SPAKE2 消息与 64 字节共享密钥。
- `src/android/net/ssl/SSLSockets.java` 是 JVM 测试桩（把 Android 10+ 公开 API 转发到 `Conscrypt.exportKeyingMaterial`），**不进 APK**。

运行：

```bash
JAVA_HOME=/path/to/jdk17 bash tests/jvm/run.sh
# 可选：CONSCRYPT_JAR=/path/to/conscrypt-openjdk-uber-2.5.2.jar
```

预期结尾：`SUMMARY passed=48 failed=0` 与 `SPAKE2 oracle vectors: 512/512`。
注意：Linux x86_64 上使用 Conscrypt 2.5.2 需给 JVM 加 `--add-opens java.base/java.net=ALL-UNNAMED`（脚本已带）；Android 真机不需要。
