# LinkCast

> ColorOS 系统设备 → Android 设备的自研投屏方案:屏幕镜像采集 → H.264 硬编 → TCP 直连 → 硬解渲染,零第三方依赖、低延迟。

LinkCast 是一套端到端的屏幕镜像工具:发送端运行在 ColorOS 系统设备上,接收端运行在 Android 设备上(Android TV、电视盒子或安卓手机均可)。测试环境为一加 15 → 索尼 X91K(BRAVIA VH21, Android 12),但两端均不绑定具体机型。

## 模块

- `app-tv` — Android 接收端(Android TV / 电视盒子 / 安卓手机,纯 Java、零第三方依赖)
- `app-phone` — ColorOS 系统设备发送端(MediaProjection 录屏 + H.264 硬编 + 音频采集)
- `tools/stream_relay.py` — 调试用码流中继,落盘供 ffprobe 分析

## 为什么自研:起点与痛点

最初的接收端是一台国行索尼 X91K(BRAVIA VH21, Android 12),这条路走自研是被现实逼出来的:

- **原生 Miracast 被砍**:国行固件从框架层移除了 Miracast,系统层面没有可用的投屏接收能力。
- **预装接收端收费**:电视自带的乐播、当贝接收端都要付费才能正常使用。
- **通用协议不适配**:DLNA/UPnP 只能推送媒体文件,做不到整屏镜像(浏览器、桌面、非媒体 App 都需要投)。
- **接收端被系统限制**:在 Android TV 上安装第三方接收端,还要面对后台保活、开机自启、硬解兼容性等问题。

目标因此很明确:ColorOS 系统设备采集整屏,硬编码后经局域网直连推给 Android 设备,接收端自己硬解渲染,全程不依赖任何第三方 SDK 或收费接收端。

## 开发过程中的坑与取舍

以下是实现过程中真实遇到的问题及最终采取的方案。代码里保留了对应注释,可按关键词在源码中检索。

### 发送端(ColorOS 系统设备)

| 问题 | 表现 | 最终方案 |
|---|---|---|
| ColorOS 旋转不回调 `onDisplayChanged` | 横竖屏切换后分辨率仍旧,画面比例错乱 | 800ms 定时轮询 + `DisplayManager` 取全新 Display 作为方向判断依据 |
| 服务上下文的 WindowManager Display 缓存永不更新 | 从 Service 读到的旋转值一直是旧值 | 每次从 `DisplayManager` 取新 Display,并以配置方向兜底 |
| 复用 SurfaceTexture 旋转后不刷新合成变换 | 出现「旋转 90° 的旧方向内容缩在小框里」的错误帧 | 整套重建采集消费者(新纹理 + 新 SurfaceTexture + 新 Surface),强制按当前方向重新合成 |
| VirtualDisplay 只能创建一次(Android 14+ 限制) | 旋转时重建 VirtualDisplay 直接抛异常 | VirtualDisplay 只 `resize` + 换绑 Surface,编码器则按新分辨率重建 |
| 静止屏幕不出帧 | 接收端锁存最后一帧,断流被掩盖,旋转卡在半程小尺寸帧 | 1px 近全透明悬浮窗周期性微调 alpha,持续制造显示损伤;配合 800ms 补充重绘 + 1.5s 请求关键帧 + 3s 强制重绘兜底 |
| 首次启动黑屏 | 部分系统在静止屏不向虚拟屏发首帧 | 创建 VirtualDisplay 后 `setSurface(null)` 再设回,强制整屏重绘 |
| 帧泵死锁 | 纹理队列不排空,生产端阻塞,`onFrameAvailable` 不再回调,采集链永久卡死 | 每轮总是排空采集纹理,但绘制+编码每 14ms 至多一次(≈60fps 硬帽) |
| 静音影响投屏声音 | 发送端静音后接收端也没声音 | 实测 ColorOS 捕获在音量应用之前,静音不影响接收端声音,故提供「静音发送端,声音只从接收端出」选项 |
| 编码参数集缺失 | 某些关键帧不含 SPS/PPS,接收端无法解码 | 从输出格式补取 csd,仍缺则丢弃该帧,请求立即关键帧后等下一个 |

### 接收端(Android)

