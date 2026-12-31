# 简控 v0.3.5 发布说明（2026-12-31）

产物：`简控-v0.3.5.apk`（148,731 字节，SHA-256 `a5ba08f5330622cfe2db397073a017e5a04659649480aec54c22752f42d1d3e3`）
版本：`versionCode 17` / `versionName 0.3.5`，包名 `com.jkc.remote.simple`，minSdk 24，targetSdk 28
签名：与 v0.2.0–v0.3.4 同一证书（SHA-256 `6f0bb5d6…61da5d9`），可直接覆盖安装。

## 1. 用户反馈与真机证据

v0.3.4 交付后用户安装测试仍反馈“还是会出现一直重复问题”，并给出两张新截图：
- 控制端日志 18:31:30：`ADB 已连接（传统明文）：device::ro.product.name=YAL-AL00;...ro.product.device=HWYAL;...`，随后推送 dex、启动服务端；服务端日志：`sdk=29 release=10 device=HUAWEI YAL-AL00`、`display 1080x2336`、`encoder failed via auto-default(nobitrate)@configure: android.media.MediaCodec$CodecException`，最终顶部显示“已断开”。
- 目标机再次弹出“是否允许 USB 调试？”，指纹仍为 `6F:B7:B0:80:CB:E3:E9:F4:BF:E2:1C:40:A0:15:42:D1`，已勾选“始终允许使用这台计算机进行调试”。
- 结论：走的是 **Android 10 传统明文 5555**（不是无线调试配对）；控制端密钥指纹稳定未变，但目标机仍不认可保存的密钥；同时服务端在该华为 API 29 机型上编码器 configure 失败导致连接很快断开、用户需要反复点“连接”。

在 v0.3.4 已核对 AOSP `auth.cpp` / `AdbDebuggingManager.java` 的基础上，v0.3.5 对剩余可能原因同时做了封堵（未真机实测，需用户装机验证）：

## 2. 修复内容

### 2.1 清理并换用全新标准格式 5555 密钥（v2）
- 旧 `jkc_adb_key.bin` 不再使用，升级后启动时删除；新密钥文件为 `jkc_adb_key_v2.bin`。
- 公钥注释从 `jiankong` 改为标准 `user@host` 形式 `jiankong@android`（AOSP `CalculatePublicKey` 即 `base64 + " login@hostname"`），公钥载荷 718 字节（700 b64 + 空格 + 16 注释 + NUL）。
- 如果旧密钥本身存在“指纹不变但签名永远不过”的密钥特例问题，换 v2 新密钥直接绕开。

### 2.2 签名改为与 AOSP `adb_auth_sign` / libadb 完全一致的手工 PKCS#1 实现
- `AdbCrypto.signToken` 不再走 `Signature.getInstance("SHA1withRSA")`，改为：`SHA1(token)` + SHA-1 DigestInfo 前缀 + PKCS#1 v1.5 填充（0x00 0x01 0xFF… 0x00）+ `Cipher("RSA/ECB/NoPadding")` 私钥运算，与官方 adb 和已在 Android 上广泛使用的 libadb `AndroidPubkey.adbAuthSign` 一致。
- 新增 `AdbCrypto.verifyKeyPair(KeyMaterial)`：加载/生成密钥后立即用私钥签名、公钥验签自检；失败则抛出并触发重新生成，杜绝“公私钥不匹配但指纹稳定”的坏密钥文件。
- 加载密钥时优先从 `RSAPrivateCrtKey` 直接取 `modulus / publicExponent`，仅不支持 CRT 接口的实现才回退解析 PKCS#8。

### 2.3 目标机 ADB 授权有效期设为永不过期
- Android 10 默认 `adb_allowed_connection_time = 604800000`（7 天），到期后 `AdbKeyStore.filterOutOldKeys()` 会把密钥从 `adb_keys` 删除并要求重新授权。
- 连接成功后通过已授权 shell 执行 `settings put global adb_allowed_connection_time 0`（= 永不过期），并把 `settings get` 结果写入日志（`目标机 ADB 授权有效期：adb_allowed_connection_time=…`）。

