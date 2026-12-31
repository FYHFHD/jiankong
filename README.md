# 简控 · JianKong

> 安卓局域网 ADB 直连远程控制——目标机免装 App、控制端极简低占用、扫描即连。
> GitHub 仓库：https://github.com/FYHFHD/jiankong
> **v0.3.6** 定位并修复“Android 12 控制端连 Android 10 目标机时每次都弹 USB 调试授权、勾选始终允许也记不住”的真正根因：v0.3.1–v0.3.5 的 AUTH_SIGNATURE 把 adbd 发来的 20 字节随机 token 又做了一次 SHA-1（二次哈希），而标准 ADB（AOSP `adb_auth_host.cpp` 的 `RSA_sign(NID_sha1, token, TOKEN_SIZE=20)`，以及通用库 AdbLib / dadb 的 `SIGNATURE_PADDING + token`）是把 token 直接当 SHA-1 摘要填入 PKCS#1 v1.5 块、不再哈希。二次哈希导致目标机 adbd 的 `RSA_verify(NID_sha1, token, …)` 每次验签失败，只能回退到“发公钥 → 弹授权窗口”，所以每次连接都弹。v0.3.6 已改用与标准 ADB 完全一致的签名，并用 AOSP 规则（解析 524 字节 Android 公钥 + 原始 RSA 公钥运算）和 OpenSSL `RSA_verify(NID_sha1, token, 20, sig)` 双重验证。v0.3.5 的授权永不过期、连接复用、华为 Android 10 编码器 `nobitrate` 修复、挖孔全屏铺满、退出游戏小画面修复等全部保留。

**当前版本：v0.3.6**（`versionCode 18`，`com.jkc.remote.simple`，minSdk 24 / targetSdk 28，权限仅 `INTERNET`）

<img src="brand/icon_v0.2.0/icon_1024.png" width="180" alt="简控图标">

## 下载 / 产物

- 安装包：见 GitHub **Releases → v0.3.6** 附件 `JianKong-v0.3.6.apk`（本地构建产物 `简控-v0.3.6.apk`）
- 大小：**148,731 字节（约 145.2 KB）**
- SHA-256：`65e0fece6f8b260c8c157a3809c09fd5ff92e6b23416bd9415b3cc608a275e5e`
- v2/v3 签名校验通过；与 v0.2.0–v0.3.5 同签名，**可直接覆盖安装，不要卸载旧版、不要清应用数据**（卸载/清数据会删除已保存的密钥，需要重新授权/配对）
- 历史版本：v0.3.6、v0.2.0 已发布在 GitHub Releases（附件 `JianKong-v0.3.6.apk` / `JianKong-v0.2.0.apk`）；v0.3.1–v0.3.5 为本地迭代版本

## 它能做什么

- **两种连接方式**
  - **传统 5555**：使用 App 私有目录持久化密钥 `jkc_adb_key_v2.bin`（PKCS#8，仅私钥落盘），公钥按标准 adb 格式发送（`base64 + " jiankong@android" + NUL`，718 字节；524 字节 Android 公钥结构含 `n0inv/modulus/rr/exponent`）。`AUTH_SIGNATURE` 采用标准 ADB 的 PKCS#1 v1.5 签名：`00 01 FF…00 || SHA-1 DigestInfo || token(20B)`，**token 直接作为摘要，不做二次 SHA-1**。目标机 adbd 验签通过后直接 CNXN，不再弹授权。
    - 首次连接（或从 v0.3.4 及更早升级到 v0.3.6 的第一次）目标机弹 USB 调试授权时，勾选“始终允许使用这台计算机进行调试”再点“确定”，adbd 把公钥写入 `/data/misc/adb/adb_keys`，之后每次连接都用 `AUTH_SIGNATURE` 直接通过；连接后通过 shell 把目标机 `adb_allowed_connection_time` 设为 `0`（永不过期，防御 Android 10 默认 7 天过期）。当前 ADB 连接存活时重复点“连接”直接复用，不再重新认证。
    - 如果目标机已在 v0.3.5 时允许过 v2 密钥，升级 v0.3.6 沿用同一密钥文件，**无需再弹授权**即可通过。
  - **Android 11+ 无线调试（随机端口）**：目标机「开发者选项 → 无线调试 → 使用配对码配对设备」弹窗里查看**配对端口**和**6 位配对码**，在「配对端口 / 配对码(6位)」填入后点「配对」；**配对成功后自动用系统 mDNS（NsdManager，`_adb-tls-connect._tcp`）找到该机的无线调试连接端口、回填并自动点连接**。配对密钥保存为 `jkc_tls_key.bin`（与 5555 密钥分开），配对一次即可复用。
