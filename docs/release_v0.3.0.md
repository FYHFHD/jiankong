# 简控 v0.3.0 版本说明

日期：2026-12-31（未发布 GitHub，仅本地产物）
包名：`com.jkc.remote.simple`　versionCode 12　versionName 0.3.0
APK：`简控-v0.3.0.apk`　140,539 字节（约 137.2 KB）
SHA-256：`05c5626659c0be99d1bdf98b988b7a25287541cbcf9915fd5436117d5f846f81`
签名：与 v0.2.0 同一把密钥（证书 SHA-256 `6f0bb5d6710e210ff6f249c4a0c6f474a8efc4561a0703081d4ad11e461da5d9`），v2/v3 验签通过，可直接覆盖安装。

## 本版新增 / 修改

### 1. Android 11+ 无线调试随机端口配对（核心）
- UI 新增一行：`配对端口`、`配对码(6位)`、`配对` 按钮；第一行 `ADB端口` 用于填无线调试主页面显示的**连接端口**（随机）。
- 配对协议完整自研（纯 Java，无 GPL 代码）：
  - TLS 1.3 客户端证书握手（自签 X.509 v3，`CN=jiankong`，SHA256withRSA）；
  - TLS exporter（label `adb-label\0`，64 字节，走 API 29+ 公开方法 `android.net.ssl.SSLSockets.exportKeyingMaterial`）；
  - SPAKE2（Edwards25519，`AdbSpake2.java`，按 BoringSSL `spake25519.cc` 对齐，曲线库用 MIT 许可的 `curve25519-elisabeth`）；
  - HKDF-SHA256 → AES-128-GCM（12 字节小端计数 IV）交换 8192 字节 PeerInfo（含 ADB Android 公钥）；
  - 配对包：6 字节头 `version=1(1B) + type(1B) + len(uint32 BE)`；`type 0=SPAKE2_MSG(32B)`、`type 1=PEER_INFO(8208B 密文)`。
- 连接随机端口（`SelfAdb.java`）：先明文发 `CNXN` 探测；收到 `A_STLS` 自动改用配对时保存的持久 RSA 密钥重连，发 `A_STLS(0x01000000)` 后在同一 Socket 上升级 TLS 1.3，再等 `A_CNXN`；TLS 握手后若仍收 `A_AUTH` 不再签名，直接提示重新配对/密钥失效。
- 密钥持久化：配对密钥仅保存 PKCS#8 私钥到 App 私有目录 `jkc_tls_key.bin`，配对一次后重连不用重新配对；配对码不保存。传统 5555 仍用临时密钥、不落盘、每次目标机弹一次授权。
- 配对失败给出中文原因（配对码错误/弹窗关闭/超时/控制端需 Android 10+）。
- 修复自签证书 SPKI 结构（BIT STRING 内改为 PKCS#1 RSAPublicKey）与 RSA 私钥读取不依赖 `RSAPrivateCrtKey` 接口（直接解析 PKCS#8 取 modulus/publicExponent），确保 Android 各版本 Conscrypt Provider 可用。

### 2. Android 14 / 15 适配（被控端）
- 检查 AOSP 源码发现：**Android 15 删除了 `SurfaceControl.createDisplay / destroyDisplay / setDisplaySurface / setDisplayProjection / setDisplayLayerStack` 静态方法**（`SurfaceControl.java` 仅有 `Transaction` 同名实例方法），原 v0.2.0 服务端在 Android 15 上会创建虚拟显示失败。
- 服务端新增优先路径：`DisplayManager.createVirtualDisplay(name, width, height, displayIdToMirror=0, surface)`（`@SystemApi`，AOSP android-14/15/16 与 master 均存在，需 shell 的 `CAPTURE_VIDEO_OUTPUT` 权限），返回 `VirtualDisplay` 自动镜像主屏到 MediaCodec 输入 Surface；旋转/尺寸变化时释放并重建。
- 旧版 Android（方法不存在的 Android 13 及以下）失败后自动回退原来的 `SurfaceControl` 路径；Android 14/15 若 DisplayManager 路径失败也会尝试回退并记录两边错误到日志。
- 控制端与服务端均用 android-34/35/36 的 `android.jar` 全量编译通过。

