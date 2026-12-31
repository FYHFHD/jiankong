# 简控 v0.4.1 版本说明

发布日期：2026-12-31
对应 APK：`简控-v0.4.1.apk`（`versionCode 22`，`versionName 0.4.1`，包名 `com.jkc.remote.simple`，minSdk 24 / targetSdk 28，权限仅 `INTERNET`）

## 本版改动（按用户要求更换传声方案）

用户要求：采用另一种免 root 方案，调用系统原生**麦克风接口**来传声，不再用端口传音。

v0.4.1 相对 v0.4.0 的变化：

1. **采集源改为麦克风**：删掉 `REMOTE_SUBMIX` 系统输出采集，服务端新增 `MicCapture.java`，用系统原生 `AudioRecord`：
   - 优先 `MediaRecorder.AudioSource.MIC`（值 1），候选顺序：48000Hz 立体声 → 48000Hz 单声道 → 44100Hz 立体声 → 44100Hz 单声道；
   - 全部失败后再尝试 `AudioSource.DEFAULT`（值 0）48000Hz/44100Hz 单声道兜底；
   - 16-bit PCM，采集成功日志 `[JKC-SIMPLE-AUDIO] mic capture started <rate>Hz <ch>ch source=MIC`；
   - 全部失败日志 `[JKC-SIMPLE-AUDIO] mic capture unavailable (RECORD_AUDIO denied or unsupported): …`，回调 `onMicFailed`，不影响视频/触控/音量同步。
2. **取消独立音频端口 5558，音频复用现有视频 TCP 连接**：
   - `Server.main` 不再调用独立音频监听；`AudioServer.java` 删除。
   - 新增协议包：`S_AUDIO_CONFIG=19`，payload 16 字节 `[4B magic "JKCA"][4B sampleRate][4B channels][4B bits=16]`（`sampleRate=0` 表示麦克风采集不可用）；`S_AUDIO=20`，payload 为原始 PCM 块（每块约 20ms）。
   - `MicCapture` 采集的 PCM 进入 `Session.audioQueue`（`ArrayBlockingQueue`，容量 16 块，满则丢旧块）；`Server.encodeLoop()` 单线程内新增 `pumpAudio()`，在视频/音量包之间发送 `S_AUDIO_CONFIG` 与 `S_AUDIO`，复用会话 `txBuf/out`，避免多线程并发写 socket。
   - 客户端删除音频 socket/连接线程与 `AUDIO_PORT=5558`；在 `readVideoLoop` 解析 `S_AUDIO_CONFIG(19)` 与 `S_AUDIO(20)`：
     - 收到有效头后创建 `AudioTrack`（USAGE_MEDIA、CONTENT_TYPE_MOVIE、流模式）并启动 `jkc-audio-play` 独立播放线程，16 块有界队列缓存 PCM，队列满丢旧块，不阻塞视频读取；
     - 收到 `sampleRate=0` 头时释放 AudioTrack 并记录日志 `目标机麦克风没传出声：系统未授予 RECORD_AUDIO 权限或设备不支持麦克风采集`；
     - 连接断开时 `releaseAudioTrack()` 停止/释放 AudioTrack、清空队列并递增 `audioSessionGen` 让旧播放线程退出。
3. **保留 v0.4.0 双向音量同步**：`S_VOLUME(18)` / `C_VOLUME(4)`、`AudioVolume` 反射 `IAudioService` 读写 `STREAM_MUSIC`、百分比映射、首次不强行改控制端、相同值重复包忽略、900ms 防回声全部不变。

## 权限限制（重要，如实说明）

- 麦克风接口 `AudioSource.MIC` 同样需要 `android.permission.RECORD_AUDIO`。AOSP `services/audioflinger/ServiceUtilities.cpp` 的 `checkRecordingInternal()` 会用 `PermissionController.checkPermission(RECORD_AUDIO, pid, uid)` 检查调用进程权限，并再检查 AppOps。
- AOSP Shell 的 `AndroidManifest.xml`：Android 9 / Android 10 只有 `MANAGE_AUDIO_POLICY`，**没有** `RECORD_AUDIO`；Android 11 起才声明 `RECORD_AUDIO` 与 `CAPTURE_AUDIO_OUTPUT`。因此：
  - **Android 11+ 目标机**：adb shell 的 `app_process` 具备 `RECORD_AUDIO`，麦克风接口可免 root 采集（是否真有麦克风/音频输入看设备硬件）；
  - **Android 9 海信 VIDAA 电视 / Android 10 华为 YAL-AL00**：系统 Shell 通常没有 `RECORD_AUDIO`，`AudioRecord(MIC)` 会被系统以权限拒绝；App 不会闪退/断连，只会在服务端日志写 `mic capture unavailable (RECORD_AUDIO denied or unsupported)`、控制端日志写“目标机麦克风没传出声…”，视频/触控/双向音量同步仍正常。
  - 若目标机是电视且没有可用麦克风输入，即使权限允许也可能只录到静音/极小环境声（这是麦克风方案本身的物理限制）。
  - 如果真机日志确认是 `RECORD_AUDIO` 被拒，非 root 下要真正用麦克风需要给目标机安装一个申请并获批录音权限的小助手 APK（当前版本未做），或对目标机 root/系统授权。

## 验证情况（如实区分）

已完成：

- 服务端/客户端 android-36 SDK 编译、R8 压缩、APK v2/v3 签名通过；证书 SHA-256 `6f0bb5d6710e210ff6f249c4a0c6f474a8efc4561a0703081d4ad11e461da5d9` 与 v0.2.0–v0.4.0 相同（可覆盖安装）。
- JVM 自检 **50/50**、SPAKE2 官方向量 **512/512** 通过。
- APK：versionCode=22 / versionName=0.4.1，大小 **156,923 字节**，SHA-256 `ade229c4a0ffe2f6477a5312fa103b2c7c3f29bfd527677c1b24d0c06d93f3b7`；`build/classes.dex` 102,676 字节 SHA-256 `4314dddffec03cb56747aa494a040e5ca2a56eb65f3017101042f2afb7d77e34`；`client/assets/jkc_simple_server.dex` 27,408 字节 SHA-256 `1d44834123ad77558376c9c4ee43d32cc12bc380d0c3af8c7e6a0c289601c225`。
- 静态核对：已无 `AudioServer`/5558 监听；音频包类型 19/20 编码/解析一致；麦克风候选顺序、失败回调、客户端 AudioTrack 创建/释放、音量同步代码均核对通过。

未完成 / 仍需真机确认：

- 当前环境没有 Android 真机、海信电视或 Android 10 华为真机，**未在真机上实测麦克风采集、AudioTrack 播放与音量同步**。
- 需要用户实测反馈：连电视/手机后看控制端与侧边日志中的 `mic capture started …` 或 `mic capture unavailable …` / `目标机麦克风没传出声…`；若被系统拒绝录音权限，按上面说明需要助手 APK/root 或换 Android 11+ 目标设备。
