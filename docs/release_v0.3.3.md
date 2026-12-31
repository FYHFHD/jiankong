# 简控 v0.3.3 发布说明（2026-12-31）

产物：`简控-v0.3.3.apk`（148,731 字节，SHA-256 `242ca7643b41b68989270e32e50bc18ec8af2240e4d87e50d61db2bb7bf9ae53`）
版本：`versionCode 15` / `versionName 0.3.3`，包名 `com.jkc.remote.simple`，minSdk 24，targetSdk 28
签名：与 v0.2.0–v0.3.2 同一证书（SHA-256 `6f0bb5d6…61da5d9`），可直接覆盖安装。

## 1. 顶部挖孔黑边 / 画面没有铺满到顶

**原因**：v0.3.2 为“避开摄像头”在 `FitFrameLayout` 里扣除了 `DisplayCutout` 的 `safeInsetTop` 等安全区，再把视频 fitCenter 进剩余矩形，导致挖孔上方和左右两侧留黑边（例如顶部挖孔 80px 时画面变成 1073×2320、top=80）。

**v0.3.3 修复**：
- 新增 `ViewportFit.fullPlace(rootW, rootH, videoW, videoH)`，`FitFrameLayout.rectFor()` 改用它，**不再扣除挖孔区**，画面铺到屏幕最顶/最底/左右边缘（允许 left/top 为负，超出部分被窗口自然裁剪）。
- 等比 cover 的裁剪阈值 6%：两个方向按 cover 放大后各自被裁掉的比例都 ≤ 6% 时用 cover 铺满（保持比例、无黑边）；宽高比差得多（如 16:9 画面放进 20:9 屏幕，裁切 20%）则退回 fitCenter 居中，避免裁掉过多内容。
  - 1080×2336 画面 → 1080×2400 竖屏：`fullPlace` 返回 `{-15, 0, 1110, 2400}`，上下铺满，左右各裁 15px。
  - 2336×1080 画面 → 2400×1080 横屏：返回 `{0, -15, 2400, 1110}`，左右铺满，上下各裁 15px。
  - 1920×1080 画面 → 2400×1080：裁切 20% 超阈值，退回 `{240, 0, 1920, 1080}`。
- `DisplayCutout` 仍会读取，但**只用于顶部说明/输入面板的内边距避让**，不再挤压视频画面；日志 `FitFrameLayout rect=... cut=...` 保留。
- 触控仍按 SurfaceView 实际尺寸与偏移映射（负 left/top 下事件坐标自动包含偏移）。

## 2. 反复配对 / 每次都要重新配对

本轮重新核对了 AOSP 配对协议（`pairing_connection.cpp`、`pairing_auth.cpp`、`aes_128_gcm.cpp`、`tls_connection.cpp`、`AdbDebuggingManager`）与 Android 公钥 524 字节编码，未发现协议字段错误；把重点放在“配对成功但找不到随机连接端口 → 用户以为没配对成功而反复配对”的链路，做了三处加固：

1. **双路 mDNS 发现**：原先只依赖系统 `NsdManager`（部分 ROM/网络下可能发现不到 `_adb-tls-connect._tcp` 或解析失败）。v0.3.3 在 `NsdManager` 之外并行启动**内置原始 UDP mDNS 查询**：
   - 新增普通权限 `CHANGE_WIFI_MULTICAST_STATE`，获取 `WifiManager.MulticastLock`；
   - 优先绑定 5353 加入 `224.0.0.251` 组播，失败则退回临时端口并在查询中置 QU 位请求单播回复；
   - 每 1.1 秒重发一次 PTR 查询 `_adb-tls-connect._tcp.local`，解析响应中的 SRV（端口 + 目标名）与 A（IPv4），拿到端点后与 `NsdManager` 共用同一个 `reportMdnsEndpoint()` 回填/去重/列表逻辑（日志含 `raw mDNS found host:port`）。
2. **配对成功后自动连接**：配对成功 → mDNS 找到连接端口并回填 IP/端口 → 直接自动调用 `startConnect()`（无需用户再找端口/点连接）；6 秒未发现仍给出明确提示“已保存配对密钥，填无线调试主页面的连接端口即可，无需重新配对”。
3. **密钥复用不变**：`jkc_tls_key.bin` 持久保存、配对/连接都复用同一把密钥；启动时若保存了 IP 会自动再找一次最新连接端口。覆盖安装不要卸载旧版（卸载/清数据会删密钥，必须重新配对一次）。

## 3. 验证（未真机实测）

- JVM 自检 **43/43** 通过（新增 5 项 `fullPlace` 用例），SPAKE2 BoringSSL 向量 **512/512**。
- client / server 分别用 android-34、android-35、android-36 的 `android.jar` 编译通过。
- APK：v2/v3 验签通过，16 个文件、无 `lib/`，权限 `INTERNET` + `CHANGE_WIFI_MULTICAST_STATE`，干净重编 SHA-256 一致。
- 未真机实测：全屏铺满在真实挖孔屏上的视觉/触控、原始 mDNS 在真机 Wi-Fi 下的多播发现、目标机配对密钥复用，需要用户装机验证；异常时请长按顶部说明/侧边“拖动”3 秒抓日志（`FitFrameLayout rect=...`、`mDNS ...`、`raw mDNS ...`）。

## 4. 仍未改变

- 极简：无音频、无码率调节 UI、无帧缓冲/追帧。
- 仅额外增加一条普通权限用于 mDNS 多播锁，无新增运行时权限弹窗、无第三方广告/联网服务。
