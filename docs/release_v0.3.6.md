# 简控 v0.3.6 发布说明（2026-12-31）

产物：`简控-v0.3.6.apk`（148,731 字节，SHA-256 `65e0fece6f8b260c8c157a3809c09fd5ff92e6b23416bd9415b3cc608a275e5e`）
版本：`versionCode 18` / `versionName 0.3.6`，包名 `com.jkc.remote.simple`，minSdk 24，targetSdk 28
签名：与 v0.2.0–v0.3.5 同一证书（SHA-256 `6f0bb5d6710e210ff6f249c4a0c6f474a8efc4561a0703081d4ad11e461da5d9`），可直接覆盖安装，**不要卸载或清数据**。

## 1. 本轮定位到的真正根因（已用 AOSP 源码 + OpenSSL 验证）

用户场景：控制端 Android 12（简控），目标机 Android 10（HUAWEI YAL-AL00，EMUI 10 / API 29），走传统明文 `5555`。目标机每次连接都弹“是否允许 USB 调试？”，即使勾选“始终允许使用这台计算机进行调试”且指纹一直不变，下次仍弹。

**根因：AUTH_SIGNATURE 把 adbd 发来的 20 字节随机 token 又做了一次 SHA-1（二次哈希），与标准 ADB 签名规则不符，导致目标机每次验签失败，只能退回“发公钥 → 弹授权窗口”；勾选“始终允许”存入的密钥下次仍然验签失败，于是永远重复弹窗。**

证据链：
1. AOSP Android 10 `adbd/auth.cpp` 的 `adbd_auth_verify()`：对 `/data/misc/adb/adb_keys` 中每行公钥调用 `RSA_verify(NID_sha1, token, token_size, sig, sig.size(), key)`。
2. AOSP 主机端 `adb_auth_host.cpp` 的 `send_auth_response()` 用 `RSA_sign(NID_sha1, token, TOKEN_SIZE=20, ...)` 生成签名。OpenSSL/BoringSSL 的 `RSA_sign` 接收的是**摘要本身**，不会对入参再做哈希；`RSA_verify` 同理。也就是说 **20 字节 token 直接作为 SHA-1 摘要值填入 PKCS#1 v1.5 的 DigestInfo 之后**。
3. 通用 ADB 库 `AdbLib`（`AdbCrypto.signAdbTokenPayload`）和 `dadb`（`AdbKeyPair.signPayload`）也都是 `SIGNATURE_PADDING（DigestInfo 前缀）+ token` 直接做 `RSA/ECB/NoPadding` 私钥运算，没有额外 SHA-1。
4. v0.3.1–v0.3.5 的 `AdbCrypto.signToken` 用的是 `Signature("SHA1withRSA").update(token)`（v0.3.4 及以前）或先 `MessageDigest("SHA-1").digest(token)` 再手工填充（v0.3.5）。把 v0.3.5 生成的签名用公钥做原始 RSA 运算后，PKCS#1 块末尾 20 字节为 `SHA1(token)`，而 adbd 按 `RSA_verify(NID_sha1, token, 20, …)` 期望它等于 `token` 本身 → 每次必然失败。这就是“密钥指纹稳定、连接能成、但每次都要重新授权”的原因：用户点允许后当次会话直接放行，下次验签仍失败又弹窗。
5. 之前 JVM 自检用 `Signature("SHA1withRSA").update(token)` 验签，同样对 token 二次哈希，和错误实现“自洽”，因此 42/46 项检查全部通过却掩盖了真机问题。

独立验证（v0.3.6 签名）：
- JVM 测试中新增 `adbdVerifies()`：从 `AUTH_RSAPUBLICKEY` 载荷解析 524 字节 Android 公钥，校验 `modulus_size_words=64 / n0inv / rr / exponent=65537`，再用 n/e 做原始 RSA 公钥运算，比对 `00 01 FF…00 || SHA1 DigestInfo || token(20B)`。
- 另外用系统 OpenSSL 3 的 `RSA_verify(NID_sha1, token, 20, sig, 256, rsa)`（与 Android 10 adbd 完全相同的调用）对 v0.3.6 输出验签返回 1；对 v0.3.5 的签名该规则返回 0（失败）。

## 2. 修复内容

