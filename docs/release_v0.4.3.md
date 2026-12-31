# 简控 v0.4.3 版本说明

发布日期：2026-12-31
对应 APK：`简控-v0.4.3.apk`（`versionCode 24`，`versionName 0.4.3`，包名 `com.jkc.remote.simple`，minSdk 24 / targetSdk 28）

## 本版改动（按用户要求增加麦克风传音开关）

用户反馈 v0.4.2 的麦克风传音会把目标机周围自己的说话声传到另一台设备，要求做一个可以**关闭/开启麦克风传音**的开关。

### 1. 控制端界面开关
- 连接面板新增 `Switch` 开关：「麦克风传音（开=会传目标机周围声音/说话声；关=不采集）」，显示 `关/开`；
- 连接后的侧边悬浮按键条新增「传声关 / 传声开」按钮，连接中也能随时切换，不必断开重连；
- 开关状态保存到 SharedPreferences 的 `mic_on`，**默认关闭**（升级后首次打开为关，避免误传环境人声）；
- 切换时写日志：`麦克风传音开关：开（目标机会采集周围声音，包括你说话的声音）` / `麦克风传音开关：关（停止采集和播放目标机麦克风声音）`，并弹 Toast 提示；
- 控制端打开时的系统麦克风权限申请（v0.4.2 已有）继续保留。

### 2. 关闭开关时的行为
- 连接前关闭：`doConnect` 跳过「目标机麦克风助手」推送/安装/启动（日志：`麦克风传音开关：关（跳过目标机麦克风助手安装/启动，不采集环境声）`），服务端也不启动 `MicCapture`；
- 连接中关闭：立即 `releaseAudioTrack()` 停止本地播放；通过触控通道发送 `C_AUDIO_MIC=5`（9 字节：`[1B type=5][4B len=4][4B 0]`）到服务端；服务端 `Session.setMicEnabled(false)` 停止 `MicCapture`、关闭回环连接/录音并清空 `audioQueue`；Android 9/10 另外异步执行 `am stopservice -n com.jkc.mic/.MicService` 停掉助手前台服务；视频/触控/音量同步完全不受影响。

### 3. 打开开关时的行为
- 连接前打开：`doConnect` 仅在 `micEnabled=true` 时调用 `prepareTargetMicHelper()`；触控通道连上后立即发 `C_AUDIO_MIC=1`（`[1B type=5][4B len=4][4B 1]`），服务端 `setMicEnabled(true)` 才创建并启动 `MicCapture`；
- 连接中打开：先后台确保 Android 9/10 目标机助手已安装/已启动（`prepareTargetMicHelper()`），再发 `C_AUDIO_MIC=1`；Android 11+ 直接发命令由服务端 `AudioRecord(MIC)` 采集；
- 服务端 `Session.setMicEnabled(true)` 使用 `micGeneration` + 包装 `Sink` 丢弃旧采集线程回调，并设 `micConfigDirty=true` 强制重发 `S_AUDIO_CONFIG`；控制端收到有效配置后重新创建 `AudioTrack` 播放。

### 4. 服务端协议与状态
- `TouchServer` 新增 `C_AUDIO_MIC=5`：`[4B enabled]`，调用 `Server.setMicEnabledFromClient(enabled)`，只切换当前 `Server.currentSession` 的麦克风采集；
- `Session` 麦克风默认状态 `micEnabled=false`、`micState=-2`（disabled）；`run()` 不再自动 `new MicCapture()`；
- `pumpAudio()`：`micState=1` 发有效 `S_AUDIO_CONFIG` + `S_AUDIO`；`micState=-1/-2` 发 `S_AUDIO_CONFIG(rate=0,ch=0,bits=16)` 让控制端释放 `AudioTrack`；`micConfigDirty` 强制在开关切换后重发配置，避免「关→开」后沿用旧配置不重建播放器；
- `S_AUDIO_CONFIG=19` / `S_AUDIO=20` 音视频复用链路、`C_VOLUME=4` / `S_VOLUME=18` 双向音量同步全部保留。

### 5. 兼容性
- Android 9/10 电视/手机：助手 `com.jkc.mic`（`pm install -r -g` 授权）方案不变；关开关时不再安装/启动助手，已安装的助手会被停止；
- Android 11+：服务端直接 `AudioRecord(MIC)`，只受开关控制；
- v0.4.3 控制端始终通过触控通道下发开关状态，服务端默认关闭——即使命令没送达也只会没声音，不会误开麦克风。

## 如实说明

- 开关只控制「目标机麦克风采集/传声」；开启时仍会采集目标机周围环境声（包括你说话声），关闭时完全停止采集与播放，但也就没有远程声音。
- 本次未改「只录系统内录、不收环境人声」的方案（Android 9 电视免 root 无法内录）。

## 验证情况

已完成：
- 服务端/客户端/助手 android-36 SDK 编译、R8、APK v2/v3 签名全部通过；
- 客户端 APK：versionCode 24 / versionName 0.4.3，package com.jkc.remote.simple，权限 INTERNET + RECORD_AUDIO；
- 服务端 dex 字符串核对包含 `mic switch from client`、`mic switch ignored: no active video session`、`mic switch: OFF (capture stopped)`、`mic switch: ON (capturing microphone)`；
- 客户端 dex 字符串核对包含 `mic_on`（开关持久化 key）；
- JVM 自检 50/50、SPAKE2 512/512 通过（上一轮 v0.4.2 相同测试；v0.4.3 仅改 MainActivity 与 Server/TouchServer 开关逻辑，JVM 测试不含 MainActivity）；
- 签名证书 SHA-256 6f0bb5d6710e210ff6f249c4a0c6f474a8efc4561a0703081d4ad11e461da5d9（同 v0.2.0–v0.4.2，可覆盖安装，不卸载/不清数据）。

产物（SHA-256）：
- `简控-v0.4.3.apk`：`9ff9b6607e4a3bbe32ccc5f8bde0c68bf32cf04d6de70ea203ac3562cabbc3cd`
- `build/classes.dex`：`be556e6fb935e1bdb8a2c95338a909d5d6be15889f34506ba6ab321770c0cb8c`
- `client/assets/jkc_simple_server.dex`：`1048b85dd5f57de974b2cc615245acec50810f301128b5d7646630e2e316518f`
- `build/jkc_mic_helper.apk`：`8e62e816dac102ce54cd82d1ab3ea489475d6a9211e9ae66385ef58430ca7fdc`

未完成 / 仍需真机确认：
- 当前环境无 Android 真机/电视，未真机实测开关切换、服务端停止/重启采集、助手停止/重启；
- 建议实测：① 默认关连接 → 无声且日志「麦克风传音开关：关」；② 点「传声关」开 → 安装/启动助手并出声；③ 点「传声开」关 → 立即无声，日志「mic switch: OFF」；④ 再开 → 恢复有声。
