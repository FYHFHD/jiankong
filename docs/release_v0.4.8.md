# 简控 v0.4.8 版本说明

对应 APK：`简控-v0.4.8.apk`（`versionCode 29`，`versionName 0.4.8`，包名 `com.jkc.remote.simple`，minSdk 24 / targetSdk 28，权限 `INTERNET` + `RECORD_AUDIO`）
目标机助手：`jkc_mic_helper.apk`（`com.jkc.mic`，`versionCode 2`，`versionName 1.1`，本版未改助手与服务端代码）

## 一、本次修复：麦克风助手不再反复安装

### 根因

v0.4.7 为了保证旧助手被覆盖，把「推送 + `pm install -r -g` 覆盖安装」放在每次 `prepareTargetMicHelper()` 里：连接时（开启传声状态下）调用一次，连接后每次点「传声开」再调用一次，且安装失败/签名不一致时还会卸载重装。因此用户真机上同一个 12KB 的 `com.jkc.mic` 被重复安装了数百次，安装弹窗/日志刷屏，应用也不干净。

### v0.4.8 修复逻辑（安装一次，之后只检查不安装）

`MainActivity.prepareTargetMicHelper()` 改为「先查后装」：

1. **先查目标机已装版本**：执行 `dumpsys package com.jkc.mic | grep -E 'versionCode=|RECORD_AUDIO'`（4 秒超时）。只有当输出确实包含 `com.jkc.mic` 时才解析 `versionCode=`；解析不到或查询失败一律视为未安装（`-1`），避免旧 ROM `dumpsys` 返回全量包列表时把别的包的版本号误当助手版本。
2. **已安装 v1.1 或更新（`versionCode >= 2`）**：直接跳过推送与 `pm install`，日志写入「目标机麦克风助手已安装 v1.1（versionCode=N），跳过重复安装」。仅当 dump 显示 `RECORD_AUDIO` 权限行且不是 `granted=true` 时，补一条 `pm grant com.jkc.mic android.permission.RECORD_AUDIO`，同样不重装。
3. **未安装 / 版本低于 2 / 查询失败**：才 `extractAsset` → `push` 到 `/data/local/tmp/jkc_mic_helper.apk` → `pm install -r -g` 安装 v1.1；仅当明确返回 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`（旧签名不一致）时才先 `pm uninstall` 再装一次。安装后再 dump 校验 `versionCode >= 2`，成功日志「目标机麦克风助手 v1.1 安装完成（仅此一次，之后不再重复安装）」；失败则记日志并跳过启动，不再循环重试安装。
4. **不重复启动服务**：启动前执行 `dumpsys activity services com.jkc.mic | grep -c 'MicService'`，已在运行则跳过 `am start-foreground-service`，日志「目标机麦克风助手服务已在运行，跳过重复启动」；未运行才启动。
5. Android 11+ 目标机（`targetSdk >= 30`）与之前一样直接返回，不安装助手，由服务端直接采集。

结论：连接一次后，后续每次连接/切换传声只会查询目标机状态并跳过安装；只有卸载助手、安装旧版或首次连接时才会安装一次。

## 二、初始连接页界面二次改版（利用率与美观优先）

保持 v0.4.7 的深色渐变风格，但把「五张卡片 + 大段说明」压缩成「主卡片 + 辅助卡片 + 提示 + 传声」的层次，去掉重复描述和碎片间距，屏幕空间利用到极限且仍保留呼吸感：

- **整页自适应布局**：`ScrollView(fillViewport=true)` + 内容顶部/底部等权 `Space(weight=1)`。高屏手机整组内容垂直居中，上下留白均匀铺满；小屏自动压缩到 6dp 最小留白并可滚动，不再出现底部大片空白或内容挤在一起。
- **品牌区**：48dp 蓝青渐变圆角「简」徽标 +「简控」24sp +「无客户端 · ADB 内网直连」副标题 + 右侧 `v0.4.8` 胶囊版本标签。
- **主连接卡片（20dp 大圆角、深蓝渐变 + 细亮描边 + 4dp 阴影）**：整页唯一视觉重心。
  - 顶部状态行：「●」状态圆点（按状态自动变色：已连接绿、失败/断开红、进行中蓝）+ 状态文字（单行/两行截断，长按看日志）+「日志」胶囊按钮（替代原来单独的大日志入口）。
  - 「连接目标」标题 + 右侧「局域网 IP · ADB 端口」弱提示。
  - IP / 端口输入框同排放置（高 50dp、14dp 圆角、聚焦蓝描边），下方 52dp 全宽蓝青渐变主按钮「连接目标设备」。
- **「无线调试与附近设备」合并卡片（18dp 圆角）**：把 v0.4.7 的两张卡片合并，减少一块卡片和一次间距；配对端口/配对码/74dp「配对」按钮同行，说明压缩为两行内；1dp 分隔线下方是 124dp「扫描附近设备」按钮 + 右侧扫描状态；扫描结果列表保留。
- **使用提示卡片**：三条单行短句（自动进入远程画面 / 传声只由手动关闭 / 点日志查看记录），把原先空余位置变成有用信息。
- **麦克风传声紧凑单行卡片**：36dp「声」徽标 + 标题/说明 + 蓝灰 Switch，保持原有开关状态记忆与行为不变。
- **页脚**：一行弱化文字「无客户端 · ADB 内网直连 · 画面 / 触控 / 传声」。
- **统一样式**：按钮统一 15dp（主）/13dp（次）圆角、粗体、字距 0.03、按压水波纹、去默认阴影；输入框 14dp 圆角、14sp 文字；卡片统一 18dp 圆角 + `#E6101E33` 底 + 淡描边；所有颜色集中为蓝/青/深蓝一套。
- **侧边操控台定位加固**：`ensurePlaced` 在 View 可见但宽高仍为 0（刚从 GONE 切回 VISIBLE 的布局前帧）时每 50ms 重试、最多 40 次，避免操控台偶发停在左上角。
- 连接/配对/传声/侧边操控台/参数面板/日志弹窗逻辑均保持 v0.4.7 行为，未改动协议与服务端。

