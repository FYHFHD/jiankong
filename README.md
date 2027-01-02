# 简控 · JianKong

> 安卓局域网 ADB 直连远程控制——目标机免装 App、控制端极简低占用、扫描即连。
> GitHub 仓库：https://github.com/FYHFHD/jiankong

> **v0.4.9** 修复「v0.4.8 仍重复安装麦克风助手」：v0.4.8 用 `dumpsys package` 解析 versionCode 判定是否已安装，部分 Android 9/10 机型上 dumpsys 超时/无输出会被误判成未安装，于是每次连接/切换传声又走 `push + pm install`。本版把安装判据改回 v0.4.6 已验证可靠的 `pm path com.jkc.mic`：命中 `package:` 即只记日志「跳过重复安装：不 push、不 pm install」；首次为空再复检一次；只有两次都没有 `package:` 才允许调用唯一的 `installTargetMicHelperOnce()` 安装一次，装后仍用 `pm path` 校验。dumpsys 只用于「旧版 v1.0 一次性升级」（SharedPreferences `mic_helper_v11_upgraded` 记录，升级一次后永不再装），读不到/超时按已安装处理；录音权限改为幂等 `pm grant`，不重装。首页保持 v0.4.8 改版，版本胶囊更新为 v0.4.9。

> **v0.4.8** 麦克风助手只安装一次 + 首页连接页二次改版：v0.4.7 每次连接/开启传声都会 `push` 并 `pm install -r -g` 覆盖安装目标机助手，导致同一 12KB 的 `com.jkc.mic` 被重复安装数百次。本版 `prepareTargetMicHelper()` 改为「先查后装」：先 `dumpsys package com.jkc.mic` 解析 `versionCode`，已装 v1.1（versionCode≥2）直接跳过安装，仅在未授权时补 `pm grant`；只有未安装/旧版/签名不一致才推送安装一次，并在安装后校验版本；启动助手前先检测 `MicService` 是否已运行，避免重复启动。首页连接页再改版：ScrollView(fillViewport) + 顶部/底部等权留白实现整组内容垂直居中/小屏可滚动；品牌区 + 20dp 大圆角深蓝渐变主连接卡片（状态圆点变色 + 日志胶囊 + IP/端口同排 + 52dp 主按钮）+ 合并后的「无线调试与附近设备」卡片 + 三条使用提示 + 紧凑单行麦克风传声卡片 + 页脚；按钮/输入框/卡片圆角与配色统一，屏幕利用率拉满。侧边操控台 `ensurePlaced` 增加宽高为 0 时延迟重试。助手与服务端未改。

> **v0.4.7** 传音中断彻底修复 + 首页连接面板改版：v0.4.6 源码中已无人声/杂音/静音判断，但采集链路仍有多条「一出错就结束且不再恢复」的路径——Android 9/10 助手 `MicService` 的 `finally` 在异常/重复启动竞态时调用 `stopSelf()` 杀掉自己；助手与服务端回环桥都只连一次/accept 一次；服务端 `onMicFailed` 会发 `S_AUDIO_CONFIG(rate=0)` 让控制端停播并置空采集；Android 11+ 直采 read 异常直接退出；控制端 `AudioTrack.write` 报错不重建；目标机旧助手因 `pm path` 已存在而永不覆盖。本版把整条链路改成「只采集、不检测、不自动结束」：`MicCapture` 常驻监听/异常自动重开，助手 v1.1 删除 `stopSelf` 并用 generation 隔离重复启动、内部无限重连/重开，服务端只在用户关闭时发 `rate=0`，控制端每次强制覆盖安装助手 v1.1、播放器写错自动重建、断开连接停助手。首页改为深色渐变 + 圆角卡片 + 统一输入框/按钮风格。

> **v0.4.6** 侧边操控台改版 + 实时参数面板：旧版单列 6 个窄文字按钮改为圆角深色卡片 + 两列网格（拖动/隐藏在顶部窄条，返回|主页、多任务|传声、参数整行），高度约从 258dp 降到 166dp；新增「参数」按钮（默认关闭、可随时开启并记住状态），开启后显示可拖动实时参数浮窗：延迟估算（触摸通道 PING/PONG 的 RTT÷2 + 客户端解码耗时）、实时/峰值/平均码率（视频/音频分项）、本次传输数据 MB、接收 FPS、丢帧/音频丢块、TCP 丢包（恒为 0）、PING 丢失、画面/触控分辨率与旋转、音频采样率/声道、连接时长、音队列。