- **扫描 ADB 设备**：扫描当前 Wi-Fi `/24` 网段 `5555` 端口（48 线程并发、180 ms 超时）并用 mDNS 查找 `_adb-tls-connect._tcp` 无线调试服务；结果按 IP 合并，点一下即回填 IP/端口。
- **目标机免客户端**：ADB 客户端连接 adbd，推送服务端 dex 到 `/data/local/tmp` 并用 `app_process` 启动；目标机不装 APK、不 root。
- **v0.3.6 修复重复授权的根因（已对照 AOSP 源码 + OpenSSL 验证）**：
  - AOSP Android 10 `adbd/auth.cpp` 的 `adbd_auth_verify()` 调用 `RSA_verify(NID_sha1, token, token_size, sig, …)`；主机端 `adb_auth_host.cpp` 用 `RSA_sign(NID_sha1, token, TOKEN_SIZE=20, …)`。OpenSSL/BoringSSL 的 `RSA_sign/RSA_verify` 接收的是**摘要本身**，不会对 token 再做哈希。AdbLib 的 `signAdbTokenPayload`、dadb 的 `AdbKeyPair.signPayload` 也都是 `SIGNATURE_PADDING + token` 直接私钥运算。
  - 旧版 `AdbCrypto.signToken` 先对 token 做 SHA-1（`Signature("SHA1withRSA")` 或 v0.3.5 手工 `MessageDigest("SHA-1")`），生成的签名块末尾是 `SHA1(token)` 而 adbd 期望的是 `token` 本身 → 每次验签失败 → 每次弹窗。旧 JVM 测试用同样二次哈希的 `SHA1withRSA` 验签，与错误实现自洽，所以之前测试全绿却真机必弹。
  - v0.3.6：`signToken` 改为标准 ADB 签名并强制 token 为 20 字节；新增 `verifyAdbSignature`；`verifyKeyPair` 自检改用 adbd 规则（公钥 `modPow` 比对完整 PKCS#1 块），不再用 `Signature("SHA1withRSA")`。
  - 密钥文件仍为 `jkc_adb_key_v2.bin`；启动时删除旧 `jkc_adb_key.bin`（一次性，非循环）。日志显示 **v0.3.6**、`密钥指纹 …｜本次目标机弹了授权` 或 `…｜目标机已认可保存密钥（未弹授权）`、`目标机 ADB 授权有效期：adb_allowed_connection_time=…`。
  - **验证**：JVM 自检按 AOSP `android_pubkey_decode + RSA_verify(raw token)` 规则通过（含“不是二次哈希”“错 token 拒绝”）；另用系统 OpenSSL 3 `RSA_verify(NID_sha1, token, 20, sig, 256, rsa)` 实测：v0.3.6 返回 1，v0.3.5 签名返回 0。
- **显示与全屏**：服务端 MediaCodec 硬件 H.264 编码，二进制协议直传，控制端硬解上屏、零缓冲、不追帧。
  - **v0.3.5 修复华为 Android 10（YAL-AL00 / sdk 29）编码器 configure 失败**：旧版首模式缺 `KEY_BIT_RATE` 报 `CodecException`，导致刚连上就“已断开”。现在 5 组模式全部显式写码率：`CBR-8M-essential-60fps`（仅必要键）→ `CBR-8M-baseline-60fps` → `CBR-60M-high-60fps`（完整版曾在该机验证过的配置）→ `CBR-8M-high-60fps` → `CBR-8M-default-30fps`；Android 14 以下直接走 `SurfaceControl`，不再尝试不存在的 `DisplayManager` 镜像方法。
  - **v0.3.2 修复**：打开/退出横屏游戏后画面缩成一小块；改为 `FitFrameLayout` 在每次 `onMeasure`/`onLayout` 用当下真实根尺寸同步计算并摆放 SurfaceView，不再依赖异步回调。
  - **v0.3.3 修复顶部挖孔黑边**：`ViewportFit.fullPlace` 全屏铺满（cover，最多裁 6% 边缘；比例差大才 fitCenter），`DisplayCutout` 只避让面板文字，不再挤压视频画面。
  - **沉浸式全屏**：隐藏控制端状态栏/导航栏（边缘滑动可临时唤出）；转屏、退出游戏后仍由 `FitFrameLayout` 同步重排。
  - 触控按 SurfaceView 实际显示区域映射到目标坐标，黑边不误触；侧边三大金刚键可拖动/隐藏，转屏后自动夹回屏幕内。
