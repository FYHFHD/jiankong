# 简控 v0.4.0 版本说明

发布日期：2026-12-31
对应 APK：`简控-v0.4.0.apk`（`versionCode 21`，`versionName 0.4.0`，包名 `com.jkc.remote.simple`，minSdk 24 / targetSdk 28，权限仅 `INTERNET`）

## 本版新增

用户确认 v0.3.8 已修好电视连接/显示问题后，要求增加两项能力：

1. **把目标机的声音传到控制端播放**（手机、电视等设备都尽量支持）；
2. **双向音量同步**：按任一台设备的音量键，另一台设备的媒体音量按比例跟着调节。

## 实现方式

### 1. 声音传输（独立 TCP 5558）

- **目标机 `AudioServer.java`**：在视频端口（默认 5556）+2 即 **5558** 监听；客户端连上后按顺序尝试 `AudioRecord(REMOTE_SUBMIX=8)`：
  - 48000Hz 立体声 → 44100Hz 立体声 → 48000Hz 单声道 → 44100Hz 单声道，全部 16-bit PCM；
  - 成功后先发 16 字节大端头：`[4B magic "JKCA"][4B sampleRate][4B channels][4B bits=16]`，随后循环 `AudioRecord.read()` 把原始 PCM 通过 socket 发给控制端；
  - 若系统拒绝采集（`SecurityException` / `startRecording` 失败 / `AudioRecord` 未初始化），仍发 16 字节头但 `sampleRate=0`，写日志 `[JKC-SIMPLE-AUDIO] audio capture unavailable (REMOTE_SUBMIX denied or unsupported): …`，然后关闭本次音频连接；**不影响视频/触控会话**。
- **控制端 `MainActivity.audioLoop()`**：首次收到 `S_CONFIG` 后在后台连目标机 5558（最多重试 20×150ms），读 16 字节头：
  - 头有效则创建 `AudioTrack`（`USAGE_MEDIA`、`CONTENT_TYPE_MOVIE`、流模式、20ms 块），`play()` 后循环 `read → write` 播放；
  - 头中 `sampleRate=0` 时只记录日志：`目标机没有传声音：系统不允许采集（Android 11+ 才免 root 采集系统声音；Android 9/10 需系统权限）`，不提示断连；
  - 断开连接时关闭音频 socket 并 `stop/release` AudioTrack。

### 2. 双向音量同步（百分比映射，`STREAM_MUSIC`）

- **协议**：
  - 服务端 → 控制端（视频通道 5556）：`S_VOLUME=18`，payload 8 字节 `[4B cur][4B max]`。
  - 控制端 → 服务端（触控通道 5557）：`C_VOLUME=4`，payload 8 字节 `[4B level][4B max]`。
- **服务端 `AudioVolume.java`**：通过 `ServiceManager.getService("audio")` + `IAudioService$Stub.asInterface` 反射调用 `getStreamVolume(3)`、`getStreamMaxVolume(3)`、`setStreamVolume(3, index, 0, "com.android.shell")`（`STREAM_MUSIC=3`），adb shell 进程具备 `MANAGE_AUDIO_POLICY` 且普通媒体流设置无需额外运行时权限。
  - 在 `Server.encodeLoop()` 内每 250ms 读取一次目标机音量，一旦 `(cur,max)` 变化就发 `S_VOLUME`；
  - `TouchServer.handle()` 收到 `C_VOLUME` 后按 `target = round(level/max * targetMax)` 等比换算并写目标机音量。
- **控制端**：用 `AudioManager` 每 250ms 轮询本机 `STREAM_MUSIC`，检测到用户按音量键变化时发 `C_VOLUME`；收到 `S_VOLUME` 时按比例设置本机媒体音量（`setStreamVolume(..., 0)` 不弹系统音量条）。
  - **首次不强行改控制端音量**：`S_VOLUME` 第一个包仅记录目标机当前档位，避免目标机原本静音/低音量时控制端一连接就被压到 0 听不到声音；之后任一端按音量键发生变化才双向同步；相同 `(level,max)` 的重复包直接忽略（例如编码器切换重发初始音量时不会误改本机音量）。
  - **防回声**：控制端设置远端同步值后 900ms 内不回发 `C_VOLUME`，避免两端来回覆盖。

