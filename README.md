# LinkCast

> ColorOS 手机 → 电视的自研投屏方案:屏幕镜像采集 → H.264 硬编 → TCP 直连 → 电视硬解渲染,零第三方依赖、低延迟。

ColorOS 手机 → 索尼 X91K(测试机为一加 15)。背景:国行 X91K(BRAVIA VH21, Android 12)
固件已从框架层移除原生 Miracast,预装的乐播/当贝接收端均收费,故走自研「采集 → H.264 → TCP → 硬解渲染」直连方案。

## 模块

- `app-tv` — 电视接收端(Android TV,纯 Java、零第三方依赖)
- `app-phone` — 手机发送端(MediaProjection 录屏 + H.264 硬编 + 音频采集)
- `tools/stream_relay.py` — 调试用码流中继,落盘供 ffprobe 分析

## 传输协议 v1.3

### 视频(28900)

- TCP,电视监听 `28900`,同一时刻仅一个客户端(新连接踢旧连接)
- 握手头(连接后首包):`"LTV2"` + `u16 宽` + `u16 高` + `u16 顶部裁剪`(大端;兼容 `"LTV1"` 无裁剪)
- 帧格式:`[4 字节大端长度][H.264 Annex B access unit]`,关键帧前带 SPS+PPS
- 电视端:握手即应用显示变换(TextureView 矩阵,含状态栏裁剪偏移),不等解码器格式事件

### 声音(28901,独立通道,手机端可实时开关)

- 握手头:`"LTA1"` + `u16 采样率` + `u16 声道数`
- 首帧:`u16 长度 + AAC AudioSpecificConfig(csd-0)`
- 其余帧:`u16 长度 + AAC 裸帧`(48kHz 立体声 AAC-LC 128kbps)
- 电视端:AAC 解码 → AudioTrack 直写,走电视音量
- 捕获:`AudioPlaybackCapture`(USAGE_MEDIA),受保护内容(DRM)按系统策略不可捕获

### 已知限制

- DRM/受保护内容(视频与音频)无法捕获,系统策略
- ColorOS 锁屏会撤销 MediaProjection,投屏需保持亮屏解锁
- 全屏沉浸应用不绘制状态栏,镜像顶部为黑条(与手机实际显示一致)

## 构建与安装

```bash
./gradlew :app-tv:assembleDebug
adb connect <电视IP>:5555
adb install -r app-tv/build/outputs/apk/debug/app-tv-debug.apk
adb shell am start -n com.linktv.tv/.MainActivity
```

手机端同理:

```bash
./gradlew :app-phone:assembleDebug
adb install -r app-phone/build/outputs/apk/debug/app-phone-debug.apk
```

电视端需先开启开发者选项与网络 ADB;IP 变动时可用 SSDP 或路由器 DHCP 列表重新定位,并在 App 内填写电视 IP。
