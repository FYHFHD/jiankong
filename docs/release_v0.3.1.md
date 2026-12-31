# 简控 v0.3.1 版本说明

日期：2026-12-31（未发布 GitHub，仅本地产物）
包名：`com.jkc.remote.simple`　versionCode 13　versionName 0.3.1
APK：`简控-v0.3.1.apk`　140,539 字节（约 137.2 KB）
SHA-256：`62431da0138c591d8f9fb841ec7cd20248c2d10da5913ffc3a955ff3d125b513`
签名：与 v0.2.0 / v0.3.0 相同签名证书（SHA-256 `6f0bb5d6710e210ff6f249c4a0c6f474a8efc4561a0703081d4ad11e461da5d9`），v2/v3 验签通过，可直接覆盖安装。

## 修复 1：打开游戏 / 退出游戏后画面非常小（比例适配失效）

**现象**：远程打开横屏游戏时游戏画面缩成居中一小块（约 45% 屏幕），退出游戏回到竖屏桌面后桌面也缩成一小块（约 42% 屏幕）；截图实测宽高比仍正确，但只占屏幕不到一半。

**根因**：等比适配 `updateSurfaceLayout()` 使用 `root.getWidth()/getHeight()` 与 `videoW/videoH` 计算 fitCenter 尺寸。转屏瞬间流程为：
1. 服务端检测到目标旋转（200 ms 轮询）→ 重建编码器并发新 `S_CONFIG`；
2. 客户端收到新宽高后 `setRequestedOrientation(...)` 请求转屏，同时立刻调用 `updateSurfaceLayout()`；
3. 此时 `root` 还是**旧方向尺寸**（例如横屏 2400×1080 的 root 去适配竖屏视频 1080×2336，算出 499×1080），或竖屏 root 适配横屏视频算出 1080×499；
4. 转屏后原来的 `root.addOnLayoutChangeListener` 并不可靠地再次触发重算（或被 system/configChanges 路径跳过），SurfaceView 的 LayoutParams 就停留在旧尺寸算出的那个小矩形，之后一直不再更新。

**修复（v0.3.1）**：
- 新增 `scheduleSurfaceLayout()`：立即调用 `updateSurfaceLayout()`，并 `root.post` + 延迟 80 / 220 / 500 ms 再算，覆盖转屏动画与窗口尺寸异步更新。
- 新增 `onConfigurationChanged(Configuration)` 覆写：任何方向/屏幕尺寸配置变化都重新 `applyImmersiveFullscreen()` + `scheduleSurfaceLayout()`。
- 新增 `root.getViewTreeObserver().addOnGlobalLayoutListener`：任何一次全局布局结束都按 `root` 当前真实宽高重算 `ViewportFit.fit`（尺寸已正确时 `updateSurfaceLayout` 直接返回，不会死循环）。
- `surfaceCreated` / `surfaceChanged` / `S_CONFIG` 分支 / `closeConnection` / `handleDisconnected` 全部改走 `scheduleSurfaceLayout()`。

## 修复 2：全屏不完整 → 沉浸式全屏

- 控制端原先保留系统状态栏（截图可见 5:15 / 信号 / 电量）和导航栏，画面区域被压缩。
- v0.3.1 新增 `applyImmersiveFullscreen()`：隐藏控制端状态栏与导航栏（`IMMERSIVE_STICKY`，从屏幕边缘滑动可临时唤出系统栏），`onCreate`、`onWindowFocusChanged(true)`、`onConfigurationChanged` 及转屏后 400 ms 重新应用；Android 9+ 设置 `LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES` 使用挖孔/刘海区域。
- 效果：主屏 1080×2400、目标 1080×2336 时，竖屏画面占满 1080×2336（仅上下共 64 px 黑边，比例不变）；横屏 2400×1080、目标 2336×1080 时占满 2336×1080（仅左右共 64 px 黑边）；不再出现 45% 小画面。
- 仍然不强制拉伸、不裁剪；触控按 SurfaceView 实际显示区域映射，黑边不误触。

## 修复 3：每次连接都重复弹 ADB 授权（传统 5555）