### 2.1 采用标准 ADB 签名（不再自研 SHA-1 流程）
- `AdbCrypto.signToken`：按 AOSP `RSA_sign(NID_sha1, token, 20)` 与 AdbLib/dadb 的做法，构造 `00 01 FF…FF 00 || SHA1 DigestInfo(15B) || token(20B)`，直接 `Cipher("RSA/ECB/NoPadding")` 私钥运算；校验 token 必须为 20 字节。
- 新增 `AdbCrypto.verifyAdbSignature(km, token, sig)`：按 adbd 规则用公钥 `modPow` 验证（token 作为摘要，不做 SHA-1）。
- `verifyKeyPair()` 改用上述 adbd 规则自检，不再使用 `Signature("SHA1withRSA")`，确保加载/生成密钥时校验的就是真机同一套规则。
- 公钥格式保持标准：524 字节 Android `RSAPublicKey`（小端 `n0inv / modulus / rr / exponent`）+ base64 + `" jiankong@android"` + NUL（718 字节）；密钥文件继续使用 `jkc_adb_key_v2.bin`。
- **升级衔接**：v0.3.6 沿用 v0.3.5 的 `jkc_adb_key_v2.bin`。如果目标机在 v0.3.5 时已经点过允许，它的 `/data/misc/adb/adb_keys` 里已有这把 v2 公钥，装好 v0.3.6 后第一次连接即可直接验签通过、不再弹窗；如果从 v0.3.4 或更早直接升级，启动时会删除旧 `jkc_adb_key.bin`，首次连接需再勾选一次“始终允许”登记 v2 公钥，之后再连不弹。

### 2.2 保留 v0.3.5 的其他改动
- 连接成功后通过 shell 把目标机 `adb_allowed_connection_time` 设为 `0`（永不过期），日志打印读取值（防御 Android 10 默认 7 天过期，也兼容个别 ROM 改短有效期）。
- ADB 连接存活期间重复点“连接”复用已授权连接（`SelfAdb.isConnected()`）；日志显示 `密钥指纹 …｜本次目标机弹了授权` 或 `…｜目标机已认可保存密钥（未弹授权）`、启动标题显示 **v0.3.6**。
- 服务端编码器 5 组候选全部显式写码率（含华为该机验证过的 60M CBR High 配置）；Android 14 以下直接走 `SurfaceControl`，修复旧版 `nobitrate` 导致 `CodecException` 刚连上就“已断开”。
- 挖孔全屏铺满（v0.3.3）、退出游戏/转屏不再缩成小画面（v0.3.2）、侧边三大金刚键、触控映射等保持不变。

### 2.3 代码清理
- 更新 `SelfAdb` 顶部过时类注释（“每次连接现场生成临时 RSA 密钥（不落盘）”早已不成立，实际为持久密钥 `jkc_adb_key_v2.bin` + 标准 ADB 签名）。
- 删除 `AdbCrypto.signToken` 里与 2048 位固定块长无关的动态长度分支，固定 ADB 256 字节/20 字节 token 并显式校验令牌长度。
- 其余循环复核均为必要（ADB 头/负载读取、流控写、视频/触控/日志线程、扫描、编码器候选）；v0.3.4/v0.3.5 已清理未用 import、`sha256()`、未用构造、旧密钥删除循环等。

## 3. 验证（未真机实测）

- JVM 自检 **48/48** 通过：新增“AUTH_SIGNATURE 符合 adbd（AOSP android_pubkey_decode + RSA_verify 把原始 20 字节 token 当 SHA-1 摘要）”“签名不是二次哈希的 SHA1(token)”“不同 token 被拒绝”3 项；mock adbd 在首次授权和持久密钥直连两条路径都按 AOSP 规则验签通过；公钥载荷 718 字节；`wasAuthPrompted()` 首次 true / 直连 false；SPAKE2 官方向量 **512/512**。
- 系统 OpenSSL 3 `RSA_verify(NID_sha1, token, 20, sig, 256, rsa)` 对 v0.3.6 签名返回 1（用从 524 字节 Android 公钥解出的 n/e 构造 RSA）。
- client / server 在 android-34、android-35、android-36 `android.jar` 编译通过（rc=0）。
- APK：versionCode=18 / versionName=0.3.6，权限仅 `INTERNET`，v2/v3 验签通过；`classes.dex` 98,364 字节（SHA-256 `3f04abb1…c2f22d`），`jkc_simple_server.dex` 18,920 字节（SHA-256 `176eb791…eb2d7d3`）；16 个文件、无 `lib/`；干净重编 SHA-256 一致（`65e0fece…75e5e`）。
- **未真机实测**：当前环境无 Android 真机/模拟器。Android 12 控制端连接 Android 10 目标机时，v0.3.6 是否一次通过、之后不再弹授权，需要用户装机确认；若仍异常，长按顶部或侧边“拖动”抓日志（会显示版本 v0.3.6、密钥指纹和“本次目标机弹了授权/目标机已认可保存密钥”）。

## 4. 产物清单

- `简控-v0.3.6.apk`（148,731 字节）
- `简控-v0.3.6-源码.zip`（源码、测试、脚本、文档；不含构建产物/签名库）
