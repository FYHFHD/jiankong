# 简控 v0.4.2 版本说明

发布日期：2026-12-31
对应 APK：`简控-v0.4.2.apk`（`versionCode 23`，`versionName 0.4.2`，包名 `com.jkc.remote.simple`，minSdk 24 / targetSdk 28）

## 本版修复的问题（按用户反馈）

用户反馈两件事：
1. 连接目标机后画面/操作同步，但**声音没有传过来**；
2. **打开 App 时没有弹出麦克风/录音权限授权**。

根因：
- v0.4.1 服务端在目标机上以 ADB Shell（`app_process`）运行，Android 9 海信电视 / Android 10 华为的 AOSP Shell 没有 `RECORD_AUDIO`，`AudioRecord(MIC)` 被系统直接拒绝，所以没有声音；
- v0.4.1 控制端 App 的 `AndroidManifest.xml` 只有 `INTERNET`，也没有运行时权限申请，所以打开时不会弹麦克风授权。

## v0.4.2 改动

### 1. 控制端打开即弹麦克风权限授权（按用户要求）
- `client/AndroidManifest.xml` 新增 `<uses-permission android:name="android.permission.RECORD_AUDIO" />`；
- `MainActivity.onCreate()` 在 `setContentView` 后调用 `requestMicPermissionIfNeeded()`，未授权时 `requestPermissions(RECORD_AUDIO)` 弹出系统授权框；
- `onRequestPermissionsResult()` 把结果写入日志：`本机麦克风权限：已允许/未允许`；
- 拒绝授权也不影响连接画面/触控/音量同步，下次打开会再次检查申请。

### 2. 目标机免 root 获得原生麦克风采集（Android 9/10）
- 新增极小「简控麦克风助手」APK（`helper/`，包名 `com.jkc.mic`，约 12KB，无桌面图标）：
  - 声明 `RECORD_AUDIO`、`INTERNET`、`FOREGROUND_SERVICE`；
  - `MicService` 是导出前台服务，用系统原生 `AudioRecord(MediaRecorder.AudioSource.MIC)` 采集 16-bit PCM；
  - 候选顺序：48000Hz 立体声 → 48000Hz 单声道 → 44100Hz 立体声 → 44100Hz 单声道；
  - 通过 `127.0.0.1:5560` **目标机内部回环**把 PCM 交给目标机上的简控服务端，不开放局域网端口，音频仍复用现有视频 TCP 连接（`S_AUDIO_CONFIG=19` / `S_AUDIO=20`）；
  - 前台服务带低优先级通知「简控麦克风助手：正在采集目标机麦克风声音」，Android 9/10 后台限制下也能持续采集。
- 控制端连接流程（`MainActivity.prepareTargetMicHelper`）：
  1. 通过 ADB 查询目标机 SDK（`getprop ro.build.version.sdk`）；
  2. 若 SDK <= 29：检查 `pm path com.jkc.mic`，未安装则把内置的 `assets/jkc_mic_helper.apk` 推到 `/data/local/tmp/jkc_mic_helper.apk`，执行 `pm install -r -g`（`-g` 自动授予运行时 `RECORD_AUDIO`）；已安装则执行 `pm grant com.jkc.mic android.permission.RECORD_AUDIO` 补授权；
  3. 执行 `am start-foreground-service -n com.jkc.mic/.MicService --es host 127.0.0.1 --ei port 5560`（失败回退 `am startservice`）；
  4. 日志会显示：`目标机 Android API xx：安装并启动免 root 麦克风助手…`、`目标机麦克风助手安装：Success`、`目标机麦克风助手启动：…`、`已连接`；
  5. 若 SDK >= 30：ADB Shell 自带 `RECORD_AUDIO`，跳过助手，服务端直接 `AudioRecord(MIC)`。
- 服务端 `MicCapture.java`：
  - `SDK_INT < 30` 走 `runHelperBridge()`：监听 `127.0.0.1:5560`（20 秒等待助手），读取 16 字节头 `[magic "JKCA"][rate][ch][bits=16]`，有效则回调 `onMicReady(rate,ch)` 并循环 `in.read()` → `sink.offerAudio()`；`rate=0` 或超时/异常回调 `onMicFailed`，写日志：
    - `mic helper bridge listening on 127.0.0.1:5560 sdk=…`
    - `mic helper stream started 48000Hz 2ch source=MIC`
    - `mic helper audio unavailable (rate=0 ch=0 bits=16; RECORD_AUDIO denied or mic missing?)`
    - `mic helper not connected within 20s (is com.jkc.mic installed & granted?)`
  - `SDK_INT >= 30` 保留原有直接 `AudioRecord(MIC)` 逻辑；
  - `stop()` 同时关闭回环监听/连接、停止 AudioRecord，断开连接不残留。