> **v0.4.5** 彻底删掉底层的自动检测/自动重启：v0.4.4 在 `MicCapture` 里加的数字静音检测（有声音后连续 2.5 秒全零就判定异常并停采重启）会导致「前面几段声音、后面直接没声」，本版连同服务端 1.2 秒自动重启、控制端 1.3 秒自动恢复、12 秒看门狗、助手 `START_STICKY` 全部移除。现在传音开关只受用户手动控制：**开启就持续传，关闭才停**；不做任何人声、静音、环境噪音检测，也不自动重连/重启，需要恢复时由用户手动关掉再开。

> **v0.4.4** 屏蔽非用户触发的关闭路径：只有手动点开关或侧边「传声开/关」才会关闭传音（其新增的数字静音自动重启已被 v0.4.5 删除）。

> **v0.4.3** 新增「麦克风传音」开关：连接面板有 `麦克风传音：关/开` 开关（默认关），连接后侧边悬浮条有「传声关/传声开」按钮，可随时开关，不必断开重连；关闭时控制端跳过助手安装/启动、服务端停止 `MicCapture`/录音/回环并停掉目标机助手前台服务，不传任何环境声；开启时才采集并经现有视频连接传输。开关状态记在 SharedPreferences `mic_on`。

> **v0.4.2** 修复 v0.4.1 声音无输出与打开不弹麦克风授权：控制端新增 `RECORD_AUDIO` 并在打开时申请系统授权弹窗；目标机 Android 9/10 的 ADB Shell 没有 `RECORD_AUDIO`，因此控制端通过 ADB 免 root 自动推送并 `pm install -r -g` 安装极小「简控麦克风助手」（`com.jkc.mic`，约 12KB，自动授予录音权限），由助手用系统原生 `AudioRecord(MIC)` 采集，经目标机内部回环 `127.0.0.1:5560` 交给服务端，音频仍复用现有视频 TCP 连接（`S_AUDIO_CONFIG(19)` / `S_AUDIO(20)`），**不新增局域网音频端口**；Android 11+ 目标机仍由服务端直接 `AudioRecord(MIC)` 采集。继续保留 v0.4.0 双向音量同步、v0.3.8 电视连接修复、v0.3.7 编码回退与 16:9 适配、v0.3.6 标准 ADB 签名。

**当前版本：v0.4.9**（`versionCode 30`，`com.jkc.remote.simple`，minSdk 24 / targetSdk 28，权限 `INTERNET` + `RECORD_AUDIO`；目标机助手 v1.1 / `versionCode 2`）

<img src="brand/icon_v0.2.0/icon_1024.png" width="180" alt="简控图标">

## 下载 / 产物