### 3. 智能全屏适配（不强制拉伸）
- 新增纯计算类 `ViewportFit.fit(rootW, rootH, videoW, videoH)`：按 `min(rootW/videoW, rootH/videoH)` 等比缩放、四舍五入到像素、不超过容器，居中放置（fitCenter），多出区域留黑边。
- `updateSurfaceLayout()` 在连接收到 `S_CONFIG`、旋转、`surfaceCreated/Changed`、根布局尺寸变化、断开时调用；只改 `SurfaceView` 的 `LayoutParams`（宽高 + `Gravity.CENTER`），不改视频编码/解码分辨率；触控坐标继续按 SurfaceView 实际宽高映射到视频坐标，黑边区域不误触。
- 修复 `updateSurfaceLayout` 与 `connected` 赋值的竞态：只判断 `videoW/videoH > 0`，避免首次竖屏连接短暂被拉伸。

### 4. 长按日志弹窗（约 3 秒）
- 内存环形日志 `ArrayDeque<String>` 最多 60 条，带 `HH:mm:ss` 时间戳；同时 `Log.i(TAG, ...)` 输出 logcat。
- 触发点：顶部状态/说明文字（截图黄圈位置，未连接时可见；连接后顶部面板隐藏）；连接后侧边按键条的「拖动」手柄、隐藏后的「按键」标签（长按 550 ms 触发，轻点/拖动不误触发）。
- 弹窗居中、黑底白字 11sp、最多 20 行、显示最后约 18 条日志，3 秒后自动消失；再次长按会刷新并重新计时。
- 服务端日志线程的每一行都写入日志缓冲，连接失败时弹窗可看到完整服务端报错（含 Android 14/15 虚拟显示失败原因）。

### 5. 其他
- 去掉 `MainActivity` 中旧版未使用代码；服务端启动日志增加 `release=<Android 版本>` 便于真机反馈。
- 版本号 0.2.0 → 0.3.0，versionCode 11 → 12；应用名、图标不变。
- 体积 115,963 → 140,539 字节（+24,576 字节，主要是 SPAKE2/Ed25519/TLS 配对与 X.509 代码；R8 已压缩裁剪）。

## 产物校验

- APK 内 `classes.dex` SHA-256：`a57989c9fbef508db92bdebeae7413735cd8efb676a6b4d93ed1247f1456146e`（与 `build/classes.dex` 一致）
- APK 内 `assets/jkc_simple_server.dex` SHA-256：`1b756e2d02c7ca9397762a6c7023a37643b54ae1ddb05941346745bc71954086`（与 `client/assets/jkc_simple_server.dex` 一致）
- APK 16 个文件：AndroidManifest.xml、resources.arsc、assets/jkc_simple_server.dex、classes.dex、2 个 xml、10 个 webp；无 `lib/`。
- `aapt dump badging`：package `com.jkc.remote.simple` versionCode 12 versionName 0.3.0 compileSdk 36，sdkVersion 24 targetSdkVersion 28，权限仅 `android.permission.INTERNET`，label `简控`。
- `apksigner verify`：v2=true、v3=true、v1=false；签名证书 SHA-256 与 v0.2.0 相同。

## 已知边界

- **未在 Android 14/15 真机上实测**（构建环境无 KVM/模拟器镜像）；只做了 AOSP 源码核对、android-34/35/36 编译、JVM 协议/算法自检。厂商 ROM 若限制 shell 的 `DisplayManager.createVirtualDisplay` 权限，服务端会在日志中报错，需真机确认。
- 控制端配对功能需 Android 10+（API 29+）才有公开 TLS exporter API；Android 7–9 控制端仍可用传统 5555。
- 被控端随机端口需 Android 11+ 的无线调试（其余版本用传统 5555）。
- 扫描仍只扫同 Wi-Fi `/24` 的 5555 端口，不扫随机端口（避免额外 mDNS 权限/体积）。
- 未发布到 GitHub（本轮未要求发布）。