- 视频/触控/音量同步链路不改：`S_AUDIO_CONFIG=19`、`S_AUDIO=20` 仍走 `Server.encodeLoop()` → `pumpAudio()` → 现有视频 socket；控制端 `configureRemoteAudio()` → `AudioTrack` 播放在 v0.4.1 已实现。
- 首连后目标机会多一个无桌面图标的已安装应用「简控麦克风助手」（包名 `com.jkc.mic`，约 12KB）；之后连接跳过 `pm install`，只补 `pm grant` 并启动服务。

## 权限/限制如实说明

- 目标机录音权限来自 ADB 的 `pm install -g` / `pm grant`（免 root，利用 ADB Shell 的包管理权限），不依赖控制端 App 的授权弹窗；
- 控制端 App 的 `RECORD_AUDIO` 弹窗是按用户要求加上；控制端本身不采集麦克风，实际声音由目标机助手采集；
- 采集接口按用户要求是**系统原生麦克风接口（AudioRecord MIC）**：电视/手机必须硬件上有可用麦克风；若电视没有麦克风或麦克风被硬件静音，可能出现无声，此时服务端日志会有 rate=0/采集失败或音频为静音环境声，这是麦克风方案本身的物理限制；
- 回环 `127.0.0.1:5560` 只在目标机内部，不监听 `0.0.0.0`，不新增局域网音频端口；音频包复用现有视频 TCP 连接；
- 如果目标机系统阻止 `pm install`（极少数定制电视），日志会显示「目标机麦克风助手安装：Failure […]」，此时不会闪退/断连，画面触控正常，需换设备或手动安装；
- 控制端 `RECORD_AUDIO` 权限为普通/危险权限，安装时系统会列出麦克风权限；按用户要求打开即申请。

## 验证情况（如实区分）

已完成：
- 服务端/客户端/助手 `android-36` SDK 编译、R8、APK v2/v3 签名全部通过；
- 助手 APK：`com.jkc.mic`，12,432 字节，v2/v3 签名验证通过，`aapt dump badging` 确认包名/版本/权限/服务声明；
- 客户端 APK：versionCode 23 / versionName 0.4.2，权限 `INTERNET` + `RECORD_AUDIO`，内置 `assets/jkc_mic_helper.apk` 与 `assets/jkc_simple_server.dex`；
- 服务端 dex 确认包含 `127.0.0.1`、`5560`、`mic helper bridge/stream` 日志字符串；
- JVM 自检 **50/50**、SPAKE2 官方向量 **512/512** 通过；
- 签名证书 SHA-256 `6f0bb5d6710e210ff6f249c4a0c6f474a8efc4561a0703081d4ad11e461da5d9`（与 v0.2.0–v0.4.1 一致，可覆盖安装，不要卸载/清数据）。

产物（SHA-256）：
- `简控-v0.4.2.apk`：165,186 字节，`fcce56fb863b3445cff1367ca0f5431bdb2e09a5a93c9b0b23dfba81e324aead`
- `build/classes.dex`：105,012 字节，`a5f00b647af8a3cbb799462b2cec48060fdeab07a227f3ae7553c3c91d7b3524`
- `client/assets/jkc_simple_server.dex`：29,292 字节，`1218e803fdfc3aa4d605681b1bf03c1614b035ac86912425cf5a9ebf67761903`
- `build/jkc_mic_helper.apk`：12,432 字节，`8e62e816dac102ce54cd82d1ab3ea489475d6a9211e9ae66385ef58430ca7fdc`

未完成 / 仍需真机确认：
- 当前环境没有 Android 真机 / 海信 Android 9 电视 / 华为 Android 10 真机，**未真机实测**：助手在电视/华为上的 `pm install`、`am start-foreground-service`、AudioRecord 采集、回环传输与 AudioTrack 播放；
- 用户实测时看到控制端日志（长按顶部/按键区约 3 秒）：
  - `目标机麦克风助手安装：Success` / `目标机麦克风助手启动：…`
  - 服务端 `mic helper stream started 48000Hz 2ch source=MIC`
  - 控制端出现 `本机麦克风权限：已允许`；
  若失败，日志会给出具体失败行（安装 Failure / mic helper audio unavailable / mic helper not connected）。