- 安装包：**[GitHub Release v0.4.9 · JianKong-v0.4.9.apk](https://github.com/FYHFHD/jiankong/releases/download/v0.4.9/JianKong-v0.4.9.apk)**
- 大小：**177,474 字节（约 173.3 KB）**
- SHA-256：`9523db43e0df91baadd82e241ab03445c58339d3694fdbb4a81b4077191147b4`
- v2/v3 签名校验通过；与 v0.2.0–v0.4.8 同签名，**可直接覆盖安装，不要卸载旧版、不要清应用数据**（卸载/清数据会删除已保存的密钥，需要重新授权/配对）
- 历史版本：v0.4.9、v0.4.8、v0.4.7、v0.4.6、v0.4.5、v0.4.4、v0.4.3、v0.4.2、v0.4.1、v0.4.0、v0.3.8、v0.3.7、v0.3.6、v0.2.0 均已发布；完整版本记录见 [Releases](https://github.com/FYHFHD/jiankong/releases)

## 它能做什么

- **两种连接方式**
  - **传统 5555**：使用 App 私有目录持久化密钥 `jkc_adb_key_v2.bin`（PKCS#8，仅私钥落盘），公钥按标准 adb 格式发送（`base64 + " jiankong@android" + NUL`，718 字节；524 字节 Android 公钥结构含 `n0inv/modulus/rr/exponent`）。`AUTH_SIGNATURE` 采用标准 ADB 的 PKCS#1 v1.5 签名：`00 01 FF…00 || SHA-1 DigestInfo || token(20B)`，**token 直接作为摘要，不做二次 SHA-1**。目标机 adbd 验签通过后直接 CNXN，不再弹授权。
    - 首次连接（或从 v0.3.4 及更早升级的第一次）目标机弹 USB 调试授权时，勾选“始终允许使用这台计算机进行调试”再点“确定”，adbd 把公钥写入 `/data/misc/adb/adb_keys`，之后每次连接都用 `AUTH_SIGNATURE` 直接通过；连接后通过 shell 把目标机 `adb_allowed_connection_time` 设为 `0`（永不过期，防御 Android 10 默认 7 天过期）。当前 ADB 连接存活时重复点“连接”直接复用，不再重新认证。
    - 如果目标机已在 v0.3.5 时允许过 v2 密钥，升级 v0.3.8 沿用同一密钥文件，**无需再弹授权**即可通过。
  - **Android 11+ 无线调试（随机端口）**：目标机「开发者选项 → 无线调试 → 使用配对码配对设备」弹窗里查看**配对端口**和**6 位配对码**，在「配对端口 / 配对码(6位)」填入后点「配对」；**配对成功后自动用系统 mDNS（NsdManager，`_adb-tls-connect._tcp`）找到该机的无线调试连接端口、回填并自动点连接**。配对密钥保存为 `jkc_tls_key.bin`（与 5555 密钥分开），配对一次即可复用。
- **初始连接页（v0.4.8 二次改版，v0.4.9 沿用并更新版本胶囊）**：深色三段渐变全屏 + `ScrollView(fillViewport=true)`，内容顶部/底部等权留白——高屏整组垂直居中铺满、小屏自动压缩并可滚动；品牌区（48dp 渐变「简」徽标 + 标题 + 副标题 + v0.4.9 胶囊）→ 20dp 大圆角深蓝渐变主连接卡片（状态圆点随状态变色 + 状态文字 +「日志」胶囊；IP/端口同排 50dp 输入框；52dp 蓝青渐变主按钮「连接目标设备」）→ 合并后的「无线调试与附近设备」卡片（配对端口/配对码/配对按钮同行，分隔线下方扫描按钮 + 状态 + 扫描结果）→ 三条使用提示 → 紧凑单行麦克风传声卡片 → 页脚。按钮/输入框/卡片统一圆角与蓝青配色。连接后仍自动隐藏为全屏画面，断开后回到首页。
- **侧边悬浮操控台（v0.4.6 改版）**：连接后显示在画面上的圆角深色卡片（126dp 宽、约 166dp 高），替代旧版 56dp 宽、6 行约 258dp 高的单列窄条；顶部窄条为「拖动」（拖动整个操控台并记住位置，长按看日志）与「隐藏」（缩成可拖动小标签「按键」），下面两列为 `返回 | 主页`、`多任务 | 传声关/开`，最后一行整行 `参数关/开`。按钮带圆角、描边、按压水波纹，传声开为绿色、参数开为蓝色。
- **实时参数面板（v0.4.6 新增，默认关闭）**：点操控台「参数关」开启，再点变「参数开」关闭，状态持久化在 `stats_on`（默认 false）。参数浮窗可整张卡片按住拖动并记住位置（`statsx/statsy`），每 0.5 秒刷新：延迟估算（`RTT÷2 + 客户端解码耗时`，其中 RTT 由触控通道每 1 秒 `C_PING=6` → 服务端原样回显 `S_PONG=7` 测得，解码耗时按 `ptsUs` 记录入队到 `MediaCodec` 输出时刻）、实时/峰值/平均码率、视频/音频分项 Mbps、本次累计数据 MB（视频/音频分项）、接收 FPS、丢帧数、音频丢块数、TCP 丢包（恒 0，TCP 可靠）、PING 丢失数、画面/触控分辨率、横竖屏与旋转角度、音频采样率/声道、连接时长、音频播放队列长度。统计字段只读，不参与传输/解码/开关决策；关闭参数面板即停止刷新和 PING。
- **麦克风传声开关（v0.4.3 引入，v0.4.7 彻底删除所有自动终结路径；开启后复用现有连接、不开独立端口）**：
  - 连接首页「麦克风传声」开关默认关闭；连接后侧边条「传声关/传声开」可随时切换。关闭时控制端不安装/启动助手，服务端停止 `MicCapture`、录音/回环并清空队列，Android 9/10 助手会被 `am stopservice` 停掉；开启后才采集。
  - 服务端 `MicCapture.java` 用 `AudioRecord` 的 `AudioSource.MIC`（值 1）采集，依次尝试 48kHz 立体声、48kHz 单声道、44.1kHz 立体声、44.1kHz 单声道，最后用 `DEFAULT`（值 0）单声道兜底；全部 16-bit PCM，**不做任何内容检测**。
  - 采集成功：日志 `mic capture started 48000Hz 2ch source=MIC (continuous)`，在编码循环内先发 `S_AUDIO_CONFIG(19)`（16 字节：`[magic "JKCA"][sampleRate][channels][bits=16]`），随后把 20ms PCM 块用 `S_AUDIO(20)` 包**复用视频 TCP 连接**发出，不新增局域网端口。
  - **v0.4.7 常驻采集**：`MicCapture` 删除 `onMicFailed`/`micState=-1`；Android 11+ 直采打开失败每 500ms 重试，`AudioRecord.read()` 返回负值/异常时释放后自动重开，read 返回 0 继续；Android 9/10 回环 `127.0.0.1:5560` 常驻 accept，助手断线后继续等待重连并继续转发。`Server.pumpAudio()` 只在用户关闭（`micState=-2`）时发送 `rate=0`，采集重试期间不打断控制端播放。
  - **助手 v1.1（Android 9/10）**：删除 `stopSelf` 与一切自动关闭；`generation` 隔离重复 `onStartCommand` 的旧线程；回环断开/读取异常/麦克风失效时内部无限重连并重新打开 `AudioRecord`，只由 `onDestroy`（用户关或断开连接）停止；`START_STICKY` 仅用于系统回收重建。**v0.4.9 起助手只安装一次（`pm path` 权威判据）**：控制端先 `pm path com.jkc.mic`，命中 `package:` 即只记日志并跳过安装（不 push、不 `pm install`）；首次为空会复检一次；只有两次都无 `package:` 才走唯一的 `installTargetMicHelperOnce()` 安装一次，装后用 `pm path` 校验；`dumpsys` 只用于旧版 v1.0 一次性升级（`mic_helper_v11_upgraded` 标记，只升级一次），读不到按已安装处理；权限用幂等 `pm grant`；启动前先查 `MicService` 是否已运行；启动/停止仍用 `micHelperLock` 串行，断开连接时强制停助手。
  - **控制端播放自愈**：`AudioTrack.write()` 返回错误或音轨为空时自动释放并重建（不改传音开关、不中断播放线程）；`configureRemoteAudio()` 收到 `rate=0` 才释放播放器。
- **双向音量同步（v0.4.0，保留）**：
  - 服务端通过 `ServiceManager` 取 `IAudioService`，反射调用 `getStreamVolume/getStreamMaxVolume/setStreamVolume` 读写目标机 `STREAM_MUSIC`；在编码循环里每 250ms 检查一次，变化时向控制端发 `S_VOLUME(18)` 包（`[4B cur][4B max]`）。
  - 控制端用 `AudioManager` 每 250ms 检测本地媒体音量；用户按手机音量键变化时向目标机发 `C_VOLUME(4)` 包（`[4B level][4B max]`，走触控通道 5557）；服务端按目标机最大档位等比换算后写入。
  - 两端都按**百分比**映射而不是绝对档位，避免手机 15 档与电视 100 档错位；首次只记录目标机音量、不强行改控制端（防止目标机原本静音/低音量时控制端被压到听不到）；相同 `(level,max)` 重复包忽略；收到同步值后 900ms 内不回声发送，避免两端来回覆盖。
- **扫描 ADB 设备**：扫描当前 Wi-Fi `/24` 网段 `5555` 端口（48 线程并发、180 ms 超时）并用 mDNS 查找 `_adb-tls-connect._tcp` 无线调试服务；结果按 IP 合并，点一下即回填 IP/端口。
- **目标机免客户端**：ADB 客户端连接 adbd，推送服务端 dex 到 `/data/local/tmp` 并用 `app_process` 启动；目标机不装 APK、不 root。
- **v0.3.6 修复重复授权（已对照 AOSP 源码 + OpenSSL 验证，v0.3.7 保留）**：
  - AOSP Android 10 `adbd/auth.cpp` 的 `adbd_auth_verify()` 调用 `RSA_verify(NID_sha1, token, token_size, sig, …)`；主机端 `adb_auth_host.cpp` 用 `RSA_sign(NID_sha1, token, TOKEN_SIZE=20, …)`。`RSA_sign/RSA_verify` 接收的是**摘要本身**，不会对 token 再做哈希。
  - 旧版 v0.3.1–v0.3.5 的 `AdbCrypto.signToken` 先对 token 做 SHA-1（二次哈希），生成签名块末尾是 `SHA1(token)` 而 adbd 期望 token 本身 → 每次验签失败 → 每次回退到“发公钥 → 弹授权窗口”。v0.3.6 改为标准 ADB 签名（`signToken` 强制 token 20 字节、新增 `verifyAdbSignature`），旧 JVM 测试因同样二次哈希而自洽掩盖了问题，v0.3.6 起改为按 AOSP 规则验签。
  - 密钥文件仍为 `jkc_adb_key_v2.bin`；启动时删除旧 `jkc_adb_key.bin`（一次性，非循环）。日志显示 **v0.4.0**、`密钥指纹 …｜本次目标机弹了授权` 或 `…｜目标机已认可保存密钥（未弹授权）`、`目标机 ADB 授权有效期：adb_allowed_connection_time=…`。
  - **验证**：JVM 自检按 AOSP `android_pubkey_decode + RSA_verify(raw token)` 规则通过（含“不是二次哈希”“错 token 拒绝”）；v0.3.6 另用系统 OpenSSL 3 `RSA_verify(NID_sha1, token, 20, sig, 256, rsa)` 实测：v0.3.6 签名返回 1，v0.3.5 签名返回 0；v0.3.8 未改 ADB 认证代码，相关 JVM 用例仍全部通过。
- **显示与全屏**：服务端 MediaCodec 硬件 H.264 编码，二进制协议直传，控制端硬解上屏、零缓冲、不追帧。
  - **v0.3.8 修复海信 VIDAA 安卓 9 电视纯黑/60fps 编码器崩溃**：用户的日志显示 `device=hisense VIDAA_TV sdk=28`，默认编码器 `OMX.MS.AVC.Encoder` 在 60fps essential 配置上 `start()` 成功但 `dequeueOutputBuffer` 立刻抛 `IllegalStateException`，下一组 baseline-60fps 在 configure 报 `Error 0x80001001`。根因是帧率能力查询没把电视拦住（虚标/查询失败），而 `buildAttempts` 只要 `can60=true` 就仍先试 60fps。v0.3.8 在 `looksLikeTv()`（`ro.build.characteristics` 含 tv，或 MODEL/DEVICE/PRODUCT/BOARD/HARDWARE 含 vidaa/bravia/androidtv/smarttv 或结尾 tv）或 `Build.VERSION.SDK_INT <= 28` 或编码器上限 <55fps 时**完全不生成 60fps 候选**，直接从 `CBR-8M-essential-30fps` 开始；并新增日志 `encoder plan tvLike=… sdk=… default=… fpsUpper=… can60=…` 方便确认。SurfaceControl 虚拟显示顺序按 AOSP Android 9 `screenrecord.cpp` 对齐为 `configure → createInputSurface → start → createDisplay → setDisplaySurface/projection/layerStack`。客户端在解码器尚未启动时缓存首个 IDR 关键帧，解码器 `start()` 后立即 `queueConfigFrame + queueArrayFrame` 喂入，避免首个关键帧被丢后黑屏等到下个 I 帧（2 秒）。
  - **v0.3.7 修复 Android 9 电视连接后立即断开**：旧版 `encodeLoop()` 在 `dequeueOutputBuffer` 抛 `IllegalStateException` 时直接结束整个会话；现在运行期任何编码异常/4 秒无帧都会释放当前 codec 并自动尝试下一组候选：30fps 原分辨率（`essential` → `baseline` → `default`）→ 720p 硬件 30fps → 软件 H.264 编码器（`OMX.google.h264.encoder` / `c2.android.avc.encoder`）。v0.3.7 原本用 `MediaCodecList` 查帧率上限来跳 60fps，但海信电视上没拦住（见上方 v0.3.8）；v0.3.8 起电视 / sdk≤28 直接不生成 60fps 候选。
  - **v0.3.7 修正 Android 9 `SurfaceControl` 虚拟显示**：`createDisplay(name, false)`（`secure=false`，与 AOSP screenrecord 一致）；先 `codec.start()` 再 `setDisplaySurface()`；`setDisplayProjection` 的源矩形用目标机原始分辨率、目标矩形用编码 Surface 尺寸，720p 兜底时是等比缩放而不是裁切。
  - **v0.3.7 画面比例与触控坐标**：`S_CONFIG` 扩为 24 字节，分别携带编码宽高与触控宽高（客户端兼容旧 16 字节）。720p 兜底时电视画面仍是 16:9；控制端按 `ViewportFit.fullPlace` 在 2400×1080 等宽屏手机上 fitCenter 居中显示（不拉伸、不裁切），1920×1080 与 1280×720 的显示矩形完全相同；触控按 SurfaceView 实际显示区域映射回目标机 1920×1080，不会只点到左上角。
  - **v0.3.5 修复华为 Android 10（YAL-AL00 / sdk 29）编码器 configure 失败**：所有编码模式都显式写 `KEY_BIT_RATE`，不再出现缺码率导致的 `CodecException`。
  - **v0.3.2 修复**：打开/退出横屏游戏后画面缩成一小块；改为 `FitFrameLayout` 在每次 `onMeasure`/`onLayout` 用当下真实根尺寸同步计算并摆放 SurfaceView，不再依赖异步回调。
  - **v0.3.3 修复顶部挖孔黑边**：`ViewportFit.fullPlace` 全屏铺满（cover，最多裁 6% 边缘；比例差大才 fitCenter），`DisplayCutout` 只避让面板文字，不再挤压视频画面。
  - **沉浸式全屏**：隐藏控制端状态栏/导航栏（边缘滑动可临时唤出）；转屏、退出游戏后仍由 `FitFrameLayout` 同步重排。
  - 触控按 SurfaceView 实际显示区域映射到目标坐标，黑边不误触；侧边三大金刚键可拖动/隐藏，转屏后自动夹回屏幕内。
- **长按日志弹窗**：长按顶部说明文字（未连接时）或连接后长按侧边「拖动」手柄 / 隐藏后的「按键」标签约 3 秒，显示最近约 18 条内存日志（缓冲 60 条），3 秒后自动消失；连接失败时保留服务端报错。
- **Android 14 / 15 被控端兼容**：Android 15 删除了 `SurfaceControl.createDisplay` 等静态方法；服务端在 Android 14+ 优先走 `DisplayManager.createVirtualDisplay` 镜像路径，旧版走 `SurfaceControl`。v0.3.7 中 mirror 路径只有 `createVirtualDisplay` 本身失败才放弃，编码参数失败仍会在下一候选重试 mirror，两条路径都失败时把错误写入日志弹窗。
- **极简**：只新增声音与音量同步，无码率调节 UI、无帧缓冲/VSYNC 队列、无丢帧追帧、无扫描历史。

## 使用步骤

### A. 传统 5555

1. 目标机与控制端连同一个 Wi-Fi（不要开 AP 隔离）。
2. 目标机开启开发者选项里的 USB 调试，并确认 adbd 监听 `5555` 端口（Android 10 或已执行 `adb tcpip 5555`）。
3. 打开「简控」：点「扫描 ADB 设备」找到目标设备点一下回填，或手动填 IP/端口。
4. 点「连接」；首次（或从 v0.3.4 及更早升级后第一次）在目标机弹窗勾选“始终允许使用这台计算机进行调试”再点“确定”。之后同一台目标机直接连接即可，**不再重复授权**。
5. 若仍弹窗：长按顶部/侧边“拖动”看日志，把标题含 `简控 v0.4.2`、`密钥指纹 …｜本次目标机弹了授权`、`目标机 ADB 授权有效期：adb_allowed_connection_time=…` 的日志截图反馈。

### B. Android 11+ 无线调试随机端口（含 Android 14 / 15）

1. 目标机与控制端连同一个 Wi-Fi。
2. 目标机：开发者选项 → 无线调试 → 打开；点「使用配对码配对设备」，记下弹窗里的 **IP、配对端口、6 位配对码**（弹窗关闭会失效，需重新打开）。
3. 控制端（需 Android 10+）打开「简控」：填目标 IP；在第二行填「配对端口」和「6 位配对码」，点「配对」。
4. 配对成功后，App 会自动用 mDNS 找到该机的**无线调试连接端口**、回填到第一行「ADB端口」并自动连接；若 mDNS 没找到，也可点「扫描 ADB 设备」或手动填连接端口，再点「连接」。
5. 之后每次打开 App 会自动用 mDNS 找一次上次设备的最新连接端口并回填，直接点「连接」即可，**不用重新配对**。
6. 只有换设备 / 目标机“取消配对” / 卸载或清除本 App 数据 / 目标机撤销授权时，才需要重新按 2–4 步配对一次。

### 连接后

- 全屏显示：等比适配、居中、不拉伸；横屏游戏/视频自动横屏；退出游戏回竖屏不再缩成小块。
- Android 9 电视若原分辨率硬件编码器失败，日志会显示实际生效的兜底候选（`720p-essential-30fps`、`sw-essential-30fps` 等）；画面仍是 16:9、触控仍按电视原分辨率，不会变大变小或点偏。
- 右侧侧边栏：拖动「拖动」手柄移动；「返回 / 主页 / 多任务」注入按键；点「隐藏」缩成可拖动的「按键」标签，点一下恢复。
- **麦克风传声与音量**：打开 App 时先按系统弹窗允许「简控」的麦克风/录音权限（本机授权记录在控制端日志）；连接目标机后：Android 11+ 由服务端直接 `AudioRecord(MIC)` 采集，Android 9/10 控制端会自动把内置的 `简控麦克风助手`（`com.jkc.mic`，约 12KB，通过 `pm install -r -g` 自动授予 `RECORD_AUDIO`）推到目标机并启动前台服务采集，经目标机内部 `127.0.0.1:5560` 回环交给服务端，音频仍走现有视频 TCP 连接。成功时控制端日志显示 `声音已开启（麦克风）：48000Hz 立体声`，目标机助手日志/服务端日志显示 `mic helper stream started … source=MIC` 或 `mic capture started … source=MIC`；按手机音量键或目标机音量键，另一端媒体音量按比例跟随（首次连接不强行改本机音量）。若目标机没有麦克风、系统阻止 `pm install` 或采集失败，控制端日志会显示 `目标机麦克风助手安装：Failure …` / `目标机麦克风没传出声…`，服务端日志显示 `mic helper …` 原因，画面/触控/音量同步仍正常。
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

- 不设置 `KS` 输出未签名 `简控-v0.4.9-unsigned.apk`；设置后输出已签名 `简控-v0.4.9.apk`。
- 本版构建产物：`build/classes.dex` SHA-256 `f4672fdad848fa0e1dc8ce5b3f1a0aedef7921d2a306a0b0e61a14e1db18ff21`（125,184 字节）；`client/assets/jkc_simple_server.dex` SHA-256 `1ff5aefd1075fc1a7eaa682b947fbd79ef2dfe0ba39ab9d188726b9f4c7df304`（31,240 字节，未改）；`client/assets/jkc_mic_helper.apk` SHA-256 `13ad59eb6bee56cf5d2e3c23899f16f3f13b4fcb1628cfdb193e5aae0a4ce92f`（12,432 字节，未改）。

## 仓库结构

```
client/          控制端 Android 工程源码、资源、Manifest（com.jkc.remote.simple）
server/          目标机服务端源码（Server.java / TouchServer.java / MicCapture.java / AudioVolume.java）
third_party/     curve25519-elisabeth（MIT，纯 Java Edwards25519），仅用于 SPAKE2
scripts/         build.sh、R8 keep 规则（pg_client.pro / pg_server.pro）
tests/           selftest（旧版 mock）+ jvm（配对/TLS/适配/标准 ADB 签名与持久密钥 JVM 自检 + SPAKE2 官方向量）
brand/           图标母版与生成脚本（icon_v0.2.0/）
docs/            版本说明、Android 14/15 兼容性报告、QA 报告、自检报告
```

## 自检结果（v0.4.9）

- SPAKE2：BoringSSL 官方 oracle fuzz 向量 **512/512** 通过。
- JVM 端到端自检 **50/50** 通过（JVM 自检不编译 MainActivity，首页与助手只安装一次逻辑由静态核对覆盖）。
- 服务端/客户端/助手 android-36 SDK 编译、R8 压缩通过；APK v2/v3 验签通过，证书 SHA-256 `6f0bb5d6710e210ff6f249c4a0c6f474a8efc4561a0703081d4ad11e461da5d9` 与 v0.2.0–v0.4.7 一致；客户端权限 `INTERNET` + `RECORD_AUDIO`。
- APK：versionCode=30 versionName=0.4.9，177,474 字节，SHA-256 `9523db43e0df91baadd82e241ab03445c58339d3694fdbb4a81b4077191147b4`；`build/classes.dex` SHA-256 `f4672fdad848fa0e1dc8ce5b3f1a0aedef7921d2a306a0b0e61a14e1db18ff21`；`client/assets/jkc_simple_server.dex` 与 `client/assets/jkc_mic_helper.apk` 均未改（hash 同 v0.4.7）。
- **未真机实测**：当前环境没有 Android 真机/模拟器；本次 `pm path` 判据是否彻底消除重复安装，需你在真机连接/切换传声后看日志「已安装（pm path 命中），跳过重复安装」确认。使用本项目带来的任何风险由使用者自行承担。

## 安全与设计边界

- 申请 `INTERNET` + `RECORD_AUDIO` 两项权限（`RECORD_AUDIO` 用于打开时按用户要求弹出麦克风授权；实际采集在目标机助手）；APK 内无第三方投屏/视频引擎、无外部 adb 二进制、无联网到第三方服务。
- 落的盘只有两把 ADB 身份私钥（PKCS#8，App 私有目录）：`jkc_adb_key_v2.bin`（传统 5555 持久密钥，旧 `jkc_adb_key.bin` 升级时删除）与 `jkc_tls_key.bin`（Android 11+ 无线调试配对密钥）；公钥/自签证书每次启动现算；配对码不落盘；可在系统设置清除应用数据删除。
- 自签客户端证书 `CN=jiankong`，有效期至 2049 年。
- 仅面向可信局域网使用；不要在不可信 Wi-Fi 或公网暴露目标机 ADB 端口。
- 声音采集使用目标机原生麦克风 `AudioRecord(MIC)`：Android 11+ Shell 自带 `RECORD_AUDIO` 直接采集；Android 9/10 Shell 没有该权限，因此控制端通过 ADB 免 root 自动安装并 `pm install -r -g` 授权「简控麦克风助手」（`com.jkc.mic`，约 12KB，无桌面图标），助手只在本机回环 `127.0.0.1:5560` 交给服务端，音频仍复用视频 TCP 连接、不新增局域网端口；若目标机没有麦克风（部分电视）或系统阻止安装，可能无声但画面/触控/音量同步不受影响；不承诺适配所有厂商 ROM；Android 15+ 被控端依赖 `DisplayManager` 镜像路径，详见兼容性报告。
- 第三方代码：`third_party/curve25519-elisabeth`（MIT，Jack Grigg；部分 CC0）；SPAKE2 按 BoringSSL 公开算法独立实现（Apache-2.0 参考，未复制 GPL 代码）；ADB 签名与公钥格式按 AOSP `adb_auth_host.cpp` / `adbd/auth.cpp` 及 AdbLib/dadb 的公开实现对齐，未复制其代码。

## 许可证

[MIT](LICENSE)。图标中 Android 机器人造型仅作示意，Android 为 Google LLC 的商标；本项目与 Google 无关。更详细说明见 [docs/release_v0.4.6.md](docs/release_v0.4.6.md)、[docs/release_v0.4.5.md](docs/release_v0.4.5.md)、[docs/release_v0.4.4.md](docs/release_v0.4.4.md)、[docs/release_v0.4.3.md](docs/release_v0.4.3.md)、[docs/release_v0.4.0.md](docs/release_v0.4.0.md)、[docs/release_v0.3.8.md](docs/release_v0.3.8.md)、[docs/release_v0.3.7.md](docs/release_v0.3.7.md)、[docs/release_v0.3.6.md](docs/release_v0.3.6.md)、[docs/release_v0.3.5.md](docs/release_v0.3.5.md)、[docs/release_v0.3.4.md](docs/release_v0.3.4.md)、[docs/release_v0.3.3.md](docs/release_v0.3.3.md)、[docs/release_v0.3.2.md](docs/release_v0.3.2.md)、[docs/release_v0.3.1.md](docs/release_v0.3.1.md) 与 [docs/android14_15_compatibility_v0.3.0.md](docs/android14_15_compatibility_v0.3.0.md)。
