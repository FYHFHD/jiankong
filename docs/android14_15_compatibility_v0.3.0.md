# 简控 v0.3.0 · Android 14 / 15 兼容性检查报告

日期：2026-12-31
结论：**静态检查 / 编译检查通过；Android 14/15 被控端路径已按 AOSP 源码改写；但本环境没有 Android 14/15 真机或模拟器，未做系统级实测。**

## 1. 检查环境

- 构建机：2 核 Linux 云主机，无 `/dev/kvm`，Android SDK 无 emulator / system-images，无法启动 Android 14/15 系统镜像。
- 已有 SDK：`platforms/android-34`、`android-35`、`android-36` 的 `android.jar`；build-tools 36.0.0；JDK 17。
- 源码参考：
  - `aosp-mirror/platform_frameworks_base` 的 `android14-release`、`android15-release`、`android16-release`、`master` 分支；
  - `android.googlesource.com` 的 `android-15.0.0_r1` 标签 `core/java/android/view/SurfaceControl.java`；
  - `android-14.0.0_r1` 的 `SurfaceControl.java`、`DisplayInfo.java`；
  - 对照实现：scrcpy v3.3.1 `video/ScreenCapture.java`、`wrappers/DisplayManager.java`（仅作方案核对，未复制代码）。

## 2. 控制端（简控 App）在 Android 14 / 15 上的检查

| 检查项 | 结果 | 依据 |
|---|---|---|
| 全量编译（客户端 + third_party + 服务端） | **通过** | 分别以 android-34 / 35 / 36 `android.jar` 为 bootclasspath，`javac -source 8 -target 8` 退出码均为 0 |
| TLS exporter 公开 API | **存在** | `android.net.ssl.SSLSockets.exportKeyingMaterial(SSLSocket, String, byte[], int)` 在 API 29+ 公开；已在 android-34/35/36 `android.jar` 用 javap 确认 |
| TLS 1.3 | **系统支持** | Android 10+ Conscrypt 支持 TLSv1.3；`AdbCrypto.upgradeToTls` 强制只启用 TLSv1.3，不支持时给出中文错误（需 Android 10+） |
| 配对随机端口（Android 11+ 无线调试协议） | **协议层已测** | JVM mock：TLS 1.3 + exporter + SPAKE2 + HKDF + AES-128-GCM PeerInfo 配对成功；错配对码被拒绝；配对后同一密钥 TLS 连接 mock 无线调试端口成功 |
| 权限与 targetSdk | **无新增风险** | 仅 `INTERNET`；targetSdk 28；Android 14/15 未变更明文 `usesCleartextTraffic` 行为（仍允许局域网 TCP） |
| 16 KB 页大小（Android 15 要求） | **不受影响** | APK 内 16 个文件，无 `lib/`、无 `.so`，纯 Java/dex；系统 MediaCodec 由 ROM 提供 |
| edge-to-edge 强制（Android 15 对 targetSdk 35） | **不受影响** | targetSdk 28 < 35，系统不强制 edge-to-edge；原有布局继续兼容 |
| 隐藏 API 使用 | 控制端 **不使用** Android 隐藏 API（仅反射调用公开类 `android.net.ssl.SSLSockets`） | 代码审查 |
| 屏幕适配 | **已加纯计算测试** | `ViewportFit.fit` 6 个用例通过：竖屏 1080×2336 入 1080×2400 → 1080×2336；横屏 2336×1080 入 2400×1080 → 2336×1080；1920×1080 入 2340×1080 → 1920×1080（保持 16:9 不拉伸）；旋转瞬时保持比例；未连接填满容器 |

## 3. 被控端（app_process 服务端）在 Android 14 / 15 上的关键发现与修复

### 3.1 发现：Android 15 删除了 SurfaceControl 静态虚拟显示方法

v0.2.0 服务端通过反射调用：
`SurfaceControl.createDisplay` / `destroyDisplay` / `setDisplaySurface` / `setDisplayProjection` / `setDisplayLayerStack`。

- **Android 14**（`android-14.0.0_r1` `SurfaceControl.java`）：上述 5 个公开静态方法仍存在（约 2329–2396 行），v0.2.0 路径可用。
- **Android 15**（`android-15.0.0_r1` `SurfaceControl.java`）：搜索 `createDisplay`、`destroyDisplay`、`setDisplaySurface`、`setDisplayProjection`、`setDisplayLayerStack`，**只剩 `SurfaceControl.Transaction` 的实例方法**（3594/3612/3634 行）；`SurfaceControl` 类本身不再有这些静态方法。若仍按 v0.2.0 调用，`Class.getMethod("createDisplay", ...)` 会抛 `NoSuchMethodException`，**Android 15 目标机无法创建虚拟显示**。

### 3.2 修复：Android 14+ 优先走 DisplayManager 自动镜像虚拟显示

AOSP `DisplayManager.java` 中存在静态隐藏方法：

```java
@RequiresPermission(Manifest.permission.CAPTURE_VIDEO_OUTPUT)
public static VirtualDisplay createVirtualDisplay(String name, int width, int height,
        int displayIdToMirror, Surface surface)
```

核对结果：
- `android14-release` `DisplayManager.java` 1567 行：存在；
- `android15-release`（及 `android-15.0.0_r1`）`DisplayManager.java` 1613 行：存在；
- `android16-release` 1834 行：存在；`master` 1714 行：存在；
- `android13-release` / `android12-release`：**不存在**（所以旧版继续走 SurfaceControl 回退）；
- 权限 `CAPTURE_VIDEO_OUTPUT`：adb shell（uid 2000）具备；scrcpy v3.3.1 也是用 shell 身份优先调用该方法（其次才回退 SurfaceControl），说明这是 shell 可用路径。

