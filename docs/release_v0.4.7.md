# 简控 v0.4.7 版本说明

对应 APK：`简控-v0.4.7.apk`（`versionCode 28`，`versionName 0.4.7`，包名 `com.jkc.remote.simple`，minSdk 24 / targetSdk 28，权限 `INTERNET` + `RECORD_AUDIO`）
目标机助手：`jkc_mic_helper.apk`（`com.jkc.mic`，`versionCode 2`，`versionName 1.1`）

## 一、本次修复的传音中断根因

用户反馈「明明开始传音了，但过一会儿就被终结掉」。逐行检查 v0.4.6 源码后确认：服务端 `MicCapture` 里已经没有任何“人声 / 杂音 / 数字静音”判断，但整条传音链路还存在多条「采集一出错就结束、而且不再恢复」的路径，表现出来的现象和“检测到声音后自动关闭”完全一样：

1. **Android 9/10 目标机助手 `MicService` 自己停掉自己**：`work()` 的 `finally` 里有 `if (wasRunning) { running=false; stopSelf(); }`。只要 socket 断开、`AudioRecord.read()` 返回负值或抛异常、或 `onStartCommand` 被重复调用（连接时启动一次、点传音开关又启动一次），旧线程收尾就会把全局 `running` 置 false 并 `stopSelf()`，连刚启动的新采集线程也一起杀掉，之后永久没有声音。
2. **助手只连一次、只采一次**：回环断开或读取异常后直接退出线程并停服务，不会重连或重开 `AudioRecord`。
3. **服务端回环桥只 accept 一次**：`MicCapture.runHelperBridge()` 接受助手连接后只读一次流；助手断线/重连不会被再次接受，反而回调 `onMicFailed()`，把 `micState` 设为 `-1` 并把 `micCapture` 置 null，不再重建。
4. **服务端失败后通知控制端停播**：`micState=-1` 时 `pumpAudio()` 发送 `S_AUDIO_CONFIG`（`sampleRate=0`），控制端 `configureRemoteAudio()` 收到后 `releaseAudioTrack()` 停播，并提示「可手动关掉再开启重试」。
5. **Android 11+ 直接采集同样一错即停**：`AudioRecord.read()` 返回负值或异常时直接 `break`，`finally` 回调 `onMicFailed()`，不重开录音。
6. **控制端播放器坏了不会重建**：`AudioTrack.write()` 返回 `<=0`（如 `ERROR_DEAD_OBJECT`）只跳出当前块，之后音轨无法恢复。
7. **目标机旧助手不会被覆盖**：旧逻辑先 `pm path com.jkc.mic`，只要包已存在就跳过推送安装，只 `pm grant`；目标机上残留的旧版助手永远不会被新助手替换。

## 二、v0.4.7 修复内容（彻底删除所有“自动终结”路径）

### 1. 目标机麦克风助手 `MicService` v1.1

- **不做任何内容检测**：不判断人声、杂音、静音、音量，读到 PCM 就原样 `out.write()`。
- **永不自动结束**：删除 `stopSelf()` 与 `finally` 里修改全局 `running` 的代码；只有 `onDestroy()`（用户关闭传音/系统停止服务）才停止。
- **重复启动安全**：用 `generation` 隔离旧线程；新 `onStartCommand` 只关闭旧 socket、`stop()` 旧录音并中断旧线程，旧线程收尾不会影响新线程，也不重复 `release()`。
- **内部无限重连/重开**：回环连接失败每 200ms 重试；连接断开、写失败、`read()` 负值/异常都只跳出本次循环，释放本次资源后自动重新连接回环并重新打开 `AudioRecord`，直到停止。
- `START_STICKY`：被系统回收时由系统重建服务（不是内容检测触发）。

### 2. 服务端 `MicCapture`

- **删除 `onMicFailed` 回调与 `micState=-1` 失败态**；`Sink` 只保留 `onMicReady()` / `offerAudio()`。
- **Android 9/10 回环桥常驻**：`ServerSocket` 常驻监听 `127.0.0.1:5560`，`accept` 循环永不退出；助手断开后继续等待重连，重连后重新读 16 字节头并继续转发；只有 `stop()`（用户关闭/连接断开）关闭监听。
- **Android 11+ 直接采集常驻**：打开失败每 500ms 重试（2 秒限频日志）；`read()` 返回 0 短暂休眠继续；返回负值/异常时释放 `AudioRecord` 并自动重新打开，**不改变传音开关、不发送 rate=0**。
- **PCM 零处理**：读到多少字节就 `offerAudio()` 多少，不检查是否全零、有无声音或杂音。

### 3. 服务端 `Server.Session`

- `micState` 只剩 `0=启动/等待`、`1=就绪`、`-2=用户关闭`。
- `pumpAudio()` 只在 `micState == -2`（用户关闭）时发送 `S_AUDIO_CONFIG(sampleRate=0)`；采集重试期间保持原播放配置不变，客户端不会停播。
- `setMicEnabled(true)` 只创建一次常驻 `MicCapture`；只有 `setMicEnabled(false)` 或 `closeQuietly()` 才 `stop()`。