### 2.4 复用已授权的 ADB 连接，不再每次点“连接”都重新认证
- `SelfAdb.isConnected()` 新增；`MainActivity.doConnect` 若当前 `adb` 仍存活且 IP/端口相同，直接复用这条已授权连接，只重启服务端/视频会话，不新建 TCP 认证；切换 IP 或销毁时关闭旧连接。
- 日志明确区分本次是否触发授权：`密钥指纹 …｜本次目标机弹了授权` 或 `密钥指纹 …｜目标机已认可保存密钥（未弹授权）`，启动日志与面板标题显示 **v0.3.5**，便于一眼确认安装版本与密钥是否变化。

### 2.5 修复华为 Android 10 服务端编码器 configure 失败（截图中“已断开”的直接原因）
- 截图显示旧版 `auto-default(nobitrate)@configure: CodecException`：最优先的编码模式没有写 `KEY_BIT_RATE`，EMUI 10 / OMX 编码器缺码率会直接 configure 失败。
- v0.3.5 所有编码模式都显式写入码率，并按兼容性依次尝试 5 组：`CBR-8M-essential-60fps`（仅必要键）→ `CBR-8M-baseline-60fps` → `CBR-60M-high-60fps`（完整版曾在该机验证过的 60M CBR High 配置）→ `CBR-8M-high-60fps` → `CBR-8M-default-30fps`。
- Android 14 以下不再尝试不存在的 `DisplayManager.createVirtualDisplay` 镜像方法，直接走 `SurfaceControl`，去掉误导性的“DisplayManager mirror unavailable”日志；编码器报错改用 `describe(t)` 输出完整原因。

### 2.6 冗余代码与无用循环清理
- 删除未使用的 import：`MainActivity` 的 `ViewTreeObserver`、`AdbCrypto` 的 `KeyManagementException`、`AdbSpake2` 的 `Arrays`。
- 删除未使用的 `AdbCrypto.sha256()`、未使用的 `SelfAdb(Listener)` 单参构造、JVM 测试里未被调用的 `rsaPub()` 死桩。
- 启动时一次性删除旧 `jkc_adb_key.bin`（直接 `File.delete()`，不是循环）；旧版 raw UDP mDNS 循环、旧密钥清理循环、重复布局 post 已在 v0.3.4 清掉，本版复核无残留。
- 其余循环均为必要：ADB 包头/负载读取、流控写、视频/触控/日志线程、扫描 600 个地址与端口探测、编码器 5 组候选。

## 3. 升级后会发生什么（重要）

- 因为换用全新 v2 密钥，**覆盖安装 v0.3.5 后第一次连接还会弹一次“是否允许 USB 调试”**：请勾选“始终允许使用这台计算机进行调试”并点“确定”。这一次是让目标机登记新的 `jiankong@android` 格式 v2 公钥；之后 app 会把授权有效期设为 0 并复用存活连接。
- 若之后仍弹窗，请长按顶部/侧边“拖动”抓日志截图：日志会直接显示 `本次目标机弹了授权` 还是 `目标机已认可保存密钥（未弹授权）`，以及 `adb_allowed_connection_time=` 的值和密钥指纹，可据此进一步定位。

## 4. 验证（未真机实测）

- JVM 自检 **46/46** 通过：新增手工 `adb_auth_sign` 签名被 `SHA1withRSA` 验签通过、密钥自检通过、公钥载荷 `base64 + " jiankong@android" + NUL`（718 字节）、首次连接 `wasAuthPrompted=true` / 持久密钥直连 `wasAuthPrompted=false`；mock adbd 用真实公钥验证客户端 AUTH_SIGNATURE；SPAKE2 官方向量 **512/512**。
- client / server 在 android-34、android-35、android-36 `android.jar` 下编译通过（rc=0）。
- APK：`aapt dump badging` versionCode=17 / versionName=0.3.5，权限仅 `INTERNET`，v2/v3 验签通过，16 个文件、无 `lib/`；`classes.dex` 98,204 字节（SHA-256 `ea74fd16…80f0a4`）；`jkc_simple_server.dex` 18,920 字节（SHA-256 `176eb791…eb2d7d3`）；干净重编 SHA-256 一致。
- **未真机实测**：当前环境无 Android 真机/模拟器；EMUI 10 是否接受 `settings put global adb_allowed_connection_time 0`、编码器 5 组候选中哪一组成功、重复授权是否彻底消失，均需用户安装后验证。