| 问题 | 表现 | 最终方案 |
|---|---|---|
| MTK 解码器要求 configure 分辨率与 SPS 一致 | 用默认分辨率 configure 会导致解码失败 | 宽高由发送端握手头显式携带(`LTV2`),接收端据此 configure |
| MTK 解码器管线要数帧才吐画面 | 连接后长时间黑屏 | 首个 access unit 复读三次,确保立即出图 |
| 迟到的格式事件 | 等解码器输出格式事件才应用变换,画面长时间错位 | 握手后立刻按参数应用显示变换并隐藏状态卡,不等格式事件 |
| 积压丢帧打断 P 帧参考链 | 花屏后持续异常 | 溢出时清空队列,跳到下一个 IDR 关键帧再恢复解码 |
| 快速重连时新旧解码器争抢 Surface | 无声或无输出 | 全局锁串行化解码器创建与释放 |
| 状态更新触发 Surface 重建 | 新会话解码器绑到已销毁的旧 Surface,无声无输出 | 状态更新只改文字,不重置 Surface 布局 |
| 双实例端口占用 | 配置重建时旧实例还持有 28900/28901,新实例监听失败 | 绑定失败后等待释放重试,最多 15 次 |
| 显示变换 | 整帧拉伸会畸变,状态栏裁剪需要偏移 | TextureView 矩阵:按宽高比求内容区尺寸 → 补偿默认拉伸 → 居中 → 裁剪偏移 |

### 明确放弃的方案

- **H.264 软编 / FFmpeg 全家桶**:引入 native 库和交叉编译,与「零第三方依赖、纯 Java」的目标冲突,且设备硬编足够。
- **视频音频走同一条 TCP 流**:音视频耦合后无法在投屏中实时开关声音,也无法单独静音发送端,故拆成 `28900` / `28901` 两个独立通道。
- **标准投屏协议(DLNA / RTSP / HLS)**:延迟高,且只能推送媒体,无法做整屏镜像;自研裸 TCP + Annex B 帧格式可以把链路压到最低延迟。
- **依赖系统级的接收能力(Miracast / 第三方接收端)**:前者被国行固件移除,后者收费,均不可控。
- **依赖系统回调做旋转感知**:ColorOS 实测会漏回调且缓存旧值,改为定时轮询 + 全新 Display 读取 + 配置方向兜底。
- **等待系统自然出帧**:静止屏不出帧是 ColorOS 特性,必须主动制造显示损伤才能真正根治,无法只靠监听回调等待。

## 传输协议 v1.3

### 视频(28900)

- TCP,接收端监听 `28900`,同一时刻仅一个客户端(新连接踢旧连接)
- 握手头(连接后首包):`"LTV2"` + `u16 宽` + `u16 高` + `u16 顶部裁剪`(大端;兼容 `"LTV1"` 无裁剪)
- 帧格式:`[4 字节大端长度][H.264 Annex B access unit]`,关键帧前带 SPS+PPS
- 接收端:握手即应用显示变换(TextureView 矩阵,含状态栏裁剪偏移),不等解码器格式事件

### 声音(28901,独立通道,发送端可实时开关)

- 握手头:`"LTA1"` + `u16 采样率` + `u16 声道数`
- 首帧:`u16 长度 + AAC AudioSpecificConfig(csd-0)`
- 其余帧:`u16 长度 + AAC 裸帧`(48kHz 立体声 AAC-LC 128kbps)
- 接收端:AAC 解码 → AudioTrack 直写,走接收端音量
- 捕获:`AudioPlaybackCapture`(USAGE_MEDIA),受保护内容(DRM)按系统策略不可捕获

### 已知限制

- DRM/受保护内容(视频与音频)无法捕获,系统策略
- ColorOS 锁屏会撤销 MediaProjection,投屏需保持亮屏解锁
- 全屏沉浸应用不绘制状态栏,镜像顶部为黑条(与发送端实际显示一致)
- 投屏静止画面依赖「损伤发生器」持续制造显示损伤,需授权悬浮窗权限才能完全避免旋转后卡帧

## 构建与安装

```bash
./gradlew :app-tv:assembleDebug
adb connect <接收端IP>:5555
adb install -r app-tv/build/outputs/apk/debug/app-tv-debug.apk
adb shell am start -n com.linktv.tv/.MainActivity
```

发送端同理:

```bash
./gradlew :app-phone:assembleDebug
adb install -r app-phone/build/outputs/apk/debug/app-phone-debug.apk
```

接收端需先开启开发者选项与网络 ADB;IP 变动时可用 SSDP 或路由器 DHCP 列表重新定位,并在 App 内填写接收端 IP。

## 预编译 APK

可从 [Releases](https://github.com/Sealandsky/LinkCast/releases) 下载 `LinkCast-TV-v0.1.0.apk`(接收端)与 `LinkCast-Phone-v0.1.0.apk`(发送端),两端都需安装。