服务端 v0.3.0 改动（`Server.java`）：
1. 新增 `createMirrorDisplay(w, h, surface)`：反射调用上述 `DisplayManager.createVirtualDisplay("jkc-simple", w, h, 0, surface)`，返回 `VirtualDisplay`（`VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR` 由框架内部设置，自动镜像主屏）。
2. `Session.createMirrorEncoder`：先 `MediaCodec.configure` → `createInputSurface` → `start` 拿到输入 Surface，再创建镜像虚拟显示；4 套编码配置（自动 / CQ / CBR 8M / High profile）依次尝试。
3. 若 `DisplayManager` 路径整体失败（方法不存在 / 权限 / OEM 限制），立即回退原 `createDisplay + createEncoder + setDisplaySurface` 的 `SurfaceControl` 路径；**两条路径都失败时把两边错误合并抛出**：`创建虚拟显示失败: DisplayManager=...; SurfaceControl=...`，写入日志弹窗。
4. 清理顺序：先 `VirtualDisplay.release()`，再 `codec.stop/release()`，旋转重建/断开/异常时都会释放；`destroyDisplay` 仅在 SurfaceControl 路径调用。
5. 服务端启动日志增加 `release=<Build.VERSION.RELEASE>`，方便真机确认系统版本。

### 3.3 display 信息与隐藏 API 检查

| 项 | Android 14 | Android 15 | 说明 |
|---|---|---|---|
| `IDisplayManager.getDisplayInfo(int)` | 存在 | 存在（`DisplayManagerGlobal` 216 行调用 `mDm.getDisplayInfo`） | `getDisplaySpec` 反射调用 |
| `DisplayInfo.logicalWidth/logicalHeight/rotation/layerStack` | 字段存在（已核对 android-14 源码） | 字段存在（`DisplayInfo.java` 59/150/158/182 行） | `getIntField` 读取 |
| `SurfaceControl.Transaction` / `openTransaction/closeTransaction` | 存在 | `openTransaction/closeTransaction` 存在（1625/1638 行） | 仅 SurfaceControl 回退路径使用 |
| `VMRuntime.setHiddenApiExemptions(["L"])` | 存在 | 存在 | `app_process` 启动时调用；v0.2.0 已在真机使用同类隐藏 API |
| `IInputManager.injectInputEvent` | 存在 | 存在 | 触控/按键注入，与 v0.2.0 相同 |
| `MediaCodec` H.264 硬编 | 系统 API | 系统 API | 4 套配置回退；Android 14/15 无公开 API 移除 |
| 16 KB 页 / edge-to-edge | — | 纯 dex，无 native；targetSdk 28 | 不受影响 |

## 4. 验证矩阵

| 验证 | 方式 | 结果 |
|---|---|---|
| 客户端 Android 14 编译 | android-34 `android.jar` | PASS |
| 客户端 Android 15 编译 | android-35 `android.jar` | PASS |
| 客户端 Android 16 编译 | android-36 `android.jar` | PASS |
| 服务端 Android 14 编译 | android-34 `android.jar` | PASS |
| 服务端 Android 15 编译 | android-35 `android.jar` | PASS |
| 服务端 Android 16 编译 | android-36 `android.jar` | PASS |
| SPAKE2 算法 | BoringSSL oracle 512 条向量 | 512/512 PASS |
| 配对 + TLS ADB + 明文 ADB + 适配（JVM mock） | `tests/jvm/JvmSelfTest.java` | 29/29 PASS |
| Android 14 真机 / 模拟器 | — | **未执行（环境无 KVM / 无镜像）** |
| Android 15 真机 / 模拟器 | — | **未执行（环境无 KVM / 无镜像）** |

## 5. 真机需要确认的点与排查方法

1. **Android 14 / 15 目标机能否创建镜像虚拟显示**：连接后若失败，界面会显示 `失败：...｜服务端: [JKC-SIMPLE] session ended: java.io.IOException: 创建虚拟显示失败: DisplayManager=...; SurfaceControl=...`；也可长按顶部文字看完整日志。把该行反馈即可定位是权限被 OEM 拦截（`SecurityException`）还是方法被改。
2. **编码器差异**：不同 ROM 的 H.264 编码器对自动码率/CQ 支持不同；服务端会依次尝试 4 套配置并记录失败步骤（`configure` / `start` / `createVirtualDisplay`）。
3. **旋转**：Android 14/15 上旋转后 200 ms 轮询检测 `rotation` / 逻辑宽高变化，释放旧 VirtualDisplay 与编码器并重建；客户端收到新 `S_CONFIG` 后等比适配。
4. **无线调试配对**：需目标机 Android 11+ 且打开“无线调试 → 使用配对码配对设备”；控制端需 Android 10+。配对弹窗关闭/配对码输错会显示对应中文提示；配对成功后连接端口是无线调试主页面显示的另一个随机端口。
5. **数据删除**：卸载应用或系统设置里“清除数据”会删除 `jkc_tls_key.bin`，需重新配对（不影响传统 5555 临时密钥方式）。

## 6. 结论

- Android 14：原 `SurfaceControl` 路径仍可用，新的 `DisplayManager` 镜像路径也存在，双路径保障。
- Android 15：原 `SurfaceControl` 静态虚拟显示方法已被 AOSP 删除；v0.3.0 已改为 `DisplayManager.createVirtualDisplay` 优先，静态检查与编译通过，**但必须真机确认 OEM 对 shell 调用的权限策略与编码器行为**。
- 除上述真机确认项外，未发现 Android 14/15 对控制端、配对协议、TLS、16 KB 页、edge-to-edge 的其他阻塞项。