- **长按日志弹窗**：长按顶部说明文字（未连接时）或连接后长按侧边「拖动」手柄 / 隐藏后的「按键」标签约 3 秒，显示最近约 18 条内存日志（缓冲 60 条），3 秒后自动消失；连接失败时保留服务端报错。
- **Android 14 / 15 被控端兼容**：Android 15 删除了 `SurfaceControl.createDisplay` 等静态方法；服务端在 Android 14+ 优先走 `DisplayManager.createVirtualDisplay` 镜像路径，旧版走 `SurfaceControl`，两条路径都失败时把两边错误写入日志弹窗。
- **极简**：无音频、无码率调节 UI、无帧缓冲/VSYNC 队列、无丢帧追帧、无扫描历史。

## 使用步骤

### A. 传统 5555

1. 目标机与控制端连同一个 Wi-Fi（不要开 AP 隔离）。
2. 目标机开启开发者选项里的 USB 调试，并确认 adbd 监听 `5555` 端口（Android 10 或已执行 `adb tcpip 5555`）。
3. 打开「简控」：点「扫描 ADB 设备」找到目标设备点一下回填，或手动填 IP/端口。
4. 点「连接」；首次（或从 v0.3.4 升级后第一次）在目标机弹窗勾选“始终允许使用这台计算机进行调试”再点“确定”。之后同一台目标机直接连接即可，**不再重复授权**。
5. 若仍弹窗：长按顶部/侧边“拖动”看日志，把标题含 `简控 v0.3.6`、`密钥指纹 …｜本次目标机弹了授权`、`目标机 ADB 授权有效期：adb_allowed_connection_time=…` 的日志截图反馈。

### B. Android 11+ 无线调试随机端口（含 Android 14 / 15）

1. 目标机与控制端连同一个 Wi-Fi。
2. 目标机：开发者选项 → 无线调试 → 打开；点「使用配对码配对设备」，记下弹窗里的 **IP、配对端口、6 位配对码**（弹窗关闭会失效，需重新打开）。
3. 控制端（需 Android 10+）打开「简控」：填目标 IP；在第二行填「配对端口」和「6 位配对码」，点「配对」。
4. 配对成功后，App 会自动用 mDNS 找到该机的**无线调试连接端口**、回填到第一行「ADB端口」并自动连接；若 mDNS 没找到，也可点「扫描 ADB 设备」或手动填连接端口，再点「连接」。
5. 之后每次打开 App 会自动用 mDNS 找一次上次设备的最新连接端口并回填，直接点「连接」即可，**不用重新配对**。
6. 只有换设备 / 目标机“取消配对” / 卸载或清除本 App 数据 / 目标机撤销授权时，才需要重新按 2–4 步配对一次。

### 连接后

- 全屏显示：等比适配、居中、不拉伸；横屏游戏/视频自动横屏；退出游戏回竖屏不再缩成小块。
- 右侧侧边栏：拖动「拖动」手柄移动；「返回 / 主页 / 多任务」注入按键；点「隐藏」缩成可拖动的「按键」标签，点一下恢复。
- 长按顶部说明文字（未连接）或侧边「拖动」/「按键」（连接后）显示日志约 3 秒。
- 返回键断开连接并回到输入面板。

## 从源码构建

```bash
JAVA_HOME=/path/to/jdk17 \
ANDROID_JAR=/path/to/android-36/android.jar \
BUILD_TOOLS=/path/to/build-tools/36.0.0 \
KS=/path/to/your.keystore KS_PASS=... KEY_ALIAS=... KEY_PASS=... \
bash scripts/build.sh
```

- 不设置 `KS` 输出未签名 `简控-v0.3.6-unsigned.apk`；设置后输出已签名 `简控-v0.3.6.apk`。
- 本版构建产物：`build/classes.dex` SHA-256 `3f04abb1648ccf9e994b5e1cd3f633626420afa3428982ee8c9f3bfb32c2f22d`（98,364 字节）；`client/assets/jkc_simple_server.dex` SHA-256 `176eb7917ac9cb12c28d18d06cd296694f26bfc854e3721a35882e905eb2d7d3`（18,920 字节）。

