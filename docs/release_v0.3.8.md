# 简控 v0.3.8 版本说明

发布日期：2026-12-31
对应 APK：`简控-v0.3.8.apk`（`versionCode 20`，`versionName 0.3.8`，包名 `com.jkc.remote.simple`，minSdk 24 / targetSdk 28，权限仅 `INTERNET`）

## 本版针对的问题

用户控制端（Android 12）连接 **海信 VIDAA 安卓 9 电视**（日志：`device=hisense VIDAA_TV`、`sdk=28`、`release=9`、`display 1920x1080 rotation=0 layerStack=0`）出现连接后一直纯黑。

用户提供的 v0.3.7 日志关键行：

```
20:25:34 服务端: [JKC-SIMPLE] display 1920x1080 rotation=0 layerStack=0
20:25:35 目标画面 1920x1080 rotation=0
20:25:35 已连接 1920x1080
20:25:35 服务端: [JKC-SIMPLE] encoder started CBR-8M-essential-60fps 1920x1080 via SurfaceControl
20:25:35 服务端: [JKC-SIMPLE] dequeue failed: IllegalStateException
20:25:35 服务端: [JKC-SIMPLE] encoder CBR-8M-essential-60fps failed at runtime (1920x1080), trying next config
20:25:35 服务端: [JKC-SIMPLE] encoder failed via CBR-8M-baseline-60fps 1920x1080: IOException: failed@configure: CodecException: Error 0x80001001
```

## 根因

1. v0.3.7 的 `buildAttempts()` 只有在 `getSupportedFrameRatesFor(w,h).getUpper() < 55` 时才跳过 60fps。海信 VIDAA 电视的 `OMX.MS.AVC.Encoder` 对 1920×1080 的能力查询没有给出 <55 的上限（虚标 60fps 或查询异常被吞），`can60` 仍为 `true`，于是仍然先尝试了 4 组 60fps 配置。
2. 该电视的硬件编码器 60fps 配置 `configure/start` 能通过，但一进入 `encodeLoop()` 的 `dequeueOutputBuffer()` 就抛 `IllegalStateException`（OMX 已进入 Error 状态）；下一组 `baseline-60fps` 又在 `configure` 抛 `CodecException: Error 0x80001001`。
3. 在逐个 60fps 候选失败/等待期间，画面保持黑屏；且客户端在解码器尚未就绪时会丢弃最早到达的关键帧，即使后续 30fps 候选成功，也要等下一个 I 帧（2 秒）才可能亮屏。
4. 另外 v0.3.7 的 SurfaceControl 路径是先 `createDisplay()` 再 `configure/start`，与 AOSP Android 9 `screenrecord.cpp` 的 `configure → createInputSurface → start → prepareVirtualDisplay(createDisplay/setDisplaySurface/setDisplayProjection/setDisplayLayerStack)` 顺序不完全一致。

## v0.3.8 修复

- **电视 / Android 9 及以下完全跳过 60fps 候选**：新增 `looksLikeTv()`（`ro.build.characteristics` 含 `tv`，或 `Build.MODEL/DEVICE/PRODUCT/BOARD/HARDWARE`、`ro.product.category/brand` 含 `vidaa/bravia/androidtv/smarttv` 或 `_tv` 结尾/`tv` 结尾）；`Build.VERSION.SDK_INT < 29` 同样不生成 60fps 组。电视日志上的 `hisense VIDAA_TV` + `sdk=28` 会直接命中，从 `CBR-8M-essential-30fps` 开始尝试。
- **新增编码计划日志**：`encoder plan tvLike=true sdk=28 default=OMX.MS.AVC.Encoder fpsUpper=… can60=false`，一眼确认是否跳过 60fps。
- **严格对齐 AOSP Android 9 `screenrecord` 的虚拟显示顺序**：`configure → createInputSurface → start → createDisplay → setDisplaySurface（含投影/layerStack）`，虚拟显示在编码器 start 之后创建（此前 createDisplay 在最前）。
- **客户端首帧关键帧缓存**：`readFrameToDecoder` 在 `decoder == null` 时若遇到关键帧（`BUFFER_FLAG_KEY_FRAME`）且 ≤8MB，先把字节缓存到 `pendingKeyFrame`；`startDecoderIfReady()` 启动解码器后紧接着 `queueConfigFrame(csd)` 再 `queueArrayFrame(pendingKeyFrame)`，首个 IDR 不再被丢，不必等 2 秒后的下一个 I 帧。日志会显示 `decoder started … (queued first keyframe NB)`。
- 保留 v0.3.7 的全部运行期回退（30fps 原分辨率 essential/baseline/default → 720p 30fps 硬件 → 软件 H.264 1080p/720p）、24 字节 `S_CONFIG` 编码/触控坐标分离、16:9 居中适配；保留 v0.3.6 标准 ADB 签名修复。

## 验证情况（如实区分）

已完成：

- 服务端/客户端 android-36 SDK 编译、R8、APK v2/v3 签名通过；证书 SHA-256 与 v0.2.0–v0.3.7 相同。
- JVM 自检 **50/50**、SPAKE2 官方向量 **512/512** 通过。
- APK：versionCode=20 / versionName=0.3.8，大小 **152,827 字节**，SHA-256 `712ddf21673d3e09b346ea2f952c5f52edf9120915e4791ef160232783be46c8`，16 个文件、无 `lib/`，权限仅 INTERNET。
- 静态核对：`buildAttempts` 在 `tvLike || SDK_INT < 29 || fpsUpper<55` 时不生成 60fps 候选；`looksLikeTv` 覆盖 `VIDAA_TV`/`ro.build.characteristics=tv`；`startSurfaceAttempt` 中 `createDisplay` 在 `c.start()` 之后；客户端存在 `pendingKeyFrame` 及 `queueArrayFrame` 喂入路径；`S_CONFIG` 24 字节与客户端 16/24 兼容仍通过。

未完成 / 仍需真机确认：

- 当前环境没有海信 VIDAA 安卓 9 电视真机，**未在电视上实际运行**。无法确认该电视 `OMX.MS.AVC.Encoder` 的 30fps 配置是否能正常出帧（若可以，v0.3.8 应直接显示画面）；若 30fps 原分辨率仍失败，日志会显示后续 `baseline-30fps`、`default-30fps`、`720p-essential-30fps`、`sw-essential-30fps` 等候选结果。
- 建议升级连接后长按「拖动」查看日志，重点找 `encoder plan …` 与 `encoder started …` 两行；若仍纯黑/断开，把完整日志截图反馈。
