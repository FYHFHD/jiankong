# 简控 v0.3.7 版本说明

发布日期：2026-12-31
对应 APK：`简控-v0.3.7.apk`（`versionCode 19`，`versionName 0.3.7`，包名 `com.jkc.remote.simple`，minSdk 24 / targetSdk 28，权限仅 `INTERNET`）

## 本版修复

### 1. Android 9 电视 / 大屏连接后立即断开（`dequeueOutputBuffer` 抛 `IllegalStateException`）

用户日志（控制端连接 Android 9 电视，目标机 1920×1080 横屏）：

```
display 1920x1080 rotation=0 layerStack=0
encoder started via CBR-8M-essential-60fps codec=OMX.MS.AVC.Encoder
encoder started OMX.MS.AVC.Encoder 1920x1080 via SurfaceControl
dequeue failed: java.lang.IllegalStateException
  at android.media.MediaCodec.native_dequeueOutputBuffer(Native Method)
  ...
连接断开：null | 服务端: [JKC-SIMPLE] session closed, waiting next client
```

根因与修复：

- v0.3.6 的 `encodeLoop()` 在 `dequeueOutputBuffer` 抛异常后直接 `return false` 结束整个会话；`createEncoder()` 的 5 组配置只在 configure/start 阶段回退，编码器 `start()` 成功后运行期失败不会尝试其他配置，于是刚显示“已连接”就断开。
- v0.3.7 把编码器选择改为**整会话运行期回退**：每次尝试启动编码器 → 发 `S_CONFIG` → 进入 `encodeLoop()`；运行期 `dequeueOutputBuffer` 异常、输出缓冲异常或 4 秒内没有任何编码帧，都会释放当前 codec/虚拟显示并自动尝试下一组候选，直到所有候选失败才关闭会话。
- 候选顺序针对 Android 9 电视优化：
  1. 通过 `MediaCodecList` 查询默认 H.264 编码器对目标分辨率的帧率上限；上限低于 55fps（电视常见 1080p@30）时**跳过 4 组 60fps 配置**，直接从 30fps 开始，减少无谓失败与等待。
  2. 30fps 原分辨率：`CBR-8M-essential-30fps`（仅必要键）→ `CBR-8M-baseline-30fps`（加 CBR/Baseline）→ `CBR-8M-default-30fps`（30fps 完整参数）。
  3. 默认编码器 720p 30fps 兜底（`720p-essential-30fps` / `720p-baseline-30fps`）：原分辨率硬件编码器不可用时使用，长边等比缩到 1280，画面仍是 16:9。
  4. 软件 H.264 编码器兜底（`OMX.google.h264.encoder`、`c2.android.avc.encoder` 存在时）：原分辨率/720p 的 `sw-essential-30fps` / `sw-720p-essential-30fps`。
  5. 手机等支持 60fps 的设备仍保持原有 60fps 优先顺序；60fps 运行期失败后也会落到 30fps 候选。
- 同时修正 Android 9 `SurfaceControl` 虚拟显示的三处细节：
  - `SurfaceControl.createDisplay(name, false)`：第二参数是 `secure`，旧版 SDK<30 传 `true`，与 AOSP `screenrecord`（`false`）不一致；改为 `false`，避免个别电视虚拟显示异常。
  - **先 `codec.start()` 再 `setDisplaySurface()`**（与 AOSP `screenrecord` 顺序一致），避免个别 OMX 编码器在 start 前被挂上输入 Surface 后首帧直接进入错误态。
  - `setDisplayProjection` 明确区分**源矩形（目标机原始分辨率）**与**目标矩形（编码输入 Surface 尺寸）**：720p 兜底编码时源矩形仍是 1920×1080，让 SurfaceFlinger 等比缩放而不是只裁切左上角。

### 2. 连上后不出现画面过大/过小/拉伸

