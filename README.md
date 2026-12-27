# 简控 · JianKong

> 安卓局域网 ADB 直连远程控制——目标机免装 App、控制端极简低占用、扫描即连。

**当前发布版本：v0.2.0**（`versionCode 11`，`com.jkc.remote.simple`，minSdk 24 / targetSdk 28，权限仅 `INTERNET`）

<img src="brand/icon_v0.2.0/icon_1024.png" width="180" alt="简控图标">

## 下载

- 安装包：见 GitHub **Releases → v0.2.0** 附件 `JianKong-v0.2.0.apk`
- 大小：**115,963 字节（约 113.2 KB）**
- SHA-256：`0c15460693e4abbf80e65f0a1248e4d0f3a7fb0e230fcc35822ef11ea9195074`
- v2/v3 签名校验通过；与原「极简远程」v0.1.x 同签名，可直接覆盖安装

> 说明：v0.2.0 相比 v0.1.9 主要是应用改名「简控」+ 新图标（自适应图标 + 五档 WebP 传统图标）；主体功能与 v0.1.9 相同。体积从约 40 KB 增至约 113 KB 全部来自图标资源。发布版 APK 由项目私钥签名；用源码自行构建会得到你自己的签名，属正常现象。

## 它能做什么

- **扫描 ADB 设备**：扫描当前 Wi-Fi `/24` 网段的 `5555` 端口（48 线程并发、180 ms 超时），结果按 IP 升序显示；点一下结果即把 IP 和端口填入输入框，再点「连接」。
- **目标机免客户端**：通过自研 ADB 客户端连接目标机 adbd，把服务端 dex 推到 `/data/local/tmp` 并用 `app_process` 启动；目标机不装 APK、不 root。
- **显示**：服务端 MediaCodec 硬件 H.264 编码，二进制协议直传；控制端硬件解码直接上屏，跟随目标横竖屏旋转。
- **触控**：触控与画面分通道（视频主通道 + 独立触控端口），支持点击、滑动、多点触控；侧边竖排三大金刚键可拖动、可隐藏。
- **极简**：无音频、无码率调节 UI、无帧缓冲/VSYNC 队列、无丢帧追帧、无扫描历史；码率由系统自动决定（仅编码器拒绝时走 CQ/8M 兜底）。
- **临时密钥**：每次连接现场生成 2048 位 RSA 密钥、不落盘；目标机每次连接弹一次 USB 调试授权，点「允许」即可。启动时清理旧的 `jkc_adbkey*` 残留文件。

## 使用步骤

1. 目标机与手机/平板连同一个 Wi-Fi（不要开 AP 隔离）。
2. 目标机开启开发者选项里的 USB 调试 / 无线调试，并确认系统 adbd 监听 `5555` 端口（传统方式：Android 10 或已执行 `adb tcpip 5555`；本项目暂未实现 Android 11+ 无线调试的 TLS/SPAKE2 配对）。
3. 安装并打开「简控」；点「扫描」找到目标设备，点一下 `IP:端口` 回填，或手动输入 IP 和端口。
4. 点「连接」，在目标机弹窗中点「允许」（每次连接都需要重新授权一次）。
5. 连接后全屏显示画面；右侧可拖动按键条提供返回/主页/多任务，顶部「拖动」手柄可移动，点「隐藏」缩成「按键」标签；横屏时自动夹回屏幕内。

## 从源码构建

仓库包含完整客户端、服务端、资源、图标母版、构建脚本与自检材料。构建依赖：JDK 17、Android SDK 的 `android.jar`（本项目用 android-36 验证）与 build-tools（含 `aapt`、`apksigner`、`zipalign`、`lib/d8.jar`）。

```bash
JAVA_HOME=/path/to/jdk17 \
ANDROID_JAR=/path/to/android-36/android.jar \
BUILD_TOOLS=/path/to/build-tools/36.0.0 \
bash scripts/build.sh
```

- 不设置 `KS` 时输出未签名 `简控-v0.2.0-unsigned.apk`（需自行签名后安装）。
- 设置 `KS`、`KS_PASS`、`KEY_ALIAS`、`KEY_PASS` 时输出已签名 `简控-v0.2.0.apk`。
- 源码在干净状态下可复现与发布版**完全一致**的 `classes.dex`（`d3b6577a…`）与 `assets/jkc_simple_server.dex`（`8507cb8b…`）。

## 仓库结构

```
client/          控制端 Android 工程源码、资源、Manifest（com.jkc.remote.simple）
server/          目标机服务端源码（Server.java / TouchServer.java）
scripts/         build.sh、R8 keep 规则（pg_client.pro / pg_server.pro）
tests/           selftest：临时密钥 mock 认证、ADB 协议 mock 测试
brand/           图标母版与生成脚本（icon_v0.2.0/）
docs/            v0.2.0 发布说明、静态 QA 报告、自检报告
```

## 自检与边界

- 静态 QA 26/26；临时密钥 3 轮独立进程 mock 自检通过（3 个不同公钥指纹、`errors=[]`）。
- 源码验证：`scripts/build.sh` 干净重编通过，产物 dex 哈希与发布版一致。
- **未真机实测**：桌面图标在华为等桌面圆形/圆角遮罩下的效果、改名后应用显示、扫描/拖动/连接/横竖屏跟随等均需真机确认。使用本项目带来的任何风险由使用者自行承担。

## 安全与设计边界

- 仅申请 `INTERNET` 权限；ADB 授权由目标机系统弹窗确认，每次连接重新授权（临时密钥不落盘）。
- 仅面向可信局域网使用；不要在不可信 Wi-Fi 或公网暴露目标机 `5555` 端口。
- 无第三方投屏/视频引擎、无外部 adb 二进制、无网络请求到第三方服务。
- 本项目不提供声音；不承诺适配所有厂商 ROM（编码器/H.264 行为可能随设备不同）。

## 许可证

[MIT](LICENSE)。图标中 Android 机器人造型仅作示意，Android 为 Google LLC 的商标；本项目与 Google 无关。更详细的 v0.2.0 功能、图标与自检说明见 [docs/release_v0.2.0.md](docs/release_v0.2.0.md)。
