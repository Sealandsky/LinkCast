# LinkCast

<p align="center">
  <img src="docs/banner.png" width="640" alt="LinkCast — Screen Mirroring">
</p>

[![Release](https://img.shields.io/github/v/release/Sealandsky/LinkCast?include_prereleases&style=flat-square)](https://github.com/Sealandsky/LinkCast/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg?style=flat-square)](LICENSE)
[![Platform](https://img.shields.io/badge/Platform-Android-3DDC84.svg?style=flat-square)](https://www.android.com/)

**把 ColorOS 系统设备的整个屏幕，免费、低延迟地投到安卓电视、电视盒子或另一台安卓手机上。**

国行索尼电视砍掉了 Miracast，乐播/当贝接收端又要收费。LinkCast 用自研的「采集 → 硬编 → TCP 直连 → 硬解」链路绕开这一切：**整屏镜像**（不只是推视频文件）、**支持声音同步**、**零第三方依赖**、**无需 root**。



## 下载

到 [Releases](https://github.com/Sealandsky/LinkCast/releases) 下载两个 APK：

| 文件 | 装到 | 角色 |
|---|---|---|
| `LinkCast-Phone-v0.2.1.apk` | ColorOS 系统设备 | 发送端（投出屏幕） |
| `LinkCast-TV-v0.2.1.apk` | Android TV / 电视盒子 / 安卓手机 | 接收端（显示画面） |

> 两端请保持同一版本。v0.1.0 及更早版本升级需**两端都更新**（协议与鉴权机制有变更）；v0.2.0 → v0.2.1 协议未变，但建议同时更新。

## 效果预览

手机整屏实时镜像到电视，画面与声音同步（下图为 ColorOS 系统设备 → 索尼 X91K 实拍）：

![LinkCast 投屏效果](docs/preview.jpg)

## 特性亮点

- **免费替代收费接收端** —— 不依赖乐播/当贝，也不依赖被国行固件移除的 Miracast
- **整屏镜像** —— 浏览器、桌面、任意 App 都能投，不只是推送媒体文件
- **自动发现 + 配对码** —— 发送端一键扫描局域网接收端，无需手填 IP；每次启动随机配对码防止误连
- **声音同步** —— 音视频走独立通道，投屏中可实时开关声音
- **低延迟** —— 自研裸 TCP + H.264 Annex B，绕开标准投屏协议的额外开销
- **零第三方依赖** —— 两端纯 Java 实现，无 SDK、无 native 库
- **无需 root** —— 基于系统标准的 MediaProjection / MediaCodec / AudioPlaybackCapture API

## 快速开始

### 1. 安装

把 APK 传到设备上安装（需允许「安装未知来源应用」），两端都要装：

```bash
adb install -r LinkCast-TV-v0.2.1.apk
adb install -r LinkCast-Phone-v0.2.1.apk
```

接收端若通过无线 ADB 安装，需先开启开发者选项与网络 ADB：

```bash
adb connect <接收端IP>:5555
```

### 2. 开始投屏

1. **接收端**打开 LinkCast，屏幕显示本机 IP 与随机**配对码**。
2. **发送端**打开 LinkCast，点「扫描局域网接收端」——会自动填入 IP 与配对码（也可手动填写）。
3. 按需勾选「同时投屏手机声音」，点「开始投屏」，授权屏幕录制即可。

> 首次安装建议一并发给发送端**悬浮窗权限**，用于避免静止画面时旋转卡帧（原因见「已知限制」）。

## 适用场景 / 系统要求

| | 发送端 | 接收端 |
|---|---|---|
| 设备 | ColorOS 系统设备 | Android TV / 电视盒子 / 安卓手机 |
| 最低系统 | Android 11（API 30） | Android 6.0（API 23） |
| 网络 | 同一局域网 | 同一局域网 |
| 权限 | 屏幕录制、悬浮窗（推荐） | 无特殊权限 |

> Android 6.0 / 7.x 的接收端音频使用系统默认性能模式，延迟略高于 Android 8.0+；其余功能一致。

典型用途：在没有 Miracast 的电视上看整屏内容、演示 App、投浏览器网页、大屏看视频。测试环境为一加 15 → 索尼 X91K（BRAVIA VH21, Android 12），但两端均不绑定具体机型。

## 工作原理

发送端用 `MediaProjection` 采集整屏，`MediaCodec` 做 H.264 硬编，经局域网裸 TCP 推给接收端；接收端用 `MediaCodec` 硬解，`TextureView` 渲染。音频走独立通道：`AudioPlaybackCapture` 采集 → AAC 编码 → `AudioTrack` 直写。全程不依赖任何第三方 SDK 或收费接收端。

### 模块

- `app-sender` —— ColorOS 系统设备发送端（MediaProjection 录屏 + H.264 硬编 + 音频采集 + UDP 设备发现）
- `app-receiver` —— Android 接收端（纯 Java、零第三方依赖，含 UDP 发现服务与配对码鉴权）
- `tools/stream_relay.py` —— 调试用码流中继，落盘供 ffprobe 分析

关键类：`DeviceDiscovery` / `DiscoveryCodec`（发送端扫描与解析）、`DiscoveryServer` / `NetworkHelper`（接收端发现与网卡过滤）、`StreamServer` / `AudioServer`（带配对码校验的双通道）。

### 设备发现（UDP 28902）

- 接收端监听 UDP `28902`，持有 WiFi MulticastLock 以可靠接收广播
- 发送端广播 `"LINKCAST_DISCOVER?"`，接收端回 `"LINKCAST|<IP>|<视频端口>|<配对码>"`
- 发送端据此自动填入 IP 与配对码；配对码每次启动随机生成（100000–999999）

### 传输协议 v1.4

**视频（TCP 28900）**

- 接收端监听 `28900`，同一时刻仅一个客户端（新连接踢旧连接）
- 握手头（连接后首包）：`"LTV3"` + `u16 宽` + `u16 高` + `u16 顶部裁剪` + `u32 配对码`（大端；兼容旧版 `"LTV2"` 无配对码、`"LTV1"` 无裁剪）
- 配对码不匹配时接收端立即拒绝连接
- 帧格式：`[4 字节大端长度][H.264 Annex B access unit]`，关键帧前带 SPS+PPS
- 接收端握手即应用显示变换（TextureView 矩阵，含状态栏裁剪偏移），不等解码器格式事件

**声音（TCP 28901，独立通道，发送端可实时开关）**

- 握手头：`"LTA2"` + `u16 采样率` + `u16 声道数` + `u32 配对码`（兼容旧版 `"LTA1"` 无配对码）
- 首帧：`u16 长度 + AAC AudioSpecificConfig(csd-0)`
- 其余帧：`u16 长度 + AAC 裸帧`（48kHz 立体声 AAC-LC 128kbps）
- 接收端 AAC 解码 → AudioTrack 直写，走接收端音量
- 捕获用 `AudioPlaybackCapture`（USAGE_MEDIA），受保护内容（DRM）按系统策略不可捕获

## 从源码构建

需要 JDK 17 与 Android SDK（compileSdk 34）。版本号统一在 `gradle.properties` 的 `versionCode` / `versionName` 定义，两端共享。

```bash
./gradlew :app-receiver:assembleDebug :app-sender:assembleDebug   # debug 包
./gradlew :app-receiver:assembleRelease :app-sender:assembleRelease  # release 包（需签名配置）
./gradlew testDebugUnitTest                                  # 单元测试
```

产物：

- `app-receiver/build/outputs/apk/{debug,release}/app-receiver-{debug,release}.apk`
- `app-sender/build/outputs/apk/{debug,release}/app-sender-{debug,release}.apk`

安装到设备：

```bash
adb install -r app-receiver/build/outputs/apk/debug/app-receiver-debug.apk
adb install -r app-sender/build/outputs/apk/debug/app-sender-debug.apk
```

**发布签名**：release 包签名凭据放在项目根目录的 `keystore.properties`（格式见 `CONTRIBUTING.md`），该文件与 `*.jks` 均已 gitignore。未提供该文件时 release 构建仍可完成，只是产物未签名。CI（GitHub Actions）在每次 push/PR 时自动跑单元测试并构建 debug 包。

## 已知限制

- DRM/受保护内容（视频与音频）无法捕获，属系统策略限制
- ColorOS 锁屏会撤销 MediaProjection，投屏需保持亮屏解锁
- 全屏沉浸应用不绘制状态栏，镜像顶部为黑条（与发送端实际显示一致）
- 投屏静止画面依赖「损伤发生器」持续制造显示损伤，需授权悬浮窗权限才能完全避免旋转后卡帧
- **网络安全**：视频/音频走明文 TCP，配对码仅做连接鉴权、不加密内容。请在可信局域网使用；公共 WiFi 下同一网段设备理论上可嗅探屏幕内容。配对码每次启动随机，可降低被误连/蹭连的概率。

## 设计故事

开发动机、真实踩坑记录与被放弃的方案见 **[docs/DESIGN.md](docs/DESIGN.md)**；代码里保留了对应注释，可按关键词检索。

## License

[MIT](LICENSE)