- 新增 24 字节 `S_CONFIG`：`[magic "JKS1"][编码宽][编码高][rotation][触控宽][触控高]`（客户端仍兼容旧 16 字节包）。`videoW/videoH` 只表示编码流尺寸，触控始终映射到目标机原始分辨率：720p 兜底时 `1280×720` 的视频仍把触点换算到 `1920×1080`，不会出现“点了没反应/只点到左上角”。
- 720p 与原分辨率同为 16:9：控制端 `ViewportFit.fullPlace` 在 2400×1080 等宽屏手机上继续 fitCenter 居中（不拉伸、不裁切 TV 画面），从 1920×1080 切到 1280×720 时显示矩形保持同一块 16:9 区域（例如 2400×1080 下均为 1920×1080 居中），不会突然变大或变小。
- 编码切换时服务端重发 `S_CONFIG`，客户端重建解码器并刷新 `FitFrameLayout`；状态栏/日志会显示“已连接 1280x720（触控 1920x1080）”“目标画面 1280x720（触控 1920x1080）rotation=0”方便确认。
- `S_CONFIG` 协商与虚拟显示投影均由服务端统一计算，非 16:9 屏幕（如 16:10 平板）走 fitCenter 留黑边，不拉伸。

### 3. 保留 v0.3.6 修复

- ADB `AUTH_SIGNATURE` 仍按标准 ADB：20 字节随机 token 直接作为 SHA-1 摘要填入 PKCS#1 v1.5 块（不再二次 SHA-1），Android 12 控制端连 Android 10 目标机不再每次弹 USB 调试授权；持久密钥 `jkc_adb_key_v2.bin` 与 v0.3.5 相同，可覆盖安装。
- v0.3.5 的授权永不过期、连接复用、华为 Android 10 编码器显式码率修复、挖孔全屏铺满、退出游戏小画面修复等全部保留。

## 验证情况（如实区分）

已完成：

- 服务端 / 客户端用 android-36 SDK 编译通过；R8 压缩通过；APK v2/v3 签名校验通过，证书 SHA-256 与 v0.2.0–v0.3.6 相同。
- JVM 自检 **50/50** 通过（新增 2 条 16:9 / 720p / 16:10 显示适配用例）；SPAKE2 官方向量 **512/512** 通过。
- APK：`aapt dump badging` versionCode=19 versionName=0.3.7，权限仅 INTERNET，16 个文件，无 `lib/`。
- 静态核对：客户端/服务端 `S_CONFIG` 均为 24 字节；`scaledSize(1920,1080,1280)` = `1280×720`；触控换算读取 `touchW/touchH`；SurfaceControl 投影源/目标矩形分离；`secure=false`；`dequeueOutputBuffer` 异常走候选回退而不是结束会话。

未完成 / 仍需真机确认：

- 当前环境没有 Android 真机、Android 9 电视或可用模拟器，**未在 75 寸 Android 9 电视上真机运行**。无法确认该电视的 `OMX.MS.AVC.Encoder` 最终会落在哪一组候选（30fps 原分辨率、720p 硬件或软件编码器），也无法确认其运行帧率/流畅度。
- 建议升级后连接电视，长按日志查看实际成功的候选，例如：
  - `encoder started CBR-8M-essential-30fps 1920x1080 via SurfaceControl`：30fps 原分辨率成功；
  - `encoder started 720p-essential-30fps 1280x720 via SurfaceControl`：720p 硬件兜底成功（画面比例不变，触控仍按 1920×1080）；
  - `encoder started sw-essential-30fps 1920x1080 via SurfaceControl`：软件编码兜底；
  - `all encoder configs failed for 1920x1080`：所有候选均失败，请把最近日志截图反馈。
- 画面比例：本次修复了 720p 缩放投影与触控坐标分离，但最终是否符合“无过大/过小”的观感，请在手机上实际观察；如果仍有特定画面比例问题，请附日志中的 `FitFrameLayout rect=... root=... video=...` 行。
