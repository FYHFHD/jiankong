# 简控图标母版（v0.2.0）

- 名称：**简控**（极简 + 直控/远控）
- 定位：安卓局域网 ADB 直连远程控制，目标机免客户端、极简低占用
- 图形：深蓝圆角底；左上手机（内为 Android 机器人=被控目标机）与右下手机（触控圆点+涟漪=控制端）由青色粗直连线相接；屏幕内白色三角=画面回显；表达点对点直连、远程触控、屏幕显示
- 主色：背景 #0A1220 → #143342 渐变；图标亮青绿约 #18D2B1/#2CE5C0，白色点缀
- 文件：
  - `emblem_raw.png`：Seedream 5.5 透明背景生成原图（1536×1536 RGBA）
  - `icon_1024.png`：圆角深蓝底成品母版（1024×1024 RGBA）
  - `icon_foreground_432.png`：自适应图标前景（432×432 RGBA，透明底，主体在 60/108 安全区）
  - `make_icons.py`：由原图生成各密度图标资源的脚本
- 生成记录：image_gen / seedream_5.5 / transparent=true / 请求 1024×1024（实际 1536×1536）；原图短链 https://aka.doubaocdn.com/s/DdulTwu0KI
- 资源：`client/res/mipmap-anydpi-v26/ic_launcher.xml`（自适应）、`res/mipmap-*/ic_launcher.webp`（传统）、`res/mipmap-*/ic_launcher_fg.webp`（前景）、`res/drawable/ic_launcher_bg.xml`（背景渐变）
