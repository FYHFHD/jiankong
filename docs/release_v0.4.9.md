# 简控 v0.4.9 版本说明

对应 APK：`简控-v0.4.9.apk`（`versionCode 30`，`versionName 0.4.9`，包名 `com.jkc.remote.simple`，minSdk 24 / targetSdk 28，权限 `INTERNET` + `RECORD_AUDIO`）
目标机助手：`jkc_mic_helper.apk`（`com.jkc.mic`，`versionCode 2`，`versionName 1.1`，本版未改助手与服务端代码）

## 一、再次修复「麦克风助手仍然重复安装」

### 为什么 v0.4.8 没修干净

v0.4.8 把「是否已安装」绑定在 `dumpsys package com.jkc.mic | grep ...` 的输出解析上。但部分目标机（Android 9/10 定制 ROM）上这条命令存在以下问题，会导致解析结果始终为「未安装」：

- `dumpsys package <pkg>` 耗时较长，超过 4 秒超时后 `SelfAdb.shell()` 抛异常，被 `catch` 成空字符串；
- 部分 ROM 上 `dumpsys package` 对非系统包输出不全/权限受限或输出格式差异，`versionCode=` 解析不到；
- 一旦 `installedCode` 为 `-1`，代码就落入「未安装 → push + pm install」分支，而且每次连接、每次点「传声开」都会重来一次——表现就是依然反复安装。
- 同时 `pm path` 是 v0.4.2–v0.4.6 一直在用、并且在用户目标机上已验证可靠的检测方式（v0.4.6 正是靠它做到过不重复安装）。

### v0.4.9 修复逻辑（已安装 = 绝不进入安装函数）

1. **以 `pm path com.jkc.mic` 为唯一安装判据**：只要输出包含 `package:`，就认定助手已安装，直接跳过 push 与 `pm install`，日志写入「目标机麦克风助手已安装（pm path 命中，versionCode=…），跳过重复安装：不 push、不 pm install」。
2. **`pm path` 返回空时再做一次确认**：等待 150ms 后改用 `pm path com.jkc.mic 2>&1`（5 秒超时）复检；第二次命中同样跳过安装，避免首次 shell 偶发超时导致误判。
3. **只有两次 `pm path` 都没有 `package:` 才安装一次**：进入唯一的 `installTargetMicHelperOnce()`：`extractAsset → push → pm install -r -g`；仅当返回 `INSTALL_FAILED_UPDATE_INCOMPATIBLE` 时卸载一次再装一次；安装后再用 `pm path` 校验是否真的装上。
4. **版本解析仅用于「旧版一次性升级」**：`dumpsys` 超时放宽到 6 秒；只有明确解析到 `0 < versionCode < 2`（旧版 v1.0）且本地没有升级过标记（`mic_helper_v11_upgraded`）时，才执行一次升级并写下标记。此后无论 `dumpsys` 是否读得到，都不会再安装。
5. **读不到版本按已安装处理**：`installedCode <= 0`（解析失败/超时）时不再当作未安装，直接跳过安装，彻底杜绝因 dumpsys 不稳定导致的重复安装。
6. **权限补齐不再依赖 dump**：`RECORD_AUDIO: granted=true` 读不到时直接执行一次幂等的 `pm grant com.jkc.mic android.permission.RECORD_AUDIO`（不会弹安装界面、不会重装），日志「目标机麦克风助手录音权限确认：…」。
7. **服务启动去重保留**：`dumpsys activity services com.jkc.mic | grep -c 'MicService'` 已运行则跳过 `am start-foreground-service`，日志「服务已在运行，跳过重复启动」。
8. Android 11+（`targetSdk >= 30`）仍直接返回，不安装助手；画面/触控/传音/协议/助手/服务端均未改动。

## 二、首页界面

沿用 v0.4.8 的首页二次改版（高屏垂直居中铺满 / 小屏可滚动、20dp 主连接卡片、合并「无线调试与附近设备」卡片、使用提示、紧凑麦克风传声卡片、统一圆角与蓝青配色），仅版本胶囊与 `APP_VERSION` 更新为 `v0.4.9`。

## 三、兼容性与升级

- 与 v0.2.0–v0.4.8 同一签名证书（SHA-256 `6f0bb5d6710e210ff6f249c4a0c6f474a8efc4561a0703081d4ad11e461da5d9`），可直接覆盖安装，不丢 ADB 密钥/配对数据/传音开关/参数面板状态。
- 目标机已装助手 v1.1 的用户：v0.4.9 首次连接通过 `pm path` 命中后永久跳过安装，不会再出现重复安装；已装旧版 v1.0 的目标机会执行唯一一次升级。
- 仍未改动：Android 11+ 无需助手；协议 `S_AUDIO_CONFIG(19)` / `S_AUDIO(20)` / `C_AUDIO_MIC(5)` 不变。

## 四、自检结果

- 客户端 / 服务端 / 助手使用 android-36 SDK 编译通过；R8 压缩通过；APK v2/v3 签名校验通过（证书 SHA-256 同上）。
- `aapt dump badging`：`com.jkc.remote.simple`，`versionCode 30`，`versionName 0.4.9`。
- JVM 自检 **50/50** 通过；SPAKE2 官方 oracle **512/512** 通过。
- 客户端 APK：177,474 字节，SHA-256 `9523db43e0df91baadd82e241ab03445c58339d3694fdbb4a81b4077191147b4`。
- `build/classes.dex`：125,184 字节，SHA-256 `f4672fdad848fa0e1dc8ce5b3f1a0aedef7921d2a306a0b0e61a14e1db18ff21`。
- `client/assets/jkc_simple_server.dex`：31,240 字节，SHA-256 `1ff5aefd1075fc1a7eaa682b947fbd79ef2dfe0ba39ab9d188726b9f4c7df304`（未改）。
- `client/assets/jkc_mic_helper.apk`：12,432 字节，SHA-256 `13ad59eb6bee56cf5d2e3c23899f16f3f13b4fcb1628cfdb193e5aae0a4ce92f`（未改，versionCode 2 / 1.1）。
- **未真机实测**：当前环境没有 Android 真机/模拟器；本次修复仍需要你在真机上装 v0.4.9 后连接/切换传声确认日志是否出现「已安装（pm path 命中），跳过重复安装」。若仍有异常，请把日志页「目标机麦克风助手」相关几行发我。使用风险由使用者自行承担。
