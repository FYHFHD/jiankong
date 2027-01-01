# 简控 v0.4.5 版本说明

对应 APK：`简控-v0.4.5.apk`（`versionCode 26`，`versionName 0.4.5`，包名 `com.jkc.remote.simple`，minSdk 24 / targetSdk 28，权限 `INTERNET` + `RECORD_AUDIO`）

## 修复：删除底层自动检测/自动重启，传音开关完全由用户控制

用户反馈 v0.4.4 开启传音后「前面会有几段声音，然后后面就直接没了」，怀疑只删了显示、底层检测服务未删。排查确认根因是 v0.4.4 在 `MicCapture` 里新增的数字静音检测：一旦收到过非零 PCM，随后连续 2.5 秒全零（用户停止说话/环境安静，或系统静音）就判定采集中断并退出采集循环；上层 1.2 秒自动重启、控制端 1.3 秒自动恢复/12 秒看门狗会反复停采、重启助手与 `AudioTrack`，导致声音几段后消失。

v0.4.5 将底层自动逻辑全部删除：

- **`MicCapture.java` 删除数字静音检测**：移除 `hasNonZeroPcm()`、`sawSignal`、`zeroSinceNs`、`failureReported` 与 2.5 秒全零判失败逻辑；`runDirect()` 与 `runHelperBridge()` 采集到 PCM 就原样 `offerAudio`，只在用户关闭开关或连接断开时停止。不做任何人声、静音、环境噪音检测。
- **服务端删除自动重启**：`Session` 移除 `micRestartScheduled`、`startMicLocked()`、`scheduleMicRestartLocked()` 与 `jkc-mic-auto-retry` 线程；`C_AUDIO_MIC=1` 启动一次采集后持续运行，只有 `C_AUDIO_MIC=0` 才停止。采集真实失败时仅记录 `micState=-1` 并置空 `micCapture`，开关保持开；用户手动关掉再开（或重连）即可重新启动。
- **控制端删除自动恢复与看门狗**：移除 `micRecoverScheduled`、`lastMicRecoverAt`、`lastAudioRxAt`、`startMicWatchdog()`、`scheduleMicRecover()`；收到 `S_AUDIO_CONFIG(rate<=0)` 时保持 `micEnabled=true` 与 UI「传声开」，仅释放当前 `AudioTrack` 并提示「目标机麦克风暂时没出声：开关仍保持开启（不自动关闭）；可手动关掉再开启重试」，不重发命令、不重启助手。
- **助手恢复 `START_NOT_STICKY`**：`MicService` 不再被系统回收后自动重建。
- 保留用户硬约束：`setMicEnabled(false, userAction=false)` 的非用户关闭请求直接忽略；唯一切换入口仍是连接面板开关与侧边「传声开/关」按钮。

## 兼容性与升级

- 与 v0.2.0–v0.4.4 使用同一签名证书（SHA-256 `6f0bb5d6710e210ff6f249c4a0c6f474a8efc4561a0703081d4ad11e461da5d9`），**可直接覆盖安装，不需要卸载，也不会清除已保存的 ADB 密钥/配对数据**。
- 仍只支持 Android 7.0+ 控制端；目标机 Android 9/10 使用内置「简控麦克风助手」，Android 11+ 由服务端 `AudioRecord(MIC)` 直接采集；音频继续复用视频 TCP 连接，不新增音频端口。
- 已知限制：开启传音后采集的是目标机麦克风能听到的环境声，包含用户说话声，这是免 root 麦克风方案的物理限制；本版不做任何内容判断，不想传时手动关闭开关即可。

## 自检结果

- 客户端/服务端/助手 android-36 SDK 编译通过，R8 压缩通过；APK v2/v3 签名校验通过。
- JVM 自检 **50/50** 通过，SPAKE2 官方 oracle 向量 **512/512** 通过（JVM 自检不含 MainActivity / Server / MicCapture 等 Android 类）。
- 客户端 APK：versionCode 26 / versionName 0.4.5，大小 **165,186 字节**，SHA-256 `0a1b3ff8a1e53757ed61a168b879be92689d44488e76c3900dd5147538a73ade`。
- 构建产物：`build/classes.dex` 108,612 字节 SHA-256 `816db5946c7c880746f813ce734263dc170eccdf644b59dfd5d9b80f9597295b`；`client/assets/jkc_simple_server.dex` 30,468 字节 SHA-256 `da4a0a4c02af1658e9ef465a3c645ca1911a7a65fa928dd3c59f3dc755d0a0bd`；`build/jkc_mic_helper.apk` 12,432 字节 SHA-256 `8e62e816dac102ce54cd82d1ab3ea489475d6a9211e9ae66385ef58430ca7fdc`。
- **未真机实测**：当前环境没有 Android 真机/Android 9 电视/模拟器；传音持续输出与手机/电视不同设备的麦克风采集效果需用户安装到真机确认。使用本项目带来的风险由使用者自行承担。