**根因**：v0.2.0 起为安全每次连接调用 `AdbCrypto.generateEphemeral()` 生成新 RSA 密钥，不落盘；目标机 adbd 不认得新公钥，每次都会弹“允许 USB 调试吗”。

**修复（v0.3.1）**：传统 5555 改用 App 私有目录持久化密钥 `jkc_adb_key.bin`（PKCS#8，仅私钥，2048 位 RSA）：
- `SelfAdb` 新增构造 `SelfAdb(listener, tlsKeyFile, plainKeyFile)`；传统明文连接调用 `loadOrCreatePlainKey()` 读取/首次生成 `jkc_adb_key.bin`；
- **首次**连接仍会弹一次授权（标准 ADB 机制无法绕过）：需在目标机弹窗勾选“一律允许 / 始终允许这台计算机”再点“允许”，adbd 把公钥写入自己的授权列表；
- 之后连接直接 `A_CNXN`：客户端收到第一个 `A_AUTH` token 后用同一把持久密钥签名，adbd 验签通过，不再弹窗（长按日志可见“等待目标机授权”只在首次出现）；
- 与无线调试配对密钥 `jkc_tls_key.bin` **分开保存**：避免未配对时连接随机端口却误创建/误用 TLS 配对密钥，仍能给出“请先配对”的明确提示；
- 未使用网上 ADB 库：自研链路已完整覆盖明文签名/公钥授权 + 无线调试 TLS 配对，体积不增加。
- 失效场景：清除应用数据/卸载应用后本地密钥被删，或目标机“撤销 USB 调试授权”/取消无线调试配对，需重新授权一次。

## 其他

- 顶部状态文案与授权提示改为“首次需要勾选一律允许/始终允许”；日志仍保留最近 60 条，长按约 3 秒弹出。
- 服务端源码未改（`jkc_simple_server.dex` 与 v0.3.0 字节一致，SHA-256 `1b756e2d02c7ca9397762a6c7023a37643b54ae1ddb05941346745bc71954086`），Android 14/15 的 `DisplayManager` 镜像优先 + `SurfaceControl` 回退逻辑不变。
- versionCode 12 → 13，versionName 0.3.0 → 0.3.1；体积保持 140,539 字节（压缩后恰好相同）。
- 新增 JVM 测试 5 项（传统 5555 持久密钥文件创建、首次签名/公钥格式、持久密钥一次签名轮通过、密钥复用不重生成等），JVM 自检 29/29 → **34/34**。

## 产物校验

- APK：140,539 字节，SHA-256 `62431da0138c591d8f9fb841ec7cd20248c2d10da5913ffc3a955ff3d125b513`
- APK 内 `classes.dex`：84,864 字节，SHA-256 `21c1e14aae208e5fb693f8dc889defb7617c4f243115c8d2586d11bd577b76bb`（与 `build/classes.dex` 一致）
- APK 内 `assets/jkc_simple_server.dex`：18,648 字节，SHA-256 `1b756e2d02c7ca9397762a6c7023a37643b54ae1ddb05941346745bc71954086`
- `aapt dump badging`：versionCode 13 versionName 0.3.1，sdkVersion 24 targetSdkVersion 28，权限仅 INTERNET，label 简控
- `apksigner verify`：v2=true、v3=true、v1=false、1 signer
- 干净复现：解压源码 zip 到空目录重跑 build.sh 得到字节完全一致的 APK（哈希一致）

## 已知边界

- **未真机实测**：当前环境无 Android 真机/KVM/模拟器镜像；转屏布局修复、沉浸式全屏、5555 持久授权均需真机确认。
- 传统 5555 首次必须勾选“一律允许/始终允许”；如果只点“允许”不勾选，部分 ROM 不会保存公钥，下次仍会弹窗（这是目标机 adbd 行为，非客户端可绕过）。
- 部分 ROM 在无线调试或重启后清除 5555 授权，同样会再弹一次；重新勾选一律允许即可。
- 转屏/退游戏后如果仍出现布局异常，请长按顶部文字或侧边“拖动”手柄查看日志里的 `surface fit WxH in RWxRH video=VWxVH` 行并反馈。
