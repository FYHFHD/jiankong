# 简控 v0.4.4 版本说明

对应 APK：`简控-v0.4.4.apk`（`versionCode 25`，`versionName 0.4.4`，包名 `com.jkc.remote.simple`，minSdk 24 / targetSdk 28，权限 `INTERNET` + `RECORD_AUDIO`）

## 修复：麦克风传音开启后不再自动关闭

v0.4.3 用户反馈：连接后打开「传音」，检测到说话人声/环境声音时传音会自动关闭，需要每次重新打开。v0.4.4 对整条音频链路做了处理，保证**只要用户不手动关闭，传音开关始终保持开启**：

- **控制端只接受用户手动关闭**：`setMicEnabled(false, userAction=false)` 这类非用户触发的关闭请求全部忽略；UI 开关和侧边「传声开/关」是唯一切换入口，状态写入 SharedPreferences `mic_on`。
- **服务端不再因采集失败自动关停**：`Session.setMicEnabled(false)` 仅在收到客户端 `C_AUDIO_MIC=0` 用户关闭命令时执行；`MicCapture` 失败/被系统中断时保持 `micEnabled=true`，1.2 秒后自动重建 `MicCapture` 并重启采集，日志标记 `switch stays ON, auto-retry`。
- **检测到人声/系统抢占也不关**：取消任何基于人声/环境声的自动关闭逻辑（v0.4.3 本身没有 VAD 代码，本次进一步用“仅用户可关闭”的硬约束封死所有自动关闭路径）；`MicCapture` 增加数字静音检测：原本有声音、随后连续 2.5 秒全零（系统语音助手/语音检测抢占麦克风或隐私静音的典型表现）视为采集中断，回调失败并自动重启采集，但不修改开关状态。
- **Android 9/10 助手自动恢复**：`MicService` 返回 `START_STICKY`，被系统回收后自动重建；服务端发 `S_AUDIO_CONFIG(rate=0)` 时控制端保持「传声开」，自动重新 `prepareTargetMicHelper()`（安装/启动助手）并重发 `C_AUDIO_MIC=1`。
- **看门狗兜底**：控制端连接后启动 `jkc-mic-watchdog`，若开启传音时超过 12 秒没有收到任何 `S_AUDIO` 音频包，只触发自动重连恢复（重启助手/重发开启命令），绝不把开关置回关。
- **音频播放不自动销毁**：`S_AUDIO_CONFIG(rate=0)` 只释放当前 `AudioTrack` 并等待自动重连，`micEnabled` 与 UI 状态保持开启；恢复后重新创建 `AudioTrack` 继续播放。
- 日志/Toast 文案更新为「麦克风传音已开启（不会自动关闭，需手动关闭）」；开关说明更新为「开=持续传周围声音/说话声，不会自动关闭；需手动关」。

## 兼容性与升级

- 与 v0.2.0–v0.4.3 使用同一签名证书（SHA-256 `6f0bb5d6710e210ff6f249c4a0c6f474a8efc4561a0703081d4ad11e461da5d9`），**可直接覆盖安装，不需要卸载，也不会清除已保存的 ADB 密钥/配对数据**。
- 仍只支持 Android 7.0+ 控制端；目标机 Android 9/10 使用内置「简控麦克风助手」，Android 11+ 由服务端 `AudioRecord(MIC)` 直接采集；音频继续复用视频 TCP 连接，不新增音频端口。
- 已知限制：开启传音后采集的是目标机麦克风能听到的环境声，包含用户说话声，这是免 root 麦克风方案的物理限制；本版保证不会因此自动关闭，若不想传人声请手动关闭开关。

## 自检结果

- 客户端/服务端/助手 android-36 SDK 编译通过，R8 压缩通过；APK v2/v3 签名校验通过。
- JVM 自检 **50/50** 通过，SPAKE2 官方 oracle 向量 **512/512** 通过（JVM 自检不含 MainActivity / Server / MicCapture 等 Android 类）。
- 客户端 APK：versionCode 25 / versionName 0.4.4，大小 **169,282 字节**，SHA-256 `7a3c5530f238408b4c1f9637c8a103b827b22229e508f822b529db72bd97b51c`。
- 构建产物：`build/classes.dex` 110,016 字节 SHA-256 `0e9ff9a92f0c79b645406d3d4b1cded96669af8c2f84a54cbd224a03743c0d68`；`client/assets/jkc_simple_server.dex` 32,028 字节 SHA-256 `7971c631e13dbce657602d154a4818b03faebfe7142b52e9dddb75f5d3d75566`；`build/jkc_mic_helper.apk` 12,432 字节 SHA-256 `03027a52087dc026c0012ceab8702438cc603a807336b6237367e66f8efb62be`。
- **未真机实测**：当前环境没有 Android 真机/Android 9 电视/模拟器；不自动关闭、数字静音自动重启、看门狗重连、助手重启需用户安装到真机确认。使用本项目带来的风险由使用者自行承担。
