# 简控 v0.3.2 版本说明

日期：2026-12-31（未发布 GitHub，仅本地产物）
包名：`com.jkc.remote.simple`　versionCode 14　versionName 0.3.2
APK：`简控-v0.3.2.apk`　148,731 字节（约 145.2 KB）
SHA-256：`0fb7ea461de9d173bd79e7e2025d841a79d64ddc223ba8ed98458a73e29aa269`
签名：与 v0.2.0 / v0.3.0 / v0.3.1 相同签名证书（SHA-256 `6f0bb5d6710e210ff6f249c4a0c6f474a8efc4561a0703081d4ad11e461da5d9`），v2/v3 验签通过，可直接覆盖安装。

## 修复 1：打开/退出横屏游戏后画面非常小（彻底重写适配布局）

**现象（v0.3.1 装机反馈）**：打开横屏游戏缩成居中一小块（左右巨大黑边），退出游戏回到竖屏桌面后桌面仍缩成很小一块；v0.3.1 的 `onConfigurationChanged` + 全局布局监听 + 多次延迟重算仍未解决。

**根因**：v0.3.1 仍依赖“转屏后按 `root.getWidth()/getHeight()` 重算 SurfaceView 的 `LayoutParams`”这一异步路径，任何一次重算抢在窗口尺寸更新之前都会算出旧方向下的小矩形并停留；`root.addOnLayoutChangeListener` 在部分时序下也不会再触发重算。

**修复（v0.3.2）**：
- 新增内部类 `FitFrameLayout extends FrameLayout` 作为根容器（`root = new FitFrameLayout(this)`）。
- `onMeasure`：先读取当前 `DisplayCutout` 安全区，再用**本次测量的真实宽高** `W×H` 与 `videoW×videoH` 调 `ViewportFit.place(...)` 算出 `{left, top, w, h}`，直接把 `surfaceView` 的 `LayoutParams` 设为 `w×h`、`Gravity.TOP|START`，再 `super.onMeasure` 并兜底 `surfaceView.measure(EXACTLY w, EXACTLY h)`。
- `onLayout`：`super.onLayout` 后把 `surfaceView` 精确 `layout(left, top, right, bottom)` 到安全区内的等比矩形；只在矩形变化时打一条 `FitFrameLayout rect=l,t,w,h root=WxH cut=L/T/R/B video=VWxVH` 日志。
- 删除 `ViewTreeObserver.OnGlobalLayoutListener` 的全局重算与 `updateSurfaceLayout` 里对 `root.getWidth()/Height` + `setLayoutParams` 的旧逻辑；`updateSurfaceLayout()` 退化为 `root.requestLayout()`，`scheduleSurfaceLayout()` 仍立即 + 120/350 ms 触发重新布局（仅作为额外保险，不再承担计算）。
- `surfaceCreated/surfaceChanged` 不再调用 `scheduleSurfaceLayout`；`S_CONFIG`（含旋转）、`applyClientOrientationToVideo`、`closeConnection/handleDisconnected` 照常触发重新布局。
- 效果：无论转屏动画中 `root` 尺寸怎么变，每次测量/布局都用当次真实尺寸同步算好，不存在旧尺寸缓存；竖屏 1080×2400 / 视频 1080×2336 无挖孔时 rect=`0,32,1080,2336`，横屏 2400×1080 / 视频 2336×1080 无挖孔时 rect=`32,0,2336,1080`。

## 修复 2：顶部摄像头/挖孔区域显示不完全

**根因**：v0.3.1 设置 `LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES` 后画面延伸到挖孔下方，顶部被摄像头遮住；同时面板文字也未避开挖孔。

**修复（v0.3.2）**：
- `FitFrameLayout` 在 `onApplyWindowInsets`、`onMeasure`、`onLayout`、`onAttachedToWindow` 读取 `WindowInsets.getDisplayCutout()` 的 `safeInsetLeft/Top/Right/Bottom`（Android 9+，API 28；旧版为 0）。
- 新增纯函数 `ViewportFit.place(rootW, rootH, cutL, cutT, cutR, cutB, videoW, videoH)`：先扣除四边安全区得到安全矩形，再在安全矩形内 fitCenter，返回 `{left, top, width, height}`；挖孔安全区非法/相互重叠时自动退回整屏，保证画面仍完整。
- 竖屏顶部挖孔 80 px、安全区 1080×2320、视频 1080×2336 → 画面 1073×2320，top=80，左右各 3 px 居中，完整落在摄像头下方；横屏左侧挖孔 90 px、2400×1080、视频 2336×1080 → 画面 2310×1068，left=90，top=6，完整避开左侧摄像头。
- 面板 `padding` 同步加上 `cutL/cutT/cutR`，未连接时的说明文字不会被挖孔挡住；挖孔区留黑，不拉伸不裁剪。

## 修复 3：一直重复配对 / 每次都要重新连接 ADB

