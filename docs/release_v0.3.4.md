# 简控 v0.3.4 发布说明（2026-12-31）

产物：`简控-v0.3.4.apk`（148,731 字节，SHA-256 `a3463ffcdc5e4d15db4dfccd8d98a8bfc29de9a20ab6c04a81fcf6c10091628e`）
版本：`versionCode 16` / `versionName 0.3.4`，包名 `com.jkc.remote.simple`，minSdk 24，targetSdk 28
签名：与 v0.2.0–v0.3.3 同一证书（SHA-256 `6f0bb5d6…61da5d9`），可直接覆盖安装。

## 1. 真机证据与根因

用户新截图确认：
- 控制端界面填的是 `192.168.1.15` + `5555`，日志显示 v0.3.3 启动并查找 mDNS；说明实际走的是**传统明文 5555**，不是 Android 11+ 无线调试 6 位配对码配对。
- 目标机弹出“是否允许 USB 调试？这台计算机的 RSA 密钥指纹如下……”，已勾选“始终允许使用这台计算机进行调试”，点确定后能连上；但下次连接仍重复弹同一个授权弹窗。

对照 AOSP 实现排查：
- adbd 对 `AUTH_RSAPUBLICKEY` 的处理是 `t->auth_key = std::string(p->payload.data())`（截到 NUL），交给框架 `AdbDebuggingManager` 弹窗并写入 `adb_keys`；之后每次连接，客户端先回 `AUTH_SIGNATURE`，adbd 用 `adb_auth_verify()` 遍历 `adb_keys`：`Split(public_key, " \t")` 取 `split[0]`，`b64_pton` 解出 524 字节 Android 公钥，再用 `RSA_verify(NID_sha1, token, sig)` 验证。验证失败才会再次下发 token，客户端随后发送 `AUTH_RSAPUBLICKEY`，框架**无条件**再次弹授权。
- v0.2.0–v0.3.3 的 `AdbCrypto.authPayload` 只有 `base64 + NUL`，**缺少官方 adb 公钥行里的空格与注释（`user@host`）**；官方 adb 与 libadb 都是 `base64 + " " + name + NUL`。缺少空格时，部分 ROM 的 key 持久化/解析链路（如截图中的 EMUI/HarmonyOS 类弹窗样式）无法在下次连接用该公钥通过 `AUTH_SIGNATURE`，于是“始终允许”形同虚设、每次重新弹窗。
- 已用 OpenSSL / Python cryptography 验证客户端 `SHA1withRSA` 签名与 524 字节 Android 公钥编码（n0inv、rr、e）本身正确，排除签名算法问题；问题集中在公钥行格式与 ROM 持久化兼容性。

## 2. v0.3.4 修复

- `AdbCrypto.KeyMaterial`：`authPayload` 与 `pairPayload` 统一为标准 adb 公钥行 `base64 + " jiankong" + "\0"`（710 字节），与官方 adb、libadb 的 `encodeWithName` 一致。
- 新增 `AdbCrypto.keyFingerprint(KeyMaterial)`：计算 Android 524 字节公钥的 MD5，格式与目标机 USB 调试授权弹窗一致（`XX:XX:…`）；连接成功后写入日志：`ADB 已连接（传统明文 5555，复用已保存密钥）密钥指纹 …`，用于核对每次是否复用同一把密钥（旧文件 `jkc_adb_key.bin` 保留不变）。
- 启动日志区分两件事：已保存 5555 授权密钥 / 无线调试尚未配对（明确“仅用 5555 端口时无需配对”）；保存端口为 5555 时启动不再自动跑 mDNS，避免“mDNS 开始查找无线调试端口”的日志误导用户以为又要配对。
- 覆盖安装后旧密钥文件仍在（指纹不变），但目标机 `adb_keys` 里旧的“无注释公钥行”可能已失效/无法匹配：**升级后第一次连接可能还需要再勾选一次“始终允许”并确定**，让目标机按新的标准格式重新登记同一指纹公钥；之后应直接通过签名验证，不再弹窗。

## 3. 冗余代码清理（用户点名）

- 移除 v0.3.3 实验性的内置原始 UDP mDNS 查询（约 250 行）及 `CHANGE_WIFI_MULTICAST_STATE` 权限、`MulticastLock`；回到仅 `INTERNET` 权限。无线调试继续使用系统 `NsdManager` 发现 `_adb-tls-connect._tcp`，保留“配对成功后自动发现连接端口并自动连接”。
- 删除不再使用的 `ViewportFit.place()`（挖孔安全区 fit 方案，已被 `fullPlace` 全屏铺满替代）及对应 4 项 JVM 测试；`fullPlace` 计算 cover 尺寸时加 `1e-6` 修正浮点误差，1080×2400 屏幕返回精确 `{ -15, 0, 1110, 2400 }`（不再出现 2401 像素的 1px 溢出）。
- 删除 `MainActivity.onCreate` 里清理旧版 `jkc_adbkey*` 文件的循环（早已无旧文件）。
- `scheduleSurfaceLayout()` 从 4 次布局请求（立即 + post + 120ms + 350ms）简化为单次 `root.requestLayout()`，由 `FitFrameLayout.onMeasure/onLayout` 同步计算。
- 启动时保存端口为 5555 不再跑无用的 mDNS 自动发现延时任务。
- 移除后重新核对：`AdbCrypto` 的临时密钥兜底仍保留，仅用于无 `plainKeyFile` 的 JVM/TLS 测试构造，不影响正式路径。

## 4. 验证（未真机实测）

- JVM 自检 **42/42** 通过；SPAKE2 BoringSSL 向量 **512/512**；新增公钥载荷格式（710 字节、` jiankong\0` 结尾）、指纹长度/稳定性断言。
- client / server 在 android-34、android-35、android-36 的 `android.jar` 下编译通过。
- APK：`classes.dex` 96,040 字节（较 v0.3.3 的 100,388 缩小 4,348 字节），APK v2/v3 验签通过，16 个文件、无 `lib/`，权限仅 `INTERNET`，干净重编 SHA-256 一致。
- **未真机实测**：当前环境无 Android 真机/模拟器。修复依据是 AOSP 协议与真实截图证据；是否彻底解决目标机（EMUI/HarmonyOS 类系统）的重复 USB 调试授权弹窗需要用户装机验证。若仍弹窗，请长按顶部文字或侧边“拖动”3 秒抓日志，核对：① 每次连接日志中的“密钥指纹”是否与目标机弹窗一致且不变；② 是否已出现“ADB 已连接（传统明文 5555，复用已保存密钥）”。若指纹每次变化说明密钥文件未保留（例如被清理/换安装包），若指纹一致但仍弹授权，则需进一步看目标机 `adb_allowed_connection_time` 或 ROM 对 `adb_keys` 的处理。