### 4. 控制端 `MainActivity`

- **强制更新目标机助手**：每次准备助手都推送 `jkc_mic_helper.apk` 并 `pm install -r -g` 覆盖安装（不再因「包已存在」跳过）；如果旧助手签名不一致（`INSTALL_FAILED_UPDATE_INCOMPATIBLE`），自动 `pm uninstall` 后重装 v1.1。
- **助手启动/停止串行化**：`prepareTargetMicHelper` 与 `stopTargetMicHelperAsync` 共用 `micHelperLock`；关闭后马上再开启时，迟到的 `am stopservice` 不会把新启动的助手停掉。
- **断开连接停助手**：`closeConnection()` 在 Android 9/10 上强制 `am stopservice com.jkc.mic/.MicService`，避免断开后助手长期占用麦克风。
- **播放端自愈**：`AudioTrack.write()` 报错时释放旧 `AudioTrack` 并自动重建（保持当前传音开关与播放线程，不中断开关状态）；`audioTrack` 为空但会话仍有效时按原采样率/声道重建。
- 删除「目标机麦克风暂时没出声：可手动关掉再开启重试」等失败终结提示；只有用户关闭传音时才收到 `rate=0`。
- `setMicEnabled` 仍只允许用户操作关闭，`mic_on` 记忆不变。

### 5. 初始连接页界面改版

- 全屏深色渐变背景（`#060D18 → #0B1A2E → #102843`），内容可上下滚动，自动避让挖孔安全区。
- 顶部品牌区：渐变圆角「简」徽标 +「简控」标题 +「无客户端 · ADB 内网直连」副标题 + `v0.4.7` 胶囊版本标签。
- 统一圆角卡片（`#E6101E33` 底 + 淡描边 + 轻微阴影）分区：
  - **连接状态**：绿色状态点 +「长按查看日志」提示 + 状态文本。
  - **连接目标**：圆角输入框（聚焦时高亮蓝色描边）分别填目标 IP / ADB 端口，下方全宽蓝色渐变主按钮「连接目标设备」（带按压缩放/水波纹）。
  - **无线调试配对**：配对端口、6 位配对码两个圆角输入框 + 描边胶囊按钮「配对」，附说明文字。
  - **附近设备**：全宽描边按钮「扫描 ADB 设备」+ 扫描状态 + 圆角高亮扫描结果项（点一下回填 IP/端口）。
  - **麦克风传声**：标题 +「开启后持续采集目标机周围声音，只由你手动关闭」说明 + 蓝色开关（关闭灰、开启蓝）。
- 按钮统一无大写、粗体、圆角、按压水波纹；输入框统一 12dp 圆角、48/46dp 高、白色文字与柔和提示色。连接后控制面板仍隐藏为全屏画面，断开后回到改版后的首页。

## 三、兼容性与升级

- 与 v0.2.0–v0.4.6 同一签名证书（SHA-256 `6f0bb5d6710e210ff6f249c4a0c6f474a8efc4561a0703081d4ad11e461da5d9`），可直接覆盖安装，不丢已保存的 ADB 密钥/配对数据/传音开关/参数面板状态。
- 目标机 Android 9/10 的助手会在连接/开启传音时自动覆盖安装为 v1.1（`versionCode 2`）；Android 11+ 目标机不需要助手，服务端 dex 随客户端自动推送。
- 协议未变：`S_AUDIO_CONFIG(19)` / `S_AUDIO(20)` / `C_AUDIO_MIC(5)`，音频仍走现有视频 TCP 与目标机 `127.0.0.1:5560` 回环，不新增局域网端口。

## 四、自检结果

- 客户端 / 服务端 / 助手使用 android-36 SDK 编译通过；R8 压缩通过；helper APK 与客户端 APK 均 v2/v3 签名校验通过。
- JVM 自检 **50/50** 通过，SPAKE2 官方 oracle **512/512** 通过。
- 客户端 APK：173,378 字节，SHA-256 `57217c80368eb94d273daa4bd8787d291525bc1a2d7bf230aae9eb8445153596`。
- `build/classes.dex`：120,896 字节，SHA-256 `c029953fa75c56851feb786875b0c64d6a200ac144bef023cab3e81bee48de84`。
- `client/assets/jkc_simple_server.dex`：31,240 字节，SHA-256 `1ff5aefd1075fc1a7eaa682b947fbd79ef2dfe0ba39ab9d188726b9f4c7df304`。
- `client/assets/jkc_mic_helper.apk`：12,432 字节，SHA-256 `13ad59eb6bee56cf5d2e3c23899f16f3f13b4fcb1628cfdb193e5aae0a4ce92f`，versionCode 2 / 1.1，dex 中已无 `stopSelf`。
- **未真机实测**：当前环境没有 Android 真机/模拟器；首页排版观感、持续传音与重连恢复需用户真机确认。使用风险由使用者自行承担。