## 仓库结构

```
client/          控制端 Android 工程源码、资源、Manifest（com.jkc.remote.simple）
server/          目标机服务端源码（Server.java / TouchServer.java）
third_party/     curve25519-elisabeth（MIT，纯 Java Edwards25519），仅用于 SPAKE2
scripts/         build.sh、R8 keep 规则（pg_client.pro / pg_server.pro）
tests/           selftest（旧版 mock）+ jvm（配对/TLS/适配/标准 ADB 签名与持久密钥 JVM 自检 + SPAKE2 官方向量）
brand/           图标母版与生成脚本（icon_v0.2.0/）
docs/            版本说明、Android 14/15 兼容性报告、QA 报告、自检报告
```

## 自检结果（v0.3.6）

- SPAKE2：BoringSSL 官方 oracle fuzz 向量 **512/512** 通过。
- JVM 端到端自检 **48/48** 通过：AUTH_SIGNATURE 按 AOSP `adbd_auth_verify` 规则（解析 524 字节 Android 公钥、校验 `n0inv/rr/exponent`、原始 RSA 公钥运算比对 `DigestInfo || token`）通过；确认不是二次哈希的 `SHA1(token)`；错误 token 被拒绝；`verifyKeyPair` 通过；公钥载荷 718 字节；`wasAuthPrompted()` 首次 true / 持久密钥直连 false；mock adbd 两条路径都按 AOSP 规则验签。
- 系统 OpenSSL 3 `RSA_verify(NID_sha1, token, 20, sig, 256, rsa)` 实测：v0.3.6 签名返回 1，v0.3.5 签名返回 0。
- 客户端与服务端 android-34 / android-35 / android-36 编译全部通过。
- APK：`aapt dump badging` versionCode=18 versionName=0.3.6，权限仅 INTERNET，v2/v3 验签通过，16 个文件、无 `lib/` 目录；干净重编 SHA-256 一致。
- **未真机实测**：当前环境无 Android 真机/KVM/模拟器。EMUI 10 上 v0.3.6 是否一次通过、之后不再弹授权，以及 5 组编码器中哪组在该华为机上成功，均需用户装机验证；如仍异常请长按顶部/侧边“拖动”截图日志。使用本项目带来的任何风险由使用者自行承担。

## 安全与设计边界

- 仅申请 `INTERNET` 一项权限；APK 内无第三方投屏/视频引擎、无外部 adb 二进制、无联网到第三方服务。
- 落的盘只有两把 ADB 身份私钥（PKCS#8，App 私有目录）：`jkc_adb_key_v2.bin`（传统 5555 持久密钥，旧 `jkc_adb_key.bin` 升级时删除）与 `jkc_tls_key.bin`（Android 11+ 无线调试配对密钥）；公钥/自签证书每次启动现算；配对码不落盘；可在系统设置清除应用数据删除。
- 自签客户端证书 `CN=jiankong`，有效期至 2049 年。
- 仅面向可信局域网使用；不要在不可信 Wi-Fi 或公网暴露目标机 ADB 端口。
- 本项目不提供声音；不承诺适配所有厂商 ROM；Android 15+ 被控端依赖 `DisplayManager` 镜像路径，详见兼容性报告。
- 第三方代码：`third_party/curve25519-elisabeth`（MIT，Jack Grigg；部分 CC0）；SPAKE2 按 BoringSSL 公开算法独立实现（Apache-2.0 参考，未复制 GPL 代码）；ADB 签名与公钥格式按 AOSP `adb_auth_host.cpp` / `adbd/auth.cpp` 及 AdbLib/dadb 的公开实现对齐，未复制其代码。

## 许可证

[MIT](LICENSE)。图标中 Android 机器人造型仅作示意，Android 为 Google LLC 的商标；本项目与 Google 无关。更详细说明见 [docs/release_v0.3.6.md](docs/release_v0.3.6.md)、[docs/release_v0.3.5.md](docs/release_v0.3.5.md)、[docs/release_v0.3.4.md](docs/release_v0.3.4.md)、[docs/release_v0.3.3.md](docs/release_v0.3.3.md)、[docs/release_v0.3.2.md](docs/release_v0.3.2.md)、[docs/release_v0.3.1.md](docs/release_v0.3.1.md) 与 [docs/android14_15_compatibility_v0.3.0.md](docs/android14_15_compatibility_v0.3.0.md)。