## 兼容性与权限限制（重要，如实说明）

- **能直接传系统声音的目标机：Android 11 及以上**。AOSP Shell 的 `AndroidManifest.xml` 从 Android 11（`android-11.0.0_r1`）起才声明 `RECORD_AUDIO`（第 183 行）与 `CAPTURE_AUDIO_OUTPUT`（第 315 行）；`AudioRecord(REMOTE_SUBMIX)` 在 Android 11+ 的 adb shell（uid 2000）下可免 root 采集系统播放声音。
- **Android 9 / Android 10 目标机（包括用户的海信 VIDAA 安卓 9 电视、华为 YAL-AL00 安卓 10 手机）**：AOSP Shell 清单只有 `MANAGE_AUDIO_POLICY`，没有 `RECORD_AUDIO` 和 `CAPTURE_AUDIO_OUTPUT`；`AudioRecord(REMOTE_SUBMIX)` 会被系统 `recordingAllowed/captureAudioOutputAllowed` 拒绝。本版仍会按顺序尝试并在日志中明确写出失败原因，不会导致连接断开或黑屏；此时**视频、触控、双向音量同步仍正常**。如果该电视/手机厂商 ROM 给 Shell 额外授予了权限则可能例外，需真机日志确认。
- **音量同步**主要针对 Android 媒体音量（`STREAM_MUSIC`）；若电视遥控器音量键由电视 MCU/功放硬件直接处理、不改变 Android 媒体音量档位，则服务端轮询不到变化，无法同步该硬件音量，需要电视系统把音量事件交给 Android 媒体卷。

## 验证情况（如实区分）

已完成：

- 服务端/客户端 android-36 SDK 编译、R8 压缩、APK v2/v3 签名通过；证书 SHA-256 `6f0bb5d6710e210ff6f249c4a0c6f474a8efc4561a0703081d4ad11e461da5d9` 与 v0.2.0–v0.3.8 相同（可覆盖安装）。
- JVM 自检 **50/50**、SPAKE2 官方向量 **512/512** 通过（v0.4.0 未改 ADB/配对逻辑）。
- APK：versionCode=21 / versionName=0.4.0，大小 **156,923 字节**，SHA-256 `4641f6ee55c400108c44897ee8f670cfbd182351874771b15cbd571521d49a81`；`build/classes.dex` 102,684 字节 SHA-256 `30acd0bbb211bd6f86ff1d63f5548f5f57d414e16ebd9ed2136f1c9305089f02`；`client/assets/jkc_simple_server.dex` 27,636 字节 SHA-256 `426c07e981b19a67ac18f763335d3f5e1e59abb769b9272d325e8163fea488c8`。
- 静态核对：`S_VOLUME=18` 8 字节包与客户端解析一致；`C_VOLUME=4` 8 字节包与 `TouchServer` 解析一致；服务端音频端口 = 视频端口+2，客户端常量 5558 对应；`AudioRecord` 候选顺序与失败时 rate=0 头路径存在；客户端 AudioTrack 创建/释放、首次音量不强行设置、900ms 防回声逻辑存在。

未完成 / 仍需真机确认：

- 当前环境没有 Android 真机、海信电视或 Android 10 华为真机，**未在真机上实测** AudioRecord/AudioTrack 出声与双向音量同步。
- 需要用户实测反馈：
  - Android 11+ 目标机：连接后是否出声、日志是否有 `声音已开启`；按两端音量键是否联动；
  - 海信 VIDAA 安卓 9 电视 / 华为 YAL-AL00 安卓 10：日志是否出现 `audio capture unavailable` 与客户端“目标机没有传声音…”（按 AOSP 权限判断大概率出现）；音量同步是否仍联动。若出现其它异常，请长按「拖动」/「按键」截日志反馈。