**排查结论**：核对 AOSP Android 11 `adb/daemon/auth.cpp`、`pairing_server` 与 libadb 源码后，确认自研配对协议格式（SPAKE2、AES-GCM、TLS exporter `adb-label\0`、PeerInfo 8192B）与通用实现一致；已保存的 `jkc_tls_key.bin`（配对密钥）和 `jkc_adb_key.bin`（5555 持久密钥）会在覆盖安装时保留。重复配对的真正痛点是：**Android 11+ 无线调试每次重新打开后“连接端口”是随机变化的，App 之前只保存旧端口/只扫 5555，用户找不到新连接端口，只能重新走一次“配对端口 + 配对码”流程**。

**修复（v0.3.2）**：
- 新增 `NsdManager` mDNS 发现 `_adb-tls-connect._tcp`（与 Android 无线调试/adb 相同的服务类型）：
  - **配对成功后**自动开始 mDNS 发现，按配对的 IP 匹配到目标机当前无线调试连接端口，自动回填到「ADB端口」并提示“已自动发现…无需重新配对，直接点连接”；
  - **每次启动 App**若已保存过 IP，也在后台自动用 mDNS 找一次该 IP 的最新连接端口，端口变化时自动更新输入框与 `SharedPreferences`；
  - **点「扫描 ADB 设备」**时并行做 5555 TCP 扫描 + mDNS 发现，无线调试结果带 `[无线调试 TLS]` 标记，点一下回填；
  - mDNS 结果只接受 IPv4、过滤回环；`auto` 模式下不会自动把用户保存的传统 `5555` 端口改成需要配对的 TLS 端口（除非本地已存在已配对密钥 `jkc_tls_key.bin`）。
- 连接仍复用已保存的 `jkc_tls_key.bin`：配对一次后（未在目标机取消配对/未卸载或清除 App 数据）后续直接 TLS 1.3 握手并通过，不再需要 6 位配对码；传统 5555 仍用 `jkc_adb_key.bin` 持久密钥。
- 仅使用系统 `NsdManager`，不新增加任何权限（仍只有 `INTERNET`），不引入外部 ADB 库/二进制，体积增加约 8.2 KB。
- 若 `NsdManager` 在个别 ROM 上不可用，会自动提示并回退为手动填端口/扫描，不影响原有配对与连接。

## 其他

- 顶部说明文案升级到 v0.3.2，补充“配对只需一次；连接端口自动发现/回填”；启动日志打印是否已保存配对密钥（`jkc_tls_key.bin` 字节数）。
- 服务端未改：`jkc_simple_server.dex` 与 v0.3.0/v0.3.1 字节一致（18,648 字节，SHA-256 `1b756e2d02c7ca9397762a6c7023a37643b54ae1ddb05941346745bc71954086`）。
- versionCode 13 → 14，versionName 0.3.1 → 0.3.2；APK 140,539 → 148,731 字节（+8,192 字节）。
- JVM 自检 34/34 → **38/38**（新增 4 项 `ViewportFit.place` 挖孔安全区与居中摆放测试）；SPAKE2 512/512。

## 产物校验

- APK：148,731 字节，SHA-256 `0fb7ea461de9d173bd79e7e2025d841a79d64ddc223ba8ed98458a73e29aa269`
- APK 内 `classes.dex`：95,068 字节，SHA-256 `c6cebc8391945747bb448c011bb767996c1342ba28872ad5a4be062ae8ae5d4a`（与 `build/classes.dex` 一致）
- APK 内 `assets/jkc_simple_server.dex`：18,648 字节，SHA-256 `1b756e2d02c7ca9397762a6c7023a37643b54ae1ddb05941346745bc71954086`
- `aapt dump badging`：versionCode 14 versionName 0.3.2，sdkVersion 24 targetSdkVersion 28，权限仅 INTERNET，label 简控
- `apksigner verify`：v2=true、v3=true、v1=false、1 signer
- 编译：android-34 / android-35 / android-36 的 `android.jar` 下客户端与服务端均通过

## 已知边界（务必阅读）

- **未真机实测**：当前环境无 Android 真机/KVM/模拟器；`FitFrameLayout` 在真实 SurfaceView 上转屏/退游戏的最终表现、挖孔 `DisplayCutout` 在沉浸式全屏下的返回值、`NsdManager` 在真机 Wi-Fi 下对 `_adb-tls-connect._tcp` 的发现，均需真机确认。
- **必须覆盖安装，不要卸载旧版**：卸载或清除应用数据会删掉 `jkc_tls_key.bin` / `jkc_adb_key.bin`，需要重新配对/授权一次；覆盖安装则保留已配对密钥，v0.3.2 启动后会自动尝试找新端口。
- 传统 5555 首次必须勾选“一律允许/始终允许”再点“允许”；只点“允许”不勾选，部分 ROM 不会保存公钥。
- 个别 ROM/路由器若禁用了多播或 `NsdManager` 不可用，mDNS 自动发现会失败并提示；此时点「扫描 ADB 设备」或手动填目标机无线调试主页面的连接端口即可，配对密钥仍然有效，不需要重新配对。
- 若仍出现小画面/顶部被挡/重复配对，请长按顶部说明文字或连接后长按侧边“拖动”手柄约 3 秒，把日志里的 `FitFrameLayout rect=...`、`FitFrameLayout root=... cut=...`、`mDNS ...`、`自动发现无线调试连接端口 ...` 行反馈。