## 三、兼容性与升级

- 与 v0.2.0–v0.4.7 同一签名证书（SHA-256 `6f0bb5d6710e210ff6f249c4a0c6f474a8efc4561a0703081d4ad11e461da5d9`），可直接覆盖安装，不丢已保存的 ADB 密钥/配对数据/传音开关/参数面板状态。
- 目标机已经装过 v0.4.7 助手 v1.1 的用户：本次升级后首次连接会检测到 `versionCode=2` 并跳过安装，不会再装一次。
- 仍未改动：Android 11+ 目标机无需助手；协议 `S_AUDIO_CONFIG(19)` / `S_AUDIO(20)` / `C_AUDIO_MIC(5)` 不变。

## 四、自检结果

- 客户端 / 服务端 / 助手使用 android-36 SDK 编译通过；R8 压缩通过；APK v2/v3 签名校验通过（证书 SHA-256 同上）。
- `aapt dump badging`：`com.jkc.remote.simple`，`versionCode 29`，`versionName 0.4.8`。
- JVM 自检 **50/50** 通过；SPAKE2 官方 oracle **512/512** 通过。
- 客户端 APK：177,474 字节，SHA-256 `8893c68e3ce0c3b7799d60e57970d411684fde802ba3e3746ac335880d904812`。
- `build/classes.dex`：124,580 字节，SHA-256 `f412e7be54546fae33865b9248124a8f8535a2317f4675005c74f1641559aa1d`。
- `client/assets/jkc_simple_server.dex`：31,240 字节，SHA-256 `1ff5aefd1075fc1a7eaa682b947fbd79ef2dfe0ba39ab9d188726b9f4c7df304`（未改）。
- `client/assets/jkc_mic_helper.apk`：12,432 字节，SHA-256 `13ad59eb6bee56cf5d2e3c23899f16f3f13b4fcb1628cfdb193e5aae0a4ce92f`（未改，versionCode 2 / 1.1）。
- **未真机实测**：当前环境没有 Android 真机/模拟器；「助手只安装一次」与新版首页观感需用户真机确认。使用风险由使用者自行承担。
